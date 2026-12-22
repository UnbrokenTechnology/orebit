package com.orebit.mod.worldmodel.pathing;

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
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * JMH wall-time for the {@link FloodScenes} worlds — the flooding counterpart to
 * {@link PathfinderBenchmark}. Run (mc-1.21 era, active project 1.21.11):
 * {@code ./gradlew :1.21.11:jmh -Pbench=FloodBenchmark [-Pscenario=LAKE,YARD]}.
 *
 * <p>One whole search per op, on a prebuilt read-only grid, no corridor. Setup prints the scene's node
 * count and route cost so a timing run also records the search shape it timed
 * ({@link FloodSceneTableTest} writes the same numbers as a table without JMH).
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 6, time = 2)
@Fork(2) // overridden to forks(0) by BenchmarkRunnerTest (must stay in the bootstrapped-MC JVM)
public class FloodBenchmark {

    @Param({"LAKE", "LAKE_BIG", "LAKE_LADDER", "YARD", "PLATEAU", "ISLAND_AHEAD", "ISLAND_BEHIND",
            "WALLHUG", "FOREST"})
    private String scenario;

    /** String-pulling: the default condition, or off. */
    @Param({"auto", "never"})
    private String pull;

    private static boolean bootstrapped;
    private FloodScenes.Scene scene;
    private NavGridView grid;

    @Setup(Level.Trial)
    public void setup() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
        scene = FloodScenes.all().get(scenario);
        if (scene == null) throw new IllegalArgumentException("unknown scenario: " + scenario);
        grid = scene.build();
        BlockPathfinder.STRING_PULL_SHELL_SHARE = pull.equals("never") ? 2f : BotCaps.DEFAULT_STRING_PULL_SHELL_SHARE;
        BlockPathPlan plan = BlockPathfinder.findPath(grid, scene.start(), scene.goal(), scene.caps(), null);
        System.out.println("[FloodBenchmark] " + scenario + " sanity: found=" + (plan != null)
                + " partial=" + BlockPathfinder.lastWasPartial()
                + " expansions=" + BlockPathfinder.lastExpansions()
                + " cost=" + (plan == null ? "-" : String.format("%.1f", plan.cost()))
                + " planSize=" + (plan == null ? 0 : plan.size()));
    }

    @Benchmark
    public void findPath(Blackhole bh) {
        bh.consume(BlockPathfinder.findPath(grid, scene.start(), scene.goal(), scene.caps(), null));
    }
}
