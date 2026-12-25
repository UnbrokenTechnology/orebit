package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.MovementRegistry;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.phys.AABB;

/**
 * Sharing a cell with a block that covers part of it. The search looks at the feet cell and the head cell on their
 * own, so what it lets in must be thin enough that no two of them, on any walls, can close the way together.
 */
class WallPlateFitTest {

    private static final double BODY = 0.6;
    private static final BotCaps WALK = caps(false, false);
    private static final BotCaps DIG_AND_PLACE = caps(true, true);
    private static BlockState AIR; // set after the bootstrap
    private static final int Z = 8;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        AIR = Blocks.AIR.defaultBlockState();
        BlockPathfinder.LOG_TIMING = false;
        MiningModel.buildTable(true, 0);
    }

    private static BotCaps caps(boolean dig, boolean place) {
        return new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL, false,
                BotCaps.DEFAULT_COST_PER_HITPOINT, dig, place, 100, false, BotCaps.DEFAULT_MAX_NODES, 1.0f, false);
    }

    /** Every ladder, open trapdoor and door of the game, feet against head: a body always fits between them. */
    @Test
    void noTwoPlatesCloseTheWay() {
        List<AABB> plates = new ArrayList<>();
        for (Block block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            for (BlockState s : block.getStateDefinition().getPossibleStates()) {
                boolean plate = block instanceof LadderBlock || block instanceof DoorBlock
                        || block instanceof TrapDoorBlock && s.getValue(BlockStateProperties.OPEN);
                if (!plate) continue;
                for (AABB box : s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs()) {
                    if (!plates.contains(box)) plates.add(box);
                }
            }
        }
        assertEquals(4, plates.size(), "one plate per wall, all of one thickness: " + plates);
        for (AABB a : plates) {
            for (AABB b : plates) {
                assertTrue(gap(a.minX, a.maxX, b.minX, b.maxX) >= BODY, a + " and " + b);
                assertTrue(gap(a.minZ, a.maxZ, b.minZ, b.maxZ) >= BODY, a + " and " + b);
            }
        }
    }

    /** The room left on one axis; a box reaching across the whole cell does not narrow that axis. */
    private static double gap(double lo1, double hi1, double lo2, double hi2) {
        double lo = 0, hi = 1;
        for (double[] b : new double[][] {{lo1, hi1}, {lo2, hi2}}) {
            if (b[1] - b[0] >= 1) continue;
            if (b[0] == 0) lo = Math.max(lo, b[1]);
            else hi = Math.min(hi, b[0]);
        }
        return hi - lo;
    }

    @Test
    void walksPastLaddersOnOppositeWalls() {
        BlockPathPlan plan = walk(tunnel(ladder(Direction.NORTH), ladder(Direction.SOUTH)));
        assertNotNull(plan, "10/16 is left between them");
        assertNoEdits(plan);
    }

    /** One pod leaves room to walk past, two on opposite walls do not. The search does not tell them apart, so it must
     *  take neither. */
    @Test
    void aCocoaPodIsAWall() {
        assertEquals(null, walk(tunnel(cocoa(Direction.NORTH), cocoa(Direction.SOUTH))), "the pods close the way");
        assertEquals(null, walk(tunnel(cocoa(Direction.NORTH), AIR)), "no single pod either");
    }

    @Test
    void aLadderAcrossTheWayIsAWall() {
        assertEquals(null, walk(tunnel(AIR, ladder(Direction.WEST))), "the plate is on the side the bot comes from");
        assertEquals(null, walk(tunnel(AIR, ladder(Direction.NORTH)
                .setValue(BlockStateProperties.WATERLOGGED, true))), "a waterlogged one is water");
    }

    /** town#100: the lowest rung is right above the head of a bot in a shaft. It places one block and climbs. */
    @Test
    void aRungOverheadIsNotBroken() {
        PalettedContainer<BlockState> s = rock();
        for (int y = 3; y <= 10; y++) s.set(8, y, Z, y < 5 ? AIR : ladder(Direction.NORTH));
        for (int x = 8; x <= 11; x++) for (int y = 11; y <= 13; y++) s.set(x, y, Z, AIR);
        BlockPathPlan plan = BlockPathfinder.findPath(view(s), new BlockPos(8, 2, Z), new BlockPos(11, 10, Z),
                DIG_AND_PLACE);
        assertNotNull(plan);
        int broken = 0, placed = 0, climbs = 0;
        for (int i = 0; i < plan.size(); i++) {
            if (plan.edits(i) != null) {
                broken += plan.edits(i).breakCount();
                placed += plan.edits(i).placeCount();
            }
            if (plan.movement(i) == MovementRegistry.CLIMB) climbs++;
        }
        assertEquals(0, broken, "the ladder stays whole");
        assertEquals(1, placed, "one block to reach the lowest rung");
        assertTrue(climbs >= 6, "climbs it; climbs " + climbs);
    }

    /** A jump over a gap is not started under a rung: the feet would be caught by the ladder. */
    @Test
    void noRunningJumpIntoALadder() {
        assertNotNull(jump(AIR), "the gap itself can be jumped");
        assertEquals(null, jump(ladder(Direction.NORTH)));
    }

    private static BlockPathPlan jump(BlockState head) {
        PalettedContainer<BlockState> s = rock();
        for (int x = 4; x <= 9; x++) for (int y = 3; y <= 7; y++) s.set(x, y, Z, AIR);
        for (int x = 5; x <= 6; x++) for (int y = 0; y <= 2; y++) s.set(x, y, Z, AIR);
        s.set(4, 4, Z, head);
        return BlockPathfinder.findPath(view(s), new BlockPos(4, 2, Z), new BlockPos(9, 2, Z), WALK);
    }

    private static BlockState ladder(Direction wall) {
        return Blocks.LADDER.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, wall.getOpposite());
    }

    private static BlockState cocoa(Direction wall) {
        return Blocks.COCOA.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, wall)
                .setValue(BlockStateProperties.AGE_2, 1);
    }

    /** A bedrock tunnel along x, two high and one wide, with {@code feet} and {@code head} in its middle column. */
    private static NavGridView tunnel(BlockState feet, BlockState head) {
        PalettedContainer<BlockState> s = rock();
        for (int x = 4; x <= 12; x++) for (int y = 3; y <= 4; y++) s.set(x, y, Z, AIR);
        s.set(8, 3, Z, feet);
        s.set(8, 4, Z, head);
        return view(s);
    }

    private static BlockPathPlan walk(NavGridView grid) {
        BlockPathPlan plan = BlockPathfinder.findPath(grid, new BlockPos(4, 2, Z), new BlockPos(12, 2, Z), WALK);
        return BlockPathfinder.lastWasPartial() ? null : plan;
    }

    private static void assertNoEdits(BlockPathPlan plan) {
        for (int i = 0; i < plan.size(); i++) {
            assertTrue(plan.edits(i) == null
                    || plan.edits(i).breakCount() + plan.edits(i).placeCount() == 0, "nothing is broken or placed");
        }
    }

    private static PalettedContainer<BlockState> rock() {
        PalettedContainer<BlockState> s = new PalettedContainer<>(AIR,
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int i = 0; i < 4096; i++) s.set(i & 15, i >> 8, i >> 4 & 15, Blocks.BEDROCK.defaultBlockState());
        return s;
    }

    private static NavGridView view(PalettedContainer<BlockState> s) {
        NavSection section = NavSection.create(BlockPos.ZERO), air = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(s, false, section.getTraversalGrid());
        NavSectionBuilder.classifyInto(new PalettedContainer<>(AIR,
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), true, air.getTraversalGrid());
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        chunks.put(NavStore.key(0, 0), new NavSection[] {section, air, air, air});
        return new NavGridView(0, chunks);
    }
}
