package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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
 * <b>Correctness proof for the SHELL bit across CHUNK FACES</b> (gate 3 of the water-surface-flood arc,
 * DESIGN-water-surface-flood.md §3, ruling R-SHELL 2026-09-17; the per-column half is
 * {@code DepthNibbleTest}'s brute-force oracle, the scatter/gather identity {@code ScatterIdentityTest}'s).
 * SHELL is a depth-byte bit (bit 3, BITS layout only) defined on swimmable-water cells
 * ({@link NavSectionBuilder#shellWater}): SET iff at least one of the cell's 6 orthogonal neighbours is NOT
 * swimmable water — unbuilt, off-chunk, above/below the built column and outside the world all count as
 * "not water". Non-water cells carry 0.
 *
 * <p>The intra-chunk build and patch resolve an off-chunk lateral neighbour PESSIMISTICALLY (not water ⇒
 * SHELL set), so a face cell of a lone chunk is never called interior; {@link EdgeScatter} then re-derives
 * the bit EXACTLY on face cells — per READER, from the real cross-face neighbour — at both hooks (build
 * reconcile and the patch drain's reconcile), and unlike the two monotone flag terms it can both SET and
 * CLEAR. This test drives the store exactly as {@code ChunkNavLoader.buildChunk} (put + reconcileBuild) and
 * {@code NavGridUpdater.flush} (enqueue + collect + drain + reconcile) do, over a 2×2 block of chunk columns
 * with a water body spanning the shared corner, and compares every depth byte against an INDEPENDENT
 * whole-world brute-force oracle. It mirrors {@code CrossChunkScatterTest} (build-order invariance,
 * reference gather, patch durability) and {@code ScatterPatchIdentityTest} (patch ≡ from-scratch rebuild,
 * sequential and batch), extended to the corner cell that two lateral neighbours read.
 */
class ShellBitTest {

    private static boolean bootstrapped;

    private static BlockState AIR;
    private static BlockState STONE;
    private static BlockState WATER;
    private static BlockState LAVA;
    private static BlockState KELP;
    private static BlockState SEAGRASS;
    private static BlockState BUBBLE;
    private static BlockState WET_FENCE;

    @BeforeAll
    static void boot() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
        AIR = Blocks.AIR.defaultBlockState();
        STONE = Blocks.STONE.defaultBlockState();
        WATER = Blocks.WATER.defaultBlockState();
        LAVA = Blocks.LAVA.defaultBlockState();
        KELP = Blocks.KELP.defaultBlockState();
        SEAGRASS = Blocks.SEAGRASS.defaultBlockState();
        BUBBLE = Blocks.BUBBLE_COLUMN.defaultBlockState();
        WET_FENCE = Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true);
    }

    private static final int SECTIONS = 2; // world y 0..31, minY 0
    private static final int[][] CHUNKS = { { 0, 0 }, { 1, 0 }, { 0, 1 }, { 1, 1 } };

    // ---- The world: a water body spanning the four-chunk corner ------------------------------------

    /** One live block change at a WORLD position. */
    private record Edit(int wx, int wy, int wz, BlockState state) {
        int cx() { return wx >> 4; }
        int cz() { return wz >> 4; }
        int lx() { return wx & 15; }
        int lz() { return wz & 15; }
    }

    /**
     * The pre-edit block states of all four chunks. A stone floor at y=0; an 8×20×8 water cube at world
     * x 12..19 / y 1..20 / z 12..19 (its interior spans BOTH lateral faces, the corner, and the y=15|16
     * section seam); kelp and seagrass inside it (swimmable — interior-capable); a waterlogged fence, a
     * bubble column, a lava cell and an air pocket inside it (each NOT water ⇒ six shell cells around it);
     * a 3×3×3 water pocket sitting ON the world-bottom row (its y=0 cells are shell because nothing exists
     * below; its centre at y=1 is interior); and a water cell on the top row (shell: nothing above).
     */
    private static Map<Long, PalettedContainer<BlockState>[]> initialStates() {
        Map<Long, PalettedContainer<BlockState>[]> world = new HashMap<>();
        for (int[] c : CHUNKS) {
            PalettedContainer<BlockState>[] secs = newColumn(SECTIONS);
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) put(secs, x, 0, z, STONE);
            }
            world.put(NavStore.key(c[0], c[1]), secs);
        }
        for (int wx = 12; wx <= 19; wx++) {
            for (int wy = 1; wy <= 20; wy++) {
                for (int wz = 12; wz <= 19; wz++) putWorld(world, wx, wy, wz, WATER);
            }
        }
        putWorld(world, 14, 10, 14, KELP);
        putWorld(world, 17, 12, 17, SEAGRASS);
        putWorld(world, 15, 5, 16, WET_FENCE);   // chunk (0,1): on its x=15 face AND its z=0 face
        putWorld(world, 16, 16, 15, BUBBLE);     // chunk (1,0): on its x=0 face and z=15 face, above the seam
        putWorld(world, 13, 18, 18, LAVA);       // chunk (0,1), interior of the cube
        putWorld(world, 18, 3, 13, AIR);         // chunk (1,0), interior of the cube
        // World-bottom pocket (chunk (0,0)): y 0..2, x 2..4, z 2..4 — replaces the floor at y=0.
        for (int wx = 2; wx <= 4; wx++) {
            for (int wy = 0; wy <= 2; wy++) {
                for (int wz = 2; wz <= 4; wz++) putWorld(world, wx, wy, wz, WATER);
            }
        }
        putWorld(world, 25, 31, 25, WATER);      // top row of chunk (1,1)
        return world;
    }

    /** The live edits, exercising every transition the face re-derive must handle (see the test bodies). */
    private static List<Edit> edits() {
        List<Edit> e = new ArrayList<>();
        e.add(new Edit(15, 10, 14, STONE));   // stone ON chunk (0,0)'s east face: (16,10,14) turns shell
        e.add(new Edit(15, 10, 14, WATER));   // ...and back: both sides must CLEAR again
        e.add(new Edit(16, 7, 15, STONE));    // chunk (1,0), west face + south face column: three chunks read it
        e.add(new Edit(14, 10, 13, STONE));   // one in from the face: the window reaches face cells
        e.add(new Edit(14, 10, 13, WATER));   // ...which must keep their exact cross value
        e.add(new Edit(16, 15, 16, STONE));   // the corner cell of chunk (1,1), on the seam row
        e.add(new Edit(16, 16, 16, LAVA));    // its column, other side of the seam
        e.add(new Edit(16, 16, 16, WATER));   // lava back to water
        e.add(new Edit(15, 15, 16, KELP));    // kelp (swimmable) on chunk (0,1)'s corner column, seam row
        e.add(new Edit(15, 5, 16, WATER));    // the waterlogged fence becomes water (neighbours go interior)
        e.add(new Edit(16, 16, 15, WATER));   // the bubble column becomes water
        e.add(new Edit(13, 18, 18, WATER));   // the lava pocket floods (clear direction, intra-chunk)
        e.add(new Edit(18, 3, 13, WATER));    // the air pocket floods
        e.add(new Edit(3, 1, 3, STONE));      // the bottom pocket's interior centre turns to stone
        e.add(new Edit(21, 31, 21, WATER));   // a second top-row water cell
        e.add(new Edit(12, 1, 12, AIR));      // the cube's bottom corner drains (its neighbours: shell)
        return e;
    }

    // ---- Oracles ----------------------------------------------------------------------------------

    /** The whole-world brute-force SHELL of a water cell: any of the 6 orthogonal neighbours — resolved
     *  across chunk faces through {@code chunks}, an absent chunk / row outside the built column / outside
     *  the world reading "not water" — is not swimmable water. */
    private static boolean bruteShell(ConcurrentHashMap<Long, NavSection[]> chunks, int wx, int wy, int wz) {
        return !waterWorld(chunks, wx - 1, wy, wz) || !waterWorld(chunks, wx + 1, wy, wz)
                || !waterWorld(chunks, wx, wy - 1, wz) || !waterWorld(chunks, wx, wy + 1, wz)
                || !waterWorld(chunks, wx, wy, wz - 1) || !waterWorld(chunks, wx, wy, wz + 1);
    }

    private static boolean waterWorld(ConcurrentHashMap<Long, NavSection[]> chunks, int wx, int wy, int wz) {
        if (wy < 0) return false;
        NavSection[] col = chunks.get(NavStore.key(wx >> 4, wz >> 4));
        if (col == null || (wy >> 4) >= col.length || col[wy >> 4] == null) return false;
        return NavSectionBuilder.shellWater(
                NavBlock.descriptor((short) col[wy >> 4].getTraversalGrid().navtype(wx & 15, wy & 15, wz & 15)));
    }

    /** Assert every cell of every BUILT chunk carries exactly the brute-force SHELL (water cells) or 0
     *  (others), and that no built cell reads UNKNOWN. Chunks absent from the store are skipped — the oracle
     *  reads the same store, so their absence is part of what it certifies. */
    private static void assertShellExact(String when, ConcurrentHashMap<Long, NavSection[]> chunks) {
        for (int[] c : CHUNKS) {
            NavSection[] col = chunks.get(NavStore.key(c[0], c[1]));
            if (col == null) continue;
            for (int wy = 0; wy < SECTIONS * 16; wy++) {
                TraversalGrid g = col[wy >> 4].getTraversalGrid();
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = (c[0] << 4) | lx, wz = (c[1] << 4) | lz;
                        int b = g.depthByte(lx, wy & 15, lz);
                        String at = when + " world (" + wx + "," + wy + "," + wz + ")";
                        assertFalse(TraversalGrid.depthUnknown(b), at + ": UNKNOWN on a built column");
                        boolean expected = waterWorld(chunks, wx, wy, wz)
                                && (!NavSectionBuilder.SHELL_MAINTAIN || bruteShell(chunks, wx, wy, wz));
                        assertEquals(expected, TraversalGrid.shell(b), at + ": SHELL");
                    }
                }
            }
        }
    }

    private static void assertWorldsEqual(String what, ConcurrentHashMap<Long, NavSection[]> expected,
            ConcurrentHashMap<Long, NavSection[]> actual) {
        for (int[] c : CHUNKS) {
            NavSection[] e = expected.get(NavStore.key(c[0], c[1]));
            NavSection[] a = actual.get(NavStore.key(c[0], c[1]));
            for (int i = 0; i < e.length; i++) {
                assertArrayEquals(e[i].getTraversalGrid().raw(), a[i].getTraversalGrid().raw(),
                        what + ": chunk(" + c[0] + "," + c[1] + ") section " + i + " packed shorts diverged");
                assertArrayEquals(e[i].getTraversalGrid().depthRaw(), a[i].getTraversalGrid().depthRaw(),
                        what + ": chunk(" + c[0] + "," + c[1] + ") section " + i + " depth bytes diverged");
            }
        }
    }

    // ---- Building the world the way the loader does ------------------------------------------------

    /** Build every chunk of {@code world} in the given order, reconciling after each put (the
     *  {@code ChunkNavLoader.buildChunk} sequence). */
    private static ConcurrentHashMap<Long, NavSection[]> buildWorld(Map<Long, PalettedContainer<BlockState>[]> world,
            int[][] order) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int[] c : order) {
            chunks.put(NavStore.key(c[0], c[1]), fullBuild(world.get(NavStore.key(c[0], c[1]))));
            EdgeScatter.reconcileBuild(chunks, c[0], c[1], k -> { });
        }
        return chunks;
    }

    private static List<int[][]> allOrders() {
        List<int[][]> out = new ArrayList<>();
        permute(new int[] { 0, 1, 2, 3 }, 0, out);
        return out;
    }

    private static void permute(int[] idx, int k, List<int[][]> out) {
        if (k == idx.length) {
            int[][] order = new int[idx.length][];
            for (int i = 0; i < idx.length; i++) order[i] = CHUNKS[idx[i]];
            out.add(order);
            return;
        }
        for (int i = k; i < idx.length; i++) {
            int t = idx[k]; idx[k] = idx[i]; idx[i] = t;
            permute(idx, k + 1, out);
            t = idx[k]; idx[k] = idx[i]; idx[i] = t;
        }
    }

    /** Run one live edit through the exact production flush sequence: enqueue, collect the touched faces,
     *  drain, reconcile. minY 0. */
    private static void flushEdit(ConcurrentHashMap<Long, NavSection[]> chunks, Edit e) {
        PendingPatches queue = new PendingPatches();
        enqueue(queue, chunks, e);
        EdgeScatter.collect(queue, 0);
        NavGridUpdater.drain(queue, 0, chunks);
        EdgeScatter.reconcile(chunks, 0, k -> { });
    }

    private static void enqueue(PendingPatches queue, ConcurrentHashMap<Long, NavSection[]> chunks, Edit e) {
        NavSection section = chunks.get(NavStore.key(e.cx(), e.cz()))[e.wy() >> 4];
        NavGridUpdater.enqueueIfChanges(queue, section, e.lx(), e.wy() & 15, e.lz(),
                BlockPos.asLong(e.wx(), e.wy(), e.wz()), NavBlock.navtypeFor(e.state()));
    }

    // ---- Test 1: the predicate ----------------------------------------------------------------------

    /** The ONE water predicate every site shares is {@code NavBlock.isSwimmableWater}: kelp and seagrass are
     *  water; a bubble column, a waterlogged solid, lava and air are not. Pinned over every navtype. */
    @Test
    void shellWaterIsSwimmableWater() {
        for (int nt = 0; nt < NavBlock.navtypeCount(); nt++) {
            long d = NavBlock.descriptor((short) nt);
            assertEquals(NavBlock.isSwimmableWater(d), NavSectionBuilder.shellWater(d), "navtype " + nt);
        }
        assertTrue(NavSectionBuilder.shellWater(NavBlock.descriptorFor(WATER)), "water");
        assertTrue(NavSectionBuilder.shellWater(NavBlock.descriptorFor(KELP)), "kelp is swimmable water");
        assertTrue(NavSectionBuilder.shellWater(NavBlock.descriptorFor(SEAGRASS)), "seagrass is swimmable water");
        assertFalse(NavSectionBuilder.shellWater(NavBlock.descriptorFor(BUBBLE)), "a bubble column is not");
        assertFalse(NavSectionBuilder.shellWater(NavBlock.descriptorFor(WET_FENCE)), "a waterlogged fence is not");
        assertFalse(NavSectionBuilder.shellWater(NavBlock.descriptorFor(LAVA)), "lava is not");
        assertFalse(NavSectionBuilder.shellWater(NavBlock.descriptorFor(AIR)), "air is not");
        assertFalse(NavSectionBuilder.shellWater(NavBlock.descriptorFor(STONE)), "stone is not");
    }

    // ---- Test 2: build-order invariance + the whole-world oracle -----------------------------------

    @Test
    void buildOrderInvarianceAndReference() {
        DepthArm.withLayout(true, () -> {
            Map<Long, PalettedContainer<BlockState>[]> world = initialStates();
            ConcurrentHashMap<Long, NavSection[]> first = null;
            for (int[][] order : allOrders()) {
                ConcurrentHashMap<Long, NavSection[]> built = buildWorld(world, order);
                if (first == null) {
                    first = built;
                    assertShellExact("first order", built);
                } else {
                    assertWorldsEqual("build order " + orderName(order), first, built);
                }
            }
            // The named cells the fold exists for (world coordinates).
            ConcurrentHashMap<Long, NavSection[]> w = first;
            assertFalse(shell(w, 15, 10, 15), "the corner cell (two cross neighbours) is interior once all four are built");
            assertFalse(shell(w, 16, 10, 14), "an x-face cell of (1,0) is interior: its cross neighbour is water");
            assertFalse(shell(w, 16, 15, 16), "the seam-row corner cell of (1,1) is interior");
            assertFalse(shell(w, 15, 15, 14), "a row-15 face cell of (0,0): y+1 (row 0 above) and x+1 (across) are water");
            assertFalse(shell(w, 15, 16, 14), "a row-0 face cell of (0,0): y-1 (row 15 below) and x+1 are water");
            assertTrue(shell(w, 15, 5, 15), "the cell beside the waterlogged fence (across the z face) is shell");
            assertTrue(shell(w, 16, 5, 16), "the fence's x-face neighbour in (1,1) is shell");
            assertTrue(shell(w, 15, 16, 15), "the cell beside the bubble column (across the x face) is shell");
            assertTrue(shell(w, 12, 10, 12), "the cube's edge is shell (air beside it)");
            assertFalse(shell(w, 3, 1, 3), "the bottom pocket's centre is interior");
            assertTrue(shell(w, 3, 0, 3), "a world-bottom water cell is shell (nothing below)");
            assertTrue(shell(w, 25, 31, 25), "a top-row water cell is shell (nothing above)");
            assertFalse(shell(w, 14, 10, 14), "the kelp cell is water, and interior");
            assertFalse(shell(w, 14, 11, 14), "the cell above the kelp is interior (kelp counts as water)");
            assertTrue(shell(w, 13, 17, 18), "the cell under the lava pocket is shell");
            assertEquals(0, depthByte(w, 13, 18, 18) & TraversalGrid.SHELL, "the lava cell itself carries 0");
            assertEquals(0, depthByte(w, 8, 8, 8) & TraversalGrid.SHELL, "an air cell carries 0");
        });
    }

    private static String orderName(int[][] order) {
        StringBuilder sb = new StringBuilder();
        for (int[] c : order) sb.append('(').append(c[0]).append(',').append(c[1]).append(')');
        return sb.toString();
    }

    // ---- Test 3: a lone chunk is pessimistic; neighbours arriving clear exactly their face --------------

    @Test
    void faceCellsStayShellUntilTheNeighbourBuilds() {
        DepthArm.withLayout(true, () -> {
            Map<Long, PalettedContainer<BlockState>[]> world = initialStates();
            ConcurrentHashMap<Long, NavSection[]> w = new ConcurrentHashMap<>();
            w.put(NavStore.key(0, 0), fullBuild(world.get(NavStore.key(0, 0))));
            EdgeScatter.reconcileBuild(w, 0, 0, k -> { });
            assertTrue(shell(w, 15, 10, 14), "lone chunk: an x-face water cell is shell (neighbour unbuilt)");
            assertTrue(shell(w, 14, 10, 15), "lone chunk: a z-face water cell is shell");
            assertTrue(shell(w, 15, 10, 15), "lone chunk: the corner cell is shell");
            assertFalse(shell(w, 14, 10, 14), "lone chunk: a cell one in from the faces is interior");
            assertShellExact("lone chunk", w); // the oracle sees exactly the same store

            w.put(NavStore.key(1, 0), fullBuild(world.get(NavStore.key(1, 0))));
            EdgeScatter.reconcileBuild(w, 1, 0, k -> { });
            assertFalse(shell(w, 15, 10, 14), "east neighbour built: the x-face cell is re-derived interior");
            assertTrue(shell(w, 14, 10, 15), "...but the z-face cell still waits for the south neighbour");
            assertTrue(shell(w, 15, 10, 15), "...and so does the corner (its z cross neighbour is unbuilt)");
            assertFalse(shell(w, 16, 10, 14), "the new chunk's own face is exact too");
            assertShellExact("two chunks", w);

            w.put(NavStore.key(0, 1), fullBuild(world.get(NavStore.key(0, 1))));
            EdgeScatter.reconcileBuild(w, 0, 1, k -> { });
            assertFalse(shell(w, 14, 10, 15), "south neighbour built: the z-face cell clears");
            assertFalse(shell(w, 15, 10, 15), "both cross neighbours built: the corner clears (it never needed the diagonal chunk)");
            assertShellExact("three chunks", w);

            w.put(NavStore.key(1, 1), fullBuild(world.get(NavStore.key(1, 1))));
            EdgeScatter.reconcileBuild(w, 1, 1, k -> { });
            assertShellExact("four chunks", w);
        });
    }

    // ---- Test 4: patch ≡ rebuild, sequentially and as one batch, face + corner + seam cells included ---

    @Test
    void patchPathIsByteIdenticalToRebuild() {
        DepthArm.withLayout(true, () -> {
            List<Edit> edits = edits();

            // SUBJECT A — one flush per edit on the live-maintained world, checked after EVERY edit against
            // a from-scratch rebuild of the post-edit states (and against the oracle).
            ConcurrentHashMap<Long, NavSection[]> live = buildWorld(initialStates(), CHUNKS);
            Map<Long, PalettedContainer<BlockState>[]> oracleStates = initialStates();
            int n = 0;
            for (Edit ed : edits) {
                flushEdit(live, ed);
                putWorld(oracleStates, ed.wx(), ed.wy(), ed.wz(), ed.state());
                ConcurrentHashMap<Long, NavSection[]> rebuilt = buildWorld(oracleStates, CHUNKS);
                assertWorldsEqual("sequential flush, after edit #" + n + " " + ed, rebuilt, live);
                assertShellExact("sequential flush, after edit #" + n, live);
                n++;
            }

            // SUBJECT B — every edit in ONE flush (the batch drain), against the same final rebuild.
            ConcurrentHashMap<Long, NavSection[]> batch = buildWorld(initialStates(), CHUNKS);
            PendingPatches queue = new PendingPatches();
            for (Edit ed : edits) enqueue(queue, batch, ed);
            EdgeScatter.collect(queue, 0);
            NavGridUpdater.drain(queue, 0, batch);
            EdgeScatter.reconcile(batch, 0, k -> { });
            ConcurrentHashMap<Long, NavSection[]> rebuilt = buildWorld(oracleStates, CHUNKS);
            assertWorldsEqual("batch flush", rebuilt, batch);
            assertShellExact("batch flush", batch);
        });
    }

    /** The named transitions, so a broken direction reports which one. */
    @Test
    void faceTransitionsLandOnTheRightCells() {
        DepthArm.withLayout(true, () -> {
            ConcurrentHashMap<Long, NavSection[]> w = buildWorld(initialStates(), CHUNKS);

            assertFalse(shell(w, 16, 10, 14), "pre-edit: (1,0)'s west-face cell is interior");
            assertFalse(shell(w, 14, 10, 14), "pre-edit: the cell behind chunk (0,0)'s face cell is interior");

            // SET across the face: stone on chunk (0,0)'s east face.
            flushEdit(w, new Edit(15, 10, 14, STONE));
            assertTrue(shell(w, 16, 10, 14), "SET: the abutting (1,0) reader gains SHELL across the face");
            assertTrue(shell(w, 14, 10, 14), "SET: chunk (0,0)'s own neighbour of the edit gains SHELL");
            assertTrue(shell(w, 15, 9, 14), "SET: the cell below the edit gains SHELL");
            assertFalse(shell(w, 17, 10, 14), "SET: two cells in stays interior");
            assertFalse(shell(w, 16, 10, 13), "SET: the diagonal neighbour stays interior");
            assertEquals(0, depthByte(w, 15, 10, 14) & TraversalGrid.SHELL,
                    "the stone cell itself carries 0 (meaningless on a non-water cell)");

            // CLEAR across the face: the stone becomes water again.
            flushEdit(w, new Edit(15, 10, 14, WATER));
            assertFalse(shell(w, 16, 10, 14), "CLEAR: the (1,0) reader is interior again");
            assertFalse(shell(w, 14, 10, 14), "CLEAR: chunk (0,0)'s neighbour is interior again");
            assertFalse(shell(w, 15, 10, 14), "CLEAR: the re-flooded face cell is itself interior");

            // A patch one in from the face re-derives the face cell pessimistically in the drain; the
            // reconcile must restore its exact cross value (the "keeps cross contribution" case).
            flushEdit(w, new Edit(14, 10, 13, STONE));
            assertFalse(shell(w, 15, 10, 14), "a neighbouring edit must not regress the face cell to shell");
            assertTrue(shell(w, 15, 10, 13), "...while the face cell beside the new stone is shell");
            assertFalse(shell(w, 16, 10, 14), "the cross reader is untouched by an interior edit");

            // An edit ON the neighbour's face cell to a non-water block and back, seen from this side.
            flushEdit(w, new Edit(16, 12, 14, BUBBLE));
            assertTrue(shell(w, 15, 12, 14), "a bubble column across the face makes this side's reader shell");
            flushEdit(w, new Edit(16, 12, 14, WATER));
            assertFalse(shell(w, 15, 12, 14), "...and its removal clears it again");
        });
    }

    // ---- Test 5: the -Pshell=false arm and the nibble layout ---------------------------------------

    /** With maintenance OFF every water cell is written SHELL (the fail-safe: a consumer never prunes),
     *  at build, at patch and across a face reconcile. */
    @Test
    void unmaintainedArmMarksEveryWaterCellShell() {
        DepthArm.withLayout(true, () -> DepthArm.withShell(false, () -> {
            ConcurrentHashMap<Long, NavSection[]> w = buildWorld(initialStates(), CHUNKS);
            assertShellExact("unmaintained build", w);
            assertTrue(shell(w, 14, 10, 14), "interior cell reads SHELL when unmaintained");
            for (Edit ed : edits()) flushEdit(w, ed);
            assertShellExact("unmaintained patches", w);
        }));
    }

    /** Under the NIBBLE layout the bit does not exist: build + reconcile + patches never touch a depth byte
     *  beyond what the nibble pipeline writes (bit 3 there is part of the floorGap count). */
    @Test
    void nibbleLayoutIsUntouched() {
        DepthArm.withLayout(false, () -> {
            Map<Long, PalettedContainer<BlockState>[]> world = initialStates();
            ConcurrentHashMap<Long, NavSection[]> reconciled = buildWorld(world, CHUNKS);
            ConcurrentHashMap<Long, NavSection[]> intra = new ConcurrentHashMap<>();
            for (int[] c : CHUNKS) intra.put(NavStore.key(c[0], c[1]), fullBuild(world.get(NavStore.key(c[0], c[1]))));
            for (int[] c : CHUNKS) {
                NavSection[] a = reconciled.get(NavStore.key(c[0], c[1]));
                NavSection[] b = intra.get(NavStore.key(c[0], c[1]));
                for (int i = 0; i < a.length; i++) {
                    assertArrayEquals(b[i].getTraversalGrid().depthRaw(), a[i].getTraversalGrid().depthRaw(),
                            "nibble layout: reconcileBuild must not touch depth bytes");
                }
            }
            for (Edit ed : edits()) flushEdit(reconciled, ed);
            // The patched nibble grid equals a rebuild of the post-edit states (the nibble path is unchanged).
            Map<Long, PalettedContainer<BlockState>[]> after = initialStates();
            for (Edit ed : edits()) putWorld(after, ed.wx(), ed.wy(), ed.wz(), ed.state());
            assertWorldsEqual("nibble patches", buildWorld(after, CHUNKS), reconciled);
        });
    }

    // ---- Plumbing ---------------------------------------------------------------------------------

    private static int depthByte(ConcurrentHashMap<Long, NavSection[]> chunks, int wx, int wy, int wz) {
        return chunks.get(NavStore.key(wx >> 4, wz >> 4))[wy >> 4].getTraversalGrid()
                .depthByte(wx & 15, wy & 15, wz & 15);
    }

    private static boolean shell(ConcurrentHashMap<Long, NavSection[]> chunks, int wx, int wy, int wz) {
        return TraversalGrid.shell(depthByte(chunks, wx, wy, wz));
    }

    /** A full column build — classify per section, overscan flags, column depth sweep (the intra fold). */
    private static NavSection[] fullBuild(PalettedContainer<BlockState>[] secs) {
        NavSection[] sections = new NavSection[secs.length];
        boolean[] allAir = new boolean[secs.length];
        for (int i = 0; i < secs.length; i++) {
            sections[i] = NavSection.create(BlockPos.ZERO);
            allAir[i] = NavSectionBuilder.classifyNavtypes(secs[i], false, sections[i].getTraversalGrid(), null);
        }
        for (int i = 0; i < secs.length; i++) {
            NavSection above = i + 1 < secs.length ? sections[i + 1] : null;
            NavSectionBuilder.computeFlags(sections[i].getTraversalGrid(), allAir[i],
                    (above == null || allAir[i + 1]) ? null : above.getTraversalGrid());
        }
        NavSectionBuilder.computeDepth(sections);
        return sections;
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<BlockState>[] newColumn(int n) {
        PalettedContainer<BlockState>[] secs = new PalettedContainer[n];
        for (int i = 0; i < n; i++) {
            secs[i] = new PalettedContainer<>(AIR, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        }
        return secs;
    }

    /** Place a block at WORLD y in a column (section {@code wy>>4}, local row {@code wy&15}). */
    private static void put(PalettedContainer<BlockState>[] secs, int x, int wy, int z, BlockState st) {
        secs[wy >> 4].set(x, wy & 15, z, st);
    }

    /** Place a block at a WORLD position across the 2×2 chunk block. */
    private static void putWorld(Map<Long, PalettedContainer<BlockState>[]> world, int wx, int wy, int wz,
            BlockState st) {
        put(world.get(NavStore.key(wx >> 4, wz >> 4)), wx & 15, wy, wz & 15, st);
    }
}
