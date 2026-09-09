package com.orebit.mod.pathfinding.blockpathfinder;

import java.util.Arrays;

import com.orebit.mod.worldmodel.navblock.NavBlock;
import com.orebit.mod.worldmodel.pathing.NavGridView;
import com.orebit.mod.worldmodel.pathing.NavStore;
import com.orebit.mod.worldmodel.pathing.TraversalGrid;

import net.minecraft.core.BlockPos;

/**
 * The per-pop <b>edit overlay</b> apply/undo — the write side of {@link NavGridView#overlayWrite}.
 *
 * <p>The block-A* prices every node against the world as the path will have edited it. Historically that
 * diff ({@link PathEdits}) was consulted by <i>every fine read</i>: a {@code kindAt} bounding-box test plus,
 * inside the box, a hash probe — around 290 probes per pop, and on the edit-heavy shapes (the pillar-cone
 * flood, the tower, the bridge) 37–41% of the whole search's CPU by call count alone, even though 86–99% of
 * the probes were bounding-box rejects. So instead of layering the diff per read, each pop now WRITES its
 * diff into the grid view's private overlay copies of the touched sections (as resident navtypes), lets the
 * movements read the grid raw, and UNDOES the writes before the next pop. The {@link PathEdits} diff is
 * still built alongside (it is the authority for the cuboid extractor's edit shrink, the HEADROOM coherence
 * box, and the per-read fallback), so nothing downstream changes.
 *
 * <p><b>Exactness.</b> {@code PathEdits.add} folds first-seen-wins over a current→root walk (nearest edit
 * wins, then within one step places, breaks, door-sets in that order). This class collects the same walk's
 * edit-bearing steps and applies them in the <i>reverse</i> order with plain overwrites — root→current,
 * and within a step door-sets, breaks, places, each highest-index-first — so the last write to any cell is
 * exactly the entry the fold would have kept. The splice baseline is applied first (it is the oldest
 * history). What a cell then reads is {@code NavBlock.descriptor(navtype)} for the navtype whose descriptor
 * is byte-for-byte the constant the per-read fold returned ({@code PLACED_DESC} / {@code AIR_DESC} /
 * {@code WATER_DESC} / {@code LAVA_DESC}, or {@code withOpenableOpen} of the LIVE cell), looked up through
 * the boxing-free {@link NavBlock#navtypeOf(long)}.
 *
 * <p><b>Fallback.</b> When a diff cell cannot be represented — its section is unbuilt, its chunk fell off
 * the per-search chunk cache, or a toggled-openable descriptor was never interned — {@link #apply} returns
 * {@code false} and the search flips {@link MovementContext#setLayered} on for that pop, so reads take the
 * historical per-read fold. The partial overlay writes are harmless under it: a layered read consults the
 * diff first for every edited cell, and un-edited cells read the same value from either array.
 *
 * <p><b>The walk record is {@link PathEdits}' own pending list.</b> The search folds each edit-bearing step
 * of the current→root walk into {@code PathEdits.add} (walk order); {@link #apply} replays that list from
 * {@code pendingCount()-1} down to 0 — root→current — so the step order it applies is exactly the reverse of
 * the fold order. There is deliberately no second per-pop array of the same references here: on the
 * pillar-cone flood every pop records ~18 steps, and each reference store into a long-lived (old-generation)
 * scratch array is a GC-barriered store, so the duplicate cost real time for nothing.
 *
 * <p><b>Write-path memo.</b> Consecutive cells of one pop overwhelmingly land in ONE section (a pillar
 * column, a dug staircase), yet {@link NavGridView#overlayWrite} re-resolves the section per cell (section
 * index, chunk key, chunk-cache compare, sections null/length/[si], cache slot, the overlay-row chain) and
 * then hands the undo record back through two getters. An installed overlay copy's identity is stable for
 * the whole search — installed on a section's first write, released only by {@code clearOverlays} from
 * {@link #begin}/{@link #end} — so this class memoises the last {@code (chunkKey, sectionIndex)} → overlay
 * array it wrote through. A hit is {@code prev = o[idx]; o[idx] = masked} plus the undo record, with no
 * view call at all; the masked value and the returned {@code prev} are the same expressions
 * {@code overlayWrite} computes, so the two paths are byte-identical. Only a NON-negative result fills the
 * memo (an UNBUILT / unsupported cell keeps taking the view's full path and its exact negative answer).
 *
 * <p>Per-thread, reused across searches; grows to its high-water mark and never allocates after warm-up.
 */
final class EditOverlay {

    // Undo record: every overlay cell written this pop, in write order; restored in reverse.
    private short[][] undoArr = new short[256][];
    private int[] undoIdx = new int[256];
    private short[] undoPrev = new short[256];
    private int undoCount;

    // Write-path memo (see the class note): the overlay array the last write landed in, keyed by the SAME
    // (chunkKey, sectionIndex) pair overlayWrite resolves. NO_MEMO = nothing memoised (reset per search).
    private static final long NO_MEMO = Long.MIN_VALUE;
    private long memoChunkKey = NO_MEMO;
    private int memoSection = -1;
    private short[] memoArr;
    private int minY; // the view's section-index origin, captured at begin()

    // The navtypes a planned edit reads as — resolved once, after the block tables are bootstrapped, from
    // the exact descriptor constants the per-read fold returns (so the two paths are byte-identical even if
    // a protected-block split remapped the underlying block state after MovementContext's class init).
    private static short placedNt = -1, airNt = -1, waterNt = -1, lavaNt = -1;
    private static boolean resolved;

    private static void resolveNavtypes() {
        placedNt = NavBlock.navtypeOf(MovementContext.PLACED_DESC);
        airNt = NavBlock.navtypeOf(MovementContext.AIR_DESC);
        waterNt = NavBlock.navtypeOf(MovementContext.WATER_DESC);
        lavaNt = NavBlock.navtypeOf(MovementContext.LAVA_DESC);
        resolved = true;
    }

    /** Search start: forget any stale records and drop overlays a reused view may still carry. */
    void begin(NavGridView grid) {
        undoCount = 0;
        forgetMemo();
        minY = grid.minY();
        grid.clearOverlays();
    }

    /** Search end: undo the last pop's writes, then hand the view's section copies back to the pool. */
    void end(NavGridView grid) {
        restore();
        forgetMemo();
        grid.clearOverlays();
    }

    /** Drop the write memo: the overlay arrays it names are about to be released by {@code clearOverlays}. */
    private void forgetMemo() {
        memoChunkKey = NO_MEMO;
        memoSection = -1;
        memoArr = null;
    }

    /** Undo every write of the previous pop, newest first. */
    void restore() {
        for (int i = undoCount - 1; i >= 0; i--) {
            undoArr[i][undoIdx[i]] = undoPrev[i];
        }
        undoCount = 0;
    }

    /**
     * Write the pop's diff (baseline first, then {@code edits}' pending steps root→current) into
     * {@code grid}'s overlay. Returns {@code false} if any cell could not be represented; the caller then
     * serves this pop through the per-read fold. Writes already made stay in place (undone at the next
     * {@link #restore}). {@code edits} must hold the current pop's walk (every {@code add} done, in walk
     * order); its splice baseline is passed separately because {@code PathEdits} only retains one when it
     * folds geometry, while the baseline's own apply is a no-op on an empty snapshot either way.
     */
    boolean apply(NavGridView grid, EditSnapshot baseline, PathEdits edits) {
        if (!resolved) resolveNavtypes();
        boolean ok = true;
        if (baseline != null) ok = applyBaseline(grid, baseline);
        for (int i = edits.pendingCount() - 1; i >= 0; i--) {
            ok &= applyStep(grid, edits.pendingStep(i));
        }
        return ok;
    }

    // Within one step, PathEdits.add folds places, then breaks, then door-sets, first-seen-wins and each
    // list index-ascending — so overwrite in the exact reverse: door-sets, breaks, places, each highest
    // index first, and the lowest-index place (the fold's first claim) lands last.
    private boolean applyStep(NavGridView grid, StepEdits e) {
        boolean ok = true;
        for (int i = e.doorSetCount() - 1; i >= 0; i--) ok &= writeDoor(grid, e.doorSetAt(i), e.doorSetOpenAt(i));
        for (int i = e.breakCount() - 1; i >= 0; i--) ok &= write(grid, e.breakAt(i), breakNavtype(e.breakKindAt(i)));
        for (int i = e.placeCount() - 1; i >= 0; i--) ok &= write(grid, e.placeAt(i), placedNt);
        return ok;
    }

    private boolean applyBaseline(NavGridView grid, EditSnapshot s) {
        boolean ok = true;
        for (int i = s.doorSetCount() - 1; i >= 0; i--) ok &= writeDoor(grid, s.doorSetAt(i), s.doorSetOpenAt(i));
        for (int i = s.breakCount() - 1; i >= 0; i--) ok &= write(grid, s.breakAt(i), breakNavtype(s.breakKindAt(i)));
        for (int i = s.placeCount() - 1; i >= 0; i--) ok &= write(grid, s.placeAt(i), placedNt);
        return ok;
    }

    /** The navtype a break-folded cell reads as: the fold verdict IS the stored kind (flood prediction §6). */
    private static short breakNavtype(byte kind) {
        if (kind == PathEdits.BROKEN_WATER) return waterNt;
        if (kind == PathEdits.BROKEN_LAVA) return lavaNt;
        return airNt;
    }

    private boolean write(NavGridView grid, long pos, short navtype) {
        if (navtype < 0) return false; // a descriptor constant with no interned navtype (should not happen)
        int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
        // The same (chunkKey, sectionIndex) resolve overlayWrite performs (NavStore.key / (y - minY) >> 4).
        int sectionIndex = (y - minY) >> 4;
        long chunkKey = NavStore.key(x >> 4, z >> 4);
        short[] o;
        int idx = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int prev;
        if (chunkKey == memoChunkKey && sectionIndex == memoSection) {
            // Memo hit: the installed overlay copy for this section is stable for the search, so write
            // straight into it -- the identical masked store overlayWrite would have made.
            o = memoArr;
            prev = o[idx] & 0xFFFF;
            o[idx] = (short) ((prev & ~TraversalGrid.NAVTYPE_MASK) | (navtype & TraversalGrid.NAVTYPE_MASK));
        } else {
            prev = grid.overlayWrite(x, y, z, navtype);
            if (prev < 0) return false; // UNBUILT / unsupported: memo untouched, caller falls back
            o = grid.lastOverlayArray();
            memoChunkKey = chunkKey;
            memoSection = sectionIndex;
            memoArr = o;
        }
        if (undoCount == undoArr.length) growUndo();
        undoArr[undoCount] = o;
        undoIdx[undoCount] = idx;
        undoPrev[undoCount] = (short) prev;
        undoCount++;
        return true;
    }

    /** An openable toggle resolves against the cell's LIVE descriptor (as the per-read fold does) and is
     *  written as the navtype interned for the toggled geometry; no such navtype ⇒ fall back. */
    private boolean writeDoor(NavGridView grid, long pos, boolean open) {
        int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
        int live = grid.livePackedAt(x, y, z);
        if (live == NavGridView.UNBUILT) return false;
        long d = NavBlock.withOpenableOpen(NavBlock.descriptor((short) TraversalGrid.navtypeOf(live)), open);
        short nt = NavBlock.navtypeOf(d);
        if (nt < 0) return false;
        return write(grid, pos, nt);
    }

    private void growUndo() {
        int cap = undoArr.length << 1;
        undoArr = Arrays.copyOf(undoArr, cap);
        undoIdx = Arrays.copyOf(undoIdx, cap);
        undoPrev = Arrays.copyOf(undoPrev, cap);
    }
}
