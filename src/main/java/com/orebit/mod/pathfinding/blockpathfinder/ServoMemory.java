package com.orebit.mod.pathfinding.blockpathfinder;

/**
 * Per-bot memory for the servo's <b>disturbance observer</b> (DESIGN-servo-normalization.md §2.1/§2.2).
 *
 * <p>{@link SteerControl} is static and stateless by design; this is the one thing it needs to remember
 * between ticks, so it hangs off the bot. {@link BotSteering#servoMemory()} returns {@code null} by default,
 * which disables the observer entirely — a harness double that does not supply one keeps exactly the old
 * behaviour.
 *
 * <h2>What the observer is for</h2>
 * The servo cascade is <i>anchor &rarr; desired velocity &rarr; velocity error &rarr; thrust</i>, and every
 * term in it vanishes at zero error. So under a CONSTANT external push it settles at a standing offset: the
 * thrust it schedules shrinks with the remaining distance while the push does not, and where those two
 * curves cross is a stable attractor short of the waypoint. Convicted on the flagship at
 * {@code (492,37,576)} (2026-08-31): a prone {@code DiagonalSprintSwim} sat 0.208 short of its segment end
 * for 29,121 ticks at {@code fwd=0.42} with velocity pinned at {@code 0.0000} — full throttle, correct
 * heading, no horizontal collision, and {@code reached} never satisfiable. Pinned by the {@code diagcascade}
 * card, where the push is the full {@code 0.014}/tick.
 *
 * <h2>Why the estimate INTEGRATES rather than averaging</h2>
 * A plain low-pass of the observed residual cannot work: once compensation is applied the bot lands on its
 * target, the residual goes to zero, the estimate decays, and the push comes straight back — a slow
 * oscillation. What the residual actually measures is the ERROR IN THE ESTIMATE, so the estimate accumulates
 * it and holds when it is right. That is classical integral action, and it is what removes a standing offset.
 *
 * <h2>Frames</h2>
 * {@link #dEstX}/{@link #dEstZ} are <b>pre-drag</b> per-tick velocity increments, the same frame vanilla adds
 * its fluid push in ({@code Entity.updateFluidHeightAndDoFluidPushing} runs in {@code baseTick}, before
 * {@code travel} applies the input accel, and friction lands at the end of the tick). That is what makes the
 * feed-forward exact rather than approximate: {@code u_ff = -d/A}, folded into the input {@code actuate}
 * already solves in closed form.
 *
 * <p>Medium-agnostic on purpose. It captures whatever the bot's own model fails to explain — water flow,
 * bubble columns, a mob shove — so it is not a water special case and carries no water-tuned constant.
 */
public final class ServoMemory {

    /** Estimated external per-tick velocity increment, PRE-drag, blocks/tick. */
    double dEstX, dEstZ;

    /** The velocity {@code actuate} solved for last tick — what this tick's velocity SHOULD have been. */
    double lastDesiredX, lastDesiredZ;

    /**
     * Whether last tick's solution was actually deliverable, and therefore whether this tick's residual is
     * attributable to the WORLD rather than to us. False after a saturated tick (we asked for more than the
     * keys can give, so the shortfall is our own clipping), after a quiescent tick, and after a horizontal
     * collision (a wall is not a force to fight — compensating for it just presses harder into the wall).
     */
    boolean armed;

    /** Position at the last armed tick; a large jump means a teleport or a re-seat, not a disturbance. */
    double lastX, lastZ;

    /** Drop the estimate — used when the residual is not trustworthy (teleport, re-seat). */
    void reset() {
        dEstX = 0.0;
        dEstZ = 0.0;
        armed = false;
    }
}
