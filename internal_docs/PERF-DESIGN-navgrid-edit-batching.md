# PERF DESIGN — block-edit → NavGrid batching: dirty-cell defer + dedup (CONDENSED)

**Status: ALL THREE PHASES IMPLEMENTED + KEPT (s54).** The original doc was a PROPOSED design whose
own §5 recommended taking Phase 0 and PARKING Phases 1–2; **the owner ruled to build all three**, with
the keep/revert decision riding on the §6 BATCH A/B bars. Those bars were met. Nothing here is open
work — the value that survives is the cost accounting (§1), the flush-barrier contract (§4.4) that
every future nav-grid reader must respect, the invariant list (§4.6), and the measured numbers.
Public writeup: `docs/Optimizations/15_batching_the_repairs.md`.

**Where the code lives now:**
- `src/main/java/com/orebit/mod/worldmodel/pathing/NavGridUpdater.java` — `onBlockChanged` (the
  Phase-0 navtype no-op early-out + the enqueue path), `EDIT_EPOCH`, `flush`
- `src/main/java/com/orebit/mod/worldmodel/pathing/PendingPatches.java` — the per-level
  open-addressed dirty-cell queue (last-state-wins)
- `src/main/java/com/orebit/mod/worldmodel/pathing/NavSectionBuilder.java` — `patchCell` (single) and
  `patchCells` (the phased per-section drain)
- Barriers: `NavGridView.java:87` (ctor), `AllyBotEntity.java:640` (bot tick start),
  `OrebitCommon.java:198` (`onWorldTickEnd`, registered before `HpaMaintenance::flush`)
- Tests: `BatchDrainIdentityTest`, `NavGridEpochTest`; bench: `BatchEditBenchmark` (+ the
  `PatchStormBenchmark` gate)

**Commits:** Phase 0 `24e0173`/`b581016`; Phases 1+2 `f57c65e`/`dd7d395`; sequential-baseline seam +
`BatchEditBenchmark` `92d7880`/`44d1340`.

---

## §0. Measured outcome (paired interleaved A/B vs the sequential seam, two clean runs/side, from the `f57c65e` commit record)

| Shape | Sequential | Batched | Δ | per changed cell |
|---|---|---|---|---|
| BATCH_PISTON (26 clustered same-section changes) | 37,982 ns/op | 16,541 ns/op | **−56.5%** | 1,461 → 636 ns |
| BATCH_BLAST (~50-cell sphere across a section seam) | 117,155 ns/op | 38,126 ns/op | **−67.5%** | 2,055 → 669 ns |
| TOGGLE_PAIR (extend+retract per cell per drain) | 47,163 ns/op | 84 ns/op | **−99.8%** | dedups to zero patches |

Gates flat (`patchCell` untouched): PatchStorm SCATTER −2.5% / DIG −0.2% / TOGGLE −0.4% / SEAM −1.3%;
Pathfinder SHORT −0.6% / MULTI −0.4%. Keep-bar (≥3% BATCH_* win, no gate regression) met.

**Two implementation deviations from the design below — kept for the record, do NOT "fix" them:**

1. **§4.3's ordered-P3 depth phase is UNSOUND and was NOT built.** With two same-column changes both
   resident, the first cell's propagation truncates at the 15-cell cap on a non-fixpoint frontier and
   the second cell's repair early-outs on the freshly-written prefix. Caught by
   `BatchDrainIdentityTest`. Depth repairs run **interleaved per cell inside P1** — the sequential
   single-cell regime the cap+saturation argument is actually sound for; only the flags scratch/window
   work is phased. Depth was never the amortization target, so this costs nothing the batch bought.
2. **§6's REDSTONE bench shape was not built.** The Phase-0 gate lives in
   `NavGridUpdater.onBlockChanged`, which needs a live `ServerLevel` the Knot test classloader cannot
   stand up. `NavGridEpochTest` covers it through the package-private `changesGrid` seam instead.

---

## §1. Cost accounting (the reference analysis; line numbers below are pre-s54 and will have drifted)

### §1.1 The hook chain

One mixin — `LevelChunkMixin` `@Inject` at `RETURN` of `LevelChunk.setBlockState` (two signature eras:
`overlays/1.17` and `overlays/1.21.5`, where `boolean isMoving` became `int flags`) — fires
`BlockChangeEvents.fire`. Two listeners register on that seam at init:
- `NavGridUpdater.onBlockChanged` — the **block** tier. Was synchronous per block change.
- `HpaMaintenance.onBlockChanged` — the **region** tier, **already batched**: it adds the containing
  leaf's packed key to a per-level concurrent dirty SET and recomputes at most
  `MAX_LEAVES_PER_TICK = 8` in a `onWorldTickEnd` flush. The block tier was the outlier: same event
  volume, patched inline.

A per-level-tick drain cadence already existed three ways at `OrebitCommon.init` (`NavReclaim.tick`,
`ChunkNavLoader`'s budgeted build queue, `HpaMaintenance::flush`), so the block-tier drain slotted into
the same seam with zero new platform surface.

### §1.2 What `editEpoch` guards

`NavGridUpdater.EDIT_EPOCH` is a per-`ServerLevel` `int[1]` in a `WeakHashMap`, tick-thread confined,
no synchronization. Its ONE consumer is the follower's **terrain-recheck debounce**: `AllyBotEntity`
reads it at the settled boundary and skips the periodic window re-search when unchanged since the
plan's last search. Contract: *unchanged epoch ⇒ no built nav cell changed ⇒ the re-search would be
byte-identical ⇒ skip it*. Async searches do NOT read it (their staleness machinery is `NavReclaim`
+ settled-boundary adoption + this same epoch-gated re-search on the server thread).

Two properties that drove the design: it is a deliberately coarse **may-have-changed** signal
(level-global, includes the bot's own edits) — over-bumping is correct but costs a wasted re-search
per bot, under-bumping breaks the contract; and pre-Phase-0 it bumped **even for navtype-invariant
state changes** (a repeater ticking, a crop growing), because the only upstream filter was the
interned-reference check `oldState == newState`.

### §1.3 What ONE `patchCell` costs

| Step | Work |
|---|---|
| navtype write | 1 `grid.set` |
| **descriptor scratch rebuild** | **≈4,864 table reads** (4096 cells + 3×256 overscan rows) |
| flags window recompute | ≤45 cells (x±1 × y−3..y+1 × z±1) × `NavFlags.compute` |
| below-seam pass (only `ly < 3`) | a SECOND full `fillScratch` + a second window |
| floorGap fixpoint | ≤15 cells up, ≤1 seam, early-out |
| runUp fixpoint | own cell + ≤15 down, ≤1 seam, early-out |

**Measured total: ~1.4–2.1 µs/patch** (`PatchStormBenchmark`; TOGGLE ≈ the fixed-overhead floor,
SEAM ≈ the double-scratch ceiling). The TOGGLE→SEAM delta (~0.7 µs, dominated by the second
`fillScratch` + second window on seam rows) put one scratch fill at **0.4–0.8 µs — roughly a third to
a half of a typical patch**. That share was flagged as a *hypothesis*; the §0 BATCH numbers are what
confirmed the amortization was worth taking.

*(The flags window has since widened to `ly-3..ly+2` and the above-seam pass arms at `ly >= 14` — see
`PERF-DESIGN-navgrid-build.md` §C1. The shape of the accounting is unchanged.)*

---

## §2. The double-work being amortized

Two adjacent cells changing in the same tick (a piston pushing a row) run two back-to-back
`patchCell` calls. The first does a full `fillScratch` and recomputes a 45-cell window **including
the second cell's column, from its OLD navtype**; the second rebuilds the ENTIRE scratch (differing
in one entry) and recomputes 30 of the same cells. So per adjacent pair: **one fully redundant 4.9k-read
scratch fill + ~30 redundant `NavFlags.compute` calls**. Not a bug — the later patch always repairs
the earlier one's stale-neighbour flags, so the sequential end state is correct.

Scaling: a 12-block piston row in one section pays **12 scratch fills where 1 would do** (~59k scratch
reads vs ~4.9k) plus ~330 window-cell recomputes where ~150 unique cells suffice. The depth fixpoints
do **not** meaningfully double-work laterally (per-column, ≤31 cells, early-out); only same-column
multi-change ticks re-walk them, and the early-out caps that.

---

## §3. Event volume and the honest denominator

At the 2.1 µs/patch ceiling against a 50 ms tick:

| Scenario | fired changes/tick | patch cost/tick | % of 50 ms |
|---|---|---|---|
| Vanilla ambient (crops, fluids, mob griefing, a player mining) | ~5–50 | 10–105 µs | **≤0.2%** |
| One piston extension | ~25–50 | ~50–105 µs | ~0.2% |
| 20-piston contraption firing at once | ~500–1,000 | ~1–2 ms | 2–4% |
| Single TNT (power 4) | ~30–70 | ~60–150 µs | ~0.3% |
| 100-TNT chain in one tick | ~5,000 | ~10.5 ms | **~21% (one-tick spike)** |
| TNT-duper quarry / industrial redstone | 10k–20k | 21–42 ms | tick-breaking |

**Everything above the TNT-chain row is outside V1's stated scale** (one ally bot per player,
vanilla-ish survival). Batching was **spike insurance, not a median win**. The two cases that
motivated it: (a) one-tick TNT/piston spikes landing 10–40 ms of synchronous patching inside a single
tick, and (b) the `editEpoch` side effect — a redstone clock anywhere on the level bumps the epoch
every tick, permanently defeating the debounce and re-arming a full window re-search per bot per
`TERRAIN_RECHECK_TICKS`. That re-search costs *milliseconds*, so **the epoch pollution was worth more
than the patch time itself** — which is why Phase 0 was the piece worth taking regardless.

---

## §4. The design

### §4.1 Phase 0 — the navtype no-op early-out

In `NavGridUpdater.onBlockChanged`, after the tracked-section lookup and **before** the epoch bump:

```java
final short newNavtype = NavBlock.navtypeFor(newState);
if ((newNavtype & 0xFFFF) == section.getTraversalGrid().navtype(lx, ly, lz)) return; // grid-invisible
```

**Correctness:** the resident navtype IS the navtype of the previous state, so equal navtype ⇒ equal
descriptor ⇒ identical flags/depth/portal-bit inputs ⇒ `patchCell` would recompute byte-identical
values; and the epoch contract (*unchanged epoch ⇒ re-search byte-identical*) is exactly satisfied by
NOT bumping. **Cost:** one `navtypeFor` lookup — already paid inside `patchCell`, so it moves rather
than adds — plus one grid read and compare. The portal check is subsumed (same navtype ⇒ same portal
bit). **Wins:** redstone churn, crop ticks and fence-connection updates stop paying patches entirely
AND stop defeating the debounce. NavBlock collapses tens of thousands of block states into a few
hundred navtypes, so this covers a large class of real-world block changes.

### §4.2 Phase 1 — the dirty-cell queue (defer to a drain point, dedup per cell)

**Data structure** (Hot-Path-No-Heap-Alloc: no `Map<Long,Short>` boxing — contrast `HpaMaintenance`'s
boxed `Set<Long>`, acceptable at leaf granularity, not at per-cell storm volume). A per-`ServerLevel`
`PendingPatches` in a `WeakHashMap` (same shape and same tick-thread-confinement argument as
`EDIT_EPOCH`; off-thread worldgen fires hit the untracked-chunk early-out first): open-addressed
`long[] keys` / `short[] pendingNavtype` (power-of-two, linear probe, grow ×2, start 1024 ≈ 12 KB per
level), key = `BlockPos.asLong()`, plus an append-order array for drain iteration and an O(1)
`pendingCount`. Cleared, not freed, at drain. **Insert-or-overwrite gives last-state-wins dedup free.**

**Enqueue:** tracked checks unchanged → compute `newNavtype` → let *effective* = the pending value if
already dirty, else the resident grid navtype; **if equal, return** (Phase 0 generalized: an
extend-then-retract piston pair in one tick collapses to zero pending work) → portal-index maintenance
from **event params** (`descriptorFor(oldState)`/`(newState)`) rather than grid reads, so it stays
order-exact under deferral → store/overwrite. **Do not patch.**

**Why store the navtype, not the `BlockState`?** `patchCell` reads nothing from the world — it
immediately reduces its state param to `NavBlock.navtypeFor(newState)`. So the entry needs only the
`short`, the queue stays primitive-pure, and no `BlockState` refs are pinned. *This also corrects a
tempting mis-statement:* a deferred patch does **not** "naturally read the final block state" (it
never reads the world at all) — final-state correctness comes from last-wins overwrite, which is
equivalent because the navtype is a pure function of the state.

**Drain v1 — dedup-only, `patchCell` verbatim.** Per pending entry, resolve the section fresh from
`NavStore` (chunk unloaded since enqueue ⇒ drop the entry — **never hold `NavSection` refs in the
queue**, which would fight `NavReclaim` retirement), skip if `pendingNavtype ==` resident, else call
`patchCell` with the pending navtype. Correctness is inherited: each `patchCell` starts from and
leaves a fully-consistent grid, so **any drain order is correct** — this is N real changes arriving in
sequence, just later. Buys per-cell dedup, toggle elimination, no-op elimination, and a spike moved to
a drain point we control. Does NOT buy the §2 scratch amortization.

### §4.3 Phase 2 — per-section phased drain (the scratch amortization)

Group pending cells by section; per section: **P1** write all pending navtypes (`grid.set`, stale
flags); **P2** ONE `fillScratch` + `recomputeWindow` per changed cell (or over the union bbox when
dense), ONE below-seam pass per section-pair when any `ly < 3` cell is pending; ~~**P3** phased depth
repairs~~ — **NOT BUILT, unsound; see §0 deviation 1. Depth runs interleaved per cell inside P1.**

Equivalence: flags are a pure function of the final navtype field, and §2 showed sequential patching
ends at flags = f(final navtypes) over the union of windows; P1+P2 computes that function directly.
**Final grid state byte-identical to sequential; intermediate states differ — made unobservable by
§4.4.** The identity guard (`BatchDrainIdentityTest`) is mandatory, not optional.

*(The P3 ordering argument, for the record in case a phased depth pass is ever revisited: within a
column `patchFloorGap` must run bottom-up — it propagates upward and seeds from the changed cell's
own stored gap, which depends only on cells below — and `patchRunUp` top-down, by the mirror argument.
Both fixpoints have a coincidental-match early-out, which is exactly what the 15-cell cap breaks when
two changes in one column are both resident.)*

### §4.4 Sync-read safety — flush barriers, not a fixed drain phase

**The tick-ordering fact that forces this.** Block changes originate in MULTIPLE phases of
`ServerLevel.tick`: scheduled block/fluid ticks and random ticks run before entity ticking; TNT
entities explode and mobs grief DURING entity ticking, interleaved with `AllyBotEntity.tick` in
unspecified entity order; piston block-events and block entities run in yet other phases. The sync
search runs *inside* the bot's entity tick. So **no fixed drain point can both precede all same-tick
producers and follow them** — a tick-end-only drain would hand this tick's bot searches last tick's
grid, violating the property the updater exists for ("each window's block search sees current terrain,
including the bot's own break/place edits").

Inline patching gave every reader *read-your-writes at any instant*. Batching preserves exactly that
for server-thread readers via **flush-on-read barriers** — `flush(level)` drains the level's queue and
costs one `pendingCount != 0` test when empty:

| Barrier | Covers | Cost when clean |
|---|---|---|
| `NavGridView(ServerLevel)` ctor | every sync block search (all `new NavGridView(level)` sites in `PathPlan`, `AllyBotEntity`, `ProbeCommand`) | one predicted branch per SEARCH — a static int test against a whole per-search setup bill. The synthetic ctor and `overSections` used by JMH/tests bypass it, so benchmarks are untouched |
| start of `AllyBotEntity`'s server tick | region-tier reads that do NOT go through `NavGridView` — lazy `LeafCostComputer`/`FragmentLeafComputer` mini-pathfinds read `NavStore` sections directly | one test per bot per tick |
| `onWorldTickEnd`, registered **BEFORE** `HpaMaintenance::flush` (listener order = registration order) | catch-all: `HpaMaintenance.flush`'s leaf recomputes read patched grids; guarantees the queue is empty across tick boundaries | one test per level per tick |

Async workers (`PlanExecutor`, `NavGridView.background`) get **no weaker guarantee than before**: they
already raced fire-time `patchCell` writes with no ordering (tolerated by design — settled-boundary
adoption + the epoch-gated re-search repair staleness; `NavReclaim` guards section lifetime). The
drain issues identical `grid.set` writes on the same thread, just later within the tick.

### §4.5 `editEpoch` bumps at ENQUEUE, not at drain

- **Enqueue-time (shipped):** semantics are the pre-batch ones verbatim. The one consumer reads the
  epoch inside the bot's tick, which sits BEHIND the bot-tick-start barrier, so by the time an advanced
  epoch triggers `refreshWindow` the grid is already drained. No staleness hole, no new spurious
  replans. **Unconditionally safe regardless of barrier-set completeness.**
- **Drain-time (REJECTED, deferred):** strictly fewer spurious bumps, but its correctness leans on
  *every epoch read being behind a flush barrier* — any future epoch consumer added outside a barrier
  would see "unchanged" while changes sit queued and silently skip a needed re-search. Phase 0 already
  removes the worst epoch pollution at enqueue with no such coupling.

Dedup nuance: with enqueue-time bumps a piston extend+retract still bumps twice for net-zero grid
change — identical to before (which bumped twice AND patched twice), so debounce behavior is unchanged
while the patch work disappears.

### §4.6 Invariants (the review checklist — still binding)

1. **Read-your-writes on the server thread**: any server-thread nav-grid read observes every change
   fired before it (the §4.4 barrier set).
2. **Queue empty at tick end** (the `onWorldTickEnd` catch-all): pending state never crosses a tick.
   *Structural consequence:* unlike `HpaMaintenance`'s 8-leaf budget, the block tier can **never**
   amortize a storm across ticks without giving up read-your-writes.
3. **Final-state equivalence**: after any drain the grid equals what sequential fire-time `patchCell`
   calls would have produced from the same event stream.
4. **No `NavSection`/`BlockState` refs in the queue**: packed-position keys, navtype-short values,
   sections resolved fresh at drain (unload ⇒ drop) — no interaction with `NavReclaim` retirement.
5. **Epoch never under-reports**: every enqueue that could change the grid bumps; Phase 0's skip is
   provably grid-invisible.
6. **`NetherPortalIndex` accuracy**: portal add/remove decided from event params at fire time.
7. **No new per-A\*-node or per-grid-READ cost**: barriers sit at search/tick granularity, never on
   `NavGridView.navtypeAt`-class paths (the branch-prediction rule).

**Standing risk:** a missed barrier is a sync search over a stale grid — a *silent* failure (a slightly
wrong path, a phantom BLOCKED) that would be miserable to diagnose. Drain ordering vs
`HpaMaintenance.flush` is load-bearing and enforced only by registration order. `patchCell`'s "grid is
always consistent" invariant is now conditional on barrier discipline. Phase 0 shares none of this.

---

## §6. Measurement plan (as executed) and the pre-registered bars

`PatchStormBenchmark` (SCATTER / DIG / TOGGLE / SEAM, one isolated `patchCell` per op) **cannot see a
batching win** — it measures the per-patch unit cost. It stays as the **regression gate**: the enqueue
path plus drain dispatch must keep the effective single-change cost within noise of the direct call
(single change per tick IS the common case; bar ±3%).

New shapes, run as paired interleaved A/B against a sequential-baseline seam (`BatchEditBenchmark`):
1. **BATCH_PISTON** — 26 clustered same-section changes drained as one batch vs 26 sequential
   `patchCell`; the §2 double-work directly. Metric: ns/changed-cell.
2. **BATCH_BLAST** — a ~50-cell sphere spanning a section seam (scratch amortization + below-seam
   dedup); the TNT shape.
3. **TOGGLE_PAIR** — extend+retract per cell per drain; the cleanest headline for defer+dedup alone.
4. **REDSTONE** — navtype-invariant state changes, to prove Phase 0. **Not built** (§0 deviation 2);
   `NavGridEpochTest` covers it through `changesGrid`.

**Correctness guards (mandatory, shipped):**
- **Identity** — `BatchDrainIdentityTest`: randomized change sequences (same-cell toggles, same-column
  stacks, seam rows, the direct-seam duplicate case) applied sequentially via `patchCell` vs via
  enqueue+drain; final `short[]` grids AND depth `byte[]`s must be byte-equal, both drain-order
  randomized and phased.
- **Barrier** — enqueue N changes, construct a `NavGridView(level)`, assert reads see final state and
  `pendingCount == 0`; same through a simulated bot-tick entry.
- **Epoch** — `NavGridEpochTest`: Phase-0 skips don't bump; real changes bump as before; a debounce
  read after a barrier never observes queued-but-unbumped state.

**Refutation criteria (pre-registered, for the record):** Phase 1 refuted if BATCH_PISTON/TOGGLE_PAIR
show <3% per-cell win or SCATTER/SEAM single-change cost regresses >3%. Phase 2 refuted if its
marginal win over Phase 1 on BATCH_* is <3% (i.e. the §1.3 scratch-share hypothesis fails). Phase 0
had no perf refutation criterion — kept on correctness, since its cost is structurally ≤ the
alternative. All met (§0).
