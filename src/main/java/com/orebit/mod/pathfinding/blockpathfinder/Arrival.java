package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.Arrays;

import net.minecraft.core.BlockPos;

/**
 * Which cells end a search. A search always heads for one goal cell; this says whether standing on another cell
 * counts too.
 *
 * <ul>
 *   <li>{@link #EXACT}, the default: the goal cell and nothing else.
 *   <li>{@link #anyOf}: a list of cells that serve as well as the goal, such as the ones an ore can be mined from.
 *       {@code com.orebit.mod.pathfinding.Destination} makes these lists.
 *   <li>{@link #WAYPOINT}: near is enough. Only for a point ON THE WAY that need not be a real place to stand: a
 *       window target is the middle of an opening between two regions, and may lie in rock or in the air.
 * </ul>
 *
 * <p>Immutable, so a planner thread may read it.
 */
public final class Arrival {

    public static final Arrival EXACT = new Arrival(0, 0, null);
    public static final Arrival WAYPOINT = new Arrival(1, 2, null);

    /** Every accepted cell lies in this box around the goal. */
    private final int boxXZ, boxY;
    /** The accepted cells ({@link BlockPos#asLong}, sorted), or {@code null} when the whole box is accepted. */
    private final long[] cells;

    private Arrival(int boxXZ, int boxY, long[] cells) {
        this.boxXZ = boxXZ;
        this.boxY = boxY;
        this.cells = cells;
    }

    /** The first {@code count} of {@code cells} (floor cells, {@link BlockPos#asLong}), all within the given box. */
    public static Arrival anyOf(long[] cells, int count, int boxXZ, int boxY) {
        long[] sorted = Arrays.copyOf(cells, count);
        Arrays.sort(sorted);
        return new Arrival(boxXZ, boxY, sorted);
    }

    /** Whether floor cell {@code (x,y,z)} counts as arrived for a search towards {@code (gx,gy,gz)}. */
    public boolean at(int x, int y, int z, int gx, int gy, int gz) {
        return Math.abs(x - gx) <= boxXZ && Math.abs(z - gz) <= boxXZ && Math.abs(y - gy) <= boxY
                && (cells == null || Arrays.binarySearch(cells, BlockPos.asLong(x, y, z)) >= 0);
    }

    /** How many cells are listed; {@code -1} without a list. */
    public int size() {
        return cells == null ? -1 : cells.length;
    }

    @Override
    public String toString() {
        return this == EXACT ? "exact" : this == WAYPOINT ? "waypoint" : "any of " + cells.length + " cells";
    }
}
