package com.orebit.mod.worldmodel.hpa;

import java.util.Arrays;

/**
 * The <b>pure connectivity core</b> of the HPA* fragment model (HPA-FRAGMENTS.md §3;
 * DESIGN-typed-fragments.md §5) — flood-fill the 6-connected components of a region's passable cells,
 * <b>keep ALL of them</b> (typed-fragments keep-all: the old occupiability filter became a per-component
 * type computation), cap the count, and extract a per-{@code (fragment, face)} 2D footprint bbox + 2 type
 * bits into a {@link RegionFragments} record.
 *
 * <h2>No Minecraft</h2>
 * This class takes raw {@code boolean} masks + primitive tallies and contains <b>no MC imports</b>, so it is
 * unit-testable headlessly on synthetic grids (the {@code ConnectivityBenchmark} fixtures). The MC read that
 * fills the masks from a {@link com.orebit.mod.worldmodel.pathing.NavSection NavSection}'s resident navtypes
 * lives in {@link FragmentLeafComputer}.
 *
 * <h2>Indexing</h2>
 * Cells use the project's section-local linear index for a power-of-two grid side {@code G}:
 * {@code i = (y << 2·gbits) | (z << gbits) | x} (the canonical {@code (y<<8)|(z<<4)|x} at {@code G == 16}),
 * so 6-neighbour stepping is {@code ±1} (X), {@code ±G} (Z), {@code ±G²} (Y). {@code G} is always a power of
 * two (16 at the leaf; 4/2 at coarse levels — HPA-FRAGMENTS.md §3.1), so the per-cell coord decode is shifts
 * and masks, never division.
 *
 * <h2>Algorithm (HPA-FRAGMENTS.md §3; DESIGN-typed-fragments.md §5.2)</h2>
 * <ol>
 *   <li><b>Uniform fast-paths (TRULY-uniform only — §5.5 amended).</b> {@code passCount == 0} ⇒
 *       {@link RegionFragments#KIND_SOLID}. {@code standCount == 0 && solidCount == 0 &&
 *       (waterCount == 0 || waterCount == passCount)} ⇒ uniform {@link RegionFragments#KIND_AIR} /
 *       {@link RegionFragments#KIND_WATER} with NO flood (deep ocean and open sky stay cheap, 6-bit
 *       records) — kind is exact by construction and IMPLIES W; ¬S is genuinely correct for an all-water
 *       cube (its surface lives in the leaf above). Every OTHER floorless leaf (mixed media, or any solid
 *       content — pillars/walls over void) takes the fragment path below and gets exact per-fragment
 *       types (an ocean-surface leaf = one fragment {@code {S,W}}).</li>
 *   <li><b>Flood fill</b> (BFS) the passable cells, 6-connected → components (beats union-find ~2.2× on
 *       the common large-component case — HPA-FRAGMENTS.md §4). During the flood each component accumulates
 *       its type bits: {@code W |= water[c]}; {@code S |= footing && airOnlyHeadroom} where footing =
 *       (standable floor directly below OR water at the cell) and airOnlyHeadroom = the cell above is
 *       passable and NOT water (grid-top optimistic-open; the bottom row's floor is the
 *       region below's top layer, {@code floorBelow}).</li>
 *   <li><b>Keep all.</b> Every component is a fragment — no discard. (The old occupiability filter's
 *       checkerboard/speckle strip is gone; such noise now trips the cap instead, which the §8 census
 *       ratified as the de-facto coarse abstraction policy.)</li>
 *   <li><b>Cap.</b> {@code > }{@value RegionFragments#MAX_FRAGMENTS} components ⇒ collapse to a
 *       passability-weighted uniform mass ({@link RegionFragments#isCollapsed()}), bounding storage and the
 *       abstract-node count under adversarial terrain. Safe because the block tier is the source of truth.</li>
 *   <li><b>Footprint.</b> For each kept fragment, the 2D bbox of its cells on each touched face (its opening),
 *       used for portal overlap, transit cost, and the window-target portal cell (S2–S4).</li>
 * </ol>
 *
 * <h2>House style</h2>
 * Allocation-free past warmup: the flood label/queue and the per-component face-bbox accumulators are
 * thread-local scratch reused across builds (a leaf compute is single-threaded on the tick/maintenance
 * thread, as {@link LeafCostComputer} requires). The result is written into a caller-owned
 * {@link RegionFragments}.
 */
public final class FragmentBuilder {

    private FragmentBuilder() {}

    /** Largest supported grid side (the {@code G == 16} leaf); scratch is sized to {@code MAX_G³}. */
    public static final int MAX_G = 16;
    private static final int MAX_CELLS = MAX_G * MAX_G * MAX_G; // 4096

    /**
     * Reference nibble for stone in {@link #avgSolidHardnessNibble}: the per-cell NavBlock hardness of stone
     * (≈ {@code round(1.5 × 5) = 8}) maps to this bucket, so the S3 mine-edge cost can recover ticks as
     * {@code MINE_PER_BLOCK × span × (avgSolidHardness / STONE_HARDNESS_NIBBLE)}. Quantization is S3-tunable.
     */
    public static final int STONE_HARDNESS_NIBBLE = 4;

    /** All-false water mask standing in for {@code water == null} (a provably-dry build) — never written. */
    private static final boolean[] DRY = new boolean[MAX_CELLS];

    // Reusable scratch (no per-cell allocation; reset at the top of each build).
    private static final ThreadLocal<int[]> LABEL = ThreadLocal.withInitial(() -> new int[MAX_CELLS]);
    private static final ThreadLocal<int[]> QUEUE = ThreadLocal.withInitial(() -> new int[MAX_CELLS]);
    // Per-component face-bbox accumulators (6 faces × min/max of two in-face axes). Reset per component.
    private static final ThreadLocal<int[]> FACE_MIN_U = ThreadLocal.withInitial(() -> new int[6]);
    private static final ThreadLocal<int[]> FACE_MAX_U = ThreadLocal.withInitial(() -> new int[6]);
    private static final ThreadLocal<int[]> FACE_MIN_V = ThreadLocal.withInitial(() -> new int[6]);
    private static final ThreadLocal<int[]> FACE_MAX_V = ThreadLocal.withInitial(() -> new int[6]);
    private static final ThreadLocal<int[]> PACKED = ThreadLocal.withInitial(() -> new int[6]);

    /**
     * Build a region's fragment record from passability + standability + water masks and pre-tallied counts.
     *
     * @param passable          per-cell passable mask (no collision: air/plant/fluid), the flood membership
     * @param standable         per-cell standable mask (a solid-topped block you stand ON)
     * @param water             per-cell water mask (descriptor fluid == WATER on a passable cell), the
     *                          per-fragment type source; {@code null} = provably dry (every cell non-water).
     *                          Must be consistent with {@code waterCount} — a non-null mask's set-bit count
     *                          over passable cells IS the tally.
     * @param G                 grid side (a power of two ≤ {@link #MAX_G}); 16 at the leaf
     * @param passCount         number of passable cells (for {@code passFrac} + the all-solid fast-path)
     * @param standCount        number of standable cells (the truly-uniform floorless eligibility)
     * @param waterCount        number of passable cells holding water (the truly-uniform all-dry/all-water
     *                          split)
     * @param hardnessSumSolid  Σ quantized NavBlock hardness over the region's SOLID (non-passable) cells
     * @param solidCount        number of SOLID cells (the divisor for {@code avgSolidHardness})
     * @param out               the record to reset and fill
     */
    public static void build(boolean[] passable, boolean[] standable, boolean[] water, int G,
                             int passCount, int standCount, int waterCount,
                             long hardnessSumSolid, int solidCount,
                             RegionFragments out) {
        build(passable, standable, water, null, G, passCount, standCount, waterCount,
                hardnessSumSolid, solidCount, out);
    }

    /**
     * As above, additionally carrying the <b>climbable</b> mask — the third kind of FOOTING (owner ruling
     * 2026-08-21), beside water-at-the-cell and a standable floor below.
     *
     * <p><b>Why a climbable is footing.</b> {@code typeS} asks "is there a cell in this component where the
     * bot can BE, with air above" — the region tier's claim that the fragment is somewhere you can arrive
     * and stand, not merely fall through. Water already makes that claim by treading; a ladder, vine or
     * scaffold makes it by gripping, and vanilla holds the bot there indefinitely. Without the term a
     * floorless climbable column is {@code ¬S} everywhere, which types it as the pure-air
     * {@link RegionFragments#KIND_AIR} class — <b>a one-way DOWN chute</b> — so the region tier will not
     * route UP it and heads for whatever real surface it can see instead.
     *
     * <p><b>Measured</b> (LadderShaftCourse, a 200-rung vine shaft in the void, 2026-08-21): the goal was
     * correct and built ({@code goal=(1399,260,1400)(built=true)}), yet the skeleton reported
     * {@code goalRegion=(87,20,87) reachedGoal=false} and aimed its window at {@code (1399,-61,1399)} — the
     * superflat ground ~320 blocks BELOW — because every fragment in the shaft was {@code ¬S}. The block
     * tier then exhausted trying to path down through void.
     *
     * <p>The HEADROOM half needs no change: the flood mask is {@link NavBlock#floodPassable}, which already
     * counts climbables (and openables) as air, so a rung above a rung clears it — for ladders as well as
     * vines. {@code null} = no climbable mask (the legacy overload above, and every existing test).
     */
    public static void build(boolean[] passable, boolean[] standable, boolean[] water, boolean[] climbable,
                             int G, int passCount, int standCount, int waterCount,
                             long hardnessSumSolid, int solidCount,
                             RegionFragments out) {
        build(passable, standable, water, climbable, null, G, passCount, standCount, waterCount,
                hardnessSumSolid, solidCount, out);
    }

    /**
     * As above, with the top layer of the region below: {@code floorBelow[(z << gbits) | x]} says the block
     * under bottom cell {@code (x,0,z)} is standable, {@code null} = none is. Read here, once, so the planner
     * never has to look at a second region: it sets S on a fragment and {@link RegionFragments#groundBelow}
     * on an all-air region. Without it, flat ground at the top of its region had only floorless air above it.
     */
    public static void build(boolean[] passable, boolean[] standable, boolean[] water, boolean[] climbable,
                             boolean[] floorBelow, int G, int passCount, int standCount, int waterCount,
                             long hardnessSumSolid, int solidCount,
                             RegionFragments out) {
        out.reset(G);
        final int cells = G * G * G;

        // Region header common to every kind: passFrac (crossing cost) + avgSolidHardness (mine-edge cost).
        out.setPassFrac(nibbleFraction(passCount, cells));
        out.setAvgSolidHardness(avgSolidHardnessNibble(hardnessSumSolid, solidCount));

        // 1) Uniform fast-paths (HPA-FRAGMENTS.md §2.3; DESIGN-typed-fragments.md §5.5 AMENDED): store no
        // fragments. Only TRULY-uniform leaves qualify — kind is then exact by construction (AIR IMPLIES
        // dry, WATER implies all-water; ¬S is genuinely correct for a fully-submerged cube, its surface
        // lives in the leaf above). Every other floorless leaf (mixed media, or any solid content) falls
        // through to the flood and gets exact per-fragment types.
        if (passCount == 0) {                         // fully solid → mine straight through
            out.setKind(RegionFragments.KIND_SOLID);
            return;
        }
        if (standCount == 0 && solidCount == 0 && (waterCount == 0 || waterCount == passCount)
                && !anyClimbable(climbable, cells)) { // a rung or vine is a place to be, which no uniform kind can say
            out.setKind(waterCount == 0 ? RegionFragments.KIND_AIR : RegionFragments.KIND_WATER);
            out.setGroundBelow(waterCount == 0 && floorBelow != null);
            return;
        }

        // 2) Flood the passable cells (keep-all), computing per-component types, cap, extract footprints.
        out.setKind(RegionFragments.KIND_MIXED);
        final boolean[] wat = water != null ? water : DRY;
        final boolean[] clb = climbable != null ? climbable : DRY;

        // Leaf-scale label emission (label-slab membership): the flood below visits every
        // passable cell anyway and the queue holds exactly one component's cells at a time, so stamping each
        // KEPT component's kept id gives the exact labelAll() slab for free (no second flood). Committed via
        // setLabeled only when ≥2 fragments survive un-collapsed — single-fragment membership is trivial and
        // a collapsed region answers -1 everywhere (fragmentContaining's contract). Leaf grids only: the slab
        // index contract is the 16³ (ly<<8)|(lz<<4)|lx form, and coarse levels have no cell-membership consumer.
        final boolean emitLabels = G == MAX_G;
        final byte[] cellLabels = emitLabels ? out.labelScratch() : null;
        if (emitLabels) Arrays.fill(cellLabels, 0, cells, (byte) -1);

        final int gbits = Integer.numberOfTrailingZeros(G);
        final int g2bits = gbits * 2;
        final int gmask = G - 1;
        final int G2 = G * G;

        final int[] label = LABEL.get();
        final int[] queue = QUEUE.get();
        Arrays.fill(label, 0, cells, -1);

        final int[] minU = FACE_MIN_U.get();
        final int[] maxU = FACE_MAX_U.get();
        final int[] minV = FACE_MIN_V.get();
        final int[] maxV = FACE_MAX_V.get();
        final int[] packed = PACKED.get();

        int comp = 0;     // raw component id (the flood label)
        int kept = 0;     // fragments written (keep-all: kept == comp, both count every component)
        boolean collapsed = false;

        for (int seed = 0; seed < cells; seed++) {
            if (!passable[seed] || label[seed] != -1) continue;

            // Reset this component's per-face bbox accumulators to "empty" (maxU<0 ⇒ face untouched).
            for (int f = 0; f < 6; f++) {
                minU[f] = Integer.MAX_VALUE; maxU[f] = -1;
                minV[f] = Integer.MAX_VALUE; maxV[f] = -1;
            }

            int head = 0, tail = 0;
            queue[tail++] = seed;
            label[seed] = comp;
            boolean typeS = false; // surfaceable: footing (floor below OR water here) + air-only headroom
            boolean typeW = false; // hasWater: any water cell in the component

            while (head < tail) {
                int c = queue[head++];
                int x = c & gmask;
                int z = (c >> gbits) & gmask;
                int y = c >> g2bits;

                // Type bits (DESIGN-typed-fragments.md §2, §5.2). Footing = standable floor directly below
                // OR water at the cell (tread); headroom must be AIR-only — passable and NOT water (the
                // verified defect in the old occupiability headroom: passable[] includes water, so submerged
                // floors counted). Bottom row ⇒ floorBelow; grid-top ⇒ open (optimistic).
                boolean cellWater = wat[c];
                if (cellWater) typeW = true;
                if (!typeS) {
                    // THREE kinds of footing (owner ruling 2026-08-21): tread water, grip a climbable, or
                    // stand on a floor below. See the build overload's javadoc for why the climbable term
                    // is not optional — without it a floorless vine/ladder column is a one-way down chute.
                    boolean footing = cellWater || clb[c] || (y > 0 ? standable[c - G2] : floorBelow != null && floorBelow[c]);
                    if (footing) {
                        boolean headAir = (y == G - 1) || (passable[c + G2] && !wat[c + G2]);
                        if (headAir) typeS = true;
                    }
                }

                // Face membership + bbox accumulation (per-face in-face axes per RegionFragments Javadoc).
                if (x == 0)     accFace(0, y, z, minU, maxU, minV, maxV); // -X: u=Y v=Z
                if (x == gmask) accFace(1, y, z, minU, maxU, minV, maxV); // +X
                if (y == 0)     accFace(2, x, z, minU, maxU, minV, maxV); // -Y: u=X v=Z
                if (y == gmask) accFace(3, x, z, minU, maxU, minV, maxV); // +Y
                if (z == 0)     accFace(4, x, y, minU, maxU, minV, maxV); // -Z: u=X v=Y
                if (z == gmask) accFace(5, x, y, minU, maxU, minV, maxV); // +Z

                // 6-connected neighbours.
                if (x > 0     && passable[c - 1]  && label[c - 1]  == -1) { label[c - 1]  = comp; queue[tail++] = c - 1; }
                if (x < gmask && passable[c + 1]  && label[c + 1]  == -1) { label[c + 1]  = comp; queue[tail++] = c + 1; }
                if (z > 0     && passable[c - G]  && label[c - G]  == -1) { label[c - G]  = comp; queue[tail++] = c - G; }
                if (z < gmask && passable[c + G]  && label[c + G]  == -1) { label[c + G]  = comp; queue[tail++] = c + G; }
                if (y > 0     && passable[c - G2] && label[c - G2] == -1) { label[c - G2] = comp; queue[tail++] = c - G2; }
                if (y < gmask && passable[c + G2] && label[c + G2] == -1) { label[c + G2] = comp; queue[tail++] = c + G2; }
            }
            comp++;

            // Keep-all: EVERY component is a fragment (the occupiability discard is gone — types annotate).
            if (kept < RegionFragments.MAX_FRAGMENTS) {
                int faceMaskBits = 0;
                for (int f = 0; f < 6; f++) {
                    if (maxU[f] >= 0) {                 // touched
                        faceMaskBits |= (1 << f);
                        packed[f] = RegionFragments.packFootprint(minU[f], maxU[f], minV[f], maxV[f]);
                    } else {
                        packed[f] = RegionFragments.NO_FACE;
                    }
                }
                out.setFragment(kept, faceMaskBits, packed);
                out.setFragmentTypes(kept, (typeS ? RegionFragments.TYPE_S : 0)
                                         | (typeW ? RegionFragments.TYPE_W : 0));
                if (emitLabels) {
                    // The queue holds exactly this component's cells (0..tail) — stamp them with the kept id
                    // (the labelAll() stamping idiom).
                    for (int q = 0; q < tail; q++) cellLabels[queue[q]] = (byte) kept;
                }
            } else {
                collapsed = true;                      // over cap → collapse to a uniform mass
            }
            kept++;
        }

        if (collapsed) {
            out.setCollapsed(true);
            out.setFragmentCount(0);                    // §5: collapsed ⇒ no fragment records
        } else {
            // kept in 1..MAX_FRAGMENTS (keep-all: passCount > 0 guarantees ≥1 component at the leaf).
            out.setFragmentCount(kept);
        }
        if (emitLabels && !collapsed && kept >= 2) {
            out.setLabeled(true); // reset() already retracted; publish only the useful multi-fragment slab
        }
    }

    /**
     * The kept fragment id (0..{@link RegionFragments#MAX_FRAGMENTS}-1) whose 6-connected passable component
     * contains cell {@code seedCell} — the <b>flood-from-bot start-fragment resolver</b> (PERF-DESIGN region §4).
     * Returns {@code -1} when the region over-flowed the cap and collapsed (so the stored record holds no
     * fragments) or the seed cell isn't passable — the caller then falls back to nearest-centroid. Under
     * keep-all (DESIGN-typed-fragments.md §5.2) every passable cell of an un-collapsed region belongs to a
     * kept fragment.
     *
     * <p>This reproduces {@link #build}'s exact deterministic flood and {@code kept}
     * counter over the <b>same</b> {@code passable} mask, so the returned id is byte-identical
     * to the fragment id {@code build} assigned to that component in the stored {@link RegionFragments} record —
     * no footprint signature-matching, no ambiguity. Nearest-centroid mis-assigns a bot at the bottom of a tall
     * fragment to a nearby pocket's (closer) centroid; flooding the bot's own cell is exact. Cold-start only (one
     * extra flood, a few µs); reuses the same thread-local {@link #LABEL}/{@link #QUEUE} scratch as {@link #build}
     * and does no face-bbox/type work (membership only; the {@code standable}/{@code water} masks are
     * consulted only for the truly-uniform eligibility below).
     *
     * <p>A TRULY-uniform region (floorless, no solid, all-dry or all-water — {@link #build}'s §5.5-amended
     * fast path) stores a UNIFORM record (no fragments), so this resolver answers {@code -1} for its cells
     * (the stored record holds no fragment the id could name), exactly mirroring what {@code build}
     * publishes. Every other region's passable cells resolve to their kept component id (keep-all).
     *
     * @param passable  the SAME passable mask the stored record was built from (flood membership)
     * @param standable the SAME standable mask (the truly-uniform eligibility test)
     * @param water     the SAME water mask ({@code null} = provably dry — same contract as {@link #build})
     * @param G         grid side (a power of two ≤ {@link #MAX_G}); 16 at the leaf
     * @param seedCell  the bot's cell as a flat {@code (y<<2·gbits)|(z<<gbits)|x} index
     */
    public static int fragmentContaining(boolean[] passable, boolean[] standable, boolean[] water,
                                         int G, int seedCell) {
        return fragmentContaining(passable, standable, water, null, G, seedCell);
    }

    /** As above with the SAME climbable mask the stored record was built from ({@code null} = no climbables). */
    public static int fragmentContaining(boolean[] passable, boolean[] standable, boolean[] water,
                                         boolean[] climbable, int G, int seedCell) {
        final int cells = G * G * G;
        if (seedCell < 0 || seedCell >= cells || !passable[seedCell]) {
            return -1;
        }
        if (trulyUniform(passable, standable, water, climbable, cells)) {
            return -1; // build() emitted a uniform record — no fragment ids exist
        }

        final int gbits = Integer.numberOfTrailingZeros(G);
        final int gmask = G - 1;
        final int G2 = G * G;

        final int[] label = LABEL.get();
        final int[] queue = QUEUE.get();
        Arrays.fill(label, 0, cells, -1);

        int comp = 0;      // component id — mirrors build()'s kept counter (keep-all: kept == comp)
        int target = -1;   // id of the seed's component (once found), if within cap
        boolean collapsed = false;

        for (int seed = 0; seed < cells; seed++) {
            if (!passable[seed] || label[seed] != -1) continue;

            int head = 0, tail = 0;
            queue[tail++] = seed;
            label[seed] = comp;
            boolean containsTarget = false;

            while (head < tail) {
                int c = queue[head++];
                if (c == seedCell) containsTarget = true;
                int x = c & gmask;
                int z = (c >> gbits) & gmask;
                int y = c >> (gbits * 2);

                if (x > 0     && passable[c - 1]  && label[c - 1]  == -1) { label[c - 1]  = comp; queue[tail++] = c - 1; }
                if (x < gmask && passable[c + 1]  && label[c + 1]  == -1) { label[c + 1]  = comp; queue[tail++] = c + 1; }
                if (z > 0     && passable[c - G]  && label[c - G]  == -1) { label[c - G]  = comp; queue[tail++] = c - G; }
                if (z < gmask && passable[c + G]  && label[c + G]  == -1) { label[c + G]  = comp; queue[tail++] = c + G; }
                if (y > 0     && passable[c - G2] && label[c - G2] == -1) { label[c - G2] = comp; queue[tail++] = c - G2; }
                if (y < gmask && passable[c + G2] && label[c + G2] == -1) { label[c + G2] = comp; queue[tail++] = c + G2; }
            }

            if (comp < RegionFragments.MAX_FRAGMENTS) {
                if (containsTarget) target = comp;
            } else {
                collapsed = true;                    // over cap → the whole region collapses (no stored fragments)
            }
            comp++;
        }

        // A collapsed region stores fragmentCount 0, so any id we found is meaningless → fall back to centroid.
        return collapsed ? -1 : target;
    }

    /**
     * Mirrors {@link #build}'s truly-uniform fast-path predicate (§5.5 amended) from raw masks: floorless
     * (no standable cell), nothing to climb, no solid content (every cell passable), and a uniform medium (all-dry
     * or all-water). Early-exit scan — cold-path cost, cheaper than the flood it replaces when true.
     */
    private static boolean trulyUniform(boolean[] passable, boolean[] standable, boolean[] water,
                                        boolean[] climbable, int cells) {
        int waterCount = 0;
        for (int i = 0; i < cells; i++) {
            if (standable[i] || !passable[i]) return false; // floor or solid content ⇒ fragment path
            if (climbable != null && climbable[i]) return false; // a rung is footing ⇒ fragment path
            if (water != null && water[i]) waterCount++;
        }
        return waterCount == 0 || waterCount == cells;      // uniform medium (all-dry or all-water)
    }

    private static boolean anyClimbable(boolean[] climbable, int cells) {
        if (climbable == null) return false;
        for (int i = 0; i < cells; i++) {
            if (climbable[i]) return true;
        }
        return false;
    }

    /**
     * Label <b>every</b> cell with its kept fragment id in one flood — the whole-region form of
     * {@link #fragmentContaining}, for callers that will query many cells of the same region (the goal
     * dig-flood's per-build label slabs). After this returns, {@code out[i]} equals what
     * {@code fragmentContaining(passable, standable, water, G, i)} would return for every cell {@code i}: the
     * kept id (0..{@link RegionFragments#MAX_FRAGMENTS}-1) of the passable component containing {@code i}
     * (keep-all — every component is a fragment), or {@code -1} for a non-passable cell, or — matching the
     * single-target resolver's contract — for <b>every</b> cell when the region over-flowed the fragment cap
     * OR is TRULY uniform (build()'s §5.5-amended fast path; either way the stored record holds no
     * fragments, so no id is meaningful). Same deterministic flood order, same {@code kept} counter as
     * {@link #build}, so the ids are byte-identical to the stored record's.
     *
     * <p>Reuses the same thread-local {@link #LABEL}/{@link #QUEUE} scratch as {@link #build} (single-threaded
     * per thread, like every other entry point here); the {@code out} slab is caller-owned. Cost is one flood of
     * the region — the same bill as ONE {@code fragmentContaining} call, amortized over all 4096 cells.
     *
     * @param passable  the SAME passable mask the stored record was built from (flood membership)
     * @param standable the SAME standable mask (the truly-uniform eligibility test)
     * @param water     the SAME water mask ({@code null} = provably dry — same contract as {@link #build})
     * @param G         grid side (a power of two ≤ {@link #MAX_G}); 16 at the leaf
     * @param out       caller-owned slab of at least {@code G³} cells, fully overwritten
     */
    public static void labelAll(boolean[] passable, boolean[] standable, boolean[] water, int G, byte[] out) {
        labelAll(passable, standable, water, null, G, out);
    }

    /** As above with the SAME climbable mask the stored record was built from ({@code null} = no climbables). */
    public static void labelAll(boolean[] passable, boolean[] standable, boolean[] water, boolean[] climbable,
                                int G, byte[] out) {
        final int cells = G * G * G;
        Arrays.fill(out, 0, cells, (byte) -1);
        if (trulyUniform(passable, standable, water, climbable, cells)) {
            return; // build() emitted a uniform record — fragmentContaining answers -1 everywhere
        }

        final int gbits = Integer.numberOfTrailingZeros(G);
        final int gmask = G - 1;
        final int G2 = G * G;

        final int[] label = LABEL.get();
        final int[] queue = QUEUE.get();
        Arrays.fill(label, 0, cells, -1);

        int comp = 0;      // component id — mirrors build()'s kept counter (keep-all: kept == comp)
        boolean collapsed = false;

        for (int seed = 0; seed < cells; seed++) {
            if (!passable[seed] || label[seed] != -1) continue;

            int head = 0, tail = 0;
            queue[tail++] = seed;
            label[seed] = comp;

            while (head < tail) {
                int c = queue[head++];
                int x = c & gmask;
                int z = (c >> gbits) & gmask;
                int y = c >> (gbits * 2);

                if (x > 0     && passable[c - 1]  && label[c - 1]  == -1) { label[c - 1]  = comp; queue[tail++] = c - 1; }
                if (x < gmask && passable[c + 1]  && label[c + 1]  == -1) { label[c + 1]  = comp; queue[tail++] = c + 1; }
                if (z > 0     && passable[c - G]  && label[c - G]  == -1) { label[c - G]  = comp; queue[tail++] = c - G; }
                if (z < gmask && passable[c + G]  && label[c + G]  == -1) { label[c + G]  = comp; queue[tail++] = c + G; }
                if (y > 0     && passable[c - G2] && label[c - G2] == -1) { label[c - G2] = comp; queue[tail++] = c - G2; }
                if (y < gmask && passable[c + G2] && label[c + G2] == -1) { label[c + G2] = comp; queue[tail++] = c + G2; }
            }

            if (comp < RegionFragments.MAX_FRAGMENTS) {
                // The queue holds exactly this component's cells (0..tail) — stamp them with the kept id.
                for (int q = 0; q < tail; q++) out[queue[q]] = (byte) comp;
            } else {
                collapsed = true;                    // over cap → the whole region collapses (no stored fragments)
            }
            comp++;
        }

        if (collapsed) {
            Arrays.fill(out, 0, cells, (byte) -1);   // fragmentContaining answers -1 everywhere when collapsed
        }
    }

    /** Accumulate cell {@code (u,v)} into face {@code f}'s bbox. */
    private static void accFace(int f, int u, int v, int[] minU, int[] maxU, int[] minV, int[] maxV) {
        if (u < minU[f]) minU[f] = u;
        if (u > maxU[f]) maxU[f] = u;
        if (v < minV[f]) minV[f] = v;
        if (v > maxV[f]) maxV[f] = v;
    }

    /** A count as a fraction-of-cells nibble (0..15). */
    public static int nibbleFraction(int count, int cells) {
        if (cells <= 0) return 0;
        int n = Math.round((float) count * 15f / cells);
        return n < 0 ? 0 : Math.min(15, n);
    }

    /**
     * Mean SOLID-cell NavBlock hardness packed to a nibble (0..15) — the mine-edge cost scale. Step 2 so
     * stone (per-cell ≈ 8) maps to {@link #STONE_HARDNESS_NIBBLE} (4), deepslate (~15) to ~8, with very hard
     * blocks (obsidian/bedrock) saturating at 15. S3-tunable; only ordinal correctness is required.
     */
    public static int avgSolidHardnessNibble(long hardnessSumSolid, int solidCount) {
        if (solidCount <= 0) return 0;
        float avg = (float) hardnessSumSolid / solidCount;
        int b = Math.round(avg / 2f);
        return b < 0 ? 0 : Math.min(15, b);
    }
}
