package com.orebit.mod.pathfinding;

import com.orebit.mod.pathfinding.blockpathfinder.Arrival;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavGridView;

import net.minecraft.core.BlockPos;

/**
 * Where a drive should end. Normally that is one block, and the bot has arrived only when it stands on it
 * ({@link #block}). Some jobs have several blocks that do equally well, and list them: {@link #near} a player,
 * {@link #inReachOf} a block to mine.
 *
 * <p>All cells here are FLOOR cells, the search's own convention. The planner asks {@link #arrival} for each search
 * towards the goal and the follower asks {@link #accepts} for the cell the bot stands on: one rule, so they cannot
 * disagree about having arrived.
 */
public abstract class Destination {

    /** Height of a standing player's eyes above the feet. */
    private static final double EYE_HEIGHT = 1.62;

    /** The block this is about: the feet cell to stand in, or the block to reach. */
    protected final BlockPos cell;

    private Destination(BlockPos cell) {
        this.cell = cell.immutable();
    }

    /** Exactly this block: {@code feet} is the cell the bot's feet end up in. */
    public static Destination block(BlockPos feet) {
        return new Block(feet);
    }

    /** Exactly this FLOOR cell, for a caller that already knows it. */
    public static Destination onFloor(BlockPos floor) {
        return new OnFloor(floor);
    }

    /** Beside whoever stands at {@code feet}: at most {@code distance} blocks away sideways, in sight of them. */
    public static Destination near(BlockPos feet, double distance) {
        return new Near(feet, distance);
    }

    /** Any place from which {@code target} can be seen and is at most {@code reach} blocks from the eyes, or that
     *  touches it. */
    public static Destination inReachOf(BlockPos target, double reach) {
        return new InReach(target, reach);
    }

    /** Roughly this floor cell. Only for a point that is a hint and not a real place to stand. */
    public static Destination around(BlockPos floor) {
        return new Around(floor);
    }

    /** The floor cell the search heads for. */
    public abstract BlockPos floor(NavGridView grid);

    /** Whether standing on floor cell {@code (x,y,z)} is having arrived. */
    public abstract boolean accepts(NavGridView grid, int x, int y, int z);

    /** The cells that end a search towards {@link #floor}, read from the grid as it is now. */
    public abstract Arrival arrival(NavGridView grid);

    /** Whether {@code other} is about the same block, for the same reason. */
    public final boolean sameAs(Destination other) {
        return sameKind(other) && cell.equals(other.cell);
    }

    public final boolean sameKind(Destination other) {
        return getClass() == other.getClass();
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "(" + cell.getX() + "," + cell.getY() + "," + cell.getZ() + ")";
    }

    // ---- shared geometry ----------------------------------------------------------------------------------

    /** The floor under feet cell {@code feet}: the cell itself if it holds a slab, carpet or plate to stand on. */
    private static BlockPos floorUnder(NavGridView grid, BlockPos feet) {
        int x = feet.getX(), y = feet.getY(), z = feet.getZ();
        if (!grid.built(x, y, z)) return feet.below();
        long d = grid.descriptorAt(x, y, z);
        return NavBlock.isStandable(d) && NavBlock.topY(d) < 16 ? feet : feet.below();
    }

    private static boolean open(NavGridView grid, int x, int y, int z) {
        return !grid.built(x, y, z) || NavBlock.isPassable(grid.descriptorAt(x, y, z));
    }

    /** Whether a body on floor cell {@code (x,y,z)} would be in the clear and unhurt. What it stands on is the
     *  search's business: it may swim there, climb there or place a block. */
    private static boolean roomAt(NavGridView grid, int x, int y, int z) {
        return open(grid, x, y + 1, z) && open(grid, x, y + 2, z)
                && !hurts(grid, x, y, z) && !hurts(grid, x, y + 1, z) && !hurts(grid, x, y + 2, z);
    }

    private static boolean hurts(NavGridView grid, int x, int y, int z) {
        return grid.built(x, y, z) && NavBlock.isDamaging(grid.descriptorAt(x, y, z));
    }

    /** Height of the eyes of a body on floor cell {@code (x,y,z)}. */
    private static double eyeY(NavGridView grid, int x, int y, int z) {
        if (grid.built(x, y, z)) {
            long d = grid.descriptorAt(x, y, z);
            if (NavBlock.isStandable(d)) return y + NavBlock.topY(d) / 16.0 + EYE_HEIGHT;
        }
        return y + 1 + EYE_HEIGHT;
    }

    /** Whether nothing solid lies between the two points; the cell the second one is in does not count. */
    private static boolean sees(NavGridView grid, double x0, double y0, double z0, double x1, double y1, double z1) {
        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        int ex = floor(x1), ey = floor(y1), ez = floor(z1);
        int steps = Math.max(1, (int) Math.ceil(Math.sqrt(dx * dx + dy * dy + dz * dz) * 4.0));
        for (int i = 0; i < steps; i++) {
            double t = (double) i / steps;
            int x = floor(x0 + dx * t), y = floor(y0 + dy * t), z = floor(z0 + dz * t);
            if ((x != ex || y != ey || z != ez) && !open(grid, x, y, z)) return false;
        }
        return true;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    // ---- the kinds ----------------------------------------------------------------------------------------

    private static final class Block extends Destination {
        Block(BlockPos feet) {
            super(feet);
        }

        @Override
        public BlockPos floor(NavGridView grid) {
            return floorUnder(grid, cell);
        }

        @Override
        public boolean accepts(NavGridView grid, int x, int y, int z) {
            return x == cell.getX() && z == cell.getZ() && y == floor(grid).getY();
        }

        @Override
        public Arrival arrival(NavGridView grid) {
            return Arrival.EXACT;
        }
    }

    private static final class OnFloor extends Destination {
        OnFloor(BlockPos floor) {
            super(floor);
        }

        @Override
        public BlockPos floor(NavGridView grid) {
            return cell;
        }

        @Override
        public boolean accepts(NavGridView grid, int x, int y, int z) {
            return x == cell.getX() && y == cell.getY() && z == cell.getZ();
        }

        @Override
        public Arrival arrival(NavGridView grid) {
            return Arrival.EXACT;
        }
    }

    private static final class Around extends Destination {
        Around(BlockPos floor) {
            super(floor);
        }

        @Override
        public BlockPos floor(NavGridView grid) {
            return cell;
        }

        @Override
        public boolean accepts(NavGridView grid, int x, int y, int z) {
            return Arrival.WAYPOINT.at(x, y, z, cell.getX(), cell.getY(), cell.getZ());
        }

        @Override
        public Arrival arrival(NavGridView grid) {
            return Arrival.WAYPOINT;
        }
    }

    /** A destination with a list: every accepted cell of a box round the goal, and always the goal cell itself. */
    private abstract static class Listed extends Destination {
        private final int boxXZ, boxY;

        Listed(BlockPos cell, int boxXZ, int boxY) {
            super(cell);
            this.boxXZ = boxXZ;
            this.boxY = boxY;
        }

        /** Whether another floor cell than the goal does as well. */
        abstract boolean serves(NavGridView grid, int x, int y, int z);

        @Override
        public final boolean accepts(NavGridView grid, int x, int y, int z) {
            BlockPos g = floor(grid);
            if (x == g.getX() && y == g.getY() && z == g.getZ()) return true;
            return Math.abs(x - g.getX()) <= boxXZ && Math.abs(z - g.getZ()) <= boxXZ
                    && Math.abs(y - g.getY()) <= boxY && serves(grid, x, y, z);
        }

        @Override
        public final Arrival arrival(NavGridView grid) {
            BlockPos g = floor(grid);
            int side = 2 * boxXZ + 1;
            long[] cells = new long[side * side * (2 * boxY + 1)];
            int n = 0;
            for (int y = g.getY() - boxY; y <= g.getY() + boxY; y++) {
                for (int z = g.getZ() - boxXZ; z <= g.getZ() + boxXZ; z++) {
                    for (int x = g.getX() - boxXZ; x <= g.getX() + boxXZ; x++) {
                        if (accepts(grid, x, y, z)) cells[n++] = BlockPos.asLong(x, y, z);
                    }
                }
            }
            return Arrival.anyOf(cells, n, boxXZ, boxY);
        }
    }

    private static final class Near extends Listed {
        /** Floors up to this much higher or lower still count as beside them. */
        private static final int UP_DOWN = 2;

        private final double distance;

        Near(BlockPos feet, double distance) {
            super(feet, (int) distance, UP_DOWN);
            this.distance = distance;
        }

        @Override
        public BlockPos floor(NavGridView grid) {
            return floorUnder(grid, cell);
        }

        @Override
        boolean serves(NavGridView grid, int x, int y, int z) {
            int dx = x - cell.getX(), dz = z - cell.getZ();
            if (dx * dx + dz * dz > distance * distance || !roomAt(grid, x, y, z)) return false;
            BlockPos g = floor(grid);
            return sees(grid, x + 0.5, eyeY(grid, x, y, z), z + 0.5,
                    g.getX() + 0.5, eyeY(grid, g.getX(), g.getY(), g.getZ()), g.getZ() + 0.5);
        }
    }

    private static final class InReach extends Listed {
        private final double reach;

        InReach(BlockPos target, double reach) {
            super(target, (int) reach + 1, (int) (reach + EYE_HEIGHT) + 1);
            this.reach = reach;
        }

        @Override
        public BlockPos floor(NavGridView grid) {
            return cell;
        }

        @Override
        boolean serves(NavGridView grid, int x, int y, int z) {
            if (touches(x, y + 1, z)) return true; // also inside rock: the search prices digging there
            int bx = cell.getX(), by = cell.getY(), bz = cell.getZ();
            if (x == bx && z == bz && (y + 1 == by || y + 2 == by)) return false; // the body would be in the block
            // From anywhere in the cell, not only its middle: arriving is being in the cell.
            double dx = Math.abs(bx - x) + 0.5, dz = Math.abs(bz - z) + 0.5;
            double eye = eyeY(grid, x, y, z), dy = by + 0.5 - eye;
            if (dx * dx + dy * dy + dz * dz > reach * reach || !roomAt(grid, x, y, z)) return false;
            return sees(grid, x + 0.5, eye, z + 0.5, bx + 0.5, by + 0.5, bz + 0.5);
        }

        /** Whether a body with its feet in {@code (x,y,z)} has a face against the block: beside, above or below. */
        private boolean touches(int x, int y, int z) {
            int side = Math.abs(x - cell.getX()) + Math.abs(z - cell.getZ());
            int up = cell.getY() - y; // the block's height above the feet cell
            return side == 1 ? up == 0 || up == 1 : side == 0 && (up == -1 || up == 2);
        }
    }
}
