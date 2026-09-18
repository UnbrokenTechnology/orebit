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
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Correctness harness for the parallel depth byte, under BOTH low-nibble layouts
 * ({@link TraversalGrid#DEPTH_LAYOUT_BITS}; docs/Optimizations/09_depth_nibbles.md, gates 1 and 3 of
 * DESIGN-water-surface-flood.md):
 * <ul>
 *   <li><b>NIBBLE layout</b> — every cell's stored {@code floorGap} / {@code runUp} must equal a brute-force
 *       scan over the column's resident navtypes.</li>
 *   <li><b>BITS layout</b> — every cell's low nibble must equal an independent brute-force oracle:
 *       {@code STANDABLE_BELOW == standable(y-1)}, {@code DEEP_4 == the four cells below are all built and
 *       scan-transparent}, bit 1 == 0 (gate 2 has not written it), and {@code SHELL} (gate 3) == for a
 *       swimmable-water cell, "at least one of the six orthogonal neighbours is not swimmable water" (cells
 *       outside the column — below y=0, above the top, off the 16×16 lateral footprint — count as not water),
 *       0 on every other cell; the UNKNOWN pair never appears on a built column; {@code runUp} keeps its own
 *       oracle. The oracle counts for itself — it shares only the two named predicates
 *       ({@link NavSectionBuilder#scanTransparent}, {@link NavSectionBuilder#shellWater}), which is the point:
 *       the definitions must not drift between builder, patch and test.</li>
 * </ul>
 * Each layout is checked after the column build, after targeted {@code patchCell} mutations (placing /
 * removing floors mid-column, at both vertical-seam rows, at the world edges, and — for SHELL — inside,
 * around and across the seams of water bodies), and after a random patch storm. The fixture deliberately
 * includes a FENCE floor (collision but NOT standable — transparent to the scan), water (not standable, NOT
 * transparent under the bits predicate), a LADDER (a non-passable climbable — transparent), a VINE (a
 * passable climbable — the hangable stop, NOT transparent), lava, a floor straddling a section seam, an
 * air span longer than the 14-cell window, and for SHELL: two water bodies with interior cells (one
 * straddling a section seam), kelp and seagrass inside one (swimmable — interior-capable), a waterlogged
 * fence, a bubble column, a lava cell and an air pocket inside it (each NOT water, so six shell cells
 * around it), a slab on a chunk face, and water on the world-bottom and top rows. The storm palette carries
 * the same classes so the patch repair meets every transition. The unswept-grid contract (UNKNOWN or exact,
 * never a fabricated claim) is pinned for both layouts, and the {@code -Pshell=false} arm's fail-safe (every
 * water cell reads SHELL) is pinned too. The cross-chunk half of SHELL is {@code ShellBitTest}'s.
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

    private static BlockState state(Block b) {
        return b.defaultBlockState();
    }

    private static BlockState wetFence() {
        return Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
    }

    /**
     * Build the fixture column (column-form: navtypes → overscan flags → depth sweep) under the CURRENT
     * layout. Strata (uniform across x,z except the named feature columns): bedrock y0, stone y1..8, air
     * y9..30 (a >14 window — saturation), stone floor y31 (straddling reads across the y=31/32 seam), air
     * above; feature column (5,5): an oak FENCE at y=20 (collision, non-standable) and water at y=40;
     * feature column (10,3): stone at y=15 and y=16 (a floor pair exactly on the seam); feature column
     * (7,9): a VINE at y=35 (passable climbable — a scan STOP, not transparent); feature column (12,12): a
     * LADDER at y=22 (non-passable climbable — transparent); feature column (3,13): LAVA at y=45.
     * <p>Water bodies (gate 3): pool A = x 8..13 / y 33..38 / z 8..13 (a 6³ body with a 4³ interior)
     * holding kelp (10,35,10), seagrass (11,36,11), a waterlogged fence (9,34,12), a bubble column
     * (12,37,9), an air pocket (11,34,9) and lava (12,35,12); pool B = x 1..4 / y 13..18 / z 8..11
     * (straddling the y=15|16 seam, interior x 2..3 / y 14..17 / z 9..10); a slab x 0..2 / y 50..52 /
     * z 0..2 on the chunk corner (its (1,51,1) is interior, its face cells shell); water on the world-bottom
     * row at (14,0,14), on the top row at (14,63,14) and lone on a face at (15,55,7).
     */
    private NavSection[] buildColumn() {
        BlockState air = state(Blocks.AIR);
        BlockState bedrock = state(Blocks.BEDROCK);
        BlockState stone = state(Blocks.STONE);
        BlockState fence = state(Blocks.OAK_FENCE);
        BlockState water = state(Blocks.WATER);
        BlockState vine = state(Blocks.VINE);
        BlockState ladder = state(Blocks.LADDER);
        BlockState lava = state(Blocks.LAVA);
        BlockState kelp = state(Blocks.KELP);
        BlockState seagrass = state(Blocks.SEAGRASS);
        BlockState bubble = state(Blocks.BUBBLE_COLUMN);
        BlockState wetFence = wetFence();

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
                        // Pool A and its guests.
                        if (x >= 8 && x <= 13 && y >= 33 && y <= 38 && z >= 8 && z <= 13) s = water;
                        if (x == 10 && y == 35 && z == 10) s = kelp;
                        if (x == 11 && y == 36 && z == 11) s = seagrass;
                        if (x == 9 && y == 34 && z == 12) s = wetFence;
                        if (x == 12 && y == 37 && z == 9) s = bubble;
                        if (x == 11 && y == 34 && z == 9) s = air;
                        if (x == 12 && y == 35 && z == 12) s = lava;
                        // Pool B, across the seam.
                        if (x >= 1 && x <= 4 && y >= 13 && y <= 18 && z >= 8 && z <= 11) s = water;
                        // The corner slab, the bottom / top / lone-face cells.
                        if (x <= 2 && y >= 50 && y <= 52 && z <= 2) s = water;
                        if (x == 14 && z == 14 && (y == 0 || y == 63)) s = water;
                        if (x == 15 && y == 55 && z == 7) s = water;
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

    /** Swimmable water at a cell of the column; anything outside the column (below y=0, above the top, off
     *  the lateral footprint) is NOT water. */
    private static boolean water(NavSection[] col, int x, int y, int z) {
        if (x < 0 || x > 15 || z < 0 || z > 15 || y < 0 || y >= SECTIONS * 16) return false;
        return NavSectionBuilder.shellWater(descriptor(col, x, y, z));
    }

    /** SHELL of a water cell, spelled out: any of the six orthogonal neighbours is not water. */
    private static boolean bruteShell(NavSection[] col, int x, int y, int z) {
        return !water(col, x - 1, y, z) || !water(col, x + 1, y, z)
                || !water(col, x, y - 1, z) || !water(col, x, y + 1, z)
                || !water(col, x, y, z - 1) || !water(col, x, y, z + 1);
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
     * y=0 is) and are scan-transparent; bit 1 always 0 (gate 2 has not written it); bit 3 iff the cell is
     * swimmable water and ({@link NavSectionBuilder#SHELL_MAINTAIN} is off, or) one of its six orthogonal
     * neighbours is not swimmable water.
     */
    private static int bruteDepthBits(NavSection[] col, int x, int y, int z) {
        int bits = 0;
        if (y - 1 >= 0 && standable(col, x, y - 1, z)) bits |= TraversalGrid.STANDABLE_BELOW;
        int transparent = 0;
        for (int wy = y - 1; wy >= 0 && transparent < TraversalGrid.DEEP_4_ROWS; wy--) {
            if (!NavSectionBuilder.scanTransparent(descriptor(col, x, wy, z))) break;
            transparent++;
        }
        if (transparent >= TraversalGrid.DEEP_4_ROWS) bits |= TraversalGrid.DEEP_4;
        if (water(col, x, y, z) && (!NavSectionBuilder.SHELL_MAINTAIN || bruteShell(col, x, y, z))) {
            bits |= TraversalGrid.SHELL;
        }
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

    private static boolean shell(NavSection[] col, int x, int y, int z) {
        return TraversalGrid.shell(col[y >> 4].getTraversalGrid().depthByte(x, y & 15, z));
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

    /** The water classes the SHELL oracle relies on, straight off the classified fixture. */
    @Test
    void fixtureCoversEveryWaterClass() {
        NavSection[] col = buildColumn();
        assertTrue(water(col, 8, 33, 8), "water is water");
        assertTrue(water(col, 10, 35, 10), "kelp is swimmable water");
        assertTrue(water(col, 11, 36, 11), "seagrass is swimmable water");
        assertFalse(water(col, 9, 34, 12), "a waterlogged fence is not (collision)");
        assertFalse(water(col, 12, 37, 9), "a bubble column is not");
        assertFalse(water(col, 11, 34, 9), "the air pocket is not");
        assertFalse(water(col, 12, 35, 12), "lava is not");
        assertFalse(water(col, 8, 5, 8), "stone is not");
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

    /** BITS layout: the world-bottom row carries NO seed claim — nothing below the built column is counted
     *  (bits 0 and 2 clear on every row-0 cell; the one row-0 WATER cell carries SHELL, since nothing exists
     *  below it). And the transparent run saturates at four rows. */
    @Test
    void bitsBottomRowMakesNoClaim() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            TraversalGrid g = col[0].getTraversalGrid();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int low = g.depthByte(x, 0, z) & 0x0F;
                    assertEquals(0, low & (TraversalGrid.STANDABLE_BELOW | TraversalGrid.JUMP_CLEAR | TraversalGrid.DEEP_4),
                            "row 0 low nibble at (" + x + ",0," + z + ")");
                    assertEquals(x == 14 && z == 14, (low & TraversalGrid.SHELL) != 0,
                            "row 0 SHELL at (" + x + ",0," + z + ") — only the water cell, and it is shell");
                }
            }
            // The first row over the 22-cell air span (y 9..30): DEEP_4 set from y=13 and saturated from there.
            assertEquals(TraversalGrid.STANDABLE_BELOW, col[0].getTraversalGrid().depthByte(8, 9, 8) & 0x0F);
            assertEquals(0, col[0].getTraversalGrid().depthByte(8, 12, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, col[0].getTraversalGrid().depthByte(8, 13, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, col[1].getTraversalGrid().depthByte(8, 22 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, col[1].getTraversalGrid().depthByte(8, 23 & 15, 8) & 0x0F);
        });
    }

    /** BITS layout, gate 3: the SHELL bit's semantics on named cells, so a regression names the rule. */
    @Test
    void bitsShellSemantics() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            assertFalse(shell(col, 10, 36, 10), "pool A core: all six neighbours water — interior");
            assertFalse(shell(col, 10, 35, 10), "the kelp cell is water, and interior");
            assertFalse(shell(col, 10, 34, 10), "the cell under the kelp is interior (kelp counts as water)");
            assertFalse(shell(col, 11, 36, 11), "the seagrass cell is interior");
            assertTrue(shell(col, 8, 35, 10), "pool A edge: air beside it — shell");
            assertTrue(shell(col, 10, 33, 10), "pool A floor row: air below — shell");
            assertTrue(shell(col, 10, 38, 10), "pool A top row: air above — shell");
            assertTrue(shell(col, 10, 34, 12), "beside the waterlogged fence — shell");
            assertTrue(shell(col, 9, 35, 12), "above the waterlogged fence — shell");
            assertTrue(shell(col, 12, 36, 9), "under the bubble column — shell");
            assertTrue(shell(col, 11, 35, 9), "above the air pocket — shell");
            assertTrue(shell(col, 11, 35, 12), "beside the lava — shell");
            assertEquals(0, col[2].getTraversalGrid().depthByte(9, 34 & 15, 12) & TraversalGrid.SHELL,
                    "the fence itself (not water) carries 0");
            assertEquals(0, col[2].getTraversalGrid().depthByte(12, 35 & 15, 12) & TraversalGrid.SHELL,
                    "the lava cell (not water) carries 0");
            assertEquals(0, col[0].getTraversalGrid().depthByte(8, 5, 8) & TraversalGrid.SHELL, "stone carries 0");
            assertEquals(0, col[1].getTraversalGrid().depthByte(8, 25 & 15, 8) & TraversalGrid.SHELL, "air carries 0");
            assertFalse(shell(col, 2, 15, 9), "pool B, row 15 of s0: its y+1 is s1's row 0 (water) — interior");
            assertFalse(shell(col, 2, 16, 9), "pool B, row 0 of s1: its y-1 is s0's row 15 (water) — interior");
            assertTrue(shell(col, 1, 15, 9), "pool B edge on the seam row — shell");
            assertFalse(shell(col, 1, 51, 1), "corner slab centre — interior");
            assertTrue(shell(col, 0, 51, 1), "corner slab x=0 face: the off-section neighbour is not water — shell");
            assertTrue(shell(col, 1, 51, 0), "corner slab z=0 face — shell");
            assertTrue(shell(col, 14, 0, 14), "world-bottom water: nothing below — shell");
            assertTrue(shell(col, 14, 63, 14), "top-row water: nothing above — shell");
            assertTrue(shell(col, 15, 55, 7), "lone face water — shell");
            assertTrue(shell(col, 5, 40, 5), "lone water — shell");
        });
    }

    /** BITS layout, the {@code -Pshell=false} arm: with maintenance off every water cell reads SHELL (the
     *  fail-safe — a consumer can never prune), after the build and after patches alike. */
    @Test
    void bitsUnmaintainedArmMarksEveryWaterCellShell() {
        DepthArm.withLayout(true, () -> DepthArm.withShell(false, () -> {
            NavSection[] col = buildColumn();
            assertTrue(shell(col, 10, 36, 10), "unmaintained: an interior cell reads SHELL");
            assertColumnExact(col, "unmaintained: after build");
            patch(col, 10, 36, 10, state(Blocks.STONE));
            patch(col, 10, 36, 10, state(Blocks.WATER));
            patch(col, 14, 35, 10, state(Blocks.WATER));
            assertTrue(shell(col, 10, 36, 10), "unmaintained: still SHELL after patches");
            assertTrue(shell(col, 14, 35, 10), "unmaintained: a patched-in water cell reads SHELL");
            assertColumnExact(col, "unmaintained: after patches");
        }));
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
        patch(col, 4, 20, 4, state(Blocks.STONE));
        patch(col, 4, 20, 4, state(Blocks.AIR));
        patch(col, 10, 35, 10, state(Blocks.STONE)); // inside pool A: the shell re-derive meets UNKNOWN bytes
        patch(col, 10, 35, 10, state(Blocks.WATER));
        for (int y = 0; y < SECTIONS * 16; y++) {
            for (int[] c : new int[][] { { 4, 4 }, { 10, 10 }, { 9, 10 }, { 10, 11 } }) {
                TraversalGrid g = col[y >> 4].getTraversalGrid();
                int low = g.depthByte(c[0], y & 15, c[1]) & 0x0F;
                int ru = g.runUp(c[0], y & 15, c[1]);
                if (bits) {
                    if (!TraversalGrid.depthUnknown(low)) {
                        assertEquals(bruteDepthBits(col, c[0], y, c[1]), low,
                                "patched-unswept depth bits (" + c[0] + "," + y + "," + c[1] + ")");
                    } else {
                        assertEquals(TraversalGrid.DEPTH_UNKNOWN, low,
                                "an UNKNOWN byte stays the pristine 0xF fill (" + c[0] + "," + y + "," + c[1] + ")");
                    }
                } else if (low != TraversalGrid.DEPTH_UNKNOWN) {
                    assertEquals(bruteFloorGap(col, c[0], y, c[1]), low,
                            "patched-unswept floorGap (" + c[0] + "," + y + "," + c[1] + ")");
                }
                if (ru != TraversalGrid.DEPTH_UNKNOWN) {
                    assertEquals(bruteRunUp(col, c[0], y, c[1]), ru,
                            "patched-unswept runUp (" + c[0] + "," + y + "," + c[1] + ")");
                }
            }
        }
    }

    private void patchesStayExactIncludingSeamsBody(String layout) {
        NavSection[] col = buildColumn();
        BlockState air = state(Blocks.AIR);
        BlockState stone = state(Blocks.STONE);
        BlockState vine = state(Blocks.VINE);
        BlockState water = state(Blocks.WATER);
        BlockState kelp = state(Blocks.KELP);
        BlockState bubble = state(Blocks.BUBBLE_COLUMN);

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

        // ---- SHELL transitions (gate 3; a no-op for the nibble layout, whose bytes the oracle still pins) ----
        // Stone into pool A's interior: six interior cells turn shell; then water again: they clear.
        patch(col, 10, 36, 10, stone);
        assertColumnExact(col, layout + ": after stone into the pool interior");
        patch(col, 10, 36, 10, water);
        assertColumnExact(col, layout + ": after the stone floods again");
        // The kelp becomes stone (its neighbours turn shell), then kelp again (interior again).
        patch(col, 10, 35, 10, stone);
        assertColumnExact(col, layout + ": after kelp -> stone");
        patch(col, 10, 35, 10, kelp);
        assertColumnExact(col, layout + ": after stone -> kelp");
        // The guests flood: the fence, the bubble column, the air pocket and the lava become water — their
        // six shell cells go interior where the rest of the body allows.
        patch(col, 9, 34, 12, water);
        patch(col, 12, 37, 9, water);
        patch(col, 11, 34, 9, water);
        patch(col, 12, 35, 12, water);
        assertColumnExact(col, layout + ": after the guests flood");
        // A bubble column appears in the interior (not water: six new shell cells), then drains to water.
        patch(col, 11, 35, 11, bubble);
        assertColumnExact(col, layout + ": after a bubble column appears");
        patch(col, 11, 35, 11, water);
        assertColumnExact(col, layout + ": after the bubble column drains");
        // Grow the pool by one rim cell (its neighbours' shell status re-derives), then shrink it back.
        patch(col, 14, 35, 10, water);
        assertColumnExact(col, layout + ": after the pool grows");
        patch(col, 14, 35, 10, air);
        assertColumnExact(col, layout + ": after the pool shrinks");
        // Pool B across the seam: stone at s0's row 15 (its y+1 reader in s1 row 0 turns shell — the
        // above-seam pass), then water; stone at s1's row 0 (its y-1 reader in s0 row 15 — the below-seam
        // pass), then water.
        patch(col, 2, 15, 9, stone);
        assertColumnExact(col, layout + ": after seam-row-15 stone in pool B");
        patch(col, 2, 15, 9, water);
        assertColumnExact(col, layout + ": after seam-row-15 water in pool B");
        patch(col, 3, 16, 10, stone);
        assertColumnExact(col, layout + ": after seam-row-0 stone in pool B");
        patch(col, 3, 16, 10, water);
        assertColumnExact(col, layout + ": after seam-row-0 water in pool B");
        // Water arriving on the world edges and the chunk faces.
        patch(col, 14, 62, 14, water);      // now (14,63,14) has water below it, (14,62,14) is shell (air beside)
        patch(col, 15, 0, 15, water);       // a world-bottom water cell appears (shell)
        patch(col, 0, 51, 0, air);          // the corner slab's corner cell drains
        assertColumnExact(col, layout + ": after edge/face water changes");
        // The pool floor extends down to the ly=0 row of s2 (y=32): its y-1 is the stone plane at y=31.
        patch(col, 10, 32, 10, water);
        assertColumnExact(col, layout + ": after pool floor extends to ly=0");
        patch(col, 10, 32, 10, air);
        assertColumnExact(col, layout + ": after pool floor retracts");
    }

    private void randomPatchStormStaysExactBody(String layout) {
        NavSection[] col = buildColumn();
        BlockState[] states = {
                state(Blocks.AIR),
                state(Blocks.STONE),
                state(Blocks.OAK_FENCE),
                state(Blocks.WATER),
                state(Blocks.VINE),
                state(Blocks.LADDER),
                state(Blocks.LAVA),
                state(Blocks.KELP),
                state(Blocks.BUBBLE_COLUMN),
                wetFence(),
        };
        Random rng = new Random(1234);
        for (int i = 0; i < 600; i++) {
            patch(col, rng.nextInt(16), rng.nextInt(SECTIONS * 16), rng.nextInt(16),
                    states[rng.nextInt(states.length)]);
        }
        // A second, water-heavy storm concentrated on pool A so the SHELL re-derive meets dense transitions.
        BlockState[] wet = { state(Blocks.WATER), state(Blocks.WATER), state(Blocks.KELP), state(Blocks.STONE),
                state(Blocks.AIR), state(Blocks.BUBBLE_COLUMN) };
        for (int i = 0; i < 400; i++) {
            patch(col, 7 + rng.nextInt(8), 32 + rng.nextInt(8), 7 + rng.nextInt(8), wet[rng.nextInt(wet.length)]);
        }
        assertColumnExact(col, layout + ": after the patch storms");
    }
}
