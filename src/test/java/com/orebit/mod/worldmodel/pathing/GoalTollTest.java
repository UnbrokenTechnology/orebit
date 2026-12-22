package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.PathEdits;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.GoalToll;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.NavGridCuboidsView;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * The look at the goal ({@link GoalToll}): a platform in the air or a goal in solid rock is reached by one quick
 * route, and that route is taken only when nothing cheaper can exist.
 */
class GoalTollTest {

    private interface World { BlockState at(int x, int y, int z); }

    private static final BlockPos GOAL = new BlockPos(8, 30, 8);
    private static final BlockPos BELOW = new BlockPos(8, 0, 8), BESIDE = new BlockPos(20, 0, 8), ASIDE = new BlockPos(20, 0, 20);
    private static final RegionBound LOOK = new RegionBound(-24, 40, 0, 63, -24, 40);
    private static final RegionBound ROCK_EDGE = new RegionBound(-5, 19, 0, 20, -5, 19);
    private static final int LOOK_AFTER = BlockPathfinder.LOOK_AFTER;
    private static final boolean SHELL_SEARCH = BlockPathfinder.SHELL_SEARCH;

    private static BlockState air, stone, dirt, water, ladder;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
        MiningModel.buildTable(true, 0);
        air = Blocks.AIR.defaultBlockState();
        stone = Blocks.STONE.defaultBlockState();
        dirt = Blocks.DIRT.defaultBlockState();
        water = Blocks.WATER.defaultBlockState();
        ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.EAST);
    }

    @AfterEach
    void restore() {
        BlockPathfinder.LOOK_AFTER = LOOK_AFTER;
        BlockPathfinder.SHELL_SEARCH = SHELL_SEARCH;
    }

    /** Thousands of nodes before the look existed; the route costs the same. */
    @Test
    void platformTakesOneTowerNotThirty() {
        for (int radius : new int[] {1, 4, 10}) {
            NavGridView grid = world((x, y, z) -> y == 0 || platform(x, y, z, radius) ? stone : air);
            for (BlockPos start : new BlockPos[] {BELOW, BESIDE}) {
                BlockPathPlan plan = live(grid, start, GOAL, false);
                int nodes = BlockPathfinder.lastExpansions();
                assertNotNull(plan);
                assertTrue(nodes <= 150, "radius " + radius + ": " + nodes + " nodes");
                assertEquals(search(grid, start, GOAL, false, 1f, 1, 2, null, null).cost(), plan.cost(), 0.05f);
            }
        }
    }

    /** A goal thirty deep in stone ran out of its 10,000 nodes. */
    @Test
    void buriedGoalIsDugStraightTo() {
        NavGridView grid = world((x, y, z) -> y <= 45 ? stone : air);
        BlockPathPlan plan = live(grid, new BlockPos(13, 45, 8), new BlockPos(8, 15, 8), true);
        assertNotNull(plan);
        assertTrue(BlockPathfinder.lastExpansions() <= 250, BlockPathfinder.lastExpansions() + " nodes");
        assertEquals(4623.6f, plan.cost(), 0.1f); // 28 levels at one broken block each, the 4 aside at two
    }

    /** Cheaper ways up beside the platform: looking at once must not settle for the tower. */
    @Test
    void cheaperWaysUpAreStillTaken() {
        assertStillTaken("ladder", (x, y, z) -> x == 13 && z == 8 && y >= 15 && y <= 30 ? ladder : air);
        assertStillTaken("water", (x, y, z) -> x == 14 && z == 8 && y >= 1 && y <= 30 ? water : air);
        assertStillTaken("half tower", (x, y, z) -> z == 8 && (x == 14 && y <= 20 || x == 15 && y <= 10) ? stone : air);
        assertStillTaken("stairs", (x, y, z) -> z >= 7 && z <= 9 && x >= 13 && y <= 43 - x ? stone : air);
    }

    private static void assertStillTaken(String name, World extra) {
        NavGridView grid = world((x, y, z) -> y == 0 || platform(x, y, z, 4) ? stone : extra.at(x, y, z));
        BlockPathfinder.LOOK_AFTER = 1;
        float looked = search(grid, ASIDE, GOAL, false, 1f, 0, 0, null, LOOK).cost();
        BlockPathfinder.LOOK_AFTER = 0;
        assertEquals(search(grid, ASIDE, GOAL, false, 1f, 0, 0, null, LOOK).cost(), looked, 0.01f, name);
    }

    /** The proof itself: from no cell of a best route may the look ask more than the rest of that route costs. */
    @Test
    void neverAsksMoreThanTheBestRoute() {
        int looked = 0;
        for (int seed = 0; seed < 60; seed++) {
            Random r = new Random(seed);
            int height = 8 + r.nextInt(6), radius = 1 + r.nextInt(4);
            Map<Long, BlockState> blocks = new HashMap<>();
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) blocks.put(BlockPos.asLong(8 + x, height, 8 + z), stone);
            }
            for (int i = r.nextInt(6); i > 0; i--) addFeature(blocks, r, height, radius);
            BlockPos start;
            do {
                start = new BlockPos(r.nextInt(25) - 4, 0, r.nextInt(25) - 4);
            } while (blocks.containsKey(start.above(1).asLong()) || blocks.containsKey(start.above(2).asLong()));
            BlockPos goal = new BlockPos(8 + r.nextInt(2 * radius + 1) - radius, height,
                    8 + r.nextInt(2 * radius + 1) - radius);
            NavGridView grid = world((x, y, z) -> y == 0 ? stone
                    : blocks.getOrDefault(BlockPos.asLong(x, y, z), air));
            looked += assertBound("platform " + seed, grid, start, goal, r.nextInt(3) == 0, null);
        }
        for (int seed = 0; seed < 30; seed++) {
            Random r = new Random(1000 + seed);
            Map<Long, BlockState> hollow = new HashMap<>();
            for (int i = r.nextInt(4); i > 0; i--) { // tunnels and shafts through the rock
                int x = r.nextInt(15), y = 1 + r.nextInt(12), z = r.nextInt(15), way = r.nextInt(3);
                for (int k = 0; k < 9; k++) {
                    int cx = x + (way == 0 ? k : 0), cy = y + (way == 1 ? k : 0), cz = z + (way == 2 ? k : 0);
                    hollow.put(BlockPos.asLong(cx, cy, cz), air);
                    hollow.put(BlockPos.asLong(cx, cy + 1, cz), air);
                }
            }
            NavGridView grid = world((x, y, z) -> y <= (x < 0 || x > 14 || z < 0 || z > 14 ? 0 : 12)
                    ? hollow.getOrDefault(BlockPos.asLong(x, y, z), stone) : air);
            BlockPos start = r.nextBoolean() ? new BlockPos(r.nextInt(15), 12, r.nextInt(15)) : new BlockPos(-3, 0, 7);
            if (hollow.containsKey(start.asLong())) continue;
            looked += assertBound("rock " + seed, grid, start,
                    new BlockPos(3 + r.nextInt(9), 3 + r.nextInt(6), 3 + r.nextInt(9)), true, ROCK_EDGE);
        }
        assertTrue(looked > 40, "the look recognised only " + looked + " of the goals");
    }

    /** Two cheap ways the random worlds lack: up through a wide platform of dirt, and a long swim to a buried goal. */
    @Test
    void tunnellingAndSwimmingAreCheaper() {
        NavGridView wide = world((x, y, z) -> y == 0 ? stone
                : y == 12 && Math.abs(x - 8) <= 14 && Math.abs(z - 8) <= 14 ? dirt : air);
        assertEquals(1, assertBound("through the dirt", wide, BELOW, new BlockPos(8, 12, 8), true, null));
        NavGridView lake = world((x, y, z) -> y <= 10 ? dirt : y <= 12 && x <= 3 ? water : air);
        RegionBound edge = new RegionBound(-30, 14, 0, 20, 2, 14);
        assertEquals(1, assertBound("lake", lake, new BlockPos(-25, 10, 8), new BlockPos(8, 7, 8), true, edge));
    }

    private static int assertBound(String name, NavGridView grid, BlockPos start, BlockPos goal, boolean dig,
                                   RegionBound edge) {
        BotCaps caps = caps(dig, 1f);
        GoalToll toll = new GoalToll();
        toll.probe(grid, new NavGridCuboidsView(grid, new PathEdits(), LOOK), LOOK, edge, start.getY(),
                goal.getX(), goal.getY(), goal.getZ(), 0, 0, caps, new MovementContext(grid, caps), 1f, null);
        if (!toll.isActive()) return 0;
        BlockPathPlan best = search(grid, start, goal, dig, 1f, 0, 0, edge, null); // no look bound: no look, no long steps
        assertNotNull(best, name);
        assertEquals(goal, best.floor(best.size() - 1), name + ": the plain search did not arrive");
        float left = best.cost();
        BlockPos at = start;
        for (int i = 0; ; i++) {
            float asked = toll.from(at.getX(), at.getY(), at.getZ(), 1f);
            assertTrue(asked <= left + 0.05f, name + " at " + at + ": asks " + asked + ", the route needs " + left);
            if (i == best.size()) return 1;
            at = best.floor(i);
            left -= best.stepCost(i);
        }
    }

    private static BlockPathPlan live(NavGridView grid, BlockPos start, BlockPos goal, boolean dig) {
        return search(grid, start, goal, dig, 2f, 1, 2, null, LOOK);
    }

    private static BlockPathPlan search(NavGridView grid, BlockPos start, BlockPos goal, boolean dig, float weight,
                                        int tolXZ, int tolY, RegionBound edge, RegionBound look) {
        BlockPathfinder.SHELL_SEARCH = SHELL_SEARCH && weight > 1f; // weight 1 asks for the cheapest route, which the shell search may miss
        return BlockPathfinder.findPath(grid, start, goal, caps(dig, weight), edge, look, null,
                BlockPathfinder.MODE_AUTO, null, 0L, null, tolXZ, tolY);
    }

    private static BotCaps caps(boolean dig, float weight) {
        return new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, dig, true, BotCaps.UNBREAKABLE, false, 400_000, weight);
    }

    private static boolean platform(int x, int y, int z, int radius) {
        return y == 30 && Math.abs(x - 8) <= radius && Math.abs(z - 8) <= radius;
    }

    private static void addFeature(Map<Long, BlockState> blocks, Random r, int height, int radius) {
        int x = r.nextInt(25) - 4, z = r.nextInt(25) - 4;
        int low = 1 + r.nextInt(height), top = low + r.nextInt(height + 2 - low);
        switch (r.nextInt(6)) {
            case 0: // a ladder on the rim, hanging down to a random height
                for (int y = low; y <= height; y++) blocks.putIfAbsent(BlockPos.asLong(9 + radius, y, 8), ladder);
                break;
            case 1: column(blocks, x, z, top, ladder); break;
            case 2: column(blocks, x, z, top, stone); break;
            case 3: column(blocks, x, z, top, water); break;
            case 4: // a one-wide staircase
                for (int i = 0; i < height; i++) blocks.putIfAbsent(BlockPos.asLong(x + i, 1 + i, z), stone);
                break;
            default: // a floating beam
                for (int i = 0; i < 5; i++) blocks.putIfAbsent(BlockPos.asLong(x + i, low, z), stone);
        }
    }

    private static void column(Map<Long, BlockState> blocks, int x, int z, int top, BlockState state) {
        for (int y = 1; y <= top; y++) blocks.putIfAbsent(BlockPos.asLong(x, y, z), state);
    }

    /** Chunks (-4..4), y 0..63. */
    private static NavGridView world(World w) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                NavSection[] column = new NavSection[4];
                for (int s = 0; s < 4; s++) {
                    PalettedContainer<BlockState> states = new PalettedContainer<>(
                            air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                    boolean onlyAir = true;
                    for (int x = 0; x < 16; x++) {
                        for (int y = 0; y < 16; y++) {
                            for (int z = 0; z < 16; z++) {
                                BlockState b = w.at(cx * 16 + x, s * 16 + y, cz * 16 + z);
                                if (b == air) continue;
                                states.set(x, y, z, b);
                                onlyAir = false;
                            }
                        }
                    }
                    column[s] = NavSection.create(BlockPos.ZERO);
                    NavSectionBuilder.classifyInto(states, onlyAir, column[s].getTraversalGrid());
                }
                NavSectionBuilder.computeDepth(column);
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return new NavGridView(0, chunks);
    }
}
