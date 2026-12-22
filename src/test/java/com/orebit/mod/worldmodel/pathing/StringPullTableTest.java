package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.PlanReplay;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;

/**
 * The measurement behind {@code pathing.stringPullShellShare}: every flooding scene, every ordinary
 * {@link PathfinderBenchmark} scene, the full-pipeline scenes and random worlds, each searched with
 * string-pulling never / always / at the default threshold. One row per search goes to
 * {@code build/string-pull-<group>.tsv}: the shell share the condition reads, against what pulling would gain and cost.
 * Asserted for every row: a pulled route is never dearer, and replays step by step ({@link PlanReplay}). The
 * condition must not fire where the search parked nothing (all the ordinary scenes, except FULL_GOAL_IN_WINDOW
 * when an earlier test class in the same JVM has baked real mining prices: then it parks 154 nodes, share 0.12).
 */
class StringPullTableTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    private record Case(String group, String name, NavGridView grid, BlockPos start, BlockPos goal, BotCaps caps,
                        Supplier<BlockPathPlan> search) {}

    private static Case plain(String group, String name, NavGridView grid, BlockPos start, BlockPos goal,
                              BotCaps caps, RegionBound corridor) {
        return new Case(group, name, grid, start, goal, caps,
                () -> BlockPathfinder.findPath(grid, start, goal, caps, corridor));
    }

    private static List<Case> flooded() {
        List<Case> out = new ArrayList<>();
        for (FloodScenes.Scene s : FloodScenes.all().values()) {
            out.add(plain("flood", s.name(), s.build(), s.start(), s.goal(), s.caps(), null));
        }
        // The same with macro moves on (a whole-world cuboid cap), as the live driver searches.
        for (String name : new String[] {"LAKE", "YARD", "WALLHUG", "FOREST"}) {
            FloodScenes.Scene s = FloodScenes.all().get(name);
            out.add(plain("flood", name + "_MACRO", s.build(), s.start(), s.goal(), s.caps(),
                    new RegionBound(FloodScenes.LO, FloodScenes.HI, 0, 63, FloodScenes.LO, FloodScenes.HI)));
        }
        return out;
    }

    private static List<Case> ordinary() throws ReflectiveOperationException {
        List<Case> out = new ArrayList<>();
        for (String name : new String[] {"TOWER", "OPEN", "UPOVER_OPEN", "UPOVER_WALL", "CLIFFS", "BRIDGE",
                "SPIRAL", "SWIMPOOL", "SWIM1X1", "SHORELINE", "HATCHES"}) {
            PathfinderBenchmark b = new PathfinderBenchmark();
            field("scenario").set(b, name);
            b.setup();
            out.add(plain("ordinary", name, (NavGridView) field("grid").get(b), (BlockPos) field("start").get(b),
                    (BlockPos) field("goal").get(b), (BotCaps) field("caps").get(b),
                    (RegionBound) field("corridor").get(b)));
        }
        for (FullSearchScenarios.Scenario s : FullSearchScenarios.Scenario.values()) {
            FullSearchScenarios.Fixture f = FullSearchScenarios.build(s);
            out.add(new Case("ordinary", "FULL_" + s, new NavGridView(f.minY, f.sections), f.startFloor, f.goalFloor,
                    f.caps, f::search));
        }
        return out;
    }

    private static List<Case> random(int from, int to) {
        List<Case> out = new ArrayList<>();
        for (long seed = from; seed <= to; seed++) {
            FloodScenes.BlockFn fn = ShellSearchTest.randomWorld(seed);
            NavGridView grid = FloodScenes.build(fn, ShellSearchTest.R_MINC, ShellSearchTest.R_MAXC);
            Random r = new Random(seed * 31);
            for (int k = 0; k < 6; k++) {
                BlockPos start = ShellSearchTest.randomFloor(fn, r), goal = ShellSearchTest.randomFloor(fn, r);
                if (start == null || goal == null) continue;
                out.add(plain("random", "R" + seed + "." + k, grid, start, goal, ShellSearchTest.caps(2f), null));
            }
        }
        return out;
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field f = PathfinderBenchmark.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    @Test
    void floodingScenes() throws Exception {
        table("flood", flooded());
    }

    @Test
    void ordinaryScenes() throws Exception {
        table("ordinary", ordinary());
    }

    /** The worlds the threshold was chosen on. */
    @Test
    void randomWorlds() throws Exception {
        table("random", random(1, 40));
    }

    /** Worlds the threshold was NOT chosen on. */
    @Test
    void heldOutRandomWorlds() throws Exception {
        table("heldout", random(41, 120));
    }

    private static void table(String file, List<Case> cases) throws IOException {
        final float saved = BlockPathfinder.STRING_PULL_SHELL_SHARE;
        StringBuilder out = new StringBuilder("group\tscene\tnodes\tsearchUs\tparked\treleased\tshare\tplain\tshell"
                + "\tpulled\tauto\tautoRan\tcuts\tpullNodes\tpullUs\n");
        StringBuilder bad = new StringBuilder();
        try {
            for (Case c : cases) {
                float[] cost = new float[3];
                String row = "";
                BlockPathfinder.SHELL_SEARCH = false;
                BlockPathfinder.STRING_PULL_SHELL_SHARE = 2f;
                BlockPathPlan plain = c.search.get();
                String plainCost = plain == null ? "-" : BlockPathfinder.lastWasPartial() ? "partial"
                        : String.format("%.1f", plain.cost());
                BlockPathfinder.SHELL_SEARCH = true;
                for (int arm = 0; arm < 3; arm++) {        // never, always, the default threshold
                    BlockPathfinder.STRING_PULL_SHELL_SHARE =
                            arm == 0 ? 2f : arm == 1 ? 0f : BotCaps.DEFAULT_STRING_PULL_SHELL_SHARE;
                    BlockPathPlan plan = null;
                    long best = Long.MAX_VALUE, bestPull = Long.MAX_VALUE;
                    for (int rep = 0; rep < (c.name.startsWith("ISLAND_BEHIND") ? 1 : 3); rep++) {
                        long t = System.nanoTime();
                        plan = c.search.get();
                        t = System.nanoTime() - t;
                        best = Math.min(best, t);
                        bestPull = Math.min(bestPull, BlockPathfinder.lastPull().nanos);
                    }
                    if (plan == null) break;
                    cost[arm] = plan.cost();
                    final BlockPathfinder.PullStats p = BlockPathfinder.lastPull();
                    if (arm == 0) {
                        row = BlockPathfinder.lastExpansions() + "\t" + best / 1000 + "\t"
                                + BlockPathfinder.lastShellPruned() + "\t" + BlockPathfinder.lastShellReleased()
                                + "\t" + String.format("%.3f", p.shellShare) + "\t" + plainCost;
                    } else if (arm == 1) {
                        row += String.format("\t%.1f\t%.1f", cost[0], cost[1]);
                        row += "\t%AUTO%\t" + p.cuts + "\t" + p.expansions + "\t" + bestPull / 1000;
                        if (cost[1] > cost[0] + 0.001f) bad.append(c.name).append(" dearer\n");
                    } else {
                        if (p.ran && BlockPathfinder.lastShellPruned() == 0) bad.append(c.name).append(": the condition fired\n");
                        row = row.replace("%AUTO%", String.format("%.1f", cost[2]) + "\t" + p.ran);
                    }
                    String wrong = PlanReplay.check(c.grid, c.start, plan, c.caps);
                    if (wrong != null) bad.append(c.name).append(" arm ").append(arm).append(": ").append(wrong).append('\n');
                }
                if (!row.isEmpty()) out.append(c.group).append('\t').append(c.name).append('\t').append(row).append('\n');
            }
        } finally {
            BlockPathfinder.STRING_PULL_SHELL_SHARE = saved;
            BlockPathfinder.SHELL_SEARCH = true;
        }
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build/string-pull-" + file + ".tsv"), out.toString());
        assertEquals("", bad.toString());
        assertTrue(out.length() > 0);
    }
}
