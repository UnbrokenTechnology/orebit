package com.orebit.mod.pathfinding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.worldmodel.pathing.NavGridView;
import com.orebit.mod.worldmodel.pathing.NavSection;
import com.orebit.mod.worldmodel.pathing.NavSectionBuilder;
import com.orebit.mod.worldmodel.pathing.NavStore;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * A bot can be on a rung, so a window may end on one. Halfway up a tall ladder in the open there is no floor: the
 * target was then the middle of the region, in the air beside the ladder, which nothing reaches.
 */
class WindowTargetingClimbableTest {

    private static final BlockPos MIDDLE = new BlockPos(7, 0, 7);

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static NavGridView grid(Consumer<PalettedContainer<BlockState>> scene) {
        PalettedContainer<BlockState> states = new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        scene.accept(states);
        NavSection section = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(states, false, section.getTraversalGrid());
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        chunks.put(NavStore.key(0, 0), new NavSection[] {section});
        return NavGridView.overSections(0, chunks);
    }

    private static void column(PalettedContainer<BlockState> s, BlockState rung) {
        for (int y = 0; y < 16; y++) {
            s.set(12, y, 12, rung);
            s.set(13, y, 12, Blocks.STONE.defaultBlockState());
        }
    }

    private static BlockPos nearest(NavGridView grid, boolean climbables, boolean requireFooting) {
        return WindowTargeting.nearestPlace(grid, 0, 15, 0, 15, 0, 15, false, 15, MIDDLE, climbables, requireFooting);
    }

    @Test
    void aRungIsAPlaceToEndUp() {
        assertEquals(new BlockPos(12, 0, 12),
                nearest(grid(s -> column(s, Blocks.LADDER.defaultBlockState())), true, true));
        assertEquals(new BlockPos(12, 0, 12),
                nearest(grid(s -> column(s, Blocks.TWISTING_VINES_PLANT.defaultBlockState())), true, true));
    }

    @Test
    void aRungBeatsTheAirBesideIt() {
        assertEquals(new BlockPos(12, 0, 12),
                nearest(grid(s -> column(s, Blocks.LADDER.defaultBlockState())), true, false));
    }

    @Test
    void groundBeatsANearerVine() {
        NavGridView g = grid(s -> {
            s.set(8, 6, 7, Blocks.TWISTING_VINES_PLANT.defaultBlockState());
            s.set(1, 2, 1, Blocks.STONE.defaultBlockState());
        });
        assertEquals(new BlockPos(1, 2, 1), nearest(g, true, true));
    }

    @Test
    void aFallDoesNotEndOnARung() {
        assertNull(nearest(grid(s -> column(s, Blocks.LADDER.defaultBlockState())), false, true));
    }
}
