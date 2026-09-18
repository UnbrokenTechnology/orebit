package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.StepEdits;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

/**
 * Byte-identity harness for the depth-byte consumers ({@code Fall}'s fast paths, {@code WalkOff}'s reject,
 * {@code Parkour}'s down-scan reject, {@code Climb}'s standability guard, {@code CuboidExtractor}'s
 * run-chain column mode) over EVERY {@link PathfinderBenchmark} scenario — the 22 fixtures the suite
 * times, built exactly as the benchmark builds them and searched exactly as its measured op does (the
 * MULTI four-search sequence and the SETUP_MACRO cuboid-bound shape included). Three claims, each a
 * comparison of a {@link Result} record (expansions, found/partial/budget-hit status, bit-exact cost,
 * per-step waypoint + movement + break/place edits):
 * <ul>
 *   <li><b>maintained == erased</b> (the historical claim): a search over a depth-MAINTAINED grid must equal
 *       the same search over the same grid with its depth erased to UNKNOWN (the single-section-producer
 *       regime, every consumer legacy-scanning). Run under the NIBBLE layout and under the BITS layout (in
 *       each of {@code Fall}'s three window-skip shapes).</li>
 *   <li><b>bits == nibble</b> (gate 1 of the water-surface-flood arc): the same fixture rebuilt under the
 *       BITS layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS}) and searched with the bit consumers — in each
 *       {@link Fall#DEEP_MODE} — must equal the NIBBLE-layout search. Same JVM: flip the static, rebuild the
 *       fixture (a grid is built and read under one layout), search, compare.</li>
 *   <li><b>JUMP_CLEAR on == off</b> (gate 2): under the BITS layout, each of the four
 *       {@code JUMP_CLEAR_*} consumer flags alone, and all four together, must reproduce the all-off
 *       search on every fixture — the fast-path-ACCEPT contract ({@link JumpClearArm}).</li>
 * </ul>
 * Every consumer's fast path is a memoization of a predicate the legacy scans already evaluate over the same
 * resident data (a set DEEP bit certifies cells the scan steps through; STANDABLE_BELOW is the scan's own
 * standability test), so any divergence is a bug, not a tuning question. ({@code DepthNibbleTest} proves
 * the stored values themselves brute-force-exact; this proves the CONSUMERS translate them into identical
 * search behaviour.) The one known non-identity is deliberate and absent from every fixture: the nibble's
 * job 2 emitted a trample-unsafe (farmland / turtle-egg) landing that the legacy scan refuses, and no
 * fixture has such a block.
 */
class DepthIdentityTest {

    private static boolean bootstrapped;
    private static boolean savedLogTiming;
    private static boolean savedDebug;

    @BeforeAll
    static void boot() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
        savedLogTiming = BlockPathfinder.LOG_TIMING;
        savedDebug = Debug.ENABLED;
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    @AfterAll
    static void restore() {
        BlockPathfinder.LOG_TIMING = savedLogTiming;
        Debug.ENABLED = savedDebug;
    }

    /** How the benchmark's measured op drives the scenario (its {@code KIND_*} dispatch). */
    private enum Kind { PLAIN, MULTI, SETUP, SETUP_MACRO }

    private record Scenario(String name, Supplier<NavGridView> view, BlockPos start, BlockPos goal,
                            RegionBound corridor, BotCaps caps, Kind kind) { }

    private static Scenario sc(String name, Supplier<NavGridView> view, BlockPos start, BlockPos goal,
                               RegionBound corridor, BotCaps caps) {
        return new Scenario(name, view, start, goal, corridor, caps, Kind.PLAIN);
    }

    /** The benchmark's scenario table, one entry per {@code @Param scenario} value, in its order. */
    private static List<Scenario> scenarios() {
        List<Scenario> s = new ArrayList<>();
        s.add(sc("TOWER", PathfinderBenchmark::buildFlatWorld,
                new BlockPos(8, 0, 8), new BlockPos(8, 30, 8), new RegionBound(-1, 17, 0, 33, -1, 17),
                BotCaps.BREAK_PLACE));
        s.add(sc("OPEN", PathfinderBenchmark::buildFlatWorld,
                new BlockPos(8, 0, 8), new BlockPos(50, 0, 50), null, BotCaps.BREAK_PLACE));
        s.add(sc("UPOVER_OPEN", PathfinderBenchmark::buildFlatWorld,
                PathfinderBenchmark.UPOVER_START, PathfinderBenchmark.UPOVER_GOAL,
                PathfinderBenchmark.UPOVER_CORRIDOR, BotCaps.BREAK_PLACE));
        s.add(sc("UPOVER_WALL", PathfinderBenchmark::buildWalledWorld,
                PathfinderBenchmark.UPOVER_START, PathfinderBenchmark.UPOVER_GOAL,
                PathfinderBenchmark.UPOVER_CORRIDOR, BotCaps.BREAK_PLACE));
        s.add(sc("SHORT", PathfinderBenchmark::buildFlatWorld,
                PathfinderBenchmark.SHORT_START, PathfinderBenchmark.SHORT_GOAL, null, BotCaps.BREAK_PLACE));
        s.add(new Scenario("MULTI", PathfinderBenchmark::buildFlatWorld,
                PathfinderBenchmark.SHORT_START, PathfinderBenchmark.SHORT_GOAL, null, BotCaps.BREAK_PLACE,
                Kind.MULTI));
        // FLOOD — the open-air pillar cone (10001 pops): the proven-none branch en masse, plus
        // edit-bearing chains that must route Fall back to the legacy scan (the edits-disjoint gate).
        s.add(sc("FLOOD", PathfinderBenchmark::buildFlatWorld,
                new BlockPos(8, 0, 8), new BlockPos(8, 100, 8), null, BotCaps.BREAK_PLACE));
        // CLIFFS — the targeted Fall-heavy shape: terrace-edge pops with deep open cardinals. Walk-only +
        // damage-immune caps, matching the benchmark (see PathfinderBenchmark.CLIFFS_CAPS).
        s.add(sc("CLIFFS", PathfinderBenchmark::buildCliffsWorld,
                PathfinderBenchmark.CLIFFS_START, PathfinderBenchmark.CLIFFS_GOAL, null,
                PathfinderBenchmark.CLIFFS_CAPS));
        s.add(sc("BRIDGE", PathfinderBenchmark::buildBridgeWorld,
                new BlockPos(8, 0, 8), PathfinderBenchmark.BRIDGE_GOAL, null, PathfinderBenchmark.PLACE_ONLY_CAPS));
        s.add(sc("SPIRAL", PathfinderBenchmark::buildSpiralWorld,
                PathfinderBenchmark.SPIRAL_START, PathfinderBenchmark.SPIRAL_GOAL,
                PathfinderBenchmark.SPIRAL_CORRIDOR, PathfinderBenchmark.PLACE_ONLY_CAPS));
        s.add(new Scenario("SETUP", PathfinderBenchmark::buildFlatWorld,
                PathfinderBenchmark.SETUP_START, PathfinderBenchmark.SETUP_GOAL, null, BotCaps.BREAK_PLACE,
                Kind.SETUP));
        s.add(new Scenario("SETUP_MACRO", PathfinderBenchmark::buildFlatWorld,
                PathfinderBenchmark.SETUP_START, PathfinderBenchmark.SETUP_GOAL,
                PathfinderBenchmark.SETUP_CORRIDOR, BotCaps.BREAK_PLACE, Kind.SETUP_MACRO));
        s.add(sc("SWIMPOOL", PathfinderBenchmark::buildPoolWorld,
                PathfinderBenchmark.SWIMPOOL_START, PathfinderBenchmark.SWIMPOOL_GOAL, null, BotCaps.DEFAULT));
        s.add(sc("SWIM1X1", PathfinderBenchmark::buildPoolWallWorld,
                PathfinderBenchmark.SWIMPOOL_START, PathfinderBenchmark.SWIM1X1_GOAL, null, BotCaps.DEFAULT));
        // SHORELINE — the water-refusal guard: every pop's cardinals scan ~197 cells to a refused seabed
        // landing; the only fixture whose Fall scans reach the water logic (and phase 2) at all.
        s.add(sc("SHORELINE", PathfinderBenchmark::buildShorelineWorld,
                PathfinderBenchmark.SHORELINE_START, PathfinderBenchmark.SHORELINE_GOAL, null,
                PathfinderBenchmark.SHORELINE_CAPS));
        s.add(sc("HATCHES", PathfinderBenchmark::buildHatchesWorld,
                PathfinderBenchmark.HATCHES_START, PathfinderBenchmark.HATCHES_GOAL, null,
                PathfinderBenchmark.HATCHES_CAPS));
        // LATTICE — ladder curtains over a void: the Climb guard's fixture (a ladder is a non-passable
        // climbable, transparent to the scan in both layouts).
        s.add(sc("LATTICE", PathfinderBenchmark::buildLatticeWorld,
                PathfinderBenchmark.LATTICE_START, PathfinderBenchmark.LATTICE_GOAL, null, BotCaps.DEFAULT));
        // GAPS — Parkour's emit path over a 24-deep void: the down-scan reject on every gap column.
        s.add(sc("GAPS", PathfinderBenchmark::buildGapsWorld,
                PathfinderBenchmark.GAPS_START, PathfinderBenchmark.GAPS_GOAL, null, BotCaps.DEFAULT));
        s.add(sc("QUARRY", PathfinderBenchmark::buildQuarryWorld,
                PathfinderBenchmark.QUARRY_START, PathfinderBenchmark.QUARRY_GOAL, null,
                PathfinderBenchmark.PLACE_ONLY_CAPS));
        // PLUNGE / CUSHION — the mortal deep drops: both scan phases, the hard refusal and the accepted
        // soft landing; the fixtures where the iterated DEEP_4 hops run past the phase-1 window.
        s.add(sc("PLUNGE", PathfinderBenchmark::buildPlungeWorld,
                PathfinderBenchmark.PLUNGE_START, PathfinderBenchmark.PLUNGE_GOAL, null, BotCaps.DEFAULT));
        s.add(sc("CUSHION", PathfinderBenchmark::buildCushionWorld,
                PathfinderBenchmark.CUSHION_START, PathfinderBenchmark.CUSHION_GOAL, null, BotCaps.DEFAULT));
        // COAST — the water-surface flood fixture: a mortal walk-only search that h drags into a 38-deep
        // ocean, whose interior swallows the 40k-node budget before the stair route is popped (until
        // gate 4 suppresses it). The one fixture whose pops are mostly IN water (the sanity run demands
        // >= 50% wet pops), i.e. depth bytes read over cells that are never scan-transparent.
        s.add(sc("COAST", () -> PathfinderBenchmark.buildCoastWorld(Blocks.WATER.defaultBlockState()),
                PathfinderBenchmark.COAST_START, PathfinderBenchmark.COAST_GOAL, null,
                PathfinderBenchmark.COAST_CAPS));
        return s;
    }

    /** Erase every section's depth bytes to UNKNOWN — the "same grid, never column-swept" regime. */
    private static void eraseDepth(NavGridView view) {
        Set<NavSection> seen = new HashSet<>(); // columns share section instances — erase each once
        for (NavSection[] column : view.sectionMap().values()) {
            for (NavSection s : column) {
                if (s != null && seen.add(s)) {
                    java.util.Arrays.fill(s.getTraversalGrid().depthRaw(), TraversalGrid.DEPTH_UNKNOWN_BYTE);
                }
            }
        }
    }

    private record Search(int expansions, boolean partial, boolean budgetHit, boolean found, int costBits,
                          List<String> steps) { }

    private record Result(List<Search> searches) { }

    private static Search capture(BlockPathPlan plan) {
        List<String> steps = new ArrayList<>();
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                BlockPos wp = plan.waypoint(i);
                StringBuilder sb = new StringBuilder();
                sb.append(wp.getX()).append(',').append(wp.getY()).append(',').append(wp.getZ())
                        .append('|').append(plan.movement(i).getClass().getSimpleName());
                StepEdits e = plan.edits(i);
                if (e != null) {
                    sb.append("|bk:");
                    for (int b = 0; b < e.breakCount(); b++) sb.append(e.breakAt(b)).append(';');
                    sb.append("pl:");
                    for (int p = 0; p < e.placeCount(); p++) sb.append(e.placeAt(p)).append(';');
                }
                steps.add(sb.toString());
            }
        }
        return new Search(BlockPathfinder.lastExpansions(), BlockPathfinder.lastWasPartial(),
                BlockPathfinder.lastWasBudgetHit(), plan != null,
                plan != null ? Float.floatToIntBits(plan.cost()) : 0, steps);
    }

    /** Drive {@code view} exactly as the benchmark's measured op drives the scenario's kind. */
    private static Result run(Scenario sc, NavGridView view) {
        List<Search> out = new ArrayList<>();
        switch (sc.kind()) {
            case MULTI -> {
                // Four consecutive searches — short, long, short, long — each over its OWN fresh view
                // (the benchmark wraps the prebuilt chunks per search; the chunk map is what matters).
                var chunks = view.sectionMap();
                out.add(capture(BlockPathfinder.findPath(new NavGridView(0, chunks),
                        PathfinderBenchmark.SHORT_START, PathfinderBenchmark.SHORT_GOAL, BotCaps.BREAK_PLACE, null)));
                out.add(capture(BlockPathfinder.findPath(new NavGridView(0, chunks),
                        PathfinderBenchmark.UPOVER_START, PathfinderBenchmark.UPOVER_GOAL, BotCaps.BREAK_PLACE,
                        PathfinderBenchmark.UPOVER_CORRIDOR)));
                out.add(capture(BlockPathfinder.findPath(new NavGridView(0, chunks),
                        PathfinderBenchmark.SHORT_START, PathfinderBenchmark.SHORT_GOAL, BotCaps.BREAK_PLACE, null)));
                out.add(capture(BlockPathfinder.findPath(new NavGridView(0, chunks),
                        PathfinderBenchmark.UPOVER_START, PathfinderBenchmark.UPOVER_GOAL, BotCaps.BREAK_PLACE,
                        PathfinderBenchmark.UPOVER_CORRIDOR)));
            }
            case SETUP_MACRO -> out.add(capture(BlockPathfinder.findPath(view, sc.start(), sc.goal(),
                    sc.caps(), null, sc.corridor(), null)));
            default -> out.add(capture(BlockPathfinder.findPath(view, sc.start(), sc.goal(), sc.caps(),
                    sc.corridor())));
        }
        return new Result(out);
    }

    /** Build the scenario under the current layout statics and search it. */
    private static Result maintained(Scenario sc) {
        return run(sc, sc.view().get());
    }

    /** Build the scenario under the current layout statics, erase its depth, and search it. */
    private static Result erased(Scenario sc) {
        NavGridView view = sc.view().get();
        eraseDepth(view);
        return run(sc, view);
    }

    /** Fall's two BITS-layout window-skip shapes (the gate-1 DEEP14 arm was deleted by gate 3, which
     *  repurposed its bit as SHELL — a bit the search does not read, so this identity is unchanged by it). */
    private static final int[] DEEP_MODES = { Fall.DEEP4_ITER, Fall.DEEP4_SINGLE };

    private static String modeName(int mode) {
        return switch (mode) {
            case Fall.DEEP4_ITER -> "DEEP4_ITER";
            default -> "DEEP4_SINGLE";
        };
    }

    /**
     * Shape guard so an identity can never pass vacuously: FLOOD must be the budget-exhausted partial flood
     * the benchmark's own sanity run demands (>= 9500 pops); COAST must be the budget-HIT partial water
     * flood its sanity run demands on the pre-gate-4 arm (the {@code COAST_MAX_NODES} cap exhausted — the
     * budget-hit flag set and at least {@code COAST_MAX_NODES} pops); every other scenario must be FOUND
     * and non-partial (the benchmark's sanity runs assert the same, SETUP/SETUP_MACRO included — the goal
     * sits inside the arrival tolerance, so the start pop terminates the search with a found plan).
     */
    private static void assertShape(Scenario sc, Result r) {
        Search s = r.searches().get(0);
        if ("FLOOD".equals(sc.name())) {
            assertEquals(true, s.partial(), "FLOOD must exhaust its budget (partial)");
            assertEquals(true, s.expansions() >= 9500, "FLOOD expanded only " + s.expansions());
        } else if ("COAST".equals(sc.name())) {
            assertEquals(true, s.partial(), "COAST must exhaust its budget in the water (partial)");
            assertEquals(true, s.budgetHit(), "COAST must hit its node budget (expansions=" + s.expansions() + ")");
            assertEquals(true, s.expansions() >= PathfinderBenchmark.COAST_MAX_NODES,
                    "COAST expanded only " + s.expansions() + " of a " + PathfinderBenchmark.COAST_MAX_NODES + " cap");
        } else {
            assertEquals(true, s.found(), sc.name() + " must find a path (fixture broken?)");
            assertEquals(false, s.partial(), sc.name() + " must not be partial");
        }
    }

    // ---- the historical claim, both layouts -------------------------------------------------------------

    @Test
    void nibbleMaintainedIsByteIdenticalToUnknown() {
        DepthArm.withLayout(false, () -> {
            for (Scenario sc : scenarios()) {
                Result m = maintained(sc);
                assertShape(sc, m);
                System.out.println("[DepthIdentityTest] " + sc.name() + " expansions="
                        + m.searches().get(0).expansions() + " found=" + m.searches().get(0).found()
                        + " partial=" + m.searches().get(0).partial()
                        + " steps=" + m.searches().get(0).steps().size());
                assertEquals(erased(sc), m,
                        sc.name() + ": nibble-maintained search diverged from the erased-to-UNKNOWN legacy scan");
            }
        });
    }

    @Test
    void bitsMaintainedIsByteIdenticalToUnknown() {
        for (int mode : DEEP_MODES) {
            DepthArm.withLayout(true, () -> {
                Fall.DEEP_MODE = mode;
                for (Scenario sc : scenarios()) {
                    assertEquals(erased(sc), maintained(sc), sc.name() + " [" + modeName(mode)
                            + "]: bits-maintained search diverged from the erased-to-UNKNOWN legacy scan");
                }
            });
        }
    }

    // ---- gate 2: every JUMP_CLEAR consumer is a fast-path ACCEPT — ON == OFF, bit for bit ------------

    private static final String[] JUMP_CLEAR_FLAGS = {
            "Parkour.JUMP_CLEAR_PRISMS", "DiagonalParkour.JUMP_CLEAR_ARC",
            "DiagonalAscend.JUMP_CLEAR_CORNERS", "Ascend.JUMP_CLEAR_TAKEOFF" };

    /**
     * Under the BITS layout (the only layout that maintains bit 1), every scenario searched with each
     * {@code JUMP_CLEAR_*} consumer flag ON alone, and with all four ON, must equal the all-OFF search —
     * expansions, status, cost bits and every step. A set bit replaces reads whose only contribution to a
     * transit sum is {@code +0f} (DESIGN-jump-clear-bit.md §5; the per-site proofs are in the movements),
     * so any divergence is a bug in a proof, never a tuning outcome. The fixture is built ONCE per scenario
     * (the flags read the grid, they do not shape it) and searched per arm; the shape guard keeps the
     * identity from passing vacuously on a broken fixture.
     */
    @Test
    void jumpClearConsumersAreByteIdenticalUnderBitsLayout() {
        DepthArm.withLayout(true, () -> {
            Fall.DEEP_MODE = Fall.DEEP4_ITER; // Fall reads no JUMP_CLEAR bit; any shape will do
            for (Scenario sc : scenarios()) {
                NavGridView view = sc.view().get();
                Result off = JumpClearArm.with(false, false, false, false, () -> run(sc, view));
                assertShape(sc, off);
                for (int f = 0; f < JUMP_CLEAR_FLAGS.length; f++) {
                    Result one = JumpClearArm.with(f == 0, f == 1, f == 2, f == 3, () -> run(sc, view));
                    assertEquals(off, one, sc.name() + " [" + JUMP_CLEAR_FLAGS[f]
                            + " alone]: JUMP_CLEAR fast path diverged from the per-cell walk");
                }
                Result all = JumpClearArm.with(true, true, true, true, () -> run(sc, view));
                assertEquals(off, all, sc.name()
                        + " [all four JUMP_CLEAR flags]: JUMP_CLEAR fast paths diverged from the per-cell walk");
            }
        });
    }

    // ---- gate 1: the bits layout reproduces the nibble layout's searches, in every DEEP_MODE -----------

    @Test
    void bitsLayoutIsByteIdenticalToNibbleLayout() {
        for (Scenario sc : scenarios()) {
            Result[] nibble = new Result[1];
            DepthArm.withLayout(false, () -> nibble[0] = maintained(sc));
            for (int mode : DEEP_MODES) {
                DepthArm.withLayout(true, () -> {
                    Fall.DEEP_MODE = mode;
                    assertEquals(nibble[0], maintained(sc), sc.name() + " [" + modeName(mode)
                            + "]: bits-layout search diverged from the nibble-layout search");
                });
            }
        }
    }
}
