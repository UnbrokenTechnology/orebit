package com.orebit.mod.pathfinding.blockpathfinder.movements;

import java.util.function.Predicate;

import com.orebit.mod.pathfinding.blockpathfinder.BotSteering;
import com.orebit.mod.pathfinding.blockpathfinder.CandidateSink;
import com.orebit.mod.pathfinding.blockpathfinder.MovePlan;
import com.orebit.mod.pathfinding.blockpathfinder.Movement;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.SteerControl;
import com.orebit.mod.worldmodel.navblock.NavBlock;

/**
 * DiagonalParkour — a running gap jump along a DIAGONAL, to a same-level landing across {@code g} open
 * diagonal columns. Mirrors the {@link Traverse}/{@link Diagonal} split: {@link Parkour} owns the four
 * cardinals, this move owns the four diagonals, and neither edits terrain (edit-free by rule, the
 * {@link Fall} precedent — you cannot mine or place mid-jump). <b>v1 is FLAT only</b>; rising/falling
 * diagonal landings are deferred (the cardinal move covers most real terrain, and the diagonal corner
 * geometry composed with a height change needs its own in-game verification first).
 *
 * <h2>Envelope (DERIVED — {@link ParkourEnvelope#DIAG})</h2>
 * Diagonal gap {@code g} = open diagonal cells between takeoff and landing; the landing sits {@code g+1}
 * diagonal steps out, so the jump displacement is {@code (g+1)·√2} and the air span itself {@code g·√2}
 * blocks. The cap is no longer a constant — it is the {@code diag} column of the per-takeoff-condition
 * {@link ParkourEnvelope#MAX_GAP} row (keyed on surface height, soul-sand floor, berry body — same as the
 * cardinal {@link Parkour}). The BASE cap (full block, normal floor, no slow body) is <b>2</b>: the
 * owner-verified 2-gap ({@code 2·√2 ≈ 2.83}-block air span) is inside the flat sprint-jump reach, but the
 * 3-gap ({@code 4.24}-block displacement √20 &gt; the flat reach) is beyond the physics and is NO LONGER
 * offered — the old hardcoded {@code MAX_GAP = 3} over-offered a jump the bot attempted and fell (the
 * corner-cut off a 90° turn). Sprint for gaps 2+.
 *
 * <h2>Jump-OVER a single obstacle — fluids + hazards (FLAT only, ISSUE-3c; mirrors cardinal {@link Parkour})</h2>
 * A diagonal gap cell no longer has to be strictly {@link MovementContext#passable}. Two admissions bring
 * the cardinal move's jump-over capability to the diagonal, FLAT case only (rising diagonals stay out of
 * scope):
 * <ul>
 *   <li>a NON-standable gap cell is a valid overflown column when it is {@link MovementContext#overJumpable}
 *       ({@code topY <= 16}) rather than {@code passable} — so a 1-wide <b>lava/water pool</b> or short
 *       décor is arced over (the sprint hitbox stays above a no-collision fluid); only a fence/wall
 *       ({@code topY ≈ 24}) that pokes into the feet path still blocks. This is the SLL/LLL/LLS nether
 *       corner-cut: a single {@code √2} jump from one solid corner to the opposite, the 3×3 minus the two
 *       corners filled with lava (centre gap cell AND all four swept corner columns lava — every one
 *       {@code overJumpable}, every body prism above proven air).</li>
 *   <li>a STANDABLE obstacle worth flying over — the exact cardinal trigger
 *       {@code (isDamaging && caps.takesDamage()) || topY < 12 || isSlow} (magma/campfire, a sunk snow/slab
 *       trap, a soul-sand/honey slow floor) — is likewise treated as an overflyable gap column and the
 *       scan CONTINUES past it to a landing beyond, while the walk-ONTO candidate still stands so A* picks
 *       the cheaper. A plain full non-damaging non-slow block triggers nothing → the scan terminates,
 *       byte-identical to v1 for ordinary diagonal terrain.</li>
 * </ul>
 * SAFETY: the overflown obstacle's OWN body prism {@code y+1..y+4} is proven strictly {@code passable} by
 * the eventual landing's {@link #verifyArc} (each gap column {@code k = 1..g}), and each swept corner
 * column's {@code y+1..y+4} by {@link #cornerColumnCost}, so a 2-tall lava/water column (obstacle + hazard
 * at {@code y+1}) — whether in the diagonal line or in a corner — rejects the whole jump. Landings are now
 * priced {@code + }{@link MovementContext#floorHazardCost} (caps-gated, {@code costPerHitpoint} currency),
 * matching the cardinal change.
 *
 * <h2>Clearance geometry — the transit prism + the corner pairs</h2>
 * Like cardinal {@link Parkour}, every gap cell needs its node-level cell {@link MovementContext#overJumpable
 * arc-safe} (open / fluid / a full-block top — see the jump-over section) and the body prism
 * {@code y+1..y+4} passable ({@code y+4} is the apex head row — the head-top reaches takeoff-feet
 * {@code +3.0522} at the apex, five hundredths into the fourth layer; owner ruling 2026-08-17, full
 * derivation on cardinal {@link Parkour}'s class Javadoc), and the first NON-triggering standable
 * node-level cell ends the scan (never
 * overfly a plain ledge; at {@code c == 1} that ledge is plain {@link Diagonal}'s job). ON TOP
 * of that, a diagonal transit clips <b>both corner columns of every cell-to-cell transition</b> — the
 * {@link Diagonal} corner rule extended along the whole jump: for the transition from diagonal cell
 * {@code t} to {@code t+1} the two columns {@code (x+dx·(t+1), z+dz·t)} and {@code (x+dx·t, z+dz·(t+1))}
 * are swept by the 0.6-wide hitbox. Because the sweep happens mid-arc (feet up to {@code y+1.25}, head
 * top five hundredths INTO the {@code y+4} layer at the apex), each corner column must be clear over the
 * full jump body {@code y+1..y+4} — two rows
 * MORE than walking {@link Diagonal}'s {@code y+1..y+2} (the conservative mid-arc widening + the apex
 * head row). The corner
 * NODE-level cell {@code y} is accepted when it is passable <b>or</b> its collision top is at most a full
 * block ({@code topY ≤ 16}): a solid floor corner is arced over exactly like flat ground (and rejecting
 * it would kill the common "cut the corner of a walkable ledge" jump), while a fence/wall there
 * ({@code topY 24}) pokes into the feet path and rejects. Landing body is {@code y+1..y+2} (flags
 * fast-path, v1 pattern).
 *
 * <h2>Scan-cost discipline — transit-LAZY, landing-first (cardinal {@link Parkour}'s inversion)</h2>
 * Runs on every standing node expansion, so the forward walk reads ONLY the node-level cell per diagonal
 * column (1 read — on open ground column 1 is standable and the direction ends right there, matching
 * {@link Diagonal}'s terrain at 1 extra read per diagonal; the same A/B bench that caught the cardinal
 * eager prism at +17–27% on air-heavy scenarios motivates deferring the diagonal's even dearer 3-read
 * prism + 8-read corner pair). The transit prisms and swept corner pairs are verified and priced
 * <b>backwards over the arc</b> only when the terminal landing is actually found — and since a diagonal
 * landing always ENDS the direction (flat-only, never-overfly), there is at most ONE landing per
 * direction, so no cell is ever read twice and no prefix cursor is needed. Candidate-set equivalence
 * with the eager scan (byte-identical — same cells verified, same prices, only deferred): a blocked
 * prism/corner no longer ends the forward walk early, but the walk is bounded by {@code maxGap+1}
 * node-level reads and the backwards verification rejects the landing whose arc crosses the blocked
 * cell — exactly the candidates the eager termination produced; UNBUILT stays exactly as strict for
 * every cell actually consulted (an unbuilt node-level cell ends the walk; an unbuilt prism/corner cell
 * consulted during verification rejects the landing). Every descriptor is read once and reused for both
 * the passability gate and the hazard/through-slow pricing, in the eager column-ascending order (prism
 * then corner pair per transition), so surcharge sums are unchanged.
 *
 * <h2>Cost model (derivation — distance-equivalent interpolation of the cardinal table)</h2>
 * Air time scales with horizontal distance, so {@link #AIR_COST} interpolates {@link Parkour}'s flat
 * table (8/11/14/16 ticks at displacements 2/3/4/5) at the diagonal displacements {@code (g+1)·√2}:
 * {@code g=1} → 2.83 → ≈10.5; {@code g=2} → 4.24 → ≈14.5; {@code g=3} → 5.66 → ≈19 (extrapolated past
 * the table at the same ~3.6 t/block sprint ruler; offered unconditionally — the whole gap range is part
 * of the ONE parkour envelope since the AGGRESSIVE flag was deleted). Runup is
 * one DIAGONAL walk step ({@link Diagonal#COST} ≈ 6.55) and {@link Parkour#COMMIT_PENALTY} is shared →
 * totals ≈ 20.1 / 24.1 / 28.6. Per-edge cost is well above the octile heuristic between the endpoints
 * ({@code 4.633·√2·(g+1)}: 13.1 / 19.7 / 26.2) — admissible with margin. Transit pricing: gap prisms and
 * corner body cells are priced per cell off the read-once descriptors (a corner brush is charged the full
 * per-cell rate — {@link Diagonal}'s conservative rule); corner node-level cells are geometry-only,
 * unpriced (the cardinal move's node-level proxy rule).
 *
 * <h2>Execution — gate-point runup + the corner-gate takeoff trigger (the chosen math)</h2>
 * Reuses cardinal {@link Parkour}'s RUNUP → TAKEOFF → AIRBORNE → LAND phase shape, including the
 * airborne-ARMED {@code resetWhen} balk guard (see Parkour's plan Javadoc — the arming derivation is
 * identical). The diagonal-specific piece is the runup/takeoff geometry. A diagonal takeoff must pass
 * NEAR the takeoff cell's exit CORNER (the diagonal boundary is a corner at {@code 0.5·√2 ≈ 0.71}
 * along-line, a point of support rather than an edge), and the old edge-overshoot trigger — drive the
 * line until along-progress 0.40, then jump — had a lateral hole: the runup drive controlled only the
 * cross-axis <i>velocity</i>, so an approach arriving laterally offset could spill its grounded foot
 * cell into the DIAGONAL-ADJACENT ground cell before the trigger fired, landing in the validity
 * envelope's fail set (the longrun-7 Traverse↔DiagonalParkour replan churn). The point-mass insight:
 * the hitbox overhang only matters while GROUNDED, and support only matters at the jump tick — so both
 * problems are one GATE POINT ({@link SteerControl#steerViaGate}): the exit corner pulled
 * {@link #GATE_SETBACK} (the 0.3 body radius + {@link #GATE_MARGIN}) back INTO the takeoff cell along
 * the diagonal line. The runup AIMS at the gate — position pursuit + momentum-bleed servo, so a lateral
 * approach is pulled back onto the diagonal instead of drifting past the lip — and the takeoff TRIGGERS
 * the jump EARLY, when the bot's along-line progress reaches the gate ({@link SteerControl#pastGate},
 * whose dead-band fires it a touch earlier still) while grounded: the centre is then still at least the
 * body radius inside the cell, so the lateral spill is impossible in normal execution and support at the
 * jump tick is guaranteed. The reach given up by the earlier jump is recovered by the sprint-injection
 * predictor + the predictive airborne servo (both ask the physics, not a constant). A mis-trigger now
 * presents as a clean envelope FAIL → replan, never a silent latch.
 */
public final class DiagonalParkour implements Movement {

    /**
     * Ticks in the air by diagonal gap ({@code [g]}, index 0 unused) — the cardinal flat table
     * interpolated at displacement {@code (g+1)·√2} (derivation in the class Javadoc).
     */
    private static final float[] AIR_COST = {0f, 10.5f, 14.5f, 19f};

    /** Ticks for the approach step onto the takeoff corner — one diagonal walk step. */
    public static final float RUNUP_COST = Diagonal.COST;


    /** Small support margin (blocks) past the body radius folded into {@link #GATE_SETBACK} — slack for the
     *  one grounded tick between the trigger crossing and liftoff. */
    public static final double GATE_MARGIN = 0.05;

    /**
     * How far back INTO the takeoff cell, in blocks ALONG the diagonal line, the takeoff GATE sits from the
     * cell's exit corner ({@code = BotSteering.BODY_RADIUS + GATE_MARGIN}). The gate is therefore
     * {@code 0.5·√2 − GATE_SETBACK ≈ 0.357} along-line past the cell centre — the runup's aim point and the
     * takeoff trigger's crossing (class Javadoc, execution section).
     */
    public static final double GATE_SETBACK = BotSteering.BODY_RADIUS + GATE_MARGIN;

    /**
     * A/B switch for the {@link com.orebit.mod.worldmodel.pathing.TraversalGrid#JUMP_CLEAR JUMP_CLEAR}
     * fast-path ACCEPT on this move's arc (gate 2 of
     * the water-surface-flood arc, DESIGN-jump-clear-bit.md §2/§5): {@link #verifyArc}'s per-gap-cell
     * prism and every swept corner column ({@link #cornerColumnCost}, reached from both
     * {@link #cornerPairCost} call sites). A set bit (UNKNOWN-tested, edits-disjoint over
     * {@code y+1..y+4} — {@link MovementContext#jumpClearProves}) proves the column's four prism cells
     * {@code arcPassable} with {@code cellTransitCost == 0f}, so the column is accepted at {@code +0f} —
     * bit-identical to the reads it replaces (proof at each site). Clear ⇒ today's walk. Inert under
     * the nibble layout. The takeoff {@code y+3} rides {@link Ascend#JUMP_CLEAR_TAKEOFF}. Pinned ON vs
     * OFF byte-identical by {@code DepthIdentityTest}; benched {@code -Pjumpclear=dparkour}.
     */
    public static boolean JUMP_CLEAR_ARC = true;

    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    @Override
    public void candidates(MovementContext ctx, int x, int y, int z, CandidateSink out) {
        if (ctx.mode() != MovementContext.MODE_STANDING) return; // a running jump — only while upright
        if (ctx.caps().jumpHeight() < 1) return;
        // F resolved ONCE for every floor-cell predicate below (INVENTORY-per-move-cell-reads.md
        // §7.1). reducesJump / solidFooting / isSlow / isStair / floorSurface each used to resolve
        // this same cell independently; they now share one path-edit-aware read.
        // Resident since the per-pop prologue (MovementContext.resolveNode) — zero reads for F / feet / head.
        final long floorDesc = ctx.nodeFloorDesc();
        if (ctx.reducesJump(floorDesc)) return; // honey-block floor: the reduced jump apex clears no gap
        // F's NavFlags word (resident): the cobweb prefilter, the JUMP headroom proof and the occ bucket.
        int srcFlags = ctx.nodeFloorFlags();
        if (ctx.noJumpFromBody(srcFlags, ctx.nodeFeetDesc(), ctx.nodeHeadDesc())) return; // cobweb body cell: the stuck multiplier kills take-off velocity
        if (ctx.ladderAtHead()) return;
        if (!ctx.solidFooting(floorDesc, ctx.nodeFeetDesc())) return; // solid ground only — a vine/ladder/scaffolding takeoff is a
        // CLIMBING state (no horizontal launch), not a ground jump (cardinal Parkour's exact gate).

        // Takeoff head-clearance (source y+3) — direction-independent, proven once (cardinal Parkour's
        // exact check; no break folding). Second proof (Ascend.JUMP_CLEAR_TAKEOFF): the node's own
        // JUMP_CLEAR bit certifies y+1..y+4 built and uninterrupted ⇒ y+3 built and passable, the read's
        // accept outcome — only ever skips a read that would have passed.
        if (!ctx.headroomProves(srcFlags, x, y, z, MovementContext.HEADROOM_JUMP)
                && !(Ascend.JUMP_CLEAR_TAKEOFF && ctx.nodeJumpClearProves(x, y, z))) {
            int p3 = ctx.packedAt(x, y + 3, z);
            if (p3 == MovementContext.UNBUILT
                    || !ctx.passable(ctx.descriptorOf(x, y + 3, z, p3))) {
                return;
            }
        }

        // The diagonal gap cap is DERIVED per takeoff condition (ParkourEnvelope#DIAG), exactly like the
        // cardinal move's rows: soul-sand floor and berry body tighten it, and a lower takeoff surface
        // (slab / stair edge) folds into the effective Δy. The buckets are direction-independent (hoist);
        // the surface height is directional only for a stair (its high half faces one edge).
        final int gsfBucket = ctx.isSlow(floorDesc) ? 1 : 0;
        final int occBucket = ctx.bodyTransitLight(srcFlags, ctx.nodeFeetDesc(), ctx.nodeHeadDesc()) ? 1 : 0;
        final boolean stair = ctx.isStair(floorDesc);
        final int uniformDiag = stair ? -1
                : ParkourEnvelope.MAX_GAP[ParkourEnvelope.index(ctx.floorSurface(floorDesc))]
                        [gsfBucket][occBucket][ParkourEnvelope.DIAG];

        for (int i = 0; i < DIAGONALS.length; i++) {
            int[] d = DIAGONALS[i]; // i doubles as the prism-ring diagonal index (cell 1's floor slot)
            int maxGap = stair
                    ? ParkourEnvelope.MAX_GAP[ParkourEnvelope.index(
                            ctx.directionalTopY(floorDesc, d[0], d[1]))][gsfBucket][occBucket]
                            [ParkourEnvelope.DIAG]
                    : uniformDiag;
            if (maxGap < 1) continue; // this takeoff condition offers no diagonal jump
            if (!ctx.leavesDiagonally(d[0], d[1], 0, 0)) continue; // a panel in the way
            scanDirection(ctx, x, y, z, d[0], d[1], ctx.ringDiagFloorPacked(i), out, maxGap);
        }
    }

    /**
     * One diagonal direction, transit-LAZY (class Javadoc): walk diagonal cells {@code c = 1..maxGap+1}
     * reading only the node-level cell; a standable node-level cell is the landing (or, at
     * {@code c == 1}, plain {@link Diagonal}'s ledge) and ends the scan. Only when the landing is found
     * are its gap prisms and swept corner pairs verified backwards (transitions 1..g in column order,
     * then the final transition into the landing — the eager read/price order, so surcharges are
     * unchanged). Primitives only, zero allocation; a negative return from a corner helper is its
     * blocked sentinel (no boxing).
     */
    private static void scanDirection(MovementContext ctx, int x, int y, int z, int dx, int dz,
            int firstPacked, CandidateSink out, int maxGap) {
        for (int c = 1; c <= maxGap + 1; c++) {
            int cx = x + dx * c;
            int cz = z + dz * c;
            int g = c - 1;

            // Cell 1 is the DIAGONAL floor ring resident (firstPacked, zero reads — emitMacro's `k == 1` idiom).
            int p = c == 1 ? firstPacked : ctx.packedAt(cx, y, cz);
            if (p == MovementContext.UNBUILT) return; // unknown cell — don't jump into/over it
            long fd = ctx.descriptorOf(cx, y, cz, p);

            if (ctx.standable(fd)) {
                // ISSUE-3c jump-OVER trigger (FLAT diagonal — cardinal Parkour's exact trigger): a
                // standable obstacle worth flying OVER (damaging hazard / sunk-trap) is treated as an
                // overflyable gap column so a landing BEYOND it is found — magma/campfire jumped clean (the
                // nether corner-cut). A plain full non-damaging block (topY 16, INCLUDING a slow floor now)
                // triggers NOTHING → the scan still terminates here, byte-identical to v1 for ordinary
                // diagonal terrain. The two terms mirror {@link Parkour}:
                //   • DAMAGING (caps-gated) — a hazard floor.
                //   • topY < 12 — a SUNK block that TRAPS the walker (max ascend = JUMP_RISE 20/16; a cell
                //     whose top is T/16 is escapable by a plain Ascend iff T >= 12, so only T < 12 traps).
                // A SLOW floor is DELIBERATELY NOT overflown (owner decision, mirrors Parkour): flying over a
                // slow block (honey / soul sand) is a removed scope reduction — a slow block in the gap-line is
                // now a non-overflyable obstacle (soul sand/honey is full-block-standable, so it dead-ends the
                // direction here), and A* re-routes to jump FROM it instead.
                boolean trigger = (NavBlock.isDamaging(fd) && ctx.caps().takesDamage())
                        || NavBlock.topY(fd) < 12;
                if (g == 0) {
                    // c == 1: diagonally ADJACENT. No walk-onto parkour candidate (plain Diagonal owns the
                    // step). A triggering adjacent obstacle is still overflown so a landing beyond it is
                    // found; a blocked body above it is rejected by the landing-beyond's own verifyArc, so
                    // no pre-read is owed here (cardinal Parkour's g == 0 rule).
                    if (trigger) continue;
                    return; // plain adjacent ledge — end the direction (v1: Diagonal steps onto it)
                }
                // g >= 1: BOTH the walk-ONTO landing here AND an overfly past a triggering obstacle need the
                // body above (y+1,y+2) clear. HEADROOM_WALK proves it in one bit test on open terrain; a
                // raised ledge (a standable y+1) or otherwise blocked body is climbed or stops the scan —
                // never flown over — so a non-clear obstacle keeps the v1 terminate even when triggering.
                int flags = MovementContext.flagsOf(p);
                boolean clear = ctx.headroomProves(flags, cx, y, cz, MovementContext.HEADROOM_WALK);
                if (!clear) {
                    // arcPassable (owner ruling 2026-07-31): a vine in the landing body arrests the arc;
                    // the flags fast path above stays climb-blind (accepted — Parkour's emitOffset note).
                    // Read the head cell only if the feet cell survives (INVENTORY §7.7): the conjunction
                    // already short-circuited, but BOTH packedAt calls were issued before any of it was
                    // tested, so an UNBUILT or arc-blocked (cx,y+1,cz) still paid for (cx,y+2,cz).
                    int p1 = ctx.packedAt(cx, y + 1, cz);
                    clear = p1 != MovementContext.UNBUILT
                            && ctx.arcPassable(ctx.descriptorOf(cx, y + 1, cz, p1));
                    if (clear) {
                        int p2 = ctx.packedAt(cx, y + 2, cz);
                        clear = p2 != MovementContext.UNBUILT
                                && ctx.arcPassable(ctx.descriptorOf(cx, y + 2, cz, p2));
                    }
                }
                // NARROW-TOP landing gate (owner ruling 2026-07-31, mirrors Parkour): never TARGET a
                // narrow post (bamboo/chain/rod) as the diagonal landing; the column still terminates
                // the direction below (v1) exactly as any standable ledge does. TRAMPLE landing gate
                // (2026-08-31): the flat diagonal arc's ~1.25 fall tramples farmland at 75% — the
                // flagship (1194,63,1256) village-farm latch was exactly this jump over the irrigation
                // channel onto a farmland cell.
                // canImprove probe (BlockPathfinder.CAN_IMPROVE_PROBE) last in the conjunction, before the
                // 12g+10-read verifyArc/cornerPairCost tail. Lower bound: emitted cost = RUNUP + AIR[g] +
                // COMMIT + transit + corner + bodyTransit + floorHazard, where transit/corner are sums of
                // cellTransitCost terms (>= 0; blocked = NaN/-1 → nothing emitted) and the last two are >= 0.
                // The direction's continuation below (trigger && clear) never depends on this block.
                if (g <= maxGap && clear && !NavBlock.isNarrowTop(fd) && ctx.ballisticLandable(fd)
                        && out.canImprove(cx, y, cz, RUNUP_COST + AIR_COST[g] + Parkour.COMMIT_PENALTY)) {
                    // The walk-ONTO landing (c >= 2): emit whether or not we also overfly, so A* weighs
                    // landing-on vs flying-past and picks the cheaper. Backwards arc verification (the lazy
                    // inversion): the gap prisms + the corner pair of each crossed transition, in column
                    // order. NaN = a blocked/unbuilt cell (UNBUILT is as strict as the eager walk).
                    float transit = verifyArc(ctx, x, y, z, dx, dz, g);
                    if (!Float.isNaN(transit)) {
                        // The corner pair of the FINAL transition (into the landing) — checked last, it's
                        // the most expensive gate (8 reads).
                        float corner = cornerPairCost(ctx, x + dx * c, z + dz * (c - 1),
                                x + dx * (c - 1), z + dz * c, y);
                        if (corner >= 0f) {
                            out.accept(cx, y, cz, RUNUP_COST + AIR_COST[g] + Parkour.COMMIT_PENALTY
                                    + transit + corner + ctx.bodyTransitCost(flags, cx, y, cz)
                                    + ctx.floorHazardCost(fd)); // fix #3: price the landing floor's hazard
                        }
                    }
                }
                // Overfly a triggering obstacle whose body above is clear (see the clear-gate comment): treat
                // it as an overflyable gap column and CONTINUE the landing-beyond search. Its y+1..y+4 transit
                // prism is re-proven by the eventual landing's verifyArc exactly like any gap column, and a
                // standable cell is always overJumpable (topY <= 16), so nothing extra is owed here. FLAT
                // only — no rising/falling detection (the column is plugged by this standable obstacle).
                if (trigger && clear) continue;
                return; // plain landing / raised ledge / un-flyable body — end the direction (v1)
            }
            // A non-standable node-level cell is a GAP column when it is arc-safe as a FLOOR obstacle: open
            // OR a no-taller-than-a-full-block collision top (overJumpable). This deliberately admits a FLUID
            // gap cell — a 1-wide lava/water pool has no collision box, so the sprint arc clears it with the
            // hitbox always above the fluid (zero contact) — the SLL/LLL/LLS nether course. Only a fence/wall
            // (topY ≈ 24) that pokes into the feet path blocks the jump. The body-arc prism (y+1..y+4) above
            // this cell stays STRICT passable in verifyArc, so a TALL lava/water column is still rejected
            // there (no wading through fluid); the corner columns' prisms are likewise proven in
            // cornerColumnCost, so a hazard column above a corner rejects too.
            if (!ctx.overJumpable(fd)) return; // fence/wall at node level — blocked diagonal
            if (c > maxGap) return;            // gap cell past the last possible landing — nothing farther
        }
    }

    /**
     * The lazy backwards arc verification: prove every gap column {@code k = 1..g}'s transit prism
     * ({@code y+1..y+4} — the apex head row included, owner ruling 2026-08-17; derivation on cardinal
     * {@link Parkour}) passable and its crossed transition's corner pair clear, accruing the
     * pass-through surcharge per column in the eager order ({@code corner + prism} per transition).
     * Returns the summed surcharge, or {@code NaN} when any consulted cell is blocked or unbuilt (a
     * float sentinel — no allocation, no boxing — checked via {@code Float.isNaN} since a surcharge sum
     * can never itself be NaN). The final transition into the landing stays at the call site (the eager
     * read order: gap transitions ascending, landing transition last).
     */
    private static float verifyArc(MovementContext ctx, int x, int y, int z, int dx, int dz, int g) {
        float transit = 0f;
        for (int k = 1; k <= g; k++) {
            int kx = x + dx * k;
            int kz = z + dz * k;
            // Transit prism (y+1..y+4) of the gap cell — read once, priced off the same descriptors.
            // arcPassable (owner ruling 2026-07-31): no vine/ladder anywhere the arc flies through.
            // y+4 is the apex head row (owner ruling 2026-08-17): the head-top reaches takeoff-feet
            // +3.0522 at the apex — a ceiling there bonks the head and zeroes the arc's velocity.
            // JUMP_CLEAR fast-path ACCEPT (JUMP_CLEAR_ARC): the bit at the gap cell certifies the prism
            // built, arcPassable and free with no edit in the column, so the four reads below would all
            // pass and their priced terms would be 0f each. The historical sum is
            // `transit += corner + t1 + t2 + t3 + t4` = transit + ((((corner+t1)+t2)+t3)+t4); with every
            // t = 0f that is transit + corner exactly (corner is a sum of non-negative terms from +0f,
            // never -0f, so corner + 0f == corner bit for bit). The corner pair keeps its own reads.
            if (JUMP_CLEAR_ARC && ctx.jumpClearProves(kx, y, kz)) {
                float corner = cornerPairCost(ctx, x + dx * k, z + dz * (k - 1),
                        x + dx * (k - 1), z + dz * k, y);
                if (corner < 0f) return Float.NaN;
                transit += corner;
                continue;
            }
            int p1 = ctx.packedAt(kx, y + 1, kz);
            if (p1 == MovementContext.UNBUILT) return Float.NaN;
            long d1 = ctx.descriptorOf(kx, y + 1, kz, p1);
            if (!ctx.arcPassable(d1)) return Float.NaN;
            int p2 = ctx.packedAt(kx, y + 2, kz);
            if (p2 == MovementContext.UNBUILT) return Float.NaN;
            long d2 = ctx.descriptorOf(kx, y + 2, kz, p2);
            if (!ctx.arcPassable(d2)) return Float.NaN;
            int p3 = ctx.packedAt(kx, y + 3, kz);
            if (p3 == MovementContext.UNBUILT) return Float.NaN;
            long d3 = ctx.descriptorOf(kx, y + 3, kz, p3);
            if (!ctx.arcPassable(d3)) return Float.NaN;
            int p4 = ctx.packedAt(kx, y + 4, kz);
            if (p4 == MovementContext.UNBUILT) return Float.NaN;
            long d4 = ctx.descriptorOf(kx, y + 4, kz, p4);
            if (!ctx.arcPassable(d4)) return Float.NaN;

            // The corner pair of the transition just crossed (cell k-1 → k).
            float corner = cornerPairCost(ctx, x + dx * k, z + dz * (k - 1),
                    x + dx * (k - 1), z + dz * k, y);
            if (corner < 0f) return Float.NaN;

            transit += corner
                    + ctx.cellTransitCost(d1) + ctx.cellTransitCost(d2) + ctx.cellTransitCost(d3)
                    + ctx.cellTransitCost(d4);
        }
        return transit;
    }

    /**
     * Both corner columns of one diagonal transition: each needs its node-level cell arc-safe (passable,
     * or solid no taller than a full block — see the class Javadoc) and its body {@code y+1..y+4}
     * (apex head row included) passable. Returns the summed pass-through surcharge of the eight body
     * cells, or {@code -1} when blocked (a float sentinel — no allocation, no boxing).
     */
    private static float cornerPairCost(MovementContext ctx, int ax, int az, int bx, int bz, int y) {
        float a = cornerColumnCost(ctx, ax, y, az);
        if (a < 0f) return -1f;
        float b = cornerColumnCost(ctx, bx, y, bz);
        if (b < 0f) return -1f;
        return a + b;
    }

    /** One corner column (see {@link #cornerPairCost}); {@code -1} = blocked. */
    private static float cornerColumnCost(MovementContext ctx, int x, int y, int z) {
        int p = ctx.packedAt(x, y, z);
        if (p == MovementContext.UNBUILT) return -1f;
        long d = ctx.descriptorOf(x, y, z, p);
        // Node level: open/fluid, or solid no taller than a full block (arced over like flat ground). A
        // fence/wall (topY ≈ 24) pokes into the feet path and rejects. Geometry-only — unpriced.
        if (!ctx.overJumpable(d)) return -1f;
        // JUMP_CLEAR fast-path ACCEPT (JUMP_CLEAR_ARC): the bit at this corner's node-level cell certifies
        // its y+1..y+4 built, arcPassable and free — the loop below would pass every cell and return
        // t = (((0f+0f)+0f)+0f)+0f = +0f, which is what is returned here.
        if (JUMP_CLEAR_ARC && ctx.jumpClearProves(x, y, z)) return 0f;
        float t = 0f;
        for (int k = 1; k <= 4; k++) { // y+4 = the apex head row (owner ruling 2026-08-17)
            int pk = ctx.packedAt(x, y + k, z);
            if (pk == MovementContext.UNBUILT) return -1f;
            long dk = ctx.descriptorOf(x, y + k, z, pk);
            if (!ctx.arcPassable(dk)) return -1f; // arc rule: swept corner columns are feet-path too
            t += ctx.cellTransitCost(dk); // the hitbox brushes the corner — full per-cell rate (Diagonal)
        }
        return t;
    }

    /**
     * Cardinal {@link Parkour}'s four phases verbatim (RUNUP → TAKEOFF → AIRBORNE → LAND, with the
     * airborne-armed balk guard) — only the runup drive and the takeoff trigger differ: gate-point
     * steering toward the takeoff-corner GATE ({@link SteerControl#steerViaGate}, anchored on the plan's
     * own takeoff→landing cells so a mid-path adoption can't skew the axis) and the early corner-gate
     * trigger ({@link SteerControl#pastGate} while grounded — derivation on the class Javadoc, execution
     * section). Sprint for {@code g >= 2} ({@code |Δx| == |Δz| == g+1} on a diagonal step).
     */
    @Override
    public MovePlan plan(int fx, int fy, int fz, int tx, int ty, int tz, int fromFootY, int toFootY) {
        final int ux = Integer.signum(tx - fx);
        final int uz = Integer.signum(tz - fz);
        // The UNIT jump axis for the predictive airborne servo (the raw signum axis has magnitude √2, so the
        // servo's along-axis projection needs it normalized; the takeoff trigger below keeps its raw-√2 form).
        final double inv2 = 1.0 / 1.41421356;
        final double uxn = ux * inv2, uzn = uz * inv2;
        // Fix 3: the first diagonal gap-floor cell just past the takeoff corner (node level fy) — a hazardous
        // block here (magma/lava/honey) forces the early takeoff below; threshold in the same RAW √2 units.
        final int gapX = fx + ux, gapZ = fz + uz;
        final double hazardRaw = Parkour.HAZARD_TAKEOFF_LOOKAHEAD * 1.41421356;
        // The takeoff-corner GATE (class Javadoc, execution section): the cell's exit corner along the
        // diagonal — centre + 0.5·(ux,uz) — pulled GATE_SETBACK back INTO the cell along the line, i.e.
        // centre + (0.5 − GATE_SETBACK/√2)·(ux,uz) per axis. The runup aims it; the takeoff fires on
        // crossing its along-line projection. The frame is the plan's OWN takeoff/landing cells (not the
        // live segment view) so an off-plan adoption can't skew the projection axis.
        final double startX = fx + 0.5, startZ = fz + 0.5;
        final double landX = tx + 0.5, landZ = tz + 0.5;
        final double gateX = startX + ux * (0.5 - GATE_SETBACK * inv2);
        final double gateZ = startZ + uz * (0.5 - GATE_SETBACK * inv2);
        final boolean sprint = Math.abs(tx - fx) - 1 >= 2; // diagonal: |Δx| == |Δz| == g+1
        final boolean[] airborneOnce = new boolean[1];
        // Take-off SPRINT INJECTION (decided once, on the grounded jump tick): a gap-1 diagonal defaults to no
        // sprint, but a slow (soul-sand) takeoff floor throttles the run-up to a plateau whose plain jump drops
        // SHORT into the gap. The takeoff drive asks the ballistic predictor whether the on-axis launch reaches
        // the landing near-edge; if not it injects a sprint for the launch (its jump-boost + accel is the only
        // remaining momentum lever). The airborne servo brakes any overshoot, so the injection is self-correcting.
        // [0] = the persisted decision (held across takeoff/airborne/land so the arc predictor uses the right
        // accel); [1] = the once-guard so the grounded predict runs a single time per attempt.
        final boolean[] sprintInject = new boolean[2];
        MovePlan plan = new MovePlan();
        plan.resetWhen(b -> airborneOnce[0] && b.grounded()
                && b.footX() == fx && b.footY() == fromFootY && b.footZ() == fz);
        // VALIDITY ENVELOPE (the P1 off-plan wedge — cardinal {@link Parkour}'s envelope in its flat-only
        // form): this move's world is the takeoff stand, the landing stand (v1 is FLAT, so there is no
        // descent column to admit) — plus the two LIP-CROSSING transitional cells, the diagonal's version
        // of straight Parkour's admitted (gapX, fromFootY, gapZ): the face-neighbours of the takeoff stand
        // along each jump component, at takeoff foot height. The takeoff GATE keeps the centre inside the
        // cell at the gate-crossing tick, but the TAKEOFF phase still has 1–2 grounded ticks before the
        // jump registers, and an axis-DOMINANT approach momentum (a −z-heavy walk-in onto a +x−z jump)
        // carries the centre across that axis's face in the window — grounded with the foot one cell along
        // ONE component (live cliff repro: foot (42,148,221) on a (42,147,222)→(45,147,219) jump, the
        // z-face spill during phase 1). Transient by construction — the takeoff phase is pressing jump —
        // exactly the ratified Descend-lip / Ascend-face-press / Parkour-lip-crossing admission. The first
        // grounded tick anywhere ELSE — the observed off-plan fly-through adoption cell a level below the
        // plan frame, a short landing in the gap corner, a deflected landing — is provably outside the
        // move's model: the terminal LAND phase demands the exact landing stand and never jumps, so
        // re-attempting in place is a permanent latch. Purely positional over the plan's own cells.
        // resetWhen — checked first by the runner, its cell inside the allowed set — keeps the balk-retry.
        // CORRECTED 2026-08-01 — the two FACE cells alone are the wrong admitted set for THIS move. Its arc
        // is exactly 45°, so the centre crosses the CORNER, not a face. The gate's setback (0.35 along-line
        // = 0.247 per axis, less GATE_PASS_DEADBAND) is smaller than one sprinted tick (~0.196 per axis), so
        // on the drive-then-advance tick the centre crosses BOTH faces at once and the bot grounds at
        // (fx+ux, fz+uz) — unadmitted, so diag2.walkin fail→HELD before ever pressing jump (trace: pure
        // ×0.546 friction coast after the envelope fires, then a walk-off at vy=−0.155). Admit the whole
        // takeoff quadrant {fx, fx+ux} × {fz, fz+uz} at takeoff foot height — exactly the cells this arc can
        // teeter through on its way off its own takeoff block. Anything beyond the lip still fails.
        plan.failWhen(b -> b.grounded()
                && !(b.footY() == fromFootY
                        && (b.footX() == fx || b.footX() == fx + ux)
                        && (b.footZ() == fz || b.footZ() == fz + uz))
                && !(b.footX() == tx && b.footY() == toFootY && b.footZ() == tz));
        // Fix 3: hazardous diagonal gap-floor → predictive early takeoff (raw √2 units), else the
        // corner-gate trigger: jump EARLY, on the along-line crossing of the gate — the centre is
        // still ≥ BotSteering.BODY_RADIUS inside the takeoff cell, so support is guaranteed and the foot cell
        // cannot have spilled. ONE predicate shared by the runup's advance AND its hot-entry press,
        // so the two can never disagree (Parkour's shared-trigger shape).
        // RAW takeoff geometry, positional only: it deliberately knows nothing about grounding or the
        // re-centre, so the gate and the drive can both consult it without re-arming anything.
        final Predicate<BotSteering> rawTakeoffTrigger = b -> {
            if (b.gapFloorHazardAt(gapX, fy, gapZ)) {
                double projRaw = ux * (b.x() - startX) + uz * (b.z() - startZ);
                double vRaw = ux * b.velX() + uz * b.velZ();
                return projRaw + Parkour.HAZARD_TAKEOFF_TICKS * vRaw >= hazardRaw;
            }
            return SteerControl.pastGate(b, startX, startZ, landX, landZ, gateX, gateZ);
        };
        // PRE-RUN-UP RE-CENTRE (owner ruling 2026-08-24), mirroring Parkour. This class had NO re-centre at
        // all, and it is hurt WORSE than Parkour by a rotating entry, because its gate deliberately fires
        // EARLY (pastGate, the corner gate) and so leaves even less runway to build along-axis speed.
        //
        // Convicted on the 2026-08-24 flagship at (1584,64,1711): a Diagonal handed the bot off travelling
        // -X+Z into a jump whose axis is +X+Z -- a ~90 degree turn. The along-axis speed at takeoff was
        // 0.092 against the ~0.24 ParkourEnvelope.vRunup assumes, and the launch still carried a NEGATIVE
        // x component, i.e. the bot left the lip moving almost square across its own jump heading. Its
        // steerViaGate does bleed off-line momentum, but three ticks of early gate cannot spend a turn.
        //
        // So a run-up that HAS runway now starts from rest on the cell centre -- the state vRunup
        // integrates from. Armed on ENTRY POSITION, not entry speed: a bot that enters already past the
        // gate is committed (dragging it backwards off a corner gate is worse than a weak launch), which
        // also leaves the hazardous-gap-floor predictive takeoff untouched.
        // No stair arm here: a low-half-stair takeoff is a cardinal-Parkour case, and this class's gate
        // geometry (GATE_SETBACK on the diagonal) has no stair flavour to mirror.
        final boolean[] recentring = new boolean[1];
        final boolean[] recentreDone = new boolean[1];
        // Declared HERE (not beside the runup phase) because the GATE below reads it: the arm is an
        // ENTRY test, and hadNormalRunupTick is what makes "entry" meaningful.
        boolean[] hadNormalRunupTick = {false};
        final Predicate<BotSteering> takeoffTrigger = b -> {
            if (!b.grounded()) return false;
            // ...and only when there is CARRY to spend. atRest() at entry means the bot is already in the
            // exact state vRunup integrates from (zero velocity), so a re-centre would buy nothing but lost
            // ticks and lost along-line progress; a purely POSITIONAL offset is what the run-up's own
            // steering (steerTowards / steerViaGate's gate-point pursuit) already corrects while it
            // accelerates. Every convicted failure had real carry -- entry speeds 0.130, 0.116, 0.117 --
            // against REST_HSPEED 0.02.
            // ...and only on a surface that can REBUILD the carry this spends. Above vanilla's default
            // friction (Parkour.NORMAL_FRICTION) a floor retains momentum rather than building it, so
            // re-centring there destroys a run-up it cannot earn back -- measured on the cardinal twin as
            // a 0.3958 -> 0.0103 takeoff-speed collapse on blue ice. No partial-surface arm is needed here:
            // this class has no low-half-stair flavour to mis-aim.
            if (!recentreDone[0] && !recentring[0] && !hadNormalRunupTick[0] && !b.atRest()
                    && !rawTakeoffTrigger.test(b)
                    && b.slipperinessAt(fx, fy, fz) <= Parkour.NORMAL_FRICTION) {
                recentring[0] = true;          // entered with runway to spare - use it properly
            }
            if (recentring[0]) return false;   // re-centring - no takeoff until the run-up has room
            return rawTakeoffTrigger.test(b);
        };
        // HOT-ENTRY latch (owner ruling 2026-07-31, mirrors Parkour): a chained hand-off can ground the
        // bot already past the gate on its FIRST grounded runup tick; the drive-then-advance ordering
        // then presses jump only next tick and the coast exits the envelope. On exactly that hot entry
        // the runup presses jump SAME-TICK — including the takeoff drive's first-grounded-tick work
        // (the sprint-injection predict, specified to run on the grounded jump tick so the arc
        // predictor sees the real accel). Entries with a normal runup tick stay byte-identical.
        // PHASE 0 — CROSS-AXIS ALIGN, the diagonal twin of Parkour's (2026-08-27). Straighten the launch
        // before building along-axis speed; self-gating, so a bot already square with its jump axis passes
        // parkourCrossSettled on the first check and never runs the servo, keeping its carry.
        //
        // ADDED PROPHYLACTICALLY, and that is worth stating plainly. Parkour's version was convicted by the
        // long flagship: a crooked commit left the bot 0.181 off the centreline and parkourAirborne then
        // spent four ticks yawed up to 48 degrees correcting it, costing a max-gap jump 0.069 of reach.
        // DiagonalParkour has the identical run-up structure and the identical parkourRunupAlign
        // cross-vs-along vector saturation, so the defect class is present — but it could not be made to
        // FAIL. ParkourCourse's perpdiag.* cards (enter +X/+Z, jump +X/-Z, at the diagonal max) all pass
        // without this phase, because the diagonal envelope tops out at gap 2 against the cardinal gap 4
        // that failed, and a gap-2 jump has margin to spare. The cards stand as the regression guard.
        plan.phase("align")
                .drive((b, v) -> {
                    b.setSprinting(false);   // nothing to sprint toward yet; the run-up re-asserts it
                    SteerControl.parkourCrossCancel(b, uxn, uzn, fx + 0.5, fz + 0.5);
                })
                .advanceWhen(b -> SteerControl.parkourCrossSettled(b, uxn, uzn, fx + 0.5, fz + 0.5));
        plan.phase("runup")
                .drive((b, v) -> {
                    airborneOnce[0] = false; // re-attempt begins → disarm until the next arc is live
                    sprintInject[1] = false; // re-attempt begins → allow the launch predict to run again
                    // Gate-point steering (the lateral-spill fix, class Javadoc): aim the takeoff-corner
                    // GATE. Position pursuit pulls a laterally offset approach back onto the diagonal
                    // (the hole the pure velocity-alignment servo left — it bled cross-axis SPEED but
                    // never corrected cross-axis POSITION), and the same servo actuation still bleeds
                    // off-line momentum toward a clean 45° launch. On-axis it is identical to the old
                    // parkourRunupAlign (desired velocity = the diagonal at cruise).
                    // The gate armed a re-centre: spend the approach carry and settle on the cell centre,
                    // then run up cleanly along the diagonal. Ends CENTRED **and** AT REST -- centred alone
                    // is a position test, so a bot sweeping through COLUMN_DEADBAND with its turn momentum
                    // still on would satisfy it and start the run-up carrying the very cross-axis carry
                    // this exists to spend. atRest() is the same predicate Pillar's SETTLE and Parkour's
                    // re-centre use (grounded AND horizontal speed < REST_HSPEED, from vanilla ground drag).
                    if (recentring[0]) {
                        b.setSprinting(false);   // you cannot sprint backwards; the run-up re-sprints below
                        if (SteerControl.recenterOn(b, startX, startZ) && b.atRest()) {
                            recentring[0] = false;
                            recentreDone[0] = true;
                        }
                        return;
                    }
                    SteerControl.steerViaGate(b, startX, startZ, landX, landZ, gateX, gateZ);
                    b.setSprinting(sprint);
                    // A NORMAL runup tick: grounded and still short of the gate. Reads the RAW geometry so
                    // consulting it here cannot re-arm the re-centre.
                    //
                    // NO hot-entry jump press any more (it mirrored Parkour's, removed 2026-08-23): with
                    // the phase runner advancing before it drives, a legal trigger hands off to the takeoff
                    // phase on this SAME tick, and that phase already performs the grounded-tick sprint
                    // injection predict when sprintInject[1] is still false -- which this drive clears
                    // every tick. One owner instead of two.
                    if (b.grounded() && !rawTakeoffTrigger.test(b)) {
                        hadNormalRunupTick[0] = true; // a normal runup tick - legacy timing from here on
                    }
                })
                .advanceWhen(takeoffTrigger);
        plan.phase("takeoff")
                .drive((b, v) -> {
                    // First grounded takeoff tick: decide the sprint injection from the (now on-axis) launch
                    // momentum — does a plain jump reach the landing, or drop short into the gap?
                    if (b.grounded() && !sprintInject[1]) {
                        sprintInject[1] = true;
                        sprintInject[0] = !sprint && SteerControl.parkourLaunchShort(b, uxn, uzn, tx, ty, tz);
                    }
                    // The ballistic-runup composition (DESIGN-servo-normalization.md §2.4): along-axis
                    // ARRIVE at the LANDING CENTRE + cross-axis HOLD on the jump-axis centreline through
                    // it. The anchor is the landing, NEVER the gate: a gate-point ARRIVE put the anchor
                    // underfoot on this very tick (desired ≈ 0, err = −vel) and yawed the bot into a
                    // backwards phantom hop as setJumping fired — the 2026-08-19 ParkourCourse regression.
                    SteerControl.parkourRunupAlign(b, uxn, uzn, landX, landZ);
                    b.setSprinting(sprint || sprintInject[0]);
                    b.setJumping(true);
                })
                .advanceWhen(b -> !b.grounded());
        plan.phase("airborne")
                .drive((b, v) -> {
                    airborneOnce[0] = true; // arc is live → a grounded return to the start cell is a balk
                    // FLAT diagonal: the predictive landing servo (replaces open-loop full-forward) — air-brake
                    // an overshoot, accelerate a shortfall, never brake short into the gap. Sprint held (incl. an
                    // injected takeoff sprint, so the predictor's accel matches the arc).
                    SteerControl.parkourAirborne(b, v, uxn, uzn, tx, ty, tz, sprint || sprintInject[0]);
                })
                .advanceWhen(b -> b.grounded()); // hold the arc inputs until touchdown
        plan.phase("land")
                // AIRBORNE -> the ballistic servo (velocity IS the only lever mid-arc, and its position term
                // is the touchdown predictor). GROUNDED -> the position-anchored ARRIVE, because that
                // predictor DEGENERATES the moment the feet are down: standing still on the landing it
                // reports the current position as the touchdown, both branches collapse to a zero-VELOCITY
                // setpoint, and the bot holds wherever it stopped.
                //
                // The comment this replaces claimed the opposite ("once grounded the predictor returns the
                // live along-position -> a reverse-brake toward the cell centre"). It does return the live
                // position — that is precisely the degeneracy, not a brake. Parkour took this same split in
                // 4edf3f4 (2026-08-25, measured on ice.chain.g3: 434 ticks parked 0.237 off centre at
                // fwd=0.00); DiagonalParkour was missed and stayed latent until the long flagship of
                // 2026-08-26 reached (1157,63,1033) and sat for 600+ ticks at fwd=0.00 str=0.00, 0.283 along
                // past the landing centre — outside atWaypoint's containment band, which `done` needs and
                // which a bot writing zero inputs can never reach. Pinned by
                // DiagonalParkourGateTest.landPhaseCorrectsAnOffCentreTouchdown.
                .drive((b, v) -> {
                    if (b.grounded()) {
                        SteerControl.arriveGrounded(b, v);
                    } else {
                        SteerControl.parkourAirborne(b, v, uxn, uzn, tx, ty, tz, sprint || sprintInject[0]);
                    }
                })
                .done(b -> b.grounded()
                        && atWaypoint(b, tx, toFootY, tz));
        return plan;
    }

    /** A diagonal jump is an irreversible airborne commitment — its landing cell being the goal must not
     *  preempt the jump mid-arc (the ice-STOP undershoot). See {@link Movement#commitsAcrossArrival()}. */
    @Override
    public boolean commitsAcrossArrival() {
        return true;
    }
}
