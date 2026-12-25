package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.regionpathfinder.HierarchicalRegionPlan;
import com.orebit.mod.pathfinding.regionpathfinder.RegionCostField;
import com.orebit.mod.pathfinding.regionpathfinder.RegionMineModel;
import com.orebit.mod.pathfinding.regionpathfinder.RegionPathfinder;
import com.orebit.mod.pathfinding.regionpathfinder.RegionPlaceModel;
import com.orebit.mod.worldmodel.hpa.RegionAddress;
import com.orebit.mod.worldmodel.hpa.RegionGrid;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Over flat ground the bot walks, however high the ground is. With the ground as the top layer of a region (y 31, 47,
 * 63) the region field used to read the floor cell's region, all rock, and a bot without tools placed up to 17 blocks
 * to get off the ground it could walk on.
 */
class RegionFieldFlatGroundTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        MiningModel.buildTable();
    }

    @Test
    void theBotWalksAtEveryGroundHeight() {
        for (MiningModel.Tier tier : new MiningModel.Tier[] {MiningModel.Tier.BARE, MiningModel.Tier.IRON}) {
            for (int ground = 24; ground < 40; ground++) {
                ConcurrentHashMap<Long, NavSection[]> world = flat(ground);
                BlockPos from = new BlockPos(16, ground, 40), to = new BlockPos(23, ground, -6);
                MovementContext.InventoryView inv = inventory(tier);
                float walk = search(world, from, to, inv, null, tier + " y " + ground + " without the field").cost();
                RegionCostField field = field(world, from, to, inv);
                BlockPathPlan plan = search(world, from, to, inv, field, tier + " y " + ground);
                assertEquals(0, edits(plan), tier + " y " + ground + ": blocks placed or dug");
                assertEquals(walk, plan.cost(), 0.01f, tier + " y " + ground + ": cost");
            }
        }
    }

    /** The region route starts and ends where the bot walks, not in the rock under it. */
    @Test
    void theRegionRouteStaysAboveTheGround() {
        for (BotCaps caps : new BotCaps[] {BotCaps.DEFAULT, BotCaps.BREAK_PLACE}) {
            for (int ground = 24; ground < 40; ground++) {
                HierarchicalRegionPlan route = HierarchicalRegionPlan.build(RegionGrid.headless(0, flat(ground)), 0,
                        new BlockPos(16, ground, 40), new BlockPos(23, ground, -6), caps, RegionMineModel.DEFAULT);
                String what = "ground " + ground + ", may place " + caps.canPlace();
                assertFalse(route.isFailed(), what);
                assertEquals(4, route.l0Skeleton().size(), what);
                for (int i = 0; i < 4; i++) assertEquals(ground + 1 >> 4, route.l0Skeleton().ry(i), what);
            }
        }
    }

    /** With no detour the field reads what the block search's own octile does: 1, root 2, root 3 per step of 1, 2, 3 axes. */
    @Test
    void theFieldMeasuresDistanceAsTheBlockSearchDoes() {
        BlockPos goal = new BlockPos(2, 32, 2);
        RegionCostField field = field(flat(32), new BlockPos(12, 32, 12), goal, inventory(MiningModel.Tier.IRON));
        int[][] away = {{7, 0, 0}, {0, 7, 0}, {7, 7, 0}, {5, 0, 5}, {4, 4, 4}, {9, 5, 2}, {3, 8, 6}};
        for (int[] d : away) {
            int[] s = d.clone();
            java.util.Arrays.sort(s);
            double octile = s[0] * Math.sqrt(3) + (s[1] - s[0]) * Math.sqrt(2) + s[2] - s[1];
            assertEquals(octile, field.costAt(goal.getX() + d[0], goal.getY() + 1 + d[1], goal.getZ() + d[2]), 0.001,
                    java.util.Arrays.toString(d));
        }
    }

    private static BlockPathPlan search(ConcurrentHashMap<Long, NavSection[]> world, BlockPos from, BlockPos to,
                                        MovementContext.InventoryView inv, RegionCostField field, String what) {
        BlockPathPlan plan = BlockPathfinder.findPath(new NavGridView(0, world), from, to, BotCaps.BREAK_PLACE, null, null,
                inv, BlockPathfinder.MODE_AUTO, null, 0L, field);
        assertNotNull(plan, what);
        return plan;
    }

    private static int edits(BlockPathPlan plan) {
        int n = 0;
        for (int i = 0; i < plan.size(); i++) {
            if (plan.edits(i) != null) n += plan.edits(i).placeCount() + plan.edits(i).breakCount();
        }
        return n;
    }

    /** As PathPlan.regionFieldFor builds it. */
    private static RegionCostField field(ConcurrentHashMap<Long, NavSection[]> world, BlockPos from, BlockPos to,
                                         MovementContext.InventoryView inv) {
        RegionPathfinder.RegionBox box = RegionPathfinder.RegionBox.around(
                RegionAddress.regionX(from.getX(), 0), RegionAddress.regionY(from.getY(), 0, 0),
                RegionAddress.regionZ(from.getZ(), 0), RegionAddress.regionX(to.getX(), 0),
                RegionAddress.regionY(to.getY(), 0, 0), RegionAddress.regionZ(to.getZ(), 0), 3);
        return RegionPathfinder.costToGoalField(RegionGrid.headless(0, world), 0, to, from, true, true,
                BotCaps.BREAK_PLACE.safeFallDistance(), RegionMineModel.from(inv.mining()), RegionPlaceModel.from(inv), box);
    }

    private static MovementContext.InventoryView inventory(MiningModel.Tier tier) {
        int[] tiers = new int[NavBlock.Tool.values().length];
        java.util.Arrays.fill(tiers, tier.ordinal());
        MiningModel.Snapshot mining = MiningModel.snapshot(tiers, BotCaps.UNBREAKABLE, true);
        int removal = mining.ticksFor(NavBlock.descriptorFor(Blocks.COBBLESTONE.defaultBlockState()));
        return new MovementContext.InventoryView(mining, false, 64, removal, MovementContext.PLACE_BASE_COST, 0f, 0);
    }

    private static ConcurrentHashMap<Long, NavSection[]> flat(int ground) {
        NavSection[] column = new NavSection[5];
        for (int s = 0; s < column.length; s++) {
            PalettedContainer<BlockState> states = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            for (int i = 0; i < 4096; i++) {
                if (s * 16 + (i >> 8) <= ground) states.set(i & 15, i >> 8, i >> 4 & 15, Blocks.STONE.defaultBlockState());
            }
            column[s] = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(states, s * 16 > ground, column[s].getTraversalGrid());
        }
        NavSectionBuilder.computeDepth(column);
        ConcurrentHashMap<Long, NavSection[]> world = new ConcurrentHashMap<>();
        for (int cx = -4; cx < 5; cx++) for (int cz = -4; cz < 5; cz++) world.put(NavStore.key(cx, cz), column);
        return world;
    }
}
