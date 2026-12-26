package com.orebit.mod;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.mojang.authlib.GameProfile;
import com.orebit.mod.config.ConfigLoader;
import com.orebit.mod.platform.ConfigDir;
import com.orebit.mod.platform.EntityState;
import com.orebit.mod.platform.PlatformEvents;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.phys.Vec3;

/**
 * Headless TRAPDOOR-ARC diagnostic harness (a sibling of {@link SwimCourse} / {@link IceCourse}, armed by
 * its own {@code -Dorebit.trapdoor} flag) — the live follower-tier proof of DESIGN-trapdoors.md §9. Each
 * tile is an isolated station cloning a geometry the planner test suite pins synthetically
 * ({@code TrapdoorToggleTest} / {@code TrapdoorSandwichTest} / {@code TrapdoorParkourTest}), rebuilt from
 * real blocks at {@link #Y0} over a flat world and driven end to end: plan → SET folds → the
 * {@code PhaseRunner} openable pre-pass ({@code WorldEdits.setTrapdoorOpen}) → the crossing itself under
 * full vanilla physics. PASS requires BOTH the exact goal cell reached AND the expected end-of-trial
 * trapdoor world state (a crossing that "arrives" without operating its hatch is a FAIL, not a pass).
 *
 * <p><b>The tiles</b> (corridors run +X, 1-wide at the tile's centre Z, stone-boxed so the hatch is the
 * only route; facings use the vanilla rule that the OPEN panel hugs the wall OPPOSITE {@code facing}):
 * <ol>
 *   <li><b>hallwayopen</b> — 2-tall corridor, closed-TOP oak hatch in the crossing column's FEET cell
 *       (facing NORTH → opens onto the south wall): the §5 TOGGLE-FOR-CLEARANCE fold; expect ONE
 *       SET_OPEN executed and the hatch left OPEN.</li>
 *   <li><b>hallwayclose</b> — 3-tall corridor, OPEN bottom-half panel ACROSS the feet cell (facing EAST
 *       → panel on the west strip, the entry face of eastward travel): the bot must SET_CLOSED and cross
 *       standing the 3/16 plate node; hatch left CLOSED.</li>
 *   <li><b>pocket</b> — a closed-BOTTOM hatch sunk flush in a floor hole: entered by the plain 13/16
 *       step-down, exited ONLY by Ascend's same-level jump arm; the hatch is never toggled (stays
 *       CLOSED) and the trace must show the feet dipping into the pocket.</li>
 *   <li><b>hatchdrop</b> — the bot STARTS standing on a closed-TOP hatch sealed in a 1×1 stone chimney,
 *       goal directly below: with no floor cell adjacent at hatch level, the only candidate is
 *       MineDown's §5 toggle arm — SET_OPEN under its own feet and fall through; hatch OPEN. (Any
 *       adjacent approach cell lets Descend's clearance fold preempt the arm, one move cheaper —
 *       live-verified.)</li>
 *   <li><b>closeparkour</b> — the only takeoff cell for a flat 2-gap sprint jump is an OPEN panel over a
 *       void slot: the arriving move folds SET_CLOSED ({@code requireFloorOrToggle}), the bot stands the
 *       plate and jumps from its 3/16 takeoff row; hatch CLOSED.</li>
 *   <li><b>sandwich</b> — the owner's needle (§9-3b): closed-TOP in the feet cell AND closed-BOTTOM in
 *       the head cell of ONE column, facings opposite + perpendicular (N / S): TWO SET_OPENs, then the
 *       bot threads the live 10/16 slot between opposite-wall panels; both hatches OPEN.</li>
 *   <li><b>exttoggle</b> — the anti-trick property: same geometry as hallwayopen, but once the bot's own
 *       SET_OPEN lands (and while its body is still fully west of the hatch cell) the COURSE flips the
 *       hatch CLOSED from the tick handler, exactly once. The {@code PhaseRunner} pre-pass re-validates
 *       against the live block and must simply re-issue the toggle next tick — no timers, no stuck
 *       state; expect the flip observed, a re-open observed after it, and the crossing completed.</li>
 * </ol>
 *
 * <p><b>Config (scripts/trapdoor/orebit.properties).</b> {@code doors.toggle=true} (the arc under test),
 * {@code mining.canMine=true} (MineDown's toggle arm sits behind the movement's {@code canBreak} top
 * gate; the trapdoors themselves stay unminable via the DEFAULT protected-blocks list, which the toggle
 * path bypasses by design), {@code placement.canPlace=false} (no bridging around), {@code
 * pathing.async=false} (deterministic). Mining stone barehanded (~160 ticks) never outbids a 6-cost
 * toggle, so the corridors stay honest without protecting the course fabric.
 *
 * <p><b>Inert in production</b> — {@link #register} returns immediately unless {@code -Dorebit.trapdoor}
 * is set. Common, version-portable source (trapdoor state properties are drift-free 1.17.1 → 26.2).
 */
public final class TrapdoorCourse {

    private TrapdoorCourse() {}

    private static final String RESULT_FILE = "orebit-trapdoor-result.properties";
    private static final String TRACE_FILE = "orebit-trapdoor-trace.txt";

    /** Corridor-floor Y (feet stand at {@code Y0+1}); floating high so a fall off a tile is unambiguous. */
    private static final int Y0 = 150;
    private static final int BASE_X = 8;
    private static final int BASE_Z = 8;
    private static final int COLS = 2;
    private static final int STRIDE = 40; // grid cell size (> the longest tile span so nav grids never touch)

    /** Ticks to let the whole starting area gen + nav-build before the first goto. */
    private static final int WARMUP_TICKS = 160;
    /** Ticks after each teleport before the goto (the just-painted tile's nav patches settle). */
    private static final int SETTLE_TICKS = 60;
    private static final int NAV_RETRY_WINDOW = 60;
    private static final int MAX_NAV_RETRY = 5;
    /** Per-trial attempt budget (ticks). Every crossing is short; a stuck/looping bot resolves well within it. */
    private static final int ATTEMPT_BUDGET = 600;

    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    /** Shell material for the PARKOUR family — vanilla-unbreakable, so "the jump or nothing" really is. */
    private static final BlockState BEDROCK = Blocks.BEDROCK.defaultBlockState();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    public static void register(PlatformEvents events) {
        if (System.getProperty("orebit.trapdoor") == null) {
            return;
        }
        Course course = new Course();
        events.onServerStarted(course::start);
        events.onWorldTickEnd(course::tick);
        OrebitCommon.LOGGER.info("[Orebit/trapdoor] armed: {} trials", course.trials.size());
    }

    private enum Kind {
        HALLWAY_OPEN,   // closed-TOP plate bisects the feet cell -> SET_OPEN and pass
        HALLWAY_CLOSE,  // open panel across the corridor -> SET_CLOSED and stand the plate node
        POCKET,         // flush sunken hatch -> step down in, same-level jump arm out, NO toggle
        HATCH_DROP,     // stand on a flush hatch, MineDown toggle arm -> fall through to the goal below
        CLOSE_PARKOUR,  // SET_CLOSED the only takeoff cell, then a flat 2-gap sprint jump from the plate
        SANDWICH,       // the §9-3b needle: TWO SET_OPENs, thread the 10/16 slot
        EXT_TOGGLE,     // hallwayopen + a one-shot external re-CLOSE after the bot's own toggle lands
        PARKOUR,        // the TAKEOFF family: SET_CLOSED the panel, then jump from the surface it creates
        TIGHT           // the TIGHT family: a winding bedrock passage with doors and trapdoors in the way
    }

    /** One trapdoor challenge: a kind + its base grid cell, with start/goal geometry precomputed. */
    private static final class Trial {
        final String name;
        final Kind kind;
        final int baseX, baseZ;
        final int zc;               // centre-line Z of the tile
        final int hatchX;           // X of the interesting (hatch) column

        double startX, startY, startZ;
        float startYaw;
        BlockPos goal;
        int minFloorY;              // a fall this far below the tile = off the course

        // ---- PARKOUR family only (see the parkour ctor) ----
        Half tdHalf;                // which half the takeoff trapdoor is — decides the surface CLOSING creates
        int gap;                    // void cells between the takeoff column and the landing column
        int jdy;                    // landing floor cell relative to Y0: 0 flat, +1 rising, -n falling
        boolean expectRefusal;      // NEGATIVE pin: the envelope forbids this jump, so PASS == no route
        int landX, landY;
        // ---- TIGHT family only ----
        BlockState[][] cells;       // per passage cell: floor, feet, head and whatever is above
        int[][] at;                 // per passage cell: x, z
        boolean places;             // the bot may place blocks in this trial (and in every later one)
        final List<BlockPos> ladders = new ArrayList<>();  // the tile's ladder cells: each must END a ladder
        final List<BlockPos> tds = new ArrayList<>();      // the tile's trapdoor cells…
        final List<Boolean> expectOpen = new ArrayList<>(); // …and the OPEN state each must END in

        Trial(String name, Kind kind, int baseX, int baseZ) {
            this.name = name;
            this.kind = kind;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.zc = baseZ + 6;
            this.hatchX = baseX + (kind == Kind.CLOSE_PARKOUR ? 5 : 6);
            this.minFloorY = kind == Kind.CLOSE_PARKOUR ? Y0 - 2 : Y0 - 6;
            this.startX = baseX - 1.5;
            this.startY = Y0 + 1;
            this.startZ = zc + 0.5;
            this.startYaw = yaw(1, 0); // face +X down the corridor
            switch (kind) {
                case HALLWAY_OPEN:
                case EXT_TOGGLE: {
                    this.goal = new BlockPos(baseX + 11, Y0 + 1, zc);
                    td(hatchX, Y0 + 1, true);   // the feet-cell plate must END open
                    break;
                }
                case HALLWAY_CLOSE: {
                    this.goal = new BlockPos(baseX + 11, Y0 + 1, zc);
                    td(hatchX, Y0 + 1, false);  // the blocking panel must END closed
                    break;
                }
                case POCKET: {
                    this.goal = new BlockPos(baseX + 11, Y0 + 1, zc);
                    td(hatchX, Y0, false);      // the sunken hatch is never toggled
                    break;
                }
                case HATCH_DROP: {
                    // The bot STARTS standing on the hatch — no approach corridor, see buildTile.
                    this.startX = hatchX + 0.5;
                    this.startY = Y0 + 2;
                    this.startZ = zc + 0.5;
                    this.goal = new BlockPos(hatchX, Y0 + 1, zc); // feet cell of the shaft, directly below
                    td(hatchX, Y0 + 1, true);   // the floor hatch must END open
                    break;
                }
                case CLOSE_PARKOUR: {
                    this.goal = new BlockPos(baseX + 11, Y0 + 1, zc);
                    td(hatchX, Y0, false);      // the takeoff panel must END closed (the plate it jumped from)
                    break;
                }
                default: { // SANDWICH
                    this.goal = new BlockPos(baseX + 11, Y0 + 1, zc);
                    td(hatchX, Y0 + 1, true);   // BOTH stacked hatches must END open
                    td(hatchX, Y0 + 2, true);
                    break;
                }
            }
        }

        /**
         * A TRAPDOOR-TAKEOFF trial (2026-08-25): close the panel, jump from the surface that creates, land.
         *
         * <p>The family exists because a closed trapdoor is not one takeoff surface but TWO, and the
         * envelope treats them as different worlds. {@code ParkourEnvelope.MAX_GAP} rows
         * {@code {flat, rise, fall1, fall2, fall3, diag}}, read at class load from closed-form physics:
         *
         * <pre>
         *   topY  3 (closed BOTTOM half, a 3/16 plate)   {2, 0, 3, 3, 4, 1}
         *   topY 16 (closed TOP half, flush with the floor) {3, 2, 3, 4, 4, 2}
         * </pre>
         *
         * because {@code effDy = classDy + (1 - takeoffSurfaceY)}: a bottom plate makes every jump behave
         * as a 13/16 RISE, which costs a full gap of flat reach and takes rising jumps to ZERO. The cards
         * sit on those boundaries — both the last admitted gap and the first refused one — so a table the
         * follower cannot actually deliver shows up as a course failure rather than as a silent reroute.
         *
         * <p><b>The shell is BEDROCK, and that is load-bearing</b> (the closeparkour lesson, same day). The
         * run enables mining for MineDown's hatch-drop arm, so a stone-boxed tile whose intended jump is
         * refused does not read as a refusal at all: the bot tunnels through the wall instead, and the card
         * reports a timeout that looks like a follower wedge. With an unmineable shell the only degrees of
         * freedom are the jump and giving up, which is exactly what these cards are asking about.
         *
         * <p><b>Approach is 2-tall</b> so no full-block takeoff WEST of the hatch can clear the trapdoor
         * column plus the gap — the toggle route is the only one. That is belt-and-braces rather than the
         * whole guard: the end-of-trial assertion demands the panel be CLOSED, so a bot that somehow flew
         * over without operating it fails on world state regardless.
         */
        Trial(String name, int baseX, int baseZ, Half half, int gap, int jdy, boolean expectRefusal) {
            this.name = name;
            this.kind = Kind.PARKOUR;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.zc = baseZ + 6;
            this.hatchX = baseX + 5;
            this.tdHalf = half;
            this.gap = gap;
            this.jdy = jdy;
            this.expectRefusal = expectRefusal;
            this.landX = hatchX + gap + 1;
            this.landY = Y0 + jdy;
            this.minFloorY = Math.min(Y0, landY) - 4;
            this.startX = baseX + 0.5;
            this.startY = Y0 + 1;
            this.startZ = zc + 0.5;
            this.startYaw = yaw(1, 0);
            this.goal = new BlockPos(landX + 3, landY + 1, zc);
            td(hatchX, Y0, false);      // the takeoff panel must END closed — arriving without it is a FAIL
        }

        /**
         * A TIGHT trial: a one-wide passage in bedrock. {@code dirs} names the step into each cell after the first
         * (E, N, S, W), {@code cells} what each cell holds from the floor up. Arriving is the whole test, because
         * there is no other way through; the openables' states are only traced.
         */
        Trial(String name, int baseX, int baseZ, String dirs, BlockState[][] cells) {
            this.name = name;
            this.kind = Kind.TIGHT;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.zc = baseZ + 6;
            this.hatchX = baseX + 3;
            this.cells = cells;
            this.at = new int[cells.length][];
            int x = baseX + 1, z = zc;
            for (int i = 0; i < cells.length; i++) {
                if (i > 0) {
                    char d = dirs.charAt(i - 1);
                    x += d == 'E' ? 1 : d == 'W' ? -1 : 0;
                    z += d == 'S' ? 1 : d == 'N' ? -1 : 0;
                }
                at[i] = new int[] {x, z};
                for (int u = 0; u < cells[i].length; u++) {
                    if (cells[i][u].hasProperty(BlockStateProperties.OPEN)) {
                        tds.add(new BlockPos(x, Y0 + u, z));
                        expectOpen.add(null);
                    }
                    if (cells[i][u].is(Blocks.LADDER)) ladders.add(new BlockPos(x, Y0 + u, z));
                }
            }
            this.minFloorY = Y0 - 4;
            this.startX = at[0][0] + 0.5;
            this.startY = Y0 + 1;
            this.startZ = at[0][1] + 0.5;
            this.startYaw = yaw(1, 0);
            int up = 1;
            while (!cells[cells.length - 1][up].isAir()) up++; // the last cell's floor may be higher than the first's
            this.goal = new BlockPos(x, Y0 + up, z);
        }

        private void td(int x, int y, boolean endsOpen) {
            tds.add(new BlockPos(x, y, zc));
            expectOpen.add(endsOpen);
        }

        static float yaw(int dx, int dz) { return (float) Math.toDegrees(Math.atan2(-dx, dz)); }
    }

    private static final class Course {
        final List<Trial> trials = new ArrayList<>();
        final List<String> results = new ArrayList<>();
        MinecraftServer server;
        ServerLevel level;
        FakePlayerEntity owner;
        AllyBotEntity bot;
        BufferedWriter trace;

        int index = -1;
        boolean settling;
        int settleTicks;
        int attemptTicks;
        int navRetries;
        boolean overallDone;
        double closest;
        double prevX, prevZ;
        String prevMove = "";
        int prevSegToX = Integer.MIN_VALUE, prevSegToY, prevSegToZ;
        String prevTdStates = "";
        int passed, failed;

        // Per-trial tile state (reset in enter()).
        double pocketDip;           // POCKET: lowest feet-Y recorded while inside the pocket column
        boolean flipped;            // EXT_TOGGLE: the one-shot external re-close fired
        boolean reopened;           // EXT_TOGGLE: the hatch read OPEN again after the flip

        Course() {
            buildTrialList();
        }

        void buildTrialList() {
            add("hallwayopen",  Kind.HALLWAY_OPEN);
            add("hallwayclose", Kind.HALLWAY_CLOSE);
            add("pocket",       Kind.POCKET);
            add("hatchdrop",    Kind.HATCH_DROP);
            // closeparkour was RETIRED here on 2026-08-25 (owner ruling) — SUPERSEDED by pk.bottom.flat2,
            // which asserts the same thing correctly.
            //
            // The tile was BROKEN, and had been since it was written: it carved body rows Y0+1..Y0+3 and
            // left Y0+4 stone, one row short of the arc's apex head row (takeoff-feet+3). Its only intended
            // route — SET_CLOSED the panel, stand the 3/16 plate, clear a 2-cell void — was therefore
            // geometrically impossible, and the planner was right to refuse it. Because the shell was
            // MINEABLE stone and the run enables mining for MineDown's hatch-drop arm, the refusal did not
            // read as a refusal: the bot tunnelled north through the wall instead and the card reported a
            // timeout that looked like a follower wedge. It was mis-read as one for weeks.
            //
            // Pinned in TrapdoorParkourTest: plateTakeoffJumpsTheTwoGap (4 body rows -> admitted) and
            // plateTakeoffTwoGapNeedsTheApexHeadRow (3 -> refused). pk.bottom.flat2 rebuilds the scene with
            // the head row present and a BEDROCK shell, so "the jump or nothing" really is.
            add("sandwich",     Kind.SANDWICH);
            add("exttoggle",    Kind.EXT_TOGGLE);

            // ---- the TRAPDOOR-TAKEOFF family (2026-08-25) --------------------------------------------
            // Each card names the takeoff half and the landing class, and sits ON an envelope boundary:
            // the LAST gap the table admits, or the FIRST it refuses. Refusals are cards too — a negative
            // pin is the only thing that catches the table quietly widening.
            addParkour("pk.bottom.flat2",   Half.BOTTOM, 2,  0, false); // plate flat max      (row flat = 2)
            addParkour("pk.bottom.flat3",   Half.BOTTOM, 3,  0, true);  // one past it         -> refused
            addParkour("pk.bottom.rise1",   Half.BOTTOM, 1, +1, true);  // plate rise is ZERO  -> refused
            addParkour("pk.bottom.fall1g3", Half.BOTTOM, 3, -1, false); // plate fall1 max     (row fall1 = 3)
            addParkour("pk.bottom.fall3g4", Half.BOTTOM, 4, -3, false); // plate fall3 max     (row fall3 = 4)
            addParkour("pk.top.flat3",      Half.TOP,    3,  0, false); // flush flat max      (row flat = 3)
            addParkour("pk.top.rise2",      Half.TOP,    2, +1, false); // flush rise max      (row rise = 2)

            // ---- the TIGHT family (2026-12-24): toggles through the bot's own body, corners, low ceilings ----
            Direction n = Direction.NORTH, e = Direction.EAST, s = Direction.SOUTH, w = Direction.WEST;
            BlockState[] o = {STONE, AIR, AIR}, tall = {STONE, AIR, AIR, AIR};
            Half top = Half.TOP, bottom = Half.BOTTOM;
            // A door that opens across the way out of a corner: open it, step into its space, close it, go on.
            tight("door.corner.n", "EENN", o, o, door(e, n), o, o);
            tight("door.corner.s", "EESS", o, o, door(e, s), o, o);
            tight("door.farwall", "EEEE", o, o, door(w, n), o, o);
            tight("door.sbend", "EENNEE", o, o, door(e, n), o, door(s, e), o, o);
            // An open panel on the far wall: it closes through the shins, the waist, the neck, and over the head.
            tight("far.feet.bottom", "EEEE", o, o, cell(on(e, bottom), AIR), o, o);
            tight("far.feet.top", "EEEE", o, o, cell(on(e, top), AIR), o, o);
            tight("far.head.bottom", "EEEE", o, o, cell(AIR, on(e, bottom)), o, o);
            tight("far.head.top", "EEEE", o, o, cell(AIR, on(e, top)), o, o);
            tight("far.both", "EEEE", o, o, cell(on(e, top), on(e, bottom)), o, o);
            tight("far.twice", "EEEEE", o, o, cell(on(e, top), AIR), cell(AIR, on(e, bottom)), o, o);
            // Corners: the panel is on the wall the bot has to turn to.
            tight("corner.feet.top", "EENN", o, o, cell(on(n, top), AIR), o, o);
            tight("corner.head.bottom", "EESS", o, o, cell(AIR, on(s, bottom)), o, o);
            tight("corner.opensfar", "EENN", o, o, cell(td(w, false, top), AIR), o, o);
            tight("corner.pair", "EENNE", o, o, cell(td(s, false, top), AIR), cell(AIR, td(s, false, bottom)), o, o);
            // Heights: up from a plate and over a panel under a two-high ceiling, and on under flush hatches.
            BlockState plate = iron(td(n, false, bottom));
            tight("lip.low", "EEEE", o, o, new BlockState[] {plate, AIR, AIR}, o, o);
            tight("pit.panel.out", "EEEE", o, o, new BlockState[] {iron(on(e, top)), AIR, AIR}, o, o);
            // Down past a panel on the near wall: the servo would stop on its edge, so no route may be offered.
            tight("pit.panel.in", "EEEE", o, o, new BlockState[] {iron(on(w, top)), AIR, AIR}, o, o);
            trials.get(trials.size() - 1).expectRefusal = true;
            BlockState hatch = iron(td(n, false, top));
            tight("flush.run", "EEEEEE", o, o, cell(AIR, hatch), cell(AIR, hatch), cell(AIR, hatch), o, o);
            tight("step.under.hatch", "EEEE", tall, new BlockState[] {STONE, AIR, AIR, hatch},
                    new BlockState[] {STONE, STONE, AIR, AIR}, tall, tall);
            tight("plate.steps", "EEEE", o, o, cell(iron(td(n, false, bottom)), AIR), o, o);

            // ---- LADDERS (2026-12-25): the same plate as an open panel. The bot goes past it and leaves it whole ----
            tight("ladder.feet", "EEEE", o, o, cell(rung(n), AIR), o, o);
            tight("ladder.head", "EEEE", o, o, cell(AIR, rung(s)), o, o);
            tight("ladder.squeeze", "EEEE", o, o, cell(rung(n), rung(s)), o, o);
            tight("ladder.squeeze.panel", "EEEE", o, o, cell(iron(on(n, top)), rung(s)), o, o);
            tight("ladder.corner", "EENN", o, o, cell(rung(s), rung(e)), o, o);
            tight("ladder.pit", "EEEE", o, o, new BlockState[] {rung(n), AIR, AIR}, o, o);
            BlockState[] step = {STONE, STONE, AIR, AIR};
            tight("ladder.step.above", "EEEE", tall, new BlockState[] {STONE, AIR, AIR, rung(n)}, step, tall, tall);
            tight("ladder.step.head", "EEEE", tall, new BlockState[] {STONE, AIR, rung(s), rung(s)}, step, tall, tall);
            BlockState[] up4 = {STONE, STONE, STONE, STONE, STONE, AIR, AIR};
            tight("ladder.climb", "EEEE", o, o,
                    new BlockState[] {STONE, rung(n), rung(n), rung(n), rung(n), AIR, AIR}, up4, up4);
            // The lowest rung is just above the head: place one block, go up past the rung, climb (town#100).
            BlockState[] up5 = {STONE, STONE, STONE, STONE, STONE, STONE, AIR, AIR};
            for (Direction wall : new Direction[] {n, e, s, w}) {
                tight("ladder.low." + wall.getSerializedName(), "EEEE", o, o,
                        new BlockState[] {STONE, AIR, AIR, rung(wall), rung(wall), rung(wall), AIR, AIR}, up5, up5);
                trials.get(trials.size() - 1).places = true;
            }
            // The same with the bot right at the ladder's wall and no way in to straighten out: it has to centre itself.
            for (Direction wall : new Direction[] {n, s}) {
                String to = "." + wall.getSerializedName();
                offset(wall, "off.feet" + to, "EEE", o, cell(rung(wall), AIR), o, o);
                offset(wall, "off.head" + to, "EEE", o, cell(AIR, rung(wall)), o, o);
                offset(wall, "off.squeeze" + to, "EEE", o, cell(rung(wall), rung(wall.getOpposite())), o, o);
                offset(wall, "off.pit" + to, "EEE", o, new BlockState[] {rung(wall), AIR, AIR}, o, o);
                offset(wall, "off.step" + to, "EEE", new BlockState[] {STONE, AIR, AIR, rung(wall)}, step, tall, tall);
            }
            for (Direction wall : new Direction[] {n, e, s, w}) {
                offset(wall, "off.low." + wall.getSerializedName(), "EE",
                        new BlockState[] {STONE, AIR, AIR, rung(wall), rung(wall), rung(wall), AIR, AIR}, up5, up5);
                trials.get(trials.size() - 1).places = true;
            }
            offset(n, "off.low.pair", "EE", new BlockState[] {STONE, AIR, AIR, rung(n), rung(s), rung(n), AIR, AIR},
                    up5, up5);
            trials.get(trials.size() - 1).places = true;
        }

        void tight(String name, String dirs, BlockState[]... cells) {
            int i = trials.size();
            int row = i / COLS;
            int col = i % COLS;
            if ((row & 1) == 1) col = COLS - 1 - col;
            trials.add(new Trial(name, BASE_X + col * STRIDE, BASE_Z + row * STRIDE, dirs, cells));
        }

        /** A TIGHT trial that starts against the {@code wall} side of its cell (a body can be 0.2 off the centre). */
        void offset(Direction wall, String name, String dirs, BlockState[]... cells) {
            tight(name, dirs, cells);
            Trial tr = trials.get(trials.size() - 1);
            tr.startX += 0.19 * wall.getStepX();
            tr.startZ += 0.19 * wall.getStepZ();
        }

        void addParkour(String name, Half half, int gap, int jdy, boolean expectRefusal) {
            int i = trials.size();
            int row = i / COLS;
            int col = i % COLS;
            if ((row & 1) == 1) col = COLS - 1 - col;
            trials.add(new Trial(name, BASE_X + col * STRIDE, BASE_Z + row * STRIDE,
                    half, gap, jdy, expectRefusal));
        }

        void add(String name, Kind kind) {
            int i = trials.size();
            int row = i / COLS;
            int col = i % COLS;
            if ((row & 1) == 1) col = COLS - 1 - col; // snake: keep consecutive trials adjacent
            int bx = BASE_X + col * STRIDE;
            int bz = BASE_Z + row * STRIDE;
            trials.add(new Trial(name, kind, bx, bz));
        }

        void start(MinecraftServer server) {
            this.server = server;
            if (Boolean.getBoolean("orebit.trapdoor.debug")) {
                Debug.ENABLED = true;
                Debug.VERBOSE = true;
            }
            try {
                this.level = server.overworld();
                Trial first = trials.get(0);
                owner = new FakePlayerEntity(server, level, new GameProfile(
                        UUID.nameUUIDFromBytes("OrebitTrapdoor:owner".getBytes(StandardCharsets.UTF_8)),
                        "Trapdoor"));
                owner.setPos(first.startX, first.startY, first.startZ);
                BotManager.spawnBotFor(owner);
                bot = BotManager.botFor(owner);
                if (bot == null) {
                    finish("bot never spawned");
                    return;
                }
                trace = Files.newBufferedWriter(ConfigDir.serverDir(server).resolve(TRACE_FILE),
                        StandardCharsets.UTF_8);
                trace.write("Orebit trapdoor course trace  (T <trial> <tick> x y z | spd vy | onGround | hp | td=<O/C per hatch> | move)\n");
                trace.write("legend: td = live OPEN state of the tile's trapdoor cells in Trial order "
                        + "(O=open C=closed); EXTFLIP marks the exttoggle tile's one-shot external re-close\n\n");
                OrebitCommon.LOGGER.info("[Orebit/trapdoor] course ready; {} trials", trials.size());
                enter(0);
            } catch (Throwable t) {
                OrebitCommon.LOGGER.error("[Orebit/trapdoor] setup threw", t);
                finish("setup threw " + t.getClass().getSimpleName());
            }
        }

        void enter(int i) {
            index = i;
            Trial tr = trials.get(i);
            if (tr.places && !ConfigLoader.config().canPlace()) allowPlacing();
            buildTile(tr);
            probeTile(tr);
            bot.reviveIfDead();
            bot.setHealth(bot.getMaxHealth());
            bot.setMode(AllyBotEntity.Mode.STAY);
            bot.setPos(tr.startX, tr.startY, tr.startZ);
            bot.setDeltaMovement(Vec3.ZERO);
            bot.setYRot(tr.startYaw);
            bot.setYHeadRot(tr.startYaw);
            settling = true;
            settleTicks = 0;
            attemptTicks = 0;
            navRetries = 0;
            closest = Double.MAX_VALUE;
            pocketDip = Double.MAX_VALUE;
            flipped = false;
            reopened = false;
            prevX = tr.startX;
            prevZ = tr.startZ;
            prevMove = "";
            prevSegToX = Integer.MIN_VALUE;
            prevTdStates = "";
            try {
                trace.write(String.format(Locale.ROOT,
                        "== %s : kind=%s start=(%.1f,%.1f,%.1f) goal=(%d,%d,%d)\n",
                        tr.name, tr.kind, tr.startX, tr.startY, tr.startZ,
                        tr.goal.getX(), tr.goal.getY(), tr.goal.getZ()));
            } catch (IOException ignored) { }
        }

        /** {@code placement.canPlace=true} the way an owner sets it (GateCourse's toggleoff does the same). */
        void allowPlacing() {
            Path file = ConfigDir.serverDir(server).resolve("config").resolve("orebit.properties");
            try {
                List<String> lines = new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
                lines.removeIf(line -> line.trim().startsWith("placement.canPlace"));
                lines.add("placement.canPlace=true");
                Files.write(file, lines, StandardCharsets.UTF_8);
            } catch (IOException e) {
                OrebitCommon.LOGGER.error("[Orebit/trapdoor] config rewrite failed", e);
            }
            ConfigLoader.reload(server);
        }

        void tick(ServerLevel lvl) {
            if (overallDone || bot == null || server == null || lvl != level) {
                return;
            }
            Trial tr = trials.get(index);

            if (settling) {
                int target = index == 0 ? WARMUP_TICKS : SETTLE_TICKS;
                if (++settleTicks < target) return;
                settling = false;
                bot.goTo(tr.goal); // exact: reach the precise cell (the GotoCommand form)
                return;
            }

            attemptTicks++;

            // EXT_TOGGLE: the one-shot external re-close. State-based, no timers — fires the first tick the
            // hatch reads OPEN (i.e. the bot's own SET_OPEN has landed) while the bot's body is still fully
            // WEST of the hatch cell (never closes a plate through the bot itself). The PhaseRunner's per-tick
            // re-validation must then simply re-issue the toggle.
            if (tr.kind == Kind.EXT_TOGGLE) {
                BlockPos hatch = tr.tds.get(0);
                boolean open = openAt(hatch);
                if (!flipped) {
                    if (open && bot.getX() < tr.hatchX - 0.35) {
                        level.setBlockAndUpdate(hatch,
                                level.getBlockState(hatch).setValue(BlockStateProperties.OPEN, false));
                        flipped = true;
                        try {
                            trace.write(String.format(Locale.ROOT,
                                    "  EXTFLIP tick=%d bot=(%.2f,%.2f,%.2f) — hatch externally re-CLOSED\n",
                                    attemptTicks, bot.getX(), bot.getY(), bot.getZ()));
                        } catch (IOException ignored) { }
                    }
                } else if (!reopened && open) {
                    reopened = true;
                    try {
                        trace.write(String.format(Locale.ROOT,
                                "  REOPEN tick=%d bot=(%.2f,%.2f,%.2f) — bot re-issued its toggle\n",
                                attemptTicks, bot.getX(), bot.getY(), bot.getZ()));
                    } catch (IOException ignored) { }
                }
            }

            // POCKET / HATCH_DROP: record the lowest feet-Y while horizontally inside the hatch column —
            // the position-based proof the crossing went THROUGH the hatch (the pocket step-down; the
            // drop through the opened floor plate), not around it.
            if ((tr.kind == Kind.POCKET || tr.kind == Kind.HATCH_DROP)
                    && Math.abs(bot.getX() - (tr.hatchX + 0.5)) < 0.6
                    && Math.abs(bot.getZ() - (tr.zc + 0.5)) < 0.6
                    && bot.getY() < pocketDip) {
                pocketDip = bot.getY();
            }

            trace(tr);

            if (!bot.isAlive()) {
                record(tr, "FAIL", "died");
                return;
            }
            double dx = bot.getX() - (tr.goal.getX() + 0.5);
            double dy = bot.getY() - tr.goal.getY();
            double dz = bot.getZ() - (tr.goal.getZ() + 0.5);
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < closest) closest = dist;

            if (bot.getY() < tr.minFloorY) {
                record(tr, "FAIL", tr.kind == Kind.CLOSE_PARKOUR ? "fell through the gap" : "fell off the tile");
                return;
            }
            // NEGATIVE PIN (the PARKOUR family's refusal cards): the envelope forbids this jump, so the
            // CORRECT behaviour is to offer no route at all. Crossing anyway means the table has quietly
            // widened past what the physics admits — a worse bug than a refusal, and invisible without
            // a card that asserts the refusal.
            if (tr.expectRefusal) {
                if (bot.navigator().navGaveUp()) {
                    record(tr, "PASS", "no route offered — the envelope refuses this takeoff, as designed");
                    return;
                }
                if (bot.mode() == AllyBotEntity.Mode.STAY && dist < 1.2) {
                    record(tr, "FAIL", "CROSSED a gap the envelope forbids");
                    return;
                }
                if (attemptTicks >= ATTEMPT_BUDGET) {
                    record(tr, "FAIL", "neither crossed nor refused — timed out mid-attempt");
                }
                return;
            }

            // Candidate PASS: the driver reverted to STAY (exact-tolerance arrival) near the goal cell —
            // then the tile's WORLD-STATE assertions decide (arriving without operating the hatch is a FAIL).
            if (bot.mode() == AllyBotEntity.Mode.STAY && dist < 1.2) {
                String stateFail = worldStateFailure(tr);
                if (stateFail == null) {
                    record(tr, "PASS", "reached goal, world state as expected");
                } else {
                    record(tr, "FAIL", "arrived but " + stateFail);
                }
                return;
            }
            if (bot.navigator().navGaveUp()) {
                if (attemptTicks <= NAV_RETRY_WINDOW && navRetries < MAX_NAV_RETRY) {
                    navRetries++;
                    bot.goTo(tr.goal);
                    return;
                }
                record(tr, "FAIL", "nav gave up (no route offered)");
                return;
            }
            if (attemptTicks >= ATTEMPT_BUDGET) {
                record(tr, "FAIL", "timeout");
            }
        }

        /** {@code null} when every end-of-trial assertion holds; else a short reason. */
        String worldStateFailure(Trial tr) {
            for (int i = 0; i < tr.tds.size(); i++) {
                boolean open = openAt(tr.tds.get(i));
                if (tr.expectOpen.get(i) != null && open != tr.expectOpen.get(i)) {
                    return "trapdoor " + tr.tds.get(i).toShortString() + " is "
                            + (open ? "OPEN" : "CLOSED") + ", expected "
                            + (tr.expectOpen.get(i) ? "OPEN" : "CLOSED");
                }
            }
            for (BlockPos p : tr.ladders) {
                if (!level.getBlockState(p).is(Blocks.LADDER)) return "the ladder at " + p.toShortString() + " is gone";
            }
            if (tr.kind == Kind.POCKET && pocketDip > Y0 + 0.7) {
                return "the feet never dipped into the pocket (min " + fmt(pocketDip)
                        + ") — crossed without the step-down";
            }
            if (tr.kind == Kind.HATCH_DROP && pocketDip > Y0 + 1.1) {
                return "the feet never dropped through the hatch column (min " + fmt(pocketDip) + ")";
            }
            if (tr.kind == Kind.EXT_TOGGLE) {
                if (!flipped) return "the external flip never armed (bot crossed before its own toggle landed?)";
                if (!reopened) return "the hatch was never re-opened after the external flip";
            }
            return null;
        }

        boolean openAt(BlockPos pos) {
            BlockState s = level.getBlockState(pos);
            return s.hasProperty(BlockStateProperties.OPEN) && s.getValue(BlockStateProperties.OPEN);
        }

        String tdStates(Trial tr) {
            StringBuilder sb = new StringBuilder(tr.tds.size());
            for (BlockPos p : tr.tds) sb.append(openAt(p) ? 'O' : 'C');
            return sb.toString();
        }

        void trace(Trial tr) {
            double x = bot.getX(), y = bot.getY(), z = bot.getZ();
            double spd = Math.sqrt((x - prevX) * (x - prevX) + (z - prevZ) * (z - prevZ));
            Vec3 v = bot.getDeltaMovement();
            boolean grnd = EntityState.onGround(bot);
            String move = bot.lastSteerMove;
            String tds = tdStates(tr);
            try {
                BotNavigator nav = bot.navigator();
                boolean segChanged = nav.segToX() != prevSegToX || nav.segToY() != prevSegToY
                        || nav.segToZ() != prevSegToZ;
                if (!move.equals(prevMove) || segChanged) {
                    trace.write(String.format(Locale.ROOT,
                            "  WP i=%d/%d %s seg=(%d,%d,%d)->(%d,%d,%d) bot=(%.2f,%.2f,%.2f)\n",
                            nav.waypointIndex(), nav.pathSize(), move,
                            nav.segFromX(), nav.segFromY(), nav.segFromZ(),
                            nav.segToX(), nav.segToY(), nav.segToZ(), x, y, z));
                    prevMove = move;
                    prevSegToX = nav.segToX(); prevSegToY = nav.segToY(); prevSegToZ = nav.segToZ();
                }
                if (!tds.equals(prevTdStates)) {
                    trace.write(String.format(Locale.ROOT,
                            "  TD tick=%d states=%s bot=(%.2f,%.2f,%.2f)\n", attemptTicks, tds, x, y, z));
                    prevTdStates = tds;
                }
                trace.write(String.format(Locale.ROOT,
                        "T %-12s %3d  %.3f %.3f %.3f | %.4f %.4f | %d | %.1f | td=%s | %s\n",
                        tr.name, attemptTicks, x, y, z, spd, v.y,
                        grnd ? 1 : 0, bot.getHealth(), tds, move + (bot.getPose() == Pose.STANDING ? "" : " " + bot.getPose())));
            } catch (IOException ignored) { }
            prevX = x;
            prevZ = z;
        }

        void record(Trial tr, String result, String reason) {
            String extra = "";
            if (tr.kind == Kind.POCKET || tr.kind == Kind.HATCH_DROP) {
                extra = " dip=" + (pocketDip == Double.MAX_VALUE ? "none" : fmt(pocketDip));
            } else if (tr.kind == Kind.EXT_TOGGLE) {
                extra = " flipped=" + flipped + " reopened=" + reopened;
            }
            results.add(String.format(Locale.ROOT,
                    "%s = %s (%s) closest=%.2f ticks=%d finalPos=(%.1f,%.1f,%.1f) td=%s%s lastMove=%s",
                    tr.name, result, reason, closest, attemptTicks,
                    bot.getX(), bot.getY(), bot.getZ(), tdStates(tr), extra, bot.lastSteerMove));
            if (result.equals("PASS")) passed++; else failed++;
            OrebitCommon.LOGGER.info("[Orebit/trapdoor] {} -> {} ({}) closest={} ticks={} td={}",
                    tr.name, result, reason, String.format(Locale.ROOT, "%.2f", closest),
                    attemptTicks, tdStates(tr));
            try { trace.write("  RESULT " + result + " (" + reason + ")\n\n"); } catch (IOException ignored) { }
            if (index + 1 < trials.size()) {
                enter(index + 1);
            } else {
                finish("all trials complete");
            }
        }

        private static String fmt(double d) {
            return String.format(Locale.ROOT, "%.2f", d);
        }

        // ---- tile construction ---------------------------------------------------------------------------

        void buildTile(Trial tr) {
            int bx = tr.baseX, zc = tr.zc;
            switch (tr.kind) {
                case HALLWAY_OPEN:
                case EXT_TOGGLE: {
                    // 2-tall boxed corridor; a closed-TOP plate bisects the feet cell of the hatch column.
                    // Facing NORTH -> the opened panel hugs the SOUTH wall strip (perpendicular, a guide rail).
                    stripX(bx - 3, bx - 1, Y0, zc);
                    box(bx, bx + 12, Y0, Y0 + 3, zc - 1, zc + 1);
                    carve(bx, bx + 12, Y0 + 1, Y0 + 2, zc);
                    set(tr.hatchX, Y0 + 1, zc, td(Direction.NORTH, false, Half.TOP));
                    break;
                }
                case HALLWAY_CLOSE: {
                    // 3-tall boxed corridor (the plate-node step-off needs the third body row); an OPEN
                    // bottom-half panel facing EAST hugs the WEST strip — squarely across eastward travel.
                    stripX(bx - 3, bx - 1, Y0, zc);
                    box(bx, bx + 12, Y0, Y0 + 4, zc - 1, zc + 1);
                    carve(bx, bx + 12, Y0 + 1, Y0 + 3, zc);
                    set(tr.hatchX, Y0 + 1, zc, td(Direction.EAST, true, Half.BOTTOM));
                    break;
                }
                case POCKET: {
                    // 3-tall boxed corridor (jump headroom for the same-level jump arm); the FLOOR block of
                    // the hatch column swapped for a closed-BOTTOM hatch — a 13/16-deep sunken pocket.
                    stripX(bx - 3, bx - 1, Y0, zc);
                    box(bx, bx + 12, Y0, Y0 + 4, zc - 1, zc + 1);
                    carve(bx, bx + 12, Y0 + 1, Y0 + 3, zc);
                    set(tr.hatchX, Y0, zc, td(Direction.NORTH, false, Half.BOTTOM));
                    break;
                }
                case HATCH_DROP: {
                    // A solid stone pillar with a 1×1 chimney whose floor is a closed-TOP oak hatch over a
                    // stone landing; the bot STARTS standing on the plate and the goal is the shaft feet
                    // cell directly below it. With NO floor cell adjacent at hatch level, the only
                    // candidate is MineDown's §5 toggle arm: SET_OPEN under its own feet and fall the one
                    // block through. (Live-verified twice that any adjacent approach cell lets Descend's
                    // clearance fold preempt the arm — one whole move cheaper and equally §5/§6-legal —
                    // so a corridor-approach variant never exercises MineDown.)
                    box(bx + 5, bx + 7, Y0, Y0 + 4, zc - 1, zc + 1);
                    set(tr.hatchX, Y0 + 1, zc, td(Direction.NORTH, false, Half.TOP));
                    set(tr.hatchX, Y0 + 2, zc, AIR);
                    set(tr.hatchX, Y0 + 3, zc, AIR);
                    break;
                }
                case CLOSE_PARKOUR: {
                    // Boxed runway with THREE body rows (arc prism); floor row Y0: approach stone, the OPEN
                    // takeoff panel at hatchX (facing EAST -> panel on its west strip), a 2-cell void slot,
                    // stone landing + goal strip. The only route is SET_CLOSED + a flat 2-gap sprint jump
                    // from the 3/16 plate row (ParkourEnvelope: flat max 2 from topY=3; 3 refused).
                    stripX(bx - 3, bx - 1, Y0, zc);
                    box(bx, bx + 12, Y0, Y0 + 4, zc - 1, zc + 1);
                    carve(bx, bx + 12, Y0 + 1, Y0 + 3, zc);
                    // Approach ceiling one lower (2-tall): HEADROOM_JUMP refuses every full-block takeoff
                    // WEST of the hatch — without this the planner (correctly) sprint-jumped a flat 3-gap
                    // from the approach cell clean OVER the open panel (arc peak feet ~+1.2, panel tops at
                    // +1), bypassing the toggle entirely (live-verified, run 1). The plate keeps its three
                    // body rows from hatchX east for its own takeoff + arc.
                    for (int x = bx; x < tr.hatchX; x++) set(x, Y0 + 3, zc, STONE);
                    set(tr.hatchX, Y0, zc, td(Direction.EAST, true, Half.BOTTOM));
                    set(tr.hatchX + 1, Y0, zc, AIR);
                    set(tr.hatchX + 2, Y0, zc, AIR);
                    break;
                }
                case PARKOUR: {
                    int loY = tr.minFloorY - 2;
                    int hiY = Math.max(Y0, tr.landY) + 6;
                    // Unmineable shell — see the parkour ctor for why this is not cosmetic.
                    boxOf(BEDROCK, bx, tr.landX + 5, loY, hiY, zc - 1, zc + 1);
                    // Approach + takeoff run: floor at Y0, FIVE rows of air above it. Four is the minimum
                    // (the arc's apex head row is takeoff-feet+3); the fifth is margin for the rising cards.
                    carve(bx, tr.hatchX, Y0 + 1, Y0 + 5, zc);
                    // Landing platform + run-out to the goal.
                    carve(tr.landX, tr.landX + 5, tr.landY + 1, Math.max(Y0, tr.landY) + 5, zc);
                    // The gap: bottomless inside the tile, so a missed jump reads as a fall, not a walk.
                    for (int x = tr.hatchX + 1; x <= tr.hatchX + tr.gap; x++) {
                        carve(x, x, loY, Math.max(Y0, tr.landY) + 5, zc);
                    }
                    // 2-tall approach: HEADROOM_JUMP refuses every full-block takeoff west of the hatch.
                    for (int x = bx; x < tr.hatchX; x++) set(x, Y0 + 3, zc, BEDROCK);
                    set(tr.hatchX, Y0, zc, td(Direction.EAST, true, tr.tdHalf));
                    break;
                }
                case TIGHT: {
                    boxOf(BEDROCK, bx, bx + 9, Y0 - 3, Y0 + 9, zc - 5, zc + 5);
                    for (int i = 0; i < tr.cells.length; i++) {
                        for (int u = 0; u < tr.cells[i].length; u++) {
                            // no neighbour updates: a door's lower half would pop before the upper one is there
                            level.setBlock(new BlockPos(tr.at[i][0], Y0 + u, tr.at[i][1]), tr.cells[i][u], 2 | 16);
                        }
                    }
                    break;
                }
                default: { // SANDWICH
                    // 2-tall boxed corridor; ONE column holds closed-TOP (feet, facing NORTH -> opens south)
                    // AND closed-BOTTOM (head, facing SOUTH -> opens north): opposite + perpendicular, the
                    // live 10/16 needle slot once both are open.
                    stripX(bx - 3, bx - 1, Y0, zc);
                    box(bx, bx + 12, Y0, Y0 + 3, zc - 1, zc + 1);
                    carve(bx, bx + 12, Y0 + 1, Y0 + 2, zc);
                    set(tr.hatchX, Y0 + 1, zc, td(Direction.NORTH, false, Half.TOP));
                    set(tr.hatchX, Y0 + 2, zc, td(Direction.SOUTH, false, Half.BOTTOM));
                    break;
                }
            }
        }

        /** Dump the ACTUALLY-PLACED trapdoor BlockStates (facing/half/open) — the hinge-side double-check
         *  (the open panel hugs the wall OPPOSITE {@code facing}; transposing it silently inverts a tile). */
        void probeTile(Trial tr) {
            for (BlockPos p : tr.tds) {
                BlockState s = level.getBlockState(p);
                OrebitCommon.LOGGER.info("[Orebit/trapdoor] {} probe {} = {}", tr.name, p.toShortString(), s);
                try {
                    trace.write(String.format(Locale.ROOT, "  PROBE %s = %s\n", p.toShortString(), s));
                } catch (IOException ignored) { }
            }
        }

        // ---- placement primitives ------------------------------------------------------------------------

        static BlockState td(Direction facing, boolean open, Half half) {
            return Blocks.OAK_TRAPDOOR.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing)
                    .setValue(BlockStateProperties.OPEN, open)
                    .setValue(BlockStateProperties.HALF, half)
                    .setValue(BlockStateProperties.WATERLOGGED, false);
        }

        /** An open oak panel on the {@code wall} side of its cell. */
        static BlockState on(Direction wall, Half half) {
            return td(wall.getOpposite(), true, half);
        }

        /** A ladder on the {@code wall} side of its cell. */
        static BlockState rung(Direction wall) {
            return Blocks.LADDER.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, wall.getOpposite());
        }

        static BlockState iron(BlockState oak) {
            return Blocks.IRON_TRAPDOOR.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, oak.getValue(BlockStateProperties.HORIZONTAL_FACING))
                    .setValue(BlockStateProperties.OPEN, oak.getValue(BlockStateProperties.OPEN))
                    .setValue(BlockStateProperties.HALF, oak.getValue(BlockStateProperties.HALF));
        }

        static BlockState[] cell(BlockState feet, BlockState head) {
            return new BlockState[] {STONE, feet, head};
        }

        /** A cell with a closed door whose panel swings from the wall behind {@code facing} to the {@code opened} one. */
        static BlockState[] door(Direction facing, Direction opened) {
            BlockState d = Blocks.OAK_DOOR.defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, facing)
                    .setValue(BlockStateProperties.OPEN, false)
                    // hinge right: open, the panel stands on the wall to the right of the facing; left: to the left
                    .setValue(BlockStateProperties.DOOR_HINGE, opened == facing.getClockWise()
                            ? DoorHingeSide.RIGHT : DoorHingeSide.LEFT);
            return new BlockState[] {STONE, d.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER),
                    d.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER)};
        }

        /** Solid stone fill over the inclusive box. */
        void box(int x0, int x1, int y0, int y1, int z0, int z1) {
            boxOf(STONE, x0, x1, y0, y1, z0, z1);
        }

        /** {@link #box} in an arbitrary material (the PARKOUR family fills bedrock). */
        void boxOf(BlockState fill, int x0, int x1, int y0, int y1, int z0, int z1) {
            for (int x = x0; x <= x1; x++)
                for (int y = y0; y <= y1; y++)
                    for (int z = z0; z <= z1; z++)
                        set(x, y, z, fill);
        }

        /** Carve the 1-wide corridor body (air) at {@code z} over the inclusive spans. */
        void carve(int x0, int x1, int y0, int y1, int z) {
            for (int x = x0; x <= x1; x++)
                for (int y = y0; y <= y1; y++)
                    set(x, y, z, AIR);
        }

        /** A 1-wide (z=zc) stone strip along +X from {@code x0}..{@code x1} — the safe start pad. */
        void stripX(int x0, int x1, int y, int zc) {
            for (int x = x0; x <= x1; x++) set(x, y, zc, STONE);
        }

        void set(int x, int y, int z, BlockState state) {
            level.setBlockAndUpdate(new BlockPos(x, y, z), state);
        }

        void finish(String reason) {
            overallDone = true;
            Path file = ConfigDir.serverDir(server).resolve(RESULT_FILE);
            try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                kv(w, "completed", "true");
                kv(w, "reason", reason);
                kv(w, "trials", trials.size());
                kv(w, "passed", passed);
                kv(w, "failed", failed);
                for (String line : results) {
                    w.write(line);
                    w.write('\n');
                }
            } catch (IOException e) {
                OrebitCommon.LOGGER.error("[Orebit/trapdoor] could not write {}", file, e);
            }
            try { if (trace != null) trace.close(); } catch (IOException ignored) { }
            OrebitCommon.LOGGER.info("[Orebit/trapdoor] DONE ({}) — {} passed / {} failed of {} — halting",
                    reason, passed, failed, trials.size());
            server.halt(false);
            Thread exiter = new Thread(() -> {
                server.halt(true);
                System.exit(0);
            }, "orebit-trapdoor-exit");
            exiter.setDaemon(true);
            exiter.start();
        }

        private static void kv(BufferedWriter w, String key, Object value) throws IOException {
            w.write(key);
            w.write('=');
            w.write(String.valueOf(value));
            w.write('\n');
        }
    }
}
