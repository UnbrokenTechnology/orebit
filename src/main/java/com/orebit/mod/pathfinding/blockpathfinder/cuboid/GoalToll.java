package com.orebit.mod.pathfinding.blockpathfinder.cuboid;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.EditSnapshot;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar;
import com.orebit.mod.pathfinding.blockpathfinder.movements.SprintSwim;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavGridView;

import net.minecraft.core.BlockPos;

/**
 * What it must cost to get to the goal, read off the one uniform box around it: the look at the platform before
 * climbing. Two shapes are recognised.
 *
 * <ul>
 *   <li><b>Air below the goal</b> (a platform, a ledge, a floating block): nothing in the box can be stood on, so
 *       every level is gained by a {@link Pillar} step or by an Ascend that builds its own support and step. If a
 *       platform closes the column, the route also has to come out from under it and back.</li>
 *   <li><b>Rock around the goal</b>: a body is two cells tall, so entering a new column breaks two blocks and
 *       every level breaks one.</li>
 * </ul>
 *
 * A route may also leave the box. Where the box ends at something (a ladder, water, a cave) that way is priced at
 * its bare travel. Where it ends only because the look ended ({@code cuboidBound}) or no chunk is loaded behind
 * it, nothing is known beyond, and it carries the greedy weight, exactly the trust the plain search puts in such
 * cells. Where it ends at the edge of the search ({@code confineBound}) there is no way out.
 *
 * <p>Filled once by {@link #probe}, only for a search that has already run long.
 */
public final class GoalToll {

    private static final int NONE = 0, AIR = 1, ROCK = 2;
    private static final float WALK = Traverse.FLAT_COST;
    private static final float DIAGONAL_EXTRA = WALK * (1.41421356f - 1f);
    private static final float CLOSED = 1e9f;
    /** Beyond the box there may be water, and sprint swimming is the fastest travel there is. */
    private static final float SWIM = SprintSwim.COST / WALK;

    /** What travel at trust {@code side} is charged: at weight 1, the proof, it may all be swum. */
    private static float pace(float side, float weight) {
        return side == 1f && weight == 1f ? SWIM : side * weight;
    }

    private int kind;
    private int gx, gy, gz, tolXZ, tolY;
    private int minX, maxX, minY, maxY, minZ, maxZ;
    /** Trust in the travel beyond each side of the box: 1, the greedy weight, or {@link #CLOSED}. */
    private float east, west, south, north;

    // AIR
    private int topLevel;
    private float place, perLevel, lastLevel;
    private boolean roof;
    private float roofDig;
    private int roofMinX, roofMaxX, roofMinZ, roofMaxZ, roofY;

    // ROCK
    private float dig, upExtra, topToll, bottomToll;

    public boolean isActive() {
        return kind != NONE;
    }

    public void probe(NavGridView grid, NavGridCuboidsView cuboids, RegionBound look, RegionBound confine, int sy,
                      int gx, int gy, int gz, int tolXZ, int tolY, BotCaps caps, MovementContext ctx,
                      float hWeight, EditSnapshot baseline) {
        kind = NONE;
        if (cuboids == null || baseline != null) return; // a splice's earlier edits are not in the box
        this.gx = gx;
        this.gy = gy;
        this.gz = gz;
        this.tolXZ = tolXZ;
        this.tolY = tolY;
        final Cuboid box = new Cuboid();
        cuboids.cuboidAt(gx, gy + 1, gz, Axes.AXIS_Y, +1, box);
        if (!box.isValid()) return;
        final long body = NavBlock.descriptor((short) box.navtype());
        if (NavBlock.hasCollision(body)) {
            if (caps.canBreak() && NavBlock.isBreakable(body) && !NavBlock.isPassable(body)) rock(grid, box, ctx, body);
        } else if (caps.canPlace() && gy - tolY > sy + 1) {
            air(grid, cuboids, box, ctx);
        }
        if (kind == NONE) return;
        final boolean e = unbuilt(grid, maxX + 1, maxX + 1, minZ, maxZ), w = unbuilt(grid, minX - 1, minX - 1, minZ, maxZ);
        final boolean s = unbuilt(grid, minX, maxX, maxZ + 1, maxZ + 1), n = unbuilt(grid, minX, maxX, minZ - 1, minZ - 1);
        east = beyond(e, maxX, look.maxX(), confine == null ? Integer.MAX_VALUE : confine.maxX(), hWeight);
        west = beyond(w, -minX, -look.minX(), confine == null ? Integer.MAX_VALUE : -confine.minX(), hWeight);
        south = beyond(s, maxZ, look.maxZ(), confine == null ? Integer.MAX_VALUE : confine.maxZ(), hWeight);
        north = beyond(n, -minZ, -look.minZ(), confine == null ? Integer.MAX_VALUE : -confine.minZ(), hWeight);
    }

    private static float beyond(boolean unbuilt, int face, int look, int confine, float hWeight) {
        return face >= confine ? CLOSED : unbuilt || face >= look ? hWeight : 1f;
    }

    /** Whether the box ends here only because nothing of the world is loaded behind this whole side. */
    private boolean unbuilt(NavGridView grid, int x0, int x1, int z0, int z1) {
        for (int y = minY; ; y = Math.min(maxY, y + 16)) {
            for (int x = x0; ; x = Math.min(x1, x + 16)) {
                for (int z = z0; ; z = Math.min(z1, z + 16)) {
                    if (grid.built(x, y, z)) return false;
                    if (z == z1) break;
                }
                if (x == x1) break;
            }
            if (y == maxY) return true;
        }
    }

    private void take(Cuboid b) {
        minX = b.minX; maxX = b.maxX; minY = b.minY; maxY = b.maxY; minZ = b.minZ; maxZ = b.maxZ;
    }

    private void air(NavGridView grid, NavGridCuboidsView cuboids, Cuboid box, MovementContext ctx) {
        cuboids.cuboidAt(gx, gy, gz, Axes.AXIS_Y, +1, box);
        if (!box.isValid()) return;
        roof = box.navtype() != NavBlock.AIR;
        int goalLevel = gy - tolY;
        if (roof) {
            final long floor = NavBlock.descriptor((short) box.navtype());
            // Only a plain solid floor closes the column: a hatch opens, a scaffold is climbed through.
            if (!NavBlock.isStandable(floor) || NavBlock.isPassable(floor) || NavBlock.isClimbable(floor)
                    || NavBlock.openable(floor) != 0) return;
            roofMinX = box.minX; roofMaxX = box.maxX; roofMinZ = box.minZ; roofMaxZ = box.maxZ;
            roofY = box.minY;
            if (gx - tolXZ < roofMinX || gx + tolXZ > roofMaxX || gz - tolXZ < roofMinZ || gz + tolXZ > roofMaxZ) return;
            roofDig = ctx.caps().canBreak() && NavBlock.isBreakable(floor)
                    ? (box.maxY - box.minY + 1) * ctx.breakCost(floor, 1f) : CLOSED;
            if (goalLevel <= roofY - 3) return;   // the goal is reached standing under the platform
            goalLevel = box.maxY;                 // it is only reached standing on it; stepping up onto it is free
            cuboids.cuboidAt(gx, roofY - 1, gz, Axes.AXIS_Y, +1, box);
            if (!box.isValid() || box.navtype() != NavBlock.AIR) return;
        }
        take(box);
        topLevel = Math.min(maxY, goalLevel - (roof ? 1 : 0));
        if (topLevel <= minY + 1) return;
        place = ctx.placeCost();
        perLevel = Math.min(Pillar.COST + place, 2f * place);
        // The top level's feet cell lies above the box: a ladder there would save the placement.
        lastLevel = roof && topLevel == maxY && !rimIsAir(grid) ? 0f : perLevel;
        kind = AIR;
    }

    /** Whether nothing but air surrounds the platform at its own height. */
    private boolean rimIsAir(NavGridView grid) {
        for (int x = roofMinX - 1; x <= roofMaxX + 1; x++) {
            if (!air(grid, x, roofMinZ - 1) || !air(grid, x, roofMaxZ + 1)) return false;
        }
        for (int z = roofMinZ; z <= roofMaxZ; z++) {
            if (!air(grid, roofMinX - 1, z) || !air(grid, roofMaxX + 1, z)) return false;
        }
        return true;
    }

    private boolean air(NavGridView grid, int x, int z) {
        final int p = grid.packedAt(x, roofY, z);
        return p != NavGridView.UNBUILT && (p & 0x3FF) == NavBlock.AIR;
    }

    private void rock(NavGridView grid, Cuboid box, MovementContext ctx, long body) {
        take(box);
        dig = ctx.breakCost(body, 1f);
        // The arrival box and the body standing in it must lie wholly in the rock.
        if (gx - tolXZ < minX || gx + tolXZ > maxX || gz - tolXZ < minZ || gz + tolXZ > maxZ
                || gy - tolY < minY || gy + tolY + 2 > maxY) return;
        upExtra = Math.min(ctx.caps().canPlace() ? ctx.placeCost() : CLOSED, 2f * dig);
        topToll = (maxY - (gy + tolY)) * (WALK + dig);
        bottomToll = grid.packedAt(gx, minY - 1, gz) == NavGridView.UNBUILT ? CLOSED
                : (gy - tolY + 2 - minY) * dig;
        kind = ROCK;
    }

    /**
     * Whether the cheapest conceivable route from here stays in the box, so that a quick route can be proven. If a
     * way out of the box might be cheaper (a ladder at its side), only searching can tell.
     */
    public boolean decides(int x, int y, int z) {
        return kind == ROCK || insideAir(x, y, z, 1f) <= from(x, y, z, 1f) * 1.0001f;
    }

    /** Pops a quick route from here may take: a few times its length. */
    public int patience(int x, int y, int z) {
        return 32 + 4 * (Math.abs(x - gx) + Math.abs(z - gz) + Math.abs(y - gy));
    }

    /**
     * The quick route's estimate, not a bound: travel carries {@code weight}, and a tower begun in the wrong column
     * pays for the blocks it takes to bridge to the right one.
     */
    public float guide(int x, int y, int z, float weight) {
        float h = from(x, y, z, weight);
        if (kind == AIR && roof && y >= minY && y < topLevel) {
            final int out = Math.max(Math.max(roofMinX - x, x - roofMaxX), Math.max(roofMinZ - z, z - roofMaxZ));
            h += place * (out > 0 ? out - 1 : 1 - out);
        }
        return h;
    }

    /** The least a route from this cell to the goal can cost, with travel carrying {@code weight}. */
    public float from(int x, int y, int z, float weight) {
        return kind == AIR ? fromAir(x, y, z, weight) : fromRock(x, y, z, weight);
    }

    private static int past(int d, int tol) {
        return Math.max(0, Math.abs(d) - tol);
    }

    private static float flat(int dx, int dz) {
        return WALK * Math.max(dx, dz) + DIAGONAL_EXTRA * Math.min(dx, dz);
    }

    /** Horizontal travel that leaves the given columns on its way to the goal, each side at its own trust. */
    private float round(int x, int z, int x0, int x1, int z0, int z1, float e, float w, float s, float n) {
        final int dx = past(x - gx, tolXZ), dz = past(z - gz, tolXZ);
        // Out to a side and back is as far as going to the goal's mirror image behind that side.
        float r = e * flat(Math.max(0, 2 * (x1 + 1) - (gx + tolXZ) - x), dz);
        r = Math.min(r, w * flat(Math.max(0, x - (2 * (x0 - 1) - (gx - tolXZ))), dz));
        r = Math.min(r, s * flat(dx, Math.max(0, 2 * (z1 + 1) - (gz + tolXZ) - z)));
        return Math.min(r, n * flat(dx, Math.max(0, z - (2 * (z0 - 1) - (gz - tolXZ)))));
    }

    private float travelAir(int x, int y, int z, float weight) {
        final float travel = weight * flat(past(x - gx, tolXZ), past(z - gz, tolXZ));
        // Two levels below the platform the head is already in it: that hole is dug.
        if (!roof || y >= roofY - 2 || x < roofMinX || x > roofMaxX || z < roofMinZ || z > roofMaxZ) return travel;
        return Math.min(travel + roofDig,
                weight * round(x, z, roofMinX, roofMaxX, roofMinZ, roofMaxZ, 1f, 1f, 1f, 1f));
    }

    private float insideAir(int x, int y, int z, float weight) {
        final float travel = travelAir(x, y, z, weight);
        if (y >= topLevel) return travel;
        final float climb = lastLevel + Math.max(0, topLevel - Math.max(y, minY) - 1) * perLevel;
        return travel + climb + (y < minY ? place : 0f); // the first level can be stepped onto from the ground
    }

    private float fromAir(int x, int y, int z, float weight) {
        final boolean inside = x > minX - (west == CLOSED ? 1 : 0) && x < maxX + (east == CLOSED ? 1 : 0)
                && z > minZ - (north == CLOSED ? 1 : 0) && z < maxZ + (south == CLOSED ? 1 : 0);
        final float travel = travelAir(x, y, z, weight);
        if (!inside || y >= topLevel) return weight == 1f ? SWIM * travel : travel;
        return Math.min(insideAir(x, y, z, weight), Math.max(weight == 1f ? SWIM * travel : travel,
                round(x, z, minX + 1, maxX - 1, minZ + 1, maxZ - 1,
                        pace(east, weight), pace(west, weight), pace(south, weight), pace(north, weight))));
    }

    /** Digging the whole way; {@link #CLOSED} for a cell outside the rock. */
    private float insideRock(int x, int y, int z, float weight) {
        if (x < minX || x > maxX || z < minZ || z > maxZ || y < minY - 1 || y > maxY) return CLOSED;
        final int l = past(x - gx, tolXZ) + past(z - gz, tolXZ), v = past(y - gy, tolY);
        if (y == maxY) return CLOSED; // on top of the rock: priced as the way in over the top
        final float in = weight * WALK * Math.max(l, v) + dig * (2 * l + v);
        return y < gy ? in + upExtra * Math.max(0, v - l) : in;
    }

    private float fromRock(int x, int y, int z, float weight) {
        final float out = WALK * pace(1f, weight);
        final int dx = past(x - gx, tolXZ), dz = past(z - gz, tolXZ);
        // Over each face: the way to it, then the digging behind it.
        // From the top, only the first step down goes sideways for nothing; later ones break a block more.
        float best = topToll + Math.max(out * (y < maxY ? maxY - y : 0.5f * (y - maxY)),
                pace(1f, weight) * Math.min(1f, dig / WALK) * Math.max(0f, flat(dx, dz) - WALK));
        best = Math.min(best, bottomToll + out * 0.5f * Math.abs(y - minY));
        int in = maxX - gx - tolXZ + 1;
        best = Math.min(best, 2f * dig * in + pace(east, weight) * flat(Math.abs(x - maxX - 1) + in, dz));
        in = gx - tolXZ - minX + 1;
        best = Math.min(best, 2f * dig * in + pace(west, weight) * flat(Math.abs(x - minX + 1) + in, dz));
        in = maxZ - gz - tolXZ + 1;
        best = Math.min(best, 2f * dig * in + pace(south, weight) * flat(dx, Math.abs(z - maxZ - 1) + in));
        in = gz - tolXZ - minZ + 1;
        best = Math.min(best, 2f * dig * in + pace(north, weight) * flat(dx, Math.abs(z - minZ + 1) + in));
        return Math.min(best, insideRock(x, y, z, weight));
    }
}
