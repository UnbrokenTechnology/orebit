# DESIGN — The Rolling Skeleton: slide-and-extend at every cascade level (CONDENSED)

**Status: increment A SHIPPED 2026-07-24** (L1 slide + L0 extend, synchronous; `ROLLING_MAX_LEVEL = 1`).
**Increments B, C and D are DEFERRED and unbuilt** (§13), and **§15's four ratification calls are still
open**. The field-verification gates (§12.2 battery, §12.3 journey metrics, the region-tier paired A/B)
were never run — the §1 predictions remain PREDICTIONS.

The blow-by-blow forensics this design was written from lived in a scratchpad
`PATHOLOGY-window-slide-cadence.md` and in `FINDINGS-window-slide-cadence.md`; **both are deleted and
neither exists any more.** What they established is stated inline in §1 below — do not go looking for
them, and do not link to them. (`HPA-CASCADE.md` still carries a stale pointer to the FINDINGS name.)

This is a **BEHAVIOR change to routing cadence**, not a search change: every individual region search
and block search is the same algorithm with the same per-search semantics; what changes is *when* they
run and *what cell they aim at*. The JMH search benchmarks are unaffected by construction.

**Where the code lives now:**
- `pathfinding/regionpathfinder/HierarchicalRegionPlan.java` — `ROLLING_MAX_LEVEL`, `windowFar`,
  `Verdict{UNCHANGED,EXTENDED,SWAPPED}`, `lastExtensionShift()`, the L0 extension pass,
  `l0RollingExempt()`, `rederiveWithTubeEscalation`, the `exhaustedFires`/`degradedSettles` counters
- `pathfinding/regionpathfinder/RegionPathPlan.java` — `splice(old, drop, suffix)`
- `pathfinding/PathPlan.java` — `stepCascade`'s EXTENDED seam, the cursor shift, the INV-4 driver check
- Tests: `regionpathfinder/RollingSkeletonTest.java` (5),
  `HierarchicalCascadeTest.onBotMoved_selectiveReplan_fineBeforeCoarse` (rewritten to rolling geometry)

---

## §1 Motivation — the owner's ratified model, and the pathology it fixes

Owner's model (ratified 2026-07-23, quoted in substance):

> Slide the window at every level of the cascade. When we cross from one region into another at the L0
> level we replan at the block level — but BEFORE that, if this L0→L0 crossing also led to an L1→L1
> crossing then we ALSO slide the L1 window — and so on up the tree. The goal: until the FINAL
> destination is within your L0 skeleton, you never reach the end of it. As we approach the end of the
> L0 skeleton it keeps EXTENDING — we move S1→S2→S3, the consumed head is dropped, the tail is appended,
> indices renumber.

With the critical refinement: **SLIDE-AND-EXTEND, NEVER RESET.** The extension is a *suffix search from
the existing tail* toward the newly-derived parent hand-down; the prefix is never re-derived. **A suffix
search from a fixed start node cannot change the already-planned route**, so extension is structurally
immune to the route flip-flop that killed every previous "re-derive as the bot moves" scheme (observed
live as **five skeleton swaps in 4 seconds**; see `NOTES-region-findings.md` §7's do-not-retry entry).

**The pathology it fixes — segment-tail pinning (verified, not hypothesized).** The boundary pivot works
mid-window, but near a cascade L0 segment's end `windowLast()` clamps to the skeleton tail, the window
target pins to the **L1 hand-down portal cell**, and *no trigger can move it*: the commit-slide re-fires
into the clamp and the consumption/terrain refreshes deliberately re-aim at the same step. The only
advance signal left is the cascade's `exhausted` test (`committedIndex >= far`), which requires the bot
to **physically occupy the far region**. For a vertical crossing, occupying the region ≡ arriving inside
the portal cell's ±1/±2 box: the bot climbs into a cell the ratified design says is *not* an entrance,
**spending place edits to do it**. Smoking gun from the longrun-7 log: the target pins at (151,64,−31),
the bot at y=61–63 pays `place@(150,62,−32)` for an Ascend INTO the box, the next segment opens with a
Descend + `place@(151,62,−32)`, and the bot falls away to y=56 — one cobble pair per vertical segment
boundary ("staircase-then-descend" waste).

**Owner-expected wins, stated as measurable predictions (§12.3 — STILL UNVERIFIED):**

1. **A large share of "random cobble" disappears** — place-edits-per-journey attributed within Chebyshev
   2 of a *non-goal* window target drop to ~0 on the healthy battery routes.
2. **Canopy-walking preference weakens** — a pinned elevated tail portal makes climb-to-portal + cheap
   canopy traversal price well; with the target receding, ground routes compete honestly. Fewer
   leaf-floor waypoints / tree-top place edits per forest journey.
3. **Window-join route waste disappears** — zero ascend-then-immediately-descend edit pairs within ±2
   cells of a region boundary.

---

## §2 Invariants

INV-1..3 are existing invariants this design must not break; INV-4..7 are the ones it adds.

- **INV-1 (prefix stability — the no-flip-flop rule).** A slide or extension NEVER re-derives any part of
  a skeleton at or before its level's committed cursor. Route changes behind or at the bot come only from
  the *existing* full re-derive triggers: deviation, repair/escalation, flood-widen, top-collapse.
  Extension produces a strictly-longer skeleton with shifted-not-reset cursors, so the identical-content-
  swap livelock class cannot engage.
- **INV-2 (commit hysteresis unchanged).** The per-level committed-advance (nearest-first, fragment-gated
  at L0) and PathPlan's wiggle/commit test are byte-identical. Rolling *consumes* their signal; it never
  adds a new commit notion.
- **INV-3 (blame keys are index-free).** Every blacklist/crossing-memory row is a `(fromKey, toKey)` pair
  of `RegionPathfinder.fragmentNodeKey(rx,ry,rz,fragId)` — content-addressed, **no skeleton index anywhere
  in any stored row** (verified in code). Renumbering skeleton indices is therefore safe for all
  persisted/session blame state. The only index-*valued* state is PathPlan's BLOCKED snapshot
  (`blockedWindowStart`/`blockedTargetStep`) and the live cursors — §4.4 shifts them.
- **INV-4 (the rolling guarantee).** At every settle boundary, for every level whose skeleton has NOT
  reached the goal region and which is not in *degraded mode* (§7), the level's window-far index is
  strictly less than its skeleton's tail index — equivalently: **the hand-down portal is never the
  skeleton's terminal cell, and the cascade `exhausted` test never fires.** At L0 this specializes to the
  assertable driver form: `windowLast() < skeleton.size()-1` whenever `!skeleton.reachedGoalRegion()`.
- **INV-5 (degraded mode = today's behavior).** When an extension search fails (§7), the level falls back
  to *exactly* today's machinery — exhausted-on-occupancy, `rederiveWithTubeEscalation`, blame, honest
  give-up — with no new states. **Pin-at-portal is the explicit, documented degraded mode, not a failure.**
- **INV-6 (region tier stays tick-confined).** `DESIGN-background-pathfinding.md` §4.5 stands: extension
  searches run on the tick thread (§6). No planner-pool thread ever touches
  `RegionGrid`/`RegionCrossingMemory`/the fragment flood thread-locals.
- **INV-7 (termination unchanged).** Once a level's skeleton reaches the goal region, that level stops
  extending and its window rides to the end exactly as today (`reachedEnd` already exempts the true goal
  end from `exhausted`; the goal-in-window branch and goal-tolerance COMPLETE are untouched).

---

## §3 The model — the window base IS the committed cursor

Before rolling, every level's window was the **static head** of its skeleton (`far = min(WINDOW_CELLS,
size-1)`), and the *only* way the window moved was replacing the whole skeleton. The rolling model makes
one conceptual change:

> **A level's window is `[committedIndex .. committedIndex + WINDOW_CELLS]`.** The committed cursor —
> which already advances per crossing, with the ratified hysteresis (INV-2) — *is* the window base.
> "Slide the window at level L" is not a new mechanism; it is the committed-advance the cascade already
> performs, now made load-bearing.

### §3.1 The per-level slide rule

- **Trigger.** A **committed L(k) crossing** = `levels[k].committedIndex` advanced during `onBotMoved`'s
  existing per-level occupancy pass (forward-only, nearest-first, fragment-gated at L0, region-only at
  coarse levels — untouched). Because every L(k+1) cell boundary is also an L(k) boundary, "an L0→L0
  crossing that is also an L1→L1 crossing" is detected for free: the same pass advances *both* cursors on
  the same settle. **No new detector runs**; the slide adds one int compare per level to a loop that
  already executes.
- **What "slide" changes**, all derived: (1) **window bounds** — `far` becomes
  `min(committedIndex + WINDOW_CELLS, size-1)`; (2) **the hand-down portal** — `handDown` reads the new
  `far` cell's portal, so the child's sub-goal advances one hop per parent commit instead of jumping
  `WINDOW_CELLS` hops per exhaustion; (3) **the tube** — nothing: the child's `RegionTube` is constructed
  from the parent's *current skeleton object* at each child search, so a slid/extended parent confines
  the child automatically.
- **`exhausted` is retained verbatim** but becomes the degraded-mode safety net: while extension
  succeeds, `far` recedes ahead of `committedIndex` and the test is structurally unreachable (INV-4).

### §3.2 The extension pass

After the commit pass, one new top-down pass, `topLevel → 0`, per settle boundary (cold — it does work
only on the settle where a cursor actually advanced).

For each level L, **extend when** `committedIndex + WINDOW_CELLS > size-1` **and**
`!reachedGoalRegion` (a final skeleton never extends — INV-7). The extension (§4) appends enough hops
that INV-4 holds again (normally exactly one, since cursors advance one step at a time). Processing
top-down means a parent's hand-down has already advanced before its child's extension aims at it.

**Top level.** No parent: its extension search aims at the real goal, untubed, flood-guarded, with the
existing cap-safe span discipline. Additionally, on each top-level committed advance, re-check
`capSafeTop(botFloor)`; if it changed, full-`rebuild` — **collapse-on-approach is preserved**, it just
triggers on commit cadence instead of exhaustion cadence. *(Increment B; not shipped.)*

**L0.** L0's cascade window drives nothing downward; its extension exists so *PathPlan's* block window
never clamps: with the L0 skeleton always extending past `windowStart + WINDOW - 1`, `windowLast()` stops
clamping, the commit-slide keeps advancing the target step, and segment-tail pinning dissolves.
PathPlan's own window machinery is **untouched** (INV-2); rolling only guarantees the skeleton under it
is long enough.

---

## §4 The extension contract

### §4.1 The suffix search

- **Start:** the level's **existing tail step**, anchored at its portal cell (`skeleton.portalCell(size-1)`;
  fallback `centerOf(size-1)` when `NO_PORTAL`). **Never the bot** — starting from the bot would re-derive
  the prefix and reintroduce the flip-flop (INV-1). A tail already AT the new hand-down region+fragment ⇒
  zero-length extension, no-op.
- **Goal:** the new hand-down cell (the parent's new `far` portal), or the real goal at the top.
- **Confinement:** the **slid parent tube**, built from the parent's current post-slide skeleton — the
  same constructor `rederiveSuffix` uses. Top level: untubed + flood guard.
- **Budget:** the existing per-level windowed-search budget; **no new budget knob.** It reuses
  `RegionPathfinder.planWithin` verbatim with the tail cell as the from-cell.

### §4.2 Splice + renumber

`RegionPathPlan` is immutable flat parallel arrays, so a splice is one array copy at crossing cadence:

```
newSkeleton = old[drop .. size-1] ++ extension[1 .. extSize-1]     // extension[0] == old tail, deduped
shift       = drop
```

The **consumed head is dropped** at splice time: `drop = committedIndex` at coarse levels; at L0,
`drop = min(cascade L0 committedIndex, driver windowStart)` — the driver's wiggle-gated cursor bounds the
drop so a boundary-hugging plan whose commit is deliberately deferred (INV-2) never has its anchor forced
forward by an occupancy-only signal. (PathPlan passes its `windowStart` in as a **bound parameter, not a
behavior**; the cascade still never reads driver state.)

All cursors **shift, never reset**: `committedIndex -= shift` level-locally, and at L0 PathPlan applies
the same shift to `windowStart`, `committedIndex`, `windowTargetStep`, and the BLOCKED snapshot indices
(§4.4). **No `resetWindow()` on the extension path** — that call remains only on the true swap paths
(cascade SWAP, repair).

### §4.3 Driver integration — a three-way cascade result

`HierarchicalRegionPlan.onBotMoved` answers a three-way verdict instead of a boolean:

- **UNCHANGED** — fall through to the normal block-window slide.
- **EXTENDED(shift)** — the L0 skeleton was spliced, same route prefix. PathPlan: swap the skeleton
  *reference*, apply the shift to its cursors and the BLOCKED snapshot, **keep the live block plan** (its
  waypoints and target cell are unchanged — the plan is still exactly as valid), and **fall through** to
  the normal commit logic over the now-longer skeleton. The block replan for the crossing then fires
  through the **same wiggle-gated commit-slide as before**, now over an un-clamped window. This is the
  minimal-delta integration: **rolling never adds a replan trigger, it un-clamps the existing one.**
- **SWAPPED** — genuine re-derives (deviation, flood-widen, top-collapse, repair): swap +
  `resetWindow()` + `replanBlock()`.

The legacy 1/2-arg boolean forms delegate with a zero drop bound and report `true` only on SWAPPED
(EXTENDED ⇒ `false` — nothing to reset; callers re-read `l0Skeleton()`).

### §4.4 Why renumbering is safe

Per INV-3 (verified), every stored blame row is content-keyed. The two index-valued pieces of live state:

- `blockedWindowStart`/`blockedTargetStep` (the BLOCKED snapshot, consumed by `blamedHopIndex` walking the
  *current* skeleton): shifted by the splice delta. Because extension preserves the prefix content
  (INV-1), a shifted index addresses the *same skeleton step* — the blame walk's inputs are unchanged in
  meaning. (Strictly safer than the SWAP path, where the snapshot survives only because a swap
  immediately replans and repair consumes the snapshot first.)
- `blockedGeneration` is untouched: one repair per BLOCKED result.

---

## §5 The assembled sequence at a crossing

At a settled boundary where the bot's committed cursors advanced at levels 0..K:

1. Commit pass (existing, byte-identical): cursors 0..K advance; levels above K untouched.
2. Extension pass (top-down K→0): each level whose window-far now clamps splices a 1-hop suffix toward
   its parent's advanced hand-down (µs-scale). Top-level commit additionally re-checks `capSafeTop`.
3. PathPlan receives EXTENDED(shift), shifts cursors, falls through; the commit-slide replans the block
   window toward a target now up to `WINDOW-1` steps ahead again — never the old tail.
4. The block search rides the planner pool as every commit-slide replan does; the bot keeps walking its
   live plan until seam-gated adoption.

---

## §6 Async integration — REJECTED: extensions do NOT ride the planner pool

**Decision (D6): extension searches run synchronously on the tick thread.** This diverges from the
owner's sketch ("extensions should ride the existing background planner") and is §15's first open
ratification call. The reasoning, recorded so it is not re-litigated blind:

- **The numbers.** An extension is a 1-hop, tube-confined, cap-safe region search — **microseconds**
  (region A\* is sub-10 µs per level; `NOTES-region-findings.md` §9) against the block search's
  ~200–650 µs live. Moving µs of work off-thread saves nothing measurable.
- **The constraint.** `DESIGN-background-pathfinding.md` §4.5 — the region tier stays tick-confined — is a
  ratified memory-safety boundary: `RegionGrid.ensureLeaf` mutates, fragment floods use thread-local
  masks, `RegionCrossingMemory` is tick-thread-owned. Putting region searches on the pool opens a whole
  new hazard class **to save microseconds**. INV-6 keeps the boundary.
- **What actually needs async already has it.** The expensive follow-on is the *block* search toward the
  post-slide window target, which submits to the planner pool through the existing async branch.

**The P4 pre-plan hook is repurposed by doing nothing to it.** It predicts the current plan's end cell
and reuses `windowTargetPos` — under pinning that meant precomputing *toward the pinned tail*; under
rolling the target advances at commit cadence, so the half-consumed pre-plan naturally precomputes toward
the *current* target. Parked-seam adoption, the one-attempt-per-target churn guard and the target-moved
drop all apply verbatim. **No parallel mechanism is added.**

**Fallback when a block search hasn't landed as the bot nears the old tail:** the existing async contract
*is* the fallback — the plan stays live, the bot keeps walking, adoption happens at the next settled
boundary. Worst case the bot arrives at the tail portal and occupancy machinery takes over: pin-at-portal
is the safe degraded mode (INV-5). **No new waiting state, no timer.**

---

## §7 Empty/blocked extension — fold into the existing escalation, zero new states

An extension search can return `null`:

- **Tube-confined null** (`RegionPathfinder.lastWasTubeConfined()`): the parent's slid window cannot be
  refined past the tail. This is *the same deterministic search* the exhausted-time re-derive would run
  later with the same inputs, so deferring it only buys the walk-into-the-box waste back. Act now: invoke
  `rederiveWithTubeEscalation(L, botFloor)` — blame the first untouched parent-window hop
  (`PROV_ESCALATION`, session-only rows), re-plan the parent, recurse upward, `MAX_TUBE_ESCALATIONS`
  backstop. Its outcome is a **SWAPPED** verdict or the honest FAIL. **(Increment C — NOT shipped; the
  shipped interim is "degrade immediately", strictly today's behavior.)**
- **Untubed null at the top:** flood ⇒ widen the lens (`rebuild` one level coarser); genuine drain ⇒
  honest FAIL with the post-mortem.
- **Degraded mode:** the level simply *stops extending* — skeleton, cursors, window all keep their
  values, the bot walks toward the existing tail, and the retained `exhausted`-on-occupancy test plus the
  one-repair-per-`blockedGeneration` path own recovery exactly as today. A per-level `degraded` flag is
  set for the assertion/telemetry and cleared by any successful extension or re-derive at that level.
  **No new failure state, no new recovery machinery**; extension-driven blames add no new provenance kind.

---

## §8 The partial fold-in — DEFERRED (increment D, NOT shipped)

Today's gate is still the crossing-blind plan-level boolean `&& !lastPlanPartial` (`PathPlan`, verified
2026-09-02): while the window plan is a PARTIAL the commit-slide is suppressed entirely and the bot rides
to the terminus. Rationale for that original gate: sliding mid-partial re-searched from intermediate
cells and oscillated, so the bot never settled at the terminal dead-end where the crossing gets blamed.

**The decided-but-unbuilt design: fold it into the rolling mechanism as the same trigger evaluated on the
partial's path — not a separate weakening.** The commit test the slide already uses, `committed(j)`, asks
the plan's *remaining suffix* whether it revisits `[committedIndex, j)` — which is exactly "does the
partial's terminus lie past the crossing" when run over a partial's waypoints. The gate becomes:

```
(sameRegionDig || committed(curRegion)) && (!lastPlanPartial || partialCrossesBeyond(curRegion))
```

where `partialCrossesBeyond(j)` = the partial's terminus waypoint maps to a skeleton index ≥ j (or
off-skeleton *past* the window per `forwardIndexOf`'s convention). Both branches of the original
rationale survive: a partial that FAILED to cross still suppresses the slide and rides to its dead-end
terminus so blame converges there (**re-read the invalidation-evidence model before implementing this
gate**); a partial that already crossed slides like any complete plan.

Zero effect on the longrun-7 forensics (all 11,722 searches FOUND, zero PARTIAL), so it ships as its own
increment with its own repro.

---

## §9 Termination + the asserted invariant

Endgame unchanged (INV-7). **The asserted guarantee is INV-4** in its driver form — after each settle
boundary's slide/extend pass:

```
for every non-final, non-degraded level L:   levels[L].committedIndex < far(L) < tail(L)
at L0 (PathPlan):                            windowLast() < skeleton.size() - 1
```

with companion journey counters `exhaustedFires` and `degradedSettles` (pure observation). On the healthy
battery both must be 0; the wall/blocked repros are allowed nonzero (degraded mode is *supposed* to
engage there). **The assertion is a Debug-gated check + telemetry, not a throw** — a violated invariant
on a live server logs and degrades (INV-5) rather than crashing the tick thread.

---

## §10 Perf accounting

- **Crossing detector: zero new per-tick cost.** The committed-advance pass already runs every
  `onBotMoved`; the slide adds one int compare per level (≤7) and the extension condition is evaluated
  only on the settle where a cursor advanced. The per-tick fast path (no commit) is byte-identical.
- **Extensions per journey ≈ parent crossings per journey.** Crossings thin geometrically with level (a
  level-k cell spans 2^k leaves per axis), so total ≈ 2× the L0 crossing count. Against the old model
  (one full-suffix re-derive, up to `topLevel+1` searches, per `WINDOW_CELLS` crossings per level) that is
  the **same order of total search volume, spread evenly**: per-event cost drops, event count rises ~4×,
  every search stays in the proven cap-safe µs class. Net per-crossing tick cost: one µs-scale region
  search + one array splice, against the ~200–650 µs block search already spent at that boundary.
- **Block searches: same count, aimed better, earlier.** Cadence unchanged; what changes is that
  tail-clamped same-target refreshes (**48 of longrun-7's healthy-phase 76 replans re-aimed at an
  immovable cell**) become forward-aimed searches.
- **Memory: no ring/deque — decided (D10).** Flat immutable `RegionPathPlan`, copy-on-splice;
  head-dropping bounds it to ~(window + extension margin) entries. One splice allocation per crossing
  (cold). A ring buys nothing at this size and breaks the immutable-swap identity the driver's
  change-detection relies on.
- **JMH unaffected by construction.** The region-tier headless suite is the perf gate that must be run
  (paired A/B) — **still open.**

---

## §11 What changes byte-behavior (honesty section)

- **Routing cadence changes for every multi-segment journey**: window targets advance ~per crossing
  instead of pinning at segment tails. Paths taken in-game WILL differ. This is the point.
- **Byte-identical**: the block search algorithm and its per-search results, the commit hysteresis
  (INV-2), the blame/evidence model and its provenance kinds, sync-mode semantics per search, the goal
  endgame, honest give-up on the wall repro.
- **Not byte-identical but semantically equivalent**: the BLOCKED-snapshot indices are shifted (same steps
  addressed); `describeSkeleton` dumps show head-dropped indices.
- Cascade tests asserting static-head window geometry were rewritten to rolling geometry — per the
  dont-weaken-model-for-outdated-test rule, **the tests move, not the model.**

---

## §12 Test / validation plan

### §12.1 Unit seams (headless, `RegionGrid.headless` idiom) — SHIPPED

- `RegionPathPlan.splice`: prefix preserved verbatim, dedup at the join, shift arithmetic,
  `reachedGoalRegion` propagation, `NO_PORTAL` tails.
- Slide trigger: drive a synthetic bot along a known multi-level skeleton; assert per-level `far` recedes
  ahead of the cursor, hand-down advances one hop per parent commit, `exhaustedFires == 0`, INV-4 holds
  at every settle.
- Extension-null degradation: tube-confined null ⇒ (increment C) escalation fires with the SAME blame
  rows as the exhausted-time path — **edge-key equality, not index equality**; backstop ⇒ degraded flag +
  occupancy fallback.
- PathPlan shift: BLOCKED snapshot before a splice, repair after — blamed hop identical pre/post renumber
  (INV-3's checkable form).
- The §8 gate: a partial crossing beyond j slides; a partial dying before j rides to terminus. *(D — not
  shipped.)*

### §12.2 Battery gates — STILL OPEN (mc-1.21 worktree, `-MasterWorld` frozen world)

up-cliff repro PASS (arrival, no repeat blames) · `-KeepWorld` restart oracle PASS (no-repeat +
convergence, **not speed**) · wall repro: budget-FAIL with **unchanged semantics** (honest give-up, 0
repeat blames — degraded mode must not turn a give-up into a loop) · region-tier paired A/B on the
headless region suite.

### §12.3 Journey metrics — STILL OPEN (§1's predictions made operational)

placements-per-journey attributed within Cheb-2 of a non-goal window target → ~0 healthy · best-dist
progress monotone, zero envelope-fail stalls at portal boxes · `exhaustedFires == 0` and
`degradedSettles == 0` on healthy routes; skeleton-swap count per journey drops · the longrun-7 route
replayed with the (150,62,−32)/(151,62,−32) cobble pair absent.

---

## §13 Increment plan — what shipped and what is DEFERRED

- **A — L1 slide + L0 extend, sync.** **SHIPPED 2026-07-24** (`ROLLING_MAX_LEVEL = 1`). Levels ≥2 keep
  the exhausted machinery (their windows still hand down correctly — L1's own skeleton still re-derives
  on ITS exhaustion). Segment-tail pinning is an L0/L1 phenomenon in the log, so A alone should land
  predictions 1–3.
- **B — recursion to all levels.** **DEFERRED.** The top-down extension pass generalized, top-level
  incremental slide + `capSafeTop`-on-commit collapse, per-level degraded flags. Gate: multi-level
  headless cascade tests + a long (multi-L2) journey run.
- **C — extension-failure composition hardening.** **DEFERRED.** The §7 escalate-on-extension-null path +
  degraded-mode telemetry, exercised by the wall/blocked repros. (A ships with the conservative interim:
  extension-null ⇒ degraded immediately.)
- **D — the partial fold-in (§8).** **DEFERRED.** One gate expression, behind its own repro. Independent
  of A–C.

*(The prompt-era "B = async extension" increment is dissolved by §6 — there is no async extension to
build.)*

---

## §14 Decisions log

| # | Decision | § |
|---|---|---|
| D1 | The window base IS the committed cursor; slide = the existing committed-advance made load-bearing; no new commit notion | §3, INV-2 |
| D2 | Extend by suffix search from the existing tail node; prefix never re-derived | §4.1, INV-1 (the flip-flop lesson) |
| D3 | Head-drop at splice time; L0 drop bounded by the driver's wiggle-gated `windowStart` | §4.2 |
| D4 | Three-way cascade verdict UNCHANGED/EXTENDED(shift)/SWAPPED; EXTENDED keeps the live block plan and falls through | §4.3 |
| D5 | Renumbering is safe: blame rows are content-keyed (verified); only the BLOCKED snapshot + live cursors shift | §4.4, INV-3 |
| D6 | Extensions run SYNC on the tick thread (µs-scale; §4.5 tick-confinement stands); the async rider is the block tier's existing machinery, untouched | §6, INV-6 |
| D7 | Pin-at-portal is the explicit degraded mode; `exhausted` + repair retained verbatim as the safety net | §7, INV-5 |
| D8 | Extension tube-null escalates immediately (same deterministic search as exhausted-time; deferring re-buys the waste) — increment C; interim = degrade immediately | §7, §13 |
| D9 | Partial refinement folds into the same trigger via `committed()` over the partial's suffix; follow-to-terminus preserved for the failed-to-cross case | §8 |
| D10 | No ring/deque; immutable copy-on-splice at crossing cadence | §10 |
| D11 | INV-4 is THE asserted invariant; `exhaustedFires`/`degradedSettles` must be 0 healthy | §9, §12 |

## §15 STILL OPEN — genuinely owner-level calls

1. **D6 — synchronous extensions** diverges from the stated model ("extensions should ride the existing
   background planner"). Evidence says the searches are µs-scale and the ratified tick-confinement
   boundary is worth more than the µs; the async benefit the model wanted arrives via the block tier's
   existing pre-plan. **Confirm, or direct a region-tier-async arc** (which would be its own design — no
   such doc exists; the surviving verdicts on that question are `NOTES-region-findings.md` §9, whose
   standing recommendation is *defer skeleton/cascade async indefinitely; if anything moves, move only
   the field build*).
2. **D8 — escalate-on-extension-null immediately** (vs defer to occupancy). Immediate escalation acts on
   the same deterministic evidence earlier but fires blame from a mid-window bot; the shipped interim
   (degrade, let occupancy decide) is today's exact behavior. **Confirm the increment-C promotion.**
3. **D3 — the L0 head-drop bound** couples one driver value (`windowStart`) into the cascade hook as a
   parameter. Alternative: never head-drop at L0 (all live scans are cursor-bounded, so an ever-growing
   skeleton costs only memory) — cleaner layering, unbounded-ish array. **Owner preference on
   hygiene-vs-layering.**
4. **§11 test updates** — the exhaustion-geometry cascade tests were rewritten to rolling geometry.
   Confirming scope avoids silently weakening the old guards.

---

## §13-A Where implementation refined the letter of the design (shipped increment A)

No behavioral conflicts — all five upheld the design's invariants:

1. **`blameTubeConfined` also uses the slid window.** The design named only `handDown`/`exhausted` for the
   `far` formula change, but with an L1 cursor free to pass the static head, the blame walk's
   `[committedIndex+1 .. far]` range would go empty and the all-touched fallback would blame a hop
   *behind* the commit. All three `far` readers now share one `windowFar(L, lp)`.
2. **Extension cadence = a one-attempt latch, not a per-settle pass.** `l0ExtAttempted` is re-armed by any
   L0/L1 committed advance or a fresh L0 skeleton and consumed by one attempt — implements §3.2's "does
   work only on the settle where a cursor actually advanced" while still covering a freshly-derived short
   skeleton. A rolling advance also clears the §7 `degraded` flag so changed inputs retry. **No timers.**
3. **Zero-length suffix = the parent-clamped no-op**, distinct from degraded: the tail already sits at the
   L1 hand-down because L1's own window is clamped at ITS tail (increment B territory). Exempted from
   INV-4 via `l0RollingExempt()` (which also exempts FAILED / `topLevel==0` / final / degraded); observed
   routinely on live-shaped walks near L1 segment ends.
4. **`exhaustedFires` counts L0-as-the-COARSEST-exit only.** The L0 tail is the parent's window-far portal,
   so occupying it usually exhausts the parent on the same settle and the coarsest-exit rule attributes
   the re-derive there. Parent-level exhaustion is legitimate increment-A machinery, so the
   healthy-battery `exhaustedFires == 0` oracle stays exact under A.
5. **The INV-4 driver check** carries a cascade-clamp conjunct (`hier.committedAt(0) + WINDOW_CELLS >
   size-1`) so the transient settle where the driver's forward-slide runs ahead of cascade occupancy
   cannot false-alarm.

**Empirical finding worth keeping (from building the §12.1 fallback test): terrain alone does NOT produce
an L0 extension null.** Over BUILT children the coarse roll-up is honest and over UNBUILT cells both tiers
are equally optimistic, so solid walls — even full-tube-cross-section ones, open OR sealed connectors —
still let the extension legitimately refine every honest hand-down (the open-connector wall walk is pure
EXTENDED/UNCHANGED end to end). The real extension-null source is the **L0/L1 blacklist asymmetry**
(per-level blacklists the parent doesn't read — e.g. crossing-memory seeds), which is exactly increment
C's trigger class; the shipped fallback test forces it that way. **Prediction for §12.2:** healthy battery
routes should show `degradedSettles == 0` for terrain reasons alone.
