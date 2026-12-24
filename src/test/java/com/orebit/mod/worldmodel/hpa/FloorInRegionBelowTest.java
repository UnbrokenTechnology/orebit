package com.orebit.mod.worldmodel.hpa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

/** The floor of a region's bottom cells is the top layer of the region below, and counts as somewhere to stand. */
class FloorInRegionBelowTest {

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void openAirOverGroundIsAirWithGroundBelow() {
        RegionFragments r = build(section(Blocks.AIR, null), section(Blocks.STONE, null));
        assertEquals(RegionFragments.KIND_AIR, r.kind());
        assertTrue(r.groundBelow());
        assertEquals(0, r.fragmentCount());
        assertNotEquals(build(section(Blocks.AIR, null), null).contentSignature(), r.contentSignature());
    }

    @Test
    void theFlagSurvivesSavingAndNeedsNoExtraBits() {
        for (NavSection under : new NavSection[] {null, section(Blocks.STONE, null)}) {
            RegionFragments r = build(section(Blocks.AIR, null), under), back = new RegionFragments();
            byte[] buf = new byte[4];
            assertEquals(6, CostCodec.packRegion(r, buf, 0));
            assertEquals(6, CostCodec.unpackRegion(buf, 0, 16, back));
            assertEquals(under != null, back.groundBelow());
            assertEquals(0, back.avgSolidHardness());
        }
    }

    @Test
    void anAllAirParentKeepsTheGroundUnderItsBottomChildren() {
        for (boolean ground : new boolean[] {false, true}) {
            CostPyramid p = new CostPyramid();
            for (int i = 0; i < 8; i++) {
                int row = p.rowFor(0, i & 1, 2 + (i >> 2), i >> 1 & 1);
                FragmentLeafComputer.computeLeaf(section(Blocks.AIR, null),
                        ground && i >> 2 == 0 ? section(Blocks.STONE, null) : null, p.ensureFragments(0, row));
                p.setBuilt(0, row, true);
            }
            int parent = p.rowFor(1, 0, 1, 0);
            PyramidMerger.combineFragments(p, 1, parent, 0, 1, 0);
            assertEquals(RegionFragments.KIND_AIR, p.fragmentRecord(1, parent).kind());
            assertEquals(ground, p.fragmentRecord(1, parent).groundBelow());
        }
    }

    @Test
    void oneBlockOfGroundIsEnough() {
        assertTrue(build(section(Blocks.AIR, null), section(Blocks.AIR, new BlockPos(3, 15, 9))).groundBelow());
    }

    @Test
    void openAirOverAirOrNothingHasNoGround() {
        NavSection air = section(Blocks.AIR, null);
        assertEquals(RegionFragments.KIND_AIR, build(air, null).kind());
        assertFalse(build(air, null).groundBelow());
        assertFalse(build(air, air).groundBelow());
        assertFalse(build(air, section(Blocks.AIR, new BlockPos(3, 14, 9))).groundBelow());
    }

    @Test
    void aSeabedInTheRegionBelowIsNotStandable() {
        RegionFragments r = build(section(Blocks.WATER, null), section(Blocks.STONE, null));
        assertEquals(RegionFragments.KIND_WATER, r.kind());
        assertFalse(r.groundBelow());
    }

    /** A block hanging in the air already made the region MIXED, but without S. */
    @Test
    void groundBelowMarksAMixedRegionToo() {
        NavSection hanging = section(Blocks.AIR, new BlockPos(8, 15, 8));
        assertEquals(false, build(hanging, null).typeS(0));
        assertEquals(true, build(hanging, section(Blocks.STONE, null)).typeS(0));
    }

    private static RegionFragments build(NavSection section, NavSection under) {
        RegionFragments out = new RegionFragments();
        FragmentLeafComputer.computeLeaf(section, under, out);
        return out;
    }

    /** All {@code fill}, with one stone block at {@code stone} if given. */
    private static NavSection section(Block fill, BlockPos stone) {
        BlockState state = fill.defaultBlockState();
        PalettedContainer<BlockState> states = new PalettedContainer<>(state, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        if (stone != null) states.set(stone.getX(), stone.getY(), stone.getZ(), Blocks.STONE.defaultBlockState());
        NavSection section = NavSection.create(BlockPos.ZERO);
        NavSectionBuilder.classifyInto(states, fill == Blocks.AIR && stone == null, section.getTraversalGrid());
        return section;
    }
}
