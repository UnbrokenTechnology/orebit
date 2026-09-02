# DESIGN — Region corner crossing (optimistic emission) — CONDENSED

**Status: IMPLEMENTED 2026-08-29.** The cross-region chain, the §4.9 L1+ merge, R30's re-merge and the
§5.1 instrumentation are all live; `regioncorner.walkin` AND the vertical pin `regioncornerY.walkin` are
GREEN with the full course family at baseline. **STILL OPEN: §9's ten implementation amendments A1–A10
are PENDING OWNER RATIFICATION** (I3/I4 especially), the far-goal card (§6) is DEFERRED, and
**I3 and I4 remain open questions** — I4 *blocks* the §4.9 L0 site, which has not shipped.

This doc has been condensed: the mechanism now lives in the code Javadoc that cites these anchors. What
survives here is what code cannot carry — the problem statement, the **rejected alternatives and why**,
the owner rulings ledger, the pending amendments, the measured perf, and the open questions.

**v1 of this doc (`DESIGN-region-corner-crossing.md`) was DELETED 2026-09-02 and does not exist.**
Everything it carried is reproduced here. The one thing worth restating: *why its R8 was rejected* —
emitting a corner crossing ONLY when a block-tier movement is proven over the NavGrid is
unimplementable, because the NavGrid is resident only near the bot, so proof-gating fails CLOSED at
distance and deadlocks (§3/X5). v2 emits optimistically from region-tier facts and relies on
invalidation instead. **Do not re-propose the proof-scan — the residency argument kills it.**

**Where the code lives now:**
- `pathfinding/regionpathfinder/RegionPathfinder.java` — `CORNER_FRAG` (61), `isCornerFrag`, the corner
  short-circuit at the top of `expandNode`, the §4.1 precondition enumerator (`footprintReachesExtreme`,
  `faceRouteExists`, `edgeRouteExists`, `cornerAnchor`), the direct `D → A` field relax,
  `LAST_CORNER_STATS` / `lastCornerStats()` (§5.1)
- `pathfinding/regionpathfinder/RegionPathPlan.java` — `NO_PORTAL` on corner steps, `collapsedHopKeys`
  (the §4.6 corner-run collapse), `splice`'s R40 assertion, `reconstructFragments`' trailing-run trim
- `pathfinding/regionpathfinder/HierarchicalRegionPlan.java` — `handDown`/`extendL0` forward/backward
  walks (R37), `blameTubeConfined`'s collapse (A4), `onBlocked`'s record gate
- `pathfinding/PathPlan.java` — `blameHop`/`blockedHop` (the diagonal blame key)
- `pathfinding/WindowTargeting.java` — the R41b free-fall scan, the A5 CENTER-fallback forward walk
- `worldmodel/hpa/PyramidMerger.java` — the §4.9 L1+ corner union + R30's re-merge
- `worldmodel/hpa/RegionCrossingMemory.java` — `evictCoarseTouching` (A7); `worldmodel/hpa/CostPyramid.java`,
  `HpaMaintenance.java` — the §4.10 consult/split wiring
- `worldmodel/hpa/RegionFragments.java` — `MAX_FRAGMENTS = 61`
- `worldmodel/persistence/CostPyramidCodec.java` — the `>= MAX_FRAGMENTS` invalidation-row filter (R28);
  `CostCodec.unpackRegion`'s legacy over-cap decode (A6)
- Tests: `CornerCrossingSearchTest`, `CornerVertexSearchTest`, `CornerSkeletonBoundaryTest`,
  `CornerBlameTest`, `PyramidMergerTest` (§4.9 corner unions + I2)

**Terminology.** A *diagonal* move here is **any block-tier movement that changes more than one axis in a
single step** — not merely the `Diagonal` movement class. §2.1 enumerates the set.

**All `file:line` / bit facts below were verified 2026-08-28 and will drift.**

---

## §0 The problem — it fails CLOSED

The block tier can walk a route the region tier calls unreachable, and the two-tier driver refuses to
move at all. Convicted on a 1-wide diagonal stone chain (the `diag1` fixture; `orebit-diag1` datapack
rebuilds it in-game via `/function orebit:diag1`). Block-tier A\* returns a clean 11-waypoint path; the
region trace says `skeleton: NONE`.

The chain steps `(143,·,143) → (144,·,144)`: **both** the x and z region boundaries at once
(`RegionAddress.LEAF_SIZE == 16`), so it moves corner-to-corner from region `(8,13,8)` to `(9,13,9)` and
enters neither orthogonal neighbour. Region adjacency is strictly 6-face, so no edge exists for that hop;
the two corner-adjacent regions are pure air and the bot cannot place, so there is no route through them
either. Region A\* FAILs, the skeleton is NONE, and the bot never leaves its spawn block.

**A total refusal — the worst failure mode** — and invisible in open terrain, where a face-adjacent
alternative always exists. It bites only on genuinely 1-wide diagonal structures: ridges, bridges, ledge
chains. Pinned by `ParkourCourse.regionCornerPin()` (`regioncorner.walkin`).

### §0.1 The alignment arithmetic (and its trap)

For a `(+1,+1)` chain from `(bx,bz)` the x boundary is crossed at step `(16 - bx%16) % 16` and the z
boundary at `(16 - bz%16) % 16`. **They coincide exactly when `bx % 16 == bz % 16`** — 1 chain in 16.
`(60,138)` crosses at steps 4 and 6 (two FACE crossings, passes); `(138,138)` crosses at step 6 twice
(one CORNER crossing, fails).

**Caveat — that formula assumes a floor-mod.** Java's `%` truncates (`-18 % 16 == -2`) while region
indexing floor-divides (`-18 >> 4 == -2`), so `(16 - bx%16) % 16` is wrong for negative coordinates. The
`bx % 16 == bz % 16` conclusion survives (both sides use the same truncating mod), but
`regionCornerPin()` deliberately sits at a NEGATIVE base — **re-derive an off-grid fixture from `>> 4`,
not from the printed step formula.** `ParkourCourse.addDiagTrial` nudges diagonal tiles off the
degeneracy so the `diag` cards test diagonal *parkour*; `regionCornerPin()` pins the degeneracy on
purpose.

### §0.2 The gap is not an L0 phenomenon — the roll-up reproduces it at every level

`PyramidMerger.mergeUpFragments` builds each parent fragment by union-finding child items across shared
faces, and the adjacency test is `if (xor != 1 && xor != 2 && xor != 4) continue;` — **corner-adjacent
children are never unioned.** The same 6-face assumption that creates the gap in the search graph is
baked into the roll-up: a parent whose only connection between two child masses is a corner step gets
**two fragments where the world has one connected component**, and the parent skeleton must then cross
between two fragments of the *same* region (the intra-region "mine-sibling" edge — geometrically false,
hardness-priced, unpayable by a bot that cannot break).

**I2 CONFIRMED 2026-08-29** (headless `PyramidMerger` property test): the corner parent-split is real
under the 6-face union. Two consequences: (1) **the coarse levels DO see the gap**, so a far goal past a
corner fails closed at the top and the bot never approaches — this is what closes §3's deadlock argument;
(2) the corner cut needs a second form connecting two fragments of the *same* region, which is not a
crossing at all but a **MERGE** (R27, §4.9). Note the §0.1 rarity bounds only the *cross-region* case —
**the parent split needs no alignment at all**: every L0 corner crossing produces one, at every ancestor
level.

---

## §1 Why the obvious fixes are closed

**Widening region adjacency to 10 or 26 directions is not affordable.** The A\* node key is exactly 64
bits with **zero** spare:

| Bits | Width | Field | Occupancy |
|---|---|---|---|
| 0–4 | 5 | `ry` | full (0..31 leaf Y-regions) |
| 5–26 | 22 | `rz` | full |
| 27–48 | 22 | `rx` | full |
| 49–54 | 6 | fragment id ("to") | 0..60 real, 61 `CORNER_FRAG`, 62 vacant-not-spendable, 63 `VIRTUAL_GOAL_FRAG` |
| 55–57 | **3** | `entryFace` | 0..5 faces, 6 `ENTRY_START`, 7 `ENTRY_INTERIOR` — **all eight spent** |
| 58–63 | 6 | `fromFrag` | 0..60 real, 61 `CORNER_FRAG`, 62 `VIRTUAL_START_FRAG`, 63 vacant-not-spendable |

**State vacancy and spendability separately — this has been misread twice.** Both pre-existing sentinels
are **one-sided** (62 occurs only in `fromFrag`: you never traverse TO the start; 63 only in the "to"
field: V is terminal), so each leaves a genuine vacancy in the *other* field. That vacancy is real and
still not spendable, for two reasons:

1. **Identity must be field-independent.** A fragment id *becomes* a from-fragment one hop later, and
   `isVirtualStart(int)` / `isVirtualGoal(int)` take a bare `int`. **A sentinel means the SAME thing in
   every field and every position.**
2. **The corner cut is two-sided.** `(B, CORNER, …)` puts the id in the "to" field and the next expansion
   stamps that same id into `D`'s `fromFrag`. It needs a codepoint vacant in **both** fields.

So §4.3 *takes* a codepoint by shrinking `MAX_FRAGMENTS` rather than finding an unclaimed one.

**Why `entryFace` exists at all:** it compresses the "from" region's 49-bit ID into 3 bits, which works
only because its value is relative to the already-encoded "to" region. **That inference must be UNIQUE**,
and it is load-bearing twice: the node-identity split that lets a blamed approach be retried through a
different predecessor (`NOTES-region-tier.md` §1.1), and the approach-into-V blame key, rebuilt from the
skeleton alone. An encoding that lets two predecessors mint the same key does not fail loudly — it
silently blames the wrong approach. This kills the direct-diagonal edge (§4.7/X1). Beyond the key, `6` is
structural in `RegionFragments.footprint[MAX_FRAGMENTS*6]`, in `faceMask`'s 6 bits inside a `byte`, in the
persisted `CostCodec` record, and in `f < 6` loops across `RegionPathfinder`, `FragmentBuilder`,
`InvalidationRollup` and `PyramidMerger`.

**A raw block search without a skeleton is rejected** (owner, 2026-08-24): without a skeleton there are no
sub-goals and the whole two-tier design collapses; unbounded for far goals.

**A blanket "retry admitting corner steps on FAIL" is rejected** (owner, 2026-08-24): a far-goal FAIL can
span thousands of region hops, and admitting corners on all of them produces impossible bee-lines that
must then be continuously invalidated. §4.1's preconditions are what keep this design on the right side
of that line.

---

## §2 Which region KINDS can produce the gap

`Diagonal.candidates` requires **both** corner columns' body cells to be clear (the conservative choice
that never squeezes the bot through a solid corner — real collision for a 0.6-wide box, not a modelling
choice), and it never prices a break or a place. Therefore:

- **`KIND_SOLID` cannot produce it** — stone in an orthogonal cell blocks the diagonal outright.
- **`KIND_WATER` cannot produce it** — water is passable *and* always swimmable, so an ordinary two-face
  route exists. Mechanically it is the UNIFORM branch: a uniform kind has no fragment records, so the
  per-fragment `airGated && typeB == 0` gate never runs; the operative gate
  `if (!canPlace && rfM.kind() == KIND_AIR && f != 2) continue;` names AIR only.
- **`KIND_AIR` + a no-place bot IS the case** — passable (so the diagonal exists) but not standable, and a
  one-way chute the bot cannot pillar out of.
- **`KIND_MIXED` presents the same shape** when a region's air pocket yields no *usable* fragment
  adjoining the relevant face: the flood always produces a fragment, but it earns `TYPE_S` only if some
  cell has footing **and** air-only headroom. A pocket with no such cell is typeless and the no-place gate
  skips it on every face except −Y. **This is why the fix cannot simply trust `kind`.**

**Trigger = no-place bot, corner-connected fragments, and neither orthogonal intermediate offering an
adjoining usable fragment.** Constants: `KIND_MIXED=0, KIND_SOLID=1, KIND_AIR=2, KIND_WATER=3`;
`TYPE_S=1, TYPE_W=2`.

### §2.1 The full set of DIAGONAL movements

Every movement whose source and destination region addresses can differ on two or more axes:

| Movement | Delta | Axes crossed at once |
|---|---|---|
| `Diagonal` | `(±1, 0, ±1)` | **X+Z** (strictly same-Y) |
| `Ascend` / `Descend` | `(±1, ±1, 0)` / `(0, ±1, ±1)` over `CARDINALS` | **X+Y** or **Z+Y** |
| `WalkOff` | lateral + down | **X+Y** or **Z+Y** |
| `Parkour`, rising/falling arms | lateral run + `dy` | **X+Y** or **Z+Y** |
| `Parkour`, **OFFSET arm** | knight's-move, same Y | **X+Z** |
| `Swim`, lateral arm | lands on the destination column's water surface, so a lateral step also moves in Y | **X+Y** or **Z+Y** |
| `DiagonalSprintSwim` | 20 offsets incl. **8 full corners `{±1,±1,±1}`** | X+Z, X+Y, Z+Y, **X+Y+Z** |
| `DiagonalParkour` (flat-only today) | endpoints 2–3 cells apart, same Y | X+Z, but NOT corner-adjacent |
| *future* `DiagonalParkour` rising/falling | gap + `dy` | **X+Y+Z** |
| `DiagonalAscend` / `DiagonalDescend` (**LANDED** — DESIGN-diagonal-vertical-moves.md) | `(±1, ±1, ±1)` | **X+Y+Z** |

Single-axis movements cannot produce the gap: `Traverse`, `Fall`, `Pillar`, `MineDown`, `SprintSwim`,
`Climb`, `RideBubbleColumn`.

**Three-axis crossings already exist today** (`DiagonalSprintSwim`'s `movingMask == 7` offsets), which is
why §4.3 is specified as a chain of **one or two** corner-cut hops rather than one.

**But a swimmer almost certainly cannot be STRANDED by one.** `DiagonalSprintSwim` requires **every
proper non-empty subset of the moving axes** to be swimmable water (the `for (int s = 1; s < 7; s++)`
subset loop) — for an X+Z corner exactly the two orthogonal cells. So the move is only emitted when those
intermediates ARE water, which means water fragments carrying `TYPE_W`, which the no-place gate always
passes. **The ordinary two-face route exists whenever the diagonal does.** (Barring adversarial builds:
isolated floating water cells separated by signs. Not worth designing for.) This is why §4.1 can require
`TYPE_S` on both ends without losing real routes. **The realistic 3-axis case is dry-land**: rising/falling
`DiagonalParkour` and the now-landed `DiagonalAscend`/`DiagonalDescend`, with none of the water clearance
rule's protection.

**The vertical case fails closed exactly as the horizontal one does.** Free-standing 1-wide staircase:
floor `(15,15,z)` → floor `(16,16,z)` with the Y region boundary between them. `A` is `(0,0,·)`, `D` is
`(1,1,·)`; the vertical intermediate `(0,1,·)` holds only the open air above the source step (floorless ⇒
`KIND_AIR` or a typeless MIXED fragment ⇒ gated for a no-place bot), and the lateral intermediate
`(1,0,·)` holds the air under the step. Both gated, no edge, FAIL.

**CALLOUT — the Y axis does not exist above `OCTREE_TOP` (R33).** `RegionAddress.OCTREE_TOP == 5`: at
`level >= OCTREE_TOP` the padded vertical extent is ONE slab, `ry` pins to 0, and there is no ±Y
neighbour region at all — `expandNode` skips faces 2/3 there outright. The cascade plans to
`MAX_COARSE_LEVEL == 6`, so **L5 and L6 are quadtree levels.** Therefore:

- **Any corner whose axis pair or vertex triple involves Y is emitted only while `level < OCTREE_TOP`.**
  At L5/L6 the enumeration reduces to the single X+Z corner; the 3-axis vertex chain does not exist there.
- **The vertical worked example above is an L0..L4 statement.** At L5+ the same geometry is the §4.9
  intra-region MERGE, not a crossing.

Get this wrong and the enumerator keys phantom `ry = ±1` regions.

**Alignment rate.** Horizontal: `bx % 16 == bz % 16`, 1 in 16, and then only at that one step. Vertical:
the step-up must land on `(y − minY) % 16 == 0` *while* crossing a lateral boundary — roughly 1 in 16 of
the ~1 in 16. On top of that the terrain must be genuinely 1-wide with no usable intermediate and the bot
must be no-place. See §5. **Nothing at the region tier assumes a diagonal keeps its Y** (the tier has no
notion of a diagonal at all), so adding `DiagonalAscend`/`DiagonalDescend` needed no region-tier change.

---

## §3 REJECTED — proof-gated emission (X5)

**Do not re-propose "only emit a corner when a real block-tier movement is proven over the NavGrid."** It
is the obvious design and it cannot work. Three findings close it:

1. **The NavGrid is not there to scan.** `NavGridView.packedAt` returns the `UNBUILT` sentinel where that
   chunk's nav data is not built, with **no live-`getBlockState` fallback** (planner-pool workers must
   never touch live chunks). A scan over an unresident region finds no standable sources, proves nothing,
   and emits nothing: it **fails closed** — the exact failure this design exists to remove. Note the two
   residencies are *different datasets*: the region tier's own "unbuilt" is
   `grid.fragmentRecord(...) == null`, i.e. **HPA residency** — built at chunk-load, persisted to
   `<world>/orebit/<dim>/hpa.<X>.<Z>.bin`, reloaded at `SERVER_STARTED`, and far larger than the NavGrid's
   loaded-chunk radius.
2. **It is a deadlock, not merely a blind spot.** For a far goal whose only route crosses a corner, the
   corner is outside the resident radius, the top-level search FAILs, the cascade sets FAILED, and the bot
   refuses to move — so it never gets near enough for the corner to become provable. **You cannot prove it
   without being near, and you cannot get near without the route.** §0.2 removes the escape hatch that
   coarse levels might not see the gap. Proof-gating fixes a corner at the bot's feet and essentially
   nothing else.
3. **Proof availability is inverse to proof value.** Scan volume is `R × R × N` source cells, `N` = the
   region side (16 at L0, 512 at L5). A corner three blocks away planned at L5 has a 512-block shared edge
   of which only a resident sliver is scannable. Meanwhile a wrong corner at L0 next to the bot is
   discovered in one tick, while a wrong corner at L5 costs a long walk. **Proof is available precisely
   where it is cheapest to be wrong, and absent precisely where it is dearest.**

Two further costs, for the record. The **coupling is large**: `RegionPathfinder` has **zero** block-tier
reads today (no `NavGridView`, no `NavStore`, no `MovementContext`, no movement registry — verified by
grep), and the scan would thread all of them into that tier, on the planner thread, on a hot path. And it
would be **paid twice per crossing**: once at `A`'s expansion to decide whether to emit, again at the
corner node's pop to decide which `D` it exits to, because the node key cannot carry `D`.

**What survives — residency-aware REFUTATION, DEFERRED (R23).** The scan is worthless as a *gate*, not
worthless outright. A sound three-valued form remains available:

> If the nav grid is resident over the **entire** candidate volume (`NavGridView.built(x,y,z)`) **and** no
> enumerated movement lands standably in `D`, **refute** the crossing. Otherwise admit it optimistically.

Sound (complete information over the volume) and consistent with the codebase's
unbuilt-reads-optimistically contract. Deferred because it is a filter on top of optimistic emission
whose value cannot be measured until corners are in flight. Build it only if instrumented corner churn
(§5.1) justifies it — and if built, its scan must be **MOVEMENT-DERIVED** (X3).

---

## §4 Mechanism — optimistic emission, invalidation as the corrective

Emit the corner crossing when the region-tier preconditions hold, **without proving a block-tier
movement**, route it through a virtual chain, and let the existing blame machinery retract it when the
block tier cannot realize it (R8, owner 2026-08-28).

### §4.1 Preconditions (all cheap, all from data already in RAM, checked in this order)

1. **The bot has no place capability.** With it, the air neighbour is an ordinary pillar-out route and the
   gap does not exist. This is the **hoisted loop invariant** — one flag per search, not a per-direction
   test.
2. **The current region has a fragment whose face footprints touch a shared corner** (both footprint
   bboxes touch the same edge; for a vertex, all three touch it). `faceMask` + footprint bbox reads.
3. **No intermediate region offers an adjoining *usable* fragment** — the existing face-portal lookup,
   mirrored gate-for-gate in `faceRouteExists`.
4. **The diagonal region has a `TYPE_S` fragment whose footprints touch the matching opposite corner.**
5. **Every intermediate is passable AT THE CORNER**: `KIND_AIR`, or `KIND_MIXED` with *some* fragment
   whose footprint covers the corner.
6. **The crossing is not already invalidated.** Probe the level's `RegionEdgeBlacklist` for the
   `(A, fragA) → (D, fragD)` pair. **One structure, not two:** `HierarchicalRegionPlan` already folds
   `RegionCrossingMemory` into each per-level blacklist at construction, filtered by caps dominance, and
   `repairBlocked` adds newly-proven rows to the same blacklist. Probing the memory directly would be
   redundant **and caps-unfiltered**.

   **This precondition is load-bearing, not an optimisation.** The corner blacklist key is the DIAGONAL
   pair `A → D`; `relaxFrag`'s own per-hop probe only ever sees the `A → B` and `B → D` halves, and the
   `CORNER` id carries no stable identity across different `(A, D)` pairs through the same `B`. Without an
   explicit diagonal probe at the emission site, **a refuted corner is re-emitted forever.**

All six are rejections in the common case, which is what matters: *detection* cost is paid far more often
than emission.

**Note 1 — preconditions 3 and 5 are not in conflict, though they read like it.** 3 asks whether the
intermediate offers an *adjoining, gate-passing* fragment (an ordinary face route exists — don't bother
with a corner). 5 asks whether *any* fragment covers the corner (the cells there are passable). A MIXED
intermediate with a **typeless** air-pocket fragment satisfies 5 and not 3 — exactly the §2 case the gap
lives in. **Conflating them produces a contradiction that silently disables the whole mechanism.**

**Note 1b — an UNBUILT intermediate is precondition 3's business, not precondition 5's (R34).** A region
with no fragment record has no `kind`, so it satisfies neither arm of 5 and would appear to fail closed at
exactly the frontier §3 says optimism matters most. It does not, because **precondition 3 rejects first**:
unbuilt optimism already asserts all lateral connections exist, and `expandNode` crosses an unbuilt
neighbour as an ordinary uniform-mass edge into fragment 0. Critically the no-place air gate cannot
suppress it — the guard is `!canPlace && rfM != null && rfM.kind() == KIND_AIR && f != 2`, and
**`rfM != null` means an unbuilt neighbour is never air-gated.** So preconditions 4/5 are only ever
evaluated against regions that HAVE records. (This is also why §3's deadlock is about NavGrid residency
and not HPA residency.)

**Note 2 — `TYPE_S` is fragment-level, not cell-level, and that is the optimism.** A fragment surfaceable
*somewhere* may have no footing at the corner. It holds on `A` as well as `D`.

**Note 3 — requiring `TYPE_S` excludes `DiagonalSprintSwim` from the optimistic path.** Deliberate and
harmless per §2.1.

**Note 4 — the corner-touch test is ALREADY quantized above L0, and that is the strongest argument for
optimism.** Footprints are always 16-bucket face-relative regardless of level, so a bucket is **1 block at
L0, 2 at L1, 32 at L5**. At L5 "the footprint touches the corner" means "the fragment reaches within 32
blocks of it along that face". **Demanding a movement-predicate proof against a test that is itself
32-block-fuzzy is incoherent.**

**CAVEAT on precondition 1 — the region tier cannot currently see an empty inventory.** `BotCaps` computes
`effectivePlace = canPlace && !(consumesBlocks && placeableBlocks <= 0)`, but that feeds the realizability
SIGNATURE; `AllyBotEntity` passes the raw `caps.canPlace()` into the region call, and inventory shapes
only the pillar COST. Making precondition 1 true as written requires threading the inventory-effective
flag into the region tier — a small change, arguably a correctness fix in its own right, but **a change**.

**Scoping.** The gates that create the gap are `!canPlace && kind == KIND_AIR && f != 2` (uniform) and
`airGated = !canPlace && f != 2` (per-fragment MIXED). So the whole mechanism is **dormant for a
default-configured bot** (`placement.canPlace` defaults `true`) and fires only where the owner set
`placement.canPlace = false` — a documented supported configuration, and what `regionCornerPin()` uses.
Two things argue for building it anyway: it fails **closed**, so rarity does not bound the damage; and the
rarity is in the *trigger*, not the *cost* — a bot that never meets the preconditions never pays more than
the branch.

**Precondition 3 is an economy gate, not a correctness gate** (accepted limitation). When an ordinary face
route exists but is far more expensive than the corner cut (say it needs a pillar), the corner is never
offered and the search takes the dear route. That is an under-emission, not a wrong answer, and it keeps
detection cost off the common path.

### §4.2 Why this optimism is not frontier chasing

The obvious objection is the registered `unbuilt-optimism-frontier-chasing` finding. Corner optimism is
**different in kind**:

| | unbuilt-region optimism | corner optimism |
|---|---|---|
| What is unknown | the terrain itself | one movement predicate at a known vertex |
| Evidence available | none — no record | both regions have records; footprints, kinds, types all known |
| Behaviour on approach | the frontier **recedes** — the guess is never settled | the corner is a **fixed feature**; approach it once and it resolves permanently |
| Existing containment | `UNBUILT_EXCURSION_BOUND` + `MAX_UNBUILT_SHELL_DEPTH = 2` | preconditions 1–6, far more selective |

A guess about **known** terrain, over a bounded feature, that settles on first contact. That is why no
shell-depth analogue is needed — and if a bound is ever wanted it is a per-skeleton corner COUNT, never a
depth bound (R25).

### §4.3 The encoding — two (or three) ordinary face hops, on a new fragment id

Route `A → D` as `A ->(±X)-> B [->(±Y)-> C] ->(±Z)-> D`, where the nodes in `B` and `C` carry a
*corner-cut* virtual fragment id. Every hop is an ordinary 6-face edge, so the node key, the face tables
and the persisted format are untouched. §4.4 fixes which intermediate each hop goes through.

**The corner-cut id needs its own codepoint (R6, owner 2026-08-24)** — see §1's two-sidedness argument.
So **drop `MAX_FRAGMENTS` from 62 to 61** and give the corner cut 61: `0..60` real, **61 corner-cut**,
62 `VIRTUAL_START_FRAG`, 63 `VIRTUAL_GOAL_FRAG`.

**Cost of the cap reduction (R7).** One fewer fragment per region before a region collapses to "spongy
cheese" (crossing priced from `passFrac` instead of real connectivity). Owner-assessed acceptable: mostly
an L3+ concern, triggers rarely, and collapse does not break navigation — it degrades the region tier to
"get close, then figure it out" at the block tier.

**The corner-cut node must not become a general waypoint in `B`** (R14). It exists solely to sequence
`A`-fragments to `D`-fragments; its expansion is special-cased — skip the generic face loop, emit only
corner exits.

**CALLOUT — the short-circuit goes at the TOP of `expandNode`, not at the face loop (R35).** `expandNode`
computes, BEFORE the loop, `typeA = uniformN ? (…) : rfN.typeBits(fragA)` with `fragA == 61`. A corner
node popped in a **MIXED** region `B` reaches `rfN.typeBits(61)`, which indexes past the kept range the
moment `MAX_FRAGMENTS` is 61 (`types` is `new byte[MAX_FRAGMENTS]`) — **AIOOBE.** The corner branch must
return before `typeA`/`countN` are computed. **It hides in testing**: a uniform-`AIR` or unbuilt
intermediate takes the `uniformN` arm and never touches the array, so the common corner geometry passes
and only a MIXED intermediate crashes. The intra-region MINE block sits between the two and would emit
sibling edges out of a virtual fragment — a second reason the return must precede both.

**CALLOUT — the box/tube containment test names `D`, never an intermediate (R36).** `relaxFrag` applies
both tests to the node being relaxed, and a chain relaxes a node in `B`.

- **`RegionBox` is harmless either way** (`B` is componentwise between `A` and `D`), but exempting it stops
  a virtual node ever setting `outOfBoxRejected`, which would disqualify `isSealedWithin`'s closed-flood
  harvest. **A node that is not a place should not be able to void a structural proof.**
- **`RegionTube` is NOT harmless, and the geometry is the inside of a turn.** The tube tests a Chebyshev
  margin against the PARENT skeleton after `rx >> d`. For `A = (x,z)`, `B = (x+1,z)`, `D = (x+1,z+1)` the
  parent coords give `B' = (D'.x, A'.z)` — a **MIX** of the two, not a point between them. On the inside
  corner of a turning skeleton `A'` and `D'` can each sit within the margin of a different skeleton cell
  while `B'` sits within the margin of neither, so a tube-rejected intermediate kills a corner whose real
  endpoints are both admitted.

**Rule: apply both containment tests to `D` only.**

**How much the key pins, and what it does not.** `(B, CORNER, entryFace, fromFrag)` pins the source
**uniquely** (`A` is `B`'s neighbour across `entryFace`; `fromFrag` names `A`'s fragment; no ordinary
expansion can mint the corner id). What it does *not* pin is **which corner** of `A` is being cut toward —
from `B = (2,1,1)` entered from `A = (1,1,1)`, both `D = (2,1,2)` and `D = (2,1,0)` mint the identical
key. **This is not false connectivity** (a fragment is a connected component, so both corner columns of
`A`'s fragment are genuinely connected). So the corner node offers **up to N exits, re-derived on pop**;
deriving them is a handful of bbox tests, so **no memoization is required**.

### §4.3.1 What the chain COSTS (owner ruling 2026-08-28, R31 — supersedes R20)

**Price each hop with the ORDINARY edge formula and zero the virtual traversal term.** `expandNode` prices
a face crossing as `transitCost(wa - ent, typeA, …)` (traverse ACROSS this region — dominant, up to 16
blocks at L0, 512 at L5) `+ transitCost(wb - wa, typeB, …)` (the ~1 boundary hop). Apply it unchanged to
every hop, with **one rule**: `transit(across X)` returns **0 when `X`'s fragment id is the corner-cut
sentinel** — a virtual fragment is not occupied space.

| hop | traverse | boundary |
|---|---|---|
| `A.1 → B.61` | `transit(across A)` — **real**: the bot really walks across `A` to the corner | ~1 |
| `B.61 → C.61` | **0** (vertex only) | ~1 |
| `C.61 → D.1` | **0** | ~1 |

Consequences, all desirable:

1. **The majority of the cost sits on the FIRST hop.** A corner never looks free from `A`'s expansion and
   never out-competes the ordinary face crossings out of the same node. Once the search has *committed*,
   the remaining chain nodes are cheap and pop promptly — exactly the ordering you want.
2. **The boundary hop is paid 2× (corner) or 3× (vertex)** where a single diagonal block move costs
   ~1.41–1.73. The chain is very slightly DEARER than the move it stands for, which mildly discourages
   corners. Accepted; it errs in the safe direction for an optimistically-emitted edge.
3. **`relaxFrag`'s `max(edge, WALK_PER_BLOCK)` floor STAYS.** Each hop clears it on the boundary term
   alone, so the chain totals ≥ 2 (corner) / ≥ 3 (vertex) ticks per Chebyshev region step — which is
   exactly `RegionCostField`'s documented admissibility bound (`costAt` returns
   `max(floorCost, cheb × MIN_CROSS)`, `MIN_CROSS == WALK_PER_BLOCK == 1.0`) and which feeds the block-tier
   heuristic. **This is why R20 is retired:** its floor bypass saved ~0.59 ticks against region edges of
   16–512 and put that bound at risk for nothing.

**Two details the "return 0" rule does not cover, because a virtual fragment has neither type nor
footprint:** price the boundary hop into a corner-cut destination **dry/walk (`typeB = 0`)**; and anchor
`wa`/`wb` on the **corner column** (the cell §4.5 stamps as `D`'s portal), not on face centroids — face
centroids would price a walk to the middle of the wrong face.

**And one note on the OTHER half of `f` (R42).** `relaxFrag` computes `hv` from the region being relaxed,
so a corner-cut node's `h` is measured from **intermediate `B`'s** coordinates while its real position is
the shared edge between `A` and `D`. The error is bounded by one region side, either way. **Accepted as an
approximation of the same magnitude the tier already makes everywhere** — every region node's `h` is
region-measured, and `hScale` is a greedy weight, not an admissibility guarantee. It costs at most some
re-expansion around a corner; it cannot change which paths exist. Recorded so the silence is not read as
an oversight, and as the first place to look if corner pops ever appear mis-ordered in a region trace.

### §4.4 Which intermediate carries the corner node — X → Y → Z, FORCED (R16)

**Match the realized-crossing decomposition order.** `BlockPathfinder.collectRealizedCrossings` already
staircase-decomposes every block edge that straddles region boundaries into single-axis region steps in a
fixed **X, then Y, then Z** order. Two consequences:

- The realized set **never contains a diagonal pair**, so blame detection cannot be taught to match one.
- `PathPlan.blameHop` tests each skeleton hop against that realized set. If the skeleton's virtual
  intermediates are not the same ones `collectRealizedCrossings` synthesizes, the `A → B` hop never
  matches, and **every** BLOCKED later in the window falsely blames the corner hop — **blacklisting a
  crossing the block tier actually made.** A correctness defect, not a cosmetic one.

**The SWEPT-BODY alternative is REJECTED (X4).** It would route through the region the move's own swept
body occupies. It **conflicts with the decomposition order** — an `Ascend` across an `(+X,+Y)` corner is
recorded as `A → (rx+1, ry)` then `(rx+1, ry) → D`, through the **lateral** intermediate, while swept-body
would place the corner node in the vertical one. **That argument alone is sufficient.** Its secondary
motivation ("the intermediate is a virtual token whose contents nothing reads") is **FALSE and withdrawn**:
`WindowTargeting.target` reads every window step (`portalCell`, `isUsableTarget`, `airTargetOk`,
`snapInFootprint`) and a corner-cut step can be SELECTED. §4.5's `NO_PORTAL` rule is what actually makes
the intermediate inert.

Note also that **no** intermediate-selection rule requires the intermediate to carry a fragment — the
typical corner-cut intermediate is `KIND_AIR` with no fragment records at all, and standing in for that
missing fragment is the virtual node's whole job.

### §4.5 What the block tier aims at — a portal CELL, not a face

`RegionPathPlan` stores per step `(rx, ry, rz, fragmentId, portalCell, isDig)`; `WindowTargeting.target`
walks the window far → near and returns `skeleton.portalCell(i)` **raw** as soon as `isUsableTarget`
passes. Face + footprint bbox appear ONLY in the `snapInFootprint` **fallback**.

**R15: the `D` step stamps its portal with the centre of the intersection of `D`'s corner-touching
footprint bbox with the corner column** — the same class of estimate every other crossing uses. Two
consequences to accept: the target is a footprint-derived estimate (at L0 the bucket is a single block, so
it is quite precise); and `snapInFootprint` runs more often on corner steps, which is the designed
fallback — the §4.3 chain makes the `B → D` delta single-axis, so `approachEntryFaceForStep`'s
dx→dy→dz first-nonzero derivation matches the face the search stamped, and parity holds.

**The corner-cut nodes themselves carry `RegionPathPlan.NO_PORTAL` (R32).** They are not places; they have
no occupiable identity to stand in — the same statement `HierarchicalRegionPlan` already makes about
`VIRTUAL_GOAL_FRAG`. `NO_PORTAL` is an established per-step value (the start step uses it) and every
DISPLAY-or-TARGET consumer already guards on `hasPortal(i)` (`WindowTargeting` at both loops,
`SkeletonDump`, `PathDebugRenderer`, `AllyBotEntity`'s debug line), so a portal-less corner step is
invisible to all of those with no new machinery.

**But two `HierarchicalRegionPlan` sites do NOT guard — they FALL BACK to the region CENTRE, which is
strictly worse than a portal (R37).** This corrects R32's "every consumer already guards":

| site | what a corner-cut step does without the fix |
|---|---|
| `handDown` (`portal != null ? portal : sk.centerOf(far)`) | the sub-goal handed DOWN becomes the **centre of intermediate `B`** — the pure-air region the corner exists to route around |
| `extendL0` (same fallback for the tail anchor) | the suffix search is anchored at `B`'s centre, and the join test `suffix.fragmentId(0) != sk.fragmentId(tail)` compares against `CORNER`, which no real search result can equal ⇒ permanent `degraded` |

`windowFar` is purely positional, so a corner-cut step CAN be `far`.

**Rule — hand down the CORNER COLUMN by walking the chain to its real end.** When the step a hand-down
would read is a corner-cut step, advance **FORWARD** to the next step carrying a real fragment id and read
ITS portal. That step is `D`, at most two away, and R15 already stamps `D`'s portal on the corner column —
so this delivers exactly the corner-column cell, with **no new storage, no parallel array, and no
weakening of R32** (the step still reports `hasPortal == false`). `extendL0`'s tail anchor takes the
mirror **BACKWARD** walk.

**Two more step consumers, neither of which reads `hasPortal` — both SAFE, with the argument recorded
because the conclusion alone is not checkable (R41):**

1. **The cascade's commit/deviation matcher** (`onBotMoved`) matches skeleton steps by REGION and is
   fragment-gated **only at L0**. At L0 it is explicitly safe (the gate `continue`s on
   `fragmentId(i) != botFrag`, and `botFragmentL0` only ever returns a real kept id). **At L≥1 the match is
   region-only — still safe, but for a GEOMETRIC reason, not a coded one:** a diagonal block step goes from
   a cell in `A` straight to a cell in `D`, so the bot's FLOOR cell is never inside intermediate `B`, and
   the corner step never matches at any level. **Why this is written out rather than asserted in one
   line:** the same method carries a named *RESIDUAL RE-DERIVE-PROGRESS HAZARD* — any trigger that can fire
   again from the identical state livelocks at one re-derive per tick — and a step the bot can NEVER occupy
   is precisely that shape. If a future change ever lets a bot's floor cell resolve into a corner
   intermediate (a wider body, a swept-body re-litigation of X4), **re-check this first.**
2. **Window reach is counted in STEPS, so a chain shortens it.** `WINDOW_CELLS == 4`; a corner inserts one
   step and a vertex two, and those steps cover no ground. Bounded, rare, **accepted** — but one consumer
   does more than shorten: **`WindowTargeting`'s free-fall extension scans on
   `skeleton.ry(i) < skeleton.ry(i-1)`** and stops the instant the skeleton stops dropping. A corner-cut
   step has a real `ry`, so a FLAT (X+Z) corner holds `ry` level and **terminates the scan early** — the
   extension gives up before reaching the landing it exists to find. **Rule (R41b): the free-fall scan
   compares each real step against the previous REAL step**, skipping corner-cut steps.

This rests on an **atomicity invariant that must be ENFORCED, not assumed (R37a, generalized by R40)**: *a
skeleton never begins or ends on a corner-cut step, and a corner chain is never split across a splice
boundary.* The forward walk needs a real step to find.

Three things `NO_PORTAL` buys:

1. **The window can never commit to a corner node.** Otherwise `WindowTargeting` could return a corner
   step's index and the forward-slide would set `committedIndex = windowStart = <corner step>`, parking
   the bot's window on a node it can never occupy.
2. **`snapInFootprint` can never index a virtual fragment.** That method guards
   `rf.footprint(fragmentId, face)` against `isVirtualGoal` **only**, so a corner step over a **MIXED**
   intermediate with a real record would evaluate `rf.footprint(61, face)`, past the kept range. A
   uniform-`AIR` or `null`-record intermediate is caught by the `rf != null && !rf.isUniform()` arms —
   which is exactly why this is easy to miss in testing. **The `hasPortal` skip is the only thing keeping
   the corner id away from that expression**; if a future change gives corner nodes a portal, add the
   guard there.
3. **The cost model never reads a corner node's entry portal.** `expandNode` opens with
   `if (entX == NO_PORTAL) { entX = startWx; … }`, which would anchor a traverse at the search start — but
   §4.3.1 zeroes the traverse term for a virtual fragment, so `entX` is unread for exactly these nodes.
   **The two rulings compose; neither works as cleanly alone.**

**Residency is a non-issue here, and was never the concern.** `isUsableTarget` short-circuits an unbuilt
cell to *usable* and `snapInFootprint` skips unbuilt cells and returns `null`, so a distant portal is
handed to the block tier **raw** and never scanned — the same optimistic-frontier contract as §4.2. And
the far → near walk covers the WINDOW, not the whole skeleton.

### §4.5.1 No boundary ever lands on a virtual fragment (R40, owner ruling 2026-08-28)

**One rule, applied everywhere:** *no index that names a skeleton POSITION may name a corner-cut step.
Every producer of such an index walks past the run — FORWARD for a start / target / hand-down, BACKWARD
for an end / anchor — exactly as `blockedHop`'s collapse already does (§4.6).* Splitting a skeleton on a
cell the bot can never occupy is confusing at every downstream reader, and the walk is two lines wherever
it appears.

**Site census** (most are already safe; the rule is what makes that a guarantee rather than a coincidence):

| boundary | producer | direction | status |
|---|---|---|---|
| `splice`'s `drop` (the head cut) | `extendL0`: `min(committedIndex, max(0, driverWindowStart))` | forward | safe by induction, and asserted — see below |
| `splice`'s JOIN (`old`'s tail ≡ `suffix[0]`) | `extendL0` | backward | safe (a chain always terminates at `D`) — assert |
| `handDown`'s `far` | `windowFar(L, lp)`, positional | forward | **NOT safe** — this is R37 |
| `extendL0`'s `tail` anchor | `sk.size() - 1` | backward | R37's mirror walk |
| `blameHop` / `blockedHop` | the blame walk | both | already specified (§4.6) |
| `WindowTargeting.target`'s returned step | `choice.step` | — | safe: R32's `NO_PORTAL` `continue`s at both loops — **but see A5: the CENTER fallback arm bypasses both** |
| `PathPlan`'s forward-slide `committedIndex` / `windowStart` | `choice.step` | — | inherits the above |
| the cascade's `lp.committedIndex` | `onBotMoved`'s advance loop | — | safe — see R41 |
| `blameTubeConfined`'s escalation row | the tube blame walk | both | **the census MISSED this** — see A4 |

**Why `drop` is safe by induction, and why it must still be asserted.** `drop` is the `min` of two indices
so it IS one of them: `committedIndex` comes from the fragment-gated L0 advance loop (never a corner id),
and `driverWindowStart` comes from `choice.step`, which R32 keeps off corner steps. `max(0, …)` can force
index 0, which is real **only because this rule forbids a skeleton beginning on a corner step**. The
induction threads four separate mechanisms — exactly the kind of chain a later edit breaks silently.

**So `RegionPathPlan.splice` carries the check**: it already throws `IllegalArgumentException` on an
out-of-range `drop`; a `drop`/tail naming the corner id throws the same way, rather than surfacing three
layers away as a finer level aiming at open air.

Note also **`splice` RENUMBERS every step**, so no corner index is stable across one — a second reason no
durable structure may key one (R28).

---

### §4.6 Invalidation machinery — the load-bearing half

**Invalidation is the only corrective for a wrongly-emitted corner**, so this section carries as much
weight as the emission rule.

**The key-space asymmetry is what makes diagonal invalidation possible.** The search node packs region +
fragment + entry-face + from-fragment into ONE 64-bit word (§1). The invalidation structures are under no
such pressure: they keep the two endpoints in **separate parallel `long[]`s**, each a full
`fragmentNodeKey`. `RegionCrossingMemory.REGION_MASK = (1L << 49) - 1` names the split: each endpoint
carries **49 bits of region + 6 bits of fragment**, independently — against the 3 bits the node key can
spare. **A diagonal `A → D` pair is natively expressible; nothing in either structure requires face
adjacency.**

A corner crossing is an ORDINARY crossing (its `to` endpoint is a real fragment in a real region, not V),
so it takes `relaxFrag`'s physical-pair path and needs no change to the entry-conditioning machinery.

**The collapse: the skeleton says `A.1 → B.61 → C.61 → D.1`, the invalidation must say `A.1 → D.1` (R17).**
Two sides have to agree:

1. **Add side — `PathPlan.blockedHop`.** On a chain the first unrealized hop LOOKS like `A.1 → B.61`.
   Before filling `out`, walk the FROM endpoint **backward** and the TO endpoint **forward** past any run
   of corner-cut steps, then emit `(A, fragA) → (D, fragD)`. Pure key construction; the blame *decision* is
   untouched, and it stays correct only because §4.4 pins the intermediates to the decomposition order.
   Two details easy to get wrong:
   - **The FROM walk must be allowed to run backward past `windowStart`.** `blameHop`'s walk is bounded
     below by `lo`, but the collapse is key CONSTRUCTION, not blame selection — `A` may sit before the
     window start. **Do not clamp it to `lo`.**
   - **`blameHop`'s `lo` anchor loop must skip corner-cut steps**, exactly as it already skips
     `isVirtualGoal`: that loop finds the LAST window step whose region equals the search-start region, and
     a corner node sits in a real region `B`, so an anchor could otherwise land on a virtual step.
2. **Check side — the corner exit emission** must probe the identical key. `A` is recoverable at the corner
   node's pop (`neighborRX/RY/RZ(..., entryFace)` + `nodes.fromFrag[curRow]`), so the emitter builds
   `blacklist.contains(fragmentKey(A…), fragmentKey(D…))` itself. This is §4.1's precondition 6.

**Why the diagonal keying is essential rather than a nicety.** Left alone, the `B → D` half keys as
`(B, CORNER) → (D, fragD)`, which is shared by **every** `A` cutting a corner through `B` into `D`. Kill
one and you kill the others. Since refutation is the normal lifecycle of a wrong corner, that coarseness
would be doing real damage.

**A BLOCKED result is positive proof of unsafe traversal — not a false negative (R24, owner ruling
2026-08-28).** The objection was that BLOCKED can arise from budget exhaustion, an `editEpoch` bump, a
moved window target, or `IRREVERSIBLE_GUARD` truncation rather than genuine impossibility, and that
persisting such a row as `PROV_PROOF` durably kills a real crossing. **Rejected.** A corner the block tier
could not route through inside its budget, or only past an irreversible move, is one the bot cannot
traverse *safely* — **the uncertainty is itself the finding.** Corner refutations record as ordinary
`PROV_PROOF` rows at the `onBlocked` site with no special provenance, no failure counting, and no decay.
**This is what makes optimistic emission affordable: the corrective needs no new machinery.**

**Roll-up is already safe, by accident of an existing guard.** `InvalidationRollup.faceOf` returns `-1` for
anything not face-adjacent and the fold bails (the code anticipates this for the intra-region
fragment→fragment mine crossing). So a diagonal row **never rolls up** and can never cause a false parent
kill; `evictLeafTouching` masks `REGION_MASK` off both endpoints and works on diagonal rows unchanged.
**The cost of that safety** is that an L0 corner refuted by the block tier does not invalidate the
corresponding corner at L1..L6 *by blame*, so a coarse skeleton could keep re-emitting it. §4.10's
re-merge is the answer — coarse levels are corrected **structurally**. Confirm no path survives that (I3).

### §4.6a `startScoped` — journey-scoped refutation, and why it is NOT a corner problem

**Recorded because a reviewer WILL rediscover this and file it as a blocker; it is not one (R39).**

`HierarchicalRegionPlan.onBlocked` gates the DURABLE record on the blamed row's FROM **region**:
`if (recordToMemory && !startScoped && !virtualGoalHop) { crossingMemory.record(…); InvalidationRollup.foldFrom(…); }`
where `startScoped` means the blamed hop's FROM region **is the failing block search's own start region**.
The per-plan `blacklists[0].add` above it always fires; only the durable row and the roll-up fold are
withheld.

**Why the rule exists.** Ordinary crossing rows are keyed PHYSICALLY (a dead crossing is unrealizable
regardless of how the FROM region was entered; the repair probe uses the plain physical key). Entry
conditioning exists in exactly two other places: every search NODE's identity, and the approach-into-V row
alone. So the ordinary row cannot say *"… if we arrived via `C.3`"* — and a fragment is the CAPS-BLIND
6-connected flood of passable cells, so one fragment can span caps-DISCONNECTED masses
(`NOTES-region-tier.md` §1.1's two hallways; a cliff's top and bottom in one air pocket). A search that
started INSIDE `A` proves only *"the mass I am standing in cannot exit toward `D`"*, and nothing in the key
says which mass. **`startScoped` is the blunt substitute for the conditioning the row cannot carry.**

**It is a heuristic, not a proof.** A non-start hop's entry OPENING is not in the physical key either. The
rule is stricter where it is cheapest to be strict. **Do not read it as sound and do not "fix" a corner
around it.**

**Three things a reviewer gets wrong here — all three were gotten wrong once:**

1. **It does not bite `regioncorner.walkin`.** That pin's corner IS realizable, so it never goes BLOCKED
   and never reaches the record decision at all.
2. **Near corners are not the common case.** `WINDOW_CELLS == 4` and the block search starts at the bot, so
   a corner is first blamed when the window target moves past it — typically 1–4 region-cells before the
   bot stands in `A`. "`A ==` start region" is the corner case of the corner case.
3. **It is not corner-specific.** A plain FACE crossing behaves identically. Every optimistically-emitted
   crossing has this property; the corner design INHERITS it.

**The one genuinely corner-specific residue — a QUALIFICATION on R30, not a defect.** For a plain crossing
a journey-scoped refutation costs one wasted re-approach per goal. For a corner it ALSO leaves the L1+
parent fused, because R30's un-merge consumes exactly the durable row that was withheld. So §4.10's "the
merge consults that same surviving L0 row" holds for corners refuted from OUTSIDE their own start region;
for the rest the system degrades to the ordinary HPA relationship — L1 stays optimistic, L0 re-refutes per
navigation, the bot still routes. **Not a livelock, and strictly better than the §0 total refusal — but
R27a should not be read as universal self-healing.** §5.1's NEAR/FAR split measures it rather than arguing
it; if NEAR dominates in the field, the fix is a session-scoped second trigger for R30, or component-aware
fragment keys (the general fix that would retire `startScoped` entirely — out of scope here).

**Diagonal keying also keeps the rows persistable.** A collapsed `(A, fragA) → (D, fragD)` row names **no
virtual id**, so it is durable world knowledge.

Only one row shape can still name `CORNER` after the collapse. A corner node can never itself be a goal
APPROACH (the approach lookup keys on the physical `fragmentKey(region, fragment)` and the seed list holds
only real fragments, so `relaxVirtualGoal` never fires from a corner node). The real case is the mirror
image: **`D` is the approach**, its predecessor is a corner-cut step, and `approachRowKeyForStep` stamps
the row's `fromFrag` with the corner id. **Those rows are DROPPED at encode (R28), automatically**:
`CostPyramidCodec` already filters invalidation rows whose **TO** fragment id is `>= MAX_FRAGMENTS`, and
the TO on that row is `VIRTUAL_GOAL_FRAG` = 63. *(Mechanism note: that filter is a DECODE-side legacy
cleanup — the write site already refuses these rows via `onBlocked`'s `virtualGoalHop` guard. The OUTCOME
R28 wants — no corner id survives a round-trip — holds; the originally-stated route to it did not.)*

### §4.7 REJECTED ALTERNATIVE — the direct corner edge (X1)

**Rejected 2026-08-27. Do not re-litigate; the reason is structural, not a preference.**

The proposal: skip the intermediate and emit ONE edge from `(A, fragA)` straight into `(D, fragD)`,
stamping `entryFace` with whatever `approachEntryFaceForStep` / `WindowTargeting.entranceFace` derives from
the diagonal region delta (both test `dx`, then `dy`, then `dz`, returning the first nonzero — so a
`(+1,0,+1)` corner yields face `0` from both). Attractive: no third sentinel, no `MAX_FRAGMENTS` reduction,
no codec guard, no virtual ids in blame keys, 2-axis and 3-axis handled identically.

**Why it cannot work: it destroys the from-region inference (§1).** A corner edge into `D` stamps face `0`.
An ordinary face edge into `D` from its −X neighbour `N` stamps face `0` as well. When `fragA == fragN`
those are the **same node row**, and the key can no longer answer "which region did I come from" — the node
degenerates to *"fragment F in a region we cannot discern"*, which for a pure corner could be any of the 26
neighbours.

**It is not theoretical.** `fromFrag == 0` is the overwhelmingly common value: every uniform, collapsed and
unbuilt neighbour relaxes into fragment `0`, and plenty of MIXED regions keep exactly one fragment. **The
collision is the expected case.**

**And it cannot be repaired.** The fix would be a fourth `entryFace` codepoint meaning "corner — do not
infer my source from this face". There is none: 0–5 are faces, 6 is `ENTRY_START`, 7 is `ENTRY_INTERIOR`.
Reusing `ENTRY_INTERIOR` only relocates the ambiguity.

**The failure is SILENT, which is the worst part.** Nothing crashes and parity does not drift —
`approachRowKeyForStep` derives face `0` from the diagonal delta, matching what the search stamped. The key
is simply the ambiguous one, so a blacklist entry meant for the corner cut kills a realizable face route
into the same fragment, or vice versa.

**Why the sentinel is not bookkeeping.** A virtual from-fragment is the ONLY way to say *"my predecessor is
not the region you would infer from my face."* The 3-bit face field cannot make that statement; the 6-bit
fragment field can, because a value no real fragment can hold carries the exception. Both two-hop keys stay
unambiguous: `(B, CORNER, entryFace, fragA)` and `(D, fragD, oppFace, CORNER)`.

### §4.8 The reverse cost field (R29)

`costToGoalField` is the goal-rooted reverse Dijkstra that builds `RegionCostField`, running the **same**
`expandNode` with `dijkstra = true`. Two consumers care: the block A\* heuristic, and
`RegionPathfinder.isSealedWithin`'s closed flood (the boxed-in proof `PathPlan` reads as a give-up). Both
ways of getting this wrong are bad:

- **Corner cuts absent from the field** — the field cannot cross the corner either: the heuristic
  over-estimates (inadmissible), and the goal-side flood never reaches the bot; if that flood also closes
  inside its box we declare SEALED and refuse. **The same fail-closed refusal through a different door.**
- **A corner cut modelled as a chain in the field** — `relaxFrag` deliberately forces
  `cfrom = VIRTUAL_START_FRAG` when `dijkstra`, so the field is not split by predecessor. That would erase
  the corner node's "which `A` did I come from" identity, collapsing two different cuts through the same
  `B` into one row.

**Resolution: corner cuts ARE present, as a direct `D → A` relax with no intermediate node.** The field
only needs costs and never needs a face-shaped skeleton, so with no corner node there is **no `cfrom`
identity to erase** and the second failure disappears entirely. Emission test = the §4.1 bbox reads.

**Pricing: the floor STAYS.** An earlier revision wanted it bypassed on both sides so a corner cost ~1.41
rather than ≥2/≥3. §4.3.1 accepts that 2×/3× as *correct and mildly discouraging*, which removes the
motive; and inside a Dijkstra that also feeds `isSealedWithin`'s closed flood, **the floor is precisely the
property you least want to weaken.** The direct relax charges the same SHAPE as the forward chain's total —
`transit(across the source fragment)` + one floored boundary hop per chain leg — never below `MIN_CROSS`
per Chebyshev step, and never wildly below the forward chain (or the heuristic over-optimistically pulls
the forward search toward corners it must then pay full price for).

### §4.9 The intra-region form — recognise corner cuts at MERGE time, don't model them (R27, owner 2026-08-28)

The reflex is that intra-region connectivity does not matter — a region is a messy blob, fragments are just
bounding boxes of connectivity on the faces, and you trust yourself to teleport face to face. **That reflex
is wrong here for exactly one reason: the HPA\* graph keys FRAGMENT residency, not region residency.** A
node says "from A's fragment 1 to B's fragment 3", so A's fragment 1 and A's fragment 2 are separate nodes,
and a corner cut between them is real connectivity the graph is missing.

But a corner cut *inside* one region needs no crossing, no edge and no virtual node. **"Connects them"
really means "merges them"** — if a corner cut exists between two masses, they are one fragment. So this is
not something to model in the search graph; it is something to **recognise in the union step that builds
fragments**.

Two sites carry the 6-face assumption:

| site | what it unions | today's adjacency test |
|---|---|---|
| `FragmentBuilder` (L0 leaf) | passable CELLS within one leaf region | **6-connected BFS** (`±1` X, `±G` Z, `±G²` Y) |
| `PyramidMerger.mergeUpFragments` (L1+) | child ITEMS within one parent | `xor != 1 && xor != 2 && xor != 4` over child SLOT indices — corner-adjacent children differ on ≥2 bits and are skipped |

The **L0 site needs no boundary alignment whatsoever** (a diagonal doorway wholly inside one 16³ leaf splits
that leaf's fragment today), so it is very likely the more common of the two. The L1+ site is §0.2's parent
split.

**This is NOT "switch the flood to 26-connected."** A naive widening squeezes the bot through a solid
corner, which `Diagonal.candidates` explicitly refuses (§2). A corner union must carry the same class of
evidence its face counterpart already carries:

- **L0** — admit a diagonal cell step only when **both orthogonal cells are passable** (`Diagonal`'s own
  rule; the mask is already in hand). Stays optimistic about headroom, consistent with R8.
- **L1+** — the existing union already requires face-footprint `overlap(...)`; a corner union needs the
  analogous test that the two children's footprints actually meet at the shared edge or vertex, not merely
  that their slot indices are diagonal.

**BOTH sites additionally require `TYPE_S` on BOTH masses, as a rule of its own (R38).** R27a's safety
argument — "the merge can only ever fuse two `TYPE_S` fragments" — was written as if it followed from
§4.1's precondition 4. **It does not:** §4.1 is a search-time gate with no authority over `FragmentBuilder`
or `PyramidMerger`, and as first written the merge rule carried no type test at all. Make it explicit:

> **A corner union is admitted only when both masses carry `TYPE_S`.**

The data is already in hand (`PyramidMerger` holds `itemType[k]` and ORs it into `compType[comp]`
immediately after the union-find), so it is one mask read inside the existing loop. **Without it a corner
union launders a typeless pure-air pocket into a surfaceable mass and hands the `airGated && typeB == 0`
gate a laundered fragment — bypassing at BUILD time the exact gate this whole document exists to work
around.**

**Note the evidence asymmetry, which runs OPPOSITE to the ship order.** The L0 rule carries a REAL
predicate over a mask holding every cell. The L1+ rule cannot: face footprints are per-face 2D extents, so
a child can have a `+X` footprint reaching its `+Z` extreme AND a `+Z` footprint reaching its `+X` extreme
**with no cell at the corner column at all**, and there is no orthogonal-sibling passability analogue
expressible in that data. So the site shipping FIRST (L1+) rests on the WEAKER evidence, admitted only
because it is self-healing, while the stronger-evidence site (L0) is the one gated on I4. **That inversion
is a risk-profile ordering, not an evidence ordering** — read it as such.

**Three consequences:**

1. **A merge cannot be retracted, and that is a different risk profile from an optimistic crossing.** A
   crossing is keyed `(A, fragA) → (D, fragD)` and the blame machinery can kill it. Two masses merged into
   one fragment leave **no crossing to blame** — the optimism is baked into a persisted fragment record.
   §4.10 is how a wrong merge gets corrected.
2. **It does not conflict with R18** ("search time, not build time"). R18 rejected pre-recording diagonal
   crossings because they cost region-generation time and extra bits on disk. A merge costs neither: no
   format change, no new field, and *fewer* fragments in the record.
3. **It does not replace §4.3.** Two corner-adjacent regions at one level are usually children of a single
   parent, so the merge unions them **at the parent level**; a same-level skeleton still rides the chain.

**The two sites have DIFFERENT risk profiles and are scoped separately (R27a).**

- **The L1+ `PyramidMerger` site is SELF-HEALING and SHIPPED.** A wrong parent merge produces false
  connectivity at L1 — but that connectivity is *predicated on the corner crossing existing*, so when an L1
  skeleton routes through the fused fragment, **L0 finds the only realization is the corner cut**, and when
  the block tier cannot walk it §4.6 invalidates `(A, fragA) → (D, fragD)`, which is precisely the row
  §4.10's re-merge consults. The parent un-fuses and L1 is repaired. Owner assessment: the cost is one
  wasted walk to the corner plus the evicted L1+ rows, against the status quo of a path the bot
  **physically cannot walk**. Capability-independence is fine — a place-capable bot can realize the corner
  by building.
- **The L0 `FragmentBuilder` site is NOT self-healing and is GATED ON I4 — it has NOT shipped.** A diagonal
  doorway wholly inside one leaf merges two masses into **one fragment, with no crossing anywhere in the
  graph**. The skeleton hops are "into fragment `F` via face X" and "out of `F` via face Y" — both real,
  realizable crossings. When the block tier cannot get from X to Y through the doorway, `blameHop` blames
  one of *those*, and the bot **blacklists a working crossing**. That is X1's silent-wrong-blame failure
  mode, and R30 has nothing to hang off because there is no corner edge to invalidate.

### §4.10 Correcting a wrong merge — re-merge on invalidation (R30, owner design 2026-08-28)

When a corner crossing is invalidated, **re-run the merge upward**: the corner that justified unioning two
children is gone, so the parent's fragment splits, and the split propagates L1 → L6. This is also what
corrects §4.6's roll-up gap — coarse levels are fixed **structurally**, by rebuilding their fragments from
children that no longer union, so the fact that diagonal rows never roll up *as blame* stops mattering.

**Why it settles instead of oscillating — the level discipline is the whole argument.** The obvious
objection is that the split renumbers fragments, breaking the very invalidation row that would stop the
corner being re-emitted, so it re-merges and loops. It does not, because **the row that gates re-emission
and the ids that shift live at different levels**:

- `RegionCrossingMemory` is indexed **per level**, so an L0 row names L0 fragment ids.
- A **cross-region** L0 corner does not touch either endpoint's own fragment record: `FragmentBuilder`
  computes `A`'s fragments from `A`'s own cells, and refuting `A → D` changes none of them. **L0 ids do not
  shift.**
- So §4.1's precondition 6 still resolves, still gates L0 re-emission, and the merge consults that same
  surviving L0 row when deciding whether to union corner-adjacent children.

**CONDITIONAL on the row actually being durable (R39, §4.6a).** When `startScoped` withholds the record,
the per-plan `blacklists[0]` row still gates re-emission within the navigation but there is no durable row
for the merge to consult, so the parent stays fused: L1 keeps offering the corner and L0 keeps re-refuting
it, once per goal. Degraded, not broken, and still strictly better than the §0 total refusal. **Read R27a's
self-healing claim as holding for corners refuted at distance, not universally.**

**What IS lost: every L1+ invalidation row for the affected regions** — not merely the corner ones. Those
rows name coarse fragment ids and the split renumbers them (`FragmentBuilder` assigns ids from a sequential
flood-order `kept` counter, so splitting fragment *i* renumbers *i+1..n*), and a row whose key no longer
resolves cannot be trusted to mean what it meant.

**Owner ruling: evict them and re-discover.** Note precisely what that costs. It is **not** a
correctness-preserving cleanup: connectivity only ever **decreases** on an un-merge, and losing an edge
never makes something passable, so the evicted negatives were still **true statements about the world** —
what went stale is their *keys*, not the facts. It is therefore a **lossy re-derivation chosen for
simplicity**: re-discovery re-earns those negatives the same way it earned them the first time, and the
loss can never admit something known-false, only make the search re-learn it.

**The eviction machinery already exists and already fires on this event shape** —
`RegionCrossingMemory.evict…Touching` is called from `HpaMaintenance` on the block-change flush, and
already performs containing-coarse eviction when any leaf beneath a coarse cell changes. A re-merge is the
same event: a leaf's fragments changed. *(A7 amends WHICH evictor — see §9.)*

**On how often this runs.** Invalidations in general are rare — they require having seen two regions as
connected and then finding they are not (flooded plains, coarse approximations meeting a pathological
reality, and usually no-place bots). "Refutation is the normal lifecycle of a wrong corner" is about the
per-corner outcome, not the absolute rate: §5 argues emission itself is very rare.

**Two residuals.** The intra-region L0 site has no crossing to invalidate, so this mechanism has nothing to
hang off there (I4); and a re-merge mutates fragment records — **I5, RESOLVED**: `RegionPathfinder` is
tick-confined (the planner pool runs only `BlockPathfinder` over `bakeSlabs`-cloned field arrays), so the
re-merge is a plain tick-thread call and needs no epoch machinery.

---

## §5 Expected emission rate, and why it is low (owner assessment 2026-08-28)

Assume a no-place bot, so precondition 1 passes and the mechanism is live.

- **Outside caves, the world is mostly flat-ish and spreads out in both X and Z.** There is almost always
  an adjoining fragment in the intermediate region — precondition 3 rejects.
- **Inside caves there is significant stone**, so intermediates probably have no fragment touching the
  corner — precondition 5 rejects.
- **High in the air most regions are `KIND_AIR`** and the bot is not up there anyway.
- **In a cave with a diagonal path, adjoining fragments and a `TYPE_S` opposite corner, ~99% of the time
  the walkable path is more than 1 block wide**, so it expands into the intermediates — precondition 3
  rejects.
- **A thin diagonal path floating in the air crosses at an EDGE rather than clipping a corner 93.75%
  (15/16) of the time** (§0.1).

Compounded: optimistic corner emission is **very rare** — which is what makes invalidation-as-the-only-
corrective affordable, and what keeps this design clear of R4 (which rejected admitting corners on all
hops of a thousand-hop FAIL *with no preconditions*).

**The one case this estimate does not cover** is §0.2's parent-fragment split, which needs no boundary
alignment and therefore does not get the 15/16 discount.

### §5.1 Instrument it — do not bound it on speculation (R25)

`RegionPathfinder.lastCornerStats()` counts: candidates considered · rejections **by precondition, 1..6
separately** · crossings emitted per level · crossings that reached a skeleton · crossings blamed /
blacklisted, **split NEAR vs FAR** (NEAR = `A ==` the failing search's start region, so `startScoped`
withheld the durable row and R30's un-merge has nothing to consume; FAR = recorded to
`RegionCrossingMemory` — §4.6a argues FAR dominates, and this counter is what turns that into a
measurement).

**The per-precondition rejection breakdown is the most valuable of these:** a mechanism that never fires
because a precondition is inverted looks exactly like a mechanism that never fires because the geometry is
rare, and note 1 is a live way to get that wrong.

---

## §6 Verification — what is GREEN and what is still OPEN

**GREEN (2026-08-29):** `regioncorner.walkin` RED→GREEN (`maxProj` −8.49 → +5.21); the new vertical pin
`regioncornerY.walkin` (**the "item 0" vertical pin** A1 refers to — stairRunway, base (−23,−44), the X
and Y region crossings coinciding on the final Ascend) GREEN; parkour 108/108; the `diag` family still green and still *nudged* off the degeneracy
(`addDiagTrial`'s nudge must remain, so those cards keep testing diagonal parkour rather than silently
re-testing this); course family at baseline (replan 18/18, swim 21/21, trapdoor 13/13, gate 4/4, ice 4/4,
iceparkour 23/23, swimmine 2/2, shaft 7/7); unit suite 1150/0 → **1175/0** (25 new tests, incl. the
refutation-lifecycle card driven headlessly through the real `onBlocked`, the R35 MIXED-intermediate crash
pin, the §4.10 consult/split pins, and I2's confirmation). `chiseledCompileCommon` green.

**STILL OPEN:**

- **The FAR-GOAL corner card is DEFERRED.** Same geometry, goal far enough that the corner is planned at a
  coarse level with the NavGrid unresident at the corner — **this is §3's deadlock, and the card that
  proves optimistic emission is doing the work the design exists for. Without it, the central choice is
  untested.** `ParkourCourse`'s `navBuildFootprint`/`navReadyAround` build nav over the whole start→goal
  corridor, defeating the unresidency premise; it needs a harness flag or a ReplanCourse/autotest host
  (**owner decision**).
- **The §4.9 L0 `FragmentBuilder` merge has no test** because it has not shipped (gated on I4).
- Items enforced by review/pre-existing pins rather than dedicated tests: the cascade matcher at L≥1
  (R41a — enforced by the pre-existing `fragGate` pin) and the free-fall extension (R41b — enforced by the
  restructure's review). **The L≥1 matcher rests on a geometric argument rather than a coded gate, so it is
  the one that would most benefit from an oracle.**

In-game repro: the `orebit-diag1` datapack rebuilds the exact geometry (`/function orebit:diag1`,
`orebit:start`, `orebit:markers`).

---

## §7 Related

- `internal_docs/HPA-FRAGMENTS.md` §2, §5 — the fragment model and its storage.
- `internal_docs/DESIGN-typed-fragments.md` §1–§2, §5.3–§5.5 — fragment types and record layout.
- `internal_docs/NOTES-region-tier.md` §1.1 / §2 — the two-hallways/cliff origin of entry-conditioning, why
  an ORDINARY crossing row is keyed physically while only the V-approach is conditioned (§4.6a), and the
  sentinel id space.
- `internal_docs/DESIGN-diagonal-vertical-moves.md` — `DiagonalAscend`/`DiagonalDescend`, §2.1's named
  fast-follows; O1/D7 there carries the retirement of the vertex edge-adjacent economy gate.
- `internal_docs/DESIGN-boxed-in-reachability.md` §2 — `isSealedWithin`'s closed-flood harvest, which R36's
  box exemption protects.
- The registered `capability-aware-flood-intent` item (connectivity as the actual movement predicates,
  `NOTES-region-deferred.md` #6) is the general form of this problem.
- v1 of this doc: **DELETED 2026-09-02**; its rejection rationale is the header, its surviving content §3.

Code seams worth knowing about (these `file:line`-free names are stable; the line numbers were not):
`RegionCostField.MIN_CROSS` (the `cheb × MIN_CROSS` admissibility bound §4.3.1 preserves) ·
`RegionPathPlan.NO_PORTAL` + every `hasPortal(i)` consumer · `WindowTargeting.isUsableTarget`'s
unbuilt-⇒-usable short-circuit · `CostPyramidCodec`'s `to-frag >= MAX_FRAGMENTS` filter ·
`FragmentBuilder`'s 6-connected leaf flood and sequential flood-order id assignment ·
`PyramidMerger.mergeUpFragments`' `xor` union test and its 16-bucket footprint quantization ·
`BlockPathfinder.collectRealizedCrossings` + `PathPlan.blameHop`/`blockedHop` (read together they FORCE
§4.4's X → Y → Z order) · `RegionPathfinder.expandNode`/`relaxFrag` (the gates that create the gap, the
physical-key blacklist probe, the edge formula, the floor R31 leaves in place) ·
`RegionPathfinder.costToGoalField`/`isSealedWithin` · `UNBUILT_EXCURSION_BOUND` /
`MAX_UNBUILT_SHELL_DEPTH` · `NavGridView.built`/`UNBUILT` · `HierarchicalRegionPlan.onBlocked`'s
`recordToMemory && !startScoped && !virtualGoalHop` gate, `handDown`, `extendL0`, `RegionTube`/`TUBE_MARGIN`,
`onBotMoved`'s advance loop and its RESIDUAL RE-DERIVE-PROGRESS HAZARD comment ·
`RegionAddress.OCTREE_TOP`/`regionY`/`MAX_COARSE_LEVEL`.

---

## §8 Decisions ledger

### RATIFIED

| # | Decision | Where | Date |
|---|---|---|---|
| R1 | The gap is real, fails CLOSED, and is worth machinery despite its rarity | §0 | 2026-08-24 |
| R2 | Widening region adjacency to 10/26 directions is not affordable — the node key has zero spare bits | §1 | 2026-08-24 |
| R3 | A raw block search with no skeleton is rejected — the two-tier design collapses without sub-goals | §1 | 2026-08-24 |
| R4 | A blanket "retry admitting corner steps on FAIL" is rejected — impossible bee-lines over thousands of hops. §4.1's six preconditions are what keep this design clear of it | §1, §5 | 2026-08-24 |
| R5 | Encode the crossing as a CHAIN of ordinary single-axis face hops through virtual corner-cut nodes (one intermediate for a 2-axis corner, two for a 3-axis vertex) | §4.3 | 2026-08-24 |
| R6 | The corner-cut id needs its OWN codepoint; drop `MAX_FRAGMENTS` 62 → 61 and give the corner cut 61. **A sentinel means the SAME thing in every field and position** | §1, §4.3 | 2026-08-24 |
| R7 | The cap reduction's cost (one fewer fragment before collapse) is accepted | §4.3 | 2026-08-24 |
| R8 | **Connectivity is GUESSED AND RETRACTED.** A corner crossing is emitted **optimistically** from region-tier facts whenever the §4.1 preconditions hold; invalidation retracts it when the block tier cannot realize it. Proving it first is **not possible** (the NavGrid is unbuilt at distance, so proof-gating fails closed and deadlocks — §3) and even where possible **not worth it** (a per-crossing scan risks blowing the region tier's budget on approximation before block-tier A\* is ever reached) | §3, §4.1 | 2026-08-28, owner |
| R9 | The gap is NOT limited to the `Diagonal` class — it is any move crossing ≥2 axes. Three-axis crossings exist TODAY (`DiagonalSprintSwim`'s 8 corners) | §2.1 | 2026-08-27 |
| R14 | The corner node's expansion is special-cased: skip the generic face loop, emit only corner exits | §4.3 | 2026-08-27 |
| R15 | The block-tier target is the stored portal CELL, stamped with the centre of `D`'s corner-touching footprint ∩ the corner column; `isUsableTarget`/`snapInFootprint` then do their normal job | §4.5 | 2026-08-28 |
| R16 | The intermediate order is **X → Y → Z**, FORCED by `collectRealizedCrossings`'s decomposition (not a free choice) | §4.4 | 2026-08-27 |
| R17 | Blame is keyed DIAGONALLY: collapse corner runs in `blockedHop` and emit `(A,fragA) → (D,fragD)`. The invalidation graph stores from/to as two separate `long`s, so it can express that | §4.6 | 2026-08-27 |
| R18 | **Search time, not build time** — pre-recording diagonal crossings is region-generation overhead and extra bits on disk we do not have | §4 | 2026-08-27 |
| R19 | **`DiagonalParkour` IS in scope** — excluding gap-spanning moves creates a false FAIL. Automatic: nothing enumerates movements, so nothing can exclude one | §2.1 | 2026-08-27 |
| ~~R20~~ | **RETIRED, superseded by R31.** Was: bypass `relaxFrag`'s `max(edge, WALK_PER_BLOCK)` floor so the chain sums to ONE real move. The bypass buys ~0.59 ticks against region edges of 16–512 while risking `RegionCostField`'s `cheb × MIN_CROSS` admissibility bound. **Do not implement it** | §4.3.1, §4.8 | retired 2026-08-28 |
| R21 | The `MAX_FRAGMENTS` 62 → 61 decode guard was deferred to a pre-release checklist item, since no persisted region graph exists in any live world. Format-**adjacent**, not a format change: the count field is 6 bits with 63 as `FRAGMENT_COUNT_COLLAPSED`, so the WIDTH does not move — only a region already persisted with exactly 62 fragments needs to decode sanely. Second site: the codec's `>= MAX_FRAGMENTS` invalidation-row filter also discards previously-persisted rows naming the then-real fragment 61. **Superseded by A6, which ships the one-liner NOW** | §4.3 | 2026-08-27 |
| R22 | An already-invalidated crossing is a precondition, probed before anything else is paid for | §4.1, §4.6 | 2026-08-27 |
| R23 | Residency-aware REFUTATION (three-valued: refute only when the nav grid is resident over the ENTIRE candidate volume and no movement lands in `D`) is **DEFERRED** — a filter on top of optimistic emission whose value cannot be measured until corners are in flight. If ever built, its scan must be **MOVEMENT-DERIVED** (X3) | §3 | 2026-08-28 |
| R24 | A block-tier BLOCKED on a corner is **positive proof the crossing is not SAFELY traversable**, not a false negative. Corner refutations record as ordinary `PROV_PROOF` — no special provenance, no failure counting, no decay | §4.6 | 2026-08-28, owner |
| R25 | Emission rate is **instrumented, not bounded on speculation**. If a bound proves necessary it is a per-skeleton corner COUNT, never a shell-depth analogue — depth is the instrument for a receding frontier, and a corner is a fixed feature | §5.1, §4.2 | 2026-08-28 |
| R26 | `TYPE_S` is required on the destination fragment (and stated for the source). Fragment-level and therefore optimistic; deliberately excludes `DiagonalSprintSwim`, which §2.1 shows cannot strand a swimmer | §4.1 | 2026-08-28 |
| R27 | The INTRA-REGION corner cut is a **MERGE, not a crossing** — the HPA\* graph keys fragment residency, so two corner-connected masses in one region are **one fragment**. Recognise it in the union step with the same evidence the face union already demands — **never by widening the flood to 26-connected** | §4.9 | 2026-08-28, owner |
| R27a | **The two merge sites are scoped separately.** L1+ (`PyramidMerger`) is SELF-HEALING and IN SCOPE: false parent connectivity is predicated on the corner crossing, so L0 can only realize it via the cut and the block-tier refutation feeds R30's re-merge. L0 (`FragmentBuilder`) is NOT self-healing — a wrong merge leaves no crossing to blame, so `blameHop` blames a REAL crossing (X1's failure mode) — and is **GATED ON I4** | §4.9 | 2026-08-28, owner |
| R28 | A blame row that still names the corner-cut id after the §4.6 collapse is **DROPPED at encode**. A corner node can never itself be a goal approach, so the row shape is the mirror one (`D` is the approach, `fromFrag = CORNER`). The drop is **automatic** via the codec's TO-side `>= MAX_FRAGMENTS` filter — *which is a DECODE-side legacy cleanup, the write site already refusing these rows via `onBlocked`'s `virtualGoalHop` guard.* The OUTCOME holds; the originally-stated route to it did not | §4.6 | 2026-08-28, owner |
| R29 | The reverse cost field **does** carry corner cuts, via a direct `D → A` relax with **no intermediate node**: the field needs costs, never a face-shaped skeleton, so there is no corner node and therefore no `cfrom` identity for `dijkstra` mode to erase. `isSealedWithin` can no longer declare a corner-reachable goal SEALED | §4.8 | 2026-08-28 |
| R30 | A wrong merge is corrected by **RE-MERGING UPWARD on invalidation**: refuting a corner splits the parent fragment that corner justified, L1 → L6. Settles rather than oscillates because `RegionCrossingMemory` is per-level and a cross-region L0 corner never shifts L0 ids, so the gating row survives. Costs **every L1+ invalidation row for the affected regions** — **evict and re-discover**. Those negatives stay TRUE (connectivity only decreases); only their keys stop resolving, so this is a lossy re-derivation chosen for simplicity, not a correctness cleanup. Coarse levels are corrected structurally, not by blame (see I3) | §4.10 | 2026-08-28, owner |
| R31 | **The chain is priced per-hop with the ORDINARY edge formula, zeroing the virtual traversal term.** `transit(across X) == 0` iff `X` is the corner-cut sentinel, so `A.1 → B.61` carries the REAL across-`A` walk (which is what stops corners out-competing face crossings at `A`'s expansion) and the rest carry only their boundary term. The floor STAYS: a corner totals ≥2 ticks, a vertex ≥3, against a diagonal's ~1.41–1.73 — slightly dearer, which errs safe for an optimistic edge and clears `cheb × MIN_CROSS`. Also fixes `typeB = 0` for a virtual destination and anchors `wa`/`wb` on the CORNER COLUMN | §4.3.1, §4.8 | 2026-08-28, owner |
| R32 | **Corner-cut nodes carry `NO_PORTAL`.** Every DISPLAY-or-TARGET consumer already guards on `hasPortal(i)` (**except `handDown`/`extendL0` — see R37**), so it (a) stops `WindowTargeting` selecting a corner step and the forward-slide committing `windowStart` to it, (b) keeps the corner id out of `snapInFootprint`'s `rf.footprint(frag, face)` — whose only existing guard is `isVirtualGoal` — and (c) composes with R31, which never reads a virtual node's entry portal | §4.5 | 2026-08-28, owner |
| R33 | **Y-bearing corners are an L0..L4 mechanism.** At `level >= OCTREE_TOP` (5) the vertical extent is one slab, `ry` pins to 0, and `expandNode` already skips faces 2/3. L5/L6 are quadtree: the enumerator emits only the X+Z corner there, and the 3-axis vertex chain does not exist. §2.1's vertical example is an L0..L4 statement; at L5+ the same geometry is the §4.9 MERGE | §2.1 | 2026-08-28 |
| R34 | **An UNBUILT intermediate is precondition 3's business, not precondition 5's.** A null record has no `kind` but never reaches 5: unbuilt optimism asserts all lateral connections exist, `expandNode` crosses it as an ordinary uniform edge into fragment 0, and the no-place air gate cannot suppress it (`rfM != null && rfM.kind() == KIND_AIR`). Preconditions 4/5 only ever see regions that HAVE records | §4.1 | 2026-08-28, owner |
| R35 | **The corner short-circuit goes at the TOP of `expandNode`, before `typeA`.** R14's "skip the face loop" is insufficient: `typeA = rfN.typeBits(fragA)` and `countN` are computed above the loop, so a corner node in a MIXED region throws AIOOBE once `MAX_FRAGMENTS` is 61. The intra-region MINE block sits between them and would emit sibling edges out of a virtual fragment. Hides in testing because uniform-AIR/unbuilt takes the `uniformN` arm | §4.3 | 2026-08-28, owner |
| R36 | **The `RegionBox`/`RegionTube` containment test names `D`, never an intermediate.** The box is harmless either way but exempting it stops a virtual node setting `outOfBoxRejected` and voiding `isSealedWithin`'s harvest. The TUBE is not harmless: after `rx >> d` a corner's `B' = (D'.x, A'.z)` is a MIX, not a midpoint, so on the inside of a turn `B'` can miss a margin both `A'` and `D'` clear | §4.3 | 2026-08-28, owner |
| R37 | **`handDown` and `extendL0` do NOT guard on `hasPortal` — they fall back to `centerOf`**, which for a corner-cut step is the centre of the pure-air intermediate (handed DOWN as the finer level's sub-goal; and `extendL0`'s join test then compares against `CORNER` forever ⇒ permanent `degraded`). **Fix: walk the chain FORWARD to the next real step and read its portal** (that is `D`, ≤2 away, whose portal R15 stamps on the corner column). No new storage, R32 untouched. `extendL0`'s tail anchor takes the mirror BACKWARD walk. **Corrects R32's "every consumer already guards"** | §4.5 | 2026-08-28, owner |
| R37a | **GENERALIZED BY R40.** Chain atomicity is an ENFORCED invariant: a skeleton never begins or ends on a corner-cut step, and a chain is never split across a splice boundary | §4.5 | 2026-08-28, owner |
| R38 | **The §4.9 merge requires `TYPE_S` on BOTH masses, as a rule of its own.** R27a's "it can only ever fuse two `TYPE_S` fragments" did NOT follow from §4.1 (a search-time gate with no authority over the build sites), leaving R27a's capability-safety case resting on nothing. One mask read in the existing loop. Without it a corner union launders a typeless air pocket into a surfaceable mass and defeats `airGated && typeB == 0` at BUILD time. Note the evidence asymmetry: L0's rule is a real predicate, L1+'s footprint test cannot express orthogonal-sibling passability at all — the site shipping first has the weaker evidence | §4.9 | 2026-08-28, owner |
| R39 | **`startScoped` withholding a durable row is a PRE-EXISTING property of every optimistic crossing, not a corner defect — do not re-file it as a blocker.** Three corrections to the first review that did: (a) it does NOT bite `regioncorner.walkin` (that corner is realizable, so it never reaches the blame path); (b) near corners are not typical (`WINDOW_CELLS == 4`, search starts at the bot, so blame lands 1–4 cells before `A`); (c) a plain FACE crossing behaves identically. The per-plan `blacklists[0]` row always fires either way. **The one corner-specific residue is a QUALIFICATION on R30/R27a**: an un-merge consumes the withheld row, so §4.10 holds only for corners refuted from outside their own start region. Measured by §5.1's NEAR/FAR split rather than argued | §4.6a, §4.10 | 2026-08-28, owner |
| R40 | **No boundary ever lands on a virtual fragment.** No index naming a skeleton POSITION may name a corner-cut step; every producer walks past the run — FORWARD for a start/target/hand-down, BACKWARD for an end/anchor. Generalizes R37a. §4.5.1 carries the census. **`RegionPathPlan.splice` asserts it** rather than letting it surface three layers later as a finer level aiming at open air. `splice` RENUMBERS every step, so no corner index is stable across one | §4.5.1 | 2026-08-28, owner |
| R41 | **The two step consumers that do NOT read `hasPortal` are both SAFE, and the ARGUMENT is recorded rather than the conclusion.** (a) The cascade matcher is fragment-gated at L0 and region-only at L≥1 — safe there GEOMETRICALLY (the bot's floor cell is never inside `B`). Written out because `onBotMoved` carries a named RESIDUAL RE-DERIVE-PROGRESS HAZARD and a never-occupiable step is exactly that shape. (b) Window reach is counted in STEPS, so a corner costs 1 of `WINDOW_CELLS == 4` — accepted; but the free-fall extension's `ry(i) < ry(i-1)` scan is terminated early by a FLAT corner, so **it must compare each real step against the previous REAL step** (R41b) | §4.5 | 2026-08-28, owner |
| R42 | **A corner-cut node's `h` is measured from intermediate `B` — an accepted approximation** of the same magnitude the tier makes everywhere (every region node's `h` is region-measured; `hScale` is a greedy weight, not an admissibility guarantee). Costs re-expansion around a corner, never a path. Recorded so the silence is not read as an oversight, and as the first place to look if corner pops appear mis-ordered in a region trace | §4.3.1 | 2026-08-28, owner |

### REJECTED — do not re-litigate

| # | Rejected | Reason | Where |
|---|---|---|---|
| X1 | The DIRECT corner edge (`A → D` in one hop, no intermediate) | It destroys the from-region inference. `entryFace` is the only affordable way to name the region a region-scoped `fromFrag` belongs to; a corner edge lets two different predecessors mint the same key, and `fromFrag == 0` is the common case, so the collision is expected rather than theoretical. No spare `entryFace` codepoint exists. **The failure is SILENT — it blames the wrong approach** | §4.7 |
| X2 | Reusing fragment id 62 or 63 for the corner cut | Both existing sentinels are ONE-SIDED, so each leaves a real vacancy — but the corner cut is TWO-SIDED and needs a codepoint vacant in **both** fields | §1, §4.3 |
| X3 | A hardcoded offset/reach bound on a corner scan | It hard-codes today's movement set into the region tier, so registering a new movement silently fails to widen the scan and **the failure looks exactly like the original bug**. Dormant while nothing enumerates movements; binding again the moment R23's refutation is built | §3, R23 |
| X4 | Choosing the intermediate by the move's SWEPT BODY | Conflicts with `collectRealizedCrossings`'s fixed X → Y → Z order, which would make `blameHop` falsely blame the corner hop. **That argument alone is sufficient** — the secondary "nothing reads the intermediate's contents" rationale was FALSE (`WindowTargeting` reads every window step) and is withdrawn | §4.4, §4.5 |
| X5 | NavGrid-proven corner crossings as the emission gate (v1's whole design) | The NavGrid is resident only near the bot and has no live-block fallback; proof-gating fails closed at distance and **deadlocks** (you cannot prove it without being near, cannot get near without the route), the scan's availability is inverse to its value, and it would thread the whole block-tier read stack into a tier that has none | §3 |

### REQUIRES INVESTIGATION — the open questions

**These need agent research, not owner ratification.** Every *decision* in this document is made; what is
left is empirical work whose *result* may raise a new decision.

| # | Question | Status |
|---|---|---|
| I1 | Audit every `isVirtualStart` / `isVirtualGoal` call site — they take a bare `int`; a third sentinel is the moment to confirm the same-meaning invariant holds everywhere rather than by custom | approved by owner; **open** |
| I2 | Confirm §0.2 — does an L0 corner gap actually produce a spurious parent fragment split, or is it rescued by transitive union through a third child? | **CONFIRMED 2026-08-29** by a headless `PyramidMerger` property test (MC-free, deterministic): the split is real; the corner union fuses exactly the S+S case and the ¬S pin stays split |
| I3 | **Does re-merge (R30) fully replace escalation for coarse corners?** R30 corrects coarse levels structurally, which *should* make the never-rolls-up property (`faceOf → -1`) irrelevant rather than hazardous. Confirm: with re-merge in place, is there any path by which a coarse skeleton keeps re-emitting a corner the block tier refuted at L0? If yes, tube-drain escalation (`PROV_ESCALATION`) is still needed and must be shown to fire; if no, the escalation concern closes with R30 | **OPEN** |
| I4 | **GATE on §4.9's L0 site — the INTRA-REGION merge has no crossing to invalidate, so what triggers its split?** R30 hangs off refuting a cross-region corner; the L0 site has no crossing at all (the failure happens INSIDE one fragment, between its portals, so `blameHop` blames a REAL, realizable crossing — X1's failure mode). **This BLOCKS the L0 site**, which ships only once someone establishes that the both-orthogonals-passable test is tight enough to make a wrong L0 merge unreachable, or gives that site its own trigger. The L1+ site is unaffected and shipped | **OPEN — blocking** |
| I5 | Planner-thread safety of a re-merge | **RESOLVED 2026-08-29** by code evidence: `RegionPathfinder` is tick-confined (the planner pool runs only `BlockPathfinder` over `bakeSlabs`-cloned field arrays), so R30's re-merge is a plain tick-thread call and needs no epoch machinery |

### Scoping fact that should inform all of the above

`placement.canPlace` **defaults to `true`**, and the gap only exists for a no-place bot — so as the region
tier stands, **this whole mechanism is dormant for a default-configured bot**. It fires for
`placement.canPlace = false`, a documented supported configuration and the one `regionCornerPin()` uses. It
would become common if the region tier were made inventory-aware: `BotCaps` already computes an
inventory-effective place flag, but that feeds the realizability signature only. Threading it through is a
small change the owner expects to make eventually. **The gap fails closed, which is why rarity does not
bound the damage.**

---

## §9 Implementation record (2026-08-29) — the amendments are PENDING RATIFICATION

Implemented on `core` in one arc (26 files: 16 main + 10 test), verified on the mc-1.21 era, adversarially
reviewed (5 reviewers over the full diff), fix-passed, and gate-swept. Verification results are in §6.

**Perf (§6's hot-path gate; paired order-counterbalanced A/B, A1→B1→B2→A2):** block tier SHORT −1.5% /
MULTI −1.2% (noise); region plan OPEN_CAVERN/MULTI_FRAGMENT/LONG_CASCADE ±0.4% (noise); SEALED_DIG (a
`canPlace=true` 0.365 µs micro-plan) **+6.0% = +22 ns/plan ≈ the two design-mandated always-false branches
(R35 + precondition 1) at ~0.7 ns/expansion**; ZERO_CAP (the no-place control) **+99% (0.79 → 1.57 µs)** —
the sanctioned §4.1 detection cost, dominated by precondition 3 (`faceRouteExists`) running whenever the
synthetic full-face footprints pass precondition 2; rollup fold +7–9% (cold, a few per goal). **No
common-path regression.** If ZERO_CAP's 2× ever matters live, the lever is precondition ORDER (evaluating
the cheap D-side test 4 before 3) — **an owner call**, since §4.1 ratifies the order.

### Implementation amendments — PENDING OWNER RATIFICATION (A1–A10)

| # | Amendment | Why |
|---|---|---|
| A1 | **Y-axis ONE-BUCKET tolerance** in the corner-touch tests (`footprintReachesExtreme`, search + merge sides), and `cornerAnchor` clamps the pinned Y into the fragment's vertical footprint (R15's "∩" made literal) | Footprints are built from PASSABLE cells and floors are not passable, so both sides of a Y-bearing corner stop one bucket short of the vertical extreme — preconditions 2/4 as literally written reject §2.1's own vertical example (and the §6 item 0 pin). Horizontal extremes stay exact |
| A2 | **Chain boundary hops priced flat `WALK_PER_BLOCK`**, not `transitCost(wb−wa, typeB=0)` — the Δy between A's and D's corner anchors is unpriced across the chain | The exit hop has no real B anchor to difference from. Errs optimistic (more emission, refutation-corrected; never a wrong accepted path); `cheb × MIN_CROSS` unaffected. R31's formula would charge the Δy on the boundary leg — ratify flat, or specify a follow-up pricing the Δy on the exit hop |
| A3 | **`InvalidationRollup.foldOnce` bails when a corner-capable child pair exists** between the two parent fragments (corner-adjacent across the fold face, both items TYPE_S, footprints meeting — preconditions 3/5/6 deliberately NOT evaluated; conservative over-bail = the pre-existing safe degrade) | NEW RULE (review dim3 F1): the fold's kill-set enumerates face openings only, but the child A\* can now realize a parent crossing via a §4.3 chain — an un-bailed fold records a durable, persisted FALSE parent negative that R30 can never repair (the corner was never refuted, so no diagonal row exists) |
| A4 | **`blameTubeConfined` collapses corner runs** (shared `RegionPathPlan.collapsedHopKeys` with `blockedHop`) — this site joins §4.5.1's census, which missed it | Uncollapsed, its `PROV_ESCALATION` row names `(A) → (B, CORNER)`, which nothing probes; the parent re-emits the identical corner, the second blame hits the dedup bail, and `onBlocked` sets `failed = true` — the §0 fail-closed refusal resurfacing on the escalation path (also the only corrective for a NEAR/startScoped corner) |
| A5 | **`WindowTargeting`'s CENTER fallback walks `last` FORWARD past a corner run** before building the Result — the census's `choice.step` row assumed the two `hasPortal` loops covered every arm; the CENTER arm bypasses both | Un-walked, the block search is aimed at `centerOf(B)` (pure air, R37's "strictly worse"), and via the forward-slide → `maybeExtendL0` → `splice` the R40 assert becomes a reachable tick-thread crash |
| A6 | **`CostCodec.unpackRegion` decodes a legacy over-cap count (62) as CAP-COLLAPSED**, shipped NOW (R21's own one-liner; R21's "defer to pre-release checklist" is retired) | The audit found dev caches and the archived autotest worlds hit the AIOOBE the moment `MAX_FRAGMENTS` drops. Framing verified safe (`CostPyramidCodec.decode` frames records in length-prefixed run buffers and discards the bit offset); one region degrades to passFrac pricing instead of losing a shard |
| A7 | **`RegionCrossingMemory.evictCoarseTouching` (L≥1 only)** is R30's eviction — NOT the existing `evictLeafTouching` | §4.10 says "every L1+ row"; the existing all-levels evictor would erase the just-recorded L0 diagonal row that gates re-emission and feeds the merge consult — a subtlety the design did not call out |
| A8 | **`reconstructFragments` trims a trailing corner run** on the partial-best path — R40 enforced at the source; `maybeExtendL0`'s tail walk is thereby dead code (assert-backed) | A budget-drained search can select a mid-chain corner row as `bestRow`; a skeleton must never end on one |
| A9 | **Vertex C-node exit derivation walks `nodes.parent[]`** to recover A (C's key carries `fromFrag = CORNER`, which does not pin A) — two vertex chains sharing (B,C) collide and keep the cheaper parent | Accepted approximation; re-parenting cannot corrupt it (a `cfrom=CORNER` key is only ever relaxed from a corner row). Documented at the walk |
| A10 | **§4.10's consult**: exact `(leaf, fragment)`-keyed at parentLevel 1, region-masked over the corner leaf pairs at ≥2 (ANY surviving row in either direction refuses), sig-blind | The design specified only the L1 form; region-masked over-refusal at coarse levels degrades to get-close-then-figure-it-out. The I3 residual (capability-scoped consult) is documented in code |

**Minor, recorded, no ratification needed:** vertex precondition 3's edge-adjacent arm shipped as a
conservative economy gate and was RETIRED when the dry 3-axis moves landed — it is now the two-leg
fidelity test (`edgeRouteExists`; DESIGN-diagonal-vertical-moves.md O1/D7); §5.1's `[0]`/`[7]` counters are
per-row-pop and the field's reset stomps the forward search's stats (granularity documented at the
accessor); the cascade-matcher and free-fall items are enforced by the pre-existing `fragGate` pin + the
R41b restructure's review rather than dedicated unit tests; corner re-merge failures count in their own
`cornerRemergeFailures`, not `buildFailures`; the codec's legacy filter stays TO-side only (FROM-side
corner ids are unreachable post-collapse — recorded, not guarded).
