package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Param;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.PathEdits;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.StepEdits;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Climb;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;

/**
 * The CROSS-INVOCATION byte-identity oracle for the block-tier search (PERF-ARC-STATUS §14): runs every
 * {@link PathfinderBenchmark} scenario ONCE — the same searches the measured op issues, over the same
 * fixtures, with the same caps/corridors, including MULTI's four searches and the SETUP/SETUP_MACRO 7-arg
 * calls — with {@link BlockPathfinder#TRACE} on, and writes one file per scenario:
 * <pre>
 *   build/trace-oracle/&lt;arm&gt;/&lt;SCENARIO&gt;.txt
 * </pre>
 * (relative to the test worker's cwd, the version node — i.e. {@code versions/1.21.11/build/trace-oracle/}).
 * Each file is the full {@code E}/{@code C} trace (every pop in expansion order, every emitted candidate
 * with its outcome) followed by a {@code # result} footer per search carrying {@code lastExpansions},
 * {@code lastWasPartial}, {@code lastWasBudgetHit}, found, the bit-exact plan cost and the plan's steps.
 * Two arms are compared by a WHOLE-FILE diff ({@code scripts/trace-diff.ps1}); a mechanical "equivalent"
 * rewrite must leave all 22 files identical (same expansion order, same candidate list and outcomes, same
 * {@code g}/{@code f} floats, same plan) — anything else is a behaviour change and gets treated as one.
 *
 * <p><b>Why a separate JVM per arm</b> (the reason this is a file oracle, not an in-JVM compare like
 * {@code DepthIdentityTest}): the arms under test are process-global statics that may be {@code static
 * final} in a future gate (erased by the JIT), and {@link MiningModel#buildTable} is a process-global bake
 * with no reset — eight tests in the suite bake it, and the {@code test} task runs the whole suite in ONE
 * JVM, so an oracle running inside the full suite prices breaks by whatever table a preceding class left.
 * Hence: run it ISOLATED ({@code scripts/trace-oracle.ps1 -Arm <name>} ⇒
 * {@code :1.21.11:test --tests "*TraceOracleTest*" --rerun -Ptraceoracle=true -Ptracearm=<name>}), and the
 * test REFUSES to run if {@code MiningModel.ready()} is already true at entry.
 *
 * <p><b>Pins.</b> Every existing A/B static is pinned EXPLICITLY to its production default before the first
 * search (a leaked flag from an earlier test would otherwise silently change the arm). Future gate flags
 * are pinned WITHOUT editing this test via {@code -Dtracepin.<Class>.<FIELD>=<value>} (forwarded by the
 * gradle {@code test} task from {@code -Ptracepin.<Class>.<FIELD>=<value>}): reflection over a public static
 * non-final {@code boolean}/{@code int}/{@code long}/{@code float}/{@code double}/{@code String} field, the
 * class name resolved as a simple name in {@code pathfinding.blockpathfinder}, {@code
 * pathfinding.blockpathfinder.movements} and {@code worldmodel.pathing} (or fully qualified). Extra pins
 * are applied AFTER the explicit defaults, so they override them; all pinned fields are restored at the end.
 *
 * <p>Gated: {@link #writeTraces} is skipped (JUnit assumption) unless {@code -Dtraceoracle=true}, so the
 * normal suite never writes the ~22 files (FLOOD's 10,001-pop trace is ~6.7 MB, COAST's 40,001-pop trace
 * larger still) and never flips
 * {@code TRACE}; only the cheap {@link #scenarioTableMatchesBench} drift pin runs there. Under {@code TRACE},
 * {@code Relaxer.canImprove} answers {@code true} unconditionally, so this oracle proves EMISSION identity,
 * not the probe's skip path — pair it with the TRACE-off plan-level oracle ({@code DepthIdentityTest}).
 *
 * <p>The scenario table below is a deliberate DUPLICATE of {@code PathfinderBenchmark.setup()}'s switch (the
 * bench's table is instance-private and its measured op must not change); {@link #scenarioTableMatchesBench}
 * pins the two arm lists against each other so a new bench scenario cannot be forgotten here.
 */
class TraceOracleTest {

    static final String GATE_PROPERTY = "traceoracle";
    static final String ARM_PROPERTY = "tracearm";
    static final String DIR_PROPERTY = "traceoracle.dir";
    static final String PIN_PREFIX = "tracepin.";

    /** Packages a simple class name in a {@code tracepin.*} key is resolved against, in order. */
    private static final String[] PIN_PACKAGES = {
        "com.orebit.mod.pathfinding.blockpathfinder",
        "com.orebit.mod.pathfinding.blockpathfinder.movements",
        "com.orebit.mod.worldmodel.pathing",
    };

    // ---- the scenario table (mirror of PathfinderBenchmark.setup() + its measured op) -------------------

    /** One {@code findPath} call exactly as the bench op issues it. {@code sevenArg} selects the
     *  {@code (grid, start, goal, caps, confineBound, cuboidBound, inventory)} overload (SETUP_MACRO's
     *  production-shaped call); otherwise the 5-arg {@code (grid, start, goal, caps, bound)} overload. */
    private record Search(BlockPos start, BlockPos goal, BotCaps caps, RegionBound confine,
                          RegionBound cuboid, boolean sevenArg) {
        static Search of(BlockPos start, BlockPos goal, BotCaps caps, RegionBound bound) {
            return new Search(start, goal, caps, bound, null, false);
        }
    }

    /** A bench scenario: either a prebuilt {@code world} (one view shared by its single search, the
     *  KIND_PREBUILT default) or a {@code chunks} map wrapped in a FRESH {@link NavGridView} per search
     *  (the SHORT/MULTI/SETUP/SETUP_MACRO fresh-view kinds). Exactly one of the two suppliers is non-null. */
    private record Scenario(String name, Supplier<NavGridView> world,
                            Supplier<ConcurrentHashMap<Long, NavSection[]>> chunks, List<Search> searches) { }

    private static Scenario prebuilt(String name, Supplier<NavGridView> world, BlockPos start, BlockPos goal,
                                     RegionBound corridor, BotCaps caps) {
        return new Scenario(name, world, null, List.of(Search.of(start, goal, caps, corridor)));
    }

    private static Scenario fresh(String name, Search... searches) {
        return new Scenario(name, null, PathfinderBenchmark::buildFlatChunks, List.of(searches));
    }

    /** The 22 arms of {@code PathfinderBenchmark}'s {@code scenario} param, in the bench's order. */
    static List<Scenario> scenarios() {
        final BotCaps BP = BotCaps.BREAK_PLACE;
        final BotCaps DEF = BotCaps.DEFAULT;
        final BlockPos origin = new BlockPos(8, 0, 8);
        final Search shortLeg = Search.of(PathfinderBenchmark.SHORT_START, PathfinderBenchmark.SHORT_GOAL, BP, null);
        final Search longLeg = Search.of(PathfinderBenchmark.UPOVER_START, PathfinderBenchmark.UPOVER_GOAL, BP,
                PathfinderBenchmark.UPOVER_CORRIDOR);
        List<Scenario> s = new ArrayList<>();
        s.add(prebuilt("TOWER", PathfinderBenchmark::buildFlatWorld, origin, new BlockPos(8, 30, 8),
                new RegionBound(-1, 17, 0, 33, -1, 17), BP));
        s.add(prebuilt("OPEN", PathfinderBenchmark::buildFlatWorld, origin, new BlockPos(50, 0, 50), null, BP));
        s.add(prebuilt("UPOVER_OPEN", PathfinderBenchmark::buildFlatWorld, PathfinderBenchmark.UPOVER_START,
                PathfinderBenchmark.UPOVER_GOAL, PathfinderBenchmark.UPOVER_CORRIDOR, BP));
        s.add(prebuilt("UPOVER_WALL", PathfinderBenchmark::buildWalledWorld, PathfinderBenchmark.UPOVER_START,
                PathfinderBenchmark.UPOVER_GOAL, PathfinderBenchmark.UPOVER_CORRIDOR, BP));
        s.add(fresh("SHORT", shortLeg));
        s.add(fresh("MULTI", shortLeg, longLeg, shortLeg, longLeg));
        s.add(prebuilt("FLOOD", PathfinderBenchmark::buildFlatWorld, origin, new BlockPos(8, 100, 8), null, BP));
        s.add(prebuilt("CLIFFS", PathfinderBenchmark::buildCliffsWorld, PathfinderBenchmark.CLIFFS_START,
                PathfinderBenchmark.CLIFFS_GOAL, null, PathfinderBenchmark.CLIFFS_CAPS));
        s.add(prebuilt("BRIDGE", PathfinderBenchmark::buildBridgeWorld, origin, PathfinderBenchmark.BRIDGE_GOAL,
                null, PathfinderBenchmark.PLACE_ONLY_CAPS));
        s.add(prebuilt("SPIRAL", PathfinderBenchmark::buildSpiralWorld, PathfinderBenchmark.SPIRAL_START,
                PathfinderBenchmark.SPIRAL_GOAL, PathfinderBenchmark.SPIRAL_CORRIDOR,
                PathfinderBenchmark.PLACE_ONLY_CAPS));
        s.add(fresh("SETUP", Search.of(PathfinderBenchmark.SETUP_START, PathfinderBenchmark.SETUP_GOAL, BP, null)));
        s.add(fresh("SETUP_MACRO", new Search(PathfinderBenchmark.SETUP_START, PathfinderBenchmark.SETUP_GOAL, BP,
                null, PathfinderBenchmark.SETUP_CORRIDOR, true)));
        s.add(prebuilt("SWIMPOOL", PathfinderBenchmark::buildPoolWorld, PathfinderBenchmark.SWIMPOOL_START,
                PathfinderBenchmark.SWIMPOOL_GOAL, null, DEF));
        s.add(prebuilt("SWIM1X1", PathfinderBenchmark::buildPoolWallWorld, PathfinderBenchmark.SWIMPOOL_START,
                PathfinderBenchmark.SWIM1X1_GOAL, null, DEF));
        s.add(prebuilt("SHORELINE", PathfinderBenchmark::buildShorelineWorld, PathfinderBenchmark.SHORELINE_START,
                PathfinderBenchmark.SHORELINE_GOAL, null, PathfinderBenchmark.SHORELINE_CAPS));
        s.add(prebuilt("HATCHES", PathfinderBenchmark::buildHatchesWorld, PathfinderBenchmark.HATCHES_START,
                PathfinderBenchmark.HATCHES_GOAL, null, PathfinderBenchmark.HATCHES_CAPS));
        s.add(prebuilt("LATTICE", PathfinderBenchmark::buildLatticeWorld, PathfinderBenchmark.LATTICE_START,
                PathfinderBenchmark.LATTICE_GOAL, null, DEF));
        s.add(prebuilt("GAPS", PathfinderBenchmark::buildGapsWorld, PathfinderBenchmark.GAPS_START,
                PathfinderBenchmark.GAPS_GOAL, null, DEF));
        s.add(prebuilt("QUARRY", PathfinderBenchmark::buildQuarryWorld, PathfinderBenchmark.QUARRY_START,
                PathfinderBenchmark.QUARRY_GOAL, null, PathfinderBenchmark.PLACE_ONLY_CAPS));
        s.add(prebuilt("PLUNGE", PathfinderBenchmark::buildPlungeWorld, PathfinderBenchmark.PLUNGE_START,
                PathfinderBenchmark.PLUNGE_GOAL, null, DEF));
        s.add(prebuilt("CUSHION", PathfinderBenchmark::buildCushionWorld, PathfinderBenchmark.CUSHION_START,
                PathfinderBenchmark.CUSHION_GOAL, null, DEF));
        // COAST — the water-surface flood fixture (budget-exhausted in the ocean interior until gate 4).
        s.add(prebuilt("COAST", () -> PathfinderBenchmark.buildCoastWorld(Blocks.WATER.defaultBlockState()),
                PathfinderBenchmark.COAST_START, PathfinderBenchmark.COAST_GOAL, null,
                PathfinderBenchmark.COAST_CAPS));
        return s;
    }

    // ---- pins -----------------------------------------------------------------------------------------

    /** A pinned static and the value it held before the oracle touched it (restored in {@link #restore}). */
    private record Pinned(Field field, Object previous) { }

    private static final List<Pinned> PINNED = new ArrayList<>();
    /** {@code Class.FIELD=value} of every pin applied, in application order (for the manifest + stdout). */
    private static final List<String> PIN_LOG = new ArrayList<>();

    private static void pin(Class<?> owner, String field, Object value) {
        try {
            Field f = owner.getField(field);
            int mods = f.getModifiers();
            if (!Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                throw new IllegalStateException(owner.getName() + "." + field + " is not public static");
            }
            if (Modifier.isFinal(mods)) {
                throw new IllegalStateException(owner.getName() + "." + field
                        + " is final — a static-final arm cannot be pinned at runtime; run one arm per JVM via"
                        + " the system property the class reads at init");
            }
            Object previous = f.get(null);
            f.set(null, value);
            PINNED.add(new Pinned(f, previous));
            PIN_LOG.add(owner.getSimpleName() + "." + field + "=" + value);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new IllegalStateException("cannot pin " + owner.getName() + "." + field, e);
        }
    }

    /** Every existing A/B static, pinned to its PRODUCTION default. Add a new gate flag here once it has a
     *  settled default; until then pin it per arm with {@code -Dtracepin.<Class>.<FIELD>=<value>}. */
    private static void pinProductionDefaults() {
        pin(BlockPathfinder.class, "PARTIAL_PATH", true);
        pin(BlockPathfinder.class, "IRREVERSIBLE_GUARD", true);
        pin(BlockPathfinder.class, "MACRO_MOVES", true);
        pin(BlockPathfinder.class, "EDIT_OVERLAY", true);
        pin(BlockPathfinder.class, "CAN_IMPROVE_PROBE", true);
        pin(PathEdits.class, "LAZY_INDEX", true);
        pin(NavGridView.class, "DEPTH_VIA_CACHE", true);
        pin(Parkour.class, "NIBBLE_DOWNSCAN", true);
        pin(Climb.class, "NIBBLE_GUARD", true);
        pin(Fall.class, "NIBBLE_FASTPATH", true);
        pin(Fall.class, "NIBBLE_REJECT", true);
        pin(Fall.class, "NIBBLE_LANDING", true);
        pin(Fall.class, "NIBBLE_WINDOW", true);
    }

    /** {@code -Dtracepin.<Class>.<FIELD>=<value>} pins, applied in sorted key order (deterministic). */
    private static void pinFromSystemProperties() {
        Map<String, String> pins = new TreeMap<>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith(PIN_PREFIX)) pins.put(key, System.getProperty(key));
        }
        for (Map.Entry<String, String> e : pins.entrySet()) {
            String spec = e.getKey().substring(PIN_PREFIX.length());
            int dot = spec.lastIndexOf('.');
            if (dot <= 0 || dot == spec.length() - 1) {
                throw new IllegalArgumentException("bad pin key '" + e.getKey() + "' (want tracepin.<Class>.<FIELD>)");
            }
            Class<?> owner = resolvePinClass(spec.substring(0, dot));
            String field = spec.substring(dot + 1);
            Field f;
            try {
                f = owner.getField(field);
            } catch (NoSuchFieldException ex) {
                throw new IllegalArgumentException("pin '" + e.getKey() + "': no public field " + field
                        + " on " + owner.getName(), ex);
            }
            pin(owner, field, parsePinValue(f.getType(), e.getValue(), e.getKey()));
        }
    }

    private static Class<?> resolvePinClass(String name) {
        if (name.indexOf('.') >= 0) {
            try {
                return Class.forName(name);
            } catch (ClassNotFoundException ignored) {
                // fall through to the package search (a simple name never has a dot, so this only fails)
            }
        }
        for (String pkg : PIN_PACKAGES) {
            try {
                return Class.forName(pkg + "." + name);
            } catch (ClassNotFoundException ignored) {
                // try the next package
            }
        }
        throw new IllegalArgumentException("pin class '" + name + "' not found in " + Arrays.toString(PIN_PACKAGES)
                + " (or as a fully-qualified name)");
    }

    private static Object parsePinValue(Class<?> type, String raw, String key) {
        String v = raw.trim();
        if (type == boolean.class) {
            if (v.equals("true")) return Boolean.TRUE;
            if (v.equals("false")) return Boolean.FALSE;
            throw new IllegalArgumentException(key + ": boolean pin must be true|false, got '" + raw + "'");
        }
        if (type == int.class) return Integer.parseInt(v);
        if (type == long.class) return Long.parseLong(v);
        if (type == float.class) return Float.parseFloat(v);
        if (type == double.class) return Double.parseDouble(v);
        if (type == String.class) return v;
        throw new IllegalArgumentException(key + ": unsupported pin field type " + type.getName()
                + " (boolean/int/long/float/double/String only)");
    }

    // ---- lifecycle ------------------------------------------------------------------------------------

    /** True when {@code -Dtraceoracle=true} armed this JVM's run (the trace test runs, the globals were pinned). */
    private static boolean armed;
    private static boolean bootstrapped;
    private static boolean savedLogTiming;
    private static boolean savedDebug;
    private static boolean savedTrace;
    private static Writer savedTraceOut;
    private static java.util.function.BiConsumer<BlockPos, BlockPos> savedSearchStart;
    private static String arm;
    private static Path outDir;

    @BeforeAll
    static void boot() {
        // Ungated: only the cheap drift pin (scenarioTableMatchesBench) runs; nothing global is touched.
        armed = Boolean.getBoolean(GATE_PROPERTY);
        if (!armed) return;
        // The suite-order trap: the mining table is a process-global bake with no reset. If some earlier test
        // class in this JVM baked it, every BREAK_PLACE fixture prices breaks differently from an isolated run
        // and the files are not comparable to any other invocation's. Refuse rather than write misleading files.
        if (MiningModel.ready()) {
            throw new IllegalStateException("TraceOracleTest must run in a JVM where MiningModel has NOT been baked"
                    + " (MiningModel.ready() is already true) — run it isolated:"
                    + " :1.21.11:test --tests \"*TraceOracleTest*\" --rerun -Ptraceoracle=true");
        }
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
        savedLogTiming = BlockPathfinder.LOG_TIMING;
        savedDebug = Debug.ENABLED;
        savedTrace = BlockPathfinder.TRACE;
        savedTraceOut = BlockPathfinder.TRACE_OUT;
        savedSearchStart = BlockPathfinder.TRACE_SEARCH_START;
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
        BlockPathfinder.TRACE = false;
        BlockPathfinder.TRACE_OUT = null;
        BlockPathfinder.TRACE_SEARCH_START = null; // the oracle writes its own per-search header
        pinProductionDefaults();
        pinFromSystemProperties();
        arm = System.getProperty(ARM_PROPERTY, "base");
        if (!arm.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException("bad arm name '" + arm + "' (letters, digits, _ . - only)");
        }
        outDir = Path.of(System.getProperty(DIR_PROPERTY, "build/trace-oracle")).resolve(arm);
    }

    @AfterAll
    static void restore() {
        if (!armed) return;
        BlockPathfinder.TRACE = savedTrace;
        BlockPathfinder.TRACE_OUT = savedTraceOut;
        BlockPathfinder.TRACE_SEARCH_START = savedSearchStart;
        BlockPathfinder.LOG_TIMING = savedLogTiming;
        Debug.ENABLED = savedDebug;
        for (int i = PINNED.size() - 1; i >= 0; i--) {
            Pinned p = PINNED.get(i);
            try {
                p.field().set(null, p.previous());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("cannot restore " + p.field(), e);
            }
        }
        PINNED.clear();
    }

    // ---- the oracle -----------------------------------------------------------------------------------

    @Test
    void writeTraces() throws IOException {
        Assumptions.assumeTrue(armed,
                "trace oracle disabled (arm with -D" + GATE_PROPERTY + "=true / scripts/trace-oracle.ps1)");
        Files.createDirectories(outDir);
        // Drop stale files so a scenario removed from the table cannot survive into the diff.
        try (var listing = Files.list(outDir)) {
            for (Path p : (Iterable<Path>) listing::iterator) {
                if (p.getFileName().toString().endsWith(".txt")) Files.delete(p);
            }
        }
        List<String> manifest = new ArrayList<>();
        manifest.add("arm=" + arm);
        manifest.add("java=" + System.getProperty("java.version"));
        manifest.add("pins=" + String.join(";", PIN_LOG));
        System.out.println("[TraceOracle] arm=" + arm + " dir=" + outDir.toAbsolutePath());
        System.out.println("[TraceOracle] pins: " + String.join(" ", PIN_LOG));

        List<String> summary = new ArrayList<>();
        for (Scenario sc : scenarios()) {
            Path file = outDir.resolve(sc.name() + ".txt");
            List<String> results = new ArrayList<>();
            try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                w.write("# scenario " + sc.name());
                w.newLine();
                NavGridView shared = sc.world() != null ? sc.world().get() : null;
                ConcurrentHashMap<Long, NavSection[]> chunks = sc.chunks() != null ? sc.chunks().get() : null;
                int k = 0;
                for (Search search : sc.searches()) {
                    w.write("# search " + k + " start=" + pos(search.start()) + " goal=" + pos(search.goal()));
                    w.newLine();
                    w.flush();
                    NavGridView grid = shared != null ? shared : new NavGridView(0, chunks);
                    BlockPathPlan plan;
                    BlockPathfinder.TRACE_OUT = w;
                    BlockPathfinder.TRACE = true;
                    try {
                        plan = search.goal() == PathfinderBenchmark.SETUP_GOAL
                                ? PathfinderBenchmark.setupSearch(grid, search.cuboid())
                                : search.sevenArg()
                                ? BlockPathfinder.findPath(grid, search.start(), search.goal(), search.caps(),
                                        search.confine(), search.cuboid(), null)
                                : BlockPathfinder.findPath(grid, search.start(), search.goal(), search.caps(),
                                        search.confine());
                    } finally {
                        BlockPathfinder.TRACE = false;
                        BlockPathfinder.TRACE_OUT = null;
                    }
                    String footer = footer(plan);
                    w.write(footer);
                    w.newLine();
                    if (plan != null) {
                        for (String step : steps(plan)) {
                            w.write("# step " + step);
                            w.newLine();
                        }
                    }
                    results.add(footer.substring("# result ".length()));
                    k++;
                }
            } finally {
                BlockPathfinder.TRACE = false;
                BlockPathfinder.TRACE_OUT = null;
            }
            String line = "[TraceOracle] " + sc.name() + " -> " + String.join(" | ", results);
            System.out.println(line);
            summary.add(line);
        }
        Files.write(outDir.resolve("_manifest.txt"), manifest, StandardCharsets.UTF_8);
        System.out.println("[TraceOracle] wrote " + scenarios().size() + " scenario files to "
                + outDir.toAbsolutePath());
    }

    /** The oracle's scenario list must be exactly the bench's {@code scenario} arms, in order. */
    @Test
    void scenarioTableMatchesBench() throws NoSuchFieldException {
        Param param = PathfinderBenchmark.class.getDeclaredField("scenario").getAnnotation(Param.class);
        List<String> bench = List.of(param.value());
        List<String> oracle = scenarios().stream().map(Scenario::name).toList();
        assertEquals(bench, oracle, "TraceOracleTest.scenarios() has drifted from PathfinderBenchmark's @Param");
    }

    private static String pos(BlockPos p) {
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    private static String footer(BlockPathPlan plan) {
        return "# result expansions=" + BlockPathfinder.lastExpansions()
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " budgetHit=" + BlockPathfinder.lastWasBudgetHit()
                + " found=" + (plan != null)
                + " costBits=" + (plan != null ? Float.floatToIntBits(plan.cost()) : 0)
                + " cost=" + (plan != null ? Float.toString(plan.cost()) : "-")
                + " steps=" + (plan != null ? plan.size() : 0);
    }

    /** One line per plan step: {@code x,y,z|Movement|bk:..;pl:..;dr:n} (the DepthIdentityTest shape + doors). */
    private static List<String> steps(BlockPathPlan plan) {
        List<String> steps = new ArrayList<>(plan.size());
        for (int i = 0; i < plan.size(); i++) {
            BlockPos wp = plan.waypoint(i);
            StringBuilder sb = new StringBuilder();
            sb.append(i).append(' ').append(pos(wp)).append('|').append(plan.movement(i).getClass().getSimpleName());
            StepEdits e = plan.edits(i);
            if (e != null) {
                sb.append("|bk:");
                for (int b = 0; b < e.breakCount(); b++) sb.append(e.breakAt(b)).append(';');
                sb.append("pl:");
                for (int p = 0; p < e.placeCount(); p++) sb.append(e.placeAt(p)).append(';');
                sb.append("dr:").append(e.doorSetCount());
            }
            steps.add(sb.toString());
        }
        return steps;
    }
}
