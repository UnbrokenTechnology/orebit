package com.orebit.mod.pathfinding.blockpathfinder.movements;

import com.orebit.mod.pathfinding.blockpathfinder.BotSteering;
import com.orebit.mod.pathfinding.blockpathfinder.CandidateSink;
import com.orebit.mod.pathfinding.blockpathfinder.MovePlan;
import com.orebit.mod.pathfinding.blockpathfinder.Movement;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.SteerControl;
import com.orebit.mod.pathfinding.blockpathfinder.SteerView;

/**
 * Fast prone swimming — Minecraft's <b>Sprint Swim</b> (MOVEMENT-DESIGN.md, Tier 1 water). At
 * <b>5.612 blocks/s</b> it is the quickest water traversal there is — faster than the 4.317 b/s walk, and
 * the same speed as a land sprint (sprint and sprint-swim share the 5.612 b/s figure).
 *
 * <p><b>Lateral travel, and only lateral travel</b> . This move used to be
 * billed as "the 3-D underwater workhorse"; it is now the fast horizontal one, and the vertical axis belongs
 * entirely to the upright {@link Swim} (see {@code candidates} for why the verticals were never real). A* still
 * prefers it over the slow {@link Swim} for crossing water wherever it is available — that preference is what
 * {@code Swim}'s dominance gate enforces, and the gate is scoped to lateral rungs for exactly this reason.
 *
 * <p><b>Water only, by vanilla.</b> {@code Entity.updateSwimming}'s entry branch carries an explicit
 * {@code FluidTags.WATER} test and its stay branch tests {@code isInWater()} (bytecode-verified against
 * 1.21.11), so {@code Pose.SWIMMING} cannot be entered or held in lava. The {@code water()} gates below are
 * that rule, not a simplification — in lava the upright {@link Swim} rungs are the whole vocabulary.
 *
 * <h2>Initiation vs. continuation (a stateful nuance — v1 approximates)</h2>
 * In vanilla you must be in <b>2-deep</b> water (head submerged) to <i>initiate</i> a sprint swim, but once
 * moving you may <i>continue</i> sprint-swimming through <b>1-deep</b> water. That is a movement-state rule,
 * exactly like Crawl (a requirement to start that then unlocks otherwise-illegal moves). The block A* nodes
 * carry no such mode bit yet, so <b>v1 approximates</b>: a sprint-swim edge is offered wherever the
 * destination is submerged (water at the new feet for a vertical step; for a horizontal step, water feet plus
 * a head that is water OR — only when the bot is already submerged here — a solid block, so it threads a
 * <b>1-tall underwater gap</b> prone, the {@code 1×1}-hole-in-a-wall case). An open-air head stays the upright
 * surface {@link Swim}. Requiring the source to be submerged for the solid-head gap is the geometric stand-in
 * for "already prone-swimming" — the continuation-in-1-deep state. The precise rule is deferred to a stateful
 * refinement:
 * <ul>
 *   <li><b>A NavGrid bit — but there is no spare one</b> (corrected 2026-08-11; this bullet used to claim
 *       "the TraversalGrid short has a spare flag bit", which was never true). Baking "this water cell has
 *       water above it" (i.e. 2-deep / sprint-initiable) into the grid at chunk-build time would turn the
 *       feet+head probe into a single resident-bit read — but the packed {@code short} is <b>exactly
 *       full</b>: 6 {@link com.orebit.mod.worldmodel.pathing.NavFlags} bits ({@code FLAGS_MASK = 0x3F}, all
 *       six allocated) + a 10-bit navtype index ({@code NAVTYPE_MASK = 0x3FF}) = 16. Freeing one means
 *       retiring a flag, and shrinking the navtype index to 9 bits is NOT an option: 9 bits caps at 512,
 *       and the live navtype count sits in that same range — close enough that it can land on either side.
 *       <p><b>Do not hardcode a navtype count anywhere, and do not trust one you find.</b> The count is
 *       NOT a property of the code: it varies with the MC version, and it varies at RUNTIME with the
 *       owner's {@code mining.protectedBlocks} config, because {@link
 *       com.orebit.mod.worldmodel.navblock.NavBlock#applyProtected} SPLITS matching states into new
 *       navtypes after static-init. A headless {@code Bootstrap} that never binds the {@code mineable/*}
 *       tags collapses the {@code tool} field and undercounts further still. Measure it in the
 *       configuration you actually care about — the boot log line is
 *       {@code [Orebit] NavBlock: <states> states -> <navtypes> navtypes} — and treat the result as a
 *       reading, not a fact.
 *       Widening the cell is separately ruled out (see {@code TraversalGrid}, MOVEMENT-DESIGN §8, and the
 *       same finding recorded in {@code future-work.txt} under "Idea 3: Scatter safe-fall").</li>
 *   <li><b>Node sprint-state.</b> Tracking "already sprint-swimming" in the search node would let the
 *       continuation-in-1-deep case (and the slow submerged {@link Swim} fallback for non-initiated shallow)
 *       be modelled exactly. Heavier (it widens the search space), so it waits until the approximation proves
 *       insufficient.</li>
 * </ul>
 *
 * <h2>Hunger (future)</h2>
 * Sprint-swim drains hunger just like a land sprint. Bots currently ignore hunger (PRD §7.3 — sprint always
 * available), so this move is free today, consistent with that model. When a hunger subsystem lands, the
 * sprint-swim (and land-sprint) availability/cost gains a hunger gate.
 *
 * <h2>Floor-cell convention (decision C — see {@link Swim})</h2>
 * A swim node's "floor" is the cell below the feet, allowed to be water; the bot's feet are
 * {@code floor.above()}. A submerged position is a node {@code (x,y,z)} whose feet {@code (x,y+1,z)} hold
 * water. Vertical movement inside fluid is a plain node step with <b>no block placement</b> — so the
 * "expensive vertical" problem that drives the open-air-pillar pathologies simply does not exist inside
 * water; it is just priced at {@link Swim#UP_COST}/{@link Swim#DOWN_COST} instead of a place cost.
 *
 * <h2>Entry</h2>
 * Sprint-swim edges are emitted only from a position whose feet are already in water (the {@code water(feet)}
 * gate) and only in {@link MovementContext#MODE_PRONE}. Entering water from land is {@link Swim}'s job;
 * entering the PRONE pose is {@link StartSprintSwim}'s (including its fused dive-and-go-prone edge from a
 * surface node). A pure land node generates nothing.
 */
public class SprintSwim implements Movement {

    /**
     * Sprint-swim cost per block, in <b>ticks</b>: {@code 20 / 5.612 ≈ 3.56} (20 ticks/s ÷ the wiki's
     * 5.612 b/s sprint-swim speed) — faster than the 4.633-tick walk, the cheapest water move. Applies to
     * horizontal and vertical alike in v1 (a single measured rate until per-axis water speeds warrant more).
     */
    public static final float COST = 20f / 5.612f;

    // The -Dorebit.swim.bleed A/B switch was REMOVED on 2026-08-26 with the four position-based drives
    // it selected between (forward / centered / directional / servo). All four wrote setForward and nothing
    // else, and on a segment all four reduced to "hold full forward, face something"; the rewrite leaves one
    // law with nothing to compare against. See SteerControl's swim-drive header for the full post-mortem.


    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    @Override
    public void candidates(MovementContext ctx, int x, int y, int z, CandidateSink out) {
        // Sprint-swim only continues in the PRONE mode — entered via StartSprintSwim in 2-deep water. Because
        // the search carries that mode in the node key, "already prone" is now an exact fact, not a geometric
        // guess: the bot RETAINS the 0.6-tall hitbox through 1-deep water and 1-tall gaps (the move-state rule
        // the old `submerged` hack only half-modelled).
        if (ctx.mode() != MovementContext.MODE_PRONE) return;
        // NOT redundant: PRONE does NOT imply wet (owner ruling 2026-09-03). Vanilla crawling on DRY
        // land is reachable two ways — swim a 1-tall hallway until the water depletes behind you, and
        // the trapdoor crawl — so a prone node's feet cell genuinely may be air. This is a real gate,
        // not a defensive assertion; the earlier "wet by construction" comment was wrong.
        int pFeet = ctx.nodeFeetPacked();   // resident since the prologue (zero reads)
        if (pFeet == MovementContext.UNBUILT
                || !ctx.water(ctx.nodeFeetDesc())) return;

        // Horizontal: a prone step just needs water at the DESTINATION FEET. The cell above may be water
        // (2-deep), solid (a 1-tall underwater gap — a 1×1 hole in a wall, threaded prone), or air (skimming
        // the surface prone) — all fit the 0.6-tall hitbox, so there is no head-clearance requirement.
        for (int i = 0; i < CARDINALS.length; i++) {
            int[] d = CARDINALS[i]; // i doubles as the prism-ring direction index
            int nx = x + d[0];
            int nz = z + d[1];
            int pDst = ctx.ringFeetPacked(i);   // cardinal FEET ring resident (INVENTORY §7.9 read-once, now zero reads)
            if (pDst != MovementContext.UNBUILT && ctx.water(ctx.descriptorOf(nx, y + 1, nz, pDst))) {
                out.accept(nx, y, nz, COST);
            }
        }

        // NO PURE VERTICALS (owner ruling 2026-08-07). This move used to
        // emit a rise and a sink, and THEY WERE NEVER REAL: a swimming look clamps around 80°, so the last
        // ~10° of a "straight up" heading is always lateral drift, and the prone pose is only retained while a
        // forward impulse is held — swimServo's degenerate branch therefore forces vfwd ≥ SERVO_FORWARD_MIN
        // every single tick, injecting lateral velocity that the position-P column hold cannot even see inside
        // its dead-band. In open water that is recoverable drift; in a 1×1 waterfall it is ejection at speed
        // followed by a fall, which is exactly how the flagship column at (154,*,104) failed. The upright
        // Swim.UP_COST / Swim.DOWN_COST rungs own the vertical axis now — they hold jump or press sink, need no
        // heading at all, and so cannot drift. Deleting the rungs deletes the defect at its source instead of
        // servoing around it. (DEFERRED: a wall-braced vertical sprint, cancelling horizontal momentum against
        // a wall, genuinely could beat the upright rise — but it is situational and would re-open this branch.)
    }

    @Override
    public boolean reached(BotSteering b, int wx, int wy, int wz, Movement next) {
        // A SprintSwim cruise waypoint is a MODE_PRONE node: it is only truly "reached" once the bot has
        // actually established the prone pose. Without this gate the follower's END->START cursor scan reports
        // a downstream cruise node reached while the bot is still upright at the surface, skipping PAST the
        // StartSprintSwim initiation waypoint (whose prone() gate then never runs) — so the bot never dives.
        return b.prone() && Swim.reachedSwim(b, wx, wy, wz, SteerControl.SUBMERGE_BIAS)
                && Movement.teedUp(b, wx, wy, wz, next);
    }

    /**
     * Look at the planned cell and swim forward ({@link SteerControl#swimServo}), sprinting — so vanilla
     * adopts the prone sprint-swim (fast, and the 0.6-tall pose that threads a 1×1 hole) — while the
     * {@link SteerControl#holdDepth depth autopilot} rides {@link SteerControl#SUBMERGE_BIAS} below the
     * planned depth: the short prone hitbox pinned under the surface never breaches, so vanilla keeps the
     * pose (a breach drops it and degrades to the slow {@link Swim}).
     */
    @Override
    public void steer(BotSteering b, SteerView path) {
        b.setSprinting(true);
        SteerControl.swimServo(b, path, SteerControl.SUBMERGE_BIAS);
    }

    @Override
    public MovePlan plan(int fx, int fy, int fz, int tx, int ty, int tz, int fromFootY, int toFootY) {
        // Swim floors are non-standable water → feetYOf returns floorY+1; fromFootY/toFootY == fy+1/ty+1 (the
        // partial-floor frame does not apply in water).
        MovePlan plan = new MovePlan();
        plan.phase("swim")
                .drive((b, v) -> {
                    // SPRINT FIRST, then steer. Entity.updateSwimming keys Pose.SWIMMING on isSprinting()
                    // ALONE, and swimServo's vertical actuator (pitch) only does anything while prone — so
                    // the sprint flag has to be set before the drive that depends on it, not after.
                    b.setSprinting(true);
                    // swimServo owns the whole prone control set now (2026-08-26) — the horizontal arrive,
                    // the depth PITCH, and the jump/sink impulse this used to call holdDepth for separately.
                    // All three run off one set-point inside the servo, so they cannot disagree.
                    SteerControl.swimServo(b, v, SteerControl.SUBMERGE_BIAS);
                })
                .done(b -> Swim.reachedSwim(b, tx, ty + 1, tz, SteerControl.SUBMERGE_BIAS));
        return plan;
    }

    /** Permissive entry: this move's servo establishes its own stance, so it accepts any pose (see
     *  {@link Movement#entryReady}). Also exactly the pre-2026-08-15 behaviour, where no entry test existed. */
    @Override
    public boolean entryReady(BotSteering b, int wx, int wy, int wz) {
        return true;
    }
}
