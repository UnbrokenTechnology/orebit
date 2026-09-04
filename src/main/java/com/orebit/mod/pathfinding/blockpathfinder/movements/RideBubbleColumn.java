package com.orebit.mod.pathfinding.blockpathfinder.movements;

import com.orebit.mod.pathfinding.blockpathfinder.BotSteering;
import com.orebit.mod.pathfinding.blockpathfinder.CandidateSink;
import com.orebit.mod.pathfinding.blockpathfinder.MovePlan;
import com.orebit.mod.pathfinding.blockpathfinder.Movement;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.SteerControl;
import com.orebit.mod.worldmodel.navblock.NavBlock;

/**
 * Ride an <b>UP bubble column</b> — the soul-sand conveyor (MOVEMENT-DESIGN.md, Tier 1 water; owner-ratified
 * UP-only scope). A bubble column is a directional water conveyor: an UP column (soul-sand floor,
 * {@code DRAG_DOWN=false}) pushes an entity upward (capped ~+0.7 b/tick submerged, ~+1.8 at the surface —
 * strong enough to eject the rider above the surface). You canNOT reliably hold position mid-column or step
 * out partway; only a <b>same-Y lateral exit at the ENDS</b> is reasonable. The descriptor already classifies
 * these cells ({@link MovementContext#bubbleUp}, from {@link net.minecraft.world.level.block.BubbleColumnBlock}'s
 * {@code DRAG_DOWN}), and they are otherwise WALLED OFF from the swim/walk vocabulary
 * ({@link MovementContext#water}/{@link MovementContext#passable} both reject a bubble cell), so this is the
 * ONE move that ever enters one — as a single MACRO candidate whose interior is never a resting node.
 *
 * <h2>Candidate geometry (why exactly this)</h2>
 * <ol>
 *   <li><b>Entry — lateral, from a STANDING node.</b> The move initiates only from a {@link
 *       MovementContext#MODE_STANDING} node (a bot on land / treading a surface — a submerged bot is
 *       {@code MODE_PRONE}, out of UP-only v1 scope): from floor cell {@code (x,y,z)} the bot's feet layer is
 *       {@code fy = y+1}, and a cardinal neighbour {@code (cx,fy,cz)} that is an {@link MovementContext#bubbleUp
 *       UP-column} cell is the column it swims laterally into (owner: allow lateral entry, the ride always ends
 *       at the top). Bubble cells can't be search nodes, so the candidate spans directly from the START node to
 *       the TOP exit node — the interior is never visited.</li>
 *   <li><b>Ride scan — to the top.</b> From the entry feet layer, climb the CONTIGUOUS {@code BUBBLE_UP} column
 *       up to its top cell ({@code topY} = the highest still-bubble feet layer; the first non-bubble cell above
 *       ends it). Vanilla columns are contiguous by construction (bubbles propagate up from the source), so a
 *       straight upward scan is exact. The column may terminate mid-water OR reach the surface — the cell
 *       directly above the top bubble decides which.</li>
 *   <li><b>Destination — a NORMAL node beside the top.</b> Every exit is a lateral cardinal neighbour of the
 *       COLUMN, emitted {@link MovementContext#MODE_STANDING} (nothing operates on a bubble cell, so the bot
 *       must land on an ordinary standable/swimmable cell from which walk/Surface/Start-sprint-swim resume):
 *       <ul>
 *         <li><b>Bank exit</b> (feet layer {@code topY+1}, node {@code (ex,topY,ez)}): a standable floor at
 *             {@code topY} with two clear body cells above — step out onto land flush with the column top. The
 *             classic soul-sand elevator: ride up, walk onto the shore. Works for both terminations (a bank
 *             beside a surface column, or a rare underwater ledge). Damaging bank floor priced by {@link
 *             MovementContext#floorHazardCost}.</li>
 *         <li><b>Mid-water float-out</b> (feet layer {@code topY+1}, node {@code (ex,topY,ez)}): when the
 *             column tops out into MORE water (the cell above the top bubble is swimmable), a lateral neighbour
 *             whose feet cell is swimmable water — the bot floats up off the last bubble and swims out sideways.
 *             The head is unconstrained: a submerged exit is handed to {@link StartSprintSwim} (2-deep → prone
 *             in place), a surfaced one to {@link Swim}.</li>
 *         <li><b>Surface float-out</b> (feet layer {@code topY}, node {@code (ex,topY-1,ez)}): when the column
 *             reaches the SURFACE (the cell above the top bubble is open air), the water surface IS the top
 *             bubble cell, so a lateral neighbour that is a surface-swim cell (feet water, head air) at that
 *             same level is the same-Y swim-out into the surrounding pool.</li>
 *       </ul>
 *       Bank (feet air) and mid-water float-out (feet water) are mutually exclusive per neighbour; surface
 *       float-out is one level lower, so a neighbour can at most contribute one node per level.</li>
 * </ol>
 *
 * <h2>Cost</h2>
 * {@link #RIDE_BASE} + {@code height ·} {@link #RIDE_PER_BLOCK}, in the tick currency, where {@code height =
 * topY − fy} is the blocks risen. {@link #RIDE_PER_BLOCK} = {@code 1/0.7 ≈ 1.43} ticks/block — the reciprocal
 * of the ~0.7 b/tick submerged conveyor push (the physical time to rise one block). {@link #RIDE_BASE} = a
 * small fixed allowance covering the lateral swim-in at the bottom + the settle/step-out at the top. Both terms
 * are non-negative and derived from the push constant; the ride cost is well above the search's minimum step
 * (≥ {@code RIDE_BASE}), so the octile heuristic stays admissible.
 *
 * <p><b>Per-pop read cost (measured by inspection 2026-08-11 — the older "no cost beyond one {@code
 * bubbleUp} probe" claim was wrong).</b> A bubble column is rare, but the ENTRY PROBE is not free and is
 * not one read: {@code candidates} tests all four feet-level cardinals, each as {@code built(cx,fy,cz)}
 * <b>plus</b> {@code bubbleUp(cx,fy,cz)} — two section resolves apiece — so <b>every STANDING pop pays 8
 * grid reads</b> whether or not a column exists anywhere nearby (the {@code ||} short-circuits only when
 * the cell is unbuilt). Collapsing the pair to one {@code packedAt} + {@code descriptorOf} would halve it;
 * no section-level "anyBubble" prefilter bit may be added to avoid it (hard rule — see the {@code anyDoor}
 * removal in DESIGN-trapdoors.md §8).
 *
 * <h2>Follower — three STATE phases, no timers (no-arbitrary-timers)</h2>
 * The conveyor drives the vertical velocity; the follower must NOT fight it (an input-based {@code holdDepth}'s
 * ±0.04 can't overcome the push — that is exactly why bubble cells are walled off). So the plan is:
 * <ul>
 *   <li><b>ENTER</b> — swim laterally into <b>the column the PLAN committed to</b>, aimed at its cell centre.
 *       The ride column is derivable from data the plan already carries: it is a cardinal neighbour of the
 *       start node that the exit cell is cardinal-adjacent to (the candidate emit geometry above), so
 *       {@link #plan} precomputes those geometric candidates (pure math, ≤ 2 in practice) and the drive steers
 *       into the first that is a LIVE up-column ({@link BotSteering#bubbleUpAt}). Advances only once the bot's
 *       own feet cell IS one of those planned columns and is carrying it — never a merely-adjacent one.
 *       <p><b>Why targeted, not first-found (the 2026-08-15 swimmaze fix).</b> The original ENTER scanned the
 *       feet-level cardinals in fixed order and drove into the FIRST adjacent up-column. With ONE column nearby
 *       (the soul-sand-elevator shape, the {@code bubbleup}/{@code bubbledown} cards) the scan happens to be
 *       right; in a world with several adjacent columns it is a coin toss weighted by scan order. SwimCourse
 *       {@code swimmaze} is the proof: at the ride's start node the +X neighbour (a maze WALL column, scanned
 *       first) and the +Z neighbour (the planned ride) are both up-columns, so the bot accelerated +X into the
 *       wall column, box-clipped it, was conveyed to the open-sky surface and ejected at ~1.7 blocks above the
 *       water — trace-convicted tick by tick (x drift 18.5→19.3 while the segment was pure +Z). The plan always
 *       knew the right column; the drive just never asked it.</li>
 *   <li><b>RIDE</b> — hold horizontal centre on the bot's OWN block column (it is inside the column now), press
 *       NO jump/sink, and let the conveyor lift. Advances once the bot has risen to the exit level or left the
 *       column (feet no longer an up-column).</li>
 *   <li><b>SETTLE</b> — steer laterally to the exit cell and report done only once there AND vertically settled,
 *       by a <b>medium-aware</b> test: a grounded land exit is settled BY being {@code grounded()} (like every
 *       other ground move); the {@code |velY| <} {@link #SETTLE_VELY} stillness gate is applied ONLY to the
 *       buoyant in-water float-out (a bank bot's resting velY ≈ −0.078 never bleeds below SETTLE_VELY, so gating
 *       land on it would freeze the follower). So the next lateral move starts from rest, not mid-launch.
 *       State-based (grounded/velocity + medium), no tick counter.</li>
 * </ul>
 * The whole ride is an IRREVERSIBLE commitment ({@link #commitsAcrossArrival} — once carried up you cannot stop
 * mid-column), so a goal near a mid-column cell must not preempt it, exactly like a parkour arc.
 *
 * <p><b>Headless-testable seam:</b> the candidate geometry + cost read only through {@link MovementContext}
 * (MC-free), so they are unit-tested against a synthetic {@code NavGridView}. The follower phases exercise
 * bubble-column PHYSICS the synthetic grid does not simulate, so they are verified in-game (owner's domain),
 * like every other swim follower.
 */
public final class RideBubbleColumn implements Movement {

    /**
     * Per-block ride cost (ticks) = {@code 1 / 0.7 ≈ 1.43} — the reciprocal of the ~0.7 blocks/tick submerged
     * upward push of an UP bubble column, i.e. the physical time to be carried one block higher. Derived from
     * the push constant so it re-scales if the measured push is refined.
     */
    public static final float RIDE_PER_BLOCK = 1f / 0.7f;

    /**
     * Fixed ride allowance (ticks) added once per ride, independent of height — the lateral swim-in at the
     * bottom plus the settle/step-out at the top (~2 pose-transition steps' worth, cf. {@link Surface#COST} /
     * {@link StartSprintSwim#COST} of {@code 2} each). Keeps a zero-height ride (surface-adjacent entry)
     * priced above the search minimum step so the heuristic stays admissible.
     */
    public static final float RIDE_BASE = 4f;

    /**
     * How many cells ABOVE the top bubble the surface-launch hazard scan covers ({@link #launchCorridorCost}).
     * A surface-terminated column LAUNCHES its rider ballistically above the water, and the bot's 1.8-tall BOX
     * is what takes damage: measured on the open-sky swimmaze launches (nothing arrested them), the feet apex
     * is {@code topY+3.5} and the box top sweeps into {@code topY+5} (exit vy 0.62–0.71, tick-sum verified).
     * One cell of margin for exit-speed variance (the one-cell above-column boost adds +0.1/tick while
     * transited, so a slow exit lingers and leaves faster) gives 6. Deliberately an EMPIRICAL bound, not a
     * closed form — a closed form would model the launch parabola inside the planner, which the ratified
     * fall-is-not-vertical rule forbids; the follower makes reality match, the planner prices a documented
     * envelope. (2026-08-16, the mazelava lava-blanket card.)
     */
    static final int LAUNCH_SCAN = 6;

    /** Vertical-velocity threshold (blocks/tick) below which the top ejection is treated as SETTLED —
     *  <b>the WATER-only stillness gate</b>. It applies ONLY to the buoyant in-water float-out exit, whose velY
     *  oscillates ±0.04 while the bot bobs; sized just above that ±0.04 increment so a floating bot reads settled
     *  and a freshly-ejected one does not. A GROUNDED (dry bank) exit does NOT use this gate — a resting bot's
     *  velY stays at gravity×drag ≈ −0.078 (ground collision never zeroes {@code getDeltaMovement().y}), so a
     *  {@code |velY|<SETTLE_VELY} test would NEVER fire on land and would freeze the follower (no recovery); a
     *  grounded exit is settled BY being grounded, like every other ground move. See {@link #reached}. */
    public static final double SETTLE_VELY = 0.06;

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    @Override
    public void candidates(MovementContext ctx, int x, int y, int z, CandidateSink out) {
        if (ctx.mode() != MovementContext.MODE_STANDING) return; // ride initiates from a standing/tread node
        int fy = y + 1;                                          // the bot's feet layer

        for (int i = 0; i < CARDINALS.length; i++) {
            int[] d = CARDINALS[i]; // i doubles as the prism-ring direction index
            int cx = x + d[0], cz = z + d[1];                   // candidate column (a cardinal neighbour)
            // Entry: a laterally-adjacent UP-column cell at the bot's feet level (owner: allow lateral entry).
            // The entry probe is the cardinal FEET ring resident (INVENTORY §7.8 read-once, now zero reads).
            int pEntry = ctx.ringFeetPacked(i);
            if (pEntry == MovementContext.UNBUILT
                    || !ctx.bubbleUp(ctx.descriptorOf(cx, fy, cz, pEntry))) continue;

            // Ride scan: climb the contiguous BUBBLE_UP column to its top cell (first non-bubble above ends it).
            // The descriptor that TERMINATES the scan is the cell above the top bubble — exactly the one the
            // exit geometry below needs — so it is captured rather than re-read (§7.8: that cell was resolved
            // four times). Kept on descriptorAt, NOT the packedAt seam: bubbleUp's contract covers unbuilt
            // cells via descriptorAt's own out-of-built behaviour, and swapping that for an UNBUILT test
            // would be a behaviour change rather than a read saving.
            int topY = fy;
            long aboveDesc = ctx.descriptorAt(cx, topY + 1, cz);
            while (ctx.bubbleUp(aboveDesc)) {                   // false for unbuilt/air ⇒ terminates
                topY++;
                aboveDesc = ctx.descriptorAt(cx, topY + 1, cz);
            }

            float rideCost = RIDE_BASE + (topY - fy) * RIDE_PER_BLOCK;

            // What sits directly above the top bubble decides the exit geometry.
            boolean builtAbove = ctx.built(cx, topY + 1, cz);
            if (!builtAbove) aboveDesc = 0L;                    // preserves the old `built ? desc : 0L`
            boolean aboveWater = builtAbove && ctx.water(aboveDesc);                    // mid-water termination
            boolean aboveAir = builtAbove && ctx.passable(aboveDesc) && !ctx.water(aboveDesc); // surface reached

            // A surface-terminated column LAUNCHES its rider through the cells above it — whatever exit is
            // taken (bank exits ride to the top and launch too). Price the ride column's launch corridor into
            // the base ride cost (each exit adds its own column's corridor below — the measured launch drifts
            // ~1.5 blocks laterally toward the exit). PRICED, not refused: an immune bot pays only the transit
            // surcharges and may legally ride a lava-capped column; a mortal bot's flat-HP charges bury the
            // ride against any comparable route. Found by the mazelava card: the planner rode into the lava
            // blanket (tick 106, hp 20 -> 16) because this corridor was free.
            if (aboveAir) {
                rideCost += launchCorridorCost(ctx, cx, topY, cz);
            }

            for (int[] e : CARDINALS) {
                int ex = cx + e[0], ez = cz + e[1];

                // Exit A — step/float out at feet layer topY+1 (node floor = topY).
                if (ctx.built(ex, topY, ez) && ctx.built(ex, topY + 1, ez) && ctx.built(ex, topY + 2, ez)) {
                    long floorDesc = ctx.descriptorAt(ex, topY, ez);
                    if (ctx.standable(floorDesc)
                            && ctx.passable(ex, topY + 1, ez) && ctx.passable(ex, topY + 2, ez)) {
                        // Bank: solid footing flush with the column top + two clear body cells (feet air).
                        // A surface-terminated ride launches before the step-out, so the bank column's launch
                        // corridor is priced too (a mid-water termination has no launch — aboveAir is false).
                        float bankCost = rideCost + ctx.floorHazardCost(floorDesc)
                                + (aboveAir ? launchCorridorCost(ctx, ex, topY, ez) : 0f);
                        out.accept(ex, topY, ez, bankCost, MovementContext.MODE_STANDING);
                    } else if (aboveWater && ctx.water(ex, topY + 1, ez)) {
                        // Mid-water float-out: the column tops into water and the neighbour feet is swimmable
                        // (feet water — mutually exclusive with the bank case). Head free (Surface / StartSprintSwim take over).
                        out.accept(ex, topY, ez, rideCost, MovementContext.MODE_STANDING);
                    }
                }

                // Exit B — surface float-out at feet layer topY (node floor = topY-1), only when the column
                // reached the surface (open air above the top bubble). A same-Y lateral swim-out into the
                // surrounding surface pool: neighbour feet swimmable water, head open air. The exit column's
                // own launch corridor is priced per-exit (the launch drifts laterally toward the exit).
                if (aboveAir && ctx.built(ex, topY, ez) && ctx.built(ex, topY + 1, ez)
                        && ctx.water(ex, topY, ez)
                        && ctx.passable(ex, topY + 1, ez) && !ctx.water(ex, topY + 1, ez)) {
                    out.accept(ex, topY - 1, ez, rideCost + launchCorridorCost(ctx, ex, topY, ez),
                            MovementContext.MODE_STANDING);
                }
            }
        }
    }

    /**
     * The surface-launch hazard price of one column: the flat damaging-cell charge
     * ({@link MovementContext#floorHazardCost(long)} — 1 HP in the {@code costPerHitpoint} currency, mortal
     * bots only, MEDIA-AGNOSTIC) summed over the {@link #LAUNCH_SCAN} cells above the top bubble, ×2 because
     * the ballistic pass crosses each cell twice (up and back down). NOT {@code cellTransitCost}: its HP term
     * is gated on {@code isPassable}, which excludes fluids — exactly the lava blanket this scan exists to
     * price (measured: the gate let the mazelava charge silently drop to zero). The flat charge understates
     * lava's real ~8–15 HP launch bill, but one charged cell already outprices any comparable route — the
     * established safe-direction convention — and an immune bot pays nothing and keeps the ride: PRICED,
     * never refused. The scan STOPS at the first COLLISION cell (a solid lid bonks the launch; everything
     * above it is unreachable — {@code passable} would wrongly stop at enterable fluids) and at the first
     * unbuilt cell (optimistic air, the §6 boundary).
     */
    private static float launchCorridorCost(MovementContext ctx, int x, int topY, int z) {
        float c = 0f;
        for (int i = 1; i <= LAUNCH_SCAN; i++) {
            if (!ctx.built(x, topY + i, z)) break;          // unbuilt reads optimistic — never charge it
            long d = ctx.descriptorAt(x, topY + i, z);
            if (NavBlock.hasCollision(d)) break;            // a solid lid ends the launch; above is unreachable
            c += ctx.floorHazardCost(d);
        }
        return 2f * c;
    }

    /**
     * The ride is an irreversible cross-arrival commitment (once the conveyor carries the bot up it cannot stop
     * mid-column), so a goal within the arrival radius of a mid-column cell must not preempt it — the same rule
     * a parkour arc uses (see {@link Movement#commitsAcrossArrival}).
     */
    @Override
    public boolean commitsAcrossArrival() {
        return true;
    }

    @Override
    public boolean reached(BotSteering b, int wx, int wy, int wz, Movement next) {
        // Arrived only once at the exit cell AND vertically settled. The settle test is MEDIUM-AWARE: a grounded
        // land exit is settled BY being grounded (like every other ground move — a resting bot's velY stays at
        // gravity×drag ≈ −0.078, never zeroed by ground collision, so a |velY|<SETTLE_VELY gate would NEVER fire
        // on a dry bank and freeze the follower); the velY-stillness gate applies ONLY to the buoyant in-water
        // float-out (velY oscillates ±0.04 while bobbing).
        //
        // The GROUNDED arm block-matches Y; the WATER arm does not (a water exit bobs across the cell seam).
        // Y-matching the grounded arm is the 2026-08-16 rim-landing fix: the open-sky surface launch scatters
        // the ballistic landing by ±1 block, and one landing put the bot GROUNDED on the tank's rim wall — the
        // right x/z but a full cell ABOVE the waypoint, dry, with the next move (a prone-in-water transition)
        // teed up on footing its plan never had. An unmatched grounded arm declared that arrival; the cursor
        // advanced, and the course's eject guard convicted the walk back to the water because the ride's
        // exemption had ended with the move. A legitimate BANK exit stands exactly at the waypoint's feet cell,
        // so footY == wy costs it nothing; a rim landing stays un-reached, the settle keeps recentring, and the
        // bot walks off the lip into the lane still owned by this move.
        return b.footX() == wx && b.footZ() == wz
                && ((b.grounded() && b.footY() == wy) || (b.inWater() && Math.abs(b.velY()) < SETTLE_VELY))
                && Movement.teedUp(b, wx, wy, wz, next);
    }

    @Override
    public MovePlan plan(int fx, int fy, int fz, int tx, int ty, int tz, int fromFootY, int toFootY) {
        // Bubble-column nodes are in fluid (non-standable floor) → feetYOf returns floorY+1; fromFootY/toFootY
        // == fy+1/ty+1 (the partial-floor frame does not apply here).
        //
        // The ride column, recovered from the candidate emit geometry (see the class doc's ENTER note): a
        // cardinal neighbour of the start node that the exit cell is cardinal-adjacent to. Pure math on plan
        // data — the drive filters these against the live grid (bubbleUpAt), so a candidate that is not
        // actually a column (possible only for a diagonal or same-cell exit, where the geometry admits two)
        // is skipped at drive time. If two candidates are BOTH live columns the first is taken — either one
        // is a column the exit cell adjoins, and the A* itself cannot name which it priced at this seam.
        final int[][] rideCols = rideColumnCandidates(fx, fz, tx, tz);
        MovePlan plan = new MovePlan();
        // ENTER: swim into the PLANNED column (cell-centre aim). Done once the bot's own feet cell IS one of
        // the planned columns and is carrying it — a merely-adjacent wall column must not advance the phase.
        plan.phase("enter")
                .drive((b, v) -> driveIntoColumn(b, rideCols))
                .advanceWhen(b -> b.inWater() && isPlannedColumn(rideCols, b.footX(), b.footZ())
                        && b.bubbleUpAt(b.footX(), b.footY(), b.footZ()));
        // RIDE: hold horizontal centre on the bot's own column; NO jump/sink — the conveyor drives velY. Done
        // once risen to the exit level or out of the column (feet no longer an up-column).
        plan.phase("ride")
                .drive((b, v) -> holdColumn(b))
                .advanceWhen(b -> b.footY() >= ty || !b.bubbleUpAt(b.footX(), b.footY(), b.footZ()));
        // SETTLE: steer laterally to the exit cell; done once there AND vertically settled. Medium-aware, mirror
        // of reached(): a grounded land exit settles on grounded() AT the planned feet cell (the Y-match is the
        // rim-landing fix — see reached()); the |velY|<SETTLE_VELY stillness gate is water-only (a resting bank
        // bot's velY ≈ −0.078 never bleeds below SETTLE_VELY).
        plan.phase("settle")
                .drive((b, v) -> { b.setSprinting(false); SteerControl.recenterOnTarget(b, v); })
                .done(b -> b.footX() == tx && b.footZ() == tz
                        && ((b.grounded() && b.footY() == toFootY)
                                || (b.inWater() && Math.abs(b.velY()) < SETTLE_VELY)));
        return plan;
    }

    /**
     * The ride-column candidates for a planned {@code (fx,fz) → (tx,tz)} transition: cardinal neighbours of the
     * start node the exit cell is cardinal-adjacent to. For the common straight-through exit (target 2 cells
     * away on one axis) this is UNIQUE; a diagonal exit admits 2 and a ride that steps back onto its own start
     * column admits 4 — the drive's live {@code bubbleUpAt} filter resolves those against the world.
     */
    private static int[][] rideColumnCandidates(int fx, int fz, int tx, int tz) {
        int[][] out = new int[4][];
        int n = 0;
        for (int[] d : CARDINALS) {
            int cx = fx + d[0], cz = fz + d[1];
            if (Math.abs(tx - cx) + Math.abs(tz - cz) == 1) out[n++] = new int[]{cx, cz};
        }
        int[][] trimmed = new int[n][];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    /** Whether {@code (x,z)} is one of the plan's ride-column candidates. */
    private static boolean isPlannedColumn(int[][] cols, int x, int z) {
        for (int[] c : cols) {
            if (c[0] == x && c[1] == z) return true;
        }
        return false;
    }

    /** ENTER drive: face + forward toward the CENTRE of the plan's ride column — the first candidate that is a
     *  live up-column at the bot's feet level (state probe, no timer). Aiming at the cell centre (not the bare
     *  cardinal axis) pulls lateral drift back onto the seam crossing; the proportional pull (same shape as
     *  {@link #holdColumn}) makes an already-centred bot degenerate to a hold instead of a random-facing push.
     *  None live (grid changed) → hold rather than wander. Never sprints (a slow, controlled conveyor entry). */
    private static void driveIntoColumn(BotSteering b, int[][] cols) {
        int by = b.footY();
        for (int[] c : cols) {
            if (b.bubbleUpAt(c[0], by, c[1])) {
                double dx = (c[0] + 0.5) - b.x();
                double dz = (c[1] + 0.5) - b.z();
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist > 1.0e-4) {
                    b.faceHorizontally(dx, dz);
                    b.setForward((float) Math.min(1.0, dist));
                } else {
                    b.setForward(0.0f);
                }
                b.setSprinting(false);
                return;
            }
        }
        b.setForward(0.0f); // no live planned column at feet level — hold rather than wander
    }

    /** RIDE drive: hold horizontal centre on the bot's OWN block column (it is inside the column) with a
     *  proportional pull, and press NO vertical input — the up-column conveyor owns velY. */
    private static void holdColumn(BotSteering b) {
        double cx = (b.footX() + 0.5) - b.x();
        double cz = (b.footZ() + 0.5) - b.z();
        double dist = Math.sqrt(cx * cx + cz * cz);
        if (dist > 1.0e-4) {
            b.faceHorizontally(cx, cz);
            b.setForward((float) Math.min(1.0, dist)); // ~0 when centred, re-pushes on drift toward the flank
        } else {
            b.setForward(0.0f);
        }
        b.setSprinting(false);
    }

    /** Permissive entry: this move's servo establishes its own stance, so it accepts any pose (see
     *  {@link Movement#entryReady}). Also exactly the pre-2026-08-15 behaviour, where no entry test existed. */
    @Override
    public boolean entryReady(BotSteering b, int wx, int wy, int wz) {
        return true;
    }
}
