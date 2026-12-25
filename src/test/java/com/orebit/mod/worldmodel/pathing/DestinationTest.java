package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.Destination;
import com.orebit.mod.pathfinding.blockpathfinder.Arrival;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Where a drive ends: one exact block, or one of the blocks that do as well ({@link Destination}). */
class DestinationTest {

    private static final BlockPos START = new BlockPos(2, 3, 8);
    private static final double REACH = 4.5;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    /** Stone up to y=3, feet at y=4, with {@code change} (or null) on top. */
    private static NavGridView flat(FloodScenes.BlockFn change) {
        return FloodScenes.build((x, y, z) -> {
            BlockState b = change.at(x, y, z);
            return b != null ? b : y <= 3 ? FloodScenes.STONE : FloodScenes.AIR;
        }, 0, 1);
    }

    /** The floor cell a search from {@link #START} to {@code to} ends on. */
    private static BlockPos end(NavGridView grid, Destination to, BotCaps caps) {
        BlockPathPlan plan = BlockPathfinder.findPath(grid, START, to.floor(grid), caps, null, null, null,
                BlockPathfinder.MODE_AUTO, null, 0L, null, to.arrival(grid));
        assertNotNull(plan, "no route to " + to);
        assertFalse(BlockPathfinder.lastWasPartial(), "no complete route to " + to);
        int last = plan.size() - 1;
        return new BlockPos(plan.waypoint(last).getX(), plan.floorY(last), plan.waypoint(last).getZ());
    }

    private static boolean accepts(Destination to, NavGridView grid, int x, int y, int z) {
        boolean yes = to.accepts(grid, x, y, z);
        BlockPos g = to.floor(grid);
        assertEquals(yes, to.arrival(grid).at(x, y, z, g.getX(), g.getY(), g.getZ()),
                "the search and the follower disagree about " + x + "," + y + "," + z);
        return yes;
    }

    @Test
    void aBlockIsThatBlockAndNoOther() {
        NavGridView g = flat((x, y, z) -> null);
        Destination to = Destination.block(new BlockPos(12, 4, 8));
        assertEquals(new BlockPos(12, 3, 8), end(g, to, FloodScenes.MOVE_CAPS));
        assertTrue(accepts(to, g, 12, 3, 8));
        for (int[] d : new int[][] {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}}) {
            assertFalse(accepts(to, g, 12 + d[0], 3 + d[1], 8 + d[2]));
        }
        assertEquals(Arrival.EXACT, to.arrival(g));
    }

    /** Feet on a slab are in the slab's own cell, so the slab is the floor and not the block under it. */
    @Test
    void aBlockWithASlabInItIsReachedOnTheSlab() {
        NavGridView g = flat((x, y, z) -> x == 12 && y == 4 && z == 8 ? Blocks.STONE_SLAB.defaultBlockState() : null);
        assertEquals(new BlockPos(12, 4, 8), end(g, Destination.block(new BlockPos(12, 4, 8)), FloodScenes.MOVE_CAPS));
    }

    @Test
    void comingEndsBesideTheOwnerAndNotOnThem() {
        NavGridView g = flat((x, y, z) -> null);
        Destination to = Destination.near(new BlockPos(12, 4, 8), 2.5);
        assertEquals(new BlockPos(10, 3, 8), end(g, to, FloodScenes.MOVE_CAPS));
        assertTrue(accepts(to, g, 11, 3, 10));  // 2.2 away
        assertFalse(accepts(to, g, 10, 3, 10)); // 2.8 away
        assertFalse(accepts(to, g, 9, 3, 8));
    }

    /** The other side of a wall is close by, but it is not beside them. */
    @Test
    void comingDoesNotEndBehindAWall() {
        NavGridView g = flat((x, y, z) -> x == 11 && y >= 4 && y <= 8 && z >= 2 && z <= 14 ? FloodScenes.STONE : null);
        Destination to = Destination.near(new BlockPos(12, 4, 8), 2.5);
        assertFalse(accepts(to, g, 10, 3, 8));
        assertTrue(end(g, to, FloodScenes.MOVE_CAPS).getX() >= 12);
    }

    @Test
    void comingDoesNotEndInFire() {
        NavGridView g = flat((x, y, z) -> x == 10 && y == 4 && z == 8 ? Blocks.FIRE.defaultBlockState() : null);
        assertFalse(accepts(Destination.near(new BlockPos(12, 4, 8), 2.5), g, 10, 3, 8));
    }

    /** From every accepted cell the block is in reach, wherever in the cell the bot stands. */
    @Test
    void everyListedCellReallyReachesTheOre() {
        BlockPos ore = new BlockPos(12, 6, 8);
        NavGridView g = flat((x, y, z) -> x == 12 && y == 6 && z == 8 ? Blocks.IRON_ORE.defaultBlockState() : null);
        Destination to = Destination.inReachOf(ore, REACH);
        int n = 0;
        for (int x = 4; x <= 20; x++) {
            for (int z = 0; z <= 16; z++) {
                if (!accepts(to, g, x, 3, z)) continue;
                n++;
                for (double ox = 0; ox <= 1; ox++) {
                    for (double oz = 0; oz <= 1; oz++) {
                        double dx = 12.5 - x - ox, dz = 8.5 - z - oz, dy = 6.5 - 5.62;
                        assertTrue(Math.sqrt(dx * dx + dy * dy + dz * dz) <= REACH, x + "," + z);
                    }
                }
            }
        }
        assertTrue(n > 9, "only " + n + " cells");
        assertTrue(accepts(to, g, end(g, to, FloodScenes.MOVE_CAPS).getX(), 3, 8));
    }

    /** Nothing can see a buried ore, so the bot digs until it touches it, and not into it. */
    @Test
    void buriedOreIsDugTo() {
        BlockPos ore = new BlockPos(20, 5, 8);
        NavGridView g = flat((x, y, z) -> x == 20 && y == 5 && z == 8 ? Blocks.IRON_ORE.defaultBlockState()
                : x >= 10 && y >= 4 && y <= 40 ? Blocks.DIRT.defaultBlockState() : null);
        Destination to = Destination.inReachOf(ore, REACH);
        BlockPos at = end(g, to, BotCaps.BREAK_PLACE);
        assertTrue(accepts(to, g, at.getX(), at.getY(), at.getZ()), "ended at " + at);
        assertFalse(at.getX() == 20 && at.getZ() == 8 && at.getY() < 5, "ended in the ore: " + at);
        assertFalse(accepts(to, g, 17, 3, 8));
    }

    /** A block between the bot and the ore: near enough, but it cannot be mined from there. */
    @Test
    void reachNeedsAClearView() {
        BlockPos ore = new BlockPos(12, 4, 8);
        NavGridView g = flat((x, y, z) -> x == 12 && y == 4 && z == 8 ? Blocks.IRON_ORE.defaultBlockState()
                : x == 11 && y >= 4 && y <= 8 ? FloodScenes.STONE : null);
        Destination to = Destination.inReachOf(ore, REACH);
        assertFalse(accepts(to, g, 10, 3, 8));
        assertTrue(accepts(to, g, 14, 3, 8));
    }

    @Test
    void twoDrivesAreTheSameOnlyForTheSameReason() {
        BlockPos p = new BlockPos(1, 2, 3);
        assertTrue(Destination.block(p).sameAs(Destination.block(new BlockPos(1, 2, 3))));
        assertFalse(Destination.block(p).sameAs(Destination.block(new BlockPos(1, 2, 4))));
        assertFalse(Destination.block(p).sameKind(Destination.inReachOf(p, REACH)));
    }
}
