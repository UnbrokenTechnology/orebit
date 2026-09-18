package com.orebit.mod.worldmodel.pathing;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Prices {@link NavSectionBuilder#patchCell} — the per-block-change nav-grid maintenance that runs on
 * EVERY server-side block change in a tracked chunk (crop growth, pistons, TNT, other players — not just
 * the bot's edits). This is the invalidation-cost gate for the floorGap/runUp depth nibbles
 * (docs/Optimizations/09_depth_nibbles.md): the nibble maintenance adds an upward floorGap sweep (≤15
 * cells, ≤1 seam into {@code above}) and a downward runUp sweep (≤15 cells, ≤1 seam into {@code below})
 * to each patch. Regression bar (from the adoption measurement): nibble maintenance cost ≤ +10% ns/patch
 * on every scenario (measured worst +1.8%), and the absolute ns/patch × a hostile storm rate
 * (~10k changes/s) comfortably sub-millisecond per tick (measured ~1.4–2.1 µs/patch).
 *
 * <p><b>Fixture:</b> one chunk column (6 sections, y 0..95) built the COLUMN way — {@code
 * classifyNavtypes} per section, {@code computeFlags} with vertical overscan, {@code computeDepth} — with
 * realistic strata: bedrock floor, ~40 rows of stone with two air cave pockets, a dirt/grass surface, air
 * above. (A {@code buildFlatChunks}-style single-section {@code classifyInto} fixture would leave the
 * depth nibbles UNKNOWN and bench nothing — the doc's named trap.)
 *
 * <p><b>Op:</b> one {@code patchCell(section, above, below, lx, ly, lz, state)} — exactly {@link
 * NavGridUpdater}'s call shape — over a pre-generated cycle of (cell, state) pairs (no per-op allocation),
 * states alternating stone/air so every patch actually toggles standability (the nibble's worst case).
 *
 * <p><b>Scenarios:</b> {@code SCATTER} (uniform-random cells — cache-miss upper bound), {@code DIG} (a
 * descending shaft dug then refilled — the bot's own applyEdits storm; clustered, seam-crossing every 16
 * cells), {@code TOGGLE} (one mid-stone cell alternating — fixed-overhead isolation, branch-predictor
 * best case), {@code SEAM} ({@code ly ∈ {0,1,2,13,14,15}} — maximum cross-section work: the below-seam
 * flags pass and the above/below depth passes together), {@code WATER} (the gate-3 SHELL-maintenance
 * fixture of DESIGN-water-surface-flood.md, added 2026-09-17: a different column -- bedrock, stone
 * y 1..{@value #OCEAN_FLOOR_TOP}, an OCEAN layer y {@value #OCEAN_FLOOR_TOP}+1..{@value #OCEAN_TOP} that
 * crosses the y=31/32 section seam, air above -- and a cycle of PAIRED ops on ocean cells: op {@code 2j}
 * turns a water cell to stone (even {@code j}) or air (odd {@code j}), op {@code 2j+1} restores water, so
 * EVERY op flips the cell's water-ness and a 6-neighbour water gather around it has real work to do. The
 * cells rotate through three classes by {@code j % 3}: INTERIOR ({@code lx, lz, ly} all in 1..14), SEAM
 * ({@code y} in {31, 32}, the two water rows either side of the section boundary) and FACE ({@code lx} or
 * {@code lz} in {0, 15}, where a neighbour lies in the next chunk). It runs on the pre-shell code
 * (nothing reads water-ness in patchCell today) so its number is the baseline the SHELL bit's build/patch
 * cost is judged against), and {@code POND} (gate 3's own patch fixture: the strata column with a LAKE cut
 * into its surface band — x/z 2..13, y 37..44 — and uniform-random water<->stone toggles inside it, so every
 * patch moves standability AND the SHELL bit of up to seven cells), and {@code ARC} (uniform-random cells of the AIR
 * body cycling {@code cobweb / air / vine / air} — every patch toggles {@code uninterrupted} WITHOUT
 * toggling standability, isolating the gate-2 {@link TraversalGrid#JUMP_CLEAR} 7-row patch window; the
 * cobweb half leaves scan-transparency untouched too, the vine half flips it, so the DEEP-bit repair is
 * exercised on alternate ops).
 *
 * <p>Run: {@code ./gradlew :<ver>:jmh -Pbench=PatchStormBenchmark}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 6, time = 2)
@Fork(2) // overridden to forks(0) by BenchmarkRunnerTest (must stay in the bootstrapped-MC JVM)
public class PatchStormBenchmark {

    @Param({"SCATTER", "DIG", "TOGGLE", "SEAM", "WATER", "POND", "ARC"})
    private String scenario;

    /** The depth-byte LAYOUT arm ({@link DepthArm}; {@code -Pdepth=}). {@code nibble} = the historical
     *  fixpoint floorGap repair; any bits arm = the bounded exact predicate-bit repair. Applied before the
     *  column is built. */
    @Param({"nibble"})
    private String depthLayout;

    /** The SHELL-bit MAINTENANCE arm ({@link DepthArm#applyShell}; {@code -Pshell=true|false}; gate 3).
     *  Bits layout only. Only {@code WATER} and {@code POND} have water cells to maintain; the four standing scenarios price
     *  the {@code shellWater} test the re-derive adds per window cell (a mask test on a decoded descriptor)
     *  and nothing else. */
    @Param({"true"})
    private String shellMaintain;

    private static final int SECTIONS = 6;    // y 0..95
    private static final int SURFACE_TOP = 44; // grass at y=44; stone 1..40, dirt 41..43, bedrock 0
    /** WATER column: stone y 1..24 (the sea floor), water y 25..46 (22 deep, crossing the 31/32 seam). */
    static final int OCEAN_FLOOR_TOP = 24, OCEAN_TOP = 46;
    /** POND: the lake replacing the surface band — x/z 2..13, y {@value #POND_BOTTOM}..{@value #SURFACE_TOP}. */
    private static final int POND_BOTTOM = 37;
    private static final int POND_MIN_XZ = 2, POND_MAX_XZ = 13;

    private NavSection[] column;

    // The pre-generated op cycle (power-of-two length so the measured op masks, never divides).
    private int[] opSection;
    private int[] opLx;
    private int[] opLy;
    private int[] opLz;
    private BlockState[] opState;
    private int opMask;
    private int cursor;

    private static boolean bootstrapped = false;

    @Setup(Level.Trial)
    public void setup() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }

        DepthArm.apply(depthLayout); // before the column is built: a grid is built and patched under one layout
        DepthArm.applyShell(shellMaintain);
        column = "WATER".equals(scenario) ? buildOceanColumn()
                : "POND".equals(scenario) ? buildPondColumn() : buildStrataColumn();
        buildOps();
    }

    /**
     * The WATER column: bedrock y=0, stone y 1..{@value #OCEAN_FLOOR_TOP}, water y {@value #OCEAN_FLOOR_TOP}+1
     * ..{@value #OCEAN_TOP}, air above -- built the same column way as {@link #buildStrataColumn} (navtypes,
     * overscan flags, depth sweep) so every seam/depth pass runs against a maintained grid.
     */
    static NavSection[] buildOceanColumn() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        NavSection[] sections = new NavSection[SECTIONS];
        boolean[] allAir = new boolean[SECTIONS];
        for (int i = 0; i < SECTIONS; i++) {
            PalettedContainer<BlockState> states = new PalettedContainer<>(
                air, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
            boolean any = false;
            for (int ly = 0; ly < 16; ly++) {
                int y = i * 16 + ly;
                BlockState s = y == 0 ? bedrock : y <= OCEAN_FLOOR_TOP ? stone : y <= OCEAN_TOP ? water : air;
                if (s == air) continue;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        states.set(x, ly, z, s);
                    }
                }
                any = true;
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

    /** The strata chunk column, built the column way (navtypes → overscan flags → depth sweep). */
    static NavSection[] buildStrataColumn() {
        return buildColumn(false);
    }

    /** The strata column with a LAKE cut into its surface band (the {@code POND} scenario's own fixture —
     *  the four standing scenarios keep {@link #buildStrataColumn} byte-identical): water at x/z 2..13,
     *  y {@value #POND_BOTTOM}..{@value #SURFACE_TOP}, the rim and floor stone/dirt, air above. Most of its
     *  cells are INTERIOR water, so a water↔stone toggle inside it moves the SHELL bit of up to seven cells
     *  per patch. */
    static NavSection[] buildPondColumn() {
        return buildColumn(true);
    }

    private static boolean inPond(int x, int y, int z) {
        return x >= POND_MIN_XZ && x <= POND_MAX_XZ && z >= POND_MIN_XZ && z <= POND_MAX_XZ
                && y >= POND_BOTTOM && y <= SURFACE_TOP;
    }

    private static NavSection[] buildColumn(boolean pond) {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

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
                        BlockState s;
                        if (y == 0) s = bedrock;
                        else if (pond && inPond(x, y, z)) s = water;
                        else if (y <= 40) s = inCave(x, y, z) ? air : stone;
                        else if (y <= 43) s = dirt;
                        else if (y == SURFACE_TOP) s = grass;
                        else s = air;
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

    /** Two deterministic air cave pockets inside the stone body (one crossing the y=16..31 seam). */
    static boolean inCave(int x, int y, int z) {
        return (x >= 3 && x <= 8 && z >= 3 && z <= 8 && y >= 10 && y <= 14)
                || (x >= 9 && x <= 14 && z >= 2 && z <= 7 && y >= 24 && y <= 34);
    }

    /** WATER op state codes (the 5th int of a WATER cell entry). */
    private static final int ST_STONE = 0, ST_AIR = 1, ST_WATER = 2;

    private void buildOps() {
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        List<int[]> cells = new ArrayList<>(); // {sectionIndex, lx, ly, lz[, state]}
        Random rng = new Random(42);
        switch (scenario) {
            case "WATER":
                // Paired ops on ocean cells: 2j knocks the water out (stone / air by j's parity), 2j+1
                // puts it back -- every op flips water-ness. Cell class rotates interior / seam / face.
                for (int j = 0; j < 2048; j++) {
                    int lx, ly, lz, y;
                    switch (j % 3) {
                        case 0: // INTERIOR: no neighbour outside this section or chunk
                            do { y = OCEAN_FLOOR_TOP + 1 + rng.nextInt(OCEAN_TOP - OCEAN_FLOOR_TOP); }
                            while ((y & 15) == 0 || (y & 15) == 15);
                            lx = 1 + rng.nextInt(14);
                            lz = 1 + rng.nextInt(14);
                            break;
                        case 1: // SEAM: the water rows either side of the y=31/32 section boundary
                            y = rng.nextBoolean() ? 31 : 32;
                            lx = rng.nextInt(16);
                            lz = rng.nextInt(16);
                            break;
                        default: // FACE: one lateral neighbour lies in the next chunk (dropped by patchCell)
                            y = OCEAN_FLOOR_TOP + 1 + rng.nextInt(OCEAN_TOP - OCEAN_FLOOR_TOP);
                            if (rng.nextBoolean()) { lx = rng.nextBoolean() ? 0 : 15; lz = rng.nextInt(16); }
                            else { lz = rng.nextBoolean() ? 0 : 15; lx = rng.nextInt(16); }
                            break;
                    }
                    ly = y & 15;
                    int si = y >> 4;
                    cells.add(new int[] { si, lx, ly, lz, (j % 2 == 0) ? ST_STONE : ST_AIR });
                    cells.add(new int[] { si, lx, ly, lz, ST_WATER });
                }
                break;
            case "SCATTER":
                for (int i = 0; i < 4096; i++) {
                    cells.add(new int[] { rng.nextInt(SECTIONS), rng.nextInt(16), rng.nextInt(16), rng.nextInt(16) });
                }
                break;
            case "DIG":
                // A shaft at (8,8) from the surface to just above bedrock, dug top-down then refilled —
                // repeated to fill the cycle. Alternating air/stone rides the pass parity below.
                for (int pass = 0; pass < 24; pass++) {
                    for (int y = SURFACE_TOP; y >= 1; y--) {
                        cells.add(new int[] { y >> 4, 8, y & 15, 8 });
                    }
                }
                break;
            case "TOGGLE":
                for (int i = 0; i < 1024; i++) {
                    cells.add(new int[] { 1, 8, 6, 8 }); // y=22, mid-stone
                }
                break;
            case "SEAM":
                int[] seamRows = { 0, 1, 2, 13, 14, 15 };
                for (int i = 0; i < 4096; i++) {
                    cells.add(new int[] { rng.nextInt(SECTIONS), rng.nextInt(16),
                            seamRows[rng.nextInt(seamRows.length)], rng.nextInt(16) });
                }
                break;
            case "POND":
                // Uniform-random cells INSIDE the lake (rim included), toggling water<->stone: every patch
                // moves standability AND the SHELL bit of the cell's water neighbours (the gate-3 maintenance
                // isolated, against the same strata for everything else).
                for (int i = 0; i < 4096; i++) {
                    int y = POND_BOTTOM + rng.nextInt(SURFACE_TOP - POND_BOTTOM + 1);
                    cells.add(new int[] { y >> 4, POND_MIN_XZ + rng.nextInt(POND_MAX_XZ - POND_MIN_XZ + 1),
                            y & 15, POND_MIN_XZ + rng.nextInt(POND_MAX_XZ - POND_MIN_XZ + 1) });
                }
                break;
            case "ARC":
                // Uniform-random cells of the air body above the surface (y 45..95): the state cycle below
                // toggles uninterrupted-ness only, never standability.
                for (int i = 0; i < 4096; i++) {
                    int y = SURFACE_TOP + 1 + rng.nextInt(SECTIONS * 16 - SURFACE_TOP - 1);
                    cells.add(new int[] { y >> 4, rng.nextInt(16), y & 15, rng.nextInt(16) });
                }
                break;
            default:
                throw new IllegalArgumentException("unknown scenario: " + scenario);
        }
        BlockState[] arcCycle = {
                Blocks.COBWEB.defaultBlockState(), air, Blocks.VINE.defaultBlockState(), air };

        // Round the cycle down to a power of two so the measured op indexes with a mask.
        int n = Integer.highestOneBit(cells.size());
        opSection = new int[n];
        opLx = new int[n];
        opLy = new int[n];
        opLz = new int[n];
        opState = new BlockState[n];
        BlockState open = "POND".equals(scenario) ? Blocks.WATER.defaultBlockState() : air;
        for (int i = 0; i < n; i++) {
            int[] c = cells.get(i);
            opSection[i] = c[0];
            opLx[i] = c[1];
            opLy[i] = c[2];
            opLz[i] = c[3];
            // Alternate so every patch toggles standability — the depth maintenance's worst case. DIG
            // alternates per PASS (dig the shaft out, then refill it), everything else per op. WATER
            // carries its state per entry (the paired water-out / water-back cycle above); POND toggles
            // stone <-> WATER instead of stone <-> air; ARC instead cycles cobweb / air / vine / air
            // (uninterrupted toggles, standability never does).
            if ("ARC".equals(scenario)) {
                opState[i] = arcCycle[i & 3];
                continue;
            }
            if (c.length > 4) {
                opState[i] = c[4] == ST_WATER ? water : c[4] == ST_STONE ? stone : air;
            } else {
                boolean toStone = "DIG".equals(scenario) ? ((i / 44) % 2 == 0) : (i % 2 == 0);
                opState[i] = toStone ? stone : open;
            }
        }
        opMask = n - 1;
        cursor = 0;
    }

    @Benchmark
    public void patch() {
        int i = cursor++ & opMask;
        int si = opSection[i];
        NavSection above = si + 1 < SECTIONS ? column[si + 1] : null;
        NavSection below = si > 0 ? column[si - 1] : null;
        NavSectionBuilder.patchCell(column[si], above, below, opLx[i], opLy[i], opLz[i], opState[i]);
    }
}
