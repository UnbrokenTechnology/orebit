package com.orebit.mod.worldmodel.hpa;

import java.util.Arrays;

/**
 * The connectivity record for one HPA* region under the <b>fragment model</b> (HPA-FRAGMENTS.md §2, §5) —
 * the replacement for the lossy single-center-node representation ({@link LeafCostComputer}'s six
 * face→center buckets, {@code CostPyramid}'s 12 face-bytes).
 *
 * <h2>What a fragment is (typed-fragments model, DESIGN-typed-fragments.md §1–§2)</h2>
 * An abstract node is {@code (region, fragment)}, where a <b>fragment</b> is one maximal 6-connected
 * component of the region's <i>passable</i> cells — <b>ALL</b> components are kept (the old occupiability
 * filter became a per-fragment type computation; see {@link FragmentBuilder}). A region contributes one node
 * per fragment: usually 1 (open terrain or solid rock), a handful in caves. Same fragment → cheap-pathable
 * (walk/swim, no mining); different fragments → an expensive intra-region mine edge. The region graph is
 * therefore always fully connected (a sealed region just routes through a dig), so there is no disconnected
 * FAIL.
 *
 * <h2>Fragment types (2 independent bits per fragment — NOT a partition)</h2>
 * <ul>
 *   <li><b>W — {@link #typeW hasWater}</b>: the component contains ≥1 water cell. {@code W ⇒} swim-priced
 *       transit downstream (swim &lt; walk).</li>
 *   <li><b>S — {@link #typeS surfaceable}</b>: ∃ a component cell whose FOOTING is (standable floor
 *       directly below <b>OR</b> water at the cell) AND whose HEADROOM is <b>air-only</b> — the cell above
 *       is passable and NOT water (grid-top stays optimistic-open). Dry land (floor + air above) → S;
 *       open-ocean surface (water cell + air above — tread and breathe) → S; submerged floor → ¬S; sealed
 *       underwater pocket → ¬S·W; pure air → ¬S·¬W.</li>
 * </ul>
 * Media mixes live INSIDE one fragment (no medium-splitting); ¬S·W is the future breath model's
 * committed-transit corridor class. Types are existence claims — path/state-dependence (2-deep sprint-swim
 * initiation etc.) stays at the block tier.
 *
 * <h2>Region kind (HPA-FRAGMENTS.md §2.3; DESIGN-typed-fragments.md §5.5, amended)</h2>
 * A region is one of three uniform kinds (no fragment records) only when it is TRULY uniform:
 * <ul>
 *   <li>{@link #KIND_SOLID} — no passable cells: mine straight through (cost from
 *       {@link #avgSolidHardness}).</li>
 *   <li>{@link #KIND_AIR} — fully-passable, provably DRY box (every cell air): a one-way down
 *       chute (fall in/out cheap, pillar up dear), unless {@link #groundBelow} says its bottom cells have
 *       ground under them, in the region below: then the bot can walk across. Kind is exact by
 *       construction — AIR IMPLIES no water.</li>
 *   <li>{@link #KIND_WATER} — floorless, fully-passable, ALL-water box: symmetric swim. Kind IMPLIES
 *       water; ¬S is genuinely correct (a fully-submerged cube's surface lives in the leaf above).</li>
 * </ul>
 * Every other floorless leaf (mixed media, or any solid content — pillars/walls over void) takes the
 * fragment path and carries EXACT per-fragment types: an ocean-surface leaf is one fragment
 * {@code {S,W}}; a wall-bisected air leaf is components with honest disjoint footprints (previously a
 * blind uniform-AIR). The v5 any-water⇒WATER rule and the interim majority-vote scheme are both gone.
 * {@link #KIND_MIXED} is the only kind that carries fragment records. A MIXED region with
 * {@link #fragmentCount()}{@code == 0} is a <b>collapsed / uniform-mass</b> region: either a coarse merge
 * found no passable item (mine-through mass → {@link #isCollapsed()}{@code == false}; under keep-all a leaf
 * with passable cells always keeps ≥1 fragment, so honestly-zero is coarse-only) or the component count
 * exceeded the {@value #MAX_FRAGMENTS} cap ({@link #isCollapsed()}{@code == true}).
 * In both cases the crossing cost is derived from {@link #passFrac} at query time (S3) — more air ⇒ cheaper.
 * The persisted form keeps the two apart via the {@link #FRAGMENT_COUNT_COLLAPSED} count-field sentinel
 * (modeled on the block tier's depth-nibble "0..14 exact, 15 = more" precedent), so a save/load cycle
 * round-trips {@link #isCollapsed()} honestly.
 *
 * <h2>Storage (HPA-FRAGMENTS.md §5; DESIGN-typed-fragments.md §5.3–§5.4)</h2>
 * On disk a region is a sub-byte {@code CostCodec} bitstream (S2); in RAM it is the convenient
 * struct-of-arrays below (favour-cpu-over-ram, like {@link CostPyramid}'s not-bit-packed rows). The bit
 * widths the on-disk form targets are: {@code kind} 2, {@code avgSolidHardness} 4 (AIR has no solid cells
 * and stores {@link #groundBelow} there instead; uniform kinds STOP here — 6 bits); for MIXED: {@code passFrac} 4,
 * {@code fragmentCount} 6 (0 = honestly-zero, 1..{@value #MAX_FRAGMENTS} exact,
 * {@value #FRAGMENT_COUNT_COLLAPSED} = the collapsed sentinel); then per fragment a 6-bit {@code faceMask},
 * 2 type bits (S, W), and, per set face, a 2-byte footprint (a 2D bbox on the face's two in-face axes,
 * 4 bits per min/max). In RAM the type bits ride a parallel {@code byte[]} beside {@code faceMask} (house
 * style: parallel struct-of-arrays, sized to the cap). Uniform records carry no type bits — their kind
 * already implies W exactly (WATER ⇒ water, AIR ⇒ dry) and never claims S (a fully-submerged cube's
 * surface lives in the leaf above; the S signal is authoritative on MIXED records' fragments). <b>No costs
 * are stored</b> — every edge cost is derived per expansion (HPA-FRAGMENTS.md §2.2).
 *
 * <h2>Faces &amp; in-face axes (canonical {@link RegionAddress} order)</h2>
 * <pre>0 = -X   1 = +X   2 = -Y   3 = +Y   4 = -Z   5 = +Z</pre>
 * A face's footprint is a 2D bbox on its two in-face axes {@code (u, v)}:
 * <pre>
 *   ±X faces (0,1): u = Y, v = Z
 *   ±Y faces (2,3): u = X, v = Z
 *   ±Z faces (4,5): u = X, v = Y
 * </pre>
 *
 * <h2>House style</h2>
 * A reusable mutable container: {@link FragmentBuilder} resets and fills one of these per region with no
 * per-cell allocation; the parallel {@code byte[]}/{@code int[]} arrays are sized once to the cap. Pure data
 * + bit math — <b>no Minecraft imports</b> (the MC read lives in {@link FragmentLeafComputer}).
 */
public final class RegionFragments {

    // ---- Region kind (2 bits) — single source of truth, region-level (HPA-FRAGMENTS.md §2.3, §5) -------
    /** Carries fragment records (the only non-uniform kind). {@code fragmentCount==0} ⇒ collapsed mass. */
    public static final int KIND_MIXED = 0;
    /** Fully solid — mine straight through; no fragments. */
    public static final int KIND_SOLID = 1;
    /** All air, provably DRY — one-way down chute unless {@link #groundBelow}; no fragments. */
    public static final int KIND_AIR = 2;
    /** Floorless with ANY water — symmetric swim; no fragments. */
    public static final int KIND_WATER = 3;

    /**
     * Hard cap on fragments per region (HPA-FRAGMENTS.md §3, §5). Over-cap ⇒ collapse. Real fragment ids are
     * {@code 0..MAX_FRAGMENTS-1} = 0..60 in the 6-bit id space, and the top of that space is reserved for
     * SEARCH SENTINELS — so any id {@code >= MAX_FRAGMENTS} is never a real fragment:
     * <ul>
     *   <li><b>61 = {@code RegionPathfinder.CORNER_FRAG}</b> — the corner-cut virtual fragment
     *       (DESIGN-region-corner-crossing-v2.md §4.3, R6): the chain node an optimistic corner crossing
     *       routes through. TWO-SIDED — it appears in the "to" field on the intermediate hop and in the
     *       from-field one hop later, which is why it cannot reuse either one-sided sentinel below (§1).</li>
     *   <li><b>62 = {@code RegionPathfinder.VIRTUAL_START_FRAG}</b> — the search ROOT's from-fragment (the
     *       bot's own fragment has no predecessor), and every reverse/virtual node whose from-fragment is
     *       not load-bearing.</li>
     *   <li><b>63 = {@code RegionPathfinder.VIRTUAL_GOAL_FRAG}</b> — the search-only virtual goal node.</li>
     * </ul>
     * <b>A sentinel means the SAME thing in both 6-bit fields of the node key</b> (fragment id, bits 49-54;
     * from-fragment, bits 58-63), and that is deliberate: a fragment id becomes a from-fragment one hop
     * later, so a value that meant different things per field would be read wrong the moment the search
     * walked through it. ({@code isVirtualStart}/{@code isVirtualGoal}/{@code isCornerCut} all take a bare
     * {@code int} with nothing to say which field it came from — the shared meaning is what makes that
     * safe.)
     *
     * <p>The cap was 62 until the corner-cut sentinel took id 61 (2026-08-28, R6/R7 — one fewer fragment
     * before collapse, owner-accepted). It is not 63 because the persisted 6-bit fragment-count field spends
     * 63 on the {@link #FRAGMENT_COUNT_COLLAPSED} sentinel — a COUNT-field value, a different space again;
     * on-wire counts 62 (the old cap) and 63 are both non-count codepoints now, and
     * {@code CostCodec.unpackRegion} absorbs a legacy over-cap count as CAP-COLLAPSED (the region
     * survives, priced from {@code passFrac} — deliberately NOT a bad-shard rejection; see the guard's
     * own comment).
     */
    public static final int MAX_FRAGMENTS = 61;

    /**
     * Persisted-count-field sentinel (the on-wire {@code fragmentCount} value, NOT a fragment id and NOT an
     * in-RAM count): 63 = "cap-collapsed" ({@link #isCollapsed()}{@code == true} — the occupiable component
     * count exceeded {@link #MAX_FRAGMENTS}, a spongey mess crossed via {@link #passFrac}). This frees
     * {@code 0} to honestly mean "zero kept fragments" (occupiability-stripped / coarse no-passable-item
     * mass, {@code collapsed == false}). In RAM a collapsed record still carries {@code fragmentCount == 0};
     * only {@code CostCodec.packRegion}/{@code unpackRegion} speak the sentinel. Modeled on the depth-nibble
     * precedent — which this comment used to state wrongly as "0..14 exact, 15 = more than 14". The real
     * nibble ({@code TraversalGrid}) is <b>0..13 exact, 14 = saturated/proven-none, 15 = UNKNOWN/no-claim</b>;
     * the borrowed idea is only "reserve a top codepoint so 0 keeps its honest meaning".
     */
    public static final int FRAGMENT_COUNT_COLLAPSED = 63;

    /** Sentinel returned by {@link #footprint(int, int)} for a face the fragment does not touch. */
    public static final int NO_FACE = -1;

    // ---- Per-fragment type bits (DESIGN-typed-fragments.md §2) ----------------------------------------
    /** S — <b>surfaceable</b>: ∃ a component cell with footing (standable floor below OR water at the cell)
     *  and air-only headroom (cell above passable and NOT water; grid-top optimistic-open). */
    public static final int TYPE_S = 1;
    /** W — <b>hasWater</b>: the component contains ≥1 water cell (⇒ swim-priced transit downstream). */
    public static final int TYPE_W = 2;

    // ---- Region header --------------------------------------------------------------------------------
    private int kind;
    /** Mean quantized hardness over the region's SOLID cells, packed to a nibble (0..15). The mine-edge cost. */
    private int avgSolidHardness;
    /** Passable-cell fraction, packed to a nibble (0..15). The collapsed/uniform crossing cost. */
    private int passFrac;
    /** {@link #KIND_AIR} only: some bottom cell has standable ground directly under it, in the region below. */
    private boolean groundBelow;
    /** Real fragment records present (0..{@value #MAX_FRAGMENTS}); 0 with {@link #KIND_MIXED} ⇒ uniform mass. */
    private int fragmentCount;
    /** True iff the passable-component count exceeded {@value #MAX_FRAGMENTS} (distinguishes over-cap from 0);
     *  persisted via the {@link #FRAGMENT_COUNT_COLLAPSED} count-field sentinel. */
    private boolean collapsed;
    /** The flood grid side this record was built at ({@code G}); 16 at the leaf (HPA-FRAGMENTS.md §3.1). */
    private int gridSize;

    // ---- Per-fragment records (struct-of-arrays, sized to the cap) -------------------------------------
    /** Which of the 6 faces each fragment reaches (6-bit mask, bit f = face f). */
    private final byte[] faceMask = new byte[MAX_FRAGMENTS];
    /** Per-fragment type bits ({@link #TYPE_S}|{@link #TYPE_W}) — the parallel array beside {@code faceMask}. */
    private final byte[] types = new byte[MAX_FRAGMENTS];
    /**
     * Packed footprint per {@code (fragment, face)} = {@code [frag*6 + face]}: four nibbles
     * {@code (minU<<12)|(maxU<<8)|(minV<<4)|maxV}, or {@link #NO_FACE} when the face bit is clear. Valid only
     * where {@link #touchesFace}.
     */
    private final int[] footprint = new int[MAX_FRAGMENTS * 6];

    /** Cells in a leaf-scale label slab ({@link RegionAddress#LEAF_SIZE 16}³ — labels are leaf-only). */
    private static final int LEAF_CELLS = RegionAddress.LEAF_SIZE * RegionAddress.LEAF_SIZE * RegionAddress.LEAF_SIZE;

    /**
     * Per-cell kept-fragment label slab ({@code (ly<<8)|(lz<<4)|lx} index; kept id or {@code -1} — the exact
     * {@link FragmentBuilder#labelAll} contract), emitted by the leaf build's own flood
     * (label-slab membership). Lazily allocated on the first multi-fragment build and reused
     * across rebuilds; {@link #labeled} gates whether the current content is valid (a rebuild that drops to
     * ≤1 fragment, collapses, or a hand-seeded record leaves it {@code false}).
     */
    private byte[] labels;
    private boolean labeled;

    /** Reset to an empty record at flood grid side {@code G} (clears all fragments). */
    void reset(int G) {
        this.kind = KIND_MIXED;
        this.avgSolidHardness = 0;
        this.passFrac = 0;
        this.groundBelow = false;
        this.fragmentCount = 0;
        this.collapsed = false;
        this.gridSize = G;
        this.labeled = false;
        Arrays.fill(faceMask, (byte) 0);
        Arrays.fill(types, (byte) 0);
        Arrays.fill(footprint, NO_FACE);
    }

    // ---- Package-private setters (FragmentBuilder) -----------------------------------------------------

    void setKind(int kind) { this.kind = kind; }
    void setAvgSolidHardness(int nibble) { this.avgSolidHardness = nibble; }
    void setGroundBelow(boolean g) { this.groundBelow = g; }
    void setPassFrac(int nibble) { this.passFrac = nibble; }
    void setFragmentCount(int n) { this.fragmentCount = n; }
    void setCollapsed(boolean c) { this.collapsed = c; }

    /** The label slab to write into (allocating it on first touch) — {@link FragmentBuilder#build} only;
     *  content is not published until {@link #setLabeled}. Leaf-scale ({@value #LEAF_CELLS} cells). */
    byte[] labelScratch() {
        if (labels == null) labels = new byte[LEAF_CELLS];
        return labels;
    }

    /** Publish/retract the label slab (set by {@link FragmentBuilder#build} after the flood decides). */
    void setLabeled(boolean l) { this.labeled = l; }

    /** Record one fragment's faces + packed footprints. {@code packed[face]} = {@link #NO_FACE} when unset.
     *  Resets the fragment's type bits to 0 — set them via {@link #setFragmentTypes} afterwards. */
    void setFragment(int frag, int faceMaskBits, int[] packedByFace) {
        this.faceMask[frag] = (byte) faceMaskBits;
        this.types[frag] = 0;
        int base = frag * 6;
        for (int f = 0; f < 6; f++) {
            this.footprint[base + f] = ((faceMaskBits >> f) & 1) != 0 ? packedByFace[f] : NO_FACE;
        }
    }

    /** Record one fragment's type bits ({@link #TYPE_S}|{@link #TYPE_W}). */
    void setFragmentTypes(int frag, int typeBits) {
        this.types[frag] = (byte) (typeBits & (TYPE_S | TYPE_W));
    }

    // ---- Public accessors -----------------------------------------------------------------------------

    /** Region kind ({@link #KIND_MIXED}/{@link #KIND_SOLID}/{@link #KIND_AIR}/{@link #KIND_WATER}). */
    public int kind() { return kind; }

    /** Mean solid-cell hardness as a nibble (0..15) — the intra-region mine-edge cost scale. */
    public int avgSolidHardness() { return avgSolidHardness; }

    /**
     * An all-air region the bot can nevertheless walk across: the ground is the top layer of the region below
     * (flat land at y 31, 47, 63). Always {@code false} for the other kinds, whose fragments carry
     * {@link #TYPE_S} instead.
     */
    public boolean groundBelow() { return groundBelow; }

    /** Air with nothing to stand on: a bot that cannot place can only fall into it. */
    public boolean isFloorlessAir() { return kind == KIND_AIR && !groundBelow; }

    /** Passable-cell fraction as a nibble (0..15) — the collapsed/uniform crossing cost scale. */
    public int passFrac() { return passFrac; }

    /** Number of real fragment records (0..{@value #MAX_FRAGMENTS}); 0 ⇒ uniform mass for a MIXED region. */
    public int fragmentCount() { return fragmentCount; }

    /** True iff this region collapsed because its passable-component count exceeded the cap. */
    public boolean isCollapsed() { return collapsed; }

    /** The flood grid side ({@code G}) this record was built at (16 at the leaf). */
    public int gridSize() { return gridSize; }

    /** True iff this is a uniform kind (SOLID/AIR/WATER) — no fragment records by construction. */
    public boolean isUniform() { return kind != KIND_MIXED; }

    /**
     * The per-cell kept-fragment label slab this record's own build flood emitted, or {@code null} when none
     * is valid (uniform / collapsed / ≤1 kept fragment / hand-seeded record / coarse level). Index
     * {@code (ly<<8)|(lz<<4)|lx}; value = kept id (0..{@value #MAX_FRAGMENTS}-1) or {@code -1} for a cell in
     * no kept fragment — byte-identical to {@link FragmentBuilder#fragmentContaining}'s per-cell answers.
     * <b>Mutable with the record</b> (a leaf rebuild overwrites in place, single-threaded on the
     * tick/maintenance thread): consumers that outlive the build tick must COPY, not alias
     * ({@code RegionCostField.bakeSlabs} does).
     */
    public byte[] labels() { return labeled ? labels : null; }

    /** The 6-bit face mask of fragment {@code frag} (bit f set ⇒ it reaches face f). */
    public int faceMask(int frag) { return faceMask[frag] & 0x3F; }

    /** Whether fragment {@code frag} reaches face {@code f} (0..5). */
    public boolean touchesFace(int frag, int f) { return (faceMask[frag] & (1 << f)) != 0; }

    /** Fragment {@code frag}'s raw type bits ({@link #TYPE_S}|{@link #TYPE_W}) — one mask read (hot path). */
    public int typeBits(int frag) { return types[frag] & (TYPE_S | TYPE_W); }

    /** S — whether fragment {@code frag} is <b>surfaceable</b> (see {@link #TYPE_S}). */
    public boolean typeS(int frag) { return (types[frag] & TYPE_S) != 0; }

    /** W — whether fragment {@code frag} contains water (see {@link #TYPE_W}). */
    public boolean typeW(int frag) { return (types[frag] & TYPE_W) != 0; }

    /**
     * The packed footprint of fragment {@code frag} on face {@code f}, or {@link #NO_FACE} if it does not
     * touch that face. Decode with {@link #footprintMinU}/{@link #footprintMaxU}/{@link #footprintMinV}/
     * {@link #footprintMaxV}.
     */
    public int footprint(int frag, int f) { return footprint[frag * 6 + f]; }

    /** Min of the face's first in-face axis ({@code u}) — see the class Javadoc for the per-face {@code (u,v)}. */
    public static int footprintMinU(int packed) { return (packed >> 12) & 0xF; }
    /** Max of the face's first in-face axis ({@code u}). */
    public static int footprintMaxU(int packed) { return (packed >> 8) & 0xF; }
    /** Min of the face's second in-face axis ({@code v}). */
    public static int footprintMinV(int packed) { return (packed >> 4) & 0xF; }
    /** Max of the face's second in-face axis ({@code v}). */
    public static int footprintMaxV(int packed) { return packed & 0xF; }

    /** Pack a footprint bbox (each coord 0..15) into the {@code int} form stored per {@code (fragment, face)}. */
    public static int packFootprint(int minU, int maxU, int minV, int maxV) {
        return ((minU & 0xF) << 12) | ((maxU & 0xF) << 8) | ((minV & 0xF) << 4) | (maxV & 0xF);
    }

    /**
     * A cheap content hash over everything the record carries (kind, header nibbles, and every active
     * fragment's faceMask + per-face footprint). Used by {@link PyramidMerger#mergeUpFragments} for the
     * design's "stop the moment a level's output is unchanged" damping (HPA-FRAGMENTS.md §6.5): if a parent's
     * recompute leaves its signature identical, nothing above it can change, so the walk stops. Order-stable and
     * allocation-free.
     */
    public long contentSignature() {
        long h = 1125899906842597L; // FNV-ish seed
        h = h * 31 + kind;
        h = h * 31 + avgSolidHardness;
        h = h * 31 + passFrac;
        h = h * 31 + (groundBelow ? 1 : 0);
        h = h * 31 + fragmentCount;
        h = h * 31 + (collapsed ? 1 : 0);
        for (int frag = 0; frag < fragmentCount; frag++) {
            h = h * 31 + (faceMask[frag] & 0x3F);
            h = h * 31 + (types[frag] & (TYPE_S | TYPE_W));
            int base = frag * 6;
            for (int f = 0; f < 6; f++) {
                h = h * 31 + footprint[base + f];
            }
        }
        return h;
    }
}
