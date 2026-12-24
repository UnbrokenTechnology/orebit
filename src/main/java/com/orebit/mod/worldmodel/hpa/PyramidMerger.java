package com.orebit.mod.worldmodel.hpa;

import java.util.Arrays;

/**
 * Fragment-pyramid roll-up for the HPA* region tier (HPA-FRAGMENTS.md §3.1, §5, §7 — the S5 coarse merge).
 *
 * <p>The {@link CostPyramid} stores, per node, a {@link RegionFragments} connectivity record. The leaf level
 * (level 0) is filled directly by {@link FragmentLeafComputer}; every ancestor's record is <b>derived from its
 * children</b> by this merger as a pure function of the 8 (octree) / 4 (quadtree) children's records. This file
 * owns that derivation ({@link #combineFragments}) and two drivers:
 * <ul>
 *   <li>{@link #mergeUpFragments} — after one leaf changes, walk parent→root recomputing each ancestor from its
 *       (now-current) children, stopping the moment a level's output is unchanged. O(levels) per leaf change
 *       (incremental maintenance, HPA-FRAGMENTS.md §6.5).</li>
 *   <li>{@link #mergeLevelFragments} — bulk: build every {@code level+1} parent that has at least one child at
 *       {@code level}, by enumerating the level's interned rows and recombining each parent.</li>
 * </ul>
 *
 * <h2>Octree → quadtree child enumeration (§2)</h2>
 * A node at {@code parentLevel} has {@link RegionAddress#childCount(int)} children at {@code parentLevel-1}:
 * <b>8</b> below the octree→quadtree transition ({@code parentLevel <= OCTREE_TOP}) and <b>4</b> at/above it
 * ({@code parentLevel > OCTREE_TOP}, where the cell already spans the full padded vertical slab so {@code ry}
 * is pinned to 0). The child index {@code i} bit layout is {@code bit0 = X, bit1 = Z, bit2 = Y} (Y bit only
 * meaningful in the octree); see {@link RegionAddress#childRX}/{@link RegionAddress#childRZ}/
 * {@link RegionAddress#childRY}.
 *
 * <h2>The merge operator (§7)</h2>
 * Union-find the children's fragments across the parent's shared internal split faces (two child fragments
 * connect when both touch the shared face and their footprints overlap), project each resulting component's
 * outer-flush child footprints onto the parent's six outer faces in face-relative 16-bucket units, and carry
 * the uniform-kind / {@code avgSolidHardness} / {@code passFrac} aggregates + the cap-collapse rule (§3.1). An
 * unbuilt child is treated optimistically (so unloaded terrain never walls off the merge); {@code parent.built
 * = any child built}. Identical {@link RegionFragments} schema to a leaf, so the region A* reads every level
 * through one set of accessors — only the producer differs.
 *
 * <h2>House style (§14)</h2>
 * Pure static, no per-call allocation past warmup: the combine reads/writes the {@link CostPyramid} SoA in
 * place and uses thread-local reused scratch for the union-find/footprint accumulators. No edge costs stored
 * (derived at query, §2.2). No MC API (the pyramid is the only state touched).
 */
public final class PyramidMerger {

    private PyramidMerger() {}

    // ===================================================================================================
    // Fragment-model roll-up (HPA-FRAGMENTS.md §3.1, §5, §7 — the S5 coarse pyramid merge)
    //
    // Recompute a parent's RegionFragments record as a PURE FUNCTION of its 8 (octree) / 4 (quadtree)
    // children's records: union-find the children's fragments across the shared internal faces (two child
    // fragments connect when their footprints overlap on the face between their two children), and project each
    // resulting component's outer-flush child footprints onto the parent's six outer faces in face-relative
    // 16-bucket units. Identical schema to a leaf, so the region A* reads every level through one set of
    // accessors; the only difference is the producer.
    //
    // House style (§14): pure, no MC; per-merge scratch is thread-local + reused (the merge runs single-threaded
    // on the tick/maintenance thread, like the leaf computer). No edge costs stored — derived at query (§2.2).
    // ===================================================================================================

    /**
     * Per-level flood/quantization resolution {@code G} (HPA-FRAGMENTS.md §3.1): 16 at the leaf (exact voxels),
     * a constant-moderate {@code 4} at coarse levels, dropping to {@code 2} very high up. Stored on the record
     * (bookkeeping); footprints are always 16-bucket face-relative regardless of {@code G}. Never splurge at low
     * levels — storage is dominated by the lowest stored level. Final values are S5 tuning.
     */
    public static int coarseG(int level) {
        if (level <= 0) return RegionAddress.LEAF_SIZE; // 16
        if (level <= 8) return 4;
        return 2;
    }

    /** Max fragment items in one merge = childCount × cap (8 × 61) + 8 synthetic slots — the union-find universe.
     *  Package-private: {@link InvalidationRollup} sizes its containment scratch to the same universe. */
    static final int MAX_ITEMS = 8 * RegionFragments.MAX_FRAGMENTS + 8; // 496

    // Reusable per-merge scratch (one merge is single-threaded; reset at the top of combineFragments).
    private static final ThreadLocal<int[]> ITEM_SLOT = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    private static final ThreadLocal<int[]> ITEM_MASK = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    private static final ThreadLocal<int[]> ITEM_FP   = ThreadLocal.withInitial(() -> new int[MAX_ITEMS * 6]);
    private static final ThreadLocal<int[]> ITEM_TYPE = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    /** The item's OWN child-fragment id (real MIXED fragments; {@code 0} for synthetic items — a uniform /
     *  collapsed / unbuilt child is keyed as its fragment 0 by the search, and by the §4.10 consult). */
    private static final ThreadLocal<int[]> ITEM_FRAG = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    private static final ThreadLocal<int[]> UF        = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    private static final ThreadLocal<int[]> COMP_OF   = ThreadLocal.withInitial(() -> new int[MAX_ITEMS]);
    /** Per-component OR of the merged items' type bits (typed fragments §5.5: parent S/W = OR of children). */
    private static final ThreadLocal<int[]> COMP_TYPE = ThreadLocal.withInitial(() -> new int[RegionFragments.MAX_FRAGMENTS]);
    // Per-component × face bbox accumulators (componentCount ≤ cap; faces 6). Reset per merge.
    private static final ThreadLocal<int[]> ACC_MINU = ThreadLocal.withInitial(() -> new int[RegionFragments.MAX_FRAGMENTS * 6]);
    private static final ThreadLocal<int[]> ACC_MAXU = ThreadLocal.withInitial(() -> new int[RegionFragments.MAX_FRAGMENTS * 6]);
    private static final ThreadLocal<int[]> ACC_MINV = ThreadLocal.withInitial(() -> new int[RegionFragments.MAX_FRAGMENTS * 6]);
    private static final ThreadLocal<int[]> ACC_MAXV = ThreadLocal.withInitial(() -> new int[RegionFragments.MAX_FRAGMENTS * 6]);
    private static final ThreadLocal<int[]> PACKED    = ThreadLocal.withInitial(() -> new int[6]);

    /** The +face for an internal split axis: X(0)→+X(1), Z(1)→+Z(5), Y(2)→+Y(3). Package-private:
     *  {@link InvalidationRollup} re-derives the same union-find, so it must use the same face mapping. */
    static int plusFace(int axis) { return axis == 0 ? 1 : (axis == 1 ? 5 : 3); }
    /** The −face for an internal split axis: X(0)→−X(0), Z(1)→−Z(4), Y(2)→−Y(2). */
    static int minusFace(int axis) { return axis == 0 ? 0 : (axis == 1 ? 4 : 2); }

    // ---------------------------------------------------------------------------------------------------
    // Fragment drivers (the fragment model is the only model — the center mergeUp/mergeLevel and the
    // RegionGrid.HPA_FRAGMENTS dispatch flag were deleted in the s36 cleanup)
    // ---------------------------------------------------------------------------------------------------

    /**
     * After a leaf's {@link RegionFragments} record changed, walk parent→root recomputing each ancestor from
     * its children via {@link #combineFragments}. Early-out: stop
     * ascending the moment a parent's recompute leaves it unbuilt (no built child below it) — there is nothing
     * above to change. O(levels) per leaf change (HPA-FRAGMENTS.md §6.5).
     */
    public static void mergeUpFragments(CostPyramid p, int level0Rx, int level0Ry, int level0Rz) {
        mergeUpFrom(p, 0, level0Rx, level0Ry, level0Rz);
    }

    /**
     * Generalized upward walk: recompute every ancestor of the node {@code (childLevel, crx, cry, crz)} from its
     * children via {@link #combineFragments}, ascending to {@link RegionAddress#MAX_COARSE_LEVEL}, stopping the
     * moment a parent's recompute leaves its output unchanged (the §6.5 damping). {@link #mergeUpFragments} is the
     * {@code childLevel == 0} case (a leaf changed); the reconciler (NOTES-perf-and-persistence.md §3) calls it
     * with {@code childLevel == }{@link RegionAddress#SHARD_LEVEL} to propagate a reconciled shard-top cell above
     * the shard. Recomputes only PARENTS ({@code childLevel+1} and up); the node itself is assumed current (a real
     * leaf, or a {@link #reconcileNode} the caller already ran).
     */
    public static void mergeUpFrom(CostPyramid p, int childLevel, int crx, int cry, int crz) {
        // Roll up only to MAX_COARSE_LEVEL — no world-root node (HPA-FRAGMENTS.md §S5; RegionAddress).
        while (childLevel < RegionAddress.MAX_COARSE_LEVEL) {
            int parentLevel = childLevel + 1;
            int prx = RegionAddress.parentRX(crx);
            int prz = RegionAddress.parentRZ(crz);
            int pry = RegionAddress.parentRY(cry, childLevel);

            int parentRow = p.rowFor(parentLevel, prx, pry, prz);
            long before = nodeSignature(p, parentLevel, parentRow);
            combineFragments(p, parentLevel, parentRow, prx, pry, prz);
            long after = nodeSignature(p, parentLevel, parentRow);
            // Design damping (HPA-FRAGMENTS.md §6.5): stop the moment a level's OUTPUT is unchanged — nothing
            // above it can change. This is also what keeps a per-column chunk-load (≈24 leaves sharing the same
            // coarse ancestors) from recomputing the upper pyramid 24×: leaves 2..N hit unchanged ancestors and
            // stop. (A built→unbuilt leaf still propagates: its parent's content changes, so the walk continues.)
            if (after == before) break;

            crx = prx; cry = pry; crz = prz;
            childLevel = parentLevel;
        }
    }

    /**
     * Recompute the single node {@code (level, rx, ry, rz)} in place from its children via
     * {@link #combineFragments} — the per-cell reconcile primitive (NOTES-perf-and-persistence.md §3). Interns
     * the row if needed, then recombines it; because the combine reads children through {@code rowIfPresent} it
     * now UNIONs the live children with any freshly-interned persisted children, so a straddle coarse cell becomes
     * correct-full. Runs through the guarded {@link #combineFragments}, so it composes with the Stage-2
     * clobber-guard: if a child still lives in a non-resident OTHER shard the recompute is DEFERRED (the cell is
     * left intact and re-marked reconcile-pending) rather than clobbered.
     */
    public static void reconcileNode(CostPyramid p, int level, int rx, int ry, int rz) {
        final int row = p.rowFor(level, rx, ry, rz);
        combineFragments(p, level, row, rx, ry, rz);
    }

    /**
     * R30 (DESIGN-region-corner-crossing-v2.md §4.10): after a corner crossing between the diagonal leaves
     * {@code A}/{@code D} is durably refuted, recompute every SHARED ancestor of the two — unconditionally,
     * with no unchanged-signature early-out ({@link #mergeUpFrom} would stop below the fused level: the
     * unshared ancestors between the leaves and their first common parent really are unchanged). Only
     * shared ancestors can hold a record fused ACROSS the refuted corner; below the first-shared level the
     * crossing was cross-region and holds no union to undo. Above the first split, the two masses become
     * same-slot items, which no union rule ever joins — so the split propagates upward through the ordinary
     * recomputes here. Tick-thread only, cold.
     */
    public static void remergeSharedAncestors(CostPyramid p, int aRx, int aRy, int aRz,
                                              int dRx, int dRy, int dRz) {
        int aX = aRx, aY = aRy, aZ = aRz, dX = dRx, dY = dRy, dZ = dRz;
        for (int parentLevel = 1; parentLevel <= RegionAddress.MAX_COARSE_LEVEL; parentLevel++) {
            final int paX = RegionAddress.parentRX(aX);
            final int paZ = RegionAddress.parentRZ(aZ);
            final int paY = RegionAddress.parentRY(aY, parentLevel - 1);
            final int pdX = RegionAddress.parentRX(dX);
            final int pdZ = RegionAddress.parentRZ(dZ);
            final int pdY = RegionAddress.parentRY(dY, parentLevel - 1);
            if (paX == pdX && paY == pdY && paZ == pdZ) {
                final int row = p.rowFor(parentLevel, paX, paY, paZ);
                combineFragments(p, parentLevel, row, paX, paY, paZ);
            }
            aX = paX; aY = paY; aZ = paZ;
            dX = pdX; dY = pdY; dZ = pdZ;
        }
    }

    /**
     * Component labeling over a gathered item universe, WITH the §4.9 corner-union pass iterated to
     * fixpoint (a union ORs mass types, and {@link RegionFragments#TYPE_S} only ever grows, so unions can
     * only enable further unions — the loop terminates in ≤ nItems rounds; cold path). Face unions must
     * already be in {@code uf}. Fills {@code compOf[0..n-1]} (component per item, least-item-index
     * numbering) and {@code compType[0..compCount-1]}; returns the component count, or {@code −1} on
     * cap-collapse.
     *
     * <p><b>The corner-union rule (§4.9, owner-ratified R27/R27a/R38):</b> two items in corner-adjacent
     * child slots (slot xor of 2 or 3 bits; Y-bearing xors skipped in the quadtree — R33's structural
     * analogue) union only when (i) their footprints actually MEET at the shared edge/vertex — the
     * evidence the face union's overlap test carries, expressed at the corner ({@link
     * #cornerFootprintsMeet}); (ii) BOTH MASSES carry {@code TYPE_S} (R38 — mass-level via
     * {@code compType}, never item-level: a mass's S may come from a different item than the one at the
     * corner); and (iii) no surviving L0 corner refutation names the corner (§4.10's consult,
     * {@link #cornerConsultRefuses} — sig-blind per the ruling; refining it by capability is the I3
     * residual). This is NOT a 26-connected flood: a corner union carries corner-local evidence, and the
     * L0 {@code FragmentBuilder} site is deliberately untouched (gated on I4 — a wrong L0 merge has no
     * crossing to blame).
     *
     * <p><b>MIRROR CONTRACT:</b> shared by {@link #combineFragments} and
     * {@code InvalidationRollup.gather}, which re-derives this partition byte-for-byte; any drift makes
     * the fold's component-count cross-check refuse every fold over a corner-merged parent (safe, but
     * silently degrading).
     */
    static int componentsWithCornerUnions(int[] uf, int[] compOf, int[] compType,
                                          int[] itemSlot, int[] itemMask, int[] itemFp, int[] itemType,
                                          int[] itemFrag, int nItems, int children,
                                          RegionCrossingMemory mem, int parentLevel,
                                          int prx, int pry, int prz) {
        while (true) {
            Arrays.fill(compOf, 0, nItems, -1);
            int compCount = 0;
            boolean collapsed = false;
            for (int k = 0; k < nItems; k++) {
                final int root = find(uf, k);
                int comp = compOf[root];
                if (comp == -1) {
                    if (compCount >= RegionFragments.MAX_FRAGMENTS) { collapsed = true; continue; }
                    comp = compCount++;
                    compOf[root] = comp;
                    compType[comp] = 0;
                }
                compOf[k] = comp;
                compType[comp] |= itemType[k]; // union-merge ORs the type bits (parent S/W = OR of children)
            }
            if (collapsed) return -1;
            boolean changed = false;
            for (int a = 0; a < nItems; a++) {
                for (int b = a + 1; b < nItems; b++) {
                    final int xor = itemSlot[a] ^ itemSlot[b];
                    if (xor != 3 && xor != 5 && xor != 6 && xor != 7) continue; // corner/vertex slot deltas
                    if ((xor & 4) != 0 && children == 4) continue;              // quadtree: Y is not split
                    final int ca = compOf[a], cb = compOf[b];
                    if (ca < 0 || cb < 0 || ca == cb) continue;                 // already one mass
                    if ((compType[ca] & RegionFragments.TYPE_S) == 0
                            || (compType[cb] & RegionFragments.TYPE_S) == 0) continue; // R38: both masses S
                    if (!cornerFootprintsMeet(itemSlot[a], itemSlot[b], itemMask, itemFp, a, b, xor)) continue;
                    if (cornerConsultRefuses(mem, parentLevel, prx, pry, prz, children,
                            itemSlot[a], itemFrag[a], itemSlot[b], itemFrag[b], xor)) continue;
                    union(uf, a, b);
                    changed = true;
                }
            }
            if (!changed) return compCount;
        }
    }

    /** The world axis (0=X, 1=Y, 2=Z) of child-slot bit {@code bitIdx} ({@code bit0=X, bit1=Z, bit2=Y}). */
    private static int slotBitWorldAxis(int bitIdx) {
        return bitIdx == 0 ? 0 : (bitIdx == 1 ? 2 : 1);
    }

    /** Whether {@code packed} (a child footprint on {@code face}) reaches the extreme bucket on world axis
     *  {@code worldAxis} toward the {@code high} side. In-face axes per {@link RegionFragments}:
     *  ±X → u=Y,v=Z; ±Y → u=X,v=Z; ±Z → u=X,v=Y. {@code NO_FACE} covers the full face. The Y axis carries
     *  the same ONE-BUCKET tolerance as the search-side corner-touch test (a Y-bearing corner's floors sit
     *  AT the corner rows, so passable footprints stop one bucket short of the vertical extreme on both
     *  sides — see {@code RegionPathfinder.footprintReachesExtreme}). */
    static boolean fpReachesExtreme(int packed, int face, int worldAxis, boolean high) {
        if (packed == RegionFragments.NO_FACE) return true;
        final boolean axisIsU = (face >> 1) == 0 ? worldAxis == 1 : worldAxis == 0;
        final int slack = worldAxis == 1 ? 1 : 0;
        if (high) {
            return (axisIsU ? RegionFragments.footprintMaxU(packed) : RegionFragments.footprintMaxV(packed))
                    >= 15 - slack;
        }
        return (axisIsU ? RegionFragments.footprintMinU(packed) : RegionFragments.footprintMinV(packed))
                <= slack;
    }

    /**
     * §4.9's corner evidence: for EACH item and EACH corner axis, the item touches its toward-corner face
     * on that axis and its footprint there reaches the corner extreme along every OTHER corner axis. The
     * corner sits at the boundary between the two slots on every xor axis, so an item on the low side of
     * an axis meets it at bucket 15, the high side at bucket 0. (Face footprints cannot express the
     * orthogonal-sibling passability the L0 rule carries — the evidence asymmetry §4.9 records; this is
     * the strongest test the data supports.)
     */
    private static boolean cornerFootprintsMeet(int slotA, int slotB, int[] itemMask, int[] itemFp,
                                                int a, int b, int xor) {
        for (int side = 0; side < 2; side++) {
            final int item = side == 0 ? a : b;
            final int slot = side == 0 ? slotA : slotB;
            for (int bit = 0; bit < 3; bit++) {
                if (((xor >> bit) & 1) == 0) continue;
                final int axisInternal = bit == 0 ? 0 : (bit == 1 ? 1 : 2); // plusFace/minusFace encoding
                final boolean low = ((slot >> bit) & 1) == 0;
                final int face = low ? plusFace(axisInternal) : minusFace(axisInternal);
                if (((itemMask[item] >> face) & 1) == 0) return false;
                final int packed = itemFp[item * 6 + face];
                for (int bit2 = 0; bit2 < 3; bit2++) {
                    if (bit2 == bit || ((xor >> bit2) & 1) == 0) continue;
                    final boolean low2 = ((slot >> bit2) & 1) == 0;
                    if (!fpReachesExtreme(packed, face, slotBitWorldAxis(bit2), low2)) return false;
                }
            }
        }
        return true;
    }

    /**
     * §4.10's consult: whether a surviving L0 corner-refutation row names THIS corner, refusing the union.
     * A refuted row is the diagonal {@code (A-leaf, fragA) → (D-leaf, fragD)} pair the blame collapse
     * emits; the corner between two child cells at {@code parentLevel} covers a set of L0 leaf pairs (one
     * per free-axis position along the shared edge), and ANY surviving row on one of them refuses —
     * conservative in the safe direction (over-refusal degrades to "get close, then figure it out"; the
     * fail-open alternative breaks R30's settling at aligned coarse corners). At {@code parentLevel == 1}
     * the children ARE the leaves, so the row is additionally matched against the two items' exact
     * fragment ids. Sig-blind per the §4.10 ruling (the record is shared; I3 owns any capability
     * refinement). Cold — a linear scan of the (small) L0 store per candidate union.
     */
    private static boolean cornerConsultRefuses(RegionCrossingMemory mem, int parentLevel,
                                                int prx, int pry, int prz, int children,
                                                int slotA, int fragItemA, int slotB, int fragItemB, int xor) {
        if (mem == null || mem.count(0) == 0) return false;
        final int childLevel = parentLevel - 1;
        // The two child cells' region coords at childLevel.
        final int aRx = RegionAddress.childRX(prx, slotA);
        final int aRz = RegionAddress.childRZ(prz, slotA);
        final int aRy = RegionAddress.childRY(pry, slotA, parentLevel);
        final int bRx = RegionAddress.childRX(prx, slotB);
        final int bRz = RegionAddress.childRZ(prz, slotB);
        final int bRy = RegionAddress.childRY(pry, slotB, parentLevel);
        // Per world axis: the corner's L0 leaf coordinate on each side (xor axes), or the shared span
        // (free axes). A child cell at childLevel spans leaves [r << childLevel, ((r+1) << childLevel) − 1];
        // at childLevel ≥ OCTREE_TOP the Y span is the whole column (ry pinned 0) — treated as unbounded.
        final boolean xIsCorner = (xor & 1) != 0;
        final boolean zIsCorner = (xor & 2) != 0;
        final boolean yIsCorner = (xor & 4) != 0;
        final int aCx = cornerLeafCoord(aRx, slotA, 0, childLevel);
        final int bCx = cornerLeafCoord(bRx, slotB, 0, childLevel);
        final int aCz = cornerLeafCoord(aRz, slotA, 1, childLevel);
        final int bCz = cornerLeafCoord(bRz, slotB, 1, childLevel);
        final int aCy = cornerLeafCoord(aRy, slotA, 2, childLevel);
        final int bCy = cornerLeafCoord(bRy, slotB, 2, childLevel);
        final boolean yBounded = childLevel < RegionAddress.OCTREE_TOP;
        final int n0 = mem.count(0);
        for (int i = 0; i < n0; i++) {
            final long f = mem.fromAt(0, i);
            final long t = mem.toAt(0, i);
            for (int orient = 0; orient < 2; orient++) {
                final long sideA = orient == 0 ? f : t;   // the row endpoint tested against the A child
                final long sideB = orient == 0 ? t : f;
                final int fax = RegionAddress.unpackRX(sideA), fay = RegionAddress.unpackRY(sideA),
                        faz = RegionAddress.unpackRZ(sideA);
                final int tbx = RegionAddress.unpackRX(sideB), tby = RegionAddress.unpackRY(sideB),
                        tbz = RegionAddress.unpackRZ(sideB);
                if (xIsCorner ? (fax != aCx || tbx != bCx)
                        : (fax != tbx || !inChildSpan(fax, aRx, childLevel, true))) continue;
                if (zIsCorner ? (faz != aCz || tbz != bCz)
                        : (faz != tbz || !inChildSpan(faz, aRz, childLevel, true))) continue;
                if (yIsCorner ? (fay != aCy || tby != bCy)
                        : (fay != tby || (yBounded && !inChildSpan(fay, aRy, childLevel, yBounded)))) continue;
                if (parentLevel == 1) {
                    // Children are leaves — the exact-fragment match the design's L1 consult names.
                    final int rowFragA = (int) ((sideA >>> 49) & 0x3F);
                    final int rowFragB = (int) ((sideB >>> 49) & 0x3F);
                    if (rowFragA != fragItemA || rowFragB != fragItemB) continue;
                }
                return true;
            }
        }
        return false;
    }

    /** The L0 leaf coordinate of a child cell's toward-corner boundary on one axis ({@code axisBit}:
     *  0=X, 1=Z, 2=Y — the slot-bit encoding): the child's high-side leaf when the slot sits on the low
     *  side of the split (the corner is between the two), else its low-side leaf. */
    private static int cornerLeafCoord(int childR, int slot, int axisBit, int childLevel) {
        final boolean low = ((slot >> axisBit) & 1) == 0;
        return low ? (((childR + 1) << childLevel) - 1) : (childR << childLevel);
    }

    /** Whether L0 coord {@code leaf} lies within the child cell {@code childR}'s span at {@code childLevel}
     *  ({@code bounded == false} ⇒ the quadtree Y column — always in span). */
    private static boolean inChildSpan(int leaf, int childR, int childLevel, boolean bounded) {
        if (!bounded) return true;
        return leaf >= (childR << childLevel) && leaf < ((childR + 1) << childLevel);
    }

    /** Built-state + content signature of a node (a distinct sentinel for unbuilt/absent), for the merge damping. */
    private static long nodeSignature(CostPyramid p, int level, int row) {
        if (!p.isBuilt(level, row)) return 0L; // unbuilt / absent
        RegionFragments rf = p.fragmentRecord(level, row);
        return rf == null ? 1L : (rf.contentSignature() | 0x4000000000000000L); // set a high bit ⇒ never == 0/1
    }

    /**
     * Bulk-build level {@code level+1} from every node interned at
     * {@code level}, recombining each touched parent from its children via {@link #combineFragments}. Call
     * ascending ({@code mergeLevelFragments(p,0)}, then {@code 1}, …) to fill the whole fragment pyramid (the
     * load-time / test path; the incremental path is {@link #mergeUpFragments}).
     */
    public static void mergeLevelFragments(CostPyramid p, int level) {
        if (level >= RegionAddress.MAX_LEVEL) return;
        int parentLevel = level + 1;
        int rows = p.rowCount(level);
        for (int row = 0; row < rows; row++) {
            int crx = p.rowRX(level, row);
            int cry = p.rowRY(level, row);
            int crz = p.rowRZ(level, row);
            int prx = RegionAddress.parentRX(crx);
            int prz = RegionAddress.parentRZ(crz);
            int pry = RegionAddress.parentRY(cry, level);
            int parentRow = p.rowFor(parentLevel, prx, pry, prz);
            combineFragments(p, parentLevel, parentRow, prx, pry, prz);
        }
    }

    // ---------------------------------------------------------------------------------------------------
    // The per-node fragment combine (union-find over child fragments → parent fragments)
    // ---------------------------------------------------------------------------------------------------

    /**
     * Recompute the parent node {@code (parentLevel, parentRow)} (region coords {@code prx,pry,prz}) as a pure
     * function of its children's {@link RegionFragments} records (HPA-FRAGMENTS.md §5):
     * <ol>
     *   <li>Gather each child's fragments as <i>items</i> — a real MIXED fragment per record fragment; one
     *       synthetic full-face item for a uniform AIR/WATER, a collapsed-but-passable mass, or an
     *       <b>unbuilt/unloaded</b> child (optimistic open, so unexplored terrain never walls off the merge);
     *       a uniform SOLID child contributes none (a wall).</li>
     *   <li>Union-find the items across the parent's internal split faces — two items in adjacent children
     *       connect when both touch the shared face and their footprints overlap there.</li>
     *   <li>Each union component becomes one parent fragment; project its outer-flush child footprints onto the
     *       parent's six outer faces (per-axis downsample: a split axis maps 16 child buckets → 8 parent
     *       buckets at the child's half-offset; an unsplit axis — the quadtree's Y — maps 1:1). The component's
     *       type bits are the <b>OR</b> of its merged items' bits (typed fragments §5.5): real MIXED fragments
     *       carry their own S/W; synthetic optimistic items (unbuilt / collapsed mass) claim S; a uniform
     *       AIR item claims nothing (truly uniform ⇒ provably dry, and uniform records never claim S); a
     *       uniform WATER item claims W (kind implies water).</li>
     * </ol>
     * Header: {@code passFrac}/{@code avgSolidHardness} are means over built children; the parent stays a
     * uniform kind only when <b>every</b> child is built and the same SOLID/AIR/WATER. {@code built = any child
     * built}; an all-unbuilt parent is left unbuilt so the planner reads the §6 optimistic default rather than a
     * fabricated "known air".
     */
    public static void combineFragments(CostPyramid p, int parentLevel, int parentRow, int prx, int pry, int prz) {
        final int childLevel = parentLevel - 1;
        final int children = RegionAddress.childCount(parentLevel);

        // Stage-2 clobber-guard (NOTES-perf-and-persistence.md §4): if ANY absent child
        // ({@code rowIfPresent < 0}) belongs to a shard that is persisted-on-disk-but-not-resident, this child set
        // is only PARTIALLY loaded, so an optimistic rollup here would OVERWRITE the correct, fully-explored
        // persisted coarse value with a partial one. DEFER instead: return before touching the parent's fragments
        // or built flag (leaving the persisted-loaded / prior value intact) and record the node reconcile-pending
        // for a later increment to re-merge once the missing shards page in. An interned-but-unbuilt child
        // (rowIfPresent >= 0) is resident-but-empty and keeps today's optimistic treatment — the guard keys ONLY on
        // genuinely-absent (uninterned) children, exactly as the merge's absent-child branch does.
        //   Byte-identical no-op invariant: residency() is null until the startup-flip increment wires it, and even
        // when set it is empty under eager-load-all, so isPersistedNonResident is always false and this whole block
        // is skipped — the item-gathering / union-find / footprint code below is unchanged. When it DOES defer, the
        // early return leaves built + fragments untouched, and mergeUpFragments' unchanged-signature early-out then
        // stops the upward walk for this chain this pass (the parent didn't change), which never clobbers and never
        // leaves a torn state.
        //   Increment 4 (cold-shard eviction) broadens the deferral key from "absent (uninterned)" to "absent OR
        // interned-but-UNBUILT" so an EVICTED child — a row {@link CostPyramid#dropRow} nulled + marked !built but
        // left interned (the map is never compacted) — is treated exactly like a never-loaded one: the guard defers
        // on it when its shard is persisted-non-resident, so a live re-merge of a coarse ancestor over an evicted
        // shard keeps the resident coarse value intact (and enqueues the reload) instead of clobbering it with a
        // partial rollup. A present-AND-built child is the only "real, resident" case and is skipped. This stays
        // byte-identical under eager-load-all (residency empty ⇒ isPersistedNonResident always false) and for a
        // genuinely-empty RESIDENT leaf (interned-unbuilt, shard resident ⇒ not persisted-non-resident ⇒ not
        // deferred, then the combine below treats it optimistically exactly as before).
        final RegionShardResidency residency = p.residency();
        if (residency != null) {
            for (int i = 0; i < children; i++) {
                final int crx = RegionAddress.childRX(prx, i);
                final int crz = RegionAddress.childRZ(prz, i);
                final int cry = RegionAddress.childRY(pry, i, parentLevel);
                final int childRow = p.rowIfPresent(childLevel, crx, cry, crz);
                if (childRow >= 0 && p.isBuilt(childLevel, childRow)) continue; // real, resident+built child
                final int csx = RegionAddress.shardOf(crx, childLevel);
                final int csz = RegionAddress.shardOf(crz, childLevel);
                if (residency.isPersistedNonResident(csx, csz)) {
                    // Request the missing shard be paged in (Stage-2 atomic lazy-load) so the deferred cell is
                    // actually reconciled once it lands, then keep the persisted value for this pass.
                    residency.enqueueLoad(csx, csz);
                    residency.markReconcilePending(parentLevel, prx, pry, prz);
                    return; // DEFER — keep the existing (persisted) parent value; do not recompute this pass
                }
            }
        }

        final int[] itemSlot = ITEM_SLOT.get();
        final int[] itemMask = ITEM_MASK.get();
        final int[] itemFp = ITEM_FP.get();
        final int[] itemType = ITEM_TYPE.get();
        final int[] itemFrag = ITEM_FRAG.get();
        final int[] packed = PACKED.get();

        int nItems = 0;
        boolean anyChildBuilt = false;
        boolean airGround = false; // an all-air child with ground under it; the parent's ground if it is all air
        int builtChildren = 0, solidBuilt = 0, airBuilt = 0, waterBuilt = 0;
        long passSum = 0, hardSum = 0;
        int passN = 0, hardN = 0;

        for (int i = 0; i < children; i++) {
            final int crx = RegionAddress.childRX(prx, i);
            final int crz = RegionAddress.childRZ(prz, i);
            final int cry = RegionAddress.childRY(pry, i, parentLevel);
            final int childRow = p.rowIfPresent(childLevel, crx, cry, crz);
            final RegionFragments rf =
                    (childRow >= 0 && p.isBuilt(childLevel, childRow)) ? p.fragmentRecord(childLevel, childRow) : null;

            if (rf == null) {
                // Unbuilt/unloaded child: optimistic open (one synthetic full-face item) so unexplored terrain
                // never blocks a merge. NOT counted as a built uniform kind (keeps the parent MIXED, and the
                // anyChildBuilt gate below may leave the whole parent unbuilt = the §6 default). Typed
                // OPTIMISTICALLY as S (walkable) — the type-level expression of the same optimism: a gate must
                // never refuse a crossing because unexplored terrain "proved" ¬S·¬W. No W claim (don't
                // swim-price the unknown).
                nItems = addSynthetic(itemSlot, itemMask, itemFp, itemType, itemFrag, nItems, i, RegionFragments.TYPE_S);
                continue;
            }
            anyChildBuilt = true;
            builtChildren++;
            passSum += rf.passFrac(); passN++;
            // avgSolidHardness is the MINE-EDGE cost scale (how hard the rock is to dig). Average it over the
            // children that actually CONTAIN solid (hardness > 0), NOT over all built children — an all-air child
            // should not dilute "this rock is deepslate" toward "soft". (passFrac, the crossing-cost scale,
            // correctly averages over every child.) Ordinal only; the block tier refines the real dig.
            if (rf.avgSolidHardness() > 0) { hardSum += rf.avgSolidHardness(); hardN++; }

            switch (rf.kind()) {
                case RegionFragments.KIND_SOLID:
                    solidBuilt++; // no item (a wall)
                    break;
                case RegionFragments.KIND_AIR:
                    airBuilt++;
                    airGround |= rf.groundBelow();
                    // Truly-uniform AIR ⇒ provably dry (§5.5 amended); S only with ground under it.
                    nItems = addSynthetic(itemSlot, itemMask, itemFp, itemType, itemFrag, nItems, i,
                            rf.groundBelow() ? RegionFragments.TYPE_S : 0);
                    break;
                case RegionFragments.KIND_WATER:
                    waterBuilt++;
                    // Truly-uniform WATER ⇒ all water (kind implies W); ¬S is exact for a submerged cube.
                    nItems = addSynthetic(itemSlot, itemMask, itemFp, itemType, itemFrag, nItems, i,
                            RegionFragments.TYPE_W);
                    break;
                default: // MIXED
                    final int fc = rf.fragmentCount();
                    if (fc == 0) {
                        // Uniform mass — BOTH cap-collapsed (isCollapsed) and honestly-stripped children land
                        // here (fc==0 in RAM for both; only the wire distinguishes). Deliberately treated
                        // alike: passable-enough → one synthetic open item; else a wall (passFrac decides).
                        // Typed optimistically as S like the unbuilt case: collapse is the §8 "coarse enough
                        // ⇒ pathable" optimism, and the collapsed record kept no per-fragment water truth
                        // to claim W from.
                        if (rf.passFrac() > 0) {
                            nItems = addSynthetic(itemSlot, itemMask, itemFp, itemType, itemFrag, nItems, i,
                                    RegionFragments.TYPE_S);
                        }
                    } else {
                        for (int f = 0; f < fc && nItems < MAX_ITEMS; f++) {
                            final int base = nItems * 6;
                            itemSlot[nItems] = i;
                            itemMask[nItems] = rf.faceMask(f);
                            itemType[nItems] = rf.typeBits(f); // real fragments carry their own S/W bits
                            itemFrag[nItems] = f;              // exact child id — the §4.10 L1 consult key
                            for (int face = 0; face < 6; face++) {
                                itemFp[base + face] = rf.footprint(f, face); // NO_FACE where untouched
                            }
                            nItems++;
                        }
                    }
                    break;
            }
        }

        // No built descendant: leave the parent unbuilt (planner reads the §6 optimistic default). Mirrors
        // combineNode's "parent.built = any child built".
        if (!anyChildBuilt) {
            p.setBuilt(parentLevel, parentRow, false);
            return;
        }

        final RegionFragments out = p.ensureFragments(parentLevel, parentRow);
        out.reset(coarseG(parentLevel));
        out.setPassFrac(passN == 0 ? 0 : (int) Math.round((double) passSum / passN));
        out.setAvgSolidHardness(hardN == 0 ? 0 : (int) Math.round((double) hardSum / hardN));

        // Uniform-kind preservation: only when EVERY child is built and the same uniform kind (so the coarse
        // node keeps the air-chute / swim / mine semantics). A child unbuilt or of a different kind ⇒ MIXED.
        if (builtChildren == children && solidBuilt == children) {
            out.setKind(RegionFragments.KIND_SOLID);
            out.setFragmentCount(0);
            p.setBuilt(parentLevel, parentRow, true);
            return;
        }
        // Coarse uniform roll-up unchanged (all-children-same-uniform-kind rule): kind alone stays exact
        // under §5.5-amended truly-uniform leaves (all-AIR children ⇒ a provably-dry parent; all-WATER ⇒
        // all-water). No water signal is lost through this path: any child that isn't truly uniform (mixed
        // media, water fragments, cap-collapse) keeps kind MIXED and forces the parent MIXED.
        if (builtChildren == children && airBuilt == children) {
            out.setKind(RegionFragments.KIND_AIR);
            out.setGroundBelow(airGround);
            out.setFragmentCount(0);
            p.setBuilt(parentLevel, parentRow, true);
            return;
        }
        if (builtChildren == children && waterBuilt == children) {
            out.setKind(RegionFragments.KIND_WATER);
            out.setFragmentCount(0);
            p.setBuilt(parentLevel, parentRow, true);
            return;
        }

        out.setKind(RegionFragments.KIND_MIXED);

        if (nItems == 0) {
            // MIXED but no passable item (e.g. solid + collapsed-solid children): a uniform mine-through mass.
            out.setFragmentCount(0);
            p.setBuilt(parentLevel, parentRow, true);
            return;
        }

        // --- union-find the items across internal split faces -------------------------------------------
        final int[] uf = UF.get();
        for (int k = 0; k < nItems; k++) uf[k] = k;
        for (int a = 0; a < nItems; a++) {
            for (int b = a + 1; b < nItems; b++) {
                final int sa = itemSlot[a], sb = itemSlot[b];
                final int xor = sa ^ sb;
                if (xor != 1 && xor != 2 && xor != 4) continue;        // not adjacent (differ on >1 axis or same slot)
                final int axis = xor == 1 ? 0 : (xor == 2 ? 1 : 2);    // X / Z / Y
                if (axis == 2 && children == 4) continue;              // quadtree: Y is not split
                final int lo = (sa & xor) == 0 ? a : b;                // the child on the low (bit 0) side
                final int hi = lo == a ? b : a;
                final int fLo = plusFace(axis);                        // low child meets neighbour through +axis
                final int fHi = minusFace(axis);                       // high child through −axis
                if (((itemMask[lo] >> fLo) & 1) == 0) continue;
                if (((itemMask[hi] >> fHi) & 1) == 0) continue;
                if (overlap(itemFp[lo * 6 + fLo], itemFp[hi * 6 + fHi])) union(uf, a, b);
            }
        }

        // --- components → parent fragments (face unions + the §4.9 corner-union pass) -------------------
        final int[] compOf = COMP_OF.get();
        final int[] compType = COMP_TYPE.get();
        final int[] accMinU = ACC_MINU.get(), accMaxU = ACC_MAXU.get();
        final int[] accMinV = ACC_MINV.get(), accMaxV = ACC_MAXV.get();
        final int compCount = componentsWithCornerUnions(uf, compOf, compType, itemSlot, itemMask, itemFp,
                itemType, itemFrag, nItems, children, p.crossingMemory(), parentLevel, prx, pry, prz);

        if (compCount < 0) {
            out.setCollapsed(true);
            out.setFragmentCount(0);
            p.setBuilt(parentLevel, parentRow, true);
            return;
        }
        for (int comp = 0; comp < compCount; comp++) {
            final int cb = comp * 6;
            for (int f = 0; f < 6; f++) { accMinU[cb + f] = Integer.MAX_VALUE; accMaxU[cb + f] = -1;
                                          accMinV[cb + f] = Integer.MAX_VALUE; accMaxV[cb + f] = -1; }
        }

        // Project each item's outer-flush footprints onto the parent faces of its component.
        for (int k = 0; k < nItems; k++) {
            final int comp = compOf[k];
            if (comp < 0) continue;
            final int slot = itemSlot[k];
            final int bitX = slot & 1, bitZ = (slot >> 1) & 1, bitY = (slot >> 2) & 1;
            final int cb = comp * 6;
            for (int face = 0; face < 6; face++) {
                if (((itemMask[k] >> face) & 1) == 0) continue;
                if (!childFlushWithParentFace(face, bitX, bitY, bitZ, children)) continue;
                projectFootprintOntoParentFace(itemFp[k * 6 + face], face, bitX, bitY, bitZ, children,
                        accMinU, accMaxU, accMinV, accMaxV, cb);
            }
        }

        // Emit the fragment records.
        for (int comp = 0; comp < compCount; comp++) {
            final int cb = comp * 6;
            int faceMaskBits = 0;
            for (int f = 0; f < 6; f++) {
                if (accMaxU[cb + f] >= 0) {
                    faceMaskBits |= (1 << f);
                    packed[f] = RegionFragments.packFootprint(accMinU[cb + f], accMaxU[cb + f],
                            accMinV[cb + f], accMaxV[cb + f]);
                } else {
                    packed[f] = RegionFragments.NO_FACE;
                }
            }
            out.setFragment(comp, faceMaskBits, packed);
            out.setFragmentTypes(comp, compType[comp]);
        }
        out.setFragmentCount(compCount);
        p.setBuilt(parentLevel, parentRow, true);
    }

    /** Append one synthetic full-face item (uniform-open / unbuilt / collapsed-mass child) for child slot
     *  {@code i}, typed {@code typeBits} (see the call sites for the per-case optimism rationale). The
     *  item's child-fragment id is {@code 0} — how the search (and the §4.10 consult) key such a child. */
    private static int addSynthetic(int[] slot, int[] mask, int[] fp, int[] type, int[] frag,
                                    int n, int i, int typeBits) {
        if (n >= MAX_ITEMS) return n;
        slot[n] = i;
        mask[n] = 0x3F; // all six faces
        type[n] = typeBits;
        frag[n] = 0;
        final int base = n * 6;
        for (int f = 0; f < 6; f++) fp[base + f] = RegionFragments.NO_FACE; // full face
        return n + 1;
    }

    /** Whether child slot (bitX,bitY,bitZ) is flush with parent outer {@code face} (its quadrant on that face).
     *  Package-private: {@link InvalidationRollup} enumerates a parent crossing's constituents with it. */
    static boolean childFlushWithParentFace(int face, int bitX, int bitY, int bitZ, int children) {
        switch (face) {
            case 0: return bitX == 0;                       // -X
            case 1: return bitX == 1;                       // +X
            case 4: return bitZ == 0;                       // -Z
            case 5: return bitZ == 1;                       // +Z
            case 2: return children == 4 || bitY == 0;      // -Y (quadtree: every child spans the slab)
            case 3: return children == 4 || bitY == 1;      // +Y
            default: return false;
        }
    }

    /**
     * Project a child's packed face footprint (child 16-bucket units) onto the parent's {@code face}, in the
     * parent's 16-bucket frame, and union it into the component's per-face bbox accumulator. Per in-face axis:
     * a split axis maps the child's 16 buckets into 8 parent buckets at the child's half-offset ({@code bit*8 +
     * c/2}); an unsplit axis (the quadtree's Y, where the child spans the full parent extent) maps 1:1.
     */
    private static void projectFootprintOntoParentFace(int childPacked, int face, int bitX, int bitY, int bitZ,
                                                       int children, int[] accMinU, int[] accMaxU,
                                                       int[] accMinV, int[] accMaxV, int cb) {
        int minU, maxU, minV, maxV;
        if (childPacked == RegionFragments.NO_FACE) {
            minU = 0; maxU = 15; minV = 0; maxV = 15;
        } else {
            minU = RegionFragments.footprintMinU(childPacked); maxU = RegionFragments.footprintMaxU(childPacked);
            minV = RegionFragments.footprintMinV(childPacked); maxV = RegionFragments.footprintMaxV(childPacked);
        }
        // Per-face in-face axes (RegionFragments): ±X→(Y,Z); ±Y→(X,Z); ±Z→(X,Y).
        final int uAxis, vAxis;
        switch (face) {
            case 0: case 1: uAxis = 2; vAxis = 1; break; // Y, Z
            case 2: case 3: uAxis = 0; vAxis = 1; break; // X, Z
            default:        uAxis = 0; vAxis = 2; break; // X, Y  (faces 4,5)
        }
        final boolean octree = children == 8;
        final int pMinU = projAxis(minU, uAxis, bitX, bitY, bitZ, octree);
        final int pMaxU = projAxis(maxU, uAxis, bitX, bitY, bitZ, octree);
        final int pMinV = projAxis(minV, vAxis, bitX, bitY, bitZ, octree);
        final int pMaxV = projAxis(maxV, vAxis, bitX, bitY, bitZ, octree);
        if (pMinU < accMinU[cb + face]) accMinU[cb + face] = pMinU;
        if (pMaxU > accMaxU[cb + face]) accMaxU[cb + face] = pMaxU;
        if (pMinV < accMinV[cb + face]) accMinV[cb + face] = pMinV;
        if (pMaxV > accMaxV[cb + face]) accMaxV[cb + face] = pMaxV;
    }

    /** Map a child in-face bucket (0..15) to the parent's 16-bucket frame for the given in-face axis. */
    private static int projAxis(int childBucket, int axis, int bitX, int bitY, int bitZ, boolean octree) {
        final boolean split = (axis == 2) ? octree : true; // X/Z always split; Y only in the octree
        if (!split) return childBucket;                    // child spans the full parent extent (quadtree Y)
        final int bit = axis == 0 ? bitX : (axis == 1 ? bitZ : bitY);
        return bit * 8 + (childBucket >> 1);               // 16 child buckets → 8 parent buckets at the offset
    }

    /** Footprint overlap on both in-face axes (a {@link RegionFragments#NO_FACE} ⇒ a full 0..15 face).
     *  Package-private: the same predicate decides crossing validity in {@link InvalidationRollup}. */
    static boolean overlap(int a, int b) {
        int minUA, maxUA, minVA, maxVA, minUB, maxUB, minVB, maxVB;
        if (a == RegionFragments.NO_FACE) { minUA = 0; maxUA = 15; minVA = 0; maxVA = 15; }
        else { minUA = RegionFragments.footprintMinU(a); maxUA = RegionFragments.footprintMaxU(a);
               minVA = RegionFragments.footprintMinV(a); maxVA = RegionFragments.footprintMaxV(a); }
        if (b == RegionFragments.NO_FACE) { minUB = 0; maxUB = 15; minVB = 0; maxVB = 15; }
        else { minUB = RegionFragments.footprintMinU(b); maxUB = RegionFragments.footprintMaxU(b);
               minVB = RegionFragments.footprintMinV(b); maxVB = RegionFragments.footprintMaxV(b); }
        return Math.max(minUA, minUB) <= Math.min(maxUA, maxUB)
                && Math.max(minVA, minVB) <= Math.min(maxVA, maxVB);
    }

    static int find(int[] uf, int x) {
        while (uf[x] != x) { uf[x] = uf[uf[x]]; x = uf[x]; }
        return x;
    }

    static void union(int[] uf, int a, int b) {
        int ra = find(uf, a), rb = find(uf, b);
        if (ra != rb) uf[ra] = rb;
    }
}
