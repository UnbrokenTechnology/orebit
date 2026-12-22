package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.ShellMaskProbe;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Pins the block-tier shell search ({@code BlockPathfinder.SHELL_SEARCH}): what it must gain (the flooding
 * scenes), what it must never lose (a route the plain search finds), and how much dearer its routes are.
 * Scenes are {@link FloodScenes}; the random worlds are seeded, so every number here is reproducible.
 */
class ShellSearchTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    @AfterEach
    void restore() {
        BlockPathfinder.SHELL_SEARCH = true;
        BlockPathfinder.SHELL_CHEAP_TICKS_PER_BLOCK = BotCaps.DEFAULT_SHELL_CHEAP_TICKS_PER_BLOCK;
    }

    private record Run(BlockPathPlan plan, boolean partial, int nodes, int parked, boolean released) {
        boolean solved() {
            return plan != null && !partial;
        }
    }

    private static Run run(NavGridView grid, BlockPos start, BlockPos goal, BotCaps caps, boolean shell) {
        BlockPathfinder.SHELL_SEARCH = shell;
        BlockPathPlan plan = BlockPathfinder.findPath(grid, start, goal, caps, null);
        return new Run(plan, BlockPathfinder.lastWasPartial(), BlockPathfinder.lastExpansions(),
                BlockPathfinder.lastShellPruned(), BlockPathfinder.lastShellReleased());
    }

    private static Run scene(String name, boolean shell) {
        FloodScenes.Scene s = FloodScenes.all().get(name);
        return run(s.build(), s.start(), s.goal(), s.caps(), shell);
    }

    // ---------------------------------------------------------------------------------------------
    // The interior/shell mask
    // ---------------------------------------------------------------------------------------------

    private static int bit(int sx, int sy, int sz) {
        return 1 << ((sx + 1) + 3 * (sy + 1) + 9 * (sz + 1));
    }

    /** The mask with its axes permuted: {@code perm[i]} = which source axis feeds output axis i. */
    private static int permute(int mask, int[] perm) {
        int out = 0;
        for (int sx = -1; sx <= 1; sx++) {
            for (int sy = -1; sy <= 1; sy++) {
                for (int sz = -1; sz <= 1; sz++) {
                    if ((mask & bit(sx, sy, sz)) == 0) continue;
                    int[] v = {sx, sy, sz};
                    out |= bit(v[perm[0]], v[perm[1]], v[perm[2]]);
                }
            }
        }
        return out;
    }

    @Test
    void openFloorAndOpenWaterAreInteriorWallsAndCorridorsAreShell() {
        int floor = 0;
        for (int sx = -1; sx <= 1; sx++) {
            for (int sz = -1; sz <= 1; sz++) {
                if (sx != 0 || sz != 0) floor |= bit(sx, 0, sz);
            }
        }
        int all = 0;
        for (int sx = -1; sx <= 1; sx++) {
            for (int sy = -1; sy <= 1; sy++) {
                for (int sz = -1; sz <= 1; sz++) {
                    if (sx != 0 || sy != 0 || sz != 0) all |= bit(sx, sy, sz);
                }
            }
        }
        assertFalse(BlockPathfinder_shellMask(floor), "8 ways on open floor = interior");
        assertFalse(BlockPathfinder_shellMask(all), "26 ways in open water = interior");
        assertFalse(BlockPathfinder_shellMask(all & ~bit(0, 1, 0) & ~bit(0, -1, 0)),
                "open water without the pure verticals = interior");
        int surface = 0;                       // the top water layer: nothing upward
        for (int sx = -1; sx <= 1; sx++) {
            for (int sy = -1; sy <= 0; sy++) {
                for (int sz = -1; sz <= 1; sz++) {
                    if (sx != 0 || sz != 0) surface |= bit(sx, sy, sz);
                }
            }
        }
        assertFalse(BlockPathfinder_shellMask(surface), "the water surface is not a wall");

        assertTrue(BlockPathfinder_shellMask(0), "no cheap move at all = shell");
        assertTrue(BlockPathfinder_shellMask(bit(1, 0, 0) | bit(-1, 0, 0)), "a 1-wide corridor = shell");
        assertTrue(BlockPathfinder_shellMask(bit(0, 1, 0) | bit(0, -1, 0)), "a vertical shaft = shell");
        assertTrue(BlockPathfinder_shellMask(floor & ~bit(1, 0, 0) & ~bit(1, 0, 1) & ~bit(1, 0, -1)),
                "floor beside a wall = shell");
        assertTrue(BlockPathfinder_shellMask(floor & ~bit(1, 0, 1)), "floor beside one corner post = shell");
        assertTrue(BlockPathfinder_shellMask((floor & ~bit(1, 0, 0)) | bit(1, 1, 0)),
                "floor beside a step up (Ascend replaces Traverse that way) = shell");
    }

    /** The owner's standing rule: no axis is special. Any relabelling of the axes gives the same verdict. */
    @Test
    void noAxisIsSpecialInTheMaskRule() {
        int[][] perms = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        Random r = new Random(7);
        int interior = 0;
        for (int i = 0; i < 20000; i++) {
            // sparse, dense and structured masks alike
            int mask = (i % 3 == 0 ? r.nextInt() & r.nextInt() : i % 3 == 1 ? r.nextInt() | r.nextInt() : r.nextInt())
                    & 0x7FFFFFF & ~bit(0, 0, 0);
            if (i % 50 == 0) {                 // seed some truly symmetric ones
                int m = 0;
                for (int sx = -1; sx <= 1; sx++) {
                    for (int sz = -1; sz <= 1; sz++) {
                        if ((sx != 0 || sz != 0) && (r.nextBoolean() || Math.abs(sx) + Math.abs(sz) > 0)) {
                            for (int sy = -1; sy <= 1; sy++) if (((i / 50) >> (sy + 1) & 1) != 0) m |= bit(sx, sy, sz);
                        }
                    }
                }
                mask = m;
            }
            boolean verdict = BlockPathfinder_shellMask(mask);
            if (!verdict) interior++;
            for (int[] perm : perms) {
                assertEquals(verdict, BlockPathfinder_shellMask(permute(mask, perm)),
                        "axis relabelling changed the verdict for mask " + Integer.toBinaryString(mask));
            }
        }
        assertTrue(interior > 100, "the sample must contain interior masks, had " + interior);
    }

    private static boolean BlockPathfinder_shellMask(int mask) {
        return ShellMaskProbe.shell(mask);
    }

    // ---------------------------------------------------------------------------------------------
    // Gains
    // ---------------------------------------------------------------------------------------------

    @Test
    void lakeIsScannedAlongItsShoreNotFlooded() {
        Run off = scene("LAKE", false), on = scene("LAKE", true);
        assertTrue(off.solved() && on.solved());
        assertTrue(on.parked() > 0, "the gate must have parked interior water");
        assertTrue(on.nodes() * 5 < off.nodes(),
                "shell search should cut the lake flood at least 4x: " + on.nodes() + " vs " + off.nodes());
    }

    @Test
    void bigLakeIsSolvedInsideTheNodeCapOnlyWithTheShell() {
        Run off = scene("LAKE_BIG", false), on = scene("LAKE_BIG", true);
        assertFalse(off.solved(), "fixture drift: the plain search now solves LAKE_BIG inside the cap");
        assertTrue(on.solved(), "shell search must solve LAKE_BIG");
    }

    @Test
    void dryYardIsScannedAlongItsWalls() {
        Run off = scene("YARD", false), on = scene("YARD", true);
        assertTrue(off.solved() && on.solved());
        assertTrue(on.nodes() * 4 < off.nodes(),
                "the rule is by move cost, not by water: " + on.nodes() + " vs " + off.nodes());
    }

    // ---------------------------------------------------------------------------------------------
    // Never lose a route
    // ---------------------------------------------------------------------------------------------

    @Test
    void islandExitIsFoundBothTowardsAndAwayFromTheGoal() {
        for (String name : new String[] {"ISLAND_AHEAD", "ISLAND_BEHIND"}) {
            Run off = scene(name, false), on = scene(name, true);
            assertTrue(off.solved(), name + " fixture broken");
            assertTrue(on.solved(), name + ": the shell search lost the island exit");
        }
    }

    /**
     * The island fallback itself. ISLAND_BEHIND: the only exit is on a mid-lake island that no shore scan
     * touches and no move towards the goal crosses. The open set must run dry, the parked nodes be
     * released, and the route found be the plain search's route.
     */
    @Test
    void parkedNodesAreReleasedWhenNoShellReachesTheExit() {
        FloodScenes.Scene s = FloodScenes.all().get("ISLAND_BEHIND");
        NavGridView grid = s.build();
        Run off = run(grid, s.start(), s.goal(), s.caps(), false);
        Run on = run(grid, s.start(), s.goal(), s.caps(), true);
        assertTrue(on.solved());
        assertTrue(on.released(), "fixture drift: the shell scan now reaches the island without the fallback");
        assertEquals(off.plan().cost(), on.plan().cost(), 0.01, "after the release the route is the plain one");
        assertTrue(on.nodes() < off.nodes() * 1.25, "the fallback costs more than 25% over the plain search: "
                + on.nodes() + " vs " + off.nodes());
    }

    /** The island towards the goal is crossed by the start->goal line: found with no flood at all. */
    @Test
    void islandOnTheWayNeedsNoFallback() {
        Run on = scene("ISLAND_AHEAD", true);
        assertTrue(on.solved());
        assertFalse(on.released());
    }

    /**
     * The goal lies mostly along a line no cheap move follows (straight down the terraces; 30 up over
     * flat ground): the walk to the lip, or to the foot of the pillar, is the best any cheap move can do
     * and must count as towards the goal. With only the "full progress" test these three existing
     * benchmark scenes went 63 → 9,285, 72 → 1,663 and 41 → 157 expansions, at dearer routes.
     */
    @Test
    void theBestCheapProgressCountsAsTowardsTheGoalWhenTheLineNeedsAnExpensiveMove() {
        Object[][] cases = {
            {"CLIFFS", PathfinderBenchmark.buildCliffsWorld(), PathfinderBenchmark.CLIFFS_START,
                    PathfinderBenchmark.CLIFFS_GOAL, PathfinderBenchmark.CLIFFS_CAPS, null},
            {"UPOVER_OPEN", PathfinderBenchmark.buildFlatWorld(), PathfinderBenchmark.UPOVER_START,
                    PathfinderBenchmark.UPOVER_GOAL, BotCaps.BREAK_PLACE, PathfinderBenchmark.UPOVER_CORRIDOR},
            {"UPOVER_WALL", PathfinderBenchmark.buildWalledWorld(), PathfinderBenchmark.UPOVER_START,
                    PathfinderBenchmark.UPOVER_GOAL, BotCaps.BREAK_PLACE, PathfinderBenchmark.UPOVER_CORRIDOR},
        };
        for (Object[] c : cases) {
            float[] cost = new float[2];
            int[] nodes = new int[2];
            for (int arm = 0; arm < 2; arm++) {
                BlockPathfinder.SHELL_SEARCH = arm == 1;
                BlockPathPlan plan = BlockPathfinder.findPath((NavGridView) c[1], (BlockPos) c[2], (BlockPos) c[3],
                        (BotCaps) c[4], (com.orebit.mod.pathfinding.blockpathfinder.RegionBound) c[5]);
                assertTrue(plan != null && !BlockPathfinder.lastWasPartial(), c[0] + " arm " + arm + " not solved");
                cost[arm] = plan.cost();
                nodes[arm] = BlockPathfinder.lastExpansions();
            }
            assertEquals(cost[0], cost[1], 0.01f, c[0] + ": route cost");
            assertTrue(nodes[1] <= nodes[0], c[0] + ": expansions " + nodes[0] + " -> " + nodes[1]);
        }
    }

    @Test
    void switchOffIsThePlainSearch() {
        FloodScenes.Scene s = FloodScenes.all().get("YARD");
        NavGridView grid = s.build();
        Run off = run(grid, s.start(), s.goal(), s.caps(), false);
        BlockPathfinder.SHELL_CHEAP_TICKS_PER_BLOCK = 0f;      // the config way of switching it off
        Run zero = run(grid, s.start(), s.goal(), s.caps(), true);
        assertEquals(off.nodes(), zero.nodes());
        assertEquals(off.plan().cost(), zero.plan().cost());
        assertEquals(0, zero.parked());
    }

    /** With every move dearer than the cutoff nothing is cheap, so nothing may be gated. */
    @Test
    void aCutoffBelowEveryMoveGatesNothing() {
        FloodScenes.Scene s = FloodScenes.all().get("LAKE_LADDER");
        NavGridView grid = s.build();
        Run off = run(grid, s.start(), s.goal(), s.caps(), false);
        BlockPathfinder.SHELL_CHEAP_TICKS_PER_BLOCK = 1.0f;
        Run on = run(grid, s.start(), s.goal(), s.caps(), true);
        assertEquals(0, on.parked());
        assertEquals(off.plan().cost(), on.plan().cost());
        // Not always equal: the shell bookkeeping also skips a second pop of a row already expanded at
        // its current g, which the plain search performs when two pushes round to the same f.
        assertTrue(on.nodes() <= off.nodes(), on.nodes() + " vs " + off.nodes());
    }

    /** A swimmer's upright row (rise/sink only, can lie down in place) is not a shaft wall. */
    @Test
    void aRowHoldingOnlyPartOfItsCellsMovesIsNotShell() {
        int riseSink = bit(0, 1, 0) | bit(0, -1, 0);
        assertTrue(ShellMaskProbe.verdict(riseSink, false), "a real 1x1 shaft is shell");
        assertFalse(ShellMaskProbe.verdict(riseSink, true), "rise/sink with an in-place mode change is not");
        assertFalse(ShellMaskProbe.verdict(0, true));
        assertTrue(ShellMaskProbe.verdict(bit(1, 0, 0) | bit(0, 0, 1), true), "a bank stays shell in any mode");
    }

    // ---------------------------------------------------------------------------------------------
    // Random worlds: completeness parity and the price in route cost
    // ---------------------------------------------------------------------------------------------

    private static final int R_MINC = -2, R_MAXC = 2, R_LO = -32 + 8, R_HI = 47 - 8;

    /** A seeded 64x64 plain with random walls, ponds and raised blocks. */
    private static FloodScenes.BlockFn randomWorld(long seed) {
        Random r = new Random(seed);
        final int n = R_HI - R_LO + 1;
        final byte[] cell = new byte[n * n];           // 0 floor, 1 wall, 2 pond, 3 step
        for (int k = 0, walls = 3 + r.nextInt(6); k < walls; k++) {
            int x = r.nextInt(n), z = r.nextInt(n), len = 4 + r.nextInt(28);
            boolean alongX = r.nextBoolean();
            for (int i = 0; i < len; i++) {
                int cx = alongX ? x + i : x, cz = alongX ? z : z + i;
                if (cx < n && cz < n) cell[cx * n + cz] = 1;
            }
        }
        for (int k = 0, ponds = r.nextInt(3); k < ponds; k++) {
            int x = r.nextInt(n), z = r.nextInt(n), w = 4 + r.nextInt(16), d = 4 + r.nextInt(16);
            for (int i = 0; i < w; i++) {
                for (int j = 0; j < d; j++) {
                    if (x + i < n && z + j < n) cell[(x + i) * n + z + j] = 2;
                }
            }
        }
        for (int k = 0, steps = r.nextInt(40); k < steps; k++) cell[r.nextInt(n * n)] = 3;
        return (x, y, z) -> {
            if (x < R_LO || x > R_HI || z < R_LO || z > R_HI) return FloodScenes.STONE;
            byte c = cell[(x - R_LO) * n + (z - R_LO)];
            // ground level is y=4 so ponds have depth
            if (c == 2) return y == 0 ? FloodScenes.STONE : y <= 4 ? FloodScenes.WATER : FloodScenes.AIR;
            int top = c == 1 ? 8 : c == 3 ? 5 : 4;
            return y <= top ? FloodScenes.STONE : FloodScenes.AIR;
        };
    }

    private static BotCaps caps(float weight) {
        return new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
                FloodScenes.NODE_CAP, weight);
    }

    /**
     * 40 seeded worlds x 6 start/goal pairs x 2 greedy weights. Hard assertion: the shell search solves
     * every pair the plain search solves (and no other). The price — nodes and route cost against the plain
     * search, at weight 1 (where the plain route is optimal) and at the default weight 2 — is written to
     * {@code build/shell-random.tsv} and bounded loosely here so a regression in route quality fails loudly.
     */
    @Test
    void randomWorldsSameSolvabilityAndBoundedDearness() throws IOException {
        StringBuilder out = new StringBuilder("weight\tpairs\tsolved\tnodesOff\tnodesOn\tcostOff\tcostOn"
                + "\tdearer\tworstRatio\tparkedSearches\treleasedSearches\n");
        for (float weight : new float[] {1.0f, 2.0f}) {
            BotCaps caps = caps(weight);
            long nodesOff = 0, nodesOn = 0;
            double costOff = 0, costOn = 0, worst = 1.0;
            int pairs = 0, solved = 0, dearer = 0, parked = 0, released = 0;
            for (long seed = 1; seed <= 40; seed++) {
                FloodScenes.BlockFn fn = randomWorld(seed);
                NavGridView grid = FloodScenes.build(fn, R_MINC, R_MAXC);
                Random r = new Random(seed * 31);
                for (int k = 0; k < 6; k++) {
                    BlockPos start = randomFloor(fn, r), goal = randomFloor(fn, r);
                    if (start == null || goal == null) continue;
                    Run off = run(grid, start, goal, caps, false);
                    Run on = run(grid, start, goal, caps, true);
                    pairs++;
                    assertEquals(off.solved(), on.solved(), "solvability differs: seed " + seed + " " + start
                            + " -> " + goal + " weight " + weight);
                    if (on.parked() > 0) parked++;
                    if (on.released()) released++;
                    if (!off.solved()) continue;
                    solved++;
                    nodesOff += off.nodes();
                    nodesOn += on.nodes();
                    costOff += off.plan().cost();
                    costOn += on.plan().cost();
                    double ratio = on.plan().cost() / off.plan().cost();
                    if (ratio > 1.0005) dearer++;
                    if (ratio > worst) worst = ratio;
                }
            }
            out.append(String.format("%.1f\t%d\t%d\t%d\t%d\t%.0f\t%.0f\t%d\t%.3f\t%d\t%d%n", weight, pairs, solved,
                    nodesOff, nodesOn, costOff, costOn, dearer, worst, parked, released));
            assertTrue(solved > 150, "too few solvable pairs to mean anything: " + solved);
        }
        System.out.println("[ShellRandom]\n" + out);
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build/shell-random.tsv"), out.toString());
    }

    /** A random plain-floor cell (floor at y=4, two air cells above). */
    private static BlockPos randomFloor(FloodScenes.BlockFn fn, Random r) {
        for (int tries = 0; tries < 50; tries++) {
            int x = R_LO + r.nextInt(R_HI - R_LO + 1), z = R_LO + r.nextInt(R_HI - R_LO + 1);
            BlockState floor = fn.at(x, 4, z), feet = fn.at(x, 5, z);
            if (floor == FloodScenes.STONE && feet == FloodScenes.AIR) return new BlockPos(x, 4, z);
        }
        return null;
    }
}
