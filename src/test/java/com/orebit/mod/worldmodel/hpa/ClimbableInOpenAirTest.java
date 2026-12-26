package com.orebit.mod.worldmodel.hpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.worldmodel.pathing.NavSection;
import com.orebit.mod.worldmodel.pathing.NavSectionBuilder;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/** A region holding only air and something to climb is a place the bot can be, not open air it falls through. */
class ClimbableInOpenAirTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aColumnInAnOtherwiseEmptyRegionMakesItMixed() {
        for (Block b : new Block[] {Blocks.LADDER, Blocks.VINE, Blocks.CAVE_VINES_PLANT, Blocks.SCAFFOLDING}) {
            NavSection section = section(b);
            RegionFragments r = new RegionFragments();
            FragmentLeafComputer.computeLeaf(section, null, r);
            assertEquals(RegionFragments.KIND_MIXED, r.kind(), b + ": kind");
            assertEquals(1, r.fragmentCount(), b + ": one open area");
            assertTrue(r.typeS(0), b + ": the bot can be there");
            // finding a cell's area must agree with the stored record
            assertEquals(0, FragmentLeafComputer.fragmentContaining(section, 2, 9, 2), b + ": air beside it");
            byte[] labels = new byte[4096];
            FragmentLeafComputer.labelFragments(section, labels);
            for (byte l : labels) assertEquals(0, l, b + ": label");
        }
    }

    @Test
    void plainAirIsStillAir() {
        NavSection section = section(Blocks.AIR);
        RegionFragments r = new RegionFragments();
        FragmentLeafComputer.computeLeaf(section, null, r);
        assertEquals(RegionFragments.KIND_AIR, r.kind());
        assertEquals(-1, FragmentLeafComputer.fragmentContaining(section, 2, 9, 2));
    }

    private static NavSection section(Block column) {
        BlockState air = Blocks.AIR.defaultBlockState();
        PalettedContainer<BlockState> states = new PalettedContainer<>(air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        for (int y = 0; y < 16; y++) states.set(15, y, 8, column.defaultBlockState());
        NavSection section = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(states, column == Blocks.AIR, section.getTraversalGrid());
        return section;
    }
}
