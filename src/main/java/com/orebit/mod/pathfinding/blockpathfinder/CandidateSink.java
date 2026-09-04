package com.orebit.mod.pathfinding.blockpathfinder;

/**
 * The callback a {@link Movement} pushes its valid destination cells into during node expansion. The
 * A* owns the sink; it tags each accepted edge with the movement currently expanding (so the resulting
 * {@link BlockPathPlan} carries the chosen move per step) and runs the relaxation. Keeping the move's
 * job to "emit (cell, cost)" lets the search internals (open set, g-scores, came-from) stay private to
 * {@link BlockPathfinder}.
 *
 * <p><b>Exactly ONE class in {@code src/main} implements this: {@code BlockPathfinder.Relaxer}.</b> That is
 * deliberate and load-bearing: with a single loaded implementor the JIT binds every {@code out.accept} /
 * {@code out.canImprove} site inside the movements statically (class-hierarchy analysis, no type guard, the
 * relaxer inlined into the movement); a second implementor makes those ~45 sites bimorphic (a guard per
 * call) and a third makes them megamorphic (itable dispatch, no inlining) for the rest of the JVM's life.
 * Diagnostics that need to observe a movement's candidates without relaxing drive the SAME {@code Relaxer}
 * in its passive mode ({@code Relaxer.drivePassive} + {@code BlockPathfinder.PassiveListener}) — never a
 * new implementor. Test sinks live in {@code src/test} (a separate JVM from production).
 */
public interface CandidateSink {

    /**
     * Accept a reachable destination <b>floor cell</b> {@code (x,y,z)} with the per-step {@code cost}
     * (tick-relative; ≥ the search's minimum step cost so the heuristic stays admissible) and the live
     * {@link EditScratch} holding the break/place edits the move folded in ({@code null} for an ordinary
     * move that breaks/places nothing).
     *
     * <p><b>The sink snapshots, and only if it keeps the candidate.</b> The movement passes its reused
     * accumulator, not an immutable {@link StepEdits} — the sink calls {@link EditScratch#snapshot()}
     * itself, <i>after</i> the relaxation gate, so a non-improving candidate (the bulk on build-heavy
     * terrain: every Pillar/MineDown re-reaching an already-cheaper cell) is rejected with <b>zero
     * allocation</b>. The scratch is read synchronously before the movement resets it for its next
     * candidate, so the snapshot is safe.
     */
    void accept(int x, int y, int z, float cost, EditScratch edits);

    /** Accept an ordinary move that carries no break/place edits. */
    default void accept(int x, int y, int z, float cost) {
        accept(x, y, z, cost, null);
    }

    /**
     * Accept a destination in an explicit movement <b>mode</b> ({@link MovementContext#MODE_STANDING} or
     * {@link MovementContext#MODE_PRONE}) — the search keys nodes by {@code (x,y,z,mode)}, so this lands on a
     * distinct row from the same cell in another mode. Only the mode-TRANSITION moves use these (e.g.
     * {@code StartSprintSwim} STANDING→PRONE, {@code Surface} PRONE→STANDING); every ordinary move calls the
     * plain {@link #accept(int,int,int,float,EditScratch)} overloads, which preserve the current node's mode.
     *
     * <p>This is a {@code default} (delegating to the mode-agnostic overload) so {@link CandidateSink} keeps a
     * single abstract method and stays usable as a lambda in tests — the real search relaxer overrides ALL
     * FOUR accept overloads (so no production call bounces through a default), while test/probe sinks (which
     * never expand transition edges meaningfully) just ignore it.
     */
    default void accept(int x, int y, int z, float cost, EditScratch edits, int mode) {
        accept(x, y, z, cost, edits);
    }

    /** Accept a mode-transition destination that carries no break/place edits. */
    default void accept(int x, int y, int z, float cost, int mode) {
        accept(x, y, z, cost, null, mode);
    }

    /**
     * Can a candidate at floor cell {@code (x,y,z)}, in the expanding node's mode, whose FINAL cost is at
     * least {@code minCost}, possibly be accepted by this sink? {@code true} keeps behaviour identical (the
     * default for the test sinks, and what the relaxer's passive diagnostic mode answers); the search's
     * relaxer answers {@code false} exactly when a row for the cell already exists and
     * {@code currentG + minCost >= g[row]}, in which case the movement may skip the candidate's remaining
     * work: relax would have rejected it as "worse" after touching nothing but the row index. A probe that
     * answers {@code true} obliges nothing — the movement runs its full path and {@code accept}s as before.
     *
     * <p><b>{@code minCost} MUST be a true lower bound of every cost this call site can emit for the cell.</b>
     * A bound that is not one is a silent behaviour change (a skipped candidate that would have improved).
     * The probe is not an extra hash lookup on the skip path — it is the {@code intern} lookup relax would
     * have done, hoisted; only the no-skip path pays a second, cache-hot re-probe.
     */
    default boolean canImprove(int x, int y, int z, float minCost) {
        return true;
    }

    /** Mode-explicit form of {@link #canImprove(int, int, int, float)} for the mode-transition moves. */
    default boolean canImprove(int x, int y, int z, int mode, float minCost) {
        return true;
    }
}
