package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.orebit.mod.Debug;
import com.orebit.mod.OrebitCommon;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.Axes;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.GoalForcedCost;
import com.orebit.mod.pathfinding.blockpathfinder.cuboid.NavGridCuboidsView;
import com.orebit.mod.pathfinding.blockpathfinder.movements.*;
import com.orebit.mod.worldmodel.hpa.RegionAddress;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavGridView;

import net.minecraft.core.BlockPos;

/**
 * Block-level A* over the nav grid (PRD §7.1, block tier). Given a start and goal <b>floor cell</b>
 * (the block a bot stands on), it searches for a walkable path and returns a {@link BlockPathPlan} of
 * stand positions — each tagged with the {@link Movement} that produced it — or {@code null} if none is
 * found within the loaded nav grid / expansion budget.
 *
 * <h2>Movement-driven expansion</h2>
 * A node is expanded by calling each {@link MovementRegistry#TIER1} movement in order (unrolled into 21 direct
 * calls on the concrete singletons — see the dispatch site): each {@link Movement} reads the live
 * geometry of the cells it touches (via {@link MovementContext}) and emits its own valid destination
 * cells with a tick cost. The coarse 2-bit grid is used only as the cheap "is this cell built/loaded"
 * gate ({@link MovementContext#built}); the precise per-move checks (head clearance for a jump, the
 * drop column for a fall, the step-assist threshold for a slab) read the descriptor. So the grid finds
 * candidates and live geometry decides moves — which is what catches the classifier's approximations
 * (the "head-in-block" class) precisely at the move level. Adding a capability is adding a movement to
 * the registry; this search loop doesn't change.
 *
 * <h2>Cells, not feet</h2>
 * The search space is floor cells, matching the nav grid's convention (you stand <i>on</i> a floor
 * cell). The returned waypoints are stand positions — {@code floorCell.above()} — so a follower can
 * steer the bot's feet straight to them and ask the step's {@link Movement} how to execute it.
 *
 * <p>Stateless and allocation-bounded per call; safe to run on the server tick thread for the short
 * ranges this consumer uses.
 */
public final class BlockPathfinder {

    private BlockPathfinder() {}

    /**
     * When true, every search logs how long it took, how many nodes it expanded, and the derived ns/node
     * — the empirical data for sizing {@link #MAX_EXPANSIONS}. One INFO line per pathfind, so flip off once
     * you've collected data. Caveats when reading it: the first few are JIT-cold (ignore), break/place
     * paths cost more per node than plain walks (the PathEdits rebuild + edit checks), and a GC pause can
     * spike a single sample — look at the steady-state distribution, not one line.
     */
    public static boolean LOG_TIMING = true;

    /**
     * Node count of the most-recently-finished {@link #findPath} <b>on this thread</b> — an instrumentation
     * seam so a caller (the HPA* {@code LeafCostComputer}) can attribute per-search expansions without
     * parsing the timing log. ThreadLocal, NOT a plain static (DESIGN-background-pathfinding.md §10.6): with
     * planner-pool threads searching concurrently, a shared static could be overwritten between a caller's
     * {@code findPath} return and its read — every consumer reads its own thread's just-finished search, so
     * per-thread storage is exactly the contract. Holder array so per-search sets never box. Read via
     * {@link #lastExpansions()}.
     */
    private static final ThreadLocal<int[]> LAST_EXPANSIONS_TL = ThreadLocal.withInitial(() -> new int[1]);

    /**
     * Whether this thread's most-recently-finished {@link #findPath} returned a <b>PARTIAL</b> (best-effort,
     * budget-exhausted) path rather than a full route — same per-thread seam as {@link #lastExpansions()},
     * read by the driver to surface "taking a partial path" progress. {@code false} for a full FOUND path or
     * a null FAIL. Read via {@link #lastWasPartial()}.
     */
    private static final ThreadLocal<boolean[]> LAST_PARTIAL_TL = ThreadLocal.withInitial(() -> new boolean[1]);

    /**
     * Whether this thread's most-recently-finished {@link #findPath} was bound by its <b>node/time cap</b>
     * (the {@code budgetHit} flag: the node ceiling {@code maxNodes}, or in TIME mode the wall clock) rather
     * than exhausting the open set or reaching the goal — same per-thread seam as {@link #lastExpansions()},
     * a pure telemetry read for the search-health accumulator ({@code NavJourneyStats}). This is a superset
     * of {@link #lastWasPartial()}: a cap hit yields a PARTIAL when it also made real progress, but a cap hit
     * with no committable progress returns {@code null} (FAIL-budget) — still a cap hit, NOT a partial. Read
     * via {@link #lastWasBudgetHit()}. Set once per search (with {@link #lastExpansions()}), so it also
     * resets each search (a FOUND/exhausted result clears it).
     */
    private static final ThreadLocal<boolean[]> LAST_BUDGET_HIT_TL = ThreadLocal.withInitial(() -> new boolean[1]);

    /**
     * Directed region→region crossings the just-failed search REALIZED — i.e. a surviving cameFrom edge
     * whose parent and child cells lie in different 16³ grid cells ({@code raw cell>>4} per axis; the y axis
     * is NOT minY-rebased — the consumer converts). Stored as flat pairs {@code [from0,to0, from1,to1, ...]},
     * each a {@link RegionAddress#packLevelKey} of the raw coords. Computed ONLY at null-return time (never
     * per pop/relax); same per-thread seam as {@link #lastExpansions()}.
     */
    static final class RealizedCrossings {
        long[] edges = new long[64];   // pairs; grows by doubling, hard-capped
        int count;                     // longs used (2 per edge)
        void reset() { count = 0; }
        void add(long from, long to) {
            for (int i = 0; i < count; i += 2) {           // dedup: the distinct-edge set is tiny
                if (edges[i] == from && edges[i + 1] == to) return;
            }
            if (count >= 2 * MAX_REALIZED_EDGES) return;   // defensive cap
            if (count == edges.length) edges = Arrays.copyOf(edges, count << 1);
            edges[count++] = from;
            edges[count++] = to;
        }
        long[] copy() { return Arrays.copyOf(edges, count); }
    }

    /** Hard cap on distinct realized crossings collected per failed search (a bounded search explores ~3–4
     *  regions' worth of cells; 256 edges is far beyond any real window's crossing set). */
    private static final int MAX_REALIZED_EDGES = 256;

    private static final ThreadLocal<RealizedCrossings> LAST_REALIZED_TL =
            ThreadLocal.withInitial(RealizedCrossings::new);

    /** The realized region-crossing pairs of this thread's most-recently-finished FAILED {@link #findPath}
     *  (empty array for FOUND/PARTIAL/start-dead results). Returns a copy (cold, once per result). */
    public static long[] lastRealizedCrossings() {
        return LAST_REALIZED_TL.get().copy();
    }

    /** Node count of this thread's most-recently-finished {@link #findPath}. */
    public static int lastExpansions() {
        return LAST_EXPANSIONS_TL.get()[0];
    }

    /** Whether this thread's most-recently-finished {@link #findPath} returned a best-effort PARTIAL. */
    public static boolean lastWasPartial() {
        return LAST_PARTIAL_TL.get()[0];
    }

    /** Whether this thread's most-recently-finished {@link #findPath} was bound by its node/time cap
     *  ({@code budgetHit}) — the flood/cap-exhaustion telemetry seam. See {@link #LAST_BUDGET_HIT_TL}. */
    public static boolean lastWasBudgetHit() {
        return LAST_BUDGET_HIT_TL.get()[0];
    }

    /**
     * Pre-touch this thread's search scratch ({@code Nodes}/{@code EditPool} ThreadLocals) — the planner
     * pool's boot warm task (DESIGN-background-pathfinding.md §4.6, amended): JIT warmth is JVM-global (the
     * tick-thread {@code NavWarmup} provides it), but the scratch arrays are per-thread, so each pool thread
     * pays its initial sizing here at server start instead of on its first real search. Cold, boot-only.
     */
    public static void warmThreadScratch() {
        SEARCH.get();
        EDIT_POOL.get();
        LAST_EXPANSIONS_TL.get();
        LAST_PARTIAL_TL.get();
        LAST_BUDGET_HIT_TL.get();
        LAST_REALIZED_TL.get();
    }

    /**
     * Step-by-step search trace sink — when non-null AND {@link #TRACE} is on, every node expansion and every
     * candidate (with its accept/reject reason) is written here, one line each, for OFFLINE analysis of why a
     * search explores what it does (the open-air-pillar investigation). Format (space-separated, greppable):
     * <pre>
     *   E &lt;seq&gt; &lt;x&gt; &lt;y&gt; &lt;z&gt; g=&lt;g&gt; f=&lt;f&gt; via=&lt;Movement|start&gt;
     *     C &lt;Movement&gt; &lt;x&gt; &lt;y&gt; &lt;z&gt; cost=&lt;c&gt; &lt;OK|worse|corridor&gt;
     * </pre>
     * An {@code E} line is one pop (in expansion order); the indented {@code C} lines under it are that node's
     * emitted candidates — {@code OK} = relaxed onto the open set, {@code worse} = not an improvement, {@code
     * corridor} = rejected by the {@link RegionBound}. Writing per node is slow (file I/O on the tick thread),
     * so this is a deliberate one-shot debug path driven by a command, never on in normal play.
     */
    public static java.io.Writer TRACE_OUT;

    /** Gate for {@link #TRACE_OUT}: emit the step-by-step trace. Off in normal play (the trace is huge + slow). */
    public static boolean TRACE = false;

    /**
     * Optional per-search rollover hook for a LONG-LIVED trace sink (the headless autotest, which leaves
     * {@link #TRACE} on for a whole run of many searches): when non-null AND {@link #TRACE} is on, invoked
     * once at {@code findPath} entry (after the start-ground check, before the first {@code E} line) with
     * the search's start and goal floors, so the sink can rotate {@link #TRACE_OUT} to a fresh per-search
     * file and write its own header. Null in normal play AND for {@code /bot trace} (which opens and owns
     * its single file itself) — both stay byte-identical. Cold: consulted once per SEARCH (behind the
     * {@code TRACE} gate), never per node. Single-sink like {@code TRACE_OUT} itself, so a long-lived
     * consumer needs sync pathing ({@code pathing.async=false}) — concurrent planner-thread searches
     * would interleave through one rotating writer.
     */
    public static java.util.function.BiConsumer<BlockPos, BlockPos> TRACE_SEARCH_START;

    /**
     * The node ceiling of a TIME-capped search ({@code budgetNanos != 0}) — a pure MEMORY backstop
     * (DESIGN-background-pathfinding.md §6): time is the binding limit by design, so the configured
     * sync {@code pathing.syncSearchBudgetNodes} (default 10k, which a 250 ms budget would never outlast) is
     * deliberately NOT consulted in time mode. 256k rows bounds the per-thread Nodes SoA at ~10 MB — the
     * favour-cpu-over-ram ceiling the design priced per planner thread.
     */
    static final int TIME_MODE_NODE_BACKSTOP = 262_144;

    static void trace(String line) {
        java.io.Writer w = TRACE_OUT;
        if (w == null) return;
        try { w.write(line); w.write('\n'); } catch (java.io.IOException ignored) { }
    }

    // The node-expansion ceiling and heuristic weight are NO LONGER compile-time constants here: they are
    // owner config, carried on BotCaps ({@link BotCaps#maxNodes} / {@link BotCaps#greedyWeight}) and read
    // ONCE into a search-start local (maxNodes below) / onto the Relaxer (its hWeight field), so the hot
    // loop still reads a local, never a field — no per-node cost for making them configurable. Their
    // historical values (10000 / 2.0) live as BotCaps.DEFAULT_MAX_NODES / DEFAULT_GREEDY_WEIGHT, which the
    // DEFAULT/BREAK_PLACE test configs and the config defaults both carry, so behaviour is unchanged until
    // the owner edits orebit.properties.

    /**
     * Master switch for partial-path return — <b>ON.</b> A budget-exhausted search that made real progress
     * toward the goal returns the path to its closest-approach node (not {@code null}), so the bot walks as
     * far as it got and replans from there, converging on a goal a single bounded search can't reach in one
     * shot. A search that EXHAUSTED the heap (genuinely walled in) still returns {@code null} — the closest
     * cell is all it can reach, so committing to it would just re-fail, and that keeps a real connectivity
     * FAIL visible.
     *
     * <p><b>Why on now (the design call):</b> the heuristic (the goal-forced-cost premium) is the strong lever
     * for the open-air pillar, but ANY admissible heuristic has terrain blind spots — a single floating block
     * inside the goal cuboid's slab caps the forced-cost premium, re-opening the horizontal cone (diagnosed +
     * reproduced: {@code docs/Optimizations/07_cuboid_macro_movements.md}, the offset-pillar case). Such blind
     * spots are a generic, infinite class (overhangs, canopies, floating islands), not an exotic corner, so
     * patching the heuristic per-terrain is whack-a-mole. Partial-path is the structural net that makes the
     * search robust to all of them at once (the Baritone model: time-/budget-boxed best-so-far + replan). It
     * no longer "papers over" a bug we are mid-diagnosis on — that diagnosis is complete; this is the chosen
     * fallback. A stronger forced-cost premium and dominance/symmetry pruning remain future work that make the
     * floods rarer and the partial paths better, but they COMPOSE with this net rather than replace it.
     */
    public static boolean PARTIAL_PATH = true;

    /**
     * Irreversibility guard for PARTIAL paths — <b>ON.</b> A budget-exhausted partial walks the bot to a
     * closest-approach cell <i>off</i> the region skeleton (the search never reached the window target, so the
     * region tier never vouched for that cell). If getting there crosses an <b>irreversible</b> move — a drop
     * deeper than the bot can climb back without placing ({@code !canPlace} and the rise back exceeds the jump
     * budget, measured between the two floors' REAL tops in sixteenths — a drop onto a slab is half a block
     * deeper than its block-level delta; see {@code lastReversibleRow}) — committing it can ratchet the bot into a one-way trap
     * it then can't leave (the deep cave-descent stranding: ~48 blocks of one-way falls toward a portal that
     * turned out block-unreachable). So a partial is truncated to the <b>last cell before its first irreversible
     * move</b>; if that makes no real progress the partial is suppressed and the bot stays put — never the
     * Baritone "drop into a 1×2 hole and give up." A FULL path to the window target is exempt (reaching the
     * target lands the bot ON the skeleton, which vouches downstream), and a {@code canPlace} bot is exempt
     * entirely (it can always pillar back out, so nothing is irreversible for it). Composes with {@link
     * #PARTIAL_PATH}: it only ever <i>shortens</i> a partial, never creates one.
     */
    public static boolean IRREVERSIBLE_GUARD = true;

    /**
     * Master switch for macro-movement collapse (MACRO-IMPLEMENTATION.md §8.3) — <b>ON by default</b>. When
     * on (and the search supplied a corridor {@link RegionBound}, so {@link MovementContext#cuboids()} is
     * non-null), the macro-aware movements ({@link com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar},
     * {@code MineDown}, {@code Traverse}) collapse a long uniform run into ONE jump candidate instead of one
     * per block — the cone-collapse that makes the open-air pillar reachable. When OFF (or the search is
     * unbounded, e.g. {@code /bot trace}), every movement emits its plain single micro step, reproducing the
     * pre-macro search exactly. A clean, revertible layer over the verified micro search — flip off to A/B or
     * to isolate a regression.
     */
    public static boolean MACRO_MOVES = true;

    /**
     * A/B switch for the per-search EDIT OVERLAY ({@link EditOverlay}): {@code true} writes each pop's
     * {@link PathEdits} diff into the grid view's overlay copies so movement reads are raw grid reads;
     * {@code false} is the historical per-read {@code kindAt} fold, byte-identical in every search result.
     * Bench-only knob (the {@code PathfinderBenchmark} {@code editOverlay} param); leave {@code true}.
     */
    public static boolean EDIT_OVERLAY = true;

    /**
     * A/B switch for the {@link CandidateSink#canImprove} work-skipping probe: {@code true} lets a movement
     * ask, BEFORE its expensive tail (reads + break/place folds), whether a candidate whose final cost is at
     * least {@code minCost} could still improve the destination's row, and skip the tail when it cannot;
     * {@code false} answers {@code true} to every probe (the historical per-candidate read path). Byte-identical
     * search results either way — the exactness argument: (1) a skipped candidate's real cost is
     * {@code >= minCost} (every call site's bound is a proven lower bound), and IEEE float addition is
     * monotone in each finite argument, so {@code currentG + minCost >= g[row]} implies
     * {@code currentG + cost >= g[row]} — exactly relax's {@code tentative >= g[row]} "worse" reject, formed the
     * same way; (2) {@code g[row]} can only DECREASE between the probe and the would-be relax (an earlier
     * candidate of the same pop improving the same row), which only strengthens the reject; (3) the probe
     * creates no row — an absent row answers {@code true}, so a first visit runs the full path and is interned
     * by the same {@code intern}, in the same order, with the same index. No row is created for a skipped
     * candidate today either: {@code intern} runs before relax's compare, but a first-visit row starts at
     * {@code +inf} and is therefore ALWAYS an improvement, so the set of rows created equals the set of
     * accepted first visits and a "worse" candidate never created one. Row indices, {@code parent[]}, heap push
     * order, {@code EditPool.take()} order and {@code anyEdits} are unchanged. Under {@link #TRACE} the probe
     * always answers {@code true} so every candidate still reaches relax and the {@code C} lines are identical.
     */
    public static boolean CAN_IMPROVE_PROBE = true;

    /**
     * Relax-outcome census ({@code -Dorebit.relaxcensus=true}): per-TIER1-movement counts of candidates that
     * created a NEW row / IMPROVED an existing row / were WORSE / were worse even at the movement's loose base
     * bound / were rejected by the corridor. Counts only, static, single-writer (bench / diagnostic — a census
     * JVM's timings are meaningless, the {@code ReadCensus} rule). {@code static final} from a system property
     * at class init so the JIT erases every hook when off. Dumped to stdout (and zeroed) at the end of every
     * 256th {@code findPath} call, so each dump covers the preceding 256 searches.
     */
    static final boolean RELAX_CENSUS = Boolean.getBoolean("orebit.relaxcensus");
    private static final long[] CENSUS_NEW = new long[MovementRegistry.TIER1.size()];
    private static final long[] CENSUS_OK = new long[MovementRegistry.TIER1.size()];
    private static final long[] CENSUS_WORSE = new long[MovementRegistry.TIER1.size()];
    private static final long[] CENSUS_WORSE_BY_BASE = new long[MovementRegistry.TIER1.size()];
    private static final long[] CENSUS_CORRIDOR = new long[MovementRegistry.TIER1.size()];
    private static int censusCalls;
    /** Loose per-movement lower bound (the base constant alone — the cheapest arm), TIER1 order. */
    private static final float[] CENSUS_BASE = {
        Traverse.FLAT_COST, Diagonal.COST, Ascend.COST, Descend.COST, Fall.BASE_COST, Pillar.COST, MineDown.COST,
        Math.min(Math.min(Swim.UP_COST, Swim.DOWN_COST), Swim.COST), SprintSwim.COST, StartSprintSwim.COST,
        Surface.COST, Climb.CLIMB_DOWN_COST, Parkour.RUNUP_COST, DiagonalParkour.RUNUP_COST, WalkOff.COST,
        SprintSwim.COST /* min DiagonalSprintSwim MOVE_COST (axis moves) */, RideBubbleColumn.RIDE_BASE,
        EndSprintSwim.COST, ExitWater.COST, DiagonalAscend.COST, DiagonalDescend.COST };

    /**
     * The receiver order of the UNROLLED per-pop dispatch in {@link #findPath} (unit 1), element {@code i} being
     * the singleton whose call is preceded by {@code relaxer.move = i}. It MUST equal {@link
     * MovementRegistry#TIER1} element-for-element — {@code nodes.move[]} indexes TIER1 for reconstruct / trace /
     * the census, and the order is the cost-tie priority. Pinned by {@code UnrolledDispatchOrderTest}; this
     * array is never dispatched through (it exists only to make the pin checkable).
     */
    static final Movement[] TIER1_UNROLLED = {
        MovementRegistry.TRAVERSE, MovementRegistry.DIAGONAL, MovementRegistry.ASCEND, MovementRegistry.DESCEND,
        MovementRegistry.FALL, MovementRegistry.PILLAR, MovementRegistry.MINE_DOWN, MovementRegistry.SWIM,
        MovementRegistry.SPRINT_SWIM, MovementRegistry.START_SPRINT_SWIM, MovementRegistry.SURFACE,
        MovementRegistry.CLIMB, MovementRegistry.PARKOUR, MovementRegistry.DIAGONAL_PARKOUR,
        MovementRegistry.WALK_OFF, MovementRegistry.DIAGONAL_SPRINT_SWIM, MovementRegistry.RIDE_BUBBLE_COLUMN,
        MovementRegistry.END_SPRINT_SWIM, MovementRegistry.EXIT_WATER, MovementRegistry.DIAGONAL_ASCEND,
        MovementRegistry.DIAGONAL_DESCEND };

    /** The census table (see {@link #RELAX_CENSUS}); empty when the census is off. */
    public static String relaxCensusReport() {
        StringBuilder sb = new StringBuilder("[RelaxCensus] move            new       ok    worse  worse@base corridor\n");
        for (int i = 0; i < CENSUS_NEW.length; i++) {
            long n = CENSUS_NEW[i], ok = CENSUS_OK[i], w = CENSUS_WORSE[i], wb = CENSUS_WORSE_BY_BASE[i], c = CENSUS_CORRIDOR[i];
            if (n + ok + w + c == 0) continue;
            sb.append(String.format("[RelaxCensus] %-14s %8d %8d %8d %10d %8d%n",
                    MovementRegistry.TIER1.get(i).getClass().getSimpleName(), n, ok, w, wb, c));
        }
        return sb.toString();
    }

    // NOTE (E1/E2, 2026-07): a per-pop edit-bbox relevance gate was implemented, measured, and DELETED
    // per protocol (design doc deleted post-refutation; rationale in docs/Optimizations/08_measure_everything.md):
    // a counter probe put the envelope-disjoint pop
    // fraction at p = 0.000 in every scenario — the pillar-flood pop stands ON its own placed block, so
    // "edits trail behind the path" is false for every shape the search produces and both gate variants
    // measured FLAT. Any future gate needs per-row/incremental chain bboxes or a recent-edits-only
    // overlay, not a whole-chain bbox. See docs/Optimizations/08_measure_everything.md.

    /**
     * Minimum heuristic improvement (how much closer to the goal the closest-approach node is than the start)
     * for a <b>budget-exhausted</b> search to return a PARTIAL path (only when {@link #PARTIAL_PATH}). Below
     * this the progress is noise and committing to it would just churn the replanner. In TICK units (PRD §10
     * Phase 1d) the heuristic is now ~{@link Traverse#FLAT_COST} per block of straight-line progress, so this
     * threshold is ≈ one walk block — the old "2 units" was ~2 blocks of the dimensionless heuristic, so it is
     * rescaled to ~one block of the tick heuristic to keep the same "real progress" intent.
     */
    private static final float PARTIAL_MIN_PROGRESS = Traverse.FLAT_COST;

    // Heuristic = 3D octile distance to the goal, times an inflation WEIGHT. Octile is the true shortest
    // path on a grid that can move straight, face-diagonal (√2, two axes at once) or corner-diagonal (√3,
    // three axes at once): spend the shortest axis on corner-diagonals, the next on face-diagonals, the rest
    // straight. All THREE axes are weighted EQUALLY — verticality carries no special penalty: an
    // Ascend/Descend is a step that happens to also change height (base cost = a walk step, same as a
    // Traverse), and climbing a pre-existing staircase is no dearer than walking. The real cost of going
    // up/down in open air is the block place/break, which lives on the MOVE (counted in g) and is therefore
    // already paid for and naturally avoided — it does not belong in the heuristic. The WEIGHT (>1) makes the
    // search greedy toward the goal: it stops fanning across the equal-cost plateau and beelines, trading
    // guaranteed-optimal paths (fine for a follow-bot) for far fewer expanded nodes.
    //
    // UNITS (PRD §10 Phase 1d): g is now in REAL TICKS (a walk block ≈ Traverse.FLAT_COST ≈ 4.633 ticks), so
    // the octile MUST be in ticks too, or h would be a few percent of g and the search would collapse toward
    // Dijkstra (h negligible → enormous node counts). The per-axis-block weights are therefore the WALK tick
    // cost (FLAT_COST) and its √2 / √3 multiples — i.e. octile estimates "ticks to walk the straight-line grid
    // distance," the same unit as g. Deriving them from FLAT_COST keeps them auto-consistent if the walk ruler
    // is retuned, and keeps the greedyWeight (config, default 2.0) meaning exactly what it did before the
    // rescale (it multiplies a tick-unit octile, so the same weight gives the same greediness). CAVEAT
    // unchanged: a goal reachable ONLY by building straight up is under-estimated here (h sees distance, not
    // the forced placements counted in g) — that residual is what GoalForcedCost.premium corrects.
    private static final float H_STRAIGHT = Traverse.FLAT_COST;               // one axis  (walk ticks/block)
    private static final float H_FACE     = Traverse.FLAT_COST * 1.41421356f; // two axes at once (√2)
    private static final float H_CORNER   = Traverse.FLAT_COST * 1.7320508f;  // three axes at once (√3)

    /**
     * A cheaper way into an ALREADY EXPANDED cell must save more than this many ticks before the cell is
     * expanded again: <b>a single game tick</b>, the smallest amount of time the bot can actually gain.
     *
     * <p><b>Why anything is refused at all.</b> With {@code greedyWeight} 2 the search runs at the goal and
     * expands cells before their best way in is known. When a slightly cheaper way turns up later, the cell and
     * everything already expanded beyond it is expanded again. On an 8-deep, 49-wide lake that was 233,401 pops
     * over 18,436 cells, and 99.6% of the repeats were such knock-on updates. The savings come in fixed sizes,
     * because they are differences between sums of the same few move costs. The common ones in water:
     * <pre>
     *   0.00   the same price summed in another order (float rounding): 59% of the repeats       refused
     *   0.34   two 2-axis swims instead of one 3-axis + one straight                             refused
     *   0.52   straight swim + a 2-tick stance change instead of a 2-axis swim                   refused
     *   2.09   one 2-axis swim instead of two straight ones (a cut corner)                       taken
     *   2.95   two straight swims instead of a zigzag of two 2-axis ones                         taken
     * </pre>
     *
     * <p><b>Why not more, or less.</b> No common saving lies between 0.52 and 2.09, so 1 and 2 behave nearly the
     * same. Measured against 0 on 480 random deep-water routes: 0.01 = -26% pops, no route dearer; 1 = -48%,
     * 2 routes more than 1% dearer (the worst +20.8%); 2.71 (a corner cut on foot) = -61%, but 46 routes more
     * than 1% dearer. From 3.9 up, routes on land suffer as well (worst +21.5% of 2,400).
     *
     * <p>A cell that is still open always takes any saving: that costs one heap push and repeats no work.
     * {@code 0} switches the rule off (exact old behaviour; tests and A/B runs). Read once per search.
     */
    public static float REEXPAND_MIN_GAIN = 1f;

    /**
     * An expanded cell stays expanded although a later way into it is cheaper, with two exceptions: that way saves
     * more than {@link #REOPEN_MIN_GAIN}, or the way the cell has breaks or places blocks and the new one does not,
     * counted from where the two split ({@link Relaxer#savesEdits}). It comes on top of {@link #REEXPAND_MIN_GAIN}.
     *
     * <p><b>Why.</b> Expanding a cell again repeats everything beyond it. One search through rock (cone study,
     * deep#44) repeated 83,000 expansions because of 60 real improvements worth about 4 ticks each.
     *
     * <p><b>Why repeats happen.</b> The estimate can be higher than the real cost: by {@code greedyWeight}, and even at
     * weight 1 on stairs and long falls. A cell can then be expanded before the cheapest way into it is known.
     *
     * <p><b>Why digging and placing count.</b> Without that exception the search keeps a hole it dug on the way it happened to find first,
     * where the bot could have walked. No amount of ticks tells the two apart: the digging way may be 3 ticks dearer.
     *
     * <p>When a cell is expanded again, the cells reached through it always take the new cost, or they would keep one
     * from a route that is gone. {@code false} = the search without it, exactly.
     */
    public static boolean KEEP_EXPANDED = true;

    /**
     * A way into an expanded cell that saves more than this many ticks is always worth expanding the cell again:
     * <b>the 12 ticks a jump on level ground takes</b>, from takeoff to landing.
     */
    public static float REOPEN_MIN_GAIN = 12f;

    /**
     * The SHELL SCAN: search a big open volume along its surface instead of filling it.
     *
     * <p>Flooding happens when the move the route needs is expensive and there are many cheap moves in the wrong
     * direction: a lake whose way out is a ladder, for instance. Every exit touches the surface of such a volume,
     * so its inside has nothing to find. The rule goes by move cost, not by block type:
     * <ul>
     *   <li><b>Cheap</b> = no edit and at most {@link #SHELL_CHEAP_TICKS_PER_BLOCK} ticks per block travelled.</li>
     *   <li><b>Interior</b> = cheap moves leave the cell diagonally in every direction ({@link #isInterior}).
     *       Everything else is <b>shell</b>. Floors and stairs are shell (no cheap move leads both up and down on
     *       the same side), so walking is not restricted.</li>
     *   <li><b>Refused</b>: an interior cell, unless the step into it goes towards the goal ({@link
     *       Relaxer#edge}), comes straight after the start or an expensive move, or the cell is nearer to the goal
     *       than any the search has expanded: a search that is getting closer is not flooding, and leaving it alone
     *       keeps ordinary searches cheap.</li>
     *   <li><b>Refused is final</b>, for the CELL: standing and lying down are two search nodes but one place.
     *       Nothing reopens it, and there is no fallback when the search runs dry.</li>
     * </ul>
     * The region tier's version of this lets the search stray one more step from the surface, to get around corners
     * (UNBUILT_EXCURSION_BOUND). Here moves are diagonal too, and a cell diagonally beside an edge is already shell.
     * Measured with that extra step (2026-12-23): no route more was found in 1,560 random ones, for about 70% more nodes
     * in deep water, where routes got 1-2% cheaper on average.
     *
     * <p>Whether a cell is interior is only worked out when it matters, by a look at its moves ({@link ShellLook}).
     *
     * <p>Routes follow the surface as a result; {@link #STRING_PULL} straightens them. {@code false} = the search without it, exactly.
     */
    public static boolean SHELL_SCAN = true;

    /** The most a cheap move may cost per block travelled; see {@link #SHELL_SCAN}. */
    static final float SHELL_CHEAP_TICKS_PER_BLOCK = 8f;

    /**
     * Share of a straight step's progress a move must make to count as "towards the goal". The octile heuristic
     * knows three kinds of step: on a shortest line (1.0), 45 degrees off it (0.41) and away (negative), so every
     * value between 0.41 and 1 gives the same rule.
     */
    private static final float SHELL_TOWARD = 0.75f;

    // How an edge enters a cell.
    private static final int VIA_START = 0;      // the start, or an EXPENSIVE edge
    private static final int VIA_IN_PLACE = 1;   // a stance change: the same cell as its parent
    private static final int VIA_CHEAP = 2;
    // Nodes.shell: what is known about a row.
    private static final int S_DONE = 1;         // has been expanded; never refused after that
    private static final int S_CLOSED = 2;       // expanded at its current g
    private static final int S_SHELL = 4;        // found to be shell
    private static final int S_INTERIOR = 8;     // found to be interior
    private static final int S_REFUSED = 16;

    /** Refused cells of this thread's last search. */
    private static final ThreadLocal<int[]> LAST_SHELL_REFUSED_TL = ThreadLocal.withInitial(() -> new int[1]);

    public static int lastShellRefused() {
        return LAST_SHELL_REFUSED_TL.get()[0];
    }

    /**
     * Straighten a found route with {@link StringPull} when the scan refused anything, as such a route may follow the
     * surface further than it needs to.
     */
    public static boolean STRING_PULL = true;

    /** What this thread's last search did about string-pulling (all zero when it did not run). */
    public static final class PullStats {
        /** Nodes it expanded (not part of {@link #lastExpansions()}), shortcuts taken, and ticks they saved. */
        public int expansions, cuts;
        public float saved;
        public long nanos;

        private void set(int expansions, int cuts, float saved, long nanos) {
            this.expansions = expansions;
            this.cuts = cuts;
            this.saved = saved;
            this.nanos = nanos;
        }
    }

    private static final ThreadLocal<PullStats> LAST_PULL_TL = ThreadLocal.withInitial(PullStats::new);

    /** Live object: read it before the next search. */
    public static PullStats lastPull() {
        return LAST_PULL_TL.get();
    }

    /** The bit of a step's direction in {@link Relaxer#ways}: one of 27, by the sign along each axis. */
    static int wayBit(int dx, int dy, int dz) {
        return 1 << (Integer.signum(dx) + 1 + 3 * (Integer.signum(dy) + 1) + 9 * (Integer.signum(dz) + 1));
    }

    /** The 20 directions that go along two or three axes at once. */
    static final int ALL_DIAGONALS = diagonals(2);
    /** The 8 of them that go along all three. */
    private static final int ALL_CORNERS = diagonals(3);
    private static final int LINE_X = wayBit(-1, 0, 0) | wayBit(1, 0, 0), LINE_Y = wayBit(0, -1, 0) | wayBit(0, 1, 0),
            LINE_Z = wayBit(0, 0, -1) | wayBit(0, 0, 1);

    private static int diagonals(int axes) {
        int m = 0;
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            if (x * x + y * y + z * z >= axes) m |= wayBit(x, y, z);
        }
        return m;
    }

    /**
     * Is a cell whose cheap moves go these {@code ways} inside a volume? The straight directions are not asked for:
     * a lying-down swimmer has no straight way up. A stance that can be changed in place and only moves along one
     * axis holds just part of its cell's moves (an upright swimmer: up and down; the lateral ones belong to the
     * lying-down node), so it never counts as shell on its own.
     */
    static boolean isInterior(int ways, boolean stanceChange) {
        return (ways & ALL_DIAGONALS) == ALL_DIAGONALS
                || (stanceChange && ((ways & ~LINE_X) == 0 || (ways & ~LINE_Y) == 0 || (ways & ~LINE_Z) == 0));
    }

    // The greediness weight is now config (BotCaps.greedyWeight); the Relaxer reads it once into its
    // hWeight field at search start, so octile() multiplies by a per-search field, not a global constant.
    // Straight-line tie-break weight. On open ground an off-axis goal has a huge equal-cost VOLUME of
    // paths (the correct count of diagonals can be placed anywhere) — a plateau the WEIGHT can't break,
    // because all those paths share g and h. Adding a microscopic term proportional to the node's
    // perpendicular distance from the start→goal line (full 3D — see Relaxer.h) picks the on-line
    // arrangement, collapsing that volume to a ~1-wide corridor (O(D) expanded nodes instead of O(D³)).
    // 3D, not just horizontal, so it also breaks the pillar-then-ascend vs ascend-then-pillar symmetry —
    // a node that climbs early is off the line and loses the tie to one that climbs in step. Kept tiny so
    // it only ORDERS otherwise-equal-f nodes and never overrides a real cost difference. Tunable.
    // UNITS: the tie term is H_TIE × (perpendicular distance in BLOCKS, ~0..D) — block units, not ticks. At
    // 0.001 × blocks it stays a sub-tick nudge, far below the ~4.6-tick cost of any real move difference, so
    // the tick rescale of the octile (above) leaves it correctly negligible — it still only orders ties.
    static final float H_TIE      = 0.001f;

    /**
     * One reusable {@link Nodes} search-state per thread, {@link Nodes#reset() reset} at the top of each
     * {@link #findPath} instead of allocated fresh. A short follow search is dominated by the dozen-plus
     * arrays a fresh {@code Nodes} allocates (and re-grows) amortized over only a few hundred nodes;
     * reusing one drives the steady state to zero per-search allocation. {@link ThreadLocal}, not a
     * static singleton, so a future off-tick background pathfinding thread gets its own with no contention.
     */
    // NOTE (E5, 2026-07): the eager-size one-liner (512,1024 → 8192,8192)
    // was implemented, measured, and REVERTED per protocol: Nodes.reset() clears the map by Arrays.fill
    // over its CAPACITY, so an eager 8192-slot map costs every flood-free search ~+28 KB of fill —
    // a confirmed +4-7% on the pinned SHORT guard (13.08/13.48 vs 12.66/12.54 us, interleaved fresh-JVM
    // pairs). The boot-time NavWarmup flood grows this scratch to high-water on the tick thread anyway.
    private static final ThreadLocal<Nodes> SEARCH = ThreadLocal.withInitial(() -> new Nodes(512, 1024));

    /**
     * Per-search arena of reusable {@link StepEdits} for the (many) accepted edit-bearing edges — the
     * allocation-free replacement for {@code new StepEdits(...)} per edge, which the allocation profiler
     * pinned as ~97% of a build-heavy search's remaining garbage. {@link #take} bump-allocates the next
     * slot (creating a {@code StepEdits} only the first time a slot is reached on this thread, ever);
     * {@link #reset} rewinds to 0 at the start of each search so the slots are reused. {@link ThreadLocal}
     * like {@link #SEARCH}, so a future off-tick search gets its own with no contention.
     *
     * <p>A re-relaxation of a row takes a fresh slot and abandons the row's previous one (left for the next
     * {@code reset} to reclaim), so the high-water mark is total accepted relaxations, not distinct rows —
     * a one-time RAM cost we accept for the simpler take-only path (favour CPU over RAM). The edits on the
     * returned path are {@link StepEdits#copy copied out} of the arena in {@link #reconstruct}, since they
     * outlive the search.
     */
    private static final class EditPool {
        private StepEdits[] slots = new StepEdits[256];
        private int next;

        /** Rewind to empty for a fresh search; the slot instances (and their grown buffers) are kept. */
        void reset() {
            next = 0;
        }

        /** The next reusable edit set, allocating a slot instance only the first time it's reached. */
        StepEdits take() {
            if (next == slots.length) slots = Arrays.copyOf(slots, slots.length << 1);
            StepEdits e = slots[next];
            if (e == null) { e = new StepEdits(); slots[next] = e; }
            next++;
            return e;
        }
    }

    private static final ThreadLocal<EditPool> EDIT_POOL = ThreadLocal.withInitial(EditPool::new);

    /**
     * The entire mutable search state as primitive arrays — the allocation-free replacement for the old
     * {@code new Node(...)}-per-candidate + four {@code HashMap<Long,…>} design (whose every {@code get}/
     * {@code put} boxed the packed-pos {@code long} key past the {@code Long} cache, ~100× per node).
     *
     * <p>Three structures, indices stable across the search so {@code parent} can reference them:
     * <ul>
     *   <li><b>Node table</b> — append-only parallel arrays ({@code key/x/y/z/g/f/parent/move/edits}),
     *       one row per discovered cell. {@code move} is the index into {@link MovementRegistry#TIER1};
     *       {@code parent} is the predecessor row ({@code -1} at the start). Doubles on fill.
     *   <li><b>Index</b> — open-addressing {@code long→row} map (linear probe, power-of-two). Empty slot is
     *       marked by {@code idx == -1}, so no key sentinel is needed; the {@code long} key is never boxed.
     *   <li><b>Open set</b> — a binary min-heap of row indices keyed by the {@code f} snapshot at push time
     *       ({@code heapKey}, the packed (f, g) pair). Lazy decrease-key: a relaxed-lower node is pushed again, and a pop whose
     *       snapshot exceeds the row's current {@code f} is stale and skipped (the array-form of the old
     *       {@code current.g > gScore.get(key)} check; equivalent because {@code f = g + h} with {@code h}
     *       fixed per cell). All per-call sizing; reused across nodes, not reallocated per node.
     * </ul>
     */
    static final class Nodes {
        // ---- Node table (append-only; row index is stable, parent[] points at it) ----
        long[] key;
        int[] x, y, z;
        float[] g, f;
        float[] minGain;       // what a better g must save: 0 while open, REEXPAND_MIN_GAIN once expanded. Stored as
                               // the amount itself so relax needs one add and no extra branch.
        float[] h;             // the heuristic at this cell, written by relax beside f (unit 3: the per-pop
                               // h(cx,cy,cz) re-evaluation is redundant — h is a pure function of the cell and
                               // the per-search constants — so the pop reads the value relax already computed.
                               // NEVER derived as f - g: float rounding makes that a different number.)
        // Shell scan (SHELL_SCAN):
        byte[] shell;          // S_* bits
        float[] step;          // cost of the edge from parent
        float[] hmin;          // the lowest h on the path up to and including this row, set when it is expanded
        float[] aim;           // squared progress per squared block a step from here must make to be "towards"; NaN = unknown
        int[] parent;          // predecessor row, -1 at the start
        int[] move;            // MovementRegistry.TIER1 index, -1 at the start
        int[] mode;            // movement mode at this node (MovementContext.MODE_STANDING / MODE_PRONE)
        StepEdits[] edits;     // edit-set on the edge into this row (null when the move breaks/places nothing)
        int count;

        // ---- shell scan: a second edge into a row whose cheapest one is, or may be, gated (Relaxer.keepBoth) ----
        boolean keepsAlts;     // altG is only kept up from the first interior cell on (Relaxer.noteInterior)
        float[] altG;          // +inf = none
        int[] altParent, altMove;
        float[] altStep;
        boolean[] altClosed;   // the row was already expanded with it
        StepEdits[] altEdits;

        void setAlt(int row, float g, int parent, int move, float step, boolean closed, StepEdits edits) {
            altG[row] = g; altParent[row] = parent; altMove[row] = move;
            altStep[row] = step; altClosed[row] = closed; altEdits[row] = edits;
        }

        /** The second edge becomes the row's edge, and is queued unless the row was already expanded with it. */
        void useAlt(int row) {
            g[row] = altG[row]; f[row] = altG[row] + h[row]; step[row] = altStep[row];
            parent[row] = altParent[row]; move[row] = altMove[row]; edits[row] = altEdits[row];
            altG[row] = Float.POSITIVE_INFINITY;
            if (altClosed[row]) shell[row] |= S_CLOSED;
            else { shell[row] &= ~S_CLOSED; push(row); }
        }

        /** How the row's edge enters its cell: a VIA_*. */
        int via(int row) {
            return via(row, parent[row], step[row], edits[row]);
        }

        int via(int row, int par, float cost, StepEdits e) {
            return par < 0 ? VIA_START : BlockPathfinder.via(x[row] - x[par], y[row] - y[par], z[row] - z[par], cost, e != null);
        }

        // ---- key→row index (open addressing, linear probe) ----
        long[] mapKey;
        int[] mapRow;          // -1 marks an empty slot
        int mapMask;
        int mapSize;
        int mapGrowAt;

        // ---- open set (binary min-heap, ordered by f then by larger g) ----
        // Ties in f are broken toward the LARGER g (the node nearer the goal, i.e. smaller h). On the
        // big equal-f plateaus a follow-bot hits on open ground, this dives at the goal instead of
        // fanning out, popping far fewer nodes — and it's optimality-neutral (it only orders ties).
        // The (f, g) snapshot at push time is ONE packed long per entry (see heapKey): the old
        // (heapF, heapG) float pair, mapped so that "smaller f, ties to larger g" is a single signed
        // long compare. Same heap shape, same comparisons, half the stores.
        int[] heap;
        long[] heapKey;        // packed (f, g) snapshot at push, parallel to heap — the ordering key
        int heapSize;
        float poppedF;         // f snapshot of the last pop() — the caller's staleness test

        Nodes(int nodeHint, int mapCap) {
            key = new long[nodeHint];
            x = new int[nodeHint];
            y = new int[nodeHint];
            z = new int[nodeHint];
            g = new float[nodeHint];
            f = new float[nodeHint];
            minGain = new float[nodeHint];
            h = new float[nodeHint];
            shell = new byte[nodeHint];
            step = new float[nodeHint];
            hmin = new float[nodeHint];
            aim = new float[nodeHint];
            altG = new float[nodeHint];
            altParent = new int[nodeHint];
            altMove = new int[nodeHint];
            altStep = new float[nodeHint];
            altClosed = new boolean[nodeHint];
            altEdits = new StepEdits[nodeHint];
            parent = new int[nodeHint];
            move = new int[nodeHint];
            mode = new int[nodeHint];
            edits = new StepEdits[nodeHint];
            mapKey = new long[mapCap];
            mapRow = new int[mapCap];
            Arrays.fill(mapRow, -1);
            mapMask = mapCap - 1;
            mapGrowAt = mapCap * 3 / 4;
            heap = new int[nodeHint];
            heapKey = new long[nodeHint];
        }

        /**
         * Clear for the next pathfind, keeping every array at its grown high-water-mark capacity so a
         * reused instance stops allocating after warmup. Only the index needs wiping (its {@code -1}
         * empty marker); the node/heap arrays are written by index from 0 as the search fills them, and
         * stale slots past {@code count}/{@code heapSize}, or where {@code mapRow==-1}, are never read.
         */
        void reset() {
            keepsAlts = false;
            count = 0;
            heapSize = 0;
            mapSize = 0;
            Arrays.fill(mapRow, -1);
        }

        /** Row for {@code key} (which encodes {@code cmode}), creating it (with {@code g=+inf}, unlinked) if
         *  absent. The key carries the mode, so the same cell in two modes hashes to two distinct rows. */
        int intern(long k, int cx, int cy, int cz, int cmode) {
            int slot = slotFor(k, mapMask);
            for (;;) {
                int row = mapRow[slot];
                if (row == -1) {
                    row = newRow(k, cx, cy, cz, cmode);
                    mapKey[slot] = k;
                    mapRow[slot] = row;
                    if (++mapSize >= mapGrowAt) growMap();
                    return row;
                }
                if (mapKey[slot] == k) return row;
                slot = (slot + 1) & mapMask;
            }
        }

        /** Row for key {@code k}, or {@code -1} when absent. Pure: the same {@link #slotFor} + linear probe as
         *  {@link #intern}, but creates nothing and grows nothing — the {@link CandidateSink#canImprove} lookup. */
        int find(long k) {
            int slot = slotFor(k, mapMask);
            for (;;) {
                int row = mapRow[slot];
                if (row == -1) return -1;
                if (mapKey[slot] == k) return row;
                slot = (slot + 1) & mapMask;
            }
        }

        int newRow(long k, int cx, int cy, int cz, int cmode) {
            int n = count;
            if (n == key.length) growNodes();
            key[n] = k;
            x[n] = cx; y[n] = cy; z[n] = cz;
            mode[n] = cmode;
            g[n] = Float.POSITIVE_INFINITY;
            f[n] = Float.POSITIVE_INFINITY;
            minGain[n] = 0f;
            shell[n] = 0;
            if (keepsAlts) altG[n] = Float.POSITIVE_INFINITY;
            parent[n] = -1;
            move[n] = -1;
            edits[n] = null;
            count = n + 1;
            return n;
        }

        /**
         * The packed open-set ordering key for an {@code (f, g)} snapshot: {@code sortable(f)} in the high
         * 32 bits, {@code 0x7FFFFFFF - sortable(g)} in the low 32 bits. {@link #sortable} is the classic
         * monotone IEEE-754 → signed-int map (identity on non-negative floats, bit-flip of the magnitude on
         * negative ones), so for any two non-NaN floats {@code sortable(a) < sortable(b)} iff {@code a < b}
         * and {@code sortable(a) == sortable(b)} iff {@code a == b} — the {@code + 0f} inside it folds
         * {@code -0.0f} onto {@code +0.0f} first, so the two zeros compare equal exactly as they do under
         * {@code ==}. The low word is a non-negative long in {@code [0, 0xFFFFFFFE]} (no overlap with the
         * shifted high word; a negative {@code sortable(f)} sign-extends and still orders correctly as a
         * signed long). Therefore, for keys {@code kp = heapKey(fp, gp)} and {@code kv = heapKey(fv, gv)}:
         * <ul>
         *   <li>{@code kp < kv}  ⇔ {@code fp < fv || (fp == fv && gp > gv)}</li>
         *   <li>{@code kp == kv} ⇔ {@code fp == fv && gp == gv}</li>
         *   <li>{@code kp <= kv} ⇔ {@code fp < fv || (fp == fv && gp >= gv)} — the old push/pop stop test.</li>
         * </ul>
         * NaN never reaches the heap: {@code g} is a sum of finite non-negative movement costs from
         * {@code 0f} (a {@code +inf} break price is rejected by relax's {@code tentative >= g[row]} against a
         * fresh row's {@code +inf}), and {@code h} is finite arithmetic over the coordinates and the finite
         * per-search constants — the pre-packing float compares would misbehave on a NaN just the same.
         */
        static long heapKey(float f, float g) {
            return ((long) sortable(f) << 32) | (0x7FFFFFFFL - sortable(g));
        }

        /** Monotone float → int (see {@link #heapKey}); {@code -0.0f} maps like {@code +0.0f}. */
        static int sortable(float v) {
            int b = Float.floatToRawIntBits(v + 0f); // -0.0f + 0f == +0.0f; every other value is unchanged
            return b ^ ((b >> 31) & 0x7FFFFFFF);
        }

        /** The {@code f} a key was packed from — {@link #sortable} is an involution on the high word. */
        static float keyF(long key) {
            int s = (int) (key >>> 32);
            return Float.intBitsToFloat(s ^ ((s >> 31) & 0x7FFFFFFF));
        }

        /** Push row {@code n} onto the open set with its current {@code f}/{@code g} snapshots. */
        void push(int n) {
            if (heapSize == heap.length) {
                heap = Arrays.copyOf(heap, heapSize << 1);
                heapKey = Arrays.copyOf(heapKey, heapSize << 1);
            }
            int i = heapSize++;
            final long kv = heapKey(f[n], g[n]);
            while (i > 0) {
                int p = (i - 1) >> 1;
                // Stop once the parent should stay above the new node: smaller f, or equal f and
                // g no smaller (so equal-f ties bubble the larger-g node up) — i.e. key[p] <= kv.
                if (heapKey[p] <= kv) break;
                heap[i] = heap[p]; heapKey[i] = heapKey[p];
                i = p;
            }
            heap[i] = n; heapKey[i] = kv;
        }

        /** Remove and return the best row (min f, ties to larger g); sets {@link #poppedF} to its f snapshot. */
        int pop() {
            int top = heap[0];
            poppedF = keyF(heapKey[0]);
            int last = --heapSize;
            if (last > 0) {
                int n = heap[last];
                final long kv = heapKey[last];
                int i = 0;
                for (;;) {
                    int l = (i << 1) + 1;
                    if (l >= last) break;
                    int r = l + 1;
                    // Pick the better child: smaller f, or equal f and larger g — i.e. key[r] < key[l].
                    int c = (r < last && heapKey[r] < heapKey[l]) ? r : l;
                    // Stop once the sifted node is at least as good as that child — i.e. kv <= key[c].
                    if (kv <= heapKey[c]) break;
                    heap[i] = heap[c]; heapKey[i] = heapKey[c];
                    i = c;
                }
                heap[i] = n; heapKey[i] = kv;
            }
            return top;
        }

        private void growNodes() {
            int cap = key.length << 1;
            key = Arrays.copyOf(key, cap);
            x = Arrays.copyOf(x, cap);
            y = Arrays.copyOf(y, cap);
            z = Arrays.copyOf(z, cap);
            g = Arrays.copyOf(g, cap);
            f = Arrays.copyOf(f, cap);
            minGain = Arrays.copyOf(minGain, cap);
            h = Arrays.copyOf(h, cap);
            shell = Arrays.copyOf(shell, cap);
            step = Arrays.copyOf(step, cap);
            hmin = Arrays.copyOf(hmin, cap);
            aim = Arrays.copyOf(aim, cap);
            altG = Arrays.copyOf(altG, cap);
            altParent = Arrays.copyOf(altParent, cap);
            altMove = Arrays.copyOf(altMove, cap);
            altStep = Arrays.copyOf(altStep, cap);
            altClosed = Arrays.copyOf(altClosed, cap);
            altEdits = Arrays.copyOf(altEdits, cap);
            parent = Arrays.copyOf(parent, cap);
            move = Arrays.copyOf(move, cap);
            mode = Arrays.copyOf(mode, cap);
            edits = Arrays.copyOf(edits, cap);
        }

        private void growMap() {
            long[] oldKey = mapKey;
            int[] oldRow = mapRow;
            int cap = oldKey.length << 1;
            mapKey = new long[cap];
            mapRow = new int[cap];
            Arrays.fill(mapRow, -1);
            mapMask = cap - 1;
            mapGrowAt = cap * 3 / 4;
            for (int i = 0; i < oldRow.length; i++) {
                int row = oldRow[i];
                if (row == -1) continue;
                long k = oldKey[i];
                int slot = slotFor(k, mapMask);
                while (mapRow[slot] != -1) slot = (slot + 1) & mapMask;
                mapKey[slot] = k;
                mapRow[slot] = row;
            }
        }

        /** Murmur3 64-bit finalizer → slot; spreads BlockPos-packed longs (low bits = y, then z). */
        private static int slotFor(long k, int mask) {
            k ^= k >>> 33;
            k *= 0xff51afd7ed558ccdL;
            k ^= k >>> 33;
            k *= 0xc4ceb9fe1a85ec53L;
            k ^= k >>> 33;
            return (int) k & mask;
        }
    }

    /**
     * Search a walkable path from {@code startFloor} to {@code goalFloor} (both floor cells) for the
     * default {@link BotCaps}. See {@link #findPath(NavGridView, BlockPos, BlockPos, BotCaps)}.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor) {
        return findPath(grid, startFloor, goalFloor, BotCaps.DEFAULT, null);
    }

    /**
     * Search for a walkable path from {@code startFloor} to {@code goalFloor} (both floor cells) given the
     * bot's {@code caps}, unbounded over the loaded grid. See
     * {@link #findPath(NavGridView, BlockPos, BlockPos, BotCaps, RegionBound)}.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps) {
        return findPath(grid, startFloor, goalFloor, caps, null);
    }

    /**
     * Search for a walkable path from {@code startFloor} to {@code goalFloor} (both floor cells) given
     * the bot's {@code caps}. Returns {@code null} if the bot isn't standing on built ground, or no path
     * is found within the loaded grid / expansion budget. The goal is reached when within 1 block
     * horizontally and 2 vertically of {@code goalFloor} (so the owner needn't be standing on a perfectly
     * walkable cell for the bot to arrive next to them).
     *
     * <p>When {@code bound} is non-null the search is confined to that corridor (HPA-IMPLEMENTATION.md §9):
     * a candidate cell outside the box is never relaxed, so the region tier's sliding window can keep the
     * block-A* from flooding off the skeleton (the pillar fix — see {@link RegionBound}). The {@code bound}
     * does NOT gate the start cell (interned directly) and the caller must keep the goal/target inside the
     * box, or the search can never reach it. {@code null} bound = the historical unbounded behaviour.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound bound) {
        return findPath(grid, startFloor, goalFloor, caps, bound, null);
    }

    /**
     * As {@link #findPath(NavGridView, BlockPos, BlockPos, BotCaps, RegionBound)}, additionally threading the
     * live bot's per-pathfind inventory feasibility snapshot {@code inventory} (PRD §10 Phase 1b/1c) into the
     * {@link MovementContext} — so the break/place gates also account for the bot's REAL carried tools +
     * blocks (see {@link MovementContext#setInventory}). {@code null} (every existing caller, the headless
     * benchmarks, {@code /bot trace}) leaves the gates in their historical caps-only mode, so behaviour is
     * unchanged until a bot supplies a snapshot. The snapshot is read ONCE here into the context before the
     * loop; the hot path then reads its primitives, never the live inventory (HOT-PATH-NO-ALLOC).
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound bound,
                                         MovementContext.InventoryView inventory) {
        // Confinement and the cuboid growth-cap default to the SAME bound (the historical corridor double-duty).
        return findPath(grid, startFloor, goalFloor, caps, bound, bound, inventory);
    }

    /**
     * As above, but with the search <b>confinement</b> ({@code confineBound}) decoupled from the cuboid
     * <b>growth cap</b> ({@code cuboidBound}). {@code confineBound == null} runs an UNCONFINED full-grid search
     * — the region tier's sliding-window targets are near (~3 regions), so distance + the node budget bound it
     * without a corridor, and removing the corridor lets the block-A* take the REAL route to the target even
     * when it must wander a few regions off the coarse skeleton (the skeleton is a hint, not a cage). A non-null
     * {@code cuboidBound} still caps macro-cuboid growth so a flat world can't grow one unbounded. Passing the
     * two equal reproduces the old corridor behaviour; both {@code null} = unbounded + no macros (bench/trace).
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory, MODE_AUTO);
    }

    /** {@link #findPath} start-mode override sentinel: derive the start mode from the start cell's geometry
     *  (2-deep water ⇒ {@code MODE_PRONE}, else {@code MODE_STANDING}). Pass an explicit
     *  {@link MovementContext#MODE_STANDING}/{@link MovementContext#MODE_PRONE} to override — the live driver
     *  passes the bot's ACTUAL pose ({@code isSwimming()} ⇒ PRONE) so a replan mid-sprint-swim doesn't lose the
     *  prone state and try to re-initiate (which a bob to 1-deep would otherwise trigger, or worse, get stuck). */
    public static final int MODE_AUTO = -1;

    /**
     * As above, but with an explicit {@code startModeOverride}: when {@code >= 0} it is used as the start
     * node's mode instead of the geometry-derived one ({@link #MODE_AUTO} = derive). The live two-tier driver
     * threads the bot's real pose here; the headless/region-cost/trace callers pass {@code MODE_AUTO}.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory,
                startModeOverride, null);
    }

    /**
     * As above, additionally seeding the search with a splice {@code baseline} ({@link EditSnapshot}) —
     * the not-yet-applied edits of an EARLIER plan this search's result will be spliced after
     * (DESIGN-background-pathfinding.md §7 / DESIGN-portal-route-layer.md §4.3). The baseline is folded
     * into the per-pop {@link PathEdits} rebuild AFTER the {@code cameFrom}-chain walk, so the in-search
     * path's own edits shadow it (latest-wins) and every movement — and the cuboid extractor, which reads
     * the same {@link PathEdits} — prices the world as it will be at the splice boundary. {@code null}
     * (every non-spliced caller) is byte-identical to the overload above: one perfectly-predicted compare
     * per pop, nothing on any per-read path. Deliberately NOT visible to the one-shot
     * {@link GoalForcedCost#probe} / cuboid-view construction before the loop (heuristic-premium inputs
     * only — a baseline near the goal skews the premium, never correctness).
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride,
                                         EditSnapshot baseline) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory,
                startModeOverride, baseline, 0L, null);
    }

    /**
     * As above, additionally threading the region-informed cost-to-goal heuristic field ({@code regionField},
     * {@link com.orebit.mod.pathfinding.regionpathfinder.RegionPathfinder#costToGoalField} — a topology-aware
     * lower bound the {@code Relaxer} {@code max}es against the octile so the search is pulled along the region
     * skeleton and out of dead-end floods). {@code null} (headless / bench / non-region callers) is byte-identical
     * to the overload above. Built on the tick thread (it reads the region grid / nav sections) and carried
     * read-only onto the async {@link com.orebit.mod.pathfinding.async.SearchRequest}.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride,
                                         EditSnapshot baseline,
                                         com.orebit.mod.pathfinding.regionpathfinder.RegionCostField regionField) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory,
                startModeOverride, baseline, 0L, regionField);
    }

    /**
     * As above, additionally bounding the search by <b>wall-clock</b> ({@code budgetNanos > 0}) — the
     * time-based cap (DESIGN-background-pathfinding.md §6, the Baritone model). The deadline is checked
     * every 256 pops (one mask+branch per pop, a {@code nanoTime} call 1/256 pops); on expiry the search
     * takes the exact budget-exhausted path the node cap takes today (best-so-far PARTIAL via
     * {@code PARTIAL_PATH} + the irreversibility guard, or null). {@code caps.maxNodes} still applies as
     * the memory backstop, and {@code 0} (every sync/bench/test caller) is byte-identical node-cap-only
     * behaviour — which keeps benchmarks and unit tests timing-independent (a COMPLETED search under
     * deadline is identical to an uncapped one; only where a partial truncates is timing-dependent, and
     * partials are replanned at the next boundary by construction).
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride,
                                         EditSnapshot baseline, long budgetNanos) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory,
                startModeOverride, baseline, budgetNanos, null);
    }

    /**
     * As above, additionally threading the region-informed cost-to-goal heuristic {@code regionField} (see the
     * {@code (…, baseline, regionField)} overload). {@code null} {@code regionField} is byte-identical to the
     * pre-region-heuristic search. Uses the {@link #DEFAULT_GOAL_TOL_XZ default} goal tolerance.
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride,
                                         EditSnapshot baseline, long budgetNanos,
                                         com.orebit.mod.pathfinding.regionpathfinder.RegionCostField regionField) {
        return findPath(grid, startFloor, goalFloor, caps, confineBound, cuboidBound, inventory,
                startModeOverride, baseline, budgetNanos, regionField,
                DEFAULT_GOAL_TOL_XZ, DEFAULT_GOAL_TOL_Y);
    }

    /** The historical goal-arrival tolerance: within 1 block horizontally / 2 vertically counts as reached —
     *  right for "get NEAR this cell" goals (window portals, follow, mining reach). Callers whose "done" is
     *  standing ON the exact cell (drop pickup) pass 0/0 instead (s52: the tolerance is the CALLER's
     *  definition of done, not the search's — the reached-vs-done decoupling). */
    public static final int DEFAULT_GOAL_TOL_XZ = 1;
    public static final int DEFAULT_GOAL_TOL_Y = 2;

    /**
     * As above with an explicit goal-arrival tolerance ({@code goalTolXZ}/{@code goalTolY} — the Chebyshev
     * box around {@code goalFloor} whose entry ends the search). This is the deepest overload — every other
     * delegates here. {@code (1, 2)} reproduces the historical behaviour byte-for-byte; {@code (0, 0)} makes
     * the search land ON the exact goal cell (drop collection — standing adjacent leaves the item outside
     * the pickup box, the stare-at-the-drop bug).
     */
    public static BlockPathPlan findPath(NavGridView grid, BlockPos startFloor, BlockPos goalFloor,
                                         BotCaps caps, RegionBound confineBound, RegionBound cuboidBound,
                                         MovementContext.InventoryView inventory, int startModeOverride,
                                         EditSnapshot baseline, long budgetNanos,
                                         com.orebit.mod.pathfinding.regionpathfinder.RegionCostField regionField,
                                         int goalTolXZ, int goalTolY) {
        final long t0 = System.nanoTime();
        LAST_EXPANSIONS_TL.get()[0] = 0; // reset the instrumentation seam (covers the early no-start-ground return)
        LAST_PARTIAL_TL.get()[0] = false;
        LAST_BUDGET_HIT_TL.get()[0] = false;
        LAST_REALIZED_TL.get().reset();
        final int sx = startFloor.getX(), sy = startFloor.getY(), sz = startFloor.getZ();
        final int gx = goalFloor.getX(), gy = goalFloor.getY(), gz = goalFloor.getZ();

        // Bot must be on built ground for the grid-based search to mean anything.
        if (!grid.built(sx, sy, sz)) {
            if (LOG_TIMING) logTiming(t0, 0, false, "no-start-ground", sx, sy, sz, gx, gy, gz);
            return null;
        }

        // Long-lived trace sinks (the headless autotest) rotate TRACE_OUT here, once per search — see
        // TRACE_SEARCH_START. Null for /bot trace and in normal play; the whole block is TRACE-gated.
        if (TRACE) {
            java.util.function.BiConsumer<BlockPos, BlockPos> roll = TRACE_SEARCH_START;
            if (roll != null) roll.accept(startFloor, goalFloor);
        }

        // Read the configurable search params into search-start locals ONCE — the hot loop's budget test
        // (below) and the heuristic weight (on the Relaxer) then read a local / a final field, not a
        // BotCaps accessor per node. Guarded so a mis-configured caps can never disable the backstop:
        // a non-positive maxNodes falls back to the historical default. In TIME mode (budgetNanos != 0)
        // the wall clock is the binding limit and the node cap becomes the pure MEMORY backstop — the
        // config's maxNodes (default 10k ≈ 4–15 ms warm) would otherwise always bind BEFORE a 40 ms
        // budget, silently reducing the time cap to the node cap (review finding).
        final int maxNodes = budgetNanos != 0L ? TIME_MODE_NODE_BACKSTOP
                : (caps.maxNodes() > 0 ? caps.maxNodes() : BotCaps.DEFAULT_MAX_NODES);

        final MovementContext ctx = new MovementContext(grid, caps);
        ctx.setInventory(inventory); // null in the historical / headless / trace paths (caps-only gates)
        // Start mode: the caller's explicit override wins (the live driver passes the bot's real pose, so a
        // replan mid-sprint-swim stays PRONE instead of re-deriving STANDING from a bob and re-initiating).
        // MODE_AUTO falls back to geometry: PRONE only if the start cell is 2-deep water (feet + head water),
        // where the bot would already be submerged-swimming; otherwise STANDING.
        final int startMode = startModeOverride >= 0 ? startModeOverride
                : ((ctx.built(sx, sy + 1, sz) && ctx.water(sx, sy + 1, sz)
                        && ctx.built(sx, sy + 2, sz) && ctx.water(sx, sy + 2, sz))
                    ? MovementContext.MODE_PRONE : MovementContext.MODE_STANDING);
        final long startKey = key(sx, sy, sz, startMode);

        // Macro-movement collapse (MACRO-IMPLEMENTATION.md §8): builds a per-search cuboid view over the SAME
        // PathEdits the movements read (capped by cuboidBound so a flat world can't grow one unbounded), wires
        // it + the goal onto the context, and probes the goal's faces once for the admissible forced-build
        // heuristic premium (§7). A null cuboidBound (bench / raw trace) gets no view → plain micro steps. NOTE
        // cuboidBound is independent of confineBound: an UNCONFINED search (confineBound == null) still gets
        // capped macros.
        final NavGridCuboidsView cuboids = (MACRO_MOVES && cuboidBound != null)
                ? new NavGridCuboidsView(grid, ctx.pathEdits(), cuboidBound) : null;
        // Primary travel axis P (Option B): the dominant start→goal approach axis, so
        // only the movements travelling P extract a cuboid per node (the other axes take their micro step) —
        // pinning per-node extraction to one axis instead of up to three. argmax(|dx|,|dy|,|dz|) with tie-break
        // X > Z > Y (the kept axis then also has the best linear-scan locality — X is the contiguous grid axis,
        // Y the worst). Computed once here where start + goal are both in hand.
        final int macroAxis = primaryAxis(sx, sy, sz, gx, gy, gz);
        ctx.setMacro(cuboids, gx, gy, gz, macroAxis);
        final GoalForcedCost.Forced forced = new GoalForcedCost.Forced();
        // Start coords let the probe exclude the goal face on the FAR side of the goal along the dominant
        // start→goal axis (only approachable after passing the goal — a standable far face would zero the
        // premium and re-open the ground flood). The probe re-derives the dominant axis itself (same
        // argmax + X>Z>Y tie-break as primaryAxis above) rather than taking macroAxis, keeping the two
        // consumers' semantics independent.
        GoalForcedCost.probe(cuboids, sx, sy, sz, gx, gy, gz, caps, ctx.pillarPlaceCost(),
                ctx.breakBaseCost(), ctx.miningSnapshot(), forced);

        // Reuse this thread's search state (sized to its high-water mark), wiped to empty — so a steady
        // stream of replans allocates nothing here. First call on a thread pays the initial 512/1024 sizing.
        final Nodes nodes = SEARCH.get();
        nodes.reset();
        final EditPool editPool = EDIT_POOL.get();
        editPool.reset();
        // Per-search edit overlay (see EditOverlay / NavGridView.overlayWrite): each pop writes its diff INTO
        // overlay copies of the touched sections so the movements' reads are raw array reads; begin() also
        // drops any overlays a reused view may still carry.
        final EditOverlay overlay = OVERLAY.get();
        overlay.begin(grid);
        final float hWeight = caps.greedyWeight() >= 1.0f ? caps.greedyWeight() : BotCaps.DEFAULT_GREEDY_WEIGHT;
        Relaxer relaxer = new Relaxer(nodes, editPool, sx, sy, sz, gx, gy, gz, confineBound, forced, hWeight,
                regionField);

        int startRow = nodes.intern(startKey, sx, sy, sz, startMode);
        nodes.g[startRow] = 0f;
        final float startH = relaxer.h(sx, sy, sz);
        nodes.f[startRow] = startH;
        nodes.h[startRow] = startH;
        nodes.push(startRow);

        // Root-node diagnostic (LOG_TIMING-gated, so it fires only for the driver's window searches, not the
        // region tier's leaf-cost mini-searches): enumerate the start cell's candidates with each move's g, the
        // heuristic decomposed into octile + forced-build premium, and f = g + h — so WHY a first move is chosen
        // (e.g. a MineDown out-scoring a Pillar, or a 0 premium far below the goal) is legible. Passive sink, so
        // the open set is untouched.
        if (LOG_TIMING) logRoot(ctx, relaxer, forced, sx, sy, sz, startMode, hWeight, gx, gy, gz);

        final float reexpandMinGain = REEXPAND_MIN_GAIN;
        final boolean shell = SHELL_SCAN;
        int refused = 0;
        final ShellLook look = shell ? SHELL_LOOK.get() : null;
        int expansions = 0;
        int reachedRow = -1;
        // Closest approach (min heuristic among closed nodes) + why the search stopped — the diagnostic
        // for a failed plan: where did it dead-end, and was it walled in or just out of budget?
        float bestH = Float.MAX_VALUE;
        int bestX = sx, bestY = sy, bestZ = sz;
        int bestRow = startRow;     // row of the closest-approach node — the partial-path target on budget exhaustion
        boolean budgetHit = false;

        try {
        while (nodes.heapSize > 0) {
            int current = nodes.pop();

            // Stale queue entry (a better f was found and re-pushed after this entry).
            if (nodes.poppedF > nodes.f[current]) continue;
            // The shell scan can also go from a row's cheapest edge to its second, dearer one
            // (Relaxer.keepOut), so old entries can lie on both sides of f, or equal it twice.
            if (shell && (nodes.poppedF != nodes.f[current] || (nodes.shell[current] & S_CLOSED) != 0)) continue;

            int cx = nodes.x[current], cy = nodes.y[current], cz = nodes.z[current];
            if (isGoal(cx, cy, cz, gx, gy, gz, goalTolXZ, goalTolY)) {
                reachedRow = current;
                break;
            }

            // Shell scan: is this cell refused, or in doubt (then a look at its own moves decides, below)?
            boolean inDoubt = false;
            if (shell) {
                int fl = nodes.shell[current];
                if ((fl & S_REFUSED) != 0) continue;
                if ((fl & S_DONE) == 0 && refused > 0 && relaxer.otherStanceRefused(current)) {
                    nodes.shell[current] = (byte) (fl | S_REFUSED);
                    continue;
                }
                // A new closest approach of the whole search is no flood: only the others are checked.
                inDoubt = nodes.h[current] >= bestH && (fl & S_SHELL) == 0 && relaxer.edge(current) != Relaxer.ALLOWED;
                if (inDoubt && (fl & S_INTERIOR) != 0 && relaxer.edge(current) == Relaxer.GATED) {
                    if (relaxer.keepOut(current)) refused++;
                    continue;
                }
            }

            float h = nodes.h[current]; // the value relax computed for this row (bit-identical, see Nodes.h)
            if (h < bestH) { bestH = h; bestX = cx; bestY = cy; bestZ = cz; bestRow = current; }

            if (TRACE) trace("E " + expansions + " " + cx + " " + cy + " " + cz
                    + " g=" + nodes.g[current] + " f=" + nodes.f[current] + " via="
                    + (nodes.move[current] < 0 ? "start"
                            : MovementRegistry.TIER1.get(nodes.move[current]).getClass().getSimpleName()));

            // Wall-clock deadline (async searches only; budgetNanos == 0 elsewhere): checked every 256 pops,
            // with the loop-invariant budgetNanos test FIRST so the sync path pays one register compare per
            // pop (loop-unswitchable by the JIT) and never evaluates the mask; nanoTime is paid 1/256 pops
            // on timed searches only. Same budget-exhausted semantics as the node cap below (PARTIAL/null).
            if (budgetNanos != 0L && (expansions & 255) == 0 && System.nanoTime() - t0 > budgetNanos) {
                budgetHit = true;
                break;
            }
            if (++expansions > maxNodes) { budgetHit = true; break; }

            // Rebuild the planned-edit diff for the path to THIS node, so the movements below read the
            // world as it will be when the bot stands here (the blocks the preceding moves place/break),
            // not just the live grid. Per-path, not global (see PathEdits); skipped wholesale until the
            // search has produced any edit, so plain follows pay nothing.
            PathEdits pathEdits = ctx.pathEdits();
            pathEdits.reset();
            overlay.restore(); // undo the previous pop's overlay writes (reverse order) before this pop's
            if (relaxer.anyEdits) {
                for (int n = current; n != -1; n = nodes.parent[n]) {
                    StepEdits e = nodes.edits[n];
                    if (e != null) pathEdits.add(e); // collected current->root; the overlay replays this
                }                                    // same pending list root->current (last-wins == first-seen-wins)
            }
            // Splice baseline seed (DESIGN-background-pathfinding.md §7): appended AFTER the chain walk so
            // the path's own edits shadow it, and OUTSIDE the anyEdits gate — a seeded search must see the
            // baseline before it has produced any edit of its own. Null (every non-spliced search) = one
            // perfectly-predicted compare per pop.
            if (baseline != null) pathEdits.addSnapshot(baseline);
            // Write the diff into the grid view's overlay so every read below is a raw grid read; the per-read
            // layered fold (MovementContext.layered) is the fallback for a diff the overlay cannot represent.
            ctx.setLayered(!pathEdits.isEmpty() && (!EDIT_OVERLAY || !overlay.apply(grid, baseline, pathEdits)));

            relaxer.current = current;
            relaxer.currentG = nodes.g[current];
            nodes.minGain[current] = reexpandMinGain;   // expanded from here on
            int curMode = nodes.mode[current];
            relaxer.currentMode = curMode; // default dest mode for ordinary (mode-preserving) accepts
            ctx.setMode(curMode);          // surfaced to each movement's candidates() for mode-gating
            // Read-census pop boundary (ReadCensus — counts only, erased when the instrument is off). Opened
            // BEFORE the prologue so its three resolves are attributed to the prologue slot rather than
            // to whichever movement happens to run first.
            if (ReadCensus.ENABLED) ReadCensus.beginPop(cx, cy, cz, !pathEdits.isEmpty());
            // The ENTIRE shared per-pop prologue and its whole cost: resolve the node's own floor/feet/head
            // slots ONCE (three packedAt resolves, diff-aware — the overlay/layered state above is set) into
            // MovementContext's resident node fields (nodeFloorDesc() & co.), seed the lazy mining-stance
            // derivation from them, and derive the §2b exit-openable verdict for Traverse/Ascend/Descend
            // (an intact door OPEN *or* CLOSED / an open trapdoor in the feet cell, plus an open trapdoor
            // panel in the HEAD cell) from the same residents. Every movement below reads its own-cell
            // takeoff facts from those residents instead of re-resolving them.
            ctx.setNode(cx, cy, cz);
            ctx.setCurrentDoorEdge();
            if (shell) {
                if (inDoubt) {
                    if ((nodes.shell[current] & S_INTERIOR) != 0 || look.isInterior(ctx, cx, cy, cz, relaxer)) {
                        nodes.shell[current] |= S_INTERIOR;
                        relaxer.noteInterior();
                        final int par = nodes.parent[current];
                        if (nodes.aim[par] != nodes.aim[par]) {
                            // Expanded before the search met an interior cell, so what its moves offer was not noted.
                            // The step from there was cheap and so edit-free: the planned edits are the same.
                            ctx.setMode(nodes.mode[par]);
                            ctx.setNode(nodes.x[par], nodes.y[par], nodes.z[par]);
                            ctx.setCurrentDoorEdge();
                            nodes.aim[par] = look.aim(ctx, nodes.x[par], nodes.y[par], nodes.z[par], nodes.h[par], relaxer);
                            ctx.setMode(curMode);
                            ctx.setNode(cx, cy, cz);
                            ctx.setCurrentDoorEdge();
                        }
                        if (relaxer.edge(current) == Relaxer.GATED) {
                            if (relaxer.keepOut(current)) refused++;
                            if (TRACE) trace("  SHELL interior");
                            if (ReadCensus.ENABLED) ReadCensus.endPop();
                            continue;
                        }
                    } else {
                        nodes.shell[current] |= S_SHELL;
                    }
                }
                relaxer.expandShell(h);
            }
            // TIER1 dispatch, UNROLLED: 21 direct calls on the concrete final singletons, in EXACTLY the
            // TIER1 order (tie priority — MovementRegistry's "order matters" rule; pinned by
            // UnrolledDispatchOrderTest against TIER1_UNROLLED, so edit the three together). Same mechanism
            // as docs/Optimizations/01_block_reading.md §4 "Avoiding megamorphism": one call site per concrete
            // receiver class, so every site is monomorphic and statically bound (the classes are final;
            // SprintSwim's candidates() is never overridden) instead of one 21-receiver invokeinterface the
            // JIT can only itable-dispatch. `relaxer.move` / the ReadCensus hook are the old per-iteration
            // prologue, verbatim.
            relaxer.move = 0;  if (ReadCensus.ENABLED) ReadCensus.move(0);  MovementRegistry.TRAVERSE.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 1;  if (ReadCensus.ENABLED) ReadCensus.move(1);  MovementRegistry.DIAGONAL.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 2;  if (ReadCensus.ENABLED) ReadCensus.move(2);  MovementRegistry.ASCEND.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 3;  if (ReadCensus.ENABLED) ReadCensus.move(3);  MovementRegistry.DESCEND.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 4;  if (ReadCensus.ENABLED) ReadCensus.move(4);  MovementRegistry.FALL.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 5;  if (ReadCensus.ENABLED) ReadCensus.move(5);  MovementRegistry.PILLAR.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 6;  if (ReadCensus.ENABLED) ReadCensus.move(6);  MovementRegistry.MINE_DOWN.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 7;  if (ReadCensus.ENABLED) ReadCensus.move(7);  MovementRegistry.SWIM.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 8;  if (ReadCensus.ENABLED) ReadCensus.move(8);  MovementRegistry.SPRINT_SWIM.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 9;  if (ReadCensus.ENABLED) ReadCensus.move(9);  MovementRegistry.START_SPRINT_SWIM.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 10; if (ReadCensus.ENABLED) ReadCensus.move(10); MovementRegistry.SURFACE.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 11; if (ReadCensus.ENABLED) ReadCensus.move(11); MovementRegistry.CLIMB.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 12; if (ReadCensus.ENABLED) ReadCensus.move(12); MovementRegistry.PARKOUR.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 13; if (ReadCensus.ENABLED) ReadCensus.move(13); MovementRegistry.DIAGONAL_PARKOUR.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 14; if (ReadCensus.ENABLED) ReadCensus.move(14); MovementRegistry.WALK_OFF.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 15; if (ReadCensus.ENABLED) ReadCensus.move(15); MovementRegistry.DIAGONAL_SPRINT_SWIM.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 16; if (ReadCensus.ENABLED) ReadCensus.move(16); MovementRegistry.RIDE_BUBBLE_COLUMN.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 17; if (ReadCensus.ENABLED) ReadCensus.move(17); MovementRegistry.END_SPRINT_SWIM.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 18; if (ReadCensus.ENABLED) ReadCensus.move(18); MovementRegistry.EXIT_WATER.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 19; if (ReadCensus.ENABLED) ReadCensus.move(19); MovementRegistry.DIAGONAL_ASCEND.candidates(ctx, cx, cy, cz, relaxer);
            relaxer.move = 20; if (ReadCensus.ENABLED) ReadCensus.move(20); MovementRegistry.DIAGONAL_DESCEND.candidates(ctx, cx, cy, cz, relaxer);
            if (relaxer.interiorSeen) relaxer.closeAim();
            if (ReadCensus.ENABLED) ReadCensus.endPop();
        }
        } finally {
            // Undo the last pop's writes and hand the section copies back; the post-search diagnostic reads
            // (explainFailure re-runs the best node's candidates) keep seeing the last diff through the
            // per-read fold, exactly as before the overlay existed.
            overlay.end(grid);
            ctx.setLayered(true);
        }

        // Defensive close + the per-search tally. Today every opened pop is closed by the loop's own endPop
        // (the goal/budget breaks all sit ABOVE beginPop), but a future early-exit inside the movement loop
        // would otherwise strand a pop's scratch; endPop is a no-op when none is open, and beginPop closes a
        // stranded one anyway, so double-counting is impossible either way.
        if (ReadCensus.ENABLED) { ReadCensus.endPop(); ReadCensus.endSearch(); }

        LAST_EXPANSIONS_TL.get()[0] = expansions; // instrumentation seam — the just-finished search's node count
        LAST_SHELL_REFUSED_TL.get()[0] = refused;
        final PullStats pull = LAST_PULL_TL.get();
        pull.set(0, 0, 0f, 0L);
        LAST_BUDGET_HIT_TL.get()[0] = budgetHit;  // telemetry: was the search bound by its node/time cap
        if (RELAX_CENSUS && (++censusCalls & 255) == 0) {
            System.out.print(relaxCensusReport());
            Arrays.fill(CENSUS_NEW, 0L); Arrays.fill(CENSUS_OK, 0L); Arrays.fill(CENSUS_WORSE, 0L);
            Arrays.fill(CENSUS_WORSE_BY_BASE, 0L); Arrays.fill(CENSUS_CORRIDOR, 0L);
        }

        if (reachedRow == -1) {
            if (Debug.ENABLED) explainFailure(ctx, relaxer, sx, sy, sz, gx, gy, gz, expansions, budgetHit, bestX, bestY, bestZ, confineBound);
            // Partial-path return: when the BUDGET (not connectivity) stopped the search and it made real
            // progress toward the goal, return the path to the closest-approach node so the bot moves forward
            // and replans from there — converging on a goal a single bounded search can't reach in one shot.
            // A search that EXHAUSTED the heap (walled in) returns null instead: the closest cell is all it can
            // reach, so moving there and replanning would just re-fail (and keeps the FAIL signal visible).
            final float startGeo = octile(sx, sy, sz, gx, gy, gz, 1.0f);
            // Geometric partial endpoint: on budget-hit the partial commits to the explored row geometrically
            // CLOSEST to the target by the same unweighted 3D octile the progress gate below uses — NOT
            // best-by-relaxer.h, which the region cost field / forced premium / tie-break contaminate (a
            // swim-flood can reduce relaxer.h without getting geometrically closer, inching a partial along the
            // wrong attractor forever). The scan covers ALL explored rows — popped AND relaxed-never-popped —
            // which subsumes the old start-children seed (the 2026-07-06 buried-target incident): every row but
            // startRow is a Movement-emitted occupiable destination with a valid parent chain, so committing to
            // an arbitrary one introduces no new terminal-node class (reconstruct/lastReversibleRow walk any
            // chain). Runs ONLY here (budget-hit null-return path), never per pop. Deterministic tie-break:
            // strictly smaller octile wins; on an exact tie, smaller g; on a g tie, the lower row index (the
            // ascending scan keeps the first). The parent<0 skip is defensive — reconstruct() needs a chain.
            if (PARTIAL_PATH && budgetHit) {
                int   geoRow = startRow;
                float geoBest = startGeo;
                float geoBestG = 0f;
                final int n = nodes.count;
                for (int r = 0; r < n; r++) {
                    if (r == startRow || nodes.parent[r] < 0) continue;
                    final float d = octile(nodes.x[r], nodes.y[r], nodes.z[r], gx, gy, gz, 1.0f);
                    if (d < geoBest || (d == geoBest && geoRow != startRow && nodes.g[r] < geoBestG)) {
                        geoBest = d; geoBestG = nodes.g[r]; geoRow = r;
                    }
                }
                bestRow = geoRow;
            }
            // #5 partial-invalidation: judge the terminus's PROGRESS by the same unweighted 3D-octile GEOMETRIC
            // distance, in the SAME tick units as PARTIAL_MIN_PROGRESS — a terminus that is not geometrically
            // closer to the target suppresses the partial → null → BLOCKED → the region-crossing invalidation
            // fires.
            if (PARTIAL_PATH && budgetHit && bestRow != startRow
                    && (startGeo - octile(nodes.x[bestRow], nodes.y[bestRow], nodes.z[bestRow], gx, gy, gz, 1.0f))
                            > PARTIAL_MIN_PROGRESS) {
                // Irreversibility guard: don't commit a partial past a move the bot can't undo (§IRREVERSIBLE_GUARD).
                // Truncate to the last cell before the first unclimbable drop, then re-check that the (shorter)
                // commit still makes real geometric progress — if not, suppress the partial entirely (bot stays put).
                int commitRow = IRREVERSIBLE_GUARD
                        ? lastReversibleRow(ctx, nodes, startRow, bestRow, caps) : bestRow;
                if (commitRow != startRow) {
                    float commitGeo = octile(nodes.x[commitRow], nodes.y[commitRow], nodes.z[commitRow], gx, gy, gz, 1.0f);
                    if ((startGeo - commitGeo) > PARTIAL_MIN_PROGRESS) {
                        BlockPathPlan partial = reconstruct(grid, nodes, startRow, commitRow);
                        LAST_PARTIAL_TL.get()[0] = true;
                        // Tag: "-irrev" = the guard truncated the commit to an ancestor of the geometric endpoint.
                        if (LOG_TIMING) logTiming(t0, expansions, relaxer.anyEdits,
                                "PARTIAL-" + partial.size() + "wp"
                                        + (commitRow != bestRow ? "-irrev" : ""),
                                sx, sy, sz, gx, gy, gz);
                        return partial;
                    }
                }
            }
            // Edge-realization blame (Fix A): every null return with real exploration becomes a BLOCKED result
            // upstream, so collect the region crossings this search DID realize for the driver's blame walk
            // (PathPlan.blameHop). Start-dead (≤1 expansion) proves nothing and skips the scan; a returned
            // PARTIAL/FOUND never pays it.
            if (expansions > 1) collectRealizedCrossings(nodes, LAST_REALIZED_TL.get());
            if (LOG_TIMING) logTiming(t0, expansions, relaxer.anyEdits,
                    budgetHit ? "FAIL-budget" : "FAIL-exhausted", sx, sy, sz, gx, gy, gz);
            return null;
        }

        // A partial is not pulled: it is walked for a moment and replanned.
        if (STRING_PULL && refused > 0) {
            final long p0 = System.nanoTime();
            final StringPull puller = StringPull.ofThread();
            reachedRow = puller.pull(nodes, startRow, reachedRow, ctx, baseline, confineBound, regionField, hWeight,
                    Math.min(StringPull.NODE_CAP, maxNodes - expansions), budgetNanos != 0L ? t0 + budgetNanos : 0L);
            pull.set(puller.expansions, puller.cuts, puller.saved, System.nanoTime() - p0);
        }
        BlockPathPlan plan = reconstruct(grid, nodes, startRow, reachedRow);
        if (LOG_TIMING) logTiming(t0, expansions, relaxer.anyEdits,
                "FOUND-" + plan.size() + "wp" + (pull.cuts > 0 ? " pulled(cuts=" + pull.cuts + " saved=" + pull.saved
                        + " nodes=" + pull.expansions + " us=" + pull.nanos / 1000 + ")" : ""), sx, sy, sz, gx, gy, gz);
        return plan;
    }

    private static final ThreadLocal<ShellLook> SHELL_LOOK = ThreadLocal.withInitial(ShellLook::new);

    /** A look at the moves of the node the context stands at. Relaxes nothing. */
    private static final class ShellLook implements PassiveListener {
        private static final List<Movement> TIER1 = MovementRegistry.TIER1;
        private int x, y, z, ways;
        private boolean stanceChange;
        private Relaxer aiming;             // set while looking for progress instead of ways
        private float fromH, best;

        /** {@link BlockPathfinder#isInterior} for the node, from its real moves. */
        boolean isInterior(MovementContext ctx, int x, int y, int z, Relaxer relaxer) {
            this.x = x; this.y = y; this.z = z;
            ways = 0; stanceChange = false;
            final float g = relaxer.beginLook(this);
            try {
                // On land three quick refusals settle it. Up and down past the same corner is something only this move
                // offers, and without all eight corners only a stance change can make the cell interior.
                MovementRegistry.DIAGONAL_SPRINT_SWIM.candidates(ctx, x, y, z, relaxer);
                if ((ways & ALL_CORNERS) != ALL_CORNERS) {
                    MovementRegistry.START_SPRINT_SWIM.candidates(ctx, x, y, z, relaxer);
                    MovementRegistry.END_SPRINT_SWIM.candidates(ctx, x, y, z, relaxer);
                    if (!stanceChange) return false;
                }
                for (int i = 0, n = TIER1.size(); i < n; i++) TIER1.get(i).candidates(ctx, x, y, z, relaxer);
                return BlockPathfinder.isInterior(ways, stanceChange);
            } finally {
                relaxer.endLook(g);
            }
        }

        /** {@link Nodes#aim} for the node. */
        float aim(MovementContext ctx, int x, int y, int z, float h, Relaxer relaxer) {
            this.x = x; this.y = y; this.z = z;
            aiming = relaxer; fromH = h; best = 0f;
            final float g = relaxer.beginLook(this);
            try {
                for (int i = 0, n = TIER1.size(); i < n; i++) TIER1.get(i).candidates(ctx, x, y, z, relaxer);
                return relaxer.aimFor(best);
            } finally {
                relaxer.endLook(g);
                aiming = null;
            }
        }

        @Override public void beginMove(Movement m) { }
        @Override public void candidate(int nx, int ny, int nz, float cost, EditScratch edits, int mode) {
            final int dx = nx - x, dy = ny - y, dz = nz - z, via = via(dx, dy, dz, cost, edits != null && edits.hasEdits());
            if (via == VIA_IN_PLACE) stanceChange = true;
            else if (via == VIA_CHEAP && aiming == null) ways |= wayBit(dx, dy, dz);
            else if (via == VIA_CHEAP) best = Math.max(best, progress(fromH - aiming.h(nx, ny, nz), dx, dy, dz));
        }
        @Override public void endMove(Movement m) { }
    }

    /** Squared progress per squared block of a step that lowers h by {@code gain}. */
    private static float progress(float gain, int dx, int dy, int dz) {
        return gain > 0f ? gain * gain / (dx * dx + dy * dy + dz * dz) : 0f;
    }

    private static int via(int dx, int dy, int dz, float cost, boolean edits) {
        final int d2 = dx * dx + dy * dy + dz * dz;
        return d2 == 0 ? VIA_IN_PLACE
                : cost * cost <= SHELL_CHEAP_TICKS_PER_BLOCK * SHELL_CHEAP_TICKS_PER_BLOCK * d2 && !edits
                        ? VIA_CHEAP : VIA_START;
    }

    /**
     * One INFO line of search timing: nodes expanded, wall-clock spent, the derived ns/node, whether the
     * path carried any break/place edits ({@code +edits}, which cost more per node), the result, and the
     * endpoints. {@code System.nanoTime()} captures the whole search incl. the per-call map allocations.
     */
    private static void logTiming(long t0, int expansions, boolean edits, String result,
                                  int sx, int sy, int sz, int gx, int gy, int gz) {
        long ns = System.nanoTime() - t0;
        String perNode = expansions > 0 ? String.format("%.0f", (double) ns / expansions) : "-";
        OrebitCommon.LOGGER.info(
                "[Orebit] path TIMING: {} nodes in {} us ({} ns/node){} -> {}  ({},{},{})->({},{},{})",
                expansions, String.format("%.1f", ns / 1000.0), perNode, edits ? " +edits" : "",
                result, sx, sy, sz, gx, gy, gz);
    }

    /**
     * The {@link CandidateSink} the search hands each movement: it relaxes every emitted destination
     * cell against the open set, tagging the edge with the movement currently expanding so the plan can
     * carry the chosen move per step.
     */
    /** Per-thread edit overlay scratch (the undo record + write memo) -- see {@link EditOverlay}. */
    private static final ThreadLocal<EditOverlay> OVERLAY = ThreadLocal.withInitial(EditOverlay::new);

    /**
     * A passive observer of the candidates a movement emits, driven THROUGH the search's {@link Relaxer} (see
     * {@link Relaxer#drivePassive}) instead of being a second {@link CandidateSink} implementor. Keeping
     * {@code Relaxer} the ONLY implementor in production is what lets the JIT bind every {@code out.accept} /
     * {@code out.canImprove} site inside the movements statically (class-hierarchy analysis, no type guard) —
     * the old {@code RootSink} + {@code explainFailure} lambda made those sites bi-/trimorphic from the first
     * search on. Cold: only the two diagnostics install one; the search loop never runs with one set.
     */
    private interface PassiveListener {
        /** Called before each movement's {@code candidates()} run. */
        void beginMove(Movement m);
        /** One emitted candidate. {@code mode} is the explicit destination mode of a mode-transition accept, or
         *  {@code -1} for a mode-preserving one — exactly what the old RootSink saw through its two overloads.
         *  {@code edits} is the movement's live scratch (possibly with no folds), or {@code null}. */
        void candidate(int x, int y, int z, float cost, EditScratch edits, int mode);
        /** Called after each movement's {@code candidates()} run. */
        void endMove(Movement m);
    }

    private static final class Relaxer implements CandidateSink {
        private final Nodes nodes;
        private final EditPool editPool; // per-search arena for accepted edges' StepEdits (no per-edge alloc)
        private final int sx, sy, sz;   // start (for the straight-line tie-break)
        private final int gx, gy, gz;   // goal
        private final float invLineLen; // 1 / |goal-start| in full 3D (0 when start==goal)
        private final RegionBound bound; // corridor confinement (null = unbounded); rejects out-of-box candidates
        private final GoalForcedCost.Forced forced; // once-per-search goal-cuboid premium (extent 0 = no correction)
        private final float hWeight; // greediness (BotCaps.greedyWeight), read once at search start
        // PROTOTYPE region-informed heuristic (null = off): per-region cost-to-goal, added to h as a topology-aware
        // lower bound so the sky (far-from-goal regions) is deprioritised instead of flooded.
        private final com.orebit.mod.pathfinding.regionpathfinder.RegionCostField regionField;

        int current;        // row being expanded
        float currentG;     // its g (read once per expansion, not per candidate)
        int currentMode;    // its mode (read once per expansion) — the default dest mode for a plain accept
        int move;           // MovementRegistry.TIER1 index currently emitting candidates
        boolean anyEdits;   // has any edge carried break/place edits? (gates the per-pop diff rebuild)
        private final boolean keepExpanded = KEEP_EXPANDED;     // read once per search, like the next one
        private final float reexpandMinGain = REEXPAND_MIN_GAIN;
        private final float reopenMinGain = REOPEN_MIN_GAIN;
        // Passive mode (diagnostics only — null throughout the search loop): every accept overload hands the
        // candidate to the listener and returns BEFORE relax, so nothing in the search state moves. The check
        // sits in the accept overloads (inlined into relax's callers anyway) as one loop-invariant, always-
        // false-in-search field test — the same price as the type guard the second sink class used to cost
        // at every site, minus the guard's deopt cliff.
        PassiveListener listener;

        // ---- shell scan (SHELL_SCAN) ----
        boolean interiorSeen;       // has this search met an interior cell? Until then nothing can be refused
        private float bestProgress; // of the current node's cheap moves (once interiorSeen)
        final float towardSq;       // least progress of a step "towards" the goal, squared, per squared block

        Relaxer(Nodes nodes, EditPool editPool, int sx, int sy, int sz, int gx, int gy, int gz,
                RegionBound bound, GoalForcedCost.Forced forced, float hWeight,
                com.orebit.mod.pathfinding.regionpathfinder.RegionCostField regionField) {
            this.nodes = nodes;
            this.editPool = editPool;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.gx = gx;
            this.gy = gy;
            this.gz = gz;
            this.bound = bound;
            this.forced = forced;
            this.hWeight = hWeight;
            this.regionField = regionField;
            final float full = SHELL_TOWARD * hWeight * H_STRAIGHT;
            this.towardSq = full * full;
            double dlen = Math.sqrt((double) (gx - sx) * (gx - sx)
                    + (double) (gy - sy) * (gy - sy)
                    + (double) (gz - sz) * (gz - sz));
            this.invLineLen = dlen > 1e-6 ? (float) (1.0 / dlen) : 0f;
        }

        /**
         * The search heuristic: weighted 3D-octile distance to the goal (see {@link #octile}) plus the tiny
         * straight-line deviation tie-break. The deviation is the <b>full 3D</b> perpendicular distance from
         * the start→goal line — {@code |(node−start) × (goal−start)| / |goal−start|}, the magnitude of the
         * 3-component cross product — scaled by {@link #H_TIE} so it only orders otherwise-equal-{@code f}
         * nodes (collapsing the open-ground equal-cost plateau, and the vertical pillar-then-ascend vs
         * ascend-then-pillar symmetry the old horizontal-only form left untouched).
         *
         * <p>Finally adds the admissible goal-cuboid forced-build premium (MACRO-IMPLEMENTATION.md §7): the
         * extra cost the octile under-counts when the goal can only be reached by building/digging through a
         * forced uniform region (the principled vertical premium). It is {@code 0} when no face is forced
         * ({@code forced.extent == 0}), so it never perturbs an ordinary search.
         */
        float h(int x, int y, int z) {
            float px = x - sx, py = y - sy, pz = z - sz;       // node relative to start
            float dx = gx - sx, dy = gy - sy, dz = gz - sz;    // goal relative to start (line direction)
            float cx = py * dz - pz * dy;                      // (node−start) × (goal−start)
            float cy = pz * dx - px * dz;
            float cz = px * dy - py * dx;
            float cross = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            float base = octile(x, y, z, gx, gy, gz, hWeight);
            if (regionField != null) {
                float rc = regionField.costAt(x, y + 1, z); // the cell the body is in; (x,y,z) is its floor
                if (rc < com.orebit.mod.pathfinding.regionpathfinder.RegionCostField.UNREACHED) {
                    // rc is this cell's intra-region gradient value — octile(cell→goalward exit) + onward — in
                    // region per-block units (WALK_PER_BLOCK = 1/block); ×H_STRAIGHT (Traverse.FLAT_COST) → block
                    // ticks, ×hWeight to stay commensurate with the greedy-weighted octile. max() keeps the tighter,
                    // topology-aware lower bound, so a sky cell whose region loops back to the goal reads HIGH and
                    // is deprioritised instead of flooded — and the gradient pulls the search toward the exit
                    // rather than flooding the whole region at a flat per-region cost.
                    float hr = hWeight * rc * H_STRAIGHT;
                    if (hr > base) base = hr;
                }
            }
            return base + H_TIE * (cross * invLineLen)
                    + GoalForcedCost.premium(forced, x, y, z, gx, gy, gz);
        }

        /** Mode-preserving, edit-free accept — overridden (not the interface default) so it reaches relax in
         *  one call rather than bouncing through the 5-arg overload. */
        @Override
        public void accept(int nx, int ny, int nz, float cost) {
            if (listener != null) { listener.candidate(nx, ny, nz, cost, null, -1); return; }
            relax(nx, ny, nz, currentMode, cost, null);
        }

        /** Mode-preserving accept (every ordinary move): the destination keeps the expanding node's mode. */
        @Override
        public void accept(int nx, int ny, int nz, float cost, EditScratch scratch) {
            if (listener != null) { listener.candidate(nx, ny, nz, cost, scratch, -1); return; }
            relax(nx, ny, nz, currentMode, cost, scratch);
        }

        /** Mode-transition, edit-free accept — overridden for the same one-hop reason as the 4-arg form. */
        @Override
        public void accept(int nx, int ny, int nz, float cost, int destMode) {
            if (listener != null) { listener.candidate(nx, ny, nz, cost, null, destMode); return; }
            relax(nx, ny, nz, destMode, cost, null);
        }

        /** Mode-transition accept (StartSprintSwim / Surface): the destination lands in {@code destMode}. */
        @Override
        public void accept(int nx, int ny, int nz, float cost, EditScratch scratch, int destMode) {
            if (listener != null) { listener.candidate(nx, ny, nz, cost, scratch, destMode); return; }
            relax(nx, ny, nz, destMode, cost, scratch);
        }

        /**
         * Drive every TIER1 movement from {@code (x,y,z)} with {@code l} observing and NOTHING in the search
         * state touched — the diagnostics' replacement for their own sink classes (see {@link PassiveListener}).
         * The accept overloads short-circuit to the listener. {@link #canImprove} is made to answer {@code true}
         * for every probe (so the movements emit exactly what the old always-{@code true} default sinks saw) by
         * setting {@code currentG = -inf} for the duration: {@code -inf + minCost < g[row]} holds for every
         * finite {@code minCost} and every {@code g[row]} (finite or {@code +inf}), and an absent row is
         * {@code true} already — so the probe stays untouched on the hot path. Every {@code minCost} a movement
         * passes is a finite constant or a finite break/place price (an invariant the probe itself relies on:
         * an infinite bound would be a useless probe). The caller's own ctx mode/node setup is its business —
         * this mirrors what each diagnostic did around its old sink.
         */
        void drivePassive(MovementContext ctx, int x, int y, int z, PassiveListener l) {
            final float savedG = currentG;
            listener = l;
            currentG = Float.NEGATIVE_INFINITY;
            try {
                List<Movement> tier1 = MovementRegistry.TIER1;
                for (int mi = 0, mn = tier1.size(); mi < mn; mi++) {
                    Movement m = tier1.get(mi);
                    l.beginMove(m);
                    m.candidates(ctx, x, y, z, this);
                    l.endMove(m);
                }
            } finally {
                listener = null;
                currentG = savedG;
            }
        }

        /** The work-skipping probe in the expanding node's mode — see {@link BlockPathfinder#CAN_IMPROVE_PROBE}. */
        @Override
        public boolean canImprove(int nx, int ny, int nz, float minCost) {
            return canImprove(nx, ny, nz, currentMode, minCost);
        }

        /**
         * Mode-explicit probe: {@code false} iff a row for {@code (nx,ny,nz,destMode)} exists and
         * {@code currentG + minCost + minGain[row] >= g[row]} — the exact "worse" reject relax would issue for
         * any candidate costing {@code >= minCost}. Creates no row (so a first visit still interns identically), and answers
         * {@code true} under {@link BlockPathfinder#TRACE} so every candidate still reaches relax and the trace's
         * {@code C} lines are byte-identical. The corridor / region-field rejects are deliberately left to relax
         * ({@code true} is always safe; they need no parity here).
         */
        @Override
        public boolean canImprove(int nx, int ny, int nz, int destMode, float minCost) {
            if (!CAN_IMPROVE_PROBE || TRACE) return true;
            int row = nodes.find(key(nx, ny, nz, destMode));
            if (row < 0) return true;
            final float offer = currentG + minCost;
            return offer + nodes.minGain[row] < nodes.g[row]
                    && (offer + reopenMinGain < nodes.g[row] || !staysExpanded(row));
        }

        /** The current node is about to be expanded: store what is needed to judge the edges out of it. */
        void expandShell(float h) {
            final int par = nodes.parent[current];
            nodes.hmin[current] = par < 0 ? h : Math.min(nodes.hmin[par], h);
            nodes.shell[current] |= S_DONE | S_CLOSED;
            // Always, not only once an interior cell is known: edge() asks for the parent's aim from the first pop on,
            // and the array still holds what the thread's last search left there.
            nodes.aim[current] = Float.NaN;
            if (interiorSeen) {
                nodes.altG[current] = Float.POSITIVE_INFINITY;
                bestProgress = 0f;
            }
        }

        /** The search has met an interior cell. */
        void noteInterior() {
            if (interiorSeen) return;
            interiorSeen = true;
            nodes.keepsAlts = true;
            Arrays.fill(nodes.altG, 0, nodes.count, Float.POSITIVE_INFINITY);
        }

        /** All moves of the current node are known. */
        void closeAim() {
            nodes.aim[current] = aimFor(bestProgress);
        }

        /**
         * A step is "towards the goal" if it makes about as much progress as a step can. On a flat floor or at the
         * water surface, under a goal that is mostly above, no cheap move does; there the best ones available count.
         */
        float aimFor(float best) {
            return best >= towardSq ? towardSq : SHELL_TOWARD * SHELL_TOWARD * best;
        }

        float beginLook(PassiveListener look) {
            final float g = currentG;
            listener = look;
            currentG = Float.NEGATIVE_INFINITY;     // see drivePassive
            return g;
        }

        void endLook(float g) {
            listener = null;
            currentG = g;
        }

        /** Does the scan allow an edge into an interior cell? UNSURE: that depends on moves of its parent not yet noted. */
        static final int GATED = 0, UNSURE = 1, ALLOWED = 2;

        int edge(int row) {
            return edge(row, nodes.parent[row], nodes.via(row));
        }

        private int edge(int row, int par, int via) {
            if (via != VIA_CHEAP) return ALLOWED;
            // "Towards the goal": nearer to it than every cell on the path so far, by a step that makes enough progress
            // (aimFor). Without the first test the way back from a far wall counts and refills the volume; without the
            // second, every 45-degree step counts and fills a cone.
            final float hTo = nodes.h[row], gain = nodes.h[par] - hTo;
            if (!(hTo < nodes.hmin[par] && gain > 0f)) return fresh(par) ? ALLOWED : GATED;
            final int dx = nodes.x[row] - nodes.x[par], dy = nodes.y[row] - nodes.y[par], dz = nodes.z[row] - nodes.z[par];
            final int d2 = dx * dx + dy * dy + dz * dz;
            if (gain * gain >= towardSq * d2) return ALLOWED;
            final float aim = nodes.aim[par];
            return gain * gain >= aim * d2 || fresh(par) ? ALLOWED : aim != aim ? UNSURE : GATED;
        }

        /** Was {@code row} entered by the start or an expensive edge (a stance change aside)? */
        private boolean fresh(int row) {
            int via = nodes.via(row);
            while (via == VIA_IN_PLACE) via = nodes.via(row = nodes.parent[row]);
            return via == VIA_START;
        }

        private int altEdge(int row) {
            return edge(row, nodes.altParent[row],
                    nodes.via(row, nodes.altParent[row], nodes.altStep[row], nodes.altEdits[row]));
        }

        /** The interior {@code row} was reached by a gated edge: go back to its second edge, or refuse it (true). */
        boolean keepOut(int row) {
            if (nodes.altG[row] != Float.POSITIVE_INFINITY && ((nodes.shell[row] & S_DONE) != 0
                    || altEdge(row) != GATED)) {
                nodes.useAlt(row);
                if (keepExpanded) nodes.minGain[row] = (nodes.shell[row] & S_CLOSED) != 0 ? reexpandMinGain : 0f;
                return false;
            }
            nodes.shell[row] |= S_REFUSED;
            return true;
        }

        boolean otherStanceRefused(int row) {
            final int twin = nodes.find(key(nodes.x[row], nodes.y[row], nodes.z[row], 1 - nodes.mode[row]));
            return twin >= 0 && (nodes.shell[twin] & S_REFUSED) != 0;
        }

        /**
         * {@code row}, not known to be shell, has an edge and is offered another. An interior cell may only be entered
         * by an edge the scan allows, so the row keeps two edges: the cheapest, and the cheapest one allowed.
         */
        private void keepBoth(int row, int via, float cost, float tentative, boolean take, EditScratch scratch) {
            final int edge = edge(row, current, via);
            if (!take) {
                if (edge != GATED && (nodes.shell[row] & S_CLOSED) == 0 && nodes.via(row) == VIA_CHEAP
                        && betterAlt(row, tentative, edge)) {
                    nodes.setAlt(row, tentative, current, move, cost, false, stored(scratch));
                }
            } else if (edge == ALLOWED) {
                nodes.altG[row] = Float.POSITIVE_INFINITY;
            } else {
                final int was = edge(row);
                if (was != GATED && betterAlt(row, nodes.g[row], was)) {
                    nodes.setAlt(row, nodes.g[row], nodes.parent[row], nodes.move[row], nodes.step[row],
                            (nodes.shell[row] & S_CLOSED) != 0, nodes.edits[row]);
                }
            }
        }

        /** Is an edge of cost {@code g} a better second edge for {@code row}? One that is surely allowed comes first. */
        private boolean betterAlt(int row, float g, int edge) {
            if (nodes.altG[row] == Float.POSITIVE_INFINITY) return true;
            final int have = altEdge(row);
            return edge > have || (edge == have && g < nodes.altG[row]);
        }

        /** The shell scan's part of {@link #relax}, once the search has met an interior cell. True = {@code row} is refused. */
        private boolean refuses(int row, int nx, int ny, int nz, float cost, float tentative, boolean take,
                                EditScratch scratch) {
            final int dx = nx - nodes.x[current], dy = ny - nodes.y[current], dz = nz - nodes.z[current];
            final int via = via(dx, dy, dz, cost, scratch != null && scratch.hasEdits()), fl = nodes.shell[row];
            final boolean isNew = nodes.g[row] == Float.POSITIVE_INFINITY;
            if (via == VIA_CHEAP && bestProgress < towardSq) {
                final float hv = isNew ? h(nx, ny, nz) : nodes.h[row];
                bestProgress = Math.max(bestProgress, progress(nodes.h[current] - hv, dx, dy, dz));
                if (bestProgress >= towardSq) nodes.aim[current] = towardSq;
            }
            if ((fl & S_REFUSED) != 0) {
                if (TRACE) traceCand(nx, ny, nz, cost, "refused");
                return true;
            }
            if (!isNew && (fl & S_SHELL) == 0) keepBoth(row, via, cost, tentative, take, scratch);
            return false;
        }

        private void relax(int nx, int ny, int nz, int destMode, float cost, EditScratch scratch) {
            // Corridor confinement (HPA-IMPLEMENTATION.md §9): never relax a candidate outside the window's
            // box. This is the single choke point through which every discovered cell passes, so one check
            // here confines the whole search without touching any movement. The start cell is interned
            // directly (not via accept), so it is always admitted even at the box edge.
            if (bound != null && !bound.allows(nx, ny, nz)) {
                if (RELAX_CENSUS) CENSUS_CORRIDOR[move]++;
                if (TRACE) traceCand(nx, ny, nz, cost, "corridor");
                return;
            }
            // Boxed-in negative-reachability hard reject (#4/#5, DESIGN-boxed-in-reachability §5): never relax a
            // candidate whose enclosing L0 region a closed harvest flood proved goal-disconnected under these
            // caps. Identical shape to the geometric corridor reject above, keyed on a reachability set instead
            // of a box. isBlocked returns false for EVERY cell unless the field carries a closed-flood INFINITE
            // set (only a post-give-up harvest field does), so on a normal per-search field this is one
            // predictable false branch → byte-identical search (INV BR-3).
            if (regionField != null && regionField.isBlocked(nx, ny + 1, nz)) {
                if (TRACE) traceCand(nx, ny, nz, cost, "infinite");
                return;
            }
            float tentative = currentG + cost;
            long nKey = key(nx, ny, nz, destMode);     // mode is part of the identity → distinct row per mode
            int row = nodes.intern(nKey, nx, ny, nz, destMode);
            if (RELAX_CENSUS) {
                float old = nodes.g[row];
                if (old == Float.POSITIVE_INFINITY) CENSUS_NEW[move]++;
                else if (tentative + nodes.minGain[row] >= old) {
                    CENSUS_WORSE[move]++;
                    if (currentG + CENSUS_BASE[move] >= old) CENSUS_WORSE_BY_BASE[move]++;
                } else CENSUS_OK[move]++;
            }
            // New rows start at +inf, so this also admits first visits; see REEXPAND_MIN_GAIN for minGain.
            final float old = nodes.g[row];
            final boolean take = tentative + nodes.minGain[row] < old
                    && (!keepExpanded || nodes.minGain[row] == 0f || nodes.parent[row] == current
                            || tentative + reopenMinGain < old || savesEdits(row, scratch));
            if (interiorSeen && refuses(row, nx, ny, nz, cost, tentative, take, scratch)) return;
            if (!take) {
                if (TRACE) traceCand(nx, ny, nz, cost, "worse");
                return;
            }
            if (TRACE) traceCand(nx, ny, nz, cost, "OK");

            nodes.step[row] = cost;
            final float hv;
            if (old == Float.POSITIVE_INFINITY) {
                hv = h(nx, ny, nz);
            } else {
                hv = nodes.h[row];
                nodes.shell[row] &= ~S_CLOSED;
            }
            link(row, tentative, hv, scratch);
        }

        /**
         * {@link #KEEP_EXPANDED} refuses every offer to {@code row} that saves no more than {@link #REOPEN_MIN_GAIN}:
         * it is expanded, and no edge of this search edits anything so far.
         */
        private boolean staysExpanded(int row) {
            return keepExpanded && editPool.next == 0 && nodes.minGain[row] > 0f && nodes.parent[row] != current;
        }

        /**
         * Does the way to {@code row} edit the world and the one through the current node, by the offered step, not,
         * counted from where the two split? Walks both back to that point, the longer one first.
         */
        private boolean savesEdits(int row, EditScratch scratch) {
            if (editPool.next == 0 || scratch != null && scratch.hasEdits()) return false;
            int depthOld = 0, depthNew = 0;
            for (int n = nodes.parent[row]; n >= 0; n = nodes.parent[n]) depthOld++;
            for (int n = current; n >= 0; n = nodes.parent[n]) {
                if (n == row) return false;
                depthNew++;
            }
            int a = nodes.parent[row], b = current;
            boolean oldEdits = nodes.edits[row] != null;
            for (; depthOld > depthNew; depthOld--, a = nodes.parent[a]) oldEdits |= nodes.edits[a] != null;
            for (; depthNew > depthOld; depthNew--, b = nodes.parent[b]) if (nodes.edits[b] != null) return false;
            for (; a != b; a = nodes.parent[a], b = nodes.parent[b]) {
                if (nodes.edits[b] != null) return false;
                oldEdits |= nodes.edits[a] != null;
            }
            return oldEdits;
        }

        /** The expanding node becomes {@code row}'s parent by the current move, and the row is queued. */
        private void link(int row, float tentative, float hv, EditScratch scratch) {
            nodes.g[row] = tentative;
            nodes.f[row] = tentative + hv;
            nodes.h[row] = hv;             // stored for the pop's closest-approach test (Nodes.h)
            nodes.parent[row] = current;
            nodes.move[row] = move;
            nodes.edits[row] = stored(scratch);
            if (keepExpanded) nodes.minGain[row] = 0f;      // it waits again, so any saving is free
            nodes.push(row);
        }

        private StepEdits stored(EditScratch scratch) {
            // Record the edits ONLY now that this candidate is an improvement we're keeping — the rejected
            // majority above touched no edit storage at all. Draw a reusable set from the per-search arena
            // and load this candidate's cells into it (no allocation in steady state). Clear any stale set
            // left by a costlier edge so the follower never mines/places blocks the winning move didn't.
            if (scratch != null && scratch.hasEdits()) {
                StepEdits e = editPool.take();
                scratch.copyInto(e);
                // anyEdits gates the per-pop PathEdits diff rebuild, so it tracks WORLD-GEOMETRY edits only.
                // A clutch-only edge (a sink-through water/powder-snow clutch folds no break or place, by
                // design — ClutchModel §Landing) contributes nothing to that diff, and switching the rebuild
                // on for it would cost a whole-chain walk per expansion that provably yields an empty diff.
                // With no clutch set hasGeometryEdits() == hasEdits(), so this is the old unconditional
                // assignment exactly.
                if (scratch.hasGeometryEdits()) anyEdits = true;
                return e;
            }
            return null;
        }

        /** Trace one emitted candidate + its outcome (only when {@link #TRACE}). */
        private void traceCand(int x, int y, int z, float cost, String outcome) {
            trace("  C " + MovementRegistry.TIER1.get(move).getClass().getSimpleName()
                    + " " + x + " " + y + " " + z + " cost=" + String.format("%.2f", cost) + " " + outcome);
        }
    }

    private static boolean isGoal(int x, int y, int z, int gx, int gy, int gz, int tolXZ, int tolY) {
        return Math.abs(x - gx) <= tolXZ && Math.abs(z - gz) <= tolXZ && Math.abs(y - gy) <= tolY;
    }

    /** Bias added to Y before packing it into {@link #key} so the (often-negative) world Y lands in the
     *  unsigned 10-bit field. Covers the full vanilla Y range (−64..320 ⊂ −512..511). */
    private static final int Y_BIAS = 512;

    /**
     * Pack {@code (x,y,z,mode)} into the open-addressed map's 64-bit identity key. The node table stores
     * x/y/z/mode in parallel arrays, so this key is ONLY a hash identity — never decoded back to coordinates.
     * Layout: x in 26 bits | z in 26 bits | (y + {@link #Y_BIAS}) in 10 bits | mode in 2 bits = 64. 26-bit
     * x/z covers the world border (±33M); the biased 10-bit y covers all vanilla Y. Collision-free, so the
     * same cell in two modes maps to two distinct keys (hence two rows), which is the whole point of the
     * {@code (x,y,z,mode)} node.
     */
    static long key(int x, int y, int z, int mode) {
        return ((long) (x & 0x3FFFFFF) << 38)
             | ((long) (z & 0x3FFFFFF) << 12)
             | ((long) ((y + Y_BIAS) & 0x3FF) << 2)
             | (mode & 0x3);
    }

    /**
     * The search's primary travel axis {@code P} (Option B): the axis with the
     * largest start→goal delta — the dominant approach direction whose long uniform runs actually warrant macro
     * collapse. Returns one of {@link Axes#AXIS_X}/{@link Axes#AXIS_Y}/{@link Axes#AXIS_Z}. <b>Tie-break order
     * X &gt; Z &gt; Y</b>: on equal deltas the kept axis also has the best linear-scan locality (X is the
     * contiguous grid axis, Z next, Y the worst), so a tie picks X first, then Z, then Y. Computed once per
     * search; only movements travelling this axis extract a cuboid per node.
     */
    private static int primaryAxis(int sx, int sy, int sz, int gx, int gy, int gz) {
        int dx = Math.abs(gx - sx), dy = Math.abs(gy - sy), dz = Math.abs(gz - sz);
        // Start at X, prefer Z then Y only on a STRICTLY larger delta (so equal deltas keep the X>Z>Y order).
        int axis = Axes.AXIS_X, best = dx;
        if (dz > best) { axis = Axes.AXIS_Z; best = dz; }
        if (dy > best) { axis = Axes.AXIS_Y; best = dy; }
        return axis;
    }

    /**
     * Weighted 3D octile distance to the goal (the base heuristic, before the straight-line tie-break added
     * in {@link Relaxer#h}). Sort the three axis gaps; spend the smallest on corner-diagonal moves ({@link
     * #H_CORNER}, all three axes at once), the next on face-diagonals ({@link #H_FACE}), and the largest
     * remainder on straight steps ({@link #H_STRAIGHT}); inflate by {@code hWeight} (the config greediness,
     * {@link BotCaps#greedyWeight}, read once per search). All axes are weighted equally — see the constants
     * above for why verticality carries no extra penalty.
     */
    static float octile(int x, int y, int z, int gx, int gy, int gz, float hWeight) {
        int a = Math.abs(x - gx), b = Math.abs(y - gy), c = Math.abs(z - gz);
        // sort a <= b <= c (three compares)
        if (a > b) { int t = a; a = b; b = t; }
        if (b > c) { int t = b; b = c; c = t; }
        if (a > b) { int t = a; a = b; b = t; }
        return hWeight * (a * H_CORNER + (b - a) * H_FACE + (c - b) * H_STRAIGHT);
    }

    /**
     * Log <i>why</i> a search failed: how far it got, the closest cell it reached (where it dead-ended),
     * and what every movement offers from that cell. Turns a bare "plan: none" into a concrete missing
     * capability — e.g. "closest = the cliff base, and from there every movement emitted nothing" points
     * straight at the absent place-to-ascend (staircase) move. Re-running the movements from one cell is
     * cheap and only happens on failure.
     */
    private static void explainFailure(MovementContext ctx, Relaxer relaxer, int sx, int sy, int sz,
                                       int gx, int gy, int gz, int expansions, boolean budgetHit,
                                       int bx, int by, int bz, RegionBound bound) {
        int remaining = Math.abs(bx - gx) + Math.abs(by - gy) + Math.abs(bz - gz);
        OrebitCommon.LOGGER.info(
                "[Orebit] path FAIL start=({},{},{}) goal=({},{},{}) — {} after {} expansions; "
                        + "closest=({},{},{}), still {} blocks away.{} Moves from the dead-end:",
                sx, sy, sz, gx, gy, gz,
                budgetHit ? "hit expansion budget" : "search exhausted (nowhere left to go)",
                expansions, bx, by, bz, remaining,
                bound == null ? " (no corridor)" : "");
        ctx.resolveNode(bx, by, bz); // the movements read the dead-end's own cells from the residents
        // Passive drive through the search's own Relaxer (single CandidateSink implementor — see
        // PassiveListener); per-movement line + format exactly as the old lambda sink produced them.
        relaxer.drivePassive(ctx, bx, by, bz, new PassiveListener() {
            private final StringBuilder sb = new StringBuilder();
            private int count;
            @Override public void beginMove(Movement m) { sb.setLength(0); count = 0; }
            @Override public void candidate(int cx, int cy, int cz, float cost, EditScratch edits, int mode) {
                count++;
                boolean hasEdit = edits != null && edits.hasEdits();
                sb.append(String.format(" (%d,%d,%d)c=%.1f%s", cx, cy, cz, cost, hasEdit ? "+edit" : ""));
            }
            @Override public void endMove(Movement m) {
                OrebitCommon.LOGGER.info("[Orebit]   {} -> {}", m.getClass().getSimpleName(),
                        count == 0 ? "(nothing)" : sb.toString());
            }
        });
        // Column geometry up from the dead-end toward the goal: the most useful "why" for a vertical stall —
        // shows whether the cell Pillar/Ascend would climb into is air (climbable), solid (needs mining), or
        // unbuilt, and whether the corridor bound is capping the reach. Tag per cell: u=unbuilt, o=open/place-
        // able, s=standable(floor), p=passable, k=breakable, X=outside corridor.
        dumpColumn(ctx, bound, "dead-end col", bx, bz, by - 1, Math.min(by + 14, gy + 3));
        if (bx != gx || bz != gz) {
            dumpColumn(ctx, bound, "goal col", gx, gz, Math.min(by, gy) - 1, gy + 3);
        }
    }

    /**
     * Log the per-cell nav state of a vertical column {@code (x,z)} over {@code [y0, y1]} — the diagnostic
     * for a vertical stall (the open-air pillar / mine-up case). Each cell is tagged with what the movements
     * see there, so a "Pillar -> (nothing)" is explained as "the cell above is solid (s, not openForPlace)"
     * or "unbuilt (u)" or "outside the corridor (X)".
     *
     * <p>Per-cell tags: {@code u}=unbuilt, {@code X}=outside corridor, {@code s}=standable, {@code o}=open
     * for place, {@code p}=passable, {@code .}=blocked. A breakable solid is suffixed {@code k}; a solid the
     * search WON'T dig is suffixed with {@link MovementContext#breakBlockedReason the reason} in parens
     * (e.g. {@code s(unbreakable)}) — the diagnostic for a "mine-up walled by a ceiling the search thinks it
     * can't break". A cell whose OWN edit would drop a gravity block ({@code NavFlags.RISKS_GRAVITY} —
     * cell-centred since 2026-08-21: "breaking or placing HERE drops gravel", not "editing near here is
     * disabled") is suffixed {@code r}. That is exactly the cell {@code EditScratch}'s fold-sited gate
     * refuses, so an {@code r} on a cell a movement needed to break IS the refusal.
     */
    private static void dumpColumn(MovementContext ctx, RegionBound bound, String label, int x, int z,
                                   int y0, int y1) {
        StringBuilder sb = new StringBuilder();
        for (int y = y0; y <= y1; y++) {
            sb.append(' ').append(y).append(':');
            if (bound != null && !bound.allows(x, y, z)) { sb.append('X'); continue; }
            if (!ctx.built(x, y, z)) { sb.append('u'); continue; }
            long d = ctx.descriptorAt(x, y, z);
            if (ctx.standable(d)) sb.append('s');
            else if (ctx.openForPlace(d)) sb.append('o');
            else if (ctx.passable(d)) sb.append('p');
            else sb.append('.');
            if (ctx.breakable(d)) {
                sb.append('k');
            } else {
                String why = ctx.breakBlockedReason(d); // null unless a solid the search refuses to dig
                if (why != null) sb.append('(').append(why).append(')');
            }
            if (ctx.risksGravityAt(x, y, z)) sb.append('r');
        }
        OrebitCommon.LOGGER.info("[Orebit]   {} ({},{}):{}", label, x, z, sb);
    }

    /**
     * The furthest node along the partial path {@code start → best} the bot can reach WITHOUT crossing an
     * irreversible move — the irreversibility guard's commit point ({@link #IRREVERSIBLE_GUARD}). A move is
     * irreversible when the bot can't climb back up it unaided and {@code !canPlace} (so it can't pillar
     * back up). "Climb back" is measured in <b>real surface heights, in sixteenths</b> (the block-height
     * canon), not whole block levels: each node's standing surface is {@code y·16 + topY(floor)} (a slab
     * floor is 8/16 lower than a full block), and the edge is irreversible when the rise BACK up it
     * exceeds the jump budget {@code jumpHeight·16 + (JUMP_RISE − 16)} — i.e. {@code jumpHeight} whole
     * blocks plus the 4/16 apex margin ({@link MovementContext#JUMP_RISE} = 20 for the vanilla
     * {@code jumpHeight == 1}). So a one-block-level drop ONTO a slab is a 24/16 (1.5-block) drop whose
     * return jump needs 24 > 20 — irreversible for a no-place bot — while the same drop between full
     * blocks is 16 ≤ 20 (reversible, exactly the old whole-block behaviour: for full tops the test
     * reduces to {@code drop > jumpHeight}).
     *
     * <p>Returns {@code startRow} when the very first edge is irreversible (⇒ suppress the partial, stay
     * put), or {@code bestRow} when the whole partial is reversible (or the bot can place, so nothing is
     * irreversible).
     *
     * <p>Cold path: one walk per budget-exhausted partial, never on the search hot loop — the per-node
     * {@code floorSurface} reads (two per edge, cached-section resolves) are fine here. The {@code ctx}
     * reads see whatever {@link PathEdits} diff the search last loaded, not necessarily this chain's; for
     * a {@code !canPlace} bot (the only kind that reaches the walk) the diff holds only BREAKS, and a
     * stale-broken floor cell reads as air → {@code floorSurface} 16, i.e. that node degrades to the
     * historical whole-block arithmetic — never a NEW kind of wrong answer. A macro Fall/MineDown carries
     * its full collapsed drop on one edge, so it is correctly seen as one big irreversible edge and the
     * commit stops before it (not mid-drop).
     */
    private static int lastReversibleRow(MovementContext ctx, Nodes nodes, int startRow, int bestRow,
                                         BotCaps caps) {
        if (caps.canPlace()) return bestRow; // a placing bot can always pillar back out — nothing is one-way
        // Collect the start→best chain forward, then walk to the first unclimbable drop.
        List<Integer> rows = new ArrayList<>();
        for (int n = bestRow; n != -1; n = nodes.parent[n]) {
            rows.add(n);
            if (n == startRow) break;
        }
        Collections.reverse(rows);
        // The rise (sixteenths) one jump regains: jumpHeight whole blocks + the 4/16 apex margin the
        // vanilla 1.25-block jump has over its 1-block gain (JUMP_RISE = 20 = 16 + 4). Derived, not
        // hardcoded, so a jump-boosted bot (jumpHeight 2 → 36) scales the same way.
        final int jumpRise = caps.jumpHeight() * 16 + (MovementContext.JUMP_RISE - 16);
        for (int i = 1; i < rows.size(); i++) {
            int p = rows.get(i - 1), n = rows.get(i);
            // Rise back up this edge between the two REAL standing surfaces (block level ·16 + the
            // effective floor surface: floorSurface reads a standable floor's topY, and 16 for a
            // non-standable float "floor" — a swim node's water floor — so all-water chains keep the
            // whole-block arithmetic they had before).
            int riseBack = nodes.y[p] * 16 + ctx.floorSurface(nodes.x[p], nodes.y[p], nodes.z[p])
                    - (nodes.y[n] * 16 + ctx.floorSurface(nodes.x[n], nodes.y[n], nodes.z[n]));
            if (riseBack > jumpRise) return p;  // stop just before the first drop the bot can't climb back
        }
        return bestRow; // whole partial is reversible
    }

    /**
     * Cold: one pass over the explored SoA at null-return. Walks each surviving parent→child edge; an edge
     * whose endpoints straddle region boundaries is staircase-decomposed one region step at a time (X, then
     * Y, then Z) so a macro Pillar/MineDown/Traverse/Fall edge that collapsed several boundaries into one
     * A* edge realizes EVERY intermediate crossing it physically traverses. The surviving cameFrom forest is
     * a subset of all relaxations ever made, but any region the search reached retains a surviving path to
     * it, so every crossing needed to explain reachability is present (rewired parents only drop redundant
     * alternates). Diagonal edges crossing two boundaries at a corner get the same decomposition — slight
     * over-marking only ever defers blame to a later genuinely-unrealized hop.
     */
    private static void collectRealizedCrossings(Nodes nodes, RealizedCrossings out) {
        final int n = nodes.count;
        for (int r = 0; r < n; r++) {
            final int p = nodes.parent[r];
            if (p < 0) continue;                                  // startRow
            int fx = nodes.x[p] >> 4, fy = nodes.y[p] + 1 >> 4, fz = nodes.z[p] >> 4;
            final int tx = nodes.x[r] >> 4, ty = nodes.y[r] + 1 >> 4, tz = nodes.z[r] >> 4;
            if (fx == tx && fy == ty && fz == tz) continue;       // overwhelmingly common case
            while (fx != tx) { final int s = fx + (tx > fx ? 1 : -1);
                out.add(RegionAddress.packLevelKey(fx, fy, fz), RegionAddress.packLevelKey(s, fy, fz)); fx = s; }
            while (fy != ty) { final int s = fy + (ty > fy ? 1 : -1);
                out.add(RegionAddress.packLevelKey(fx, fy, fz), RegionAddress.packLevelKey(fx, s, fz)); fy = s; }
            while (fz != tz) { final int s = fz + (tz > fz ? 1 : -1);
                out.add(RegionAddress.packLevelKey(fx, fy, fz), RegionAddress.packLevelKey(fx, fy, s)); fz = s; }
        }
    }

    /**
     * Root-node candidate breakdown (LOG_TIMING) — see the call site. Enumerates the start cell's emitted moves,
     * each with its per-step {@code g}, the heuristic decomposed into weighted-octile + forced-build premium, and
     * {@code f = g + h}, so a chosen first move is explained (does a MineDown really out-score a Pillar; is the
     * premium 0 far below the goal). Passive: it never relaxes, so the search is unaffected.
     */
    private static void logRoot(MovementContext ctx, Relaxer relaxer, GoalForcedCost.Forced forced,
                                int sx, int sy, int sz, int startMode, float hWeight, int gx, int gy, int gz) {
        ctx.setMode(startMode); // match the real root expansion's mode so the emitted candidates are the same set
        ctx.setNode(sx, sy, sz); // and its mining stance, so logged break prices match the real expansion's
        final float sOct = octile(sx, sy, sz, gx, gy, gz, hWeight);
        final float sPrem = GoalForcedCost.premium(forced, sx, sy, sz, gx, gy, gz);
        final StringBuilder sb = new StringBuilder();
        sb.append("[Orebit] ROOT (").append(sx).append(',').append(sy).append(',').append(sz)
                .append(") mode=").append(startMode).append(" -> goal(").append(gx).append(',').append(gy)
                .append(',').append(gz).append(") W=").append(String.format("%.2f", hWeight))
                .append("  startH=").append(String.format("%.1f", relaxer.h(sx, sy, sz)))
                .append(" [oct=").append(String.format("%.1f", sOct))
                .append(" prem=").append(String.format("%.1f", sPrem)).append(']');
        // Column probe: the built-status + classification of the cells directly above the bot. Pillar/Ascend
        // gate on the footing cell (y+1, openForPlace) and the head cell (y+3); if any reads UNBUILT they emit
        // nothing — the "no up-move at a section boundary" signature we're hunting. S=standable .=passable
        // #=blocked, (p)=openForPlace.
        sb.append("\n  col:");
        for (int dy = 0; dy <= 4; dy++) {
            final int yy = sy + dy;
            sb.append(" y").append(yy).append('=');
            if (!ctx.built(sx, yy, sz)) { sb.append("UNBUILT"); continue; }
            final long d = ctx.descriptorAt(sx, yy, sz);
            sb.append(ctx.standable(d) ? "S" : (ctx.passable(d) ? "." : "#"));
            if (ctx.openForPlace(d)) sb.append("(p)");
        }
        // Passive drive through the search's own Relaxer (single CandidateSink implementor — see
        // PassiveListener): the open set is untouched, the log text is the old RootSink's exactly.
        relaxer.drivePassive(ctx, sx, sy, sz, new RootListener(relaxer, forced, hWeight, gx, gy, gz, sb));
        OrebitCommon.LOGGER.info(sb.toString());
    }

    /** {@link #logRoot}'s {@link PassiveListener}: appends each emitted candidate's g / h-decomposition / f to a
     *  buffer (the old {@code RootSink}, no longer a {@link CandidateSink} — see {@link PassiveListener}). */
    private static final class RootListener implements PassiveListener {
        private final Relaxer relaxer;
        private final GoalForcedCost.Forced forced;
        private final float hWeight;
        private final int gx, gy, gz;
        private final StringBuilder sb;
        private String move = "?";

        RootListener(Relaxer relaxer, GoalForcedCost.Forced forced, float hWeight, int gx, int gy, int gz,
                     StringBuilder sb) {
            this.relaxer = relaxer;
            this.forced = forced;
            this.hWeight = hWeight;
            this.gx = gx; this.gy = gy; this.gz = gz;
            this.sb = sb;
        }

        @Override
        public void beginMove(Movement m) {
            move = m.getClass().getSimpleName();
        }

        @Override
        public void endMove(Movement m) {}

        @Override
        public void candidate(int x, int y, int z, float cost, EditScratch edits, int mode) {
            final float oct = octile(x, y, z, gx, gy, gz, hWeight);
            final float prem = GoalForcedCost.premium(forced, x, y, z, gx, gy, gz);
            final float h = relaxer.h(x, y, z);
            sb.append("\n  ").append(move).append(" ->(").append(x).append(',').append(y).append(',').append(z)
                    .append(") g=").append(String.format("%.1f", cost))
                    .append(" h=").append(String.format("%.1f", h))
                    .append(" [oct=").append(String.format("%.1f", oct))
                    .append(" prem=").append(String.format("%.1f", prem)).append("] f=")
                    .append(String.format("%.1f", cost + h));
            if (edits != null) sb.append(" +edits");
            if (mode >= 0) sb.append(" mode=").append(mode);
        }
    }

    static BlockPathPlan reconstruct(NavGridView grid, Nodes nodes, int startRow, int reachedRow) {
        List<Movement> tier1 = MovementRegistry.TIER1;

        // Collect the node rows from start to reached, in FORWARD order (the start cell itself is not a
        // waypoint — the bot is already there). Not hot (one build per pathfind), so the boxing is fine.
        List<Integer> rows = new ArrayList<>();
        for (int n = reachedRow; n != -1; n = nodes.parent[n]) {
            rows.add(n);
            if (n == startRow) break;
        }
        Collections.reverse(rows);

        List<BlockPos> waypoints = new ArrayList<>();
        List<Movement> moves = new ArrayList<>();
        List<StepEdits> edits = new ArrayList<>();
        // Per-step SEARCH-NATIVE floor-cell Y, parallel to `waypoints` (primitive array, grown by doubling —
        // no per-waypoint boxing). The node coords below ARE the floor cells; carrying the Y through to the
        // BlockPathPlan is what lets the follower anchor each step's execution frame on the search's own
        // floor instead of lossily re-inverting the feet waypoint (which drifts +1 on a break-at-feet step
        // whose solid feet cell reads as a standable floor — PATHOLOGY P1B). X/Z ride the waypoint (equal).
        int[] floorYs = new int[16];
        // Per-step SEARCH-NATIVE edge cost, parallel to `waypoints` (same growable-primitive pattern):
        // stepCosts[i] = the g-delta of the A* edge arriving at waypoint i, i.e. the real-tick cost of the
        // move from waypoint i-1 (or from the search start for i=0). A macro edge re-expanded below divides
        // its one edge cost uniformly across its j waypoints (macro runs are uniform, so the division is
        // exact in intent). Feeds the seam-selection horizon walk — DESIGN-replan-handoff.md §3.
        float[] stepCosts = new float[16];

        // Each consecutive (p -> n) pair is one A* edge. A MACRO edge (Pillar/MineDown/Traverse collapsed a
        // uniform run of >1 step into one node, MACRO-IMPLEMENTATION.md §8) is re-expanded HERE into its N
        // intermediate stand positions, each carrying just the per-step edit at its own cell — so the
        // follower (steerAlongPath/applyEdits) sees an ordinary block-by-block path and is UNCHANGED (§9). A
        // micro edge — or a Fall/Descend whose multi-cell drop the follower interpolates under gravity —
        // stays a single waypoint exactly as before.
        for (int i = 1; i < rows.size(); i++) {
            int p = rows.get(i - 1);
            int n = rows.get(i);
            Movement move = tier1.get(nodes.move[n]);
            StepEdits edge = nodes.edits[n];

            int px = nodes.x[p], py = nodes.y[p], pz = nodes.z[p];
            int nx = nodes.x[n], ny = nodes.y[n], nz = nodes.z[n];
            int j = macroSteps(move, nx - px, ny - py, nz - pz);
            float edgeCost = nodes.g[n] - nodes.g[p]; // per-edge g-delta (start row has g == 0)

            if (j <= 1) {
                // Single waypoint (the historical behaviour): floor cell's top = the bot's stand position.
                // Read coords from the node arrays (the key now packs mode and no longer round-trips to a pos).
                // Feet-Y is topY-aware: floor.above() for a full-topped floor (topY==16 — full block / TOP
                // slab), the floor cell ITSELF for a bottom-partial (BOTTOM slab / snow / carpet / plate),
                // whose collision top is mid-cell so the bot's feet occupy the floor's own cell. The floor
                // descriptor is resolved through the plan's OWN door-sets (edits + edge — latest wins), so a
                // close-and-stand plate node (a floor that exists only via this path's SET_CLOSED,
                // DESIGN-trapdoors.md §5) reads its TOGGLED topY instead of drifting to the fy+1 fallback.
                waypoints.add(new BlockPos(nx, feetYOf(grid, nx, ny, nz, edits, edge), nz));
                moves.add(move);
                // Copy out of the per-search arena: these edits ride home in the BlockPathPlan and are
                // replayed by the follower over many ticks, while later searches reuse the arena slots.
                // StepEdits.copy carries the clutch kind + cell across with the break/place/door buffers,
                // which is what lets BotNavigator lift the planner's chosen ClutchModel kind off the plan and
                // inject it into this step's MovePlan (the same route requireDoor takes).
                edits.add(edge == null ? null : edge.copy());
                floorYs = pushFloorY(floorYs, waypoints.size() - 1, ny);
                stepCosts = pushStepCost(stepCosts, waypoints.size() - 1, edgeCost);
                continue;
            }

            // Macro edge: re-expand to j stand positions, slicing the folded edit-set per step by position.
            int ux = Integer.signum(nx - px), uy = Integer.signum(ny - py), uz = Integer.signum(nz - pz);
            float perStepCost = edgeCost / j; // uniform run → uniform per-step share
            for (int k = 1; k <= j; k++) {
                int fx = px + ux * k, fy = py + uy * k, fz = pz + uz * k; // floor cell of step k
                waypoints.add(new BlockPos(fx, feetYOf(grid, fx, fy, fz, edits, edge), fz)); // topY-aware stand position
                moves.add(move);
                edits.add(edge == null ? null : sliceStep(edge, fx, fy, fz));
                floorYs = pushFloorY(floorYs, waypoints.size() - 1, fy);
                stepCosts = pushStepCost(stepCosts, waypoints.size() - 1, perStepCost);
            }
        }
        return new BlockPathPlan(waypoints, moves, edits, Arrays.copyOf(floorYs, waypoints.size()),
                Arrays.copyOf(stepCosts, waypoints.size()), nodes.g[reachedRow]);
    }

    /** Append {@code y} at index {@code i} of the growable floor-Y array (doubles on overflow); returns the
     *  (possibly re-grown) array. Cold — one call per reconstructed waypoint. */
    private static int[] pushFloorY(int[] arr, int i, int y) {
        if (i == arr.length) arr = Arrays.copyOf(arr, arr.length * 2);
        arr[i] = y;
        return arr;
    }

    /** {@link #pushFloorY}'s float twin, for the per-step edge costs (DESIGN-replan-handoff.md §3). Cold —
     *  one call per reconstructed waypoint. */
    private static float[] pushStepCost(float[] arr, int i, float c) {
        if (i == arr.length) arr = Arrays.copyOf(arr, arr.length * 2);
        arr[i] = c;
        return arr;
    }

    /**
     * The bot's feet-block Y for a floor cell {@code (fx,fy,fz)} — topY-aware. The search models nodes as
     * FLOOR cells; the follower tracks the bot's FEET block ({@code blockPosition()}). For a full-topped
     * floor (topY==16 — a full block or a TOP slab, whose collision surface is at the cell's top face) the
     * feet sit in {@code floor.above()} (the historical {@code fy + 1}). For a BOTTOM-partial floor (bottom
     * slab / snow layer / carpet / pressure plate / repeater, topY&lt;16 — collision surface mid-cell) the
     * bot stands WITHIN the floor's own cell, so the feet block IS the floor cell ({@code fy}). Unbuilt or
     * non-standable reads fall back to {@code fy + 1} (full-block behaviour → byte-identical to before).
     *
     * <p><b>The plan's own door-sets shadow the grid</b> (DESIGN-trapdoors.md §5): a close-and-stand node's
     * floor exists only via the path's {@code SET_CLOSED} — the grid still reads the OPEN, non-standable
     * panel, which under the raw read fell to the {@code fy + 1} fallback and drifted the waypoint one cell
     * above the real 3/16 plate (the follower would then never register arrival). So the floor cell is
     * first resolved against the walked edges' door-sets ({@code priorEdits} in path order plus the current
     * {@code edge}), LATEST wins, via the same {@link NavBlock#withOpenableOpen} resolver the search used.
     * Break/place edits need no handling here: a placed floor's fallback ({@code fy + 1}) already equals
     * the full-cube answer, and a node's own floor is never broken. Cold path (one build per pathfind), so
     * the small backward scan per waypoint is fine.
     */
    private static int feetYOf(NavGridView grid, int fx, int fy, int fz,
                               List<StepEdits> priorEdits, StepEdits edge) {
        if (grid.built(fx, fy, fz)) {
            long d = grid.descriptorAt(fx, fy, fz);
            d = resolveDoorSet(d, fx, fy, fz, priorEdits, edge);
            if (NavBlock.isStandable(d)) {
                return fy + (NavBlock.topY(d) == 16 ? 1 : 0);
            }
        }
        return fy + 1;
    }

    /** Resolve a reconstructed waypoint's floor descriptor through the plan's own door-sets — the CURRENT
     *  edge first (it holds the arriving move's fold), then the already-walked edges newest-to-oldest;
     *  the first (latest) SET at the floor cell wins. Cold path; returns {@code d} untouched when no edge
     *  set the cell (the overwhelming common case — most plans carry no door-sets at all). */
    private static long resolveDoorSet(long d, int fx, int fy, int fz,
                                       List<StepEdits> priorEdits, StepEdits edge) {
        if (!NavBlock.isDoor(d) && !NavBlock.isTrapdoor(d)) return d; // only openables resolve (bit-flip safety)
        long cell = BlockPos.asLong(fx, fy, fz);
        if (edge != null) {
            for (int i = edge.doorSetCount() - 1; i >= 0; i--) {
                if (edge.doorSetAt(i) == cell) {
                    return NavBlock.withOpenableOpen(d, edge.doorSetOpenAt(i));
                }
            }
        }
        for (int e = priorEdits.size() - 1; e >= 0; e--) {
            StepEdits prior = priorEdits.get(e);
            if (prior == null) continue;
            for (int i = prior.doorSetCount() - 1; i >= 0; i--) {
                if (prior.doorSetAt(i) == cell) {
                    return NavBlock.withOpenableOpen(d, prior.doorSetOpenAt(i));
                }
            }
        }
        return d;
    }

    /**
     * The number of waypoints a (p→n) edge expands to. A macro edge is one of the three axis-aligned macro
     * movements collapsing a uniform run of {@code >1} step along its own axis ({@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Pillar} +Y, {@code MineDown} −Y, {@code Traverse}
     * a horizontal cardinal); everything else (a micro step, or a Fall/Descend the follower interpolates) is
     * {@code 1}. Gating by the movement identity is what keeps a multi-block <i>Fall</i> (also a {@code >1}
     * −Y delta) a single follower-handled waypoint rather than a per-block expansion.
     */
    private static int macroSteps(Movement move, int dx, int dy, int dz) {
        if (move == MovementRegistry.PILLAR)    return (dx == 0 && dz == 0 && dy > 1)  ? dy  : 1;
        if (move == MovementRegistry.MINE_DOWN) return (dx == 0 && dz == 0 && dy < -1) ? -dy : 1;
        if (move == MovementRegistry.TRAVERSE) {
            if (dy == 0 && dz == 0 && Math.abs(dx) > 1) return Math.abs(dx);
            if (dy == 0 && dx == 0 && Math.abs(dz) > 1) return Math.abs(dz);
        }
        return 1;
    }

    /** Empty buffers for an edit-set with no breaks/places on one of its axes. */
    private static final long[] NO_CELLS = new long[0];
    private static final byte[] NO_KINDS = new byte[0];
    private static final boolean[] NO_FLAGS = new boolean[0];

    /**
     * Slice one expanded waypoint's edit-set out of a macro edge's folded {@link StepEdits}, by position: the
     * step landing on floor {@code (fx,fy,fz)} owns the placement AT that floor cell (a Pillar/Traverse
     * footing) and the breaks at its two body cells {@code (fx,fy+1,fz)} / {@code (fx,fy+2,fz)} (a MineDown
     * descends by breaking the cell just above the new floor; a Traverse clears its body; a Pillar's top
     * head-clearance break lands on the last step's body). Every folded edit of the three macro movements is
     * owned by exactly one step under this rule, so nothing is dropped or double-applied. Returns {@code null}
     * when the step owns no edit (the plain-step fast path the follower expects).
     *
     * <p><b>The clutch channel is intentionally DROPPED here, and cannot be reached.</b> A slice is only ever
     * taken for the three macro movements {@link #macroSteps} recognises — Pillar, MineDown and a flat
     * Traverse run. {@code Fall} is not one of them (its multi-block −Y delta stays a single follower-handled
     * waypoint precisely so gravity is interpolated rather than expanded), and {@code Fall} is the only
     * movement that sets a clutch, so no clutch-bearing edge ever enters this method. The rebuilt slices are
     * therefore loaded with {@link ClutchModel#NONE}: if a FUTURE macro movement ever learns to clutch, this
     * is the line that would silently lose the kind, and the fix is to slice it by cell like the door-sets —
     * not to widen {@link #macroSteps}.
     */
    private static StepEdits sliceStep(StepEdits all, int fx, int fy, int fz) {
        long floorPos = BlockPos.asLong(fx, fy, fz);
        long body1 = BlockPos.asLong(fx, fy + 1, fz);
        long body2 = BlockPos.asLong(fx, fy + 2, fz);

        long[] pl = null;
        int pn = 0;
        for (int i = 0, c = all.placeCount(); i < c; i++) {
            if (all.placeAt(i) == floorPos) {
                if (pl == null) pl = new long[c];
                pl[pn++] = floorPos;
            }
        }
        long[] bk = null;
        byte[] bkKind = null;
        int bn = 0;
        for (int i = 0, c = all.breakCount(); i < c; i++) {
            long pos = all.breakAt(i);
            if (pos == body1 || pos == body2) {
                if (bk == null) { bk = new long[c]; bkKind = new byte[c]; }
                bk[bn] = pos;
                bkKind[bn] = all.breakKindAt(i); // the flood verdict rides the slice (splice baselines read it)
                bn++;
            }
        }
        // Door-sets at this step's body cells (DOORS P2): a macro flat run clamps at a non-uniform door, so a
        // door-set inside a folded macro edge is rare, but slice it by position for completeness — the step
        // landing here owns the toggle of the door in its own body space.
        long[] dr = null;
        boolean[] drOpen = null;
        int dn = 0;
        for (int i = 0, c = all.doorSetCount(); i < c; i++) {
            long pos = all.doorSetAt(i);
            if (pos == body1 || pos == body2) {
                if (dr == null) { dr = new long[c]; drOpen = new boolean[c]; }
                dr[dn] = pos;
                drOpen[dn] = all.doorSetOpenAt(i);
                dn++;
            }
        }
        if (pn == 0 && bn == 0 && dn == 0) return null;
        StepEdits s = new StepEdits();
        s.load(bk == null ? NO_CELLS : bk, bkKind == null ? NO_KINDS : bkKind, bn,
               pl == null ? NO_CELLS : pl, pn,
               dr == null ? NO_CELLS : dr, drOpen == null ? NO_FLAGS : drOpen, dn,
               ClutchModel.NONE, 0L); // no macro movement clutches — see the method doc
        return s;
    }
}
