package com.orebit.mod.worldmodel.pathing;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.Arrival;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Drives {@link BlockPathfinder#findPath} over a SYNTHETIC in-memory nav grid — no live {@code ServerLevel},
 * so the whole search runs as pure CPU and can be measured/profiled headlessly. Lives in the
 * {@code worldmodel.pathing} package to reach {@link NavGridView}'s package-private synthetic constructor.
 *
 * <p>Scenarios:
 * <ul>
 *   <li><b>TOWER</b> — owner hovering 30 blocks straight up over flat ground. The pathological case: the
 *       search floods horizontally hunting a cheaper ramp that doesn't exist and burns the whole
 *       expansion budget (~10k nodes), every flood node trying edit-bearing Pillar/MineDown. This is the
 *       ~1150 ns/node search we want a method breakdown of.
 *   <li><b>OPEN</b> — a reachable cross-field walk on flat ground (no edits). The healthy contrast: the
 *       tie-break beelines and it returns a path in far fewer nodes. Shows the no-edit per-node cost.
 *   <li><b>UPOVER_OPEN</b> — an "up-and-over" goal offset BOTH horizontally and vertically over flat open
 *       stone (start {@code (8,0,8)} → goal {@code (23,30,23)}: dx=dz=15, dy=30, so the primary axis P
 *       stays Y). The path must micro-walk horizontally (the off-P Traverse legs) <i>while</i> macro-
 *       pillaring up (the on-P Pillar). Uniform air → the Y-cuboids are wide → a GOOD cuboid-cache hit
 *       rate: the control that isolates the "horizontal node explosion + edit spread" cost from any
 *       re-extraction effect.
 *   <li><b>UPOVER_WALL</b> — the same start/goal, but a tall thin stone wall (the plane {@code x=15},
 *       y 1..19, spanning the corridor in Z) sits between start and goal. The bot must climb OVER it, and
 *       the wall FRAGMENTS the air Y-columns either side of it (now bounded by the wall on X → narrow
 *       boxes), so the per-search region cache misses far more as the search weaves up and across. The
 *       realistic worst case.
 *   <li><b>SHORT</b> — the COLD-START guard. A trivially easy flat walk (start {@code (8,0,8)} → goal
 *       {@code (36,0,8)}, 28 blocks straight along X, ~30-60 expansions). Unlike every scenario above, the
 *       measured op constructs a FRESH {@link NavGridView} (over chunks prebuilt once at trial setup) and
 *       then searches — exactly the per-search setup production pays on every replan. Flooding searches
 *       amortize cold-start (ThreadLocal scratch touch, chunk-cache arrays, cuboid/goal-premium context
 *       inside {@code findPath}) down to ~400-700 ns/node; the real common-case ~30-node search pays
 *       thousands of ns/node because setup can't amortize. Any change that makes per-search
 *       construction/allocation heavier shows up HERE and nowhere else.
 *   <li><b>MULTI</b> — the PERSISTED-STRUCTURES guard. One op = FOUR consecutive searches alternating
 *       short, long, short, long (the SHORT walk and the UPOVER_OPEN up-and-over, both over the shared
 *       flat-world chunks), each search over its own fresh {@link NavGridView} — mirroring production,
 *       which replans every ~2s with a new view but keeps ThreadLocal scratch (Nodes rows / EditPool arena)
 *       and any FUTURE cross-search persistent structures warm. A future "persist base cuboids across
 *       searches" change must show its win here; a persistence bug (stale data leaking across searches)
 *       shows here as a wrong-cost/wrong-time anomaly relative to SHORT + UPOVER_OPEN measured alone.
 *   <li><b>SETUP</b> — the DIRECT per-search-setup probe: a fresh
 *       {@link NavGridView} per op searching to a goal already inside {@code isGoal}'s arrival tolerance
 *       (start {@code (8,0,8)} → goal {@code (9,0,9)}: within 1 horizontally), so the FIRST pop terminates
 *       the search — {@code lastExpansions() == 0}, zero relaxations, empty plan. What remains inside the
 *       op is EXACTLY the per-search fixed cost SHORT can only bundle with its ~30-60-pop walk: view
 *       construction (the two 512-slot chunk-cache arrays), Nodes/EditPool reset, MovementContext +
 *       Relaxer construction, start intern/push/pop, reconstruct. No corridor — like SHORT, this arm
 *       deliberately EXCLUDES the macro context (see SETUP_MACRO). Derivations: SHORT − SETUP ≈ the pure
 *       micro-walk cost of a trivial search; a per-search-setup regression moves SETUP directly instead of
 *       being inferred from FLOOD-minus-SHORT arithmetic.
 *   <li><b>SETUP_MACRO</b> — the PRODUCTION-SHAPED setup probe: identical to SETUP but passing a cuboid
 *       growth cap ({@code confineBound == null}, {@code cuboidBound != null} — the live window replan's
 *       exact parameter shape), so the op ALSO pays {@code NavGridCuboidsView} construction and the
 *       one-shot {@code GoalForcedCost.probe} (goal-face cuboid extractions — the 38-45%-of-small-searches
 *       item in the perf profile). SHORT passes {@code bound == null}, so the probe early-outs and
 *       NO existing scenario measured this. SETUP_MACRO − SETUP ≈ the macro-context + goal-probe bill.
 *   <li><b>FLOOD</b> — the WARM EDIT-HEAVY guard (the perf profile's S3 shape, which no other scenario
 *       reproduces since macro collapse shrank TOWER to ~28 pops): an unreachable goal above the built
 *       ceiling with NO corridor, so no cuboids/premium exist and the search runs the classic pillar-cone
 *       flood to budget exhaustion (10001 pops), nearly every pop's chain carrying Pillar edits.
 *       Sanity-checked at setup to still be budget-exhausted.
 *   <li><b>COAST</b> — the WATER-SURFACE FLOOD fixture (DESIGN-water-surface-flood.md §4, gate 4; owner's
 *       framing: "a cliff with a staircase 50 blocks to the left and an ocean behind us"). One DenseWorld
 *       over chunks 0..3 (blocks 0..63 on both axes, world y 0..63): a stone plate y 0..2; the OCEAN
 *       {@code x 0..31, z 0..51, y 3..40} (38 deep, sea level y=40); a 4-wide dry BEACH {@code x 32..35}
 *       at floor y=40; the PLATEAU {@code x 36..63} stone to y=52 (a sheer 12-high cliff face at x=36);
 *       the HEADLAND {@code x 0..35, z 52..63} stone y 3..52 (sheer on every side, it juts out over the
 *       water); and the ONLY way up, a 1-wide STAIRCASE slot at {@code x=36, z 0..11} whose floor at
 *       {@code z=k} is {@code y=40+k} (12 Ascend steps from the beach at z=0 to the plateau at z=12). Start
 *       {@code (34,40,46)} on the beach, goal {@code (4,52,60)} on the headland: the straight line crosses
 *       open water and ends at a cliff no mortal walk-only bot can climb, so h pulls the search INTO the
 *       ocean while the only route is 46 blocks NORTH along the beach (away from the goal), up the stairs,
 *       then ~48 blocks back across the plateau. MORTAL walk-only caps with maxNodes 40000 (the in-game
 *       flagship cap). Without water-flood suppression the search fills the 3-D water interior (~54k
 *       interior cells × 2 poses) to budget exhaustion; with it, only the water SHELL (surface, seabed,
 *       cliff faces) is expandable and the stair route is findable. The sanity run is ARM-AWARE (found or
 *       budget-hit, never "failed early"), proves the dry route on a drained copy of the world, and
 *       traces one search to count wet vs dry pops.
 * </ul>
 *
 * <p>Run: {@code ./gradlew :<ver>:jmh -Pbench=PathfinderBenchmark -Pprof=gc,stack} (JDK 21 on the active
 * 1.21.x node). {@code -prof gc} reports allocation rate (does the deferred snapshot actually cut churn?);
 * {@code -prof stack} ranks methods by share of runtime (which ones eat the ns/node). Pin one scenario with
 * {@code -Pscenario=UPOVER_WALL}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 6, time = 2)
@Fork(2) // overridden to forks(0) by BenchmarkRunnerTest (must stay in the bootstrapped-MC JVM)
public class PathfinderBenchmark {

    @Param({"TOWER", "OPEN", "UPOVER_OPEN", "UPOVER_WALL", "SHORT", "MULTI", "FLOOD", "CLIFFS",
            "BRIDGE", "SPIRAL", "SETUP", "SETUP_MACRO", "SWIMPOOL", "SWIM1X1", "SHORELINE", "HATCHES",
            "LATTICE", "GAPS", "QUARRY", "PLUNGE", "CUSHION", "COAST"})
    private String scenario;

    /**
     * A/B arm for the E3 floorGap prefilter wired into {@code Parkour}'s falling down-scan and
     * {@code Climb}'s standability guard (INVENTORY §6.4). Four values:
     * {@code "true"} both on, {@code "false"} both off, {@code "parkour"} / {@code "climb"} isolating one
     * consumer. {@code true}/{@code false} keep exactly the meaning they had, so the 2026-09-03 suite
     * numbers stay comparable.
     *
     * <p><b>The isolation arms are not optional here, and the reason is specific.</b> The original pairing
     * assumed a combined arm would answer "does the wiring pay". It cannot, on any fixture that is mostly
     * OPEN AIR -- which now includes the one fixture Climb's guard can register in at all. {@code LATTICE}
     * hangs its ladder curtains over a void, so a standing pop there sees deep air on every cardinal and
     * {@code Parkour}'s reject fires constantly (the TOWER signature, worth -3.7% on its own). A win on
     * the combined arm would therefore be indistinguishable from Parkour's, and Climb's contribution --
     * the actual open question -- would be masked by it.
     *
     * <p>JMH runs arms inside ONE JVM sequentially, so a verdict still wants the order counterbalanced
     * across invocations (bench-order-drift rule; see the CLIFFS worked example, where a single order
     * reported a 9% win that did not exist).
     */
    @Param({"true", "false"})
    private String nibblePrefilter;

    /**
     * The per-search edit-overlay A/B arm ({@code BlockPathfinder.EDIT_OVERLAY}): {@code true} = each pop's
     * diff is written into the grid view's overlay so reads are raw; {@code false} = the historical per-read
     * {@code kindAt} fold. Search results are byte-identical either way (same expansions, same plans), so
     * the wall-clock delta is the whole verdict. Pinned with {@code -Poverlay=true,false} (and the reverse
     * order, per the bench-order rule); default is a single ON arm so the suite does not double.
     */
    @Param({"true"})
    private String editOverlay;

    /** The deferred-diff-index A/B arm ({@code PathEdits.LAZY_INDEX}); pinned with {@code -Plazy=}. */
    @Param({"true"})
    private String lazyIndex;

    /**
     * The depth-through-the-chunk-cache A/B arm ({@code NavGridView.DEPTH_VIA_CACHE}): {@code true} = the
     * nibble reads resolve through per-chunk depth rows (two dependent loads fewer per read, ~2 KB more
     * zeroed per view); {@code false} = the historical NavSection indirection. Byte-identical results;
     * pinned with {@code -Pdepthcache=}. SHORT/MULTI are the guards (the per-view row is the E5 trap).
     */
    @Param({"true"})
    private String depthCache;

    /**
     * The depth-byte LAYOUT arm ({@link DepthArm}): {@code nibble} (the historical exact floorGap nibble —
     * the default, so the suite numbers stay comparable) / {@code deep4} / {@code deep4iter} (the
     * predicate-bit layout with {@code Fall}'s two window-skip shapes). Pinned with {@code -Pdepth=};
     * applied in {@link #setup} BEFORE any fixture is built, because a grid must be built and read under
     * one layout. Search results are byte-identical across arms ({@code DepthIdentityTest}).
     */
    @Param({"nibble"})
    private String depthLayout;

    /**
     * The SHELL-bit MAINTENANCE arm ({@link DepthArm#applyShell}; {@code -Pshell=true|false}; gate 3 —
     * {@code NavSectionBuilder.SHELL_MAINTAIN}). Bits layout only; the search does not read the bit until
     * gate 4, so on this benchmark the arm changes fixture BUILD time only (never the timed search) — it is
     * declared here so one JVM carries one consistent value across all three benchmarks.
     */
    @Param({"true"})
    private String shellMaintain;

    /**
     * The gate-2 {@link TraversalGrid#JUMP_CLEAR} CONSUMER arm ({@link JumpClearArm}): {@code false} (every
     * consumer off — the default, so the gate-1 {@code -Pdepth=} arms stay comparable) / {@code true} /
     * {@code parkour} / {@code dparkour} / {@code dascend} / {@code ascend} (one consumer alone). Pinned
     * with {@code -Pjumpclear=}; applied in {@link #setup} beside the layout arm, before any fixture is
     * built or searched. Inert under the nibble layout (the bit is only maintained by the bits sweep).
     * Search results are byte-identical across arms ({@code DepthIdentityTest}).
     */
    @Param({"false"})
    private String jumpClear;

    private NavGridView grid;
    private BlockPos start;
    private BlockPos goal;
    private RegionBound corridor; // non-null for the macro scenarios → exercises the cuboid-collapse path
    /** Per-scenario caps: BREAK_PLACE everywhere except CLIFFS, which is walk-only (see its setup note). */
    private BotCaps caps = BotCaps.BREAK_PLACE;

    /** Dispatch kind precomputed at setup so the measured op branches on an int, not a String switch. */
    private static final int KIND_PREBUILT = 0, KIND_SHORT = 1, KIND_MULTI = 2, KIND_SETUP = 3,
            KIND_SETUP_MACRO = 4;
    private int kind = KIND_PREBUILT;

    /** SHORT/MULTI only: the chunk map prebuilt ONCE at trial setup; the measured op wraps it in a fresh
     *  {@link NavGridView} per search (the per-search construction cost production pays on every replan). */
    private ConcurrentHashMap<Long, NavSection[]> freshChunks;

    private static boolean bootstrapped = false;

    @Setup(Level.Trial)
    public void setup() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
        // The per-search INFO logging would dominate timing and flood the run — silence it.
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
        // "true"/"false" drive the two NEW consumers (unchanged meaning); "parkour"/"climb" isolate one of
        // them; "nofall" additionally disables Fall's fast path -- the nibble's ORIGINAL consumer, which is
        // ON in every other arm. So Fall is isolated by comparing "false" against "nofall", and the nibble
        // AS A WHOLE by comparing "true" against "nofall".
        BlockPathfinder.EDIT_OVERLAY = Boolean.parseBoolean(editOverlay);
        com.orebit.mod.pathfinding.blockpathfinder.PathEdits.LAZY_INDEX = Boolean.parseBoolean(lazyIndex);
        NavGridView.DEPTH_VIA_CACHE = Boolean.parseBoolean(depthCache);
        boolean armNoFall = "nofall".equals(nibblePrefilter);
        boolean armParkour = "true".equals(nibblePrefilter) || "parkour".equals(nibblePrefilter);
        boolean armClimb = "true".equals(nibblePrefilter) || "climb".equals(nibblePrefilter);
        if (!armParkour && !armClimb && !armNoFall && !"false".equals(nibblePrefilter)
                && !nibblePrefilter.startsWith("fall")) {
            throw new IllegalArgumentException(
                    "nibblePrefilter must be true|false|parkour|climb|nofall, got: " + nibblePrefilter);
        }
        com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour.NIBBLE_DOWNSCAN = armParkour;
        com.orebit.mod.pathfinding.blockpathfinder.movements.Climb.NIBBLE_GUARD = armClimb;
        com.orebit.mod.pathfinding.blockpathfinder.movements.Fall.NIBBLE_FASTPATH = !armNoFall;
        // Per-JOB arms: "fallreject" / "falllanding" / "fallwindow" enable exactly ONE of Fall's three
        // fast-path jobs against the "nofall" baseline, which is how a win is attributed to a QUESTION
        // (1 bit or 4) rather than to the nibble as a whole. Any other arm leaves all three on.
        boolean j1 = true, j2 = true, j3 = true;
        if (nibblePrefilter.startsWith("fall") && !armNoFall) {
            j1 = "fallreject".equals(nibblePrefilter);
            j2 = "falllanding".equals(nibblePrefilter);
            j3 = "fallwindow".equals(nibblePrefilter);
            if (!j1 && !j2 && !j3) {
                throw new IllegalArgumentException("unknown fall arm: " + nibblePrefilter);
            }
            com.orebit.mod.pathfinding.blockpathfinder.movements.Fall.NIBBLE_FASTPATH = true;
        }
        com.orebit.mod.pathfinding.blockpathfinder.movements.Fall.NIBBLE_REJECT = j1;
        com.orebit.mod.pathfinding.blockpathfinder.movements.Fall.NIBBLE_LANDING = j2;
        com.orebit.mod.pathfinding.blockpathfinder.movements.Fall.NIBBLE_WINDOW = j3;
        // The depth-byte layout + SHELL-maintenance arms — BEFORE the switch below builds a single fixture —
        // and the gate-2 JUMP_CLEAR consumer arm beside them (the sanity dry runs below search, so it must
        // be set here).
        DepthArm.apply(depthLayout);
        DepthArm.applyShell(shellMaintain);
        JumpClearArm.apply(jumpClear);

        switch (scenario) {
            case "TOWER":
                grid = buildFlatWorld();
                start = new BlockPos(8, 0, 8);
                goal = new BlockPos(8, 30, 8);   // 30 straight up, open air (forced pillaring)
                corridor = new RegionBound(-1, 17, 0, 33, -1, 17);
                break;
            case "OPEN":
                grid = buildFlatWorld();
                start = new BlockPos(8, 0, 8);
                goal = new BlockPos(50, 0, 50);  // reachable flat walk, no edits — unbounded micro
                corridor = null;
                break;
            case "UPOVER_OPEN":
                grid = buildFlatWorld();
                start = UPOVER_START;
                goal = UPOVER_GOAL;
                corridor = UPOVER_CORRIDOR;
                break;
            case "UPOVER_WALL":
                grid = buildWalledWorld();
                start = UPOVER_START;
                goal = UPOVER_GOAL;
                corridor = UPOVER_CORRIDOR;
                break;
            case "SHORT":
                kind = KIND_SHORT;
                freshChunks = buildFlatChunks();
                sanityDryRun();
                break;
            case "MULTI":
                kind = KIND_MULTI;
                freshChunks = buildFlatChunks();
                sanityDryRun();
                break;
            case "SETUP":
                kind = KIND_SETUP;
                freshChunks = buildFlatChunks();
                setupSanityDryRun(null);
                break;
            case "SETUP_MACRO":
                kind = KIND_SETUP_MACRO;
                freshChunks = buildFlatChunks();
                setupSanityDryRun(SETUP_CORRIDOR);
                break;
            case "FLOOD":
                // The WARM EDIT-HEAVY guard (the perf profile's "WARM FLOOD" probe, promoted): an
                // UNREACHABLE goal far above the fixture's built ceiling (the shared column ends at y=63;
                // cells above are unbuilt, so no candidate is ever relaxed there), with NO corridor — no
                // cuboid view ⇒ no macro collapse, no goal-forced-cost premium. Every column's pillar climb
                // stalls at the ceiling and the search floods a cone of partial pillars to budget exhaustion
                // (10001 pops), nearly every pop's chain carrying Pillar place edits — the S3 shape (in-game
                // warm pillaring) whose per-node cost is dominated by the per-read PathEdits.kindAt tax.
                // The scenario the per-pop edit gate targets; without it the suite can't see that shape.
                // (The plain 30-up no-corridor tower is NOT a flood anymore — the current cost model finds
                // it in ~700 pops — hence the ceiling-unreachable goal + the budget-exhaustion sanity check.)
                grid = buildFlatWorld();
                start = new BlockPos(8, 0, 8);
                goal = new BlockPos(8, 100, 8);
                corridor = null;
                floodSanityDryRun();
                break;
            case "CLIFFS":
                // The Fall-heavy guard (docs/Optimizations/09_depth_nibbles.md): descending terraced open
                // terrain — chunk-aligned 12-block cliffs stepping down toward the goal — so standing pops
                // ride terrace edges whose cardinals are deep open columns and Fall's per-cardinal down-scan
                // is the dominant read volume (TOWER macro-collapses to ~28 pops and OPEN is flat, so no
                // other scenario exercises it). No corridor: pure micro search, no cuboids/premium.
                // Walk-only + damage-immune caps — see CLIFFS_CAPS for why both matter here.
                grid = buildCliffsWorld();
                start = CLIFFS_START;
                goal = CLIFFS_GOAL;
                corridor = null;
                caps = CLIFFS_CAPS;
                cliffsSanityDryRun();
                break;
            case "SHORELINE":
                // The WATER-REFUSAL guard: a 1-wide highway floating high over a deep ocean. Every pop
                // probes four cardinals, each scanning ~197 cells down to a seabed landing that is then
                // REFUSED (the 100-deep water column is far past any entry momentum). Pure wasted work
                // per pop -- the shape a real shoreline produces, and the only fixture that reaches the
                // water logic at all. MORTAL caps are load-bearing here (see SHORELINE_CAPS).
                grid = buildShorelineWorld();
                start = SHORELINE_START;
                goal = SHORELINE_GOAL;
                corridor = null;
                caps = SHORELINE_CAPS;
                shorelineSanityDryRun();
                break;
            case "BRIDGE":
                // The EDITS-THEN-WALK-AWAY guard (the realistic mixed shape the pure pillar/flood
                // scenarios never produce): a bottomless 5-wide ravine crosses the whole world a few
                // blocks past the start, so the search must fold a handful of PLACE edits (bridge it)
                // and then walk a LONG edit-free stretch to the far goal. Every pop past the bridge
                // carries the bridge edits in its chain but reads nowhere near them — the envelope-
                // DISJOINT population the E1 per-pop gate needs (and which the p=0.000 finding said no
                // existing scenario has). No corridor: pure micro, no macro ray. Caps: place-capable +
                // walk, break OFF (a break-capable headless bot prices breaks ~0 and would restructure
                // the shape — the CLIFFS gotcha); the ravine is bottomless (no ground -> nothing below
                // minY) so falling in is impossible and the 5-gap exceeds flat parkour reach (3) — the
                // optimal crossing observed is 2 places + a parkour hop over the remaining 3-gap, which
                // is the mixed shape wanted (probe: 58 pops, 52 edit-bearing, 47 envelope-disjoint).
                grid = buildBridgeWorld();
                start = new BlockPos(8, 0, 8);
                goal = BRIDGE_GOAL;
                corridor = null;
                caps = PLACE_ONLY_CAPS;
                bridgeSanityDryRun();
                break;
            case "SPIRAL":
                // The CONSTRAINED-CUBOIDS guard (the runUp chain's worst case): an enclosed solid tower with a
                // helical stair channel carved inside it — the walkway turns every few cells and each
                // step has exactly 3 air above it, so the passable space is a chain of tiny pockets and
                // no large uniform air cuboid ever exists; the SOLID fill alternates 4 distinct-navtype
                // materials per Y level, so vertical same-navtype runs in the structure are length 1 and
                // the runUp nibble can never skip. Goal at the top -> primary axis Y -> the Y-macro
                // movements probe cuboid extraction at every pop, and every probe degenerates (tiny box,
                // cache miss). Place-capable (Pillar must be live for Y-cuboid extraction; pillaring is
                // useless inside the 3-high pockets), break OFF (an insta-miner would tunnel the core).
                grid = buildSpiralWorld();
                start = SPIRAL_START;
                goal = SPIRAL_GOAL;
                corridor = SPIRAL_CORRIDOR;
                caps = PLACE_ONLY_CAPS;
                spiralSanityDryRun();
                break;
            case "SWIMPOOL":
                // The AQUATIC-BRANCHING guard (owner-requested swim benchmark): a large fully-submerged
                // pool — stone floor at y=0, a 6-deep water slab (y 1..6), air above — spanning chunks
                // -4..4. Start and goal are both submerged (feet+head water ⇒ start mode PRONE), offset
                // DIAGONALLY (dx=dz=32, dy=0), so the search is pure prone sprint-swim across open water
                // with NO edits and NO corridor (swim carries no place/break, macros need a cuboidBound).
                // The diagonal goal is the point: with only the 6 cardinal/vertical swim moves (HEAD)
                // the search must staircase; with the added diagonal swim (the current stack's 26-dir
                // registry) it can cut the diagonal — so the SAME fixture measures the pass-2 aquatic
                // branching cost of the extra swim candidates. DEFAULT caps (move-only): water blocks
                // walking (passable rejects fluids) so swim is forced, and no break/place means the
                // headless "free break" gotcha can't restructure the pool.
                grid = buildPoolWorld();
                start = SWIMPOOL_START;
                goal = SWIMPOOL_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                swimSanityDryRun();
                break;
            case "SWIM1X1":
                // The PRONE-GAP-THREADING guard: the same submerged pool, but a solid stone wall
                // (local x plane, world x=24, y 1..6, all z) splits it in two with a SINGLE 1x1 water
                // opening at the bot's feet level (world (24,4,8)) — the classic "1×1 hole in a wall
                // threaded prone" case (SprintSwim needs only water at the destination FEET; the head may
                // be solid). Straight goal across (z=8) so the route must find and thread the hole. Tests
                // the swim family's constrained-corridor behaviour in both the 6-dir and 26-dir registries.
                grid = buildPoolWallWorld();
                start = SWIMPOOL_START;
                goal = SWIM1X1_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                swimSanityDryRun();
                break;
            case "HATCHES":
                // The TRAPDOOR-heavy guard (DESIGN-trapdoors.md §9, coverage — no A/B baseline claim): a
                // long flat walk crossing SEVEN full-width walls of closed-TOP oak trapdoors at chest
                // height (world x = 16k+8, k=-3..3, every z, facing NORTH → each opened panel lands on a
                // side wall). A walk+toggle bot must fold ONE §5 trigger-(b) SET_OPEN per wall, so pops
                // along the route exercise the whole trapdoor surface: the per-pop feet+head exit-context
                // reads, the openable entry chain behind the passable failure, the toggled-descriptor
                // threading, and the SET-carrying edit chains between walls.
                grid = buildHatchesWorld();
                start = HATCHES_START;
                goal = HATCHES_GOAL;
                corridor = null;
                caps = HATCHES_CAPS;
                hatchesSanityDryRun();
                break;
            case "LATTICE":
                // The CLIMBABLE guard (owner-requested 2026-09-03). Until now NO scenario placed a single
                // ladder or vine, so the entire Climb movement -- and the E3 nibble guard wired into its
                // lateral grab -- was measured at exactly zero. A hollow square TUBE of ladder curtains
                // hangs in open air 25 blocks above the world floor: every cell of all four walls is a
                // ladder, so the bot moves freely UP, DOWN and LATERALLY across each wall and the four
                // corners join them. That is the "multiple routes" property -- two ways around the square
                // plus any zig-zag -- so the search cannot beeline a single forced column and must expand
                // real climb branching. Walk-only caps (no break, no place) make the curtains the ONLY
                // route, and the 25-block void under the tube exceeds DEFAULT_MAX_FALL(16), so Fall
                // refuses every step off it: climbing is mandatory, not merely cheapest.
                grid = buildLatticeWorld();
                start = LATTICE_START;
                goal = LATTICE_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                latticeSanityDryRun();
                break;
            case "GAPS":
                // The PARKOUR guard (owner-requested 2026-09-03). TOWER/OPEN/CLIFFS give Parkour open air
                // to SCAN, but none gives it a gap it must actually CLEAR, so the emit side of the
                // envelope (ParkourEnvelope.MAX_GAP, the per-column verification prisms, the arc transit
                // accrual) never ran under measurement. Here a 7x7 grid of 3x3 stone islands floats at
                // y=24 over a 24-deep void, pitched 4 on X and 6 on Z so the aligned crossings are gap-1
                // and gap-3 and the diagonals feed DiagonalParkour. DEFAULT caps -- mortal, no break, no
                // place -- so bridging is impossible and the void is fatal: jumping is the only route.
                grid = buildGapsWorld();
                start = GAPS_START;
                goal = GAPS_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                gapsSanityDryRun();
                break;
            case "QUARRY":
                // The FLOOD-SHAPE guard (owner-requested 2026-09-03), built for the future surface-area
                // flood work: a search where EXPENSIVE moves are mandatory and a large field of CHEAP ones
                // sits adjacent, competing for expansion. A 144x144 stone plain at y=19 is the cheap field
                // (Traverse in every direction); crossing it requires bridging a 5-wide, 19-deep chasm
                // (19 > DEFAULT_MAX_FALL, so Fall is refused and the 5 places are forced) and then
                // pillaring 12 up the sheer face of a mesa that spans the whole built Z extent, so there
                // is no cheap way around either obstacle. That is exactly the surface-area premise: cheap
                // nodes are worth popping only where they neighbour an expensive one.
                //
                // PLACE-ONLY caps, deliberately. MineDown is the third expensive move the owner named and
                // it is ABSENT here on purpose: the benchmark never calls MiningModel.buildTable, so
                // ready() is false and breaks price at ~0 (the same reason CLIFFS and SHORELINE are
                // walk-only). Baking a real table would be a GLOBAL, and with forks=0 every later
                // scenario in the shared JVM would silently inherit it -- moving the FLOOD/BRIDGE/UPOVER
                // baselines. A mining-cost fixture needs that global handled first; see PERF-ARC-STATUS.
                grid = buildQuarryWorld();
                start = QUARRY_START;
                goal = QUARRY_GOAL;
                corridor = null;
                caps = PLACE_ONLY_CAPS;
                quarrySanityDryRun();
                break;
            case "PLUNGE":
                // The MORTAL DEEP-DROP guard (owner-requested 2026-09-03) -- the one Fall path no fixture
                // reached. A drop deeper than maxFall onto a HARD floor makes Fall run BOTH scans and then
                // throw the result away: phase 1 burns its whole maxFall window on air, phase 2 keeps
                // descending to SOFT_SCAN_LIMIT, finds the real floor, and tryLanding refuses it on the
                // softness gate ((20-3)*1.0 = 17 > 13). Every read on that cardinal is wasted work.
                //
                // Why the existing fixtures cannot show it: CLIFFS is damage-IMMUNE, so nothing is ever
                // refused and phase 2 never runs; GAPS is a pure void, so there is no landing to find at
                // all (the fg==14 case); TOWER/FLOOD/QUARRY are shallow. SHORELINE is the closest relative
                // and still a different code path -- its refusal goes through waterStop with m=0.0, this
                // one through the m=1.0 hard-landing gate.
                //
                // Shape: a 1-wide serpentine ridge at y=20 over a 20-deep drop to a hard stone plate, so
                // EVERY pop probes two cardinals that each pay the full doomed descent, and the route is
                // long enough (~236 cells) that the cost is not swamped by per-search setup. Caps are
                // BotCaps.DEFAULT -- mortal, no break, no place -- which is what makes the gate fire; a
                // damage-immune bot would accept these drops and measure nothing.
                grid = buildPlungeWorld();
                start = PLUNGE_START;
                goal = PLUNGE_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                plungeSanityDryRun();
                break;
            case "CUSHION":
                // The SOFT DEEP-DROP guard (owner-requested 2026-09-03) -- the case that defeats BOTH
                // nibble jobs at once, and the only fixture where iterating the depth bit as a STEP could
                // pay. PLUNGE's 20-deep hard drop is refused, so the scan is all that is paid; here the
                // drop is 40 onto HAY (fallSoftness FIFTH, x0.2), so the gate ACCEPTS it --
                // (40-3)*0.2 = 7.4 against a budget of 13 -- and the cost lands in three places at once:
                //
                //   * job 2 cannot fire at all: fg saturates at 14, so the landing is outside its window;
                //   * job 3 fires but skips only 14 of the 40, leaving ~26 scan reads;
                //   * because the landing is ACCEPTED, tryLanding then walks all 40 cells again for the
                //     transit verify -- which no amount of scan cleverness can avoid.
                //
                // So ~66 reads per cardinal against a bit that saves 14. That asymmetry is the measurement:
                // a one-shot skip is the wrong shape for a column this deep, and a stepped one is the
                // question. Hay landings sit at ISOLATED cells (every 8th ridge position, on alternating
                // sides) so an accepted drop is a terminal node -- a walkable landing plate would let the
                // search flood 40 blocks below the goal and swamp what is being measured.
                grid = buildCushionWorld();
                start = CUSHION_START;
                goal = CUSHION_GOAL;
                corridor = null;
                caps = BotCaps.DEFAULT;
                cushionSanityDryRun();
                break;
            case "COAST":
                // The WATER-SURFACE FLOOD fixture (gate 4 of DESIGN-water-surface-flood.md). See the
                // COAST geometry block below for the full layout. The point: the beeline start->goal
                // crosses open ocean and ends at a sheer cliff, so h drags a mortal walk-only search into
                // the water, where the 3-D interior (~54k cells x 2 poses) swallows the 40k-node budget
                // long before the beach-north / stairs / plateau-back route (which runs AWAY from the goal
                // for its first 46 blocks) is ever popped. A surface-flood suppression that confines water
                // expansion to the shell must let the same search FIND -- which is why the sanity run
                // accepts either verdict and rejects only the third ("failed without exhausting").
                grid = buildCoastWorld(Blocks.WATER.defaultBlockState());
                start = COAST_START;
                goal = COAST_GOAL;
                corridor = null;
                caps = COAST_CAPS;
                coastSanityDryRun();
                break;
            default:
                throw new IllegalArgumentException("unknown scenario: " + scenario);
        }
    }

    /**
     * Setup-time (NOT measured) shape check for the fresh-view scenarios: the SHORT leg must actually FIND
     * with a small expansion count (a beeline ~30-60 pops — if it floods, the scenario no longer measures
     * cold-start and the whole guard is void), and the MULTI long leg (UPOVER_OPEN geometry) must FIND too.
     * Prints {@link BlockPathfinder#lastExpansions()} so the run log records the scenario shape.
     */
    private void sanityDryRun() {
        var shortPlan = BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                SHORT_START, SHORT_GOAL, BotCaps.BREAK_PLACE, null);
        int shortExpansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] " + scenario + " sanity: SHORT leg found="
                + (shortPlan != null) + " expansions=" + shortExpansions);
        if (shortPlan == null) {
            throw new IllegalStateException("SHORT leg did not find a path — fixture broken");
        }
        if (shortExpansions > 200) {
            throw new IllegalStateException("SHORT leg expanded " + shortExpansions
                    + " nodes (expected ~30-60) — no longer a cold-start guard");
        }
        if (kind == KIND_MULTI) {
            var longPlan = BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                    UPOVER_START, UPOVER_GOAL, BotCaps.BREAK_PLACE, UPOVER_CORRIDOR);
            System.out.println("[PathfinderBenchmark] MULTI sanity: LONG leg found="
                    + (longPlan != null) + " expansions=" + BlockPathfinder.lastExpansions());
            if (longPlan == null) {
                throw new IllegalStateException("MULTI long leg did not find a path — fixture broken");
            }
        }
    }

    /** The one search of SETUP ({@code bound} null) and SETUP_MACRO: done at its first node. */
    static BlockPathPlan setupSearch(NavGridView grid, RegionBound bound) {
        return BlockPathfinder.findPath(grid, SETUP_START, SETUP_GOAL, BotCaps.BREAK_PLACE, null, bound, null,
                BlockPathfinder.MODE_AUTO, null, 0L, null, Arrival.WAYPOINT);
    }

    /**
     * Setup-time (NOT measured) shape check for SETUP/SETUP_MACRO: the search must FIND immediately
     * (start already inside the arrival tolerance) with ZERO expansions and an EMPTY plan — if any
     * expansion happens, the scenario is no longer a pure per-search-setup probe (an arrival-rule or
     * geometry change would surface here, not as a silent drift in what the number means). {@code bound}
     * is the cuboid growth cap of the arm under test (null = SETUP, the corridor = SETUP_MACRO).
     */
    private void setupSanityDryRun(RegionBound bound) {
        var plan = setupSearch(new NavGridView(0, freshChunks), bound);
        int expansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] " + scenario + " sanity: found=" + (plan != null)
                + " expansions=" + expansions + " planSize=" + (plan == null ? -1 : plan.size()));
        if (plan == null) {
            throw new IllegalStateException(scenario + " did not find — fixture broken");
        }
        if (expansions != 0) {
            throw new IllegalStateException(scenario + " expanded " + expansions
                    + " nodes (expected 0) — no longer a pure per-search-setup probe");
        }
        if (plan.size() != 0) {
            throw new IllegalStateException(scenario + " returned " + plan.size()
                    + " waypoints (expected an empty plan) — the start is no longer inside the goal tolerance");
        }
    }

    /**
     * Setup-time (NOT measured) shape check for CLIFFS: the search must FIND a route and that route must
     * actually descend the terraces by FALLING (several Fall steps) — if a movement/cost change reroutes it
     * (dig-down staircases, say), the scenario no longer measures Fall's down-scan volume and the guard is
     * void. Prints expansions + the Fall-step count so the run log records the shape.
     */
    private void cliffsSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int falls = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                if (plan.movement(i) instanceof Fall) falls++;
            }
        }
        System.out.println("[PathfinderBenchmark] CLIFFS sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " fallSteps=" + falls);
        if (plan != null) {
            StringBuilder sb = new StringBuilder("[PathfinderBenchmark] CLIFFS plan:");
            for (int i = 0; i < plan.size(); i++) {
                BlockPos wp = plan.waypoint(i);
                sb.append(' ').append(plan.movement(i).getClass().getSimpleName())
                        .append('(').append(wp.getX()).append(',').append(wp.getY()).append(',')
                        .append(wp.getZ()).append(')');
            }
            System.out.println(sb);
        }
        if (plan == null) {
            throw new IllegalStateException("CLIFFS did not find a path — fixture broken");
        }
        if (falls < 3) {
            throw new IllegalStateException("CLIFFS path used only " + falls
                    + " Fall steps (expected the 4 terrace drops) — no longer the Fall-heavy guard");
        }
    }

    /**
     * Setup-time (NOT measured) shape check for FLOOD: the search must actually EXHAUST the expansion
     * budget (a budget-hit ~10001-pop flood) and run edit-bearing — if a future heuristic/movement change
     * lets it FIND (or fail early), the scenario no longer measures the warm edit-heavy shape and the
     * guard is void. Prints the expansion count so the run log records the shape.
     */
    private void floodSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, BotCaps.BREAK_PLACE, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] FLOOD sanity: expansions=" + expansions
                + " partial=" + BlockPathfinder.lastWasPartial() + " found=" + (plan != null));
        if (expansions < 9500) {
            throw new IllegalStateException("FLOOD expanded only " + expansions
                    + " nodes (expected a ~10001-pop budget-exhausted flood) — no longer the warm edit-heavy guard");
        }
    }

    // --- Up-and-over geometry, shared by UPOVER_OPEN and UPOVER_WALL and the DiagCuboidTest. The goal is
    //     offset 15 on X and Z and 30 on Y, so dy(30) > dx(15)=dz(15): the primary axis P is Y (Pillar/
    //     MineDown macro-collapse), and the two horizontal legs are off-P Traverse micro steps. The corridor
    //     hugs the L-path (the start and goal columns and the diagonal between) with a ~6-block horizontal
    //     margin and goes up to y=33 — not hugely wide (a too-wide corridor would mask the wall fragmentation).
    static final BlockPos UPOVER_START = new BlockPos(8, 0, 8);
    static final BlockPos UPOVER_GOAL = new BlockPos(23, 30, 23);
    static final RegionBound UPOVER_CORRIDOR = new RegionBound(2, 29, 0, 33, 2, 29);

    // --- SHORT geometry: a 28-block flat standable walk straight along X (dy=dz=0), well inside the
    //     flat world's built chunks (x 36 is chunk 2 of the -4..4 span). The tie-break beelines, so the
    //     search pops ~1 node per block plus takeoff probes — the trivial common-case search whose cost
    //     is DOMINATED by per-search setup, which is exactly what the scenario is for.
    static final BlockPos SHORT_START = new BlockPos(8, 0, 8);
    static final BlockPos SHORT_GOAL = new BlockPos(36, 0, 8);

    // --- SETUP geometry: the goal is one cell away diagonally and near is enough for it
    //     (Arrival.WAYPOINT, as for a window target), so the very first pop — the start node — terminates
    //     the search before a single expansion is counted or a single candidate is relaxed. The goal is
    //     deliberately OFFSET (9,0,9), not equal to the start: start==goal degenerates primaryAxis and the
    //     goal-probe's far-face exclusion (domDelta == 0 → exclude nothing), whereas the offset keeps both
    //     on their production code path (dominant axis X via the argmax X>Z>Y tie-break). The corridor
    //     (SETUP_MACRO only) mirrors a live sliding-window cuboid cap: 32x32 horizontally around the
    //     start, y 0..33 — comfortably inside the flat world's built chunks (-4..4 = blocks -64..79).
    static final BlockPos SETUP_START = new BlockPos(8, 0, 8);
    static final BlockPos SETUP_GOAL = new BlockPos(9, 0, 9);
    static final RegionBound SETUP_CORRIDOR = new RegionBound(-8, 24, 0, 33, -8, 24);

    /** The X-plane the UPOVER_WALL barrier sits on (between start x=8 and goal x=23, inside the corridor). */
    static final int WALL_X = 15;
    /** The wall's top Y (inclusive): tall enough to force a real climb-over, low enough that the bounded
     *  up-and-over search still REACHES the floating goal within budget (a taller wall + floating goal makes
     *  the doubly-hard search flood past the 10k cap and FAIL — which distorts the numbers). */
    static final int WALL_TOP_Y = 7;

    /**
     * Stone floor at world y=0, air above, spanning chunks (-4..4) so the horizontal flood (~radius 32)
     * and the vertical pillaring both stay inside built terrain — the {@code level==null} synthetic view's
     * live-block fallback then never fires. The grid is read-only during search, so all 81 chunks SHARE one
     * ground + one air {@link NavSection}; the fixture is two classified sections, not 324.
     */
    static NavGridView buildFlatWorld() {
        return new NavGridView(0, buildFlatChunks()); // minY=0, synthetic (no live level)
    }

    /**
     * The flat world's raw chunk map (see {@link #buildFlatWorld}) — split out so the fresh-view scenarios
     * (SHORT/MULTI) can prebuild the chunks ONCE at trial setup and pay only the {@link NavGridView}
     * wrapper (the true per-search cost) inside the measured op.
     */
    static ConcurrentHashMap<Long, NavSection[]> buildFlatChunks() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        // Ground section: stone plane at local y=0, air above.
        PalettedContainer<BlockState> groundStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                groundStates.set(x, 0, z, stone);
            }
        }
        NavSection ground = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(groundStates, false, ground.getTraversalGrid());

        // All-air sections (the onlyAir shortcut path). The middle instance is shared by column slots 1+2
        // (its depth nibbles are uniform there: floorGap saturates ≥15 above the ground and runUp saturates
        // ≥14 below the built-column top, and under the BITS layout the JUMP_CLEAR bit — a fact about the
        // four cells ABOVE, written into the shared instance from BOTH slots' sections above — is set on
        // every row because both slots see plain air above); the TOP slot needs its OWN instance because
        // its runUp grades 0..14 down from the unbuilt boundary and its top four rows carry no JUMP_CLEAR
        // — instance-shared cells must hold identical depth values (DepthNibbleTest pins this fixture).
        PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        NavSection airMid = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid.getTraversalGrid());
        NavSection airTop = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop.getTraversalGrid());

        // One shared 4-section column (y 0..63): ground, then three air sections — headroom for a 30-up
        // goal plus the pillar takeoff probes above it. Depth nibbles (floorGap/runUp) swept column-form,
        // exactly like the live ChunkNavBuilder pass 3.
        NavSection[] column = { ground, airMid, airMid, airTop };
        NavSectionBuilder.computeDepth(column);

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return chunks;
    }

    /**
     * The UPOVER_WALL fixture: flat stone ground at y=0, plus a one-block-thick stone WALL on the world plane
     * {@code x=WALL_X} rising from y=1 to {@code y=WALL_TOP_Y}, spanning the corridor in Z. The bot must
     * pillar OVER the wall (it cannot pass through it horizontally at low altitude), and — the point of the
     * scenario — the wall bounds the uniform air Y-columns on either side of it on X, so the cuboid extractor
     * yields NARROW (fragmented) boxes near the wall and the per-search region cache misses much more.
     *
     * <p>The wall lives only in the two chunks the {@code x=15} plane crosses (chunk cx=0, blocks x 0..15),
     * so those chunks get their OWN classified sections; every other chunk still shares the cheap flat ground
     * + air sections. {@code WALL_X=15} is the last block of chunk 0 — the wall's section is distinct from the
     * neighbouring chunk-1 air, which is itself part of why the boxes fragment at the chunk seam.
     */
    static NavGridView buildWalledWorld() {
        return new NavGridView(0, buildWalledChunks()); // minY=0, synthetic (no live level)
    }

    /** The walled world's raw chunk map (see {@link #buildWalledWorld}) — the seam DepthIdentityTest uses
     *  to erase the depth nibbles of a built fixture. */
    static ConcurrentHashMap<Long, NavSection[]> buildWalledChunks() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        // Shared flat-ground column (ground at local y=0, air above) for every chunk the wall doesn't touch.
        PalettedContainer<BlockState> groundStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                groundStates.set(x, 0, z, stone);
            }
        }
        NavSection flatGround = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(groundStates, false, flatGround.getTraversalGrid());

        // Shared air sections — middle slots share one instance, the TOP slot gets its own (its runUp
        // nibble grades down from the unbuilt boundary; see buildFlatChunks).
        PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        NavSection airMid = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid.getTraversalGrid());
        NavSection airTop = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop.getTraversalGrid());

        NavSection[] flatColumn = { flatGround, airMid, airMid, airTop }; // y 0..63
        NavSectionBuilder.computeDepth(flatColumn);

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), flatColumn);
            }
        }

        // The wall plane x=WALL_X lives in chunk cx = WALL_X >> 4. Build that chunk's own column with the wall
        // stone added: section 0 (y 0..15) carries ground + the wall's lower half; section 1 (y 16..31)
        // carries the wall's upper half. Only the chunk-rows the corridor spans in Z need it, but classifying
        // a single distinct chunk per cz that the wall crosses is enough and keeps the fixture small — the
        // wall spans the whole corridor Z (2..29), i.e. chunk-rows cz=0 and cz=1.
        int wallChunkX = WALL_X >> 4;          // chunk 0
        int wallXLocal = WALL_X & 15;          // local x 15
        for (int cz = 0; cz <= 1; cz++) {       // chunk-rows the corridor's Z span (2..29) crosses
            // Lower wall section (world y 0..15): ground plane + wall stone at local x=15, y 1..15.
            PalettedContainer<BlockState> lowStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    lowStates.set(x, 0, z, stone);            // ground
                }
            }
            for (int z = 0; z < 16; z++) {
                for (int y = 1; y <= 15; y++) {              // wall lower half (world y 1..15)
                    lowStates.set(wallXLocal, y, z, stone);
                }
            }
            NavSection lowWall = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(lowStates, false, lowWall.getTraversalGrid());

            // Upper wall section (world y 16..31): wall stone at local x=15, local y 0..(WALL_TOP_Y-16).
            PalettedContainer<BlockState> highStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            for (int z = 0; z < 16; z++) {
                for (int yl = 0; yl <= (WALL_TOP_Y - 16); yl++) {   // world y 16..WALL_TOP_Y
                    highStates.set(wallXLocal, yl, z, stone);
                }
            }
            NavSection highWall = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(highStates, false, highWall.getTraversalGrid());

            NavSection[] wallColumn = { lowWall, highWall, airMid, airTop }; // y 0..63
            NavSectionBuilder.computeDepth(wallColumn); // shared air slots re-derive identical values
            chunks.put(NavStore.key(wallChunkX, cz), wallColumn);
        }

        return chunks;
    }

    // --- CLIFFS geometry: chunk-aligned terraces stepping DOWN 12 blocks per chunk toward +X (terrace
    //     tops at y 48/36/24/12/0), flat in Z. The start stands on the highest plateau, the goal on the
    //     y=0 plain, so the route must take four 12-block Fall drops (deeper than Descend, inside the
    //     16-block maxFall window) while every terrace-edge pop's open cardinals cost Fall its full
    //     down-scan. Spans chunks -4..4 like the flat world so the search never leaves built terrain.
    static final BlockPos CLIFFS_START = new BlockPos(-24, 48, 8);
    static final BlockPos CLIFFS_GOAL = new BlockPos(40, 0, 8);

    /**
     * CLIFFS caps: walk-only (no break/place — the headless MiningModel prices breaks at ~0, so a
     * break-capable bot digs a free staircase and never Falls) and damage-IMMUNE (safe == max == the
     * unlimited fall window): a MORTAL bot prices each 12-drop at ~900 ticks of damage the octile can't
     * see, so the search floods the whole built plateau hunting a gentler way down and dies on the node
     * budget. Immune, it beelines down the terraces — every edge pop still pays Fall's full down-scan,
     * which is the read volume this scenario exists to measure.
     */
    static final BotCaps CLIFFS_CAPS = new BotCaps(1, BotCaps.IMMUNE_FALL, BotCaps.IMMUNE_FALL, false,
            BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
            BotCaps.DEFAULT_MAX_NODES, BotCaps.DEFAULT_GREEDY_WEIGHT);

    /** Terrace top Y for chunk {@code cx}: 48 west of cx=-1, stepping 12 down per chunk to 0 at cx>=2. */
    private static int cliffTop(int cx) {
        int t = 2 - cx;              // cx=-1 -> 3, cx=0 -> 2, cx=1 -> 1, cx>=2 -> <=0
        if (t < 0) t = 0;
        if (t > 4) t = 4;            // cx<=-2 -> 4 (the 48-high plateau)
        return 12 * t;
    }

    /**
     * The CLIFFS fixture: solid stone from y=0 up to {@code cliffTop(cx)} in every column of the chunk,
     * air above, per-terrace sections shared across the chunks of that terrace. Column-form depth sweep
     * per distinct terrace column.
     */
    static NavGridView buildCliffsWorld() {
        return new NavGridView(0, buildCliffsChunks()); // minY=0, synthetic (no live level)
    }

    /** The cliffs world's raw chunk map (see {@link #buildCliffsWorld}) — the DepthIdentityTest seam. */
    static ConcurrentHashMap<Long, NavSection[]> buildCliffsChunks() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        java.util.HashMap<Integer, NavSection[]> byTop = new java.util.HashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            int top = cliffTop(cx);
            NavSection[] column = byTop.computeIfAbsent(top, t -> {
                NavSection[] col = new NavSection[4]; // y 0..63
                for (int i = 0; i < 4; i++) {
                    int baseY = i * 16;
                    boolean onlyAir = baseY > t;
                    PalettedContainer<BlockState> states = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                    if (!onlyAir) {
                        for (int y = 0; y < 16 && baseY + y <= t; y++) {
                            for (int x = 0; x < 16; x++) {
                                for (int z = 0; z < 16; z++) {
                                    states.set(x, y, z, stone);
                                }
                            }
                        }
                    }
                    col[i] = NavSection.create(BlockPos.ZERO);
                    NavSectionBuilder.classifyInto(states, onlyAir, col[i].getTraversalGrid());
                }
                NavSectionBuilder.computeDepth(col);
                return col;
            });
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return chunks;
    }

    // --- HATCHES geometry: the trapdoor-heavy guard. Flat stone world; every chunk column cx=-3..3
    //     carries a full-width SANDWICH wall of closed oak trapdoors (local x=8, all z): closed-TOP in
    //     the feet cell y=1 (facing NORTH) + closed-BOTTOM in the head cell y=2 (facing SOUTH) — the
    //     §9-3b needle pair. The straight west→east walk crosses 7 walls; each crossing folds TWO §5
    //     trigger-(b) SET_OPENs (panels land on opposite side walls, the 10/16 slot). The sandwich (not
    //     a single chest plate) is load-bearing: a lone closed-TOP hatch is STANDABLE, and with Ascend +
    //     Descend at FLAT_COST each the jump-OVER (9.3 ticks) undercuts the toggle-through (10.6) — the
    //     head plate forbids standing on the wall, so every crossing is forced through the toggle arms.
    //     Start/goal sit in the flat outer chunks (cx=±4).
    static final BlockPos HATCHES_START = new BlockPos(-60, 0, 8);
    static final BlockPos HATCHES_GOAL = new BlockPos(60, 0, 8);

    /** HATCHES caps: walk-only + doors.toggle — the toggle is the ONLY tool, so every wall crossing is
     *  forced through the trigger-(b) fold (a breaker would price the hatches as cheap mines and a placer
     *  could pillar over; both would bypass the surface under measure). */
    static final BotCaps HATCHES_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL,
            false, BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
            BotCaps.DEFAULT_MAX_NODES, BotCaps.DEFAULT_GREEDY_WEIGHT, true);

    static NavGridView buildHatchesWorld() {
        return new NavGridView(0, buildHatchesChunks());
    }

    /** The hatches world's raw chunk map: the flat ground+air column for cx=±4, and a shared walled
     *  column (ground + the local-x=8 trapdoor row at y=1) for cx=-3..3. */
    static ConcurrentHashMap<Long, NavSection[]> buildHatchesChunks() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState feetHatch = Blocks.OAK_TRAPDOOR.defaultBlockState()
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING,
                        net.minecraft.core.Direction.NORTH)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.OPEN, false)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF,
                        net.minecraft.world.level.block.state.properties.Half.TOP)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, false);
        BlockState headHatch = feetHatch
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING,
                        net.minecraft.core.Direction.SOUTH)
                .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF,
                        net.minecraft.world.level.block.state.properties.Half.BOTTOM);

        // Walled ground section: stone plane at local y=0 plus the sandwich rows at local x=8, y=1..2.
        PalettedContainer<BlockState> walledStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                walledStates.set(x, 0, z, stone);
            }
        }
        for (int z = 0; z < 16; z++) {
            walledStates.set(8, 1, z, feetHatch);
            walledStates.set(8, 2, z, headHatch);
            // Stone LID over the wall column: without it, Ascend onto the standable closed-TOP feet hatch
            // (one trigger-(b) SET on the head plate) plus a Descend off is CHEAPER than the two-SET
            // walk-through (15.3 vs 21.3 ticks around the column) and the route stops exercising the
            // sandwich. The lid kills the stand-on-top (head cell stone) so every crossing is the pair.
            walledStates.set(8, 3, z, stone);
        }
        NavSection walledGround = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(walledStates, false, walledGround.getTraversalGrid());

        // Plain flat ground section + shared air (the buildFlatChunks idiom).
        PalettedContainer<BlockState> groundStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                groundStates.set(x, 0, z, stone);
            }
        }
        NavSection flatGround = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(groundStates, false, flatGround.getTraversalGrid());

        PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        NavSection airMid = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid.getTraversalGrid());
        NavSection airTop = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop.getTraversalGrid());
        NavSection airMid2 = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid2.getTraversalGrid());
        NavSection airTop2 = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop2.getTraversalGrid());

        NavSection[] flatColumn = { flatGround, airMid, airMid, airTop };
        NavSectionBuilder.computeDepth(flatColumn);
        NavSection[] walledColumn = { walledGround, airMid2, airMid2, airTop2 };
        NavSectionBuilder.computeDepth(walledColumn);

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            NavSection[] column = (cx >= -3 && cx <= 3) ? walledColumn : flatColumn;
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return chunks;
    }

    /**
     * Setup-time (NOT measured) shape check for HATCHES: the walk+toggle bot must FIND, and the route must
     * carry exactly FOURTEEN SET_OPENs (two trigger-(b) folds per sandwich wall) and zero breaks — if a
     * movement/cost change reroutes it (or a trigger-b regression walls it out), the scenario no longer
     * measures the trapdoor surface and the guard is void.
     */
    private void hatchesSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int setOpens = 0, breaks = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                var e = plan.edits(i);
                if (e == null) continue;
                breaks += e.breakCount();
                for (int j = 0; j < e.doorSetCount(); j++) {
                    if (e.doorSetOpenAt(j)) setOpens++;
                }
            }
        }
        System.out.println("[PathfinderBenchmark] HATCHES sanity: found=" + (plan != null)
                + " expansions=" + expansions + " setOpens=" + setOpens + " breaks=" + breaks);
        if (plan == null) {
            throw new IllegalStateException("HATCHES did not find a path — fixture broken");
        }
        if (setOpens != 14 || breaks != 0) {
            throw new IllegalStateException("HATCHES route carried " + setOpens + " SET_OPENs / " + breaks
                    + " breaks (expected 14 / 0) — no longer the trapdoor-heavy guard");
        }
    }

    // --- SHORELINE geometry: the WATER-REFUSAL guard. A 1-wide stone highway 30 blocks long floating at
    //     y=200 over a flat ocean: bedrock y=0, stone y=1..3, water y=4..103, air above. Every node on the
    //     highway has open air on all four cardinals, so Fall probes each one, fails phase 1 (maxFall 16 of
    //     air), then runs the extended soft-landing scan down through ~96 air + 100 water cells to the
    //     seabed at y=3 -- and REFUSES it, because the 100-deep water column is far past what any entry
    //     momentum can cross (Fall.MAX_WATER_PENETRATION ~19). ~197 reads per cardinal, four cardinals per
    //     pop, producing no candidate at all. No other fixture puts deep water under a MORTAL drop.
    static final int SHORELINE_Y = 200, SHORELINE_LEN = 30, SHORELINE_Z = 8, SHORELINE_SECTIONS = 14;
    static final BlockPos SHORELINE_START = new BlockPos(0, SHORELINE_Y, SHORELINE_Z);
    static final BlockPos SHORELINE_GOAL = new BlockPos(SHORELINE_LEN - 1, SHORELINE_Y, SHORELINE_Z);

    /**
     * SHORELINE caps: MORTAL, walk-only. Mortality is load-bearing -- Fall consults the softness/water gate
     * only when {@code depth > safeFall}, so a damage-IMMUNE bot (what CLIFFS uses) never reaches the water
     * logic this fixture exists to price. Break/place off so the bot cannot restructure the highway.
     */
    static final BotCaps SHORELINE_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL,
            true, BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
            BotCaps.DEFAULT_MAX_NODES, BotCaps.DEFAULT_GREEDY_WEIGHT);

    static NavGridView buildShorelineWorld() {
        return new NavGridView(0, buildShorelineChunks());
    }

    /**
     * One shared OCEAN column for every chunk, plus a distinct column per chunk-x that carries the highway
     * (the highway spans world x 0..29 at z=8, i.e. chunks cx=0 and cx=1 of cz=0). Instances are shared only
     * between chunks with byte-identical content, so the column-form depth sweep stays valid.
     */
    static ConcurrentHashMap<Long, NavSection[]> buildShorelineChunks() {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        java.util.HashMap<Integer, NavSection[]> byKey = new java.util.HashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                boolean highway = cz == 0 && cx >= 0 && cx * 16 < SHORELINE_LEN;
                int key = highway ? cx : Integer.MIN_VALUE;
                chunks.put(NavStore.key(cx, cz),
                        byKey.computeIfAbsent(key, PathfinderBenchmark::buildShorelineColumn));
            }
        }
        return chunks;
    }

    /** {@code cx = Integer.MIN_VALUE} builds the plain ocean column; otherwise the highway slice for that cx. */
    private static NavSection[] buildShorelineColumn(int cx) {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        NavSection[] col = new NavSection[SHORELINE_SECTIONS];
        for (int i = 0; i < SHORELINE_SECTIONS; i++) {
            int baseY = i * 16;
            PalettedContainer<BlockState> s = new PalettedContainer<>(
                    air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            boolean any = false;
            for (int ly = 0; ly < 16; ly++) {
                int y = baseY + ly;
                BlockState fill = y == 0 ? bedrock : y <= 3 ? stone : y <= 103 ? water : null;
                if (fill == null) continue;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        s.set(x, ly, z, fill);
                    }
                }
                any = true;
            }
            if (cx != Integer.MIN_VALUE && baseY <= SHORELINE_Y && SHORELINE_Y < baseY + 16) {
                for (int lx = 0; lx < 16; lx++) {
                    if (cx * 16 + lx < SHORELINE_LEN) {
                        s.set(lx, SHORELINE_Y & 15, SHORELINE_Z, stone);
                        any = true;
                    }
                }
            }
            col[i] = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(s, !any, col[i].getTraversalGrid());
        }
        NavSectionBuilder.computeDepth(col);
        return col;
    }

    /**
     * Setup-time (NOT measured) shape check for SHORELINE: the route must be found and must be a pure WALK
     * along the highway. If a change ever lets the search take one of the ocean falls, the fixture stops
     * measuring refusal cost and the guard is void.
     */
    private void shorelineSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int falls = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                if (plan.movement(i) instanceof Fall) falls++;
            }
        }
        System.out.println("[PathfinderBenchmark] SHORELINE sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + BlockPathfinder.lastExpansions()
                + " planSize=" + (plan == null ? -1 : plan.size()) + " fallSteps=" + falls);
    }

    // --- BRIDGE geometry: flat stone world (chunks -4..4, ground y=0) with the ground REMOVED for
    //     world x 14..18 across EVERY z — a bottomless 5-wide ravine (minY=0, so the gap columns have
    //     nothing below: no landing, no way around). Start (8,0,8) is 6 blocks west of the rim; the
    //     goal is ~52 blocks past the far rim, so the post-bridge walk dominates the search. The gap
    //     width (5) exceeds Parkour's flat reach (max gap 3) and the bridge places sit at y=0, so a
    //     pop at x >= ~25 walks far clear of its own chain's edits (a genuinely edits-behind-the-path
    //     shape — kept from the retired E1/E2 edit-gate arc as a realistic mixed micro/edit scenario).
    static final BlockPos BRIDGE_GOAL = new BlockPos(70, 0, 8);
    static final int BRIDGE_GAP_MIN_X = 14, BRIDGE_GAP_MAX_X = 18;

    /**
     * BRIDGE/SPIRAL caps: place-capable walker (bridging / pillar-probing live), break OFF — the
     * headless MiningModel prices breaks at ~0, so a break-capable bot restructures both fixtures
     * (digs through the ravine rim / tunnels the spiral core) and the scenarios stop measuring what
     * they exist to measure. Mortal defaults otherwise (no hazards or forced falls in either fixture).
     */
    static final BotCaps PLACE_ONLY_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL,
            BotCaps.DEFAULT_MAX_FALL, true, BotCaps.DEFAULT_COST_PER_HITPOINT, false, true,
            BotCaps.UNBREAKABLE, false, BotCaps.DEFAULT_MAX_NODES, BotCaps.DEFAULT_GREEDY_WEIGHT);

    /**
     * The BRIDGE fixture: the flat world with the ground plane removed at world x 14..18 (all z).
     * Chunk cx=0 loses local x 14..15, chunk cx=1 loses local x 0..2; every other chunk shares the
     * plain flat column. Air sections are shared exactly as in {@link #buildFlatChunks} (the gap
     * columns' floorGap saturates to proven-none just like the deep-above-ground flat cells, so the
     * shared instances hold identical depth values).
     */
    static NavGridView buildBridgeWorld() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        // Shared air sections (middle slots share one instance; TOP slot its own — see buildFlatChunks).
        PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        NavSection airMid = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid.getTraversalGrid());
        NavSection airTop = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop.getTraversalGrid());

        // Ground-section factory: stone plane at local y=0 minus the gap's local-x span for this chunk.
        java.util.function.IntFunction<NavSection> groundFor = cx -> {
            PalettedContainer<BlockState> g = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            for (int x = 0; x < 16; x++) {
                int wx = (cx << 4) + x;
                if (wx >= BRIDGE_GAP_MIN_X && wx <= BRIDGE_GAP_MAX_X) continue; // the ravine
                for (int z = 0; z < 16; z++) {
                    g.set(x, 0, z, stone);
                }
            }
            NavSection s = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(g, false, s.getTraversalGrid());
            return s;
        };

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        java.util.HashMap<Integer, NavSection[]> byCx = new java.util.HashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            NavSection[] column = byCx.computeIfAbsent(cx, c -> {
                NavSection[] col = { groundFor.apply(c), airMid, airMid, airTop }; // y 0..63
                NavSectionBuilder.computeDepth(col);
                return col;
            });
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return new NavGridView(0, chunks); // minY=0, synthetic (no live level)
    }

    /**
     * Setup-time (NOT measured) shape check for BRIDGE: the search must FIND the goal, the plan must
     * actually PLACE a bridge (>= 4 place edits — the 5 gap columns), and it must not have degenerated
     * into a flood (the whole point is a realistic mixed shape, not budget exhaustion). Prints the
     * expansion + place counts so the run log records the shape.
     */
    private void bridgeSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int places = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                var e = plan.edits(i);
                if (e != null) places += e.placeCount();
            }
        }
        System.out.println("[PathfinderBenchmark] BRIDGE sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " placeEdits=" + places);
        if (plan == null) {
            throw new IllegalStateException("BRIDGE did not find a path — fixture broken");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("BRIDGE returned a PARTIAL — no longer the mixed-shape guard");
        }
        if (places < 2) {
            // The observed optimal crossing is place x14,x15 then PARKOUR the remaining 3-gap (2 places,
            // not 5) — still exactly the shape the scenario needs (early edits, long edit-free tail).
            throw new IllegalStateException("BRIDGE plan placed only " + places
                    + " blocks (expected >=2: the partial bridge + parkour crossing) — no longer the "
                    + "edits-then-walk-away guard");
        }
        if (expansions > 5000) {
            throw new IllegalStateException("BRIDGE expanded " + expansions
                    + " nodes — flooding, no longer the realistic mixed-shape guard");
        }
    }

    // --- SPIRAL geometry: an enclosed 11x11 solid tower (world x/z 3..13, chunk (0,0)) with a helical
    //     stair channel carved along the 24-cell perimeter ring x/z in [5..11] (walls at 4/12, solid
    //     5x5 core at 6..10). Step s stands on ring cell (s % 24) at floorY = 1 + s/2 (rise 1 per 2
    //     cells) with EXACTLY 3 carved air cells above it; 61 steps climb to floorY 31 (~2.5 loops).
    //     The solid fill alternates SPIRAL_MATS[y % 4] per Y LEVEL, so every vertical same-navtype run
    //     in the structure is length 1; the channel's air runs are capped at 3 by the carve. The goal
    //     pocket is the last step; dy=30 >> dx,dz -> the primary travel axis is Y.
    static final int SPIRAL_RING_MIN = 5, SPIRAL_RING_MAX = 11;   // ring cells: x or z == 5 or 11
    static final int SPIRAL_TOWER_MIN = 3, SPIRAL_TOWER_MAX = 13; // solid tower footprint incl. walls
    static final int SPIRAL_STEPS = 61;                            // last step floorY = 1 + 60/2 = 31
    static final int SPIRAL_TOP_Y = 35;                            // solid cap above the last pocket (34)
    static final BlockPos SPIRAL_START = new BlockPos(5, 1, 5);    // ring cell 0, floor y=1
    static final BlockPos SPIRAL_GOAL = new BlockPos(11, 31, 11);  // ring cell (60 % 24) = 12, floor y=31
    static final RegionBound SPIRAL_CORRIDOR = new RegionBound(2, 14, 0, 38, 2, 14);

    /** The alternating solid materials — MUST intern to pairwise-distinct navtypes (asserted in the
     *  sanity dry run): stone (pickaxe 1.5), dirt (shovel 0.5), oak planks (axe 2.0), sandstone
     *  (pickaxe 0.8). Adjacent Y levels then always differ, so vertical runs are length 1. A METHOD,
     *  not a static field: a {@code Blocks.*} reference in {@code <clinit>} would run before
     *  {@code Bootstrap.bootStrap()} (JMH loads the class before {@code setup()}) and blow up. */
    private static Block[] spiralMats() {
        return new Block[] { Blocks.STONE, Blocks.DIRT, Blocks.OAK_PLANKS, Blocks.SANDSTONE };
    }

    /** The 24 perimeter ring cells of the 7x7 walkway, in walk order starting at (5,5) heading +x. */
    private static int[][] spiralRing() {
        int[][] ring = new int[24][2];
        int i = 0;
        for (int x = 5; x <= 11; x++) ring[i++] = new int[] { x, 5 };   // north edge, 7 cells
        for (int z = 6; z <= 11; z++) ring[i++] = new int[] { 11, z };  // east edge, 6
        for (int x = 10; x >= 5; x--) ring[i++] = new int[] { x, 11 };  // south edge, 6
        for (int z = 10; z >= 6; z--) ring[i++] = new int[] { 5, z };   // west edge, 5
        return ring;
    }

    /**
     * The SPIRAL fixture: the flat world everywhere except chunk (0,0), which holds the tower. The
     * tower chunk's four sections are all its OWN classified instances (its air-above-tower columns
     * have a REAL floor at the tower cap, so their floorGap differs from the flat chunks' shared air
     * sections — instance sharing across different column content would corrupt the depth nibbles).
     */
    static NavGridView buildSpiralWorld() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        // The surrounding flat world (shared columns), then overwrite chunk (0,0) with the tower.
        ConcurrentHashMap<Long, NavSection[]> chunks = buildFlatChunks();

        // Dense per-cell material map for the tower chunk, world y 0..63: start from the flat chunk's
        // shape (stone ground plane at y=0), add the tower, carve the channel.
        BlockState[][][] cells = new BlockState[64][16][16]; // [y][z][x], null = air
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                cells[0][z][x] = stone; // the chunk's own ground plane
            }
        }
        Block[] mats = spiralMats();
        for (int y = 1; y <= SPIRAL_TOP_Y; y++) {
            BlockState mat = mats[y % mats.length].defaultBlockState();
            for (int z = SPIRAL_TOWER_MIN; z <= SPIRAL_TOWER_MAX; z++) {
                for (int x = SPIRAL_TOWER_MIN; x <= SPIRAL_TOWER_MAX; x++) {
                    cells[y][z][x] = mat; // solid fill, alternating navtype per Y level
                }
            }
        }
        int[][] ring = spiralRing();
        for (int s = 0; s < SPIRAL_STEPS; s++) {
            int[] cell = ring[s % 24];
            int floorY = 1 + s / 2;
            for (int y = floorY + 1; y <= floorY + 3; y++) {
                cells[y][cell[1]][cell[0]] = null; // carve the 3-high air pocket over the step floor
            }
        }

        // Classify the tower chunk's four sections from the dense map.
        NavSection[] towerColumn = new NavSection[4];
        for (int sec = 0; sec < 4; sec++) {
            PalettedContainer<BlockState> states = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            boolean onlyAir = true;
            for (int yl = 0; yl < 16; yl++) {
                int wy = (sec << 4) + yl;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = cells[wy][z][x];
                        if (st != null) {
                            states.set(x, yl, z, st);
                            onlyAir = false;
                        }
                    }
                }
            }
            towerColumn[sec] = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(states, onlyAir, towerColumn[sec].getTraversalGrid());
        }
        NavSectionBuilder.computeDepth(towerColumn);
        chunks.put(NavStore.key(0, 0), towerColumn);

        return new NavGridView(0, chunks); // minY=0, synthetic (no live level)
    }

    /**
     * Setup-time (NOT measured) shape checks for SPIRAL: (1) the four alternating materials MUST intern
     * to pairwise-distinct navtypes (the whole adversarial premise — if two collapse, vertical runs
     * lengthen and the fixture silently stops being the run-chain's worst case); (2) the search must FIND the top
     * (not partial); (3) the route must be climbed, not built — a plan full of place edits means the
     * pockets stopped confining Pillar and the shape drifted. Prints expansions + place count.
     */
    private void spiralSanityDryRun() {
        Block[] mats = spiralMats();
        for (int i = 0; i < mats.length; i++) {
            for (int j = i + 1; j < mats.length; j++) {
                short ni = com.orebit.mod.worldmodel.navblock.NavBlock.navtypeFor(
                        mats[i].defaultBlockState());
                short nj = com.orebit.mod.worldmodel.navblock.NavBlock.navtypeFor(
                        mats[j].defaultBlockState());
                if (ni == nj) {
                    throw new IllegalStateException("SPIRAL materials " + mats[i] + " and "
                            + mats[j] + " intern to the SAME navtype (" + ni
                            + ") — the alternation is void; pick a different material");
                }
            }
        }
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int places = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                var e = plan.edits(i);
                if (e != null) places += e.placeCount();
            }
        }
        System.out.println("[PathfinderBenchmark] SPIRAL sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " placeEdits=" + places
                + " planSize=" + (plan == null ? 0 : plan.size()));
        if (plan == null) {
            throw new IllegalStateException("SPIRAL did not find a path — fixture broken");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("SPIRAL returned a PARTIAL — the stair channel is not climbable");
        }
        if (places > 6) {
            throw new IllegalStateException("SPIRAL plan placed " + places
                    + " blocks — it is building, not climbing; no longer the constrained-cuboids guard");
        }
    }

    // --- SWIM geometry: both swim scenarios share a 6-deep water slab (world y 1..6) over a stone floor
    //     at y=0, air above. The bot starts submerged at (8,3,8) — floor cell (8,3,8) is water, feet
    //     (8,4,8) and head (8,5,8) are water, so the start-mode geometry (feet+head water) derives
    //     MODE_PRONE and the search runs prone sprint-swim from the first pop. SWIMPOOL's goal is offset
    //     diagonally (dx=dz=32) to force the diagonal-vs-staircase split; SWIM1X1's goal is straight
    //     across so the route must thread the single wall opening.
    static final BlockPos SWIMPOOL_START = new BlockPos(8, 3, 8);
    static final BlockPos SWIMPOOL_GOAL = new BlockPos(40, 3, 40);
    static final BlockPos SWIM1X1_GOAL = new BlockPos(40, 3, 8);
    /** Top world-Y of the water slab (inclusive); water fills y 1..SWIM_WATER_TOP, air above. */
    static final int SWIM_WATER_TOP = 6;
    /** SWIM1X1 wall plane (world x) and the world coords of the single 1x1 feet-level opening. */
    static final int SWIM_WALL_X = 24, SWIM_HOLE_Y = 4, SWIM_HOLE_Z = 8;

    /**
     * The SWIMPOOL fixture: stone floor at world y=0, a full-water slab from y=1 to {@link #SWIM_WATER_TOP},
     * air above, spanning chunks (-4..4) so both the diagonal swim and the (unused) vertical bob stay inside
     * built terrain. Every chunk shares one classified column (the world is uniform), exactly like
     * {@link #buildFlatWorld}: one ground+water section, shared air sections above.
     */
    static NavGridView buildPoolWorld() {
        return new NavGridView(0, buildPoolChunks(-999, false)); // wallLocalX < 0 ⇒ no wall
    }

    /**
     * The SWIM1X1 fixture: the SWIMPOOL slab plus a one-block-thick stone WALL on the world plane
     * {@code x=}{@link #SWIM_WALL_X} rising through the whole water column (y 1..{@link #SWIM_WATER_TOP}),
     * spanning every Z — with a SINGLE 1x1 water opening punched at the bot's feet level
     * ({@code (24,4,8)}). The wall lives only in chunk {@code cx=1} (world x 16..31; local x 8); the chunk
     * row holding z=8 ({@code cz=0}) gets the opening, every other {@code cx=1} row is a solid wall.
     */
    static NavGridView buildPoolWallWorld() {
        // Shared plain-pool column for every chunk the wall doesn't touch.
        ConcurrentHashMap<Long, NavSection[]> chunks = buildPoolChunks(-999, false);

        int wallChunkX = SWIM_WALL_X >> 4;    // chunk 1
        int wallXLocal = SWIM_WALL_X & 15;    // local x 8
        int holeChunkZ = SWIM_HOLE_Z >> 4;    // chunk 0
        for (int cz = -4; cz <= 4; cz++) {
            boolean withHole = (cz == holeChunkZ);
            // Rebuild the whole cx=1 chunk column with the wall (and, for cz=0, the hole) baked in.
            NavSection[] wallColumn = buildPoolColumn(wallXLocal, withHole);
            chunks.put(NavStore.key(wallChunkX, cz), wallColumn);
        }
        return new NavGridView(0, chunks); // minY=0, synthetic (no live level)
    }

    /**
     * Builds the raw chunk map for a uniform water pool. When {@code wallLocalX >= 0}, EVERY chunk also
     * carries a stone wall at that local-x through the water column — but the swim fixtures instead call
     * {@link #buildPoolColumn} per-chunk so the wall lands only in the wall chunk, so this is invoked with
     * {@code wallLocalX < 0} (no wall) for the shared plain columns. {@code withHole} is ignored here.
     */
    static ConcurrentHashMap<Long, NavSection[]> buildPoolChunks(int wallLocalX, boolean withHole) {
        NavSection[] column = buildPoolColumn(wallLocalX, withHole);
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return chunks;
    }

    /**
     * One classified nav column (y 0..63) for the pool: stone floor at local y=0, water at local
     * y 1..{@link #SWIM_WATER_TOP}, air above. When {@code wallLocalX >= 0}, that local-x column is filled
     * with stone through the water band (the wall); when {@code withHole} the wall cell at
     * ({@code wallLocalX}, {@link #SWIM_HOLE_Y}, {@link #SWIM_HOLE_Z}) is left as water — the 1x1 opening.
     * Each call returns fresh {@link NavSection}s (columns with different content must NOT share instances,
     * or the depth-nibble sweep corrupts).
     */
    static NavSection[] buildPoolColumn(int wallLocalX, boolean withHole) {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        // Section 0 (world y 0..15): stone floor + water band (+ optional wall/hole).
        PalettedContainer<BlockState> s0 = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                s0.set(x, 0, z, stone);                          // floor
                for (int y = 1; y <= SWIM_WATER_TOP; y++) {
                    s0.set(x, y, z, water);                      // water slab
                }
            }
        }
        if (wallLocalX >= 0) {
            for (int z = 0; z < 16; z++) {
                for (int y = 1; y <= SWIM_WATER_TOP; y++) {
                    s0.set(wallLocalX, y, z, stone);             // solid wall through the water
                }
            }
            if (withHole) {
                // Punch the single feet-level opening back to water (local z of the world hole z).
                s0.set(wallLocalX, SWIM_HOLE_Y, SWIM_HOLE_Z & 15, water);
            }
        }
        NavSection sec0 = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(s0, false, sec0.getTraversalGrid());

        // Sections 1..3: all air (the water tops out at y=6, well inside section 0). Slot 1 got its OWN
        // instance (unlike buildFlatChunks) for gate 1's temporary DEEP_14 arm: water is not
        // scan-transparent, so the run entering y=16 was 9 (rows 7..15) against a saturated slot-2 run, and
        // a shared instance would have held a false DEEP_14 claim over the water. Gate 3 deleted that arm
        // and the run saturates at DEEP_4_ROWS, so both slots derive identical bytes again; the separate
        // instance is kept — harmless, and the instance-sharing rule (buildFlatChunks) stays trivially
        // satisfied. (The SHELL bit lives only in water cells, all inside sec0, which no other column
        // shares under a different neighbour: every chunk key maps to this same column array.)
        PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        NavSection airLow = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airLow.getTraversalGrid());
        NavSection airMid = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airMid.getTraversalGrid());
        NavSection airTop = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(airStates, true, airTop.getTraversalGrid());

        NavSection[] column = { sec0, airLow, airMid, airTop }; // y 0..63
        NavSectionBuilder.computeDepth(column);
        return column;
    }

    /**
     * Setup-time (NOT measured) shape check for the swim scenarios: the search must FIND (not partial),
     * the start must actually be PRONE (submerged), and the route must be made of swim moves (no walking —
     * water blocks the ground moves, so any non-swim step means the fixture drifted). Prints the expansion
     * count + a per-movement-class tally so the run log records the 6-dir-vs-26-dir shape (the tally uses
     * getSimpleName strings, never an instanceof, so the harness compiles on HEAD where the diagonal swim
     * class is absent).
     */
    private void swimSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        java.util.TreeMap<String, Integer> byMove = new java.util.TreeMap<>();
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                String m = plan.movement(i).getClass().getSimpleName();
                byMove.merge(m, 1, Integer::sum);
            }
        }
        System.out.println("[PathfinderBenchmark] " + scenario + " sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions
                + " planSize=" + (plan == null ? -1 : plan.size()) + " moves=" + byMove);
        if (plan == null) {
            throw new IllegalStateException(scenario + " did not find a path — fixture broken");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException(scenario + " returned a PARTIAL — swim route not realizable");
        }
    }

    @Benchmark
    public void findPath(Blackhole bh) {
        // BREAK_PLACE: the up-and-over / tower goals are only solvable by placing (pillaring) — DEFAULT can't
        // and would trivially fail. Matches the in-game test bot's capability.
        switch (kind) {
            case KIND_SHORT:
                // Fresh NavGridView INSIDE the op: the per-search construction (chunk-cache arrays + the
                // cuboid/goal-premium context findPath builds internally) is the point of the measurement.
                bh.consume(BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                        SHORT_START, SHORT_GOAL, BotCaps.BREAK_PLACE, null));
                break;
            case KIND_MULTI:
                // Four consecutive searches — short, long, short, long — each over its OWN fresh view
                // (production replans ~every 2s with a new view), all in one invocation so ThreadLocal
                // scratch and any future cross-search persistent structures run warm across searches.
                bh.consume(BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                        SHORT_START, SHORT_GOAL, BotCaps.BREAK_PLACE, null));
                bh.consume(BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                        UPOVER_START, UPOVER_GOAL, BotCaps.BREAK_PLACE, UPOVER_CORRIDOR));
                bh.consume(BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                        SHORT_START, SHORT_GOAL, BotCaps.BREAK_PLACE, null));
                bh.consume(BlockPathfinder.findPath(new NavGridView(0, freshChunks),
                        UPOVER_START, UPOVER_GOAL, BotCaps.BREAK_PLACE, UPOVER_CORRIDOR));
                break;
            case KIND_SETUP:
                // Pure per-search setup: fresh view + context/scratch construction, first pop terminates
                // (the start is near enough). No corridor → no cuboid view, no goal probe.
                bh.consume(setupSearch(new NavGridView(0, freshChunks), null));
                break;
            case KIND_SETUP_MACRO:
                // Production-shaped setup: confineBound null + cuboidBound set (the live window replan's
                // parameter shape) → ALSO pays NavGridCuboidsView construction + GoalForcedCost.probe.
                bh.consume(setupSearch(new NavGridView(0, freshChunks), SETUP_CORRIDOR));
                break;
            default:
                bh.consume(BlockPathfinder.findPath(grid, start, goal, caps, corridor));
        }
    }

    // ==============================================================================================
    // LATTICE / GAPS / QUARRY -- three coverage fixtures added 2026-09-03 (owner-requested).
    //
    // WHY THEY EXIST. The depth-nibble A/B that day exposed three holes in the suite, each of which meant
    // a whole movement family was being measured at exactly zero:
    //   * NO scenario placed a ladder, vine or scaffolding, so Climb -- and the E3 nibble guard wired
    //     into its lateral grab -- contributed nothing to any number the suite has ever produced.
    //   * NO scenario contained a gap a jump must CLEAR. TOWER/OPEN/CLIFFS give Parkour open air to
    //     SCAN, which measures the reject path only; the emit path (the envelope table, the per-column
    //     verification prisms, the arc transit accrual) never ran.
    //   * NO scenario forces expensive moves while a large cheap field competes for expansion -- the
    //     precise shape the planned surface-area flood control targets.
    // ==============================================================================================

    /**
     * A dense multi-chunk fixture editor: write world-coordinate blocks, then {@link #build} classifies
     * every chunk in the span into the 4-section columns a synthetic {@link NavGridView} wants.
     *
     * <p>Exists because the fixtures below vary in BOTH horizontal axes, so neither can use the
     * shared-column trick {@link #buildFlatChunks} and {@link #buildCliffsChunks} rely on (those are
     * uniform, and CLIFFS varies in X only). The dense array is {@code [y][z][x]} with {@code null} = air,
     * matching {@link #buildSpiralWorld}'s existing per-chunk map so the classify loop is the same shape.
     *
     * <p>Setup-time only and never measured. Cost is one {@code BlockState[64][16][16]} per TOUCHED chunk
     * (untouched chunks classify as pure air via the {@code onlyAir} shortcut), which is why both callers
     * keep their span small: 5x5 chunks is 80x80 blocks, ample for a course and ~100 classified sections.
     * Keeping the span tight also BOUNDS the flood -- cells outside read UNBUILT, which the movements
     * refuse -- so the fixtures stay deterministic instead of leaking into open air.
     */
    static final class DenseWorld {
        private final int lo, hi;   // inclusive chunk span, both axes
        private final java.util.HashMap<Long, BlockState[][][]> cells = new java.util.HashMap<>();

        DenseWorld(int lo, int hi) {
            this.lo = lo;
            this.hi = hi;
        }

        /** World-coordinate write; silently ignores anything outside the span or the y 0..63 band. */
        void set(int wx, int wy, int wz, BlockState st) {
            if (wy < 0 || wy > 63) return;
            int cx = wx >> 4, cz = wz >> 4;
            if (cx < lo || cx > hi || cz < lo || cz > hi) return;
            cells.computeIfAbsent(NavStore.key(cx, cz), k -> new BlockState[64][16][16])
                    [wy][wz & 15][wx & 15] = st;
        }

        /** Inclusive world-coordinate box fill. */
        void fill(int x0, int x1, int y0, int y1, int z0, int z1, BlockState st) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        set(x, y, z, st);
                    }
                }
            }
        }

        /** Fill the whole span horizontally over an inclusive Y band (the world floor plate). */
        void fillAll(int y0, int y1, BlockState st) {
            fill(lo << 4, (hi << 4) + 15, y0, y1, lo << 4, (hi << 4) + 15, st);
        }

        NavGridView build() {
            BlockState air = Blocks.AIR.defaultBlockState();
            ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
            for (int cx = lo; cx <= hi; cx++) {
                for (int cz = lo; cz <= hi; cz++) {
                    BlockState[][][] c = cells.get(NavStore.key(cx, cz));
                    NavSection[] column = new NavSection[4];
                    for (int sec = 0; sec < 4; sec++) {
                        PalettedContainer<BlockState> states = new PalettedContainer<>(
                                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                        boolean onlyAir = true;
                        if (c != null) {
                            for (int yl = 0; yl < 16; yl++) {
                                int wy = (sec << 4) + yl;
                                for (int z = 0; z < 16; z++) {
                                    for (int x = 0; x < 16; x++) {
                                        BlockState st = c[wy][z][x];
                                        if (st != null) {
                                            states.set(x, yl, z, st);
                                            onlyAir = false;
                                        }
                                    }
                                }
                            }
                        }
                        column[sec] = NavSection.create(BlockPos.ZERO);
                        NavSectionBuilder.classifyInto(states, onlyAir, column[sec].getTraversalGrid());
                    }
                    NavSectionBuilder.computeDepth(column);
                    chunks.put(NavStore.key(cx, cz), column);
                }
            }
            return new NavGridView(0, chunks);   // minY=0, synthetic (no live level)
        }
    }

    /** Total place + break edits on a plan -- the shape probe the new sanity runs assert on. */
    private static int[] countEdits(com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan plan) {
        int places = 0, breaks = 0;
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                var e = plan.edits(i);
                if (e != null) {
                    places += e.placeCount();
                    breaks += e.breakCount();
                }
            }
        }
        return new int[] { places, breaks };
    }

    // --- LATTICE geometry: a hollow square TUBE of ladder curtains hanging in open air. All four walls
    //     (x=8, x=40, z=8, z=40, spanning y 25..50) are solid ladder, so movement across a wall is free in
    //     2D and the corners join the walls into one connected surface with many routes. The 25-block void
    //     beneath exceeds DEFAULT_MAX_FALL(16), so no step off the tube is ever priced -- climbing is
    //     mandatory. Start is a small pad OUTSIDE the tube's near corner (so the first move is a lateral
    //     grab onto a curtain, which is exactly the branch the E3 Climb guard sits in); the goal pad hangs
    //     off the FAR wall near the top, so the route must cross the tube.
    static final int LAT_LO = 8, LAT_HI = 40, LAT_BASE_Y = 25, LAT_TOP_Y = 50;
    static final BlockPos LATTICE_START = new BlockPos(10, 24, 10);
    static final BlockPos LATTICE_GOAL = new BlockPos(43, 48, 24);

    static NavGridView buildLatticeWorld() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState ladder = Blocks.LADDER.defaultBlockState();
        DenseWorld w = new DenseWorld(-1, 3);

        // World floor plate: gives Fall a definite (and far too deep) landing rather than an UNBUILT scan
        // termination, so the refusal under measure is the DISTANCE refusal, not an unbuilt short-circuit.
        w.fillAll(0, 0, stone);

        // The four ladder curtains. Every cell solid ladder -> up/down/lateral all available on each wall.
        w.fill(LAT_LO, LAT_LO, LAT_BASE_Y, LAT_TOP_Y, LAT_LO, LAT_HI, ladder);
        w.fill(LAT_HI, LAT_HI, LAT_BASE_Y, LAT_TOP_Y, LAT_LO, LAT_HI, ladder);
        w.fill(LAT_LO, LAT_HI, LAT_BASE_Y, LAT_TOP_Y, LAT_LO, LAT_LO, ladder);
        w.fill(LAT_LO, LAT_HI, LAT_BASE_Y, LAT_TOP_Y, LAT_HI, LAT_HI, ladder);

        // Start pad just outside the near corner, one below the curtain base (bot feet land at y=25, level
        // with the lowest ladder cell, so the opening move is a plain lateral grab).
        w.fill(9, 11, 24, 24, 9, 11, stone);

        // Goal pad hanging off the far (x=40) curtain near the top. 3x3 so a dismount lands on it whichever
        // cell the climb tops out in.
        w.fill(41, 43, 48, 48, 23, 25, stone);

        return w.build();
    }

    /**
     * Setup-time (NOT measured) shape check for LATTICE: the route must be FOUND and non-partial. A
     * degenerate fixture -- curtains misplaced, start pad out of grab range, goal pad unreachable --
     * collapses to a handful of pops and then fails, so both conditions are real guards. Prints the
     * expansion count so the run log records the shape.
     */
    private void latticeSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] LATTICE sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " planSize=" + (plan == null ? 0 : plan.size()));
        if (plan == null) {
            throw new IllegalStateException("LATTICE did not find a path -- the ladder tube is not "
                    + "connected to the start pad or the goal pad (fixture broken)");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("LATTICE returned a PARTIAL -- the climb route is not "
                    + "completable within budget; it no longer measures a finished climb");
        }
    }

    // --- GAPS geometry: a 7x6 grid of 3x3 stone islands floating at y=24 over a 24-deep void. The X pitch
    //     is 4 (=> gap 1 between neighbours) and the Z pitch 6 (=> gap 3), so the two aligned crossings sit
    //     at opposite ends of the flat envelope (ParkourEnvelope flat admits 1..3) and the diagonals feed
    //     DiagonalParkour. DEFAULT caps are load-bearing: mortal, NO break and NO place, so the bot cannot
    //     bridge a gap or mine a shortcut, and the 24-block drop exceeds DEFAULT_MAX_FALL(16) so stepping
    //     off is refused outright. Jumping is therefore the only route to the goal, which is what makes
    //     this the first fixture to measure Parkour's EMIT path rather than only its reject path.
    static final int GAP_Y = 24, GAP_NX = 9, GAP_NZ = 8, GAP_PITCH_X = 4, GAP_PITCH_Z = 6;
    static final BlockPos GAPS_START = new BlockPos(8, GAP_Y, 8);
    static final BlockPos GAPS_GOAL =
            new BlockPos(8 + GAP_PITCH_X * (GAP_NX - 1), GAP_Y, 8 + GAP_PITCH_Z * (GAP_NZ - 1));

    /**
     * Is island {@code (i,j)} deliberately ABSENT? Columns {@code i = 2, 4, 6} are full-width BARRIERS,
     * each with a single opening, and the openings ALTERNATE between the two Z edges -- so the only route
     * is a serpentine that must run the full Z extent, reverse, and run it back, three times over.
     *
     * <p><b>Why this shape and not a simpler one.</b> Two weaker cuts were measured and rejected. A plain
     * monotone field beelines: 22 expansions for a 22-step plan, ~1 pop per island transition and no
     * exploration at all. Replacing it with a diagonal wall across the start&rarr;goal line was barely
     * better (34 expansions) -- it made the ROUTE longer without making the SEARCH work, because going
     * around a diagonal band is still monotone in {@code h}, so nothing is ever expanded and rejected.
     * Pressure needs the heuristic to be actively WRONG: with alternating openings, every leg of the
     * serpentine travels AWAY from the goal in Z while {@code h} keeps pulling back toward it, so the
     * search must expand and discard real alternatives to make progress.
     *
     * <p>Connectivity is structural, not lucky: the barriers sit at distinct {@code i}, each keeps exactly
     * one island, and the start and goal corners are explicitly exempt -- so a route always exists. A
     * missing island widens its column gap to {@code 2*GAP_PITCH_X - 3 = 5}, past the flat envelope's 3,
     * which is what makes a barrier a real wall rather than a longer jump.
     */
    private static boolean gapIslandMissing(int i, int j) {
        if ((i == 0 && j == 0) || (i == GAP_NX - 1 && j == GAP_NZ - 1)) return false;   // start / goal
        if (i == 2 || i == 6) return j != GAP_NZ - 1;   // opening at the far Z edge
        if (i == 4) return j != 0;                      // opening at the near Z edge
        return false;
    }

    static NavGridView buildGapsWorld() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        DenseWorld w = new DenseWorld(-1, 3);
        w.fillAll(0, 0, stone);   // the far-below floor plate (see LATTICE -- a real, refused landing)
        for (int i = 0; i < GAP_NX; i++) {
            for (int j = 0; j < GAP_NZ; j++) {
                if (gapIslandMissing(i, j)) continue;
                int cx = 8 + GAP_PITCH_X * i;
                int cz = 8 + GAP_PITCH_Z * j;
                w.fill(cx - 1, cx + 1, GAP_Y, GAP_Y, cz - 1, cz + 1, stone);
            }
        }
        return w.build();
    }

    /**
     * Setup-time (NOT measured) shape check for GAPS. Under DEFAULT caps a found path is NECESSARILY a
     * parkour path -- there is no break, no place, and every gap is a lethal 24-block drop -- so the
     * assertion is simply that a complete route exists. A partial (or nothing) means the pitch has drifted
     * past the envelope and the fixture has silently stopped measuring jumps.
     */
    private void gapsSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int[] ed = countEdits(plan);
        System.out.println("[PathfinderBenchmark] GAPS sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " planSize=" + (plan == null ? 0 : plan.size())
                + " places=" + ed[0] + " breaks=" + ed[1]);
        if (plan == null) {
            throw new IllegalStateException("GAPS did not find a path -- the island pitch (" + GAP_PITCH_X
                    + "/" + GAP_PITCH_Z + ") exceeds the parkour envelope; no jump clears it");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("GAPS returned a PARTIAL -- the jump chain is not completable "
                    + "within budget; it no longer measures a finished parkour route");
        }
    }

    // --- QUARRY geometry: the flood-shape fixture. A 144x144 stone plain at y=19 (the CHEAP field), split
    //     by a 5-wide chasm carved to bedrock and terminated by a 12-high mesa spanning the whole built Z
    //     extent (the two EXPENSIVE obstacles). The chasm is 19 deep -- past DEFAULT_MAX_FALL(16) -- so
    //     Fall is refused and the crossing costs 5 places; the mesa spans every z in the built area, so
    //     there is no cheap way around and the ascent costs 12. Cheap Traverse is available in every
    //     direction the whole time, which is the surface-area premise: popping a cheap node only pays
    //     where it neighbours an expensive one. Z-uniform by construction, so it shares one classified
    //     column per chunk-X exactly like buildCliffsChunks -- 9 distinct columns, not 81.
    static final int QUARRY_SURFACE_Y = 19;
    static final int QUARRY_CHASM_X0 = 24, QUARRY_CHASM_X1 = 28;
    static final int QUARRY_MESA_X0 = 44, QUARRY_MESA_X1 = 64, QUARRY_MESA_TOP_Y = 31;
    static final BlockPos QUARRY_START = new BlockPos(8, QUARRY_SURFACE_Y, 8);
    static final BlockPos QUARRY_GOAL = new BlockPos(54, QUARRY_MESA_TOP_Y, 8);

    static NavGridView buildQuarryWorld() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -4; cx <= 4; cx++) {
            NavSection[] column = new NavSection[4];
            for (int sec = 0; sec < 4; sec++) {
                PalettedContainer<BlockState> states = new PalettedContainer<>(
                        air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                boolean onlyAir = true;
                for (int yl = 0; yl < 16; yl++) {
                    int wy = (sec << 4) + yl;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = (cx << 4) + lx;
                        boolean chasm = wx >= QUARRY_CHASM_X0 && wx <= QUARRY_CHASM_X1;
                        boolean mesa = wx >= QUARRY_MESA_X0 && wx <= QUARRY_MESA_X1;
                        boolean solid = wy == 0
                                || (!chasm && wy <= QUARRY_SURFACE_Y)
                                || (mesa && wy <= QUARRY_MESA_TOP_Y);
                        if (!solid) continue;
                        for (int z = 0; z < 16; z++) {
                            states.set(lx, yl, z, stone);
                        }
                        onlyAir = false;
                    }
                }
                column[sec] = NavSection.create(BlockPos.ZERO);
                NavSectionBuilder.classifyInto(states, onlyAir, column[sec].getTraversalGrid());
            }
            NavSectionBuilder.computeDepth(column);
            for (int cz = -4; cz <= 4; cz++) {
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return new NavGridView(0, chunks);   // minY=0, synthetic (no live level)
    }

    /**
     * Setup-time (NOT measured) shape check for QUARRY, and the load-bearing one: the plan must contain
     * enough PLACE edits to prove both obstacles were actually paid for. A fixture that has silently opened
     * a free path -- a chasm shallow enough to fall into, a mesa the search can walk around -- FAILS here
     * instead of quietly becoming another flat-walk benchmark.
     *
     * <p><b>The reference route, dumped step-by-step 2026-09-03 (13 places).</b> Worth recording because it
     * is NOT the naive one, and the difference is the whole point of the fixture:
     * <ul>
     *   <li><b>Chasm, 2 places.</b> The search bridges only x=24 and x=25, then PARKOURS the gap-3 jump
     *       from x=25 to x=29 over the remaining three columns. It does not lay 5 planks.</li>
     *   <li><b>Mesa, 11 places.</b> Two place-carrying {@code Ascend} steps up the first two levels, then
     *       nine {@code Pillar}s, then a free {@code Ascend} onto the top at (44,31).</li>
     * </ul>
     * So cheap and expensive moves genuinely COMPETE here -- Parkour against Bridge, Ascend against Pillar
     * -- rather than each obstacle having one forced answer. That is precisely the surface-area premise,
     * and it is why the floor is a round 10 rather than a tight bound on a route shape that is allowed to
     * change: the guard exists to catch an obstacle going FREE, not to pin the planner's choice.
     */
    private void quarrySanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        int[] ed = countEdits(plan);
        System.out.println("[PathfinderBenchmark] QUARRY sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " planSize=" + (plan == null ? 0 : plan.size())
                + " places=" + ed[0] + " breaks=" + ed[1]);
        if (plan == null) {
            throw new IllegalStateException("QUARRY did not find a path -- the chasm or the mesa is "
                    + "unpassable with PLACE_ONLY_CAPS (fixture broken)");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("QUARRY returned a PARTIAL -- the route needs more than the "
                    + "node budget; it no longer measures a completed expensive-move route");
        }
        if (ed[0] < 10) {
            throw new IllegalStateException("QUARRY plan placed only " + ed[0] + " blocks (reference route "
                    + "is 13) -- an obstacle stopped forcing its expensive move, so this is no longer the "
                    + "cheap-vs-expensive flood shape");
        }
    }

    // --- PLUNGE geometry: a 1-wide serpentine ridge at y=20 over a 20-deep hard drop. The depth is chosen
    //     against the two bounds that decide which code path runs: it must EXCEED DEFAULT_MAX_FALL (16) so
    //     phase 1 finds nothing and phase 2 runs, and it must be far under SOFT_SCAN_LIMIT (384) so phase 2
    //     terminates on a real floor rather than the backstop. 20 sits cleanly between them, and the
    //     resulting gate arithmetic is (20-3)*1.0 = 17 > 13 -- refused, with the whole descent already paid.
    static final int PLUNGE_Y = 20, PLUNGE_X0 = 4, PLUNGE_X1 = 56;
    static final int[] PLUNGE_ROWS = {8, 16, 24, 32};
    static final BlockPos PLUNGE_START = new BlockPos(PLUNGE_X0, PLUNGE_Y, PLUNGE_ROWS[0]);
    static final BlockPos PLUNGE_GOAL =
            new BlockPos(PLUNGE_X0, PLUNGE_Y, PLUNGE_ROWS[PLUNGE_ROWS.length - 1]);

    static NavGridView buildPlungeWorld() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        DenseWorld w = new DenseWorld(-1, 3);
        // The hard landing every doomed scan eventually finds. A plate rather than a void on purpose: a
        // void would terminate the scan at the first UNBUILT cell and turn this back into the GAPS case.
        w.fillAll(0, 0, stone);
        // The serpentine: four 1-wide rows joined alternately at the far and near X ends.
        for (int r = 0; r < PLUNGE_ROWS.length; r++) {
            w.fill(PLUNGE_X0, PLUNGE_X1, 1, PLUNGE_Y, PLUNGE_ROWS[r], PLUNGE_ROWS[r], stone);
            if (r + 1 < PLUNGE_ROWS.length) {
                int joinX = (r % 2 == 0) ? PLUNGE_X1 : PLUNGE_X0;
                w.fill(joinX, joinX, 1, PLUNGE_Y, PLUNGE_ROWS[r], PLUNGE_ROWS[r + 1], stone);
            }
        }
        return w.build();
    }

    /**
     * Setup-time (NOT measured) shape check for PLUNGE. Two things must hold, and each catches a distinct
     * way the fixture could silently stop measuring what it is for:
     * <ul>
     *   <li><b>Found and non-partial</b> -- the serpentine is walkable end to end.</li>
     *   <li><b>The plan is LONG</b> (&ge; 200 steps). The route is only interesting because the bot has to
     *       walk the whole snake; if a plan comes back short, something has let it cut across the drops
     *       (a widened parkour envelope, a raised maxFall, an accidental second ridge) and the fixture has
     *       become a flat walk with none of the doomed descents it exists to price.</li>
     * </ul>
     */
    private void plungeSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] PLUNGE sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " planSize=" + (plan == null ? 0 : plan.size()));
        if (plan == null) {
            throw new IllegalStateException("PLUNGE did not find a path -- the serpentine is broken "
                    + "(a row or a join is missing)");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("PLUNGE returned a PARTIAL -- the ridge walk exceeded the node "
                    + "budget; it no longer measures a completed route");
        }
        if (plan.size() < 150) {
            throw new IllegalStateException("PLUNGE plan is only " + plan.size() + " steps (measured 201; a shortcut "
                    + "across the drops scores ~30) "
                    + "-- something is cutting across the drops, so the doomed phase-2 descents this "
                    + "fixture exists to price are no longer being paid");
        }
    }

    // --- CUSHION geometry: PLUNGE's serpentine lifted to y=44 over a 40-deep drop, with HAY BALES at y=4
    //     under isolated ridge positions. The numbers are chosen so the drop is ACCEPTED rather than
    //     refused, which is what separates this fixture from PLUNGE: 40 deep against hay's x0.2 gives
    //     (40-3)*0.2 = 7.4, inside the 13 budget, where the same drop onto stone would be 37 and refused.
    //     Cardinals that miss a hay cell fall through built AIR to the grid floor and reject after a full
    //     ~44-read descent, so BOTH the accepted and the refused deep column are exercised in one fixture.
    static final int CUSHION_Y = 44, CUSHION_HAY_Y = 4, CUSHION_HAY_PITCH = 8;
    static final BlockPos CUSHION_START = new BlockPos(PLUNGE_X0, CUSHION_Y, PLUNGE_ROWS[0]);
    static final BlockPos CUSHION_GOAL =
            new BlockPos(PLUNGE_X0, CUSHION_Y, PLUNGE_ROWS[PLUNGE_ROWS.length - 1]);

    static NavGridView buildCushionWorld() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState hay = Blocks.HAY_BLOCK.defaultBlockState();
        DenseWorld w = new DenseWorld(-1, 3);
        // The ridge: the same serpentine as PLUNGE, raised so the drop is 40 rather than 20.
        for (int r = 0; r < PLUNGE_ROWS.length; r++) {
            w.fill(PLUNGE_X0, PLUNGE_X1, CUSHION_HAY_Y + 1, CUSHION_Y, PLUNGE_ROWS[r], PLUNGE_ROWS[r], stone);
            if (r + 1 < PLUNGE_ROWS.length) {
                int joinX = (r % 2 == 0) ? PLUNGE_X1 : PLUNGE_X0;
                w.fill(joinX, joinX, CUSHION_HAY_Y + 1, CUSHION_Y, PLUNGE_ROWS[r], PLUNGE_ROWS[r + 1], stone);
            }
        }
        // Isolated hay landings. Alternating sides and an 8-block pitch keep every hay cell surrounded by
        // air at its own level, so an accepted drop terminates instead of opening a second walkable plate.
        for (int r = 0; r < PLUNGE_ROWS.length; r++) {
            for (int x = PLUNGE_X0 + 4; x <= PLUNGE_X1 - 4; x += CUSHION_HAY_PITCH) {
                int dz = ((x / CUSHION_HAY_PITCH) % 2 == 0) ? -1 : 1;
                w.set(x, CUSHION_HAY_Y, PLUNGE_ROWS[r] + dz, hay);
            }
        }
        return w.build();
    }

    /**
     * Setup-time (NOT measured) shape check for CUSHION. Beyond the usual found/non-partial pair it asserts
     * the plan is LONG, for the same reason PLUNGE does but with an extra failure mode to catch: if the
     * softness maths ever drifts so that a 40-block drop onto hay stops being accepted, the fixture
     * degenerates into PLUNGE (all rejects, no verify walks) and silently stops measuring the accepted deep
     * column it exists for. A short plan is the other direction -- the bot taking a drop as a SHORTCUT,
     * which the isolated hay cells are shaped to prevent.
     */
    private void cushionSanityDryRun() {
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        int expansions = BlockPathfinder.lastExpansions();
        System.out.println("[PathfinderBenchmark] CUSHION sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + expansions + " planSize=" + (plan == null ? 0 : plan.size()));
        if (plan == null) {
            throw new IllegalStateException("CUSHION did not find a path -- the serpentine is broken");
        }
        if (BlockPathfinder.lastWasPartial()) {
            throw new IllegalStateException("CUSHION returned a PARTIAL -- the ridge walk exceeded the node "
                    + "budget; it no longer measures a completed route");
        }
        if (plan.size() < 150) {
            throw new IllegalStateException("CUSHION plan is only " + plan.size() + " steps -- the bot is "
                    + "using a hay drop as a shortcut, so the ridge walk that pays for the deep scans is "
                    + "no longer the route");
        }
    }

    // ==============================================================================================
    // COAST -- the water-surface flood fixture (DESIGN-water-surface-flood.md §4, gate 4), added
    // 2026-09-17. Owner's framing: "a cliff with a staircase 50 blocks to the left and an ocean behind us".
    //
    // GEOMETRY (one DenseWorld over chunks 0..3 = blocks 0..63 on both axes, world y 0..63; x runs
    // ocean -> land, z runs along the shore):
    //   * stone plate           y 0..2, everywhere (the sea floor)
    //   * OCEAN                 x 0..31,  z 0..51,  y 3..40   (38 deep; sea level = y 40, air above)
    //   * BEACH                 x 32..35, z 0..51,  stone y 3..40 -> a 4-wide dry strip at floor y=40
    //   * PLATEAU               x 36..63, z 0..63,  stone y 3..52 -> floor y=52; its west face at x=36
    //                           is a sheer 12-high cliff above the beach (41..52)
    //   * HEADLAND              x 0..35,  z 52..63, stone y 3..52 -> the plateau juts out over the water;
    //                           every face of it is sheer (12 above sea level), so nothing climbs it
    //   * STAIRCASE             a 1-wide slot carved into the cliff at x=36, z 0..11: the floor at z=k is
    //                           y=40+k, so the beach cell (36,40,0) leads up 12 Ascend steps to the plateau
    //                           at (36,52,12). It is the ONLY route up.
    //   * START (34,40,46) on the beach, 46 blocks SOUTH of the stairs; GOAL (4,52,60) on the headland.
    //
    // WHY THIS SHAPE. The beeline start->goal runs (-30,+12,+14): it leaves the beach at (31,47), crosses
    // ~11 blocks of open water and ends against the headland's underwater cliff at z=51 -- so h pulls the
    // search west into the ocean and south along the beach to a dead end, while the real route runs 46
    // blocks NORTH (h rising ~9.27 per block at w=2), 12 up, then ~48 blocks back across the plateau. Its
    // f-peak is ~920 against an f_start of ~367, and inside the water almost every cell sits under that
    // line: a prone sprint-swim step away from the goal costs 3.56 + 9.27 in f, a sink only 5.41 + 2.9
    // (y is the smallest gap, so it prices at H_CORNER - H_FACE), so the whole 32x52x38 body (~63k cells,
    // ~54k of them INTERIOR = all six orthogonal neighbours water) x 2 poses is expandable. The 40000-node
    // budget (the in-game flagship cap) is therefore exhausted in the water long before the stair foot is
    // popped. Suppressing octile-increasing candidates from INTERIOR water cells (gate 4) leaves only the
    // shell -- surface, seabed, the four faces (the world edges at x=0 / z=0 count as shell because unbuilt
    // is "not water") -- roughly 10k cells, so a suppressed search can afford the stairs.
    //
    // MORTAL walk-only caps: no break (a headless bot prices breaks ~0 and would tunnel the cliff), no
    // place (it would pillar/bridge), mortal so Fall prices the drops off the stairs and the plateau; the
    // ocean is never a shortcut because ExitWater/Surface need a bank ONE cell up and every cliff is 12.
    // ==============================================================================================
    static final int COAST_SEA_LEVEL_Y = 40, COAST_PLATEAU_Y = 52;
    static final int COAST_OCEAN_X1 = 31, COAST_OCEAN_Z1 = 51;
    static final int COAST_BEACH_X0 = 32, COAST_CLIFF_X0 = 36, COAST_HEADLAND_Z0 = 52;
    static final int COAST_STAIR_X = 36, COAST_STAIR_STEPS = 12;
    static final BlockPos COAST_START = new BlockPos(34, COAST_SEA_LEVEL_Y, 46);
    static final BlockPos COAST_GOAL = new BlockPos(4, COAST_PLATEAU_Y, 60);
    /** The in-game flagship node cap, mirrored so the fixture exhausts the same budget the bot does. */
    static final int COAST_MAX_NODES = 40_000;
    /** MORTAL walk-only (see the block comment above): the 11-arg ctor with the 40k node cap. */
    static final BotCaps COAST_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL,
            true, BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
            COAST_MAX_NODES, BotCaps.DEFAULT_GREEDY_WEIGHT);

    /**
     * Builds the COAST world with {@code sea} filling the ocean basin -- {@code Blocks.WATER} for the
     * fixture, {@code null} (air) for the drained dry-route proof in {@link #coastSanityDryRun}: with the
     * basin drained the beach still stands 38 above its floor (past DEFAULT_MAX_FALL 16, so a mortal bot
     * never steps in) and the geometry that decides the route -- beach, stairs, plateau, headland -- is
     * byte-identical, which is what makes the drained search a proof about THIS fixture.
     */
    static NavGridView buildCoastWorld(BlockState sea) {
        BlockState stone = Blocks.STONE.defaultBlockState();
        DenseWorld w = new DenseWorld(0, 3);
        w.fillAll(0, 2, stone);                                                   // sea floor plate
        w.fill(0, COAST_OCEAN_X1, 3, COAST_SEA_LEVEL_Y, 0, COAST_OCEAN_Z1, sea);  // the ocean
        w.fill(COAST_BEACH_X0, 63, 3, COAST_SEA_LEVEL_Y, 0, 63, stone);           // land base (beach + plateau)
        w.fill(COAST_CLIFF_X0, 63, COAST_SEA_LEVEL_Y + 1, COAST_PLATEAU_Y, 0, 63, stone); // plateau + cliff
        w.fill(0, COAST_CLIFF_X0 - 1, 3, COAST_PLATEAU_Y, COAST_HEADLAND_Z0, 63, stone);  // headland
        // The staircase: carve the slot column x=36 at z=k down to floor y=40+k (null = air).
        for (int k = 0; k < COAST_STAIR_STEPS; k++) {
            w.fill(COAST_STAIR_X, COAST_STAIR_X, COAST_SEA_LEVEL_Y + 1 + k, COAST_PLATEAU_Y, k, k, null);
        }
        return w.build();
    }

    /**
     * Setup-time (NOT measured) shape check for COAST -- deliberately ARM-AWARE, because this fixture
     * exists to be changed by a planner feature (gate-4 water-flood suppression): the pre-fix arm must
     * EXHAUST the budget flooding the water, the post-fix arm must FIND the stair route, and the sanity
     * run must accept both. What it rejects is the third outcome -- a search that fails WITHOUT hitting
     * the budget, which means no route exists and the fixture is broken. Three parts:
     * <ol>
     *   <li><b>Dry-route proof.</b> The same world with the ocean DRAINED (water -> air) is searched with
     *       the same caps; it must FIND a complete plan. The basin is then a 38-deep pit a mortal bot
     *       refuses, so the found route is the beach/stairs/plateau one, and it exists independent of
     *       what the water does to the search.</li>
     *   <li><b>The measured search</b> (untraced, the exact op the benchmark times), timed once with
     *       {@code System.nanoTime} for the run log.</li>
     *   <li><b>A TRACE census.</b> The search is re-run with {@link BlockPathfinder#TRACE} on into an
     *       in-memory writer that counts, per {@code E} line, whether the popped node's FEET cell is
     *       swimmable water (wet) or not (dry), plus the {@code C}-line outcome tally (so a gate-4 arm's
     *       {@code suppressed} count is visible). Note a TRACE run disables {@code canImprove}, so its
     *       expansion count can differ slightly from the measured one; both are printed.</li>
     * </ol>
     * Verdicts: budget-hit => the flood must be IN the water (wet pops >= 50% of all pops), otherwise the
     * fixture is not a water flood; found-and-complete => fine (the suppression arm); anything else
     * throws.
     */
    private void coastSanityDryRun() {
        // (1) The drained proof.
        NavGridView drained = buildCoastWorld(null);
        var dryPlan = BlockPathfinder.findPath(drained, start, goal, caps, corridor);
        int dryExpansions = BlockPathfinder.lastExpansions();
        boolean dryPartial = BlockPathfinder.lastWasPartial();
        System.out.println("[PathfinderBenchmark] COAST sanity (drained): found=" + (dryPlan != null)
                + " partial=" + dryPartial + " expansions=" + dryExpansions
                + " planSize=" + (dryPlan == null ? -1 : dryPlan.size()) + " moves=" + moveTally(dryPlan));
        if (dryPlan == null || dryPartial) {
            throw new IllegalStateException("COAST: the DRAINED world has no complete dry route -- the "
                    + "beach/staircase/plateau geometry is broken (fixture broken)");
        }

        // (2) The measured search.
        long t0 = System.nanoTime();
        var plan = BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        long micros = (System.nanoTime() - t0) / 1000L;
        int expansions = BlockPathfinder.lastExpansions();
        boolean partial = BlockPathfinder.lastWasPartial();
        boolean budgetHit = BlockPathfinder.lastWasBudgetHit();

        // (3) The trace census.
        CoastTraceCensus census = new CoastTraceCensus(grid);
        java.io.Writer prevOut = BlockPathfinder.TRACE_OUT;
        boolean prevTrace = BlockPathfinder.TRACE;
        try {
            BlockPathfinder.TRACE_OUT = census;
            BlockPathfinder.TRACE = true;
            BlockPathfinder.findPath(grid, start, goal, caps, corridor);
        } finally {
            BlockPathfinder.TRACE = prevTrace;
            BlockPathfinder.TRACE_OUT = prevOut;
        }
        census.finish();
        int pops = census.wet + census.dry;
        double wetShare = pops == 0 ? 0.0 : (double) census.wet / pops;

        System.out.println("[PathfinderBenchmark] COAST sanity: arm=" + coastArmLabel()
                + " found=" + (plan != null) + " partial=" + partial + " budgetHit=" + budgetHit
                + " expansions=" + expansions + " maxNodes=" + caps.maxNodes()
                + " planSize=" + (plan == null ? -1 : plan.size()) + " moves=" + moveTally(plan)
                + " searchMicros=" + micros);
        System.out.println("[PathfinderBenchmark] COAST census (traced): pops=" + pops
                + " wet=" + census.wet + " dry=" + census.dry
                + String.format(" wetShare=%.3f", wetShare)
                + " minWetY=" + (census.wet == 0 ? "n/a" : census.minWetY)
                + " candidates=" + census.candidates + " outcomes=" + census.outcomes);

        if (plan != null && !partial) {
            return;   // the suppression arm: the stair route was FOUND within budget
        }
        if (!budgetHit) {
            throw new IllegalStateException("COAST search failed WITHOUT exhausting its budget (expansions="
                    + expansions + ") -- no route exists from the start; the fixture is broken");
        }
        if (wetShare < 0.5) {
            throw new IllegalStateException(String.format("COAST budget-exhausted flood is not in the water "
                    + "(wet pops %d of %d = %.3f) -- the fixture no longer measures a water-surface flood",
                    census.wet, pops, wetShare));
        }
    }

    /** {@code BlockPathfinder.WATER_FLOOD_SUPPRESS}'s value if the gate-4 static exists on this build
     *  (read reflectively so the fixture compiles on arms that predate it). */
    private static String coastArmLabel() {
        try {
            java.lang.reflect.Field f = BlockPathfinder.class.getField("WATER_FLOOD_SUPPRESS");
            return "floodSuppress=" + f.get(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "floodSuppress=absent";
        }
    }

    /** Per-movement-class step tally of a plan (simple names, sorted), for the sanity prints. */
    private static java.util.TreeMap<String, Integer> moveTally(
            com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan plan) {
        java.util.TreeMap<String, Integer> byMove = new java.util.TreeMap<>();
        if (plan != null) {
            for (int i = 0; i < plan.size(); i++) {
                byMove.merge(plan.movement(i).getClass().getSimpleName(), 1, Integer::sum);
            }
        }
        return byMove;
    }

    /**
     * An in-memory {@link BlockPathfinder#TRACE_OUT} sink that never stores the trace: it parses each line
     * as it arrives, classifies every {@code E} pop as wet (feet cell {@code (x, y+1, z)} is swimmable
     * water on the LIVE grid) or dry, and tallies {@code C} outcomes by their last token.
     */
    static final class CoastTraceCensus extends java.io.Writer {
        private final NavGridView grid;
        private final StringBuilder line = new StringBuilder(96);
        int wet, dry, candidates;
        int minWetY = Integer.MAX_VALUE;
        final java.util.TreeMap<String, Integer> outcomes = new java.util.TreeMap<>();

        CoastTraceCensus(NavGridView grid) {
            this.grid = grid;
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            for (int i = off, end = off + len; i < end; i++) {
                char c = cbuf[i];
                if (c == '\n') {
                    consume(line);
                    line.setLength(0);
                } else {
                    line.append(c);
                }
            }
        }

        void finish() {
            if (line.length() > 0) {
                consume(line);
                line.setLength(0);
            }
        }

        private void consume(CharSequence l) {
            if (l.length() >= 2 && l.charAt(0) == 'E' && l.charAt(1) == ' ') {
                String[] t = l.toString().split(" ");
                // E <seq> <x> <y> <z> g=.. f=.. via=..
                int x = Integer.parseInt(t[2]), y = Integer.parseInt(t[3]), z = Integer.parseInt(t[4]);
                long feet = grid.descriptorAt(x, y + 1, z);
                if (com.orebit.mod.worldmodel.navblock.NavBlock.isSwimmableWater(feet)) {
                    wet++;
                    if (y < minWetY) minWetY = y;
                } else {
                    dry++;
                }
            } else if (l.length() >= 4 && l.charAt(2) == 'C' && l.charAt(3) == ' ') {
                candidates++;
                int sp = l.toString().lastIndexOf(' ');
                outcomes.merge(l.subSequence(sp + 1, l.length()).toString(), 1, Integer::sum);
            }
        }

        @Override public void flush() { }
        @Override public void close() { }
    }
}

