# DESIGN — the read prism and the move finders

**Status: THE PRISM IS COMPLETE (2026-09-04). Both halves of §4 shipped the same day, as
`MovementContext.resolveNode` resident fields (registers-not-scratch, §4.4; see §9): first the popped node's own
FLOOR / FEET / HEAD cells (§9.1, −2…−9%), then the cardinal ring — the 12 remaining prism cells (4 cardinal
floors, 4 cardinal feet, 4 diagonal floors) as plain int fields behind 4-way switch accessors (§9.2, plain
terrain −13…−19%: CLIFFS −13.1%, OPEN −17.8%, SHORT −18.7%, BRIDGE −7.8%, MULTI −4.6%). Expansions
byte-identical on all 12 bench scenarios at each stage, JUnit 1187/0/0. What remains OUTSIDE the prism is
`EditScratch` fold reads (~12/pop) and `floorGapAt` (~8/pop); the taxonomy (§5) and the §7.1 measurement
still await owner ratification.**

Supersedes the sketch in `PERF-ARC-STATUS.md` §8 ("The Lateral / move-finder refactor"), whose central
premise this document **refutes** (§3). Authored 2026-09-04 out of the depth-nibble / LongFall arc; every
read count below was taken from source at `core@83a94ea` or from the census dump
`internal_docs/census-2026-09-03-flagship.txt`, and the provenance of each is named so a later reader can
tell measurement from inference.

Related: `DESIGN-longfall.md` (branch `longfall-arc`) — the arc that produced the instrumentation habits
used here, and whose §7 records why a movement-shaped optimisation failed where a read-shaped one should
not.

---

## 1. The one-paragraph version

The block pathfinder issues **233.70 read calls per pop** against **45.94 distinct cells** — a **5.09×
amplification**, i.e. a **77% repeat tax**. The repetition is not inside movements (commit `bb4fff6`
removed that); it is **across** them: 21 `Movement` classes each take bare `(x,y,z)` ints and independently
re-resolve the same cells. The bot's own floor cell is resolved **20.19 times per pop**. Fifteen cell
offsets account for **61% of all read calls** at ≥97.9% pop coverage.

So the fix has two layers, and they are one arc rather than two:

- **The PRISM** — resolve those 15 cells once per pop and have movements read the resolved values instead
  of re-resolving. This is a pure caching layer: it changes no emission, so expansion counts stay
  byte-identical and it is fully A/B-able. **How the values are represented is a first-class design
  question, not an implementation detail** — see §4.4, which argues for register-resident locals over a
  heap scratch and constrains the finder's method shape as a result.
- **The FINDERS** — regroup the 21 movements by *probe geometry* so that consuming the prism (and the few
  cells outside it) is natural rather than bolted on. This is a code-shape change that makes the prism's
  win reachable for the reads the prism does not cover.

**Do the prism first.** It is the larger number and the safer change.

---

## 2. The measured basis

### 2.1 Headline (census 2026-09-03, `PERF-ARC-STATUS.md` §3.1)

```
pops                : 1,549,400        read calls : 362,089,244
distinct cell reads :    71,173,367    calls/pop  : 233.70    distinct/pop : 45.94
amplification       : 5.09x            repeat tax : 77.0%   <-- the read-once ceiling
```

By accessor (calls/pop): `packedAt` 84.44 (36.1%) · `descriptorOf` 84.37 (36.1%) · `descriptorAt` 48.54
(20.8%) · `flagsAt` 10.39 (4.4%) · `built` 3.26 (1.4%) · `floorGapAt` 2.69 (1.2%).

`descriptorOf` costs **no section resolve** (it is a `PathEdits.kindAt` probe plus a `NavBlock.descriptor`
table index, `MovementContext:1085`), so the resolve-bearing traffic is `packedAt` + `descriptorAt` +
`flagsAt` + `floorGapAt` ≈ **146 resolves/pop**.

### 2.2 The prism, per offset (raw dump lines 119–133)

```
dy=0   (0,0,0)   19.776 @ 97.9%     <-- F, the single strongest number in the file
       (1,0,0)    7.989 @100%   (-1,0,0) 7.894 @100%
       (0,0,-1)   7.873 @100%   (0,0,1)  7.871 @100%
       (1,0,1) 3.688 · (1,0,-1) 3.686 · (-1,0,1) 3.675 · (-1,0,-1) 3.674  @100%
dy=+1  (1,1,0)   13.529 @100%   (0,1,0) 13.043 @100%   (-1,1,0) 12.871 @100%
       (0,1,1)   12.713 @100%   (0,1,-1) 12.692 @100%
dy=+2  (0,2,0)   11.671 @100%
```

**Sum = 142.645 calls/pop = 61.0% of all reads, over 15 cells.** Ratio ≈9.5 saved-calls-per-cell-filled —
better than every pre-baked envelope in §3.3's table, including the 150-cell `5x6x5@−2`.

Then a **cliff**, and the shape of the cliff is what makes the prism a natural solid rather than an
arbitrary cut:

| next tier | calls/pop each | popCover | why it is low |
|---|---|---|---|
| diagonal FEET `(±1,+1,±1)` | 3.106–3.122 | 65.5–66.3% | `DiagonalAscend`'s destination floor; that move is rarer |
| cardinal HEAD `(±1,+2,0)`, `(0,+2,±1)` | 2.942–3.027 | 64.1–66.6% | **`headroomProves` elides them** — a zero-read bit test on the flags word |
| `dy=−1` ring `(0,−1,0)`, `(±1,−1,0)`, `(0,−1,±1)` | 2.458–2.615 | 54.0% | **suspect — see §7.1** |

### 2.3 What the census CANNOT tell us

`PERF-ARC-STATUS.md` §3.2 invalidates the per-movement shares: ~84% of the run's pops come from 29 failed,
budget-exhausted searches in a single water crossing. **Nothing in this document uses a per-movement
share.** The per-offset coverage of the top 15 is defended in §3.3 as structural ("every pop reads its own
floor, body column and cardinal neighbours regardless of medium") and that defence holds. It does **not**
hold for `dy=−1` — see §7.1, the one open measurement.

Two further limits worth carrying: reads/pop `p90 = p99 = max = 511` is the `POP_HIST` clamp, so the tail
is hidden; and the run pins `pathing.async=false` with `syncSearchBudgetNodes=40000`.

---

## 3. What §8 got wrong, and why it matters more than the read counts

`PERF-ARC-STATUS.md` §8 proposes: *"Traverse / Descend / Fall are mutually exclusive on a given cardinal:
if `(nx,y,nz)` standable → Traverse; else if `(nx,y-1,nz)` standable → Descend; else → Fall."*

**That premise is false, and an `if/else` waterfall built on it deletes real edges.**

- **`Descend` fires on FLAT ground.** `Descend.java:118-123` — when `headroomProves` fails (and on flat
  ground it always does, because the standable neighbour at `(nx,y,nz)` gives the cell below it zero
  headroom), the three `requireAir*` calls run and `requireAirToward(nx, y, nz, entryEdge)` folds a
  **break** of the neighbour floor. So Descend emits *"mine the neighbour floor and step down into the
  hole"* on every cardinal of flat terrain, at ~7 grid resolves. **Every dig-down-and-step-in route the
  planner has comes from that branch.** Verified by reading the code, not inferred.
- **`Ascend` fires on flat ground too.** `Ascend.java:216 requireFootingOn` is the build-a-step-up place
  arm; `Traverse` `continue`s the direction but that does not silence a different class. This is
  staircase-up-in-open-air.

And two movements already emit **twice per cardinal**, deliberately:

- `Ascend.java:157-159` — `sameLevelJump` neither returns nor `continue`s, so Ascend can emit at
  `(nx,y,nz)` *and* `(nx,y+1,nz)` in one direction. The comment at `:146-149` says this is on purpose: "a
  refused +1 dest must not silence the dy=0 lip jump".
- `Traverse.java:323-339` — the climbable-top arm has no `continue` before the bridge arm, so both can emit
  at `(nx,y,nz)` at different costs.

### 3.1 The rule this establishes

> **A finder is a READ-SHARING pattern, not a control-flow pattern.** Resolve the neighbourhood once, then
> run **every applicable arm**, using the existing rise/standability gates as *filters*. Never as an
> `else` chain.

Where the gates need to be disjoint they already are, exactly — `Traverse`'s `rise(0,…) <=
STEP_ASSIST_MAX_RISE` against `Ascend`'s `rise <= 9 → return` / `rise > 20 → continue` partition the lip
window with no gap and no overlap (`Traverse:193-195, 266-267` vs `Ascend:178-179, 264-265`). Where they
are *not* disjoint, the overlap is load-bearing.

### 3.2 The same-destination cases a waterfall would silently break

`MovementRegistry.java:79-83` says *"Order matters on cost ties only: relaxation rejects non-strict
improvements, so the earlier-listed movement wins an equal-g destination."* That is accurate about ties
(`BlockPathfinder:1132` requires a strict improvement) but is **easy to misread as "duplicate emissions do
not happen"**, and that reading is false:

- **`Climb`'s §3.7 dismount vs `Traverse`** — same destination `(nx,y,nz)`, costs **15.44 vs 4.633**. Not a
  tie; the cheap one wins on price. `Climb.java:491-495` documents the edge as deliberately DOMINATED and
  leaves the arbitration to the relaxer. A waterfall would make the outcome depend on branch order.
- **`WalkOff` `(±2,−1,0)` vs `Parkour`'s falling arm at `c=2, dr=1`** — the same cell. They cannot both fire
  only because `WalkOff.eligibleTakeoff` refuses whenever a jump is legal. That anti-hijack guard is the
  one piece of ordering logic a finder must reproduce **exactly**, not re-derive.
- **`Fall`'s `tryHang` divert** (`tryLanding:585-587`) replaces its own emission with one at
  `(nx, runBot-1, nz)` — a cell the caller never named. A finder must not assume the emitted cell is the
  one its geometry selected.
- Bridge (`Traverse:339`) / `Fall`'s landing / `Descend`'s place arm (`:106`) are **three** emissions over
  one lip. §8 anticipates the first two and not the third.

---

## 4. The prism

### 4.1 Shape

The 15 offsets of §2.2: the full **3×3 floor footprint** at `dy=0`, the **5-cell cross** at `dy=+1`, and
the **single head cell** at `dy=+2`. Filled once per pop, after the `PathEdits` diff for that node is
rebuilt (`BlockPathfinder:915-921`), so entries are edit-aware exactly as `descriptorAt` is today.

### 4.2 Why this shape is the finder question, not a separate one

The `dy=+1` cross is the discovery that makes the two arcs one. **`(nx, y+1, nz)` — the four cardinal feet
cells, 64.8 calls/pop between them, all at 100% cover — are simultaneously:**

- `Ascend`'s **destination floor**,
- `Traverse`'s **step-assist target** (`Traverse:262`),
- `Climb`'s **lateral grab target** (`Climb:485`),
- `Diagonal`'s and `DiagonalDescend`'s **corner-clearance cells** (`Diagonal:84-91`,
  `DiagonalDescend:82-89`),
- and `DiagonalAscend`'s corner columns at their lowest row (`DiagonalAscend:128-139`).

That single ring is the largest concentration of cross-movement duplication in the table. A
"takeoff facts" prologue scoped to the bot's own column (`(0,0,0)`, `(0,1,0)`, `(0,2,0)` = 44.5 calls/pop)
would have missed all of it. The prism is ~3× that and subsumes it.

So: **prism = the shared read layer; "takeoff facts" = a thin derived-bit layer on top of it**
(`solidFooting`, `reducesJump`, `noJumpFromBody`, `isSlow`, `isStair`, `bodyTransitLight`, headroom), each
of which is a zero-read bit test once its cells are resident.

### 4.3 Fill strategy — this is load-bearing, not an optimisation

**Fifteen naive `descriptorAt` calls would cost what the prism saves.** The fill must resolve the
`NavSection` once and index into it: `sectionRawAt`, the accessor `CuboidExtractor` already uses. All 15
cells span `dy = 0..+2` and `dx,dz = ±1`, so a typical fill is **1 section resolve** (worst case 4 chunk ×
2 section, when the pop sits on both a chunk and a 16-row boundary).

### 4.4 Representation: REGISTERS, not a scratch array (owner, 2026-09-04)

**The naive framing — "fill a scratch array, movements read the scratch" — undersells the prism and may
barely beat the status quo.** The NavGrid is already L1-resident by design (a section is a `short[4096]`,
the descriptor table is ~4–5 KB), so a scratch that is merely *another L1 array* trades one L1 load for
another. The owner's target is the prism living in **CPU registers**, which is a different order of win.

**What the prism actually removes.** Not memory latency — the READ PATH. One `descriptorAt` is a range
check, a chunk-cache probe (open-addressed `long` key), a section resolve, an array index, and then the
`PathEdits` bbox test plus possibly a hash probe. *Any* representation removes that, which is why the
prism is worth doing regardless. Registers remove the remaining load on top.

**The ceiling, stated honestly.** x86-64 has ~14 usable general-purpose registers, so **15 longs cannot be
simultaneously register-resident**. They never need to be, and this is the useful refinement:

- the **node-invariant core** — F, feet, head, and the flags word — is live across the whole pop (4 values);
- the **per-direction cells** are live only within one loop iteration and are naturally register-allocated;
- the only place a wide set is genuinely co-live is the diagonal corner test, which wants the cardinal and
  diagonal floors together.

**Target the live SET, not the cell count.**

**The mechanism is inlining, not the parameter list.** Values get register-allocated because they are SSA
locals in an inlined frame. Passing them as arguments helps only insofar as the callee inlines: x86-64
passes ~6 integer arguments in registers before spilling to stack, and HotSpot stops inlining a hot callee
past `FreqInlineSize` (~325 bytecodes). So a single monolithic finder method that folds
Traverse+Ascend+Descend+Fall into one body **would defeat the goal** — it blows the inline budget, at which
point the values fall back to the calling convention and the stack.

**Consequence for §5's taxonomy — this constrains the code shape:**

1. A finder is a **thin outer method**: resolve the section once, materialise the prism into **locals**.
2. Each arm is a **small separate method taking only the subset it needs** (3–5 longs), so every call site
   stays inside the register-passing window and inside the inline budget.
3. Prefer `static` arm methods over virtual dispatch on a `Movement` instance — escape analysis and
   scalar replacement do not survive a megamorphic virtual call, and 21 `Movement` implementors is exactly
   the shape that makes a call site megamorphic. **This is a second, independent reason the finder split
   helps: it collapses many virtual call sites into a few monomorphic ones.**

**The edit-walk saving is real but small on average.** §3.4 of `PERF-ARC-STATUS.md`: 81.1% of reads see an
empty diff, 15.9% bbox-reject, only 3.0% reach the hash probe, and only 15.4% of pops carry edits at all.
So "the scratch avoids walking the edits repeatedly" is worth little on flagship terrain and a lot on
FLOOD. Do not let it carry the argument.

**And this is precisely the class of change the project's perf model says can flip.** CLAUDE.md's
performance section records that the system sits near the CPU↔memory balance point and that "obvious wins"
routinely regress — the Hilbert-curve indexing that was 2–3× slower, the neighbour-prefetch stencil that
regressed +7…+26% across all scenarios by adding one bounds branch to every read. A prism fill is a
*prefetch stencil by another name*, and the reverted one failed because it paid on every read whether or
not the value was reused. The prism's defence is that the census says the reuse is 5.09× — but that defence
is an argument, not a measurement, and §8 stages it accordingly.

**So representation must be A/B'd SEPARATELY from the prism's existence** (§8, stages 2 and 3): same
paired-interleaved protocol, and `SHORT`/`MULTI` are the guards that catch a per-search fill cost that the
big scenarios hide.

### 4.5 Two traps

1. **`descriptorAt` and `packedAt` are not interchangeable.** `descriptorAt` falls back to a **live block
   read** outside the built grid; `packedAt` returns `UNBUILT`. Movements rely on the difference (Fall's
   `hitUnbuilt` refusal vs `tryLanding`'s transit walk). The prism must carry both the packed slot and the
   built/unbuilt verdict, and consumers must keep choosing. This is the `PERF-ARC-STATUS.md` §12 trap.
2. **`EditScratch`'s `requireAir` / `requireFloor` / `requireFootingOn` / `fluidVerdict` READ AND FOLD in
   one step.** Threading pre-read descriptors into them re-opens the deferred pre/post-fold question
   (§7.3 of that document). The prism should feed the *predicates*, and the fold sites should be converted
   separately or left alone in v1.

---

## 5. The finder taxonomy (PROPOSED — needs owner ratification)

Grouped by **probe geometry**, because that is what determines sharing. Names are provisional.

| # | finder | absorbs | probe |
|---|---|---|---|
| 0 | *(the prism, §4)* | — | 15 cells, once per pop |
| 1 | **Lateral** | Traverse, Ascend, Descend, Fall/LongFall, Climb-lateral | `(nx, y−1 … y+2, nz)` × 4 cardinals |
| 2 | **Diagonal** | Diagonal, DiagonalAscend, DiagonalDescend | the diagonal column + **reuses #1's cardinal columns** for corner clearance |
| 3 | **Gap** | Parkour, DiagonalParkour, WalkOff | rays at distance ≥ 2 |
| 4 | **Vertical** | Pillar, MineDown, Climb-vertical, `Fall.releaseDrop`, the pose transitions | the self column only |
| — | *(unchanged)* | Swim, SprintSwim, DiagonalSprintSwim, Surface, ExitWater, RideBubbleColumn | the medium test dominates; revisit after a clean census |

### 5.1 Why diagonals share the cardinal pass rather than standing alone

The owner's instinct was to split diagonals out because they need orthogonal clearance. That is true and it
argues the other way: **the corner columns a diagonal must clear ARE the cardinal neighbour columns.** All
three diagonals check the *same two* columns; only the row span differs, and it nests:

```
Diagonal (y+1,y+2, passable)  ==  DiagonalDescend
        ⊂ DiagonalAscend (y+1..y+3, arcPassable)
        ⊂ DiagonalParkour first transition (y+1..y+4, arcPassable + node-level overJumpable)
```

The four diagonals' **eight** corner-column slots alias onto only **four** distinct columns, each used by
exactly two diagonals. Today, per standing pop: `Diagonal` issues 16 `descriptorAt` over 8 distinct cells
(each read twice); `DiagonalDescend` issues **the identical 16 again**; `DiagonalAscend` adds 24 over 12
cells, 8 of which are the same cells a third and fourth time. **~56 calls onto 12 cells.** That aliasing is
not mentioned in §8 and may be worth more than the cardinal merge.

### 5.2 Why Climb splits in two

`Climb.candidates` is two structurally separate halves:

- **Vertical** (`:236-470`), keyed on the bot's OWN feet cell being climbable, emitting in place at
  `(x,y±1,z)`. Reads the self column `(x, y−1 … y+3, z)`. Belongs in finder #4.
- **Lateral** (`:482-597`), an unconditional cardinal loop emitting grab/dismount at `(nx,y,nz)` and
  top-entry at `(nx,y−1,nz)`. **Touches no cell nobody else reads** — everything is inside
  `(nx, y−1 … y+2, nz)`. What it needs is different *predicates* on the same descriptors (`isClimbable`,
  `hangable`, `passableOrClimbable`, `trapdoorEntryClear`), all zero-read bit tests. Belongs in finder #1,
  for free on reads.

Bonus: `Fall.java:322-332`'s hang probe resolves **exactly the same two self-column cells** as `Climb:236`
and `:354/:369`, with predicates that are strict refinements of Climb's. A shared self-column resolve
serving Climb-vertical + Fall's hang arm is a clean, behaviour-preserving merge inside finder #4.

### 5.3 Correction to a standing belief: DiagonalParkour is NOT gated on Parkour

Checked exhaustively at `83a94ea`: no shared static, no `MovementContext` flag, no re-derivation, no data
passed between dispatch-loop iterations. `DiagonalParkour` references `Parkour` only for four **constants**
in `plan()`/cost arithmetic.

What the recollection maps onto is **`WalkOff.eligibleTakeoff`** (`WalkOff.java:203-207`), which
re-derives the three conditions under which `Parkour`'s own prologue would bail (`reducesJump` ∥
`noJumpFromBody` ∥ `headroom < HEADROOM_JUMP`) so that Parkour owns every legal-jump destination.

**That distinction is the argument for finder #3.** It is a *duplicated predicate evaluated independently*,
not a coupling — so a finder can compute those three facts once and hand them to both consumers, which is
strictly better than today. (`Parkour`'s only genuine "emit-only-if-nothing-emitted" mechanism is
intra-class: the `found == DIR_SAW_GAP` offset tier at `:664-669`, per direction, disjoint knight shapes.)

### 5.4 What finder #3 actually buys

`Parkour` and `DiagonalParkour` share a **line-for-line identical prologue** (mode gate, `jumpHeight`,
`floorDesc`, `reducesJump`, `noJumpFromBody`, `solidFooting`, `srcFlags`, the `y+3` headroom refusal,
`gsfBucket`/`occBucket`/`stair`, the `ParkourEnvelope.MAX_GAP` row lookup) — `Parkour:599-634` against
`DiagonalParkour:161-192`. Both read the same baked table, differing only in which column they take
(`FLAT/RISE/FALL1..3` vs `DIAG`) **of the same row**.

Cost of that duplication per standing pop: 2× `descriptorAt(x,y,z)`, **6× `flagsAt(x,y,z)`** (three per
class — `noJumpFromBody`, `srcFlags`, `bodyTransitLight`), 2× `descriptorAt(x,y+1,z)`, plus up to 8 more
when the floor's `SLOW_TRANSIT` bit fires.

Their **scans**, by contrast, are nearly disjoint — different cells, different prisms. So finder #3 saves
the whole duplicated prologue (large, unconditional) and the first-transition corner overlap (small,
conditional), and **nothing on the scans**. Size it accordingly.

---

## 6. Free wins available TODAY, independent of any of this

Each is a same-cell double resolve inside one class, fixable without touching the design:

| site | waste |
|---|---|
| `DiagonalAscend.java:73, :75, :84` | never received the read-once conversion its siblings got (`Parkour:604-607`, `DiagonalParkour:166-169`): 3× `descriptorAt(x,y,z)` + 2× `flagsAt(x,y,z)` per standing pop. **~2 wasted resolves/pop, unconditional.** |
| `Climb.java:477` | re-resolves `(x,y,z)` already held as `p0` at `:354` |
| `Traverse.java:323` | `climbableFloorAt` has no descriptor-taking overload, so it re-resolves a cell whose descriptor is in `pd` (`MovementContext:1393`) |
| `Descend.java:106` | `requireFloor(nx,dy,nz)` does not thread `dstDesc` — the `27af932` §7.5 treatment Traverse got was never applied |
| `Ascend.java:93, :120` | two `flagsAt(x,y,z)` on one cell |
| `Descend` break fold | `risksGravityAt` then `fluidVerdict`, each re-reading `flagsAt(nx,y,nz)` |

These are worth doing first as a measurable, low-risk baseline shift — and they establish whether
resolve-count reductions show up in wall clock at the rate the model predicts, before anything structural
moves.

---

## 7. Open questions

### 7.1 THE ONE MEASUREMENT — is the `dy=−1` ring in the prism or not?

The census puts the `dy=−1` cardinal ring at **54.0% popCover, ~2.5 calls/pop each**, below the cliff, so
§3.3 excludes it. **That number is not trustworthy, and it is the one that decides the prism's lower
edge.**

`Descend` reads `(nx, y−1, nz)` **unconditionally, every cardinal, every standing pop** (`Descend:67`).
`Fall`, `WalkOff` and `Climb`'s top-entry all want the row too. All four are mode-gated OFF in `MODE_PRONE`
— and ~84% of the census's pops are water pops (§3.2). So on a land-dominated workload that ring should be
at or near 100%, not 54%.

The other two exclusions ARE trustworthy and should survive a re-census: cardinal heads are low because
`headroomProves` genuinely elides them, and diagonal feet are low because `DiagonalAscend` is rarer. Both
are structural.

**Required before the prism's shape is fixed:** one land-dominated census. `PERF-ARC-STATUS.md` §9.1
already wants a **segmentable** `ReadCensus` (periodic dump so travelling pops separate from
cap-exhausted-search pops in ONE run) and a widened `POP_HIST` (currently clamped at 511, hiding the tail).
Either that, or a short dry `-Goal` / course-based run. Build the prism as 15 with the `dy=−1` ring as a
measured option — not as a guess in either direction.

### 7.2 Does Lateral absorb Climb-lateral in v1?

Free on reads (§5.2), but it is the one place where a same-destination, different-cost overlap with
`Traverse` is documented and **deliberate** (`Climb:491-495`, the dominated dismount). Merging it means
deciding whether that arbitration stays with the relaxer. Recommend: **not in v1** — land Lateral without
it, then move it as a separate, separately-measured step.

### 7.3 Fluid family

Untouched here. The census cannot rank it (§2.3), and the water-search pathology (`PERF-ARC-STATUS.md` §4)
is a bigger and separate problem. Revisit after a clean census.

---

## 8. Staging, with the gate at each step

| stage | change | gate |
|---|---|---|
| 0 | §6 free wins | resolve count down; wall clock ≥ flat; suite green |
| 1 | land census (§7.1) | a trustworthy `dy=−1` number; `POP_HIST` widened |
| 2 | the prism (§4), consumed by NOTHING — filled and asserted cell-by-cell against live reads | fill cost ≤ 3 resolves/pop; **expansions byte-identical**; `SHORT`/`MULTI` flat (this is the pure-cost stage, and the reverted prefetch stencil failed exactly here); suite green |
| 3 | movements read the prism, one family at a time | resolves/pop drops toward 146 − 142 ≈ 15 + tail; expansions still byte-identical |
| 3b | **representation** (§4.4): heap scratch → locals-and-small-arm-methods | measured SEPARATELY from stage 3, same protocol; check the JIT actually inlines (`-XX:+PrintInlining` on the bench worker) before trusting a null result |
| 4 | finder #1 Lateral, then #2 Diagonal, then #3 Gap, then #4 Vertical | per-family; **emission set and order preserved** |
| 5 | Climb-lateral into Lateral (§7.2) | separate measurement |

**Stage 2 with no consumers is the load-bearing ordering**: it proves the fill is cheap and correct before
any movement depends on it, and a prism that is filled but unread is trivially revertible.

### 8.1 §8's "cannot be A/B'd" is softer than it looks

`PERF-ARC-STATUS.md` §8 warns that the refactor cannot be A/B'd against the current baseline because
reordering emissions moves expansion counts for reasons unrelated to speed. **That is true only if
emissions actually reorder.** An emission-preserving finder produces byte-identical expansions, and that is
directly checkable — the LongFall arc verified exactly this class of identity on all seven fall fixtures
(`split expansions − air nodes popped = baseline expansions`, exact, `DESIGN-longfall.md` §7.3).

So the discipline is: **preserve emission order for equal-cost moves, assert expansions are identical, and
the wall-clock A/B is then valid.** Only stage 4 risks reordering, and only where a family's internal order
changes; those steps carry the course suite as the correctness burden, per §8.

### 8.2 Instrument first

`LongFallStats` (on branch `longfall-arc`) is the template: a `static boolean ENABLED` gate the JIT folds
away, counters armed in the benchmark's untimed sanity dry run, dumped once per scenario. Counting
resolves per family — the same way that arc counted `scanCells` and `transitCells` — will price each stage
before it is written, and will catch a "saved reads but got slower" result immediately.

---

## 9. Shipped so far

### 9.1 The node-invariant core (2026-09-04) — "takeoff facts"

`MovementContext.resolveNode(x,y,z)` resolves the popped node's own floor, feet and head cells **once per
pop** (three `packedAt`) into resident fields — `nodeFloorPacked/Desc/Flags`, `nodeFeetPacked/Desc`,
`nodeHeadPacked/Desc`. `setNode` calls it; `setCurrentDoorEdge()` and `breakStanceMult` read the
residents; 17 movements read them instead of re-resolving, via zero-read overloads
`solidFooting(long,long)`, `noJumpFromBody(int,long,long)`, `bodyTransitLight(int,long,long)`. This is the
§4.4 representation (values as fields/locals, no scratch array) applied to the node-invariant subset of the
§4.2 prism. On the canonical flat standing pop the node's own three cells drop from **46 section resolves
to ~10**.

Expansions byte-identical on all 12 bench scenarios; JUnit 1187/0/0. µs/op, one arm per JVM, 2 runs each,
against the just-landed edit-overlay HEAD:

| scenario | HEAD `af1725f` | + node core | Δ |
|---|---|---|---|
| FLOOD | 17473 | 16773 | −4.0% |
| TOWER | 63.7 | 62.6 | −1.7% |
| BRIDGE | 44.6 | 41.8 | −6.2% |
| SPIRAL | 221.9 | 204.0 | −8.1% |
| QUARRY | 3059.9 | 2986.6 | −2.4% |
| CLIFFS | 36.3 | 32.8 | −9.4% |
| OPEN | 29.5 | 27.2 | −7.6% |
| SHORT | 18.6 | 17.3 | −7.0% |
| MULTI | 317.3 | 289.7 | −8.7% |

### 9.2 The cardinal ring (2026-09-04, later the same day) — the prism is complete

The remaining 12 prism cells — the 4 cardinal floors, 4 cardinal feet and 4 diagonal floors of §4.1 — are
resolved once per pop in `resolveNode` (12 more `packedAt`) into plain int fields `ringFloor0..3` /
`ringFeet0..3` / `ringDiag0..3` behind 4-way `switch` accessors (`ringFloorPacked(dir)` etc.). No array, no
per-read branch: the §4.4 representation again, so a movement's read of a ring cell is a register move.
Consumed by Traverse / Ascend / Fall / Swim / Climb / Parkour / Diagonal / DiagonalDescend / DiagonalParkour
/ RideBubbleColumn / ExitWater / SprintSwim / Surface / WalkOff (~44 resolves saved per flat pop).

Diagonal's and DiagonalDescend's corner clearance is now PROVEN from the cardinal floor's flags word via the
new `bodyProvesClearAndFree` (16 more reads/pop saved). This is exact, not approximate: `walkClear` IS
`passable` on those two cells, and the `SLOW_TRANSIT` / `CLEARABLE_HAZARD` bits are supersets of
`cellTransitCost`'s terms, so a flags word that proves clear-and-free proves the old predicate's every
branch.

With this the 15-cell prism of §4 is complete (registers, not scratch). Per flat pop: 176 → ~60 section
resolves. What remains outside the prism is `EditScratch` fold reads (~12/pop) and `floorGapAt` (~8/pop).

Expansions byte-identical on all 12 bench scenarios; JUnit 1187/0/0. µs/op, one arm per JVM, 2 runs each,
against the node-core HEAD (SPIRAL's +1.1% is within its run spread):

| scenario | HEAD `3433d4a` | + ring | Δ |
|---|---|---|---|
| FLOOD | 16740.9 | 16545.7 | −1.2% |
| TOWER | 62.3 | 61.9 | −0.6% |
| BRIDGE | 42.9 | 39.6 | −7.8% |
| SPIRAL | 202.5 | 204.7 | +1.1% |
| QUARRY | 3017.7 | 2941.4 | −2.5% |
| CLIFFS | 34.1 | 29.6 | −13.1% |
| OPEN | 30.3 | 24.9 | −17.8% |
| SHORT | 19.2 | 15.6 | −18.7% |
| MULTI | 294.6 | 281.2 | −4.6% |

Not yet shipped: everything in §5 onward (the finder taxonomy) — the prism itself needs nothing further.

## 10. The Lateral head sharing — BUILT, MEASURED, REFUTED (2026-09-04, evening)

The §5 finder #1 head layer was built exactly as designed (scratchpad `lateral-head.md`): per-cardinal
`cardExit / cardFloorDesc / cardFloorFlags / cardWalkProof / cardFeetDesc / cardFeetFlags / cardFloorGap`
as plain fields ×4, derived once per STANDING pop in `resolveNode`, consumed inside each class's own loop
(class-major order kept). It removed 42 duplicated predicate evaluations, 8 resolves and 8 descriptor
lookups per flat pop; expansions byte-identical on all 12 scenarios, JUnit green. One arm per JVM, 2 runs
each, vs HEAD `e7124c8`:

| scenario | HEAD µs | Lateral µs | Δ |
|---|---|---|---|
| FLOOD | 14969.9 | 14893.6 | −0.5% |
| TOWER | 58.6 | 59.5 | +1.5% |
| BRIDGE | 37.1 | 38.4 | +3.6% |
| SPIRAL | 212.8 | 210.5 | −1.1% |
| QUARRY | 2735.1 | 2749.8 | +0.5% |
| CLIFFS | 28.1 | 29.7 | **+5.8%** |
| OPEN | 23.5 | 24.7 | **+5.2%** |
| SHORT | 14.6 | 15.4 | **+5.3%** |
| MULTI | 270.1 | 276.1 | +2.2% |

**Verdict: rejected, not landed.** The unconditional prologue (~140 ops for all four cardinals) costs more
than the duplicated per-class work it replaces on flat ground — every consumer already had the resident
prism values, so what was left to share was cheap ALU work, and hoisting it made it unconditional. This is
the prefetch-vs-memo trade of the perf model, and the same lesson as the reverted stencil: **sharing pays
for READS (a resolve is ~1.3 ns plus the edit layer), not for predicates over already-resident values.**
The finder taxonomy (§5) therefore stands only as a code-shape proposal; on the numbers, the prism (§4)
was the whole read-sharing win and the head layer has no wall-clock case at this per-pop cost. Patch kept
at scratchpad `perf/lateral.patch` for the record.
