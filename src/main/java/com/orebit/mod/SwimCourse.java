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
import com.orebit.mod.platform.BotTeleport;
import com.orebit.mod.platform.ConfigDir;
import com.orebit.mod.platform.EntityState;
import com.orebit.mod.platform.PlatformEvents;
import com.orebit.mod.platform.Worlds;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

/**
 * Headless SWIMMING-MOVEMENT diagnostic harness (a sibling of {@link ParkourCourse}, armed by its own
 * {@code -Dorebit.swim} flag). It builds a grid of self-contained water TANKS floating high over a flat
 * world and drives the bot through a SERIES of isolated water challenges — surface crossings, dives, column
 * rises, a prone 1×1 thread, bubble columns (up + down), kelp, and a waterlogged fence — recording pass/fail
 * plus a per-tick trajectory dump with the water-specific state (in-water, submerged, the prone
 * {@code Pose.SWIMMING}, sprint, vertical velocity) so the catatonic/oscillation/exit pathologies can be
 * diagnosed from data.
 *
 * <p><b>Why a bespoke course.</b> The reported swim pathologies — walks into water and freezes, sinks to the
 * bottom and spins on one square, can't climb out, tries to thread a 1×1 gap in the upright pose — are all
 * EXECUTOR/follower problems invisible to a route-level pass/fail. Isolating each shape in its own tank makes
 * it a reproducible experiment; the trajectory dump captures exactly what the bot did (position frozen,
 * position cycling, wrong pose at the gap, the depth-autopilot fighting a bubble column's push).
 *
 * <p><b>Contained-tank verdict model (owner-chosen).</b> Each tile is a fully-walled stone tank (a solid shell
 * with an open top, filled with water sources) with dry approach/exit platforms. Nothing is lethal by design:
 * a stuck/frozen/oscillating bot simply never reaches its goal and FAILS by timeout, with the trace
 * explaining why. {@code needsBreath} is OFF (see {@code scripts/swim/orebit.properties}) so a slow-but-working
 * deep swim is never killed mid-diagnosis — "stuck" and "slow" stay distinguishable in the data. The harness
 * bakes in NO fix and asserts NO mechanism; it only reproduces and records, exactly like {@link ParkourCourse}.
 *
 * <p><b>Inert in production</b> — {@link #register} returns immediately unless {@code -Dorebit.swim} is set.
 * Common, version-portable source (every MC surface it touches is range-stable).
 */
public final class SwimCourse {

    private SwimCourse() {}

    private static final String RESULT_FILE = "orebit-swim-result.properties";
    private static final String TRACE_FILE = "orebit-swim-trace.txt";

    /** Water-surface / lip / platform level: solid platform & wall tops and the top water layer all sit at S,
     *  so a bot stands at S+1 and steps DOWN one cell into the surface (the realistic contained-pool lip). */
    /**
     * <b>MEASURED, UNEXPLAINED: the course is sensitive to its absolute Y</b> (2026-08-15). Relocating every
     * tile by moving S from 160 to 172 left 15 of 17 verdicts character-identical but flipped two in OPPOSITE
     * directions — {@code gap} PASS&rarr;FAIL and {@code sidegapwet} FAIL&rarr;PASS. The tested hypothesis
     * (that {@code S=160} sits on a level-0 region Y seam — it does; {@link
     * com.orebit.mod.worldmodel.hpa.RegionAddress#LEAF_SIZE} is 16 over a world floor of -64, so rows break at
     * {@code y = 0 (mod 16)}) was REFUTED as the cause: not one of the nine "nav gave up" surface cards
     * changed verdict. Left at 160 because 172 bought nothing and cost {@code gap}.
     *
     * <p>Do not read this as a knob to tune. The positional sensitivity is a real unexplained signal and the
     * two flipped cards are the only handle on it; changing S again without a mechanism just reshuffles which
     * card is broken.
     */
    private static final int S = 160;
    private static final int BASE_X = 8;
    private static final int BASE_Z = 8;
    /** Tiles laid in a compact GRID (snake ordering, so consecutive trials are adjacent and teleports stay
     *  inside the loaded+built nav bubble). */
    private static final int COLS = 4;
    private static final int STRIDE = 22; // grid cell size (> the longest tile span so tiles never touch)

    /** Vertical-shaft geometry shared by {@link Kind#SIDE_GAP_WET} / {@link Kind#SIDE_GAP_DRY}: the shaft's
     *  topmost and bottom-most carved cells, and the FEET level of the 2-tall side pocket. The pocket sits
     *  mid-column on purpose — with carved cells both above and below it, {@code fluidTop} at the pocket
     *  level is 1.0 and {@code solidAt(wy+2)} is false, so NEITHER of {@code reachedSwim}'s two clamps fires
     *  and its target stays the unmodified {@code wy + 1.0}. That is the whole point of the fixture. */
    private static final int SHAFT_TOP_Y = S - 2;
    private static final int SHAFT_BOTTOM_Y = S - 10;
    private static final int SIDE_GAP_Y = S - 6;

    /**
     * {@link Kind#DIAGONAL_CASCADE} — the flagship freeze site TRANSCRIBED from the run world, not invented.
     *
     * <p>Rows are X ascending (world x489..x494), characters are Z ascending (world z574..z580), and array
     * index 0 is the TOP layer (world y=45), so layer {@code k} sits at {@code CASCADE_TOP_Y - k}. Legend:
     * {@code #} solid, {@code .} air, {@code ~} water in the original.
     *
     * <p><b>Water is stamped as AIR and regenerated from one source.</b> Flowing and falling water cannot be
     * placed directly — without its feeding source vanilla drains it within a few ticks — and the real feed is
     * an ocean (1463 level-0 sources above y=48, measured 2026-08-31), which cannot go in a tile. So the tile
     * stamps the SOLIDS verbatim and re-feeds the watercourse from a single source at its head, then the built
     * world is checked against the original's push vectors before the card is believed.
     *
     * <p><b>Why transcription after seven synthetic attempts.</b> The y=37 layer is the answer: {@code x491}
     * and {@code x492} are both {@code ##~~...}, i.e. a 2x2 water pocket spanning z576..z577, and the flagship
     * move was the DIAGONAL across it, (491,37,577)->(492,37,576). Every synthetic fixture used a ONE-WIDE
     * lane, where a diagonal cannot exist at all — so the planner was never able to offer DiagonalSprintSwim
     * regardless of how exactly the push was reproduced (and it was reproduced, to six decimals, in the very
     * first one). The pocket is the load-bearing detail, and it is the one thing hand-designed geometry kept
     * omitting.
     */
    private static final String[][] CASCADE_MAP = {
        /* y=45 */ { "#~.....", "#......", "#......", ".......", ".......", "......." },
        /* y=44 */ { "#~~....", "#~.....", "#......", ".......", ".......", "......." },
        /* y=43 */ { "##~....", "#~.....", "#......", ".......", ".......", "......." },
        /* y=42 */ { "##~....", "#~~....", "#~.....", "#......", ".......", "......." },
        /* y=41 */ { "##~~...", "##~....", "#~~....", "#~.....", "#......", "......." },
        /* y=40 */ { "###~...", "##~....", "##~....", "#~.....", "#......", "#......" },
        /* y=39 */ { "###~...", "##~....", "##~....", "#~~....", "#......", "#......" },
        /* y=38 */ { "###~...", "##~~...", "##~....", "##~....", "##.....", "#......" },
        /* y=37 */ { "###~...", "###~...", "##~~...", "##~~...", "##.....", "##....." },
        /* y=36 */ { "###~...", "###~...", "###~~..", "###~...", "###....", "##....." },
        /* y=35 */ { "###~...", "###~...", "####~..", "###~...", "###....", "###...." },
        /* y=34 */ { "###~...", "###~...", "###~~..", "###~~..", "###~...", "###...." },
        /* y=33 */ { "###~...", "###~...", "###~~..", "####~..", "###~~..", "####..." },
    };
    /** World Y of {@code CASCADE_MAP[0]} (the original's y=45). */
    private static final int CASCADE_TOP_Y = S - 12;

    /**
     * {@link Kind#EXIT_FLOW_AWAY} — the flagship's SECOND wedge site (2026-08-31), transcribed: the
     * {@code ExitWater} at {@code (486,49,574)->(486,50,573)} that failed its validity envelope and dropped
     * the bot twenty blocks.
     *
     * <p>Rows are X ascending (world x484..x490), characters Z ascending (world z570..z578), index 0 is the
     * TOP layer (world y=54), so layer {@code k} sits at {@code EXITFLOW_TOP_Y - k}. Legend as
     * {@link #CASCADE_MAP}: {@code #} solid, {@code .} air, {@code ~} water in the original.
     *
     * <p><b>The shape that matters is a LIP, not a channel.</b> At the bot's cell {@code (486,50,574)} the
     * +Z neighbour {@code (486,50,575)} is AIR with water below it at {@code (486,49,575)} — so getFlow's
     * {@code f == 0} branch looks DOWN, finds fluid, and yields flow toward the drop. Water accelerates
     * toward where it falls, and here that is directly away from the bank at {@code (486,50,573)}. It is also
     * why the fall was twenty blocks: the cell the current pushes the bot into is open air.
     *
     * <p>Water is stamped as AIR and re-fed from the TOP layer's own water cells (the original's supply
     * arrives from above at x484-485), for the same reason as {@link #CASCADE_MAP}: flowing water cannot be
     * placed, only derived.
     */
    private static final String[][] EXITFLOW_MAP = {
        /* y=54 */ { ".~##~~~~~", "..###~~~~", "...###~~~", "....###~~", "....###~~", "#....###~", "###...###" },
        /* y=53 */ { "#~.###~~~", "....###~~", "...####~~", ".....###~", "......###", "#.....###", "###....##" },
        /* y=52 */ { "#~~~###~~", ".~~~.###~", "......###", "......###", "##.....##", "###.....#", "###......" },
        /* y=51 */ { "####..###", "###~~.###", "###....##", "###.....#", "###......", "###......", "###......" },
        /* y=50 */ { "####...##", "####~~..#", "####~...#", "####.....", "###......", "###......", "###......" },
        /* y=49 */ { "#####...#", "#####~~..", "####~~...", "####.....", "####.....", "####.....", "####....." },
        /* y=48 */ { "######...", "######~..", "#####~...", "#####....", "####.....", "####.....", "####....." },
        /* y=47 */ { "#######..", "######~..", "#####~~..", "#####~...", "#####....", "####.....", "####....." },
    };
    /** World Y of {@code EXITFLOW_MAP[0]} (the original's y=54). */
    private static final int EXITFLOW_TOP_Y = S - 4;

    /** {@link Kind#EXIT_FLOW_CROSS} geometry: a fed pool whose +Z side is a LIP over a void (so the current
     *  runs +Z, toward the drop) with the exit bank stepped up on -X — putting the push exactly ORTHOGONAL to
     *  the direction the bot must leave in. */
    /** X offset of the cross-flow tile's bore within its trial cell (the tile spans baseX+2..baseX+8). */
    private static final int XFLOW_LANE = 5;
    /** Top tread of the step-waterfall (owner's design, 2026-08-31). */
    private static final int XFLOW_TOP_Y = S - 4;
    /** Number of treads. Six gives the water room to reach a steady cascade and leaves spare steps below the
     *  one under test, so the goal can sit two treads further down and stay outside the +/-1 goal tolerance. */
    private static final int XFLOW_STEPS = 6;
    /** Tread index the bot starts on — mid-staircase, so the cascade above it is fully established. */
    private static final int XFLOW_START_STEP = 3;

    /**
     * {@link Kind#WET_STEP_DOWN}: Y of the dry side-pocket's FLOOR BLOCK. The pocket is carved open at
     * {@code +1..+3}, so the landing stand is {@code POCKET_Y+1}, the Descend's from-floor is {@code
     * POCKET_Y+1} in the shaft, and the bot's seat feet are {@code POCKET_Y+2}.
     *
     * <p><b>THE DESTINATION MUST BE DRY — that is the whole card</b> (learned the hard way 2026-08-31, three
     * failed fixtures). Two earlier cuts put the ledge UNDER water, and both passed identically with and
     * without the fix because no Descend was ever planned:
     * <ul>
     *   <li>a capped submerged tank returned {@code DiagonalSprintSwim, SprintSwim x4} with {@code
     *       STAND->PRONE} on tick 1 — {@code Descend.candidates} opens {@code if (ctx.mode() != MODE_STANDING)
     *       return;}, so submerging the bot removes the move from the menu entirely;</li>
     *   <li>seating it at an open SURFACE kept it upright, but the plan was {@code StartSprintSwim} then five
     *       {@code SprintSwim} — it simply dived one cell, went prone, and cruised, because the destination was
     *       still reachable by swimming.</li>
     * </ul>
     * A DRY destination settles both at once: no swim rung can enter an air cell, so the prone family has
     * nowhere to go and the step down is the only exit, whatever pose the bot is in. Verified against the
     * flagship save at (1855,45,1936) — feet cell L1 (own height 0.778, head in air), from-floor L8 falling
     * water, and the destination column (1856, 44..47, 1936) DIRT under three cells of plain AIR.
     *
     * <p>A dry cell next to water can only exist under a FALLING column (vanilla suppresses lateral spread
     * while a fluid can still descend), which is why this card is built on {@link Kind#SIDE_GAP_DRY}'s proven
     * waterfall frame rather than a sealed tank. The only change is that the pocket sits one cell LOWER than
     * the bot's float height, turning that card's lateral Traverse exit into a Descend.
     */
    private static final int WETSTEP_POCKET_Y = S - 7;

    /**
     * {@link Kind#POSE_SEED}: floor Y of the DEEP bay. Water fills {@code +1} and {@code +2} (so a bot standing
     * on the floor has both body cells wet — the exact {@code MODE_AUTO} 2-deep test) with air at {@code +3},
     * putting the surface at {@code POSESEED_Y + 3.0}. The submersion arithmetic is the card:
     * <pre>
     *   deep  end: feet POSESEED_Y+1, standing eye +1.62 = +2.62  &lt; surface +3.0  -> SUBMERGED, prone ENTERABLE
     *   shelf end: feet POSESEED_Y+2, standing eye        = +3.62  &gt; surface +3.0  -> DRY EYE,   prone REFUSED
     * </pre>
     * That one-block step is the whole trap: the search seeds PRONE from the deep end's geometry, and the route
     * it plans ends somewhere prone can never be entered.
     */
    private static final int POSESEED_Y = S - 4;

    private static final int WARMUP_TICKS = 120;
    private static final int SETTLE_TICKS = 40;
    /**
     * Settle window for {@link Kind#DIAGONAL_CASCADE}, which needs FAR longer than the shared 40.
     *
     * <p>Every other card places its water as SOURCES, which are final the tick they are set. This one places
     * a single source and lets vanilla derive a 12-cell descent plus its lateral spread — and water advances
     * roughly one block per 5 ticks, so the course needs hundreds of ticks to reach the state the card is
     * about. {@link #WARMUP_TICKS} only applies to trial index 0; every later trial got 40.
     *
     * <p>MEASURED 2026-08-31, and it invalidated a lot of earlier reasoning: at 40 ticks the bot spawned on a
     * cell that is level-1 water in the finished tile and read {@code inWater=0}, so the planner priced
     * {@code Diagonal + Traverse + Traverse} — DRY moves — and nothing swam. Worse, every world dump used to
     * diagnose this card had been captured at the END of a run, long after settling, so it showed a tile the
     * planner never saw. When a fluid card misbehaves, check the water AT PLAN TIME, not post-mortem.
     */
    private static final int CASCADE_SETTLE_TICKS = 600;
    private static final int NAV_RETRY_WINDOW = 40;
    private static final int MAX_NAV_RETRY = 5;
    /** Per-trial attempt budget (ticks). Swimming is slow (surface paddle 9.09 t/block), and a deep dive +
     *  rise + long crossing is legitimately long — a generous budget so a working-but-slow swim never trips a
     *  false timeout, while a genuine freeze still resolves within it (~40 s). */
    private static final int ATTEMPT_BUDGET = 800;
    /** Consecutive fully-out-of-water ticks (far from goal) that count as an ejection (debounced so a 1-tick
     *  surface bob doesn't false-fire). */
    private static final int EJECT_CONSECUTIVE_TICKS = 5;
    /** The ejection guard is off this close to the goal (blocks): climbing out onto a bank there is arriving. */
    private static final double EJECT_NEAR_GOAL = 2.5;

    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    /** A slippery ice lip: reduced friction settles the bot at a sub-block-center offset at the pool edge. */
    private static final BlockState ICE = Blocks.ICE.defaultBlockState();
    /** Soul sand under a water column makes vanilla form an UPWARD bubble column (pushes entities up). */
    private static final BlockState SOUL_SAND = Blocks.SOUL_SAND.defaultBlockState();
    /** Magma under a water column makes vanilla form a DOWNWARD bubble column (drags entities down); also
     *  damaging on contact (takesDamage bots) — the down-drag can pull a surface swimmer under toward it. */
    private static final BlockState MAGMA = Blocks.MAGMA_BLOCK.defaultBlockState();
    /** Kelp: a plant IN water — empty collision shape + water fluid → classified SWIMMABLE (passable), the
     *  "waterlogged but passable" case. (Even if it decays untended, the cell reverts to plain water — still
     *  swimmable — so the classification under test is stable for the run.) */
    private static final BlockState KELP = Blocks.KELP_PLANT.defaultBlockState();
    /** A WATERLOGGED fence: fence collision shape + water fluid → classified NOT swimmable (a wall the bot
     *  must route around), the "waterlogged but NOT passable" case. */
    private static final BlockState WLOG_FENCE = Blocks.OAK_FENCE.defaultBlockState()
            .setValue(BlockStateProperties.WATERLOGGED, true);
    /** Honey on the step-off lip: a sticky full block that slows horizontal movement and prevents jumping,
     *  helping settle the bot at ~zero velocity dry on the lip (part of the lip-stuck repro). */
    private static final BlockState HONEY = Blocks.HONEY_BLOCK.defaultBlockState();
    /** Cobweb in the body cells above the honey lip: crushes the bot's speed to ~zero so it perches DRY on
     *  the lip (the arrival-with-no-momentum precondition of the lip-stuck bug). */
    private static final BlockState COBWEB = Blocks.COBWEB.defaultBlockState();
    /** End portal BLOCK (no frame): teleports on any box contact (Portal transition time 0), persists
     *  frameless, and is planner-avoided via PORTAL_BIT — the SWIM_MAZE_PORTAL wall material. */
    private static final BlockState END_PORTAL = Blocks.END_PORTAL.defaultBlockState();
    /** OPEN oak fence gate: collisionless (FenceGateBlock.getCollisionShape returns Shapes.empty() when OPEN
     *  — javap-verified 1.21.11), so a bot carried upward passes straight through into the lava resting above;
     *  the gate cell still holds the lava up, because a fluid can never flow into an OCCUPIED cell. CLOSED was
     *  tried first and refuted by the owner (2026-08-16): a closed gate's wall ARRESTS the typical seam-clip
     *  below the lava — it protects the bot instead of convicting it. */
    private static final BlockState GATE_OPEN =
            Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(BlockStateProperties.OPEN, true);
    private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();

    public static void register(PlatformEvents events) {
        if (System.getProperty("orebit.swim") == null) {
            return;
        }
        Course course = new Course();
        events.onServerStarted(course::start);
        events.onWorldTickEnd(course::tick);
        OrebitCommon.LOGGER.info("[Orebit/swim] armed: {} trials", course.trials.size());
    }

    private enum Kind {
        CROSS_SURFACE,  // 1-deep pool: a pure surface Swim across (no 2-deep → no sprint-swim init)
        CROSS_DEEP,     // 4-deep pool: dive → prone SprintSwim just below the surface → surface & exit
        DIVE,           // deep shaft, goal at the BOTTOM: dive down and hold the bottom (the "spins on the
                        //   lowest square" oscillation case)
        SINK,           // deep pool, goal a FLOORLESS mid-water cell: surface-swim then dive & hold mid-depth
        RISE,           // deep shaft, START submerged at the bottom, goal at the TOP: swim up & climb out
        SUBMERGED_GAP,  // 2-deep init, 1-deep run, a 1-tall hole in a wall, a dry bank goal — the in-game
                        //   StatefulSwimTest shape; only a PRONE (sprint-swim) bot threads it (pathology #4)
        GAP_NO_INIT,    // same, but the init cell is only 1-deep → nowhere to go prone → expect nav give-up
        BUBBLE_UP,      // soul-sand floor → UPWARD bubble column in the centre lane; CROSS to the far exit
                        //   platform — the impassable column forces a route AROUND it via a side lane
        BUBBLE_DOWN,    // magma floor → DOWNWARD bubble column in the centre lane; CROSS to the far exit
                        //   platform — likewise route AROUND the impassable column
        KELP,           // kelp-filled pool: swim across, should behave exactly like open water
        FENCE,          // a waterlogged-fence wall blocking the centre lane: route around it (fence = wall)
        GAP_2X1,        // surface crossing with an over-height wall mid-pool; only passage is a 2-tall x 1-wide
                        //   center gap at S-1..S — bot must submerge + go prone to thread (skims & slams wall)
        GAP_1X1_ANGLE,  // 5-lane pool, over-height wall with a single 1x1 hole at (wallX,S-1,zc); start offset
                        //   +2 lanes at the surface — angled + descending approach to the hole
        LIP_ICE,        // surface cross whose step-off lip block is ICE — friction settles the bot at a
                        //   sub-block-center offset at the lip (long-shot dry-perch repro)
        LIP_DOWN,       // bot starts DRY on a honey pool-lip, buried in cobweb (≈zero velocity), goal at the
                        //   pool BOTTOM directly adjacent → the first in-water move is a DOWN dive, not a
                        //   lateral step; reproduces the lip-stuck bug (dry-perch, cursor advances past the
                        //   water-entry waypoint, bot tries to swim down while still dry and stalls)
        SIDE_GAP_WET,   // a sealed 1x1 vertical water SHAFT with a 2-tall SUBMERGED side pocket (solid floor,
                        //   solid cap) partway up. The bot swims up the column, stops level with the pocket, and
                        //   steps LATERALLY out of the water column onto the pocket floor — a Swim -> Traverse
                        //   handoff (Traverse.candidates never requires a standable START floor, so it emits the
                        //   edge straight off a floating node). THE DEADLOCK PROBE: the pocket level has water
                        //   above AND below it, so fluidTop == 1.0 and nothing is solid at wy+2 — neither the
                        //   ceiling clamp nor the surface clamp fires, and reachedSwim's target stays the full
                        //   wy + 1.0, i.e. feet cell wy+1 while the Traverse is framed for wy. Fully sealed, so
                        //   there is no fluid flow and the fixture is bit-stable.
        SIDE_GAP_DRY,   // the owner's SWS/SWA/SWA/SWS shape with a genuinely DRY pocket. Sealed geometry cannot
                        //   express it — a water source beside air floods it — so the column is a WATERFALL: a
                        //   source at the top over an open shaft draining into a wide shallow basin. Vanilla's
                        //   flowing-down rule then suppresses lateral spread and the pocket stays dry, which is
                        //   exactly why (154,-7,103) held water while (155,-7,103) read fl0.000 on the flagship.
                        //   Same handoff as SIDE_GAP_WET, plus the water -> air medium change on the way out.
        SWIM_TURN,      // a SUBMERGED 1-wide sprint-swim tunnel (stone ceiling → prone the whole way) that runs
                        //   a LONG +X approach, then turns 90° to +Z; an UP-bubble-column sits STRAIGHT AHEAD of
                        //   the corner (the +X-overshoot cell). The only route is +X→turn→+Z (the column is
                        //   impassable, off-route), so a clean cruise routes around it — but the current
                        //   SprintSwim drives full setForward(1.0), so carried-forward momentum should COAST the
                        //   bot straight past the corner into the column (drift off the planned path). Repro of
                        //   the cruise-overshoot; walls seal every diagonal so the corner can't be cut.
        SWIM_MAZE,      // a SUBMERGED bubble-column SERPENTINE: a 1-wide safe STONE-floored channel winds
                        //   boustrophedon (+X leg, one lane over, -X leg, one lane over, +X leg) through a tank
                        //   whose every OTHER water cell is a SOUL_SAND up-bubble-column (the maze "walls" — the
                        //   inverse of the centre-column trials). At each turn the cell straight ahead along the
                        //   incoming leg is a column, so cruise momentum that fails to brake into the turn drifts
                        //   the bot into an impassable column. Only the FIRST leg is roofed (kept submerged/prone
                        //   for the opening cruise); over every later leg the sky is OPEN, so a column clip EJECTS
                        //   the bot out of the water (loses the prone Pose.SWIMMING) with no ceiling to hold it
                        //   down — the lethality mechanism. Designed as the momentum-overshoot repro, but the
                        //   walls are LEGAL vanilla movement: since 2026-08-15 the planner rides one over the
                        //   wall (RideBubbleColumn) and this card verifies the MULTI-COLUMN RIDE instead — the
                        //   serpentine-cruise duty moved to the two sibling kinds below.
        SWIM_MAZE_PORTAL, // the serpentine with END-PORTAL-block walls — the CRUISE verifier the ride shortcut
                        //   took away from SWIM_MAZE. End portal is the one block that punishes a wall clip
                        //   INSTANTLY and catastrophically (all javap-verified on 1.21.11): its Portal transition
                        //   time is the interface default 0 (nether portals wait the ~80-tick gamerule for
                        //   survival players — a drive-by clip does nothing), entityInside fires on any box
                        //   intersection, and a frameless setblock persists (NetherPortalBlock.updateShape pops
                        //   to AIR; EndPortalBlock has no frame check). The planner needs no fixture-side help:
                        //   PORTAL_BIT is walker-avoidance ("routes AROUND every portal, never occupies one
                        //   mid-path") and a portal cell is not bubbleUp, so no ride edges exist — the serpentine
                        //   is the ONLY plannable route, and any overshoot clip teleports the bot to the End,
                        //   caught by the dimension tripwire. Owner-designed 2026-08-16.
        SWIM_MAZE_LAVA, // the serpentine under an OPEN-FENCE-GATE ceiling with a LAVA blanket resting on it —
                        //   keeps the cruise lethal under a ceiling, which neither a stone roof NOR a closed
                        //   gate can do (the swimturn lesson: a solid roof turns a column clip into a
                        //   recoverable pin, and a CLOSED gate's wall was owner-refuted 2026-08-16 for the same
                        //   reason — it arrests the conveyed bot below the lava). An OPEN gate is collisionless
                        //   (getCollisionShape returns Shapes.empty() when OPEN, javap-verified), so a clipped
                        //   bot conveyed upward passes straight through into the lava — burn damage is the clip
                        //   verdict (health tripwire; survival.takesDamage is ON in this course) — while the
                        //   gate cell still HOLDS the lava, because a fluid can never flow into an occupied
                        //   cell. MEASURED SURPRISE (first run, 2026-08-16): the open gate reads as air to the
                        //   model, so the planner DOES still offer the surface ride — and executing it is SAFE:
                        //   the settle exits the column laterally at feet 159-160, and the vanilla surface FLING
                        //   never fires because the cell above the column is occupied (even collisionless) —
                        //   the swimturn any-ceiling-pins-the-column lesson generalizing to non-solid ceilings.
                        //   So the card verifies cruise + corners + a safe under-ceiling ride; the burn tripwire
                        //   stays armed for genuine wall clips, whose ballistic pop through the collisionless
                        //   gate CAN cross into the lava. Owner-designed 2026-08-16.
        DIAGONAL_CASCADE  // The 2026-08-31 flagship freeze at (492,37,576), TRANSCRIBED from the run world
                        //   (see CASCADE_MAP). The bot swam a DiagonalSprintSwim toward (492,37,576), stopped
                        //   0.208 short of its segment end, and stayed there for 29,121 ticks: correct
                        //   heading, fwd=0.42, hcol=false, vel==0.0000. Its thrust was exactly cancelled by
                        //   vanilla's water push, and the servo cascade has no feed-forward term that survives
                        //   at zero error, so the two balanced at a STABLE ATTRACTOR short of the waypoint and
                        //   `reached` was never satisfiable.
                        //
                        //   THE PUSH. Entity.updateFluidHeightAndDoFluidPushing AVERAGES FluidState.getFlow
                        //   over every cell the bbox overlaps, scales by 0.014, and — for a Player, the
                        //   !instanceof branch — does NOT normalize. Two cells matter here:
                        //     (492,37,576) FALLING, full height, solid face adjacent -> getFlow takes the
                        //         falling branch (normalize().add(0,-6,0)) = (0,-0.98639,+0.16440)
                        //     (492,37,577) level-1 flowing (amount 7, own height 0.778), AIR above = (0,0,+1)
                        //   Centred in the first cell a prone bot samples only it: push (0,-0.01381,+0.00230).
                        //   Nudged 0.208 toward the second its bbox crosses the plane and samples BOTH: push
                        //   (0,-0.00691,+0.00815). So the opposing component GROWS as the bot falls behind and
                        //   SHRINKS as it closes — while the arrive servo's thrust shrinks faster still. Where
                        //   those curves cross is the attractor.
                        //
                        //   WHY THIS IS A TRANSCRIPTION. Seven synthetic geometries failed to reproduce it and
                        //   the reasons are all recorded below at the trial's start/goal block. The short
                        //   version: the push was never the hard part (the FIRST synthetic tile matched it to
                        //   six decimals) — the hard part is that the flagship move was PRONE and DIAGONAL,
                        //   and a diagonal only exists in a pocket at least two cells wide. Hand-designed
                        //   1-wide lanes made it unofferable. The real y=37 layer is a 2x2 pocket.
                        //
                        //   The harness bakes in NO fix and asserts NO mechanism — it reproduces and records.
        ,
        EXIT_FLOW_AWAY, // ExitWater with the current pushing the bot AWAY from the bank. The flagship's second
                        //   wedge (2026-08-31), transcribed — see EXITFLOW_MAP. The bot reached
                        //   (486,50,574) on a 33-waypoint plan, began ExitWater toward the bank at
                        //   (486,50,573), drifted +Z at ~0.02/tick with ZERO input, crossed the z=575 cell
                        //   plane, and its envelope — which tolerates only the source and destination columns
                        //   — failed. fail->hold then stopped the drive and the undriven bot fell 20 blocks.
                        //
                        //   WHY THERE IS NO INPUT TO RESIST IT. ExitWater's `rise` phase sets
                        //   setForward(0.0f) deliberately, on the stated grounds that pressing the bank wall
                        //   would stall the climb. Vanilla says otherwise, and says the opposite:
                        //   jumpInLiquid adds a flat (0, +0.04, 0) — pure Y, independent of horizontal input,
                        //   so forward CANNOT arrest a rise — while jumpOutOfFluid, called every tick of the
                        //   water travel branch, is GATED ON horizontalCollision and substitutes vy = 0.3.
                        //   Pressing into the bank is not what stalls the exit; it is the vanilla mechanism
                        //   that launches a swimmer out of water, and it is how a player leaves a pool. The
                        //   zero-forward therefore costs the move its 7.5x exit impulse AND leaves it with no
                        //   horizontal authority to hold its own cell.
                        //
                        //   The card asserts nothing about that. It reproduces and records.
        EXIT_FLOW_CROSS // ExitWater with the current ORTHOGONAL to the exit: a fed pool whose +Z face is a
                        //   lip over a void, so the flow runs +Z toward the drop, while the bank the bot must
                        //   climb is stepped up on -X. The sibling of EXIT_FLOW_AWAY, and the one a
                        //   disturbance-cancelling actuator is really aimed at: here the push is not merely
                        //   opposing progress, it is sliding the bot sideways out of a column whose identity
                        //   the phase gate is testing (floorEq), with no component along the exit at all.
                        //   Synthetic rather than transcribed — the flagship happened to hit the head-on
                        //   case, and the orthogonal one is a straightforward rotation of the same lip.
        ,
        WET_STEP_DOWN   // A SUBMERGED STEP-DOWN taken while AFLOAT — the 2026-08-31 flagship freeze at
                        //   (1855,45,1936), reduced to its mechanism (see buildWetStepDown). The bot floats
                        //   one cell above and one cell west of a drowned ledge; the cheapest edge is a plain
                        //   Descend onto it, and executing that Descend used to be an instant permanent fail.
                        //
                        //   WHY IT FAILED. Descend's validity envelope allowed the FROM column at exactly
                        //   fromFootY and gave the feet BAND only to the destination column. On land that
                        //   asymmetry costs nothing: the from floor is solid, the step-off keeps the bot
                        //   GROUNDED on the lip until its box clears (centre past the boundary + BODY_RADIUS),
                        //   so footX is already tx by the time it drops, and the drop itself is airborne —
                        //   exempt. AFLOAT both halves of that reasoning evaporate. There is no from floor to
                        //   hold the bot (the flagship logged fromFloorStandable=false — the "floor" was
                        //   falling water) and no airborne exemption either, because inWater() keeps the
                        //   envelope live on EVERY tick. drive() hands a wet tick to uprightSwimServo, which
                        //   servos depth at the TARGET cell, so the bot sinks toward toFootY inside its own
                        //   column while it paddles across. It crosses the Y plane long before the X one and
                        //   convicts itself: feet 46.186 -> 45.950 in four ticks (a COMMANDED sink, stance
                        //   int=-1.00) against x 1855.349 -> 1855.492, half a cell short of the boundary.
                        //   Not a knife-edge — in water the sink runs to a terminal ~0.225/tick against a
                        //   swim of ~0.04, so the race is lost every time.
                        //
                        //   WHY THIS SHAPE. THE DESTINATION IS DRY, and that is the whole card. Two earlier
                        //   cuts put the ledge under water and both passed identically with and WITHOUT the
                        //   fix, because no Descend was ever planned: submerged, the bot goes prone and
                        //   Descend.candidates refuses every non-STANDING node; seated at an open surface it
                        //   stayed upright but simply dived a cell and sprint-swam, because swimming still
                        //   reached the goal. An air destination closes both doors at once — no swim rung
                        //   enters an air cell — so the step down is the only exit whatever the pose. A dry
                        //   cell beside water needs a FALLING column (vanilla suppresses lateral spread while
                        //   a fluid can still descend), so this is built on SIDE_GAP_DRY's proven waterfall
                        //   frame with the pocket one cell lower, turning that card's Traverse into a Descend.
                        //   The bot is seated AFLOAT at plan time (armPrecondition) because the grounded
                        //   step-down is provably safe and reproduces nothing.
        ,
        POSE_SEED       // The START-POSE SEED bug — the 2026-09-01 flagship livelock at (1185,62,1297), a
                        //   replan START-STATE defect rather than a planner emitting impossible nodes. The bot
                        //   stands SUBMERGED on a drowned floor and must swim to a shelf whose surface its
                        //   standing eye clears.
                        //
                        //   WHAT IT PINS. currentStartMode() used to read `prone() ? MODE_PRONE : MODE_AUTO`
                        //   — ONE-WAY: the live pose could pin PRONE but never STANDING, so an UPRIGHT bot
                        //   handed the decision back to geometry, and MODE_AUTO answers PRONE whenever the
                        //   start cell is 2-deep water (BlockPathfinder: water(sy+1) && water(sy+2)). A
                        //   standing bot on a drowned floor therefore got a PRONE-seeded search, returning a
                        //   plan that opens on a prone-only rung (DiagonalSprintSwim/SprintSwim) and carries
                        //   NO StartSprintSwim, because it believes it is already prone.
                        //
                        //   WHY IT IS TERMINAL. Vanilla's Entity.setSwimming needs isUnderWater() — the
                        //   STANDING eye at feet+1.62. The DEEP end is submerged, so prone is enterable there;
                        //   the SHELF is not, and prone there is only SUSTAINABLE (staying prone needs merely
                        //   isSprinting() && isInWater()). A bot that reaches the shelf still upright can never
                        //   satisfy a prone-keyed node's `reached` — the flagship's +/-0.06 limit cycle across
                        //   1,959 ticks.
                        //
                        //   NO WORLD EDIT AND NO FALL NEEDED, despite the flagship arriving via one. That
                        //   replan was an ordinary window seam (cursor-advance 14->15, SEAM-PAUSE,
                        //   seam-consummate GATE OPEN), and the seed bug is not replan-specific — it is purely
                        //   a function of the start cell's geometry versus the bot's live pose, so the FIRST
                        //   search has it too. Standing the bot in 2-deep water reproduces it directly, with
                        //   no timing to arrange.
                        //
                        //   Sealed all-source pool: no flow, bit-stable. Unlike the ExitWater cards, this
                        //   defect has nothing to do with currents.
    }

    /** One water challenge: a kind + its tank dimensions, with start/goal geometry precomputed from its base. */
    private static final class Trial {
        final String name;
        final Kind kind;
        final int depth;            // water layers (surface at S, solid floor at S-depth)
        final int poolLen;          // pool length along +X (interior)
        final int baseX, baseZ;

        final int zc;               // centre-line Z
        final int approachX0;       // first approach-platform cell
        final int poolX0, poolX1;   // interior water span (X)
        final int yFloor;           // solid floor Y (= S - depth)

        double startX, startY, startZ;
        float startYaw;
        BlockPos goal;

        Trial(String name, Kind kind, int depth, int poolLen, int baseX, int baseZ) {
            this.name = name;
            this.kind = kind;
            this.depth = depth;
            this.poolLen = poolLen;
            this.baseX = baseX;
            this.baseZ = baseZ;
            this.zc = baseZ + 4;
            this.approachX0 = baseX + 1;
            this.poolX0 = approachX0 + 3;            // 3-wide approach, then the west wall at poolX0-1
            this.poolX1 = poolX0 + poolLen - 1;
            this.yFloor = S - depth;
            int centerX = (poolX0 + poolX1) / 2;
            this.startYaw = yaw(1, 0);               // every trial runs / faces +X

            if (kind == Kind.SUBMERGED_GAP || kind == Kind.GAP_NO_INIT) {
                // Special geometry (see buildGap): a solid block with a carved water channel at feet-level
                // yB = S-1. Start submerged in the init cell; goal on the dry bank two cells past the hole.
                int yB = S - 1;
                this.startX = baseX + 2 + 0.5;
                this.startY = yB;                    // feet in the init water cell (submerged when 2-deep)
                this.startZ = zc + 0.5;
                this.goal = new BlockPos(baseX + 8, yB, zc);
                return;
            }

            if (kind == Kind.GAP_1X1_ANGLE) {
                // 5-lane pool (built by buildAngleGap). Start at the surface, offset +2 lanes; the single 1x1
                // hole is in the CENTER lane one block below the surface — an angled + descending approach.
                this.startX = approachX0 + 1 + 0.5;
                this.startY = S + 1;
                this.startZ = zc + 2 + 0.5;
                this.goal = new BlockPos(poolX1 + 2, S + 1, zc);
                return;
            }

            if (kind == Kind.LIP_DOWN) {
                // Start standing DRY directly on the honey pool-lip (feet at S+1), buried in cobweb so it sits
                // at ~zero velocity. The goal is the pool BOTTOM of the nearest water column (adjacent to the
                // lip), so the planned first in-water move after the water-entry waypoint heads DOWN (a dive),
                // not laterally. This is the lip-stuck repro shape.
                this.startX = poolX0 - 1 + 0.5;      // directly on the lip block (poolX0-1), centre lane
                this.startY = S + 1;                 // feet on top of the honey lip
                this.startZ = zc + 0.5;
                this.goal = new BlockPos(poolX0, yFloor + 1, zc);
                return;
            }

            if (kind == Kind.SIDE_GAP_WET || kind == Kind.SIDE_GAP_DRY) {
                // Vertical shaft (see buildSideGap). Start submerged at the BOTTOM of the column so the approach
                // to the pocket is a genuine swim RISE — the direction the flagship failed in — and the goal is
                // the far end of the pocket, which is only reachable by leaving the water column sideways at
                // exactly the pocket's feet level. Nothing else in the tile is passable, so an off-by-one-cell
                // handoff cannot be walked off; the bot either exits at the right height or never exits.
                this.startX = baseX + 2 + 0.5;
                this.startY = SHAFT_BOTTOM_Y;
                this.startZ = zc + 0.5;
                this.goal = new BlockPos(baseX + 6, SIDE_GAP_Y, zc);
                return;
            }

            if (kind == Kind.SWIM_TURN) {
                // Custom submerged L-tunnel (see buildSwimTurn). Start submerged at the tunnel entry, facing +X,
                // so the bot is prone-sprint-swimming BEFORE it reaches the corner (this tests the CRUISE, not
                // the initiation). The +X leg is long (entry baseX+2 .. corner baseX+10 = 9 cells) to build full
                // cruise momentum; then a 90° turn to +Z runs to the goal at the end of the +Z leg. The impassable
                // up-bubble column sits at (baseX+11, zc) — the cell STRAIGHT AHEAD of the corner in +X.
                int xEntry = baseX + 2;
                this.startX = xEntry + 0.5;
                this.startY = yFloor + 1;            // feet in the bottom water layer → fully submerged
                this.startZ = zc + 0.5;
                int xTurn = baseX + 10;
                int zEnd = zc + 8;
                this.goal = new BlockPos(xTurn, yFloor + 1, zEnd);   // end of the +Z leg, submerged
                return;
            }

            if (kind == Kind.SWIM_MAZE || kind == Kind.SWIM_MAZE_PORTAL || kind == Kind.SWIM_MAZE_LAVA) {
                // Submerged serpentine (see buildMazeCore) — same frame for all three wall materials. Start
                // submerged at the WEST end of the first +X leg, facing +X, so the bot is already
                // prone-sprint-swimming before the first turn (this tests the CRUISE, not the initiation).
                // Three ~9-cell legs (boustrophedon: +X at z=zc, -X at z=zc+2, +X at z=zc+4) build real
                // momentum; each turn has a wall cell straight ahead (the overshoot cell). Goal at the EAST
                // end of leg 3, with a wall one cell past it.
                int xW = baseX + 2;                  // west channel end
                int xE = baseX + 10;                 // east channel end
                this.startX = xW + 0.5;
                this.startY = yFloor + 1;            // feet in the bottom water layer → fully submerged
                this.startZ = zc + 0.5;
                this.goal = new BlockPos(xE, yFloor + 1, zc + 4);   // end of leg 3 (+X), submerged
                return;
            }

            if (kind == Kind.DIAGONAL_CASCADE) {
                // Transcribed flagship site (see CASCADE_MAP / buildDiagonalCascade). Local (i,j) index the map's
                // X row and Z char; world x = baseX+1+i, world z = zc-3+j, world y = CASCADE_TOP_Y - k.
                //
                // THE BOT SWIMS UPSTREAM. Start at the FOOT of the watercourse (original (493,33,578)), goal
                // at its HEAD (original (489,44,575)). Direction is not incidental — it is the mechanism:
                //   * The flagship move was OPPOSED by the current. The bot travelled -Z while the push at
                //     (492,37,576) was +Z at 0.008151/tick, and thrust-cancelled-by-push is the whole defect.
                //     Routing downstream instead puts the current BEHIND the bot, where it helps.
                //   * Downstream also hands the planner a shortcut: measured 2026-08-31, a top-to-bottom goal
                //     produced `Fall, Fall, DiagonalDescend` — the bot dropped through the wedge row in free
                //     air (trace flags 0 0 0 0 0, not in water at all) and never swam a stroke. Going UP,
                //     falling is not on the table and every cell must be swum.
                // The head is seven cells above the wedge and clear of it in X and Z, so the block tier's
                // +/-1 goal tolerance cannot be satisfied anywhere near (492,37,576) and it stays an INTERIOR
                // waypoint on the way.
                //
                // SEVEN synthetic attempts failed before this, and the reasons are worth not re-deriving:
                //  (a) the course PASS gate is dist < 1.8, so a bot settling 0.68 short still scores PASS;
                //  (b) a flow-opposed cell at the LAST waypoint is forgiven by the +/-1 goal tolerance — the
                //      plan reported COMPLETE from the NEIGHBOURING cell and the bot never entered the flow;
                //  (c) an interior flow cell on a straight run is crossed at ~0.14 blocks/tick of cruise
                //      momentum and a 0.008/tick push never bites;
                //  (d) a purely VERTICAL rise passes even at 11 cells of continuous 0.0138/tick push, because
                //      the vertical channel gets holdDepth's jump/sink impulses;
                //  (e) hand-placed pools that do not meet the fall leave an air gap, splitting the water into
                //      disconnected bodies — no route is offered and the bot never moves;
                //  (f) capping a column with stone makes a one-block prone-only squeeze, which is the
                //      gapnoinit shape and is correctly refused;
                //  (g) and the one that actually mattered: a 1-WIDE lane cannot offer a diagonal at all, so
                //      DiagonalSprintSwim — the move that hung — was never on the table. The real y=37 layer
                //      is a 2x2 pocket, which is why this card is transcribed rather than designed.
                // START on the flagship's own departure cell, original (491,37,577), and run the bot the way
                // the flagship ran it. The wedge is then wp0 — which is exactly where the flagship stalled,
                // on wp0 of a 43-waypoint plan.
                //
                // DIRECTION IS A LOCAL AXIS QUESTION, not upstream-vs-downstream. The flagship move was
                // (491,37,577)->(492,37,576): +X and -Z, against a push that is purely +Z (0.008151/tick).
                // Only the -Z COMPONENT is opposed. Routing the bot to the course HEAD instead sends it -X,
                // so the planner never has reason to enter x492 and the diagonal is never offered — measured
                // 2026-08-31. The goal therefore sits EAST of the wedge, on the flagship's own heading.
                //
                // START on the flagship's own departure cell, original (491,37,577), PRONE — the pose is
                // supplied by armPrecondition() at the moment the goto is issued (owner-approved).
                //
                // PRONE IS MANDATORY AND UNREACHABLE HERE BY ANY GEOMETRY. DiagonalSprintSwim is the only
                // diagonal swim move and lives solely in the prone family, so no prone means no diagonal and
                // the card tests nothing. Entering prone needs setSwimming's isUnderWater() — a STANDING eye
                // at feet+1.62 below the surface — and this cell is level 1, own height 0.778, so the eye sits
                // at 38.62 against a surface at 37.778: nearly a block of head clear of the water. Measured
                // 2026-08-31: spawned here the bot wades and the planner prices Ascend+Traverse, swimming
                // nothing. The flagship bot was prone here only because it ARRIVED prone from deep water far
                // upstream (STAYING prone needs merely isSprinting() && isInWater()).
                //
                // Nor does the tile's one deep body help: the x489 falling column three cells west can enter
                // prone, but it is FALLING water, so a bot placed in it sank four blocks to the column floor
                // during the settle window and ended cut off from the wedge by the tile's dry lower band.
                // Shallow-near-the-wedge cannot enter prone; deep-enough-to-enter-prone sinks and is isolated.
                // A 6x13x7 box cannot reproduce a 2,700-block prone approach, so the pose is supplied.
                //
                // GOAL at original (494,37,576) — two cells EAST of the wedge along the flagship's heading,
                // so the +/-1 goal tolerance cannot be satisfied from the wedge cell and the wedge stays an
                // INTERIOR waypoint. The cheapest route is diagonal-then-east (2 moves); going around via the
                // cardinal (491,37,576) costs 3, so the planner should prefer the diagonal.
                this.startX = baseX + 1 + 2 + 0.5;               // original x491 — the flagship's own cell
                this.startY = CASCADE_TOP_Y - 8;                 // original y37 — the flagship's own row
                this.startZ = zc - 3 + 3 + 0.5;                  // original z577
                this.startYaw = yaw(1, 0);                       // face +X, the flagship's heading
                this.goal = new BlockPos(baseX + 1 + 5, CASCADE_TOP_Y - 8, zc - 3 + 2); // original (494,37,576)
                return;
            }

            if (kind == Kind.EXIT_FLOW_AWAY) {
                // Transcribed flagship ExitWater site (EXITFLOW_MAP). Local (i,j) index the map's X row and
                // Z char; world x = baseX+1+i, world z = zc-4+j, world y = EXITFLOW_TOP_Y - k.
                //
                // START on the bot's own cell, original (486,50,574) — a lip cell, with the bank one up and
                // one -Z at (486,50,573) and OPEN AIR at +Z. The current runs +Z, toward the drop.
                // GOAL three cells along the bank platform so the block tier's +/-1 tolerance cannot be
                // satisfied from the lip and the ExitWater must actually complete. The original bank is a
                // single cell wide, so buildExitFlowAway extends it with two added blocks (documented there).
                this.startX = baseX + 1 + 2 + 0.5;               // original x486
                this.startY = EXITFLOW_TOP_Y - 4;                // original y50 — the bot's own row
                this.startZ = zc - 4 + 4 + 0.5;                  // original z574
                this.startYaw = yaw(0, -1);                      // face the bank (-Z), the exit direction
                this.goal = new BlockPos(baseX + 1 + 4, EXITFLOW_TOP_Y - 3, zc - 4 + 3); // (488,51,573)
                return;
            }

            if (kind == Kind.EXIT_FLOW_CROSS) {
                // Synthetic sibling (see buildExitFlowCross): the same lip, rotated so the push is orthogonal
                // to the exit. Pool runs -Z to +Z with its lip at zc+1 over a void, so the flow is +Z; the
                // bank is stepped up on -X, so the bot must leave in -X while being slid in +Z.
                // Step-waterfall (see buildExitFlowCross). Start in the BORE on the mid staircase tread, feet
                // in its UPPER water cell: the cell below is water too, so Ascend's rule R1 (which refuses
                // without solid footing) declines and ExitWater is the move that gets planned. The cascade
                // runs DOWN the stair in +Z while the exit is sideways in -X — the push is orthogonal.
                this.startX = baseX + XFLOW_LANE + 0.5;
                this.startY = XFLOW_TOP_Y - XFLOW_START_STEP;    // the bore's upper water cell
                this.startZ = zc + XFLOW_START_STEP + 0.5;
                this.startYaw = yaw(-1, 0);                      // face the tread (-X), the exit direction
                // Goal two treads further down the -X side lane, so the +/-1 goal tolerance cannot be met
                // from the bore and the ExitWater has to actually complete.
                this.goal = new BlockPos(baseX + XFLOW_LANE - 1,
                                         XFLOW_TOP_Y - (XFLOW_START_STEP + 2) + 1,
                                         zc + XFLOW_START_STEP + 2);
                return;
            }

            if (kind == Kind.WET_STEP_DOWN) {
                // Waterfall shaft + a DRY pocket one cell down (see buildWetStepDown), on SIDE_GAP_DRY's frame.
                // Start AFLOAT in the falling column with the feet one cell above the pocket's stand, which
                // frames the first edge as exactly the flagship's Descend: from floor (sx, POCKET_Y+1) -> to
                // floor (sx+1, POCKET_Y), i.e. fromFootY = POCKET_Y+2, toFootY = POCKET_Y+1.
                //
                // Nothing is standable under the seat — the shaft is open all the way down to the drain basin —
                // so the bot is genuinely afloat and its depth servo does the sinking. The GROUNDED step-down
                // is provably safe (vanilla holds the box on the lip until it clears by BODY_RADIUS, by which
                // point the foot cell is already the destination's), so afloat is the precondition, and
                // armPrecondition re-applies the seat at plan time because the settle washes the bot down the
                // shaft into the basin.
                this.startX = baseX + 2 + 0.5;                   // the shaft column
                this.startY = WETSTEP_POCKET_Y + 2;              // feet one above the pocket's stand
                this.startZ = zc + 0.5;
                this.startYaw = yaw(1, 0);                       // face the pocket (+X), the step direction
                // Goal at the FAR end of the dry pocket, standing on its floor. Several cells past the step, so
                // the block tier's +/-1 goal tolerance cannot be met from the shaft and the Descend must
                // actually complete.
                this.goal = new BlockPos(baseX + 6, WETSTEP_POCKET_Y + 1, zc);
                return;
            }

            if (kind == Kind.POSE_SEED) {
                // START IN THE DRAIN HOLE (see buildPoseSeed). Standing on the hole floor the bot's two body
                // cells are BOTH swimmable water — so MODE_AUTO derives PRONE — while its standing eye sits
                // ABOVE the shallow channel surface, so vanilla will never let it ENTER prone. That
                // disagreement is permanent here, not a sinking transient, which is what the earlier cuts
                // could not stage.
                this.startX = baseX + 1 + 0.5;
                this.startY = POSESEED_Y + 1;                  // feet in the swim lane, on the P floor
                this.startZ = zc + 0.5;
                this.startYaw = yaw(1, 0);                     // face +X, up the channel
                // Goal on the DRY step-up past the source: the bot must leave the hole and travel the channel.
                this.goal = new BlockPos(baseX + 5, POSESEED_Y + 1, zc);
                return;
            }

            // Generic tank kinds.
            if (kind == Kind.RISE) {
                // Start submerged at the bottom of the shaft; climb out to the top far platform.
                this.startX = centerX + 0.5;
                this.startY = yFloor + 1;
                this.startZ = zc + 0.5;
                this.goal = new BlockPos(poolX1 + 2, S + 1, zc);
            } else {
                // Everyone else starts on the approach platform at the surface.
                this.startX = approachX0 + 1 + 0.5;
                this.startY = S + 1;
                this.startZ = zc + 0.5;
                if (kind == Kind.DIVE) {
                    // Goal at the bottom centre — dive to it.
                    this.goal = new BlockPos(centerX, yFloor + 1, zc);
                } else if (kind == Kind.SINK) {
                    // Goal at a FLOORLESS mid-water cell (3 below the surface, water still below it) — the bot
                    // must dive and HOLD depth against buoyancy with no floor to rest on.
                    this.goal = new BlockPos(centerX, S - 3, zc);
                } else {
                    // CROSS_SURFACE / CROSS_DEEP / BUBBLE_UP / BUBBLE_DOWN / KELP / FENCE: cross to the far exit
                    // platform. The BUBBLE trials put a full-height bubble column in the CENTRE lane (z=zc) — now
                    // that a bubble column is classified impassable, the only route across is AROUND it through a
                    // side lane (z=zc±1, ordinary water), so both bubble trials test ROUTING, not diving in.
                    this.goal = new BlockPos(poolX1 + 2, S + 1, zc);
                }
            }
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
        /** {@link Kind#POSE_SEED}: has the one forced mid-sink replan already fired this attempt? */
        boolean poseSeedReplanned;
        int navRetries;
        boolean overallDone;
        double closest;             // closest 3-D approach to the goal seen this trial (diagnostic)
        boolean everInWater;        // the bot has been in water at least once this trial (arms the eject guard)
        int ejectTicks;             // consecutive fully-out-of-water ticks (far from goal) since last in water
        double prevX, prevZ;
        boolean prevSwimming;
        String prevMove = "";
        int prevSegToX = Integer.MIN_VALUE, prevSegToY, prevSegToZ;
        /** Last plan reference already dumped (identity) — a new/replanned plan re-triggers the PLAN block. */
        com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan lastDumpedPlan;
        int passed, failed;

        Course() {
            buildTrialList();
        }

        void buildTrialList() {
            add("cross",       Kind.CROSS_SURFACE, 2, 6);
            add("crossdeep",   Kind.CROSS_DEEP,    4, 6);
            add("dive",        Kind.DIVE,          6, 3);
            add("sink",        Kind.SINK,          6, 3);
            add("rise",        Kind.RISE,          6, 3);
            add("gap",         Kind.SUBMERGED_GAP, 0, 0);
            add("gapnoinit",   Kind.GAP_NO_INIT,   0, 0);
            add("bubbleup",    Kind.BUBBLE_UP,     5, 3);
            add("bubbledown",  Kind.BUBBLE_DOWN,   5, 6);
            add("kelp",        Kind.KELP,          3, 6);
            add("fence",       Kind.FENCE,         3, 5);
            add("gap2x1",      Kind.GAP_2X1,       3, 6);
            add("gap1x1angle", Kind.GAP_1X1_ANGLE, 3, 6);
            add("lipice",      Kind.LIP_ICE,       2, 6);
            add("lipdown",     Kind.LIP_DOWN,      4, 6);
            add("swimturn",    Kind.SWIM_TURN,     4, 8);
            add("swimmaze",    Kind.SWIM_MAZE,     4, 8);
            add("sidegapwet",  Kind.SIDE_GAP_WET, 10, 8);
            add("sidegapdry",  Kind.SIDE_GAP_DRY, 10, 8);
            add("mazeportal",  Kind.SWIM_MAZE_PORTAL, 4, 8);
            add("mazelava",    Kind.SWIM_MAZE_LAVA,   4, 8);
            add("diagcascade", Kind.DIAGONAL_CASCADE, 6, 8);
            add("exitaway",    Kind.EXIT_FLOW_AWAY,   6, 8);
            add("exitcross",   Kind.EXIT_FLOW_CROSS,  6, 8);
            add("wetstep",     Kind.WET_STEP_DOWN,   10, 8);
            add("poseseed",    Kind.POSE_SEED,        6, 8);
        }

        void add(String name, Kind kind, int depth, int poolLen) {
            int i = trials.size();
            int row = i / COLS;
            int col = i % COLS;
            if ((row & 1) == 1) col = COLS - 1 - col; // snake
            int bx = BASE_X + col * STRIDE;
            int bz = BASE_Z + row * STRIDE;
            trials.add(new Trial(name, kind, depth, poolLen, bx, bz));
        }

        void start(MinecraftServer server) {
            this.server = server;
            if (Boolean.getBoolean("orebit.swim.debug")) {
                Debug.ENABLED = true;
                Debug.VERBOSE = true;
            }
            try {
                this.level = server.overworld();
                Trial first = trials.get(0);
                owner = new FakePlayerEntity(server, level, new GameProfile(
                        UUID.nameUUIDFromBytes("OrebitSwim:owner".getBytes(StandardCharsets.UTF_8)),
                        "Swim"));
                owner.setPos(first.startX, S + 1, first.startZ);
                BotManager.spawnBotFor(owner);
                bot = BotManager.botFor(owner);
                if (bot == null) {
                    finish("bot never spawned");
                    return;
                }
                trace = Files.newBufferedWriter(ConfigDir.serverDir(server).resolve(TRACE_FILE),
                        StandardCharsets.UTF_8);
                trace.write("Orebit swim course trace  (T <trial> <tick> x y z | vy spd | grnd inW subm swim spr | move)\n");
                trace.write("legend: grnd=onGround inW=inWater subm=isUnderWater swim=prone Pose.SWIMMING spr=sprinting\n\n");
                OrebitCommon.LOGGER.info("[Orebit/swim] course ready; {} trials", trials.size());
                enter(0);
            } catch (Throwable t) {
                OrebitCommon.LOGGER.error("[Orebit/swim] setup threw", t);
                finish("setup threw " + t.getClass().getSimpleName());
            }
        }

        /**
         * Arm a trial's ENTRY PRECONDITION at the instant the goto is issued. No-op for every card but
         * {@link Kind#DIAGONAL_CASCADE} (owner-approved 2026-08-31: "forcing the precondition is fine").
         *
         * <p><b>What it forces and why.</b> The flagship move was a {@code DiagonalSprintSwim}, and that is
         * the ONLY diagonal swim move — it exists solely in the PRONE family, so without prone the diagonal
         * is unofferable and the card cannot test the thing it exists for. But prone cannot be established at
         * the wedge: {@code Entity.setSwimming} needs {@code isUnderWater()}, a STANDING eye at feet+1.62
         * below the surface, and the water there is level 1 (own height 0.778) — nearly a full block of head
         * out of the water. The flagship bot was prone there only because it ARRIVED prone, carrying the pose
         * from deep water hundreds of blocks upstream (vanilla's asymmetry: STAYING prone needs merely
         * {@code isSprinting() && isInWater()}). A 6x13x7 tile cannot reproduce a 2,700-block approach, so the
         * pose is supplied directly. Prone is the wedge's PRECONDITION, not the defect under test.
         *
         * <p><b>Why it also re-seats position.</b> The start cell has WATER beneath it, not stone, so across
         * the settle window the bot sinks out of it — measured 2026-08-31, a start in the deep column sank
         * four blocks to the column floor and left the goal unreachable. Re-seating at the moment planning
         * begins makes the entry state independent of whatever the settle did.
         *
         * <p>Deliberately NOT re-applied per tick: the card must be free to lose the pose if the bot's own
         * behaviour loses it. Only the ENTRY state is supplied.
         */
        void armPrecondition(Trial tr) {
            // The two ExitWater cards need only the SEAT, not the pose: the flagship bot was upright
            // (pose=STANDING) when its ExitWater failed. But they need the seat badly — both sit on a lip
            // with a current running over it, so across the 600-tick settle the current simply carries the
            // bot off the edge before the goto is ever issued. Measured 2026-08-31: exitaway fell to
            // (37,149,125) and planned from there; exitcross fell six blocks down its own lip. Re-seating at
            // plan time is what makes the entry state the card's, not the settle's.
            //
            // WET_STEP_DOWN joins them for the same reason and needs nothing else: the flagship bot was
            // upright (pose=STANDING) and merely AFLOAT, and afloat is precisely what the settle destroys —
            // there is five cells of open water under the seat, so the bot sinks to the tank floor and would
            // plan the GROUNDED step-down, which is provably safe and reproduces nothing.
            // POSE_SEED needs the seat for the same reason, and the drift is the card's whole precondition
            // failing: the start's HEAD cell is shallow ladder water whose southern neighbour (the wade's head)
            // is AIR — zero fluid height — so getFlow points -Z and walks the bot into the wade across the
            // settle. At the wade the head cell is air, the column is 1-deep, and MODE_AUTO derives STANDING
            // CORRECTLY, so the card silently disarms. Measured: the pre-fix build searched from
            // ROOT (31,156,143) mode=0 and PASSED. Re-seating at plan time makes the first search run from the
            // 2-deep start cell the card is built around, which is the only cell where MODE_AUTO is wrong.
            if (tr.kind == Kind.EXIT_FLOW_AWAY || tr.kind == Kind.EXIT_FLOW_CROSS
                    || tr.kind == Kind.WET_STEP_DOWN || tr.kind == Kind.POSE_SEED) {
                bot.setPos(tr.startX, tr.startY, tr.startZ);
                bot.setDeltaMovement(Vec3.ZERO);
                return;
            }
            if (tr.kind != Kind.DIAGONAL_CASCADE) return;
            bot.setPos(tr.startX, tr.startY, tr.startZ);
            bot.setDeltaMovement(Vec3.ZERO);
            bot.setSprinting(true);
            bot.setSwimming(true);
        }

        void enter(int i) {
            index = i;
            Trial tr = trials.get(i);
            buildTile(tr);
            bot.reviveIfDead();
            bot.setHealth(bot.getMaxHealth());
            bot.clearFire();
            // A mazeportal wall clip left the bot in the END last trial — setPos below is same-level only, so
            // bring it back through the cross-dimension seam first (platform/BotTeleport, both era flavors).
            if (Worlds.of(bot) != level) {
                BotTeleport.to(bot, level, tr.startX, tr.startY, tr.startZ, tr.startYaw, 0f);
            }
            bot.setMode(AllyBotEntity.Mode.STAY);
            bot.setPos(tr.startX, tr.startY, tr.startZ);
            bot.setDeltaMovement(Vec3.ZERO);
            bot.setYRot(tr.startYaw);
            bot.setYHeadRot(tr.startYaw);
            settling = true;
            settleTicks = 0;
            attemptTicks = 0;
            poseSeedReplanned = false;
            navRetries = 0;
            closest = Double.MAX_VALUE;
            everInWater = false;
            ejectTicks = 0;
            prevX = tr.startX;
            prevZ = tr.startZ;
            prevSwimming = false;
            prevMove = "";
            prevSegToX = Integer.MIN_VALUE;
            lastDumpedPlan = null;
            try {
                trace.write(String.format(Locale.ROOT,
                        "== %s : kind=%s depth=%d start=(%.1f,%.1f,%.1f) goal=(%d,%d,%d)\n",
                        tr.name, tr.kind, tr.depth, tr.startX, tr.startY, tr.startZ,
                        tr.goal.getX(), tr.goal.getY(), tr.goal.getZ()));
            } catch (IOException ignored) { }
        }

        void tick(ServerLevel lvl) {
            if (overallDone || bot == null || server == null || lvl != level) {
                return;
            }
            Trial tr = trials.get(index);

            if (settling) {
                boolean fluidDerived = tr.kind == Kind.DIAGONAL_CASCADE
                                    || tr.kind == Kind.EXIT_FLOW_AWAY
                                    || tr.kind == Kind.EXIT_FLOW_CROSS
                                    || tr.kind == Kind.POSE_SEED;
                int target = fluidDerived ? CASCADE_SETTLE_TICKS
                           : index == 0 ? WARMUP_TICKS
                           : SETTLE_TICKS;
                if (++settleTicks < target) return;
                settling = false;
                armPrecondition(tr);
                bot.goTo(tr.goal);
                return;
            }

            attemptTicks++;
            trace(tr);

            // POSE_SEED: FORCE THE REPLAN AT THE CONVICTED INSTANT (owner ruling 2026-09-01 — "it was truly a
            // replan that broke things"). The seed defect needs a search that runs while the bot is upright
            // and CANNOT enter prone, and that is a transient: only while sinking out of the fall is the
            // standing eye (y+1.62) still above the P+2.889 surface. Once the bot settles onto the deep floor
            // it is submerged, prone becomes enterable, and a prone-seeded plan is honestly executable — which
            // is exactly why the at-rest cut of this card passed pre-fix.
            //
            // The window is y in (P+1.27, P+2.0): feet cell P+1 (so the start floor is P, whose two body cells
            // are water and therefore read 2-deep -> MODE_AUTO derives PRONE), and high enough in it that the
            // eye is still dry. Re-issuing comeTo runs a fresh search from exactly that state. Fires ONCE.
            if (tr.kind == Kind.POSE_SEED && !poseSeedReplanned && bot.isInWater()) {
                final double y = bot.getY();
                if (y >= POSESEED_Y + 0.8 && y < POSESEED_Y + 2.0) {
                    poseSeedReplanned = true;
                    bot.goTo(tr.goal);
                }
            }

            // DIMENSION TRIPWIRE (all trials — no card legitimately changes dimension): an end-portal wall
            // teleports on CONTACT (Portal transition time 0, javap-verified), so on the mazeportal card a
            // box-clip of a wall cell moves the bot to the End the same tick. Checked FIRST — every later
            // read (distance, water state) is meaningless about a bot in another dimension. enter() recovers
            // the bot cross-dimension for the next trial.
            if (Worlds.of(bot) != level) {
                record(tr, "FAIL", "teleported out of the course dimension (clipped a portal wall)");
                return;
            }

            // BURN TRIPWIRE (mazelava): the lava blanket is unreachable from the channel — the ONLY way to
            // touch it is a wall-column clip conveying the bot up between the gate walls. Any health loss is
            // therefore the clip verdict, long before the burn would kill. Card-gated: bubbledown DESIGNS
            // magma damage in (see the properties header), so a course-wide health oracle would convict it.
            if (tr.kind == Kind.SWIM_MAZE_LAVA && bot.getHealth() < bot.getMaxHealth() - 1.0e-3f) {
                // Mechanism-neutral on purpose: the lava is reachable two ways — a wall-column clip conveying
                // the bot up, or the PLANNED RideBubbleColumn ride whose surface launch crosses into the
                // blanket (the current red: the planner prices no hazard on the launch corridor). Either way,
                // touching the ceiling is the failure; the trace names which mechanism.
                record(tr, "FAIL", "burned (reached the lava ceiling)");
                return;
            }

            if (!bot.isAlive()) {
                record(tr, "FAIL", "died");
                return;
            }
            double dx = bot.getX() - (tr.goal.getX() + 0.5);
            double dy = bot.getY() - tr.goal.getY();
            double dz = bot.getZ() - (tr.goal.getZ() + 0.5);
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < closest) closest = dist;

            // EJECTION GUARD: the bot loses the prone swim pose by fully leaving the water mid-route (a bubble
            // column shoots it out). Only armed once the bot has actually been in water (so a dry-start trial
            // like lipdown doesn't false-fire), debounced over EJECT_CONSECUTIVE_TICKS (so a 1-tick surface bob
            // doesn't trip it), and gated on dist > EJECT_NEAR_GOAL (so exiting onto a bank AT the goal is a PASS).
            //
            // A tick steered by RideBubbleColumn is EXEMPT (2026-08-15): riding an open-sky surface column
            // LAUNCHES the rider ~1.7 blocks above the water for ~10-15 airborne ticks — vanilla physics, and
            // the move's own documented contract ("strong enough to eject the rider above the surface"). The
            // guard predates that move ever being planned mid-route; convicting the one move whose PLAN includes
            // an airborne window turns a correct ride into a FAIL (swimmaze died at z=103.99, one tick of arc
            // from the exit water). The exemption window is exactly the ride: lastSteerMove stays
            // RideBubbleColumn until its reached() fires, which requires the bot settled back IN water (or
            // grounded). Every cruise move remains fully guarded — a drift-clip into a wall column mid-
            // SprintSwim still convicts, which is this course's whole lethality mechanism.
            // POSE_SEED is exempt for the same reason RideBubbleColumn is: leaving the water IS the plan, not
            // a failure. Its whole post-fix route is to climb out onto the bank and walk the dry corridor
            // around the prone-only tunnel, so a guard reading "left water mid-route" as lost-prone convicts
            // the very behaviour the card exists to demonstrate. Measured: the fixed build planned
            // Ascend + 5x Traverse + Swim, executed the Ascend correctly, and was failed 13 ticks in for being
            // dry. Every genuinely swim-borne card stays fully guarded.
            boolean plannedLaunch = "RideBubbleColumn".equals(bot.lastSteerMove)
                                 || tr.kind == Kind.POSE_SEED;
            if (bot.isInWater()) {
                everInWater = true;
                ejectTicks = 0;
            } else if (everInWater && !plannedLaunch) {
                ejectTicks++;
                if (ejectTicks >= EJECT_CONSECUTIVE_TICKS && dist > EJECT_NEAR_GOAL) {
                    record(tr, "FAIL", "ejected (left water mid-route, lost prone)");
                    return;
                }
            }

            // PASS: the driver reverted to STAY (comeTo drops to STAY only on TRUE arrival — a nav give-up
            // holds in COME), and the bot is genuinely near the goal cell.
            if (bot.mode() == AllyBotEntity.Mode.STAY && dist < 1.8) {
                record(tr, "PASS", "reached goal");
                return;
            }
            if (bot.navigator().navGaveUp()) {
                // GAP_NO_INIT is a NEGATIVE control — a clean nav-give-up there is the CORRECT outcome.
                if (tr.kind == Kind.GAP_NO_INIT) {
                    record(tr, "PASS", "nav correctly refused (no 2-deep to initiate)");
                    return;
                }
                // Otherwise: a give-up right after a teleport can just be nav-not-yet-built; retry a few times.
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

        void trace(Trial tr) {
            double x = bot.getX(), y = bot.getY(), z = bot.getZ();
            double spd = Math.sqrt((x - prevX) * (x - prevX) + (z - prevZ) * (z - prevZ));
            Vec3 v = bot.getDeltaMovement();
            boolean grnd = EntityState.onGround(bot);
            boolean inW = bot.isInWater();
            boolean subm = bot.isUnderWater();
            boolean swim = bot.isSwimming();
            boolean spr = bot.isSprinting();
            String move = bot.lastSteerMove;
            try {
                BotNavigator nav = bot.navigator();
                com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan plan = nav.currentPlan();
                if (plan != null && plan != lastDumpedPlan) {
                    trace.write(String.format(Locale.ROOT, "PLAN %s size=%d\n", tr.name, plan.size()));
                    for (int j = 0; j < plan.size(); j++) {
                        BlockPos wp = plan.waypoint(j);
                        trace.write(String.format(Locale.ROOT, "  P %d %d %d %d %s\n",
                                j, wp.getX(), wp.getY(), wp.getZ(),
                                plan.movement(j).getClass().getSimpleName()));
                    }
                    lastDumpedPlan = plan;
                }
                boolean segChanged = nav.segToX() != prevSegToX || nav.segToY() != prevSegToY
                        || nav.segToZ() != prevSegToZ;
                if (!move.equals(prevMove) || segChanged) {
                    // Log on EVERY waypoint advance (segment change), not just move-name change, and include
                    // the waypoint index + the bot's actual position so overshoot past an in-place pose-flip
                    // waypoint (StartSprintSwim / Surface) is measurable.
                    trace.write(String.format(Locale.ROOT,
                            "  WP i=%d/%d %s seg=(%d,%d,%d)->(%d,%d,%d) bot=(%.2f,%.2f,%.2f)\n",
                            nav.waypointIndex(), nav.pathSize(), move,
                            nav.segFromX(), nav.segFromY(), nav.segFromZ(),
                            nav.segToX(), nav.segToY(), nav.segToZ(), x, y, z));
                    prevMove = move;
                    prevSegToX = nav.segToX(); prevSegToY = nav.segToY(); prevSegToZ = nav.segToZ();
                }
                if (swim != prevSwimming) {
                    trace.write(String.format(Locale.ROOT, "  POSE %s at y=%.3f vy=%.3f inW=%d subm=%d spr=%d\n",
                            swim ? "STAND->PRONE" : "PRONE->STAND", y, v.y, inW ? 1 : 0, subm ? 1 : 0, spr ? 1 : 0));
                }
                trace.write(String.format(Locale.ROOT,
                        "T %-12s %3d  %.3f %.3f %.3f | %.4f %.4f | %d %d %d %d %d | %s | drive=%s wp=%d/%d fwd=%.2f"
                                + " | lava=%d fire=%d inv=%d hp=%.1f\n",
                        tr.name, attemptTicks, x, y, z, v.y, spd,
                        grnd ? 1 : 0, inW ? 1 : 0, subm ? 1 : 0, swim ? 1 : 0, spr ? 1 : 0, move,
                        nav.driveState(), nav.waypointIndex(), nav.pathSize(), bot.zza,
                        // Mortality probe (2026-08-16, the lava-immunity dig): what the GAME thinks — is the
                        // bot in lava, is it on fire, is the abilities-level shield up, and the live health.
                        // These four disambiguate "effects chain dead" (lava=1, fire=0) from "damage blocked"
                        // (fire>0 or lava=1 with inv=1) from "never actually touched lava" (lava=0 throughout).
                        bot.isInLava() ? 1 : 0, bot.getRemainingFireTicks(),
                        bot.getAbilities().invulnerable ? 1 : 0, bot.getHealth()));
                // GEO: vanilla ground-truth Y-indexing probe (additive; DIAGNOSTIC ONLY — no behavior change).
                // Only the three named trials, to keep the trace compact. Logs bot.getY() vs the REAL AABB
                // extent vs the REAL world block states straddling the hitbox, plus footY and the waypoint Y —
                // so a Y off-by-one between our computed model and vanilla ground truth is directly readable.
                if (tr.name.equals("gap1x1angle") || tr.name.equals("crossdeep") || tr.name.equals("dive")) {
                    net.minecraft.world.phys.AABB bb = bot.getBoundingBox();
                    BlockPos foot = bot.blockPosition();
                    int footX = foot.getX(), footZ = foot.getZ();
                    int y0 = (int) Math.floor(bb.minY) - 1;
                    int y1 = (int) Math.floor(bb.maxY) + 1;
                    StringBuilder cells = new StringBuilder();
                    for (int wy = y0; wy <= y1; wy++) {
                        BlockPos cp = new BlockPos(footX, wy, footZ);
                        BlockState cs = level.getBlockState(cp);
                        char c;
                        if (cs.getFluidState().is(FluidTags.WATER)) c = 'W';
                        else if (!cs.getCollisionShape(level, cp).isEmpty()) c = 'S';
                        else c = 'A';
                        cells.append('Y').append(wy).append('=').append(c).append(' ');
                    }
                    trace.write(String.format(Locale.ROOT,
                            "GEO %s %d byY=%.3f aabb=[%.3f,%.3f] footY=%d wpY=%d cells{%s} inW=%d subm=%d swim=%d\n",
                            tr.name, attemptTicks, y, bb.minY, bb.maxY, foot.getY(), nav.segToY(),
                            cells.toString().trim(), inW ? 1 : 0, subm ? 1 : 0, swim ? 1 : 0));
                }
            } catch (IOException ignored) { }
            prevSwimming = swim;
            prevX = x;
            prevZ = z;
        }

        void record(Trial tr, String result, String reason) {
            results.add(String.format(Locale.ROOT,
                    "%s = %s (%s) closest=%.2f ticks=%d finalPos=(%.1f,%.1f,%.1f) inWater=%b swimming=%b lastMove=%s",
                    tr.name, result, reason, closest, attemptTicks,
                    bot.getX(), bot.getY(), bot.getZ(), bot.isInWater(), bot.isSwimming(), bot.lastSteerMove));
            if (result.equals("PASS")) passed++; else failed++;
            OrebitCommon.LOGGER.info("[Orebit/swim] {} -> {} ({}) closest={} ticks={} finalY={}",
                    tr.name, result, reason, String.format(Locale.ROOT, "%.2f", closest),
                    attemptTicks, String.format(Locale.ROOT, "%.2f", bot.getY()));
            try { trace.write("  RESULT " + result + " (" + reason + ")\n\n"); } catch (IOException ignored) { }
            if (index + 1 < trials.size()) {
                enter(index + 1);
            } else {
                finish("all trials complete");
            }
        }

        // ---- tile construction ---------------------------------------------------------------------------

        void buildTile(Trial tr) {
            if (tr.kind == Kind.SUBMERGED_GAP) { buildGap(tr, true); return; }
            if (tr.kind == Kind.GAP_NO_INIT)   { buildGap(tr, false); return; }
            if (tr.kind == Kind.GAP_1X1_ANGLE) { buildAngleGap(tr); return; }
            if (tr.kind == Kind.SWIM_TURN)     { buildSwimTurn(tr); return; }
            if (tr.kind == Kind.SWIM_MAZE)     { buildSwimMaze(tr); return; }
            if (tr.kind == Kind.SWIM_MAZE_PORTAL) { buildMazePortal(tr); return; }
            if (tr.kind == Kind.SWIM_MAZE_LAVA)   { buildMazeLava(tr); return; }
            if (tr.kind == Kind.DIAGONAL_CASCADE) { buildDiagonalCascade(tr); return; }
            if (tr.kind == Kind.EXIT_FLOW_AWAY)   { buildExitFlowAway(tr); return; }
            if (tr.kind == Kind.EXIT_FLOW_CROSS)  { buildExitFlowCross(tr); return; }
            if (tr.kind == Kind.WET_STEP_DOWN)    { buildWetStepDown(tr); return; }
            if (tr.kind == Kind.POSE_SEED)        { buildPoseSeed(tr); return; }
            if (tr.kind == Kind.SIDE_GAP_WET)  { buildSideGap(tr, false); return; }
            if (tr.kind == Kind.SIDE_GAP_DRY)  { buildSideGap(tr, true); return; }
            buildTank(tr);
            switch (tr.kind) {
                case BUBBLE_UP:   floorFeature(tr, SOUL_SAND); break; // upward bubble column in the shaft
                case BUBBLE_DOWN: floorFeature(tr, MAGMA);     break; // downward column mid-crossing
                case KELP:        fillLane(tr, KELP);          break; // swap the centre water lane for kelp
                case FENCE:       fenceWall(tr);               break; // block the centre lane with a fence wall
                case GAP_2X1:     gap2x1Wall(tr);              break; // over-height wall, 2-tall center gap
                case LIP_ICE:     iceLip(tr);                  break; // ice on the step-off lip block
                case LIP_DOWN:    honeyLip(tr);                break; // honey lip + cobweb body cells (≈0 vel)
                default: break;
            }
        }

        /** A fully-walled stone tank (solid shell, open top) filled with water sources, plus dry approach and
         *  exit platforms at the surface level S. Contained on all four horizontal sides + the floor, so the
         *  water is stable (every interior cell is a source with only air ABOVE it). */
        void buildTank(Trial tr) {
            int wx0 = tr.poolX0 - 1, wx1 = tr.poolX1 + 1;   // west/east walls
            int wz0 = tr.zc - 2, wz1 = tr.zc + 2;           // ±z walls
            for (int x = wx0; x <= wx1; x++) {
                for (int z = wz0; z <= wz1; z++) {
                    set(x, tr.yFloor, z, STONE);            // floor slab
                    boolean perimeter = (x == wx0 || x == wx1 || z == wz0 || z == wz1);
                    if (perimeter) {
                        // N/S walls rise to S+2 (an UNWALKABLE rim — no dry bypass around the pool); the E/W center
                        // lips stay at S so the bot can still step in at the west and climb out at the east. This is
                        // what forces the only approach->exit route to go THROUGH the water.
                        int wallTop = (z == wz0 || z == wz1) ? S + 2 : S;
                        for (int y = tr.yFloor + 1; y <= wallTop; y++) set(x, y, z, STONE);
                    }
                }
            }
            for (int x = tr.poolX0; x <= tr.poolX1; x++) {  // interior water
                for (int z = tr.zc - 1; z <= tr.zc + 1; z++) {
                    for (int y = tr.yFloor + 1; y <= S; y++) set(x, y, z, WATER);
                }
            }
            for (int x = tr.approachX0; x <= tr.poolX0 - 1; x++) {   // approach platform (layer at S)
                for (int z = tr.zc - 1; z <= tr.zc + 1; z++) set(x, S, z, STONE);
            }
            for (int x = tr.poolX1 + 1; x <= tr.poolX1 + 4; x++) {   // exit platform (layer at S)
                for (int z = tr.zc - 1; z <= tr.zc + 1; z++) set(x, S, z, STONE);
            }
        }

        /**
         * {@link Kind#WET_STEP_DOWN}: a sealed tank whose EAST half is a stone pedestal drowned under a
         * body-height corridor, so the only route east is a one-block step DOWN taken while afloat.
         *
         * <p><b>Layout</b> — {@link #buildSideGap}'s dry frame with the pocket dropped one cell
         * ({@code P = }{@link #WETSTEP_POCKET_Y}):
         * <pre>
         *   y            shaft (sx = baseX+2)        pocket (baseX+3 .. baseX+7)
         *   SHAFT_TOP_Y  WATER  (the only source)    stone
         *   ...          falling water               stone
         *   P+3          falling water               AIR   \  Descend's step-off head cell
         *   P+2          falling water  &lt;- SEAT      AIR    |  the landing head
         *   P+1          falling water               AIR   /   the landing STAND
         *   P            falling water               STONE  &lt;- the pocket floor (dest floor)
         *   ...          falling water               stone
         *   SHAFT_BOTTOM falling water               stone
         *   -1           the drain basin (one open layer, so the column never backs up)
         * </pre>
         * The seat is the shaft at feet {@code P+2}, so the plan's first edge is the flagship's: from floor
         * {@code (sx, P+1)} to floor {@code (sx+1, P)} — one over, one down, {@code fromFootY = P+2},
         * {@code toFootY = P+1}.
         *
         * <p><b>Three open cells, not two.</b> {@link #buildSideGap}'s pocket is 2 tall because its exit is a
         * flat Traverse. A Descend crosses at the START height, so its transit is {@code (nx, fy..fy+2)} =
         * {@code P+1..P+3} and the pocket needs a third cell — otherwise the move folds a BREAK on its own
         * step-off head cell and the card measures mining. This matches the flagship, where the destination
         * column (1856, 45..47, 1936) was three cells of plain air over dirt.
         *
         * <p><b>Why a waterfall and not a tank.</b> The destination has to be DRY (see
         * {@link #WETSTEP_POCKET_Y}), and a dry cell beside water only survives under a FALLING column —
         * vanilla suppresses lateral spread while a fluid can still descend, which is exactly why
         * {@code (154,-7,103)} held water while {@code (155,-7,103)} read {@code fl0.000} on the flagship. The
         * shaft stays open to the drain basin so it never backs up and never spreads into the pocket.
         */
        void buildWetStepDown(Trial tr) {
            final int x0 = tr.baseX + 1, x1 = tr.baseX + 8;
            final int z0 = tr.zc - 2, z1 = tr.zc + 2;
            final int yBase = SHAFT_BOTTOM_Y - 2;    // solid floor under the basin
            final int sx = tr.baseX + 2;             // the shaft column
            final int zc = tr.zc;
            final int P = WETSTEP_POCKET_Y;          // the pocket's FLOOR BLOCK

            // One solid block; the shaft, pocket and basin are carved out of it.
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    for (int y = yBase; y <= S + 1; y++) set(x, y, z, STONE);
                }
            }
            // The vertical shaft: carved open, with a single source at the top so vanilla runs it as a FALLING
            // column (a sealed source-filled shaft would flood the pocket).
            for (int y = SHAFT_BOTTOM_Y; y <= SHAFT_TOP_Y; y++) set(sx, y, zc, AIR);
            set(sx, SHAFT_TOP_Y, zc, WATER);
            // Drain basin: one open layer under the shaft so the fall never backs up to pocket level.
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) set(x, SHAFT_BOTTOM_Y - 1, z, AIR);
            }
            // The DRY pocket: 3 open cells (stand, head, step-off head) on a stone floor at P, which is the
            // surrounding stone left untouched.
            for (int x = sx + 1; x <= tr.baseX + 7; x++) {
                for (int dy = 1; dy <= 3; dy++) set(x, P + dy, zc, AIR);
            }
        }

        /**
         * {@link Kind#POSE_SEED}: a sealed two-level pool — a DEEP bay whose floor is drowned under two water
         * cells, and a SHELF one block higher under a single cell, with the surface flat across both.
         *
         * <pre>
         *   y            deep bay (bx+1 .. bx+5)        shelf (bx+6 .. bx+10)
         *   P+3 .. S     air                            air
         *   P+2          WATER                          WATER   &lt;- the shelf's body cell; surface top = P+3
         *   P+1          WATER  &lt;- the bot's feet       stone   &lt;- the shelf floor
         *   P            stone (deep floor)             stone
         * </pre>
         *
         * <b>The card is the submersion arithmetic</b> (see {@link #POSESEED_Y}). Standing on the deep floor
         * the eye is at {@code P+2.62}, under the {@code P+3.0} surface — submerged, so the start cell reads
         * 2-deep and {@code MODE_AUTO} derives {@code MODE_PRONE}. Standing on the shelf the eye is at
         * {@code P+3.62}, ABOVE the surface — so {@code Entity.setSwimming} refuses and prone can never be
         * entered there, even though a bot that ARRIVED prone could hold it (staying prone needs only
         * {@code isSprinting() && isInWater()}).
         *
         * <p>So a PRONE-seeded plan routes an upright bot onto a shelf where its prone-keyed rung is
         * permanently unsatisfiable, while a STANDING-seeded plan either swims upright or spends an explicit
         * {@code StartSprintSwim} while still in the deep end — the honest model.
         *
         * <p><b>All sources, fully sealed</b>: every interior water cell has solid or water on all four sides
         * and air only above, so nothing flows. This defect is about the search's start state, not a
         * disturbance — the current belongs to the ExitWater cards and would only add noise here.
         */
        void buildPoseSeed(Trial tr) {
            final int zc = tr.zc;
            final int P  = POSESEED_Y;              // lane FLOOR; the bot's feet sit at P+1
            final int sx = tr.baseX + 1;            // start column
            final int t0 = tr.baseX + 2, t1 = tr.baseX + 4;   // the prone-only tunnel
            final int gx = tr.baseX + 5;            // goal column

            // THE LADDER RUNS NORTH, THE DETOUR RUNS SOUTH — and that split is the point (2026-09-01).
            // When both shared the +Z side, the start AND its only open neighbour were each 2-DEEP water
            // columns (lane water at the feet, ladder water in the head), and the block search returned
            // `2 nodes -> FAIL-exhausted` from a step the world dump shows wide open. Compressing the detour
            // from zc+4 to zc+2 changed nothing, which ruled out nav-grid build radius and left "a standing
            // Traverse will not step into a 2-deep column" as the live explanation. So the feeder keeps the
            // +Z side (its cells may be 2-deep, nothing walks them) and the walking route takes -Z, where the
            // head cells are AIR and every step is an ordinary 1-deep wade.
            final int wadeZ = zc - 1;               // 1-deep wade, air overhead
            final int bankZ = zc - 2;               // dry bank + raised corridor
            final int srcZ  = zc + 4;               // the feeder source, far side

            for (int x = tr.baseX; x <= tr.baseX + 7; x++) {
                for (int z = zc - 3; z <= zc + 5; z++) {
                    for (int y = P - 1; y <= P + 8; y++) set(x, y, z, STONE);
                }
            }
            // THE LANE (z = zc): start -> tunnel -> goal, feet P+1 over a stone floor at P.
            for (int x = sx; x <= gx; x++) {
                for (int y = P + 1; y <= P + 8; y++) set(x, y, zc, AIR);
                set(x, P + 1, zc, WATER);
            }
            // THE TUNNEL: capped full height, so only P+1 is passable — 1.8 standing cannot fit, 0.6 prone can.
            // Three cells, and therefore the CHEAP route a prone-seeded search will prefer.
            for (int x = t0; x <= t1; x++) {
                for (int y = P + 2; y <= P + 8; y++) set(x, y, zc, STONE);
            }
            // THE WADE (-Z): 1-deep water over stone, AIR above — an ordinary walkable step out of the lane.
            for (int y = P + 1; y <= P + 8; y++) set(sx, y, wadeZ, AIR);
            set(sx, P + 1, wadeZ, WATER);
            // THE BANK + RAISED CORRIDOR at feet P+2, running east above the tunnel roof. Climbing onto the
            // bank from the wade is legal because the wade has SOLID FOOTING — the new ExitWater depth gate
            // (MovementContext#canRiseOutOfFluid) permits the rise at any water depth when the floor is solid.
            for (int x = sx; x <= gx; x++) {
                set(x, P + 1, bankZ, STONE);
                for (int y = P + 2; y <= P + 8; y++) set(x, y, bankZ, AIR);
            }
            // ... then back north on the far side, ending one up-and-over from the goal (a plain Descend).
            set(gx, P + 1, wadeZ, STONE);
            for (int y = P + 2; y <= P + 8; y++) set(gx, y, wadeZ, AIR);

            // THE FEEDER LADDER (+Z) at P+2 — makes the start's HEAD cell shallow water: swimmable, so the
            // start reads 2-deep and MODE_AUTO seeds PRONE, but under amount 6, so isUnderWater is false and
            // prone can never be ENTERED. Explicit level gradient (vanilla's own fixed point; a lone source
            // was measured spreading only one block). Its cells sit on stone so they cannot drain downward.
            for (int dz = 1; dz <= 4; dz++) {
                set(sx, P + 1, zc + dz, STONE);
                for (int y = P + 2; y <= P + 8; y++) set(sx, y, zc + dz, AIR);
            }
            for (int y = P + 3; y <= P + 8; y++) set(sx, y, zc, AIR);
            set(sx, P + 2, srcZ, WATER);
            for (int dz = 3, lvl = 1; dz >= 0; dz--, lvl++) set(sx, P + 2, zc + dz, waterLevel(lvl));
        }

        /** A flowing-water blockstate at {@code level} (1..7 = flowing, fluid amount {@code 8 - level}). */
        private BlockState waterLevel(int level) {
            return Blocks.WATER.defaultBlockState().setValue(BlockStateProperties.LEVEL, level);
        }

        /** {@link Kind#POSE_SEED}: first / last column of the 1-tall submerged squeeze. */
        private int SQ0(Trial tr) { return tr.baseX + 3; }
        private int SQ1(Trial tr) { return tr.baseX + 5; }

        /** Replace the centre-column floor block with a bubble-column source (soul sand → up, magma → down),
         *  so vanilla forms the bubble column through the water above it. */
        void floorFeature(Trial tr, BlockState floor) {
            int cx = (tr.poolX0 + tr.poolX1) / 2;
            set(cx, tr.yFloor, tr.zc, floor);
        }

        /** Swap the centre water lane for another swimmable fill (kelp). */
        void fillLane(Trial tr, BlockState fill) {
            for (int x = tr.poolX0; x <= tr.poolX1; x++) {
                for (int y = tr.yFloor + 1; y <= S; y++) set(x, y, tr.zc, fill);
            }
        }

        /** A full-height WATERLOGGED-fence wall across the centre lane mid-pool, leaving the two side lanes
         *  (z = zc±1) open — so the only route across is AROUND the wall, proving the planner treats the
         *  waterlogged fence as impassable (not swimmable). */
        void fenceWall(Trial tr) {
            int cx = (tr.poolX0 + tr.poolX1) / 2;
            for (int y = tr.yFloor + 1; y <= S; y++) set(cx, y, tr.zc, WLOG_FENCE);
        }

        /** A full-width, over-height wall across all 3 lanes mid-pool, sealing both THROUGH and OVER, leaving
         *  only a 2-tall × 1-wide gap (world-Y S-1..S) in the CENTER lane. An upright 1.8-tall bot skimming the
         *  surface can't fit (its head hits the STONE at S+1); it must submerge + go prone to thread. */
        void gap2x1Wall(Trial tr) {
            int wallX = (tr.poolX0 + tr.poolX1) / 2;
            for (int z = tr.zc - 1; z <= tr.zc + 1; z++) {
                for (int y = tr.yFloor + 1; y <= S + 2; y++) set(wallX, y, z, STONE);
            }
            set(wallX, S, tr.zc, WATER);       // top of the 2-tall gap (surface layer)
            set(wallX, S - 1, tr.zc, WATER);   // bottom of the 2-tall gap (one below surface)
            // (wallX, S-2, zc) stays STONE (below the gap); (wallX, S+1..S+2, zc) stays STONE (over the surface).
        }

        /** Replace the step-off lip block (the last approach-platform cell adjacent to the pool, center lane)
         *  with ICE — reduced friction settles the bot at a sub-block-center offset at the lip. */
        void iceLip(Trial tr) {
            set(tr.poolX0 - 1, S, tr.zc, ICE);
        }

        /** The lip-stuck repro: make the step-off lip block HONEY (sticky, no-jump) and bury the two body
         *  cells directly above it (S+1 feet, S+2 head) in COBWEB, so the bot — teleported to start dry ON
         *  the lip — sits at ≈zero velocity. With the goal at the pool bottom directly adjacent, the plan's
         *  first in-water move is a DOWN dive, so a dry-perched bot that advances its cursor past the
         *  water-entry waypoint tries to swim downward while still dry and stalls. */
        void honeyLip(Trial tr) {
            int lx = tr.poolX0 - 1;
            set(lx, S, tr.zc, HONEY);        // the lip block itself → honey
            set(lx, S + 1, tr.zc, COBWEB);   // feet cell → cobweb
            set(lx, S + 2, tr.zc, COBWEB);   // head cell → cobweb
        }

        /** A widened 5-lane tank (interior z = zc-2..zc+2, walls at zc-3/zc+3) with an over-height wall across
         *  all 5 lanes mid-pool, pierced by a SINGLE 1×1 water hole at (wallX, S-1, zc) — one block below the
         *  surface, center lane. Start is surface-level offset +2 lanes → an angled + descending approach. */
        void buildAngleGap(Trial tr) {
            int wx0 = tr.poolX0 - 1, wx1 = tr.poolX1 + 1;   // west/east walls
            int wz0 = tr.zc - 3, wz1 = tr.zc + 3;           // ±z walls (5 interior lanes between them)
            for (int x = wx0; x <= wx1; x++) {
                for (int z = wz0; z <= wz1; z++) {
                    set(x, tr.yFloor, z, STONE);            // floor slab
                    boolean perimeter = (x == wx0 || x == wx1 || z == wz0 || z == wz1);
                    if (perimeter) {
                        int wallTop = (z == wz0 || z == wz1) ? S + 2 : S;
                        for (int y = tr.yFloor + 1; y <= wallTop; y++) set(x, y, z, STONE);
                    }
                }
            }
            for (int x = tr.poolX0; x <= tr.poolX1; x++) {  // interior water (5 lanes)
                for (int z = tr.zc - 2; z <= tr.zc + 2; z++) {
                    for (int y = tr.yFloor + 1; y <= S; y++) set(x, y, z, WATER);
                }
            }
            for (int x = tr.approachX0; x <= tr.poolX0 - 1; x++) {   // approach platform (5 lanes wide)
                for (int z = tr.zc - 2; z <= tr.zc + 2; z++) set(x, S, z, STONE);
            }
            for (int x = tr.poolX1 + 1; x <= tr.poolX1 + 4; x++) {   // exit platform
                for (int z = tr.zc - 2; z <= tr.zc + 2; z++) set(x, S, z, STONE);
            }
            int wallX = (tr.poolX0 + tr.poolX1) / 2;                 // over-height wall across all 5 lanes
            for (int z = tr.zc - 2; z <= tr.zc + 2; z++) {
                for (int y = tr.yFloor + 1; y <= S + 2; y++) set(wallX, y, z, STONE);
            }
            set(wallX, S - 1, tr.zc, WATER);                        // the single 1×1 hole, one below the surface
        }

        /** The prone 1×1-thread maze (the in-game {@code StatefulSwimTest} shape): a solid stone block with a
         *  water channel carved along z=zc at feet level yB = S-1. init cell (2-deep when {@code deepInit},
         *  else 1-deep), a 1-deep run, a 1-tall hole in a wall (water feet, stone above), then a dry bank. */
        void buildGap(Trial tr, boolean deepInit) {
            int yB = S - 1;
            int x0 = tr.baseX + 1, x1 = tr.baseX + 9;
            int z0 = tr.zc - 2, z1 = tr.zc + 2;
            for (int x = x0; x <= x1; x++) {                // the solid enclosing block
                for (int z = z0; z <= z1; z++) {
                    for (int y = yB - 2; y <= yB + 4; y++) set(x, y, z, STONE);
                }
            }
            int z = tr.zc;
            set(tr.baseX + 2, yB, z, WATER);                            // init feet
            set(tr.baseX + 2, yB + 1, z, deepInit ? WATER : AIR);       // init head: water=2-deep / air=1-deep
            for (int x = tr.baseX + 3; x <= tr.baseX + 5; x++) {        // 1-deep run
                set(x, yB, z, WATER);
                set(x, yB + 1, z, AIR);
            }
            set(tr.baseX + 6, yB, z, WATER);                           // the 1-TALL hole: water feet, stone wall above
            for (int x = tr.baseX + 7; x <= tr.baseX + 8; x++) {       // dry bank (floor stays stone at yB-1)
                set(x, yB, z, AIR);
                set(x, yB + 1, z, AIR);
            }
        }

        /**
         * The owner's {@code SWS / SWA / SWA / SWS} shape (2026-08-15): a 1-wide vertical water column with a
         * 2-tall side pocket partway up, carved out of one solid stone block. The bot starts submerged at the
         * BOTTOM of the column, swims up, and must leave the column SIDEWAYS at exactly the pocket's feet level.
         *
         * <p><b>What it isolates.</b> The lateral escape is a {@link
         * com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse Traverse}, not a swim move — {@code
         * Traverse.candidates} reads {@code startTopY = standable(startDesc) ? topYOf : 16} and so never requires
         * a standable START floor, which lets it emit the edge straight off a floating node. So the tile is a
         * pure <b>swim &rarr; ground handoff</b>, and the pocket is deliberately mid-column so that neither of
         * {@code Swim.reachedSwim}'s clamps applies: water above the pocket level means {@code fluidTop == 1.0}
         * (no surface clamp) and a carved cell at {@code wy+2} means {@code solidAt} is false (no ceiling clamp).
         * The swim's ride target therefore stays the full {@code wy + 1.0} — feet cell {@code wy+1} — while the
         * Traverse is framed for feet cell {@code wy}. That is the off-by-one-cell handoff, with nothing masking
         * it. The flagship's {@code (154,-8,103)} failure is the SAME defect seen through the ceiling clamp,
         * which happens to pull the target back down into the correct cell there.
         *
         * <p><b>No walk-off.</b> Every cell in the tile that is not the shaft or the pocket is solid, so a bot
         * that leaves the column at the wrong height has nowhere to go — it cannot accidentally recover by
         * wandering. The trial either exits at the right level or times out with the trace showing why.
         *
         * <p><b>Why {@code dry} needs a waterfall.</b> Sealed geometry cannot express {@code SWA}: a water source
         * beside air floods it. Vanilla only leaves a dry cell next to water when the water is FLOWING DOWN,
         * which suppresses lateral spread (see the fluid-spread model notes) — which is precisely why the
         * flagship's {@code (154,-7,103)} held water while {@code (155,-7,103)} logged {@code fl0.000}. So the
         * dry variant is a real waterfall: one source at {@link #SHAFT_TOP_Y} over an OPEN shaft that drains into
         * a wide shallow basin below. The basin is sized inside water's 7-block spread limit in every direction,
         * so it stabilises about one block deep and never backs the column up — the column keeps falling, and the
         * pocket stays dry, for the whole trial. The wet variant is fully sealed and has no fluid motion at all,
         * which makes it the bit-stable oracle of the pair; the dry one is the faithful reproduction.
         */
        /**
         * Stamp the transcribed flagship site ({@link #CASCADE_MAP}) and re-feed its watercourse.
         *
         * <p>Solids go down verbatim as STONE. The original is a mix of stone, andesite, diorite and
         * dripstone, but every one of them is a full solid block, so the substitution changes neither the
         * navigation geometry nor {@code getFlow} (which reads fluid heights and solid FACES, not block
         * identity) — and it keeps the fixture readable.
         *
         * <p>Water cells become AIR and the course is re-fed by ONE source at its head. That is not a
         * shortcut: flowing and falling water cannot be stamped, because vanilla drains any non-source cell
         * that has no feed, and the real feed is an ocean of 1463 sources sitting above y=48 — not something a
         * 6x13x7 tile can carry. Whether the single source reproduces the original's LEVELS is the one thing
         * this tile cannot guarantee by construction, so it must be verified against the built world (the
         * wedge cell must come out FALLING with a level-1 neighbour at +Z) rather than assumed.
         *
         * <p>A one-cell stone shell is wrapped around the whole box. The transcribed box has open air on its
         * east and south faces, and without the shell both the water and a drifting bot would leave the tile.
         */
        void buildDiagonalCascade(Trial tr) {
            final int rows = CASCADE_MAP[0].length;          // X span of the map (6)
            final int cols = CASCADE_MAP[0][0].length();     // Z span of the map (7)
            final int x0 = tr.baseX + 1;
            final int z0 = tr.zc - 3;
            final int yBottom = CASCADE_TOP_Y - (CASCADE_MAP.length - 1);

            // (1) A solid shell one cell proud of the box on every face, so nothing leaks out of the tile.
            for (int x = x0 - 1; x <= x0 + rows; x++) {
                for (int z = z0 - 1; z <= z0 + cols; z++) {
                    for (int y = yBottom - 1; y <= CASCADE_TOP_Y + 1; y++) set(x, y, z, STONE);
                }
            }

            // (2) The transcription. '#' -> stone, '.' and '~' -> air; the water is re-derived in (3).
            for (int k = 0; k < CASCADE_MAP.length; k++) {
                int y = CASCADE_TOP_Y - k;
                for (int i = 0; i < rows; i++) {
                    String row = CASCADE_MAP[k][i];
                    for (int j = 0; j < cols; j++) {
                        set(x0 + i, y, z0 + j, row.charAt(j) == '#' ? STONE : AIR);
                    }
                }
            }

            // (3) Re-feed the watercourse from its head — the original's (489,45,575), the topmost water cell
            //     in the box, where the ocean above drained in.
            set(x0, CASCADE_TOP_Y, z0 + 1, WATER);

            // (4) ONE added block: a floor under the goal cell at original (494,37,576). The original has open
            //     air there — it is the lip of a large cavern the flagship route continued into — and a goal
            //     with no floor is not standable. This is the tile's only deviation from the transcription,
            //     it sits two cells EAST of the wedge and outside every cell getFlow reads for it, so the
            //     measured push at (492,37,576) is unaffected. The cell east of the wedge, (493,36,576), is
            //     already solid in the original and needs nothing.
            set(x0 + 5, CASCADE_TOP_Y - 9, z0 + 2, STONE);
        }

        /**
         * Stamp the transcribed flagship {@code ExitWater} site ({@link #EXITFLOW_MAP}) and re-feed it.
         *
         * <p>Same method as {@link #buildDiagonalCascade}: solids verbatim as STONE (the original's mix of
         * stone/andesite/diorite is all full solid, and getFlow reads fluid heights and solid FACES, not block
         * identity), water stamped AIR and re-derived, because flowing water cannot be placed.
         *
         * <p><b>The feed is the TOP LAYER's own water cells,</b> not a single source. The original's supply
         * arrives from above at x484-485 across a wide front, and the cell under test sits only four layers
         * down — close enough that the shape of the feed still matters. Every {@code ~} in layer 0 becomes a
         * source; everything below is vanilla's.
         *
         * <p><b>Two added blocks.</b> The original bank {@code (486,50,573)} is one cell wide, so a goal on it
         * would sit inside the block tier's +/-1 tolerance of the start and be satisfied without the
         * ExitWater ever completing. The platform is extended to {@code (487,50,573)} and {@code (488,50,573)}
         * — both open air in the original, both three or more cells from the lip, and outside every cell
         * getFlow reads for the bot's own, so the measured push is unaffected.
         */
        void buildExitFlowAway(Trial tr) {
            final int rows = EXITFLOW_MAP[0].length;
            final int cols = EXITFLOW_MAP[0][0].length();
            final int x0 = tr.baseX + 1;
            final int z0 = tr.zc - 4;
            final int yBottom = EXITFLOW_TOP_Y - (EXITFLOW_MAP.length - 1);

            // (1) A shell one cell proud of the box: the transcribed region is open air on several faces, and
            //     without it both the water and a drifting bot leave the tile.
            for (int x = x0 - 1; x <= x0 + rows; x++) {
                for (int z = z0 - 1; z <= z0 + cols; z++) {
                    for (int y = yBottom - 1; y <= EXITFLOW_TOP_Y + 1; y++) set(x, y, z, STONE);
                }
            }

            // (2) The transcription: '#' -> stone, '.' and '~' -> air (water re-derived in (3)).
            for (int k = 0; k < EXITFLOW_MAP.length; k++) {
                int y = EXITFLOW_TOP_Y - k;
                for (int i = 0; i < rows; i++) {
                    String row = EXITFLOW_MAP[k][i];
                    for (int j = 0; j < cols; j++) {
                        set(x0 + i, y, z0 + j, row.charAt(j) == '#' ? STONE : AIR);
                    }
                }
            }

            // (3) Re-feed from every water cell of the top layer.
            for (int i = 0; i < rows; i++) {
                String row = EXITFLOW_MAP[0][i];
                for (int j = 0; j < cols; j++) {
                    if (row.charAt(j) == '~') set(x0 + i, EXITFLOW_TOP_Y, z0 + j, WATER);
                }
            }

            // (4) The two added platform blocks — see the javadoc.
            set(x0 + 3, EXITFLOW_TOP_Y - 4, z0 + 3, STONE);
            set(x0 + 4, EXITFLOW_TOP_Y - 4, z0 + 3, STONE);
        }

        /**
         * The ORTHOGONAL-current {@code ExitWater} tile: the flagship's lip, rotated.
         *
         * <pre>
         *        -X   bank        the bot stands in the pool at (cx, yF+1, zc);
         *         |                the bank it must climb is one up and one -X;
         *   . . [B][~][ ]  +Z      the pool's +Z face is a LIP over a void, so the
         *              ^  lip      current runs +Z — across the exit, not against it.
         * </pre>
         *
         * <p><b>Why the lip and not a channel.</b> A cell whose horizontal neighbour is empty at feet level
         * with fluid below takes getFlow's {@code f == 0} branch, which looks DOWN, finds fluid, and produces
         * flow toward the drop. That is exactly how the flagship site generated its current, and it is far
         * easier to build deterministically than a graded channel — the drop does the work.
         *
         * <p>The pool is fed by a single source two cells upstream, so the bot's own cell is level-2 flowing
         * water with its only height difference toward -Z: a clean {@code (0,0,+1)} unit flow, pure +Z, and a
         * push of the full 0.014/tick once the settle has run.
         */
        void buildExitFlowCross(Trial tr) {
            final int cx = tr.baseX + XFLOW_LANE;
            final int z0 = tr.zc;
            final int yTop = XFLOW_TOP_Y;

            // (1) One solid block; the staircase is carved out of it.
            for (int x = cx - 3; x <= cx + 3; x++) {
                for (int z = z0 - 2; z <= z0 + XFLOW_STEPS + 2; z++) {
                    for (int y = yTop - XFLOW_STEPS - 4; y <= yTop + 4; y++) set(x, y, z, STONE);
                }
            }

            // (2) The staircase. Each tread drops one Y and advances one +Z; the middle lane is BORED TWO
            //     cells below the tread surface, so the bore carries two water cells while the treads either
            //     side stay dry walking surfaces exactly one step up from the bore's upper cell.
            //
            //     TWO deep, not one (the sketch says one; measurement forced the change). With a single bore
            //     cell the block under the bot's feet is stone, so it has SOLID FOOTING — Ascend's rule R1
            //     does not refuse, and Ascend, far cheaper than ExitWater's swim-ruler cost, wins every time.
            //     Measured 2026-08-31: the planner priced Ascend at fwd=0.98 and walked out in 17 ticks with
            //     a full-strength 0.014/tick current it never felt. ExitWater is only ever SELECTED when the
            //     bot is AFLOAT, and the second bore cell is what buys that. (ExitWater's own candidates()
            //     asks merely for a fluid FEET cell and two cells of headroom — no depth at all — so this is
            //     about which move wins, not about which is legal.)
            for (int n = 0; n < XFLOW_STEPS; n++) {
                final int y = yTop - n;
                final int z = z0 + n;
                for (int x = cx - 1; x <= cx + 1; x++) {      // headroom over the whole 3-wide tread
                    for (int yy = y + 1; yy <= y + 3; yy++) set(x, yy, z, AIR);
                }
                set(cx, y, z, AIR);                           // bore, upper cell — the bot's feet cell
                set(cx, y - 1, z, AIR);                       // bore, lower cell — removes the solid footing
                // (cx, y-2, z) is left stone: the bore's floor.
            }

            // (3) One source at the head of the bore. Vanilla runs the rest: at every tread the water spreads
            //     along the bore and falls to the next, so the cascade is FLOWING (never source) the whole way
            //     down. That is what gives each bore cell a real getFlow — running +Z down the stair, while
            //     the exit the bot must take is sideways in -X.
            set(cx, yTop, z0, WATER);
        }

        void buildSideGap(Trial tr, boolean dry) {
            final int x0 = tr.baseX + 1, x1 = tr.baseX + 8;
            final int z0 = tr.zc - 2, z1 = tr.zc + 2;
            final int yBase = SHAFT_BOTTOM_Y - 2;   // solid floor under the basin
            final int sx = tr.baseX + 2;            // the shaft column
            final int zc = tr.zc;

            for (int x = x0; x <= x1; x++) {        // one solid block; everything below is carved out of it
                for (int z = z0; z <= z1; z++) {
                    for (int y = yBase; y <= S + 1; y++) set(x, y, z, STONE);
                }
            }

            // The vertical column. WET fills it with sources (sealed, static); DRY carves it open and puts a
            // single source at the top so vanilla runs it as a falling column.
            for (int y = SHAFT_BOTTOM_Y; y <= SHAFT_TOP_Y; y++) {
                set(sx, y, zc, dry ? AIR : WATER);
            }
            if (dry) {
                set(sx, SHAFT_TOP_Y, zc, WATER);                    // the waterfall's only source
                for (int x = x0; x <= x1; x++) {                    // drain basin: one open layer under the shaft
                    for (int z = z0; z <= z1; z++) set(x, SHAFT_BOTTOM_Y - 1, z, AIR);
                }
            }

            // The 2-tall side pocket: feet at SIDE_GAP_Y, head one above. Its floor (SIDE_GAP_Y-1) and cap
            // (SIDE_GAP_Y+2) are simply the surrounding stone, left untouched — that is the S in SWS.
            for (int x = tr.baseX + 3; x <= tr.baseX + 6; x++) {
                set(x, SIDE_GAP_Y, zc, dry ? AIR : WATER);
                set(x, SIDE_GAP_Y + 1, zc, dry ? AIR : WATER);
            }
        }

        /** The cruise-overshoot repro: a fully-enclosed, 1-wide SUBMERGED sprint-swim L-tunnel carved out of a
         *  solid stone block. A LONG +X approach leg (z=zc) runs to a corner, where the tunnel turns 90° to +Z.
         *  Stone floor + stone CEILING (y = S+1) over every carved cell keep the bot prone/submerged the whole
         *  way (no surface to breach → it stays in fast SprintSwim). The single passable straight-ahead branch
         *  off the corner (baseX+11, zc) is an UP-bubble-column (soul-sand floor + water) — classified
         *  impassable, so the ONLY route is +X→corner→+Z, and the planner routes AROUND the column. But that
         *  column sits exactly where +X cruise momentum overshoots the corner: a full-forward SprintSwim should
         *  coast the bot straight into it (drift off-path) instead of decelerating into the turn. Every cell that
         *  is not the tunnel or the column is solid stone, so the corner cannot be cut diagonally. */
        void buildSwimTurn(Trial tr) {
            int zc = tr.zc;
            int yFloor = tr.yFloor;              // = S - depth
            int yTop = S;                        // top water layer
            int yCeil = S + 1;                   // stone ceiling (forces submerged prone swimming)
            int xEntry = tr.baseX + 2;
            int xTurn = tr.baseX + 10;           // corner cell (xTurn, zc)
            int xBubble = xTurn + 1;             // (baseX+11, zc): the +X straight-ahead overshoot cell
            int zEnd = zc + 8;                   // end of the +Z leg (the goal cell)

            // (1) Fill the whole tile bounding box (a 1-cell wall margin around every carved cell) with solid
            //     stone. Carving then leaves ONLY the 1-wide tunnel + the bubble-column cell open.
            int bx0 = xEntry - 1, bx1 = xBubble + 1;   // baseX+1 .. baseX+12
            int bz0 = zc - 1,     bz1 = zEnd + 1;      // (zc-1) .. (zEnd+1)
            for (int x = bx0; x <= bx1; x++) {
                for (int z = bz0; z <= bz1; z++) {
                    for (int y = yFloor - 1; y <= yCeil; y++) set(x, y, z, STONE);
                }
            }

            // (2) Carve the +X approach leg (z=zc), full water from just above the floor to the top layer.
            for (int x = xEntry; x <= xTurn; x++) {
                for (int y = yFloor + 1; y <= yTop; y++) set(x, y, zc, WATER);
            }

            // (3) Carve the +Z leg (x=xTurn), same water column — the corner cell (xTurn,zc) is shared.
            for (int z = zc; z <= zEnd; z++) {
                for (int y = yFloor + 1; y <= yTop; y++) set(xTurn, y, z, WATER);
            }

            // (4) The UP-bubble-column straight ahead of the corner: soul-sand floor + water above (vanilla
            //     forms the column). Reuses the bubbleup trial's construction (floorFeature places SOUL_SAND at
            //     the floor with water above → an impassable upward column). It is cardinal-adjacent to the
            //     corner (so momentum can drift the bot into it) but walled off from the +Z leg (so it is a
            //     dead-end branch the planner routes AROUND, never through).
            set(xBubble, yFloor, zc, SOUL_SAND);
            for (int y = yFloor + 1; y <= yTop; y++) set(xBubble, y, zc, WATER);
        }

        /** The bubble-column serpentine (SWIM_MAZE): walls = SOUL_SAND-floored water columns → vanilla forms an
         *  UP-bubble-column in each. Historically the momentum-overshoot repro; since the 2026-08-15 planned-
         *  column ride fix the planner legally RIDES a wall column over the maze, so this card now verifies the
         *  multi-column ride — the serpentine-cruise duty lives in {@link #buildMazePortal}/{@link #buildMazeLava}. */
        void buildSwimMaze(Trial tr) {
            buildMazeCore(tr, SOUL_SAND, WATER, true);
        }

        /** The end-portal serpentine (SWIM_MAZE_PORTAL): walls = frameless END_PORTAL columns on stone floors.
         *  Planner-impassable (PORTAL_BIT walker avoidance) and not bubbleUp → no ride edges: the serpentine is
         *  the ONLY plannable route. Physically, any box-clip of a wall cell teleports INSTANTLY (Portal
         *  transition time 0 — javap-verified, see the Kind doc), so an overshoot is caught by the course's
         *  dimension tripwire the tick it happens. The cruise verifier the ride shortcut took from SWIM_MAZE. */
        void buildMazePortal(Trial tr) {
            buildMazeCore(tr, STONE, END_PORTAL, true);
        }

        /** The lava-ceiling serpentine (SWIM_MAZE_LAVA): the bubble maze under an OPEN-fence-gate layer at S+1
         *  with a LAVA blanket at S+2 (stone rim ring containing it). The open gates are collisionless
         *  (Shapes.empty() when OPEN — a closed gate's wall would ARREST the conveyed bot below the lava and
         *  protect it, owner-refuted 2026-08-16), so a wall-column clip conveys the bot straight through into
         *  the lava: burn damage (the course's health tripwire) is the clip verdict — which a plain stone roof
         *  cannot deliver (the swimturn lesson: a roofed column clip is a recoverable pin). The lava is static
         *  because a fluid can never flow into an OCCUPIED cell. See the Kind doc for the model tension this
         *  deliberately creates with RideBubbleColumn's surface exit (open gate = model air). */
        void buildMazeLava(Trial tr) {
            buildMazeCore(tr, SOUL_SAND, WATER, false);
            int yTop = S;
            int rx0 = tr.baseX + 1, rx1 = tr.baseX + 11;
            int rz0 = tr.zc,        rz1 = tr.zc + 4;
            // Containment rim FIRST (so the lava sources are born enclosed), then the gate layer, then the lava.
            for (int x = rx0 - 1; x <= rx1 + 1; x++) {
                for (int z = rz0 - 1; z <= rz1 + 1; z++) {
                    boolean rim = x < rx0 || x > rx1 || z < rz0 || z > rz1;
                    if (rim) { set(x, yTop + 1, z, STONE); set(x, yTop + 2, z, STONE); }
                }
            }
            for (int x = rx0; x <= rx1; x++) {
                for (int z = rz0; z <= rz1; z++) set(x, yTop + 1, z, GATE_OPEN);
            }
            for (int x = rx0; x <= rx1; x++) {
                for (int z = rz0; z <= rz1; z++) set(x, yTop + 2, z, LAVA);
            }
        }

        /** Shared serpentine-tank core. The tank water is 4-deep (floor at yFloor = S-4, water yFloor+1..S). A
         *  1-wide safe CHANNEL winds boustrophedon through it — a +X leg at z=zc, one lane over in +Z, a -X leg
         *  at z=zc+2, one more lane over, a +X leg at z=zc+4 — its floor plain STONE, its body WATER. EVERY
         *  other rectangle cell is a WALL: floor {@code wallFloor}, body {@code wallFill} (soul-sand+water →
         *  bubble columns; stone+end-portal → teleport walls). Adjacent lanes on either side of the channel are
         *  walls, so at each turn the cell STRAIGHT AHEAD along the incoming leg is a wall: cruise momentum that
         *  fails to brake into the turn drifts the bot into it. {@code roofFirstLeg} pins the bot submerged/
         *  prone through the opening +X cruise (STONE at S+1 over leg 1 only); later legs are left open-sky.
         *  Cells outside the water region are solid stone so the corners can't be cut diagonally. */
        void buildMazeCore(Trial tr, BlockState wallFloor, BlockState wallFill, boolean roofFirstLeg) {
            int zc = tr.zc;
            int yFloor = tr.yFloor;              // = S - 4
            int yTop = S;                        // top water layer
            int xW = tr.baseX + 2;               // west channel end (leg starts/ends)
            int xE = tr.baseX + 10;              // east channel end (9-cell legs)
            int z0 = zc;                         // leg 1 lane (+X)
            int z1 = zc + 2;                     // leg 2 lane (-X)
            int z2 = zc + 4;                     // leg 3 lane (+X)

            // Water region (holds the channel + every wall), and the surrounding stone margin.
            int rx0 = tr.baseX + 1, rx1 = tr.baseX + 11;   // x span of the water rectangle
            int rz0 = z0,           rz1 = z2;              // z span (zc .. zc+4)

            // (1) Fill the whole tile bounding box (water rectangle + a 1-cell stone margin, from the floor base
            //     up to the surface) with solid stone. Carving then leaves ONLY the water columns open.
            int bx0 = rx0 - 1, bx1 = rx1 + 1;
            int bz0 = rz0 - 1, bz1 = rz1 + 1;
            for (int x = bx0; x <= bx1; x++) {
                for (int z = bz0; z <= bz1; z++) {
                    for (int y = yFloor - 1; y <= yTop; y++) set(x, y, z, STONE);
                }
            }

            // (2) Carve every water-rectangle cell into a WALL column (the default; the safe channel overrides
            //     both floor and body below).
            for (int x = rx0; x <= rx1; x++) {
                for (int z = rz0; z <= rz1; z++) {
                    set(x, yFloor, z, wallFloor);
                    for (int y = yFloor + 1; y <= yTop; y++) set(x, y, z, wallFill);
                }
            }

            // (3) Stamp the safe serpentine channel: STONE floor, WATER body. Boustrophedon — leg 1 (+X) at z0,
            //     turn up to z1, leg 2 (-X) at z1, turn up to z2, leg 3 (+X) at z2. The turn connectors run
            //     through the intermediate wall lanes (zc+1 / zc+3) at the leg ends, so the only way across is
            //     a genuine 90° corner (the overshoot cell straight ahead stays a wall).
            for (int x = xW; x <= xE; x++) stampChannel(x, z0, yFloor, yTop);   // leg 1: +X at z0
            for (int z = z0; z <= z1; z++)  stampChannel(xE, z, yFloor, yTop);  // turn 1: +Z at the east end
            for (int x = xW; x <= xE; x++) stampChannel(x, z1, yFloor, yTop);   // leg 2: -X at z1
            for (int z = z1; z <= z2; z++)  stampChannel(xW, z, yFloor, yTop);  // turn 2: +Z at the west end
            for (int x = xW; x <= xE; x++) stampChannel(x, z2, yFloor, yTop);   // leg 3: +X at z2

            // (4) Optionally roof the first leg (STONE ceiling at S+1) so the bot stays pinned submerged/prone
            //     through the opening +X cruise; later legs stay open unless the variant adds its own ceiling.
            if (roofFirstLeg) {
                for (int x = xW; x <= xE; x++) set(x, yTop + 1, z0, STONE);
            }
        }

        /** One channel cell: plain STONE floor, plain WATER body (yFloor+1..yTop). */
        private void stampChannel(int x, int z, int yFloor, int yTop) {
            set(x, yFloor, z, STONE);
            for (int y = yFloor + 1; y <= yTop; y++) set(x, y, z, WATER);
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
                OrebitCommon.LOGGER.error("[Orebit/swim] could not write {}", file, e);
            }
            try { if (trace != null) trace.close(); } catch (IOException ignored) { }
            OrebitCommon.LOGGER.info("[Orebit/swim] DONE ({}) — {} passed / {} failed of {} — halting",
                    reason, passed, failed, trials.size());
            server.halt(false);
            Thread exiter = new Thread(() -> {
                server.halt(true);
                System.exit(0);
            }, "orebit-swim-exit");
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
