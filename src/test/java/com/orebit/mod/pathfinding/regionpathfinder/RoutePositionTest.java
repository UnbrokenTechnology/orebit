package com.orebit.mod.pathfinding.regionpathfinder;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.worldmodel.hpa.*;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.*;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;

/** Solid rock, one corridor to the east, two pockets west of it in the same region. Floor y=51, air y=52..53. */
class RoutePositionTest {
    static final int SECTIONS = 8, Y = 51, LEN = 900;
    ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
    RegionGrid grid;

    @BeforeAll static void boot() { net.minecraft.SharedConstants.tryDetectVersion(); net.minecraft.server.Bootstrap.bootStrap(); }

    /** home: x1..4 z6..9; side pocket: x1..4 z1..3; corridor: x10.. z6..9. */
    static boolean open(BlockPos p) {
        int x = p.getX(), y = p.getY(), z = p.getZ();
        if (y != Y + 1 && y != Y + 2) return false;
        return x >= 1 && x <= 4 && (z >= 6 && z <= 9 || z >= 1 && z <= 3) || x >= 10 && x <= LEN && z >= 6 && z <= 9;
    }
    void world() {
        for (int cx = -2; cx <= (LEN >> 4) + 2; cx++) for (int cz = -2; cz <= 2; cz++) {
            NavSection[] col = new NavSection[SECTIONS];
            for (int i = 0; i < SECTIONS; i++) {
                PalettedContainer<BlockState> s = new PalettedContainer<>(Blocks.STONE.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                if (i == Y + 1 >> 4 && cz == 0 && cx >= 0) for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++)
                    if (open(new BlockPos(cx * 16 + x, i * 16 + y, z))) s.set(x, y, z, Blocks.AIR.defaultBlockState());
                col[i] = NavSection.create(new BlockPos(cx << 4, i * 16, cz << 4));
                NavSectionBuilder.classifyInto(s, false, col[i].getTraversalGrid());
            }
            for (int i = 0; i < SECTIONS; i++) NavSectionBuilder.computeFlags(col[i].getTraversalGrid(), false, i + 1 < SECTIONS ? col[i + 1].getTraversalGrid() : null);
            NavSectionBuilder.computeDepth(col); chunks.put(NavStore.key(cx, cz), col);
        }
        grid = RegionGrid.headless(0, chunks);
        for (int cx = -2; cx <= (LEN >> 4) + 2; cx++) for (int cz = -2; cz <= 2; cz++) for (int i = 0; i < SECTIONS; i++) build(cx, i, cz);
    }
    void build(int x, int y, int z) { grid.rebuildLeaf(x, y, z); PyramidMerger.mergeUpFragments(grid.pyramid(), x, y, z); }
    void dig(int x) {
        for (int y = Y + 1; y <= Y + 2; y++) { NavSection[] c = chunks.get(NavStore.key(x >> 4, 0)); int i = y >> 4;
            NavSectionBuilder.patchCell(c[i], c[i + 1], c[i - 1], x & 15, y & 15, 7, NavBlock.AIR); }
        build(x >> 4, Y + 1 >> 4, 0);
    }
    static BlockPos at(int x) { return new BlockPos(x, Y, 7); }
    HierarchicalRegionPlan plan(int goalX) {
        world();
        HierarchicalRegionPlan h = HierarchicalRegionPlan.build(grid, 0, at(2), at(goalX), BotCaps.BREAK_PLACE);
        RegionPathPlan r = h.l0Skeleton();
        assertEquals(r.rx(0), r.rx(1)); assertEquals(r.ry(0), r.ry(1)); assertEquals(r.rz(0), r.rz(1));
        assertNotEquals(r.fragmentId(0), r.fragmentId(1), "the route digs from one space of the first region into another");
        return h;
    }

    @Test void aTunnelIsNoStep_andDiggingDoesNotRenumberTheRoute() {
        HierarchicalRegionPlan h = plan(120); RegionPathPlan r = h.l0Skeleton();
        for (int x = 5; x <= 9; x++) {
            dig(x);
            assertFalse(h.onBotMoved(at(x), true)); assertEquals(0, h.committedAt(0), "in the tunnel at x=" + x);
        }
        assertEquals(grid.startFragmentByFlood(0, 3, 0, 2, Y + 1, 7), grid.startFragmentByFlood(0, 3, 0, 12, Y + 1, 7), "the live world now has one space");
        assertFalse(h.onBotMoved(at(10), true));
        assertEquals(1, h.committedAt(0), "stepped out of the tunnel into the second space"); assertSame(r, h.l0Skeleton());
    }

    @Test void inATunnelWithNoPathLeft_thePositionHolds() {
        HierarchicalRegionPlan h = plan(120); RegionPathPlan r = h.l0Skeleton();
        for (int x = 5; x <= 7; x++) dig(x);
        assertFalse(h.onBotMoved(at(7), false)); assertEquals(0, h.committedAt(0)); assertSame(r, h.l0Skeleton());
    }

    @Test void aSpaceOffTheRoute_holdsOnThePath_andReplansOffIt() {
        HierarchicalRegionPlan h = plan(120); RegionPathPlan r = h.l0Skeleton(); BlockPos side = new BlockPos(2, Y, 2);
        assertFalse(h.onBotMoved(side, true)); assertEquals(0, h.committedAt(0)); assertSame(r, h.l0Skeleton());
        assertTrue(h.onBotMoved(side, false), "in the right region but the wrong space, with no path that explains it");
        RegionPathPlan n = h.l0Skeleton(); assertNotSame(r, n);
        assertEquals(grid.startFragmentByFlood(0, 3, 0, 2, Y + 1, 2), n.fragmentId(0), "the new route starts where the bot is");
        for (int i = 0; i < 5; i++) assertFalse(h.onBotMoved(side, false), "and is not planned again");
    }

    @Test void standingAtTheLastStepsAim_usesUpTheRoute() {
        HierarchicalRegionPlan h = plan(LEN - 5); RegionPathPlan r = h.l0Skeleton();
        assertTrue(h.topLevel() >= 1 && !r.reachedGoalRegion());
        dig(5); final int last = r.size() - 1;
        h.reachedFine(last, at(5));
        assertTrue(h.onBotMoved(at(5), true)); assertNotSame(r, h.l0Skeleton());
    }

    @Test void pastTheWindowOnTheBlockPath_theRouteIsPlannedFromThere() {
        HierarchicalRegionPlan h = plan(200); RegionPathPlan r = h.l0Skeleton(); assertTrue(h.topLevel() >= 1);
        assertTrue(h.onBotMoved(at(100), true), "past the end of the window, still inside the route"); assertNotSame(r, h.l0Skeleton());
        assertFalse(h.onBotMoved(at(100), true), "and only once");
    }

    @Test void pastTheWindow_alsoOnARouteThatReachesTheGoal() {
        HierarchicalRegionPlan h = plan(200);
        int x = 10; for (; !h.l0Skeleton().reachedGoalRegion() && x < 100; x++) h.onBotMoved(at(x), true);
        RegionPathPlan r = h.l0Skeleton(); assertTrue(r.reachedGoalRegion()); assertTrue(h.committedAt(0) + 4 < r.size() - 1, "the goal is still outside the window at x=" + x);
        assertTrue(h.onBotMoved(at(180), true)); assertNotSame(r, h.l0Skeleton());
    }

    @Test void anExtendedRoute_keepsEachStepsOwnNumbers() {
        HierarchicalRegionPlan h = plan(120); RegionPathPlan r = h.l0Skeleton(); RouteMaps m = new RouteMaps(); m.show(r, 0, 1, grid);
        assertEquals(RouteMaps.THIS, m.at(r, 1, 12, Y + 1, 7)); assertEquals(RouteMaps.OTHER, m.at(r, 0, 12, Y + 1, 7));
        for (int x = 5; x <= 9; x++) dig(x);
        final int end = r.size() - 1, no = RegionPathPlan.NO_PORTAL, live = grid.startFragmentByFlood(0, 3, 0, 12, Y + 1, 7);
        assertNotEquals(r.fragmentId(1), live, "digging renumbered it");
        RegionPathPlan two = new RegionPathPlan(new int[]{r.rx(end), 0}, new int[]{r.ry(end), 3}, new int[]{r.rz(end), 0},
                new int[]{r.fragmentId(end), live}, new int[]{no, no}, new int[]{no, no}, new int[]{no, no}, null, 2, 0, 0, false);
        RegionPathPlan s = RegionPathPlan.splice(r, 1, two); m.drop(1); m.show(s, s.size() - 1, s.size() - 1, grid); final int last = s.size() - 1;
        assertEquals(RouteMaps.THIS, m.at(s, 0, 12, Y + 1, 7), "the old step is still read in its own numbers");
        assertEquals(RouteMaps.OTHER, m.at(s, 0, 2, Y + 1, 7)); assertEquals(RouteMaps.NONE, m.at(s, 0, 7, Y + 1, 7), "that step still has rock there");
        assertEquals(RouteMaps.THIS, m.at(s, last, 12, Y + 1, 7)); assertEquals(RouteMaps.THIS, m.at(s, last, 7, Y + 1, 7), "the added step has the tunnel");
    }

    /** Every cell against the plain fragment numbers. */
    @Test void packedCellsMatchTheFragmentNumbers() {
        HierarchicalRegionPlan h = plan(120); RegionPathPlan r = h.l0Skeleton(); RouteMaps m = new RouteMaps(); m.show(r, 0, 4, grid);
        byte[] c = new byte[4096]; assertTrue(grid.labelRegionFragments(0, 3, 0, c));
        for (int i = 0; i < 2; i++) for (int k = 0; k < 4096; k++)
            assertEquals(c[k] < 0 ? RouteMaps.NONE : c[k] == r.fragmentId(i) ? RouteMaps.THIS : RouteMaps.OTHER, m.at(r, i, k & 15, 48 + (k >> 8), k >> 4 & 15));
    }
}
