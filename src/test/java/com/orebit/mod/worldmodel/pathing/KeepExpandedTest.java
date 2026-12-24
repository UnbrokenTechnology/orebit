package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.PlanReplay;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;

/** {@link BlockPathfinder#KEEP_EXPANDED} and {@link BlockPathfinder#REOPEN_MIN_GAIN} on whole searches. */
class KeepExpandedTest {

    private static final float JUMP = BlockPathfinder.REOPEN_MIN_GAIN;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MiningModel.buildTable();
    }

    @AfterEach
    void restore() {
        BlockPathfinder.KEEP_EXPANDED = true;
        BlockPathfinder.REOPEN_MIN_GAIN = JUMP;
    }

    /** The limit is the length of a jump on level ground, by vanilla's own arithmetic. */
    @Test
    void theLimitIsOneJump() {
        double y = 0, v = 0.42;
        int ticks = 0;
        do {
            y += v;
            v = (v - 0.08) * 0.98;
            ticks++;
        } while (y > 0);
        assertEquals(ticks, JUMP);
    }

    /** Random land, half of it with digging and placing: no route lost, every route valid, less work, about as cheap. */
    @Test
    void lessWorkForTheSameRoutesOnRandomLand() {
        long[] steps = new long[2];
        double[] cost = new double[2];
        int routes = 0;
        for (int seed = 1; seed <= 30; seed++) {
            FloodScenes.BlockFn world = ShellScanTest.randomLand(seed);
            NavGridView g = FloodScenes.build(world, -3, 2);
            Random r = new Random(seed * 31L);
            for (int k = 0; k < 4; k++) {
                BlockPos from = ShellScanTest.randomFloor(world, r), to = ShellScanTest.randomFloor(world, r);
                BotCaps caps = k % 2 == 0 ? FloodScenes.MOVE_CAPS : BotCaps.BREAK_PLACE;
                String what = "land " + seed + "." + k;
                BlockPathPlan off = search(g, from, to, caps, false);
                int offSteps = BlockPathfinder.lastExpansions();
                BlockPathPlan on = search(g, from, to, caps, true);
                steps[0] += offSteps;
                steps[1] += BlockPathfinder.lastExpansions();
                if (on != null) assertNull(PlanReplay.check(g, from, on, caps), what);
                if (off == null) continue;
                assertNotNull(on, what);
                routes++;
                cost[0] += off.cost();
                cost[1] += on.cost();
            }
        }
        assertTrue(routes > 60, "routes " + routes);
        assertTrue(steps[1] < steps[0], steps[1] + " steps, without the rule " + steps[0]);
        assertTrue(cost[1] <= 1.01 * cost[0], cost[1] + " ticks, without the rule " + cost[0]);
    }

    /** A higher limit reopens less: with none at all the search does the least work. */
    @Test
    void theLimitDecidesHowMuchIsRepeated() {
        long atJump = 0, never = 0;
        for (int seed = 1; seed <= 12; seed++) {
            Random r = new Random(seed * 7919L);
            FloodScenes.BlockFn world = ShellScanTest.deepWater(r);
            NavGridView g = FloodScenes.build(world);
            BlockPos from = ShellScanTest.randomWater(world, r), to = ShellScanTest.randomWater(world, r);
            BlockPathfinder.REOPEN_MIN_GAIN = JUMP;
            search(g, from, to, FloodScenes.MOVE_CAPS, true);
            atJump += BlockPathfinder.lastExpansions();
            BlockPathfinder.REOPEN_MIN_GAIN = Float.POSITIVE_INFINITY;
            search(g, from, to, FloodScenes.MOVE_CAPS, true);
            never += BlockPathfinder.lastExpansions();
        }
        assertTrue(never < atJump, never + " with no reopening, " + atJump + " at one jump");
    }

    private static BlockPathPlan search(NavGridView g, BlockPos from, BlockPos to, BotCaps caps, boolean keep) {
        BlockPathfinder.KEEP_EXPANDED = keep;
        BlockPathPlan plan = BlockPathfinder.findPath(g, from, to, caps, null);
        return BlockPathfinder.lastWasPartial() ? null : plan;
    }
}
