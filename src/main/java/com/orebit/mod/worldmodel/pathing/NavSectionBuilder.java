package com.orebit.mod.worldmodel.pathing;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.function.IntConsumer;

import com.orebit.mod.OrebitCommon;
import com.orebit.mod.platform.SectionPalette;
import com.orebit.mod.platform.Sections;
import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.resource.ResourceClasses;

import net.minecraft.core.IdMap;
import net.minecraft.util.BitStorage;
import net.minecraft.util.CrudeIncrementalIntIdentityHashBiMap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

public final class NavSectionBuilder {
    private NavSectionBuilder() {}

    // 16x16x16 array extends 2 extra blocks in all directions into neighboring
    // chunks. This lets us answer questions about neighbors and headroom.
    public static BlockState[] blocks = new BlockState[4096];

    volatile static boolean sink;

    // Per-THREAD scratch (slot-per-cell + resolved descriptors). The classify/flags kernels read/write
    // only these plus the grids they're handed, so they are safe to run on a worker pool — we
    // deliberately do NOT couple them to single-threaded execution. Reusing per thread also avoids
    // ~64 KB of garbage per section. (The remaining single-thread touchpoint is NavSectionPool; make it
    // concurrent/per-thread when section building is moved off the tick thread.) The descriptor scratch
    // carries NavFlags.OVERSCAN_ROWS extra rows above the section (y = 16..18, indices 4096..4863) filled
    // from the section ABOVE, so top-row flag computation sees real blocks — see NavFlags "Boundary
    // handling".
    private static final ThreadLocal<int[]> SLOT_SCRATCH = ThreadLocal.withInitial(() -> new int[4096]);
    private static final ThreadLocal<long[]> DESC_SCRATCH =
            ThreadLocal.withInitial(() -> new long[NavFlags.SCRATCH_SIZE]);
    // Per-column state carried across sections by the depth sweeps (computeDepth): 256 columns, index
    // (z<<4)|x. A holds the value below/above (floorGap / runUp), B the paired fact (standability of the
    // cell below / navtype of the cell above). Same per-thread pattern as the scratches above.
    private static final ThreadLocal<int[]> DEPTH_COL_A = ThreadLocal.withInitial(() -> new int[256]);
    private static final ThreadLocal<int[]> DEPTH_COL_B = ThreadLocal.withInitial(() -> new int[256]);
    // The BITS-layout JUMP_CLEAR carry (gate 2): per column, the number of consecutive uninterrupted
    // cells strictly ABOVE the cell being swept (the descending sweep), saturating at JUMP_CLEAR_ROWS (4).
    private static final ThreadLocal<int[]> DEPTH_COL_U = ThreadLocal.withInitial(() -> new int[256]);

    // ---- The per-navtype DEPTH CLASS table (BITS layout) --------------------------------------------
    //
    // One byte per navtype, indexed by the RAW 10-bit grid navtype, holding the five predicate bits the
    // BITS-layout depth sweeps and repairs test per cell — so the hot loops read ONE byte from a
    // <=1 KB L1-resident table and test ONE bit, instead of decoding the 8-byte descriptor and running
    // the 3-test scanTransparent / 6-test uninterrupted / 3-test shellWater predicates on it. The table
    // is a pure function of NavBlock's descriptor table: entry i == the five predicates of descriptor(i).
    //
    // SIZE: TraversalGrid.NAVTYPE_CAPACITY — the 10-bit grid cap (1024), the same cap NavBlock's
    // descriptor table is bounded by. NEVER a counted number (hard rule: no hardcoded navtype counts):
    // a raw grid navtype can never exceed NAVTYPE_MASK, so every read is in bounds whatever the live
    // count is, and a count beyond the cap (error-logged by NavBlock, never thrown) truncates here
    // exactly as the grid cells themselves truncate.
    //
    // GROWTH: navtypes are appended by NavBlock.intern only — reached from NavBlock's static init and,
    // post-init, from NavBlock.applyProtected (each protected entry SPLITS states into new navtypes at
    // config install and on every `/bot config reload`). Interned descriptors are immutable (intern
    // appends; nothing rewrites an entry), so the table only ever needs EXTENDING. Rather than hooking
    // each growth site from here (a navblock -> pathing dependency, the wrong direction), depthClasses()
    // compares NavBlock.navtypeCount() against the count it last classified — one static load + one
    // compare per column build / per patch, never per cell — and refills the whole table when they
    // differ. Every growth site funnels through navtypeCount, so none can be missed.
    //
    // THREAD-SAFETY: written on the tick thread only, and read on the tick thread only. Column builds
    // (ChunkNavBuilder, NavWarmup), the patch drain (NavGridUpdater -> patchCells) and EdgeScatter all
    // run on the tick thread, and applyProtected runs there too (ConfigLoader.install, after draining
    // the planner pool). Planner-pool workers never call into computeDepth or the repairs, so they never
    // read this table. If section building is ever moved to a worker pool, the refill must move to the
    // growth site (applyProtected) under the same barrier that publishes the descriptor table — a lazy
    // per-thread check would race a concurrent grower. Refilling is idempotent (same descriptors, same
    // bytes), so even a redundant refill writes identical values.
    private static final byte[] DEPTH_CLASS = new byte[TraversalGrid.NAVTYPE_CAPACITY];
    private static int depthClassCount = 0; // NavBlock.navtypeCount() at the last refill; 0 = never

    /** Class bit: {@link NavBlock#isStandable}. Deliberately EQUAL to {@link TraversalGrid#STANDABLE_BELOW}
     *  so the ascending sweep's cell-below carry stores {@code cls & CLS_STANDABLE} into the depth byte
     *  as-is (no compare/select per cell). */
    static final int CLS_STANDABLE = TraversalGrid.STANDABLE_BELOW;
    /** Class bit: {@link #scanTransparent}. */
    static final int CLS_TRANSPARENT = 1 << 4;
    /** Class bit: {@link #uninterrupted}. */
    static final int CLS_UNINTERRUPTED = 1 << 5;
    /** Class bit: {@link #shellWater}. */
    static final int CLS_WATER = 1 << 6;
    /** Class bit: the descriptor takes the scatter branch ({@code (d & NavBlock.SCATTER_MASK) != 0}). */
    static final int CLS_SCATTER = 1 << 7;

    static {
        // The four predicate bits sit at 4..7 so CLS_STANDABLE can be whatever TraversalGrid's bit is
        // without colliding — as long as that bit stays inside the low nibble, which the layout fixes.
        if (CLS_STANDABLE >= 1 << 4) throw new AssertionError("CLS_STANDABLE must sit in the low nibble");
    }

    /**
     * The depth-class table, refilled when the navtype table has grown since the last call (see the field
     * comment for the growth sites, the sizing rule and the thread-safety contract). Called ONCE per
     * column build and once per patch entry — never per cell — and the returned array is read by index
     * with the raw grid navtype.
     */
    static byte[] depthClasses() {
        int n = NavBlock.navtypeCount();
        if (n != depthClassCount) refillDepthClasses(n);
        return DEPTH_CLASS;
    }

    /** The class byte of one descriptor — the ONE place the five predicates are folded into class bits;
     *  the tests' oracles keep calling the predicates on descriptors, so this is what they pin. */
    static int depthClassOf(long d) {
        return (NavBlock.isStandable(d) ? CLS_STANDABLE : 0)
                | (scanTransparent(d) ? CLS_TRANSPARENT : 0)
                | (uninterrupted(d) ? CLS_UNINTERRUPTED : 0)
                | (shellWater(d) ? CLS_WATER : 0)
                | ((d & NavBlock.SCATTER_MASK) != 0 ? CLS_SCATTER : 0);
    }

    private static void refillDepthClasses(int n) {
        int fill = Math.min(n, TraversalGrid.NAVTYPE_CAPACITY);
        for (int i = 0; i < fill; i++) {
            DEPTH_CLASS[i] = (byte) depthClassOf(NavBlock.descriptor((short) i));
        }
        depthClassCount = n;
    }
    // (A third per-column carry, DEPTH_COL_FLUID, used to live here: it held "the cell below was fluid",
    // the second half of the old FLOWING test. The fluid term (now HAS_FLUID_NEIGHBOR) is ANY-FLUID and
    // UNCONDITIONAL — no cell-below read — so the carry is gone; see NavFlags' HAS_FLUID_NEIGHBOR section.)
    private static final long AIR_DESC = NavBlock.descriptor(NavBlock.AIR);

    // LEGACY reflection helpers, consumed ONLY by the JMH reference benchmark
    // (profile.BlockReadBenchmark, PRD §8). The RUNTIME read+classify path uses the
    // self-degrading platform/SectionPalette instead, so these are no longer on the live
    // pipeline. Kept until the benchmark is ported. The static init below must NOT throw —
    // that would break NavSectionBuilder class-load (and the whole pipeline) on versions whose
    // PalettedContainer internals differ (e.g. pre-1.18, before the Data record).
    private static Field dataField;
    private static Field storageField;
    private static Field paletteField;
    private static Field linearValuesField;
    private static Field hashMapValuesField;
    private static Field globalRegistryField;

    static {
        try {
            // Field inside PalettedContainer
            dataField = PalettedContainer.class.getDeclaredField("data");
            dataField.setAccessible(true);

            // Inner record class: PalettedContainer$Data(configuration, storage, palette)
            Class<?> dataClass = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");

            storageField = dataClass.getDeclaredField("storage");
            storageField.setAccessible(true);

            paletteField = dataClass.getDeclaredField("palette");
            paletteField.setAccessible(true);

            linearValuesField = LinearPalette.class.getDeclaredField("values");
            linearValuesField.setAccessible(true);

            hashMapValuesField = HashMapPalette.class.getDeclaredField("values");
            hashMapValuesField.setAccessible(true);

            globalRegistryField = GlobalPalette.class.getDeclaredField("registry");
            globalRegistryField.setAccessible(true);
        } catch (Throwable e) {
            // Benchmark-only helpers; don't fail class-load. The runtime path uses SectionPalette.
            OrebitCommon.LOGGER.debug("[Orebit] NavSectionBuilder legacy reflection unavailable: {}", e.toString());
        }

        // The grid packs the navtype into 10 bits (TraversalGrid.NAVTYPE_CAPACITY). If NavBlock ever
        // interns more navtypes than that (heavily-modded servers), the high index bits would collide
        // with the flag bits and cells would mis-resolve. The live count is well under 1024 on vanilla but
        // is NOT a constant — it moves with the MC version and at runtime with mining.protectedBlocks (see
        // NavBlock.applyProtected), which is exactly why this is a runtime check and not an assumption; do
        // not record a figure here. Warn loudly rather than corrupt silently. The fix if it ever trips is
        // to compact the descriptor to shed navtypes
        // (MOVEMENT-DESIGN §8), NOT to widen the cell. (AIR_DESC above already forced NavBlock
        // class-init, so the count is final here.)
        if (NavBlock.navtypeCount() > TraversalGrid.NAVTYPE_CAPACITY) {
            OrebitCommon.LOGGER.error("[Orebit] navtype count {} exceeds the {}-navtype nav-grid budget — "
                    + "grid cells will truncate and mis-resolve; compact the NavBlock descriptor (MOVEMENT-DESIGN §8).",
                    NavBlock.navtypeCount(), TraversalGrid.NAVTYPE_CAPACITY);
        }
    }

    public static BitStorage getStorageViaReflection(PalettedContainer<BlockState> container) {
        try {
            Object data = dataField.get(container);
            return (BitStorage) storageField.get(data);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to access storage", e);
        }
    }

    @SuppressWarnings("unchecked")
    public static Palette<BlockState> getPaletteViaReflection(PalettedContainer<BlockState> container) {
        try {
            Object data = dataField.get(container);
            return (Palette<BlockState>) paletteField.get(data);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to access palette", e);
        }
    }

    public static Object[] getArrayFieldViaReflection(LinearPalette<BlockState> palette) {
        try {
            return (Object[]) linearValuesField.get(palette);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to access LinearPalette.values", e);
        }
    }

    @SuppressWarnings("unchecked")
    public static CrudeIncrementalIntIdentityHashBiMap<BlockState> getBiMapFieldViaReflection(HashMapPalette<BlockState> palette) {
        try {
            return (CrudeIncrementalIntIdentityHashBiMap<BlockState>) hashMapValuesField.get(palette);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to access HashMapPalette.values", e);
        }
    }

    @SuppressWarnings("unchecked")
    public static IdMap<BlockState> getIdListFieldViaReflection(GlobalPalette<BlockState> palette) {
        try {
            return (IdMap<BlockState>) globalRegistryField.get(palette);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to access GlobalPalette.registry", e);
        }
    }

    /**
     * Single-section classify (navtypes + flags), with NO vertical overscan — flag reads above the
     * section resolve to air. This is the headless/test entry (no {@link LevelChunkSection}, no chunk
     * column); the live chunk build ({@link ChunkNavBuilder}) instead runs the two-pass column form —
     * {@link #classifyNavtypes} for every section, then {@link #computeFlags} with the section above's
     * grid in hand — so the top ~{@link NavFlags#OVERSCAN_ROWS} floor rows get honest hazard/slow/headroom
     * bits (see NavFlags "Boundary handling").
     */
    public static void classifyInto(PalettedContainer<BlockState> states, boolean onlyAir, TraversalGrid grid) {
        classifyInto(states, onlyAir, grid, null);
    }

    /**
     * As {@link #classifyInto(PalettedContainer, boolean, TraversalGrid)}, additionally reporting the
     * section-local cell index ({@code (y<<8)|(z<<4)|x}) of every nether-portal cell to {@code portalCells}
     * (nullable).
     */
    public static void classifyInto(PalettedContainer<BlockState> states, boolean onlyAir, TraversalGrid grid,
                                    IntConsumer portalCells) {
        boolean allAir = classifyNavtypes(states, onlyAir, grid, portalCells);
        computeFlags(grid, allAir, null);
    }

    /**
     * <b>Pass 1 of the column build</b> — resolve the section's block states to per-cell navtypes (flags
     * left zero; {@link #computeFlags} fills them once the whole column's navtypes exist, so each
     * section's flags can read the section above). Also reports nether-portal cells to {@code portalCells}
     * (nullable), the full-section discovery feed for {@link NetherPortalIndex}. <b>Fast-path
     * constraint:</b> when the palette holds no portal (the overwhelming case), the extra cost is exactly
     * one bit-test per palette entry — the 4096-cell collection pass runs ONLY when a portal entry is
     * actually present. Air-only sections skip everything.
     *
     * <p>A null {@code section} is all air: pre-1.18, an empty section is NULL in the chunk's section
     * array; 1.18+ always allocates a real (empty) LevelChunkSection, never null. Classifying it as
     * all-air rather than dereferencing it avoids the 1.17.1 NPE the moment a chunk with an empty section
     * ticked. Guard lives in core — harmless on 1.18+ where it never triggers.
     *
     * @return true if the section classified as uniform air — the hint {@link #computeFlags} uses to keep
     *         the big uniform-air recompute bypass (PRD §6.2).
     */
    public static boolean classifyNavtypes(LevelChunkSection section, TraversalGrid grid, IntConsumer portalCells) {
        return classifyNavtypes(section, grid, portalCells, null);
    }

    /**
     * As {@link #classifyNavtypes(LevelChunkSection, TraversalGrid, IntConsumer)}, additionally tallying
     * indexed-resource block counts into {@code resourceTallyOut} (nullable — see the core overload
     * {@link #classifyNavtypes(PalettedContainer, boolean, TraversalGrid, IntConsumer, int[])}).
     */
    public static boolean classifyNavtypes(LevelChunkSection section, TraversalGrid grid, IntConsumer portalCells,
                                           int[] resourceTallyOut) {
        if (section == null) return classifyNavtypes(null, true, grid, portalCells, resourceTallyOut);
        return classifyNavtypes(section.getStates(), Sections.hasOnlyAir(section), grid, portalCells, resourceTallyOut);
    }

    /**
     * Headless form of {@link #classifyNavtypes(LevelChunkSection, TraversalGrid, IntConsumer)} over a
     * bare state container ({@code states} is not touched when {@code onlyAir}, so it may be null then).
     */
    public static boolean classifyNavtypes(PalettedContainer<BlockState> states, boolean onlyAir,
                                           TraversalGrid grid, IntConsumer portalCells) {
        return classifyNavtypes(states, onlyAir, grid, portalCells, null);
    }

    /**
     * Core classify + optional resource tally. When {@code resourceTallyOut != null} (length
     * {@link ResourceClasses#COLUMN_COUNT}, caller-owned + pre-zeroed), the palette-decode loop also maps
     * each palette entry to its indexed resource column and, gated exactly like the portal collection,
     * runs one extra sequential 4096-cell pass to accumulate per-column raw counts. Resource-free sections
     * (the common case) pay only one {@code columnForBlock} lookup + compare per palette entry — never the
     * per-cell pass. A {@code null} tally (headless/benchmark callers) skips resources entirely, so those
     * paths are byte-identical to before. The hot 4096-cell navtype-resolution loop is untouched.
     */
    public static boolean classifyNavtypes(PalettedContainer<BlockState> states, boolean onlyAir,
                                           TraversalGrid grid, IntConsumer portalCells, int[] resourceTallyOut) {
        if (onlyAir) {
            fillRows(grid, NavBlock.AIR & 0xFFFF, 0, 0, NavSection.SIZE - 1);
            return true;
        }

        final int[] slotScratch = SLOT_SCRATCH.get();

        // Map the (small) palette to navtypes + descriptors once, then resolve every cell via its slot —
        // no per-cell state lookup. Only the navtype is stored; computeFlags re-derives descriptors from
        // the resident navtypes (one descriptor-table read per cell — the table is L1-resident).
        BlockState[] palette = SectionPalette.read(states, slotScratch);
        int[] slotToNavtype = new int[palette.length];
        long[] slotToDesc = new long[palette.length];
        // Per-call slot→resource-column map, allocated only when a tally was requested (same per-build
        // allocation as slotToNavtype/slotToDesc — this is the cold chunk-build path, not the search hot path).
        int[] slotToColumn = resourceTallyOut != null ? new int[palette.length] : null;
        boolean anyPortal = false;
        boolean anyResource = false;
        for (int s = 0; s < palette.length; s++) {
            short navtype = NavBlock.navtypeFor(palette[s]);
            slotToNavtype[s] = navtype & 0xFFFF;
            slotToDesc[s] = NavBlock.descriptor(navtype);
            anyPortal |= NavBlock.isNetherPortal(slotToDesc[s]); // nether-only gate (index feed); one bit-test per entry
            if (slotToColumn != null) {
                int col = ResourceClasses.columnForBlock(palette[s].getBlock());
                slotToColumn[s] = col;
                anyResource |= (col >= 0);                 // one compare per palette entry, like anyPortal
            }
        }
        // (No anyDoor computation here any more — the section-level door prefilter was measured useless and
        // removed per DESIGN-trapdoors.md §8; the per-pop openable context reads the feet descriptor directly.)

        // Portal collection: gated on the palette actually containing one (portals are vanishingly rare),
        // so the per-cell pass never taxes the normal classify path.
        if (portalCells != null && anyPortal) {
            for (int i = 0; i < 4096; i++) {
                if (NavBlock.isNetherPortal(slotToDesc[slotScratch[i]])) portalCells.accept(i);
            }
        }

        // Resource tally: gated on the palette actually containing an indexed block (mirrors the portal
        // gate). One sequential int[] read + gated increment per cell; feeds ChunkNavBuilder's per-section
        // log₂-encoded tally. The hot navtype-resolution loop below stays untouched.
        if (resourceTallyOut != null && anyResource) {
            for (int i = 0; i < 4096; i++) {
                int c = slotToColumn[slotScratch[i]];
                if (c >= 0) resourceTallyOut[c]++;
            }
        }

        for (int y = 0; y < NavSection.SIZE; y++) {
            for (int z = 0; z < NavSection.SIZE; z++) {
                for (int x = 0; x < NavSection.SIZE; x++) {
                    grid.set(x, y, z, slotToNavtype[slotScratch[(y << 8) | (z << 4) | x]], 0);
                }
            }
        }
        return false;
    }

    /**
     * <b>Resource-only re-tally of a live section</b> — the incremental block-change path
     * ({@code HpaMaintenance} resource re-tally; find-mine-resources design §8.5). Reproduces <b>exactly</b>
     * the resource-tally subset of {@link #classifyNavtypes} (the same {@link SectionPalette#read}, the same
     * {@link ResourceClasses#columnForBlock} palette gate, and the same gated 4096-cell increment pass), but
     * builds <b>no</b> navtype grid, flags, or depth nibbles — so it costs a small fraction of a full classify.
     * Writes raw per-column counts into {@code out} (length {@link ResourceClasses#COLUMN_COUNT}, caller-owned;
     * this method zeroes it first). A {@code null} / all-air section leaves {@code out} all-zero. The caller
     * log₂-encodes ({@link Log2Codec}) and writes/clears the pyramid row (an all-zero result CLEARS a row a
     * fully-mined section previously populated).
     */
    public static void tallyResources(LevelChunkSection section, int[] out) {
        if (section == null) { tallyResources((PalettedContainer<BlockState>) null, true, out); return; }
        tallyResources(section.getStates(), Sections.hasOnlyAir(section), out);
    }

    /**
     * Headless form of {@link #tallyResources(LevelChunkSection, int[])} over a bare state container
     * ({@code states} is not touched when {@code onlyAir}, so it may be null then) — the unit-testable core,
     * mirroring the headless {@link #classifyNavtypes(PalettedContainer, boolean, TraversalGrid, IntConsumer, int[])}
     * overload. The palette-map + gated per-cell increment are line-for-line the tally block of that method, so
     * the two never drift.
     */
    public static void tallyResources(PalettedContainer<BlockState> states, boolean onlyAir, int[] out) {
        Arrays.fill(out, 0, ResourceClasses.COLUMN_COUNT, 0);
        if (onlyAir) return;

        final int[] slotScratch = SLOT_SCRATCH.get();
        BlockState[] palette = SectionPalette.read(states, slotScratch);
        int[] slotToColumn = new int[palette.length];
        boolean anyResource = false;
        for (int s = 0; s < palette.length; s++) {
            int col = ResourceClasses.columnForBlock(palette[s].getBlock());
            slotToColumn[s] = col;
            anyResource |= (col >= 0);                 // one compare per palette entry, like anyPortal
        }
        if (!anyResource) return;                      // resource-free section ⇒ out stays all-zero

        for (int i = 0; i < 4096; i++) {
            int c = slotToColumn[slotScratch[i]];
            if (c >= 0) out[c]++;
        }
    }

    /**
     * <b>Pass 2 of the column build</b> — compute every cell's neighbour-property flags from the resident
     * navtypes, with the section ABOVE's cells as vertical overscan ({@code above} nullable: world-top,
     * unbuilt, or uniform-air above all mean "air above", which is exact for the first two and lets the
     * caller skip handing over an all-air grid for the third). Each cell keeps its pass-1 navtype.
     *
     * <p><b>Uniform-air bypass preserved</b> (PRD §6.2): when {@code selfAllAir} and nothing is above,
     * one representative cell prices the whole grid. When {@code selfAllAir} but the section above has
     * content, only the top {@link NavFlags#OVERSCAN_ROWS} rows (the overscan-affected ones, {@code y >=
     * 13}) are computed individually — the interior stays a uniform fill.
     */
    public static void computeFlags(TraversalGrid grid, boolean selfAllAir, TraversalGrid above) {
        final long[] desc = DESC_SCRATCH.get();
        final int firstOverscanRow = NavSection.SIZE - NavFlags.OVERSCAN_ROWS; // 13: reads y+3 >= 16

        if (selfAllAir) {
            Arrays.fill(desc, 0, 4096, AIR_DESC);
            fillOverscan(desc, above);
            int airFlags = NavFlags.compute(desc, 8, 8, 8);
            if (above == null) {
                fillRows(grid, NavBlock.AIR & 0xFFFF, airFlags, 0, NavSection.SIZE - 1);
                return;
            }
            fillRows(grid, NavBlock.AIR & 0xFFFF, airFlags, 0, firstOverscanRow - 1);
            computeRows(grid, desc, firstOverscanRow, NavSection.SIZE - 1);
            return;
        }

        fillScratch(desc, grid, above);
        computeRows(grid, desc, 0, NavSection.SIZE - 1);
    }

    /** Recompute flags for rows {@code yFrom..yTo} from the scratch; navtypes stay resident. */
    private static void computeRows(TraversalGrid grid, long[] desc, int yFrom, int yTo) {
        for (int y = yFrom; y <= yTo; y++) {
            for (int z = 0; z < NavSection.SIZE; z++) {
                for (int x = 0; x < NavSection.SIZE; x++) {
                    grid.set(x, y, z, grid.navtype(x, y, z), NavFlags.compute(desc, x, y, z));
                }
            }
        }
    }

    /** Fill rows {@code yFrom..yTo} with one navtype + flags (the uniform-air fast paths). */
    private static void fillRows(TraversalGrid grid, int navtype, int flags, int yFrom, int yTo) {
        for (int y = yFrom; y <= yTo; y++) {
            for (int z = 0; z < NavSection.SIZE; z++) {
                for (int x = 0; x < NavSection.SIZE; x++) {
                    grid.set(x, y, z, navtype, flags);
                }
            }
        }
    }

    /**
     * Rebuild the descriptor scratch from a grid's resident navtypes (indices 0..4095) plus the vertical
     * overscan rows (4096..) from the section above's bottom {@link NavFlags#OVERSCAN_ROWS} rows —
     * air when {@code above} is null. ≈4.8k descriptor-table reads, no allocation.
     */
    private static void fillScratch(long[] desc, TraversalGrid grid, TraversalGrid above) {
        final short[] raw = grid.raw();
        for (int i = 0; i < 4096; i++) {
            desc[i] = NavBlock.descriptor((short) (raw[i] & TraversalGrid.NAVTYPE_MASK));
        }
        fillOverscan(desc, above);
    }

    /** Fill only the overscan rows of the scratch (see {@link #fillScratch}). */
    private static void fillOverscan(long[] desc, TraversalGrid above) {
        if (above == null) {
            Arrays.fill(desc, 4096, NavFlags.SCRATCH_SIZE, AIR_DESC);
            return;
        }
        final short[] raw = above.raw(); // above's rows 0..2 are exactly indices 0..767
        for (int i = 0; i < NavFlags.OVERSCAN_ROWS * 256; i++) {
            desc[4096 + i] = NavBlock.descriptor((short) (raw[i] & TraversalGrid.NAVTYPE_MASK));
        }
    }

    /**
     * A/B arm for the SHELL bit's MAINTENANCE (gate 3, {@code -Pshell=true|false}; BITS layout only):
     * {@code true} = the build gather ({@link #sweepFloorBits}), the patch re-derive
     * ({@link #recomputeWindow}) and {@link EdgeScatter}'s face re-derive all run; {@code false} = none of
     * them runs and every swimmable-water cell is written SHELL instead (one OR inside the cold branch the
     * cell already takes) — the fail-safe value, so a consumer can never prune on an unmaintained bit. A
     * grid must be built and patched under ONE value. Irrelevant under the nibble layout, which never
     * reads it. Restart-only in production (no config key).
     *
     * <p><b>Default {@code false}</b> (2026-09-18): nothing landed reads the bit yet (gate 4, its only
     * consumer, is not merged), and maintaining it costs PatchStorm WATER +19% / POND +10% per patch. The
     * bit, its builders and its proofs stay; the identity tests pin maintenance ON explicitly
     * ({@code DepthArm.withLayout(true, …)}) and the benches drive it through {@code DepthArm.applyShell}.
     */
    public static boolean SHELL_MAINTAIN = false;

    /**
     * <b>The ONE water predicate of the SHELL bit</b> ({@link TraversalGrid#SHELL}; ruling R-SHELL,
     * 2026-09-17): {@link NavBlock#isSwimmableWater} — water fluid, no collision shape, not a bubble
     * column. Kelp and seagrass ARE water; a waterlogged solid, a bubble column, lava and air are NOT.
     * Exactly {@code MovementContext.water}, the swim moves' own medium test, so the bit's "interior" means
     * what its consumer's "water" means. Used by the column sweep ({@link #shellAtBuild}), the patch
     * re-derive ({@link NavFlags#shellGather}), {@link EdgeScatter} and the tests, so the definition cannot
     * drift. One mask test on an already-decoded descriptor.
     */
    public static boolean shellWater(long d) {
        return NavBlock.isSwimmableWater(d);
    }

    /**
     * <b>SCAN-TRANSPARENT (ruling R-DEEP4, 2026-09-17) — the ONE predicate the BITS-layout depth bits are
     * defined on</b> ({@link TraversalGrid#DEEP_4}): a built cell that
     * {@code Fall}'s legacy down-scan steps THROUGH without stopping, in both of its phases — not standable
     * (the landing stop), not passable-and-climbable (the vine-arrest stop; a superset of
     * {@code MovementContext.hangable}, which additionally requires no fluid and no portal), and holding no
     * fluid (stricter than the scan, which steps through water — a set DEEP bit must certify plain air).
     * Used by the column sweep, the patch repair and the tests, so the definition cannot drift; see the
     * {@link TraversalGrid} field comment for the equivalence argument. Three mask tests on an
     * already-decoded descriptor.
     */
    public static boolean scanTransparent(long d) {
        return !NavBlock.isStandable(d)
                && !(NavBlock.isPassable(d) && NavBlock.isClimbable(d))
                && NavBlock.fluid(d) == 0;
    }

    /**
     * <b>UNINTERRUPTED (gate 2, DESIGN-jump-clear-bit.md §1.2) — the ONE predicate {@link
     * TraversalGrid#JUMP_CLEAR} is defined on</b>, used (as the {@link #CLS_UNINTERRUPTED} class bit) by
     * the descending sweep's carry, the patch window
     * and the tests, so builder, patch and oracle cannot drift: a built cell a jump ARC flies through for
     * free under every caps configuration. Term by term against the consumers' own predicates (all in
     * {@code MovementContext}): {@code isPassable && fluid == 0 && !isPortal} is exactly {@code passable(long)};
     * {@code && !isClimbable} makes it {@code arcPassable(long)} (the vine/ladder mid-air arrest); and
     * {@code transitSlow == TRANSIT_NONE && !isDamaging} zeroes both terms of {@code cellTransitCost(long)}
     * — the slow term unconditionally, the damage term whether or not the bot {@code takesDamage} (an
     * immune bot's cost is 0 either way; a mortal bot's is 0 because the cell is not damaging). The damage
     * exclusion is deliberately NOT caps-gated: that is what makes one stored bit valid for every caps.
     * Fluid is already excluded by the passable term (water is geometrically passable but never arc-clear).
     * Five mask tests on an already-decoded descriptor. Pinned against the consumer predicates for every
     * live navtype by {@code DepthNibbleTest.uninterruptedImpliesArcPassableAndFree}.
     */
    public static boolean uninterrupted(long d) {
        return NavBlock.isPassable(d) && NavBlock.fluid(d) == 0 && !NavBlock.isPortal(d)
                && !NavBlock.isClimbable(d)
                && NavBlock.transitSlow(d) == NavBlock.TRANSIT_NONE
                && !NavBlock.isDamaging(d);
    }

    /** The low-nibble predicate bits for a cell whose cell-below standability is {@code standBelowBit}
     *  ({@code 0} or {@link TraversalGrid#STANDABLE_BELOW} — the ascending sweep passes the class-table
     *  bit straight through) and whose transparent run entering it (cells strictly below, saturated at
     *  {@link TraversalGrid#DEEP_4_ROWS}) is {@code run}. Bit 1 (JUMP_CLEAR, gate 2) is written 0 HERE —
     *  the DESCENDING sweep ORs it in afterwards, once it has seen the four cells above
     *  ({@link #sweepRunUpAndJumpClear}); bit 3 (SHELL, gate 3) is written 0 here and OR-ed in afterwards
     *  by the water-cell gather ({@link #shellAtBuild} at build, {@link NavFlags#shellGather} at patch).
     *  Both later writes are ORs into a byte whose bits 0/2 this store already fixed, so neither clobbers
     *  the other or these. */
    static int depthBits(int standBelowBit, int run) {
        return standBelowBit | (run >= TraversalGrid.DEEP_4_ROWS ? TraversalGrid.DEEP_4 : 0);
    }

    /**
     * <b>Pass 3 of the column build (the floorGap/runUp depth bytes —
     * docs/Optimizations/09_depth_nibbles.md):</b> fill the parallel depth byte of every cell in the chunk
     * column. Two single-direction sweeps, each one navtype read + one table/compare + one nibble store
     * per cell, carrying per-column state across sections:
     * <ul>
     *   <li><b>low nibble</b> (ascending) — under the NIBBLE layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS}
     *       false) the §2 recurrence {@code gap(y) = standable(y−1) ? 0 : min(gap(y−1)+1, 14)}, seeded
     *       {@link TraversalGrid#DEPTH_SAT} at the world-bottom cell (nothing below minY is standable; the
     *       reader's legacy tail scan below minY reads UNBUILT and breaks, reproducing the pre-nibble
     *       behaviour exactly). Under the BITS layout ({@link #sweepFloorBits}) the same sweep carries the
     *       cell-below standability and a saturating {@link #scanTransparent} run counter and writes
     *       {@code STANDABLE_BELOW / DEEP_4} (bit 1 = 0 at write time), plus — at each swimmable-water
     *       cell, inside the scatter branch that cell already takes — the gate-3 {@code SHELL} gather
     *       (bit 3). The counter starts at 0 at the lowest built row — NO seed-row claim — so a set DEEP_4
     *       bit always certifies four real built cells, which is what makes the consumers' hops provably
     *       byte-identical to the legacy scan. Every per-cell predicate is ONE bit of the per-navtype
     *       {@link #depthClasses() class table}; the descriptor is decoded only inside the rare scatter
     *       branch.</li>
     *   <li><b>runUp</b> (descending, both layouts) —
     *       {@code run(y) = nav(y+1)==nav(y) ? min(run(y+1)+1, 14) : 0}, seeded 0 at the top of the built
     *       column (unbuilt above = "differs", the same hard wall the extractor's legacy scan reports).
     *       Under the BITS layout ({@link #sweepRunUpAndJumpClear}) the SAME descending pass carries the
     *       gate-2 {@link TraversalGrid#JUMP_CLEAR} bit: a per-column count of consecutive
     *       {@link #uninterrupted} cells strictly above the cell, saturating at four; the bit is OR-ed into
     *       the cell's own byte in the runUp store it already makes — so a set bit certifies four real
     *       built rows above, and the top four rows of a built column (and the four under a column hole,
     *       where the carry resets) stay clear. (The bit used to be a delay line in the ascending sweep,
     *       a second read-modify-write into row {@code y-4} on every open-air cell; the descending sweep
     *       sees the cells above first, so it folds the bit into the store it makes anyway.)</li>
     * </ul>
     * The ascending sweep also carries <b>TWO SCATTERS behind ONE union mask test</b>
     * ({@link NavBlock#SCATTER_MASK} on the descriptor the nibble sweep decodes anyway; the
     * {@link #CLS_SCATTER} class bit under the BITS layout; PERF-DESIGN-navgrid-build §C1), so a single
     * test per cell drives both 6-neighbour dilations for free on ordinary
     * terrain — {@link #scatterFluidNeighbor} for HAS_FLUID_NEIGHBOR
     * (DESIGN-fluid-flow-prediction.md §4) and {@link #scatterGravityNeighbor} for
     * {@link NavFlags#RISKS_GRAVITY}'s half B (the cave-in dilation off an UNSUPPORTED gravity block —
     * NavFlags, "RISKS_GRAVITY: two halves, two owners"). Those are FLAGS writes riding a depth pass —
     * deliberate, and the reason neither term is gathered in {@link NavFlags#compute}: both read laterally
     * and downward, and that scratch overscans UPWARD only. The two layout sweeps share the cold-side
     * dispatch ({@link #scatterDispatch}) so the scatter cannot drift between them.
     *
     * <p>A {@code null} section slot (a chunk shorter than the level column) ends the ascending sweep — every
     * cell above it keeps {@link TraversalGrid#DEPTH_UNKNOWN} (conservative: readers legacy-scan) — and
     * resets the descending sweep's state (cells below it read "absent above"). Single-section producers
     * ({@code classifyInto}, headless tests) never call this, so their grids stay all-UNKNOWN — correctness
     * by fallback, mirroring the s42 "single-section producers remain air-optimistic" pattern.
     */
    public static void computeDepth(NavSection[] sections) {
        final int[] colA = DEPTH_COL_A.get();
        final int[] colB = DEPTH_COL_B.get();

        if (TraversalGrid.DEPTH_LAYOUT_BITS) {
            final byte[] cls = depthClasses(); // one count compare per column build, never per cell
            final int[] colU = DEPTH_COL_U.get();
            sweepFloorBits(sections, colA, colB, cls);
            sweepRunUpAndJumpClear(sections, colA, colB, colU, cls);
        } else {
            sweepFloorNibble(sections, colA, colB);
            sweepRunUp(sections, colA, colB);
        }
    }

    /**
     * The descending runUp sweep (the historical code, byte-for-byte; the NIBBLE layout's whole descending
     * pass). colA = run of the cell above; colB = navtype of the cell above (-1 sentinel = absent/unbuilt
     * above, which never equals a real navtype).
     */
    private static void sweepRunUp(NavSection[] sections, int[] colA, int[] colB) {
        Arrays.fill(colB, 0, 256, -1);
        Arrays.fill(colA, 0, 256, 0);
        for (int i = sections.length - 1; i >= 0; i--) {
            NavSection s = sections[i];
            if (s == null) {
                Arrays.fill(colB, 0, 256, -1); // a hole: cells below it see "absent above"
                continue;
            }
            TraversalGrid grid = s.getTraversalGrid();
            final short[] raw = grid.raw();
            final byte[] depth = grid.depthRaw();
            for (int y = 15; y >= 0; y--) {
                for (int c = 0; c < 256; c++) {
                    int idx = (y << 8) | c;
                    int nav = raw[idx] & TraversalGrid.NAVTYPE_MASK;
                    int run = nav == colB[c] ? Math.min(colA[c] + 1, TraversalGrid.DEPTH_SAT) : 0;
                    depth[idx] = (byte) ((depth[idx] & 0x0F) | (run << 4));
                    colA[c] = run;
                    colB[c] = nav;
                }
            }
        }
    }

    /**
     * The BITS-layout descending sweep: {@link #sweepRunUp}'s runUp recurrence, byte-for-byte in the high
     * nibble, PLUS the gate-2 {@link TraversalGrid#JUMP_CLEAR} bit folded into the same store
     * (DESIGN-jump-clear-bit.md §4.1). {@code colU[c]} = the number of consecutive {@link #uninterrupted}
     * cells strictly ABOVE the cell being swept, saturating at {@link TraversalGrid#JUMP_CLEAR_ROWS}; the
     * cell's bit 1 is set iff that count is four — exactly "rows {@code y+1..y+4} all built and
     * uninterrupted". The carry starts at 0 above the top built section and resets at a column hole (the
     * same resets as colB's sentinel), so the top four rows of the built column and the four rows under a
     * hole stay clear: the bit demands four BUILT rows above, and those cells have none.
     *
     * <p><b>Why here and not a delay line in the ascending sweep.</b> The ascending sweep cannot know the
     * four cells above a cell when it stores it, so the old delay line paid a SECOND read-modify-write into
     * row {@code y-4} (crossing into the section below from rows 0..3) on every open-air cell — the
     * commonest cell of a surface or ocean column. The descending sweep sees the cells above first and
     * already rewrites every byte for runUp, so the bit rides that store: zero extra depth writes, one
     * class-table byte per cell (the navtype is in hand for runUp anyway), and no seam branch.
     *
     * <p><b>OR, never clear.</b> The bit is OR-ed into a low nibble the ascending sweep stored with bit 1
     * = 0 on every cell it reached, so OR == authoritative there; a cell the ascending sweep never reached
     * (above a column hole) holds the {@code 0xFF} UNKNOWN fill, and {@code 0xF | JUMP_CLEAR} is still
     * {@code 0xF} — no claim is ever fabricated. A section instance shared by two column slots (the JMH
     * flat world, {@code NavWarmup}) is visited from both slots and keeps the OR of both, which the
     * existing "instances may be shared only between byte-identical columns" rule makes slot-invariant
     * ({@code DepthNibbleTest.sharedInstanceBytesAreSlotInvariant}). Cost per cell over {@link #sweepRunUp}:
     * one byte table read, one bit test, one saturating increment, one compare, one OR.
     */
    private static void sweepRunUpAndJumpClear(NavSection[] sections, int[] colA, int[] colB, int[] colU,
                                               byte[] cls) {
        Arrays.fill(colB, 0, 256, -1);
        Arrays.fill(colA, 0, 256, 0);
        Arrays.fill(colU, 0, 256, 0); // nothing above the top built section is uninterrupted
        for (int i = sections.length - 1; i >= 0; i--) {
            NavSection s = sections[i];
            if (s == null) {
                Arrays.fill(colB, 0, 256, -1); // a hole: cells below it see "absent above"...
                Arrays.fill(colU, 0, 256, 0);  // ...and no built uninterrupted run above
                continue;
            }
            TraversalGrid grid = s.getTraversalGrid();
            final short[] raw = grid.raw();
            final byte[] depth = grid.depthRaw();
            for (int y = 15; y >= 0; y--) {
                for (int c = 0; c < 256; c++) {
                    int idx = (y << 8) | c;
                    int nav = raw[idx] & TraversalGrid.NAVTYPE_MASK;
                    int run = nav == colB[c] ? Math.min(colA[c] + 1, TraversalGrid.DEPTH_SAT) : 0;
                    int u = colU[c];
                    depth[idx] = (byte) ((depth[idx] & 0x0F) | (run << 4)
                            | (u == TraversalGrid.JUMP_CLEAR_ROWS ? TraversalGrid.JUMP_CLEAR : 0));
                    colU[c] = (cls[nav] & CLS_UNINTERRUPTED) != 0
                            ? Math.min(u + 1, TraversalGrid.JUMP_CLEAR_ROWS) : 0;
                    colA[c] = run;
                    colB[c] = nav;
                }
            }
        }
    }

    /**
     * The NIBBLE-layout ascending sweep (the historical code, byte-for-byte in its results), with the
     * HAS_FLUID_NEIGHBOR / RISKS_GRAVITY SCATTERS folded in (PERF-DESIGN-navgrid-build §C1;
     * DESIGN-fluid-flow-prediction.md §4). colA = gap of the cell below; colB = standability of the cell
     * below (1/0). The bottom row of the bottom-most built section is the DEPTH_SAT seed.
     *
     * <p>The scatter is stateless — the term is any-fluid + unconditional: a cell either IS fluid (one mask
     * test on the descriptor this sweep already decoded) or costs nothing. No per-column carry, no
     * cell-below read, no seam-carry subtleties.
     */
    private static void sweepFloorNibble(NavSection[] sections, int[] colA, int[] colB) {
        boolean seeded = false;
        for (int i = 0; i < sections.length; i++) {
            NavSection s = sections[i];
            if (s == null) {
                if (seeded) break; // hole above built data: everything above keeps UNKNOWN (reset() fill)
                continue;          // leading null slots: the first real section below is still the seed
            }
            TraversalGrid grid = s.getTraversalGrid();
            final short[] raw = grid.raw();
            final byte[] depth = grid.depthRaw();
            // The vertical neighbours, for a fluid cell in this section's bottom/top row whose 6-neighbour
            // dilation crosses the section seam: row 0 fluid marks row 15 of `below`, row 15 fluid marks
            // row 0 of `above`. Either null (world edge, a column hole, or a chunk shorter than the level
            // column) ⇒ that one scatter falls off the built column, which is exactly what the reader
            // sees there anyway.
            //
            // Writing into `above` before the sweep reaches it is safe: pass 2 (computeFlags) has already
            // run for EVERY section of the column before computeDepth is called (ChunkNavBuilder), so no
            // later write clobbers the bit — this sweep only writes DEPTH nibbles, and orFlags leaves the
            // navtype field it reads untouched.
            TraversalGrid below = (i > 0 && sections[i - 1] != null)
                    ? sections[i - 1].getTraversalGrid() : null;
            TraversalGrid above = (i + 1 < sections.length && sections[i + 1] != null)
                    ? sections[i + 1].getTraversalGrid() : null;
            for (int y = 0; y < 16; y++) {
                boolean seedRow = !seeded && y == 0;
                for (int c = 0; c < 256; c++) {
                    int idx = (y << 8) | c;
                    int gap = seedRow ? TraversalGrid.DEPTH_SAT
                            : (colB[c] != 0 ? 0 : Math.min(colA[c] + 1, TraversalGrid.DEPTH_SAT));
                    depth[idx] = (byte) ((depth[idx] & 0xF0) | gap);
                    long d = NavBlock.descriptor((short) (raw[idx] & TraversalGrid.NAVTYPE_MASK));
                    colA[c] = gap;
                    colB[c] = NavBlock.isStandable(d) ? 1 : 0;
                    // ONE union mask test per swept cell; the two scatters run on the cold side.
                    if ((d & NavBlock.SCATTER_MASK) != 0) {
                        scatterDispatch(d, grid, below, above, raw, idx, y, c);
                    }
                }
                if (seedRow) seeded = true;
            }
            seeded = true;
        }
    }

    /**
     * The BITS-layout ascending sweep (ruling R1 / R-DEEP4 / R-SHELL): the same section/row/column walk and
     * the same scatter dispatch as {@link #sweepFloorNibble}, but the per-column carries are colB =
     * the {@link TraversalGrid#STANDABLE_BELOW} bit of the cell below (0 / the bit itself — the class
     * table's {@link #CLS_STANDABLE} is that bit, so it is stored raw), colA = the
     * {@link #scanTransparent} run entering the cell — the number of consecutive transparent cells
     * strictly below it, saturating at {@link TraversalGrid#DEEP_4_ROWS}, reset to 0 by any
     * non-transparent cell, and starting at 0 at the lowest built row (nothing below the built column is
     * ever counted: no seed claim). Each cell stores {@code STANDABLE_BELOW = colB}, {@code DEEP_4 = run >=
     * 4}, bit 1 = 0 (at write time), bit 3 = 0.
     *
     * <p><b>Per-cell budget — the nibble sweep's, not more.</b> One navtype read, ONE byte read from the
     * per-navtype {@link #depthClasses() class table} ({@code cls}), two bit tests on it (transparent,
     * scatter) plus one AND (standable), one saturating increment, one byte store. The descriptor is
     * decoded only inside the scatter branch, which is where the nibble sweep effectively spends its
     * decode too. There is no per-cell JUMP_CLEAR work here any more: bit 1 is the descending sweep's
     * ({@link #sweepRunUpAndJumpClear}), which folds it into the runUp store it already makes — the old
     * delay line cost a second read-modify-write into row {@code y-4} on every open-air cell.
     *
     * <p><b>Three writers, one byte, no clobber.</b> The {@code depthBits} store fixes bits 0/2 of the cell
     * being swept (and preserves the runUp high nibble). The two later writes into the low nibble are both
     * ORs: the SHELL gather ORs bit 3 into the cell just stored in the SAME iteration, and the descending
     * sweep ORs bit 1 into every cell afterwards while rewriting the high nibble. Neither rewrites bits
     * 0/2, neither touches the other's bit; so the three compose in any order.
     *
     * <p><b>SHELL (gate 3) rides the cold branch.</b> The bit is a GATHER at each swimmable-water cell
     * ({@link #shellAtBuild}: any of its six orthogonal neighbours not water), NOT a scatter from every dry
     * cell — a water cell is fluid, so it already takes the {@code SCATTER} branch, and the ordinary
     * cell keeps paying exactly its one predictable not-taken test (PERF-DESIGN-navgrid-build §C1). The
     * gather ORs into the byte the {@code depthBits} store of the same iteration just wrote with bit 3
     * clear; nothing rewrites that low nibble afterwards (each cell's bits 0/2 are written once by this
     * sweep, and the descending sweep only ORs bit 1 into it). With {@link #SHELL_MAINTAIN} off every
     * water cell is written SHELL instead.
     *
     * <p><b>Shared section instances.</b> A fixture that places ONE {@code NavSection} instance in two
     * column slots (the JMH flat world, {@code NavWarmup}) has its bits 0/2 stored from BOTH slots (last
     * wins) — slot-invariant only if the cells below the instance agree in every slot, which the existing
     * rule ("instances may be shared only between byte-identical columns") already demands; pinned by
     * {@code DepthNibbleTest.sharedInstanceBytesAreSlotInvariant}.
     */
    private static void sweepFloorBits(NavSection[] sections, int[] colA, int[] colB, byte[] cls) {
        Arrays.fill(colA, 0, 256, 0); // run entering the lowest built row: nothing below is counted
        Arrays.fill(colB, 0, 256, 0); // ...and nothing below it is standable
        final boolean shellGather = SHELL_MAINTAIN;
        boolean seeded = false;
        for (int i = 0; i < sections.length; i++) {
            NavSection s = sections[i];
            if (s == null) {
                if (seeded) break; // hole above built data: everything above keeps UNKNOWN (reset() fill)
                continue;          // leading null slots: the first real section is the column bottom
            }
            seeded = true;
            TraversalGrid grid = s.getTraversalGrid();
            final short[] raw = grid.raw();
            final byte[] depth = grid.depthRaw();
            TraversalGrid below = (i > 0 && sections[i - 1] != null)
                    ? sections[i - 1].getTraversalGrid() : null;
            TraversalGrid above = (i + 1 < sections.length && sections[i + 1] != null)
                    ? sections[i + 1].getTraversalGrid() : null;
            for (int y = 0; y < 16; y++) {
                for (int c = 0; c < 256; c++) {
                    int idx = (y << 8) | c;
                    int k = cls[raw[idx] & TraversalGrid.NAVTYPE_MASK];
                    int run = colA[c];
                    depth[idx] = (byte) ((depth[idx] & 0xF0) | depthBits(colB[c], run));
                    colA[c] = (k & CLS_TRANSPARENT) != 0 ? Math.min(run + 1, TraversalGrid.DEEP_4_ROWS) : 0;
                    colB[c] = k & CLS_STANDABLE;
                    if ((k & CLS_SCATTER) != 0) {
                        long d = NavBlock.descriptor((short) (raw[idx] & TraversalGrid.NAVTYPE_MASK));
                        scatterDispatch(d, grid, below, above, raw, idx, y, c);
                        // SHELL (gate 3): the water-cell gather, on the branch a fluid cell already took.
                        if ((k & CLS_WATER) != 0 && (!shellGather
                                || shellAtBuild(cls, raw, below, above, y, c & 15, (c >> 4) & 15))) {
                            depth[idx] |= TraversalGrid.SHELL;
                        }
                    }
                }
            }
        }
    }

    /**
     * The build-time SHELL gather for the swimmable-water cell at section-local {@code (lx,y,lz)}: true iff
     * at least one of its six orthogonal neighbours is NOT {@link #shellWater}. The same
     * {@link NavFlags#SIX} table and the same three destinations as {@link #scatterFluidNeighbor}, resolved
     * as READS: in-section from the resident navtypes (final — pass 1 ran for the whole column), the
     * vertical seam from the REAL {@code below} row 15 / {@code above} row 0 (null = the built column ends
     * there = not water), and a lateral offset off the 0..15 section = not water — the PESSIMISTIC (shell)
     * answer, corrected per face cell by {@link EdgeScatter} once the neighbour chunk is built. At most six
     * navtype reads + six class-table bytes ({@link #CLS_WATER}), reached only on water cells. The
     * patch-path counterpart is {@link NavFlags#shellGather} (same table, same neighbour resolution over the
     * descriptor scratch).
     */
    private static boolean shellAtBuild(byte[] cls, short[] raw, TraversalGrid below, TraversalGrid above,
                                        int y, int lx, int lz) {
        for (int[] o : NavFlags.SIX) {
            int nx = lx + o[0], ny = y + o[1], nz = lz + o[2];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15) return true; // chunk face: not water until EdgeScatter proves it
            int nav;
            if (ny < 0) {
                if (below == null) return true;
                nav = below.navtype(nx, NavSection.SIZE - 1, nz);
            } else if (ny >= NavSection.SIZE) {
                if (above == null) return true;
                nav = above.navtype(nx, 0, nz);
            } else {
                nav = raw[(ny << 8) | (nz << 4) | nx] & TraversalGrid.NAVTYPE_MASK;
            }
            if ((cls[nav] & CLS_WATER) == 0) return true;
        }
        return false;
    }

    /**
     * The cold side of the ascending sweep's SCATTER dispatch — reached only when the ONE union mask test
     * ({@link NavBlock#SCATTER_MASK} = the low FLUID bit OR the GRAVITY bit — on the descriptor the nibble
     * sweep has already decoded for its standability carry, or the {@link #CLS_SCATTER} class bit the bits
     * sweep reads instead) is set. The overwhelmingly common cell is neither
     * fluid nor gravity and pays exactly that one predictable not-taken branch — the same budget the fluid
     * term alone used to cost. Inside, the two predicates discriminate:
     * <ul>
     *   <li>FLUID → HAS_FLUID_NEIGHBOR, unconditional 6-neighbour dilation
     *       (DESIGN-fluid-flow-prediction.md §4).</li>
     *   <li>GRAVITY &amp; UNSUPPORTED → RISKS_GRAVITY half B, the cave-in dilation (NavFlags, "RISKS_GRAVITY:
     *       two halves, two owners"). Half A (the cell directly below ANY gravity block) is
     *       NavFlags.compute's, already written in pass 2 — nothing to scatter for it.</li>
     * </ul>
     * Shared by both layout sweeps so the scatter is defined once.
     */
    private static void scatterDispatch(long d, TraversalGrid grid, TraversalGrid below, TraversalGrid above,
                                        short[] raw, int idx, int y, int c) {
        int lx = c & 15, lz = (c >> 4) & 15;
        if (NavBlock.isFluid(d)) {
            scatterFluidNeighbor(grid, below, above, lx, y, lz);
        }
        if (NavBlock.hasGravity(d) && unsupportedInColumn(raw, below, idx, y, lx, lz)) {
            scatterGravityNeighbor(grid, below, above, lx, y, lz);
        }
    }

    /**
     * Scatter the HAS_FLUID_NEIGHBOR bit from the fluid cell at section-local {@code (x,y,z)} onto its 6
     * orthogonal neighbours — the whole geometry of the term (NavFlags, "HAS_FLUID_NEIGHBOR";
     * DESIGN-fluid-flow-prediction.md §4). The exact SCATTER counterpart of
     * {@link NavFlags#hasFluidNeighborGather}'s gather; both iterate the same shared
     * {@link NavFlags#SIX} offset table so they cannot drift.
     *
     * <p>Three destinations, resolved per offset:
     * <ul>
     *   <li><b>In-section</b> — the common case, straight into {@code grid}.</li>
     *   <li><b>Vertical seam</b> — {@code y-1} at row 0 crosses into {@code below}'s row 15, {@code y+1} at
     *       row 15 crosses into {@code above}'s row 0. Both are same-CHUNK by construction
     *       ({@link NavStore}'s per-chunk column) and both are already flag-complete when this runs (pass 2
     *       precedes pass 3 for the whole column). A null neighbour = the built column ends there; the
     *       scatter drops, as it must.</li>
     *   <li><b>Lateral chunk face</b> — {@code x±1}/{@code z±1} off the 0..15 section: dropped here (the
     *       neighbour chunk may not even be built yet) and folded separately by {@link EdgeScatter}.</li>
     * </ul>
     * Allocation-free: no per-cell object, no per-cell array; OR-ing HAS_FLUID_NEIGHBOR preserves navtype +
     * the other flag bits.
     */
    private static void scatterFluidNeighbor(TraversalGrid grid, TraversalGrid below, TraversalGrid above,
                                             int x, int y, int z) {
        for (int[] o : NavFlags.SIX) {
            int nx = x + o[0], ny = y + o[1], nz = z + o[2];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15) continue; // chunk face: EdgeScatter's job
            if (ny < 0) {
                if (below != null) below.orFlags(nx, NavSection.SIZE - 1, nz, NavFlags.HAS_FLUID_NEIGHBOR);
            } else if (ny >= NavSection.SIZE) {
                if (above != null) above.orFlags(nx, 0, nz, NavFlags.HAS_FLUID_NEIGHBOR);
            } else {
                grid.orFlags(nx, ny, nz, NavFlags.HAS_FLUID_NEIGHBOR);
            }
        }
    }

    /**
     * Is the gravity cell at row {@code y} of this section UNSUPPORTED — nothing solid directly beneath it?
     * The gate on {@link #scatterGravityNeighbor}: only a SUSPENDED gravity block can be poked loose by an
     * edit at one of its neighbours (RISKS_GRAVITY rule (b)); a supported one is handled entirely by half A
     * on the single cell that IS its support.
     *
     * <p>Reads this section's own row {@code y-1}, or the section BELOW's row 15 at {@code y == 0} (that
     * grid's navtypes are final: pass 1 ran for the whole column before pass 3). A null {@code below} means
     * the built column ends there ⇒ AIR ⇒ unsupported — the same air-optimism the patch gather's null
     * {@code belowGrid} produces, so build and patch agree. Reached only on gravity cells.
     */
    private static boolean unsupportedInColumn(short[] raw, TraversalGrid below, int idx, int y,
                                               int lx, int lz) {
        long d = y > 0
                ? NavBlock.descriptor((short) (raw[idx - 256] & TraversalGrid.NAVTYPE_MASK))
                : (below == null ? AIR_DESC
                                 : NavBlock.descriptor((short) below.navtype(lx, NavSection.SIZE - 1, lz)));
        return NavBlock.isPassable(d);
    }

    /**
     * Scatter {@link NavFlags#RISKS_GRAVITY}'s HALF B from an UNSUPPORTED gravity cell at section-local
     * {@code (x,y,z)} onto its 6 orthogonal neighbours — byte-for-byte the destination logic of
     * {@link #scatterFluidNeighbor} (same {@link NavFlags#SIX} table, same three destinations: in-section /
     * vertical seam through the REAL below+above grids / lateral chunk face dropped for
     * {@link EdgeScatter}). The exact SCATTER counterpart of
     * {@link NavFlags#risksGravityNeighborGather}'s gather.
     *
     * <p>The {@code -y} offset is deliberately kept even though {@link NavFlags#compute}'s half A already
     * marks that cell: scatter and gather must express the IDENTICAL set, the bit is OR-composed, so the
     * redundancy is free while an asymmetric table would be a standing drift hazard.
     *
     * <p>Allocation-free; OR-ing preserves navtype + the other flag bits. The write-into-{@code above}
     * safety argument is {@link #scatterFluidNeighbor}'s verbatim (pass 2 completed for the ENTIRE column
     * before this sweep, so no later {@code computeFlags} clobbers a scattered bit).
     */
    private static void scatterGravityNeighbor(TraversalGrid grid, TraversalGrid below, TraversalGrid above,
                                               int x, int y, int z) {
        for (int[] o : NavFlags.SIX) {
            int nx = x + o[0], ny = y + o[1], nz = z + o[2];
            if (nx < 0 || nx > 15 || nz < 0 || nz > 15) continue; // chunk face: EdgeScatter's job
            if (ny < 0) {
                if (below != null) below.orFlags(nx, NavSection.SIZE - 1, nz, NavFlags.RISKS_GRAVITY);
            } else if (ny >= NavSection.SIZE) {
                if (above != null) above.orFlags(nx, 0, nz, NavFlags.RISKS_GRAVITY);
            } else {
                grid.orFlags(nx, ny, nz, NavFlags.RISKS_GRAVITY);
            }
        }
    }

    /**
     * {@link #patchCell(NavSection, NavSection, NavSection, int, int, int, BlockState) patchCell} without
     * vertical neighbours — the headless/test convenience when no chunk column exists. Overscan reads
     * resolve to air and no below-seam propagation happens; the live block-update hook
     * ({@link NavGridUpdater}) must pass the column neighbours.
     *
     * <p><b>Single-section (never column-swept) grids ONLY.</b> Under the BITS depth layout a change in
     * rows {@code ly <= 3} can flip the {@link TraversalGrid#JUMP_CLEAR} bit of cells in the section
     * BELOW, which this form cannot reach ({@code below == null}) — on a column-swept grid that would
     * leave a stale SET bit there, which is a wrong-admit (where a stale nibble was only a slower answer).
     * On an unswept grid every depth cell is UNKNOWN and the repairs write nothing, so the hazard cannot
     * arise; every caller (verified 2026-09-17: {@code NavGridPatchTest}, {@code NetherPortalIndexTest})
     * runs on {@link #classifyInto} grids that never saw {@link #computeDepth}. Keep it that way.
     */
    public static void patchCell(NavSection section, int lx, int ly, int lz, BlockState newState) {
        patchCell(section, null, null, lx, ly, lz, newState);
    }

    /**
     * Incrementally update one cell after a live block change (the block-update hook): set the cell's
     * navtype to {@code newState}'s, then recompute the neighbour-property flags of that cell plus the
     * small neighbourhood whose flags read it. Far cheaper than a rebuild: no palette scan, an O(1)
     * navtype write, and a small neighbourhood recompute reusing {@link NavFlags}.
     *
     * <p><b>Vertical seam (three pieces — the overscan contract plus the fluid term's downward read):</b>
     * <ul>
     *   <li><b>Upward reads</b> — the recompute window's top rows ({@code ly >= 12} changes reach cells
     *       whose {@code y+3} crosses the face) read the section ABOVE via the scratch's overscan rows,
     *       filled from {@code above} (nullable: world-top/unbuilt → air, exactly as at build time).</li>
     *   <li><b>Downward propagation</b> — a change in this section's bottom rows ({@code ly <}
     *       {@link NavFlags#OVERSCAN_ROWS}) is read by the top floor cells of the section BELOW through
     *       <i>its</i> upward overscan, so their hazard/slow/headroom bits are recomputed here too (the
     *       inverse window, rows {@code 13+ly..15} — minimal, mirroring the read footprint). {@code below}
     *       nullable: world-bottom/unbuilt → skip; an unbuilt section gets honest bits when it builds.</li>
     *   <li><b>Upward propagation</b> (added with the fluid term's 2026-08-10 lava-only ancestor; the
     *       predicate widened to any-fluid HAS_FLUID_NEIGHBOR 2026-08-17, DESIGN-fluid-flow-prediction.md
     *       §4.1 — same geometry, unchanged seam mechanics) — the fluid gather reads a cell's OWN
     *       cell-below ({@code F-1}), so an {@code ly == 15} change now DOES alter the above section's
     *       row 0. A third, one-row window on {@code above} covers it.
     *       <p>Precisely why this is new: the superseded {@code risksFluidFlow} gather also read one row
     *       below its call point, but it was CALLED at {@code y+1}/{@code y+2} relative to the floor cell,
     *       so its deepest touch was {@code F} itself — never {@code F-1}. The fluid term is a plain
     *       6-neighbour dilation evaluated AT {@code F}, which reaches one row deeper, and that row is what
     *       falls off a section's bottom face at {@code ly == 0}. So the claim is not "nothing read
     *       downward before" (it did); it is that nothing read BELOW THE FLOOR CELL before. Measured cost of
     *       the extra pass: {@code PatchStormBenchmark} SEAM +3.5% (two clean interleaved pairs,
     *       2026-08-11), every other scenario flat or faster; accepted by the owner for the correctness
     *       gain.</li>
     * </ul>
     * Lateral neighbours keep the air default within this method (a change never touches another CHUNK's
     * data here); the cross-chunk fluid fold is {@link EdgeScatter}, driven from the drain. The
     * vertical neighbours are same-chunk by construction ({@link NavStore}'s per-chunk column).
     *
     * <p>The descriptor scratch is reconstructed from resident navtypes (≈4.8k cheap array reads — well
     * below the old whole-chunk {@code refreshNavData}); the below pass refills it once more. It can be
     * windowed to the affected neighbourhood later if it ever profiles hot. {@code (lx,ly,lz)} are
     * section-local 0..15.
     */
    public static void patchCell(NavSection section, NavSection above, NavSection below,
                                 int lx, int ly, int lz, BlockState newState) {
        patchCell(section, above, below, lx, ly, lz, NavBlock.navtypeFor(newState));
    }

    /**
     * {@link #patchCell(NavSection, NavSection, NavSection, int, int, int, BlockState) patchCell} taking
     * the already-interned navtype — the state param's only use was the {@link NavBlock#navtypeFor}
     * lookup, which {@link NavGridUpdater} already pays for its navtype no-op early-out and passes down
     * (PERF-DESIGN-navgrid-edit-batching.md §4.1: the lookup moves, it doesn't add).
     */
    public static void patchCell(NavSection section, NavSection above, NavSection below,
                                 int lx, int ly, int lz, short newNavtype) {
        final long[] desc = DESC_SCRATCH.get();
        final TraversalGrid grid = section.getTraversalGrid();
        final TraversalGrid aboveGrid = above == null ? null : above.getTraversalGrid();
        final TraversalGrid belowGrid = below == null ? null : below.getTraversalGrid();

        // Write the new navtype first (with its stale flags — the window recompute below fixes them), so
        // BOTH scratch rebuilds — this section's, and the below section's, which reads this grid as ITS
        // overscan — see the new block.
        grid.set(lx, ly, lz, newNavtype & 0xFFFF, grid.flags(lx, ly, lz));

        fillScratch(desc, grid, aboveGrid);

        // Recompute the changed cell's flags + the cells whose flags depend on it. NavFlags.compute()
        // reads the headroom column up to y+3 (it has NO lateral reads at all), the fluid gather reads the
        // 6 orthogonal neighbours, and the GRAVITY gather reads the 6 neighbours PLUS each one's own
        // support a further row down — so the inverse affected set is x±1 / y-3..y+2 / z±1 (clamped to this
        // section; the parts across the two section faces are the seam passes below). See
        // recomputeWindow's doc for the union arithmetic. belowGrid feeds the downward reads the
        // upward-only scratch cannot serve, for BOTH scattered terms.
        recomputeWindow(grid, belowGrid, desc, lx, ly, lz);

        // Below-seam propagation: rebuild the scratch AS THE BELOW SECTION SEES IT (its navtypes + this
        // just-patched grid as overscan) and run the same inverse window on a virtual change at y = 16+ly.
        // Its rows are 13+ly..15 — never row 0 — so no below-below grid is ever needed (null).
        if (ly < NavFlags.OVERSCAN_ROWS && below != null) {
            fillScratch(desc, belowGrid, grid);
            recomputeWindow(belowGrid, null, desc, lx, ly + NavSection.SIZE, lz);
        }

        // Above-seam propagation (the mirror, required by the two SCATTERED terms' DOWNWARD reads): a
        // change in this section's TOP rows is read by the above section's bottom rows, and no scratch
        // reaches downward across a face. Rebuild the scratch AS THE ABOVE SECTION SEES IT and run the
        // window on a virtual change at y = ly-16. The trigger is ly >= 14, not ly == 15, because the
        // GRAVITY gather reads TWO rows down: an ly==15 change is the above row 0's y-1 neighbour (virtual
        // centre -1 -> rows 0..1), and an ly==14 change is that row-0 cell's y-2 support (virtual centre
        // -2 -> row 0). A null overscan stays EXACT — the deepest cell reached is the above section's
        // row 1, which reads at most y+3 = row 4, inside its own 4096 cells — and THIS grid is handed in as
        // its below, supplying the cross-face descriptors.
        if (ly >= NavSection.SIZE - 2 && aboveGrid != null) {
            fillScratch(desc, aboveGrid, null);
            recomputeWindow(aboveGrid, grid, desc, lx, ly - NavSection.SIZE, lz);
        }

        // ---- Depth-byte maintenance (floorGap-or-bits / runUp). A navtype change can flip this cell's
        //      standability and scan-transparency (dirtying the low nibble of ≤14 cells ABOVE it under the
        //      nibble layout, ≤4 under the bits layout, crossing ≤1 seam into `above` — the mirror of the
        //      flags pass's write into `below`) and its navtype equality with its vertical neighbours
        //      (dirtying its own runUp plus ≤15 cells BELOW, ≤1 seam into `below`). The NIBBLE repair and
        //      the runUp repair early-out at the first fixpoint (recomputed == stored); saturation at
        //      DEPTH_SAT guarantees that within the 15-cell cap on a maintained column. The BITS repair is
        //      a bounded EXACT recompute instead — equal predicate bits do not imply equal counts above, so
        //      the stored-value fixpoint is unsound there (see patchFloorBits for the two early-outs it does
        //      use, each with its proof); it preserves bits 1 and 3, whose owners maintain them separately:
        //      the JUMP_CLEAR window (patchJumpClear, run right after it: the cell's uninterruptedness enters
        //      bit 1 of exactly the four cells BELOW it, ≤1 seam into `below`, read from a 7-row window ≤1
        //      seam into `above`) and the SHELL re-derive in recomputeWindow above (gate 3). On a never-swept
        //      (single-section) grid every repair writes UNKNOWN or exact values only — never a stale claim.
        //      Measured cost (nibble): worst scenario ~+3% ns/patch (PatchStormBenchmark, ~1.4–2.1 µs/patch).
        patchFloorGap(grid, aboveGrid, belowGrid, lx, ly, lz);
        patchRunUp(grid, aboveGrid, belowGrid, lx, ly, lz);
    }

    // Per-thread batch scratch for patchCells: a 4096-bit changed-cell set (one bit per section-local
    // cell) + a last-wins final-navtype slot per cell. Cleared per call (64 longs); the navtype slots
    // need no clearing (the bitmap gates every read).
    private static final ThreadLocal<long[]> BATCH_BITS = ThreadLocal.withInitial(() -> new long[64]);
    private static final ThreadLocal<short[]> BATCH_NAV = ThreadLocal.withInitial(() -> new short[4096]);

    /**
     * Patch a BATCH of cell changes in ONE section — the drain-side seam of the deferred block-edit
     * queue (PERF-DESIGN-navgrid-edit-batching.md §4.2/§4.3; the drain groups pending cells by section
     * and hands each group here with its column neighbours). This is the <b>Phase-2 phased drain</b> —
     * the §2 scratch amortization: where the sequential loop paid one full {@link #fillScratch}
     * (≈4.8k descriptor reads) per changed cell, the batch pays ONE per section (plus one for the
     * below-seam pass when any bottom-row cell changed), because flags are a pure function of the FINAL
     * navtype field and can be recomputed after all navtype writes land.
     * <ul>
     *   <li><b>Dedup</b>: events fold last-wins into a per-cell final navtype (the same fold the enqueue
     *       queue already does — repeated here so the seam keeps the "N changes arriving in sequence"
     *       contract for any caller), and cells whose final navtype equals the resident one are dropped
     *       (a net no-op recomputes byte-identical values — the {@code NavGridEpochTest} claim).</li>
     *   <li><b>P1</b>: per remaining cell (any order — each iteration starts from a depth-consistent
     *       grid and leaves one, the single-cell inheritance argument): write its navtype (with stale
     *       flags — the {@code patchCell} idiom) and immediately run its depth repairs
     *       ({@link #patchFloorGap}/{@link #patchRunUp}). Depth maintenance deliberately stays
     *       interleaved per cell rather than phased: §4.3's "ordered P3 after all navtype writes" is
     *       UNSOUND under the repairs' 15-cell cap — with two same-column changes both resident, the
     *       first cell's propagation carries both changes' influence but truncates at the cap on a
     *       non-fixpoint frontier, and the second cell's own repair then early-outs on the
     *       freshly-written prefix, never reaching the stale tail (caught by
     *       {@code BatchDrainIdentityTest}; cap+saturation is only sound for a SINGLE un-repaired
     *       change, which the sequential regime guarantees). Depth was never the amortization target —
     *       the doc's §2 shows the fixpoints don't double-work laterally — so this costs nothing the
     *       batch was buying.</li>
     *   <li><b>P2</b>: ONE {@code fillScratch} over the final field + one {@link #recomputeWindow} per
     *       changed cell, then — when any {@code ly <} {@link NavFlags#OVERSCAN_ROWS} cell changed —
     *       ONE below-seam scratch fill (the below grid with this just-patched grid as its overscan) +
     *       the inverse window per low cell, and — when any {@code ly >= 14} cell changed — ONE above-seam
     *       fill + a short window per top-rows cell (the two scattered terms' downward reads; see
     *       {@link #patchCell}). Exactly the single-cell seam contract amortized per section-pair, in both
     *       directions. <b>The above-seam trigger is {@code ly >= 14}, not {@code ly == 15}</b>: the
     *       gravity gather reads two rows down, so an {@code ly == 14} edit is the {@code y-2} support read
     *       of the above section's row 0.</li>
     * </ul>
     * Final grid state is byte-identical to the sequential loop (depth: P1 IS the sequential regime,
     * one cell at a time from a consistent grid; flags = f(final navtypes) on the union of windows
     * either way, and flags read only navtypes, never depth — the {@code BatchDrainIdentityTest}
     * guard); intermediate states differ, made unobservable by the §4.4 flush barriers.
     *
     * <p>{@code packedCells[i]} is the section-local cell {@code (ly << 8) | (lz << 4) | lx} (the
     * {@link TraversalGrid} linear-index order); {@code navtypes[i]} its already-interned new navtype;
     * {@code count} the live prefix of both arrays (drain buffers are reused across drains, never
     * resized per call — no allocation on this path).
     */
    public static void patchCells(NavSection section, NavSection above, NavSection below,
                                  short[] packedCells, short[] navtypes, int count) {
        final TraversalGrid grid = section.getTraversalGrid();
        final TraversalGrid aboveGrid = above == null ? null : above.getTraversalGrid();
        final TraversalGrid belowGrid = below == null ? null : below.getTraversalGrid();
        final long[] bits = BATCH_BITS.get();
        final short[] finalNav = BATCH_NAV.get();
        Arrays.fill(bits, 0L);

        // Last-wins fold: later events for the same cell overwrite earlier ones (the navtype is a pure
        // function of the block state, so this IS "the deferred patch sees the final state").
        for (int i = 0; i < count; i++) {
            final int p = packedCells[i] & 0xFFF;
            finalNav[p] = navtypes[i];
            bits[p >>> 6] |= 1L << (p & 63);
        }

        // P1 + net-no-op filter: per changed cell — dropping cells whose final navtype already sits in
        // the grid (a one-tick toggle: nothing any window or depth sweep reads has changed) — write the
        // final navtype (stale flags; P2 fixes them) and repair the depth nibbles IMMEDIATELY, so every
        // repair runs against a grid with exactly ONE un-repaired change (the sequential single-cell
        // regime the 15-cell cap + saturation argument is sound for — see the method doc).
        int changed = 0;
        boolean anyLow = false;
        boolean anyHigh = false;
        for (int w = 0; w < 64; w++) {
            long b = bits[w];
            while (b != 0) {
                final int p = (w << 6) | Long.numberOfTrailingZeros(b);
                b &= b - 1;
                final int lx = p & 15, ly = p >>> 8, lz = (p >>> 4) & 15;
                final int nav = finalNav[p] & 0xFFFF;
                if (nav == grid.navtype(lx, ly, lz)) {
                    bits[w] &= ~(1L << (p & 63));
                    continue;
                }
                grid.set(lx, ly, lz, nav, grid.flags(lx, ly, lz));
                patchFloorGap(grid, aboveGrid, belowGrid, lx, ly, lz);
                patchRunUp(grid, aboveGrid, belowGrid, lx, ly, lz);
                changed++;
                anyLow |= ly < NavFlags.OVERSCAN_ROWS;
                anyHigh |= ly >= NavSection.SIZE - 2;
            }
        }
        if (changed == 0) return;

        // P2: one scratch fill over the FINAL field, then the inverse-footprint window per changed cell
        // (overlapping windows recompute a shared cell twice — idempotent, flags are a pure function of
        // the scratch). Then the amortized below-seam pass: one refill AS THE BELOW SECTION SEES IT and
        // the inverse window per bottom-row cell (rows 13+ly..15 of the below grid — the exact footprint
        // whose flags read this section through their upward overscan).
        final long[] desc = DESC_SCRATCH.get();
        fillScratch(desc, grid, aboveGrid);
        for (int w = 0; w < 64; w++) {
            long b = bits[w];
            while (b != 0) {
                final int p = (w << 6) | Long.numberOfTrailingZeros(b);
                b &= b - 1;
                recomputeWindow(grid, belowGrid, desc, p & 15, p >>> 8, (p >>> 4) & 15);
            }
        }
        if (anyLow && belowGrid != null) {
            fillScratch(desc, belowGrid, grid);
            for (int w = 0; w < (NavFlags.OVERSCAN_ROWS * 256) >> 6; w++) { // words 0..11 = ly 0..2
                long b = bits[w];
                while (b != 0) {
                    final int p = (w << 6) | Long.numberOfTrailingZeros(b);
                    b &= b - 1;
                    // Rows 13+ly..15 of the below grid — never row 0, so no below-below grid is needed.
                    recomputeWindow(belowGrid, null, desc, p & 15, (p >>> 8) + NavSection.SIZE,
                            (p >>> 4) & 15);
                }
            }
        }
        // The above-seam mirror (the scattered terms' downward reads — see patchCell): a row-15 change is
        // the y-1 neighbour of the above section's row 0, and a row-14 change is that row-0 cell's y-2
        // SUPPORT read (the gravity gather). One scratch fill AS THE ABOVE SECTION SEES IT (null overscan
        // stays exact: the deepest cell this reaches is the above section's row 1, which reads at most
        // y+3 = row 4) + the clamped window per top-rows cell, with THIS grid as the above section's below.
        if (anyHigh && aboveGrid != null) {
            fillScratch(desc, aboveGrid, null);
            for (int w = ((NavSection.SIZE - 2) * 256) >> 6; w < 64; w++) { // words 56..63 = ly 14-15
                long b = bits[w];
                while (b != 0) {
                    final int p = (w << 6) | Long.numberOfTrailingZeros(b);
                    b &= b - 1;
                    recomputeWindow(aboveGrid, grid, desc, p & 15, (p >>> 8) - NavSection.SIZE,
                            (p >>> 4) & 15);
                }
            }
        }
    }

    /** Standability of a grid cell from its resident navtype (the exact predicate the floorGap encodes). */
    private static boolean standableAt(TraversalGrid g, int x, int y, int z) {
        return NavBlock.isStandable(NavBlock.descriptor((short) g.navtype(x, y, z)));
    }

    /**
     * Low-nibble recompute after a navtype change at {@code (lx,ly,lz)}: dispatches on the layout — the
     * NIBBLE layout keeps the historical E3 fixpoint walk below byte-for-byte, the BITS layout takes
     * {@link #patchFloorBits} (bits 0/2/3, the cells above) then {@link #patchJumpClear} (bit 1, the four
     * cells below). Under the nibble layout {@code belowGrid} is unused. Upward floorGap recompute
     * (E3 invalidation): re-derive the cells above from the §2 recurrence, seeded by the changed cell's OWN
     * (unchanged — it depends only on cells below) stored gap and its NEW standability, stopping at the
     * first fixpoint. {@code aboveGrid} nullable (world-top/unbuilt: nothing stored there to fix).
     */
    private static void patchFloorGap(TraversalGrid grid, TraversalGrid aboveGrid, TraversalGrid belowGrid,
                                      int lx, int ly, int lz) {
        if (TraversalGrid.DEPTH_LAYOUT_BITS) {
            final byte[] cls = depthClasses(); // one count compare per repaired cell, never per read
            patchFloorBits(cls, grid, aboveGrid, belowGrid, lx, ly, lz);
            patchJumpClear(cls, grid, aboveGrid, belowGrid, lx, ly, lz);
            return;
        }
        boolean prevStand = standableAt(grid, lx, ly, lz);
        int prevGap = grid.floorGap(lx, ly, lz);
        for (int step = 1; step <= 15; step++) {
            int wy = ly + step;
            TraversalGrid g = wy < NavSection.SIZE ? grid : aboveGrid;
            if (g == null) return;
            int cy = wy & 15;
            int gNew = prevStand ? 0
                    : (prevGap == TraversalGrid.DEPTH_UNKNOWN ? TraversalGrid.DEPTH_UNKNOWN
                        : Math.min(prevGap + 1, TraversalGrid.DEPTH_SAT));
            if (g.floorGap(lx, cy, lz) == gNew) return; // fixpoint — everything above already consistent
            g.setFloorGap(lx, cy, lz, gNew);
            prevStand = standableAt(g, lx, cy, lz);
            prevGap = gNew;
        }
    }

    /**
     * BITS-layout low-nibble repair after a navtype change at {@code c = (lx,ly,lz)}: a bounded EXACT
     * recompute of the cells above {@code c} (the stored-value fixpoint the nibble repair uses is unsound
     * here — two cells with equal predicate bits can sit on different transparent-run counts, so "stored ==
     * recomputed" proves nothing about the cells above them). Bits 0 and 2 only: bit 1 (JUMP_CLEAR, gate 2)
     * and bit 3 (SHELL, gate 3 — a six-neighbour fact re-derived by {@link #recomputeWindow}, not a column
     * fact) belong to other writers and are PRESERVED through every write here.
     *
     * <p><b>What can change.</b> The low nibble of a cell {@code c+k} is a function of {@code standable(c+k-1)}
     * and of the {@link #scanTransparent} run entering it (the count of consecutive transparent cells
     * strictly below, saturated at {@link TraversalGrid#DEEP_4_ROWS} = 4). The changed cell {@code c} enters
     * that function only for {@code k = 1} (bit 0) and for {@code k <= 4} (the run: for {@code k >= 5} the
     * count either stops before reaching {@code c} or is already saturated by {@code c+1..c+4}) — so exactly
     * the cells {@code c+1 .. c+4} can change, and {@code c}'s OWN nibble cannot (it depends only on cells
     * below {@code c}). That own nibble is therefore still exact and is used as a certified prefix.
     *
     * <p><b>Step 1 — the run entering {@code c}</b>, from {@code c}'s certified bits plus at most three reads:
     * {@code STANDABLE_BELOW} ⇒ run 0; {@code DEEP_4} ⇒ run 4 (saturated); otherwise count from {@code c-1}
     * (which {@code !DEEP_4} ends within {@code c-1..c-4}, so at most three cells are transparent). The
     * count crosses at most one seam into {@code belowGrid}; an absent grid (null: world bottom / unbuilt / a
     * column hole) counts as non-transparent, exactly as the column sweep counts nothing below the lowest
     * built row.
     *
     * <p><b>Step 2 — the upward walk</b> over {@code c+1 .. c+4} (≤1 seam into {@code aboveGrid}; a null
     * above ends it — nothing stored there to fix), recomputing {@code standable(prev)} and the run per cell
     * and rewriting bits 0/2. Two early-outs, both proven:
     * <ul>
     *   <li><b>Saturated-identical.</b> At {@code c+k}, if the NEW run is {@code >= 4} and the STORED byte
     *       has {@code DEEP_4} set, the OLD run was also {@code >= 4} (the stored byte was exact under the
     *       old navtype at {@code c}); both are the saturation value 4, so the run entering {@code c+k+1}
     *       — {@code transparent(c+k) ? 4 : 0} — and every recurrence step above it are identical under
     *       old and new. Bit 0 of {@code c+k} is {@code standable(c+k-1)}: untouched for {@code k >= 2},
     *       and for {@code k = 1} a new run {@code >= 4} means {@code c} is transparent, hence not
     *       standable, while the stored {@code DEEP_4} means the old {@code c} was transparent too — so
     *       bit 0 agrees as well (asserted explicitly). The byte and everything above are unchanged: stop
     *       without writing.</li>
     *   <li><b>First non-transparent cell.</b> After writing {@code c+j}, if {@code c+j} is not transparent
     *       the run entering {@code c+j+1} is 0 under old and new alike and bit 0 of {@code c+j+1} is
     *       {@code standable(c+j)}, an untouched cell — nothing above changes: stop.</li>
     * </ul>
     * After {@code c+4} the walk stops unconditionally: if it got that far, {@code c+1..c+4} are all
     * transparent, so the run entering {@code c+5} is saturated under old and new alike, and its bit 0 is
     * {@code standable(c+4)}, untouched.
     *
     * <p><b>Unswept columns.</b> If {@code c}'s own nibble is UNKNOWN the column was never swept at
     * {@code c} (single-section producers, the 5-arg {@code patchCell}, cells above a column hole) and,
     * by the sweep's contiguity, every cell above it is UNKNOWN too: return without writing, so no claim is
     * ever fabricated (UNKNOWN stays UNKNOWN — the {@code DepthNibbleTest} contract). Writes above a KNOWN
     * {@code c} are always exact, and they keep "known cells form a contiguous prefix from the column
     * bottom" — the walk writes consecutive rows from {@code c+1} and never skips one. (A KNOWN {@code c}
     * under an UNKNOWN {@code c+k} cannot arise from the sweep — a safety net only: such a cell is written
     * with bits 1/3 at their SAFE values, no clearance claim and SHELL set.)
     *
     * <p>Cost: ≤3 class reads down + ≤4 up, each a navtype read + one byte of the {@link #depthClasses()
     * class table}; inside stone the whole repair is one certified-bit test and one write.
     */
    private static void patchFloorBits(byte[] cls, TraversalGrid grid, TraversalGrid aboveGrid,
                                       TraversalGrid belowGrid, int lx, int ly, int lz) {
        final int own = grid.depthByte(lx, ly, lz) & 0x0F;
        if (TraversalGrid.depthUnknown(own)) return; // unswept at c ⇒ unswept above c: no claims to repair

        // Step 1: the transparent run entering c (saturated at DEEP_4_ROWS).
        int run;
        if ((own & TraversalGrid.STANDABLE_BELOW) != 0) {
            run = 0;
        } else if ((own & TraversalGrid.DEEP_4) != 0) {
            run = TraversalGrid.DEEP_4_ROWS;
        } else {
            run = 0;
            for (int step = 1; step < TraversalGrid.DEEP_4_ROWS; step++) {
                int wy = ly - step;
                TraversalGrid g = wy >= 0 ? grid : belowGrid;
                if (g == null || (classAt(cls, g, lx, wy & 15, lz) & CLS_TRANSPARENT) == 0) break;
                run++;
            }
        }

        // Step 2: the upward walk. prevStand / run describe the cell about to be written.
        int kc = classAt(cls, grid, lx, ly, lz);
        int prevStand = kc & CLS_STANDABLE;
        run = (kc & CLS_TRANSPARENT) != 0 ? Math.min(run + 1, TraversalGrid.DEEP_4_ROWS) : 0;
        for (int step = 1; step <= TraversalGrid.DEEP_4_ROWS; step++) {
            int wy = ly + step;
            TraversalGrid g = wy < NavSection.SIZE ? grid : aboveGrid;
            if (g == null) return;
            int cy = wy & 15;
            int stored = g.depthByte(lx, cy, lz) & 0x0F;
            int fresh = depthBits(prevStand, run);
            if (run >= TraversalGrid.DEEP_4_ROWS && (stored & TraversalGrid.DEEP_4) != 0
                    && ((stored ^ fresh) & TraversalGrid.STANDABLE_BELOW) == 0) {
                return; // saturated-identical: this byte and everything above are unchanged (see the doc)
            }
            // Bits 1 (JUMP_CLEAR, gate 2) and 3 (SHELL, gate 3) are other writers': preserve them on a known
            // cell; on a cell that was UNKNOWN write their SAFE values (no clearance claim; SHELL set).
            fresh |= TraversalGrid.depthUnknown(stored) ? TraversalGrid.SHELL
                    : (stored & (TraversalGrid.JUMP_CLEAR | TraversalGrid.SHELL));
            if (stored != fresh) g.setDepthLow(lx, cy, lz, fresh);
            if ((classAt(cls, g, lx, cy, lz) & CLS_TRANSPARENT) == 0) {
                return; // first non-transparent cell: the run above resets to 0 either way
            }
            prevStand = 0; // transparent ⇒ not standable
            run = Math.min(run + 1, TraversalGrid.DEEP_4_ROWS);
        }
    }

    /** The depth-class byte of a grid cell (one navtype read + one byte of the class table). */
    private static int classAt(byte[] cls, TraversalGrid g, int x, int y, int z) {
        return cls[g.navtype(x, y, z)];
    }

    /**
     * BITS-layout {@link TraversalGrid#JUMP_CLEAR} (bit 1) repair after a navtype change at
     * {@code c = (lx,ly,lz)} — a FIXED 7-row window, no fixpoint (DESIGN-jump-clear-bit.md §4.2).
     *
     * <p><b>What can change.</b> {@code JUMP_CLEAR(t)} is a function of the four cells {@code t+1..t+4}
     * only, so the changed cell {@code c} enters exactly the targets {@code t = c-4 .. c-1}; {@code c}'s own
     * bit and every cell above {@code c} are untouched (their windows lie above {@code c}), and
     * {@link #patchFloorBits} preserves bit 1 on the cells it rewrites for the same reason. The union of
     * the four targets' windows is rows {@code c-3 .. c+3}: seven descriptor decodes, crossing at most one
     * seam into {@code aboveGrid} (rows {@code c+1..c+3} when {@code ly >= 13}) and at most one into
     * {@code belowGrid} (rows {@code c-3..c-1}, needed only by targets that themselves lie in
     * {@code belowGrid}, {@code ly <= 3}). A row outside the built column (a {@code null} grid — the world
     * edge, a column hole, or an unbuilt neighbour) is NOT uninterrupted: the bit demands four BUILT
     * cells, and this is precisely the sweep's rule for the top four rows of a built column, so patch and
     * rebuild agree there ({@code DepthNibbleTest} pins patch == from-scratch on both seams).
     *
     * <p><b>The write is authoritative</b> — set or clear, a sliding-window AND over the seven-bit mask —
     * on every target that is KNOWN; a target whose low nibble is the UNKNOWN pair is left untouched, so
     * an unswept grid (the single-section producers, cells above a column hole) never gains a claim and
     * keeps the "UNKNOWN or exact" contract. A target in a {@code null} {@code belowGrid} does not exist
     * (the column bottom); the one caller shape that could hand a {@code null} below for an EXISTING
     * section — the 5-arg {@link #patchCell(NavSection, int, int, int, BlockState)} — is restricted to
     * never-swept grids, where the targets are UNKNOWN anyway (its Javadoc).
     *
     * <p><b>Batch soundness</b> ({@link #patchCells} P1, one repair per changed cell right after its
     * navtype write, in ascending cell order): a target's value is correct once the LAST repair to write it
     * saw every changed cell in its window at its final navtype — and the last such repair belongs to the
     * highest changed cell in that window, by which time every lower one has been written. Across two
     * sections drained in either order the same holds: the first section's cells are all final before the
     * second section's repairs run. So the final bits equal a from-scratch rebuild whatever the drain
     * order ({@code BatchDrainIdentityTest}, {@code ScatterPatchIdentityTest}).
     *
     * <p>Cost: 7 class reads (navtype read + one class-table byte each, mostly in-section) + 4
     * read-modify-writes.
     */
    private static void patchJumpClear(byte[] cls, TraversalGrid grid, TraversalGrid aboveGrid,
                                       TraversalGrid belowGrid, int lx, int ly, int lz) {
        // Bit k of `mask` ⇔ row c-3+k is built and uninterrupted (k = 0..6).
        int mask = 0;
        for (int k = 0; k < 7; k++) {
            int wy = ly - 3 + k;
            TraversalGrid g = wy < 0 ? belowGrid : (wy < NavSection.SIZE ? grid : aboveGrid);
            if (g != null && (classAt(cls, g, lx, wy & 15, lz) & CLS_UNINTERRUPTED) != 0) mask |= 1 << k;
        }
        // Target t = c-4+j (j = 0..3) needs rows t+1..t+4 = c-3+j .. c+j: mask bits j..j+3, all set.
        for (int j = 0; j < TraversalGrid.JUMP_CLEAR_ROWS; j++) {
            int wy = ly - TraversalGrid.JUMP_CLEAR_ROWS + j;
            TraversalGrid g = wy < 0 ? belowGrid : grid; // wy <= ly-1 <= 14: never the grid above
            if (g == null) continue;                     // the column bottom: no such cell
            int cy = wy & 15;
            int stored = g.depthByte(lx, cy, lz) & 0x0F;
            if (TraversalGrid.depthUnknown(stored)) continue; // unswept: keep UNKNOWN, fabricate nothing
            int fresh = ((mask >>> j) & 0xF) == 0xF
                    ? (stored | TraversalGrid.JUMP_CLEAR) : (stored & ~TraversalGrid.JUMP_CLEAR);
            if (fresh != stored) g.setDepthLow(lx, cy, lz, fresh);
        }
    }

    /**
     * runUp recompute after a navtype change at {@code (lx,ly,lz)} (E4 invalidation): the changed cell's
     * own run is re-derived from the cell above it (≤1 seam read into {@code aboveGrid}), then the change
     * propagates DOWNWARD (the inverse footprint of an upward-counting field) with fixpoint early-out,
     * ≤15 cells, ≤1 seam into {@code belowGrid}. Both neighbours nullable (world edge / unbuilt).
     */
    private static void patchRunUp(TraversalGrid grid, TraversalGrid aboveGrid, TraversalGrid belowGrid,
                                   int lx, int ly, int lz) {
        int navHere = grid.navtype(lx, ly, lz);
        int aboveNav = -1, aboveRun = 0; // -1 = absent above (never equals a real navtype)
        if (ly < NavSection.SIZE - 1) {
            aboveNav = grid.navtype(lx, ly + 1, lz);
            aboveRun = grid.runUp(lx, ly + 1, lz);
        } else if (aboveGrid != null) {
            aboveNav = aboveGrid.navtype(lx, 0, lz);
            aboveRun = aboveGrid.runUp(lx, 0, lz);
        }
        int prevRun = navHere == aboveNav
                ? (aboveRun == TraversalGrid.DEPTH_UNKNOWN ? TraversalGrid.DEPTH_UNKNOWN
                    : Math.min(aboveRun + 1, TraversalGrid.DEPTH_SAT))
                : 0;
        grid.setRunUp(lx, ly, lz, prevRun);
        int prevNav = navHere;
        for (int step = 1; step <= 15; step++) {
            int wy = ly - step;
            TraversalGrid g = wy >= 0 ? grid : belowGrid;
            if (g == null) return;
            int cy = wy & 15;
            int nav = g.navtype(lx, cy, lz);
            int rNew = nav == prevNav
                    ? (prevRun == TraversalGrid.DEPTH_UNKNOWN ? TraversalGrid.DEPTH_UNKNOWN
                        : Math.min(prevRun + 1, TraversalGrid.DEPTH_SAT))
                    : 0;
            if (g.runUp(lx, cy, lz) == rNew) return; // fixpoint — everything below already consistent
            g.setRunUp(lx, cy, lz, rNew);
            prevNav = nav;
            prevRun = rNew;
        }
    }

    /**
     * The inverse-footprint flags recompute around a changed cell (which may sit in the overscan rows —
     * the window then clamps to this grid's top rows). Navtypes stay resident.
     *
     * <p><b>HAS_FLUID_NEIGHBOR re-dilation (the patch-path counterpart of the build-path SCATTER —
     * PERF-DESIGN-navgrid-build §C1; DESIGN-fluid-flow-prediction.md §4).</b> {@link NavFlags#compute} does
     * not gather the fluid term (the build owns it via {@link #computeDepth}'s scatter), so on its own it
     * would leave that term stale after a live edit that adds or removes fluid. The patch path therefore
     * re-derives it HERE, authoritatively, per window cell:
     * {@code HAS_FLUID_NEIGHBOR = anyFluidAmongTheSixNeighbours} via the GATHER
     * {@link NavFlags#hasFluidNeighborGather} over the freshly-rebuilt {@code desc} scratch, plus the one
     * neighbour that scratch cannot reach — see the seam bullet.
     * <ul>
     *   <li><b>Authoritative, not additive</b> — {@code compute} writes every other bit from scratch
     *       (including {@link NavFlags#RISKS_GRAVITY}'s half A), then the two gathers OR their scattered
     *       terms in. A cell that LOSES its only fluid neighbour, or whose adjacent suspended gravel gains a
     *       support, has the corresponding bit correctly CLEARED — the {@code grid.set} below stores the
     *       whole recomputed flags, never an accumulate.</li>
     *   <li><b>The window is a superset of the affected set</b>, and its extent is the UNION of three
     *       inverse footprints. (1) {@code compute}'s own is {@code ly-3..ly+1} (it reads the headroom column
     *       to {@code y+3}). (2) The fluid gather changes exactly the 6 orthogonal neighbours,
     *       {@code ly-1..ly+1}. (3) <b>The gravity gather is what forces the {@code +2} row</b>: it reads
     *       {@code C±1} on every axis PLUS {@code C-2y} (its {@code -y} neighbour's own support), so
     *       inverting, an edit at {@code E} can change the half-B term of every {@code C} in
     *       {@code (lx±1, ly-1..ly+2, lz±1)}. Concretely: an edit can flip a gravity block's SUPPOSEDNESS,
     *       and that moves half B on the block's UPPER neighbour — two rows above the edit. Union:
     *       {@code (lx±1, ly-3..ly+2, lz±1)}, the box this method walks. Cells outside keep their
     *       already-correct stored term.</li>
     *   <li><b>The vertical seam, both ways.</b> The dilation crosses a section face; the scratch only
     *       overscans UPWARD. So {@code y+1} at row 15 is fine (it lands in the overscan), but {@code y-1}
     *       at row 0 would read air — hence {@code belowGrid}: when non-null its row 15 supplies that one
     *       descriptor directly. In the other direction, an {@code ly == 15} edit changes the section
     *       ABOVE's row 0, which this window cannot reach at all; {@link #patchCell}/{@link #patchCells} run
     *       a second, one-row window on the above grid for exactly that case. The below-seam caller
     *       (rows {@code 13+ly..15} of the section below, THIS grid as its overscan) never reaches row 0, so
     *       it correctly passes {@code belowGrid == null}.</li>
     *   <li><b>Bit-identical to a rebuild</b> — over the final navtypes the per-cell 6-neighbour gather is
     *       the same dilation as the whole-column scatter (the {@code ScatterIdentityTest} oracle), and
     *       it reads only cells present in {@code desc} + the supplied below row, exactly what a full build
     *       sees for that cell. Cross-chunk lateral faces are folded by {@link EdgeScatter} in both
     *       forms.</li>
     * </ul>
     * O(window) gathers per patch (a patch touches O(1) cells), so the gather is cheap here even though it
     * would be too costly on the build hot path — see PERF-DESIGN-navgrid-build §C1.
     */
    private static void recomputeWindow(TraversalGrid grid, TraversalGrid belowGrid, long[] desc,
                                        int lx, int ly, int lz) {
        final byte[] cls = TraversalGrid.DEPTH_LAYOUT_BITS ? depthClasses() : null; // once per window
        for (int y = clampCell(ly - 3); y <= clampCell(ly + 2); y++) {
            for (int z = clampCell(lz - 1); z <= clampCell(lz + 1); z++) {
                for (int x = clampCell(lx - 1); x <= clampCell(lx + 1); x++) {
                    int flags = NavFlags.compute(desc, x, y, z);
                    if (NavFlags.hasFluidNeighborGather(desc, x, y, z)
                            || (y == 0 && belowGrid != null && isFluidAt(belowGrid, x, NavSection.SIZE - 1, z))) {
                        flags |= NavFlags.HAS_FLUID_NEIGHBOR;
                    }
                    // RISKS_GRAVITY half B (compute wrote half A). The gather takes belowGrid for BOTH
                    // y == 0 and y == 1 — it reads two rows down — which is why the grid is threaded into
                    // it rather than special-cased at this call site like the fluid one.
                    if (NavFlags.risksGravityNeighborGather(desc, belowGrid, x, y, z)) {
                        flags |= NavFlags.RISKS_GRAVITY;
                    }
                    grid.set(x, y, z, grid.navtype(x, y, z), flags);
                    // SHELL (gate 3): the depth-byte term re-derived over the SAME box, from the same scratch
                    // + below-row reads — a 6-neighbour fact whose inverse footprint (ly-1..ly+1, ±1
                    // laterally) the box already contains, and whose seam halves the two seam passes that
                    // call this method already cover (a row-0 reader of a ly==15 edit, a row-15 reader of a
                    // ly==0 edit). BITS layout only; the nibble's low nibble is a count.
                    if (cls != null) rederiveShellCell(cls, grid, belowGrid, desc, x, y, z);
                }
            }
        }
    }

    /**
     * The patch-path SHELL re-derive for one window cell (BITS layout; gate 3) — authoritative, set or
     * clear, the mirror of the fluid term's "authoritative, not additive" rule: a swimmable-water cell
     * stores {@link NavFlags#shellGather} (any of its six neighbours not water; a lateral off-section
     * neighbour reads "not water", the pessimistic answer {@link EdgeScatter} corrects on face cells), and a
     * non-water cell stores 0 — the edited cell may have STOPPED being water, and a rebuild writes 0 there.
     * An UNKNOWN byte (an unswept, single-section grid) is left untouched, so no claim is ever fabricated
     * there. With {@link #SHELL_MAINTAIN} off every water cell stores SHELL (the fail-safe), matching the
     * build. The cell's own water test is the {@link #CLS_WATER} class bit of its resident navtype (the
     * scratch was filled from exactly that navtype, so the two agree by construction); the six-neighbour
     * gather stays on the scratch, where the seam and off-footprint reads are already resolved.
     */
    private static void rederiveShellCell(byte[] cls, TraversalGrid grid, TraversalGrid belowGrid,
                                          long[] desc, int x, int y, int z) {
        if (TraversalGrid.depthUnknown(grid.depthByte(x, y, z))) return;
        boolean water = (classAt(cls, grid, x, y, z) & CLS_WATER) != 0;
        grid.setShell(x, y, z, water && (!SHELL_MAINTAIN || NavFlags.shellGather(desc, belowGrid, x, y, z)));
    }

    /** Whether a grid cell's resident navtype is fluid — the below-seam half of the HAS_FLUID_NEIGHBOR
     *  gather (DESIGN-fluid-flow-prediction.md §4). */
    private static boolean isFluidAt(TraversalGrid g, int x, int y, int z) {
        return NavBlock.isFluid(NavBlock.descriptor((short) g.navtype(x, y, z)));
    }

    private static int clampCell(int v) {
        return v < 0 ? 0 : (v >= NavSection.SIZE ? NavSection.SIZE - 1 : v);
    }
}
