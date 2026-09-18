package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Correctness harness for the parallel depth byte, under BOTH low-nibble layouts
 * ({@link TraversalGrid#DEPTH_LAYOUT_BITS}; docs/Optimizations/09_depth_nibbles.md, gates 1, 2 and 3 of
 * DESIGN-water-surface-flood.md):
 * <ul>
 *   <li><b>NIBBLE layout</b> — every cell's stored {@code floorGap} / {@code runUp} must equal a brute-force
 *       scan over the column's resident navtypes.</li>
 *   <li><b>BITS layout</b> — every cell's low nibble must equal an independent brute-force oracle:
 *       {@code STANDABLE_BELOW == standable(y-1)}, {@code DEEP_4 == the four cells below are all built and
 *       scan-transparent}, {@code JUMP_CLEAR == the four cells above are all built and uninterrupted}
 *       (gate 2 — so the top four rows of a built column are always clear), and {@code SHELL} (gate 3) ==
 *       for a swimmable-water cell, "at least one of the six orthogonal neighbours is not swimmable water"
 *       (cells outside the column — below y=0, above the top, off the 16×16 lateral footprint — count as not
 *       water), 0 on every other cell; the UNKNOWN pair never appears on a built column; {@code runUp} keeps
 *       its own oracle. The oracle counts for itself — it shares only the three named predicates
 *       ({@link NavSectionBuilder#scanTransparent}, {@link NavSectionBuilder#uninterrupted},
 *       {@link NavSectionBuilder#shellWater}), which is the point: the definitions must not drift between
 *       builder, patch and test.</li>
 * </ul>
 * Each layout is checked after the column build, after targeted {@code patchCell} mutations (placing /
 * removing floors mid-column, at both vertical-seam rows, at the world edges, for the JUMP_CLEAR window
 * uninterrupted-only transitions at seam rows {@code ly <= 3} and {@code ly >= 13}, and for SHELL inside,
 * around and across the seams of water bodies), and after random patch storms; the bits layout is
 * additionally pinned patch == from-scratch rebuild (every bit — bits 1 and 3 included — both nibbles). The
 * fixture deliberately includes a FENCE floor (collision but NOT standable — transparent to the scan, not
 * uninterrupted), water (not standable, NOT transparent, not uninterrupted), a LADDER (a non-passable
 * climbable — transparent, not uninterrupted), a VINE (a passable climbable — the hangable stop, NOT
 * transparent), lava, a COBWEB (transparent, but HEAVY through-slow), FIRE and a SWEET BERRY BUSH and
 * POWDER SNOW (damaging / light-slow — transparent, never uninterrupted), an OPEN TRAPDOOR (a 3/16 panel:
 * not passable), a floor straddling a section seam, an air span longer than the 14-cell window (the
 * saturation case), and for SHELL: two water bodies with interior cells (one straddling a section seam),
 * kelp and seagrass inside one (swimmable — interior-capable), a waterlogged fence, a bubble column, a lava
 * cell and an air pocket inside it (each NOT water, so six shell cells around it), a slab on a chunk face,
 * and water on the world-bottom and top rows. The storm palettes carry the same classes so the patch
 * repairs meet every transition. The unswept-grid contract (UNKNOWN or exact, never a fabricated claim) is
 * pinned for both layouts, the shared-instance fixtures' slot-invariance for the bit that depends on cells
 * ABOVE, and the {@code -Pshell=false} arm's fail-safe (every water cell reads SHELL). The cross-chunk half
 * of SHELL is {@code ShellBitTest}'s.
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

    private static BlockState openTrapdoor() {
        return Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true);
    }

    /**
     * Build the fixture column (column-form: navtypes → overscan flags → depth sweep) under the CURRENT
     * layout. Strata (uniform across x,z except the named feature columns): bedrock y0, stone y1..8, air
     * y9..30 (a >14 window — saturation), stone floor y31 (straddling reads across the y=31/32 seam), air
     * above; feature column (5,5): an oak FENCE at y=20 (collision, non-standable) and water at y=40;
     * feature column (10,3): stone at y=15 and y=16 (a floor pair exactly on the seam); feature column
     * (7,9): a VINE at y=35 (passable climbable — a scan STOP, not transparent); feature column (12,12): a
     * LADDER at y=22 (non-passable climbable — transparent); feature column (3,13): LAVA at y=45.
     * Gate-2 (uninterrupted-only) features: column (9,6): a COBWEB at y=17 (ly=1 — its JUMP_CLEAR targets
     * y 13..16 straddle the 15/16 seam); column (2,8): FIRE at y=48 (ly=0 — targets 44..47, the 47/48
     * seam); column (13,4): a SWEET BERRY BUSH at y=27; column (6,14): POWDER SNOW at y=38; column
     * (14,1): an OPEN TRAPDOOR at y=11.
     * <p>Water bodies (gate 3): pool A = x 8..13 / y 33..38 / z 8..13 (a 6³ body with a 4³ interior)
     * holding kelp (10,35,10), seagrass (11,36,11), a waterlogged fence (9,34,12), a bubble column
     * (12,37,9), an air pocket (11,34,9) and lava (12,35,12); pool B = x 1..4 / y 13..18 / z 8..11
     * (straddling the y=15|16 seam, interior x 2..3 / y 14..17 / z 9..10); a slab x 0..2 / y 50..52 /
     * z 0..2 on the chunk corner (its (1,51,1) is interior, its face cells shell); water on the world-bottom
     * row at (14,0,14), on the top row at (14,63,14) and lone on a face at (15,55,7). None of the gate-2
     * feature cells lies inside or beside a water body, and pool A's column (8,*,8) cells (y 33..38) sit
     * above every cell the gate-2 assertions name in that column (y <= 27 and y >= 59).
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
        BlockState cobweb = state(Blocks.COBWEB);
        BlockState fire = state(Blocks.FIRE);
        BlockState bush = state(Blocks.SWEET_BERRY_BUSH);
        BlockState snow = state(Blocks.POWDER_SNOW);
        BlockState hatch = openTrapdoor();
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
                        if (x == 9 && z == 6 && y == 17) s = cobweb;
                        if (x == 2 && z == 8 && y == 48) s = fire;
                        if (x == 13 && z == 4 && y == 27) s = bush;
                        if (x == 6 && z == 14 && y == 38) s = snow;
                        if (x == 14 && z == 1 && y == 11) s = hatch;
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
     * y=0 is) and are scan-transparent; bit 1 (gate 2) iff the four cells ABOVE all exist (nothing above
     * the column top is) and are uninterrupted; bit 3 (gate 3) iff the cell is swimmable water and
     * ({@link NavSectionBuilder#SHELL_MAINTAIN} is off, or) one of its six orthogonal neighbours is not
     * swimmable water.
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
        int top = SECTIONS * 16 - 1;
        if (y + TraversalGrid.JUMP_CLEAR_ROWS <= top) {
            boolean clear = true;
            for (int wy = y + 1; wy <= y + TraversalGrid.JUMP_CLEAR_ROWS; wy++) {
                if (!NavSectionBuilder.uninterrupted(descriptor(col, x, wy, z))) {
                    clear = false;
                    break;
                }
            }
            if (clear) bits |= TraversalGrid.JUMP_CLEAR;
        }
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
        assertTrue(NavSectionBuilder.scanTransparent(descriptor(col, 9, 17, 6)), "a cobweb is stepped through");
    }

    /** Gate 2: only plain air is uninterrupted; every other fixture class interrupts an arc somehow. */
    @Test
    void fixtureCoversEveryUninterruptedClass() {
        NavSection[] col = buildColumn();
        assertTrue(NavSectionBuilder.uninterrupted(descriptor(col, 8, 25, 8)), "air");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 5, 8, 5)), "stone (not passable)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 5, 20, 5)), "fence (not passable)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 5, 40, 5)), "water (fluid)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 3, 45, 13)), "lava (fluid)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 7, 35, 9)), "vine (climbable)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 12, 22, 12)), "ladder (climbable)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 9, 17, 6)), "cobweb (heavy through-slow)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 2, 48, 8)), "fire (damaging)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 13, 27, 4)), "sweet berry bush (slow/damaging)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 6, 38, 14)), "powder snow (slow/damaging)");
        assertFalse(NavSectionBuilder.uninterrupted(descriptor(col, 14, 11, 1)), "open trapdoor (panel collision)");
    }

    /**
     * The gate-2 exactness contract, for EVERY live navtype and under both a mortal and an immune caps:
     * {@code uninterrupted(d)} ⇒ {@code passable(d)} and {@code arcPassable(d)} and
     * {@code cellTransitCost(d) == +0f} (bit-exact: never {@code -0f}). This is what lets a set
     * JUMP_CLEAR bit stand in for the four descriptor reads of an arc prism with a {@code +0f}
     * contribution to the transit sum — the consumers' proofs all rest on it.
     */
    @Test
    void uninterruptedImpliesArcPassableAndFree() {
        NavGridView empty = new NavGridView(0, new ConcurrentHashMap<>());
        BotCaps[] capsSet = { BotCaps.DEFAULT, PathfinderBenchmark.CLIFFS_CAPS, BotCaps.BREAK_PLACE };
        int count = NavBlock.navtypeCount();
        int uninterruptedSeen = 0;
        for (BotCaps caps : capsSet) {
            MovementContext ctx = new MovementContext(empty, caps);
            for (int nt = 0; nt < count; nt++) {
                long d = NavBlock.descriptor((short) nt);
                if (!NavSectionBuilder.uninterrupted(d)) continue;
                uninterruptedSeen++;
                assertTrue(ctx.passable(d), "navtype " + nt + " uninterrupted but not passable");
                assertTrue(ctx.arcPassable(d), "navtype " + nt + " uninterrupted but not arcPassable");
                assertEquals(0, Float.floatToRawIntBits(ctx.cellTransitCost(d)),
                        "navtype " + nt + " uninterrupted but priced under caps takesDamage=" + caps.takesDamage());
            }
        }
        assertTrue(uninterruptedSeen > 0, "no uninterrupted navtype exists — the predicate is broken");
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

    /**
     * BITS layout: the world-bottom row carries NO seed claim — nothing below the built column is counted
     * (bits 0 and 2 clear on every row-0 cell, bit 1 too since stone sits above; the one row-0 WATER cell
     * carries SHELL, since nothing exists below it) — the transparent run saturates at four rows, and
     * (gate 2) the world-top four rows carry no JUMP_CLEAR claim: nothing above the column is built.
     */
    @Test
    void bitsBottomRowMakesNoClaimAndTopRowsAreNotJumpClear() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            TraversalGrid g0 = col[0].getTraversalGrid();
            TraversalGrid g3 = col[3].getTraversalGrid();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int low = g0.depthByte(x, 0, z) & 0x0F;
                    assertEquals(0, low & (TraversalGrid.STANDABLE_BELOW | TraversalGrid.JUMP_CLEAR | TraversalGrid.DEEP_4),
                            "row 0 low nibble at (" + x + ",0," + z + ")");
                    assertEquals(x == 14 && z == 14, (low & TraversalGrid.SHELL) != 0,
                            "row 0 SHELL at (" + x + ",0," + z + ") — only the water cell, and it is shell");
                    for (int y = 60; y <= 63; y++) {
                        assertFalse(TraversalGrid.jumpClear(g3.depthByte(x, y & 15, z)),
                                "JUMP_CLEAR claimed in a top-four row at (" + x + "," + y + "," + z + ")");
                    }
                }
            }
            // Column (8,*,8): stone 1..8, air 9..30, stone 31, air 32 up (pool A's water at y 33..38 lies
            // above every cell named here). The first row over the 22-cell air span: DEEP_4 from y=13 and
            // saturated from there; JUMP_CLEAR wherever the four rows above are air — which excludes
            // y 27..30 (the y=31 floor is in their window) and y 60..63 (the top).
            assertEquals(TraversalGrid.STANDABLE_BELOW | TraversalGrid.JUMP_CLEAR, g0.depthByte(8, 9, 8) & 0x0F);
            assertEquals(TraversalGrid.JUMP_CLEAR, g0.depthByte(8, 12, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.JUMP_CLEAR, g0.depthByte(8, 13, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.JUMP_CLEAR,
                    col[1].getTraversalGrid().depthByte(8, 22 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.JUMP_CLEAR,
                    col[1].getTraversalGrid().depthByte(8, 23 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.JUMP_CLEAR,
                    col[1].getTraversalGrid().depthByte(8, 26 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4,
                    col[1].getTraversalGrid().depthByte(8, 27 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4 | TraversalGrid.JUMP_CLEAR,
                    g3.depthByte(8, 59 & 15, 8) & 0x0F);
            assertEquals(TraversalGrid.DEEP_4, g3.depthByte(8, 60 & 15, 8) & 0x0F);
            // The cobweb at (9,17,6): transparent (DEEP bits unaffected) but it interrupts the arc — the
            // four cells whose window holds it, y 13..16 (across the 15/16 seam), are clear.
            for (int y = 13; y <= 16; y++) {
                assertFalse(TraversalGrid.jumpClear(col[y >> 4].getTraversalGrid().depthByte(9, y & 15, 6)),
                        "cobweb in the window at y=" + y);
            }
            assertTrue(TraversalGrid.jumpClear(col[0].getTraversalGrid().depthByte(9, 12, 6)));
            assertTrue(TraversalGrid.jumpClear(col[1].getTraversalGrid().depthByte(9, 17 & 15, 6)));
        });
    }

    /**
     * Gate 2, the bits patch window against a FROM-SCRATCH rebuild (not just the oracle): after
     * uninterrupted-only transitions at both seam bands ({@code ly <= 3} and {@code ly >= 13}) and mid
     * section, the patched column's depth bytes must equal those of a fresh column built from the same
     * navtypes — every bit, both nibbles.
     */
    @Test
    void bitsPatchedColumnMatchesFromScratchRebuild() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState cobweb = Blocks.COBWEB.defaultBlockState();
            BlockState fire = Blocks.FIRE.defaultBlockState();
            BlockState vine = Blocks.VINE.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            int[][] seamCells = {
                    { 4, 16, 4 }, { 4, 17, 4 }, { 4, 18, 4 }, { 4, 19, 4 },   // ly 0..3 of section 1
                    { 6, 29, 6 }, { 6, 30, 6 }, { 6, 45, 6 }, { 6, 46, 6 },   // ly 13,14 / 13,14
                    { 8, 47, 8 }, { 8, 48, 8 }, { 8, 63, 8 }, { 8, 62, 8 },   // ly 15 / 0 / 15 / 14
                    { 11, 40, 11 }, { 11, 41, 11 },                          // mid-section
            };
            BlockState[] cycle = { cobweb, air, fire, air, vine, air, stone, air };
            int k = 0;
            for (int[] c : seamCells) {
                for (BlockState s : cycle) {
                    patch(col, c[0], c[1], c[2], s);
                    if ((++k & 3) == 0) assertRebuildIdentical(col, "after patch #" + k);
                }
            }
            assertRebuildIdentical(col, "after the seam cycle");
            assertColumnExact(col, "bits: after the seam cycle");
        });
    }

    /** Rebuild a column's depth bytes from scratch over the patched navtypes and compare every section. */
    private static void assertRebuildIdentical(NavSection[] patched, String when) {
        NavSection[] fresh = new NavSection[patched.length];
        for (int i = 0; i < patched.length; i++) {
            fresh[i] = NavSection.create(BlockPos.ZERO);
            System.arraycopy(patched[i].getTraversalGrid().raw(), 0, fresh[i].getTraversalGrid().raw(), 0, 4096);
        }
        NavSectionBuilder.computeDepth(fresh);
        for (int i = 0; i < patched.length; i++) {
            assertArrayEquals(fresh[i].getTraversalGrid().depthRaw(), patched[i].getTraversalGrid().depthRaw(),
                    when + ": section " + i + " depth bytes differ from a from-scratch rebuild");
        }
    }

    /**
     * The shared-instance fixture rule (PathfinderBenchmark.buildFlatChunks, NavWarmup): one all-air
     * section instance occupying column slots 1 AND 2 must end up with exactly the bytes a distinct
     * instance would hold in either slot. JUMP_CLEAR is the first bit written INTO a section from the
     * section above it (the delay line's rows 0..3), so this is where a slot-dependent value would first
     * show; runUp already depended on the cells above and set the rule.
     */
    @Test
    void sharedInstanceBytesAreSlotInvariant() {
        DepthArm.forBothLayouts(() -> {
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            PalettedContainer<BlockState> ground = new PalettedContainer<>(
                    air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) ground.set(x, 0, z, stone);
            }
            PalettedContainer<BlockState> airStates = new PalettedContainer<>(
                    air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));

            NavSection g1 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(ground, false, g1.getTraversalGrid());
            NavSection shared = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(airStates, true, shared.getTraversalGrid());
            NavSection top1 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(airStates, true, top1.getTraversalGrid());
            NavSectionBuilder.computeDepth(new NavSection[] { g1, shared, shared, top1 });

            NavSection g2 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(ground, false, g2.getTraversalGrid());
            NavSection mid1 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(airStates, true, mid1.getTraversalGrid());
            NavSection mid2 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(airStates, true, mid2.getTraversalGrid());
            NavSection top2 = NavSection.create(BlockPos.ZERO);
            NavSectionBuilder.classifyInto(airStates, true, top2.getTraversalGrid());
            NavSectionBuilder.computeDepth(new NavSection[] { g2, mid1, mid2, top2 });

            assertArrayEquals(g2.getTraversalGrid().depthRaw(), g1.getTraversalGrid().depthRaw(), "ground");
            assertArrayEquals(mid1.getTraversalGrid().depthRaw(), shared.getTraversalGrid().depthRaw(), "slot 1");
            assertArrayEquals(mid2.getTraversalGrid().depthRaw(), shared.getTraversalGrid().depthRaw(), "slot 2");
            assertArrayEquals(top2.getTraversalGrid().depthRaw(), top1.getTraversalGrid().depthRaw(), "top");
        });
    }

    /**
     * The consumer-side helper reads the maintained bit and nothing else: under the BITS layout
     * {@link MovementContext#jumpClearProves} answers the oracle on a built column (true over open air,
     * false where the window holds an interrupting cell, false in the top four rows, false on an unbuilt
     * or unswept cell), and {@link MovementContext#nodeJumpClearProves} agrees after {@code resolveNode};
     * under the NIBBLE layout both answer false everywhere (bit 1 is part of a count there). Also pins
     * that the JMH flat world — the fixture the SHORT/MULTI guards run on — actually carries the bit.
     */
    @Test
    void jumpClearProvesReadsTheMaintainedBitOnly() {
        DepthArm.withLayout(true, () -> {
            NavSection[] col = buildColumn();
            ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
            chunks.put(NavStore.key(0, 0), col);
            MovementContext ctx = new MovementContext(new NavGridView(0, chunks), BotCaps.DEFAULT);
            assertTrue(ctx.jumpClearProves(8, 20, 8), "open air");
            assertTrue(ctx.jumpClearProves(8, 12, 8), "window across the 15/16 seam");
            assertFalse(ctx.jumpClearProves(8, 27, 8), "the y=31 floor is in the window");
            assertFalse(ctx.jumpClearProves(5, 16, 5), "the fence at y=20 is in the window");
            assertFalse(ctx.jumpClearProves(9, 14, 6), "the cobweb at y=17 is in the window");
            assertFalse(ctx.jumpClearProves(2, 46, 8), "the fire at y=48 is in the window");
            assertFalse(ctx.jumpClearProves(8, 61, 8), "top four rows");
            assertFalse(ctx.jumpClearProves(8, 20, 40), "unbuilt chunk");
            ctx.resolveNode(8, 20, 8);
            assertTrue(ctx.nodeJumpClearProves(8, 20, 8), "node resident, open air");
            ctx.resolveNode(8, 27, 8);
            assertFalse(ctx.nodeJumpClearProves(8, 27, 8), "node resident, floor in the window");

            NavSection[] unswept = buildColumnNoDepth();
            ConcurrentHashMap<Long, NavSection[]> unsweptChunks = new ConcurrentHashMap<>();
            unsweptChunks.put(NavStore.key(0, 0), unswept);
            MovementContext u = new MovementContext(new NavGridView(0, unsweptChunks), BotCaps.DEFAULT);
            assertFalse(u.jumpClearProves(8, 20, 8), "unswept grid: the 0xFF fill must read as no claim");

            MovementContext flat = new MovementContext(PathfinderBenchmark.buildFlatWorld(), BotCaps.DEFAULT);
            assertTrue(flat.jumpClearProves(8, 0, 8), "the JMH flat world's floor cell");
            assertTrue(flat.jumpClearProves(8, 20, 8), "the JMH flat world's shared mid section");
            assertFalse(flat.jumpClearProves(8, 62, 8), "the JMH flat world's top rows");
        });
        DepthArm.withLayout(false, () -> {
            NavSection[] col = buildColumn();
            ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
            chunks.put(NavStore.key(0, 0), col);
            MovementContext ctx = new MovementContext(new NavGridView(0, chunks), BotCaps.DEFAULT);
            assertFalse(ctx.jumpClearProves(8, 20, 8), "nibble layout: inert");
            ctx.resolveNode(8, 20, 8);
            assertFalse(ctx.nodeJumpClearProves(8, 20, 8), "nibble layout: inert (node)");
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
        patch(col, 4, 21, 4, state(Blocks.COBWEB)); // an uninterrupted-only transition
        patch(col, 4, 21, 4, state(Blocks.AIR));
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
        BlockState cobweb = state(Blocks.COBWEB);
        BlockState fire = state(Blocks.FIRE);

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

        // ---- Gate 2 — uninterrupted-ONLY transitions (standability AND transparency unchanged: a cobweb is
        // transparent to the scan) at every seam band the JUMP_CLEAR window can straddle: targets in the
        // section below (ly <= 3), reads in the section above (ly >= 13), and the world top/bottom. ----
        int[][] arcCells = { { 1, 16, 1 }, { 1, 17, 1 }, { 1, 18, 1 }, { 1, 19, 1 }, { 1, 20, 1 },
                { 3, 29, 3 }, { 3, 30, 3 }, { 3, 44, 3 }, { 3, 45, 3 }, { 3, 46, 3 }, { 3, 47, 3 },
                { 12, 9, 12 }, { 12, 63, 12 }, { 12, 62, 12 }, { 12, 59, 12 } };
        for (int[] c : arcCells) {
            patch(col, c[0], c[1], c[2], cobweb);
            assertColumnExact(col, layout + ": after cobweb place at y=" + c[1]);
            patch(col, c[0], c[1], c[2], fire);
            assertColumnExact(col, layout + ": after fire place at y=" + c[1]);
            patch(col, c[0], c[1], c[2], air);
            assertColumnExact(col, layout + ": after arc cleanup at y=" + c[1]);
        }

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
        // The merged column (both gates' features) must still equal a from-scratch rebuild, every bit.
        if (TraversalGrid.DEPTH_LAYOUT_BITS) assertRebuildIdentical(col, "bits: after the seam + shell transitions");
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
                state(Blocks.COBWEB),
                state(Blocks.FIRE),
                state(Blocks.SWEET_BERRY_BUSH),
                state(Blocks.POWDER_SNOW),
                openTrapdoor(),
                state(Blocks.KELP),
                state(Blocks.BUBBLE_COLUMN),
                wetFence(),
        };
        Random rng = new Random(1234);
        for (int i = 0; i < 600; i++) {
            patch(col, rng.nextInt(16), rng.nextInt(SECTIONS * 16), rng.nextInt(16),
                    states[rng.nextInt(states.length)]);
        }
        assertColumnExact(col, layout + ": after 600-patch storm");
        if (TraversalGrid.DEPTH_LAYOUT_BITS) assertRebuildIdentical(col, "bits: after 600-patch storm");
        // A second, water-heavy storm concentrated on pool A so the SHELL re-derive meets dense transitions.
        BlockState[] wet = { state(Blocks.WATER), state(Blocks.WATER), state(Blocks.KELP), state(Blocks.STONE),
                state(Blocks.AIR), state(Blocks.BUBBLE_COLUMN) };
        for (int i = 0; i < 400; i++) {
            patch(col, 7 + rng.nextInt(8), 32 + rng.nextInt(8), 7 + rng.nextInt(8), wet[rng.nextInt(wet.length)]);
        }
        assertColumnExact(col, layout + ": after the patch storms");
        if (TraversalGrid.DEPTH_LAYOUT_BITS) assertRebuildIdentical(col, "bits: after the water storm");
    }
}
