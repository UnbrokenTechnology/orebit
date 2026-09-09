package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.Arrays;

import net.minecraft.core.BlockPos;

/**
 * The block edits (places + breaks) along the A* path to the node currently being expanded — a small
 * <b>diff over the nav grid</b> so a movement reads the world as it <i>will be</i> after the moves that
 * led here, not just the live grid. {@link MovementContext#descriptorAt} consults this first and falls
 * back to the grid, so every movement — present and future — sees its own (and its predecessors') planned
 * placements and removals for free, instead of each one re-deriving "is the block I'm about to stand on
 * really there." (Deliberately <i>not</i> called an "overlay" — that term is the version-portability
 * mechanism in this codebase.)
 *
 * <h2>Per-path, not global — the crux</h2>
 * A* explores a fan of competing partial paths at once and pops nodes in {@code f}-order (jumping around
 * the tree). The edits in effect at a node are only those along the <b>single path that reached it</b>; a
 * global edit set would leak a sibling branch's speculative blocks into an unrelated node. So this is
 * <b>rebuilt per pop</b> from the node's {@code cameFrom} chain (see {@link BlockPathfinder}) into one
 * reused open-addressing table — capacity reused across the whole search, and edit-free searches (no
 * break/place) pay nothing via the {@link #isEmpty()} fast path.
 *
 * <h2>Latest-edit-wins</h2>
 * The caller walks the chain from the node back to the start and feeds each edge's {@link StepEdits}; the
 * <b>first</b> kind recorded for a cell wins ({@link #markPlaced}/{@link #markBroken} are no-ops if the
 * cell is already set), so the edit closest to the node (the most recent) takes precedence — a
 * place-then-break (or break-then-place) on one path resolves to the later action.
 */
public final class PathEdits {

    /** No planned edit at this cell — also the empty-slot marker in the table (so it's never stored). */
    public static final int NONE = 0;
    /** The path places a (full, solid) block here — reads as the placed block's geometry. */
    public static final int PLACED = 1;
    /** The path breaks the block here — reads as air. */
    public static final int BROKEN = 2;
    /**
     * The path OPENS a (hand-toggleable) door here (DOORS P2) — an <b>absolute-SET</b> edit: unlike {@link
     * #PLACED}/{@link #BROKEN} (which resolve to a constant geometry — cobblestone / air), a door-set resolves
     * to THAT door's own facing/hinge forced into the target OPEN state ({@link MovementContext#descriptorAt}
     * reads the grid cell and applies {@link com.orebit.mod.worldmodel.navblock.NavBlock#withOpenableOpen} —
     * NOT {@code withDoorOpen}, corrected 2026-08-11: the SET kinds serve all three openable families, and the
     * unified resolver dispatches on kind, so a trapdoor RE-DERIVES its toggled topY/shape/NARROW_TOP and a
     * fence gate its geometry, where a bare bit-43 flip would be wrong for both). Folds
     * through the same latest-wins machinery ({@link #markIfAbsent}) with no parity/XOR: a {@code SET_OPEN} then
     * {@code SET_CLOSED} on one cell (the hallway-corner double-toggle) resolves — walking node→start,
     * first-seen-wins — to the edit CLOSEST to the node, exactly like a place-then-break.
     */
    public static final int SET_OPEN = 3;
    /** The path CLOSES a (hand-toggleable) door here (DOORS P2) — the absolute-SET counterpart of {@link
     *  #SET_OPEN}; resolves the door forced into the target CLOSED state. */
    public static final int SET_CLOSED = 4;
    /**
     * The path breaks the block here <b>and water floods the opened cell</b> — reads as water, not air.
     * Decided at fold time by {@link EditScratch}'s evaluation funnel (DESIGN-fluid-flow-prediction.md §5,
     * §6), which fires on either of two grounds: the <b>certain vertical rule</b> — water directly above
     * the break, which vanilla falling fluid ALWAYS drops into the opened cell (tier 0a, the original
     * owner-ratified 2026-08-16 wet-above rule) — or the <b>lateral spread prediction</b> — an adjacent
     * eligible water cell whose slope-distance toward this cell ties-or-beats every other direction
     * (tiers 1–2, mirroring vanilla {@code FlowingFluid.spread}). Downstream reads then see honest water
     * (swim moves offered, {@code standable} false, the submerged mining stance priced) instead of phantom
     * air. A wrongly-dry verdict self-corrects (the real flood is a block change → NavGrid update +
     * replan); a wrongly-wet one would not (§8's principle), which is why the funnel's speculative tiers
     * only ever err DRY.
     */
    public static final int BROKEN_WATER = 5;
    /**
     * The path breaks the block here <b>and lava floods the opened cell</b> — reads as lava, not air
     * (DESIGN-fluid-flow-prediction.md §4.2, owner-ratified 2026-08-17: lava is PRICED, not forbidden).
     * Set by the same {@link EditScratch} funnel as {@link #BROKEN_WATER} — the certain lava-above rule
     * (tier 0a; digging directly under lava used to fold plain {@code BROKEN}, the water-only hole §5's
     * per-fluid vertical rule closes) or the lateral tie test at the unified NETHER-pinned
     * {@code SLOPE_FIND=4} (§5, owner-ratified 2026-08-17: a smaller slope-find could only remove drain
     * detections and err WET — phantom nether lava, the §8-unrecoverable class; the 4-pin instead errs
     * DRY in the overworld, recoverable — see {@code EditScratch.SLOPE_FIND}). A cell of this kind is
     * lava to every consumer: different damage, different transit slow ({@code NavBlock.TRANSIT_FLUID}),
     * no prone pose — and the dig path itself charges the immersion ({@code MineDown}'s per-level lava
     * exposure in the {@code costPerHitpoint} currency), making it ruinous for a mortal bot and merely
     * slow for a fireproof one — strictly more capable than the categorical keep-away it replaces
     * (§4.2: "cross the lava, you are fireproof").
     */
    public static final int BROKEN_LAVA = 6;

    // Open-addressing long→kind table (linear probing, power-of-two capacity). The kind itself is the
    // occupancy marker: a slot is empty iff its value is NONE (0), which PLACED/BROKEN never are — so no
    // key sentinel is needed and reset() is one Arrays.fill, no per-touch boxing of the long key (the sin
    // the HashMap<Long,Integer> committed ~100× per edit-bearing node). One table for the whole search.
    private static final int INITIAL_CAPACITY = 64; // 16³-section locality; grows on demand
    private long[] keys = new long[INITIAL_CAPACITY];
    private byte[] kinds = new byte[INITIAL_CAPACITY];
    private int mask = INITIAL_CAPACITY - 1;
    private int size;
    private int growAt = INITIAL_CAPACITY * 3 / 4;

    // Insertion-order list of every edited cell (packed BlockPos), parallel to the table — the DENSE
    // iteration seam. A consumer that needs "which edits lie inside this box" (the cuboid edit-shrink)
    // iterates these {@code size} entries directly instead of hash-probing every cell of its scan volume
    // (which on a tall pillar column was O(volume) murmur probes per shrink pass — ~9% of TOWER search CPU).
    // No duplicates by construction: an entry is appended only when {@link #markIfAbsent} claims an empty
    // slot (first-seen-wins already dedups). Capacity mirrors the table's (grown in lockstep; the table
    // grows at 3/4 load so the list never overflows first). reset() just zeroes {@code size}.
    private long[] editList = new long[INITIAL_CAPACITY];

    // Inclusive axis-aligned bounding box of every edited cell currently folded — the cheap reject the
    // per-cell {@link #kindAt(int, int, int)} read uses BEFORE hashing, and the extent the cuboid edit-shrink
    // and the nibble trust gate ({@code MovementContext.editsDisjointFromColumn}) scan. A search's edits
    // cluster in a tiny region (a pillar is one column; a dug step is a few cells), yet each expanded node
    // reads ~100 cells spread around it, almost all far from any edit. Six int compares against this box
    // short-circuit those far reads to NONE for the cost of a hash + probe each — the bulk of the per-node
    // descriptor cost on an edit-heavy search (it was ~25% of the TOWER profile).
    //
    // NOT STORED: it is DERIVED on read as the union of the PLACE-only box below and the NON-place box
    // (breaks + door-sets), {@code min(pMin, nMin)} / {@code max(pMax, nMax)} per axis. The fold used to
    // grow a stored all-edits box beside the place box, which charged every placed cell a second BlockPos
    // decode and six more compares (18.4 place cells per FLOOD pop); the union costs the READER six
    // min/max per box read instead, and the box is read a handful of times per pop at most. Min/max folds
    // are associative and idempotent, so the union over the two disjoint kind classes equals the fold over
    // every cell — pinned by {@code PathEditsBoxTest}. Empty (min>max) when nothing is folded, so the
    // {@code pendingCells==0} guard already rejects everything before the box is consulted.

    /** Whether any PLACE has been folded in since {@link #reset} (shadowed-by-a-break included —
     *  conservative). The {@code hasPlaces ⇒ size != 0} invariant holds (folding a place always claims
     *  or meets a claimed slot), so clearing inside reset()'s {@code size != 0} guard is sound and the
     *  no-edit fast path stays store-free. Read by {@code MovementContext.headroomProves}'s SELF-EDIT
     *  COHERENCE gate: the resident HEADROOM/flag prefilter cannot see path edits, and while breaks fail
     *  SAFE through it (flags read them solid → the prefilter fails → the per-cell edit-aware fallback
     *  runs), a PLACE over open terrain is wrong-ADMITTED (flags read air → the prefilter proves → the
     *  per-cell reads are skipped and the path's own plank is invisible — the scaffold-treadmill
     *  walk-through-own-plank find, 2026-07-30). */
    private boolean hasPlaces;
    // The PLACE-only bounding box (a subset of the all-edits box above) — the coherence gate's cheap
    // reject. A path's places cluster tightly (a bridge is one row, a descent ladder two columns), while
    // clearance columns are probed all over the search frontier: six compares here keep the HEADROOM
    // prefilter alive for every column that cannot possibly touch a placed cell. Measured motivation: the
    // wholesale any-places gate cost FLOOD +8.8% / BRIDGE +17.6% / SPIRAL +8.2% (paired A/B 2026-07-30);
    // the box-scoped gate confines the slow path to columns actually adjacent to the scaffold.
    private int pMinX = Integer.MAX_VALUE, pMinY = Integer.MAX_VALUE, pMinZ = Integer.MAX_VALUE;
    private int pMaxX = Integer.MIN_VALUE, pMaxY = Integer.MIN_VALUE, pMaxZ = Integer.MIN_VALUE;
    // The NON-place bounding box (breaks + door-sets) — the other half of the derived all-edits box above.
    // Never exposed on its own: a consumer that needs "any edit" reads the union, one that needs "any
    // place" reads the place box.
    private int nMinX = Integer.MAX_VALUE, nMinY = Integer.MAX_VALUE, nMinZ = Integer.MAX_VALUE;
    private int nMaxX = Integer.MIN_VALUE, nMaxY = Integer.MIN_VALUE, nMaxZ = Integer.MIN_VALUE;

    // ---- Deferred indexing (the per-pop rebuild is now O(cells) box arithmetic, not O(cells) hashing) ---
    // With the edit overlay (EditOverlay / NavGridView.overlayWrite) serving the movements' reads, the hash
    // table below is consulted by only two consumers per pop -- the cuboid view's edit shrink and the
    // per-read fallback -- and on most pops by neither. So add()/addSnapshot() no longer hash: they append
    // the step to a pending list and maintain the two bounding boxes (which headroomProves /
    // editsDisjointFromColumn / the extractor read every pop), and the table + dense list are materialised
    // by ensureIndexed() on the first kindAt / editAt / editCount of the pop -- replaying the pending steps
    // in the SAME order with the SAME first-seen-wins fold, so an indexed diff is byte-identical to the
    // eagerly-built one. Measured motivation: markIfAbsent was 12.8% of a FLOOD pop with ~18 cells/pop.
    // The pending list is ALSO the overlay's walk record ({@link #pendingCount}/{@link #pendingStep}):
    // EditOverlay.apply replays it root→current (highest index first), so the search records each
    // edit-bearing step exactly once per pop instead of into two parallel arrays.
    private StepEdits[] pendingSteps = new StepEdits[64];
    private int pendingCount;
    private EditSnapshot pendingSnapshot;
    private int pendingCells;     // total cells across the pending steps (duplicates included); 0 == empty
    private boolean indexed = true;
    /** A/B switch: {@code true} defers the hash fold to the first consumer of the pop (the design above);
     *  {@code false} folds eagerly in {@link #add}/{@link #addSnapshot} as before. Byte-identical either way. */
    public static boolean LAZY_INDEX = true;

    /** Clear for a fresh node expansion (keeps the table's capacity for reuse). */
    public void reset() {
        if (size != 0) {
            Arrays.fill(kinds, (byte) NONE);
            size = 0;
        }
        if (pendingCells != 0) {
            hasPlaces = false;
            pMinX = pMinY = pMinZ = Integer.MAX_VALUE;
            pMaxX = pMaxY = pMaxZ = Integer.MIN_VALUE;
            nMinX = nMinY = nMinZ = Integer.MAX_VALUE;
            nMaxX = nMaxY = nMaxZ = Integer.MIN_VALUE;
            pendingCount = 0;
            pendingSnapshot = null;
            pendingCells = 0;
        }
        indexed = true;
    }

    /** True when no edits are recorded — the caller skips the diff lookup entirely (the common case). */
    public boolean isEmpty() {
        return pendingCells == 0;
    }

    /** Grow the NON-place box by one broken / door-set cell (one decode + six compares; idempotent). */
    private void growNonPlaceBox(long pos) {
        int cx = BlockPos.getX(pos), cy = BlockPos.getY(pos), cz = BlockPos.getZ(pos);
        if (cx < nMinX) nMinX = cx;
        if (cx > nMaxX) nMaxX = cx;
        if (cy < nMinY) nMinY = cy;
        if (cy > nMaxY) nMaxY = cy;
        if (cz < nMinZ) nMinZ = cz;
        if (cz > nMaxZ) nMaxZ = cz;
    }

    /** Materialise the hash table + dense list from the pending steps (first-seen-wins, pending order). */
    private void ensureIndexed() {
        if (indexed) return;
        for (int p = 0; p < pendingCount; p++) {
            StepEdits se = pendingSteps[p];
            for (int i = 0, n = se.placeCount(); i < n; i++) markIfAbsent(se.placeAt(i), (byte) PLACED);
            for (int i = 0, n = se.breakCount(); i < n; i++) markIfAbsent(se.breakAt(i), se.breakKindAt(i));
            for (int i = 0, n = se.doorSetCount(); i < n; i++)
                markIfAbsent(se.doorSetAt(i), (byte) (se.doorSetOpenAt(i) ? SET_OPEN : SET_CLOSED));
        }
        EditSnapshot sn = pendingSnapshot;
        if (sn != null) {
            for (int i = 0, n = sn.placeCount(); i < n; i++) markIfAbsent(sn.placeAt(i), (byte) PLACED);
            for (int i = 0, n = sn.breakCount(); i < n; i++) markIfAbsent(sn.breakAt(i), sn.breakKindAt(i));
            for (int i = 0, n = sn.doorSetCount(); i < n; i++)
                markIfAbsent(sn.doorSetAt(i), (byte) (sn.doorSetOpenAt(i) ? SET_OPEN : SET_CLOSED));
        }
        indexed = true;
    }

    /** Grow the PLACE-only box by one placed cell (called by the two place folds; packed BlockPos). */
    private void growPlaceBox(long pos) {
        hasPlaces = true;
        int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
        if (x < pMinX) pMinX = x;
        if (y < pMinY) pMinY = y;
        if (z < pMinZ) pMinZ = z;
        if (x > pMaxX) pMaxX = x;
        if (y > pMaxY) pMaxY = y;
        if (z > pMaxZ) pMaxZ = z;
    }

    /**
     * Whether the vertical clearance column {@code (x, yLo..yHi, z)} could touch any PLACED cell of the
     * current diff — the SELF-EDIT COHERENCE gate's box test (see {@link #hasPlaces}): {@code false} lets
     * the caller trust the resident flag prefilter; {@code true} sends it to the per-cell edit-aware
     * reads. Conservative by construction (a box hit is not necessarily a cell hit — the per-cell reads
     * resolve exactly); the common place-free search exits on the first predicted-false test.
     */
    public boolean placesIntersectColumn(int x, int yLo, int yHi, int z) {
        return hasPlaces
                && x >= pMinX && x <= pMaxX
                && z >= pMinZ && z <= pMaxZ
                && yHi >= pMinY && yLo <= pMaxY;
    }

    // Inclusive bounding box of every edited cell — exposed so a consumer can scan only the box ∩ edits
    // intersection instead of its own (possibly huge) volume (the cuboid edit-shrink, MACRO-IMPLEMENTATION
    // §5: "check the handful of current-path edits against the one box"). Meaningful only when !isEmpty().
    // Derived per read as the union of the place box and the non-place box (see the field note above).
    public int editMinX() { return Math.min(pMinX, nMinX); }
    public int editMinY() { return Math.min(pMinY, nMinY); }
    public int editMinZ() { return Math.min(pMinZ, nMinZ); }
    public int editMaxX() { return Math.max(pMaxX, nMaxX); }
    public int editMaxY() { return Math.max(pMaxY, nMaxY); }
    public int editMaxZ() { return Math.max(pMaxZ, nMaxZ); }

    /** Number of edit-bearing steps folded since {@link #reset} (walk order, current → root) — the record
     *  {@link EditOverlay#apply} replays; excludes any {@linkplain #addSnapshot splice baseline}. */
    int pendingCount() { return pendingCount; }

    /** The {@code i}-th folded step, {@code 0 <= i < pendingCount()}, in walk order (0 = nearest the node). */
    StepEdits pendingStep(int i) { return pendingSteps[i]; }

    /** Number of edited cells — the bound for {@link #editAt} iteration. */
    public int editCount() { ensureIndexed(); return size; }

    /**
     * The {@code i}-th edited cell (packed {@code BlockPos.asLong}), in insertion order, {@code 0 <= i <
     * editCount()}. Every listed cell has a non-{@link #NONE} kind (the list is fed only when a cell is
     * first claimed), so an "is any edit inside this box" consumer needs no per-entry {@link #kindAt} call.
     */
    public long editAt(int i) { ensureIndexed(); return editList[i]; }

    /** Fold one edge's edits in (first-seen-wins; call while walking node → start). */
    public void add(StepEdits se) {
        if (se == null) return;
        int np = se.placeCount(), nb = se.breakCount(), nd = se.doorSetCount();
        int cells = np + nb + nd;
        if (cells == 0) return; // a clutch-only edge folds no geometry (ClutchModel §Landing)
        if (pendingCount == pendingSteps.length) pendingSteps = Arrays.copyOf(pendingSteps, pendingCount << 1);
        pendingSteps[pendingCount++] = se;
        pendingCells += cells;
        if (!LAZY_INDEX) { foldStep(se); return; }
        indexed = false;
        for (int i = 0; i < np; i++) growPlaceBox(se.placeAt(i));
        for (int i = 0; i < nb; i++) growNonPlaceBox(se.breakAt(i));
        for (int i = 0; i < nd; i++) growNonPlaceBox(se.doorSetAt(i));
    }

    /** The eager fold of one step (first-seen-wins; markIfAbsent grows the non-place box on a claim). */
    private void foldStep(StepEdits se) {
        for (int i = 0, n = se.placeCount(); i < n; i++) {
            growPlaceBox(se.placeAt(i));
            markIfAbsent(se.placeAt(i), (byte) PLACED);
        }
        for (int i = 0, n = se.breakCount(); i < n; i++) markIfAbsent(se.breakAt(i), se.breakKindAt(i));
        for (int i = 0, n = se.doorSetCount(); i < n; i++)
            markIfAbsent(se.doorSetAt(i), (byte) (se.doorSetOpenAt(i) ? SET_OPEN : SET_CLOSED));
    }

    /**
     * Fold a splice {@linkplain EditSnapshot baseline} in — the edits an EARLIER, still-executing plan
     * will have applied by the time the bot stands here (the splice primitive's seed,
     * DESIGN-background-pathfinding.md §7). Call AFTER the {@code cameFrom}-chain {@link #add} walk:
     * first-seen-wins then makes the in-search path's own edits correctly shadow the baseline (the
     * baseline is the oldest history), the exact mirror of latest-edit-wins along one path.
     */
    public void addSnapshot(EditSnapshot s) {
        if (s == null) return;
        int np = s.placeCount(), nb = s.breakCount(), nd = s.doorSetCount();
        int cells = np + nb + nd;
        if (cells == 0) return;
        pendingSnapshot = s;
        pendingCells += cells;
        if (!LAZY_INDEX) {
            for (int i = 0; i < np; i++) { growPlaceBox(s.placeAt(i)); markIfAbsent(s.placeAt(i), (byte) PLACED); }
            for (int i = 0; i < nb; i++) markIfAbsent(s.breakAt(i), s.breakKindAt(i));
            for (int i = 0; i < nd; i++) markIfAbsent(s.doorSetAt(i), (byte) (s.doorSetOpenAt(i) ? SET_OPEN : SET_CLOSED));
            return;
        }
        indexed = false;
        for (int i = 0; i < np; i++) growPlaceBox(s.placeAt(i));
        for (int i = 0; i < nb; i++) growNonPlaceBox(s.breakAt(i));
        for (int i = 0; i < nd; i++) growNonPlaceBox(s.doorSetAt(i));
    }

    /**
     * The planned edit kind at cell {@code (x,y,z)}, or {@link #NONE} — the read-once form the movement
     * layer uses. Rejects cells outside the edits' {@linkplain #editMinX bounding box} with six int compares
     * (against the derived union box) before paying the hash + probe of {@link #kindAt(long)}; since a
     * search's edits cluster tightly while a node's reads fan out around it, most reads reject here.
     * Equivalent to {@code kindAt(BlockPos.asLong(x,y,z))} for in-box cells, and to {@link #NONE} (the same
     * answer) for out-of-box ones.
     */
    public int kindAt(int x, int y, int z) {
        if (pendingCells == 0) return NONE;
        if (!boxContains(x, y, z)) return NONE;
        return kindAt(BlockPos.asLong(x, y, z));
    }

    /**
     * Whether cell {@code (x,y,z)} lies inside the edits' {@linkplain #editMinX bounding box} — the exact
     * six-compare test {@link #kindAt(int, int, int)} performs before paying its hash + probe, exposed so
     * {@link ReadCensus} can decompose a read's edit-layer cost into "empty / bbox-rejected / probed"
     * without re-running the probe (which would change what it measures). Undefined-but-harmless when the
     * diff is empty: the box is inverted, so every cell reports outside.
     */
    public boolean boxContains(int x, int y, int z) {
        return x >= Math.min(pMinX, nMinX) && x <= Math.max(pMaxX, nMaxX)
                && y >= Math.min(pMinY, nMinY) && y <= Math.max(pMaxY, nMaxY)
                && z >= Math.min(pMinZ, nMinZ) && z <= Math.max(pMaxZ, nMaxZ);
    }

    /** The planned edit kind at a packed-{@code BlockPos.asLong} cell, or {@link #NONE}. */
    public int kindAt(long pos) {
        if (pendingCells == 0) return NONE;
        ensureIndexed();
        int slot = slotFor(pos);
        for (;;) {
            byte k = kinds[slot];
            if (k == NONE) return NONE;       // empty slot → not present
            if (keys[slot] == pos) return k;
            slot = (slot + 1) & mask;
        }
    }

    /** Record {@code kind} at {@code pos}, first-seen-wins (no-op if the cell already has any kind). */
    private void markIfAbsent(long pos, byte kind) {
        int slot = slotFor(pos);
        for (;;) {
            byte k = kinds[slot];
            if (k == NONE) {                  // empty → claim it
                keys[slot] = pos;
                kinds[slot] = kind;
                editList[size] = pos;         // dense iteration list — first claim only, so no duplicates
                // Box upkeep for the EAGER arm (the place box is grown by the caller for every place; a
                // claimed non-place cell grows the non-place box here). On the lazy arm ensureIndexed
                // replays cells add()/addSnapshot() already boxed, so this is idempotent there.
                if (kind != PLACED) growNonPlaceBox(pos);
                if (++size >= growAt) grow();
                return;
            }
            if (keys[slot] == pos) return;    // already set — first kind wins
            slot = (slot + 1) & mask;
        }
    }

    private int slotFor(long pos) {
        // Murmur3 64-bit finalizer — spreads BlockPos-packed longs (whose low bits are y, then z) across
        // the table so clustered cells in one section don't pile into one probe chain.
        long h = pos;
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return (int) h & mask;
    }

    private void grow() {
        long[] oldKeys = keys;
        byte[] oldKinds = kinds;
        int cap = oldKeys.length << 1;
        keys = new long[cap];
        kinds = new byte[cap];
        editList = Arrays.copyOf(editList, cap); // lockstep with the table so the append never overflows
        mask = cap - 1;
        growAt = cap * 3 / 4;
        for (int i = 0; i < oldKinds.length; i++) {
            byte k = oldKinds[i];
            if (k == NONE) continue;
            long pos = oldKeys[i];
            int slot = slotFor(pos);
            while (kinds[slot] != NONE) slot = (slot + 1) & mask;
            keys[slot] = pos;
            kinds[slot] = k;
        }
    }
}
