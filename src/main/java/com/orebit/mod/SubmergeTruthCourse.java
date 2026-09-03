package com.orebit.mod;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.mojang.authlib.GameProfile;

import com.orebit.mod.platform.BotTeleport;
import com.orebit.mod.platform.PlatformEvents;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * EYE-SUBMERSION TRUTH HARNESS — measures, per fluid amount, whether vanilla will actually put the bot's
 * eyes under water, and compares that against the amount the PLANNER requires before it will emit a
 * {@link com.orebit.mod.pathfinding.blockpathfinder.movements.StartSprintSwim StartSprintSwim}.
 *
 * <h2>Why this exists</h2>
 * The 2026-09-03 census flagship ended wedged at {@code (1766,20,1944)}: StartSprintSwim held at {@code wp0}
 * for ~30,000 ticks with {@code pose=STANDING} and {@code spr=false}. That move's phase is a closed loop —
 * <pre>
 *   b.setSprinting(b.prone() || b.eyesUnderWater());   // the only way IN is eyesUnderWater()
 *   ...
 *   .done(BotSteering::prone)                          // prone() needs the SWIMMING pose
 * </pre>
 * and vanilla's {@code Entity.updateSwimming} only grants that pose while {@code isSprinting() &&
 * isInWater()}. Eyes dry ⇒ no sprint ⇒ no pose ⇒ never done, with no {@code failWhen} envelope to break out
 * and (independently) no way for the driver to re-anchor {@code settledFloor} while the plan sits at
 * {@code wp=0}. The result is a permanent freeze.
 *
 * <p>The head cell at the wedge read fluid <b>amount 6</b> — <i>exactly</i>
 * {@link MovementContext#EYE_SUBMERGE_MIN_AMOUNT}, the bar the planner uses. So the wedge sits precisely on
 * the threshold, and the open question is whether that bar is correct on this MC version. Its own Javadoc
 * says the true bar is <b>5</b> on 1.17–1.20.4 and that 6 was chosen as the stricter, safe value — but
 * "stricter" was argued, not measured, and a threshold that is one too LOW invents a move the physics
 * cannot perform, which is exactly this wedge.
 *
 * <p><b>Why a harness and not a world reading.</b> The wedge site is beside a live water/lava interface, so
 * its geometry is nondeterministic — the owner teleported to the same coordinates and found lava where the
 * saved region file had air. Saved-world forensics cannot settle a threshold question there. This builds
 * the geometry itself, verifies what it actually built, and measures vanilla directly.
 *
 * <h2>The fixture (owner's design, 2026-09-03)</h2>
 * One LANE per stream length {@code N = 1..7}, each fed by a real source so it sustains itself. Side view
 * of a lane, {@code S} stone, {@code ~} water, the single source marked {@code *}:
 * <pre>
 *   *~~~~SSSS      upper channel (Y0+1): source, then N blocks of flow over a stone floor
 *   SSSS~~~~~      the floor ends -&gt; the flow spills over the LIP into Y0 and runs on as a 1x1 tunnel
 *   SSSSSSSSS
 * </pre>
 * At the lip the column is 2 tall: {@code Y0} carries water that fell in, {@code Y0+1} carries the surface
 * flow, whose amount is {@code 8-N} because flowing water loses one amount per block travelled. Varying N
 * across lanes therefore sweeps the head-cell amount WITHOUT forcing a single blockstate - every cell is
 * fed, so nothing drains and nothing has to be re-asserted.
 *
 * <p><b>Why not force the amount directly.</b> The first cut did exactly that, re-writing the head cell
 * every tick. Non-source water does not persist unless it is being fed, so a forced amount is in a
 * permanent fight with the fluid system: it can self-drain between writes, and any artefact that produces
 * is the harness's own rather than vanilla's. An earlier cut tried to ladder amounts along a channel laid
 * OVER water, and the world showed it spreading exactly one block before stopping. A fed stream over
 * stone, spilling over a lip, is the shape that actually holds - and it is the wedge's own geometry.
 *
 * <p><b>The harness never trusts its own intent.</b> Each lane READS its amounts back out of the world and
 * keys its verdict to the measured value, and it logs the bot's actual position - an early run measured a
 * bot that had never left its spawn point and reported eight identical rows, which is precisely the
 * failure a self-reported position makes obvious.
 *
 * <h2>What is measured, per column</h2>
 * The bot is teleported in with its FEET in the top row (the frame the planner assumes — a swim node's
 * floor is the cell below the feet, so {@code feetYOf} puts feet at {@code floorY+1}), all inputs cleared,
 * and left to find its own buoyant equilibrium for {@link #SETTLE_TICKS} ticks. Then:
 * <ul>
 *   <li>{@code restY} / {@code eyeY} — where buoyancy actually parks it, which is the term the planner's
 *       cell-quantised frame cannot see;</li>
 *   <li>{@code underwater} — vanilla's own {@code isUnderWater()}, the exact predicate
 *       {@code eyesUnderWater()} delegates to;</li>
 *   <li>{@code pose} — after applying the move's real sprint rule for a few ticks, does vanilla grant
 *       {@code Pose.SWIMMING}? This is the thing the move is actually waiting for.</li>
 *   <li>{@code emit} — what the planner would decide, computed through the REAL
 *       {@link NavBlock} classification of the live block plus the same two clauses
 *       {@link MovementContext#eyesSubmergedWithHeadIn} applies.</li>
 * </ul>
 * A row where {@code emit=YES} but {@code pose != SWIMMING} is the wedge, reproduced deterministically.
 *
 * <p><b>Inert in production</b> — {@link #register} returns immediately unless {@code -Dorebit.submerge}
 * is set. Run it with {@code scripts/run-submerge.ps1}.
 */
public final class SubmergeTruthCourse {

    private SubmergeTruthCourse() { }

    /** Trench base: the BOTTOM water row. High above any generated terrain so nothing drains into it. */
    private static final int Y0 = 150;
    private static final int BASE_X = 8;
    private static final int BASE_Z = 8;
    /** Stream lengths under test: lane N has N blocks of flow before the lip, so head amount = 8-N. */
    private static final int[] LENGTHS = {1, 2, 3, 4, 5, 6, 7};
    private static final int COLUMNS = LENGTHS.length;
    /** Lane pitch in Z - wide enough that neighbouring lanes cannot feed each other. */
    private static final int LANE_PITCH = 6;
    /** Ticks for every lane's stream to reach its fixpoint before the sweep starts. */
    private static final int WATER_SETTLE_TICKS = 300;
    /** Blocks of 1x1 tunnel past the lip (the bot's onward route, and a sink for the flow). */
    private static final int TUNNEL = 6;
    /** Ticks the bot floats with NO inputs, finding its buoyant equilibrium, before the reading is taken. */
    private static final int SETTLE_TICKS = 80;
    /** Ticks the move's real sprint rule is applied before the pose is read. */
    private static final int SPRINT_TICKS = 20;

    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    public static void register(PlatformEvents events) {
        if (System.getProperty("orebit.submerge") == null) {
            return;
        }
        Course course = new Course();
        events.onServerStarted(course::start);
        events.onWorldTickEnd(course::tick);
        OrebitCommon.LOGGER.info("[Orebit/submerge] armed: {} columns", COLUMNS);
    }

    /** One measured column. Everything here is READ BACK from the world or the entity, never assumed. */
    private static final class Row {
        int d;                 // sweep index
        int wanted;            // the amount this row FORCED into the head cell
        double botX, botZ;     // logged so a mispositioned bot is obvious (it wasn't, once)
        int headAmount = -1;   // measured fluid amount in the head cell (top row)
        int feetAmount = -1;   // measured fluid amount in the cell below it (bottom row)
        double restY;
        double eyeY;
        boolean underwater;
        String pose = "?";
        boolean emit;          // what the planner's gate would decide
    }

    private enum Phase { BUILD, WATER_SETTLE, PLACE, BOT_SETTLE, SPRINT, NEXT, REPORT, DONE }

    private static final class Course {
        MinecraftServer server;
        ServerLevel level;
        FakePlayerEntity owner;
        AllyBotEntity bot;

        Phase phase = Phase.BUILD;
        int timer;
        int col;
        final List<Row> rows = new ArrayList<>();
        Row current;

        void start(MinecraftServer srv) {
            this.server = srv;
            this.level = srv.overworld();
            OrebitCommon.LOGGER.info("[Orebit/submerge] start: building trench at ({},{},{})",
                    BASE_X, Y0, BASE_Z);
        }

        void tick(ServerLevel lvl) {
            if (level == null || lvl != level || phase == Phase.DONE) {
                return;
            }
            switch (phase) {
                case BUILD -> {
                    build();
                    timer = WATER_SETTLE_TICKS;
                    phase = Phase.WATER_SETTLE;
                }
                case WATER_SETTLE -> {
                    if (--timer <= 0) {
                        spawnBot();
                        col = 0;
                        phase = Phase.PLACE;
                    }
                }
                case PLACE -> {
                    current = new Row();
                    current.d = col;
                    current.wanted = 8 - LENGTHS[col];   // expected head amount for this stream length
                    placeBotAt(col);
                    timer = SETTLE_TICKS;
                    phase = Phase.BOT_SETTLE;
                }
                case BOT_SETTLE -> {
                    // No inputs at all: the bot must find its OWN buoyant equilibrium. Anything we press
                    // here would be measuring our servo, not the physics.
                    bot.setSprinting(false);
                    if (--timer <= 0) {
                        readColumn(current, col);
                        timer = SPRINT_TICKS;
                        phase = Phase.SPRINT;
                    }
                }
                case SPRINT -> {
                    // StartSprintSwim's REAL rule, verbatim from its plan()'s drive:
                    //     b.setSprinting(b.prone() || b.eyesUnderWater());
                    // If the eyes never go under, this never turns sprint on, and vanilla's
                    // Entity.updateSwimming never grants the SWIMMING pose. That is the whole wedge.
                    bot.setSprinting(bot.prone() || bot.eyesUnderWater());
                    if (--timer <= 0) {
                        current.pose = String.valueOf(bot.getPose());
                        rows.add(current);
                        logRow(current);
                        phase = Phase.NEXT;
                    }
                }
                case NEXT -> {
                    col++;
                    phase = (col >= COLUMNS) ? Phase.REPORT : Phase.PLACE;
                }
                case REPORT -> {
                    report();
                    phase = Phase.DONE;
                    OrebitCommon.LOGGER.info("[Orebit/submerge] DONE — halting");
                    server.halt(false);
                }
                default -> { }
            }
        }

        /**
         * The sealed trench. Walls on every side of both rows plus a floor, so the only fluid behaviour is
         * the top row's horizontal spread; nothing can drain out and nothing can fall in.
         */
        /** Z centre-line of lane {@code i}. */
        static int laneZ(int i) {
            return BASE_Z + i * LANE_PITCH;
        }

        /** X of lane {@code i}'s LIP - the 2-tall entry column the bot is measured in. */
        static int lipX(int i) {
            return BASE_X + LENGTHS[i];
        }

        void build() {
            for (int i = 0; i < COLUMNS; i++) {
                buildLane(i, LENGTHS[i]);
            }
            OrebitCommon.LOGGER.info("[Orebit/submerge] {} lanes built, lengths {}",
                    COLUMNS, java.util.Arrays.toString(LENGTHS));
        }

        /**
         * One lane. Solid shell first, then carve: the upper channel runs {@code n} blocks over a stone
         * floor from a source, the floor stops at the lip so the flow falls into Y0, and a 1x1 tunnel
         * carries it away (the tunnel is also the bot's onward route, so the entry is a real 2-tall
         * swim-in rather than a dead pocket).
         */
        void buildLane(int i, int n) {
            int z = laneZ(i);
            int lip = lipX(i);
            int xLo = BASE_X - 2;
            int xHi = lip + TUNNEL + 2;
            for (int x = xLo; x <= xHi; x++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (int dy = -1; dy <= 4; dy++) {
                        set(x, Y0 + dy, z + dz, STONE);
                    }
                }
            }
            // Upper channel: air from the source to the lip, with headroom above it.
            for (int x = BASE_X; x <= lip; x++) {
                set(x, Y0 + 1, z, AIR);
                set(x, Y0 + 2, z, AIR);
            }
            // The 1x1 tunnel at Y0, starting AT the lip so the flow has somewhere to fall and run.
            for (int x = lip; x <= lip + TUNNEL; x++) {
                set(x, Y0, z, AIR);
            }
            // The one source. Everything downstream is flow, losing one amount per block.
            set(BASE_X, Y0 + 1, z, WATER);
        }

        void set(int x, int y, int z, BlockState s) {
            level.setBlockAndUpdate(new BlockPos(x, y, z), s);
        }

        void spawnBot() {
            owner = new FakePlayerEntity(server, level, new GameProfile(
                    UUID.nameUUIDFromBytes("OrebitSubmerge:owner".getBytes(StandardCharsets.UTF_8)),
                    "SubmergeOwner"));
            owner.setPos(lipX(0) + 0.5, Y0 + 4, laneZ(0) + 0.5);
            BotManager.spawnBotFor(owner);
            bot = BotManager.botFor(owner);
            bot.setMode(AllyBotEntity.Mode.STAY);   // no navigation — this harness drives nothing
            OrebitCommon.LOGGER.info("[Orebit/submerge] bot spawned");
        }

        /**
         * Feet in the FEET cell (Y0), head in the head cell (Y0+1) — the planner's own frame for a swim
         * node whose floor is the cell below the feet. Uses the house teleport seam (SwimCourse's idiom):
         * a bare {@code teleportTo} on a ServerPlayer does NOT move it, which is exactly how the first run
         * came to measure the same stationary bot eight times.
         */
        void placeBotAt(int i) {
            bot.setSprinting(false);
            bot.setDeltaMovement(0, 0, 0);
            BotTeleport.to(bot, level, lipX(i) + 0.5, Y0, laneZ(i) + 0.5, 0f, 0f);
            bot.setPos(lipX(i) + 0.5, Y0, laneZ(i) + 0.5);
            bot.setDeltaMovement(0, 0, 0);
        }

        /** Read the world and the entity. Nothing here is inferred from what build() intended. */
        void readColumn(Row r, int i) {
            BlockPos head = new BlockPos(lipX(i), Y0 + 1, laneZ(i));
            BlockPos feet = new BlockPos(lipX(i), Y0, laneZ(i));
            r.botX = bot.getX();
            r.botZ = bot.getZ();
            long headDesc = NavBlock.descriptorFor(level.getBlockState(head));
            long feetDesc = NavBlock.descriptorFor(level.getBlockState(feet));
            r.headAmount = NavBlock.fluidLevel(headDesc);
            r.feetAmount = NavBlock.fluidLevel(feetDesc);
            r.restY = bot.getY();
            r.eyeY = bot.getEyeY();
            r.underwater = bot.isUnderWater();
            // The planner's decision, through the SAME clauses MovementContext.eyesSubmergedWithHeadIn
            // applies: the amount bar, OR the same fluid directly above forcing this cell's surface to 1.0.
            boolean sameAbove = NavBlock.fluid(NavBlock.descriptorFor(
                    level.getBlockState(head.above()))) == NavBlock.fluid(headDesc);
            r.emit = NavBlock.fluid(headDesc) != 0
                    && (r.headAmount >= MovementContext.EYE_SUBMERGE_MIN_AMOUNT || sameAbove);
        }

        void logRow(Row r) {
            OrebitCommon.LOGGER.info(
                    "[Orebit/submerge] want={} headAmt={} feetAmt={} bot=({},{}) restY={} eyeY={} "
                            + "underwater={} pose={} plannerEmit={} {}",
                    r.wanted, r.headAmount, r.feetAmount,
                    String.format("%.2f", r.botX), String.format("%.2f", r.botZ),
                    String.format("%.4f", r.restY),
                    String.format("%.4f", r.eyeY), r.underwater, r.pose, r.emit,
                    verdict(r));
        }

        static String verdict(Row r) {
            boolean swimming = "SWIMMING".equals(r.pose);
            if (r.emit && !swimming) return "<<< MISMATCH: planner emits, physics refuses the pose";
            if (!r.emit && swimming) return "(conservative: physics allows, planner declines)";
            return "ok";
        }

        void report() {
            int physicsBar = Integer.MAX_VALUE;   // smallest head amount that actually reached SWIMMING
            int mismatches = 0;
            for (Row r : rows) {
                if ("SWIMMING".equals(r.pose)) physicsBar = Math.min(physicsBar, r.headAmount);
                if (r.emit && !"SWIMMING".equals(r.pose)) mismatches++;
            }
            Path out = Paths.get("orebit-submerge-result.properties");
            try (Writer w = new BufferedWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8))) {
                w.write("# Eye-submersion truth table. Feet placed in the head cell's row (the planner's\n");
                w.write("# frame); bot then floats free for " + SETTLE_TICKS + " ticks before measurement.\n");
                w.write("plannerBar=" + MovementContext.EYE_SUBMERGE_MIN_AMOUNT + "\n");
                w.write("physicsBar=" + (physicsBar == Integer.MAX_VALUE ? "none" : physicsBar) + "\n");
                w.write("mismatches=" + mismatches + "\n");
                for (Row r : rows) {
                    w.write(String.format(
                            "d%d.headAmount=%d%nd%d.feetAmount=%d%nd%d.restY=%.4f%nd%d.eyeY=%.4f%n"
                                    + "d%d.underwater=%s%nd%d.pose=%s%nd%d.plannerEmit=%s%n",
                            r.d, r.headAmount, r.d, r.feetAmount, r.d, r.restY, r.d, r.eyeY,
                            r.d, r.underwater, r.d, r.pose, r.d, r.emit));
                }
            } catch (IOException e) {
                OrebitCommon.LOGGER.warn("[Orebit/submerge] result write failed: {}", e.toString());
            }
            OrebitCommon.LOGGER.info(
                    "[Orebit/submerge] RESULT plannerBar={} physicsBar={} mismatches={}",
                    MovementContext.EYE_SUBMERGE_MIN_AMOUNT,
                    physicsBar == Integer.MAX_VALUE ? "none" : physicsBar, mismatches);
        }
    }
}
