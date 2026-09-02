# DESIGN — Seam-anchored replans (the replan/adoption handoff) — CONDENSED

**Status: SHIPPED 2026-08-19** (core `b810614`, both eras), then amended by **§11** (owner ruling
2026-08-20, also shipped). §1–§9 are the original seam design; §10 is the ratified edit-epoch
move-compatibility layer (U1–U6); §11 re-founds the seam on **execution position** rather than
location and is the authority wherever it and §5 disagree.

**Why this doc still exists after shipping.** It carries the owner rulings and their reasoning, the
rejected alternatives (a location-keyed seam, servo-to-the-seed, the first §10 shape, resurrecting
the `bfca4a5` carry-arrest), and the geometric arguments that make the mechanism correct — none of
which the per-method Javadocs carry. It is also the reference the public splice/seam explainer is
built from. Per-method mechanism is in the Javadocs listed below; this doc does not restate it.

## Where the code lives now

- `src/main/java/com/orebit/mod/BotNavigator.java` — `horizonSeamWalk` (§3, the pure static core +
  its terminal-view overload), `installSeed`-side plumbing (§5), `planTerminalIndex`/`planLimit()`/
  `refreshSeamTruncation`/`seamPauseHold` (§11), `firstIncompatibleStep`/`incompatibleCell` (§10 U4,
  pure statics), `scanPlanOnEditEpoch` (§10 U1), `dropWalkedPlan` (§10 U5), the three
  `setForward(0f)` install sites (§6)
- `src/main/java/com/orebit/mod/pathfinding/PathPlan.java` — `blockPlanStart` (the seam as "this
  plan's implicit step −1"), `replanBlock` seeding (§4), `promptImpactedReplan` (§10 U1),
  `consummationTick`/`armedVerdict`/`armedPlan`/`armedTerminal`/`armedMatched` (§11)
- `src/main/java/com/orebit/mod/pathfinding/AsyncWindowSearch.java` — `pollSeededParked` (the §11
  trichotomy), `drainPending` (the second mouth + the budget-scaled outrun box), `parkSeededResult`,
  `resultMatchedIndex`
- `src/main/java/com/orebit/mod/pathfinding/blockpathfinder/BlockPathfinder.java` `reconstruct` +
  `BlockPathPlan.stepCost(i)` — the per-step costs the §3 walk sums
- `.../blockpathfinder/EditSnapshot.java` `fromSteps(plan, fromStep, toStep)` — the §4 sub-range fold
- `.../blockpathfinder/SteerControl.java` — `terminalArrive` (§11 centered terminal), `restHold`
  (the SEAM-PAUSE station-keep), `arriveOnStep`; `BotSteering.atRest()` + `REST_HSPEED`
- Tests: `pathfinding/SeamAdoptionTest` (the §11 trichotomy), `HorizonSeamWalkTest`,
  `SeamInstallSeedTest`, `SeamInstallPhaseSuppressionTest`, `PrefixIntegrityTest` (§10 U4 table)
- Live: `src/main/java/com/orebit/mod/ReplanCourse.java` (the §9.2 proof tiles)

---

## §1 The problem this closed (the convicted mechanism)

A mid-motion re-search adopted a plan whose step 0 reversed the bot's travel, and the bot froze
(`step FAILED (validity envelope) Descend step 0`; long-flagship wedge at `(1328,76,1456)`,
2026-08-18). Three stacked facts — keep them, because each is a trap that can be reintroduced:

1. **"Settled" had a mid-move hole.** Boundary machinery gated on `currentFloor.equals(settledFloor)
   && planAnchor`, but `settledFloor` is written at *move completion* and the bot then spends the
   first ~half of the NEXT move still inside that cell — grounded, at speed, near the far edge. The
   wedge's swap passed the gate legitimately: mid-`Traverse`, 0.044 blocks from the boundary,
   velocity 0.113 b/t outward.
2. **A plan starts from a CELL anchor; executability depends on CONTINUOUS state.** Sub-cell
   position, velocity and pose are not part of the search start. **Sync/same-tick planning does NOT
   close this — it is a quantization gap, not a latency gap** (the wedge run was
   `pathing.async=false`). Do not propose "just plan synchronously" as a fix.
3. **The adoption tick can be input-silent, and `zza` persists.** The tick-top reset spares `zza`, and
   nothing in the swap block touched inputs — so a superseded `Traverse`'s `setForward(0.98)` was
   re-applied by physics under the new plan, in the stale yaw. §6 closes this.

---

## §2 The ratified direction (owner, 2026-08-18)

- **R1 — Seed ahead.** A re-search launched while a plan executes starts from the first waypoint the
  bot will settle on AFTER a max-duration search completes (the "budget horizon"). Sync degenerate
  case: the current move's destination.
- **R2 — Park until the seam.** The result installs only at the seam. The unfinished moves of the old
  plan are the retained prefix — no splice code, just deferred adoption.
- **R3 — Fast-forward.** Past the seam but ON the new plan → adopt and let the reached-scan enter
  mid-plan (the existing "advance SKIPPED n steps" mechanism).
- **R4 — Panic stop.** Past the seam and NOT on the new plan → drop the result AND the old plan,
  stand still, resubmit from rest.

**Why this closes §1 geometrically:** adoption at a move boundary means the bot has just ENTERED the
seam cell — `reached` fires at FIRST TOUCH (block-exact feet cell, no centre/velocity threshold) — so
its momentum points INTO the plan's start cell with the whole cell width as runway (~8–10 ticks at
walk speed under drag), instead of one tick out of it. A full 180° step 0 has time to take control
even before any braking.

---

## §3 Seam selection — the horizon walk (R1)

**The rule.** Candidate seams are waypoints `k ≥ waypointIndex` (the current move's destination is
the floor — the bot is already committed to it). Budget in ticks = `budgetNanos / 50_000_000`. Pick
the **smallest `k` whose prefix cost `sum(stepCosts[waypointIndex..k])` reaches `budgetTicks`**,
subject to three stops:

- **Stop before commitment:** the walk never crosses a step where `stepCommitsRisk` holds — a
  `commitsAcrossArrival` move (the parkour family) or a `Fall` deeper than `caps.safeFallDistance()`.
  If such a step lies inside the horizon, the seam is the waypoint BEFORE it (its takeoff stand
  cell). This is what lets the pending-search hold MOVE rather than grow (§7).
- **Stop at a move-invalidated step** (§10 U2): the walk clamps to the last safe waypoint, evaluated
  against the LIVE grid at replan time, so no trigger-latency race can seed from a broken cell in
  either pathing mode.
- **Terminus cap:** never past `planLimit()-1` (the §11 terminal view, not `path.size()-1`).
- **Sync mode:** `budgetNanos == 0` → `budgetTicks 0` → `k = waypointIndex`. One rule, both modes.

**Per-step costs were new.** `BlockPathPlan` stored only a total cost and `Movement` exposes no
standalone cost function, so follower-side re-derivation was not realistic. `BlockPathfinder.
reconstruct` now fills a parallel `float[] stepCosts` from per-edge g-deltas
(`nodes.g[n] - nodes.g[p]`); **a macro edge re-expanding into j waypoints divides its one edge cost
by j** (macro runs are uniform, so uniform division is exact). Costs are already real ticks
(`physically-derived-costs`), so no unit conversion exists anywhere in this design.

The seam is carried as the plan's search start (`blockPlanStart`, "this plan's implicit step −1") —
no new identity concept.

---

## §4 Seeding the search — which sites seed, and the baseline rule

**Start cell.** `PathPlan.submit(...)`'s start becomes `path.floor(k)` — the search-native floor, the
same carry P4 uses, **never a `floorOf` re-derivation** — when an incumbent plan exists and the
trigger is mid-motion; `botFloor` otherwise.

| Site | Seed |
|---|---|
| S1 fresh plan (ctor) | `botFloor` — no incumbent; the 2026-07-30 `planAnchor` launch gate STAYS here |
| S2 forward-slide | horizon seam (the §1 wedge's site) |
| S3 blocked-null | `botFloor` (plan is gone) |
| S4 cascade SWAPPED | horizon seam if a block plan is still loaded, else `botFloor` |
| S5 `refreshWindow`, consumed plan | `botFloor` (bot at terminus; consumption is a settle event) |
| S5 `refreshWindow`, plan-impacted | horizon seam; a prefix the impact broke is handled by §10 (the U1 prompt trigger + the U2 seam clamp) |
| S6 `repairBlocked` | `botFloor` (bot is holding) |
| S7 async RETRY | horizon seam if a plan is loaded, else live floor |
| S8 P4 pre-plan | unchanged (`path.floor(last)` → next window target) |

**A finding worth keeping, because it was WRONG the intuitive way:** the original claim that the
retained prefix was protected by its per-tick validity envelopes and `Need` re-verification was
**verified FALSE for a plain wall** — a block placed across a `Traverse` fails no envelope (Traverse's
envelope accepts standing-in-src), arms no `Need`, and the bot presses the wall forever. That is why
§10 exists at all.

**`botFloor`'s other readers stay LIVE-anchored — a correctness split, not an oversight.** Only the
search start changes. The forward-slide tolerance test, `WindowTargeting.target(..., botFloor)`,
`cuboidCapBox` and `regionFieldFor` keep reading the live anchor (the split P4 already demonstrates).
The seam is at most a few blocks ahead, inside every box these produce.

**Baseline is a SUB-RANGE fold — the correctness point.** A search seeded at waypoint `k` must see
the world as it will be when the bot stands at `k`: fold edits of steps `(lastEditedIndex+1)..k`
**inclusive**. Folding the whole unexecuted suffix (all `EditSnapshot.fromRemainingSteps` supported)
would inject phantom edits from steps `k+1..end` that will never execute. Hence
`EditSnapshot.fromSteps(plan, fromStep, toStep)` — the existing last-to-first latest-wins loop with
the upper bound moved.

**Mailbox plumbing.** Latest-wins submit (cancels any pending handle) carries over. Seeded boundary
replans go through the normal pending slot, not the parked-preplan slot, so the only new interaction
is that a parked P4 for the same target is dropped when a seeded boundary replan is submitted —
already the rule.

---

## §5 Adoption — the four cases (R2–R4)

> **SUPERSEDED IN PART by §11 (owner ruling 2026-08-20).** The PARK / stay-parked / park-on-completion
> machinery below stands, but every LOCATION test in cases 1–4 (settled-floor `startMatches`,
> live-floor body membership, the cursor-only `pastSeam` bit) is replaced by §11's **execution-position
> trichotomy**. Read §11 first. The geometric arms below survive as the DEGENERATE regime — planless,
> a consumed incumbent, or holding at a truncated terminal — where no move is in flight and they are
> exact.

Seeded results PARK on completion instead of installing at the next boundary (the parked-P4 contract,
verbatim). At each settled boundary (and via `pollWhenPlanless` when planless), in order:

1. **PARK** — `!seam.accepts(actualFloor)`: stay parked. SpliceSeam Chebyshev, with the
   **budget-scaled tolerance `max(3, ceil(budgetSeconds × 6))`** (≈6 b/s: sprint 5.6 + margin) —
   walk-outrun compensation. Without it, a bot that legitimately walked the shared corridor during a
   long search fails the fixed Chebyshev-3 box, RETRIES, pays a full budget, and is outrun again: the
   walk-outruns-the-seam storm.
2. **ADOPT** — settled at the seam: install, cursor 0.
3. **FAST-FORWARD** — past the seam but `onStartOrPlan` finds the floor ON the plan (fluid yTol ±1):
   install, cursor 0; the reached-scan's END→START pass enters mid-plan. **Legality of the skip comes
   from the §4 baseline** — the skipped steps' cells were walked under the OLD plan whose edits the
   seed folded, so the world already matches. (Inherited caveat, unchanged: `planPlacedAt` vouches
   break-policy exemptions by prefix membership, not by executed-place record.)
4. **PANIC** — past the seam and NOT on the plan: drop the parked result, null the block plan (status
   stays RUNNING), resubmit from the live floor. The existing planless WAIT (which **zeroes**
   `setForward`, not merely omits it) is the stop; the existing `pollWhenPlanless` tick-rate adoption
   is the pickup. **No new halt machinery.** Plainly: the world told the bot its heading is wrong AND
   it overshot the turn point; it stands still (a defined settle state, not a timer) and thinks. By
   construction this needs the search to have outrun its own hard budget — a corner of a corner.

**Hot entry at the seam** (owner question, 2026-08-18 — the answer is "no new machinery", and the
argument is why): `reached` fires at FIRST TOUCH, so step 0 is armed with the bot at the near lip,
hot. (a) That is **byte-identical entry state to an ordinary same-plan step transition** — plans zigzag
internally and every cursor advance is a first-touch handoff, which is why the lip-margin fixes exist
(core `2bb6033`, `7e588f5`+`daf43ca`). (b) The momentum direction is the favourable one: a step 0
REVERSING travel means the entry carry points at the run-up start, away from the gap/edge; momentum
toward the lip corresponds to a same-direction step, the ordinary flowing case. (c) With §6's
swap-time input zeroing, un-steered coast from the lip totals ~0.25 blocks (0.113 b/t under ground
drag 0.546 geometric decay).

**The `teedUp` mismatch, resolved.** `reached` at the seam evaluates `teedUp` against the OLD plan's
successor, not the new step 0. Enumerated: the only `entryReady` overrides are the fluid family
(Swim/SprintSwim/StartSprintSwim/EndSprintSwim/ExitWater/RideBubbleColumn), all `return true`; every
ground move uses the default `atWaypoint`. So the skipped consultation is **VACUOUS today**.
Nonetheless adoption SHALL call `newPlan.movement(0).entryReady(bot, seam)` — one virtual call on a
cold path — so a future movement with a real directional/velocity entry test is honoured
automatically; a refusal falls back to case 1. **§11 re-sites this call from verdict time to
CONSUMMATION time**: the bot has just completed a move and holds centred at the seam, so the pose the
gate examines is the settled one step 0 is actually framed from.

**Race: old plan consumed before the result lands** (seam near terminus). Consumption fires
`refreshWindow` → `dropParked()` + `replanBlock`; the in-flight skip-guard keeps the seeded search
alive if the target is unchanged, and the bot WAITs at the terminus until it adopts — the natural
stop-and-think at the one place it is most defensible. **No change needed; noted so nobody "fixes"
it.**

---

## §6 Input hygiene at the swap

**Every plan-install site zeroes the persistent input**: `bot.setForward(0f)` at the boundary swap,
the planless adoption and the fresh replan. Yaw is left alone; all other inputs are tick-top-reset.
Worst case becomes "no thrust for one tick at a move boundary, momentum inward" instead of "old thrust
in the old yaw, momentum outward". This is Baritone's clear-keys-on-transition reduced to the one
input that actually persists (`zza`).

**Deliberately NOT in this design: resurrecting `bfca4a5`'s carry-arrest on Descend's `clear` phase.**
With boundary adoption plus swap-time zeroing, the full-cell runway makes the arrest non-load-bearing
for the handoff. Whether the same-plan Traverse→Descend cursor advance still wants it is a separate
question with its own (reverted, `1f26d2f`) history — **re-read `bfca4a5`'s sibling audit before
reopening it.**

---

## §7 What this deleted, moved and amended

- **DELETED: the mid-move adoption hole** — not by adding a gate but by making adoption
  seam-anchored. The boundary gate itself is unchanged and now actually means what it says.
- **DELETED (by §11): the pending-search CAUTION hold.** §7 originally MOVED it (from "hold at any
  transition into a committing step while any search is pending" to "hold at the seam only"). §11
  subsumed it entirely: a pending seeded search TRUNCATES the walked plan at the seam, so the cursor
  can never enter seam+1 under one. The uniform SEAM-PAUSE hold at the truncated terminal replaces the
  committing/invalidated-next-step special case for ANY pending seeded search, and the hold is a
  centred `restHold` station-keep rather than a bare input drop. `stepCommitsRisk` survives as the
  §3 walk's stop predicate.
- **AMENDED (owner sign-off given with this doc): the 2026-07-30 ruling "never plan while the bot is
  in motion"** (`DESIGN-background-pathfinding.md` §5). Its ADOPT half is *strengthened*
  (seam-anchored). Its LAUNCH half is *superseded for incumbent-plan re-searches*: a seeded search's
  start is a future SETTLED cell, which honours the ruling's intent (the incident was about anchoring
  frames on transient cells) but not its letter. Fresh plans (S1) keep the launch gate unchanged.
- **UNCHANGED and out of scope:** the fail→hold policy (stays until movement bugs are done being
  hunted); the `!lastPlanPartial` follow-to-terminus gate; P4; anti-flap (plan-stability cost bias,
  hysteresis — registered in the `region-tier-deferred-work` memory); mining mid-break progress loss
  on swap (vanilla-consistent — wasted work, not corruption).

Perf note: nothing here touches a per-node hot path. `stepCosts` is one reconstruct-time array per
found plan. Expectation on the JMH suite was FLAT and remains the standing expectation.

---

## §8 SEAM-PAUSE — the diagnostic and its tuning signal

*(This section replaced the shipped-and-folded change inventory; code Javadocs cite `§8` for exactly
this. The file list is now in "Where the code lives now" above.)*

`driveState = "SEAM-PAUSE"` while holding at the truncated terminal, with a per-episode tick counter
keyed on the terminal index, and **ONE INFO line at consummation**:

```
[Orebit] seam-pause: held Nt at seam (x,y,z) waiting for the seeded search
```

Logged at the swap site; silent on zero-tick consummations and on episodes that die without an
install.

**Frequent or long pauses are the SEAM-PADDING TUNING SIGNAL, not a bug in the hold**: they mean the
§3 walk's budget→distance conversion under-reached (the search outlived the bot's walk to the seam),
so the padding is what wants tuning. An episode reads:
`seam-seed → seam-park → seam-verdict → [seam-pause Nt] → seam-adopt/seam-consummate`.

---

## §9 Verification

### §9.1 Unit

`HorizonSeamWalkTest` (prefix-sum selection; commits-step early stop; sync `k = cursor`; terminus cap;
empty/one-step plans; the §11 terminal-view cases) · `EditSnapshot.fromSteps` sub-range (latest-wins
across the range boundary; phantom-edit exclusion) · `SeamAdoptionTest`, rewritten to the §11
trichotomy (the pre-§11 location pins are deliberately superseded) · `SeamInstallSeedTest` (install
seed, incl. the PANIC null-install) · `PrefixIntegrityTest` (the §10 U4 table).

### §9.2 Course harness — `ReplanCourse`

A scripted target change mid-`Traverse` on a built course, asserting **(a)** no adoption before the
seam, **(b)** adoption at the seam with a reversing step 0 executed cleanly, **(c)** the fast-forward
case, **(d)** the panic case (forced by delaying the result past the seam). (a)–(c) are the live
follower proof cited from `OrebitCommon`; (d) is harness-forced. §11 retightened the reversal trial to
the now-deterministic seam ADOPT, and `prefixseal`'s park-at-seam pause is the §8 SEAM-PAUSE hold.
§10's proof tiles live in the same course: **`prefixseal`** (U1+U2 — same-tick prompt, clamped-seam
ADOPT, NO drop, identical shape in both pathing modes), **`currentseal`** (U5),
**`currentseal-on-ice`** (U5 + the kept rest gate — the install must wait out the slide).

### §9.3 Live

The flagship and the long flagship past `(1328,76,1457)` with `-MasterWorld`, sync AND async
(byte-behaviour changes expected only at replan boundaries). The original wedge shape (forward-slide +
reversing plan mid-Traverse) must park to the Traverse's completion and turn around without a
`step FAILED`.

---

## §10 Edit-epoch move-compatibility — the unified design (ratified 2026-08-18)

R1's premise is a PRECONDITION, not a guarantee: "the bot settles on the seam after the search
completes" assumes the retained prefix stays walkable while the search runs. A world edit landing on
those steps voids it, and as originally shipped nothing enforced it (see §4's plain-wall finding).

**The first §10 shape, and why it was killed** (keep this — it is the rejected alternative): a
side-mechanism of a cursor+3 prefix-validation window, a `prefixDropArmed` drop-at-boundary arm, and
blanket `atRest` gates on every live-floor launch site was implemented, then killed by a sync course
failure. The plan-impacted replan trigger was DEBOUNCED (~40-tick terrain recheck), so a seal at
cursor+1 was detected only after the cursor had advanced ONTO the sealed step, and the seam walk then
seeded the re-search FROM the sealed cell — parked unreachable, permanent hold. **The blind spot was
structural — a lookahead bolted beside a debounced trigger** — so the owner replaced the whole shape
rather than patching it.

**The unified ratified rules (owner, 2026-08-18, final):**

- **U1 — PROMPT TRIGGER.** On the per-tick edit-epoch advance (one cheap monotone read + compare),
  run a cold cell-level test: does any edited region intersect the incumbent plan's REMAINING
  envelope (`cursor..end` — cold, plans are ≤~48 steps) in a way that invalidates the SELECTED move
  (U4)? If yes → fire the S5 plan-impacted replan **the same tick**, bypassing the 40-tick debounce
  for this case. The debounced recheck stays as the backstop for everything else and must not
  double-fire: the prompt path re-baselines the plan-chunk snapshot and re-arms the debounce when it
  fires, and is itself gated once-per-breakage on the stored (plan, step) fact. If the edit does not
  intersect, or is move-compatible, do NOTHING — this deliberately **REDUCES** today's replan noise
  (vine growth outside the envelope stops triggering the prompt path at all).
- **U2 — EDIT-AWARE SEAM.** The horizon walk never places the seam AT or PAST a move-invalidated
  step; it clamps to the last safe waypoint, exactly as it refuses to cross a commits-risk step.
  Evaluated at replan time against the live grid (instance memo re-keyed on the edit epoch), so no
  trigger-latency race can seed from a broken cell in either mode.
- **U3 — ADOPTION UNCHANGED.** §5/§11 handle everything downstream. A bot reaching the clamped seam
  before the search lands waits parked; **that pause is intrinsic and ACCEPTED** — the bot just
  watched its road disappear.
- **U4 — MOVE-COMPATIBILITY is the breakage predicate** (replacing the first shape's geometry-only
  rule): a cell edit invalidates a step iff the new NavType no longer supports that step's SELECTED
  movement. Be conservative in the direction of COMPATIBILITY — **do not invent invalidations beyond
  these:**
  - *Ground family* (Traverse/Diagonal/Ascend/Descend/Fall landings): the dest floor must remain
    standable solid — **floor→fluid (water OR lava) INVALIDATES** (you cannot walk on fluid), with two
    carve-outs both in the compatible direction: a `Fall` whose feet cell also reads non-damaging
    fluid keeps a fluid floor (the water-cushion arrangement the planner itself prices), and a feet
    cell that currently reads climbable takes no floor verdict at all (the bot hangs on it). A floor
    offering nothing at all invalidates. Body/head cells must remain passable (a full-height wall
    invalidates; **openables NEVER invalidate** — the `Need` machinery owns doors/trapdoors/gates).
    Solid→different-solid stays compatible — **except a planned-MINE cell** (a folded, not-yet-executed
    break), where any detectable change that defeats the mine (flooded, or an unbreakable/protected
    occupant swapped in) invalidates conservatively; became-air stays compatible (the break is already
    satisfied), and a different breakable solid is undetectable without a plan-time baseline and still
    mines.
  - *Fluid family* (Swim/SprintSwim/DiagonalSprintSwim/StartSprintSwim/RideBubbleColumn): planned
    fluid feet cells that became solid or air invalidate; everything else stays compatible. The bank
    moves (Surface/ExitWater/EndSprintSwim) take no verdict.
  - *Climb*: the climbable cell no longer climbable invalidates (walled column, or a vanished
    mid-shaft rung with nothing below); a dismount stand over real ground stays compatible.
  - *Every other movement*: no invalidation.
- **U5 — THE ONE EMERGENCY.** No safe waypoint at all (the CURRENT move's cells are invalidated) →
  cut inputs NOW, drop the plan (`dropWalkedPlan`/`dropBlockPlan`; the pending seeded search and
  parked result die with it), wait `atRest`, replan from rest via the rest-gated planless pickup.
  **This and PANIC (§5 case 4) are the ONLY `atRest` consumers.** Companion re-anchor: **rest is a
  settle event** for a planless bot — wherever an input-zeroed bot stops becomes `settledFloor`, so
  the boundary machinery and the S3 relaunch can fire from a cell that was never a completed
  waypoint, in both modes.
- **U6 — RETIRED.** The first shape's side-mechanism is gone: `prefixDropArmed`, the boundary-drop
  arm, the null-now-on-LATER-prefix rule, and the `atRest` gates on the S1 fresh-replan and repair
  sites (both reverted to their pre-existing `planAnchor`-only gates — **the owner explicitly rejected
  the FOLLOW stop-start cadence a blanket rest gate produced**). KEPT: `atRest()` + `REST_HSPEED`, the
  planless pickup's rest gate + rest-drain + the planless `settledFloor` re-anchor, `dropBlockPlan`,
  PANIC-as-null-only, and all §1–§9 machinery.

**Detection cost:** ONE monotone `NavGridUpdater.editEpoch` read + compare per steer tick; only on an
epoch advance does the cold U4 scan run.

**REJECTED: servo-to-the-seed** (keep the plan and steer the bot to the pending search's seed cell).
The planless flow already re-anchors CONTINUOUSLY until rest — WAIT zeroes inputs every tick, the
settle re-anchor tracks wherever the bot actually stops, and the relaunch seeds from that true cell —
whereas a servo toward a seed chosen *before* the edit drives the bot toward a premise already known
broken, with new steering machinery and no better anchor at the end of it.

---

## §11 Seam as execution edge (owner-ratified 2026-08-20) — the authority

**The ruling, verbatim intent:** *"The seam shouldn't be about the bot's LOCATION, but about where it
is in the plan execution. […] The seam becomes the razor-thin edge between one movement completing and
the next starting. […] we probably never want to swap a plan mid-move. Plans should swap between
moves. One move completes and instead of picking up with the OLD plan's next move we pick up with the
NEW plan's next move. […] Once a re-plan has completed […] we should be able to truncate the old plan
and say 'the plan will now END when the current movement ends' — which should drive the bot to the
center of a cell before adopting the new plan."*

**What convicted the LOCATION seam** (2026-08-20 run-2 and run-6, on top of the run-5 stale-frame
Pillar wedge §5/R3 had already patched): verdicts keyed on the bot's INSTANTANEOUS floor cell install
plans under a move still in flight. The settled-floor equality gate approximates "between moves" only
up to tick quantization, and every arm of the §5 pump — `startMatches` on a mid-move floor, body
membership of a cell the bot is passing THROUGH rather than landing ON, `pastSeam` as a bare cursor
bit — inherited that approximation. **§11 removes the approximation instead of patching its corners.**

### The model

- **Truncation is a follower-side terminal VIEW, never a copied plan.** `planTerminalIndex` (default
  `MAX_VALUE`) caps every "how far does execution run" read via `planLimit()`; `BlockPathPlan` stays
  immutable and the swap detector's identity test stays sound. Derived state-based each tick
  (`refreshSeamTruncation`): an ARMED verdict imposes its terminal exactly; a pending/parked seeded
  search truncates at its seam, **latched at `max(seam, cursor)` once per episode** (never behind the
  in-flight move, never re-extended by the cursor's own advance); a dead seam state restores
  `MAX_VALUE`. The §3 walk, the §10 U1 scan, the reached loop, the consumed tests, the corner-blend
  look-ahead and the P4 preplan all read the terminal view.
- **The verdict trichotomy** (`pollSeededParked` — cursor vs the seam's waypoint index,
  identity-guarded on the plan the walk chose the seam on):
  - **before-seam** (`cursor < seamIndex`): park, keep executing the old plan — **regardless of
    geometry**. This subsumes the 2026-08-18 reversal ruling structurally: pre-seam NEVER installs.
  - **at-seam** (`cursor == seamIndex` — the move ENDING at the seam is in flight): deferred ADOPT —
    truncate at this move, consummate at its completion, settled at the seam.
  - **beyond** (`cursor > seamIndex`): the in-flight move's **LANDING** floor (`seamPlan.floor(cursor)`)
    is ruled against the new plan — the seam itself → deferred ADOPT; a body cell (fluid yTol ±1) →
    deferred FAST-FORWARD carrying the matched index (the install seed starts past the executed
    prefix); neither → deferred PANIC. The budget-scaled walk-outrun Chebyshev box survives as a
    SANITY bound on the live floor (never a long-range PANIC).
  - **degenerate** (no move in flight — planless via `pollWhenPlanless`, a consumed incumbent, or
    holding at a truncated terminal): the verdict IS the consummation, immediately, on the settled
    live floor. This is the one regime where §5's geometric arms are exact.
- **Consummation at completion** (`PathPlan.consummationTick`): a deferred verdict arms
  (`armedVerdict`/`armedPlan`/`armedTerminal`/`armedMatched`) and owns every boundary until
  `seamCursor > armedTerminal` — **the reached-advance is the sole completion authority** — then
  installs (ADOPT / FAST-FORWARD through the existing install block + `installSeed`) or drops (PANIC:
  null-only; §10's rest-gated planless machinery owns the relaunch). State-based disarms on every
  premise death (plan swapped/dropped, parked result gone, window target moved). **The invariant is
  absolute: NO plan swap while a move is in flight, and the new plan's step-0 frame equals the bot's
  actual settled cell at install.** The step-0 `entryReady` gate is consulted HERE.
- **Centered terminal.** While the terminal move executes, `SteerControl.terminalArrive` routes the
  land drive onto the step-target ARRIVE (`arriveOnStep` — cruise-capped easing, hazard near-face
  branch), and the terminal-view clamp kills the corner-blend look-ahead, so the move ends squared-up
  at the cell centre. After completion, `seamPauseHold` station-keeps on the terminal waypoint centre
  via `restHold` (scope: grounded / !inWater / !onClimbable; `clingHold` keeps climbable/fluid) until
  consummation — **drift (ice) is actively re-centred, which is what re-establishes the settled-floor
  equality the consummation boundary needs.**
- **PANIC = finish the committed move.** The parked slot drops at verdict time (the result answers a
  dead premise); the PLAN drops only at consummation — the bot finishes its committed move, ends
  centred at ITS landing, and the rest-gated planless pickup relaunches from there. The old
  drop-immediately-mid-move shape is gone.
- **The second mouth** (`drainPending`'s post-plan reconcile, the non-seeded boundary-result arm): the
  body-membership probe is the in-flight move's LANDING cell (live floor only when planless), and a
  body hit carries `resultMatchedIndex` so the install seed enters PAST the executed prefix — the
  cursor-0 mid-plan install is gone from this arm too.
