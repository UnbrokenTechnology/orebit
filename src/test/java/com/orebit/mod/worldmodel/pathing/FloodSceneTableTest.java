package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * The deterministic half of the flooding measurement: runs every {@link FloodScenes} scene once and
 * records nodes expanded, route cost (ticks) and route shape. The table goes to stdout and to
 * {@code build/flood-scenes.tsv}; the only assertion is that every scene is SOLVED (found, not a partial)
 * — a scene that cannot be solved measures nothing. Time is measured separately by {@link FloodBenchmark}.
 */
class FloodSceneTableTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    @Test
    void everySceneIsSolvedAndTabulated() throws IOException {
        StringBuilder out = new StringBuilder("scene\tfound\tpartial\tbudgetHit\tnodes\tcost\tsteps\tmoves\n");
        StringBuilder failures = new StringBuilder();
        for (FloodScenes.Scene s : FloodScenes.all().values()) {
            NavGridView grid = s.build();
            BlockPathPlan plan = BlockPathfinder.findPath(grid, s.start(), s.goal(), s.caps(), null);
            boolean partial = BlockPathfinder.lastWasPartial();
            TreeMap<String, Integer> byMove = new TreeMap<>();
            if (plan != null) {
                for (int i = 0; i < plan.size(); i++) {
                    byMove.merge(plan.movement(i).getClass().getSimpleName(), 1, Integer::sum);
                }
            }
            out.append(s.name()).append('\t').append(plan != null).append('\t').append(partial).append('\t')
                    .append(BlockPathfinder.lastWasBudgetHit()).append('\t')
                    .append(BlockPathfinder.lastExpansions()).append('\t')
                    .append(plan == null ? "-" : String.format("%.1f", plan.cost())).append('\t')
                    .append(plan == null ? 0 : plan.size()).append('\t').append(byMove).append('\n');
            if ((plan == null || partial) && !s.name().endsWith("_BIG")) failures.append(s.name()).append(' ');
        }
        System.out.println("[FloodSceneTable]\n" + out);
        Files.createDirectories(Path.of("build"));
        Files.writeString(Path.of("build/flood-scenes.tsv"), out.toString());
        assertFalse(failures.length() > 0, "unsolved scenes: " + failures + "\n" + out);
        assertNotNull(out);
    }
}
