package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.EditFixtures;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.MovementRegistry;
import com.orebit.mod.pathfinding.blockpathfinder.PathEdits;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.Axes;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.Cuboid;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.NavGridCuboidsView;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/** End-to-end budgets on the real movement set, including the cost of all reconstructed edits. */
class CuboidLinePriorityTest {
    private static BlockState air, stone, water, ladder;
    private static final BlockPos CENTER = new BlockPos(8, 0, 8);
    private static final BlockPos SIDE = new BlockPos(20, 0, 8);
    private static final BlockPos GOAL = new BlockPos(8, 30, 8);
    private static final RegionBound BOX = new RegionBound(-24, 40, 0, 63, -24, 40);

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        air = Blocks.AIR.defaultBlockState();
        stone = Blocks.STONE.defaultBlockState();
        water = Blocks.WATER.defaultBlockState();
        ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.EAST);
        MiningModel.buildTable(true, 0);
    }

    @Test
    void walkBeforeBuilding() {
        NavGridView small = platform(4, false);
        withoutShell(() -> {
            BlockPathPlan plan = check(small, CENTER, GOAL, false, true, 2500, 345.42);
            for (int i = 0; i < 4; i++) assertEquals(0, plan.floorY(i));
            check(small, SIDE, GOAL, false, true, 3000, 354.69);
            check(platform(10, false), CENTER, GOAL, false, true, 8000, 401.02);
        });
    }

    /**
     * The same platforms as shipped, with the shell search on. It gates walking away from the goal, so a route
     * may place a block early to be allowed further out: slightly dearer than {@link #walkBeforeBuilding}.
     */
    @Test
    void platformsWithTheShellSearch() {
        check(platform(4, false), CENTER, GOAL, false, true, 800, 351.42);
        check(platform(4, false), SIDE, GOAL, false, true, 800, 354.69);
        check(platform(10, false), CENTER, GOAL, false, true, 4000, 418.12);
    }

    @Test
    void leavePartwayForHangingLadder() {
        BlockPathPlan plan = check(platform(4, true), SIDE, GOAL, false, true, 3200, 341.66);
        boolean built = false, climbed = false;
        for (int i = 0; i < plan.size(); i++) {
            if (plan.movement(i) == MovementRegistry.PILLAR) built = true;
            if (plan.movement(i) == MovementRegistry.CLIMB) {
                assertTrue(built);
                assertEquals(13, plan.floor(i).getX());
                climbed = true;
            }
        }
        assertTrue(climbed);
    }

    @Test
    void bridgeInTwoDirections() {
        check(gap(), new BlockPos(2, 20, 8), new BlockPos(30, 20, 8), false, true, 150, 260.19);
        NavGridView rotated = world((x, y, z) -> y == 0 || y <= 20 && (z > 12 || z < -12) ? stone : air);
        check(rotated, new BlockPos(8, 20, 14), new BlockPos(8, 20, -14), false, true, 150, 260.19);
    }

    @Test
    void unitWeightRetainsExactSearch() {
        BlockPos goal = new BlockPos(30, 20, 8);
        withoutShell(() -> { // the shell search is not exact at any weight
            BlockPathPlan plan = BlockPathfinder.findPath(gap(), new BlockPos(2, 20, 8), goal,
                    caps(false, true, 1f), null, BOX, null, BlockPathfinder.MODE_AUTO, null, 0, null, 0, 0);
            assertNotNull(plan);
            assertFalse(BlockPathfinder.lastWasPartial());
            assertEquals(goal, plan.floor(plan.size() - 1));
            assertEquals(6780, BlockPathfinder.lastExpansions());
            assertEquals(264.825, plan.cost(), 0.01);
        });
    }

    @Test
    void buriedGoalsKeepAllBreaks() {
        NavGridView rock = world((x, y, z) -> y <= 60 ? stone : air);
        BlockPathPlan shaft = check(rock, new BlockPos(8, 60, 8), GOAL, true, true, 5000, 4609.72);
        assertEquals(28, shaft.size());
        for (int i = 0; i < shaft.size(); i++) {
            assertSame(MovementRegistry.MINE_DOWN, shaft.movement(i));
            assertEquals(1, shaft.edits(i).breakCount());
            assertEquals(new BlockPos(8, 60 - i, 8), shaft.edits(i).breakPos(0));
        }
        NavGridView wall = world((x, y, z) -> y <= 10 || x >= 16 && x <= 44 && y <= 40 ? stone : air);
        BlockPathPlan tunnel = check(wall, new BlockPos(4, 10, 8), new BlockPos(24, 10, 8),
                true, true, 5000, 2648.03);
        for (int i = 11; i < tunnel.size(); i++) assertEquals(2, tunnel.edits(i).breakCount());
    }

    @Test
    void swimAndWalkKeepTheirOriginalOrder() {
        NavGridView pool = world((x, y, z) -> y == 0 ? stone :
                x >= -8 && x <= 24 && z >= -8 && z <= 24 && y <= 30 ? water : air);
        BlockPos start = new BlockPos(8, 12, 8);
        unchanged(pool, start, new BlockPos(20, 12, 8), 11, 39.2);
        unchanged(pool, start, new BlockPos(8, 24, 8), 10, 50.4);
        unchanged(pool, start, new BlockPos(8, 2, 8), 8, 40.3);
        BlockState bubble = Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, false);
        NavGridView column = world((x, y, z) -> {
            boolean core = x == 8 && z == 8;
            if (y == 0) return core ? Blocks.SOUL_SAND.defaultBlockState() : stone;
            if (x >= 13 && x <= 16 && y <= 20) return stone;
            if (x >= 4 && x <= 12 && z >= 4 && z <= 12 && y <= 21) return core ? bubble : water;
            return air;
        });
        unchanged(column, CENTER, new BlockPos(14, 20, 8), 7, 58.9);
        NavGridView flat = world((x, y, z) -> y == 0 ? stone : air);
        BlockPathPlan walk = BlockPathfinder.findPath(flat, new BlockPos(-12, 0, 8), new BlockPos(28, 0, 20),
                caps(true, true, 2f), null, new RegionBound(-40, 56, 0, 63, -40, 56), null);
        assertNotNull(walk);
        assertEquals(39, BlockPathfinder.lastExpansions());
        assertEquals(203.7, walk.cost(), 0.06);
    }

    /** Line priority, shell search and string-pulling together (the flood tables pass no cuboid box). */
    @Test
    void aFloodedLakeIsStillScannedAndPulled() {
        FloodScenes.Scene lake = FloodScenes.all().get("LAKE");
        BlockPathPlan plan = BlockPathfinder.findPath(lake.build(), lake.start(), lake.goal(), lake.caps(), null,
                new RegionBound(-32, 32, 0, 40, -80, 32), null);
        assertNotNull(plan);
        assertTrue(BlockPathfinder.lastExpansions() <= 25_000, () -> "Expanded " + BlockPathfinder.lastExpansions());
        assertTrue(BlockPathfinder.lastPull().ran);
        assertEquals(503.56, plan.cost(), 0.06);
    }

    @Test
    void aSeamOrSpeculativeEditBreaksThePatch() {
        NavGridView grid = platform(4, false);
        NavGridCuboidsView view = new NavGridCuboidsView(grid, new PathEdits(), BOX);
        Cuboid box = new Cuboid();
        view.cuboidAt(8, 1, 8, Axes.AXIS_Y, 1, box);
        assertTrue(view.uniformChange(box, Axes.AXIS_Y, 8, 30, 8));
        assertFalse(view.uniformChange(box, Axes.AXIS_Y, 12, 30, 8));
        PathEdits edits = EditFixtures.withPlaced(BlockPos.asLong(8, 30, 9));
        assertFalse(new NavGridCuboidsView(grid, edits, BOX).uniformChange(box, Axes.AXIS_Y, 8, 30, 8));
    }

    private static void unchanged(NavGridView grid, BlockPos start, BlockPos goal, int count, double cost) {
        check(grid, start, goal, false, false, count, cost);
        assertEquals(count, BlockPathfinder.lastExpansions());
    }

    private static void withoutShell(Runnable body) {
        BlockPathfinder.SHELL_SEARCH = false;
        try {
            body.run();
        } finally {
            BlockPathfinder.SHELL_SEARCH = true;
        }
    }

    private static BotCaps caps(boolean dig, boolean place, float weight) {
        return new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, dig, place, BotCaps.UNBREAKABLE, false, 200_000, weight);
    }

    private static BlockPathPlan check(NavGridView grid, BlockPos start, BlockPos goal, boolean dig,
                                       boolean place, int budget, double cost) {
        MovementContext.InventoryView inventory = null;
        if (dig) {
            int[] tools = new int[NavBlock.Tool.values().length];
            Arrays.fill(tools, MiningModel.Tier.IRON.ordinal());
            inventory = new MovementContext.InventoryView(MiningModel.snapshot(tools, BotCaps.UNBREAKABLE, true),
                    false, 999, 0f, MovementContext.PLACE_BASE_COST, 0f, 0);
        }
        BlockPathPlan plan = BlockPathfinder.findPath(grid, start, goal, caps(dig, place, 2f), null, BOX, inventory);
        assertNotNull(plan);
        assertFalse(BlockPathfinder.lastWasPartial());
        assertTrue(BlockPathfinder.lastExpansions() <= budget, () -> "Expanded " + BlockPathfinder.lastExpansions());
        assertEquals(cost, plan.cost(), 0.06);
        double total = 0;
        for (int i = 0; i < plan.size(); i++) total += plan.stepCost(i);
        assertEquals(plan.cost(), total, 0.01);
        BlockPos last = plan.floor(plan.size() - 1);
        assertTrue(Math.abs(last.getX() - goal.getX()) <= 1 && Math.abs(last.getZ() - goal.getZ()) <= 1
                && Math.abs(last.getY() - goal.getY()) <= 2);
        return plan;
    }

    private static NavGridView platform(int radius, boolean hanging) {
        return world((x, y, z) -> {
            if (y == 0 || y == 30 && Math.abs(x - 8) <= radius && Math.abs(z - 8) <= radius) return stone;
            return hanging && x == 13 && z == 8 && y >= 15 && y <= 30 ? ladder : air;
        });
    }

    private static NavGridView gap() {
        return world((x, y, z) -> y == 0 || y <= 20 && (x < 4 || x > 28) ? stone : air);
    }

    private interface Terrain { BlockState at(int x, int y, int z); }

    private static NavGridView world(Terrain terrain) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -3; cx <= 3; cx++) for (int cz = -3; cz <= 3; cz++) {
            NavSection[] column = new NavSection[4];
            for (int s = 0; s < column.length; s++) {
                PalettedContainer<BlockState> cells = new PalettedContainer<>(air,
                        Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                boolean empty = true;
                for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
                    BlockState state = terrain.at(cx * 16 + x, s * 16 + y, cz * 16 + z);
                    if (state != air) {
                        empty = false;
                        cells.set(x, y, z, state);
                    }
                }
                column[s] = NavSection.create(BlockPos.ZERO);
                NavSectionBuilder.classifyInto(cells, empty, column[s].getTraversalGrid());
            }
            NavSectionBuilder.computeDepth(column);
            chunks.put(NavStore.key(cx, cz), column);
        }
        return NavGridView.overSections(0, chunks);
    }
}
