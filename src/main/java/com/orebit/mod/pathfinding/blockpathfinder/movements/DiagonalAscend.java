package com.orebit.mod.pathfinding.blockpathfinder.movements;

import com.orebit.mod.pathfinding.blockpathfinder.BotSteering;
import com.orebit.mod.pathfinding.blockpathfinder.CandidateSink;
import com.orebit.mod.pathfinding.blockpathfinder.MovePlan;
import com.orebit.mod.pathfinding.blockpathfinder.Movement;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.SteerControl;

/**
 * Jump to a diagonally-adjacent floor cell ONE level up — the dry 3-axis move
 * (DESIGN-diagonal-vertical-moves.md; DESIGN-region-corner-crossing-v2.md §2.1's named fast-follow, the
 * move that makes the region tier's vertex corner chain realizable). {@link Diagonal}'s corner-clearance
 * rule fused with {@link Ascend}'s jump arithmetic: the bot walks toward the corner while holding jump and
 * lands one cell over on both horizontal axes and one up.
 *
 * <p><b>No folded edits, ever (owner ruling O2).</b> Grid-aligned edits are by necessity per-axis, and a
 * per-axis edit sequence is exactly {@link Ascend}+{@link Traverse}'s job — so this move REFUSES unless the
 * destination floor is already standable and every swept cell already passable. Like {@link Diagonal}, the
 * geometry is a precondition and a changed world is the envelope's business; declaring needs here would let
 * the executor mine cells the search never paid for. No same-level arm, no trapdoor arm, no build arm (D5).
 *
 * <p><b>Ownership window (owner ruling O3, mirroring {@link Ascend}'s carve-outs).</b> Emits only for
 * {@code STEP_ASSIST_MAX_RISE < rise(1, destTop, startTop) ≤ JUMP_RISE}. Above, one jump cannot gain it.
 * Below is the KNOWN UNOWNED BAND (D4): cardinal Ascend defers {@code rise ≤ 9} to Traverse's step-assist,
 * but no diagonal move emits a {@code dy=+1} small-rise step (e.g. full block → slab-one-up diagonally,
 * rise 8) — a pre-existing hole (never routable before this move existed either), deliberately not closed
 * here and pinned by test so closing it later is a visible change. Plain {@code topY} both ends — no
 * diagonal stair directionality, {@link Diagonal}'s own conservative-16 reading (a diagonal edge has no
 * single facing for {@link MovementContext#directionalTopY} to resolve).
 *
 * <p><b>The swept cells are {@link MovementContext#arcPassable ARC}-gated, not merely passable (owner
 * arc rule 2026-07-31, extended here 2026-08-31).</b> This is a JUMP — its feet path flies through the
 * corner columns and lands in the destination feet cell, and vanilla arrests any airborne feet the
 * moment they enter a climbable (±0.15 clamp), which the drive's held jump then converts into a climb:
 * a vine in the landing feet cell rode the bot to the curtain top in a permanent never-grounded hover
 * (flagship (207,118,297), 2026-08-30; deterministic card {@code run-vinebridge.ps1 -Variant vineup}).
 * A vined diagonal is instead composed from the vetted vocabulary — Traverse-in / Climb-up /
 * Traverse-out, or cardinal {@link Ascend}'s climbable-transit discriminator — exactly what the planner
 * already emits when the cells offer it (the vineup card's cuts 4/6/8). The landing HEAD cell keeps the
 * flags fast path ({@link Parkour}'s landing-body idiom: {@code onClimbable} is a FEET-block test).
 *
 * <p><b>Corner sweep is {@code y+1..y+3}, strict passable (D2).</b> One row taller than walking
 * {@link Diagonal}'s {@code y+1..y+2} — the jump arc carries the feet through the corner columns' second
 * row and the head to {@code +3.05} — and capped at {@code y+3} by {@link Ascend}'s own truncated-apex
 * argument (its source-column {@code HEADROOM_JUMP} bar): a ceiling at the top of {@code y+3} caps feet at
 * {@code +1.2}, still enough for a full-block rise, and the 0.05 apex-head poke into {@code y+4} is the
 * same one cardinal Ascend accepts over its own columns today. {@link DiagonalParkour}'s {@code y+1..y+4}
 * is the BALLISTIC-gap contrast (full apex mid-gap at sprint speed) and deliberately not copied. Corner
 * brushes are priced at the full per-cell rate, Diagonal-style.
 */
public final class DiagonalAscend implements Movement {

    /**
     * Base cost, in <b>ticks</b> = {@link Diagonal#COST} ({@code FLAT_COST · √2} ≈ 6.55): a diagonal walk
     * step whose jump overlaps the forward motion, composing {@link Ascend}'s "walk forward while jumping
     * costs one walk step" with {@link Diagonal}'s √2 ground distance. NOTE the octile relationship (D1):
     * the heuristic's 3-axis term is {@code FLAT_COST · √3} ≈ 8.02, so h mildly over-estimates this step —
     * deliberately, and it is the SAME relationship cardinal {@link Ascend} (4.633) already has to its
     * 2-axis octile term (6.55): the heuristic's own doctrine is "verticality carries no special penalty…
     * base cost = a walk step" and the search is weighted/greedy by design, so a free height gain on
     * existing terrain prices below its octile term. Not a new admissibility class.
     */
    public static final float COST = Traverse.FLAT_COST * 1.41421356f;

    /**
     * A/B switch for the {@link com.orebit.mod.worldmodel.pathing.TraversalGrid#JUMP_CLEAR JUMP_CLEAR}
     * fast-path ACCEPT on the two corner columns
     * (gate 2 of the water-surface-flood arc, DESIGN-jump-clear-bit.md §2/§5): the bit at the X-step
     * cardinal floor cell {@code (nx,y,z)} certifies {@code c1..c3} ({@code y+1..y+3}, plus {@code y+4} —
     * over-strict on the set side only) built, {@code arcPassable} and {@code cellTransitCost == 0f};
     * the bit at {@code (x,y,nz)} the same for {@code c4..c6}. Set ⇒ the column's three cost terms are
     * {@code 0f} and its two descriptor reads are skipped; clear ⇒ today's reads. Inert under the nibble
     * layout. The takeoff {@code y+3} rides {@link Ascend#JUMP_CLEAR_TAKEOFF}. Pinned ON vs OFF
     * byte-identical by {@code DepthIdentityTest}; benched {@code -Pjumpclear=dascend}.
     */
    public static boolean JUMP_CLEAR_CORNERS = true;

    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    @Override
    public void candidates(MovementContext ctx, int x, int y, int z, CandidateSink out) {
        // Hoisted takeoff gates — Ascend's set verbatim (a diagonal jump-up launches the same jump).
        if (ctx.mode() != MovementContext.MODE_STANDING) return; // jump-up — only while upright
        if (ctx.caps().jumpHeight() < 1) return;
        // F resolved ONCE (descriptor + flags) for every floor-cell gate below — reducesJump /
        // solidFooting / noJumpFromBody / the headroom proof / topY each used to resolve it independently.
        // Resident since the per-pop prologue (MovementContext.resolveNode) — zero reads for F / feet / head.
        final long startDesc = ctx.nodeFloorDesc();
        if (ctx.reducesJump(startDesc)) return;    // honey-block floor: the jump apex clears nothing
        final int srcFlags = ctx.nodeFloorFlags();
        if (ctx.noJumpFromBody(srcFlags, ctx.nodeFeetDesc(), ctx.nodeHeadDesc())) return; // cobweb body cell: the stuck multiplier kills take-off
        if (ctx.ladderAtHead()) return;
        if (!ctx.solidFooting(startDesc, ctx.nodeFeetDesc())) return;  // R1: no jump launches from climbable stances
        // Takeoff head-clearance (y+3) as a REFUSAL, not Ascend's requireAir fold (O2): proven by the
        // source HEADROOM_JUMP bit, else by the node's own JUMP_CLEAR bit (Ascend.JUMP_CLEAR_TAKEOFF —
        // y+1..y+4 built and uninterrupted ⇒ y+3 passable, the read's accept outcome), else read
        // directly — clearance-only, unpriced (Ascend's convention).
        if (!ctx.headroomProves(srcFlags, x, y, z, MovementContext.HEADROOM_JUMP)
                && !(Ascend.JUMP_CLEAR_TAKEOFF && ctx.nodeJumpClearProves(x, y, z))
                && !ctx.passable(x, y + 3, z)) {
            return;
        }
        final int uy = y + 1;
        final int startTopY = ctx.standable(startDesc) ? ctx.topYOf(startDesc) : 16;

        for (int i = 0; i < DIAGONALS.length; i++) {
            int[] d = DIAGONALS[i]; // i doubles as the prism-ring diagonal index (corner feet cells)
            int nx = x + d[0];
            int nz = z + d[1];

            // Destination floor one up must be built + ALREADY standable (no toggle/build arms — D5).
            int packed = ctx.packedAt(nx, uy, nz);
            if (packed == MovementContext.UNBUILT) continue;
            long dstDesc = ctx.descriptorOf(nx, uy, nz, packed);
            if (!ctx.standable(dstDesc)) continue;

            // The O3 ownership window, plain topY both ends (class doc): below is the D4 unowned band,
            // above is taller than one jump gains.
            int rise = MovementContext.rise(1, ctx.topYOf(dstDesc), startTopY);
            if (rise <= MovementContext.STEP_ASSIST_MAX_RISE) continue; // D4: unowned diagonal small-rise
            if (rise > MovementContext.JUMP_RISE) continue;            // taller than one jump gains

            if (!ctx.leavesDiagonally(d[0], d[1], startTopY, 16 + ctx.topYOf(dstDesc))) continue;

            // Destination body — Diagonal's pattern at uy, under the ARC RULE (owner ruling
            // 2026-07-31, extended to this move 2026-08-31 after the vineup card conviction): a
            // jump arc must not fly through a climbable. The landing FEET cell is ALWAYS
            // arc-checked when built — the resident headroom bit proves PASSABILITY and is
            // climb-blind, and a vine there arrests the arc at touchdown where the drive's held
            // jump becomes vanilla's climb: the bot rides the curtain to its top and hovers
            // forever, never grounded, envelope never evaluating (flagship (207,118,297);
            // `run-vinebridge.ps1 -Variant vineup`, red at vineTop+0.9). The HEAD cell keeps the
            // flags fast path (Parkour's landing-body idiom): onClimbable is a FEET-block test, a
            // head-only vine cannot arrest. UNBUILT stays optimistic-air, as before.
            int flags = MovementContext.flagsOf(packed);
            int pfeet = ctx.packedAt(nx, uy + 1, nz);
            if (pfeet != MovementContext.UNBUILT
                    && !ctx.arcPassable(ctx.descriptorOf(nx, uy + 1, nz, pfeet))) {
                continue;
            }
            if (!ctx.headroomProves(flags, nx, uy, nz, MovementContext.HEADROOM_WALK)
                    && !ctx.passable(nx, uy + 2, nz)) {
                continue;
            }

            // Both corner columns swept y+1..y+3 (D2), descriptors read once and reused for pricing —
            // Diagonal's read-once form, one row taller for the jump arc. arcPassable, not passable
            // (the same 2026-07-31 arc rule, a pure mask widening on the already-loaded longs): the
            // arc's feet path crosses the corner columns, and a vine there arrests it mid-gap.
            // The y+1 corners are the cardinal FEET ring residents of this diagonal's X step (cardinal
            // i >> 1) and Z step (cardinal 2 + (i & 1)), UNBUILT fallback kept via descriptorFrom.
            // JUMP_CLEAR fast path (JUMP_CLEAR_CORNERS): the bit at the corner column's floor cell
            // certifies y+1..y+4 (⊇ the y+1..y+3 sweep) built, arcPassable and free with no edit in the
            // column, so the three tests would pass and the three priced terms are 0f each — the cost sum
            // below keeps its historical left-to-right association with t1..t6 as the per-cell terms.
            float t1, t2, t3, t4, t5, t6;
            if (JUMP_CLEAR_CORNERS && ctx.jumpClearProves(nx, y, z)) {
                t1 = 0f; t2 = 0f; t3 = 0f;
            } else {
                long c1 = ctx.descriptorFrom(nx, y + 1, z, ctx.ringFeetPacked(i >> 1));
                if (!ctx.arcPassable(c1)) continue;
                long c2 = ctx.descriptorAt(nx, y + 2, z);
                if (!ctx.arcPassable(c2)) continue;
                long c3 = ctx.descriptorAt(nx, y + 3, z);
                if (!ctx.arcPassable(c3)) continue;
                t1 = ctx.cellTransitCost(c1); t2 = ctx.cellTransitCost(c2); t3 = ctx.cellTransitCost(c3);
            }
            if (JUMP_CLEAR_CORNERS && ctx.jumpClearProves(x, y, nz)) {
                t4 = 0f; t5 = 0f; t6 = 0f;
            } else {
                long c4 = ctx.descriptorFrom(x, y + 1, nz, ctx.ringFeetPacked(2 + (i & 1)));
                if (!ctx.arcPassable(c4)) continue;
                long c5 = ctx.descriptorAt(x, y + 2, nz);
                if (!ctx.arcPassable(c5)) continue;
                long c6 = ctx.descriptorAt(x, y + 3, nz);
                if (!ctx.arcPassable(c6)) continue;
                t4 = ctx.cellTransitCost(c4); t5 = ctx.cellTransitCost(c5); t6 = ctx.cellTransitCost(c6);
            }

            float cost = (ctx.isSlow(dstDesc) ? COST * Traverse.SLOW_COST_FACTOR : COST)
                    + ctx.floorHazardCost(dstDesc)
                    + ctx.bodyTransitCost(flags, nx, uy, nz) // destination body, via the resident flag bits
                    + t1 + t2 + t3
                    + t4 + t5 + t6;
            out.accept(nx, uy, nz, cost);
        }
    }

    /**
     * Grounded-gated exact match — {@link Ascend#reached}'s idiom, adopted for the same reason: the steer
     * is a HELD JUMP, and the ungated default fires on the very tick the feet block first matches, while
     * that held input has just launched a fresh hop off the target cell.
     */
    @Override
    public boolean reached(BotSteering b, int wx, int wy, int wz, Movement next) {
        return b.grounded() && atWaypoint(b, wx, wy, wz) && Movement.teedUp(b, wx, wy, wz, next);
    }

    /**
     * ONE phase — {@link Ascend}'s CLIMB with {@link Diagonal}'s 2×2 column admit and NO build phase
     * (candidates folds no edits, so there is nothing to establish; the geometry is a precondition and a
     * changed world is caught by the envelope). Every Ascend element carries over: the carry arrest before
     * the jump, the climbable-transit jump hold ({@code footY < landFootY}), the launch-armed reset, the
     * grounded-gated completion.
     *
     * <p><b>The envelope admits four columns with per-column bands.</b> The from column keeps Ascend's
     * stand-to-landing feet band; the TARGET column its {@code [landFootY−1, landFootY]} (the face-press
     * transit); the two CORNER columns the from band {@code [fromFootY, landFootY]} — the body legitimately
     * sweeps them between takeoff and landing heights, and settled DEEPER in a corner column (fell off the
     * move) is off-plan. LOWER bounds cell-quantised, Ascend's convention (logged choice: Diagonal's
     * continuous climbable-dip lower bound is a flat-move top-out concern; this move's takeoff refuses
     * climbable stances outright via solidFooting, so the dip transient cannot arise at the start).
     * UPPER bounds continuous with {@link Diagonal#CORNER_LIFT_MAX} of headroom since 2026-08-30 — the
     * corner-lift rule; see the failWhen.
     */
    @Override
    public MovePlan plan(int fx, int fy, int fz, int tx, int ty, int tz, int fromFootY, int toFootY) {
        // Contract tripwire (Ascend's broken-plan precedent — detection, not recovery): by contract a
        // diagonal step exactly one up. No same-level arm exists (D5), so ty == fy+1 strictly.
        if (ty != fy + 1 || Math.abs(tx - fx) != 1 || Math.abs(tz - fz) != 1) {
            MovePlan broken = new MovePlan();
            broken.failWhen(b -> true);
            return broken;
        }
        final int landFootY = toFootY;
        final boolean[] launched = new boolean[1]; // reset-guard arm (Parkour's airborneOnce precedent)
        MovePlan plan = new MovePlan();
        // INERT on a one-phase plan (PhaseRunner checks resetWhen only at cursor > 0) — set for uniformity,
        // Diagonal's precedent. A balked ascend actually re-attempts through the DRIVE: the failWhen admits
        // the from-cell, and the held jump re-fires whenever footY < landFootY.
        plan.resetWhen(b -> launched[0]
                && b.grounded()
                && atWaypoint(b, fx, fromFootY, fz));
        plan.failWhen(b -> {
            if (!(b.grounded() || b.inWater() || b.inLava())) {
                return false; // mid-jump airborne is not a verdict
            }
            final int bx = b.footX();
            final int bz = b.footZ();
            final int by = b.footY();
            // EVERY column's UPPER bound gains Diagonal.CORNER_LIFT_MAX of continuous headroom (owner
            // ruling 2026-08-30, Diagonal's village-path corner-lift rule — pinned here by the pathup
            // card). The candidate's own y+1..y+3 corner sweep bounds in-2×2 corner floors at the FROM
            // level (rest ≤ fromFootY+1.0 = landFootY — the old cell band happened to cover it), but a
            // 15/16 LANDING (resting landFootY+0.938) straddling a full block just BEYOND the 2×2 — the
            // next hop's corner terrain, exactly the pathdiag shape one level up — rests the box at
            // exactly landFootY+1.000, a 1/16 rise the old cell tests read as a whole-cell departure.
            // Lower bounds unchanged: the face-press transit floor and "settled deeper in a corner
            // column fell off the move" both keep their cell tests.
            if (bx == tx && bz == tz) {
                // face-press transit + the landing stand (+ the corner-lift headroom)
                return !(by >= landFootY - 1 && b.y() <= landFootY + Diagonal.CORNER_LIFT_MAX);
            }
            if ((bx == fx || bx == tx) && (bz == fz || bz == tz)) {
                // from column + both corner sweeps (+ the same headroom)
                return !(by >= fromFootY && b.y() <= landFootY + Diagonal.CORNER_LIFT_MAX);
            }
            return true;                                          // settled outside the 2×2 — off-plan
        });
        plan.phase("climb")
                // Align before jumping (Ascend's precedent): cross-axis carry from the previous step
                // launches off-lane and grounds outside the admitted columns — a permanent fail→HOLD.
                .arrestCarryFrom(fx, fz)
                .drive((b, v) -> {
                    if (!b.grounded()) launched[0] = true;      // arm the reset only once off the ground
                    SteerControl.steerTowards(b, v);
                    // CLIMB FIRST, TRANSLATE AFTER (Ascend's climbable-transit discriminator): while the
                    // feet transit a climbable below the landing, horizontal input only ejects the bot.
                    if (b.onClimbable() && b.footY() < landFootY) {
                        b.setForward(0.0f);
                    }
                    // Hold the jump until GROUNDED AT THE WAYPOINT — not until the landing's foot CELL
                    // (owner-directed fix 2026-08-30, pinned by the pathup card's drive livelock). The
                    // old cell gate (footY() < landFootY) is 15/16-blind: a partial landing seats its
                    // feet in its own floor cell, so any support at the landing's cell-floor height —
                    // hop corner terrain, exactly where a short arc grounds — satisfies the gate while
                    // the bot still stands 0.938 BELOW the landing rest. Measured: 1150 ticks of
                    // fwd=1.00 jump=false hcol=true wall-pressing the path block's face, envelope
                    // silent (the support is inside the admitted band — correctly). On FULL blocks a
                    // short landing keeps footY < landFootY and the re-jump wall-hops the face, which
                    // is why this never fired before partial floors. The waypoint gate re-fires the
                    // jump from ANY admitted short stance and still releases on the arrival tick
                    // (grounded at the waypoint), which was the old predicate's other job.
                    b.setJumping(!(b.grounded() && atWaypoint(b, tx, landFootY, tz)));
                })
                .done(b -> b.grounded()
                        && atWaypoint(b, tx, landFootY, tz));
        return plan;
    }
}
