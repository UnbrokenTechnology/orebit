package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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
 * Correctness harness for the parallel depth byte, under BOTH low-nibble layouts
 * ({@link TraversalGrid#DEPTH_LAYOUT_BITS}; docs/Optimizations/09_depth_nibbles.md, gate 1 of
 * DESIGN-water-surface-flood.md):
 * <ul>
 *   <li><b>NIBBLE layout</b> — every cell's stored {@code floorGap} / {@code runUp} must equal a brute-force
 *       scan over the column's resident navtypes.</li>
 *   <li><b>BITS layout</b> — every cell's low nibble must equal an independent brute-force oracle:
 *       {@code STANDABLE_BELOW == standable(y-1)}, {@code DEEP_4 == the four cells below are all built and
 *       scan-transparent}, {@code DEEP_14 == the same over fourteen}, bit 1 == 0; the UNKNOWN pair never
 *       appears on a built column; {@code runUp} keeps its own oracle. The oracle counts for itself — it
 *       shares only the ONE transparency predicate ({@link NavSectionBuilder#scanTransparent}), which is the
 *       point: the definition must not drift between builder, patch and test.</li>
 * </ul>
 * Each layout is checked after the column build, after targeted {@code patchCell} mutations (placing /
 * removing floors mid-column, at both vertical-seam rows, at the world edges), and after a random patch
 * storm. The fixture deliberately includes a FENCE floor (collision but NOT standable — transparent to the
 * scan), water (not standable, NOT transparent under the bits predicate), a LADDER (a non-passable climbable
 * — transparent), a VINE (a passable climbable — the hangable stop, NOT transparent), lava, a floor
 * straddling a section seam, and an air span longer than the 14-cell window (the saturation case). The
 * storm palette carries the same classes so the patch repair meets every transition. The unswept-grid
 * contract (UNKNOWN or exact, never a fabricated claim) is pinned for both layouts.
 */
class DepthNibbleTest {

    private static boolean bootstrapped;

    @BeforeAll
    static void boot() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
    }

    private static final int SECTIONS = 4; // y 0..63

    /**
     * Build the fixture column (column-form: navtypes → overscan flags → depth sweep) under the CURRENT
     * layout. Strata (uniform across x,z except the named feature columns): bedrock y0, stone y1..8, air
     * y9..30 (a >14 window — saturation), stone floor y31 (straddling reads across the y=31/32 seam), air
     * above; feature column (5,5): an oak FENCE at y=20 (collision, non-standable) and water at y=40;
     * feature column (10,3): stone at y=15 and y=16 (a floor pair exactly on the seam); feature column
     * (7,9): a VINE at y=35 (passable climbable — a scan STOP, not transparent); feature column (12,12): a
     * LADDER at y=22 (non-passable climbable — transparent); feature column (3,13): LAVA at y=45.
     */
    private NavSection[] buildColumn() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState fence = Blocks.OAK_FENCE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState vine = Blocks.VINE.defaultBlockState();
        BlockState ladder = Blocks.LADDER.defaultBlockState();
        BlockState lava = Blocks.LAVA.defaultBlockState();

        NavSection[] sections = new NavSection[SECTIONS];
        boolean[] allAir = new boolean[SECTIONS];
        for (int i = 0; i < SECTIONS; i++) {
            PalettedContainer<BlockState> states = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            boolean any = false;
            for (int ly = 0; ly < 16; ly++) {
                int y = i * 16 + ly;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        BlockState s = air;
                        if (y == 0) s = bedrock;
                        else if (y >= 1 && y <= 8) s = stone;
                        else if (y == 31) s = stone;
                        if (x == 5 && z == 5) {
                            if (y == 20) s = fence;
                            else if (y == 40) s = water;
                        }
                        if (x == 10 && z == 3 && (y == 15 || y == 16)) s = stone;
                        if (x == 7 && z == 9 && y == 35) s = vine;
                        if (x == 12 && z == 12 && y == 22) s = ladder;
                        if (x == 3 && z == 13 && y == 45) s = lava;
                        if (s != air) {
                            states.set(x, ly, z, s);
                            any = true;
                        }
                    }
                }
            }
            sections[i] = NavSection.create(BlockPos.ZERO);
            allAir[i] = NavSectionBuilder.classifyNavtypes(states, !any, sections[i].getTraversalGrid(), null);
        }
        for (int i = 0; i < SECTIONS; i++) {
            NavSection above = i + 1 < SECTIONS ? sections[i + 1] : null;
            NavSectionBuilder.computeFlags(sections[i].getTraversalGrid(), allAir[i],
                    (above == null || allAir[i + 1]) ? null : above.getTraversalGrid());
        }
        NavSectionBuilder.computeDepth(sections);
        return sections;
    }

    /** {@link #buildColumn()} WITHOUT the depth sweep — the single-section-producer regime (all UNKNOWN). */
    private NavSection[] buildColumnNoDepth() {
        NavSection[] sections = buildColumn();
        for (NavSection s : sections) {
            java.util.Arrays.fill(s.getTraversalGrid().depthRaw(), TraversalGrid.DEPTH_UNKNOWN_BYTE);
        }
        return sections;
    }

    // ---- Brute-force references (the §2 definitions, straight off the resident navtypes) ------------

    private static long descriptor(NavSection[] col, int x, int y, int z) {
        return NavBlock.descriptor((short) col[y >> 4].getTraversalGrid().navtype(x, y & 15, z));
    }

    private static boolean standable(NavSection[] col, int x, int y, int z) {
        return NavBlock.isStandable(descriptor(col, x, y, z));
    }

    private static int navtype(NavSection[] col, int x, int y, int z) {
        return col[y >> 4].getTraversalGrid().navtype(x, y & 15, z);
    }

    private static int bruteFloorGap(NavSection[] col, int x, int y, int z) {
        int gap = 0;
        for (int wy = y - 1; wy >= 0; wy--) {
            if (gap >= TraversalGrid.DEPTH_SAT) return TraversalGrid.DEPTH_SAT;
            if (standable(col, x, wy, z)) return gap;
            gap++;
        }
        return Math.min(gap + TraversalGrid.DEPTH_SAT, TraversalGrid.DEPTH_SAT); // nothing below minY is standable
    }

    private static int bruteRunUp(NavSection[] col, int x, int y, int z) {
        int nav = navtype(col, x, y, z);
        int run = 0;
        int top = SECTIONS * 16 - 1;
        for (int wy = y + 1; wy <= top && run < TraversalGrid.DEPTH_SAT; wy++) {
            if (navtype(col, x, wy, z) != nav) break;
            run++;
        }
        return run;
    }

    /**
     * The BITS-layout oracle for one cell's low nibble, counted independently: bit 0 iff the cell directly
     * below exists and is standable; bit 2 iff the four cells below all exist (are built — nothing below
     * y=0 is) and are scan-transparent; bit 3 the same over fourteen; bit 1 always 0 (gate 1).
     */
    private static int bruteDepthBits(NavSection[] col, int x, int y, int z) {
        int bits = 0;
        if (y - 1 >= 0 && standable(col, x, y - 1, z)) bits |= TraversalGrid.STANDABLE_BELOW;
        int transparent = 0;
        for (int wy = y - 1; wy >= 0 && transparent < TraversalGrid.DEEP_14_ROWS; wy--) {
            if (!NavSectionBuilder.scanTransparent(descriptor(col, x, wy, z))) break;
            transparent++;
        }
        if (transparent >= TraversalGrid.DEEP_4_ROWS) bits |= TraversalGrid.DEEP_4;
        if (transparent >= TraversalGrid.DEEP_14_ROWS) bits |= TraversalGrid.DEEP_14;
        return bits;
    }

    private void assertColumnExact(NavSection[] col, String when) {
        boolean bits = TraversalGrid.DEPTH_LAYOUT_BITS;
        for (int y = 0; y < SECTIONS * 16; y++) {
            TraversalGrid g = col[y >> 4].getTraversalGrid();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (bits) {
                        int low = g.depthByte(x, y & 15, z) & 0x0F;
                        assertFalse(TraversalGrid.depthUnknown(low),
                                when + ": UNKNOWN pair on a built column at (" + x + "," + y + "," + z + ")");
                        assertEquals(bruteDepthBits(col, x, y, z), low,
                                when + ": depth bits(" + x + "," + y + "," + z + ")");
                    } else {
                        assertEquals(bruteFloorGap(col, x, y, z), g.floorGap(x, y & 15, z),
                                when + ": floorGap(" + x + "," + y + "," + z + ")");
                    }
                    assertEquals(bruteRunUp(col, x, y, z), g.runUp(x, y & 15, z),
                            when + ": runUp(" + x + "," + y + "," + z + ")");
                }
            }
        }
    }

    private void patch(NavSection[] col, int x, int y, int z, BlockState state) {
        int si = y >> 4;
        NavSection above = si + 1 < SECTIONS ? col[si + 1] : null;
        NavSection below = si > 0 ? col[si - 1] : null;
        NavSectionBuilder.patchCell(col[si], above, below, x, y & 15, z, state);
    }

    // ---- The fixture's predicate classes really are what the oracle assumes -------------------------

    @Test
    void fixtureCoversEveryTransparencyClass() {
        NavSection[] col = buildColumn();
        assertFalse(NavSectionBuilder.scanTransparent(descriptor(col, 5, 8, 5)), "stone is a landing stop");
        assertTrue(NavSectionBuilder.scanTransparent(descriptor(col, 5, 20, 5)), "a fence is stepped through");
        assertFalse(NavSectionBuilder.scanTransparent(descriptor(col, 5, 40, 5)), "water is not certified air");
        assertFalse(NavSectionBuilder.scanTransparent(descriptor(col, 7, 35, 9)), "a vine is the hangable stop");
        assertTrue(NavSectionBuilder.scanTransparent(descriptor(col, 12, 22, 12)), "a ladder is stepped through");
        assertFalse(NavSectionBuilder.scanTransparent(descriptor(col, 3, 45, 13)), "lava is not certified air");
        assertTrue(NavSectionBuilder.scanTransparent(descriptor(col, 8, 25, 8)), "air is transparent");
    }

    // ---- NIBBLE layout (DEPTH_LAYOUT_BITS == false) ---------------------------------------------------

    @Test
    void buildMatchesBruteForce() {
        DepthArm.withLayout(false, () -> assertColumnExact(buildColumn(), "nibble: after build"));
    }

    @Test
    void unsweptGridStaysUnknownOrExactUnderPatches() {
        DepthArm.withLayout(false, this::unsweptGridStaysUnknownOrExactBody);
    }

    @Test
    void patchesStayExactIncludingSeams() {
        DepthArm.withLayout(false, () -> patchesStayExactIncludingSeamsBody("nibble"));
    }

    @Test
    void randomPatchStormStaysExact() {
        DepthArm.withLayout(false, () -> randomPatchStormStaysExactBody("nibble"));
    }

    // ---- BITS layout (DEPTH_LAYOUT_BITS == true) ------------------------------------------------------

    @Test
    void bitsBuildMatchesBruteForce() {
        DepthArm.withLayout(true, () -> assertColumnExact(buildColumn(), "bits: after build"));
    }

    @Test
    void bitsUnsweptGridStaysUnknownOrExactUnderPatches() {
        DepthArm.withLayout(true, this::unsweptGridStaysUnknownOrExactBody);
    }

    @Test
    void bitsPatchesStayExactIncludingSeams() {
        DepthArm.withLayout(true, () -> patchesStayExactIncludingSeamsBody("bits"));
    }

    @Test
    void bitsRandomPatchStormStaysExact() {
        DepthArm.withLayout(true, () -> randomPatchStormStaysExactBody("bits"));
    }

    /** BITS layout: the world-bottom row carries NO seed claim — nothing below the built column is counted. */
    @Test
    void bitsBottomRowMakesNoClaim() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            TraversalGrid g = col[0].getTraversalGrid();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(0, g.depthByte(x, 0, z) & 0x0F, "row 0 low nibble at (" + x + ",0," + z + ")");
                }
            }
            // The first row over the 22-cell air span (y 9..30): DEEP_4 set from y=13, DEEP_14 from y=23.
            assertEquals(TraversalGrid.STANDABLE_BELOW, col[0].getTraversalGrid().depthByte(8, 9, 8) & 0x0F);
            assertEquals(0, col[0].getTraversalGrid().depthByte(8, 12, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, col[0].getTraversalGrid().depthByte(8, 13, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, col[1].getTraversalGrid().depthByte(8, 22 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.DEEP_14,
                    col[1].getTraversalGrid().depthByte(8, 23 & 15, 8) & 0x0F);
        });
    }

    // ---- Shared bodies (run under whichever layout the caller pinned) ---------------------------------

    private void unsweptGridStaysUnknownOrExactBody() {
        // The single-section-producer regime (classifyInto fixtures, no computeDepth): every cell starts
        // UNKNOWN, and patchCell's maintenance must never fabricate a stale claim there — after a patch,
        // each touched cell holds either UNKNOWN (no claim) or the brute-force-exact value.
        boolean bits = TraversalGrid.DEPTH_LAYOUT_BITS;
        NavSection[] col = buildColumnNoDepth();
        for (int y = 0; y < SECTIONS * 16; y += 7) {
            TraversalGrid g = col[y >> 4].getTraversalGrid();
            assertTrue(TraversalGrid.depthUnknown(g.depthByte(3, y & 15, 3)));
            assertEquals(TraversalGrid.DEPTH_UNKNOWN, g.floorGap(3, y & 15, 3));
            assertEquals(TraversalGrid.DEPTH_UNKNOWN, g.runUp(3, y & 15, 3));
        }
        patch(col, 4, 20, 4, Blocks.STONE.defaultBlockState());
        patch(col, 4, 20, 4, Blocks.AIR.defaultBlockState());
        for (int y = 0; y < SECTIONS * 16; y++) {
            TraversalGrid g = col[y >> 4].getTraversalGrid();
            int low = g.depthByte(4, y & 15, 4) & 0x0F;
            int ru = g.runUp(4, y & 15, 4);
            if (bits) {
                if (!TraversalGrid.depthUnknown(low)) {
                    assertEquals(bruteDepthBits(col, 4, y, 4), low, "patched-unswept depth bits y=" + y);
                }
            } else if (low != TraversalGrid.DEPTH_UNKNOWN) {
                assertEquals(bruteFloorGap(col, 4, y, 4), low, "patched-unswept floorGap y=" + y);
            }
            if (ru != TraversalGrid.DEPTH_UNKNOWN) {
                assertEquals(bruteRunUp(col, 4, y, 4), ru, "patched-unswept runUp y=" + y);
            }
        }
    }

    private void patchesStayExactIncludingSeamsBody(String layout) {
        NavSection[] col = buildColumn();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState vine = Blocks.VINE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        // Place a floor mid-air (dirties the gaps above it and the runs below it), then remove it.
        patch(col, 4, 20, 4, stone);
        assertColumnExact(col, layout + ": after mid-air place");
        patch(col, 4, 20, 4, air);
        assertColumnExact(col, layout + ": after mid-air remove");

        // Seam rows: a change at ly=15 propagates its floorGap upward into the section above; one at ly=0
        // propagates its runUp downward into the section below.
        patch(col, 7, 15, 7, stone);
        assertColumnExact(col, layout + ": after ly=15 place");
        patch(col, 7, 16, 7, stone);
        assertColumnExact(col, layout + ": after ly=0 place");
        patch(col, 7, 15, 7, air);
        assertColumnExact(col, layout + ": after ly=15 remove");
        patch(col, 7, 16, 7, air);
        assertColumnExact(col, layout + ": after ly=0 remove");

        // Remove an existing floor (the y=31 plane at one column) — landings shift a whole window down.
        patch(col, 2, 31, 2, air);
        assertColumnExact(col, layout + ": after floor remove");

        // World-bottom and world-top edges.
        patch(col, 9, 1, 9, air);
        assertColumnExact(col, layout + ": after y=1 remove");
        patch(col, 9, 63, 9, stone);
        assertColumnExact(col, layout + ": after top place");

        // Transparency-only transitions (standability unchanged): a vine and water appearing in an air
        // span split a transparent run without adding a floor — the bits repair's own case, a no-op for
        // the nibble; then removing them re-joins the run.
        patch(col, 6, 25, 6, vine);
        assertColumnExact(col, layout + ": after vine place");
        patch(col, 6, 12, 6, water);
        assertColumnExact(col, layout + ": after water place");
        patch(col, 6, 25, 6, air);
        assertColumnExact(col, layout + ": after vine remove");
        patch(col, 6, 12, 6, air);
        assertColumnExact(col, layout + ": after water remove");
        // A vine exactly on a seam row, and one just under a floor — the walk's seam crossing and the
        // first-non-transparent early-out in the same column.
        patch(col, 11, 47, 11, vine);
        assertColumnExact(col, layout + ": after seam vine place");
        patch(col, 11, 30, 11, vine);
        assertColumnExact(col, layout + ": after under-floor vine place");
        patch(col, 11, 47, 11, air);
        patch(col, 11, 30, 11, air);
        assertColumnExact(col, layout + ": after vine cleanup");
    }

    private void randomPatchStormStaysExactBody(String layout) {
        NavSection[] col = buildColumn();
        BlockState[] states = {
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                Blocks.OAK_FENCE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(),
                Blocks.VINE.defaultBlockState(),
                Blocks.LADDER.defaultBlockState(),
                Blocks.LAVA.defaultBlockState(),
        };
        Random rng = new Random(1234);
        for (int i = 0; i < 600; i++) {
            patch(col, rng.nextInt(16), rng.nextInt(SECTIONS * 16), rng.nextInt(16),
                    states[rng.nextInt(states.length)]);
        }
        assertColumnExact(col, layout + ": after 600-patch storm");
    }
}
