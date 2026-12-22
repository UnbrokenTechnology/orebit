package com.orebit.mod.pathfinding.blockpathfinder;

import com.orebit.mod.worldmodel.pathing.NavGridView;

import net.minecraft.core.BlockPos;

/**
 * Test-only door onto {@link StringPull}: builds a legal route that visits given floor cells (each leg a plain
 * search with exact arrival) and pulls it, so a test chooses the detour instead of hoping the shell search
 * makes it.
 */
public final class PullProbe {

    /** The route before and after, and what the pull did. */
    public record Result(BlockPathPlan before, BlockPathPlan after, int cuts, int expansions, float saved) {}

    private PullProbe() {}

    public static int nodeCap() {
        return StringPull.NODE_CAP;
    }

    public static Result pull(NavGridView grid, BotCaps caps, RegionBound bound, int nodeBudget, BlockPos... via) {
        final boolean shell = BlockPathfinder.SHELL_SEARCH;
        final float share = BlockPathfinder.STRING_PULL_SHELL_SHARE;
        BlockPathfinder.SHELL_SEARCH = false;
        BlockPathfinder.STRING_PULL_SHELL_SHARE = 2f;
        try {
            final BlockPathfinder.Nodes nodes = new BlockPathfinder.Nodes(1024, 1024);
            int mode = MovementContext.MODE_STANDING;
            final int start = nodes.newRow(0L, via[0].getX(), via[0].getY(), via[0].getZ(), mode);
            nodes.g[start] = 0f;
            int row = start;
            for (int leg = 1; leg < via.length; leg++) {
                // what the earlier legs built or dug is there for this one
                final EditSnapshot earlier = EditSnapshot.fromRemainingSteps(
                        BlockPathfinder.reconstruct(grid, nodes, start, row), 0);
                BlockPathPlan p = BlockPathfinder.findPath(grid, via[leg - 1], via[leg], caps, null, null, null,
                        mode, earlier, 0L, null, 0, 0);
                if (p == null || BlockPathfinder.lastWasPartial()) throw new IllegalStateException("no leg to " + via[leg]);
                final int[] modes = new int[p.size()];
                final String wrong = PlanReplay.check(grid, via[leg - 1], p, caps, mode, earlier, modes);
                if (wrong != null) throw new IllegalStateException("leg to " + via[leg] + ": " + wrong);
                for (int i = 0; i < p.size(); i++) {
                    final int r = nodes.newRow(0L, p.waypoint(i).getX(), p.floorY(i), p.waypoint(i).getZ(), modes[i]);
                    nodes.parent[r] = row;
                    nodes.g[r] = nodes.g[row] + p.stepCost(i);
                    nodes.move[r] = MovementRegistry.TIER1.indexOf(p.movement(i));
                    nodes.edits[r] = p.edits(i);
                    row = r;
                    mode = modes[i];
                }
            }
            final BlockPathPlan before = BlockPathfinder.reconstruct(grid, nodes, start, row);
            final StringPull puller = StringPull.ofThread();
            final int end = puller.pull(nodes, start, row, new MovementContext(grid, caps), null, bound, null,
                    caps.greedyWeight(), nodeBudget, 0L);
            return new Result(before, end == row ? before : BlockPathfinder.reconstruct(grid, nodes, start, end),
                    puller.cuts, puller.expansions, puller.saved);
        } finally {
            BlockPathfinder.SHELL_SEARCH = shell;
            BlockPathfinder.STRING_PULL_SHELL_SHARE = share;
        }
    }
}
