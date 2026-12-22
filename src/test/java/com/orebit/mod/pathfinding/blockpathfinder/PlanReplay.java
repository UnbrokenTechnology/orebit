package com.orebit.mod.pathfinding.blockpathfinder;

import com.orebit.mod.worldmodel.pathing.NavGridView;

import net.minecraft.core.BlockPos;

/**
 * Replays a finished {@link BlockPathPlan} against the library's own move generation: stands at the start,
 * and for every step asks the step's {@link Movement} for its candidates from exactly where the replay is
 * (cell, movement mode, planned edits so far). The step is legal only if the movement itself offers that
 * destination with those edits at that cost, and the follower's phase plan for it can be built. Nothing here
 * knows about string-pulling: a pulled route has to pass as if the search had found it.
 */
public final class PlanReplay {

    private static final int MODES = 4;

    private PlanReplay() {}

    /** Returns {@code null} when every step is legal, else what is wrong with the first illegal one. */
    public static String check(NavGridView grid, BlockPos startFloor, BlockPathPlan plan, BotCaps caps) {
        return check(grid, startFloor, plan, caps, -1, null, new int[plan.size()]);
    }

    /** As above from a given start mode (-1 = derive it) and with earlier edits already planned; fills
     *  {@code modes[i]} with a mode step i can arrive in. */
    static String check(NavGridView grid, BlockPos startFloor, BlockPathPlan plan, BotCaps caps, int startMode,
                        EditSnapshot earlier, int[] modes) {
        final MovementContext ctx = new MovementContext(grid, caps);
        int cx = startFloor.getX(), cy = startFloor.getY(), cz = startFloor.getZ();
        final boolean deep = ctx.built(cx, cy + 1, cz) && ctx.water(cx, cy + 1, cz)
                && ctx.built(cx, cy + 2, cz) && ctx.water(cx, cy + 2, cz);
        // The plan does not carry modes, so every mode the bot can be in is followed; start = the search's rule.
        boolean[] in = new boolean[MODES];
        in[startMode >= 0 ? startMode : deep ? MovementContext.MODE_PRONE : MovementContext.MODE_STANDING] = true;
        float total = 0f;
        for (int i = 0; i < plan.size(); i++) {
            final int tx = plan.waypoint(i).getX(), ty = plan.floorY(i), tz = plan.waypoint(i).getZ();
            final StepEdits want = plan.edits(i);
            final float price = plan.stepCost(i);
            final boolean[] out = new boolean[MODES];
            final float[] seen = {Float.NaN};
            ctx.pathEdits().reset();
            for (int k = i - 1; k >= 0; k--) ctx.pathEdits().add(plan.edits(k));
            if (earlier != null) ctx.pathEdits().addSnapshot(earlier);
            for (int m = 0; m < MODES; m++) {
                if (!in[m]) continue;
                final int mode = m;
                ctx.setMode(m);
                ctx.setNode(cx, cy, cz);
                ctx.setCurrentDoorEdge(cx, cy, cz);
                plan.movement(i).candidates(ctx, cx, cy, cz, new CandidateSink() {
                    @Override
                    public void accept(int x, int y, int z, float cost, EditScratch e) {
                        accept(x, y, z, cost, e, mode);
                    }

                    @Override
                    public void accept(int x, int y, int z, float cost, EditScratch e, int destMode) {
                        if (x != tx || y != ty || z != tz || !sameEdits(want, e)) return;
                        seen[0] = cost;
                        if (Math.abs(cost - price) < 0.01f) out[destMode] = true;
                    }
                });
            }
            final String at = "step " + i + " " + plan.movement(i).getClass().getSimpleName() + " (" + cx + ","
                    + cy + "," + cz + ")->(" + tx + "," + ty + "," + tz + ")";
            boolean any = false;
            for (int m = 0; m < MODES; m++) {
                if (out[m]) modes[i] = m;
                any |= out[m];
            }
            if (!any) {
                return at + (seen[0] != seen[0] ? ": the movement does not offer this step"
                        : ": the movement charges " + seen[0] + ", the plan says " + price);
            }
            try {
                plan.movement(i).plan(cx, cy, cz, tx, ty, tz, cy + 1, ty + 1);
            } catch (RuntimeException e) {
                return at + ": no phase plan: " + e;
            }
            total += price;
            in = out;
            cx = tx;
            cy = ty;
            cz = tz;
        }
        if (Math.abs(total - plan.cost()) > 0.05f + 0.0005f * total) {
            return "steps add up to " + total + ", the plan says " + plan.cost();
        }
        return null;
    }

    private static boolean sameEdits(StepEdits want, EditScratch got) {
        final boolean has = got != null && got.hasEdits();
        if (want == null) return !has;
        if (!has) return false;
        final StepEdits g = new StepEdits();
        got.copyInto(g);
        if (g.breakCount() != want.breakCount() || g.placeCount() != want.placeCount()
                || g.doorSetCount() != want.doorSetCount() || g.clutchKind() != want.clutchKind()) return false;
        for (int i = 0; i < g.breakCount(); i++) {
            if (g.breakAt(i) != want.breakAt(i) || g.breakKindAt(i) != want.breakKindAt(i)) return false;
        }
        for (int i = 0; i < g.placeCount(); i++) if (g.placeAt(i) != want.placeAt(i)) return false;
        for (int i = 0; i < g.doorSetCount(); i++) {
            if (g.doorSetAt(i) != want.doorSetAt(i) || g.doorSetOpenAt(i) != want.doorSetOpenAt(i)) return false;
        }
        return true;
    }
}
