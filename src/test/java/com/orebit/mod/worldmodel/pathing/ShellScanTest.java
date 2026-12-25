package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.state.BlockState;

/**
 * {@link BlockPathfinder#SHELL_SCAN} on whole searches. A refused cell is never reopened, so what has to be shown is
 * that no route is lost: on the flood scenes and on random land and deep-water worlds, with and without editing.
 */
class ShellScanTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MiningModel.buildTable();
    }

    @AfterEach
    void restore() {
        BlockPathfinder.SHELL_SCAN = true;
    }

    private static BlockPathPlan search(NavGridView g, BlockPos from, BlockPos to, BotCaps caps, boolean scan) {
        BlockPathfinder.SHELL_SCAN = scan;
        BlockPathPlan plan = BlockPathfinder.findPath(g, from, to, caps, null);
        return BlockPathfinder.lastWasPartial() ? null : plan;
    }

    @Test
    void everyFloodSceneIsSolved() {
        for (FloodScenes.Scene s : FloodScenes.all().values()) {
            BlockPathPlan plan = search(s.build(), s.start(), s.goal(), s.caps(), true);
            assertNotNull(plan, s.name());
        }
    }

    /** The lake: at most half the nodes, for a route at most 3% dearer. */
    @Test
    void theLakeIsScannedAlongItsSurface() {
        FloodScenes.Scene s = FloodScenes.all().get("LAKE");
        NavGridView g = s.build();
        float plain = search(g, s.start(), s.goal(), s.caps(), false).cost();
        int plainNodes = BlockPathfinder.lastExpansions();
        assertEquals(0, BlockPathfinder.lastShellRefused(), "switched off");
        float scan = search(g, s.start(), s.goal(), s.caps(), true).cost();
        assertTrue(BlockPathfinder.lastShellRefused() > 1000, "refused " + BlockPathfinder.lastShellRefused());
        assertTrue(BlockPathfinder.lastExpansions() < 0.5f * plainNodes, BlockPathfinder.lastExpansions() + " of " + plainNodes);
        assertTrue(scan <= 1.03f * plain, scan + " vs " + plain);
    }

    /**
     * The only way down is a water shaft one block wide, a few blocks further from the goal than the start is. An
     * upright swimmer goes up and down in it as in the middle of a lake; only the lying-down moves tell them apart.
     */
    @Test
    void aWaterShaftOneBlockWideIsNotTheInsideOfALake() {
        NavGridView g = FloodScenes.build((x, y, z) -> {
            if (x == 0 && z == 34 && y >= 2 && y <= 20) return FloodScenes.WATER;
            boolean room = Math.abs(x) <= 2 && z >= 28 && z <= 34 && y >= 21 && y <= 24;
            boolean cave = x >= 0 && x <= 30 && z >= -20 && z <= 34 && y >= 2 && y <= 5;
            return room || cave ? FloodScenes.AIR : FloodScenes.STONE;
        });
        BlockPos from = new BlockPos(0, 20, 30), to = new BlockPos(30, 1, -20);
        BlockPathPlan plain = search(g, from, to, FloodScenes.MOVE_CAPS, false);
        assertNotNull(plain, "without the scan");
        BlockPathPlan scan = search(g, from, to, FloodScenes.MOVE_CAPS, true);
        assertNotNull(scan, "with the scan");
        assertEquals(plain.cost(), scan.cost(), 0.01f);
    }

    @Test
    void noRouteIsLostOnRandomLand() {
        for (int seed = 1; seed <= 30; seed++) {
            FloodScenes.BlockFn world = randomLand(seed);
            NavGridView g = FloodScenes.build(world, -3, 2);
            Random r = new Random(seed * 31L);
            for (int k = 0; k < 4; k++) {
                BlockPos from = randomFloor(world, r), to = randomFloor(world, r);
                compare(g, from, to, k % 2 == 0 ? FloodScenes.MOVE_CAPS : BotCaps.BREAK_PLACE, "land " + seed + "." + k);
            }
        }
    }

    @Test
    void noRouteIsLostInRandomDeepWater() {
        int refused = 0;
        for (int seed = 1; seed <= 12; seed++) {
            Random r = new Random(seed * 7919L);
            FloodScenes.BlockFn world = deepWater(r);
            NavGridView g = FloodScenes.build(world);
            for (int k = 0; k < 4; k++) {
                BlockPos from = randomWater(world, r), to = randomWater(world, r);
                compare(g, from, to, k % 2 == 0 ? FloodScenes.MOVE_CAPS : BotCaps.BREAK_PLACE, "water " + seed + "." + k);
                refused += BlockPathfinder.lastShellRefused();
            }
        }
        assertTrue(refused > 1000, "the scan must have been at work: " + refused);
    }

    /**
     * The search memory is kept per thread and reused. A search on a thread that has just filled it must do exactly what
     * it does on a new thread, whose memory is all zeros.
     */
    @Test
    void theSameSearchTwiceIsTheSameSearch() throws InterruptedException {
        FloodScenes.Scene lake = FloodScenes.all().get("LAKE");
        NavGridView lakeGrid = lake.build();
        StringBuilder differ = new StringBuilder();
        for (int seed = 1; seed <= 12; seed++) {
            Random r = new Random(seed * 7919L);
            FloodScenes.BlockFn water = deepWater(r), land = randomLand(seed);
            BlockPos a = randomWater(water, r), b = randomWater(water, r), c = randomFloor(land, r), d = randomFloor(land, r);
            NavGridView[] grids = {FloodScenes.build(water), FloodScenes.build(land, -3, 2)};
            BlockPos[][] ends = {{a, b}, {c, d}};
            for (int k = 0; k < 2; k++) {
                final NavGridView g = grids[k];
                final BlockPos from = ends[k][0], to = ends[k][1];
                String[] fresh = new String[1];
                Thread t = new Thread(() -> fresh[0] = outcome(g, from, to));
                t.start();
                t.join();
                search(lakeGrid, lake.start(), lake.goal(), lake.caps(), true);
                String used = outcome(g, from, to);
                if (!used.equals(fresh[0])) {
                    differ.append(k == 0 ? "\nwater " : "\nland ").append(seed).append(": new thread ").append(fresh[0])
                            .append(", used thread ").append(used);
                }
            }
        }
        assertEquals("", differ.toString());
    }

    private static String outcome(NavGridView g, BlockPos from, BlockPos to) {
        BlockPathPlan plan = search(g, from, to, FloodScenes.MOVE_CAPS, true);
        return BlockPathfinder.lastExpansions() + " nodes, " + BlockPathfinder.lastShellRefused() + " refused, cost "
                + (plan == null ? "none" : plan.cost());
    }

    /**
     * STUDY CASE, kept to be improved (picture and explanation: internal_docs/STUDY-shell-scan-detour.html). The worst
     * of 600 random deep-water routes: 86% dearer with the scan, string pulling included. The way out is a 3x3 hole 9
     * blocks straight west of the start while the goal is mostly north, so the swim to it is refused; feeling along the
     * wall instead makes the hole look dearer than climbing over the wall. String pulling cannot get from the one way
     * round to the other. The upper limit only keeps it from getting worse: lower it when the scan gets better.
     */
    @Test
    void studyCaseTheHoleOffToTheSide() {
        Random r = new Random(42 * 7919L);
        FloodScenes.BlockFn world = deepWater(r);
        BlockPos from = randomWater(world, r), to = randomWater(world, r);
        assertEquals(new BlockPos(13, 3, 8), from);
        assertEquals(new BlockPos(1, 8, -16), to);
        NavGridView g = FloodScenes.build(world);
        assertEquals(141.6f, search(g, from, to, FloodScenes.MOVE_CAPS, false).cost(), 1f);
        BlockPathPlan scan = search(g, from, to, FloodScenes.MOVE_CAPS, true);
        assertNotNull(scan);
        assertTrue(scan.cost() < 264f, "cost " + scan.cost());
    }

    private static void compare(NavGridView g, BlockPos from, BlockPos to, BotCaps caps, String what) {
        if (search(g, from, to, caps, false) != null) assertNotNull(search(g, from, to, caps, true), what);
    }

    // ---- worlds ------------------------------------------------------------------------------------------

    static final int R_LO = -32 + 8, R_HI = 47 - 8;

    /** Floor with random walls, ponds and steps (by KarenTheHuman, PR #1). */
    static FloodScenes.BlockFn randomLand(long seed) {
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

    static BlockPos randomFloor(FloodScenes.BlockFn fn, Random r) {
        for (int tries = 0; tries < 50; tries++) {
            int x = R_LO + r.nextInt(R_HI - R_LO + 1), z = R_LO + r.nextInt(R_HI - R_LO + 1);
            BlockState floor = fn.at(x, 4, z), feet = fn.at(x, 5, z);
            if (floor == FloodScenes.STONE && feet == FloodScenes.AIR) return new BlockPos(x, 4, z);
        }
        return null;
    }

    /** A deep basin (41x41x26) with rocks, and two walls from the bed to the surface with one 3x3 hole each. */
    static FloodScenes.BlockFn deepWater(Random r) {
        final int n = 41, h = 26;
        final boolean[] rock = new boolean[n * n * h];
        for (int b = 0; b < 14; b++) {
            int x0 = r.nextInt(n), z0 = r.nextInt(n), y0 = r.nextInt(h);
            int x1 = Math.min(n, x0 + 2 + r.nextInt(9)), z1 = Math.min(n, z0 + 2 + r.nextInt(9));
            int y1 = Math.min(h, y0 + 2 + r.nextInt(14));
            for (int x = x0; x < x1; x++) for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) rock[(y * n + z) * n + x] = true;
        }
        for (int w = 0; w < 2; w++) {
            boolean alongX = r.nextBoolean();
            int at = 8 + r.nextInt(25), hx = 1 + r.nextInt(38), hy = 1 + r.nextInt(23);
            for (int u = 0; u < n; u++) for (int y = 0; y < h; y++) {
                rock[alongX ? (y * n + at) * n + u : (y * n + u) * n + at] = Math.abs(u - hx) > 1 || Math.abs(y - hy) > 1;
            }
        }
        return (x, y, z) -> {
            if (x < -20 || x > 20 || z < -20 || z > 20 || y <= 0) return y <= 30 ? FloodScenes.STONE : FloodScenes.AIR;
            if (y > h) return FloodScenes.AIR;
            return rock[((y - 1) * n + z + 20) * n + x + 20] ? FloodScenes.STONE : FloodScenes.WATER;
        };
    }

    static BlockPos randomWater(FloodScenes.BlockFn world, Random r) {
        while (true) {
            int x = r.nextInt(39) - 19, y = 1 + r.nextInt(22), z = r.nextInt(39) - 19;
            if (world.at(x, y, z) == FloodScenes.WATER && world.at(x, y + 1, z) == FloodScenes.WATER
                    && world.at(x, y + 2, z) == FloodScenes.WATER) return new BlockPos(x, y, z);
        }
    }
}
