package com.orebit.mod.pathfinding.regionpathfinder;

import com.orebit.mod.Debug;
import com.orebit.mod.OrebitCommon;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.worldmodel.hpa.InvalidationRollup;
import com.orebit.mod.worldmodel.hpa.RegionAddress;
import com.orebit.mod.worldmodel.hpa.RegionCrossingMemory;
import com.orebit.mod.worldmodel.hpa.RegionFragments;
import com.orebit.mod.worldmodel.hpa.RegionGrid;

import net.minecraft.core.BlockPos;

/**
 * The HPA* region-tier <b>stateful nested-skeleton cascade</b> (HPA-CASCADE.md, the "S6" arc) — a stack of
 * per-level region skeletons, one per pyramid level {@code L = topLevel … 0}, each navigating within the window
 * handed down from the level above. It is the source of the level-0 skeleton the
 * {@link com.orebit.mod.pathfinding.PathPlan} block-window driver consumes. (It replaced an earlier two-tier
 * shortcut — one coarse level + one L0 near refine — now deleted.)
 *
 * <h2>Why a cascade (HPA-CASCADE.md §1)</h2>
 * The two-tier branch plans one coarse level + one L0 near refine, re-searched from scratch every replan. That
 * leaves (1) <b>no intermediate routing</b> between the L0 horizon (~128 blk) and the coarse cell (1024+ blk) —
 * a medium obstacle is walked-into-then-rerouted — and (2) a <b>redundant full re-search</b> each replan. The
 * cascade fixes both: a stack of skeletons re-planned <b>only at the level whose window the bot exited</b>
 * (coarse levels rarely, the leaf often), so a medium obstacle is pre-routed at the level whose cells are its
 * scale, and the macro route is not re-derived when it barely changed. This is the L0 block-window slider
 * recursed up the region pyramid — and is what lets a path reach out to millions of blocks: the top level
 * <b>slides</b> toward the goal and <b>collapses</b> as the bot nears it, so the pyramid is never made taller
 * than {@link RegionAddress#MAX_COARSE_LEVEL} (§7).
 *
 * <h2>The model (§2)</h2>
 * Each {@link LevelPlan} holds its level's skeleton (region coords AT that level, see {@link RegionPathPlan#level})
 * plus {@code committedIndex} — how far along the skeleton the bot has committed (hysteresis). The top is planned
 * toward the goal (clamped cap-safe); each lower level is planned from the bot toward the <b>window sub-goal</b>
 * handed down from the level above — the far cell ({@link #WINDOW_CELLS} ahead) of that level's skeleton. The
 * bottom (L0) skeleton is what {@link com.orebit.mod.pathfinding.PathPlan} drives. Every per-level search is tiny
 * and cap-safe by construction (it spans only ~{@code WINDOW_CELLS} toward its hand-down; only the top can be
 * {@code maxCheb}-sized — the already-proven cap-safe bound, §8).
 *
 * <h2>House style (HPA-CASCADE.md §10, §14)</h2>
 * The {@code LevelPlan[]} is a fixed array (≤ {@link RegionAddress#MAX_COARSE_LEVEL}+1), reused across goals. The
 * per-tick {@link #onBotMoved} fast path (still inside every window) does {@code region(bot,L)} integer math
 * per level (≤7) plus a few lookups in the bot's {@link RouteMaps} and allocates nothing; a
 * re-plan runs at most a small suffix of windowed searches (reusing {@link RegionPathfinder}'s {@code ThreadLocal} search state — the cascade is sequential) and allocates only the
 * replaced immutable {@link RegionPathPlan} arrays + a couple of sub-goal {@link BlockPos}.
 */
public final class HierarchicalRegionPlan {

    /**
     * Cells of macro route each level commits before handing the finer level a sub-goal (HPA-CASCADE.md §15.1):
     * the hand-down is the {@code WINDOW_CELLS}-th cell of the level's skeleton, and the level re-plans when the
     * bot commits that far. Bigger ⇒ longer commits, fewer re-plans, looser intermediate routing.
     */
    public static final int WINDOW_CELLS = 4;

    /**
     * Rolling-skeleton coverage ceiling (DESIGN-rolling-skeleton.md §13 increment A): levels {@code ≤} this
     * SLIDE their window with the committed cursor ({@link #windowFar} — the window base IS the committed
     * cursor, §3.1/D1), and L0 additionally EXTENDS by suffix-splice when its window-far clamps at the tail
     * ({@link #maybeExtendL0}, §3.2/§4). Coarser levels keep today's static-head window and exhausted
     * machinery until increment B generalizes the top-down extension pass.
     */
    private static final int ROLLING_MAX_LEVEL = 1;

    /**
     * The three-way {@link #onBotMoved(BlockPos, boolean, int)} verdict (DESIGN-rolling-skeleton.md §4.3/D4):
     * <ul>
     *   <li>{@link #UNCHANGED} — the L0 skeleton object is untouched; the driver slides its block window.</li>
     *   <li>{@link #EXTENDED} — the L0 skeleton was SPLICED (head-dropped {@link #lastExtensionShift()},
     *       tail appended, prefix content identical — INV-1). The driver swaps the skeleton <i>reference</i>,
     *       shifts its index-valued cursors + BLOCKED snapshot by the shift (§4.4), KEEPS the live block plan,
     *       and falls through to its normal commit logic — rolling adds no replan trigger.</li>
     *   <li>{@link #SWAPPED} — a genuine re-derive (deviation, exhaustion, flood-widen, top-collapse) or
     *       FAILED: today's swap + window-reset + replan semantics.</li>
     * </ul>
     */
    public enum Verdict { UNCHANGED, EXTENDED, SWAPPED }

    /** §3b tube half-width: every sub-top level plans PERMANENTLY confined to within this many parent cells of
     *  the level-above skeleton ({@link RegionPathfinder.RegionTube}). A tube-confined {@code null} is handled
     *  by {@link #rederiveWithTubeEscalation} (blame a parent-window hop, re-plan the parent) — it is never a
     *  no-route by itself. */
    private static final int TUBE_MARGIN = 2;

    /**
     * Hard backstop on per-event tube-escalation iterations (pathological terrain): each iteration forbids one
     * NEW parent crossing and re-runs ≤ {@code topLevel} cap-safe windowed searches, so the cap bounds one
     * event's tick work. Realistic corridors converge in 1–3 blames; past the cap we stop repairing THIS
     * event — the accumulated blacklists live on in the plan and in {@link #crossingMemory}, so a later event
     * resumes from the learned state instead of rediscovering it.
     */
    private static final int MAX_TUBE_ESCALATIONS = 32;

    // ---- immutable navigation context ----------------------------------------------------------------
    private final RegionGrid grid;
    private final int minY;
    private final BlockPos goal;
    private final BotCaps caps;
    /** The bot's tool-aware region dig-cost model (PERF-DESIGN region §5), built once from its inventory. */
    private final RegionMineModel mine;
    /**
     * The dimension's long-lived crossing-invalidation memory (#5). This plan SEEDS its blacklists from it at
     * construction (so dead crossings proven under an earlier goal survive the plan boundary) and RECORDS every
     * newly-proven dead crossing back into it. Shared per-dimension via {@link RegionGrid#crossingMemory()}.
     */
    private final RegionCrossingMemory crossingMemory;
    /**
     * This plan's EFFECTIVE realizability signature ({@link BotCaps#realizabilitySig(MovementContext.InventoryView)}
     * over the ctor's caps + inventory snapshot) — the dominance tag stored with each crossing this plan
     * invalidates AND the seed-time dominance probe. Because {@code PathPlan} builds a fresh cascade per plan
     * from its per-replan {@code (caps, inventory)} pair, this construction-time value IS the sig of every
     * search this plan runs — the record-site skew (a caps-only tag mislabeling what an inventory-gated
     * search actually proved) is fixed at the source (DESIGN-persisted-invalidation-memory.md §3.2).
     */
    private final long capsSig;
    /**
     * Whether this plan may RECORD into {@link #crossingMemory} — false when built with no {@link
     * MovementContext.InventoryView} (headless, {@code /bot trace}, tests): a null-inv search's
     * placement/mining assumptions (infinite blocks + bare-hand pricing) are incoherent as a proof
     * hypothesis, so its failures must not become world knowledge (§3.3). Seeding still happens either way
     * (the null-inv sig is the caps-only semantics — config caps, BARE tiers — preserving the historical
     * headless seed behaviour).
     */
    private final boolean recordToMemory;

    // ---- the stack (indices 0..topLevel valid) -------------------------------------------------------
    private final LevelPlan[] levels = new LevelPlan[RegionAddress.MAX_COARSE_LEVEL + 1];
    /** Per-level forbidden crossings (online repair, §6); index = level. Level-relative keys never collide. */
    private final RegionEdgeBlacklist[] blacklists = new RegionEdgeBlacklist[RegionAddress.MAX_COARSE_LEVEL + 1];
    private int topLevel;
    /** {@code true} once no route exists — FAILED. Set ONLY by (a) an UNTUBED top-level heap drain (the honest
     *  disconnection signal), (b) a flood still present at {@link RegionAddress#MAX_COARSE_LEVEL}, or (c) the
     *  {@link #MAX_TUBE_ESCALATIONS} backstop. A tubed {@code null} never sets it directly — it escalates
     *  ({@link #rederiveWithTubeEscalation}). */
    private boolean failed;
    /** The LEVEL of the terminal drained {@code planWithin} of the most recent failed re-derive (the search
     *  whose {@code null} the escalation could not repair) — {@code -1} until a re-derive fails. Captured in
     *  {@link #rederiveWithTubeEscalation} purely for the FAIL post-mortem ({@link #logFailPostMortem});
     *  never a control input. */
    private int lastFailedLevel = -1;

    // ---- rolling-skeleton state (DESIGN-rolling-skeleton.md §13 increment A) --------------------------
    /** The head-drop of the most recent {@link Verdict#EXTENDED} splice — the index shift the driver applies
     *  to its cursors + BLOCKED snapshot (§4.2/§4.4). Reset to 0 at each {@link #onBotMoved} entry. */
    private int lastExtendShift;
    /** One-extension-attempt latch (§3.2 cadence: the pass "does work only on the settle where a cursor
     *  actually advanced"): armed by any L0/L1 committed advance or a fresh L0 skeleton, consumed by one
     *  {@link #maybeExtendL0} attempt — a failing/no-op suffix search is never re-run per settle. */
    private boolean l0ExtAttempted;
    /** §9 journey counter: cascade {@code exhausted} firings at L0 — the rolling safety net engaging (must
     *  be 0 on healthy battery routes; nonzero only in the §7 degraded interim). Pure observation. */
    private int exhaustedFires;
    /** §9 journey counter: settles where the L0 extension search failed and the level entered/stayed in the
     *  §7 degraded interim (increment A: degrade immediately, no escalation — that is increment C). */
    private int degradedSettles;

    /** Which cells were in each step of the L0 window when it came into view; the bot's, see {@link RouteMaps}. */
    private final RouteMaps maps;
    /** The floor cell the bot stood on when the block tier last reported a step reached. */
    private long reachedFrom = Long.MIN_VALUE;
    /** What {@link #fineRoutePassed} was last asked for. */
    private long passedRegion = Long.MIN_VALUE;
    private int passedAt;
    private int passedFine;

    private HierarchicalRegionPlan(RegionGrid grid, int minY, BlockPos goal, BotCaps caps, RegionMineModel mine,
                                   MovementContext.InventoryView inventory, RouteMaps maps) {
        this.grid = grid;
        this.maps = maps;
        this.minY = minY;
        this.goal = goal.above(); // callers pass floor cells; the region tier works on the cell the body is in
        this.caps = caps;
        this.mine = mine;
        this.crossingMemory = grid.crossingMemory();
        this.capsSig = caps.realizabilitySig(inventory);
        this.recordToMemory = inventory != null;
        for (int i = 0; i < levels.length; i++) {
            levels[i] = new LevelPlan();
            blacklists[i] = new RegionEdgeBlacklist();
        }
        // #5: seed this navigation's per-level blacklists from the dimension's long-lived crossing memory, so
        // dead crossings proven under an earlier goal are avoided from the FIRST skeleton instead of being
        // re-discovered from scratch. Only crossings whose FAILING sig dominates this bot's current EFFECTIVE
        // sig bind it (a stronger bot — or the same bot after picking up blocks/tools — ignores a weaker
        // negative); for the common single-bot steady-state the sigs are identical, so every remembered
        // crossing applies. A mid-goal inventory improvement takes effect at the next plan rebuild, consistent
        // with plan lifecycle generally (§3.4). Empty memory (fresh dimension / tests / benchmarks) seeds
        // nothing → byte-identical to before this increment.
        int seeded = 0;
        for (int L = 0; L < blacklists.length; L++) {
            final int n = crossingMemory.count(L);
            for (int i = 0; i < n; i++) {
                if (BotCaps.sigDominates(crossingMemory.sigAt(L, i), capsSig)) {
                    blacklists[L].add(crossingMemory.fromAt(L, i), crossingMemory.toAt(L, i));
                    seeded++;
                    // Per-row seed dump (diagnostic 1) — Debug-gated like the other plan logs (the count
                    // summary below is always emitted; the rows are the firehose).
                    if (Debug.ENABLED) {
                        OrebitCommon.LOGGER.info("[Orebit] seeded L{} {}->{} sig={} prov={}",
                                L, RegionPathfinder.describeFragKey(crossingMemory.fromAt(L, i)),
                                RegionPathfinder.describeFragKey(crossingMemory.toAt(L, i)),
                                Long.toHexString(crossingMemory.sigAt(L, i)),
                                provChar(crossingMemory.provAt(L, i)));
                    }
                }
            }
        }
        if (seeded > 0) {
            // Always-on one-liner: how much learned world knowledge this plan starts from (crossing-memory
            // seeding was previously invisible — a plan silently avoiding remembered dead crossings read
            // exactly like a plan that never knew them).
            OrebitCommon.LOGGER.info(
                    "[Orebit] region crossing-memory seeded {} remembered crossings into this plan's blacklists"
                            + " (sig={})",
                    seeded, Long.toHexString(capsSig));
        }
    }

    /** Provenance letter for the seed dump: {@code P} = block-tier proof, {@code E} = tube-escalation
     *  inference, {@code R} = Phase-2b roll-up derivation ({@code ?} defensively). */
    private static char provChar(int prov) {
        switch (prov) {
            case RegionCrossingMemory.PROV_PROOF:      return 'P';
            case RegionCrossingMemory.PROV_ESCALATION: return 'E';
            case RegionCrossingMemory.PROV_ROLLED_UP:  return 'R';
            default:                                   return '?';
        }
    }

    /**
     * Build a fresh cascade from {@code botFloor} toward {@code goal} (HPA-CASCADE.md §3): choose the cap-safe
     * top level, then descend top→0 planning each level toward the sub-goal handed down from the level above. A
     * tube-confined {@code null} at a sub-top level escalates ({@link #rederiveWithTubeEscalation}); only an
     * UNTUBED top-level {@code null} with escalation exhausted (or a flood at the coarsest level / the
     * escalation backstop) is a genuine no-route ⇒ the returned plan is {@link #isFailed() FAILED}
     * ({@link #l0Skeleton()} {@code null}).
     */
    public static HierarchicalRegionPlan build(RegionGrid grid, int minY, BlockPos botFloor, BlockPos goal,
                                               BotCaps caps) {
        return build(grid, minY, botFloor, goal, caps, RegionMineModel.DEFAULT);
    }

    /**
     * As {@link #build(RegionGrid, int, BlockPos, BlockPos, BotCaps)}, with the bot's tool-aware region dig-cost
     * model ({@link RegionMineModel}, §5) threaded to every per-level {@link RegionPathfinder#planWithin}. The
     * live driver ({@link com.orebit.mod.pathfinding.PathPlan}) passes a model built from the bot's inventory;
     * the no-model overload uses the stone-tier {@link RegionMineModel#DEFAULT} (headless / tests).
     */
    public static HierarchicalRegionPlan build(RegionGrid grid, int minY, BlockPos botFloor, BlockPos goal,
                                               BotCaps caps, RegionMineModel mine) {
        return build(grid, minY, botFloor, goal, caps, mine, null, new RouteMaps());
    }

    /**
     * As above, additionally carrying the live bot's per-pathfind {@link MovementContext.InventoryView} —
     * the SAME snapshot the plan's windowed block searches run under — so the #5 crossing-memory sig is the
     * EFFECTIVE realizability signature ({@link BotCaps#realizabilitySig(MovementContext.InventoryView)}:
     * effective place + tool tiers) of what those searches actually prove
     * (DESIGN-persisted-invalidation-memory.md §3). {@code null} (every headless / test caller) = caps-only
     * sig for SEEDING dominance — byte-identical to the historical sig — and NO recording into the
     * dimension's {@link RegionCrossingMemory} (§3.3: a null-inv search's placement/mining assumptions are
     * incoherent as a proof hypothesis).
     */
    public static HierarchicalRegionPlan build(RegionGrid grid, int minY, BlockPos botFloor, BlockPos goal,
                                               BotCaps caps, RegionMineModel mine,
                                               MovementContext.InventoryView inventory) {
        return build(grid, minY, botFloor, goal, caps, mine, inventory, new RouteMaps());
    }

    /** As above, with the bot's own {@code maps}, taken over from the plan this one replaces: that one must not be
     *  used again. */
    public static HierarchicalRegionPlan build(RegionGrid grid, int minY, BlockPos botFloor, BlockPos goal,
                                               BotCaps caps, RegionMineModel mine,
                                               MovementContext.InventoryView inventory, RouteMaps maps) {
        HierarchicalRegionPlan h = new HierarchicalRegionPlan(grid, minY, goal, caps, mine, inventory, maps);
        h.rebuild(botFloor);
        return h;
    }

    // ---------------------------------------------------------------------------------------------------
    // Public surface (consumed by PathPlan)
    // ---------------------------------------------------------------------------------------------------

    /** The level-0 region skeleton the block-window driver consumes ({@code null} when FAILED). */
    public RegionPathPlan l0Skeleton() {
        return failed ? null : levels[0].skeleton;
    }

    /** {@code true} when no route exists for these caps (the driver then reports FAILED, as today). */
    public boolean isFailed() {
        return failed;
    }

    /** Total blacklisted crossings across all levels — a search-health telemetry read ({@code /bot stats}'s
     *  {@code crossingsInvalidated}); grows as {@link #repairBlocked} blacklists dead hops. Pure observation. */
    public int totalBlacklisted() {
        int n = 0;
        for (RegionEdgeBlacklist b : blacklists) n += b.size();
        return n;
    }

    /** The coarsest level the stack currently spans (collapses toward 0 as the bot nears the goal). */
    public int topLevel() {
        return topLevel;
    }

    /**
     * The current skeleton at {@code level} (or {@code null} if above {@link #topLevel} / unbuilt) — exposed for
     * the headless cascade tests (selective re-plan / stack consistency) and the debug stack dump
     * ({@link com.orebit.mod.pathfinding.PathPlan#describeSkeleton}).
     */
    public RegionPathPlan skeletonAt(int level) {
        return (level < 0 || level > topLevel) ? null : levels[level].skeleton;
    }

    /** The committed cursor at {@code level} (how far along that level's skeleton the bot has committed) — debug. */
    public int committedAt(int level) {
        return (level < 0 || level > topLevel) ? -1 : levels[level].committedIndex;
    }

    /** The head-drop of the most recent {@link Verdict#EXTENDED} verdict (0 otherwise) — the index shift the
     *  driver applies to every index-valued live cursor (DESIGN-rolling-skeleton.md §4.2/§4.4). */
    public int lastExtensionShift() {
        return lastExtendShift;
    }

    /** §9 counter: cascade {@code exhausted} firings at L0 (the rolling safety net) — 0 on healthy routes. */
    public int exhaustedFires() {
        return exhaustedFires;
    }

    /** §9 counter: settles where the L0 extension search failed (the §7 degraded interim) — 0 on healthy routes. */
    public int degradedSettles() {
        return degradedSettles;
    }

    /** Whether L0 is in the §7 degraded interim (its last extension search failed; cleared by any rolling
     *  commit advance or a fresh L0 skeleton) — exposed for the INV-4 exemption + tests. */
    public boolean l0Degraded() {
        return levels[0].degraded;
    }

    /**
     * Whether L0's window-tail clamp is currently EXPECTED — the INV-4 exemptions (DESIGN-rolling-skeleton.md
     * §9, §13-A): the plan FAILED; the stack has no L1 to extend toward ({@code topLevel == 0} — top-level
     * extension is increment B); the skeleton is FINAL (INV-7 — never extends); L0 is in the §7 degraded
     * interim; or the tail already sits in the L1 hand-down's region (the parent's own window is clamped at
     * ITS tail, so a suffix search has nothing to aim past — L1 extension is likewise increment B). Consumed
     * by the driver's Debug-gated INV-4 check ({@code PathPlan.onBotMoved}); cold, settle cadence.
     */
    public boolean l0RollingExempt() {
        if (failed || topLevel < 1) {
            return true;
        }
        final LevelPlan lp = levels[0];
        final RegionPathPlan sk = lp.skeleton;
        if (sk == null || sk.isEmpty() || sk.reachedGoalRegion() || lp.degraded) {
            return true;
        }
        final BlockPos hd = handDown(1, levels[1]);
        final int tail = sk.size() - 1;
        return tailIn(sk, handDownNode(1, levels[1])) || sk.rx(tail) == RegionAddress.regionX(hd.getX(), 0)
                && sk.ry(tail) == RegionAddress.regionY(hd.getY(), 0, minY)
                && sk.rz(tail) == RegionAddress.regionZ(hd.getZ(), 0);
    }

    /** As {@link #onBotMoved(BlockPos, boolean)} with {@code onRoute=false} — for callers (tests, headless)
     *  that have no block plan to vouch for an off-window excursion. */
    public boolean onBotMoved(BlockPos botFloor) {
        return onBotMoved(botFloor, false);
    }

    /**
     * Per-tick hook (HPA-CASCADE.md §5): given the bot's current floor cell, advance each level's commit and
     * re-plan only the suffix at/below the <b>coarsest level whose window the bot exhausted</b>. Returns
     * {@code true} iff the level-0 skeleton changed (so the driver should swap it in + reset its block window);
     * {@code false} means the bot is still inside every level's window — the driver just slides its block window.
     *
     * <p>{@code onRoute} = the caller (who owns the active block plan) vouches that the bot is currently ON
     * that plan — standing at/near one of its waypoints. A block path may legitimately step through an
     * ADJACENT, non-skeleton region while executing inside the window (a cliff-edge fall-lineup); the plan
     * itself is the authority on whether that excursion is intentional. An off-window bot that is on its plan
     * is following a route the block tier already vouched for, so no re-derive fires (re-deriving there reset
     * the commit cursor and flip-flopped the target every settle — the old cliff bug). An off-window bot NOT
     * on its plan is a genuine deviation and re-derives immediately. (s52: this replaced the old
     * {@code BOUNDARY_CLIP_CHEB} spatial guess — "within 1 region counts as on-route" — with asking the plan.)
     *
     * <p><b>Legacy boolean form</b> (tests / headless callers with no driver window): delegates to the
     * three-way {@link #onBotMoved(BlockPos, boolean, int)} with a zero driver-window bound — extension still
     * runs but never head-drops ({@code drop == 0}, indices stable) — and reports {@code true} only on a
     * {@link Verdict#SWAPPED} (the historical "swap it in + reset the window" signal). An
     * {@link Verdict#EXTENDED} splice reports {@code false}: nothing to reset — a caller that re-reads
     * {@link #l0Skeleton()} sees the strictly-longer skeleton with its prefix content unchanged.
     */
    public boolean onBotMoved(BlockPos botFloor, boolean onRoute) {
        return onBotMoved(botFloor, onRoute, 0) == Verdict.SWAPPED;
    }

    /**
     * The rolling-skeleton form of the per-tick hook (DESIGN-rolling-skeleton.md §3/§4.3, §13 increment A).
     * The commit pass is nearest-first (INV-2). The bot has ONE position on the level-0 route ({@link #advanceFine},
     * {@link #reachedFine}), which the block tier reads too, and each coarser level follows from it
     * ({@link #advanceFromBelow}). What rolling changes is derived from it: at levels
     * {@code ≤} {@link #ROLLING_MAX_LEVEL} the window-far is
     * {@code committedIndex + WINDOW_CELLS} ({@link #windowFar} — the slide, §3.1), and when the L0 window-far
     * clamps at a non-final skeleton's tail, a synchronous 1-hop suffix search extends it toward the L1
     * hand-down ({@link #maybeExtendL0} — the extension, §4; sync per D6/INV-6, tick-thread-confined).
     * {@code exhausted} is retained verbatim as the degraded-mode safety net (§3.1/D7): while extension
     * succeeds it is structurally unreachable at L0 (INV-4).
     *
     * @param driverWindowStart the driver's wiggle-gated window-start cursor, bounding the splice head-drop
     *        ({@code drop = min(committedIndex, driverWindowStart)} — §4.2/D3: an occupancy-only signal never
     *        forces a deliberately-deferred driver commit forward); pass {@code 0} to never head-drop
     */
    public Verdict onBotMoved(BlockPos botFloor, boolean onRoute, int driverWindowStart) {
        lastExtendShift = 0;
        if (failed) {
            return Verdict.UNCHANGED;
        }
        final int bx = botFloor.getX(), by = botFloor.getY() + 1, bz = botFloor.getZ(); // the cell the body is in
        int exited = -1; // coarsest exited level (top-down scan ⇒ first match is the coarsest)
        boolean exitedExhausted = false; // the exit cause at `exited`: true = window exhausted (committed>=far),
                                         // false = deviated (off-window AND off-plan) — for the re-derive log demux
        boolean rollingAdvanced = false; // any L0/L1 committed advance this settle (the §3.2 extension cadence)
        final int fineBefore = levels[0].committedIndex;
        final int fineFar = windowFar(0, levels[0]);
        advanceFine(bx, by, bz);
        for (int L = topLevel; L >= 0; L--) {
            final LevelPlan lp = levels[L];
            final RegionPathPlan sk = lp.skeleton;
            final int committedBefore = L == 0 ? fineBefore : lp.committedIndex;
            if (L > 0) {
                advanceFromBelow(L);
            }
            final int far = L == 0 ? fineFar : windowFar(L, lp);
            final int brx = RegionAddress.regionX(bx, L);
            final int bry = RegionAddress.regionY(by, L, minY);
            final int brz = RegionAddress.regionZ(bz, L);
            // Advance committedIndex to the NEAREST not-yet-committed window cell the bot OCCUPIES (forward-
            // only over [committedIndex..far], so a transient dip back never retreats it — region-tier commit
            // hysteresis), and note whether the bot is anywhere in the committed window at all.
            //
            // NEAREST-FIRST, not furthest-first (the s54 per-tick replan livelock, both halves): commit is
            // PROGRESS, and progress accrues INCREMENTALLY as the bot walks the skeleton — each new step it
            // enters is matched and committed in turn. A skeleton may legitimately contain the SAME matching
            // identity at two indices: at L0 (advanceFine) the same (region, fragment) under two ENTRY
            // kinds (the region A*
            // node key is (fragment, entry) — an interior start plus a portal re-entry, the cliff-detour
            // shape), at any level the same region via two fragments (the two-pocket cliff region), and at
            // coarse levels any region revisit (the scan there is region-only). Matching the FURTHEST copy
            // teleports the commit across a loop the bot never walked: a fresh skeleton whose window-far step
            // revisits the start identity instantly reads committed>=far, fires `exhausted`, and re-derives an
            // IDENTICAL skeleton (same inputs) as a new object — which the driver swaps in every tick, forever.
            // Nearest-first is byte-identical for a unique match (the overwhelmingly common case), and real
            // progress is never lost: by the time the bot genuinely reaches a revisit copy, committedIndex has
            // already advanced past the earlier copy step-by-step, so the far copy is the nearest match then.
            //
            // LEVEL 0 was matched above, by (region, fragment) in each step's own numbers (RouteMaps): a region-only
            // match is not occupancy (bot in the bottom pocket, step through the top pocket). A tunnel is in no
            // fragment, so the position holds there until the bot steps out of it.
            //
            // COARSE levels (L >= 1) stay region-only deliberately: resolving which COARSE fragment a bot
            // inside a multi-fragment coarse cell occupies needs the cost-field labels (there is no backing
            // section to flood at coarse scale — see RegionGrid.startFragmentByFlood's level-0-only contract);
            // a per-approach coarse identity is an open item documented in HANDOFF. Nearest-first alone
            // already removes the coarse false-far-commit.
            boolean inWindow = L == 0 && inFineWindow(bx, by, bz, far);
            for (int i = lp.committedIndex; L > 0 && i <= far; i++) {
                if (sk.rx(i) == brx && sk.ry(i) == bry && sk.rz(i) == brz) {
                    inWindow = true;
                    lp.committedIndex = i;
                    break;
                }
            }
            // Exit this level when EITHER the bot committed to its far cell (window exhausted — needs sliding,
            // unless that cell is the true goal end) OR the bot is genuinely OFF the route: outside the window
            // AND not on its active block plan (onRoute — the plan vouches for intentional off-window steps
            // like a cliff-edge fall-lineup; see the method javadoc). Re-plan the suffix at/below the coarsest
            // exited level.
            //
            // RESIDUAL RE-DERIVE-PROGRESS HAZARD: when `exhausted` (or `deviated`) fires from a state whose
            // planning inputs are UNCHANGED, rederiveWithTubeEscalation returns an identical-content skeleton
            // as a NEW object; the driver then swaps it in, resets its block window, and the follower rebuilds
            // its phase plan from scratch — a full progress reset. Any trigger that can fire again from the
            // identical state therefore livelocks at one re-derive per tick. The fragment-gated advance above
            // removes the known false trigger; the invariant to preserve is that exhausted/deviated imply real
            // bot progress or displacement, never a matcher artifact. (Do NOT paper over a recurrence with a
            // "skip swap if content identical" mask — that hides the broken trigger instead of fixing it.)
            if (L <= ROLLING_MAX_LEVEL && lp.committedIndex > committedBefore) {
                rollingAdvanced = true; // the slide happened at this level — new extension input (§3.1/§3.2)
            }
            final boolean reachedEnd = sk.reachedGoalRegion() && far == sk.size() - 1;
            final boolean exhausted = !reachedEnd && lp.committedIndex >= far;
            // Standing at a step's aim is on the route, even one block short of that step's region.
            final boolean deviated = !inWindow && !onRoute && botFloor.asLong() != reachedFrom;
            // REVEAL: a step this plan priced with the optimistic unbuilt model has since been BUILT, so the
            // assumption it rests on is now checkable — re-derive against what we actually know. Gated on the
            // level's cursor having advanced THIS tick (a region crossing): crossing is what loads chunks, and
            // a chunk load is what produces a NavGrid build, so a crossing is the natural evaluation point and
            // it ties re-planning to real bot progress rather than a clock. KNOWN RESIDUAL: builds are
            // throttled (pathing.chunkBuildsPerTick), so a build completing mid-drain waits for the NEXT
            // crossing. Loads happen a full render distance ahead of the bot — far beyond the window's reach —
            // so the lag should be invisible; if it is not, evaluate on queue-drain as well (a state change,
            // not a timer).
            final boolean revealed = lp.committedIndex > committedBefore && anyRevealed(L, lp);
            if (revealed && Debug.ENABLED) {
                OrebitCommon.LOGGER.info(
                        "[Orebit] REVEALED unbuilt->built on L{} skeleton (committed {}->{}) — re-deriving",
                        L, committedBefore, lp.committedIndex);
            }
            if (exited == -1 && (exhausted || deviated || revealed)) {
                exited = L;
                exitedExhausted = exhausted; // exhausted takes precedence in the demux; else it was a deviation
                if (L == 0 && exhausted) {
                    // §9 telemetry: the rolling safety net fired — under a slid L0 window this is only
                    // reachable when extension has failed/no-op'd and the bot physically occupied the tail
                    // (the §7 degraded interim). Must stay 0 on the healthy battery.
                    exhaustedFires++;
                }
            }
        }
        if (rollingAdvanced) {
            // §3.2 cadence: a rolling-cursor advance is new extension input (the L1 hand-down slid / the L0
            // window base moved) — re-arm the one-attempt latch and clear the §7 degraded interim so the
            // next pass may retry with the changed inputs. No timer, event-driven only.
            l0ExtAttempted = false;
            levels[0].degraded = false;
        }
        if (exited == -1 && fineRoutePassed(bx, by, bz) && rederiveSuffix(0, botFloor) < 0) { // no route: keep the old
            logRederive("fine-route-passed", 0, false, onRoute, Verdict.SWAPPED, botFloor);
            return Verdict.SWAPPED;
        }
        if (exited == -1) {
            // Still within every window. The one rolling addition (§3.2): if the L0 window-far now clamps at
            // a non-final tail, splice a suffix extension so INV-4 holds again; otherwise byte-identical to
            // today's "PathPlan slides its block window over the unchanged L0".
            return maybeExtendL0(driverWindowStart);
        }

        // The top exited → recompute the cap-safe top level (collapse as the goal nears / slide for a far goal,
        // §7) and, if it changed, rebuild the whole stack from here.
        if (exited == topLevel) {
            final int newTop = capSafeTop(botFloor);
            if (newTop != topLevel) {
                final RegionPathPlan beforeL0 = levels[0].skeleton;
                rebuild(botFloor);
                final Verdict v = (failed || levels[0].skeleton != beforeL0)
                        ? Verdict.SWAPPED : Verdict.UNCHANGED;
                logRederive("top-collapse", exited, exitedExhausted, onRoute, v, botFloor);
                return v;
            }
        }
        // Re-plan the suffix exited..0 (levels above are untouched — their windows still contain the bot). A
        // tube-confined failure below the top escalates with realized blame (a genuine deviation that still
        // replans cleanly blames nothing).
        final RegionPathPlan beforeL0 = levels[0].skeleton;
        if (!rederiveWithTubeEscalation(exited, botFloor)) {
            // §3a: a FLOOD (not a genuine no-route) means the search area outgrew this top — widen the lens with
            // a full flood-aware rebuild (which escalates topLevel) before reporting FAILED.
            if (RegionPathfinder.lastWasFlood()) {
                rebuild(botFloor);
                final Verdict v = (failed || levels[0].skeleton != beforeL0)
                        ? Verdict.SWAPPED : Verdict.UNCHANGED;
                logRederive("flood-widen", exited, exitedExhausted, onRoute, v, botFloor);
                return v;
            }
            failed = true;
            logFailPostMortem(botFloor);
            logRederive("failed", exited, exitedExhausted, onRoute, Verdict.SWAPPED, botFloor);
            return Verdict.SWAPPED; // l0Skeleton() now null → the driver reports FAILED
        }
        final Verdict v = levels[0].skeleton != beforeL0 ? Verdict.SWAPPED : Verdict.UNCHANGED;
        logRederive("suffix-rederive", exited, exitedExhausted, onRoute, v, botFloor);
        return v;
    }

    /**
     * Cold diagnostic (Debug-gated): name the distinct region re-derive cause instead of collapsing all four
     * into one {@code SWAPPED}. {@code cause} = the terminal outcome (top-collapse / flood-widen / failed /
     * suffix-rederive); {@code exited} = the coarsest level that exited its window; {@code exhausted} = whether
     * that exit was a window exhaustion ({@code committed>=far}) vs a deviation ({@code off-window && off-plan});
     * {@code onRoute} = whether the bot still vouched as on its block plan (a re-derive while onRoute==true and
     * verdict==SWAPPED is the "discarded a valid, in-progress plan" pathology — the ocean-swim flap). Only the
     * SWAPPED path actually discards the block plan; UNCHANGED is logged too so a benign no-op re-derive is
     * distinguishable from a churning one. Bounded by the re-derive rate (the thing under investigation).
     */
    private void logRederive(String cause, int exited, boolean exhausted, boolean onRoute,
                             Verdict verdict, BlockPos botFloor) {
        if (!Debug.ENABLED) {
            return;
        }
        OrebitCommon.LOGGER.info(
                "[Orebit] region re-derive: cause={} exitedLevel=L{} exit={} onRoute={} verdict={} bot=({},{},{})",
                cause, exited, exhausted ? "exhausted" : "deviated", onRoute, verdict,
                botFloor.getX(), botFloor.getY(), botFloor.getZ());
    }

    // ---------------------------------------------------------------------------------------------------
    // The bot's position on the route
    // ---------------------------------------------------------------------------------------------------

    /** The window moved: map the steps it now shows. */
    private void mapWindow() {
        maps.show(levels[0].skeleton, levels[0].committedIndex, windowFar(0, levels[0]), grid);
    }

    /** Move the position on the L0 route to the first step at or past it whose fragment holds the bot. In none of them
     *  (a tunnel, a fragment off the route) it stays put. */
    private void advanceFine(int bx, int by, int bz) {
        final LevelPlan lp = levels[0];
        final RegionPathPlan sk = lp.skeleton;
        final int far = windowFar(0, lp);
        for (int i = lp.committedIndex; i <= far; i++) {
            if (inRegion(sk, i, bx, by, bz) && maps.at(sk, i, bx, by - minY, bz) == RouteMaps.THIS) {
                if (i > lp.committedIndex) {
                    lp.committedIndex = i;
                    mapWindow();
                }
                return;
            }
        }
    }

    /**
     * The block tier stands where it aimed in step {@code i}, which counts as having reached it: the end of a tunnel is
     * in no fragment, and an aim just over a border is reached from this side of it.
     */
    public void reachedFine(int i, BlockPos botFloor) {
        final LevelPlan lp = levels[0];
        if (failed || i <= lp.committedIndex || i >= lp.skeleton.size()) {
            return;
        }
        lp.committedIndex = i;
        mapWindow();
        lp.degraded = false;
        l0ExtAttempted = false; // the position moved: the route may be extended again
        reachedFrom = botFloor.asLong();
    }

    /** Level {@code L}'s position follows from the L0 one: the first step at or past it whose region holds that step. */
    private void advanceFromBelow(int L) {
        final RegionPathPlan fine = levels[0].skeleton;
        final int at = levels[0].committedIndex;
        int x = fine.rx(at), y = fine.ry(at), z = fine.rz(at);
        for (int k = 0; k < L; k++) {
            x = RegionAddress.parentRX(x);
            y = RegionAddress.parentRY(y, k);
            z = RegionAddress.parentRZ(z);
        }
        final LevelPlan lp = levels[L];
        final int far = windowFar(L, lp);
        for (int i = lp.committedIndex; i <= far; i++) {
            if (lp.skeleton.rx(i) == x && lp.skeleton.ry(i) == y && lp.skeleton.rz(i) == z) {
                lp.committedIndex = i;
                return;
            }
        }
    }

    /** False when the bot is provably in no step of the L0 window: outside their regions, or in one of them but in a
     *  fragment that is not on the route. A tunnel is in no fragment, which proves nothing. */
    private boolean inFineWindow(int bx, int by, int bz, int far) {
        final RegionPathPlan sk = levels[0].skeleton;
        for (int i = levels[0].committedIndex; i <= far; i++) {
            if (inRegion(sk, i, bx, by, bz) && (maps.at(sk, i, bx, by - minY, bz) != RouteMaps.OTHER
                    || sk.fragmentId(i) >= RegionFragments.MAX_FRAGMENTS)) { // the goal itself: no fragment to be in
                return true;
            }
        }
        return false;
    }

    private boolean inRegion(RegionPathPlan sk, int i, int bx, int by, int bz) {
        return sk.rx(i) == RegionAddress.regionX(bx, 0) && sk.ry(i) == RegionAddress.regionY(by, 0, minY)
                && sk.rz(i) == RegionAddress.regionZ(bz, 0);
    }

    /**
     * Whether the bot, off the L0 route, stands in a later L1 step than the one its window ends in: following it only
     * leads back. Both are judged by (region, fragment), and what cannot be proven is not passed. The L1 position moves
     * along with it. Asked once per region the bot enters and per position, the only things that can change the answer.
     */
    private boolean fineRoutePassed(int bx, int by, int bz) {
        final RegionPathPlan sk = levels[0].skeleton;
        final int tail = windowFar(0, levels[0]);
        if (topLevel < 1 || !sk.isFragmentModel() || (tail == sk.size() - 1 && sk.reachedGoalRegion())) {
            return false;
        }
        final long region = RegionAddress.packLevelKey(RegionAddress.regionX(bx, 0), RegionAddress.regionY(by, 0, minY),
                RegionAddress.regionZ(bz, 0));
        final LevelPlan up = levels[1];
        if (region == passedRegion && up.committedIndex == passedAt && levels[0].committedIndex == passedFine) {
            return false;
        }
        passedRegion = region;
        passedAt = up.committedIndex;
        passedFine = levels[0].committedIndex;
        if (sk.fragmentId(tail) >= RegionFragments.MAX_FRAGMENTS) {
            return false;
        }
        final int rx = sk.rx(tail), ry = sk.ry(tail), rz = sk.rz(tail);
        final int end = lastStepIn(up.skeleton, RegionAddress.parentRX(rx), RegionAddress.parentRY(ry, 0),
                RegionAddress.parentRZ(rz), grid.parentFragment(0, rx, ry, rz, sk.fragmentId(tail)));
        final int far = windowFar(1, up);
        if (end < 0 || end >= far) {
            return false;
        }
        final int ux = RegionAddress.regionX(bx, 1), uy = RegionAddress.regionY(by, 1, minY), uz = RegionAddress.regionZ(bz, 1);
        final int frag = grid.containedFragment(1, ux, uy, uz, bx, by, bz);
        for (int i = end + 1; frag >= 0 && i <= far; i++) {
            if (up.skeleton.rx(i) == ux && up.skeleton.ry(i) == uy && up.skeleton.rz(i) == uz
                    && up.skeleton.fragmentId(i) == frag) {
                up.committedIndex = Math.max(up.committedIndex, i);
                return true;
            }
        }
        return false;
    }

    private static int lastStepIn(RegionPathPlan sk, int rx, int ry, int rz, int frag) {
        for (int i = frag < 0 ? -1 : sk.size() - 1; i >= 0; i--) {
            if (sk.rx(i) == rx && sk.ry(i) == ry && sk.rz(i) == rz && sk.fragmentId(i) == frag) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The L0 <b>extension pass</b> (DESIGN-rolling-skeleton.md §3.2, §4, §13 increment A), run only when the
     * bot is inside every level's window: when a NON-FINAL L0 skeleton's window-far clamps at its tail
     * ({@code committedIndex + WINDOW_CELLS > size-1}), run a synchronous 1-hop suffix search from the
     * existing tail's portal cell (NEVER the bot — INV-1, the flip-flop lesson) toward the L1 hand-down under
     * the slid window, tube-confined to L1's current skeleton (§4.1 — verbatim {@code planWithin} with the
     * tail as from-cell), and SPLICE {@code old[drop..] ++ suffix[1..]} ({@link RegionPathPlan#splice}),
     * shifting the L0 cursor by {@code drop} (§4.2). The prefix is never re-derived.
     *
     * <p><b>Increment-A interim on failure (§7/INV-5/D8):</b> a {@code null}/mismatched suffix degrades
     * IMMEDIATELY to today's behavior — the window clamps at the tail; the retained exhausted-on-occupancy
     * test plus the existing repair own recovery. No blame, no escalation, no new failure state (extension
     * tube-null escalation is increment C). A zero-length suffix (the tail already AT the hand-down node —
     * the parent's own window is clamped at ITS tail) is a documented no-op, not a failure: L1 extension is
     * increment B. Not attempted at {@code topLevel == 0} (top-level extension toward the real goal is
     * increment B) — those stacks keep today's machinery whole.
     */
    private Verdict maybeExtendL0(int driverWindowStart) {
        if (topLevel < 1) {
            return Verdict.UNCHANGED; // §13-A scope: no L1 parent — top-level extension is increment B
        }
        final LevelPlan lp = levels[0];
        final RegionPathPlan sk = lp.skeleton;
        if (sk == null || sk.isEmpty() || sk.reachedGoalRegion()) {
            return Verdict.UNCHANGED; // INV-7: a final skeleton never extends (endgame rides to COMPLETE)
        }
        if (lp.committedIndex + WINDOW_CELLS <= sk.size() - 1) {
            return Verdict.UNCHANGED; // window-far not clamped — INV-4 already holds, nothing to do
        }
        if (l0ExtAttempted) {
            return Verdict.UNCHANGED; // one attempt per rolling-cursor advance (§3.2 — no per-settle re-search)
        }
        l0ExtAttempted = true;
        final int tail = sk.size() - 1;
        // The tail is a REAL step by R40 (corner-crossing §4.5.1): reconstructFragments trims a
        // partial-best corner tail at the source and splice asserts its join/tail, so the join test below
        // never compares against the CORNER id (the "permanent degraded" trap R37 describes).
        BlockPos from = sk.portalCell(tail); // the tail's real on-face cell — anchors the search AT the tail node
        if (from == null) {
            from = sk.centerOf(tail); // NO_PORTAL tail (§4.1 — start step / center-model fallback)
        }
        final RegionPathfinder.CoarseNode via = handDownNode(1, levels[1]);
        if (tailIn(sk, via)) {
            return Verdict.UNCHANGED; // already there: the parent has to move on first
        }
        final BlockPos subGoal = handDown(1, levels[1]); // the SLID parent hand-down (§3.1 — recomputed live)
        final RegionPathfinder.RegionTube tube =
                new RegionPathfinder.RegionTube(levels[1].skeleton, 1, 0, TUBE_MARGIN);
        final RegionPathPlan suffix = RegionPathfinder.planWithin(0, grid, minY, from, subGoal, goal, caps,
                blacklists[0], mine, tube, via);
        if (suffix == null || suffix.isEmpty()
                || suffix.rx(0) != sk.rx(tail) || suffix.ry(0) != sk.ry(tail)
                || suffix.rz(0) != sk.rz(tail) || suffix.fragmentId(0) != sk.fragmentId(tail)) {
            // §7/D8 increment-A interim: degrade immediately — today's machinery (exhausted-on-occupancy +
            // repair) owns recovery. A start-anchor mismatch (the search resolved a node other than the tail)
            // is treated the same conservative way rather than splicing a guessed join.
            lp.degraded = true;
            degradedSettles++;
            if (Debug.ENABLED) {
                OrebitCommon.LOGGER.info("[Orebit] L0 extension DEGRADED (suffix {}), window clamps at tail "
                        + "(size {}, committed {})", suffix == null ? "null" : "mismatched",
                        sk.size(), lp.committedIndex);
            }
            return Verdict.UNCHANGED;
        }
        if (suffix.size() <= 1) {
            // Zero-length (§4.1 degenerate): the tail is already AT the hand-down node — the parent's window
            // is clamped at ITS tail (increment B extends L1). Expected near L1 segment ends; exempted from
            // INV-4 via l0RollingExempt(). Not a failure, not degraded.
            return Verdict.UNCHANGED;
        }
        final int drop = Math.min(lp.committedIndex, Math.max(0, driverWindowStart)); // §4.2/D3 head-drop bound
        final int oldSize = sk.size();
        lp.skeleton = RegionPathPlan.splice(sk, drop, suffix);
        snapshotOptimism(0, lp); // the splice RENUMBERS every step — re-cut, never shift, the unbuilt marks
        lp.committedIndex -= drop; // shift, never reset (INV-1)
        maps.drop(drop);
        mapWindow();
        lp.degraded = false;
        lastExtendShift = drop;
        if (Debug.ENABLED) {
            OrebitCommon.LOGGER.info("[Orebit] L0 skeleton EXTENDED +{} hops, head-dropped {} ({} -> {} steps)",
                    suffix.size() - 1, drop, oldSize, lp.skeleton.size());
        }
        return Verdict.EXTENDED;
    }

    /**
     * Online repair (HPA-CASCADE.md §6): the block tier proved the level-0 crossing {@code l0FromKey →
     * l0ToKey} unrealizable for these caps. Blacklist it and re-plan L0 within the current L1 window; if L0
     * still can't route (a tube-confined {@code null}), escalate via {@link #rederiveWithTubeEscalation} —
     * blame the first parent-window hop the failed refinement did not touch and re-plan the parent, recursing
     * upward until a level finds a way around. Returns {@code true} iff a route remains ({@link #l0Skeleton()}
     * non-null); {@code false} ⇒ escalation exhausted (honest give-up). The keys come from
     * {@link RegionPathfinder#fragmentNodeKey}.
     *
     * <p>This 3-arg form is the sync/test convention: {@code botFloor} IS the failing search's start floor
     * (a synchronous search runs from the bot's live cell). The live driver's async path uses the 4-arg
     * form with the snapshotted search start ({@code PathPlan.blockedStartFloor}).
     */
    public boolean onBlocked(long l0FromKey, long l0ToKey, BlockPos botFloor) {
        return onBlocked(l0FromKey, l0ToKey, botFloor, botFloor);
    }

    /**
     * As {@link #onBlocked(long, long, BlockPos)}, additionally carrying the failing search's START floor
     * cell ({@code searchStartFloor} — the sync {@code findPath} from-floor / the async
     * {@code SearchRequest} start, snapshotted by {@code PathPlan.resultStatus}; may differ from the live
     * {@code botFloor}, which stays the re-plan origin). It scopes the #5 record decision — see the
     * start-region rule in the body.
     */
    public boolean onBlocked(long l0FromKey, long l0ToKey, BlockPos botFloor, BlockPos searchStartFloor) {
        if (failed) {
            return false;
        }
        blacklists[0].add(l0FromKey, l0ToKey);
        // #5: remember the dead crossing under the EFFECTIVE sig of the searches that proved it (the plan's
        // per-replan caps+inventory, captured at construction — see the capsSig field note). Null-inv plans
        // never record (§3.3); their per-plan blacklist above still applies within this navigation.
        //
        // START-REGION JOURNEY SCOPING (component-scoped proof): a blame whose FROM region is the failing
        // search's OWN start region is only proven for the caps-connected component the bot stands in — the
        // optimistic fragment can span pockets the caps disconnect (the ravine problem: a bot on the ravine
        // floor proves "this component can't exit toward X", which says nothing about the same fragment's
        // rim component). Such rows stay journey-scoped: the per-plan blacklists[0].add above (already
        // per-goal) applies, but they must NOT become world knowledge — no crossingMemory.record, and no
        // roll-up fold (an unrecorded row can't complete a parent kill-set). Deeper hops (FROM != start
        // region) were reached by actually crossing INTO that region, so their proof is component-anchored
        // by the route itself and records as before. blameTubeConfined's PROV_ESCALATION parent rows are
        // already session-only (persistence-filtered) — see its javadoc.
        final boolean startScoped = searchStartFloor != null
                && RegionAddress.unpackRX(l0FromKey) == RegionAddress.regionX(searchStartFloor.getX(), 0)
                && RegionAddress.unpackRY(l0FromKey) == RegionAddress.regionY(searchStartFloor.getY() + 1, 0, minY)
                && RegionAddress.unpackRZ(l0FromKey) == RegionAddress.regionZ(searchStartFloor.getZ(), 0);
        // VIRTUAL-GOAL JOURNEY SCOPING: a blame whose TO node is the virtual goal V (fragment bits 49..54 of
        // the key == RegionPathfinder.VIRTUAL_GOAL_FRAG — the same read describeFragKey uses) is likewise
        // journey-scoped, for two principled reasons. (1) No realized-evidence backing: PathPlan.blameHop
        // treats an (approach → V) hop as unrealized BY DEFINITION on a BLOCKED result — reaching V IS
        // reaching the goal cell, which would have been a FOUND — so it is the ONLY blame class condemned
        // without the realized-crossing evidence every other hop is judged against, and it never meets the
        // proof standard that justifies a durable row. (2) No goal-cell identity in the key: V's TO key is
        // (goalRegion, VIRTUAL_GOAL_FRAG) — it does not encode which goal CELL the plan was aiming at, so two
        // different goals in the same region SHARE the key, and a persisted V-row proven against goal A would
        // structurally poison goal B's approaches forever. The per-plan blacklists[0].add above (already
        // per-goal by construction) is the correct scope: this navigation still reroutes to another approach.
        // Legacy files written before this rule may still carry V-rows; CostPyramidCodec.decode filters them.
        final boolean virtualGoalHop = RegionPathfinder.isVirtualGoal((int) ((l0ToKey >>> 49) & 0x3F));
        // Corner-crossing §4.6/§5.1: a DIAGONAL row (the from/to regions differ on ≥2 axes — the shape
        // PathPlan.blockedHop's corner-run collapse emits) is a refuted optimistic corner. NEAR vs FAR is
        // §5.1's refutation split: NEAR (= startScoped) rows stay journey-scoped, so R30's un-merge has
        // nothing durable to consume (§4.6a — the ordinary HPA relationship, not a defect).
        final int cornerAxes = (RegionAddress.unpackRX(l0FromKey) != RegionAddress.unpackRX(l0ToKey) ? 1 : 0)
                + (RegionAddress.unpackRY(l0FromKey) != RegionAddress.unpackRY(l0ToKey) ? 1 : 0)
                + (RegionAddress.unpackRZ(l0FromKey) != RegionAddress.unpackRZ(l0ToKey) ? 1 : 0);
        final boolean cornerHop = cornerAxes >= 2;
        // COLD diagnostic (one line per BLOCKED result): the #5 record decision with the exact guard inputs,
        // so a repeated-blame oracle anomaly is attributable to record-time scoping vs persistence loss.
        com.orebit.mod.OrebitCommon.LOGGER.info(
                "[Orebit] #5 record-decision hop={}->{} startScoped={} vGoal={} corner={} recorded={} searchStartFloor={}",
                RegionPathfinder.describeFragKey(l0FromKey), RegionPathfinder.describeFragKey(l0ToKey),
                startScoped, virtualGoalHop, cornerHop ? (startScoped ? "NEAR" : "FAR") : "no",
                recordToMemory && !startScoped && !virtualGoalHop, searchStartFloor);
        if (recordToMemory && !startScoped && !virtualGoalHop) {
            crossingMemory.record(0, l0FromKey, l0ToKey, capsSig,
                    RegionCrossingMemory.PROV_PROOF, BotCaps::sigDominates);
            // Phase-2b roll-up fold (§4b): this proof may have completed its PARENT crossing's kill-set —
            // if every constituent child crossing is now proven dead at a sig dominating this plan's, record
            // a PROV_ROLLED_UP row at the parent level and recurse upward. Cold (a few per goal), tick-
            // confined, read-only on the pyramid. Deliberately NOT invoked from blameTubeConfined:
            // PROV_ESCALATION rows are inference, not proof — they neither trigger nor count in a fold.
            // (A diagonal corner row is a safe no-op here: InvalidationRollup.faceOf returns −1 for a
            // non-face-adjacent pair and the fold bails — §4.6.)
            InvalidationRollup.foldFrom(grid.pyramid(), crossingMemory, 0, l0FromKey, l0ToKey, capsSig,
                    BotCaps::sigDominates);
            if (cornerHop) {
                // R30 (corner-crossing §4.10): the corner that justified fusing two coarse children is now
                // durably refuted — RE-MERGE the shared ancestor chain so the parent fragment splits
                // (coarse levels are corrected STRUCTURALLY; diagonal rows never roll up as blame), and
                // evict every L1+ invalidation row touching either endpoint (the split renumbers coarse
                // fragment ids; the L0 rows — including the one just recorded, which gates re-emission —
                // survive). Tick-thread direct is safe: the region tier is tick-confined and planner-pool
                // workers read only RegionCostField's bakeSlabs copies, never live records (I5, resolved
                // 2026-08-28). The mechanics live beside the block-change flush's twin machinery.
                com.orebit.mod.worldmodel.hpa.HpaMaintenance.onCornerRefuted(grid,
                        RegionAddress.unpackRX(l0FromKey), RegionAddress.unpackRY(l0FromKey),
                        RegionAddress.unpackRZ(l0FromKey),
                        RegionAddress.unpackRX(l0ToKey), RegionAddress.unpackRY(l0ToKey),
                        RegionAddress.unpackRZ(l0ToKey));
            }
        }
        // Re-plan L0 within the current L1 window; a tube-confined failure (the obstacle is bigger than the
        // corridor at some level) escalates with REALIZED blame — the first parent-window hop the failed
        // refinement did not touch — recursing upward until a level reroutes. When the tubed failure sits AT
        // the committed hop (the cliff case), realized blame degenerates to the old committed-hop blame, so
        // convergence is preserved.
        if (rederiveWithTubeEscalation(0, botFloor)) {
            return true;
        }
        // §3a: escalation is exhausted (an untubed top drain, a blame bail, or the backstop). If the last
        // re-plan FLOODED (an area problem, not a proven dead hop), widen the lens with a flood-aware rebuild
        // (escalates topLevel) before the honest give-up.
        if (RegionPathfinder.lastWasFlood()) {
            rebuild(botFloor);
            return !failed;
        }
        failed = true;
        logFailPostMortem(botFloor);
        return false;
    }

    // ---------------------------------------------------------------------------------------------------
    // Building / re-planning the stack
    // ---------------------------------------------------------------------------------------------------

    /**
     * Full top-down descent from {@code botFloor} (HPA-CASCADE.md §3); sets {@link #failed} on a no-route.
     *
     * <p><b>§3a flood escalation (NOTES-region-findings.md §3).</b> The cap-safe top level is only
     * "cap-safe" for a DIRECT route; a real route that must detour away-then-back (a wide obstacle, or the old
     * free-void) can still blow the search area past {@link RegionPathfinder#maxChebAtLevel} at that level. When a
     * per-level search aborts on the flood guard ({@link RegionPathfinder#lastWasFlood()}), we <b>widen the
     * lens</b> — restart one level coarser (blacklisting NOTHING; the flood is an area problem, not a bad hop) —
     * up to {@link RegionAddress#MAX_COARSE_LEVEL}. Iterative +1: the guard trips EARLY (first out-of-box pop, not
     * the expansion backstop), so a failed attempt is cheap, and each coarser level both halves the span and
     * enlarges the cap-safe radius, so it converges in a couple of steps at most. A flood still present at the
     * coarsest level, or a genuine heap-drain no-route, is an honest FAIL. A TUBED {@code null} never reaches
     * this decision — it is intercepted by the §3b escalation inside {@link #rederiveWithTubeEscalation}; only
     * the untubed top produces the honest-fail drain (the flood guard is active there, so its {@code null} is a
     * real drain or a flood, never a corridor artifact).
     */
    private void rebuild(BlockPos botFloor) {
        this.failed = false;
        int top = capSafeTop(botFloor);
        while (true) {
            this.topLevel = top;
            if (rederiveWithTubeEscalation(top, botFloor)) {
                return; // routed
            }
            if (RegionPathfinder.lastWasFlood() && top < RegionAddress.MAX_COARSE_LEVEL) {
                top++;   // §3a widen the lens (restart coarser, blacklist nothing)
                continue;
            }
            this.failed = true; // untubed top drain, flooded even at the coarsest, or the escalation backstop — honest FAIL
            logFailPostMortem(botFloor);
            return;
        }
    }

    /**
     * FAIL post-mortem (diagnostic 3): every path that sets {@link #failed} logs a cold re-derivation of the
     * terminal drained search's START-node candidate edges — the level it failed at
     * ({@link #lastFailedLevel}), the {@code (region, fragment)} its start anchored to (the same
     * nearest-centroid/flood resolution {@code RegionPathfinder.startFragment} gave the search), and each
     * candidate edge's disposition under the relax loop's own predicates (blacklisted / caps-gated /
     * no-footprint-overlap / solid-neighbor / tube-rejected / OK-but-unexpanded) — see
     * {@link RegionPathfinder#describeStartEdges}. Rare + meaningful ⇒ deliberately UNGATED (the
     * {@code logRepair} idiom); never throws into the failure path.
     */
    private void logFailPostMortem(BlockPos botFloor) {
        try {
            final int L = (lastFailedLevel >= 0 && lastFailedLevel <= RegionAddress.MAX_COARSE_LEVEL)
                    ? lastFailedLevel : topLevel;
            // The terminal search's corridor: every sub-top level runs tubed to the level-above skeleton
            // (rederiveSuffix); the top runs untubed. Reconstructed identically for the re-derivation.
            final RegionPathfinder.RegionTube tube =
                    (L < topLevel && levels[L + 1].skeleton != null)
                            ? new RegionPathfinder.RegionTube(levels[L + 1].skeleton, L + 1, L, TUBE_MARGIN)
                            : null;
            OrebitCommon.LOGGER.info("[Orebit] region FAIL post-mortem L{} {}", L,
                    RegionPathfinder.describeStartEdges(L, grid, minY, botFloor.above(),
                            caps.canBreak(), caps.canPlace(), blacklists[L], tube));
        } catch (Throwable ignored) {
            // diagnostics must never break the failure path
        }
    }

    /**
     * Re-plan levels {@code fromLevel … 0} from the bot toward the chained window sub-goals (HPA-CASCADE.md §5):
     * the top of the suffix aims at the level-above's current window-far cell (or the real goal at the top
     * level); each lower level aims at the cell just re-planned above it. Levels above {@code fromLevel} are
     * untouched. Returns {@code -1} on success; on a {@code null} at some level, that failing LEVEL (without
     * partial mutation beyond the levels it replaced) — the caller escalates.
     * {@link RegionPathfinder#lastWasFlood()} / {@link RegionPathfinder#lastWasTubeConfined()} describe the
     * LAST {@code planWithin} call, which is exactly the failing one (the descent stops there).
     */
    private int rederiveSuffix(int fromLevel, BlockPos botFloor) {
        final BlockPos botCell = botFloor.above();
        BlockPos subGoal = (fromLevel >= topLevel) ? goal : handDown(fromLevel + 1, levels[fromLevel + 1]);
        RegionPathfinder.CoarseNode via =
                (fromLevel >= topLevel) ? null : handDownNode(fromLevel + 1, levels[fromLevel + 1]);
        for (int L = fromLevel; L >= 0; L--) {
            RegionPathfinder.RegionTube tube = (L < topLevel)
                    ? new RegionPathfinder.RegionTube(levels[L + 1].skeleton, L + 1, L, TUBE_MARGIN)
                    : null;
            RegionPathPlan skel = RegionPathfinder.planWithin(L, grid, minY, botCell, subGoal, goal, caps,
                    blacklists[L], mine, tube, via);
            if (skel == null) {
                return L;
            }
            levels[L].skeleton = skel;
            snapshotOptimism(L, levels[L]);
            levels[L].committedIndex = 0;
            levels[L].degraded = false; // a fresh skeleton clears the §7 degraded interim (rolling, §7)
            if (L == 0) {
                maps.clear();
                mapWindow();
                l0ExtAttempted = false; // fresh L0 — re-arm the extension latch (§3.2 cadence)
            }
            subGoal = handDown(L, levels[L]);
            via = handDownNode(L, levels[L]);
        }
        return -1;
    }

    /**
     * Re-plan the suffix {@code fromLevel…0}, ESCALATING a tube-confined failure instead of mistaking it for a
     * no-route: when a level's refinement returns {@code null} inside its §3b corridor
     * ({@link RegionPathfinder#lastWasTubeConfined()}), the corridor — not the world — is at fault, so blame
     * the first parent-window hop the failed search did not touch ({@link #blameTubeConfined}) and re-derive
     * from the PARENT level, recursing upward as needed. Returns {@code true} iff a level-0 route was
     * produced; {@code false} only on an UNTUBED failure (the top-level drain/flood — the honest no-route
     * signal, with {@link RegionPathfinder#lastWasFlood()} describing that last search), a blame bail (no new
     * fact to add), or the {@link #MAX_TUBE_ESCALATIONS} backstop. A tubed {@code null} therefore NEVER
     * reaches the callers' {@code failed} decision. Termination: every accepted iteration adds a crossing the
     * parent's just-planned skeleton contained (so not previously blacklisted) — the blacklist strictly grows
     * over a finite edge universe, and the cap bounds one event's tick work.
     */
    private boolean rederiveWithTubeEscalation(int fromLevel, BlockPos botFloor) {
        int from = fromLevel;
        for (int blames = 0; ; ) {
            final int failedLevel = rederiveSuffix(from, botFloor);
            if (failedLevel < 0) {
                return true;
            }
            lastFailedLevel = failedLevel; // post-mortem anchor: the terminal drained search's level
            if (!RegionPathfinder.lastWasTubeConfined() || ++blames > MAX_TUBE_ESCALATIONS) {
                return false; // untubed (top) drain/flood — the honest signal — or the backstop
            }
            if (!blameTubeConfined(failedLevel)) {
                return false; // degenerate window / already-blacklisted pick — bail, don't loop unchanged
            }
            from = failedLevel + 1; // ≤ topLevel: a tube exists only when failedLevel < topLevel
        }
    }

    /**
     * Blame a tube-confined failure of {@code childLevel}'s refinement on a PARENT-window crossing — the
     * region-tier twin of {@code PathPlan.blameHop}: the failed child search realized corridor-internal routes
     * to every parent cell it TOUCHED ({@link RegionPathfinder#lastTubeTouchedMask()}), so the first
     * parent-window hop into an UNTOUCHED cell is the crossing it could not realize. When every window cell
     * was touched, fall back to the hop INTO the window-far cell (mirrors {@code blameHop}'s endpoint
     * fallback — guarantees the blame lands on a live window hop). Touch-membership is a sufficient
     * realization signal inside a tube (see {@code RegionPathfinder.collectTubeTouchedMask}); its residual
     * imprecision only DEFERS blame (each accepted blame adds a NEW edge, so the escalation converges), which
     * is why these rows are {@link RegionCrossingMemory#PROV_ESCALATION} — kept off disk by
     * {@code CostPyramidCodec}'s persistence filter — never block-tier {@code PROV_PROOF}. Returns
     * {@code false} on a degenerate one-cell window (no onward hop to blame) or an already-blacklisted pick
     * (no NEW fact — the caller bails instead of re-planning unchanged).
     */
    private boolean blameTubeConfined(int childLevel) {
        final int parent = childLevel + 1;
        final RegionPathPlan sk = levels[parent].skeleton;
        // The parent's CURRENT window (DESIGN-rolling-skeleton.md §3.1: at a rolling level the window base is
        // the committed cursor) — with a static far, an L1 cursor past the static head would make the blame
        // walk's [committedIndex+1 .. far] range empty and the fallback blame a hop BEHIND the commit.
        final int far = windowFar(parent, levels[parent]);
        if (far == 0) {
            return false; // degenerate one-cell window — nothing to blame
        }
        final long touched = RegionPathfinder.lastTubeTouchedMask();
        int to = far; // all-touched fallback: the hop INTO the window-far cell
        for (int i = levels[parent].committedIndex + 1; i <= far; i++) {
            if ((touched & (1L << i)) == 0) {
                to = i;
                break;
            }
        }
        // CORNER-RUN COLLAPSE (corner-crossing §4.6/R17/R40 — this site joins §4.5.1's census, which the
        // design's table missed): the blamed parent hop can land on a corner chain — a corner intermediate
        // is exactly the parent cell a corner-following child route never ENTERS, so it reads untouched —
        // and a row naming (A, CORNER) would be inert (the emitter's precondition-6 probe tests only the
        // DIAGONAL (A, D) pair), making the second escalation hit the contains() bail below and give up on
        // a route with a viable parent detour. Collapse BOTH endpoints to the real steps first — the same
        // walk PathPlan.blockedHop uses, shared via RegionPathPlan.collapsedHopKeys.
        final long[] hopKeys = new long[2]; // cold path (one per escalation event) — alloc fine
        sk.collapsedHopKeys(to - 1, hopKeys);
        final long fromKey = hopKeys[0];
        final long toKey = hopKeys[1];
        if (blacklists[parent].contains(fromKey, toKey)) {
            return false; // defensive: no NEW fact to add — bail rather than loop unchanged
        }
        blacklists[parent].add(fromKey, toKey);
        if (recordToMemory) { // §3.3 — same rule as the level-0 record site in onBlocked
            // (Cross-reference: onBlocked's start-region journey scoping does NOT apply here and needs no
            // twin — these PROV_ESCALATION rows are inference, already SESSION-ONLY by construction:
            // CostPyramidCodec's persistence filter keeps them off disk, and they never trigger or count in
            // a roll-up fold. The component-scoped-proof concern is a PROV_PROOF/persistence concern.)
            crossingMemory.record(parent, fromKey, toKey, capsSig,
                    RegionCrossingMemory.PROV_ESCALATION, BotCaps::sigDominates);
        }
        return true;
    }

    /**
     * The level's window-<b>far</b> index (DESIGN-rolling-skeleton.md §3.1/D1): at ROLLING levels
     * ({@code L ≤} {@link #ROLLING_MAX_LEVEL}, §13 increment A) the window is
     * {@code [committedIndex .. committedIndex + WINDOW_CELLS]} — the committed cursor, which already advances
     * per crossing under the ratified hysteresis (INV-2), IS the window base, so the hand-down recedes ahead
     * of the bot one hop per commit instead of jumping {@code WINDOW_CELLS} hops per exhaustion. Levels above
     * the ceiling keep today's static head {@code min(WINDOW_CELLS, size-1)} until increment B generalizes
     * the pass. Clamped to the skeleton tail either way; pure int math on existing state (zero per-tick cost).
     */
    private int windowFar(int L, LevelPlan lp) {
        final int base = (L <= ROLLING_MAX_LEVEL) ? lp.committedIndex : 0;
        return Math.min(base + WINDOW_CELLS, lp.skeleton.size() - 1);
    }

    /**
     * The world sub-goal a level hands its finer neighbour: the portal cell (fallback: the center) of its
     * window-far cell ({@link #windowFar} — SLID with the committed cursor at rolling levels,
     * DESIGN-rolling-skeleton.md §3.1; the static {@link #WINDOW_CELLS}-th cell above the rolling ceiling),
     * clamped to the skeleton tail. When this level already reaches the true goal region at that far cell,
     * hand down the <b>real goal</b> instead of the coarse cell center, so the finer levels aim precisely at
     * the goal as the stack collapses (§7).
     */
    private BlockPos handDown(int L, LevelPlan lp) {
        final RegionPathPlan sk = lp.skeleton;
        final int far = handDownStep(L, lp);
        if (sk.reachedGoalRegion() && far == sk.size() - 1) {
            return goal;
        }
        BlockPos portal = sk.portalCell(far);
        return portal != null ? portal : sk.centerOf(far);
    }

    /** The skeleton step {@link #handDown} points into; {@code null} when it hands down the real goal. The point is
     *  one place in it, and may be one the bot cannot get to while it can get to others (a ladder in one half of an
     *  open region, the point in the other half). So a finer search is done anywhere in this step. */
    private RegionPathfinder.CoarseNode handDownNode(int L, LevelPlan lp) {
        final RegionPathPlan sk = lp.skeleton;
        final int far = handDownStep(L, lp);
        if ((sk.reachedGoalRegion() && far == sk.size() - 1) || !sk.isFragmentModel()) {
            return null;
        }
        return new RegionPathfinder.CoarseNode(L, sk.rx(far), sk.ry(far), sk.rz(far), sk.fragmentId(far));
    }

    private boolean tailIn(RegionPathPlan sk, RegionPathfinder.CoarseNode node) {
        final int tail = sk.size() - 1;
        return node != null && node.contains(grid, sk.rx(tail), sk.ry(tail), sk.rz(tail), sk.fragmentId(tail));
    }

    private int handDownStep(int L, LevelPlan lp) {
        final RegionPathPlan sk = lp.skeleton;
        int far = windowFar(L, lp);
        // R37/R40 (corner-crossing §4.5): windowFar is purely positional, so it CAN land on a corner-cut
        // chain step — a NO_PORTAL non-place whose centerOf is the middle of the pure-air intermediate the
        // corner exists to route around. Walk FORWARD to the next real-fragment step (that is D, ≤ 2 away;
        // R40 — a skeleton never ends on a corner step) and hand down ITS portal, which R15 stamps on the
        // corner column. The goal check runs AFTER the walk so a corner run abutting the tail still hands
        // down the REAL GOAL when this level reaches the goal region (the javadoc's own contract).
        while (far < sk.size() - 1 && RegionPathfinder.isCornerCut(sk.fragmentId(far))) {
            far++;
        }
        return far;
    }

    /** The cap-safe top level for the bot→goal span (HPA-CASCADE.md §7 collapse/slide; {@link RegionAddress#MAX_COARSE_LEVEL} ceiling). */
    private int capSafeTop(BlockPos botFloor) {
        final int srx = RegionAddress.regionX(botFloor.getX(), 0);
        final int sry = RegionAddress.regionY(botFloor.getY() + 1, 0, minY);
        final int srz = RegionAddress.regionZ(botFloor.getZ(), 0);
        final int grx = RegionAddress.regionX(goal.getX(), 0);
        final int gry = RegionAddress.regionY(goal.getY(), 0, minY);
        final int grz = RegionAddress.regionZ(goal.getZ(), 0);
        return RegionPathfinder.chooseCapSafeLevel(srx, sry, srz, grx, gry, grz);
    }

    /** One level of the cascade: its skeleton (region coords at {@link RegionPathPlan#level}) + commit cursor
     *  + the rolling §7 degraded-interim flag (extension search failed; cleared by any rolling commit advance
     *  or a fresh skeleton at this level — DESIGN-rolling-skeleton.md §7, increment-A interim). */
    /**
     * Record, per step of {@code lp}'s freshly-installed skeleton, HOW MUCH of that node was real terrain when
     * the plan was priced — {@link RegionGrid#builtChildCount}. Steps that were already fully built are marked
     * {@code -1} and never watched again. A pure READ of the pyramid: deliberately not
     * {@code ensureLeaf}/{@code ensureLevel}, because forcing a build here would erase the very distinction
     * being recorded.
     *
     * <p>The predecessor recorded a BOOLEAN "had no fragment record", which turned out to be nearly useless:
     * {@code combineFragments} marks a coarse node built as soon as ONE of its children is, while still
     * folding the other seven in as synthetic optimistic open space. So a 1-of-8 node never looked unbuilt,
     * never got watched, and could never fire a reveal even as the rest of it materialised and its costs
     * changed completely. Measured: one reveal in a 12,000-tick run whose frontier visibly advanced.
     */
    private void snapshotOptimism(int level, LevelPlan lp) {
        final RegionPathPlan sk = lp.skeleton;
        lp.builtChildrenAtDerive = null;
        if (sk == null || sk.isEmpty()) {
            return;
        }
        final int full = RegionGrid.childCountAt(level);
        int[] c = null;
        for (int i = 0; i < sk.size(); i++) {
            final int k = grid.builtChildCount(level, sk.rx(i), sk.ry(i), sk.rz(i));
            if (k < full) {
                if (c == null) {
                    c = new int[sk.size()];
                    java.util.Arrays.fill(c, -1); // -1 = fully real, nothing to watch
                }
                c[i] = k;
            }
        }
        lp.builtChildrenAtDerive = c;
    }

    /**
     * Whether any step this plan priced as UNBUILT has since become built — the §6 online-optimism correction
     * point (owner ruling 2026-08-13).
     *
     * <p>{@link RegionPathfinder#uniformTransitCost} prices an unbuilt region off worldgen priors and rests
     * its admissibility on "chunks load on approach → the leaf builds → a replan corrects to the real
     * terrain". Nothing observed that build, so the correction only ever happened by accident, when the bot's
     * motion happened to exhaust a window — which is how a route through 9 optimistically-priced steps could
     * survive six later re-derives unchanged. This closes it: reality arriving is itself a re-plan trigger.
     *
     * <p>Each step clears the first time it is seen built, so a reveal fires exactly ONE re-derive, and the
     * fresh skeleton re-cuts its own marks. No timer: the bound is structural.
     */
    private boolean anyRevealed(int level, LevelPlan lp) {
        final int[] c = lp.builtChildrenAtDerive;
        final RegionPathPlan sk = lp.skeleton;
        if (c == null || sk == null) {
            return false;
        }
        final int full = RegionGrid.childCountAt(level);
        boolean any = false;
        final int n = Math.min(c.length, sk.size());
        for (int i = 0; i < n; i++) {
            if (c[i] < 0) {
                continue; // already fully real
            }
            final int now = grid.builtChildCount(level, sk.rx(i), sk.ry(i), sk.rz(i));
            if (now > c[i]) {
                c[i] = (now >= full) ? -1 : now; // re-baseline, so each ADVANCE fires once
                any = true;
            }
        }
        return any;
    }

    private static final class LevelPlan {
        RegionPathPlan skeleton;
        int committedIndex;
        boolean degraded;
        /** Per-step: how many of that node's direct children were BUILT when the skeleton was derived — how
         *  much of the step was real terrain rather than the §6 optimistic default. {@code -1} marks a step
         *  that was already fully real and is no longer watched; {@code null} when EVERY step was — the
         *  common case on a route through explored ground, and the reason the reveal test costs nothing
         *  there. Re-baselined on each advance so every increase fires one re-derive. */
        int[] builtChildrenAtDerive;
    }
}
