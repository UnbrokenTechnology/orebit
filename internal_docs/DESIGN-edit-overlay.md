# DESIGN — the per-pop edit overlay and the deferred diff index

**Status: IMPLEMENTED, MEASURED, SHIPPED (core commit: see git log — `perf(pathfinder): edit overlay + deferred diff index + nine read-once conversions …`, 2026-09-04). Measured under the one-JVM-per-arm protocol, four arms (§5.4).** Every search result is byte-identical to the pre-overlay code in every arm (§5.2), so the wall-clock delta is the whole verdict.

Authored 2026-09-04 on the mc-1.21 era, JDK 21, `PathfinderBenchmark` (single JVM, `forks=0`, as every
number in the perf arc). Companion to `DESIGN-move-finders.md`, which attacks read COUNT; this document
attacks read COST — what one fine read pays once it is issued — and leaves the count untouched (§7.1).
Provenance is named per number: **measured** = a JMH or instrumented-counter run this session;
**inferred** = reasoning from source or from a profile, and profiles are the thing §2.2 says not to trust.

---

## 1. The one-paragraph version

The block-A* prices every node against the world *as the path will have edited it*. Historically that
diff (`PathEdits`) was consulted by **every fine read**: `descriptorAt`/`descriptorOf` called
`PathEdits.kindAt` — a six-compare bounding-box test, then inside the box a hash probe — and on the
edit-heavy shapes that was ~290 probes per pop, 86–99% of them bounding-box rejects (§2.1). The overlay
inverts it: each pop **writes** its diff into the search's private copies of the touched `NavSection`
packed arrays (as resident navtypes), the movements read the grid raw, and the writes are **undone**
before the next pop. `PathEdits` is still built every pop — it is the authority for the cuboid extractor's
edit shrink, the `headroomProves` coherence boxes and the per-read fallback — but its hash table is now
built only when one of those consumers actually asks (§4). Measured (§5.1): −24.5% QUARRY, −16.8% SPIRAL,
−6.2% FLOOD, flat on TOWER/MULTI — and **+13…+19% on the plain-terrain scenarios**, traced to one extra
field load and null-branch per read, which the current tree removes (§5.3) and which is what the pending
re-measurement is for.

---

## 2. The measured basis

### 2.1 Instrumented `kindAt` outcomes per pop (measured, one run each, counters in the sanity dry run)

| scenario | probes/pop | bbox-reject | 16×16 column-mask-rejectable | probe HIT | miss |
|---|---|---|---|---|---|
| FLOOD | 287 | 91.2% | — | 8.8% | 0% |
| TOWER | ~300 | 86.2% | — | 13.8% | — |
| BRIDGE | 95 | 99.3% | — | — | — |
| SPIRAL | 91 | 86.1% | 6.5% | 7.1% | — |
| QUARRY | 242 | 72.3% | 20% | 6% | — |

Two readings. First, the probe is almost never *useful*: even on FLOOD, where every pop carries edits,
nine probes in ten answer "not in the box" after six compares that the read path paid for anyway. Second,
a cheaper per-read filter (a 16×16 column mask, considered and not built) would have converted at most
6.5–20% of the remaining probes, on two of five scenarios — it attacks the wrong term.

Chain statistics (measured, same runs) decide the *shape* of the write side:

| scenario | chain depth/pop | edit-bearing rows/pop | cells written/pop | consecutive pops share the chain? |
|---|---|---|---|---|
| FLOOD | 23.6 | 18.4 | 18.4 | **no** — same 3.9%, common suffix 0.00 |
| TOWER | — | — | — | 96.3% *extend* the previous chain (a dive) |
| BRIDGE | — | — | 1.8 | 94.7% same chain |

FLOOD is the case that matters (it is the one with a real per-pop write bill) and it is the one where a
cross-pop diff cache — "keep the previous pop's writes, patch the difference" — is worthless: successive
pops are siblings in a cone of partial pillars, not parent and child. So the design is the simple one:
full undo, full re-apply, every pop. TOWER's 96% chain extension would benefit from incremental apply, but
TOWER's cells/pop is small enough that §5.1 shows it flat either way.

### 2.2 The JFR misattribution — why profile shares could not size this (measured, then refuted)

The FLOOD CPU profile (`-Pprof=cpu`, `jdk.ExecutionSample`, **without** `-XX:+DebugNonSafepoints`)
booked `PathEdits.kindAt` at **36.7% self time** (TOWER 41.1%), `markIfAbsent` 12.8%,
`placesIntersectColumn` 6.2%, and `NavGridView.sectionAt` at only 3.2%. That profile is what motivated the
arc. After the overlay removed every per-read `kindAt`, the same profile showed `kindAt` **0%** and
`NavGridView.slotAt` **15.5%** — yet FLOOD wall clock moved ~6%.

The mechanism (inferred, and consistent with the JDK's documented sampler behaviour): without
`DebugNonSafepoints` the sampler snaps a compiled PC to the nearest safepoint debug-info point, so the
section-resolve cost of the read was being booked to the probe that *followed* it. `kindAt` was not 37% of
the search; it was the safepoint after the expensive part. **Profile shares are not a sizing tool on this
hot path; only A/B wall clock is.** The flag is being added to the `-Pprof` bench JVM args so future
`cpu.jfr` dumps attribute at instruction granularity — but the rule stands regardless, because inlining
still blurs self-time across the whole inlined body.

---

## 3. The mechanism

### 3.1 The read side — `NavGridView`

The per-search chunk cache (`ccKeys`/`ccVals`, 512 open-addressed slots, one boxed `chunks.get` per
distinct chunk) gains a parallel row per slot: `ccArrays[slot]` = the chunk's **per-section read arrays**,
one `short[4096]` reference per section, filled once in `lookupSlot`'s cold path from
`TraversalGrid.raw()`. The single-slot front cache keeps `cacheArrays` beside `cacheSections`. A fine read
is then `slotAt`: one chunk-key compare, `cacheArrays[sectionIndex]`, `a[cellIndex]` — two dependent loads,
and **no overlay field, no overlay branch**. `packedAt`, `flagsAt` and `descriptorAt` are all views of
that one slot.

Attaching an overlay is a pointer swap: `overlayWrite` copies the live section array into a pooled
`short[4096]` on that section's first edit of the search, installs the copy as `ccArrays[slot][section]`,
and rewrites the **navtype bits only** (`NAVTYPE_MASK`; the six flag bits stay the live, unpatched ones —
exactly what the per-read fold left them, since it never touched flags either). `clearOverlays` swaps the
live arrays back and returns the copies to the pool. Whether a section's read array is live or a copy is
decided when the pointer is installed, never per read.

### 3.2 The write side — `EditOverlay` (per thread, reused across searches)

Per pop, `BlockPathfinder` walks `current → root` exactly as before to build `PathEdits`; the same walk
pushes each edit-bearing `StepEdits` onto the overlay's row stack. `apply` then writes the splice baseline
first (the oldest history), then the rows **root → current**, and within a step door-sets, breaks, places,
each highest-index-first. Every write records `(array, index, previous value)` in an undo list;
`restore()` replays it newest-first before the next pop's walk. `end()` restores and clears at search exit
(in a `finally`, so a thrown search cannot leak a copy into the next search on that thread).

**Exactness argument (inferred from source, pinned by the byte-identical expansions of §5.2).**
`PathEdits.add` folds *first-seen-wins* over the current→root walk: nearest edit wins; within one step
places, then breaks, then door-sets, each list index-ascending. A sequence of plain overwrites in the exact
reverse order leaves, at every cell, the write that the fold would have kept — last-wins in reverse is
first-wins in forward. The value written is the navtype whose descriptor is *byte-for-byte* the constant
the fold returned (`PLACED_DESC`, `AIR_DESC`, `WATER_DESC`, `LAVA_DESC` — resolved once via the
boxing-free `NavBlock.navtypeOf(long)`, a Murmur3-finalised open-addressed reverse of the
descriptor table, 8192 slots over ≤1024 navtypes), or `withOpenableOpen` of the cell's **live** descriptor
for a door-set. So `descriptor(navtypeOf(slot))` on the overlaid grid equals what the layered read
returned. Flags are unaffected on both paths.

### 3.3 The fallback — `MovementContext.layered`

`apply` returns `false` when a cell cannot be represented: its section is unbuilt (`UNBUILT`), its chunk
fell off a saturated chunk cache (`OVERLAY_UNSUPPORTED`, `cacheSlot < 0`), or a toggled-openable
descriptor was never interned (`navtypeOf` = −1). The search then sets `ctx.setLayered(true)` for that
pop and `descriptorAt`/`descriptorOf` take the historical per-read `kindAt` fold. Partial writes already
made are harmless under it: a layered read consults the diff first for every edited cell, and un-edited
cells read the same value from either array. The switch is one predictable branch per read — the same
`if (!pathEdits.isEmpty())` branch that was there before, renamed.

`layered` **defaults to TRUE**, and only the search loop flips it off, per pop, after a successful apply.
Every context used outside the loop — tests, the HPA* leaf mini-searches, `explainFailure`'s
post-search re-run of the best node's candidates, `/bot probe` — folds per read exactly as before.

### 3.4 What stays LIVE, and why

| seam | reads | why it must not see the overlay |
|---|---|---|
| `sectionRawAt`, `depthRawAt`, `runUpAt` | live `NavSection` via `cacheSections` | the cuboid extractor's bulk scans read raw arrays that never carried edits; `NavGridCuboidsView.applyEditShrink` reconciles the diff afterwards |
| `CuboidExtractor` seed navtype | `livePackedAt` (new) | the seed must match the un-layered bulk scan, or an edited start cell grows a cuboid of the WRONG material — a pillar top would seed cobblestone against an air bulk scan |
| `floorGapAt`, `built` | live | the depth nibble is an un-edited-world property (`patchCell` maintains it on the live grid); `built` answers "is there a section", not "what is in it" |
| `EditOverlay.writeDoor` base read | `livePackedAt` | the per-read fold toggled the LIVE openable's geometry, so the overlay must too |

**Thread safety (inferred from structure).** The overlay is per-view and per-thread: the live `NavSection`
is never written, the copies come from a `ThreadLocal` pool, the undo record is a `ThreadLocal`
`EditOverlay`, and `NavGridView.background(level)` (the planner-pool view) already forbids live-chunk
access. A planner thread's overlay is therefore invisible to the tick thread and to every other planner
thread; `NavReclaim`'s epoch rule (a planner never reads a recycled section) is unchanged because the copy
is taken from the array the view already held.

---

## 4. The deferred diff index (`PathEdits.LAZY_INDEX`)

With movement reads served by the overlay, the `PathEdits` hash table has **two** consumers per pop — the
cuboid view's `applyEditShrink` (via `editCount`/`editAt`) and the per-read fallback (`kindAt`) — and on
most pops neither fires. Yet `add`/`addSnapshot` hashed every cell of every step every pop (`markIfAbsent`
was 12.8% of a FLOOD pop by the §2.2 profile — a number to be suspicious of, but the work is real:
~18 cells/pop on FLOOD).

So the fold is deferred. `add`/`addSnapshot` append the step to a pending list, count cells, and maintain
the two **bounding boxes eagerly** — the all-edits box and the PLACE-only box are read by
`headroomProves`/`placesIntersectColumn`/`editsDisjointFromColumn` on effectively every pop and cost only
six compares per cell. `ensureIndexed()` materialises the table and dense list on the first
`kindAt(long)`/`editAt`/`editCount` of the pop, replaying the pending steps **in the same order with the
same first-seen-wins fold**, so an indexed diff is byte-identical to the eagerly built one. `isEmpty()`
and the outer `kindAt(x,y,z)` box test read `pendingCells`/the boxes, so they stay index-free.

Bench arm: `-Plazy=true,false` → `lazyIndex` param. It is measured as a separate arm (C vs B in §5.1)
because it is independently revertible.

---

## 5. Results

### 5.1 The three-arm result (measured; one arm per JVM, 2 runs each, means, µs/op)

A = baseline (`-Poverlay=false -Plazy=false`), B = overlay, C = overlay + lazy index. Δ columns computed
from the rounded means (±0.2 pt).

| scenario | A | B (overlay) | C (overlay+lazy) | B/A | C/A |
|---|---|---|---|---|---|
| FLOOD | 21028.8 | 20654.9 | 19728.7 | −1.8% | **−6.2%** |
| TOWER | 68.8 | 66.3 | 68.9 | −3.6% | +0.1% |
| BRIDGE | 52.6 | 61.4 | 59.5 | +16.7% | **+13.2%** |
| SPIRAL | 315.3 | 277.0 | 262.3 | −12.1% | **−16.8%** |
| QUARRY | 4670.5 | 3670.3 | 3528.4 | −21.4% | **−24.5%** |
| CLIFFS | 41.4 | 49.7 | 49.1 | +20.0% | **+18.8%** |
| OPEN | 33.8 | 40.2 | 38.9 | +18.9% | **+15.1%** |
| SHORT | 21.3 | 25.2 | 24.4 | +18.3% | **+14.4%** |
| MULTI | 347.7 | 344.7 | 341.5 | −0.9% | −1.8% |

The split is clean: every scenario whose pops carry edits wins in proportion to its edit density
(QUARRY > SPIRAL > FLOOD), and every scenario whose pops carry **no** edits — where the old path was one
perfectly-predicted `isEmpty()` compare per read — loses ~15–19%. That is not the overlay's write cost
(there is nothing to write); it is the read path itself getting more expensive. §5.3 says by how much and
why.

### 5.2 Correctness pin (measured)

Expansions byte-identical in every arm: FLOOD 10001 · QUARRY 2159 (plan size 51) · SPIRAL 342 (59) ·
BRIDGE 58 · CLIFFS 63 · SHORT 27 · MULTI 27/72. Same plans. This is the property that makes the wall-clock
A/B valid at all (`DESIGN-move-finders.md` §8.1).

### 5.3 The plain-terrain regression, diagnosed (confirmed by §5.4)

The first implementation's `slotAt` loaded a per-view `cacheOverlay` field and null-tested it on every
read (fact, from the diff): resolve the section, load `cacheOverlay`, null-branch, pick the array. On a
pop with no edits that is **one extra field load and one extra branch per read** on top of the old
`section → TraversalGrid → short[]` chain — the same defect class as the reverted neighbour-prefetch
stencil (+7…+26% across all scenarios for one bounds branch per read, CLAUDE.md perf model), and the
same order of magnitude. At ~176 resolves per flat standing pop (§6) it does not need to be a mispredict
to cost 15%.

The fix is the §3.1 shape, and it is what shipped: the per-section read arrays are cached in the chunk-cache
slot, the overlay swaps an array pointer per slot at attach time, and the read path has no overlay branch —
**two dependent loads** (`cacheArrays[section]`, `a[idx]`) instead of the old four (`cacheSections[section]`,
`.getTraversalGrid()`, `.raw()`, `[idx]`). §5.4 confirms the diagnosis: with the branch-free read path the
plain-terrain arms came back BELOW the pre-arc baseline, because the read chain is now shorter than the
baseline's was.

### 5.4 RESULTS (measured; branch-free read path; one arm per JVM, 2 runs each, means, µs/op)

Arms: **orig** = the pre-arc baseline (the A column of the earlier three-arm run, §5.1); **A** = overlay off,
deferred index off, but ON the branch-free read path; **C** = overlay + deferred index; **D** = C + the nine
free wins (§6). Δ from the rounded means (±0.2 pt).

| scenario | orig | A | C | D | D vs orig |
|---|---|---|---|---|---|
| FLOOD | 21028.8 | 19273.3 | 17789.4 | 17273.8 | **−17.9%** |
| TOWER | 68.8 | 66.6 | 64.2 | 63.7 | −7.4% |
| BRIDGE | 52.6 | 47.5 | 45.8 | 43.9 | **−16.5%** |
| SPIRAL | 315.3 | 280.0 | 234.1 | 218.8 | **−30.6%** |
| QUARRY | 4670.5 | 4168.6 | 3155.8 | 3056.4 | **−34.6%** |
| CLIFFS | 41.4 | 37.3 | 37.1 | 35.4 | −14.5% |
| OPEN | 33.8 | 31.2 | 30.4 | 29.5 | −12.7% |
| SHORT | 21.3 | 19.8 | 19.1 | 18.2 | −14.5% |
| MULTI | 347.7 | 324.8 | 303.5 | 292.3 | −15.9% |

Reading:

- **The branch-free read path alone (A vs orig) is worth −7…−10% on plain terrain** — confirming the
  per-read cost model of §5.3: two dependent loads instead of four. This is also what erased the §5.1
  plain-terrain regression.
- **Overlay + deferred index (C vs A): −8% FLOOD / −16% SPIRAL / −24% QUARRY**, with no plain-terrain
  regression (TOWER/BRIDGE/CLIFFS/OPEN/SHORT/MULTI all flat-to-better).
- **The free wins (D vs C): −2…−5% everywhere.**
- **Expansions identical in every arm** (§5.2 counts, same plans).

Keep rule: ≥3% targeted win on the edit-heavy set, **no plain-terrain scenario regressing beyond noise**,
`SHORT`/`MULTI` flat, suite green. Anything else reverts without sentiment.

---

## 6. The free wins — intra-movement read-once conversions (landed separately)

Context: the read map (`scratchpad/perf/readmap.md`, from source at `core@02890ac`) counts **176 section
resolves per canonical flat standing pop over 29 distinct cells — 6.07× amplification**; the 15 prism cells
of `DESIGN-move-finders.md` §4 take 154 of them (87.5%), the bot's own floor cell F alone 27. Nine
same-cell double resolves *inside* one movement were converted first, as `DESIGN-move-finders.md` §6/§8
stage 0 prescribes. Expansions identical after every one (measured); resolves saved are per canonical pop
(inferred from the read map; "per non-standable cardinal" = 0 on flat ground, real on any ledge).

| site | conversion | resolves saved/pop |
|---|---|---|
| `noJumpFromBody(flags,…)` / `bodyTransitLight(flags,…)` overloads | Ascend 1 · Parkour 2 · DiagonalParkour 2 · DiagonalAscend 1 | 6 |
| `DiagonalAscend` prologue | hoist `startDesc`/`srcFlags` above the three gates | +2 |
| `Descend:106` bridge arm | `requireFloor(nx,dy,nz,dstDesc)` (the overload Traverse already used) | 1 per non-standable cardinal |
| `Pillar` | `canJumpFrom(long feet, long floor)` + `requireFloor(…, floorDesc)` | 3 |
| `Traverse:323` | `climbableFloorAt(pd)` descriptor-taking overload | 1 per non-standable cardinal |
| `Climb:477` `hanging` | reuses `d0` from the `onClimb` block | conditional (0 on flat) |
| `EditScratch.addBreak` | single `flagsAt` + `fluidVerdict(flags)` overload (generic to every break fold) | 5 (Descend 4 + MineDown 1) |
| `Swim` dry-pop sweep | `built`+`descriptorAt` pairs → `packedAt`/`descriptorOf` | 8 |
| `Ascend` place arm | `requireFootingOn(fd, flags)` overload | 12 |
| **total** | | **~37** (36 unconditional) |

176 → ~139 resolves per flat pop, no behaviour change. What remains is **cross**-movement repetition —
F still resolved by ~10 classes — which is the prism's job, not this arc's (§7.1).

---

## 7. What this does NOT do, and what is next

### 7.1 The read count is untouched

The overlay makes a read cheaper; it issues exactly as many. `DESIGN-move-finders.md` — the prism and
the finder taxonomy — is unchanged by this arc and now attacks the remaining term: **count**. The two
compose: a prism fill through `slotAt` gets the branch-free two-load read for free, and the overlay's
exactness argument (§3.2) carries over unchanged because a prism value is just a cached slot.

One interaction to keep in view: the prism's §4.5 trap #1 (`descriptorAt` live-reads outside the built
grid, `packedAt` returns `UNBUILT`) is unaffected — `slotAt` returns `UNBUILT` for an unbuilt section and
`descriptorAt`'s live fallback sits above it, exactly as before.

### 7.2 A land census is still wanted

The 2026-09-03 census is water-dominated (`PERF-ARC-STATUS.md` §3.2) and the §2.1 counters are per
scenario, not per movement. Neither says what share of a flagship *land* pop's reads hits an edited
section, which is what would size the overlay's write bill on the real workload (FLOOD's 18 cells/pop is
the bench's pathological cone; the read map's canonical pop carries none). `DESIGN-move-finders.md` §7.1
wants the same run for a different reason; it is one measurement.

### 7.3 The measurement rule this arc established

The first A/B — the flag flipped inside one JVM, both orders — showed a **+10…+40% "second arm slower"
position effect** regardless of which arm went second. Not thermal (it did not decay with time): JIT
profile pollution, the first arm's type profiles and inlining decisions shaping the second arm's compiled
code. The standing protocol is therefore **ONE ARM PER JVM, alternated A B C C B A** — the
`bench-order-drift-trap` rule made strict. Flag-in-JVM comparisons are not evidence on this code base.

### 7.4 Open

- **Incremental apply for chain-extending scenarios.** TOWER extends the previous chain on 96.3% of pops
  and BRIDGE 94.7%; a "pop is a child of the previous pop → keep its writes, add one step" fast path
  would skip the full undo/re-apply there. Not built: both are flat in §5.1 (their cells/pop is small),
  FLOOD would not benefit (§2.1), and it adds a branch to the pop prologue that every scenario pays.
  Revisit only with a scenario that is both chain-extending *and* write-heavy.
- **`OVERLAY_UNSUPPORTED` on a saturated chunk cache** falls back to layered reads per pop. It cannot fire
  on the live windowed path (a window search touches a handful of chunks against 512 slots) but an
  unbounded search that walks > 512 distinct chunks would silently lose the win for its later pops. A
  counter, not a fix, is the right next step.
- **`DebugNonSafepoints` on the bench** — being added to `-Pprof`; until it lands, no `cpu.jfr` share from
  this code base should be quoted as a cost.
