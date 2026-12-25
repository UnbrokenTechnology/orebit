package com.orebit.mod.pathfinding.regionpathfinder;

import java.util.Arrays;

import com.orebit.mod.Debug;
import com.orebit.mod.OrebitCommon;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.regionpathfinder.heuristics.SimpleRegionHeuristic;
import com.orebit.mod.worldmodel.hpa.FragmentBuilder;
import com.orebit.mod.worldmodel.hpa.LeafCostComputer;
import com.orebit.mod.worldmodel.hpa.RegionAddress;
import com.orebit.mod.worldmodel.hpa.RegionFragments;
import com.orebit.mod.worldmodel.hpa.RegionGrid;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/**
 * The HPA* region-tier A* (PRD §6.3–6.5, §7.1; HPA-FRAGMENTS.md §S3) — the <b>connectivity-aware fragment
 * model</b> over a fixed cubic-grid implicit octree.
 *
 * <h2>The model — node = (region, fragment)</h2>
 * The abstract node is {@code (region, fragment)} — one node per 6-connected occupiable component of a region
 * (usually 1; a handful in caves; a single synthetic fragment {@code 0} for a uniform SOLID/AIR/WATER or
 * over-cap collapsed region). The search ({@link #planLevelFragments}) reads connectivity through
 * {@link RegionGrid}'s fragment accessors and <b>derives every edge cost</b> from geometry + universal
 * constants (no stored cost buckets — HPA-FRAGMENTS.md §2.2):
 * <ul>
 *   <li><b>Portal edges</b> (cheap, inter-region): two fragments whose face footprints <b>overlap</b> on the
 *       shared face. Cost = the §2.2 walk formula (octile horizontal + directional Δy: dear
 *       {@link #PILLAR_PER_BLOCK} up, cheap {@link #FALL_PER_BLOCK} down) between the two openings' <b>floor</b>
 *       crossing cells ({@link #footprintCenterWorld}, the standable-Δy anchor — PERF-DESIGN region §3).</li>
 *   <li><b>Mine edges</b> (expensive, intra-region): to every <i>other</i> fragment of the same region — dig
 *       through the wall. Cost = the {@link #digCost two-term walk + dig}: you WALK the tunnel span PLUS break
 *       the 2-tall body in the way, tool-aware via {@link RegionMineModel} (PERF-DESIGN region §5).</li>
 *   <li><b>Uniform-kind transit</b>: into a SOLID (mine across), AIR (one-way down chute), WATER (symmetric
 *       swim), or collapsed (passability-weighted mass) neighbour — folding in the leaf fast paths.</li>
 * </ul>
 * The graph is therefore always fully connected for a digging bot (a sealed region routes through an expensive
 * mine edge — no disconnected FAIL); a no-break bot drops the mine edges and can legitimately FAIL.
 *
 * <h2>What this produces</h2>
 * {@link #plan} runs a <b>direct level-0</b> fragment A* from the start region to the goal region and returns a
 * {@link RegionPathPlan}. {@link #planLevelFragments} is level-parameterized ({@code 0} = leaves; {@code >0} =
 * the rolled-up coarse fragment pyramid, {@link com.orebit.mod.worldmodel.hpa.PyramidMerger}), and
 * {@link #planWithin} is the windowed per-level entry the {@link HierarchicalRegionPlan} cascade calls at every
 * level of its stack to reach out to million-block goals (HPA-CASCADE.md). {@link RegionGrid} is the single
 * read chokepoint: {@link RegionGrid#ensureLeaf}/{@link RegionGrid#ensureLevel} lazily build a node before it is
 * read (optimistic admissible default for unloaded/unbuilt nodes — §6).
 *
 * <h2>House style (HPA-IMPLEMENTATION.md §14)</h2>
 * Allocation-light A* in the {@link Nodes} idiom copied from
 * {@link com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder}: a struct-of-arrays node table, an
 * open-addressed {@code long}→row map (murmur3 finalizer, {@code -1} empty, linear probe, grow-at-3/4) keyed
 * by {@link RegionAddress#packLevelKey} XOR the fragment id, and a binary min-heap open set. A
 * {@link ThreadLocal} reused state drives steady-state per-search allocation to ~zero. The heuristic is a
 * swappable {@link RegionHeuristic} (strategy, not switch) — the ratified {@link SimpleRegionHeuristic}.
 */
public final class RegionPathfinder {

    private RegionPathfinder() {}

    /**
     * Node-expansion ceiling for the region A* — a backstop against a pathological replan stalling the tick.
     * Far larger than a normal (cap-safe, windowed) region search needs; see {@link #CAP_SAFE_NODES}.
     */
    public static final int MAX_REGION_EXPANSIONS = 20000;

    /**
     * Cap-safe search-box budget (HPA-FRAGMENTS.md §S5 / cap-safety). The cascade picks the FINEST region level
     * whose start→goal box (horizontal area × vertical depth) fits within this many nodes, sized well under the
     * {@link #MAX_REGION_EXPANSIONS} backstop (~2.4×) to absorb A* detours/walk-arounds (which explore outside
     * the start→goal box). NOTE: the box bound no longer strictly bounds in-box node COUNT — per-cell identity is
     * now up to ~8×61 (entry-face × from-fragment), not ≤8, since from-fragment was folded into the node key, so
     * a dense merged-fragment cluster can exceed CAP_SAFE_NODES and hit MAX_REGION_EXPANSIONS (returning a
     * partial). Accepted degradation, retired by capability-aware fragments (#6).
     */
    public static final int CAP_SAFE_NODES = 8192;

    /**
     * Whether a <b>budget-hit</b> region search returns the best-so-far PARTIAL skeleton (toward the goal)
     * instead of {@code null} — the region analog of the block tier's partial-path / Baritone best-so-far. The
     * cap-safe level selection makes a flood rare; this makes the rare one (a maze-detour flood the box-bound
     * can't prevent) graceful: the bot makes progress and re-plans, rather than giving up. A genuine heap-drain
     * (disconnected for these caps) still returns {@code null} — that is a real no-route, not a budget hit.
     */
    public static boolean REGION_PARTIAL_ON_BUDGET = true;

    /**
     * Step-by-step region-search trace sink — when non-null AND {@link #TRACE} is on, every node expansion and
     * every candidate edge (kind, cost, crossing cell, accept/reject) is written here for OFFLINE analysis of
     * WHY the region A* builds the skeleton it does (the down→over→up cavern-drop investigation — the region
     * counterpart of {@link com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder#TRACE_OUT}). Format
     * (space-separated, greppable):
     * <pre>
     *   E &lt;seq&gt; L&lt;level&gt; region=x,y,z frag=&lt;f&gt; g=&lt;g&gt; f=&lt;f&gt;
     *     C &lt;kind&gt; -&gt; x,y,z frag=&lt;f&gt; cost=&lt;c&gt; crossing=wx,wy,wz &lt;OK|worse&gt;
     * </pre>
     * {@code kind} ∈ {walk, air-fall, air-pillar, solid-mine, water-swim, collapsed, unbuilt, mine-sibling,
     * mine-fallback, mine-solid, corner-hop, corner-exit, corner-field} (the last three are the §4.1
     * optimistic corner chain / field relaxes — DESIGN-region-corner-crossing-v2.md). An {@code E} line is one pop (expansion order); the indented {@code C} lines
     * under it are the edges it emitted ({@code OK} = relaxed onto the open set, {@code worse} = not an
     * improvement / blacklisted). Writing per node does file I/O on the calling thread — a one-shot debug path
     * driven by {@code /bot rtrace}, never on in normal play (the trace is huge + slow).
     */
    public static java.io.Writer TRACE_OUT;

    /** Gate for {@link #TRACE_OUT}: emit the step-by-step region trace. Off in normal play (huge + slow). */
    public static boolean TRACE = false;

    /** The ratified admissible heuristic (Euclidean region centers × min-cost-per-region). Strategy, not switch. */
    private static final RegionHeuristic HEURISTIC = new SimpleRegionHeuristic();

    /**
     * The fixed dig model the <b>forward</b> region A* prices with, regardless of the bot's real tool
     * (NOTES-region-findings.md §1). A wooden-pickaxe economy keeps the skeleton inventory-independent so
     * a bare-handed bot no longer over-prices digging relative to the tool-blind pillar cost (the asymmetry that
     * fed the pillar-up-and-over flood partial). The REVERSE cost-to-goal field keeps the bot's real tool-aware
     * model. Toggle to {@link RegionMineModel#DEFAULT} to price the forward pass as stone (the tests' baseline).
     */
    static final RegionMineModel FORWARD_MINE = RegionMineModel.WOODEN;

    /**
     * Per-thread flag: the last {@link #planLevelFragments} returned {@code null} because it tripped the §3a
     * cap-safe FLOOD guard (a node expanded beyond {@link #maxChebAtLevel} of the start), NOT because the graph
     * is genuinely disconnected. The {@link HierarchicalRegionPlan} cascade reads it via {@link #lastWasFlood()}
     * to decide whether to WIDEN THE LENS (restart at a coarser level, blacklisting nothing) vs. give up. A
     * 1-element array so the reset/set are heap-free on the search thread.
     */
    private static final ThreadLocal<boolean[]> LAST_WAS_FLOOD = ThreadLocal.withInitial(() -> new boolean[1]);

    /** Whether the last {@link #planLevelFragments} on this thread aborted on the §3a cap-safe flood guard. */
    public static boolean lastWasFlood() {
        return LAST_WAS_FLOOD.get()[0];
    }

    /**
     * Per-thread flag, the {@link #LAST_WAS_FLOOD} sibling for TUBED searches: the last
     * {@link #planLevelFragments} was confined to a {@link RegionTube} corridor (every sub-top cascade level
     * is) and returned {@code null} — the corridor could not be refined at this level. That is evidence
     * AGAINST the PARENT corridor, NOT proof the graph is disconnected: the §3a flood guard is DISABLED under
     * a tube (the tube itself is the area bound), so a tubed heap-drain must never be mistaken for a genuine
     * no-route. The {@link HierarchicalRegionPlan} cascade reads it via {@link #lastWasTubeConfined()} and
     * ESCALATES — blaming a parent-window hop via {@link #lastTubeTouchedMask()} — instead of reporting
     * route-impossible. A 1-element array so the reset/set are heap-free on the search thread.
     */
    private static final ThreadLocal<boolean[]> LAST_TUBE_CONFINED = ThreadLocal.withInitial(() -> new boolean[1]);

    /**
     * The parent-cell TOUCH mask of the last tube-confined failure on this thread: bit {@code i} is set iff
     * that search explored ≥1 node whose parent-level cell is tube-skeleton cell {@code i} (skeleton indices
     * ≥ 64 are unrepresented — blame probes only the window prefix, well inside 64). Valid only while
     * {@link #lastWasTubeConfined()} is {@code true}; computed post-hoc on the tubed-failure path only
     * (mirrors {@code BlockPathfinder.collectRealizedCrossings} — the hot relax loop gains nothing).
     */
    private static final ThreadLocal<long[]> LAST_TUBE_TOUCHED_MASK = ThreadLocal.withInitial(() -> new long[1]);

    /** Whether the last {@link #planLevelFragments} on this thread was a tube-confined {@code null} — the
     *  corridor was unrefinable at that level; escalate with blame, do NOT treat as disconnection. */
    public static boolean lastWasTubeConfined() {
        return LAST_TUBE_CONFINED.get()[0];
    }

    /** The tube-skeleton touch mask of the last tube-confined failure on this thread — read only while
     *  {@link #lastWasTubeConfined()} is {@code true} (stale otherwise; it is not cleared at search start). */
    static long lastTubeTouchedMask() {
        return LAST_TUBE_TOUCHED_MASK.get()[0];
    }

    /**
     * §2 unbuilt-cost model selector. {@code true} = <b>Option B</b> (the default): the direction cost is
     * Y-<b>banded</b> on vanilla sea level 63 / terrain ceiling 128 — below 63, lateral is 2× (cave networks are
     * wiggly, so crossing unexplored underground is dear); in 63..128, up-2×/down-½×/lateral-1× (the surface band);
     * above 128, down is ¼× and lateral 2× (you are above the terrain, so descend to it). {@code false} = Option A:
     * the same up-2×/down-½×/lateral-1× direction switch WITHOUT the Y-banding.
     *
     * <p><b>Why B is the default.</b> Both cost the same couple of ALU ops (the doc's per-query cost concern was
     * Option C's worldgen probe, which we do not do), so the choice is behavioral, not perf. B's below-sea-level
     * lateral-2× penalty makes a long lateral traversal through UNKNOWN (unbuilt) space prefer to RISE toward the
     * surface band to cross and descend at the end — which is a <b>reasonable prior when nothing is known about
     * the cave structure</b> (surface travel beats blind tunneling), and it self-corrects to the real terrain as
     * chunks load. (This surface-preference is why the {@code onBotMoved_selectiveReplan} cascade test beelines at
     * surface level y≥63 — below it, the same-Y walk would leave the risen skeleton and read as a deviation.)
     * Both options remove the free-void flood attractor equally well; the §3a guard is the hard flood guarantee,
     * not this cost. Flip to A to price unbuilt traversal band-blind (a flat direction switch at every Y).
     */
    static boolean UNBUILT_Y_BANDED = true;

    /**
     * The §? unbuilt-EXCURSION bound: an unbuilt→unbuilt edge is admitted only while {@code h(to) <= hEntry}
     * (the {@code h} at which this excursion entered unbuilt space) — see {@link #relaxFrag}. {@code false}
     * restores the pre-2026-08-13 behaviour byte-for-byte, so a behavioural A/B needs no rebuild of the rest.
     */
    static boolean UNBUILT_EXCURSION_BOUND = true;

    /**
     * How deep into unbuilt space an excursion may go when it is NOT descending toward the goal — the
     * thickness of the explorable boundary shell, in regions. {@code 2} is the geometric minimum that lets a
     * route round a corner: hugging any built obstacle keeps every cell face-adjacent to it (depth 1), and
     * only the diagonal step that leaves one face before reaching the next costs 2. Raising it widens the
     * shell (and the flood) without unlocking any new SHAPE of route; the one thing it would unlock is
     * crossing a gap between two separate built blobs in a direction that does not lower {@code h}, which is
     * exactly the speculation this bound exists to refuse.
     */
    static int MAX_UNBUILT_SHELL_DEPTH = 2;

    // ---------------------------------------------------------------------------------------------------
    // Derived edge-cost constants (HPA-FRAGMENTS.md §2.2) — universal, per-block, NOT stored. Each is the
    // per-block ticks of one motion; an edge cost is the geometry (octile / Manhattan span / Δy) times these.
    // Sourced from the leaf computer / fragment builder so the fragment tier shares ONE source of truth with
    // the center model's uniform fast paths (air chute, solid mine, swim).
    // ---------------------------------------------------------------------------------------------------

    /** Leaf side in blocks (16); the region span a uniform-kind transit / mine-across covers. */
    private static final int LEAF = RegionAddress.LEAF_SIZE;

    /** √2, the octile diagonal factor (a diagonal walk step costs {@code √2 × WALK}). */
    private static final float SQRT2 = 1.4142135f;

    /** √3, the 3-D octile corner factor (all three axes at once — {@link #octile3}, the swim metric). */
    private static final float SQRT3 = 1.7320508f;

    /** Per-block horizontal WALK ticks: an all-air leaf transit (16) over its side ⇒ 1 tick/block. */
    public static final float WALK_PER_BLOCK = LeafCostComputer.AIR_TRANSIT_TICKS / LEAF;          // 1.0

    // NOTE (unit audit, 2026-08-02): there is deliberately NO PILLAR_PER_BLOCK constant. It was
    // LeafCostComputer.AIR_CLIMB_TICKS / LEAF = 6.0, a "behavioral" rate 2.6× the honest conversion the cost-to-goal
    // field was already using for the same motion — so the forward A* and its own heuristic disagreed on the price of
    // building up. The rate is now COMPUTED per search by RegionPlaceModel (Pillar.COST + placeBaseCost + the
    // hardness-scaled removal premium, ÷ RegionMineModel.WALK_REAL_TICKS) and threaded in as pillarField, so it
    // tracks the server's placement config and the bot's actual inventory instead of a compile-time guess. Its one
    // remaining consumer is uniformTransitCost's KIND_AIR chute — a provably floorless box, where BUILDING your way
    // up really is the only way to rise. A KIND_MIXED ascent is stairs-optimistic (see dyCost).

    /** Per-block downward FALL ticks (cheap): falling is near-free; charged ~one walk-tick/block of descent. */
    public static final float FALL_PER_BLOCK = WALK_PER_BLOCK;                                     // 1.0

    /**
     * Per-block <b>horizontal</b> SWIM ticks (DESIGN-typed-fragments.md §3, pricing amendment
     * 2026-07-23): sprint-swim is FASTER than walking (5.61 b/s vs 4.32 b/s), so a laterally swum block
     * costs {@code 4.32/5.61 ≈ 0.77} of a walked block in the region tier's relative units. Charged for
     * the HORIZONTAL (octile) component of a transit through a {@code hasWater} (W) fragment and for
     * lateral crossings of uniform {@link RegionFragments#KIND_WATER} records. The VERTICAL component is
     * priced separately — see {@link #SWIM_VERTICAL_PER_BLOCK} and {@link #transitCost} (W is an
     * existence bit; discounting {@code |dy|} through a fragment that merely CONTAINS water deleted
     * walkCost's vertical capability shaping and manufactured ~8×-discounted phantom ascents through wet
     * caves — the cliff-repro regression).
     */
    public static final float SWIM_PER_BLOCK = 0.77f * WALK_PER_BLOCK;                             // 0.77

    // NOTE (unit audit, 2026-08-02): there is deliberately NO separate vertical-swim rate. There used to be a
    // SWIM_VERTICAL_PER_BLOCK = 2.2, derived from "vanilla vertical swimming ascends/descends at ~2 b/s" — but
    // ~2 b/s is the NON-SPRINT paddle rate (Swim.COST's 2.2 b/s surface / 1.97 submerged), while the block tier
    // realizes every submerged vertical step with the SPRINT-swim family: SprintSwim emits its up (y+1) and down
    // (y-1) candidates at the SAME SprintSwim.COST as lateral, and says so ("horizontal and vertical alike in v1
    // — a single measured rate until per-axis water speeds warrant more"). Converted, that is 3.564 t/blk ÷ the
    // 4.633-tick walk ruler = 0.77 — exactly SWIM_PER_BLOCK. Charging 2.2 over-estimated the block tier's own
    // price for the same motion by 2.86×, which §0 forbids. If per-axis water speeds are ever measured apart,
    // reintroduce the constant HERE and mirror it in SprintSwim, not in one tier alone.

    // Block-honest PILLAR/FALL ratios for the cost-to-goal FIELD only (the heuristic must be commensurate with
    // block ticks). The region A* keeps its behavioral compressed costs above (PILLAR 6 / FALL 1 — self-consistent
    // within the region search); but as a BLOCK heuristic (rc × WALK_REAL_TICKS ≈ block ticks) those ratios are
    // wrong — the block tier prices pillar ≈ 10.6 t and a fall drop ≈ 2.5 t/block against a 4.633 t walk. So the
    // field uses the block RATIOS (PERF-DESIGN region §5's "honest ratios, compressed scale"): keep WALK=1 (↔4.633
    // t) and set FALL = 2.5/4.633 ≈ 0.54. This de-inflates fall-heavy routes (the walk-around) in the heuristic so
    // it stops reading far above the dig-down. The PILLAR ratio is now supplied per-search by RegionPlaceModel
    // (the bot's real place base + removal premium ÷ a walk tick); PILLAR_PER_BLOCK_FIELD is the fallback stand-in
    // it reproduces for a block-less / headless bot (10.6/4.633 ≈ 2.29 = Pillar.COST 4.633 + placeBaseCost 6).
    static final float PILLAR_PER_BLOCK_FIELD = 2.29f;
    static final float FALL_PER_BLOCK_FIELD = 0.54f;

    /**
     * Dig budget (breakable-solid cells) for the goal dig-flood that seeds the cost-to-goal field. Lives on
     * {@link RegionGrid#MAX_GOAL_DIG_CELLS} (the flood's owner — it also sizes the flood's pooled scratch);
     * aliased here because every {@code goalDigSeeds} call site in this class passes it.
     */
    static final int MAX_GOAL_DIG_CELLS = RegionGrid.MAX_GOAL_DIG_CELLS;

    /**
     * Reserved fragment id for the <b>virtual goal node</b> (the skeleton-side dig-flood). A buried/walled goal
     * belongs to no real fragment; instead of routing to a nearest-centroid pocket, the level-0 skeleton A* gets a
     * synthetic node V at the goal region, reachable from each dig-flood pocket by a virtual edge priced at that
     * pocket's dig cost — so the search routes to whichever pocket is <b>cheapest to reach</b>, then digs in.
     * Real fragments top out at {@link RegionFragments#MAX_FRAGMENTS}−1 = 60 ({@link FragmentBuilder} keeps a
     * component only while {@code kept < MAX_FRAGMENTS}); 61 = {@link #CORNER_FRAG}, 62 =
     * {@link #VIRTUAL_START_FRAG}, and 63 packs into the 6-bit fragment field as V. NOTE: 63 lives in the
     * fragment-ID/key space — it is deliberately NOT {@code RegionFragments.MAX_FRAGMENTS} and must not
     * collide with the persisted count field's {@link RegionFragments#FRAGMENT_COUNT_COLLAPSED} (also 63, a
     * different value space entirely).
     * V is a search-only node: it never enters a {@link RegionFragments} record or a {@link RegionCostField}, so
     * consumers that read a fragment record by a skeleton step's id MUST guard it — and since the corner-cut
     * sentinel joined the space, "guard via {@link #isVirtualGoal}" is no longer sufficient on its own: a
     * skeleton step's id is a real fragment only when it is {@code < RegionFragments.MAX_FRAGMENTS}.
     */
    public static final int VIRTUAL_GOAL_FRAG = 63;

    /** Whether {@code frag} is the {@link #VIRTUAL_GOAL_FRAG} sentinel (a skeleton step with no real fragment record). */
    public static boolean isVirtualGoal(int frag) {
        return frag == VIRTUAL_GOAL_FRAG;
    }

    /**
     * Reserved <b>from-fragment SENTINEL</b> for the search ROOT (the bot's fragment A, which has no predecessor)
     * and for every reverse-Dijkstra / virtual node whose from-fragment is not load-bearing. Real fragments top
     * out at {@link RegionFragments#MAX_FRAGMENTS}−1 = 60; 61 = {@link #CORNER_FRAG}, 63 = {@link #VIRTUAL_GOAL_FRAG}.
     * Stamping the root's from-fragment with this sentinel keeps {@code (A|from=S → V)} and {@code (A′|from=B → V)}
     * distinct rows — the A==G cliff collapse — AND journey-scopes {@code from=S} rows structurally (S differs each
     * {@code /bot goto}, so a row naming it can't be world knowledge). NOTES-region-tier.md §2.
     */
    public static final int VIRTUAL_START_FRAG = 62;

    /** Whether {@code frag} is the {@link #VIRTUAL_START_FRAG} sentinel (the search root's / a reverse node's from-fragment). */
    public static boolean isVirtualStart(int frag) {
        return frag == VIRTUAL_START_FRAG;
    }

    /**
     * Reserved fragment id for a <b>corner-cut virtual node</b> (DESIGN-region-corner-crossing-v2.md §4.3,
     * R5/R6): the intermediate hop(s) an optimistically-emitted corner crossing routes through
     * ({@code A → B.61 [→ C.61] → D}). Unlike the two one-sided sentinels above, the corner cut is
     * <b>TWO-SIDED</b> — the id appears in the "to" field on the chain's intermediate node AND, one hop
     * later, in the successor's from-field — which is why it needs a codepoint vacant in BOTH 6-bit fields
     * and cannot reuse 62 or 63 (§1, X2). Taken by shrinking {@code RegionFragments.MAX_FRAGMENTS} 62 → 61
     * (R7, owner-accepted).
     *
     * <p>A corner-cut node is NOT a place: it carries {@code RegionPathPlan.NO_PORTAL} (R32), is expanded
     * only by the corner short-circuit at the top of {@code expandNode} (R14/R35 — never the face loop),
     * never enters a {@link RegionFragments} record or a {@link RegionCostField} (R29 keeps the reverse
     * field corner-node-free), and no skeleton boundary index may name one (R40 —
     * {@code RegionPathPlan.splice} asserts it, {@code reconstructFragments} trims a partial-best corner
     * tail). Same-meaning-in-every-field invariant as the other sentinels: {@link #isCornerCut} takes a
     * bare {@code int}.
     */
    public static final int CORNER_FRAG = 61;

    /** Whether {@code frag} is the {@link #CORNER_FRAG} sentinel (a corner-cut chain node — not a place). */
    public static boolean isCornerCut(int frag) {
        return frag == CORNER_FRAG;
    }

    /** Per-block MINE ticks at the reference (stone) hardness; scaled by {@code avgSolidHardness/STONE_REF}. */
    public static final float MINE_PER_BLOCK = LeafCostComputer.MINE_PER_BLOCK;                    // 3.0

    /** The hardness nibble at which the mine cost is unscaled (stone) — see {@link FragmentBuilder}. */
    public static final int STONE_REF_NIBBLE = FragmentBuilder.STONE_HARDNESS_NIBBLE;             // 4

    /**
     * Wall thickness (blocks) charged for a non-overlapping inter-region opening reached by mining (the
     * fragment touches the shared face but its footprint does not line up with ours). Ordinal, S5-tunable.
     */
    private static final int WALL_MINE_BLOCKS = 4;

    /**
     * Per-excess-block penalty for a drop deeper than {@code safeFall} through a <b>provably floorless</b>
     * uniform {@link RegionFragments#KIND_AIR} region — the one vertical transit this tier can prove is a real
     * free fall. Dear enough (≈ a place/mine per block) that the region A* prefers a <b>gradual</b> descent
     * through MIXED regions with real floors over a free-fall shaft. Ordinal, S5-tunable.
     *
     * <p><b>Scope (owner ruling, 2026-08-02):</b> {@link #uniformTransitCost}'s AIR chute ONLY. It used to be
     * charged on every MIXED fragment transit too (via {@link #dyCost}), which over-estimated the one region
     * class whose interior we cannot see — see the stairs-optimism note on {@link #walkCost} and
     * NOTES-region-findings.md §4.
     */
    private static final float UNSAFE_VERTICAL_PENALTY = 16f;

    /** Sentinel for "no portal cell" in the SoA portal arrays (the start node). */
    private static final int NO_PORTAL = RegionPathPlan.NO_PORTAL;

    // ---------------------------------------------------------------------------------------------------
    // Entry-face node identity (PERF-DESIGN-region-dig-through.md §2). The SEARCH node is
    // (region, fragment, entryFace) — the face (0..5) through which the node was entered, plus two sentinels.
    // Making entry part of the key keeps the §4 entry→exit walk cost a FIXED edge cost (consistent A*): a
    // fragment "entered from north" and "…from south" are distinct rows. Folded into the free high bits 55..57
    // of the physical fragmentKey; CONSUMERS stay physical (see fragmentNodeKey) — entryFace never leaks out.
    // (2026-07 packLevelKey repack: entry-face moved down one bit, 56→55, tracking the 6→5-bit ry narrowing.)
    // ---------------------------------------------------------------------------------------------------

    /** Entry-face sentinel: the start node (no incoming crossing; hop-0 traversal anchors on the bot's cell). */
    public static final int ENTRY_START = 6;

    /** Entry-face sentinel: reached by an intra-region mine edge (entry opening is the sibling centroid, no face). */
    public static final int ENTRY_INTERIOR = 7;

    /**
     * Fold a 3-bit {@code entryFace} (0..5 face, or {@link #ENTRY_START}/{@link #ENTRY_INTERIOR}) into bits 55..57
     * AND the 6-bit {@code fromFrag} (the fragment the search last hopped FROM; {@link #VIRTUAL_START_FRAG} at the
     * root) into bits 58..63 of the physical key — so the SEARCH node identity is
     * {@code (region, current-fragment, entry-face, from-fragment)} (NOTES-region-tier.md §1, §1.1). Two
     * approaches into one fragment from the same face but different predecessors are now DISTINCT nodes, so the
     * search can try the second after the first is blamed (the two-hallways / A==G cliff fixes).
     */
    private static long searchKey(long physKey, int entryFace, int fromFrag) {
        return physKey ^ ((long) (entryFace & 0x7) << 55) ^ ((long) (fromFrag & 0x3F) << 58);
    }

    /**
     * The FULL search-node key {@code (region, fragment, entry-face, from-fragment)} — the single shared builder
     * used by BOTH the search-time V-approach blacklist check ({@link #relaxVirtualGoal}) AND the blame add-side
     * ({@link com.orebit.mod.pathfinding.PathPlan#blockedHop}) so the two can never drift (parity requirement,
     * NOTES-region-tier.md §1.1). Entry-face is retained in the row (not reduced away) to avoid
     * over-invalidation when two predecessors share a region-local fragment id but enter through different faces.
     */
    public static long approachRowKey(int rx, int ry, int rz, int frag, int entryFace, int fromFrag) {
        return searchKey(fragmentKey(rx, ry, rz, frag), entryFace, fromFrag);
    }

    /** The full V-approach row key for skeleton step {@code step} (the approach into V) — the ONE builder
     *  {@link PathPlan#blockedHop} and the region tests share, so the add-side key can never drift from the
     *  relaxVirtualGoal check. from-fragment = the predecessor step's fragment (VIRTUAL_START_FRAG at the
     *  root); entry-face = reconstructed geometrically from the predecessor region delta (FROM-TO). */
    public static long approachRowKeyForStep(RegionPathPlan sk, int step) {
        final int fromFrag = (step - 1 >= 0) ? sk.fragmentId(step - 1) : VIRTUAL_START_FRAG;
        return approachRowKey(sk.rx(step), sk.ry(step), sk.rz(step), sk.fragmentId(step),
                approachEntryFaceForStep(sk, step), fromFrag);
    }

    private static int approachEntryFaceForStep(RegionPathPlan sk, int step) {
        if (step - 1 < 0) return ENTRY_START;
        final int dx = sk.rx(step - 1) - sk.rx(step);
        final int dy = sk.ry(step - 1) - sk.ry(step);
        final int dz = sk.rz(step - 1) - sk.rz(step);
        if (dx == 0 && dy == 0 && dz == 0) return ENTRY_INTERIOR;
        if (dx != 0) return dx > 0 ? 1 : 0;
        if (dy != 0) return dy > 0 ? 3 : 2;
        return dz > 0 ? 5 : 4;
    }

    /** One reusable region-search state per thread, reset at the top of each {@link #plan}. */
    private static final ThreadLocal<Nodes> SEARCH = ThreadLocal.withInitial(() -> new Nodes(256, 512));

    /**
     * A SECOND reusable region-search state per thread, for the goal-rooted {@link #costToGoalField} Dijkstra —
     * kept distinct from {@link #SEARCH} because a block-tier search may drive a cost-field build while a region
     * A* is still in flight on the same thread (they must not clobber each other's {@link Nodes} table).
     */
    private static final ThreadLocal<Nodes> FIELD_SEARCH = ThreadLocal.withInitial(() -> new Nodes(256, 512));

    /**
     * Plan a <b>direct level-0 fragment skeleton</b> from {@code startFloor} to {@code goalFloor} (HPA-FRAGMENTS.md
     * §S3): node = {@code (region, fragment)}, edges derived not stored. Resolves the start/goal fragment, short-
     * circuits the trivial same-region-same-fragment case, and otherwise runs the level-0 fragment A* to the goal.
     * Long-range routing is the {@link HierarchicalRegionPlan} cascade's job (it plans per level via
     * {@link #planWithin}); this entry is the single-search level-0 form used by {@code /bot trace} and the unit
     * tests. Lazily builds the leaves it touches via {@link RegionGrid#ensureLeaf}.
     *
     * @return the level-0 skeleton (index 0 = start region), or {@code null} if no route is found within the
     *         expansion budget / for these caps (a best-so-far partial on a budget hit, per
     *         {@link #REGION_PARTIAL_ON_BUDGET}).
     */
    public static RegionPathPlan plan(ServerLevel level, RegionGrid grid, BlockPos startFloor,
                                      BlockPos goalFloor, BotCaps caps) {
        return plan(level, grid, startFloor, goalFloor, caps, RegionMineModel.DEFAULT);
    }

    /**
     * As {@link #plan(ServerLevel, RegionGrid, BlockPos, BlockPos, BotCaps)}, with the bot's tool-aware region
     * dig-cost model ({@link RegionMineModel}, PERF-DESIGN region §5). The live follower passes a model built
     * from its real inventory; the no-arg overload uses the stone-tier {@link RegionMineModel#DEFAULT} (headless
     * / tests / {@code /bot trace}).
     */
    public static RegionPathPlan plan(ServerLevel level, RegionGrid grid, BlockPos startFloor,
                                      BlockPos goalFloor, BotCaps caps, RegionMineModel mine) {
        final int minY = grid.minY();
        final BlockPos start = startFloor.above(), goal = goalFloor.above(); // the cells the body is in

        final int srx = RegionAddress.regionX(start.getX(), 0);
        final int sry = RegionAddress.regionY(start.getY(), 0, minY);
        final int srz = RegionAddress.regionZ(start.getZ(), 0);

        final int grx = RegionAddress.regionX(goal.getX(), 0);
        final int gry = RegionAddress.regionY(goal.getY(), 0, minY);
        final int grz = RegionAddress.regionZ(goal.getZ(), 0);

        return planFragments(grid, minY, start, goal, srx, sry, srz, grx, gry, grz,
                caps.canBreak(), caps.canPlace(), caps.safeFallDistance(), mine);
    }

    /** Move {@code from} toward {@code to} by up to {@code maxStep}, never past {@code to}. */
    private static int stepToward(int from, int to, int maxStep) {
        int d = to - from;
        if (Math.abs(d) <= maxStep) return to;
        return from + (d > 0 ? maxStep : -maxStep);
    }

    // ===================================================================================================
    // Fragment-model A* (HPA-FRAGMENTS.md §S3) — node = (region, fragment); every edge cost DERIVED (§2.2)
    // ===================================================================================================

    /**
     * Plan a direct level-0 fragment-model skeleton (HPA-FRAGMENTS.md §S3). Resolves the start/goal
     * <b>fragment</b> within each region (the component holding the cell the body is in; {@code 0} for
     * uniform/collapsed), short-circuits the same-region-same-fragment case, and otherwise runs the level-0
     * fragment A* straight to the goal. Long-range scale is the {@link HierarchicalRegionPlan} cascade's job
     * (it plans per level via {@link #planWithin}); this is the single-search level-0 entry behind {@link #plan}.
     */
    private static RegionPathPlan planFragments(RegionGrid grid, int minY, BlockPos start,
                                                BlockPos goal, int srx, int sry, int srz,
                                                int grx, int gry, int grz,
                                                boolean canBreak, boolean canPlace, int safeFall,
                                                RegionMineModel mine) {
        // §1: the FORWARD skeleton prices digging with a fixed wooden-pickaxe economy (inventory-independent
        // shape), NOT the caller's real tool. The `mine` param is retained for API symmetry with the reverse
        // field (costToGoalField), which DOES use the bot's real tool.
        final RegionMineModel fwdMine = FORWARD_MINE;
        grid.ensureLeaf(srx, sry, srz);
        grid.ensureLeaf(grx, gry, grz);
        final int startFrag = anchorFragment(grid, 0, srx, sry, srz, start);

        // Skeleton-side virtual goal: seed the goal as a virtual node V reached from its APPROACHES (its own
        // fragment + walkable face-neighbors for a MIXED goal, dig pockets for a break-capable buried goal). When
        // it engages, the goal fragment is VIRTUAL_GOAL_FRAG and the trivial short-circuit is skipped (even a
        // start-adjacent goal routes through an approach edge). Falls back to nearest-centroid.
        final DigSeedSet digSeeds = buildGoalApproaches(grid, minY, goal, canBreak, fwdMine);
        final int goalFrag = digSeeds != null ? VIRTUAL_GOAL_FRAG
                : nearestFragment(grid, 0, grx, gry, grz, goal);

        // Trivial: same region AND same fragment ⇒ a one-step plan (no portal). Different fragments in the
        // same region is NOT trivial — it must route through an intra-region mine edge (run the A*). A virtual
        // goal is never trivial (the goal is reached by digging, run the A*).
        if (digSeeds == null && srx == grx && sry == gry && srz == grz && startFrag == goalFrag) {
            int[] rx = {srx}, ry = {sry}, rz = {srz}, fr = {startFrag};
            int[] px = {NO_PORTAL}, py = {NO_PORTAL}, pz = {NO_PORTAL};
            return new RegionPathPlan(rx, ry, rz, fr, px, py, pz, 1, minY, true);
        }

        return planLevelFragments(0, grid, minY, srx, sry, srz, startFrag,
                start.getX(), start.getY(), start.getZ(),
                grx, gry, grz, goalFrag, true, canBreak, canPlace, safeFall, null, fwdMine, digSeeds, null, null);
    }

    // ---------------------------------------------------------------------------------------------------
    // Cap-safe level selection (HPA-FRAGMENTS.md §S5) — pick the finest level whose search box fits the budget
    // ---------------------------------------------------------------------------------------------------

    /**
     * The cap-safe one-axis Chebyshev radius at {@code level}: {@code ½·√(CAP_SAFE_NODES / verticalRegions(L))}.
     * A search confined to ±this many cells per horizontal axis explores at most {@code (2·r)² × vert ≤
     * CAP_SAFE_NODES} cells — so it cannot flood the {@link #MAX_REGION_EXPANSIONS} backstop by area. At the
     * quadtree levels ({@code vert==1}) this is {@code ½·√CAP_SAFE_NODES}; lower (octree) levels shrink it by
     * the vertical depth.
     */
    static int maxChebAtLevel(int level) {
        return MAX_CHEB_BY_LEVEL[level];
    }

    /**
     * Precomputed {@link #maxChebAtLevel} for every planned level (0..{@link RegionAddress#MAX_COARSE_LEVEL}) —
     * the value is a pure function of {@code level} (a {@code sqrt} over a per-level constant), so it is baked
     * once at class-init rather than recomputed per search / per §3a flood check (the sqrt on the search path
     * was a measurable region-tier cost).
     */
    private static final int[] MAX_CHEB_BY_LEVEL = computeMaxChebByLevel();

    private static int[] computeMaxChebByLevel() {
        int[] table = new int[RegionAddress.MAX_COARSE_LEVEL + 1];
        for (int level = 0; level < table.length; level++) {
            double r = Math.sqrt((double) CAP_SAFE_NODES / RegionAddress.verticalRegions(level)) / 2.0;
            int ri = (int) Math.floor(r);
            table[level] = ri < 1 ? 1 : ri;
        }
        return table;
    }

    /** Start→goal Chebyshev distance in level-{@code level} regions (vertical pinned to 0 above OCTREE_TOP). */
    private static int chebAtLevel(int level, int srx, int sry, int srz, int grx, int gry, int grz) {
        int sLx = srx >> level, sLz = srz >> level;
        int gLx = grx >> level, gLz = grz >> level;
        int sLy = (level >= RegionAddress.OCTREE_TOP) ? 0 : (sry >> level);
        int gLy = (level >= RegionAddress.OCTREE_TOP) ? 0 : (gry >> level);
        return Math.max(Math.abs(gLx - sLx), Math.max(Math.abs(gLy - sLy), Math.abs(gLz - sLz)));
    }

    /**
     * Chebyshev distance (in level-L regions) from a popped node to the search start — the §3a flood radius test.
     * Both coords are already at the search level (region coords straight off the node/start params); above
     * {@link RegionAddress#OCTREE_TOP} the vertical is pinned to 0 by {@link RegionAddress#regionY}, so the raw
     * axis diffs are correct without a per-level shift.
     */
    private static int chebFromStart(int crx, int cry, int crz, int srx, int sry, int srz) {
        return Math.max(Math.abs(crx - srx), Math.max(Math.abs(cry - sry), Math.abs(crz - srz)));
    }

    /**
     * The finest level whose start→goal box is cap-safe (Chebyshev ≤ {@link #maxChebAtLevel}); capped at
     * {@link RegionAddress#MAX_COARSE_LEVEL} (no world root). For a goal beyond even that level's cap-safe reach
     * the {@link HierarchicalRegionPlan} cascade clamps its top-level search toward it and re-plans on approach
     * — the pyramid is never made taller.
     */
    static int chooseCapSafeLevel(int srx, int sry, int srz, int grx, int gry, int grz) {
        for (int L = 0; L < RegionAddress.MAX_COARSE_LEVEL; L++) {
            if (chebAtLevel(L, srx, sry, srz, grx, gry, grz) <= maxChebAtLevel(L)) {
                return L;
            }
        }
        return RegionAddress.MAX_COARSE_LEVEL;
    }

    /**
     * Plan a <b>windowed</b> level-{@code level} fragment skeleton from the bot toward a handed-down sub-goal —
     * the per-level search the {@link HierarchicalRegionPlan} cascade invokes at every level of its stack
     * (HPA-CASCADE.md §S6.2): clamp the sub-goal to {@link #maxChebAtLevel} of the bot's cell, then run the
     * level-parameterized {@link #planLevelFragments}.
     *
     * <p>The {@code subGoalWorld} is converted to level-{@code level} region coords and <b>clamped to
     * {@link #maxChebAtLevel}</b> of the bot's cell, so even a far hand-down stays cap-safe by construction
     * (HPA-CASCADE.md §4, §8). {@code reachedGoalRegion} is set iff that clamped cell is the {@code realGoal}'s
     * own cell at this level — so a skeleton flags goal-reached only when it genuinely ends at the true goal
     * region (an intermediate near segment correctly reports {@code false}). The start/goal fragments are
     * resolved by nearest centroid, exactly as {@link #plan} does for the leaf.
     *
     * @param level        the pyramid level to plan at (0 = leaves)
     * <p>All three cells are BODY cells (one above the floor cell stood on), as portal cells already are: a
     * region describes the space to move through, and the floor cell can lie in the region below.
     *
     * @param botCell       the cell the bot's body is in (the search start, mapped to this level)
     * @param subGoalWorld  the world sub-goal handed down from the level above (clamped here)
     * @param realGoal      the navigation's true goal cell (only used to set {@code reachedGoalRegion})
     * @param blacklist     this level's forbidden crossings (may be {@code null})
     * @return the level-tagged fragment skeleton, or {@code null} if no route within the budget/caps
     */
    public static RegionPathPlan planWithin(int level, RegionGrid grid, int minY,
                                            BlockPos botCell, BlockPos subGoalWorld, BlockPos realGoal,
                                            BotCaps caps, RegionEdgeBlacklist blacklist) {
        return planWithin(level, grid, minY, botCell, subGoalWorld, realGoal, caps, blacklist,
                RegionMineModel.DEFAULT, null);
    }

    /**
     * As {@link #planWithin(int, RegionGrid, int, BlockPos, BlockPos, BlockPos, BotCaps, RegionEdgeBlacklist)},
     * with the bot's tool-aware region dig-cost model ({@link RegionMineModel}, §5). The cascade
     * ({@link HierarchicalRegionPlan}) threads the model built once from the bot's inventory.
     */
    public static RegionPathPlan planWithin(int level, RegionGrid grid, int minY,
                                            BlockPos botCell, BlockPos subGoalWorld, BlockPos realGoal,
                                            BotCaps caps, RegionEdgeBlacklist blacklist, RegionMineModel mine,
                                            RegionTube tube) {
        return planWithin(level, grid, minY, botCell, subGoalWorld, realGoal, caps, blacklist, mine, tube, null);
    }

    /** As above. A search on the way to the goal is also done at any node of {@code via}; {@code subGoalWorld} then
     *  only gives the direction. Unused when this search ends at the real goal, or starts in {@code via}. */
    static RegionPathPlan planWithin(int level, RegionGrid grid, int minY,
                                     BlockPos botCell, BlockPos subGoalWorld, BlockPos realGoal,
                                     BotCaps caps, RegionEdgeBlacklist blacklist, RegionMineModel mine,
                                     RegionTube tube, CoarseNode via) {
        final int sx = RegionAddress.regionX(botCell.getX(), level);
        final int sz = RegionAddress.regionZ(botCell.getZ(), level);
        final int sy = RegionAddress.regionY(botCell.getY(), level, minY);

        // Clamp the sub-goal to the cap-safe radius of the bot's cell (binds only for a far hand-down / the
        // capped top level); a clamped search ends at a waypoint the cascade slides toward on the next exit.
        final int m = maxChebAtLevel(level);
        final int gx = stepToward(sx, RegionAddress.regionX(subGoalWorld.getX(), level), m);
        final int gz = stepToward(sz, RegionAddress.regionZ(subGoalWorld.getZ(), level), m);
        final int gy = stepToward(sy, RegionAddress.regionY(subGoalWorld.getY(), level, minY), m);

        final boolean reached = gx == RegionAddress.regionX(realGoal.getX(), level)
                && gz == RegionAddress.regionZ(realGoal.getZ(), level)
                && gy == RegionAddress.regionY(realGoal.getY(), level, minY);

        ensureNode(grid, level, sx, sy, sz);
        ensureNode(grid, level, gx, gy, gz);
        final int sFrag = anchorFragment(grid, level, sx, sy, sz, botCell);

        // §1: the FORWARD skeleton prices digging with a fixed wooden-pickaxe economy (inventory-independent);
        // the caller's real `mine` is retained for API symmetry (the reverse cost-to-goal field uses it).
        final RegionMineModel fwdMine = FORWARD_MINE;

        // Skeleton-side virtual goal, but only at LEVEL 0 (walkable-neighbor overlap + the dig-flood are leaf-scale)
        // AND only when this level's clamped goal region IS the real goal region (reached) — a mid-route clamped
        // sub-goal isn't the goal, so its centroid fragment stays the target. Rooted at the REAL goal cell. Note a
        // no-break bot now also gets multi-approach walkable seeds (new: the per-approach reachability fix).
        final DigSeedSet digSeeds = (level == 0 && reached)
                ? buildGoalApproaches(grid, minY, realGoal, caps.canBreak(), fwdMine) : null;
        // Goal anchor: the same containment resolution as the start (a faceless sealed pocket captures the
        // goal's centroid guess exactly as it captures the start's). A CLAMPED sub-goal (subGoalWorld outside
        // the (gx,gy,gz) region) fails containedFragment's ancestor check and falls back to nearest-centroid
        // — the pre-existing behavior for waypoint regions.
        final int gFrag = digSeeds != null ? VIRTUAL_GOAL_FRAG
                : anchorFragment(grid, level, gx, gy, gz, subGoalWorld);

        return planLevelFragments(level, grid, minY, sx, sy, sz, sFrag,
                botCell.getX(), botCell.getY(), botCell.getZ(),
                gx, gy, gz, gFrag, reached, caps.canBreak(), caps.canPlace(), caps.safeFallDistance(),
                blacklist, fwdMine, digSeeds, tube,
                reached || via == null || via.contains(grid, sx, sy, sz, sFrag) ? null : via);
    }

    /**
     * Fragment A* over {@code (region, fragment)} nodes at an arbitrary {@code level} (0 = leaves, the direct
     * branch; {@code >0} = the rolled-up coarse pyramid, the scale-guard branch). All geometry/cost is
     * level-aware (region span {@link RegionAddress#sideOf}, footprint world-projection, octree/quadtree
     * vertical) so the identical edge model applies at every resolution. Expands each node into derived portal
     * edges (footprint-overlap on a shared face), intra-region mine edges (to sibling fragments), and
     * uniform-kind transit edges (into SOLID/AIR/WATER/collapsed neighbours) — HPA-FRAGMENTS.md §2. Terminates
     * on the specific {@code (goal region, goalFrag)} node so a sealed goal is forced through its mine edge.
     *
     * <p>When {@code canBreak} is false (a no-break bot), <b>every mining-based edge is dropped</b>: intra-region
     * sibling digs, the non-overlapping-footprint "mine to the nearest fragment" fallback, and transits into a
     * uniform SOLID neighbour. Only real walkable connectivity remains — overlapping-footprint portals plus
     * AIR/WATER/unbuilt transits — so the graph is <b>no longer guaranteed connected</b> and the search can
     * legitimately FAIL (the goal sits behind rock the bot cannot remove). This is the fix for a no-break bot
     * being routed at unmineable rock and then thrashing when the block tier can't dig (the {@code noBreakCap}
     * dead-end).
     */
    private static RegionPathPlan planLevelFragments(int level, RegionGrid grid, int minY,
                                                      int srx, int sry, int srz, int startFrag,
                                                      int startWx, int startWy, int startWz,
                                                      int grx, int gry, int grz, int goalFrag,
                                                      boolean reachedGoalRegion,
                                                      boolean canBreak, boolean canPlace, int safeFall,
                                                      RegionEdgeBlacklist blacklist, RegionMineModel mine,
                                                      DigSeedSet digSeeds, RegionTube tube, CoarseNode via) {
        // Bracket the whole search so ensureLeaf/rebuildLeaf/startFragmentByFlood box each chunk key at most once
        // per search instead of once per edge-relaxation (RegionGrid per-search column cache).
        final long colTok = grid.beginColumnCache();
        try {
        final Nodes nodes = SEARCH.get();
        nodes.reset();
        LAST_WAS_FLOOD.get()[0] = false; // §3a: cleared here; set only if the cap-safe flood guard trips below
        // Tube-drain signal: cleared per search like the flood flag. The touch mask is NOT cleared — it is
        // read only behind lastWasTubeConfined(), so a stale mask is unreachable.
        LAST_TUBE_CONFINED.get()[0] = false;
        resetCornerStats(canPlace);

        // Heuristic scale: SimpleRegionHeuristic is calibrated per LEVEL-0 region (COST_PER_REGION = one leaf
        // walk). At level L the derived edge costs scale with sideOf(L) = LEAF<<L, so scale h the same (×2^L)
        // to keep g and h in the same units — otherwise the coarse search is ~2^L under-guided and floods loaded
        // terrain (the level-0 Dijkstra-flood failure mode, re-expressed at coarse resolution). Level 0 ⇒ ×1.
        final float hScale = 1 << level;

        final int startRow = nodes.intern(
                searchKey(fragmentKey(srx, sry, srz, startFrag), ENTRY_START, VIRTUAL_START_FRAG),
                srx, sry, srz, startFrag, ENTRY_START, VIRTUAL_START_FRAG);
        nodes.g[startRow] = 0f;
        nodes.f[startRow] = HEURISTIC.estimate(srx, sry, srz, grx, gry, grz) * hScale;
        // Seed the shell bookkeeping. LEVEL, not 0: srx/sry/srz are region coords AT THIS SEARCH'S LEVEL, so
        // probing level 0 with them reads an unrelated leaf and mislabels every coarse search's start row.
        nodes.unbuilt[startRow] = grid.fragmentRecord(level, srx, sry, srz) == null;
        nodes.h[startRow] = nodes.f[startRow]; // g == 0 at the start, so f IS h here
        // Depth 0 in the built world. A bot standing in the void anchors its OWN shell at 1: its position is
        // a fact, not speculation, so it gets the same budget as any shell cell — and the descent clause
        // still carries a long bridge toward a distant goal from there.
        nodes.depth[startRow] = nodes.unbuilt[startRow] ? 1 : 0;
        nodes.portalX[startRow] = NO_PORTAL;
        nodes.portalY[startRow] = NO_PORTAL;
        nodes.portalZ[startRow] = NO_PORTAL;
        nodes.push(startRow);

        int expansions = 0;
        int reachedRow = -1;
        boolean budgetHit = false;
        int bestRow = startRow;       // closest-to-goal node seen (min heuristic) — for the FAIL diagnostic
        float bestH = Float.MAX_VALUE;
        // §3a: the cap-safe flood radius is constant for this search's level — hoist it out of the per-pop loop
        // (maxChebAtLevel does a sqrt; computing it per expansion regressed the region bench ~20-30%).
        final int floodRadius = maxChebAtLevel(level);
        // The forward pass's pillar rate: inventory-blind but config-aware (RegionPlaceModel.forward, the
        // place-side sibling of RegionMineModel.WOODEN — baked from config at server start). Hoisted to a local
        // so the per-pop loop reads a stack slot, not a volatile.
        final float pillarFwd = RegionPlaceModel.forward().pillarPerBlock();

        while (nodes.heapSize > 0) {
            int current = nodes.pop();
            if (nodes.poppedF > nodes.f[current]) continue; // stale heap entry

            final int crx = nodes.x[current], cry = nodes.y[current], crz = nodes.z[current];
            final int fragA = nodes.frag[current];
            if ((crx == grx && cry == gry && crz == grz && fragA == goalFrag)
                    || (via != null && via.contains(grid, crx, cry, crz, fragA))) {
                if (TRACE) trace("GOAL reached region=" + crx + "," + cry + "," + crz + " frag=" + fragA
                        + " g=" + nodes.g[current]);
                reachedRow = current;
                break;
            }
            final float hCur = nodes.f[current] - nodes.g[current];
            if (hCur < bestH) { bestH = hCur; bestRow = current; }
            if (++expansions > MAX_REGION_EXPANSIONS) { budgetHit = true; break; }
            // §3a cap-safe FLOOD guard (NOTES-region-findings.md §3): the cap-safe box holds ≤
            // CAP_SAFE_NODES cells, so a NON-flooding search never expands beyond maxChebAtLevel of the start.
            // A pop past that radius means the search area blew its budget — a flood (the free-void or a wide
            // obstacle the clamped goal can't be reached around inside the box). Abort and signal the cascade to
            // WIDEN THE LENS (restart at a coarser level, blacklisting NOTHING — a valid region we merely reached
            // while flooding, not a proven-bad hop). Returns null (no flood partial). Checked every 64 pops (like
            // the block tier's periodic budget check): a flood does thousands of pops so it's still caught within
            // 64 expansions of leaving the box, while the common small search pays only a mask-compare per pop
            // (the per-pop Chebyshev math otherwise regressed the sub-µs region bench ~20%).
            if (tube == null && (expansions & 63) == 0 && chebFromStart(crx, cry, crz, srx, sry, srz) > floodRadius) {
                LAST_WAS_FLOOD.get()[0] = true;
                if (TRACE) trace("FLOOD guard L" + level + ": pop region=" + crx + "," + cry + "," + crz
                        + " exceeds maxCheb=" + floodRadius + " from start=" + srx + "," + sry + "," + srz);
                return null;
            }

            // The pillarField arg is no longer inert on the forward pass: since the AIR chute stopped using a
            // hardcoded behavioral rate (2026-08-02), forward reads it too — hence the real pillarFwd model.
            expandNode(nodes, current, expansions, grid, level, minY, grx, gry, grz,
                    startWx, startWy, startWz, canBreak, canPlace, safeFall, blacklist, mine,
                    pillarFwd, hScale, null, tube, false);

            // Skeleton-side virtual goal: if this popped node is one of the goal's APPROACHES (its own fragment, a
            // walkable face-neighbor, or a dig-reachable pocket), offer a virtual edge into V at that approach's
            // cost — so the search can terminate through HERE instead of routing the fragment graph around to the
            // goal's centroid. goalFrag is VIRTUAL_GOAL_FRAG in this mode, so V's pop trips the goal test above on
            // the next iteration.
            if (digSeeds != null) {
                final int idx = digSeeds.indexOf(fragmentKey(crx, cry, crz, fragA));
                if (idx >= 0) {
                    final float approachCost;
                    if (digSeeds.dig[idx]) {
                        approachCost = digSeeds.costs[idx]; // dig pocket: adjacency dig cost (goalDigSeeds distance)
                    } else {
                        // Walkable approach: the region tier's own octile walkCost from where the search ENTERED
                        // this region (its portal cell, or the search start for the start node) to the goal cell —
                        // lateral Traverse + vertical Pillar/MineDown. Measuring from the ENTRY (not the far
                        // crossing into the goal region) is what re-charges this region's own within-region
                        // traverse — g(node) only covers reaching its entry (§4 prices the FROM-region's
                        // traverse), so a far-corner entry pays the full corner-to-corner span (no cost bypass).
                        // Pillar-priced vertical also steers a no-place bot away from a LOW entry into an
                        // over-connected goal fragment before the blacklist even engages.
                        final int px = nodes.portalX[current] == NO_PORTAL ? startWx : nodes.portalX[current];
                        final int py = nodes.portalX[current] == NO_PORTAL ? startWy : nodes.portalY[current];
                        final int pz = nodes.portalX[current] == NO_PORTAL ? startWz : nodes.portalZ[current];
                        approachCost = walkCost(digSeeds.goalWx - px, digSeeds.goalWy - py, digSeeds.goalWz - pz,
                                canPlace, safeFall, false, pillarFwd);
                    }
                    relaxVirtualGoal(nodes, current, approachCost, digSeeds.dig[idx], grx, gry, grz,
                            digSeeds.goalWx, digSeeds.goalWy, digSeeds.goalWz, blacklist);
                }
            }
        }

        if (reachedRow == -1) {
            if (Debug.ENABLED) {
                final int cheb = Math.max(Math.abs(grx - srx),
                        Math.max(Math.abs(gry - sry), Math.abs(grz - srz)));
                OrebitCommon.LOGGER.info("[Orebit] region plan FAIL start=({},{},{}) goal=({},{},{}) cheb={}regions"
                        + " — {} after {} expansions; closest region=({},{},{}) h={} (heuristic {} ticks/region);"
                        + " heapLeft={}",
                        srx, sry, srz, grx, gry, grz, cheb,
                        budgetHit ? "HIT EXPANSION BUDGET" : "heap drained (disconnected?)", expansions,
                        nodes.x[bestRow], nodes.y[bestRow], nodes.z[bestRow], bestH,
                        SimpleRegionHeuristic.COST_PER_REGION, nodes.heapSize);
            }
            // Best-so-far PARTIAL on a BUDGET hit (a maze-detour flood that the cap-safe box-bound can't fully
            // prevent): return the skeleton to the closest-to-goal node so the bot makes progress and re-plans,
            // instead of giving up. A heap-drain (no budgetHit) is a genuine no-route for these caps → null.
            if (budgetHit && REGION_PARTIAL_ON_BUDGET && bestRow != startRow) {
                return reconstructFragments(nodes, startRow, bestRow, minY, level, false);
            }
            if (tube != null) {
                // Tube-confined failure (heap drain, or a budget hit with no partial, inside the corridor):
                // the corridor cannot be refined at this level — evidence against the PARENT corridor, not a
                // disconnection. Raise the escalation signal + the parent-cell touch mask for realized blame.
                LAST_TUBE_CONFINED.get()[0] = true;
                LAST_TUBE_TOUCHED_MASK.get()[0] = collectTubeTouchedMask(nodes, tube);
            }
            return null;
        }
        return reconstructFragments(nodes, startRow, reachedRow, minY, level, reachedGoalRegion);
        } finally {
            grid.endColumnCache(colTok);
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // Skeleton-side virtual goal node V — the goal reached by any of its APPROACHES. Two approach kinds feed the
    // one virtual node: (a) WALKABLE approaches (the goal fragment G itself + every neighbor-region fragment
    // whose face footprint overlaps G's on the shared face) — the per-approach reachability fix: a MIXED goal
    // fragment over-connects vertically (a bot swims/falls into its low cell but can't ascend to the goal cell),
    // so each entry face is an INDEPENDENTLY-blacklistable hop; the block tier prunes the approaches it can't
    // realize and the region A* reroutes to a reachable one; (b) DIG approaches (a break-capable bot's
    // dig-reachable pockets of a buried/walled goal). Instead of routing to a nearest-centroid pocket, each
    // approach connects to V by a virtual edge priced at its crossing/dig cost — the forward analog of
    // costToGoalField's multi-source seed. Level-0 only.
    // ---------------------------------------------------------------------------------------------------

    /**
     * The goal approaches for one goal: parallel {@code keys[]} (physical {@link #fragmentKey}), {@code costs[]}
     * (the virtual-edge cost from that approach into the goal cell — {@link #APPROACH_COST} for a walk, the dig
     * cost for a dig-through, {@code 0} for the goal's own fragment), and {@code dig[]} (whether the last hop is a
     * dig-through, so the block tier aims at a buried cell vs. snaps a normal crossing). A small per-plan value
     * (few approaches); {@link #indexOf} is a linear scan — no per-pop map boxing on the region A* loop.
     */
    static final class DigSeedSet {
        final long[] keys;
        final float[] costs;
        final boolean[] dig;
        final int goalWx, goalWy, goalWz;
        DigSeedSet(long[] keys, float[] costs, boolean[] dig, int goalWx, int goalWy, int goalWz) {
            this.keys = keys; this.costs = costs; this.dig = dig;
            this.goalWx = goalWx; this.goalWy = goalWy; this.goalWz = goalWz;
        }
        /** The index of physical fragment key {@code physKey} among the approaches, or {@code -1} if not one. */
        int indexOf(long physKey) {
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] == physKey) return i;
            }
            return -1;
        }
    }

    /**
     * Max distinct approaches seeded: the self-approach + ≤6 faces × a few overlapping neighbor fragments + the
     * {@code MAX_GOAL_DIG_CELLS}-bounded dig pockets. Extras beyond this are dropped (a very fragmented goal
     * neighborhood — rare).
     */
    private static final int MAX_APPROACHES = 40;

    /**
     * Nominal placeholder cost a WALKABLE approach is enumerated with. The forward search OVERRIDES it with the
     * entry-aware octile {@code walkCost(node.portal → goal)} at relax time (see {@link #relaxVirtualGoal}'s
     * caller), so this value is not the real forward cost; it only stands in as the sink's {@code cost} argument
     * (the field no longer seeds walkable approaches). Kept a small positive so any future stored-cost read is sane.
     */
    private static final float APPROACH_COST = WALK_PER_BLOCK;

    /**
     * Enumerate the goal's approaches (walkable self + face-neighbors for a MIXED goal region; dig pockets for a
     * break-capable bot) and collect them into a {@link DigSeedSet}, or {@code null} when there is no approach
     * OTHER than the goal's own fragment (the caller then routes to a single nearest-centroid goal fragment as
     * before — a fully-sealed / same-fragment goal has no per-side distinction to make, so the virtual goal would
     * only add a redundant hop). Level-0 only. Dedups to the minimum cost per approach.
     */
    private static DigSeedSet buildGoalApproaches(RegionGrid grid, int minY, BlockPos goal,
                                                  boolean canBreak, RegionMineModel mine) {
        final int grx = RegionAddress.regionX(goal.getX(), 0);
        final int gry = RegionAddress.regionY(goal.getY(), 0, minY);
        final int grz = RegionAddress.regionZ(goal.getZ(), 0);
        final long[] keys = new long[MAX_APPROACHES];
        final float[] costs = new float[MAX_APPROACHES];
        final boolean[] dig = new boolean[MAX_APPROACHES];
        final int[] count = { 0 };
        // The virtual goal is only worth engaging when there is an approach OTHER than the goal's own fragment
        // (a walkable neighbor, or a dig pocket) — i.e. a genuinely distinct, individually-blamable way in. A
        // lone self-approach is just today's nearest-centroid with a redundant V hop, so gate it out.
        final boolean[] hasAlternative = { false };
        enumerateGoalApproaches(grid, minY, goal, canBreak, mine,
                (rx, ry, rz, frag, cost, isDig) -> {
                    addApproach(keys, costs, dig, count, fragmentKey(rx, ry, rz, frag), cost, isDig);
                    if (isDig || rx != grx || ry != gry || rz != grz) hasAlternative[0] = true;
                });
        if (count[0] == 0 || !hasAlternative[0]) {
            return null;
        }
        return new DigSeedSet(java.util.Arrays.copyOf(keys, count[0]), java.util.Arrays.copyOf(costs, count[0]),
                java.util.Arrays.copyOf(dig, count[0]),
                goal.getX(), goal.getY(), goal.getZ());
    }

    /** Add one approach to the parallel arrays, deduping by physical key (keep the cheapest, adopt its dig tag). */
    private static void addApproach(long[] keys, float[] costs, boolean[] dig, int[] count,
                                    long key, float cost, boolean isDig) {
        for (int i = 0; i < count[0]; i++) {
            if (keys[i] == key) {
                if (cost < costs[i]) { costs[i] = cost; dig[i] = isDig; }
                return;
            }
        }
        if (count[0] < MAX_APPROACHES) {
            keys[count[0]] = key;
            costs[count[0]] = cost;
            dig[count[0]] = isDig;
            count[0]++;
        }
    }

    /** Sink for {@link #enumerateGoalApproaches}: one approach — its level-0 region/fragment, the virtual-edge
     *  cost into the goal cell, and whether that last hop is a dig-through. */
    @FunctionalInterface
    private interface ApproachSink {
        void accept(int rx, int ry, int rz, int frag, float cost, boolean isDig);
    }

    /**
     * Enumerate the goal's approaches into {@code sink} — the source for the forward virtual-goal seed
     * ({@link #buildGoalApproaches}). Two kinds:
     * <ul>
     *   <li><b>Walkable</b> (a MIXED goal region only — a uniform AIR/WATER/SOLID goal has no per-approach
     *       reachability distinction, so it keeps nearest-centroid): the goal cell's own fragment {@code G} is a
     *       self-approach at cost {@code 0} (reaching the goal fragment = reaching the goal, today's behavior,
     *       made a blamable crossing), and every neighbor-region fragment whose face footprint OVERLAPS {@code G}'s
     *       on the shared face is an approach at {@link #APPROACH_COST}. A uniform-SOLID neighbor is skipped (no
     *       fragment to walk from; a break-capable dig-in is the dig block's job); an AIR/WATER/unbuilt neighbor
     *       contributes its fragment {@code 0}. Approaches are emitted OPTIMISTICALLY — the forward A*'s own
     *       caps gates decide which neighbor is actually reachable, and every seed only makes the admissible cost
     *       field smaller, so over-emission is harmless.</li>
     *   <li><b>Dig</b> (break-capable bot): the goal dig-flood ({@link RegionGrid#goalDigSeeds}) pockets with
     *       {@code digCells >= 1}, each at its dig cost. The {@code digCells == 0} exposed-goal seed is skipped —
     *       it is already the walkable self-approach.</li>
     * </ul>
     */
    private static void enumerateGoalApproaches(RegionGrid grid, int minY, BlockPos goal,
                                                boolean canBreak, RegionMineModel mine, ApproachSink sink) {
        final int grx = RegionAddress.regionX(goal.getX(), 0);
        final int gry = RegionAddress.regionY(goal.getY(), 0, minY);
        final int grz = RegionAddress.regionZ(goal.getZ(), 0);
        grid.ensureLeaf(grx, gry, grz);
        final RegionFragments rfGoal = grid.fragmentRecord(0, grx, gry, grz);

        // (1) Walkable approaches — MIXED goal region with a real goal fragment only.
        if (rfGoal != null && rfGoal.kind() == RegionFragments.KIND_MIXED) {
            final int gFrag = anchorFragment(grid, 0, grx, gry, grz, goal);
            if (gFrag >= 0 && gFrag < rfGoal.fragmentCount()) {
                sink.accept(grx, gry, grz, gFrag, 0f, false); // self-approach (the goal's own fragment)
                for (int f = 0; f < 6; f++) {
                    if (!rfGoal.touchesFace(gFrag, f)) continue;
                    final int packedG = rfGoal.footprint(gFrag, f);
                    final int nrx = RegionAddress.neighborRX(grx, f);
                    final int nry = RegionAddress.neighborRY(gry, f);
                    final int nrz = RegionAddress.neighborRZ(grz, f);
                    grid.ensureLeaf(nrx, nry, nrz);
                    final RegionFragments rfN = grid.fragmentRecord(0, nrx, nry, nrz);
                    final int oppF = RegionAddress.opposite(f);
                    if (rfN == null || rfN.kind() != RegionFragments.KIND_MIXED) {
                        // Uniform / unbuilt neighbor: a uniform-SOLID one is unwalkable (the dig block covers a
                        // break-capable dig-in); AIR/WATER/unbuilt ⇒ its single fragment 0 is the approach.
                        if (rfN != null && rfN.kind() == RegionFragments.KIND_SOLID) continue;
                        sink.accept(nrx, nry, nrz, 0, APPROACH_COST, false);
                        continue;
                    }
                    final int countN = rfN.fragmentCount();
                    for (int fb = 0; fb < countN; fb++) {
                        if (rfN.touchesFace(fb, oppF)
                                && footprintsOverlap(packedG, rfN.footprint(fb, oppF))) {
                            sink.accept(nrx, nry, nrz, fb, APPROACH_COST, false);
                        }
                    }
                }
            }
        }

        // (2) Dig approaches — break-capable bot only (goalDigSeeds self-guards the headless/unresident grid).
        if (canBreak) {
            final float mineUnit = mine.unitsPerBlock(rfGoal != null ? rfGoal.avgSolidHardness() : STONE_REF_NIBBLE);
            grid.goalDigSeeds(goal.getX(), goal.getY(), goal.getZ(), MAX_GOAL_DIG_CELLS,
                    (rx, ry, rz, frag, digCells) -> {
                        if (digCells <= 0) {
                            return; // exposed-goal seed — already the walkable self-approach
                        }
                        grid.ensureLeaf(rx, ry, rz);
                        final float cost = digCost(digCells, 0, mineUnit);
                        if (TRACE) trace("  DIG-SEED pocket region=" + rx + "," + ry + "," + rz + " frag=" + frag
                                + " digCells=" + digCells + " -> V cost=" + cost);
                        sink.accept(rx, ry, rz, frag, cost, true);
                    });
        }
    }

    /**
     * Relax the virtual approach edge from an approach {@code curRow} into the virtual goal node V =
     * {@code (grx,gry,grz,}{@link #VIRTUAL_GOAL_FRAG}{@code )} at {@code approachCost}. V's heuristic is 0 (it sits
     * at the goal), its portal is the goal cell (so the reconstructed skeleton tail carries it), and its parent is
     * the cheapest approach — so the forward A* terminates at V having routed through the approach that minimises
     * {@code path-to-approach + approach-cost}. {@code isDig} marks a dig-through last hop (the block tier aims at
     * the buried cell) vs. a walk (it snaps a normal crossing). Idempotent (a dearer later edge is ignored).
     */
    private static void relaxVirtualGoal(Nodes nodes, int curRow, float approachCost, boolean isDig,
                                         int grx, int gry, int grz, int goalWx, int goalWy, int goalWz,
                                         RegionEdgeBlacklist blacklist) {
        // Online repair — the load-bearing half of the per-approach model: each (approach → V) is an
        // INDEPENDENTLY-blacklistable crossing. Skip the approach the block tier proved it cannot realize, so
        // the region A* is FORCED to route to a DIFFERENT approach (a different side of the goal) instead of
        // re-offering the same dead entry every replan. The FROM side is the FULL approach node key
        // (region + fragment + entry-face + from-fragment), so blaming (A|from=S → V) leaves (A|from=staircase
        // → V) alive when A==G — the load-bearing approach-conditioning (NOTES-region-tier.md §1.1, §2).
        // Must equal PathPlan.blockedHop's add-side approachRowKey for the same realized route (parity).
        if (blacklist != null
                && blacklist.contains(approachRowKey(nodes.x[curRow], nodes.y[curRow], nodes.z[curRow],
                        nodes.frag[curRow], nodes.entryFace[curRow], nodes.fromFrag[curRow]),
                        fragmentKey(grx, gry, grz, VIRTUAL_GOAL_FRAG))) {
            return;
        }
        final float tentative = nodes.g[curRow] + approachCost;
        // V is a single terminal; its from-fragment is not load-bearing (discrimination happens on the APPROACH's
        // key at the blacklist check above), so stamp it VIRTUAL_START_FRAG.
        final long key = searchKey(fragmentKey(grx, gry, grz, VIRTUAL_GOAL_FRAG), ENTRY_INTERIOR, VIRTUAL_START_FRAG);
        final int row = nodes.intern(key, grx, gry, grz, VIRTUAL_GOAL_FRAG, ENTRY_INTERIOR, VIRTUAL_START_FRAG);
        if (TRACE) traceCand("virtual-goal(" + (isDig ? "dig" : "walk") + " from " + nodes.x[curRow] + ","
                + nodes.y[curRow] + "," + nodes.z[curRow] + " frag=" + nodes.frag[curRow] + " g=" + nodes.g[curRow]
                + ")", grx, gry, grz, VIRTUAL_GOAL_FRAG, approachCost, goalWx, goalWy, goalWz, tentative < nodes.g[row]);
        if (tentative >= nodes.g[row]) return;
        nodes.g[row] = tentative;
        nodes.f[row] = tentative; // h == 0 at the goal
        nodes.parent[row] = curRow;
        nodes.frag[row] = VIRTUAL_GOAL_FRAG;
        nodes.portalX[row] = goalWx;
        nodes.portalY[row] = goalWy;
        nodes.portalZ[row] = goalWz;
        nodes.dig[row] = isDig; // a dig-through last hop digs the last blocks; a walk crosses a real opening
        nodes.push(row);
    }

    // ===================================================================================================
    // Goal-rooted region Dijkstra (PROTOTYPE) — a per-region cost-to-goal FIELD over the same edge model
    // ===================================================================================================

    /**
     * As {@link #costToGoalField(RegionGrid, int, BlockPos, BlockPos, boolean, boolean, int, RegionMineModel,
     * RegionPlaceModel, RegionBox)} with no start cell — the Dijkstra runs to exhaustion (no fat-skeleton early
     * exit; the frontier floor is still computed). Kept for start-less callers (goal-anchored diagnostics,
     * fixture guards, the bench's EXHAUST arm).
     */
    public static RegionCostField costToGoalField(RegionGrid grid, int minY, BlockPos goalFloor,
                                                  boolean canBreak, boolean canPlace, int safeFall,
                                                  RegionMineModel mine, RegionPlaceModel place, RegionBox bound) {
        return costToGoalField(grid, minY, goalFloor, null, canBreak, canPlace, safeFall, mine, place, bound);
    }

    /**
     * Build a <b>goal-rooted, bounded Dijkstra cost-to-goal field</b> over the level-0 fragment graph: seed the
     * goal region/fragment at {@code g=0} and flood the heap confined to {@code bound}, recording the
     * min-over-fragments settled {@code g} per region into a {@link RegionCostField}. It reuses the SAME derived
     * edge model as the A* ({@link #expandNode}) — the ONLY differences are (a) the search is rooted at the goal
     * and never goal-tests, and (b) the heuristic is suppressed ({@code dijkstra=true}, so {@code f == g})
     * making the settle order a true shortest-first Dijkstra. Runs on the dedicated {@link #FIELD_SEARCH} state
     * so it can coexist with an in-flight region A* on the same thread.
     *
     * <h4>Fat-skeleton early exit + frontier floor (s53, owner-ratified)</h4>
     * When {@code startFloor} (the bot's floor cell) is given and its region lies inside {@code bound}, the
     * Dijkstra no longer exhausts the box. It stops once
     * <ol>
     *   <li>the start {@code (region, fragment)} settles (any entry-face row — Dijkstra settles the cheapest
     *       first), at which point the optimal goal→start region chain is reconstructed from the parent links,
     *       and</li>
     *   <li>every region within Chebyshev 1 of that chain (the <b>fat skeleton</b>) has all its REACHED work
     *       finished — every enqueued row in a marked region is settled. Rows never enqueued by then need no
     *       wait: their slots read the frontier floor.</li>
     * </ol>
     * Tracking is O(1)-amortized per pop (a pending counter fed by a stamp-marked region set — no per-pop box
     * scan). Because the early-exit run is an exact PREFIX of the exhaustive run (same seeds, same relax order),
     * every slot it settles carries its exhaustive value. At termination the field's frontier floor is set to
     * the maximum settled cost — by Dijkstra's nondecreasing settle order a provable lower bound on every
     * unsettled slot's true field value (see {@link RegionCostField}) — and {@link RegionCostField#costAt}
     * returns {@code max(floor, cheb × MIN_CROSS)} for unsettled/out-of-box queries, never {@code UNREACHED}.
     * If the start region is outside the box, {@code startFloor} is {@code null}, or the start never settles
     * (walled off for these caps / expansion backstop), the build falls back to today's exhaustion — never a
     * hole without a floor.
     *
     * <p>NOTE: because the fragment edge model prices a crossing by the FROM-node's geometry (entry→exit walk,
     * our-rock dig-through), the field is an admissible-ish approximation of "cost to reach the goal FROM here",
     * not an exact reverse metric; it is intended as a coarse guidance field, not a substitute for the A*.
     */
    public static RegionCostField costToGoalField(RegionGrid grid, int minY, BlockPos goalFloor, BlockPos startFloor,
                                                  boolean canBreak, boolean canPlace, int safeFall,
                                                  RegionMineModel mine, RegionPlaceModel place, RegionBox bound) {
        return costToGoalField(grid, minY, goalFloor, startFloor, canBreak, canPlace, safeFall, mine, place, bound, false);
    }

    /**
     * As the 10-arg {@link #costToGoalField(RegionGrid, int, BlockPos, BlockPos, boolean, boolean, int,
     * RegionMineModel, RegionPlaceModel, RegionBox)} overload, with the boxed-in negative-reachability
     * <b>harvest</b> (#4 Increment 1, DESIGN-boxed-in-reachability §3): when {@code harvest} is {@code true} the
     * fat-skeleton early exit is SUPPRESSED so the flood drains fully (heap exhaustion), and if the flood was
     * <b>closed</b> (drained to exhaustion, no 20k backstop hit, no out-of-box reject) the resulting
     * {@link RegionCostField} has its INFINITE set harvested via {@link RegionCostField#markInfinite} — every
     * in-box BUILT UNREACHED region is flagged as provably goal-disconnected under these caps. {@code harvest}
     * is priced (a full drain, not an early exit) so it is invoked at exactly ONE site: the region-tier
     * give-up decision ({@code PathPlan.repairBlocked}); the normal per-search field build passes
     * {@code harvest == false} and stays byte-identical (fat-skeleton early exit, no INFINITE set → the
     * block-A* prune is inert).
     */
    public static RegionCostField costToGoalField(RegionGrid grid, int minY, BlockPos goalFloor, BlockPos startFloor,
                                                  boolean canBreak, boolean canPlace, int safeFall,
                                                  RegionMineModel mine, RegionPlaceModel place, RegionBox bound,
                                                  boolean harvest) {
        return costToGoalField(grid, minY, goalFloor, startFloor, canBreak, canPlace, safeFall,
                mine, place, bound, harvest, 0);
    }

    /**
     * As the 11-arg harvest overload, parameterized by pyramid {@code level} (#4 rework — the multi-level
     * boxed-in scan, DESIGN-boxed-in-reachability §14). {@code level == 0} floods the level-0 leaf grid (the
     * byte-identical default taken by every existing caller — {@code regionFieldFor} and the reactive
     * {@code harvestBoxedIn}). {@code level > 0} floods the COARSE fragment pyramid at that level, over a
     * {@code bound} expressed in level-{@code level} region units, for the goal-box sealed check
     * ({@link #isSealedWithin}). Because {@link RegionCostField}'s per-cell reads ({@code costAt}/{@code isBlocked})
     * and its L0 bakes ({@code bakeSlabs}/{@code markInfinite}) are level-0-only, a {@code level > 0} build is
     * <b>VERDICT-ONLY</b>: read {@link #lastFieldClosedFlood()} (the flood-termination verdict, computed from the
     * node set independent of any bake), never the returned field. The goal dig-flood multi-seed is L0-only too
     * (no resident section at coarse levels), so a coarse break-capable build falls back to the single
     * nearest-centroid seed — acceptable for a gross-seal probe (grounding Snag 2).
     */
    public static RegionCostField costToGoalField(RegionGrid grid, int minY, BlockPos goalFloor, BlockPos startFloor,
                                                  boolean canBreak, boolean canPlace, int safeFall,
                                                  RegionMineModel mine, RegionPlaceModel place, RegionBox bound,
                                                  boolean harvest, int level) {
        return costToGoalField(grid, minY, goalFloor, startFloor, canBreak, canPlace, safeFall,
                mine, place, bound, harvest, level, null);
    }

    /**
     * As the 12-arg level overload, with the <b>inside probe</b> — the fix for the sealed-goal false positive
     * (2026-08-15). A CLOSED flood proves the goal's component is sealed within the box, which makes it
     * unreachable <i>from outside that component</i>. It says NOTHING about an observer already inside it: a bot
     * standing in the same sealed chamber as the goal can walk straight to it. When {@code insideProbe} is
     * non-null, its (region, fragment) is resolved once up front and every settle is tested against it; a hit
     * BREAKS the flood and forces {@code closedFlood == false}, so {@link #isSealedWithin} reports NOT sealed and
     * the caller proceeds to a real search.
     *
     * <p>Fragment granularity, not region: a region routinely holds several disconnected fragments, so a
     * region-only test would report "reachable" across a wall. A settled (region, fragment) is by construction
     * connected to the goal through caps-legal edges, which is the whole claim.
     *
     * <p>This is a SEPARATE break from the fat-skeleton {@code earlyExit} above, deliberately. Arming the
     * existing start path under {@code harvest} would have been the smaller diff and is wrong twice over: it
     * suppresses the full drain that {@link RegionCostField#markInfinite} requires, and the other
     * {@code harvest == true} caller ({@code PathPlan.harvestBoxedIn}) already passes a {@code startFloor} — it
     * would silently lose its INFINITE harvest. The probe costs one {@code anchorFragment} plus four int compares
     * per settle, and only when non-null; every existing caller passes null and stays byte-identical.
     *
     * <p>The probe is CONSERVATIVE in the safe direction. Region edges are priced from the FROM-node's geometry,
     * so a goal-rooted flood reaching the bot proves goal→bot connectivity, not strictly bot→goal (one-way falls
     * exist). Being wrong here costs a search that then fails honestly; being wrong the other way is the bug
     * under repair — a terminal "walled off" on a goal the bot is standing next to.
     */
    public static RegionCostField costToGoalField(RegionGrid grid, int minY, BlockPos goalFloor, BlockPos startFloor,
                                                  boolean canBreak, boolean canPlace, int safeFall,
                                                  RegionMineModel mine, RegionPlaceModel place, RegionBox bound,
                                                  boolean harvest, int level, BlockPos insideProbe) {
        // From here on the endpoints are the cells the BODY is in (one above the floor cell the callers pass), as
        // RegionCostField reads them: regions and fragments describe the space to move through. The floor cell is
        // solid, and with its top on a region border it lies in the region BELOW the one the bot walks in; the
        // field then priced a walk over flat ground at y 31, 47, 63 as digging, and the bot placed blocks to get
        // off it. It also charged for digging out the goal's own floor.
        final BlockPos goalFeet = goalFloor.above();
        final BlockPos startFeet = startFloor == null ? null : startFloor.above();
        final BlockPos probeFeet = insideProbe == null ? null : insideProbe.above();
        // Bracket the whole field build so ensureLeaf/rebuildLeaf/startFragmentByFlood box each chunk key at most
        // once per build instead of once per edge-relaxation (RegionGrid per-search column cache).
        final long colTok = grid.beginColumnCache();
        try {
        // Capability-aware pillar cost for the field's upward-climb term (place-side sibling of the mine model);
        // replaces the hardcoded PILLAR_PER_BLOCK_FIELD stand-in. Only the reverse (field) edges read it.
        final float pillarField = place.pillarPerBlock();
        final int grx = RegionAddress.regionX(goalFeet.getX(), level);
        final int gry = RegionAddress.regionY(goalFeet.getY(), level, minY);
        final int grz = RegionAddress.regionZ(goalFeet.getZ(), level);
        if (level == 0) grid.ensureLeaf(grx, gry, grz); else grid.ensureLevel(level, grx, gry, grz);

        final Nodes nodes = FIELD_SEARCH.get();
        nodes.reset();
        resetCornerStats(canPlace);

        // Multi-source seeds (goal dig-flood): a buried goal is a SOLID cell in no fragment, so seed EVERY
        // occupiable pocket it can be dug into from, each at its dig cost — the goal-side analog of the s48
        // flood-from-bot start fix. nearest-centroid alone would mis-assign the goal to the pocket whose CENTROID
        // is nearest (not the one 2 blocks through the wall); the multi-source Dijkstra instead lets each entry
        // pocket compete, and the field resolves which is cheapest for the bot to reach. A no-break bot cannot
        // dig, so it keeps the plain nearest-centroid single seed. (The forward search's walkable virtual-goal
        // approaches are NOT seeded here — the field is only the region-refined heuristic, kept admissible; the
        // walkable approach cost lives on the forward relax, priced entry-aware, see relaxVirtualGoal's caller.)
        if (canBreak && level == 0) {
            final RegionFragments rfGoal = grid.fragmentRecord(0, grx, gry, grz);
            final float mineUnit = mine.unitsPerBlock(rfGoal != null ? rfGoal.avgSolidHardness() : STONE_REF_NIBBLE);
            grid.goalDigSeeds(goalFeet.getX(), goalFeet.getY(), goalFeet.getZ(), MAX_GOAL_DIG_CELLS,
                    (rx, ry, rz, frag, digCells) -> {
                        grid.ensureLeaf(rx, ry, rz);
                        seedField(nodes, rx, ry, rz, frag, digCost(digCells, 0, mineUnit));
                    });
        }
        if (nodes.heapSize == 0) {
            // No dig-reachable pocket (no-break bot, unresident goal section, or deep-buried past the budget):
            // seed the single goal fragment by CONTAINMENT (owner ruling 2026-07-31) — anchorFragment, the
            // same containment-first/faced-only resolution the start anchor uses, seeded at the goal's feet
            // cell via containedFragment's floor convention. The raw nearest-centroid this replaces could
            // seed a FACELESS sealed-pocket fragment (its centroid defaults to the region center,
            // out-attracting the real surface fragment for a mid-region goal): with no break edges that
            // seed emits nothing, the flood closes after ONE expansion, and the boxed-in prover reports a
            // false "walled off" on trivially walkable terrain (the vine-jungle drifted-world incident) —
            // the goal-side twin of the t=35 cliff start-anchor bug. A goal genuinely inside a sealed
            // pocket still resolves BY containment to that pocket, so true seals keep proving.
            int goalFrag = anchorFragment(grid, level, grx, gry, grz, goalFeet);
            seedField(nodes, grx, gry, grz, goalFrag, 0f);
        }

        // Fat-skeleton arming: resolve the start (region, fragment) up front (cold, once per build). Out-of-box
        // start ⇒ stay unarmed ⇒ exhaustive (the ratified fallback).
        int srx = 0, sry = 0, srz = 0, startFrag = -1;
        boolean armed = false;
        // Harvest mode drains the box fully (no fat-skeleton early exit) so the reached set is the COMPLETE
        // component — the precondition RegionCostField.markInfinite requires. So never arm when harvesting.
        if (startFeet != null && !harvest) {
            srx = RegionAddress.regionX(startFeet.getX(), level);
            sry = RegionAddress.regionY(startFeet.getY(), level, minY);
            srz = RegionAddress.regionZ(startFeet.getZ(), level);
            if (bound.contains(srx, sry, srz)) {
                if (level == 0) grid.ensureLeaf(srx, sry, srz); else grid.ensureLevel(level, srx, sry, srz);
                startFrag = anchorFragment(grid, level, srx, sry, srz, startFeet);
                armed = true;
            }
        }
        // Inside probe: resolve the observer's (region, fragment) once, cold. Out-of-box ⇒ don't probe — a settled
        // node is always in-box, so an out-of-box observer can never hit, and resolving it would force a leaf
        // build on a far region for nothing.
        int prx = 0, pry = 0, prz = 0, probeFrag = -1;
        boolean probing = false;
        if (probeFeet != null) {
            prx = RegionAddress.regionX(probeFeet.getX(), level);
            pry = RegionAddress.regionY(probeFeet.getY(), level, minY);
            prz = RegionAddress.regionZ(probeFeet.getZ(), level);
            if (bound.contains(prx, pry, prz)) {
                if (level == 0) grid.ensureLeaf(prx, pry, prz); else grid.ensureLevel(level, prx, pry, prz);
                probeFrag = anchorFragment(grid, level, prx, pry, prz, probeFeet);
                probing = true;
            }
        }
        if (TRACE && harvest) {
            // Sealed-probe forensics (owner request 2026-08-18, the ReplanCourse reversal false seal): name the
            // box, the goal root, and the resolved observer probe so the E/C dump below is auditable end-to-end.
            trace("SEAL-PROBE L" + level + " box=[" + bound.minRx + ".." + bound.maxRx + ","
                    + bound.minRy + ".." + bound.maxRy + "," + bound.minRz + ".." + bound.maxRz
                    + "] goal=" + grx + "," + gry + "," + grz
                    + " observer=" + (probeFeet == null ? "none"
                            : probeFeet.getX() + "," + probeFeet.getY() + "," + probeFeet.getZ()
                                    + " region=" + prx + "," + pry + "," + prz + " frag=" + probeFrag
                                    + " probing=" + probing));
        }
        final int dimX = bound.maxRx - bound.minRx + 1;
        final int dimY = bound.maxRy - bound.minRy + 1;
        final int dimZ = bound.maxRz - bound.minRz + 1;
        boolean marking = false;   // start settled + fat skeleton marked — phase 2
        int pendingMarked = 0;     // reached-but-unsettled rows in marked regions (phase-2 termination gate)
        boolean earlyExit = false;
        boolean backstopHit = false; // S1: the 20k expansion backstop tripped (⇒ NOT a closed flood)
        boolean insideHit = false;   // the inside probe's fragment settled (⇒ NOT a closed flood)

        final RegionCostField field = new RegionCostField(bound, minY, grx, gry, grz,
                goalFeet.getX(), goalFeet.getY(), goalFeet.getZ());
        float maxSettled = 0f;     // the frontier floor: max settled g (== last settled g, Dijkstra order)
        int settles = 0;
        int expansions = 0;
        while (nodes.heapSize > 0) {
            int current = nodes.pop();
            if (nodes.poppedF > nodes.f[current]) continue; // stale heap entry
            final int crx = nodes.x[current], cry = nodes.y[current], crz = nodes.z[current];
            final int fragA = nodes.frag[current];
            // Goalward exit opening = the crossing cell toward this node's Dijkstra parent (the parent is goalward
            // in the goal-rooted flood); onward = that parent's cost-to-goal. The goal's own start node has no
            // parent/portal, so its exit is the goal cell and onward is 0 — costAt then reproduces the plain
            // block octile at the goal fragment (no double-count under the block heuristic's max()).
            final int parent = nodes.parent[current];
            final float onward = parent >= 0 ? nodes.g[parent] : 0f;
            int ex = nodes.portalX[current], ey = nodes.portalY[current], ez = nodes.portalZ[current];
            if (ex == NO_PORTAL) { ex = goalFeet.getX(); ey = goalFeet.getY(); ez = goalFeet.getZ(); }
            field.record(crx, cry, crz, fragA, nodes.g[current], ex, ey, ez, onward); // per-(region,fragment) cost + gradient
            nodes.closed[current] = true;
            settles++;
            if (nodes.g[current] > maxSettled) maxSettled = nodes.g[current];
            if (marking && regionMarked(nodes, bound, dimX, dimZ, crx, cry, crz)) pendingMarked--;
            // The observer's own fragment just settled: the goal is connected to it, so whatever the box looks
            // like from outside, THIS observer is not walled off. Stop — the verdict is already decided.
            if (probing && crx == prx && cry == pry && crz == prz && fragA == probeFrag) {
                insideHit = true;
                if (TRACE && harvest) {
                    trace("SEAL-PROBE HIT: observer fragment settled at settle #" + settles
                            + " g=" + nodes.g[current] + " — component contains the observer, NOT sealed");
                }
                break;
            }
            if (++expansions > MAX_REGION_EXPANSIONS) { backstopHit = true; break; }
            final int rowsBefore = nodes.count;
            expandNode(nodes, current, expansions, grid, level, minY, grx, gry, grz,
                    goalFeet.getX(), goalFeet.getY(), goalFeet.getZ(),
                    canBreak, canPlace, safeFall, null, mine, pillarField, 1.0f, bound, null, true);
            if (marking) {
                // Phase 2: rows first reached by THIS expansion join the pending count if they sit in the fat
                // skeleton (relaxFrag admits a fresh row exactly once — later relaxes reuse it).
                for (int r = rowsBefore; r < nodes.count; r++) {
                    if (regionMarked(nodes, bound, dimX, dimZ, nodes.x[r], nodes.y[r], nodes.z[r])) pendingMarked++;
                }
            } else if (armed && crx == srx && cry == sry && crz == srz && fragA == startFrag) {
                // The start (region, fragment) just settled: reconstruct the optimal goal→start region chain from
                // the parent links, mark its Chebyshev-1 neighbourhood (the fat skeleton), and count the reached-
                // but-unsettled rows inside it — the remaining work before the early exit may fire. The scan runs
                // ONCE per build (not per pop); afterwards the counter is maintained incrementally above.
                field.chainRegions = markFatSkeleton(nodes, current, bound, dimX, dimY, dimZ);
                marking = true;
                pendingMarked = 0;
                for (int r = 0; r < nodes.count; r++) {
                    if (!nodes.closed[r]
                            && regionMarked(nodes, bound, dimX, dimZ, nodes.x[r], nodes.y[r], nodes.z[r])) {
                        pendingMarked++;
                    }
                }
            }
            if (marking && pendingMarked == 0) {
                earlyExit = true;
                break;
            }
        }
        field.setFloor(maxSettled);
        // Bake EXACT membership slabs for the ≥2-reached-slot regions (a 4 KB record-label copy each, on this
        // build thread) so costAt's slot resolution reads only field-owned arrays — see RegionCostField.
        // L0-ONLY: the slab bake reads level-0 records + costAt maps world→region at level 0. A coarse
        // (level>0) build is verdict-only (isSealedWithin reads closedFlood, never costAt), so skip it.
        if (level == 0) field.bakeSlabs(grid);
        // A CLOSED flood (S1, DESIGN-boxed-in-reachability §2): it drained to heap exhaustion (neither the
        // fat-skeleton early exit — suppressed under harvest — nor the 20k backstop broke the loop) AND never
        // rejected an out-of-box target. Only then is the reached set the COMPLETE caps-conditioned goal
        // component within the box, so an in-box BUILT UNREACHED region is provably disconnected.
        // An inside-probe hit is a THIRD way to break the loop, and like the other two it disqualifies the close:
        // the reached set is a prefix, not the component. It also makes the seal verdict moot — see the probe's
        // contract on the 13-arg overload.
        final boolean exhausted = !earlyExit && !backstopHit && !insideHit;
        final boolean closedFlood = exhausted && !nodes.outOfBoxRejected;
        if (TRACE && harvest) {
            trace("SEAL-VERDICT L" + level + " closed=" + closedFlood + " exhausted=" + exhausted
                    + " earlyExit=" + earlyExit + " backstop=" + backstopHit + " insideHit=" + insideHit
                    + " outOfBoxRejected=" + nodes.outOfBoxRejected
                    + " settles=" + settles + " expansions=" + expansions);
        }
        // Harvest the INFINITE (negative-reachability) set only under a closed flood; on any open flood
        // (early-exit / backstop / out-of-box reject) harvest NOTHING — every unreached region stays optimistic
        // (§6 optimism boundary). The normal per-search build (harvest == false) never closes (it early-exits)
        // and never calls this, so its field carries no INFINITE set → the block-A* prune is byte-identical.
        if (harvest && closedFlood && level == 0) {
            field.markInfinite(grid);
        }
        final int[] stats = LAST_FIELD_STATS.get();
        stats[0] = settles;
        stats[1] = earlyExit ? 1 : 0;
        stats[2] = nodes.outOfBoxRejected ? 1 : 0;
        stats[3] = backstopHit ? 1 : 0;
        stats[4] = closedFlood ? 1 : 0;
        stats[5] = insideHit ? 1 : 0;
        return field;
        } finally {
            grid.endColumnCache(colTok);
        }
    }

    /** Diagnostics for the last {@link #costToGoalField} build on this thread: [0] = settles, [1] = early exit,
     *  [2] = out-of-box reject fired, [3] = 20k backstop hit, [4] = CLOSED flood (S1 — exhausted, no backstop,
     *  no out-of-box reject). */
    private static final ThreadLocal<int[]> LAST_FIELD_STATS = ThreadLocal.withInitial(() -> new int[6]);

    /** Settled-pop count of this thread's last {@link #costToGoalField} build (bench/test diagnostics). */
    static int lastFieldSettles() {
        return LAST_FIELD_STATS.get()[0];
    }

    /** Whether this thread's last {@link #costToGoalField} build terminated via the fat-skeleton early exit. */
    static boolean lastFieldEarlyExit() {
        return LAST_FIELD_STATS.get()[1] != 0;
    }

    /** Whether this thread's last {@link #costToGoalField} build rejected any out-of-box target (S1). */
    static boolean lastFieldOutOfBoxRejected() {
        return LAST_FIELD_STATS.get()[2] != 0;
    }

    /** Whether this thread's last {@link #costToGoalField} build hit the 20k expansion backstop (S1). */
    static boolean lastFieldBackstopHit() {
        return LAST_FIELD_STATS.get()[3] != 0;
    }

    /** Whether this thread's last {@link #costToGoalField} build was a CLOSED flood (S1 — the harvest
     *  precondition: drained to exhaustion, no backstop, no out-of-box reject). */
    static boolean lastFieldClosedFlood() {
        return LAST_FIELD_STATS.get()[4] != 0;
    }

    /** Whether this thread's last {@link #costToGoalField} build stopped because the inside probe's fragment
     *  settled — the observer shares the goal's component, so any seal around it is one they are inside. */
    static boolean lastFieldInsideHit() {
        return LAST_FIELD_STATS.get()[5] != 0;
    }

    /**
     * Multi-level boxed-in probe (#4 rework, DESIGN-boxed-in-reachability §14): flood the goal's caps-legal
     * component within a small {@code radius}-region box centered on the goal at pyramid {@code level}, and
     * report whether that flood was CLOSED — it drained to heap exhaustion WITHOUT ever leaving the box (no
     * out-of-box reject, no expansion backstop). A closed flood proves the goal's component is SEALED within the
     * box at this level: no caps-legal move leaves it, so nothing exterior can reach the goal and vice-versa.
     * The proof is monotone across levels (a coarse seal admits no finer escape), so the caller scans coarse→fine
     * and takes the first close. An OPEN flood (left the box / hit the backstop) is inconclusive at this level —
     * the component reaches beyond the box, so descend to a finer level where a smaller seal may close. An
     * unbuilt in-box region reads optimistically (uniform air), so a goal bordered by unbuilt terrain never
     * closes — exploration stays legitimate (the §6 optimism boundary). VERDICT-ONLY: no field is consumed.
     *
     * <p><b>{@code observerFloor} is REQUIRED, and this is the whole subtlety</b> (fixed 2026-08-15). "Sealed"
     * is a claim about crossing the seal, so it only implies "unreachable" for an observer OUTSIDE it. This
     * method used to take no observer and its caller read a close as an unconditional give-up, which made the bot
     * declare "I can't reach you — you're walled off" about a goal in the chamber it was standing in. The
     * SwimCourse {@code sidegapwet} card is exactly that shape: a sealed stone shell containing both the bot's
     * shaft and the goal's pocket. The observer is threaded into the flood as its inside probe, so a component
     * containing the observer reports NOT sealed whatever the seal's shape — L, U, or a shell — because
     * membership is decided by the flood itself and never by a bounding-box proxy. Pass the bot's floor cell.
     */
    public static boolean isSealedWithin(RegionGrid grid, int minY, BlockPos goalFloor, BlockPos observerFloor,
                                         int level, int radius,
                                         boolean canBreak, boolean canPlace, int safeFall,
                                         RegionMineModel mine, RegionPlaceModel place) {
        final int grx = RegionAddress.regionX(goalFloor.getX(), level);
        final int gry = RegionAddress.regionY(goalFloor.getY() + 1, level, minY);
        final int grz = RegionAddress.regionZ(goalFloor.getZ(), level);
        final RegionBox box = RegionBox.around(grx, gry, grz, grx, gry, grz, radius);
        costToGoalField(grid, minY, goalFloor, null, canBreak, canPlace, safeFall, mine, place, box, true, level,
                observerFloor);
        return LAST_FIELD_STATS.get()[4] != 0; // [4] = closedFlood
    }

    /**
     * Reconstruct the optimal goal→start region chain from {@code startRow}'s parent links and stamp-mark every
     * box region within Chebyshev 1 of it — the <b>fat skeleton</b> (≤ 27 regions per chain step, deduped by the
     * stamp). The mark scratch is pooled on {@link Nodes} (stamp-cleared, grown geometrically — no per-build
     * clearing or steady-state allocation). Returns the chain as {@code (rx,ry,rz)} triplets for the
     * {@link RegionCostField#chainRegions} diagnostic (one small array per build, cold).
     */
    private static int[] markFatSkeleton(Nodes nodes, int startRow, RegionBox bound, int dimX, int dimY, int dimZ) {
        int len = 0;
        for (int n = startRow; n != -1; n = nodes.parent[n]) len++;
        final int[] chain = new int[len * 3];
        nodes.ensureMarkCapacity(dimX * dimY * dimZ);
        nodes.markGen++;
        int i = 0;
        for (int n = startRow; n != -1; n = nodes.parent[n]) {
            final int rx = nodes.x[n], ry = nodes.y[n], rz = nodes.z[n];
            chain[i++] = rx; chain[i++] = ry; chain[i++] = rz;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        final int mx = rx + dx, my = ry + dy, mz = rz + dz;
                        if (!bound.contains(mx, my, mz)) continue; // out-of-box neighbours are never enqueued
                        final int idx = ((my - bound.minRy) * dimZ + (mz - bound.minRz)) * dimX + (mx - bound.minRx);
                        nodes.markScratch[idx] = nodes.markGen;
                    }
                }
            }
        }
        return chain;
    }

    /** Whether region {@code (rx,ry,rz)} is stamp-marked as fat skeleton (out-of-box ⇒ false). */
    private static boolean regionMarked(Nodes nodes, RegionBox bound, int dimX, int dimZ, int rx, int ry, int rz) {
        if (!bound.contains(rx, ry, rz)) return false;
        final int idx = ((ry - bound.minRy) * dimZ + (rz - bound.minRz)) * dimX + (rx - bound.minRx);
        return nodes.markScratch[idx] == nodes.markGen;
    }

    /**
     * Seed one source of the goal-rooted cost-to-goal Dijkstra: the level-0 region fragment {@code (rx,ry,rz,frag)}
     * at cost {@code g} (the dig cost to reach the goal from that pocket; {@code 0} for the goal's own pocket / the
     * fallback). Idempotent per pocket — a cheaper later seed lowers it, a dearer one is ignored (rows start at
     * {@code +inf}) — so {@link RegionGrid#goalDigSeeds} may report a pocket more than once without a dedup map.
     * Portal is {@link #NO_PORTAL} (a root: {@link #costToGoalField}'s record reads its exit as the goal cell,
     * onward 0), and {@code f == g} (Dijkstra).
     */
    private static void seedField(Nodes nodes, int rx, int ry, int rz, int frag, float g) {
        int row = nodes.intern(searchKey(fragmentKey(rx, ry, rz, frag), ENTRY_START, VIRTUAL_START_FRAG),
                rx, ry, rz, frag, ENTRY_START, VIRTUAL_START_FRAG);
        if (g >= nodes.g[row]) return; // a cheaper (or equal) seed for this pocket is already queued
        nodes.g[row] = g;
        nodes.f[row] = g;
        nodes.portalX[row] = NO_PORTAL;
        nodes.portalY[row] = NO_PORTAL;
        nodes.portalZ[row] = NO_PORTAL;
        nodes.push(row);
    }

    /**
     * A tiny immutable region-coordinate bounding box (level-0 regions) that confines a {@link #costToGoalField}
     * Dijkstra to a finite volume — the field's dimensions come straight from it. {@link #contains} is the
     * per-relax admission test in {@link #relaxFrag}; {@link #around} builds the bbox of two region cells padded
     * by a margin on every axis (the usual "start↔goal box plus slack" the caller wants a field over).
     */
    public static final class RegionBox {
        public final int minRx, minRy, minRz, maxRx, maxRy, maxRz;

        RegionBox(int minRx, int minRy, int minRz, int maxRx, int maxRy, int maxRz) {
            this.minRx = minRx; this.minRy = minRy; this.minRz = minRz;
            this.maxRx = maxRx; this.maxRy = maxRy; this.maxRz = maxRz;
        }

        /** Whether region cell {@code (rx,ry,rz)} lies within (inclusive) this box. */
        public boolean contains(int rx, int ry, int rz) {
            return rx >= minRx && rx <= maxRx
                    && ry >= minRy && ry <= maxRy
                    && rz >= minRz && rz <= maxRz;
        }

        /** The bbox of region cells {@code a} and {@code b}, expanded by {@code pad} on each axis. */
        public static RegionBox around(int arx, int ary, int arz, int brx, int bry, int brz, int pad) {
            return new RegionBox(
                    Math.min(arx, brx) - pad, Math.min(ary, bry) - pad, Math.min(arz, brz) - pad,
                    Math.max(arx, brx) + pad, Math.max(ary, bry) + pad, Math.max(arz, brz) + pad);
        }
    }

    /** One step of a coarser skeleton: a region at {@code level} and one fragment of it. */
    static final class CoarseNode {
        private final int level, rx, ry, rz, frag;

        CoarseNode(int level, int rx, int ry, int rz, int frag) {
            this.level = level;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
            this.frag = frag;
        }

        /** Whether fragment {@code cFrag} of the region one level finer is part of this one. A region can hold
         *  separate caves, so lying inside is not enough; what cannot be proven does not count. */
        boolean contains(RegionGrid grid, int crx, int cry, int crz, int cFrag) {
            return RegionAddress.parentRX(crx) == rx && RegionAddress.parentRZ(crz) == rz
                    && RegionAddress.parentRY(cry, level - 1) == ry
                    && grid.parentFragment(level - 1, crx, cry, crz, cFrag) == frag;
        }
    }

    /** §3b tube envelope: the corridor within a Chebyshev margin of a coarse skeleton path, confining a finer
     *  forward search — the PERMANENT corridor confinement of every sub-top cascade search
     *  ({@code HierarchicalRegionPlan.rederiveSuffix} tubes every level below its top; NOT an A/B toggle).
     *  The §3a flood guard is DISABLED under a tube (the tube itself is the area bound), so a tubed
     *  {@code null} raises {@link #lastWasTubeConfined()} + {@link #lastTubeTouchedMask()} and the cascade
     *  escalates with realized blame — it never reports route-impossible off a tubed drain.
     *  {@link #contains} is the per-relax admission test. */
    static final class RegionTube {
        private final RegionPathPlan skeleton;
        private final int d;
        private final int margin;
        private final boolean checkY;

        RegionTube(RegionPathPlan skeleton, int skeletonLevel, int searchLevel, int margin) {
            this.skeleton = skeleton;
            this.d = skeletonLevel - searchLevel;
            this.margin = margin;
            this.checkY = skeletonLevel < RegionAddress.OCTREE_TOP;
        }

        boolean contains(int rx, int ry, int rz) {
            final int crx = rx >> d, crz = rz >> d;
            final int cry = checkY ? (ry >> d) : 0;
            for (int i = 0; i < skeleton.size(); i++) {
                if (Math.abs(skeleton.rx(i) - crx) <= margin
                        && Math.abs(skeleton.rz(i) - crz) <= margin
                        && (!checkY || Math.abs(skeleton.ry(i) - cry) <= margin)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * The per-pop edge-emission body of the fragment search — the block-(A) intra-region mine-sibling edges and
     * the block-(B) six-face inter-region edges (dig-through / uniform-transit / portal-walk / mine-fallback /
     * mine-solid), each ending in a {@link #relaxFrag}. Extracted VERBATIM from {@link #planLevelFragments}'s
     * loop so the goal-rooted Dijkstra ({@link #costToGoalField}) can reuse the identical edge model. It
     * recomputes its own copies of the pop-node locals from {@code nodes[current]} (cheap); the A* loop keeps its
     * own {@code crx/cry/crz/fragA} for the goal test. {@code bound} (nullable) confines the search to a region
     * bbox and {@code dijkstra} suppresses the heuristic (both threaded straight through to {@link #relaxFrag}) —
     * with {@code bound == null, dijkstra == false} this is byte-identical to the original inline body.
     */
    private static void expandNode(Nodes nodes, int current, int seq, RegionGrid grid, int level, int minY,
                                   int grx, int gry, int grz, int startWx, int startWy, int startWz,
                                   boolean canBreak, boolean canPlace, int safeFall,
                                   RegionEdgeBlacklist blacklist, RegionMineModel mine, float pillarField,
                                   float hScale, RegionBox bound, RegionTube tube, boolean dijkstra) {
        final int crx = nodes.x[current], cry = nodes.y[current], crz = nodes.z[current];
        final int fragA = nodes.frag[current];
        final int[] wa = nodes.wa; // our (fragA) boundary-opening center
        final int[] wb = nodes.wb; // neighbour (fragB) boundary-opening center / centroid
        final int[] wc = nodes.wc; // scratch for centroid accumulation

        // CORNER-CUT NODE short-circuit (R14/R35, DESIGN-region-corner-crossing-v2.md §4.3): a virtual chain
        // node is not a fragment — rfN.typeBits(CORNER_FRAG)/footprint(CORNER_FRAG,·) below would index past
        // the kept range (AIOOBE in a MIXED intermediate; a uniform/unbuilt one hides the crash in testing),
        // and the mine-sibling block between here and the face loop would emit sibling edges out of a
        // non-place. Return BEFORE typeA/countN: a corner node emits ONLY its re-derived corner exits.
        if (fragA == CORNER_FRAG) {
            expandCornerNode(nodes, current, seq, grid, level, minY, grx, gry, grz,
                    canBreak, canPlace, safeFall, blacklist, hScale, bound, tube, dijkstra);
            return;
        }

        ensureNode(grid, level, crx, cry, crz);
        final RegionFragments rfN = grid.fragmentRecord(level, crx, cry, crz);
        final boolean uniformN = isUniformNode(rfN);
        final int countN = uniformN ? 1 : rfN.fragmentCount();
        // Typed transit pricing (DESIGN-typed-fragments.md §3): the entry→exit leg across THIS node swims
        // iff its fragment carries W. One mask read per pop, hoisted out of the face loop. A uniform kind
        // implies its type exactly (WATER ⇒ W, AIR ⇒ dry); collapsed/unbuilt mass stays walk-priced.
        final int typeA = uniformN
                ? (rfN != null && rfN.kind() == RegionFragments.KIND_WATER ? RegionFragments.TYPE_W : 0)
                : rfN.typeBits(fragA);
        final float gCur = nodes.g[current];
        // Entry opening of THIS node — where we crossed INTO it (the §4 entry→exit walk anchor). The start
        // node has no incoming crossing, so hop-0 traversal anchors on the bot's actual start floor cell
        // (honester than any synthetic opening). An intra-region-mine (INTERIOR) entry stored the sibling
        // centroid as its portal, so this reads that centroid for it — no special-casing needed.
        int entX = nodes.portalX[current], entY = nodes.portalY[current], entZ = nodes.portalZ[current];
        if (entX == NO_PORTAL) { entX = startWx; entY = startWy; entZ = startWz; }
        if (TRACE) trace("E " + seq + " L" + level + " region=" + crx + "," + cry + "," + crz
                + " frag=" + fragA + " g=" + gCur + " f=" + nodes.f[current]
                + (uniformN ? " [" + kindLabel(rfN) + "]" : " [mixed frags=" + countN + "]"));

        // (A) Intra-region MINE edges to sibling fragments (dig through the wall) — MIXED, ≥2 fragments.
        // Dropped entirely for a no-break bot: it cannot dig between two disconnected pockets of a region.
        if (canBreak && !uniformN && countN > 1) {
            for (int fragC = 0; fragC < countN; fragC++) {
                if (fragC == fragA) continue;
                float edge = mineCost(level, rfN, fragA, fragC, minY, crx, cry, crz, wa, wb, wc, mine);
                // wa/wb now hold fragA/fragC centroids; wb is the mine-edge portal target.
                boolean ok = relaxFrag(nodes, current, gCur, edge, crx, cry, crz, fragC,
                        wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, ENTRY_INTERIOR, false, bound, tube,
                        dijkstra, false, grid, level); // intra-region sibling: same record, and an unbuilt region has none
                if (TRACE) {
                    traceCand("mine-sibling", crx, cry, crz, fragC, edge, wb[0], wb[1], wb[2], ok);
                    mineSpans(wa[0], wa[1], wa[2], wb[0], wb[1], wb[2], level, wc);
                    traceBreakdown("mine-sibling: " + digBreakdown(wc[0], wc[1],
                            mine.unitsPerBlock(rfN.avgSolidHardness())) + " = " + edge + " ticks");
                }
            }
        }

        // (B) Inter-region edges across each face fragA reaches (a uniform node reaches all six).
        for (int f = 0; f < 6; f++) {
            if (!uniformN && !rfN.touchesFace(fragA, f)) {
                // DIG-THROUGH (PERF-DESIGN §3): SOLID sits between fragA's air pocket and this face, so no
                // walk/fall/pillar opening exists — the one connectivity hole. A break-capable bot tunnels
                // OUR region's own rock to the sealed face and crosses into the neighbour: emit exactly one
                // edge into the neighbour's fragment 0 / oppF-face centre, priced by fragA's distance to that
                // face × our rock's hardness. Emitted DIRECTLY (never falling through to the walk path, which
                // would read packedA = NO_FACE = full face and spawn spurious walk edges). A no-break bot
                // emits nothing — it cannot dig — and the block tier's RegionEdgeBlacklist is the source of
                // truth for a dig it still cannot realize. Vertical faces above the octree→quadtree transition
                // have no ±Y neighbour, so skip them exactly as the touched-face branch below does.
                if (canBreak && !(level >= RegionAddress.OCTREE_TOP && (f == 2 || f == 3))) {
                    final int dmx = RegionAddress.neighborRX(crx, f);
                    final int dmy = RegionAddress.neighborRY(cry, f);
                    final int dmz = RegionAddress.neighborRZ(crz, f);
                    ensureNode(grid, level, dmx, dmy, dmz);
                    final int dOpp = RegionAddress.opposite(f);
                    // The dig edge is emitted for EVERY neighbour kind (full capability-connectivity: there is
                    // always our own rock to tunnel through to reach the sealed face). But only a uniform-SOLID
                    // neighbour yields a genuinely BURIED crossing cell that the block tier must dig to — so only
                    // then tag dig=true (windowTarget forwards a dig cell unfiltered). For an AIR/WATER/MIXED/
                    // unbuilt neighbour the oppF face centre is open (or ambiguous); leave dig=false so
                    // windowTarget snaps it like any other crossing rather than aiming the block search at a
                    // floorless mid-air cell.
                    final RegionFragments rfDig = grid.fragmentRecord(level, dmx, dmy, dmz);
                    final boolean buried = rfDig != null && rfDig.kind() == RegionFragments.KIND_SOLID;
                    // wa = fragA's interior centroid (the tunnel start); wb = the neighbour's oppF face centre.
                    fragmentCentroidWorld(level, rfN, fragA, minY, crx, cry, crz, wa, wc);
                    footprintCenterWorld(level, minY, dmx, dmy, dmz, dOpp, RegionFragments.NO_FACE, wb);
                    mineSpans(wa[0], wa[1], wa[2], wb[0], wb[1], wb[2], level, wc);
                    float edge = digCost(wc[0], wc[1], mine.unitsPerBlock(rfN.avgSolidHardness()));
                    boolean ok = relaxFrag(nodes, current, gCur, edge, dmx, dmy, dmz, 0,
                            wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, dOpp, buried, bound, tube,
                            dijkstra, rfDig == null, grid, level);
                    if (TRACE) {
                        traceCand("dig-through", dmx, dmy, dmz, 0, edge, wb[0], wb[1], wb[2], ok);
                        traceBreakdown("dig-through: " + digBreakdown(wc[0], wc[1],
                                mine.unitsPerBlock(rfN.avgSolidHardness())) + " = " + edge + " ticks");
                    }
                }
                continue;
            }
            // Above the octree→quadtree transition the vertical extent is ONE padded slab spanning the whole
            // dimension, so there is no ±Y neighbour region (ry is pinned to 0 — RegionAddress.regionY).
            // Skip the vertical faces there; neighborRY would otherwise key a phantom ry=±1 region.
            if (level >= RegionAddress.OCTREE_TOP && (f == 2 || f == 3)) continue;
            final int mrx = RegionAddress.neighborRX(crx, f);
            final int mry = RegionAddress.neighborRY(cry, f);
            final int mrz = RegionAddress.neighborRZ(crz, f);
            ensureNode(grid, level, mrx, mry, mrz);
            final RegionFragments rfM = grid.fragmentRecord(level, mrx, mry, mrz);
            final int oppF = RegionAddress.opposite(f);

            // Our opening center on face f (full-face for a uniform node).
            final int packedA = uniformN ? RegionFragments.NO_FACE : rfN.footprint(fragA, f);
            footprintCenterWorld(level, minY,crx, cry, crz, f, packedA, wa);

            if (isUniformNode(rfM)) {
                // A uniform SOLID neighbour is reachable only by mining → impassable for a no-break bot
                // (an unbuilt/AIR/WATER neighbour is still a real walk/fall/swim, so those remain).
                if (!canBreak && rfM != null && rfM.kind() == RegionFragments.KIND_SOLID) continue;
                // Symmetric caps-correctness for a no-PLACE bot: a uniform-AIR neighbour is a floorless
                // shaft, and a no-place bot cannot pillar, so the ONLY way it can enter one is by FALLING
                // straight DOWN into it (face 2 = −Y, neighbour below). An upward (face 3) or sideways
                // crossing into open air is physically impossible for it — so drop those edges, exactly as
                // the no-break/solid rule above drops mine edges. This stops the region tier routing a
                // no-place bot UP through the open cave void (the lip-ascent flood); it then finds a
                // walkable ramp instead. (A place-capable bot keeps the dear PILLAR cost and may climb.)
                if (!canPlace && rfM != null && rfM.isFloorlessAir() && f != 2) continue;
                // Uniform / collapsed / unbuilt neighbour: a single transit edge into its fragment 0. mry/minY let
                // the §2 unbuilt cost Y-band the neighbour's centre-Y (computed lazily, only for a null record).
                float edge = uniformTransitCost(level, rfM, f, canPlace, safeFall, mine, pillarField, dijkstra,
                        mry, minY);
                footprintCenterWorld(level, minY,mrx, mry, mrz, oppF, RegionFragments.NO_FACE, wb);
                boolean ok = relaxFrag(nodes, current, gCur, edge, mrx, mry, mrz, 0,
                        wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, oppF, false, bound, tube,
                        dijkstra, rfM == null, grid, level); // a null record IS the unbuilt neighbour
                if (TRACE) traceCand(uniformKindLabel(rfM, f), mrx, mry, mrz, 0, edge,
                        wb[0], wb[1], wb[2], ok);
                continue;
            }

            // MIXED neighbour: portal edge to every fragment whose footprint OVERLAPS ours on the shared
            // face (a real walkable opening, always allowed); if none overlaps, a mine edge to the nearest
            // touching fragment (or its fragment 0 if solid at this face) — keeping the graph fully
            // connected (§2, no FAIL). The mine fallback is gated on canBreak below: a no-break bot only
            // gets the overlapping-portal edges, so a face with no real opening is simply impassable.
            boolean emitted = false;
            int bestFrag = -1;
            long bestDist = Long.MAX_VALUE;
            final int countM = rfM.fragmentCount();
            // Per-fragment relocation of the no-place air gate (DESIGN-typed-fragments.md §3, §5.6): the
            // ¬S·¬W row — loop-invariant arm hoisted so the per-fragment test below is ONE mask read.
            final boolean airGated = !canPlace && f != 2;
            for (int fb = 0; fb < countM; fb++) {
                if (!rfM.touchesFace(fb, oppF)) continue;
                final int typeB = rfM.typeBits(fb);
                // §3 gate table, ¬S·¬W: a typeless fragment is PURE AIR (no floor anywhere, nothing
                // swimmable), so a no-place bot can only FALL into it (our −Y exit, f == 2) — lateral and
                // upward entry are physically impossible for it, exactly the uniform-AIR gate's semantics
                // read per-fragment. W fragments pass for everyone toward any touched face (swim, incl.
                // +Y); S-only fragments walk. A place-capable bot passes at the place pricing (the
                // transit's pillar term). A gated fragment is skipped OUTRIGHT (it is not a mine-fallback
                // target either — a no-place bot cannot enter it however the wall is opened).
                if (airGated && typeB == 0) continue;
                int packedB = rfM.footprint(fb, oppF);
                footprintCenterWorld(level, minY,mrx, mry, mrz, oppF, packedB, wb);
                if (footprintsOverlap(packedA, packedB)) {
                    // §4 entry→exit: charge the traversal ACROSS this region (entry opening → our exit
                    // opening wa) plus the ~1 boundary hop (wa → neighbour opening wb). The entry→exit leg
                    // is the missing "moving within a 16-block region isn't free" term that made lateral
                    // walks cost ~1 and turned open caverns near-free. entryFace in the node key (§2) makes
                    // this a FIXED edge cost (the entry opening is pinned per node), keeping A* consistent.
                    // Each leg is typed (§3): the traversal leg by OUR fragment's bits, the boundary hop by
                    // the target fragment's — a W leg swims its HORIZONTAL at SWIM_PER_BLOCK; its |dy| is
                    // capability-shaped unless the fragment is fully submerged (¬S·W → SWIM_VERTICAL — the
                    // §3 pricing amendment); the rest walk unchanged.
                    float edge = transitCost(wa[0] - entX, wa[1] - entY, wa[2] - entZ, typeA, canPlace, safeFall, dijkstra, pillarField)
                            + transitCost(wb[0] - wa[0], wb[1] - wa[1], wb[2] - wa[2], typeB, canPlace, safeFall, dijkstra, pillarField);
                    boolean ok = relaxFrag(nodes, current, gCur, edge, mrx, mry, mrz, fb,
                            wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, oppF, false, bound, tube,
                            dijkstra, false, grid, level); // MIXED neighbour — a record exists, so never unbuilt
                    if (TRACE) {
                        traceCand("walk", mrx, mry, mrz, fb, edge, wb[0], wb[1], wb[2], ok);
                        traceBreakdown("traverse[" + transitBreakdown(wa[0] - entX, wa[1] - entY, wa[2] - entZ,
                                typeA, canPlace, safeFall) + "]  +  cross[" + transitBreakdown(wb[0] - wa[0],
                                wb[1] - wa[1], wb[2] - wa[2], typeB, canPlace, safeFall) + "]");
                    }
                    emitted = true;
                } else {
                    long d = Math.abs(wb[0] - wa[0]) + Math.abs(wb[1] - wa[1]) + Math.abs(wb[2] - wa[2]);
                    if (d < bestDist) { bestDist = d; bestFrag = fb; }
                }
            }
            if (!emitted && canBreak) {
                final float mineUnit = mine.unitsPerBlock(rfM.avgSolidHardness());
                if (bestFrag != -1) {
                    int packedB = rfM.footprint(bestFrag, oppF);
                    footprintCenterWorld(level, minY,mrx, mry, mrz, oppF, packedB, wb);
                    // Approach walk to the wall + tunnel a fixed WALL_MINE_BLOCKS-thick horizontal hole.
                    float edge = walkCost(wb[0] - wa[0], wb[1] - wa[1], wb[2] - wa[2], canPlace, safeFall, dijkstra, pillarField)
                            + digCost(WALL_MINE_BLOCKS, 0, mineUnit);
                    boolean ok = relaxFrag(nodes, current, gCur, edge, mrx, mry, mrz, bestFrag,
                            wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, oppF, false, bound, tube,
                            dijkstra, false, grid, level); // MIXED neighbour — a record exists, so never unbuilt
                    if (TRACE) {
                        traceCand("mine-fallback", mrx, mry, mrz, bestFrag, edge, wb[0], wb[1], wb[2], ok);
                        traceBreakdown("walk[" + walkBreakdown(wb[0] - wa[0], wb[1] - wa[1], wb[2] - wa[2],
                                canPlace, safeFall) + "] + wall " + digBreakdown(WALL_MINE_BLOCKS, 0, mineUnit)
                                + " = " + edge);
                    }
                } else {
                    // Neighbour is MIXED but solid at this face → mine straight in to its fragment 0.
                    footprintCenterWorld(level, minY,mrx, mry, mrz, oppF, RegionFragments.NO_FACE, wb);
                    float edge = digCost(RegionAddress.sideOf(level), 0, mineUnit);
                    boolean ok = relaxFrag(nodes, current, gCur, edge, mrx, mry, mrz, 0,
                            wb[0], wb[1], wb[2], grx, gry, grz, hScale, blacklist, oppF, false, bound, tube,
                            dijkstra, false, grid, level); // MIXED neighbour — a record exists, so never unbuilt
                    if (TRACE) traceCand("mine-solid", mrx, mry, mrz, 0, edge, wb[0], wb[1], wb[2], ok);
                }
            }
        }

        // (C) OPTIMISTIC CORNER CROSSINGS (DESIGN-region-corner-crossing-v2.md §4, R8): guessed from
        // region-tier facts alone whenever the §4.1 preconditions hold, retracted by invalidation when the
        // block tier cannot realize one. The whole enumerator sits behind the HOISTED precondition 1 — a
        // place-capable search pays exactly this branch and nothing else (§6 item 5) — plus note 2's
        // fragment-level requirement (fragA must be TYPE_S; a uniform node has no footprints to test).
        // Forward mode routes each crossing through the §4.3 virtual chain; the goal-rooted field
        // (dijkstra) takes R29's direct diagonal relax instead — no corner node, no cfrom identity to erase.
        if (!canPlace && !uniformN && (typeA & RegionFragments.TYPE_S) != 0) {
            emitCornerCrossings(nodes, current, gCur, grid, level, minY, crx, cry, crz, fragA, rfN, typeA,
                    entX, entY, entZ, grx, gry, grz, canBreak, safeFall, blacklist, pillarField, hScale,
                    bound, tube, dijkstra);
        }
    }

    // ===================================================================================================
    // Optimistic corner crossings (DESIGN-region-corner-crossing-v2.md). The region graph is strictly
    // 6-face, so a block move that changes ≥2 axes in one step (§2.1's diagonal set) can hop between
    // corner-adjacent regions with no edge to ride — for a NO-PLACE bot over pure-air intermediates that
    // is a total, fail-closed refusal (§0). The §4.1 preconditions below emit the crossing OPTIMISTICALLY
    // (R8 — proof-gating deadlocks, §3/X5); the §4.6 diagonal blame collapse retracts a wrong one.
    // ===================================================================================================

    /**
     * §5.1 instrumentation for the last region search on this thread: {@code [0]} corner candidates
     * considered (past the hoisted gates), {@code [1]} 1 iff precondition 1 kept the mechanism dormant
     * (place-capable search), {@code [2..6]} rejections by §4.1 preconditions 2..6, {@code [7]} crossings
     * emitted (chain first-hops forward; direct diagonal relaxes in the field). Reset per search; the
     * per-precondition split exists because "never fires (rare geometry)" and "never fires (inverted
     * gate)" are indistinguishable without it (§5.1).
     *
     * <p><b>Granularity caveats (review 2026-08-29):</b> every counter is EMISSION-time only — the corner
     * node's pop-time exit re-derivations pass {@code null} stats, so a blacklisted pair counts once in
     * {@code [6]}, not once per pop. {@code [0]}/{@code [7]} count per popped search ROW, and one region
     * node can pop as several {@code (entryFace, fromFrag)} rows, so both mildly over-count per REGION.
     * And {@code costToGoalField} shares the array with the forward search on a thread — a search that
     * builds a field mid-flight stomps its own forward counters (one array was kept deliberately; these
     * are §5.1 rate diagnostics, not invariants).
     */
    private static final ThreadLocal<int[]> LAST_CORNER_STATS = ThreadLocal.withInitial(() -> new int[8]);

    /** The last search's §5.1 corner counters on this thread (see {@link #LAST_CORNER_STATS} for indices). */
    public static int[] lastCornerStats() {
        return LAST_CORNER_STATS.get();
    }

    private static void resetCornerStats(boolean canPlace) {
        final int[] s = LAST_CORNER_STATS.get();
        for (int i = 0; i < s.length; i++) s[i] = 0;
        if (canPlace) s[1] = 1; // §4.1 precondition 1: dormant for this search
    }

    /** The {@link RegionAddress} face for world axis {@code axis} (0=X, 1=Y, 2=Z) toward {@code sign}. */
    private static int cornerFace(int axis, int sign) {
        return (axis << 1) | (sign > 0 ? 1 : 0);
    }

    private static int stepRX(int rx, int axis, int sign) { return axis == 0 ? rx + sign : rx; }
    private static int stepRY(int ry, int axis, int sign) { return axis == 1 ? ry + sign : ry; }
    private static int stepRZ(int rz, int axis, int sign) { return axis == 2 ? rz + sign : rz; }

    /**
     * Whether a packed face footprint reaches the extreme bucket toward {@code sign} along world axis
     * {@code axis} — the §4.1 corner-touch test, quantized exactly as the footprints are (note 4: 1 block
     * at L0, 32 at L5 — the fuzz is the argument FOR optimism, not against it). {@code axis} must be an
     * in-face axis of {@code face} ({@link RegionFragments} conventions: ±X → u=Y,v=Z; ±Y → u=X,v=Z;
     * ±Z → u=X,v=Y). {@code NO_FACE} covers the full face.
     *
     * <p><b>The Y axis carries a ONE-BUCKET tolerance (implementation deviation, flagged 2026-08-28).</b>
     * Fragments are PASSABLE space, but a Y-bearing corner's floors sit exactly AT the corner rows — the
     * §2.1 vertical worked example's takeoff step occupies A's corner cell and the landing block occupies
     * D's, so the two fragments' footprints stop one bucket short of the vertical extreme on BOTH sides
     * and an exact test rejects the design's own canonical geometry. A surfaceable (TYPE_S) fragment
     * reaches a horizontal boundary THROUGH its floor row (the standing space is one above the floor by
     * construction), so the vertical reach test accepts one bucket of slack. Horizontal extremes stay
     * exact (air really does hug a vertical corner column laterally). One more bucket of optimism,
     * corrected by invalidation like the rest of §4.2.
     */
    private static boolean footprintReachesExtreme(int packed, int face, int axis, int sign) {
        if (packed == RegionFragments.NO_FACE) return true;
        final boolean axisIsU = (face >> 1) == 0 ? axis == 1 : axis == 0;
        final int slack = axis == 1 ? 1 : 0;
        if (sign > 0) {
            return (axisIsU ? RegionFragments.footprintMaxU(packed) : RegionFragments.footprintMaxV(packed))
                    >= 15 - slack;
        }
        return (axisIsU ? RegionFragments.footprintMinU(packed) : RegionFragments.footprintMinV(packed))
                <= slack;
    }

    /**
     * §4.1 precondition 3 — whether {@link #expandNode}'s face loop would relax at least one edge from
     * {@code fragA} into the neighbour across face {@code f}: an ordinary route exists, so no corner is
     * wanted (an ECONOMY gate, not a correctness gate — a dear-but-existing route still rejects). This
     * MIRRORS the face loop's own gates rather than paraphrasing them: the sealed-face dig branch, the
     * uniform SOLID/AIR gates (both {@code rfM != null}-guarded, so an UNBUILT neighbour always routes —
     * note 1b/R34, which is why preconditions 4/5 only ever see regions with records), the collapsed-mass
     * uniform transit, the per-fragment air gate + footprint overlap, and the canBreak mine fallbacks.
     * Always called with {@code canPlace == false} (the enumerator sits behind precondition 1).
     */
    private static boolean faceRouteExists(RegionGrid grid, int level, RegionFragments rfN, int fragA,
                                           int packedA, int crx, int cry, int crz, int f, boolean canBreak) {
        final boolean noVertical = level >= RegionAddress.OCTREE_TOP && (f == 2 || f == 3);
        if (!rfN.touchesFace(fragA, f)) {
            return canBreak && !noVertical; // sealed face: only the dig-through branch emits
        }
        if (noVertical) return false;
        final int mrx = RegionAddress.neighborRX(crx, f);
        final int mry = RegionAddress.neighborRY(cry, f);
        final int mrz = RegionAddress.neighborRZ(crz, f);
        ensureNode(grid, level, mrx, mry, mrz);
        final RegionFragments rfM = grid.fragmentRecord(level, mrx, mry, mrz);
        if (isUniformNode(rfM)) {
            if (!canBreak && rfM != null && rfM.kind() == RegionFragments.KIND_SOLID) return false;
            if (rfM != null && rfM.isFloorlessAir() && f != 2) return false; // no-place air gate
            return true; // unbuilt / AIR-below / WATER / collapsed mass: a transit edge is emitted
        }
        final int oppF = RegionAddress.opposite(f);
        final boolean airGated = f != 2; // !canPlace is given here
        final int countM = rfM.fragmentCount();
        for (int fb = 0; fb < countM; fb++) {
            if (!rfM.touchesFace(fb, oppF)) continue;
            if (airGated && rfM.typeBits(fb) == 0) continue;
            if (footprintsOverlap(packedA, rfM.footprint(fb, oppF))) return true; // walk edge
        }
        return canBreak; // no overlap: the mine-fallback / mine-solid branches still emit for a digger
    }

    /**
     * §4.1 precondition 5 for one intermediate — passable AT the corner: uniform {@code KIND_AIR}, or MIXED
     * with some fragment whose footprint on {@code face} (the intermediate's face toward the chain) covers
     * the corner ({@code (ca,sa)} and, for a vertex, {@code (cb,sb)} name the corner's position on the
     * face's two in-face axes). {@code KIND_SOLID} ⇒ no diagonal exists (§2); {@code KIND_WATER} and an
     * UNBUILT record never reach this test (precondition 3 rejected first — R34); a collapsed mass offers
     * no passability proof. Defensive {@code false} on the unreachable arms.
     */
    private static boolean intermediatePassableAtCorner(RegionGrid grid, int level, int irx, int iry, int irz,
                                                        int face, int ca, int sa, int cb, int sb) {
        ensureNode(grid, level, irx, iry, irz);
        final RegionFragments rfI = grid.fragmentRecord(level, irx, iry, irz);
        if (rfI == null) return false;
        if (rfI.isUniform()) return rfI.kind() == RegionFragments.KIND_AIR;
        final int count = rfI.fragmentCount();
        if (count == 0) return false; // collapsed / uniform mass — interior unknowable
        for (int fi = 0; fi < count; fi++) {
            if (!rfI.touchesFace(fi, face)) continue;
            final int packed = rfI.footprint(fi, face);
            if (!footprintReachesExtreme(packed, face, ca, sa)) continue;
            if (cb >= 0 && !footprintReachesExtreme(packed, face, cb, sb)) continue;
            return true;
        }
        return false;
    }

    /** Whether D fragment {@code fd} satisfies §4.1 precondition 4 for the corner seen from D's side:
     *  {@code TYPE_S}, touching D's corner faces {@code df1}/{@code df2}, footprints reaching the matching
     *  opposite corner ({@code t1}/{@code t2} are the A-side signs NEGATED). {@code df3 < 0} for a 2-axis
     *  corner; a vertex additionally requires the third face and both cross-extremes per face. */
    private static boolean cornerFragQualifiesD(RegionFragments rfD, int fd,
                                                int df1, int a1, int t1, int df2, int a2, int t2,
                                                int df3, int a3, int t3) {
        if (!rfD.typeS(fd)) return false;
        if (!rfD.touchesFace(fd, df1) || !rfD.touchesFace(fd, df2)) return false;
        if (df3 >= 0 && !rfD.touchesFace(fd, df3)) return false;
        final int p1 = rfD.footprint(fd, df1);
        final int p2 = rfD.footprint(fd, df2);
        if (df3 < 0) {
            return footprintReachesExtreme(p1, df1, a2, t2) && footprintReachesExtreme(p2, df2, a1, t1);
        }
        final int p3 = rfD.footprint(fd, df3);
        return footprintReachesExtreme(p1, df1, a2, t2) && footprintReachesExtreme(p1, df1, a3, t3)
                && footprintReachesExtreme(p2, df2, a1, t1) && footprintReachesExtreme(p2, df2, a3, t3)
                && footprintReachesExtreme(p3, df3, a1, t1) && footprintReachesExtreme(p3, df3, a2, t2);
    }

    /**
     * The corner-column anchor cell on one side of a crossing — §4.3.1's "anchor both on the corner
     * column, never face centroids". Crossing axes pin at the corner cell (the A side at its {@code +s}
     * edge, the D side — {@code dSide} — at its {@code −s} edge); a 2-axis corner's FREE axis is anchored
     * from the fragment's footprint on this side's first crossing face, FLOOR on Y / midpoint on a
     * horizontal axis ({@link #footprintCenterWorld}'s standable-Δy convention — R15's "same class of
     * estimate every other crossing uses"). Writes {@code out[0..2]}.
     */
    private static void cornerAnchor(int level, int minY, int rx, int ry, int rz, RegionFragments rf, int frag,
                                     int a1, int s1, int a2, int s2, int a3, int s3, boolean dSide, int[] out) {
        final int shift = RegionAddress.shift(level);
        final int sideH = 1 << shift;
        final boolean octree = level < RegionAddress.OCTREE_TOP;
        final int vExtent = octree ? sideH : RegionAddress.PAD_HEIGHT;
        final int hScale = 1 << level;
        final int vScale = vExtent >> 4;
        final int ox = rx << shift;
        final int oy = octree ? (minY + (ry << shift)) : minY;
        final int oz = rz << shift;
        out[0] = ox; out[1] = oy; out[2] = oz;
        boolean xPinned = false, yPinned = false, zPinned = false;
        final int nAxes = a3 >= 0 ? 3 : 2;
        for (int k = 0; k < nAxes; k++) {
            final int a = k == 0 ? a1 : (k == 1 ? a2 : a3);
            int s = k == 0 ? s1 : (k == 1 ? s2 : s3);
            if (dSide) s = -s;
            switch (a) {
                case 0: out[0] = s > 0 ? ox + sideH - 1 : ox; xPinned = true; break;
                case 1: out[1] = s > 0 ? oy + vExtent - 1 : oy; yPinned = true; break;
                default: out[2] = s > 0 ? oz + sideH - 1 : oz; zPinned = true; break;
            }
        }
        if (nAxes == 2) {
            // Ordered pairs (a1 < a2) make the free-axis/face mapping exact: Y free ⇒ pair (X,Z), face ±X,
            // Y = u; X free ⇒ pair (Y,Z), face ±Y, X = u; Z free ⇒ pair (X,Y), face ±X, Z = v.
            final int face = cornerFace(a1, dSide ? -s1 : s1);
            final int packed = rf.footprint(frag, face);
            int minU = 0, maxU = 15, minV = 0, maxV = 15;
            if (packed != RegionFragments.NO_FACE) {
                minU = RegionFragments.footprintMinU(packed); maxU = RegionFragments.footprintMaxU(packed);
                minV = RegionFragments.footprintMinV(packed); maxV = RegionFragments.footprintMaxV(packed);
            }
            if (!yPinned) {
                out[1] = oy + minU * vScale;                    // floor-anchored (standable-Δy)
            } else if (!xPinned) {
                out[0] = ox + ((minU + maxU) >> 1) * hScale;    // horizontal midpoint
            } else if (!zPinned) {
                out[2] = oz + ((minV + maxV) >> 1) * hScale;
            }
        }
        if (yPinned) {
            // A PINNED Y is clamped into the fragment's own vertical footprint (R15's "footprint bbox ∩
            // the corner column"): a Y-bearing corner's floors sit AT the corner rows, so the raw region
            // edge lands the anchor/portal IN the takeoff/landing block — one bucket into the passable
            // space is the standing cell (the same one-bucket geometry footprintReachesExtreme tolerates).
            // The Y range is read off a non-Y crossing face (a corner always has one: Y is at most one of
            // its axes): u on ±X, v on ±Z.
            final int aH = a1 != 1 ? a1 : a2;
            final int sH = a1 != 1 ? s1 : s2;
            final int hFace = cornerFace(aH, dSide ? -sH : sH);
            final int packedH = rf.footprint(frag, hFace);
            if (packedH != RegionFragments.NO_FACE) {
                final boolean yIsU = (hFace >> 1) == 0; // ±X: u=Y; ±Z: v=Y
                final int yMin = yIsU ? RegionFragments.footprintMinU(packedH)
                        : RegionFragments.footprintMinV(packedH);
                final int yMax = yIsU ? RegionFragments.footprintMaxU(packedH)
                        : RegionFragments.footprintMaxV(packedH);
                final int lo = oy + yMin * vScale;
                final int hi = oy + yMax * vScale;
                if (out[1] < lo) out[1] = lo;
                if (out[1] > hi) out[1] = hi;
            }
        }
    }

    /**
     * §4.1 preconditions 2–5 for the 2-axis corner {@code (a1,s1)×(a2,s2)} out of {@code (A, fragA)}
     * ({@code a1 < a2} — the §4.4 X→Y→Z chain order). Returns the FIRST qualifying D fragment id, or −1;
     * {@code stats} (nullable at re-derivation) takes the §5.1 per-precondition reject counters.
     * {@code canPlace} is FALSE for every caller (precondition 1 hoisted).
     */
    private static int corner2Preconditions(RegionGrid grid, int level, int arx, int ary, int arz,
                                            RegionFragments rfA, int fragA, int a1, int s1, int a2, int s2,
                                            boolean canBreak, int[] stats) {
        if (stats != null) stats[0]++;
        final int f1 = cornerFace(a1, s1);
        final int f2 = cornerFace(a2, s2);
        // Precondition 2 — fragA (TYPE_S, checked hoisted) touches both faces at the shared corner.
        if (!rfA.touchesFace(fragA, f1) || !rfA.touchesFace(fragA, f2)) {
            if (stats != null) stats[2]++;
            return -1;
        }
        final int packed1 = rfA.footprint(fragA, f1);
        final int packed2 = rfA.footprint(fragA, f2);
        if (!footprintReachesExtreme(packed1, f1, a2, s2) || !footprintReachesExtreme(packed2, f2, a1, s1)) {
            if (stats != null) stats[2]++;
            return -1;
        }
        // Precondition 3 — an ordinary face route through either intermediate makes the corner moot.
        if (faceRouteExists(grid, level, rfA, fragA, packed1, arx, ary, arz, f1, canBreak)
                || faceRouteExists(grid, level, rfA, fragA, packed2, arx, ary, arz, f2, canBreak)) {
            if (stats != null) stats[3]++;
            return -1;
        }
        // Precondition 4 — D holds a TYPE_S fragment at the matching opposite corner.
        final int drx = stepRX(stepRX(arx, a1, s1), a2, s2);
        final int dry = stepRY(stepRY(ary, a1, s1), a2, s2);
        final int drz = stepRZ(stepRZ(arz, a1, s1), a2, s2);
        ensureNode(grid, level, drx, dry, drz);
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (isUniformNode(rfD)) {
            if (stats != null) stats[4]++;
            return -1;
        }
        final int df1 = cornerFace(a1, -s1);
        final int df2 = cornerFace(a2, -s2);
        final int countD = rfD.fragmentCount();
        int firstD = -1;
        for (int fd = 0; fd < countD; fd++) {
            if (cornerFragQualifiesD(rfD, fd, df1, a1, -s1, df2, a2, -s2, -1, -1, 0)) { firstD = fd; break; }
        }
        if (firstD < 0) {
            if (stats != null) stats[4]++;
            return -1;
        }
        // Precondition 5 — both intermediates passable AT the corner column.
        if (!intermediatePassableAtCorner(grid, level, stepRX(arx, a1, s1), stepRY(ary, a1, s1),
                        stepRZ(arz, a1, s1), cornerFace(a1, -s1), a2, s2, -1, 0)
                || !intermediatePassableAtCorner(grid, level, stepRX(arx, a2, s2), stepRY(ary, a2, s2),
                        stepRZ(arz, a2, s2), cornerFace(a2, -s2), a1, s1, -1, 0)) {
            if (stats != null) stats[5]++;
            return -1;
        }
        return firstD;
    }

    /**
     * §4.1 preconditions 2–5 for the 3-axis vertex {@code (sx,sy,sz)} out of {@code (A, fragA)} — the
     * chain-of-two form (§4.3), which exists only below {@link RegionAddress#OCTREE_TOP} (R33). Returns
     * the first qualifying D fragment id, or −1. Precondition 3's edge-adjacent arm is the
     * {@link #edgeRouteExists} two-leg fidelity test (DESIGN-diagonal-vertical-moves.md D7 — the
     * conservative any-typed-fragment gate was RETIRED with the owner's O1 ruling when the dry 3-axis
     * moves {@code DiagonalAscend}/{@code DiagonalDescend} landed and vertex under-emission stopped
     * being free).
     */
    private static int vertexPreconditions(RegionGrid grid, int level, int arx, int ary, int arz,
                                           RegionFragments rfA, int fragA, int sx, int sy, int sz,
                                           boolean canBreak, int[] stats) {
        if (stats != null) stats[0]++;
        final int fx = cornerFace(0, sx);
        final int fy = cornerFace(1, sy);
        final int fz = cornerFace(2, sz);
        if (!rfA.touchesFace(fragA, fx) || !rfA.touchesFace(fragA, fy) || !rfA.touchesFace(fragA, fz)) {
            if (stats != null) stats[2]++;
            return -1;
        }
        final int px = rfA.footprint(fragA, fx);
        final int py = rfA.footprint(fragA, fy);
        final int pz = rfA.footprint(fragA, fz);
        if (!footprintReachesExtreme(px, fx, 1, sy) || !footprintReachesExtreme(px, fx, 2, sz)
                || !footprintReachesExtreme(py, fy, 0, sx) || !footprintReachesExtreme(py, fy, 2, sz)
                || !footprintReachesExtreme(pz, fz, 0, sx) || !footprintReachesExtreme(pz, fz, 1, sy)) {
            if (stats != null) stats[2]++;
            return -1;
        }
        // Precondition 3: the three face-adjacent intermediates, mirrored exactly...
        if (faceRouteExists(grid, level, rfA, fragA, px, arx, ary, arz, fx, canBreak)
                || faceRouteExists(grid, level, rfA, fragA, py, arx, ary, arz, fy, canBreak)
                || faceRouteExists(grid, level, rfA, fragA, pz, arx, ary, arz, fz, canBreak)) {
            if (stats != null) stats[3]++;
            return -1;
        }
        // ...plus the three edge-adjacent regions via the D7 two-leg test: once the face arm has passed,
        // the only ordinary family left through an edge region E is corner-2(A→E) then face(E→D).
        if (edgeRouteExists(grid, level, arx, ary, arz, 0, sx, 1, sy, 2, sz, canBreak)      // Exy, exits across Z
                || edgeRouteExists(grid, level, arx, ary, arz, 0, sx, 2, sz, 1, sy, canBreak)  // Exz, across Y
                || edgeRouteExists(grid, level, arx, ary, arz, 1, sy, 2, sz, 0, sx, canBreak)) { // Eyz, across X
            if (stats != null) stats[3]++;
            return -1;
        }
        // Precondition 4 — D at the full diagonal.
        final int drx = arx + sx;
        final int dry = ary + sy;
        final int drz = arz + sz;
        ensureNode(grid, level, drx, dry, drz);
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (isUniformNode(rfD)) {
            if (stats != null) stats[4]++;
            return -1;
        }
        final int dfx = cornerFace(0, -sx);
        final int dfy = cornerFace(1, -sy);
        final int dfz = cornerFace(2, -sz);
        final int countD = rfD.fragmentCount();
        int firstD = -1;
        for (int fd = 0; fd < countD; fd++) {
            if (cornerFragQualifiesD(rfD, fd, dfx, 0, -sx, dfy, 1, -sy, dfz, 2, -sz)) { firstD = fd; break; }
        }
        if (firstD < 0) {
            if (stats != null) stats[4]++;
            return -1;
        }
        // Precondition 5 — all six intermediates passable AT the vertex.
        final boolean ok = intermediatePassableAtCorner(grid, level, arx + sx, ary, arz, cornerFace(0, -sx), 1, sy, 2, sz)
                && intermediatePassableAtCorner(grid, level, arx, ary + sy, arz, cornerFace(1, -sy), 0, sx, 2, sz)
                && intermediatePassableAtCorner(grid, level, arx, ary, arz + sz, cornerFace(2, -sz), 0, sx, 1, sy)
                && intermediatePassableAtCorner(grid, level, arx + sx, ary + sy, arz, cornerFace(0, -sx), 1, -sy, 2, sz)
                && intermediatePassableAtCorner(grid, level, arx + sx, ary, arz + sz, cornerFace(0, -sx), 1, sy, 2, -sz)
                && intermediatePassableAtCorner(grid, level, arx, ary + sy, arz + sz, cornerFace(1, -sy), 0, sx, 2, -sz);
        if (!ok) {
            if (stats != null) stats[5]++;
            return -1;
        }
        return firstD;
    }

    /**
     * The vertex's edge-adjacent precondition-3 arm at full fidelity (DESIGN-diagonal-vertical-moves.md
     * D7, replacing the retired conservative gate — owner ruling O1). An edge region E differs from A on
     * TWO axes ({@code (aP,sP)} and {@code (aQ,sQ)}), so A→E is not a face hop — it is itself a 2-axis
     * corner — and E is face-adjacent to D across the third axis {@code (aR,sR)}. The ordinary route the
     * chain could take through E is therefore corner-2(A→E) then face(E→D), and the vertex is moot if
     * some fragment {@code fe} of E satisfies BOTH legs: (i) {@code fe} qualifies as the D-side of the
     * 2-axis corner A→E ({@link #cornerFragQualifiesD} — corner-touch evidence, no footprint overlap,
     * exactly as corner-2's own precondition 4 tests it); (ii) {@code fe} offers a gate-passing face
     * route into D — {@link #faceRouteExists}' arms with E as the source (sealed-face {@code canBreak}
     * dig-through, unbuilt/uniform-D arms incl. the falling-in {@code −Y} air-gate exemption, MIXED-D
     * via opposite-face touch + the no-place type gate + footprint overlap against ANY {@code fd}, and
     * the no-overlap {@code canBreak} mine-fallback).
     *
     * <p>A uniform/unbuilt/collapsed E has no fragment record ⇒ no corner-2 into it exists ⇒ it
     * contributes NO rejection. This deliberately drops the old gate's uniform-WATER auto-reject: a
     * water E with no face access is locally unreachable, so it cannot substitute for the vertex (§2.1
     * note 3's swimmer argument covers the reachable-water case via the face arm). An unbuilt E still
     * refuses the vertex downstream, at precondition 5 ({@link #intermediatePassableAtCorner} cannot
     * prove a recordless corner passable). Two-leg depth is an under-approximation of full routability
     * (E→D via a further intermediate is uncovered) — acceptable for an economy gate, stated in D7.
     */
    private static boolean edgeRouteExists(RegionGrid grid, int level, int arx, int ary, int arz,
                                           int aP, int sP, int aQ, int sQ, int aR, int sR,
                                           boolean canBreak) {
        final int erx = stepRX(stepRX(arx, aP, sP), aQ, sQ);
        final int ery = stepRY(stepRY(ary, aP, sP), aQ, sQ);
        final int erz = stepRZ(stepRZ(arz, aP, sP), aQ, sQ);
        ensureNode(grid, level, erx, ery, erz);
        final RegionFragments rfE = grid.fragmentRecord(level, erx, ery, erz);
        if (isUniformNode(rfE)) return false; // no record ⇒ no corner-2 into E ⇒ no rejection from E
        final int ef1 = cornerFace(aP, -sP);
        final int ef2 = cornerFace(aQ, -sQ);
        final int dF = cornerFace(aR, sR);
        // D's record, fetched once (precondition 4 re-fetches later on the non-rejected path — a cached
        // map lookup on this cold path, kept so §4.1's ratified precondition ORDER stays intact).
        final int drx = stepRX(erx, aR, sR);
        final int dry = stepRY(ery, aR, sR);
        final int drz = stepRZ(erz, aR, sR);
        ensureNode(grid, level, drx, dry, drz);
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        final boolean dUniform = isUniformNode(rfD);
        final int oppF = RegionAddress.opposite(dF);
        final int countE = rfE.fragmentCount();
        for (int fe = 0; fe < countE; fe++) {
            // Leg (i) — fe is the D-side of the 2-axis corner A→E.
            if (!cornerFragQualifiesD(rfE, fe, ef1, aP, -sP, ef2, aQ, -sQ, -1, -1, 0)) continue;
            // Leg (ii) — fe routes into D across the third axis (faceRouteExists' arms, E as source).
            if (!rfE.touchesFace(fe, dF)) {
                if (canBreak) return true; // sealed E-face: only the dig-through branch emits
                continue;
            }
            if (dUniform) {
                if (!canBreak && rfD != null && rfD.kind() == RegionFragments.KIND_SOLID) continue;
                if (rfD != null && rfD.isFloorlessAir() && dF != 2) continue; // no-place air gate
                return true; // unbuilt / AIR-below / WATER / collapsed mass: a transit edge is emitted
            }
            final int packedE = rfE.footprint(fe, dF);
            final boolean airGated = dF != 2; // !canPlace is given here (precondition 1 hoisted)
            final int countD = rfD.fragmentCount();
            for (int fd = 0; fd < countD; fd++) {
                if (!rfD.touchesFace(fd, oppF)) continue;
                if (airGated && rfD.typeBits(fd) == 0) continue;
                if (footprintsOverlap(packedE, rfD.footprint(fd, oppF))) return true; // walk edge
            }
            if (canBreak) return true; // no overlap: the mine-fallback / mine-solid branches still emit
        }
        return false;
    }

    /**
     * Enumerate and emit this node's optimistic corner crossings (§4.1–§4.4). Called from
     * {@link #expandNode} behind the hoisted gates ({@code !canPlace}, MIXED node, {@code fragA} TYPE_S).
     * 2-axis corners run over ordered axis pairs — X+Z at every level, Y-bearing pairs and the 8 vertices
     * only below {@link RegionAddress#OCTREE_TOP} (R33, the quadtree slab has no ±Y neighbour). Forward
     * mode relaxes the §4.3 chain's FIRST hop ({@code A → B.CORNER}; later hops re-derive at the corner
     * node's pop — §4.3, no memoization); {@code dijkstra} mode relaxes R29's direct diagonal edge.
     * Containment (R36) names D, never an intermediate: D is pre-tested here and the chain hops pass
     * {@code bound=null, tube=null} (a box-rejected D still sets {@code outOfBoxRejected}, exactly as
     * {@link #relaxFrag} would for a real node, so {@code isSealedWithin}'s closed-flood harvest stays
     * honest).
     */
    private static void emitCornerCrossings(Nodes nodes, int current, float gCur, RegionGrid grid, int level,
                                            int minY, int crx, int cry, int crz, int fragA,
                                            RegionFragments rfN, int typeA,
                                            int entX, int entY, int entZ, int grx, int gry, int grz,
                                            boolean canBreak, int safeFall, RegionEdgeBlacklist blacklist,
                                            float pillarField, float hScale, RegionBox bound, RegionTube tube,
                                            boolean dijkstra) {
        final int[] stats = LAST_CORNER_STATS.get();
        final int[] wa = nodes.wa;
        final int[] wb = nodes.wb;
        final boolean hasY = level < RegionAddress.OCTREE_TOP;
        for (int a1 = 0; a1 <= 1; a1++) {
            if (a1 == 1 && !hasY) break;
            for (int a2 = a1 + 1; a2 <= 2; a2++) {
                if (a2 == 1 && !hasY) continue;
                for (int s1 = -1; s1 <= 1; s1 += 2) {
                    for (int s2 = -1; s2 <= 1; s2 += 2) {
                        final int firstD = corner2Preconditions(grid, level, crx, cry, crz, rfN, fragA,
                                a1, s1, a2, s2, canBreak, stats);
                        if (firstD < 0) continue;
                        emitCorner2(nodes, current, gCur, grid, level, minY, crx, cry, crz, fragA, rfN,
                                typeA, entX, entY, entZ, grx, gry, grz, safeFall, blacklist, pillarField,
                                hScale, bound, tube, dijkstra, a1, s1, a2, s2, firstD, stats, wa, wb, true);
                    }
                }
            }
        }
        if (hasY) {
            for (int sx = -1; sx <= 1; sx += 2) {
                for (int sy = -1; sy <= 1; sy += 2) {
                    for (int sz = -1; sz <= 1; sz += 2) {
                        final int firstD = vertexPreconditions(grid, level, crx, cry, crz, rfN, fragA,
                                sx, sy, sz, canBreak, stats);
                        if (firstD < 0) continue;
                        emitVertexFirstHop(nodes, current, gCur, grid, level, minY, crx, cry, crz, fragA,
                                rfN, typeA, entX, entY, entZ, grx, gry, grz, safeFall, blacklist,
                                pillarField, hScale, bound, tube, dijkstra, sx, sy, sz, firstD, stats,
                                wa, wb);
                    }
                }
            }
        }
    }

    /**
     * Precondition 6 + R36 containment + emission for one qualified 2-axis corner. Iterates every
     * qualifying D fragment (each is its own blacklist key — §4.1's "the CORNER id carries no stable
     * identity across (A, D) pairs"); {@code firstHop} distinguishes A's expansion (relax {@code B.CORNER}
     * once if any exit survives / direct-relax D in the field) from the corner node's own pop (relax each
     * D — the caller passes the B row as {@code current}).
     */
    private static void emitCorner2(Nodes nodes, int current, float gCur, RegionGrid grid, int level,
                                    int minY, int arx, int ary, int arz, int fragA, RegionFragments rfA,
                                    int typeA, int entX, int entY, int entZ, int grx, int gry, int grz,
                                    int safeFall, RegionEdgeBlacklist blacklist, float pillarField,
                                    float hScale, RegionBox bound, RegionTube tube, boolean dijkstra,
                                    int a1, int s1, int a2, int s2, int firstD, int[] stats,
                                    int[] wa, int[] wb, boolean firstHop) {
        final int drx = stepRX(stepRX(arx, a1, s1), a2, s2);
        final int dry = stepRY(stepRY(ary, a1, s1), a2, s2);
        final int drz = stepRZ(stepRZ(arz, a1, s1), a2, s2);
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (rfD == null) return; // defensive — precondition 4 just saw a record
        final int df1 = cornerFace(a1, -s1);
        final int df2 = cornerFace(a2, -s2);
        final long aKey = fragmentKey(arx, ary, arz, fragA);
        final int countD = rfD.fragmentCount();
        boolean anyExit = false;
        for (int fd = firstD; fd < countD; fd++) {
            if (fd > firstD && !cornerFragQualifiesD(rfD, fd, df1, a1, -s1, df2, a2, -s2, -1, -1, 0)) continue;
            // Precondition 6 — the DIAGONAL pair (§4.6: relaxFrag's per-hop probe only ever sees the
            // chain's halves, so without this probe a refuted corner is re-emitted forever).
            if (blacklist != null && blacklist.contains(aKey, fragmentKey(drx, dry, drz, fd))) {
                if (stats != null) stats[6]++;
                continue;
            }
            // R36 — containment names D, never an intermediate.
            if (bound != null && !bound.contains(drx, dry, drz)) { nodes.outOfBoxRejected = true; continue; }
            if (tube != null && !tube.contains(drx, dry, drz)) continue;
            anyExit = true;
            if (dijkstra) {
                // R29: the field takes a DIRECT diagonal relax — no corner node, no cfrom identity to
                // erase. Chain-shaped price (§4.8): the real traverse across this fragment to the corner
                // column + one floored boundary hop per chain leg.
                cornerAnchor(level, minY, arx, ary, arz, rfA, fragA, a1, s1, a2, s2, -1, 0, false, wa);
                cornerAnchor(level, minY, drx, dry, drz, rfD, fd, a1, s1, a2, s2, -1, 0, true, wb);
                final float edge = transitCost(wa[0] - entX, wa[1] - entY, wa[2] - entZ, typeA,
                        false, safeFall, true, pillarField) + 2 * WALK_PER_BLOCK;
                final boolean ok = relaxFrag(nodes, current, gCur, edge, drx, dry, drz, fd,
                        wb[0], wb[1], wb[2], grx, gry, grz, hScale, null,
                        RegionAddress.opposite(cornerFace(a2, s2)), false, bound, tube, true, false,
                        grid, level);
                if (stats != null) stats[7]++;
                if (TRACE) traceCand("corner-field", drx, dry, drz, fd, edge, wb[0], wb[1], wb[2], ok);
            } else if (!firstHop) {
                // The corner node's own exit: 0 virtual traverse + the ~1 dry boundary hop (§4.3.1 —
                // typeB is priced dry/walk for a virtual source; relaxFrag's floor keeps it ≥ 1). The D
                // portal is R15's estimate: D's corner-touching footprint ∩ the corner column.
                cornerAnchor(level, minY, drx, dry, drz, rfD, fd, a1, s1, a2, s2, -1, 0, true, wb);
                final boolean ok = relaxFrag(nodes, current, gCur, WALK_PER_BLOCK, drx, dry, drz, fd,
                        wb[0], wb[1], wb[2], grx, gry, grz, hScale, null,
                        RegionAddress.opposite(cornerFace(a2, s2)), false, bound, tube, false, false,
                        grid, level);
                if (TRACE) traceCand("corner-exit", drx, dry, drz, fd, WALK_PER_BLOCK,
                        wb[0], wb[1], wb[2], ok);
            }
        }
        if (anyExit && firstHop && !dijkstra) {
            // Hop 1 of the §4.3 chain: A → B.CORNER through the FIRST crossing axis (a1 < a2 — the §4.4
            // X→Y→Z order collectRealizedCrossings forces; anything else falsely blames the corner hop).
            // Cost carries the REAL across-A traverse (what stops corners out-competing face crossings at
            // A's expansion, §4.3.1) + the ~1 dry boundary hop; the B row is NO_PORTAL (R32) so no
            // consumer can mistake it for a place, and R31's zero-traverse rule leaves its entry portal
            // unread at its own pop.
            cornerAnchor(level, minY, arx, ary, arz, rfA, fragA, a1, s1, a2, s2, -1, 0, false, wa);
            final int brx = stepRX(arx, a1, s1);
            final int bry = stepRY(ary, a1, s1);
            final int brz = stepRZ(arz, a1, s1);
            final float edge1 = transitCost(wa[0] - entX, wa[1] - entY, wa[2] - entZ, typeA,
                    false, safeFall, false, pillarField) + WALK_PER_BLOCK;
            final boolean ok = relaxFrag(nodes, current, gCur, edge1, brx, bry, brz, CORNER_FRAG,
                    NO_PORTAL, NO_PORTAL, NO_PORTAL, grx, gry, grz, hScale, null,
                    RegionAddress.opposite(cornerFace(a1, s1)), false, null, null, false, false,
                    grid, level);
            if (stats != null) stats[7]++;
            if (TRACE) traceCand("corner-hop", brx, bry, brz, CORNER_FRAG, edge1, wa[0], wa[1], wa[2], ok);
        }
    }

    /** The vertex's first hop / field relax (the §4.3 three-hop chain's A-side — exits re-derive at the
     *  B and C pops). Mirrors {@link #emitCorner2}'s emission discipline. */
    private static void emitVertexFirstHop(Nodes nodes, int current, float gCur, RegionGrid grid, int level,
                                           int minY, int arx, int ary, int arz, int fragA,
                                           RegionFragments rfA, int typeA, int entX, int entY, int entZ,
                                           int grx, int gry, int grz, int safeFall,
                                           RegionEdgeBlacklist blacklist, float pillarField, float hScale,
                                           RegionBox bound, RegionTube tube, boolean dijkstra,
                                           int sx, int sy, int sz, int firstD, int[] stats,
                                           int[] wa, int[] wb) {
        final int drx = arx + sx, dry = ary + sy, drz = arz + sz;
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (rfD == null) return;
        final int dfx = cornerFace(0, -sx);
        final int dfy = cornerFace(1, -sy);
        final int dfz = cornerFace(2, -sz);
        final long aKey = fragmentKey(arx, ary, arz, fragA);
        final int countD = rfD.fragmentCount();
        boolean anyExit = false;
        for (int fd = firstD; fd < countD; fd++) {
            if (fd > firstD && !cornerFragQualifiesD(rfD, fd, dfx, 0, -sx, dfy, 1, -sy, dfz, 2, -sz)) continue;
            if (blacklist != null && blacklist.contains(aKey, fragmentKey(drx, dry, drz, fd))) {
                if (stats != null) stats[6]++;
                continue;
            }
            if (bound != null && !bound.contains(drx, dry, drz)) { nodes.outOfBoxRejected = true; continue; }
            if (tube != null && !tube.contains(drx, dry, drz)) continue;
            anyExit = true;
            if (dijkstra) {
                cornerAnchor(level, minY, arx, ary, arz, rfA, fragA, 0, sx, 1, sy, 2, sz, false, wa);
                cornerAnchor(level, minY, drx, dry, drz, rfD, fd, 0, sx, 1, sy, 2, sz, true, wb);
                final float edge = transitCost(wa[0] - entX, wa[1] - entY, wa[2] - entZ, typeA,
                        false, safeFall, true, pillarField) + 3 * WALK_PER_BLOCK;
                final boolean ok = relaxFrag(nodes, current, gCur, edge, drx, dry, drz, fd,
                        wb[0], wb[1], wb[2], grx, gry, grz, hScale, null,
                        RegionAddress.opposite(cornerFace(2, sz)), false, bound, tube, true, false,
                        grid, level);
                if (stats != null) stats[7]++;
                if (TRACE) traceCand("corner-field", drx, dry, drz, fd, edge, wb[0], wb[1], wb[2], ok);
            }
        }
        if (anyExit && !dijkstra) {
            cornerAnchor(level, minY, arx, ary, arz, rfA, fragA, 0, sx, 1, sy, 2, sz, false, wa);
            final int brx = arx + sx;
            final float edge1 = transitCost(wa[0] - entX, wa[1] - entY, wa[2] - entZ, typeA,
                    false, safeFall, false, pillarField) + WALK_PER_BLOCK;
            final boolean ok = relaxFrag(nodes, current, gCur, edge1, brx, ary, arz, CORNER_FRAG,
                    NO_PORTAL, NO_PORTAL, NO_PORTAL, grx, gry, grz, hScale, null,
                    RegionAddress.opposite(cornerFace(0, sx)), false, null, null, false, false,
                    grid, level);
            if (stats != null) stats[7]++;
            if (TRACE) traceCand("corner-hop", brx, ary, arz, CORNER_FRAG, edge1, wa[0], wa[1], wa[2], ok);
        }
    }

    /**
     * Expansion of a popped CORNER-CUT node (R14/R35): derive the source {@code (A, fragA)} back from the
     * key/rows, re-derive the up-to-N exits from the §4.1 bbox preconditions (§4.3 — cheap, no
     * memoization), and relax each surviving exit. Touches NOTHING else — no fragment record of its own
     * region, no mine block, no face loop.
     *
     * <p><b>Source derivation.</b> A 2-axis corner's B pins A uniquely: {@code entryFace} names A's
     * region, {@code fromFrag} its fragment (§4.3). A vertex's C node carries {@code fromFrag ==
     * CORNER_FRAG}, so A is recovered by walking {@code nodes.parent[]} to the B row — two vertex chains
     * sharing (B, C) collide on C's key and keep the cheaper parent, an ACCEPTED approximation (the
     * geometry needs two simultaneous vertex corners through one B and C; today's movement set has no
     * dry-land vertex move at all, §2.1).
     *
     * <p><b>Exit axes follow the §4.4 X→Y→Z order:</b> a B entered along axis {@code a1} exits along a
     * LATER axis only (2-axis exit straight to D, or — from an X-entered B below the quadtree — the
     * vertex's Y continuation to {@code C.CORNER}); a C exits along Z. Preconditions are re-checked in
     * full (records can differ from emission time only across searches, never mid-search — the region
     * tier is tick-confined — but the re-check is the design's own no-memoization rule).
     */
    private static void expandCornerNode(Nodes nodes, int current, int seq, RegionGrid grid, int level,
                                         int minY, int grx, int gry, int grz, boolean canBreak,
                                         boolean canPlace, int safeFall, RegionEdgeBlacklist blacklist,
                                         float hScale, RegionBox bound, RegionTube tube, boolean dijkstra) {
        if (canPlace || dijkstra) return; // defensive — only a no-place FORWARD search mints corner nodes
        final int nrx = nodes.x[current], nry = nodes.y[current], nrz = nodes.z[current];
        final int entryFace = nodes.entryFace[current];
        if (entryFace > 5) return; // defensive — a chain hop always crosses a real face
        final int inAxis = entryFace >> 1;
        final int inSign = (entryFace & 1) == 0 ? 1 : -1; // even face = the −side face toward A ⇒ chain sign +
        final int fromFrag = nodes.fromFrag[current];
        final float gCur = nodes.g[current];
        final int[] wa = nodes.wa;
        final int[] wb = nodes.wb;
        final int[] stats = LAST_CORNER_STATS.get();
        if (TRACE) trace("E " + seq + " L" + level + " region=" + nrx + "," + nry + "," + nrz
                + " frag=CORNER g=" + gCur + " f=" + nodes.f[current] + " [corner via face " + entryFace + "]");
        if (fromFrag == CORNER_FRAG) {
            // Vertex mid-node C: entered along Y (the only §4.4-legal shape); A is two hops back.
            final int bRow = nodes.parent[current];
            if (bRow < 0 || nodes.frag[bRow] != CORNER_FRAG) return;
            final int bEntry = nodes.entryFace[bRow];
            if (bEntry > 5 || (bEntry >> 1) != 0 || inAxis != 1) return; // chain is X then Y here
            final int sX = (bEntry & 1) == 0 ? 1 : -1;
            final int sY = inSign;
            final int brx = RegionAddress.neighborRX(nrx, entryFace);
            final int bry = RegionAddress.neighborRY(nry, entryFace);
            final int brz = RegionAddress.neighborRZ(nrz, entryFace);
            final int arx = RegionAddress.neighborRX(brx, bEntry);
            final int ary = RegionAddress.neighborRY(bry, bEntry);
            final int arz = RegionAddress.neighborRZ(brz, bEntry);
            final int fragA = nodes.fromFrag[bRow];
            ensureNode(grid, level, arx, ary, arz);
            final RegionFragments rfA = grid.fragmentRecord(level, arx, ary, arz);
            if (isUniformNode(rfA) || fragA < 0 || fragA >= rfA.fragmentCount()) return;
            if ((rfA.typeBits(fragA) & RegionFragments.TYPE_S) == 0) return; // note-2 re-check (B-branch parity)
            for (int sZ = -1; sZ <= 1; sZ += 2) {
                final int firstD = vertexPreconditions(grid, level, arx, ary, arz, rfA, fragA,
                        sX, sY, sZ, canBreak, null);
                if (firstD < 0) continue;
                emitVertexExit(nodes, current, gCur, grid, level, minY, arx, ary, arz, fragA,
                        grx, gry, grz, blacklist, hScale, bound, tube, sX, sY, sZ, firstD, null, wb);
            }
            return;
        }
        // 2-axis B node (or the vertex's first hop): A across entryFace, fragA in the key.
        final int arx = RegionAddress.neighborRX(nrx, entryFace);
        final int ary = RegionAddress.neighborRY(nry, entryFace);
        final int arz = RegionAddress.neighborRZ(nrz, entryFace);
        final int fragA = fromFrag;
        ensureNode(grid, level, arx, ary, arz);
        final RegionFragments rfA = grid.fragmentRecord(level, arx, ary, arz);
        if (isUniformNode(rfA) || fragA < 0 || fragA >= rfA.fragmentCount()) return;
        if ((rfA.typeBits(fragA) & RegionFragments.TYPE_S) == 0) return;
        final boolean hasY = level < RegionAddress.OCTREE_TOP;
        for (int a2 = inAxis + 1; a2 <= 2; a2++) {
            if (a2 == 1 && !hasY) continue;
            for (int s2 = -1; s2 <= 1; s2 += 2) {
                final int firstD = corner2Preconditions(grid, level, arx, ary, arz, rfA, fragA,
                        inAxis, inSign, a2, s2, canBreak, null);
                if (firstD < 0) continue;
                emitCorner2(nodes, current, gCur, grid, level, minY, arx, ary, arz, fragA, rfA,
                        0 /* typeA unused off the first hop */, 0, 0, 0, grx, gry, grz, safeFall,
                        blacklist, 0f, hScale, bound, tube, false, inAxis, inSign, a2, s2, firstD,
                        null /* §5.1 counters are EMISSION-time only — a pop re-derivation would
                                double-count [6] (review dim1 F3) */, wa, wb, false);
            }
        }
        if (inAxis == 0 && hasY) {
            // Vertex continuation: B (entered along X) hands the chain to C along Y when the full vertex
            // preconditions hold for SOME (sz, fragD) — the exits themselves re-derive at C's pop.
            for (int sY = -1; sY <= 1; sY += 2) {
                boolean anyVertex = false;
                for (int sZ = -1; sZ <= 1 && !anyVertex; sZ += 2) {
                    anyVertex = vertexPreconditions(grid, level, arx, ary, arz, rfA, fragA,
                            inSign, sY, sZ, canBreak, null) >= 0
                            && vertexExitSurvives(grid, level, arx, ary, arz, fragA, blacklist, bound,
                                    tube, nodes, inSign, sY, sZ);
                }
                if (!anyVertex) continue;
                final int cry2 = nry + sY;
                final boolean ok = relaxFrag(nodes, current, gCur, WALK_PER_BLOCK, nrx, cry2, nrz,
                        CORNER_FRAG, NO_PORTAL, NO_PORTAL, NO_PORTAL, grx, gry, grz, hScale, null,
                        RegionAddress.opposite(cornerFace(1, sY)), false, null, null, false, false,
                        grid, level);
                if (TRACE) traceCand("corner-hop", nrx, cry2, nrz, CORNER_FRAG, WALK_PER_BLOCK,
                        NO_PORTAL, NO_PORTAL, NO_PORTAL, ok);
            }
        }
    }

    /** Whether at least one of a vertex's D exits survives precondition 6 + R36 (probed before minting the
     *  C hop, so a fully-refuted vertex stops paying chain nodes; a box-rejected D records the reject and
     *  a tube-rejected D is silently skipped — full parity with {@link #emitCorner2}'s exit gates). */
    private static boolean vertexExitSurvives(RegionGrid grid, int level, int arx, int ary, int arz,
                                              int fragA, RegionEdgeBlacklist blacklist, RegionBox bound,
                                              RegionTube tube, Nodes nodes, int sx, int sy, int sz) {
        final int drx = arx + sx, dry = ary + sy, drz = arz + sz;
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (rfD == null) return false;
        final int dfx = cornerFace(0, -sx);
        final int dfy = cornerFace(1, -sy);
        final int dfz = cornerFace(2, -sz);
        final long aKey = fragmentKey(arx, ary, arz, fragA);
        final int countD = rfD.fragmentCount();
        for (int fd = 0; fd < countD; fd++) {
            if (!cornerFragQualifiesD(rfD, fd, dfx, 0, -sx, dfy, 1, -sy, dfz, 2, -sz)) continue;
            if (blacklist != null && blacklist.contains(aKey, fragmentKey(drx, dry, drz, fd))) continue;
            if (bound != null && !bound.contains(drx, dry, drz)) { nodes.outOfBoxRejected = true; continue; }
            if (tube != null && !tube.contains(drx, dry, drz)) continue;
            return true;
        }
        return false;
    }

    /** A vertex C node's terminal exit into {@code (D, fd)} — mirrors {@link #emitCorner2}'s exit arm for
     *  the three-hop chain (0 virtual traverse + one floored dry boundary hop; R15 portal; R36 containment
     *  on D via {@link #relaxFrag}'s own test). */
    private static void emitVertexExit(Nodes nodes, int current, float gCur, RegionGrid grid, int level,
                                       int minY, int arx, int ary, int arz, int fragA,
                                       int grx, int gry, int grz, RegionEdgeBlacklist blacklist,
                                       float hScale, RegionBox bound, RegionTube tube,
                                       int sx, int sy, int sz, int firstD, int[] stats, int[] wb) {
        final int drx = arx + sx, dry = ary + sy, drz = arz + sz;
        final RegionFragments rfD = grid.fragmentRecord(level, drx, dry, drz);
        if (rfD == null) return;
        final int dfx = cornerFace(0, -sx);
        final int dfy = cornerFace(1, -sy);
        final int dfz = cornerFace(2, -sz);
        final long aKey = fragmentKey(arx, ary, arz, fragA);
        final int countD = rfD.fragmentCount();
        for (int fd = firstD; fd < countD; fd++) {
            if (fd > firstD && !cornerFragQualifiesD(rfD, fd, dfx, 0, -sx, dfy, 1, -sy, dfz, 2, -sz)) continue;
            if (blacklist != null && blacklist.contains(aKey, fragmentKey(drx, dry, drz, fd))) {
                if (stats != null) stats[6]++;
                continue;
            }
            cornerAnchor(level, minY, drx, dry, drz, rfD, fd, 0, sx, 1, sy, 2, sz, true, wb);
            final boolean ok = relaxFrag(nodes, current, gCur, WALK_PER_BLOCK, drx, dry, drz, fd,
                    wb[0], wb[1], wb[2], grx, gry, grz, hScale, null,
                    RegionAddress.opposite(cornerFace(2, sz)), false, bound, tube, false, false,
                    grid, level);
            if (TRACE) traceCand("corner-exit", drx, dry, drz, fd, WALK_PER_BLOCK, wb[0], wb[1], wb[2], ok);
        }
    }

    /**
     * Relax the edge into {@code (mrx,mry,mrz,mFrag)} via {@code curRow}. The edge cost is floored at
     * {@link #WALK_PER_BLOCK} so every boundary crossing costs ≥ one tick — so g grows monotonically even for
     * perfectly-aligned portals (and for the free unbuilt transit), keeping the search well-ordered.
     *
     * <p><b>The unbuilt-excursion bound</b> (owner ruling 2026-08-13), {@code toUnbuilt} + {@link Nodes#hEntry}.
     * An unbuilt→unbuilt edge is admitted only while {@code h(to) <= hEntry} — the excursion may wander
     * laterally as far as it likes, but may never reach a cell FURTHER from the goal than the point at which
     * it entered unbuilt space. Built→unbuilt entry and unbuilt→built exit are unrestricted.
     *
     * <p><b>Why it is sound.</b> {@link #uniformTransitCost}'s unbuilt branch prices a crossing purely by exit
     * face direction and the neighbour's Y-band — it is POSITION-INDEPENDENT. So a longer unbuilt path never
     * buys options a shorter one lacks, and no optimal route ever needs to travel deeper into unknown space
     * than the boundary shell between the built world and the void. Everything beyond that shell is pure
     * speculation, and speculation is what produced the flood: unbuilt lateral transit is priced as a plain
     * walk while real rock is priced by the mine model, so unknown space is systematically cheaper than known
     * space and an expensive goal makes the search prefer to route around through the void — including past
     * the goal, since the only pre-existing spatial bound (the §3a guard) is Chebyshev-from-the-START and has
     * no relationship to where the goal is.
     *
     * <p><b>What it gives up, and why that is fine.</b> This is a PRUNING rule, not an admissible restriction:
     * it can miss a route whose cheap entrance lies past the goal and is reachable only by travelling outward
     * through unknown terrain. It binds only UNBUILT space, though — as the bot approaches, that terrain comes
     * inside render distance and becomes BUILT, at which point it leaves this rule entirely and routes without
     * restriction. So the pruned route is recovered exactly when evidence for it exists, which is what the
     * §6 online-optimism model promises and what the reveal-triggered re-derive
     * ({@code HierarchicalRegionPlan}) now actually delivers. The two changes are a pair.
     *
     * <p>Forward A* only ({@code !dijkstra}): the goal-rooted field has no {@code h}, and it is already
     * confined by its {@link RegionBox}.
     */
    private static boolean relaxFrag(Nodes nodes, int curRow, float gCur, float edge,
                                     int mrx, int mry, int mrz, int mFrag,
                                     int px, int py, int pz, int grx, int gry, int grz,
                                     float hScale, RegionEdgeBlacklist blacklist,
                                     int entryFace, boolean dig, RegionBox bound, RegionTube tube,
                                     boolean dijkstra, boolean toUnbuilt, RegionGrid grid, int level) {
        // Bounded search (goal-rooted Dijkstra field): reject a target outside the search box BEFORE interning,
        // so out-of-box nodes never enter the table / heap (the field is confined to its bbox). Record the
        // reject (S1): a component that reaches the box edge is not proven complete WITHIN the box, so any
        // out-of-box reject disqualifies the closed-flood harvest (DESIGN-boxed-in-reachability §2 Leg 2).
        if (bound != null && !bound.contains(mrx, mry, mrz)) { nodes.outOfBoxRejected = true; return false; }
        if (tube != null && !tube.contains(mrx, mry, mrz)) return false;
        // The blacklist keys crossings PHYSICALLY (region, fragment) — a dead crossing is unrealizable
        // regardless of how the FROM region was entered (§2), so the online-repair probe uses the plain
        // physical key, NOT the entry-augmented search key.
        long physKey = fragmentKey(mrx, mry, mrz, mFrag);
        // Online repair (RegionEdgeBlacklist): skip a crossing the block tier proved unrealizable for these
        // caps, so the region A* routes around it (the walk-around) instead of re-offering the dead end.
        if (blacklist != null
                && blacklist.contains(fragmentKey(nodes.x[curRow], nodes.y[curRow], nodes.z[curRow],
                        nodes.frag[curRow]), physKey)) {
            return false;
        }
        // Unbuilt shell bound. h is computed EARLY only when the rule can actually fire (both ends unbuilt,
        // forward search) so the common built-region relax keeps computing it lazily below, after the g test
        // has already rejected most candidates. Likewise the 6 face probes run ONLY on an unbuilt->unbuilt
        // edge that the descent clause did not already admit.
        final boolean gated = UNBUILT_EXCURSION_BOUND && !dijkstra && toUnbuilt && nodes.unbuilt[curRow];
        float hv = 0f;
        boolean haveH = false;
        int toDepth = 0;
        if (gated) {
            hv = HEURISTIC.estimate(mrx, mry, mrz, grx, gry, grz) * hScale;
            haveH = true;
            if (hv >= nodes.h[curRow]) {
                // Not descending toward the goal, so it must stay within the shell to be worth exploring.
                toDepth = shellAdjacent(grid, level, mrx, mry, mrz) ? 1 : nodes.depth[curRow] + 1;
                if (toDepth > MAX_UNBUILT_SHELL_DEPTH) {
                    return false;
                }
            } else {
                toDepth = shellAdjacent(grid, level, mrx, mry, mrz) ? 1 : nodes.depth[curRow] + 1;
            }
        } else if (toUnbuilt) {
            // Entered from a BUILT node across a face, so the target is face-adjacent to the built world by
            // construction — depth 1 with no probing needed.
            toDepth = 1;
        }
        float tentative = gCur + Math.max(edge, WALK_PER_BLOCK);
        // The SEARCH node folds entryFace AND from-fragment into the key (§0.5) so "fragment entered from north"
        // ≠ "…from south" AND "…reached via H1" ≠ "…via H2". CRITICAL: the reverse cost-field (dijkstra=true) MUST
        // stamp the VIRTUAL_START_FRAG constant so the goal-rooted field is NOT split by from-fragment — that keeps
        // RegionFieldBuildBenchmark and the field's (region,frag) queries byte-identical. Only the forward search
        // splits by the predecessor fragment (nodes.frag[curRow]).
        final int cfrom = dijkstra ? VIRTUAL_START_FRAG : nodes.frag[curRow];
        int row = nodes.intern(searchKey(physKey, entryFace, cfrom), mrx, mry, mrz, mFrag, entryFace, cfrom);
        if (tentative >= nodes.g[row]) return false; // new rows start at +inf → first visit admitted
        if (!dijkstra && !haveH) {
            hv = HEURISTIC.estimate(mrx, mry, mrz, grx, gry, grz) * hScale;
        }
        nodes.g[row] = tentative;
        nodes.f[row] = dijkstra ? tentative : tentative + hv;
        // Shell bookkeeping travels WITH the path, so a decrease-key re-parent re-stamps it.
        nodes.h[row] = hv;
        nodes.unbuilt[row] = toUnbuilt;
        nodes.depth[row] = toDepth;
        nodes.parent[row] = curRow;
        nodes.frag[row] = mFrag;
        nodes.portalX[row] = px;
        nodes.portalY[row] = py;
        nodes.portalZ[row] = pz;
        nodes.dig[row] = dig;
        nodes.push(row);
        return true;
    }

    /**
     * Whether unbuilt node {@code (rx,ry,rz)} touches the BUILT world across any of its six faces — depth 1,
     * the explorable shell. A pure pyramid READ (never {@code ensureLeaf}/{@code ensureLevel}: forcing a build
     * here would erase the distinction being measured). Vertical faces are skipped above the octree→quadtree
     * transition, where there is no ±Y neighbour, exactly as the edge loop does.
     */
    private static boolean shellAdjacent(RegionGrid grid, int level, int rx, int ry, int rz) {
        for (int f = 0; f < 6; f++) {
            if (level >= RegionAddress.OCTREE_TOP && (f == 2 || f == 3)) continue;
            if (grid.fragmentRecord(level, RegionAddress.neighborRX(rx, f), RegionAddress.neighborRY(ry, f),
                    RegionAddress.neighborRZ(rz, f)) != null) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------------------
    // Region trace sink helpers (only reached under TRACE — a /bot rtrace one-shot; see TRACE_OUT).
    // ---------------------------------------------------------------------------------------------------

    private static void trace(String line) {
        java.io.Writer w = TRACE_OUT;
        if (w == null) return;
        try { w.write(line); w.write('\n'); } catch (java.io.IOException ignored) { }
    }

    /** Trace one emitted candidate edge + its accept/reject outcome (only when {@link #TRACE}). */
    private static void traceCand(String kind, int rx, int ry, int rz, int frag, float cost,
                                  int px, int py, int pz, boolean ok) {
        trace("  C " + kind + " -> " + rx + "," + ry + "," + rz + " frag=" + frag
                + " cost=" + cost + " crossing=" + px + "," + py + "," + pz + (ok ? " OK" : " worse"));
    }

    /** TRACE only: an indented cost-breakdown line under the last candidate, so the owner can see WHY a walk/dig
     *  edge costs what it does (in ticks) — WALK/PILLAR/FALL/MINE per-block rates and the spans they multiply. */
    private static void traceBreakdown(String detail) {
        trace("      ~ " + detail);
    }

    /** Decompose one {@link #walkCost} into its horizontal-octile and directional-Δy tick components (TRACE). */
    private static String walkBreakdown(int dx, int dy, int dz, boolean canPlace, int safeFall) {
        final float oct = octile(dx, dz);
        final StringBuilder sb = new StringBuilder();
        sb.append("horiz=").append(oct * WALK_PER_BLOCK)
                .append(" (octile ").append(oct).append("×").append(WALK_PER_BLOCK).append("/blk)");
        if (dy != 0) sb.append(" + ").append(dyBreakdown(dy, canPlace, safeFall));
        return sb.toString();
    }

    /** The Δy half of {@link #walkBreakdown} — mirrors {@link #dyCost}'s forward shaping (TRACE). */
    private static String dyBreakdown(int dy, boolean canPlace, int safeFall) {
        final StringBuilder sb = new StringBuilder();
        if (dy > 0) {
            sb.append("up=").append(dy * WALK_PER_BLOCK)
                    .append(" (").append(dy).append("×STAIRS ").append(WALK_PER_BLOCK).append("/blk)");
        } else if (dy < 0) {
            final int drop = -dy;
            sb.append("down=").append(drop * FALL_PER_BLOCK)
                    .append(" (").append(drop).append("×FALL ").append(FALL_PER_BLOCK).append("/blk)");
        }
        // No +cliff term: MIXED transits are stairs-optimistic in both directions (see dyCost).
        return sb.toString();
    }

    /** TRACE only: the typed-transit counterpart of {@link #walkBreakdown} — a W (hasWater) leg prints its
     *  decomposed price (§3 pricing amendment): horizontal swim discount, plus either the vertical swim rate
     *  (¬S·W, fully submerged) or the walk-shaped Δy terms (S·W); dry legs delegate to the walk breakdown
     *  unchanged. */
    private static String transitBreakdown(int dx, int dy, int dz, int typeBits, boolean canPlace, int safeFall) {
        if ((typeBits & RegionFragments.TYPE_W) != 0) {
            final float oct = octile(dx, dz);
            final StringBuilder sb = new StringBuilder();
            sb.append("swimH=").append(oct * SWIM_PER_BLOCK)
                    .append(" (octile ").append(oct).append("×SWIM ").append(SWIM_PER_BLOCK).append("/blk)");
            if (dy != 0) {
                if ((typeBits & RegionFragments.TYPE_S) == 0) {
                    final int ady = Math.abs(dy);
                    sb.append(" + swimV=").append(ady * SWIM_PER_BLOCK)
                            .append(" (").append(ady).append("×SWIM ").append(SWIM_PER_BLOCK)
                            .append("/blk)");
                } else {
                    sb.append(" + ").append(dyBreakdown(dy, canPlace, safeFall)); // S·W: walk-shaped |dy|
                }
            }
            return sb.toString();
        }
        return walkBreakdown(dx, dy, dz, canPlace, safeFall);
    }

    /** The own-kind label of the expanded node (the {@code E} line tag). */
    private static String kindLabel(RegionFragments rf) {
        if (rf == null) return "unbuilt";
        switch (rf.kind()) {
            case RegionFragments.KIND_SOLID: return "solid";
            case RegionFragments.KIND_AIR:   return "air";
            case RegionFragments.KIND_WATER: return "water";
            default:                         return "collapsed";
        }
    }

    /** The trace label for a uniform/collapsed/unbuilt transit edge across face {@code f} (only under TRACE). */
    private static String uniformKindLabel(RegionFragments rfM, int f) {
        if (rfM == null) return "unbuilt";
        switch (rfM.kind()) {
            case RegionFragments.KIND_SOLID: return "solid-mine";
            case RegionFragments.KIND_WATER: return "water-swim";
            case RegionFragments.KIND_AIR:   return f == 2 ? "air-fall" : rfM.groundBelow() ? "air-walk" : "air-pillar";
            default:                         return "collapsed";
        }
    }

    /**
     * Walk {@code parent} back from {@code reachedRow} to {@code startRow}, emitting region coords + fragment id
     * + portal cell per step in travel order (the fragment-model {@link #reconstruct}).
     *
     * <p><b>R40 (corner-crossing §4.5.1) is enforced HERE, at the source:</b> a skeleton never begins or
     * ends on a corner-cut step. The start row is always real, but a budget-drained PARTIAL reconstructs
     * from the best-so-far row, which CAN be a mid-chain corner node — trailing corner steps are trimmed
     * before the walk (the chain's tail covers no ground, so nothing real is lost), which is what lets
     * every downstream boundary walk (R37's hand-down, {@code splice}'s assert) treat a corner boundary
     * as a caller bug rather than a normal case.
     */
    private static RegionPathPlan reconstructFragments(Nodes nodes, int startRow, int reachedRow, int minY,
                                                       int level, boolean reachedGoalRegion) {
        while (reachedRow != startRow && nodes.parent[reachedRow] != -1
                && nodes.frag[reachedRow] == CORNER_FRAG) {
            reachedRow = nodes.parent[reachedRow];
        }
        int len = 0;
        for (int n = reachedRow; n != -1; n = nodes.parent[n]) {
            len++;
            if (n == startRow) break;
        }
        int[] rxs = new int[len], rys = new int[len], rzs = new int[len], frags = new int[len];
        int[] px = new int[len], py = new int[len], pz = new int[len];
        boolean[] digs = new boolean[len];
        int i = len - 1;
        for (int n = reachedRow; n != -1; n = nodes.parent[n]) {
            rxs[i] = nodes.x[n];
            rys[i] = nodes.y[n];
            rzs[i] = nodes.z[n];
            frags[i] = nodes.frag[n];
            px[i] = nodes.portalX[n];
            py[i] = nodes.portalY[n];
            pz[i] = nodes.portalZ[n];
            digs[i] = nodes.dig[n]; // §5: this step's portal cell is a buried dig-through crossing
            i--;
            if (n == startRow) break;
        }
        return new RegionPathPlan(rxs, rys, rzs, frags, px, py, pz, digs, len, minY, level, reachedGoalRegion);
    }

    /**
     * The parent-cell TOUCH mask of a failed tube-confined search: bit {@code i} is set iff any explored node's
     * parent-level cell is tube-skeleton cell {@code i} ({@code lim = min(skeleton.size(), 64)}; indices ≥ 64
     * are unrepresented — blame probes only the window prefix). TOUCH-membership is the right realization
     * signal INSIDE a tube: {@link #relaxFrag} rejects out-of-tube targets BEFORE interning, so every explored
     * node's ancestry is corridor-internal — touching parent cell P certifies a realized corridor-internal
     * route bot→P. (Unlike the block tier, where unconfined floods swim in from anywhere and EDGE realization
     * is needed — {@code BlockPathfinder.collectRealizedCrossings}.) Residual imprecision — a lateral shortcut
     * within the ±margin slack, or fragment-granular hops within one cell — can only DEFER blame: each blame
     * adds a NEW parent edge, so the escalation converges regardless. Hence the rows this feeds are
     * {@code PROV_ESCALATION}, never block-tier {@code PROV_PROOF}. The signed {@code >>} matches
     * {@link RegionTube#contains}' own coordinate math (negative coords fold correctly); Y is skipped on
     * Y-pinned parents ({@code !checkY} — {@code RegionAddress.regionY} pins ry to 0 at/above OCTREE_TOP, and
     * {@code sk.ry(i) == 0} there). O(count × ≤64) on the tubed-failure path only — zero per-relax work.
     */
    private static long collectTubeTouchedMask(Nodes nodes, RegionTube tube) {
        final RegionPathPlan sk = tube.skeleton;
        final int lim = Math.min(sk.size(), 64);
        final long full = (lim == 64) ? -1L : (1L << lim) - 1L;
        long mask = 0L;
        for (int r = 0; r < nodes.count && mask != full; r++) {
            final int prx = nodes.x[r] >> tube.d;
            final int prz = nodes.z[r] >> tube.d;
            final int pry = tube.checkY ? (nodes.y[r] >> tube.d) : 0;
            for (int i = 0; i < lim; i++) {
                if (sk.rx(i) == prx && sk.rz(i) == prz && (!tube.checkY || sk.ry(i) == pry)) {
                    mask |= 1L << i;
                }
            }
        }
        return mask;
    }

    // ---------------------------------------------------------------------------------------------------
    // Fragment-model node key + geometry / cost helpers (pure; alloc only into caller-supplied scratch)
    // ---------------------------------------------------------------------------------------------------

    /**
     * The {@code (region, fragment)} node key: {@link RegionAddress#packLevelKey} XOR the 6-bit fragment id
     * shifted into bits 49..54. {@code packLevelKey} uses only bits 0..48 (rx[27..48] | rz[5..26] | ry[0..4]),
     * so placing the fragment in the free high bits keeps the XOR collision-free — a low-bit XOR would clash
     * with the packed {@code ry} field. Fragment {@code 0} leaves the key == {@code packLevelKey}, so a
     * single-fragment / uniform region keys exactly as the center model does.
     * (2026-07 packLevelKey repack: {@code ry} narrowed 6→5 bits, so region occupies bits 0..48 and the
     * fragment shift dropped 50→49; a future from-fragment field will occupy bits 58..63.)
     */
    private static long fragmentKey(int rx, int ry, int rz, int frag) {
        return RegionAddress.packLevelKey(rx, ry, rz) ^ ((long) (frag & 0x3F) << 49);
    }

    /**
     * The {@code (region, fragment)} node key for an arbitrary caller — the public face of {@link
     * #fragmentKey} so {@link com.orebit.mod.pathfinding.PathPlan} can name a skeleton hop's endpoints when
     * feeding a blocked crossing to a {@link RegionEdgeBlacklist}. Pure; matches the keys the fragment A* uses.
     */
    public static long fragmentNodeKey(int rx, int ry, int rz, int frag) {
        return fragmentKey(rx, ry, rz, frag);
    }

    /** A node with no real fragment records: a {@code null}/unbuilt record, a uniform kind, or a count-0 MIXED
     *  mass — cap-collapsed ({@code isCollapsed}) and honestly-stripped alike. The search deliberately does NOT
     *  distinguish the two: both are crossed as a uniform mass priced from {@code passFrac}
     *  ({@link #uniformTransitCost}'s MIXED branch), which already encodes "how spongey". */
    private static boolean isUniformNode(RegionFragments rf) {
        return rf == null || rf.isUniform() || rf.fragmentCount() == 0;
    }

    /**
     * The <b>two-term walk + dig</b> region mine cost (PERF-DESIGN region §5). You still WALK the tunnel you dig
     * ({@code span × WALK_PER_BLOCK} — an always-present term, so a dig can never undercut a walk for any tool),
     * PLUS you break the 2-tall body in the way: tunnelling one block <i>horizontally</i> breaks two blocks
     * (feet + head), mining straight <i>down</i> breaks ~one — {@code (2·horizSpan + vertSpan)}. {@code mineUnit}
     * is the tool-aware per-block mine cost in {@link #WALK_PER_BLOCK} units ({@link RegionMineModel}).
     */
    private static float digCost(int horizSpan, int vertSpan, float mineUnit) {
        return (horizSpan + vertSpan) * WALK_PER_BLOCK + (2 * horizSpan + vertSpan) * mineUnit;
    }

    /**
     * Horizontal / vertical spans of a mine between two world points at {@code level}, floored at a half-region
     * horizontal dig (interior fragments share no face, so their centroid is the region center and the raw span
     * collapses to ~0). Writes {@code out[0] = horizSpan, out[1] = vertSpan}.
     */
    private static void mineSpans(int ax, int ay, int az, int bx, int by, int bz, int level, int[] out) {
        int hs = Math.abs(ax - bx) + Math.abs(az - bz);
        int vs = Math.abs(ay - by);
        final int floor = RegionAddress.sideOf(level) / 2;
        if (hs + vs < floor) { hs = floor; vs = 0; }
        out[0] = hs; out[1] = vs;
    }

    /** TRACE-only human breakdown of a {@link #digCost} (walk term + 2-tall dig term). */
    private static String digBreakdown(int horizSpan, int vertSpan, float mineUnit) {
        return "walk=" + ((horizSpan + vertSpan) * WALK_PER_BLOCK) + " (" + (horizSpan + vertSpan) + " blk)"
                + " + dig=" + ((2 * horizSpan + vertSpan) * mineUnit) + " ((2·" + horizSpan + "+" + vertSpan
                + ") blk × mine=" + mineUnit + "/blk)";
    }

    /** 2D octile distance over the two horizontal in-face axes ({@code (max-min) + √2·min}). */
    private static float octile(int dx, int dz) {
        int ax = Math.abs(dx), az = Math.abs(dz);
        int hi = Math.max(ax, az), lo = Math.min(ax, az);
        return (hi - lo) + SQRT2 * lo;
    }

    /**
     * <b>3-D</b> octile distance ({@code (hi−mid) + √2·(mid−lo) + √3·lo}) — the 26-connected metric, the same
     * shape the block tier's own heuristic uses ({@code H_STRAIGHT} / {@code H_FACE} / {@code H_CORNER}).
     *
     * <p>As a <b>price</b> it is for swimming only (owner ruling, 2026-08-02); {@link RegionCostField#costAt} also
     * measures with it, as an estimate that has to agree with the block search's. Water is a normalized <i>sphere</i> of
     * motion: a swimmer travels at one speed in ANY direction, so no axis rides along free and all three
     * combine like the two horizontal axes of a walk do. That is the opposite of walking, which is a
     * normalized CIRCLE plus free vertical mobility (a jump/fall costs no horizontal momentum) and therefore
     * combines by {@code max} — see {@link #walkCost}.
     */
    static float octile3(int dx, int dy, int dz) {
        int a = Math.abs(dx), b = Math.abs(dy), c = Math.abs(dz), t;
        if (a > b) { t = a; a = b; b = t; }   // sort ascending: a <= b <= c
        if (b > c) { t = b; b = c; c = t; }
        if (a > b) { t = a; a = b; b = t; }
        return (c - b) + SQRT2 * (b - a) + SQRT3 * a;
    }

    /**
     * The §2.2 walk cost between two openings: the <b>greater</b> of the horizontal octile ×
     * {@link #WALK_PER_BLOCK} and the {@link #dyCost} Δy term — not their sum.
     *
     * <p><b>Why max, not a sum, and not a 3-D octile (unit audit, 2026-08-02).</b> Minecraft normalizes
     * horizontal momentum, so a diagonal walk is no faster than an axis-aligned one and costs {@code √2}
     * ({@link com.orebit.mod.pathfinding.blockpathfinder.movements.Diagonal#COST}); but jumping and falling do
     * NOT consume horizontal momentum, so a block of RISE rides along free with a block of horizontal travel —
     * {@link com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend#COST} is exactly {@link
     * com.orebit.mod.pathfinding.blockpathfinder.movements.Traverse#FLAT_COST}, one walk step for one forward
     * AND one up. So a 3-D octile would be wrong in the other direction (it would bill a stair step {@code √2}),
     * and the old additive form billed it {@code 2×}: a {@code dx=9, dy=9} staircase read 18 units where the
     * block tier walks it in 9. {@code max} reproduces the block tier exactly, and still charges a pure vertical
     * (no horizontal progress to hide the climb behind) its full {@code |dy|} — a spiral staircase costs its
     * rise in steps.
     *
     * <p><b>Stairs-optimism (owner ruling, 2026-08-02).</b> Every caller of this method prices a transit
     * through a {@link RegionFragments#KIND_MIXED MIXED} region — the only kind that carries fragments — and
     * from the region tier we cannot see the interior's SHAPE. Admissibility (NOTES-region-findings.md §0:
     * "under-estimating is admissible, over-estimating is not") therefore forces the best case: assume
     * pre-existing stairs/bridges make the transit realizable. A region-transit {@code dy} is a NET elevation
     * change spread across a whole region side of horizontal travel — neither a wall to pillar nor a fall
     * height. Only a uniform {@link RegionFragments#KIND_AIR} record PROVES a box is floorless, and that is the
     * one place the pillar rate and {@link #UNSAFE_VERTICAL_PENALTY} still apply (see
     * {@link #uniformTransitCost}). See {@link #dyCost} for the per-direction consequences.
     */
    private static float walkCost(int dx, int dy, int dz, boolean canPlace, int safeFall, boolean reverse,
                                  float pillarField) {
        return Math.max(octile(dx, dz) * WALK_PER_BLOCK,
                dyCost(dy, canPlace, safeFall, reverse, pillarField));
    }

    /**
     * The directional Δy term of {@link #walkCost}, factored out so {@link #transitCost} can reuse the EXACT
     * vertical shaping for the vertical component of a not-fully-submerged W leg without duplicating the
     * constants (DESIGN-typed-fragments.md §3 pricing amendment).
     *
     * <p><b>Stairs-optimism (owner ruling, 2026-08-02).</b> Every caller prices a transit through a
     * {@link RegionFragments#KIND_MIXED MIXED} region, whose interior shape this tier cannot see, so BOTH
     * vertical terms take the best case:
     * <ul>
     *   <li><b>Up = {@link #WALK_PER_BLOCK}, not {@link #PILLAR_PER_BLOCK}.</b> Pillaring is the price of
     *       BUILDING your way up, which is only provably necessary in a floorless {@link
     *       RegionFragments#KIND_AIR} box. In a MIXED region an optimistic staircase may already exist, and
     *       walking up stairs is as easy as walking flat — the same reason the region heuristic treats {@code
     *       dy} exactly like {@code dx}/{@code dz}. Charging 6×/block here over-estimated by 6× the one region
     *       class whose route we can never disprove.</li>
     *   <li><b>No cliff term in either direction.</b> A net rise is a staircase and a net drop a ramp — not a
     *       wall to pillar, not a plunge to survive. The old {@code (excess × UNSAFE_VERTICAL_PENALTY)}
     *       measurably deleted cave descents in favour of surface-walk-then-dig-straight-down
     *       (NOTES-region-findings.md §4: a 19-block cave descent priced 291.2 against an honest 35.2 — the
     *       penalty was 88% of the edge).</li>
     * </ul>
     * Both are UNDER-estimates, which §0 admits ("under-estimating is admissible, over-estimating is not") and
     * which the block tier corrects on contact via realization blame. {@link #UNSAFE_VERTICAL_PENALTY} and the
     * pillar rate now live only in {@link #uniformTransitCost}'s AIR chute, where floorlessness is PROVEN.
     *
     * <p>The descent keeps its cheaper FIELD rate ({@link #FALL_PER_BLOCK_FIELD} 0.54 under {@code reverse})
     * so the cost-to-goal heuristic does not re-inflate fall-heavy routes — a strictly deeper under-estimate,
     * so still admissible. {@code canPlace}/{@code safeFall}/{@code pillarField} are retained on the signature
     * but no longer read: the caps still thread through unchanged for a future honest damage term, and this
     * reverts cleanly.
     */
    private static float dyCost(int dy, boolean canPlace, int safeFall, boolean reverse, float pillarField) {
        // Reverse edge (goal-rooted cost-TO-goal Dijkstra): the ONLY asymmetry left is the descent rate, so
        // negating dy yields the reverse cost (octile horizontal is symmetric). Forward A* passes reverse=false.
        if (reverse) dy = -dy;
        if (dy > 0) return dy * WALK_PER_BLOCK;                                   // assumed staircase
        if (dy < 0) return -dy * (reverse ? FALL_PER_BLOCK_FIELD : FALL_PER_BLOCK); // assumed ramp
        return 0f;
    }

    /**
     * The typed per-fragment transit cost (DESIGN-typed-fragments.md §3, pricing amendment 2026-07-23) —
     * a DECOMPOSED price for {@link RegionFragments#TYPE_W W} (hasWater) fragments:
     * <ul>
     *   <li><b>Horizontal</b> (octile) — {@link #SWIM_PER_BLOCK} (0.77): sprint-swim beats walking
     *       LATERALLY, and W guarantees water exists along the lateral corridor the gate admitted.</li>
     *   <li><b>Vertical</b> ({@code |dy|}) — a <b>fully-submerged</b> fragment ({@code ¬S·W} — no surfaceable
     *       cell anywhere, so the vertical leg is provably swum) prices at {@link #SWIM_PER_BLOCK} too:
     *       SprintSwim charges its up/down candidates the SAME rate as lateral, direction-symmetric, so no
     *       reverse swap is needed (see the vertical-swim note by {@link #SWIM_PER_BLOCK}). Every OTHER W
     *       fragment (S·W: surface water, wet caves with dry floors) keeps {@link #dyCost walkCost's exact dy
     *       shaping} — because W is an EXISTENCE bit: a fragment that merely CONTAINS water offers no proof
     *       its vertical extent is swum rather than walked.</li>
     * </ul>
     * Each is combined with its horizontal by {@code max}, not a sum — the vertical rides along free with the
     * horizontal (see {@link #walkCost}). Everything else falls through to {@link #walkCost}: S-only = plain
     * walk (1.0, unchanged), and ¬S·¬W the same. No pillar rate and no cliff/realizability penalty rides on
     * ANY of these — every fragment here belongs to a MIXED region (see {@link #dyCost}). HOT PATH: two mask
     * tests on one hoisted read — no allocation, no dispatch. Package-private for the pricing unit tests.
     */
    static float transitCost(int dx, int dy, int dz, int typeBits, boolean canPlace, int safeFall,
                             boolean reverse, float pillarField) {
        if ((typeBits & RegionFragments.TYPE_W) != 0) {
            if ((typeBits & RegionFragments.TYPE_S) == 0) {
                // ¬S·W: provably fully submerged, so the WHOLE leg is a swim — one speed in any direction,
                // all three axes combining by the 3-D octile (no free vertical: water is a sphere of motion).
                return octile3(dx, dy, dz) * SWIM_PER_BLOCK;
            }
            // S·W: W is an existence bit, so the vertical is NOT provably swum — it keeps walkCost's
            // stairs-optimistic shaping and the walk model's free-vertical max, while the horizontal keeps the
            // sprint-swim discount the lateral corridor justifies.
            return Math.max(octile(dx, dz) * SWIM_PER_BLOCK,
                    dyCost(dy, canPlace, safeFall, reverse, pillarField));
        }
        return walkCost(dx, dy, dz, canPlace, safeFall, reverse, pillarField);
    }

    /**
     * Cost of an intra-region mine edge between two fragments (§2.2): the {@link #digCost two-term walk + dig}
     * over the horizontal/vertical spans between their footprint-derived centroids (floored at a half-region
     * horizontal dig — interior fragments share no face, so their centroid is the region center), tool-aware via
     * {@code mine}. Fills {@code centC} with fragC's centroid (the mine-edge portal target); {@code centA}/{@code
     * centC}/{@code tmp} are caller scratch (this also leaves the spans in {@code tmp[0..1]} — unused by callers).
     */
    private static float mineCost(int level, RegionFragments rf, int fragA, int fragC, int minY,
                                  int rx, int ry, int rz, int[] centA, int[] centC, int[] tmp, RegionMineModel mine) {
        fragmentCentroidWorld(level, rf, fragA, minY, rx, ry, rz, centA, tmp);
        fragmentCentroidWorld(level, rf, fragC, minY, rx, ry, rz, centC, tmp);
        mineSpans(centA[0], centA[1], centA[2], centC[0], centC[1], centC[2], level, tmp);
        return digCost(tmp[0], tmp[1], mine.unitsPerBlock(rf.avgSolidHardness()));
    }

    /**
     * Cost of a uniform-kind transit into neighbour {@code rfM} across our exit face {@code f} (§2.3):
     * <ul>
     *   <li><b>SOLID</b> / unbuilt-as-solid → mine across a full leaf side, hardness-scaled.</li>
     *   <li><b>AIR</b> → one-way down chute: cheap ({@link #FALL_PER_BLOCK}) only when exiting downward
     *       (face {@code 2} = −Y); dear ({@link #PILLAR_PER_BLOCK}) every other direction.</li>
     *   <li><b>WATER</b> → symmetric swim ({@link #SWIM_PER_BLOCK} × the side — §3's 0.77-relative rate).</li>
     *   <li><b>collapsed MIXED</b> → passability-weighted mass: {@code airWalk·passFrac + solidMine·(1−passFrac)}.</li>
     * </ul>
     * A {@code null}/unbuilt (unloaded) record is <b>NOT free</b> (it once was — the "teleporter through the
     * unknown" that defeated the cap-safe area bound and drove the pillar-to-ceiling flood; see the method body
     * and {@code NOTES-region-findings.md} §2). It is priced <b>directionally off admissible worldgen
     * priors</b> — up is dear (pillar/mine: no player staircases exist in ungenerated terrain), down is cheap
     * (fall), lateral is a walk — and, under {@link #UNBUILT_Y_BANDED} (the default), additionally Y-banded on
     * sea level 63. Still admissibly optimistic (a natural hill/cave might make it cheaper) but no longer a free
     * teleporter; chunks load on approach and a replan corrects to real terrain (§6 online optimism). Distinct
     * from a genuine built {@link RegionFragments#KIND_AIR KIND_AIR} region (which keeps the directional
     * pillar/fall chute).
     */
    static float uniformTransitCost(int level, RegionFragments rfM, int f, boolean canPlace, int safeFall,
                                    RegionMineModel mine, float pillarField, boolean reverse,
                                    int neighborRy, int minY) {
        // UNBUILT / unloaded (null record): NOTES-region-findings.md §2. This was FREE (return 0) — the
        // "teleporter through the unknown" — which DEFEATED the cap-safe area bound: a free field is cheaper than
        // every real move, so the search floods the whole unloaded void (the pillar-to-ceiling bug: 83% of the
        // flood was unbuilt transits). It is no longer free. An unbuilt region holds only worldgen terrain, so
        // price it DIRECTIONALLY off admissible worldgen priors: going UP is dear (mine/pillar/stair-hunt — no
        // player staircases exist in ungenerated terrain), going DOWN is easy (fall / half-cost mine-down),
        // lateral is a walk. Direction is the exit face (reverse swaps its sense, mirroring the AIR chute below).
        // Option B additionally Y-bands on sea level 63 / terrain ceiling 128 (see UNBUILT_Y_BANDED). This is
        // still admissibly optimistic (a natural hill/cave MIGHT make the move cheaper) but no longer a free
        // teleporter; the §3a flood guard is the hard backstop. Chunks load on approach → the leaf builds → a
        // replan corrects to the real terrain (§6 online optimism).
        if (rfM == null) {
            final int ef = reverse ? RegionAddress.opposite(f) : f; // face 2 = −Y (down), 3 = +Y (up), else lateral
            final float base = RegionAddress.sideOf(level) * WALK_PER_BLOCK; // ≈ walk one region side (16 @ L0)
            float upMul = 2f, downMul = 0.5f, latMul = 1f;                   // Option A (band-blind) defaults
            if (UNBUILT_Y_BANDED) {
                // Neighbour region centre-Y — computed only here (unbuilt + banded), never per built transit.
                final int neighborWorldY = RegionAddress.centerY(level, neighborRy, minY);
                if (neighborWorldY > 128) { downMul = 0.25f; latMul = 2f; }  // above terrain: air, easy down, few lateral floors
                else if (neighborWorldY < 63) { downMul = 1f; latMul = 2f; } // below sea level: caves, wiggling lateral is dearer
                // else the 63..128 band keeps the A defaults (up 2× / down ½× / lateral 1×)
            }
            if (ef == 3) return base * upMul;   // +Y exit = climbing UP out the top
            if (ef == 2) return base * downMul; // −Y exit = descending DOWN out the bottom
            return base * latMul;               // lateral crossing
        }
        // Spans scale with the level: a transit / mine-across covers the node's full side (sideH); an air shaft
        // is the node's full vertical extent (sideH in the octree, the PAD_HEIGHT slab in the quadtree).
        final int sideH = RegionAddress.sideOf(level);
        final int vExtent = (level < RegionAddress.OCTREE_TOP) ? sideH : RegionAddress.PAD_HEIGHT;
        if (rfM.kind() == RegionFragments.KIND_MIXED) {
            // Collapsed mass (count == 0): more air ⇒ cheaper to cross. The solid share is the two-term dig.
            float passFrac = rfM.passFrac() / 15f;
            float solidMine = digCost(sideH, 0, mine.unitsPerBlock(rfM.avgSolidHardness()));
            return sideH * WALK_PER_BLOCK * passFrac + solidMine * (1f - passFrac);
        }
        switch (rfM.kind()) {
            case RegionFragments.KIND_SOLID:
                return digCost(sideH, 0, mine.unitsPerBlock(rfM.avgSolidHardness()));
            case RegionFragments.KIND_WATER:
                // §3 pricing amendment: a truly-uniform water cube is FULLY SUBMERGED by construction
                // (the §5.5 narrowed fast-path — waterCount == passCount, no floor, no solid), i.e. the
                // ¬S·W class. Vertical and lateral crossings alike price at the ONE sprint-swim rate
                // (SWIM_PER_BLOCK, 0.77 — swimming BEATS walking; replaces the old flat WATER_TRANSIT_TICKS
                // 3.6/block that made the region A* dodge open water), because SprintSwim charges its up/down
                // candidates exactly what it charges lateral (see the vertical-swim note by SWIM_PER_BLOCK).
                // Swim is direction-symmetric, so no reverse face remap is needed (opposite(2) = 3 — both
                // vertical). The vertical span is the node's full height, the lateral its side.
                if (f == 2 || f == 3) return vExtent * SWIM_PER_BLOCK;
                return sideH * SWIM_PER_BLOCK;
            case RegionFragments.KIND_AIR:
            default:
                // Ground under the bottom cells (it is the region below's top layer): crossing sideways, or
                // through the bottom face, is a walk. f is OUR exit face, so f == 3 means rfM lies above us in
                // both search directions. Through its top (f == 2) it is still open air: fall in, pillar out.
                if (rfM.groundBelow() && f != 2) return sideH * WALK_PER_BLOCK;
                // Face 2 = −Y exit (falling out the bottom) is the only cheap air motion; all else is dear.
                // A uniform-AIR region is a full vExtent-tall shaft — a PROVABLY floorless box, the one place
                // the tier knows a descent is a genuine free fall rather than a walkable ramp, so the down-chute
                // keeps UNSAFE_VERTICAL_PENALTY past safeFall (prefer a gradual MIXED descent with real floors
                // over a free-fall shaft). NOT gated on canPlace (owner ruling, 2026-08-02): the gate encoded
                // "you can build your own staircase", but in a floorless box there is nothing to place a
                // staircase ON. It stays caps-honest on the damage axis for free — a damage-immune bot has
                // safeFall == maxFall == BotCaps.IMMUNE_FALL, so the term never fires for it.
                // Reverse (cost-TO-goal Dijkstra): traversing this transit the other way swaps its vertical sense,
                // so decide up/down on the OPPOSITE face — reverse of "up into air" (dear) is "fall out" (cheap).
                final int ef = reverse ? RegionAddress.opposite(f) : f;
                if (ef == 2) {
                    float fall = vExtent * (reverse ? FALL_PER_BLOCK_FIELD : FALL_PER_BLOCK);
                    if (vExtent > safeFall) {
                        fall += (vExtent - safeFall) * UNSAFE_VERTICAL_PENALTY;
                    }
                    return fall;
                }
                // ONE pillar rate for both directions (owner ruling, 2026-08-02): pillarField is
                // RegionPlaceModel's per-search Pillar.COST + placeBaseCost + hardness-scaled removal premium,
                // ÷ the walk ruler. The forward A* used to charge a hardcoded behavioral 6.0 here — 2.6× the
                // very number its own cost-to-goal field used, and blind to the bot's real place economy.
                return vExtent * pillarField;
        }
    }

    /** Whether two packed face footprints overlap on both in-face axes (a {@link RegionFragments#NO_FACE} ⇒ full face). */
    private static boolean footprintsOverlap(int packedA, int packedB) {
        int minUA, maxUA, minVA, maxVA, minUB, maxUB, minVB, maxVB;
        if (packedA == RegionFragments.NO_FACE) {
            minUA = 0; maxUA = LEAF - 1; minVA = 0; maxVA = LEAF - 1;
        } else {
            minUA = RegionFragments.footprintMinU(packedA); maxUA = RegionFragments.footprintMaxU(packedA);
            minVA = RegionFragments.footprintMinV(packedA); maxVA = RegionFragments.footprintMaxV(packedA);
        }
        if (packedB == RegionFragments.NO_FACE) {
            minUB = 0; maxUB = LEAF - 1; minVB = 0; maxVB = LEAF - 1;
        } else {
            minUB = RegionFragments.footprintMinU(packedB); maxUB = RegionFragments.footprintMaxU(packedB);
            minVB = RegionFragments.footprintMinV(packedB); maxVB = RegionFragments.footprintMaxV(packedB);
        }
        return Math.max(minUA, minUB) <= Math.min(maxUA, maxUB)
                && Math.max(minVA, minVB) <= Math.min(maxVA, maxVB);
    }

    /**
     * The world-block <b>crossing cell</b> of a fragment's opening on {@code face} of region {@code (rx,ry,rz)}
     * — the midpoint of the packed footprint bbox along the face's <i>horizontal</i> in-face axis, but the
     * <b>floor</b> (bottom of the opening's vertical span) along the vertical axis (a {@link RegionFragments#NO_FACE}
     * ⇒ the full face). Per-face in-face axes follow {@link RegionFragments}: ±X → (Y,Z), ±Y → (X,Z), ±Z → (X,Y).
     * Writes {@code out[0..2] = wx,wy,wz}.
     *
     * <p><b>Standable-Δy anchor (Fix 1, PERF-DESIGN region §3).</b> A fragment floods the <i>air</i> above its
     * floor, so the opening on a horizontal face spans the whole air column and its vertical <i>midpoint</i> sits
     * well above the walkable surface. Measuring a walk's Δy against that mid-air centroid billed a phantom
     * {@code Δy × PILLAR_PER_BLOCK} climb the bot never makes on a flat crossing — the cave-repro dive. Anchoring
     * the vertical coordinate to the opening's bottom ({@code minU} for ±X, {@code minV} for ±Z — the lowest
     * passable cell, i.e. the standing height) makes a flat surface crossing Δy≈0 while a genuine step-up / window
     * still reads the real rise. The ±Y faces keep their region-boundary pin (a vertical crossing's endpoints ARE
     * the floor/ceiling). The horizontal octile axis keeps the midpoint (already honest, §4).
     */
    private static void footprintCenterWorld(int level, int minY, int rx, int ry, int rz, int face, int packed,
                                             int[] out) {
        int minU, maxU, minV, maxV;
        if (packed == RegionFragments.NO_FACE) {
            minU = 0; maxU = 15; minV = 0; maxV = 15;          // footprints are always 16-bucket face-relative
        } else {
            minU = RegionFragments.footprintMinU(packed); maxU = RegionFragments.footprintMaxU(packed);
            minV = RegionFragments.footprintMinV(packed); maxV = RegionFragments.footprintMaxV(packed);
        }
        final int cu = (minU + maxU) >> 1;
        final int cv = (minV + maxV) >> 1;
        // Level-aware: a bucket (0..15) maps to a world offset = bucket × (side / 16). Horizontal side doubles
        // per level (hScale = 1<<level); the vertical extent is the same in the octree but pins to the
        // PAD_HEIGHT slab in the quadtree (level ≥ OCTREE_TOP, ry == 0).
        final int shift = RegionAddress.shift(level);
        final int sideH = 1 << shift;
        final int hScale = 1 << level;
        final boolean octree = level < RegionAddress.OCTREE_TOP;
        final int vExtent = octree ? sideH : RegionAddress.PAD_HEIGHT;
        final int vScale = vExtent >> 4;
        final int ox = rx << shift;
        final int oy = octree ? (minY + (ry << shift)) : minY;
        final int oz = rz << shift;
        // Vertical FLOOR anchors (bottom of the opening's vertical span): u=Y on ±X faces, v=Y on ±Z faces.
        final int floorU = oy + minU * vScale;
        final int floorV = oy + minV * vScale;
        switch (face) {
            case 0: out[0] = ox;             out[1] = floorU;            out[2] = oz + cv * hScale; break; // -X u=Y v=Z
            case 1: out[0] = ox + sideH - 1; out[1] = floorU;            out[2] = oz + cv * hScale; break; // +X
            case 2: out[0] = ox + cu * hScale; out[1] = oy;             out[2] = oz + cv * hScale; break; // -Y u=X v=Z
            case 3: out[0] = ox + cu * hScale; out[1] = oy + vExtent-1; out[2] = oz + cv * hScale; break; // +Y
            case 4: out[0] = ox + cu * hScale; out[1] = floorV;          out[2] = oz;               break; // -Z u=X v=Y
            default:out[0] = ox + cu * hScale; out[1] = floorV;          out[2] = oz + sideH - 1;   break; // +Z
        }
    }

    /**
     * A fragment's representative interior point: the average of its touched-face opening centers, or — for an
     * interior fragment that reaches no face — the region center. Writes {@code out[0..2]}; {@code tmp} is
     * caller scratch for the per-face center.
     */
    private static void fragmentCentroidWorld(int level, RegionFragments rf, int frag, int minY,
                                              int rx, int ry, int rz, int[] out, int[] tmp) {
        long sx = 0, sy = 0, sz = 0;
        int n = 0;
        for (int f = 0; f < 6; f++) {
            if (rf.touchesFace(frag, f)) {
                footprintCenterWorld(level, minY, rx, ry, rz, f, rf.footprint(frag, f), tmp);
                sx += tmp[0]; sy += tmp[1]; sz += tmp[2];
                n++;
            }
        }
        if (n == 0) {
            out[0] = RegionAddress.centerX(level, rx);
            out[1] = RegionAddress.centerY(level, ry, minY);
            out[2] = RegionAddress.centerZ(level, rz);
        } else {
            out[0] = (int) (sx / n);
            out[1] = (int) (sy / n);
            out[2] = (int) (sz / n);
        }
    }

    /**
     * The fragment of region {@code (rx,ry,rz)} whose centroid is nearest the world floor cell {@code floor}
     * (Manhattan) — the search's start/goal fragment. {@code 0} for a uniform/collapsed/unbuilt region (its
     * single synthetic fragment). Cold (called twice per {@link #plan}); a few small scratch arrays are fine.
     */
    private static int nearestFragment(RegionGrid grid, int level, int rx, int ry, int rz, BlockPos floor) {
        return fragmentOfLevel(grid, level, rx, ry, rz, floor.getX(), floor.getY(), floor.getZ(),
                new int[3], new int[3]);
    }

    /**
     * The <b>anchor</b> fragment for a search endpoint (start, and the coarse goal when the goal cell lies in
     * the goal region): the fragment that actually <b>contains</b> the cell, at EVERY level — level-0
     * flood-from-bot (PERF-DESIGN region §4) walked upward through the merge's own containment
     * ({@link RegionGrid#containedFragment}: which parent fragment each child fragment unioned into). The
     * nearest-centroid guess this replaces mis-anchors twice over: at level 0 a bot at the bottom of a tall
     * fragment is closer to a small sibling pocket's centroid than to the giant mass's high centroid (the cave
     * repro's phantom {@code +X} dig-through), and at coarse levels a FACELESS sealed-pocket fragment's
     * centroid defaults to the region center, out-attracting every real fragment for a mid-region bot — the
     * search then anchors sealed and drains after one expansion (the t=35 cliff FAIL). Falls back to
     * nearest-centroid only when containment cannot be proven (cell not in an occupiable fragment, leaf not
     * resident, a stale/deferred record on the walk, or a clamped region that doesn't contain the cell).
     */
    private static int anchorFragment(RegionGrid grid, int level, int rx, int ry, int rz, BlockPos floor) {
        final int f = grid.containedFragment(level, rx, ry, rz, floor.getX(), floor.getY(), floor.getZ());
        if (f >= 0) {
            return f;
        }
        return nearestFacedFragment(grid, level, rx, ry, rz, floor);
    }

    /**
     * The centroid fallback for {@link #anchorFragment}, restricted to fragments with at least one face
     * opening. Sound because the fallback's domain is "containment could not PROVE membership" — and a cell
     * actually inside a sealed (faceless) fragment of a resident leaf always resolves BY containment (the
     * level-0 flood + upward walk), so within this fallback a faceless fragment is never the true anchor.
     * Without the restriction a faceless pocket's centroid — the REGION CENTER
     * ({@link #fragmentCentroidWorld}'s no-face default) — out-attracts every real fragment's face-averaged
     * centroid for a mid-region cell, anchoring the search to a fragment with zero admissible edges (the
     * t=35 cliff drain: a seam-top start whose membership is honestly unprovable in the floor cell's
     * region). All-faceless records (degenerate) keep the unrestricted nearest-centroid answer. Known
     * residual: a stale-record walk refusal for a cell truly inside a coarse pocket mis-anchors here —
     * transient (one maintenance pass) and no worse than the pre-containment guess.
     */
    private static int nearestFacedFragment(RegionGrid grid, int level, int rx, int ry, int rz, BlockPos floor) {
        final RegionFragments rf = grid.fragmentRecord(level, rx, ry, rz);
        if (isUniformNode(rf)) {
            return 0;
        }
        final int[] cent = new int[3], tmp = new int[3]; // cold (twice per plan) — fresh scratch is fine
        int best = -1;
        long bestD = Long.MAX_VALUE;
        for (int f = 0; f < rf.fragmentCount(); f++) {
            if (rf.faceMask(f) == 0) {
                continue;
            }
            fragmentCentroidWorld(level, rf, f, grid.minY(), rx, ry, rz, cent, tmp);
            final long d = Math.abs(cent[0] - floor.getX()) + Math.abs(cent[1] - floor.getY())
                    + Math.abs(cent[2] - floor.getZ());
            if (d < bestD) {
                bestD = d;
                best = f;
            }
        }
        return best >= 0 ? best : nearestFragment(grid, level, rx, ry, rz, floor);
    }

    /** Ensure the node {@code (level, rx,ry,rz)} is built: leaf build at level 0, fragment merge above. */
    private static void ensureNode(RegionGrid grid, int level, int rx, int ry, int rz) {
        if (level == 0) {
            grid.ensureLeaf(rx, ry, rz);
        } else {
            grid.ensureLevel(level, rx, ry, rz);
        }
    }

    /**
     * The fragment of region {@code (rx,ry,rz)} whose centroid is nearest the world floor cell
     * {@code (fx,fy,fz)} (Manhattan); {@code 0} for a uniform/collapsed/unbuilt region (its single synthetic
     * fragment). The <b>allocation-free</b> form (the two caller-supplied 3-int scratch buffers carry the
     * per-candidate centroid + its per-face temporary) so the {@link com.orebit.mod.pathfinding.PathPlan}
     * driver can resolve the bot's current fragment <i>per tick</i> (S4 — the {@code (region,fragment)}
     * commit/wiggle key) without per-call garbage. The same nearest-centroid membership signal the planner
     * uses for the start/goal fragment, so the driver and the skeleton agree on which fragment a cell is in.
     */
    public static int fragmentOf(RegionGrid grid, int rx, int ry, int rz,
                                 int fx, int fy, int fz, int[] cent, int[] tmp) {
        return fragmentOfLevel(grid, 0, rx, ry, rz, fx, fy, fz, cent, tmp);
    }

    /**
     * Level-aware {@link #fragmentOf}: the fragment of node {@code (level, rx,ry,rz)} whose centroid is nearest
     * the world cell {@code (fx,fy,fz)}. {@code 0} for a uniform/collapsed/unbuilt node. The coarse scale-guard
     * branch resolves the start/goal fragment at the coarse level through this; the public level-0 face is the
     * driver's per-tick membership probe.
     */
    private static int fragmentOfLevel(RegionGrid grid, int level, int rx, int ry, int rz,
                                       int fx, int fy, int fz, int[] cent, int[] tmp) {
        RegionFragments rf = grid.fragmentRecord(level, rx, ry, rz);
        if (isUniformNode(rf)) return 0;
        int best = 0;
        long bestD = Long.MAX_VALUE;
        for (int f = 0; f < rf.fragmentCount(); f++) {
            fragmentCentroidWorld(level, rf, f, grid.minY(), rx, ry, rz, cent, tmp);
            long d = Math.abs(cent[0] - fx) + Math.abs(cent[1] - fy) + Math.abs(cent[2] - fz);
            if (d < bestD) { bestD = d; best = f; }
        }
        return best;
    }

    // ---------------------------------------------------------------------------------------------------
    // Cold failure diagnostics (never on the search path) — the region FAIL post-mortem + key formatting
    // ---------------------------------------------------------------------------------------------------

    /**
     * Human form of a {@link #fragmentNodeKey}: {@code (rx,ry,rz:<frag>)} — region coords via
     * {@link RegionAddress#unpackRX}/{@code RY}/{@code RZ} (the fragment bits 49..54 sit outside every
     * unpacked field, so the plain unpackers apply), fragment via the XOR-free high bits ({@code packLevelKey}
     * uses only bits 0..48, so the XORed 6-bit fragment reads back directly). Cold (seed dump / blame lines).
     */
    static String describeFragKey(long key) {
        return "(" + RegionAddress.unpackRX(key) + "," + RegionAddress.unpackRY(key) + ","
                + RegionAddress.unpackRZ(key) + ":" + (int) ((key >>> 49) & 0x3F) + ")";
    }

    /**
     * COLD failed-path post-mortem (diagnostic 3): re-derive the START node's candidate edges for the
     * terminal drained search of a FAILED cascade — which fragment the start anchored to (the same
     * {@link #startFragment} resolution the search used: level-0 flood, nearest-centroid fallback) and, per
     * candidate edge, its disposition under the SAME predicates the relax loop applies
     * ({@link RegionTube#contains} / {@link RegionEdgeBlacklist#contains} / the caps gates), so a heap-drain
     * FAIL becomes attributable: every start edge was either capability-gated, tube-rejected, blacklisted,
     * footprint-disjoint — or admissible ({@code OK-but-unexpanded}), meaning the drain happened deeper in.
     * This is a RE-DERIVATION on the cold failure path only — the hot {@link #expandNode}/{@link #relaxFrag}
     * loop is untouched; enumeration mirrors its edge cases verbatim (mine siblings, sealed-face dig-through,
     * uniform transits, portal overlap, mine-fallback / mine-solid).
     * Format (greppable): {@code start=(rx,ry,rz:f<id>[SW]) edges: (rx,ry,rz:f<id>[SW])=<disposition> ...} —
     * the {@code [SW]} tag is the target fragment's §2 type bits ({@link #typeSuffix}; absent on
     * uniform/unbuilt targets).
     */
    static String describeStartEdges(int level, RegionGrid grid, int minY, BlockPos botCell,
                                     boolean canBreak, boolean canPlace,
                                     RegionEdgeBlacklist blacklist, RegionTube tube) {
        final int sx = RegionAddress.regionX(botCell.getX(), level);
        final int sy = RegionAddress.regionY(botCell.getY(), level, minY);
        final int sz = RegionAddress.regionZ(botCell.getZ(), level);
        ensureNode(grid, level, sx, sy, sz);
        final int sFrag = anchorFragment(grid, level, sx, sy, sz, botCell);
        final long fromKey = fragmentKey(sx, sy, sz, sFrag);
        final RegionFragments rfN = grid.fragmentRecord(level, sx, sy, sz);
        final boolean uniformN = isUniformNode(rfN);
        final int countN = uniformN ? 1 : rfN.fragmentCount();
        final StringBuilder sb = new StringBuilder(192);
        sb.append("start=(").append(sx).append(',').append(sy).append(',').append(sz)
                .append(":f").append(sFrag).append(typeSuffix(rfN, sFrag)).append(')');
        // Anchor-walk trace (cold): how the containment anchor resolved — or where it refused and fell back
        // to nearest-centroid — so a mis-anchored FAIL is attributable per level.
        final StringBuilder anchorTrace = new StringBuilder(64);
        final int contained = grid.containedFragment(level, sx, sy, sz,
                botCell.getX(), botCell.getY(), botCell.getZ(), anchorTrace);
        sb.append(" anchor[").append(anchorTrace);
        if (contained < 0) {
            sb.append(" ->fallback-centroid");
        }
        sb.append("] edges:");
        final int[] wa = new int[3], wb = new int[3]; // cold — fresh scratch is fine here
        // (A) intra-region mine edges to sibling fragments (expandNode block A).
        if (!uniformN && countN > 1) {
            for (int fragC = 0; fragC < countN; fragC++) {
                if (fragC == sFrag) continue;
                appendEdge(sb, sx, sy, sz, fragC, typeSuffix(rfN, fragC), !canBreak ? "caps-gated"
                        : dispositionOf(fromKey, sx, sy, sz, fragC, blacklist, tube));
            }
        }
        // (B) inter-region edges per face (expandNode block B).
        for (int f = 0; f < 6; f++) {
            if (level >= RegionAddress.OCTREE_TOP && (f == 2 || f == 3)) continue; // no ±Y neighbour (quadtree)
            final int mrx = RegionAddress.neighborRX(sx, f);
            final int mry = RegionAddress.neighborRY(sy, f);
            final int mrz = RegionAddress.neighborRZ(sz, f);
            if (!uniformN && !rfN.touchesFace(sFrag, f)) {
                // Sealed face: only the break-capable dig-through (into the neighbour's fragment 0) exists.
                appendEdge(sb, mrx, mry, mrz, 0, "", !canBreak ? "caps-gated"
                        : dispositionOf(fromKey, mrx, mry, mrz, 0, blacklist, tube));
                continue;
            }
            ensureNode(grid, level, mrx, mry, mrz);
            final RegionFragments rfM = grid.fragmentRecord(level, mrx, mry, mrz);
            final int oppF = RegionAddress.opposite(f);
            final int packedA = uniformN ? RegionFragments.NO_FACE : rfN.footprint(sFrag, f);
            footprintCenterWorld(level, minY, sx, sy, sz, f, packedA, wa);
            if (isUniformNode(rfM)) {
                final String disp;
                if (!canBreak && rfM != null && rfM.kind() == RegionFragments.KIND_SOLID) {
                    disp = "solid-neighbor"; // uniform rock a no-break bot cannot enter (the relax-loop gate)
                } else if (!canPlace && rfM != null && rfM.isFloorlessAir() && f != 2) {
                    disp = "caps-gated";     // no-place bot cannot enter open air except by falling (−Y)
                } else {
                    disp = dispositionOf(fromKey, mrx, mry, mrz, 0, blacklist, tube);
                }
                appendEdge(sb, mrx, mry, mrz, 0, "", disp);
                continue;
            }
            boolean emitted = false;
            int bestFrag = -1;
            long bestDist = Long.MAX_VALUE;
            final int countM = rfM.fragmentCount();
            final boolean airGated = !canPlace && f != 2; // the relax loop's §3 ¬S·¬W gate arm, mirrored
            for (int fb = 0; fb < countM; fb++) {
                if (!rfM.touchesFace(fb, oppF)) continue;
                if (airGated && rfM.typeBits(fb) == 0) {
                    // §3 per-fragment air gate: a no-place bot cannot enter a pure-air (¬S·¬W) fragment
                    // laterally/upward — and a gated fragment is no mine-fallback target either.
                    appendEdge(sb, mrx, mry, mrz, fb, typeSuffix(rfM, fb), "caps-gated");
                    continue;
                }
                final int packedB = rfM.footprint(fb, oppF);
                footprintCenterWorld(level, minY, mrx, mry, mrz, oppF, packedB, wb);
                if (footprintsOverlap(packedA, packedB)) {
                    appendEdge(sb, mrx, mry, mrz, fb, typeSuffix(rfM, fb),
                            dispositionOf(fromKey, mrx, mry, mrz, fb, blacklist, tube));
                    emitted = true;
                } else {
                    appendEdge(sb, mrx, mry, mrz, fb, typeSuffix(rfM, fb), "no-footprint-overlap");
                    final long d = Math.abs(wb[0] - wa[0]) + Math.abs(wb[1] - wa[1])
                            + Math.abs(wb[2] - wa[2]);
                    if (d < bestDist) { bestDist = d; bestFrag = fb; }
                }
            }
            if (!emitted && canBreak) {
                // The search would substitute a mine edge (nearest touching fragment, else fragment 0) —
                // surface its disposition too, tagged so the row is distinguishable from a portal edge.
                if (bestFrag != -1) {
                    appendEdge(sb, mrx, mry, mrz, bestFrag, typeSuffix(rfM, bestFrag), "mine-fallback:"
                            + dispositionOf(fromKey, mrx, mry, mrz, bestFrag, blacklist, tube));
                } else {
                    appendEdge(sb, mrx, mry, mrz, 0, typeSuffix(rfM, 0), "mine-solid:"
                            + dispositionOf(fromKey, mrx, mry, mrz, 0, blacklist, tube));
                }
            }
        }
        return sb.toString();
    }

    /** One post-mortem edge row: {@code  (rx,ry,rz:f<frag>[SW])=<disposition>} — {@code types} is the
     *  {@link #typeSuffix} of the target fragment ({@code ""} when no real fragment record backs the id). */
    private static void appendEdge(StringBuilder sb, int rx, int ry, int rz, int frag, String types, String disp) {
        sb.append(" (").append(rx).append(',').append(ry).append(',').append(rz)
                .append(":f").append(frag).append(types).append(")=").append(disp);
    }

    /** The post-mortem type tag of fragment {@code frag} (DESIGN-typed-fragments.md §2): {@code [SW]} /
     *  {@code [S]} / {@code [W]} / {@code []} (¬S·¬W pure air), or {@code ""} when {@code rf} is
     *  uniform/unbuilt/collapsed (no per-fragment record to read). Cold — post-mortem lines only. */
    private static String typeSuffix(RegionFragments rf, int frag) {
        if (rf == null || rf.isUniform() || frag < 0 || frag >= rf.fragmentCount()) return "";
        final int t = rf.typeBits(frag);
        return "[" + ((t & RegionFragments.TYPE_S) != 0 ? "S" : "")
                + ((t & RegionFragments.TYPE_W) != 0 ? "W" : "") + "]";
    }

    /** The relax loop's admission predicates, re-applied cold in {@link #relaxFrag}'s exact order:
     *  tube rejection first, then the physical-key blacklist probe; an edge passing both was offered to the
     *  failed search ({@code OK-but-unexpanded} — the drain happened beyond the start node). */
    private static String dispositionOf(long fromKey, int mrx, int mry, int mrz, int mFrag,
                                        RegionEdgeBlacklist blacklist, RegionTube tube) {
        if (tube != null && !tube.contains(mrx, mry, mrz)) return "tube-rejected";
        if (blacklist != null && blacklist.contains(fromKey, fragmentKey(mrx, mry, mrz, mFrag))) {
            return "blacklisted";
        }
        return "OK-but-unexpanded";
    }

    // ---------------------------------------------------------------------------------------------------
    // Allocation-light SoA A* state (the BlockPathfinder.Nodes idiom, keyed by packLevelKey)
    // ---------------------------------------------------------------------------------------------------

    /**
     * The region A*'s mutable search state as primitive arrays — a clean re-implementation of the block
     * tier's {@code Nodes} idiom, far smaller (region cells, not blocks) and keyed by
     * {@link RegionAddress#packLevelKey}. Append-only node table + open-addressed {@code long}→row map
     * ({@code -1} empty, murmur3 finalizer, linear probe, grow-at-3/4) + binary min-heap open set. Reused via
     * a {@link ThreadLocal} and {@link #reset} per search so steady-state allocation is ~zero.
     */
    private static final class Nodes {
        // ---- node table (append-only; row index stable, parent[] points at it) ----
        long[] key;
        int[] x, y, z;          // level-0 region coords
        int[] frag;             // fragment id within (x,y,z) — 0 for center-model / uniform nodes
        int[] entryFace;        // face (0..5) / ENTRY_START / ENTRY_INTERIOR this node was entered through (§2)
        int[] fromFrag;         // fragment the search hopped FROM into this node (VIRTUAL_START_FRAG at the root / reverse field) — §0.5 node identity
        boolean[] dig;          // parent edge is a Fix-1 dig-through (buried crossing cell) — §5 consumer tag
        int[] portalX, portalY, portalZ; // world portal cell of the parent edge (NO_PORTAL on the start node)
        float[] g, f;
        /** Whether this node's REGION carries no fragment record — i.e. UNBUILT. The FROM half of the
         *  unbuilt-excursion gate (see {@link RegionPathfinder#relaxFrag}); written per relax, like g/f. */
        boolean[] unbuilt;
        /** Distance from the BUILT world, in regions: {@code 0} on a built row, {@code 1} on an unbuilt row
         *  with a built face-neighbour (the shell), {@code depth(from)+1} deeper in. Distance from the built
         *  world — NOT hops since the last built node: hugging an impassable wall is unbuilt the whole way,
         *  so a hop counter would climb 1,2,3… and cut the route off after {@link #MAX_UNBUILT_SHELL_DEPTH}
         *  even though it never left the boundary layer. */
        int[] depth;
        /** This row's heuristic term, stored so the shell rule can test {@code h(to) < h(from)} exactly
         *  rather than reconstructing it as {@code f - g} and inheriting the subtraction's rounding. */
        float[] h;
        int[] parent;           // predecessor row, -1 at the start
        boolean[] closed;       // settled marker — costToGoalField bookkeeping only (the forward A* never reads it)
        int count;

        // ---- fat-skeleton region-mark scratch (costToGoalField early exit; stamp-cleared, pooled) ----
        int[] markScratch = new int[0];  // box-region-indexed stamps; marked ⇔ markScratch[i] == markGen
        int markGen;

        // costToGoalField closed-flood signal (S1, DESIGN-boxed-in-reachability §3): set by relaxFrag when the
        // per-relax box gate rejected a target OUTSIDE the field's box — proof the component could exit and
        // re-enter the box, so the flood is NOT closed. Cleared per build in reset(); only ever set on the
        // FIELD_SEARCH state (the forward A* passes bound == null, so the gate never fires there).
        boolean outOfBoxRejected;

        // ---- key→row index (open addressing, linear probe) ----
        long[] mapKey;
        int[] mapRow;           // -1 marks an empty slot
        int mapMask;
        int mapSize;
        int mapGrowAt;

        // ---- open set (binary min-heap, ordered by f then larger g) ----
        int[] heap;
        float[] heapF;
        float[] heapG;
        int heapSize;
        float poppedF;          // f snapshot of the last pop() — the caller's staleness test

        // ---- reusable per-search world-coord scratch (hoisted out of planLevelFragments; no per-plan alloc) ----
        final int[] wa = new int[3];
        final int[] wb = new int[3];
        final int[] wc = new int[3];

        Nodes(int nodeHint, int mapCap) {
            key = new long[nodeHint];
            x = new int[nodeHint];
            y = new int[nodeHint];
            z = new int[nodeHint];
            frag = new int[nodeHint];
            entryFace = new int[nodeHint];
            fromFrag = new int[nodeHint];
            dig = new boolean[nodeHint];
            portalX = new int[nodeHint];
            portalY = new int[nodeHint];
            portalZ = new int[nodeHint];
            g = new float[nodeHint];
            f = new float[nodeHint];
            unbuilt = new boolean[nodeHint];
            depth = new int[nodeHint];
            h = new float[nodeHint];
            parent = new int[nodeHint];
            closed = new boolean[nodeHint];
            mapKey = new long[mapCap];
            mapRow = new int[mapCap];
            Arrays.fill(mapRow, -1);
            mapMask = mapCap - 1;
            mapGrowAt = mapCap * 3 / 4;
            heap = new int[nodeHint];
            heapF = new float[nodeHint];
            heapG = new float[nodeHint];
        }

        /** Clear for the next search, keeping every array at its grown high-water-mark capacity. */
        void reset() {
            count = 0;
            heapSize = 0;
            mapSize = 0;
            outOfBoxRejected = false;
            Arrays.fill(mapRow, -1);
        }

        /**
         * Row for {@code k}, creating it ({@code g=+inf}, unlinked) if absent. One probe. {@code cf} = fragment
         * id; {@code cface} = the entry face (§2); {@code cfrom} = the from-fragment (§0.5). Both are part of
         * {@code k}, so a row's entry face and from-fragment are fixed for its lifetime.
         */
        int intern(long k, int cx, int cy, int cz, int cf, int cface, int cfrom) {
            int slot = slotFor(k, mapMask);
            for (;;) {
                int row = mapRow[slot];
                if (row == -1) {
                    row = newRow(k, cx, cy, cz, cf, cface, cfrom);
                    mapKey[slot] = k;
                    mapRow[slot] = row;
                    if (++mapSize >= mapGrowAt) growMap();
                    return row;
                }
                if (mapKey[slot] == k) return row;
                slot = (slot + 1) & mapMask;
            }
        }

        private int newRow(long k, int cx, int cy, int cz, int cf, int cface, int cfrom) {
            int n = count;
            if (n == key.length) growNodes();
            key[n] = k;
            x[n] = cx; y[n] = cy; z[n] = cz;
            frag[n] = cf;
            entryFace[n] = cface;
            fromFrag[n] = cfrom;
            dig[n] = false;
            portalX[n] = NO_PORTAL; portalY[n] = NO_PORTAL; portalZ[n] = NO_PORTAL;
            g[n] = Float.POSITIVE_INFINITY;
            f[n] = Float.POSITIVE_INFINITY;
            unbuilt[n] = false;
            depth[n] = 0;
            h[n] = 0f;
            parent[n] = -1;
            closed[n] = false;
            count = n + 1;
            return n;
        }

        /** Push row {@code n} onto the open set with its current {@code f}/{@code g} snapshots. */
        void push(int n) {
            if (heapSize == heap.length) {
                heap = Arrays.copyOf(heap, heapSize << 1);
                heapF = Arrays.copyOf(heapF, heapSize << 1);
                heapG = Arrays.copyOf(heapG, heapSize << 1);
            }
            int i = heapSize++;
            float fv = f[n], gv = g[n];
            while (i > 0) {
                int p = (i - 1) >> 1;
                if (heapF[p] < fv || (heapF[p] == fv && heapG[p] >= gv)) break;
                heap[i] = heap[p]; heapF[i] = heapF[p]; heapG[i] = heapG[p];
                i = p;
            }
            heap[i] = n; heapF[i] = fv; heapG[i] = gv;
        }

        /** Remove and return the best row (min f, ties to larger g); sets {@link #poppedF} to its f snapshot. */
        int pop() {
            int top = heap[0];
            poppedF = heapF[0];
            int last = --heapSize;
            if (last > 0) {
                int n = heap[last];
                float fv = heapF[last], gv = heapG[last];
                int i = 0;
                for (;;) {
                    int l = (i << 1) + 1;
                    if (l >= last) break;
                    int r = l + 1;
                    int c = (r < last && (heapF[r] < heapF[l]
                            || (heapF[r] == heapF[l] && heapG[r] > heapG[l]))) ? r : l;
                    if (fv < heapF[c] || (fv == heapF[c] && gv >= heapG[c])) break;
                    heap[i] = heap[c]; heapF[i] = heapF[c]; heapG[i] = heapG[c];
                    i = c;
                }
                heap[i] = n; heapF[i] = fv; heapG[i] = gv;
            }
            return top;
        }

        private void growNodes() {
            int cap = key.length << 1;
            key = Arrays.copyOf(key, cap);
            x = Arrays.copyOf(x, cap);
            y = Arrays.copyOf(y, cap);
            z = Arrays.copyOf(z, cap);
            frag = Arrays.copyOf(frag, cap);
            entryFace = Arrays.copyOf(entryFace, cap);
            fromFrag = Arrays.copyOf(fromFrag, cap);
            dig = Arrays.copyOf(dig, cap);
            portalX = Arrays.copyOf(portalX, cap);
            portalY = Arrays.copyOf(portalY, cap);
            portalZ = Arrays.copyOf(portalZ, cap);
            g = Arrays.copyOf(g, cap);
            f = Arrays.copyOf(f, cap);
            unbuilt = Arrays.copyOf(unbuilt, cap);
            depth = Arrays.copyOf(depth, cap);
            h = Arrays.copyOf(h, cap);
            parent = Arrays.copyOf(parent, cap);
            closed = Arrays.copyOf(closed, cap);
        }

        /** Grow the fat-skeleton mark scratch to cover {@code vol} box regions (stamp semantics — no clearing). */
        void ensureMarkCapacity(int vol) {
            if (markScratch.length < vol) {
                markScratch = new int[Math.max(vol, markScratch.length << 1)];
            }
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

        /** Murmur3 64-bit finalizer → slot; copied verbatim from {@code BlockPathfinder.Nodes.slotFor}. */
        private static int slotFor(long k, int mask) {
            k ^= k >>> 33;
            k *= 0xff51afd7ed558ccdL;
            k ^= k >>> 33;
            k *= 0xc4ceb9fe1a85ec53L;
            k ^= k >>> 33;
            return (int) k & mask;
        }
    }
}
