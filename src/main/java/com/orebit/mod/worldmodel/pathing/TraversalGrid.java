package com.orebit.mod.worldmodel.pathing;

import java.util.Arrays;

/**
 * The per-section nav grid: one packed {@code short} per cell holding both resolutions the pathfinder
 * plans at, so the fine read and the neighbour-context read come from a single resident array (no live
 * re-derivation).
 *
 * <pre>
 *   bit 15 ........ 10 | 9 ............ 0
 *        neighbour flags |     navtype
 * </pre>
 *
 * <ul>
 *   <li><b>Navtype</b> (low 10 bits): the {@link com.orebit.mod.worldmodel.navblock.NavBlock} navtype
 *       index — {@code navtype(x,y,z)} is a single {@code & 0x3FF}, and the caller turns it into the full
 *       packed geometry descriptor with one more array index. 10 bits addresses 1024 navtypes;
 *       {@link NavSectionBuilder} guards against the live count outgrowing that budget. (Do NOT record
 *       what the live count is — see the "Never hardcode a navtype count" note below.)
 *   <li><b>Flags</b> (high 6 bits): the precomputed neighbour-property bitmask (see {@link NavFlags}) —
 *       gravity edit-hazard, walk-through hazard, 2-bit headroom, fluid-neighbour, through-slow — the
 *       multi-cell facts the movement layer would otherwise re-derive on every A* expansion. Computed once
 *       at build / block-update and read as one masked array access. ({@code HAS_FLUID_NEIGHBOR} is the
 *       flood-prediction funnel's tier-0 prefilter — DESIGN-fluid-flow-prediction.md §4/§5; see
 *       {@link NavFlags}.)
 * </ul>
 *
 * <p><b>There is no spare bit.</b> All six flag bits are allocated and {@code FLAGS_MASK | (NAVTYPE_MASK
 * << FLAGS_SHIFT)} covers the {@code short} exactly (6 + 10 = 16). A new resident per-cell fact therefore
 * has to retire a flag, ride a derived {@link com.orebit.mod.worldmodel.navblock.NavBlock} descriptor bit,
 * or land in the parallel depth byte — it cannot be squeezed in here, and the navtype field cannot safely
 * give one up either: 9 bits caps at 512, which is the same order as the live navtype count, so the field
 * would be one config change away from overflowing. Recorded because the question recurs; see
 * {@code future-work.txt} ("Idea 3: Scatter safe-fall").
 *
 * <p><b>Never hardcode a navtype count.</b> It is not a property of the code — it moves with the MC version
 * AND at runtime with {@code mining.protectedBlocks}, since {@link
 * com.orebit.mod.worldmodel.navblock.NavBlock#applyProtected} splits matching states into fresh navtypes
 * after static-init. Any figure written down here would be stale for someone else's config on the day it
 * was written. Read the boot line ({@code [Orebit] NavBlock: … states -> … navtypes}) in the configuration
 * you care about instead.
 *
 * <p><b>Why store both, not re-read live</b> (favour-cpu-over-ram): a live {@code getBlockState} is a
 * palette walk + a navtype-map lookup, and the neighbour facts are an 8-cell scan; keeping both resident
 * makes each a flat masked array access. 8 KB/section is negligible on a server, and the movement layer
 * reads them constantly during A*. Keeping the cell a {@code short} (not widening to {@code int}) is
 * itself the speed win — cache residency + load time (MOVEMENT-DESIGN §8).
 */
public class TraversalGrid {
    private static final int SIZE = 16;
    private static final int BLOCK_COUNT = SIZE * SIZE * SIZE; // 4096

    private static final int FLAGS_SHIFT = 10;
    /** Low 10 bits — the navtype index. */
    public static final int NAVTYPE_MASK = 0x3FF;
    /** Number of distinct navtypes the 10-bit index can address (indices 0..1023). */
    public static final int NAVTYPE_CAPACITY = NAVTYPE_MASK + 1;
    private static final int FLAGS_MASK = 0x3F; // high 6 bits

    // ---- Depth side array (E3 floorGap + E4 runUp — docs/Optimizations/09_depth_nibbles.md).
    //      A PARALLEL byte[4096] beside the hot short[] — deliberately NOT a
    //      widened cell: widening would double the extractor's bulk-scan bytes and halve grid L1 density to
    //      serve fields read a handful of times per pop. High nibble = runUp (consecutive same-navtype
    //      cells strictly above; saturates at 14; 15 = UNKNOWN) — FROZEN, the cuboid extractor reads it raw.
    //      Low nibble = ONE of two layouts, selected by DEPTH_LAYOUT_BITS (the gate-1 A/B arm of the
    //      water-surface-flood arc, DESIGN-water-surface-flood.md §1 / DESIGN-jump-clear-bit.md §3):
    //
    //        NIBBLE (DEPTH_LAYOUT_BITS == false, the historical layout, kept byte-for-byte):
    //          floorGap 0..13 = exact distance to the first standable cell strictly below (chunk-column-
    //          exact); 14 = DEPTH_SAT (proven none within the 14-cell window); 15 = UNKNOWN (no claim).
    //
    //        BITS (DEPTH_LAYOUT_BITS == true, ruling R1 2026-09-17; bit 3 per ruling R-SHELL, gate 3):
    //          bit 0  STANDABLE_BELOW  (x,y-1,z) is NavBlock.isStandable            (== nibble fg == 0)
    //          bit 1  JUMP_CLEAR       (x,y+1..y+4,z) all built and UNINTERRUPTED   (gate 2 — see below)
    //          bit 2  DEEP_4           (x,y-1..y-4,z) all built and SCAN-TRANSPARENT
    //          bit 3  SHELL            for a SWIMMABLE-WATER cell (NavSectionBuilder.shellWater): at least
    //                                  one of its 6 orthogonal neighbours is NOT swimmable water — unbuilt,
    //                                  off-chunk, above/below the built column and outside the world all
    //                                  count as "not water". Meaningless (written 0) on a non-water cell.
    //                                  Stored INVERTED from "interior" on purpose: the 0xFF fill reads
    //                                  SHELL SET, so even a consumer that skipped its UNKNOWN test could
    //                                  never prune on an unmaintained grid. Maintained by the build gather
    //                                  (NavSectionBuilder.sweepFloorBits), the patch re-derive
    //                                  (recomputeWindow) and EdgeScatter's per-reader face re-derive —
    //                                  the one depth write that is NOT monotone (setShell). (Gate 1 held
    //                                  a temporary DEEP_14 arm in this bit; gate 3 deleted it.)
    //          UNKNOWN = bit 0 AND bit 2 both set — a contradictory pair (standable at y-1 AND four
    //          non-standable cells below), which no writer ever produces and the 0xFF reset fill already
    //          yields. EVERY reader tests depthUnknown(b) BEFORE trusting any bit: under 0xFF bits 1 and 3
    //          read SET, so a JUMP_CLEAR consumer that skipped the pair test would wrong-admit on every
    //          unswept grid (SHELL's polarity makes the same slip harmless — see above — but the test is
    //          still mandatory: it is what makes "known" mean anything).
    //
    //      SCAN-TRANSPARENT (ruling R-DEEP4; the ONE predicate is NavSectionBuilder.scanTransparent): a
    //      cell is transparent iff it is BUILT and
    //          !isStandable(d) && !(isPassable(d) && isClimbable(d)) && fluid(d) == 0.
    //      That is exactly the set of cells Fall's legacy down-scan steps THROUGH without stopping, in BOTH
    //      of its phases: phase 1 stops on UNBUILT, on a standable cell (the landing) and on a hangable cell
    //      (passable && climbable — the vine arrest, which under MovementContext.hangable also demands
    //      fluid == 0 and no portal, so the predicate here is a superset of the stop set, i.e. stricter);
    //      phase 2 stops on UNBUILT and standable only. Fluid is excluded although the legacy scan steps
    //      through water: a set DEEP bit must certify plain air (the mortal-fall-damage proxy and the gate-3
    //      water reasoning both need it), and a STRICTER predicate can only refuse a fast path, never
    //      wrong-admit one. A set DEEP_4 bit therefore proves the legacy loop would not stop in any of the
    //      four cells it summarises, so a consumer may hop over them and resume the legacy loop at the first
    //      unproven cell with byte-identical emission. NO SEED-ROW CLAIM: the transparent-run counter starts
    //      at 0 at the lowest built row (the nibble layout seeds DEPTH_SAT there over unbuilt cells) and
    //      saturates at DEEP_4_ROWS, so a SET bit always certifies four REAL built cells.
    //
    //      UNINTERRUPTED (gate 2, DESIGN-jump-clear-bit.md §1.2; the ONE predicate is
    //      NavSectionBuilder.uninterrupted): a cell is uninterrupted iff it is BUILT and
    //          isPassable(d) && fluid(d) == 0 && !isPortal(d)     (== MovementContext.passable)
    //          && !isClimbable(d) && transitSlow(d) == TRANSIT_NONE && !isDamaging(d).
    //      A SET JUMP_CLEAR bit at (x,y,z) therefore proves, for EVERY caps configuration, that the four
    //      cells (x,y+1..y+4,z) — the jump-arc prism of a takeoff or gap column whose node-level cell is
    //      (x,y,z) — are all MovementContext.arcPassable (passable && !climbable) AND each carries a
    //      MovementContext.cellTransitCost of exactly 0f (the damage term needs isDamaging, the slow terms
    //      need transitSlow != NONE — both excluded unconditionally, which is what keeps the bit
    //      caps-independent: an immune bot over a fire column simply takes the fallback walk). Written by
    //      the column build's DESCENDING sweep (NavSectionBuilder.sweepRunUpAndJumpClear: a per-column
    //      carry of consecutive uninterrupted cells strictly above, folded into the runUp store — the top
    //      four rows of a built column, and the four rows under a column hole, stay 0: the bit needs four
    //      BUILT rows above) and maintained by NavSectionBuilder.patchJumpClear's 7-row window. A CLEAR
    //      bit proves nothing: every consumer is a
    //      fast-path ACCEPT with today's per-cell walk as the fallback, so emission is byte-identical.
    //      Under 0xFF (UNKNOWN) the bit reads SET — the pair test comes first, always. ----

    /**
     * A/B arm for the low-nibble LAYOUT (see the field comment): {@code false} = the historical exact
     * floorGap nibble, kept byte-for-byte; {@code true} = the predicate-bit layout. Plain static so the
     * benchmark can pin it per JVM ({@code -Pdepth=nibble|deep4|deep4iter}); it is read by the
     * builder/patch sweeps, by {@code EdgeScatter}'s face re-derive and by the four depth consumers
     * ({@code Fall}, {@code WalkOff}, {@code Parkour}, {@code Climb}). A grid must be built and read under
     * ONE value — the two layouts are not interchangeable in storage. Restart-only in production (there is
     * no config key yet).
     */
    public static boolean DEPTH_LAYOUT_BITS = false;

    /** BITS layout, bit 0: the cell directly below is standable ({@code NavBlock.isStandable}). */
    public static final int STANDABLE_BELOW = 1;
    /** BITS layout, bit 1: the four cells above are built and uninterrupted ({@code NavSectionBuilder
     *  .uninterrupted} — see the field comment; gate 2 of the water-surface-flood arc). */
    public static final int JUMP_CLEAR = 1 << 1;
    /** Rows a set {@link #JUMP_CLEAR} certifies (the jump-arc prism height, {@code y+1..y+4}). */
    public static final int JUMP_CLEAR_ROWS = 4;
    /** BITS layout, bit 2: the four cells below are built and scan-transparent. */
    public static final int DEEP_4 = 1 << 2;
    /**
     * BITS layout, bit 3 (gate 3, ruling R-SHELL): on a swimmable-water cell, at least one of the six
     * orthogonal neighbours is NOT swimmable water (see the field comment). 0 on every other cell. The
     * 0xFF fill reads it SET, so an unmaintained byte can never be mistaken for "interior".
     */
    public static final int SHELL = 1 << 3;
    /** Rows a set {@link #DEEP_4} certifies — and the saturation point of the transparent-run counter. */
    public static final int DEEP_4_ROWS = 4;
    /** The contradictory pair that encodes "no claim" in the BITS layout ({@link #STANDABLE_BELOW} |
     *  {@link #DEEP_4}); the {@link #DEPTH_UNKNOWN_BYTE} fill carries it. */
    public static final int DEPTH_UNKNOWN_PAIR = STANDABLE_BELOW | DEEP_4;

    /** floorGap/runUp value meaning "proven at least the 14-cell window" (floorGap: proven NONE within it). */
    public static final int DEPTH_SAT = 14;
    /** floorGap/runUp value meaning "no claim" — single-section build (no column sweep); readers legacy-scan. */
    public static final int DEPTH_UNKNOWN = 15;
    /** A depth byte with both nibbles UNKNOWN — the reset/default fill (also the BITS layout's UNKNOWN). */
    public static final byte DEPTH_UNKNOWN_BYTE = (byte) 0xFF;

    /**
     * BITS layout: whether a depth byte (or its low nibble) carries NO claim — the contradictory
     * {@link #DEPTH_UNKNOWN_PAIR}. Every reader of any low-nibble bit tests this FIRST; the 0xFF fill of
     * an unswept grid, and the {@code 0xFF} an unbuilt-section read reports, both answer {@code true}.
     * One mask + compare on the loaded value.
     */
    public static boolean depthUnknown(int b) {
        return (b & DEPTH_UNKNOWN_PAIR) == DEPTH_UNKNOWN_PAIR;
    }

    /** BITS layout: {@link #STANDABLE_BELOW} is set (only meaningful after {@link #depthUnknown} is false). */
    public static boolean standableBelow(int b) {
        return (b & STANDABLE_BELOW) != 0;
    }

    /** BITS layout: {@link #JUMP_CLEAR} is set (only meaningful after {@link #depthUnknown} is false — the
     *  0xFF fill reads it SET). */
    public static boolean jumpClear(int b) {
        return (b & JUMP_CLEAR) != 0;
    }

    /** BITS layout: {@link #DEEP_4} is set (only meaningful after {@link #depthUnknown} is false). */
    public static boolean deep4(int b) {
        return (b & DEEP_4) != 0;
    }

    /**
     * BITS layout: {@link #SHELL} is set — on a water cell, "not provably interior". Only meaningful after
     * {@link #depthUnknown} is false (though the 0xFF fill answers {@code true} here too, the fail-safe way).
     */
    public static boolean shell(int b) {
        return (b & SHELL) != 0;
    }

    private final short[] data = new short[BLOCK_COUNT];
    private final byte[] depth = new byte[BLOCK_COUNT];

    // (The old section-level `anyDoor` prefilter lived here — measured perf-useless by on/off isolation and
    // REMOVED per DESIGN-trapdoors.md §8: the per-pop openable context is now an unconditional feet-cell
    // descriptor read, and no anyTrapdoor/anyOpenable section bit may replace it — hard rule.)

    public void reset() {
        Arrays.fill(data, (short) 0); // navtype AIR (0) + no flags; always overwritten on build
        Arrays.fill(depth, DEPTH_UNKNOWN_BYTE); // no depth claims until a column build/patch writes them
    }

    /** The fine {@code NavBlock} navtype index at this cell (low 10 bits) — a single mask, no shift. */
    public int navtype(int x, int y, int z) {
        return data[getLinearIndex(x, y, z)] & NAVTYPE_MASK;
    }

    /** The 6-bit neighbour-property flag bitmask at this cell (high 6 bits) — see {@link NavFlags}. */
    public int flags(int x, int y, int z) {
        return (data[getLinearIndex(x, y, z)] >>> FLAGS_SHIFT) & FLAGS_MASK;
    }

    /**
     * The whole packed slot at this cell as an unsigned 0..65535 {@code int} — flags <i>and</i> navtype in
     * one array read, so a caller that needs both (the movement prologue) resolves the slot once and derives
     * each with {@link #flagsOf}/{@link #navtypeOf} instead of paying two array reads. Masked to 16 bits so
     * the high flag bit never sign-extends.
     */
    public int packed(int x, int y, int z) {
        return data[getLinearIndex(x, y, z)] & 0xFFFF;
    }

    /** The navtype index of a slot read via {@link #packed} (low 10 bits). */
    public static int navtypeOf(int packed) {
        return packed & NAVTYPE_MASK;
    }

    /** The 6-bit {@link NavFlags} bitmask of a slot read via {@link #packed} (high 6 bits). */
    public static int flagsOf(int packed) {
        return (packed >>> FLAGS_SHIFT) & FLAGS_MASK;
    }

    /** Pack a cell's fine navtype and its neighbour-property flags into its slot. */
    public void set(int x, int y, int z, int navtype, int flags) {
        data[getLinearIndex(x, y, z)] =
                (short) (((flags & FLAGS_MASK) << FLAGS_SHIFT) | (navtype & NAVTYPE_MASK));
    }

    /**
     * OR the given {@link NavFlags} bit(s) into this cell's flag field, preserving its navtype and any flags
     * already set. The build seam for a SCATTER pass that folds a neighbour-derived bit onto an
     * already-computed cell (the HAS_FLUID_NEIGHBOR scatter in {@link NavSectionBuilder#computeDepth}).
     */
    public void orFlags(int x, int y, int z, int flags) {
        data[getLinearIndex(x, y, z)] |= (short) ((flags & FLAGS_MASK) << FLAGS_SHIFT);
    }

    // ---- Depth-nibble reads/writes (see the field comment above; canonical (y<<8)|(z<<4)|x indexing) ----

    /**
     * NIBBLE layout only ({@link #DEPTH_LAYOUT_BITS} false): the E3 floorGap nibble at this cell:
     * {@code 0..13} = the first standable cell strictly below is at {@code y - floorGap - 1};
     * {@link #DEPTH_SAT} = proven none within the 14-cell window; {@link #DEPTH_UNKNOWN} = no claim
     * (legacy-scan). Under the BITS layout the same nibble holds the predicate bits — read it with
     * {@link #depthByte} and the static bit tests instead.
     */
    public int floorGap(int x, int y, int z) {
        return depth[getLinearIndex(x, y, z)] & 0xF;
    }

    /**
     * The whole depth byte at this cell as an unsigned {@code 0..255} int — the BITS-layout read (low nibble
     * = the predicate bits, tested with {@link #depthUnknown} first, then {@link #standableBelow} /
     * {@link #deep4} / {@link #shell}; high nibble = runUp, exactly as {@link #runUp} reports it).
     */
    public int depthByte(int x, int y, int z) {
        return depth[getLinearIndex(x, y, z)] & 0xFF;
    }

    /** Write the low nibble (BITS layout: the predicate bits), preserving the runUp nibble (builder/patch seam). */
    public void setDepthLow(int x, int y, int z, int low) {
        int i = getLinearIndex(x, y, z);
        depth[i] = (byte) ((depth[i] & 0xF0) | (low & 0xF));
    }

    /**
     * BITS layout, gate 3: SET or CLEAR the {@link #SHELL} bit at this cell, leaving the other seven bits
     * untouched; returns {@code true} iff the stored byte actually changed (the neighbour-bump signal
     * {@code EdgeScatter} forwards). <b>The first NON-monotone depth write.</b> Every other depth/flag write
     * beside live data is a monotone OR ({@link #orFlags}) or a whole-value store on the builder's own
     * pass; this one can take a bit away that a planner thread may be reading. That is safe for the same
     * reason the ORs are: build, patch drain and {@code EdgeScatter} are strictly tick-thread
     * SINGLE-WRITER (planner-pool workers only read), and the write is ONE byte — a torn value is
     * impossible, a reader sees either the old byte or the new byte, and either is a state the grid held
     * at some instant. A stale read degrades the only consumer the wrong way round at worst (a cleared bit
     * seen as still set declines a prune; a set bit seen as still clear is covered by the consumer's
     * edit-epoch re-search, exactly like a stale flag).
     */
    public boolean setShell(int x, int y, int z, boolean shell) {
        int i = getLinearIndex(x, y, z);
        byte before = depth[i];
        byte after = (byte) (shell ? (before | SHELL) : (before & ~SHELL));
        if (after == before) return false;
        depth[i] = after;
        return true;
    }

    /**
     * The E4 runUp nibble at this cell: {@code 0..13} = exactly that many consecutive same-navtype cells
     * strictly above; {@link #DEPTH_SAT} = at least 14; {@link #DEPTH_UNKNOWN} = no claim.
     */
    public int runUp(int x, int y, int z) {
        return (depth[getLinearIndex(x, y, z)] >>> 4) & 0xF;
    }

    /** Write the floorGap nibble, preserving the runUp nibble (builder/patch seam). */
    public void setFloorGap(int x, int y, int z, int gap) {
        int i = getLinearIndex(x, y, z);
        depth[i] = (byte) ((depth[i] & 0xF0) | (gap & 0xF));
    }

    /** Write the runUp nibble, preserving the floorGap nibble (builder/patch seam). */
    public void setRunUp(int x, int y, int z, int run) {
        int i = getLinearIndex(x, y, z);
        depth[i] = (byte) ((depth[i] & 0x0F) | ((run & 0xF) << 4));
    }

    /** The raw depth backing array (one byte per cell, same linear indexing as {@link #raw()}) — the
     *  bulk-scan seam for the cuboid extractor's run-chain reads and the column builder's sweeps. */
    public byte[] depthRaw() {
        return depth;
    }

    private int getLinearIndex(int x, int y, int z) {
        // Assumes standard Minecraft chunk section: 16x16x16
        return (y << 8) | (z << 4) | x; // y * 256 + z * 16 + x
    }

    public short[] raw() {
        return data;
    }
}
