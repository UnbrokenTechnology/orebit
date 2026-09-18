package com.orebit.mod.worldmodel.pathing;

import java.util.concurrent.ConcurrentHashMap;

import com.orebit.mod.platform.LevelBounds;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Read view over the world model for one level — the seam the pathfinder sits on. It serves three reads:
 *
 * <ul>
 *   <li><b>Built gate:</b> {@link #built} — whether a cell's chunk/section nav data is currently built.
 *       The cheap "is it loaded enough to trust" prefilter that keeps the search inside the loaded radius
 *       (replaces the old {@code classAt != null}; the 4-value class it returned was dead).
 *   <li><b>Neighbour flags:</b> {@link #flagsAt} — the precomputed {@link NavFlags} bitmask (headroom,
 *       gravity edit-hazard, walk-through hazard, through-slow, fluid-neighbour) from the high 6 bits of
 *       the resident grid — all six allocated. ({@code HAS_FLUID_NEIGHBOR} is the flood-prediction
 *       funnel's tier-0 prefilter — DESIGN-fluid-flow-prediction.md §4/§5; see {@link NavFlags}.)
 *   <li><b>Fine geometry:</b> {@link #descriptorAt} — the full {@link NavBlock} geometry for a cell. The
 *       grid stores the resolved navtype per cell (the low 10 bits of the same packed {@code short} — see
 *       {@link TraversalGrid}), so this is a flat masked array read plus one descriptor-table index — no
 *       live {@code getBlockState} palette walk, no navtype-map lookup. (Favour-cpu-over-ram: the
 *       movement layer reads geometry constantly during A*, so the navtype is kept resident rather than
 *       re-derived.) Cells <i>outside</i> the built grid fall back to a live read so a probe just past the
 *       loaded radius still returns real geometry.
 * </ul>
 *
 * <p>The nav grid is stored per-16³ {@link NavSection} (one array per chunk), but a path spans
 * sections and chunks, so a lookup finds the right chunk's section array, the section within it, and the
 * cell within that. Bound to a level and its min-Y (read once), so a lookup is a couple of shifts plus a
 * map get. {@link #built} returns {@code false} where that chunk's nav data isn't built (unloaded radius
 * / out of vertical bounds) — the pathfinder treats that as unknown.
 *
 * <p><b>Freshness:</b> because both reads come from the stored grid (not the live world), runtime block
 * edits — including the bot's own break/place — are reflected via the {@code LevelChunk.setBlockState}
 * mixin ({@link com.orebit.mod.platform.BlockChangeEvents} → {@link NavGridUpdater}), which patches the
 * affected cell of every tracked section as it changes. So a replan reads current terrain with no
 * per-replan rebuild (the old {@code refreshNavData} shim is retired).
 */
public final class NavGridView {

    /**
     * Sentinel returned by {@link #packedAt} for a cell whose chunk/section nav data isn't built — the
     * built gate folded into the packed value (a real slot is 0..65535, so {@code -1} can't collide). A
     * caller treats it exactly as {@code !built}: skip the cell (never derive flags/navtype from it, and
     * never path into it). This keeps the gate that {@link #descriptorAt}'s live-{@code getBlockState}
     * fallback rests on without paying a second section resolve.
     */
    public static final int UNBUILT = -1;

    private final ServerLevel level;
    private final int minY;
    // Reused for the on-demand geometry reads; safe because a view is used single-threaded per pathfind.
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

    // The per-level chunk store, resolved once (a pathfind never spans a level), so a per-cell read skips
    // the BY_LEVEL.get(level) hop. {@code null} until the level has any nav data — then built() is always
    // false (no ground to plan over), which is the correct answer.
    private final ConcurrentHashMap<Long, NavSection[]> chunks;
    // Last-chunk cache: a node's ~100 cell reads cluster in one or two chunks, so caching the resolved
    // section array by chunk key turns those ~100 ConcurrentHashMap lookups into ~100 plain array reads.
    // Safe because the view is single-threaded per pathfind and the store doesn't mutate mid-search (all on
    // the tick thread). This single slot only catches CONSECUTIVE same-chunk reads, though — a flood that
    // weaves across chunk boundaries thousands of times missed it every crossing, and {@code chunks.get}
    // takes {@code Object}, so each miss BOXED the primitive long key onto the heap (the same boxing the
    // custom open-addressed maps elsewhere were built to avoid — docs/Optimizations/04_custom_hash_map.md).
    //
    // NEVER-NULL ROWS (the read-path branch diet): the cached sections row and read-array row are never
    // null. An unbuilt chunk is represented by the EMPTY sentinels (CC_UNBUILT / EMPTY_ROW / EMPTY_DEPTHS,
    // all length 0), so a per-read section lookup is ONE unsigned range compare against the row length
    // (which also folds the sectionIndex < 0 test) plus the per-section null test — the "row == null" and
    // "sectionIndex < 0" branches that used to sit on every read are gone. The sentinels are shared and
    // read-only: overlayWrite only ever writes into the row of a BUILT chunk (it returns UNBUILT on a
    // zero-length sections row first), and clearOverlays visits only rows that received an overlay.
    private long cacheChunkKey = Long.MIN_VALUE; // sentinel: nothing cached yet
    private NavSection[] cacheSections = CC_UNBUILT; // sections for cacheChunkKey (CC_UNBUILT = that chunk isn't built)
    private int cacheSlot = -1;                  // ccKeys/ccVals slot of the cached chunk (-1 = saturation fallback)
    private short[][] cacheArrays = EMPTY_ROW;   // the cached chunk's per-section READ arrays (see ccArrays)
    private byte[][] cacheDepths = EMPTY_DEPTHS; // the cached chunk's per-section live DEPTH arrays (see ccDepths)

    // PREVIOUS-chunk quad (the refill miss path's first stop): the single slot above hits on consecutive
    // same-chunk reads, but a pop whose prism straddles a chunk seam alternates A,B,A,B between two chunks
    // — every alternation used to be a full refill (murmur hash + probe + the row stores; refill was 8.0%
    // SELF on the OPEN scenario, whose (8,8)→(50,50) walk hugs seams). Holding the chunk the slot LAST
    // pointed at turns a return to it into one key compare plus a swap of the two quads — no hash, no
    // probe. Consulted only on the miss path, so the hit path keeps its single key compare (no new per-read
    // branch). The quads hold the ccArrays / ccDepths ROW objects, which overlayWrite and clearOverlays
    // mutate in place, so a re-selected previous chunk sees every overlay installed or cleared meanwhile.
    private long prevChunkKey = Long.MIN_VALUE;
    private NavSection[] prevSections = CC_UNBUILT;
    private int prevSlot = -1;
    private short[][] prevArrays = EMPTY_ROW;
    private byte[][] prevDepths = EMPTY_DEPTHS;

    // Behind the single slot: a per-search open-addressed long→sections cache, so a chunk key is boxed at
    // most ONCE per distinct chunk (its cold miss) and every later crossing back to it is a primitive array
    // read — no boxing, no ConcurrentHashMap.get. Sized well above the distinct-chunk count any search
    // within MAX_EXPANSIONS touches (a 10k-node flood spans ~tens of chunks), so it never fills; the view is
    // per-pathfind, so it starts empty with no clearing. (When a time-based budget raises the node ceiling,
    // grow CC_CAP or make it resize.)
    private static final int CC_CAP = 512;
    private static final int CC_MASK = CC_CAP - 1;
    private static final NavSection[] CC_UNBUILT = new NavSection[0]; // negative-cache sentinel: chunk not built
    /** The read-array row of an unbuilt chunk: a shared zero-length row, so every section index is out of range. */
    private static final short[][] EMPTY_ROW = new short[0][];
    /** The depth-array row of an unbuilt chunk (see {@link #ccDepths}). */
    private static final byte[][] EMPTY_DEPTHS = new byte[0][];
    private final long[] ccKeys = new long[CC_CAP];
    private final NavSection[][] ccVals = new NavSection[CC_CAP][]; // null slot = cold (never looked up)
    // Per cached chunk, the per-section READ array the fine reads index (slotAt): the section's live packed
    // short[] (TraversalGrid.raw()) -- or, once the search has written an edit into that section, its
    // private overlay copy. Built once per distinct chunk in lookupSlot's cold path (null entry = unbuilt
    // section; null slot = unbuilt chunk), so a read is "chunk slot -> section array -> cell" with no
    // NavSection/TraversalGrid indirection and NO overlay test at all: attaching an overlay swaps the array
    // pointer, and clearOverlays swaps the live one back.
    private final short[][][] ccArrays = new short[CC_CAP][][];
    // Per cached chunk, the per-section LIVE depth arrays (TraversalGrid.depthRaw()) the nibble reads index
    // (floorGapAt / runUpAt / depthRawAt) — the depth-side twin of ccArrays, so a nibble read is the same
    // "chunk row -> section array -> cell" shape as a packed read instead of the NavSection -> TraversalGrid
    // -> byte[] indirection through cacheSections (two dependent loads fewer per read). Depth is never
    // overlaid (overlayWrite touches the packed array only), so the row always holds the live arrays.
    // A/B-armed by DEPTH_VIA_CACHE: when off, the row is not allocated or filled and the nibble reads take
    // the historical cacheSections path — that arm exists because the row costs ~2 KB of zeroed refs per
    // view (the per-search-setup trap the SHORT scenario guards).
    private final byte[][][] ccDepths;

    /**
     * A/B arm for {@link #ccDepths}: {@code true} = the nibble reads ({@link #floorGapAt}, {@link #runUpAt},
     * {@link #depthRawAt}) resolve through the per-chunk depth rows; {@code false} = the historical
     * {@link #sectionAt} indirection. Results are identical either way (depth is never overlaid); only the
     * read shape and the per-view row allocation differ. Plain static so the benchmark can pin it per JVM
     * ({@code -Pdepthcache=}); read on the nibble read path and in the chunk-cache cold path only.
     */
    public static boolean DEPTH_VIA_CACHE = true;

    // ---- Per-search EDIT OVERLAY (the read side of the pathfinder's PathEdits diff) --------------------
    // The block-A* prices each node against the world AS THE PATH WILL HAVE EDITED IT (placed pillar blocks,
    // dug cells, toggled doors). Historically every fine read layered that diff itself -- a PathEdits.kindAt
    // hash probe per descriptor read, ~290 per pop, on top of the section resolve. Instead the search now
    // WRITES each pop's diff into private copies of the touched sections' packed arrays (overlayWrite) and
    // undoes the writes before the next pop (the caller keeps the undo record from lastOverlayArray/
    // lastOverlayIndex). The copy is installed as that section's READ array in ccArrays, so
    // packedAt/flagsAt/descriptorAt are the same two dependent loads whether or not a section carries an
    // overlay -- the overlay costs the read path nothing. Per-search and per-view: the live NavSection is
    // never touched (planner-pool threads share it), the copies come from a per-thread pool, and
    // clearOverlays() restores the live arrays and returns the copies at search end. Only the navtype bits
    // are ever rewritten -- flags stay the live, unpatched ones, exactly as the per-read fold left them.
    // The bulk seams (sectionRawAt, depthRawAt, runUpAt, floorGapAt, built, livePackedAt) deliberately keep
    // reading the LIVE grid through cacheSections: their consumers (the cuboid extractor, the depth nibble)
    // reconcile edits their own way, so layering here would change what they see.
    private short[][][] ccOverlay;               // parallel to ccVals: which sections hold a copy; allocated on the first write
    private short[] lastOverlayArr;              // the overlay array + index the last overlayWrite touched
    private int lastOverlayIdx;
    /** {@link #overlayWrite} result: the cell's chunk fell off the per-search chunk cache (saturation), so
     *  no overlay can be attached -- the caller must fall back to per-read layering for this pop. */
    public static final int OVERLAY_UNSUPPORTED = -2;
    private static final int SECTION_CELLS = 4096;
    private static final ThreadLocal<java.util.ArrayDeque<short[]>> OVERLAY_POOL =
            ThreadLocal.withInitial(java.util.ArrayDeque::new);

    public NavGridView(ServerLevel level) {
        // Flush barrier (PERF-DESIGN-navgrid-edit-batching.md §4.4): every sync block search constructs
        // its view here, so draining the level's deferred block-edit queue first is what preserves the
        // read-your-writes contract the Freshness note above promises — including the bot's own
        // break/place edits fired earlier this tick. One static int test when clean, against a per-search
        // setup bill of 6k–40k ns. The synthetic/test ctor below and background() deliberately do NOT
        // flush: no live level to drain (and the JMH benchmarks must stay off this path).
        NavGridUpdater.flush(level);
        this.level = level;
        this.minY = LevelBounds.minY(level);
        this.chunks = NavStore.chunksOf(level);
        this.ccDepths = DEPTH_VIA_CACHE ? new byte[CC_CAP][][] : null;
    }

    /**
     * Planner-thread seam (DESIGN-background-pathfinding.md §4.2): a view over {@code level}'s LIVE nav
     * store, but with {@link #descriptorAt}'s live-{@code getBlockState} fallback DISABLED — vanilla chunk
     * access is not thread-safe, so a background search must never dereference the level. Out-of-built
     * descriptor probes report AIR instead (passable-but-not-standable), the exact contract the synthetic
     * views already prove out: the gated reads ({@code packedAt}/{@code built}) already wall the search
     * into built nav data, so the delta is only the rare ungated probe just past the loaded radius — and
     * its error direction is "plan less at the frontier", never "plan through phantom terrain".
     */
    public static NavGridView background(ServerLevel level) {
        return new NavGridView(LevelBounds.minY(level), NavStore.chunksOf(level));
    }

    /**
     * Test / benchmark seam: a view over a synthetic, already-built section map with <b>no live level</b>.
     * Lets a headless JMH benchmark or determinism test (PRD §11) drive the pathfinder over a hand-built
     * grid without standing up a {@link ServerLevel}. Because {@code level} is {@code null}, {@link
     * #descriptorAt}'s live-{@code getBlockState} fallback never fires (out-of-built probes report AIR) —
     * the caller keeps every cell the search can probe inside the built map (which is the realistic case
     * anyway: the pathfinder only plans over loaded terrain). Also the {@link #background} planner-thread
     * seam's backing ctor. Package-private so it isn't part of the public runtime surface.
     */
    NavGridView(int minY, ConcurrentHashMap<Long, NavSection[]> chunks) {
        this.level = null;
        this.minY = minY;
        this.chunks = chunks;
        this.ccDepths = DEPTH_VIA_CACHE ? new byte[CC_CAP][][] : null;
    }

    /**
     * Public seam for the HPA* leaf-cost computer (PRD §6.3–6.5; HPA-IMPLEMENTATION.md §1, §5): a view
     * over a synthetic, already-built section map with <b>no live level</b>, built by
     * {@link com.orebit.mod.worldmodel.hpa.LeafCostComputer} so a bounded one-section block-A* mini-pathfind
     * can run without standing up a {@link ServerLevel}. Delegates to the package-private test/benchmark
     * ctor — the same no-live-level contract applies: because {@code level} is {@code null},
     * {@link #descriptorAt}'s live-{@code getBlockState} fallback must never fire, so the caller keeps every
     * cell the search can probe inside the supplied built map.
     */
    public static NavGridView overSections(int minY, ConcurrentHashMap<Long, NavSection[]> chunks) {
        return new NavGridView(minY, chunks);
    }

    /**
     * Whether world cell {@code (x,y,z)} has built nav data — {@code false} if that chunk's nav data
     * isn't currently built (unloaded radius) or {@code y} is out of the level's vertical range. The
     * cheap gate the pathfinder uses to stay inside the loaded radius.
     */
    public boolean built(int x, int y, int z) {
        return sectionAt(x, y, z) != null;
    }

    /**
     * The whole packed slot at world cell {@code (x,y,z)} through this search's edit overlay -- the value
     * every fine read ({@link #packedAt}, {@link #flagsAt}, {@link #descriptorAt}) is built on -- or
     * {@link #UNBUILT}. One chunk-key compare, then two dependent loads ({@link #ccArrays} row -> section
     * array -> cell). Whether the section's array is the live grid or this search's overlay copy is decided
     * when the array pointer is installed, never here: there is no overlay field load and no overlay branch.
     *
     * <p>Three tests on the read path, none of them data-dependent on the cell's contents: the chunk-key
     * compare, ONE unsigned range compare of the section index against the row length (the row is never
     * null — an unbuilt chunk's row is the zero-length {@link #EMPTY_ROW}, and the unsigned compare folds
     * the below-{@code minY} case, whose index is negative, into the same out-of-range branch), and the
     * per-section null test (an unbuilt section inside a built chunk — {@code ChunkNavBuilder} leaves it
     * null). The section index is derived after the refill so the JIT keeps the key compare first.
     */
    private int slotAt(int x, int y, int z) {
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        if (chunkKey != cacheChunkKey) refill(chunkKey);
        int sectionIndex = (y - minY) >> 4;
        short[][] arrs = cacheArrays;
        if (Integer.compareUnsigned(sectionIndex, arrs.length) >= 0) return UNBUILT;
        short[] a = arrs[sectionIndex];
        if (a == null) return UNBUILT;
        return a[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)] & 0xFFFF;
    }

    /**
     * The per-pop PRISM seam for {@code MovementContext.resolveNode}: the READ array (live grid, or this
     * search's overlay copy — exactly the array {@link #slotAt} indexes) of the section covering world cell
     * {@code (x,y,z)}, but only when the whole read prism of a node at that floor cell — the floor, feet and
     * head cells {@code (x, y..y+2, z)} plus the twelve ring cells {@code (x±1, y..y+1, z±1)} — lies inside
     * that ONE section: {@code 1 ≤ x&15 ≤ 14}, {@code 1 ≤ z&15 ≤ 14}, {@code y&15 ≤ 13}. Returns
     * {@code null} when the prism straddles a section or chunk boundary, or when the section is unbuilt;
     * the caller then falls back to fifteen {@link #packedAt} reads. On a hit the caller indexes the
     * fifteen cells at {@code idx + {0, ±1, ±16, ±15, ±17, 256, 257, 255, 272, 240, 512}} from the node's
     * own linear index, and each value equals {@code packedAt} of that cell during this pop: same chunk
     * resolve, same row, same array, same masking. (Two thirds of a flat walk's pops are interior; the
     * fifteen separate resolves each paid the key compare, the range compare and the row load.)
     *
     * <p>Relies on the level's {@code minY} being a multiple of 16 (a vanilla dimension invariant that the
     * cell index {@code y & 15} in every read here already assumes), so {@code y & 15 ≤ 13} guarantees
     * {@code y+2} maps to the same section index.
     */
    public short[] prismRowAt(int x, int y, int z) {
        // Interior test first, so a straddling prism never pays a refill for a row it will not use.
        if (Integer.compareUnsigned((x & 15) - 1, 14) >= 0
                || Integer.compareUnsigned((z & 15) - 1, 14) >= 0
                || (y & 15) > 13) {
            return null;
        }
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        if (chunkKey != cacheChunkKey) refill(chunkKey);
        int sectionIndex = (y - minY) >> 4;
        short[][] arrs = cacheArrays;
        if (Integer.compareUnsigned(sectionIndex, arrs.length) >= 0) return null;
        return arrs[sectionIndex];
    }

    /**
     * The precomputed {@link NavFlags} neighbour-property bitmask at world cell {@code (x,y,z)} (high 6
     * bits of the resident grid), or {@code 0} where that chunk's nav data isn't built — gate with
     * {@link #built} first if "unbuilt vs. genuinely flagless" matters.
     */
    public int flagsAt(int x, int y, int z) {
        int p = slotAt(x, y, z);
        return p == UNBUILT ? 0 : TraversalGrid.flagsOf(p);
    }

    /**
     * The whole packed grid slot at world cell {@code (x,y,z)} — flags <i>and</i> navtype in a single
     * section resolve — or {@link #UNBUILT} where that chunk's nav data isn't built. The read-once seam
     * for the movement prologue: instead of a {@link #built} gate plus a {@link #flagsAt} plus a {@link
     * #descriptorAt} (three section resolves of the same cell), the caller resolves the slot once here and
     * derives built-ness ({@code != UNBUILT}), the flags ({@link TraversalGrid#flagsOf}) and the navtype/
     * descriptor ({@link TraversalGrid#navtypeOf} → {@link NavBlock#descriptor}) from it. Unlike {@link
     * #descriptorAt} there is no live-block fallback (the {@code UNBUILT} sentinel <i>is</i> the gate), so
     * a probe past the loaded radius is reported as unbuilt rather than read live.
     */
    public int packedAt(int x, int y, int z) {
        return slotAt(x, y, z);
    }

    /**
     * The packed slot of world cell {@code (x,y,z)} from the LIVE grid, ignoring this search's edit overlay
     * (or {@link #UNBUILT}) -- for the consumers that reconcile path edits themselves and must therefore see
     * the same un-layered grid their bulk scans read: the cuboid extractor's seed navtype, and the overlay
     * apply's own base read for a toggled openable.
     */
    public int livePackedAt(int x, int y, int z) {
        NavSection section = sectionAt(x, y, z);
        return section == null ? UNBUILT : section.getPacked(x & 15, y & 15, z & 15);
    }

    /**
     * The packed {@link NavBlock} descriptor (full geometry: shape, faces, fluid, hardness, …) for
     * world cell {@code (x,y,z)}. For a built cell this is the resident navtype turned into its
     * descriptor — a flat array read, no live block lookup. This is the fine-movement seam — the
     * movement layer reads it to decide jump clearance, stair half-steps, parkour gaps, swim, etc.
     * (the neighbour flags are a prefilter; this descriptor is the precise per-cell geometry).
     * Outside the built grid it falls back to a live read so a probe just past the loaded radius still
     * returns real geometry.
     */
    public long descriptorAt(int x, int y, int z) {
        int p = slotAt(x, y, z);
        if (p != UNBUILT) {
            return NavBlock.descriptor((short) TraversalGrid.navtypeOf(p));
        }
        // Synthetic/bounded view (no live world — the HPA* leaf-cost mini-pathfind over a single section, or
        // a headless benchmark): there is no level to fall back to, so report AIR for any out-of-built probe.
        // A movement can read a cell just outside the bounded section WITHOUT a built()/packedAt() gate (e.g.
        // Ascend's place-footing collision check), and live-reading a null level NPEs the server tick. AIR is
        // the safe total answer: out-of-built cells are already !built/UNBUILT for the gated reads, and air is
        // passable-but-not-standable, so it keeps the search walled into the built region rather than crashing.
        if (level == null) {
            return NavBlock.descriptor(NavBlock.AIR);
        }
        BlockState state = level.getBlockState(cursor.set(x, y, z));
        return NavBlock.descriptorFor(state);
    }

    /**
     * The raw packed-grid backing array (one {@code short} per cell, {@link TraversalGrid#raw()}) of the
     * {@link NavSection} covering world cell {@code (x,y,z)}, or {@code null} if that section isn't built
     * (unloaded radius or {@code y} out of vertical range). This is the <b>bulk-scan seam</b> for the
     * cuboid extractor (the bulk uniformity primitive): a caller that walks a whole section-aligned sub-rectangle
     * resolves the section's array <i>once</i> here and then indexes it directly with the section-local
     * linear index {@code ((y&15)<<8) | ((z&15)<<4) | (x&15)} (see {@link TraversalGrid}), turning a
     * per-cell {@link #packedAt} (which re-resolves the section and re-derives the index every call) into a
     * single resolve plus a sequential {@code short[]} walk.
     *
     * <p>Resolution goes <b>through the same per-search {@link #lookupChunk} chunk cache</b> as every other
     * read (the single-slot {@code cacheChunkKey} fast path plus the open-addressed {@code ccKeys}/{@code
     * ccVals} behind it), so the long key is boxed at most once per distinct chunk and is never re-boxed on
     * a recrossing — the boxing-avoidance the caller must not bypass. A {@code null} return is the exact
     * analogue of {@link #packedAt} returning {@link #UNBUILT}: the caller treats the whole covered cell as
     * a hard wall (in the extractor, an unbuilt sub-rectangle makes the box non-uniform, so it never grows
     * across it).
     *
     * <p>Read a cell's navtype from the returned array with
     * {@code raw[idx] & TraversalGrid.NAVTYPE_MASK}; the array is the live resident grid (do not mutate it).
     */
    public short[] sectionRawAt(int x, int y, int z) {
        NavSection section = sectionAt(x, y, z);
        return section == null ? null : section.getTraversalGrid().raw();
    }

    /**
     * NIBBLE layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS} false): the E3 floorGap nibble at world cell
     * {@code (x,y,z)} ({@link TraversalGrid#floorGap}), or {@link TraversalGrid#DEPTH_UNKNOWN} where that
     * chunk's nav data isn't built. Resolution shares the same per-search chunk cache as {@link #packedAt}.
     * There are FOUR consumers ({@code Fall}, {@code WalkOff}, {@code Parkour}'s falling down-scan and
     * {@code Climb}'s standability guard — the Javadoc said two until 2026-09-17), and the
     * free-second-resolve argument covers only some: {@code Fall} reads the flags slot of the same cell
     * immediately before, so its call really is a cache-key compare plus an array index; {@code WalkOff}
     * reads the nibble as the FIRST touch of that cell in each direction — by design, since on flat ground
     * it alone ends the direction — and so pays a full resolve. Under the BITS layout the same consumers
     * read {@link #depthByteAt} instead.
     */
    public int floorGapAt(int x, int y, int z) {
        if (DEPTH_VIA_CACHE) {
            byte[] d = depthArrayAt(x, y, z);
            return d == null ? TraversalGrid.DEPTH_UNKNOWN
                    : d[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)] & 0xF;
        }
        NavSection section = sectionAt(x, y, z);
        return section == null ? TraversalGrid.DEPTH_UNKNOWN : section.getFloorGap(x & 15, y & 15, z & 15);
    }

    /**
     * The whole LIVE depth byte at world cell {@code (x,y,z)} as an unsigned {@code 0..255} int
     * ({@link TraversalGrid#depthByte}) — the BITS-layout read ({@link TraversalGrid#DEPTH_LAYOUT_BITS}).
     * Where that chunk's nav data isn't built it reports {@code 0xFF}, which the layout's UNKNOWN-pair test
     * ({@link TraversalGrid#depthUnknown}) answers "no claim" for, so a consumer needs no separate unbuilt
     * test. Same resolution shape as {@link #floorGapAt} on either {@link #DEPTH_VIA_CACHE} arm; the byte is
     * never overlaid by the per-search edit overlay, so every consumer keeps its edits trust gate.
     */
    public int depthByteAt(int x, int y, int z) {
        if (DEPTH_VIA_CACHE) {
            byte[] d = depthArrayAt(x, y, z);
            return d == null ? (TraversalGrid.DEPTH_UNKNOWN_BYTE & 0xFF)
                    : d[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)] & 0xFF;
        }
        NavSection section = sectionAt(x, y, z);
        return section == null ? (TraversalGrid.DEPTH_UNKNOWN_BYTE & 0xFF)
                : section.getDepthByte(x & 15, y & 15, z & 15);
    }

    /**
     * BITS layout, gate 3: whether the LIVE depth byte at world cell {@code (x,y,z)} FORBIDS treating the
     * cell as interior water — {@code true} when the byte is UNKNOWN (no claim: unbuilt, unswept) OR its
     * {@link TraversalGrid#SHELL} bit is set. Only {@code false} on a KNOWN byte with SHELL clear, i.e. a
     * maintained swimmable-water cell whose six orthogonal neighbours were all swimmable water when the
     * grid was last written (chunk faces exact once {@code EdgeScatter} has reconciled them). Same resolution
     * as {@link #depthByteAt} on either {@link #DEPTH_VIA_CACHE} arm; never overlaid by the path's edits, so
     * the consumer keeps its edits-box trust gate ({@code MovementContext.sourceInterior}).
     */
    public boolean shellAt(int x, int y, int z) {
        int b = depthByteAt(x, y, z);
        return TraversalGrid.depthUnknown(b) || TraversalGrid.shell(b);
    }

    /** Test seam: the section map this view reads (package-private — the depth-identity oracle erases
     *  depth bytes on a built fixture through it). */
    ConcurrentHashMap<Long, NavSection[]> sectionMap() {
        return chunks;
    }

    /**
     * The LIVE depth array ({@link TraversalGrid#depthRaw()}) of the section covering {@code (x,y,z)}
     * through the per-chunk depth rows ({@link #ccDepths}), or {@code null} where unbuilt — the same
     * chunk-key compare + unsigned range compare + per-section null test as {@link #slotAt}, on the depth
     * row instead of the read-array row. {@link #DEPTH_VIA_CACHE} arm only (callers test it first).
     */
    private byte[] depthArrayAt(int x, int y, int z) {
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        if (chunkKey != cacheChunkKey) refill(chunkKey);
        int sectionIndex = (y - minY) >> 4;
        byte[][] deps = cacheDepths;
        if (Integer.compareUnsigned(sectionIndex, deps.length) >= 0) return null;
        return deps[sectionIndex];
    }

    /**
     * The E4 runUp nibble at world cell {@code (x,y,z)} ({@link TraversalGrid#runUp}), or
     * {@link TraversalGrid#DEPTH_UNKNOWN} where unbuilt — the cuboid extractor's stage-2 chain read.
     */
    public int runUpAt(int x, int y, int z) {
        if (DEPTH_VIA_CACHE) {
            byte[] d = depthArrayAt(x, y, z);
            return d == null ? TraversalGrid.DEPTH_UNKNOWN
                    : (d[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)] >>> 4) & 0xF;
        }
        NavSection section = sectionAt(x, y, z);
        return section == null ? TraversalGrid.DEPTH_UNKNOWN : section.getRunUp(x & 15, y & 15, z & 15);
    }

    /**
     * The raw depth backing array ({@link TraversalGrid#depthRaw()}) of the section covering world cell
     * {@code (x,y,z)}, or {@code null} if unbuilt — the bulk seam beside {@link #sectionRawAt} for the
     * cuboid extractor's column-mode run reads (same per-search chunk cache, same indexing).
     */
    public byte[] depthRawAt(int x, int y, int z) {
        if (DEPTH_VIA_CACHE) return depthArrayAt(x, y, z);
        NavSection section = sectionAt(x, y, z);
        return section == null ? null : section.getTraversalGrid().depthRaw();
    }

    /**
     * The {@link NavSection} covering world cell {@code (x,y,z)}, or {@code null} if it isn't built. Same
     * read shape as {@link #slotAt}: the sections row is never null (an unbuilt chunk's is the zero-length
     * {@link #CC_UNBUILT}), so one unsigned range compare covers below-{@code minY}, above-the-column and
     * unbuilt-chunk alike.
     */
    private NavSection sectionAt(int x, int y, int z) {
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        if (chunkKey != cacheChunkKey) refill(chunkKey);
        int sectionIndex = (y - minY) >> 4;
        NavSection[] sections = cacheSections;
        if (Integer.compareUnsigned(sectionIndex, sections.length) >= 0) return null;
        return sections[sectionIndex];
    }

    /**
     * Point the single-slot cache at {@code chunkKey}: sections, cache slot and that chunk's read/depth rows.
     * The miss path's first stop is the PREVIOUS quad: returning to the chunk the slot last held (the A,B,A,B
     * alternation of a seam-straddling prism) is one key compare and a swap of the two quads — the hash,
     * the probe and the store lookup run only for a chunk that is neither of the two most recent.
     */
    private void refill(long chunkKey) {
        long pk = prevChunkKey;
        NavSection[] ps = prevSections;
        int pslot = prevSlot;
        short[][] pa = prevArrays;
        byte[][] pd = prevDepths;
        prevChunkKey = cacheChunkKey;
        prevSections = cacheSections;
        prevSlot = cacheSlot;
        prevArrays = cacheArrays;
        prevDepths = cacheDepths;
        cacheChunkKey = chunkKey;
        if (chunkKey == pk) {
            cacheSections = ps;
            cacheSlot = pslot;
            cacheArrays = pa;
            cacheDepths = pd;
            return;
        }
        int slot = lookupSlot(chunkKey);
        cacheSlot = slot;
        if (slot >= 0) {
            cacheSections = ccVals[slot];
            cacheArrays = ccArrays[slot];
            if (DEPTH_VIA_CACHE) cacheDepths = ccDepths[slot];
        } else {
            // Cache saturated: direct lookup, and no read-array row (nor overlay) can be attached -- the fine
            // reads index rows built for this refill alone (an unbuilt chunk gets the empty sentinels).
            NavSection[] v = chunks == null ? null : chunks.get(chunkKey);
            cacheSections = v == null ? CC_UNBUILT : v;
            cacheArrays = v == null ? EMPTY_ROW : liveArrays(v);
            if (DEPTH_VIA_CACHE) cacheDepths = v == null ? EMPTY_DEPTHS : liveDepths(v);
        }
    }

    /** The per-section live read arrays of {@code sections} ({@code null} where a section is unbuilt). */
    private static short[][] liveArrays(NavSection[] sections) {
        short[][] arrs = new short[sections.length][];
        for (int i = 0; i < sections.length; i++) {
            NavSection s = sections[i];
            arrs[i] = s == null ? null : s.getTraversalGrid().raw();
        }
        return arrs;
    }

    /** The per-section live depth arrays of {@code sections} ({@code null} where a section is unbuilt). */
    private static byte[][] liveDepths(NavSection[] sections) {
        byte[][] deps = new byte[sections.length][];
        for (int i = 0; i < sections.length; i++) {
            NavSection s = sections[i];
            deps[i] = s == null ? null : s.getTraversalGrid().depthRaw();
        }
        return deps;
    }

    /**
     * Resolve a chunk's sections through the per-search cache and return its SLOT: a primitive-keyed
     * open-addressed lookup that boxes the long key (one {@code chunks.get}) only on a chunk's first touch,
     * then serves every later crossing back to it from {@link #ccKeys}/{@link #ccVals} with no allocation.
     * An unbuilt chunk is a real cached value, held as the zero-length {@link #CC_UNBUILT} sentinel (the
     * single slot and the read paths keep that sentinel as-is: a zero-length sections row makes every section
     * index out of range). Returns {@code -1} when the cache is saturated (the caller then degrades
     * to a direct, boxing store lookup and can attach no overlay).
     */
    private int lookupSlot(long key) {
        int slot = chunkSlot(key);
        // Bound the probe to the cache capacity. Normally a slot is found long before this (the cache is sized
        // well above the distinct-chunk count of a single bounded search). But a saturated cache -- a single
        // unbounded search touching > CC_CAP distinct chunks (a very long open-ground walk), or a view reused
        // across many searches -- would otherwise loop forever here: every slot is full and the key isn't
        // present. On saturation, fall back to a direct (boxing) store lookup: slow-but-correct, never a hang.
        // (Production builds a fresh view per pathfind and the HPA* corridor bound keeps a windowed search to a
        // handful of chunks, so this fallback should not fire on the live path.)
        for (int probes = 0; probes < CC_CAP; probes++) {
            NavSection[] v = ccVals[slot];
            if (v == null) { // cold slot: box once, resolve from the store, and cache (even a null result)
                NavSection[] sections = chunks == null ? null : chunks.get(key);
                ccKeys[slot] = key;
                ccVals[slot] = sections == null ? CC_UNBUILT : sections;
                // The read-array row, built once per distinct chunk per search (~sections.length refs); an
                // unbuilt chunk gets the shared zero-length row so the read path never tests for null.
                ccArrays[slot] = sections == null ? EMPTY_ROW : liveArrays(sections);
                if (DEPTH_VIA_CACHE) ccDepths[slot] = sections == null ? EMPTY_DEPTHS : liveDepths(sections);
                return slot;
            }
            if (ccKeys[slot] == key) return slot;
            slot = (slot + 1) & CC_MASK;
        }
        return -1;
    }

    // ---- Edit overlay writes (the pathfinder's per-pop apply / undo) -------------------------------------

    /**
     * Write {@code navtype} into this search's overlay copy of the section covering {@code (x,y,z)},
     * creating the copy (from the live packed array) on the section's first edit. Only the navtype bits
     * change; the slot's flag bits are kept. Returns the slot's PREVIOUS packed value ({@code 0..65535}) --
     * the caller's undo record, restored by writing it back through {@link #lastOverlayArray}/{@link
     * #lastOverlayIndex} -- or {@link #UNBUILT} if the cell has no built section (nothing to overlay) or
     * {@link #OVERLAY_UNSUPPORTED} if its chunk fell off the per-search cache. A negative result means the
     * caller must serve this pop's reads through per-read layering instead.
     */
    public int overlayWrite(int x, int y, int z, int navtype) {
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        if (chunkKey != cacheChunkKey) refill(chunkKey);
        int sectionIndex = (y - minY) >> 4;
        NavSection[] sections = cacheSections; // never null: CC_UNBUILT (length 0) for an unbuilt chunk
        if (Integer.compareUnsigned(sectionIndex, sections.length) >= 0 || sections[sectionIndex] == null) return UNBUILT;
        int slot = cacheSlot;
        if (slot < 0) return OVERLAY_UNSUPPORTED;
        if (ccOverlay == null) ccOverlay = new short[CC_CAP][][];
        short[][] overlays = ccOverlay[slot];
        if (overlays == null) {
            overlays = new short[sections.length][];
            ccOverlay[slot] = overlays;
        }
        short[] o = overlays[sectionIndex];
        if (o == null) {
            java.util.ArrayDeque<short[]> pool = OVERLAY_POOL.get();
            o = pool.isEmpty() ? new short[SECTION_CELLS] : pool.pop();
            System.arraycopy(sections[sectionIndex].getTraversalGrid().raw(), 0, o, 0, SECTION_CELLS);
            overlays[sectionIndex] = o;
            ccArrays[slot][sectionIndex] = o; // install as the section's READ array (cacheArrays IS this row)
        }
        int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int prev = o[idx] & 0xFFFF;
        o[idx] = (short) ((prev & ~TraversalGrid.NAVTYPE_MASK) | (navtype & TraversalGrid.NAVTYPE_MASK));
        lastOverlayArr = o;
        lastOverlayIdx = idx;
        return prev;
    }

    /**
     * The level's minimum build Y this view was constructed with -- the section-index origin
     * ({@code sectionIndex = (y - minY) >> 4}) every cell resolve here uses, exposed so the edit overlay's
     * write-path memo ({@code EditOverlay}) can key on the SAME {@code (chunkKey, sectionIndex)} pair
     * {@link #overlayWrite} resolves, without a second resolve per cell.
     */
    public int minY() {
        return minY;
    }

    /** The overlay array the last {@link #overlayWrite} wrote into (valid only after a non-negative result). */
    public short[] lastOverlayArray() {
        return lastOverlayArr;
    }

    /** The index within {@link #lastOverlayArray} the last {@link #overlayWrite} wrote. */
    public int lastOverlayIndex() {
        return lastOverlayIdx;
    }

    /**
     * Drop every overlay this view holds, returning the section copies to the per-thread pool. The search
     * calls it at start (a reused view must not carry a previous search's overlays) and at end. The caller
     * must have undone its pending writes first -- after this the overlay arrays may be handed to another
     * search on this thread.
     */
    public void clearOverlays() {
        short[][][] all = ccOverlay;
        if (all == null) return;
        java.util.ArrayDeque<short[]> pool = OVERLAY_POOL.get();
        for (int i = 0; i < all.length; i++) {
            short[][] overlays = all[i];
            if (overlays == null) continue;
            NavSection[] sections = ccVals[i];
            short[][] arrs = ccArrays[i];
            for (int j = 0; j < overlays.length; j++) {
                if (overlays[j] != null) {
                    arrs[j] = sections[j].getTraversalGrid().raw(); // the live array is the read array again
                    pool.push(overlays[j]);
                    overlays[j] = null;
                }
            }
            all[i] = null;
        }
        lastOverlayArr = null;
    }

    /** Murmur3 64-bit finalizer → cache slot; spreads the structured chunk keys so probe chains stay short. */
    private static int chunkSlot(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return (int) k & CC_MASK;
    }
}
