package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.MovementRegistry;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;
import com.orebit.mod.pathfinding.blockpathfinder.StepEdits;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * {@link BlockPathfinder#SURFACE_RULE} and {@link BlockPathfinder#LOOK_AFTER} may skip work but never a cheaper
 * route. Every scene is searched plain, with the rule, and with the rule and the look at the goal, at greedy
 * weight 1 with exact arrival, where the plain search is the reference price. The hand-made scenes are the ones
 * that broke earlier versions.
 */
class SurfaceRuleTest {

    private static BlockState air;
    private static BlockState stone;
    private static BlockState ladder;
    private final boolean savedRule = BlockPathfinder.SURFACE_RULE;
    private final boolean savedShell = BlockPathfinder.SHELL_SEARCH;
    private final int savedLook = BlockPathfinder.LOOK_AFTER;
    private final int savedStart = BlockPathfinder.RULE_AFTER;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
        MiningModel.buildTable(true, 0);
        air = Blocks.AIR.defaultBlockState();
        stone = Blocks.STONE.defaultBlockState();
        ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.EAST);
    }

    @AfterEach
    void restore() {
        BlockPathfinder.SURFACE_RULE = savedRule;
        BlockPathfinder.LOOK_AFTER = savedLook;
        BlockPathfinder.SHELL_SEARCH = savedShell;
        BlockPathfinder.RULE_AFTER = savedStart;
    }

    /** The case the rule exists for: one price, a fraction of the towers. */
    @Test
    void floatingPlatformCostsTheSameForAFractionOfTheNodes() {
        NavGridView grid = world((x, y, z) -> y == 0 || platform(x, y, z, 20) ? stone : air);
        int[] nodes = samePrice("platform", grid, new BlockPos(8, 0, 8), new BlockPos(8, 20, 8), false);
        assertTrue(nodes[1] * 4 < nodes[0], "nodes without the rule " + nodes[0] + ", with it " + nodes[1]);
        assertTrue(nodes[2] < 200, "nodes with the look at the goal: " + nodes[2]);
    }

    /**
     * In the game nothing confines the search, and its box ends 16 blocks past start and goal: still a quick look.
     * The wider box makes the look run off the loaded chunks, which must not count as a way round.
     */
    @Test
    void theLookSeesPastTheBoxTheGameHandsIn() {
        NavGridView grid = world((x, y, z) -> y == 0 || platform(x, y, z, 30) ? stone : air);
        BotCaps caps = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, false, true, BotCaps.UNBREAKABLE, false, 400_000, 2f);
        for (int margin : new int[] {16, 32}) {
            RegionBound cap = new RegionBound(8 - margin, 8 + margin, -margin, 30 + margin, 8 - margin, 8 + margin);
            BlockPathPlan plan = BlockPathfinder.findPath(grid, new BlockPos(8, 0, 8), new BlockPos(8, 30, 8), caps,
                    null, cap, null, -1, null, 0L, null, 0, 0);
            assertNotNull(plan);
            assertTrue(BlockPathfinder.lastExpansions() < 200, margin + " around: " + BlockPathfinder.lastExpansions());
        }
    }

    /** The game's box ends 16 blocks above the goal too, and open sky just outside it must not count as a way in. */
    @Test
    void theLookSeesOverTheTopOfTheGamesBox() {
        NavGridView grid = world((x, y, z) -> y == 0 || x >= 16 ? stone : air);
        BotCaps caps = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, true, true, BotCaps.UNBREAKABLE, false, 20_000, 2f);
        BlockPathPlan plan = BlockPathfinder.findPath(grid, new BlockPos(8, 0, 8), new BlockPos(24, 4, 8), caps,
                null, new RegionBound(-8, 40, -16, 20, -8, 24), null, -1, null, 0L, null, 1, 2);
        assertNotNull(plan);
        assertFalse(BlockPathfinder.lastWasPartial(), "gave up after " + BlockPathfinder.lastExpansions());
    }

    /** A step up against a face needs one block, not two, so the best tower stands two away from the wall. */
    @Test
    void towerTwoAwayFromAWallIsKept() {
        samePrice("cliff", world((x, y, z) -> y == 0 || (x >= 14 && y <= 12) ? stone : air),
                new BlockPos(4, 0, 8), new BlockPos(16, 12, 8), false);
        samePrice("hanging ladder", world((x, y, z) -> y == 0 || platform(x, y, z, 16) ? stone
                : x == 13 && z == 8 && y >= 8 && y <= 16 ? ladder : air),
                new BlockPos(18, 0, 8), new BlockPos(8, 16, 8), false);
    }

    /** Over a ravine the foot of the next column is lower: a bridge from the tower is not a walk in disguise. */
    @Test
    void towersBesideARavineAreKept() {
        samePrice("ravine", world((x, y, z) -> platform(x, y, z, 22) || y <= (x >= 6 && x <= 9 ? 1 : 10) ? stone : air),
                new BlockPos(2, 10, 8), new BlockPos(8, 22, 8), false);
    }

    /** Ledges, pillars, ladders and dips at random: whatever a tower can meet. */
    @Test
    void randomWorldsCostTheSame() {
        for (int seed = 0; seed < 60; seed++) {
            Random r = new Random(seed);
            int height = 9 + r.nextInt(5);
            int dipX = r.nextInt(16);
            int dipZ = r.nextInt(16);
            boolean dip = r.nextBoolean();
            BlockState[][][] b = new BlockState[24][30][24];
            for (int i = 2 + r.nextInt(4); i > 0; i--) {
                int x = 1 + r.nextInt(17);
                int z = 1 + r.nextInt(17);
                int y = 5 + r.nextInt(height - 2);
                switch (r.nextInt(3)) {
                    case 0 -> { for (int k = 0; k < 4; k++) b[x + k][y][z] = b[x + k][y][z + 1] = stone; }
                    case 1 -> { for (int k = 4; k <= y; k++) b[x][k][z] = stone; }
                    default -> { for (int k = y - 3; k <= y; k++) { b[x][k][z] = stone; b[x + 1][k][z] = ladder; } }
                }
            }
            Blocky at = (x, y, z) -> {
                if (y <= 3) return dip && y > 1 && Math.abs(x - dipX) <= 2 && Math.abs(z - dipZ) <= 2 ? air : stone;
                if (platform(x, y, z, 3 + height)) return stone;
                BlockState s = x >= 0 && x < 24 && z >= 0 && z < 24 && y < 30 ? b[x][y][z] : null;
                return s == null ? air : s;
            };
            int sx = r.nextInt(20);
            int sz = r.nextInt(20);
            int sy = 3 + height - 1;
            while (at.at(sx, sy, sz) != stone) sy--; // stand on the highest block below the platform
            samePrice("seed " + seed, world(at), new BlockPos(sx, sy, sz), new BlockPos(8, 3 + height, 8), false);
        }
    }

    /**
     * The shell search may leave a floor parked and never walk on from it. A tower dropped because "walking there and
     * building up costs no more" was then the only way up, and this platform came out 2% dearer than without the rule.
     */
    @Test
    void towerOverAFloorTheShellSearchParkedIsKept() {
        String[] rows = {".###..", "######", "######", "..###.", "...##."}; // z 4..8, x 5..10
        NavGridView grid = world((x, y, z) -> y == 0 || y == 15 && x >= 5 && x <= 10 && z >= 4 && z <= 8
                && rows[z - 4].charAt(x - 5) == '#' ? stone : air);
        BotCaps caps = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, false, true, BotCaps.UNBREAKABLE, false, 400_000, 2f);
        BlockPathfinder.SHELL_SEARCH = true;
        BlockPathfinder.LOOK_AFTER = 0;
        BlockPathfinder.RULE_AFTER = 1;
        float[] cost = new float[2];
        for (int rule = 0; rule < 2; rule++) {
            BlockPathfinder.SURFACE_RULE = rule == 1;
            BlockPathPlan plan = BlockPathfinder.findPath(grid, new BlockPos(17, 0, 9), new BlockPos(6, 15, 5), caps,
                    null, new RegionBound(-12, 28, 0, 40, -12, 28), null, -1, null, 0L, null, 1, 2);
            assertNotNull(plan);
            cost[rule] = plan.cost();
        }
        assertEquals(cost[0], cost[1], 0.02f);
    }

    /** No tower starts on a slab, so a tower beside it must stay queued for the bot to climb back above the slab. */
    @Test
    void towerBesideASlabFloorIsKept() {
        BlockState slab = Blocks.STONE_SLAB.defaultBlockState();
        samePrice("slab start", world((x, y, z) -> x == 10 && y == 4 && (z == 19 || z == 20) ? slab
                : y < 3 || x == 9 && y == 3 && z == 19 || y == 6 && x >= 3 && x <= 9 && z >= 14 && z <= 20 ? stone : air),
                new BlockPos(10, 4, 19), new BlockPos(8, 6, 20), true);
    }

    /** A ladder beside the box is a way the look at the goal cannot price, so it must leave that to the search. */
    @Test
    void theLookDoesNotSettleForATowerBesideALadder() {
        samePrice("ladder from the ground", world((x, y, z) -> y == 0 || platform(x, y, z, 20) ? stone
                : x == 12 && z == 8 && y <= 20 ? ladder : air), new BlockPos(8, 0, 8), new BlockPos(8, 20, 8), false);
    }

    /** A tower queued as one long edge must reach the bot as single steps, each placing its own block. */
    @Test
    void aJumpedTowerIsHandedOutBlockByBlock() {
        NavGridView grid = world((x, y, z) -> y == 0 || platform(x, y, z, 20) ? stone : air);
        BlockPathfinder.SURFACE_RULE = true;
        BlockPathfinder.RULE_AFTER = 1;
        BlockPathfinder.LOOK_AFTER = 0;
        BlockPathPlan plan = find(grid, new BlockPos(8, 0, 8), new BlockPos(8, 20, 8), false);
        Set<Long> placed = new HashSet<>();
        int tower = 0;
        for (int i = 0; i < plan.size(); i++) {
            if (plan.movement(i) != MovementRegistry.PILLAR) continue;
            tower++;
            StepEdits e = plan.edits(i);
            assertNotNull(e, "tower step " + i + " places nothing");
            assertEquals(1, e.placeCount(), "tower step " + i);
            assertEquals(BlockPos.asLong(plan.waypoint(i).getX(), plan.floorY(i), plan.waypoint(i).getZ()), e.placeAt(0));
            assertTrue(placed.add(e.placeAt(0)), "placed twice at step " + i);
        }
        assertTrue(tower >= 15, "tower steps: " + tower);
    }

    /**
     * Searches all three ways, demands one price, returns the nodes {plain, rule, rule and look}. The rule must be
     * just as free of charge on top of the shell search, which parks floors the rule measures its towers from; only
     * the look may then find a cheaper route than the shell search alone.
     */
    private static int[] samePrice(String name, NavGridView grid, BlockPos start, BlockPos goal, boolean dig) {
        BlockPathfinder.SHELL_SEARCH = true;
        samePrice(name + ", shell", grid, start, goal, dig, true);
        BlockPathfinder.SHELL_SEARCH = false;
        return samePrice(name, grid, start, goal, dig, false);
    }

    private static int[] samePrice(String name, NavGridView grid, BlockPos start, BlockPos goal, boolean dig,
                                   boolean lookMayGain) {
        int[] nodes = new int[3];
        float price = 0f;
        for (int way = 0; way < 3; way++) {
            BlockPathfinder.SURFACE_RULE = way > 0;
            BlockPathfinder.RULE_AFTER = way > 1 ? 256 : 1; // alone, the rule is tried from the first pop
            BlockPathfinder.LOOK_AFTER = way > 1 ? 64 : 0;
            BlockPathPlan plan = find(grid, start, goal, dig);
            assertNotNull(plan, name + ": no route, way " + way);
            if (way == 0) price = plan.cost();
            if (way == 2 && lookMayGain && plan.cost() < price) continue;
            assertEquals(price, plan.cost(), way < 2 ? 0.02f : price * 0.0005f + 0.02f, name + ", way " + way);
            nodes[way] = BlockPathfinder.lastExpansions();
        }
        return nodes;
    }

    private static BlockPathPlan find(NavGridView grid, BlockPos start, BlockPos goal, boolean dig) {
        BotCaps caps = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, true,
                BotCaps.DEFAULT_COST_PER_HITPOINT, dig, true, BotCaps.UNBREAKABLE, false, 400_000, 1f);
        RegionBound box = new RegionBound(-12, 28, 0, 40, -12, 28);
        return BlockPathfinder.findPath(grid, start, goal, caps, box, box, null, -1, null, 0L, null, 0, 0);
    }

    private static boolean platform(int x, int y, int z, int height) {
        return y == height && Math.abs(x - 8) <= 3 && Math.abs(z - 8) <= 3;
    }

    private interface Blocky {
        BlockState at(int x, int y, int z);
    }

    private static NavGridView world(Blocky at) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                NavSection[] column = new NavSection[4];
                for (int s = 0; s < 4; s++) {
                    PalettedContainer<BlockState> states = new PalettedContainer<>(
                            air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                    boolean allAir = true;
                    for (int i = 0; i < 4096; i++) {
                        int x = i & 15;
                        int y = i >> 8;
                        int z = i >> 4 & 15;
                        BlockState b = at.at(cx * 16 + x, s * 16 + y, cz * 16 + z);
                        if (b != air) {
                            states.set(x, y, z, b);
                            allAir = false;
                        }
                    }
                    column[s] = NavSection.create(BlockPos.ZERO);
                    NavSectionBuilder.classifyInto(states, allAir, column[s].getTraversalGrid());
                }
                NavSectionBuilder.computeDepth(column);
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return NavGridView.overSections(0, chunks);
    }
}
