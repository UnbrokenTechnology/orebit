package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Builds the two water fixtures gate 3 added to the JMH suite — {@code ChunkBuildBenchmark}'s {@code OCEAN}
 * terrain and {@code PatchStormBenchmark}'s {@code POND} column — through the production column pipeline,
 * so a broken fixture fails HERE (a cheap JUnit test) rather than at bench time (benches are serialised and
 * expensive, and this branch never ran one). Under the bits layout the ocean's interior water reads SHELL
 * clear and its seabed/surface/face rows read SHELL set, which is exactly what makes the {@code -Pshell} arm
 * price the gather on that terrain.
 */
class BenchFixtureSmokeTest {

    private static boolean bootstrapped;

    @BeforeAll
    static void boot() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void oceanTerrainBuildsAndIsInteriorRich() {
        DepthArm.withLayout(true, () -> {
            PalettedContainer<BlockState>[] terrain = new PalettedContainer[24];
            boolean[] onlyAir = new boolean[24];
            ChunkBuildBenchmark.oceanTerrain(terrain, onlyAir);
            NavSection[] col = new NavSection[24];
            for (int ry = 0; ry < 24; ry++) {
                col[ry] = NavSection.create(new BlockPos(0, -64 + ry * 16, 0));
                NavSectionBuilder.classifyNavtypes(terrain[ry], onlyAir[ry], col[ry].getTraversalGrid(), null);
            }
            for (int ry = 0; ry < 24; ry++) {
                NavSection above = ry + 1 < 24 ? col[ry + 1] : null;
                NavSectionBuilder.computeFlags(col[ry].getTraversalGrid(), onlyAir[ry],
                        (above == null || onlyAir[ry + 1]) ? null : above.getTraversalGrid());
            }
            NavSectionBuilder.computeDepth(col);
            // ry 4..7 are water: an interior cell of ry 5 (column-row 5*16+8) is interior; the first water row
            // (ry 4 row 0, seabed below), the last (ry 7 row 15, air above) and a face cell are shell.
            assertFalse(shell(col, 8, 5 * 16 + 8, 8), "mid-ocean cell is interior");
            assertFalse(shell(col, 8, 4 * 16 + 15, 8), "a section-seam water cell (row 15 under a water row 0) is interior");
            assertFalse(shell(col, 8, 5 * 16, 8), "a section-seam water cell (row 0 over a water row 15) is interior");
            assertTrue(shell(col, 8, 4 * 16, 8), "the seabed row is shell (stone below)");
            assertTrue(shell(col, 8, 7 * 16 + 15, 8), "the surface row is shell (air above)");
            assertTrue(shell(col, 0, 5 * 16 + 8, 8), "an x=0 face cell is shell (lateral off-section)");
            assertTrue(shell(col, 8, 5 * 16 + 8, 15), "a z=15 face cell is shell (lateral off-section)");
        });
    }

    @Test
    void pondColumnBuildsAndTogglesUnderBothLayouts() {
        DepthArm.forBothLayouts(() -> {
            NavSection[] col = PatchStormBenchmark.buildPondColumn();
            // The lake spans x/z 2..13, y 37..44: its centre is interior water, its rim/floor/surface shell.
            if (TraversalGrid.DEPTH_LAYOUT_BITS) {
                assertFalse(shell(col, 8, 40, 8), "lake centre is interior");
                assertTrue(shell(col, 2, 40, 8), "lake rim is shell (dirt/stone beside it)");
                assertTrue(shell(col, 8, 37, 8), "lake floor row is shell");
                assertTrue(shell(col, 8, 44, 8), "lake surface row is shell (air above)");
            }
            // One water->stone->water toggle through the benchmark's op shape must not throw and must
            // leave the centre where it started.
            NavSectionBuilder.patchCell(col[2], col[3], col[1], 8, 40 & 15, 8,
                    net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
            NavSectionBuilder.patchCell(col[2], col[3], col[1], 8, 40 & 15, 8,
                    net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
            if (TraversalGrid.DEPTH_LAYOUT_BITS) {
                assertFalse(shell(col, 8, 40, 8), "lake centre is interior again after the toggle");
                assertFalse(shell(col, 8, 41, 8), "...and so is the cell above it");
            }
            // The standing strata column is still built the same way (no water anywhere in it).
            NavSection[] strata = PatchStormBenchmark.buildStrataColumn();
            assertFalse(NavSectionBuilder.shellWater(com.orebit.mod.worldmodel.navblock.NavBlock.descriptor(
                    (short) strata[2].getTraversalGrid().navtype(8, 40 & 15, 8))), "strata column has no lake");
        });
    }

    private static boolean shell(NavSection[] col, int x, int colY, int z) {
        return TraversalGrid.shell(col[colY >> 4].getTraversalGrid().depthByte(x, colY & 15, z));
    }
}
