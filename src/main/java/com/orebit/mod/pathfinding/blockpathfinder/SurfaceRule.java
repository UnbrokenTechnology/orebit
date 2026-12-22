package com.orebit.mod.pathfinding.blockpathfinder;

import com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavGridView;
import com.orebit.mod.worldmodel.pathing.TraversalGrid;

/**
 * <b>Look along the line before queueing it.</b> A tower of placed blocks in open air, or a shaft dug into plain
 * stone, is the dearest way to change height, and in a uniform box the next column over looks exactly the same.
 * So a cell inside such a box is worth queueing only when the line through it meets something: another block, an
 * opening, or the goal. This class answers that for one landing by reading the columns around it from the
 * resident depth nibbles (one byte per 14 cells).
 *
 * <h2>Why dropping a line loses nothing</h2>
 * Take a route that climbs column {@code c}, steps sideways in mid-air to {@code d} and goes on. If the floor
 * runs level under {@code c} and {@code d} and both columns are clear, walking to {@code d} first and climbing
 * there costs no more: a walked step is {@link Traverse#FLAT_COST}, a mid-air step is that plus a placed block.
 * Repeating the swap moves every sideways step down to the floor, so only the columns next to something remain.
 * Digging is the same picture upside down. The swap needs three facts, all checked here or by the caller: a level
 * floor in the 3x3 ring that a tower can start from, clear columns, and a floor cell the search has already reached cheaply enough. When one
 * is missing the answer is {@link #KEEP} and the search behaves as before.
 *
 * <p>Reads the committed grid only, never the path's own edits. Not thread-safe; one per search.
 */
final class SurfaceRule {

    /** Queue the landing as it is. */
    static final int KEEP = 0;
    /** The line meets nothing: do not queue the landing. Positive results are extra cells to go in one edge. */
    static final int DROP = -1;
    /** {@link #surface}: the column is not one uniform run ending in an open floor. */
    static final int NO_SURFACE = Integer.MIN_VALUE;

    /** A stop is queued this many cells early, so every move that can use it starts from a queued cell. */
    private static final int MARGIN = 2;

    /**
     * The columns that can matter to a tower: the 8 around it, then the 4 that are two away. The last four are
     * for a step up beside a wall or ladder: its block has a face to hold on to, so it needs no second one and
     * saves a walked step against a tower built right next to the wall.
     */
    private static final int[] RING_X = {-1, -1, -1, 0, 0, 1, 1, 1, -2, 2, 0, 0};
    private static final int[] RING_Z = {-1, 0, 1, -1, 1, -1, 0, 1, 0, 0, -2, 2};
    private static final int NEXT = 8;
    /** Three away: the take-off of a running jump up onto a ledge. */
    private static final int[] FAR_X = {-3, 3, 0, 0};
    private static final int[] FAR_Z = {0, 0, -3, 3};

    private static final int MEMO = 1 << 9;
    private final long[] memoKey = new long[MEMO];
    private final int[] memoVal = new int[MEMO];

    private final NavGridView grid;
    private final MovementContext ctx;
    private final RegionBound bound;
    private final int gx, gy, gz, tolXZ, tolY;
    private final boolean mayDig;

    SurfaceRule(NavGridView grid, MovementContext ctx, RegionBound bound, int gx, int gy, int gz,
                int tolXZ, int tolY) {
        this.grid = grid;
        this.ctx = ctx;
        this.bound = bound;
        this.gx = gx;
        this.gy = gy;
        this.gz = gz;
        this.tolXZ = tolXZ;
        this.tolY = tolY;
        this.mayDig = ctx.caps().canBreak();
    }

    private int nav(int x, int y, int z) {
        int p = grid.packedAt(x, y, z);
        return p == NavGridView.UNBUILT ? -1 : p & TraversalGrid.NAVTYPE_MASK;
    }

    private boolean inside(int x, int y, int z) {
        return (bound == null || bound.allows(x, y, z)) && grid.built(x, y, z);
    }

    /** {@link NavGridView#runUpAt}, counted cell by cell where a built section carries no depth yet. */
    private int runUp(int x, int y, int z) {
        int r = grid.runUpAt(x, y, z);
        if (r != TraversalGrid.DEPTH_UNKNOWN) return r;
        int kind = nav(x, y, z);
        if (kind < 0) return r;
        for (r = 0; r < TraversalGrid.DEPTH_SAT && nav(x, y + r + 1, z) == kind; r++) { }
        return r;
    }

    /** {@link NavGridView#floorGapAt}, counted cell by cell where a built section carries no depth yet. */
    private int floorGap(int x, int y, int z) {
        int g = grid.floorGapAt(x, y, z);
        if (g != TraversalGrid.DEPTH_UNKNOWN || !grid.built(x, y, z)) return g;
        for (g = 0; g < TraversalGrid.DEPTH_SAT; g++) {
            int n = nav(x, y - g - 1, z);
            if (n >= 0 && NavBlock.isStandable(NavBlock.descriptor((short) n))) return g;
        }
        return g;
    }

    /** Last y of the same-navtype run going up from this cell, or {@link #NO_SURFACE} when the grid cannot say. */
    private int runTop(int x, int y, int z) {
        for (;;) {
            int r = runUp(x, y, z);
            if (r == TraversalGrid.DEPTH_UNKNOWN) return NO_SURFACE;
            y += r;
            if (r < TraversalGrid.DEPTH_SAT) return y;
        }
    }

    /** A plain cell to walk on: standable, no hazard, not slow, two clear air cells above. */
    private boolean openFloor(int x, int y, int z) {
        if (nav(x, y + 1, z) != NavBlock.AIR || nav(x, y + 2, z) != NavBlock.AIR) return false;
        long d = grid.descriptorAt(x, y, z);
        return ctx.standable(d) && !ctx.isSlow(d) && ctx.floorHazardCost(d) == 0f;
    }

    /** Whether a {@link Pillar} can leave this floor: not from a slab, honey or a vine. */
    private boolean towerStarts(int x, int y, int z) {
        return ctx.floorSurface(x, y, z) >= 16 && !ctx.reducesJump(x, y, z) && ctx.canJumpFrom(x, y, z);
    }

    /**
     * The open floor that the line through landing {@code (x,y,z)} starts from: under it when climbing through
     * air, above it when digging through one kind of block. {@link #NO_SURFACE} when there is none in this column.
     */
    int surface(int x, int y, int z, boolean climb) {
        if (climb) {
            if (nav(x, y, z) != NavBlock.AIR) return NO_SURFACE;
            int f = y;
            for (;;) {
                int g = floorGap(x, f, z);
                if (g == TraversalGrid.DEPTH_UNKNOWN) return NO_SURFACE;
                if (g < TraversalGrid.DEPTH_SAT) { f -= g + 1; break; }
                f -= g;
                if (!grid.built(x, f, z)) return NO_SURFACE;
            }
            int top = runTop(x, f + 1, z);
            return top != NO_SURFACE && top >= y + 2 && openFloor(x, f, z) && towerStarts(x, f, z) ? f : NO_SURFACE;
        }
        int top = runTop(x, y, z);
        return top != NO_SURFACE && openFloor(x, top, z) ? top : NO_SURFACE;
    }

    /** What to do with a landing whose own line has an open floor at {@code floor}. */
    int look(int x, int y, int z, int floor, boolean climb) {
        long key = (((long) x & 0x3FFFFFF) << 38) | (((long) z & 0x3FFFFFF) << 12) | ((y + 1024L & 0x7FF) << 1)
                | (climb ? 1 : 0);
        int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 55);
        if (memoKey[slot] == ~key) return memoVal[slot];
        int v = climb ? lookUp(x, y, z, floor) : lookDown(x, y, z, floor);
        memoKey[slot] = ~key;
        memoVal[slot] = v;
        return v;
    }

    /** One below the lowest arrival cell a tower in this column can stand on, given its ceiling. */
    private int goalUp(int x, int y, int z, int ceiling) {
        return Math.abs(x - gx) <= tolXZ && Math.abs(z - gz) <= tolXZ && gy + tolY >= y && gy - tolY <= ceiling - 3
                ? gy - tolY - 1 : Integer.MAX_VALUE;
    }

    private int lookUp(int x, int y, int z, int floor) {
        int own = runTop(x, y, z) + 1;                       // first cell of the own column that is not air
        int stop = Integer.MAX_VALUE;
        if (grid.built(x, own, z)) {
            if (mayDig || !ctx.standable(grid.descriptorAt(x, own, z))) stop = own - 1 - MARGIN;
        } else {
            own = Integer.MAX_VALUE;
        }
        for (int i = 0; i < RING_X.length; i++) {
            int a = x + RING_X[i], b = z + RING_Z[i];
            if (!inside(a, y, b)) continue;
            int f = surface(a, y, b, true);
            if (f == NO_SURFACE || f < floor) return KEEP; // something beside us, or the floor is not level
            int hit = runTop(a, f + 1, b) + 1;
            if (!grid.built(a, hit, b)) hit = Integer.MAX_VALUE;
            else if (hit < own) stop = Math.min(stop, hit - MARGIN);
            if (i < NEXT) stop = Math.min(stop, goalUp(a, y, b, hit));
        }
        // Further out only a ledge to jump to matters: the floor and a clear line are not needed there.
        for (int i = 0; i < FAR_X.length; i++) {
            int a = x + FAR_X[i], b = z + FAR_Z[i];
            if (!inside(a, y, b)) continue;
            int end = runTop(a, y, b);
            if (end == NO_SURFACE) return KEEP;
            int ledge = nav(a, y, b) == NavBlock.AIR ? end + 1 : end;
            if (ledge < own && grid.built(a, ledge, b)) stop = Math.min(stop, ledge - MARGIN);
        }
        stop = Math.min(stop, goalUp(x, y, z, own));
        return stop == Integer.MAX_VALUE ? DROP : Math.max(KEEP, stop - y);
    }

    private int lookDown(int x, int y, int z, int floor) {
        int kind = nav(x, y, z), stop = Integer.MIN_VALUE;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int a = x + dx, b = z + dz;
                if (!inside(a, y, b)) continue;
                if (nav(a, y, b) != kind) return KEEP;
                int f = surface(a, y, b, false);
                if (f == NO_SURFACE || f > floor) return KEEP;
                stop = Math.max(stop, runEnd(a, y, b, kind, stop));
            }
        }
        if (Math.abs(x - gx) <= tolXZ + 1 && Math.abs(z - gz) <= tolXZ + 1 && gy - tolY <= y) stop = Math.max(stop, gy + tolY + 1);
        return stop == Integer.MIN_VALUE ? DROP : Math.max(KEEP, y - stop);
    }

    /** Where a shaft must stop for the first other block below this cell; {@code MIN_VALUE} when there is none. */
    private int runEnd(int x, int y, int z, int kind, int above) {
        while (y > above) {
            int lo = y - TraversalGrid.DEPTH_SAT;
            if (nav(x, lo, z) == kind && runUp(x, lo, z) == TraversalGrid.DEPTH_SAT) { y = lo; continue; }
            for (int k = y - 1; k >= lo; k--) {
                int n = nav(x, k, z);
                if (n < 0) return Integer.MIN_VALUE;
                if (n != kind) return k + MARGIN;
            }
            y = lo;
        }
        return Integer.MIN_VALUE;
    }
}
