package com.orebit.mod.pathfinding.regionpathfinder;

import com.orebit.mod.worldmodel.hpa.RegionFragments;
import com.orebit.mod.worldmodel.hpa.RegionGrid;

/**
 * For each step in the window of a bot's level-0 route: which cells of its region were in that step's fragment, in
 * another one, or in none, when the step came into the window. Digging changes fragment numbers, so from then on the
 * step is read from this and not from the live world. Two bits a cell, 1 KB a step, one fixed buffer per bot that every
 * route it gets reuses. Tick thread only.
 */
public final class RouteMaps {
    static final int NONE = 0, THIS = 1, OTHER = 2;
    private static final int WORDS = 4096 / 32, SINGLE = -1, NOT_LOADED = -2;
    /** One region's fragment numbers while they are packed; shared by every bot. */
    private static final ThreadLocal<byte[]> CELLS = ThreadLocal.withInitial(() -> new byte[4096]);

    private static final int STEPS = HierarchicalRegionPlan.WINDOW_CELLS + 1;

    /** Step {@code i}'s map is at {@code i % STEPS}, counted from the route's first step ever ({@link #dropped}). */
    private final long[] bits = new long[STEPS * WORDS];
    private final byte[] kind = new byte[STEPS];
    private int dropped, next;

    /** Forget the route: the bot has a new one. */
    void clear() { dropped = next = 0; }

    /** The route lost its first {@code n} steps. */
    void drop(int n) { dropped += n; }

    /** Map the steps of {@code route} up to {@code last} that are not mapped yet, as the world is now. */
    void show(RegionPathPlan route, int first, int last, RegionGrid grid) {
        final byte[] cells = CELLS.get();
        int read = -1; // the step whose region is in cells
        for (int i = Math.max(first, next - dropped); i <= last; i++) {
            final int rx = route.rx(i), ry = route.ry(i), rz = route.rz(i), s = (i + dropped) % STEPS;
            grid.ensureLeaf(rx, ry, rz);
            final RegionFragments rf = grid.fragmentRecord(0, rx, ry, rz);
            if (!route.isFragmentModel() || rf == null || rf.isUniform() || rf.fragmentCount() <= 1) { kind[s] = SINGLE; continue; }
            if (read < 0 || route.rx(read) != rx || route.ry(read) != ry || route.rz(read) != rz) {
                read = -1;
                if (!grid.labelRegionFragments(rx, ry, rz, cells)) { kind[s] = NOT_LOADED; continue; }
                read = i;
            }
            final int own = route.fragmentId(i);
            for (int w = 0; w < WORDS; w++) {
                long v = 0;
                for (int c = 0; c < 32; c++) {
                    final int f = cells[w << 5 | c];
                    if (f >= 0) v |= (long) (f == own ? THIS : OTHER) << (c << 1);
                }
                bits[s * WORDS + w] = v;
            }
            kind[s] = 0;
        }
        next = Math.max(next, last + 1 + dropped);
    }

    /** Where the cell was, seen from step {@code i}. {@link #NONE}: rock then, perhaps a tunnel now. */
    int at(RegionPathPlan route, int i, int x, int yFromFloor, int z) {
        final int s = (i + dropped) % STEPS;
        if (kind[s] == NOT_LOADED) return NONE;
        if (kind[s] == SINGLE) return route.fragmentId(i) == 0 ? THIS : OTHER;
        final int c = (yFromFloor & 15) << 8 | (z & 15) << 4 | x & 15;
        return (int) (bits[s * WORDS + (c >> 5)] >>> ((c & 31) << 1)) & 3;
    }
}
