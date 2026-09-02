# Phase Execution, Validity Envelopes & the fail→log→HOLD Policy (CONDENSED)

**Status: SHIPPED** (2026-07-23 movement-pathologies arc) and still the design of record. Cited from
`MOVEMENT-DESIGN.md` and code Javadocs. **The envelope is the sanctioned alternative to stuck
detection** — it is what makes the paired [no arbitrary timers] / [no recovery] hard rules livable:
per-move VALIDITY, never generic motion-signature stuck detection.

*(The original cited three session-scratchpad PATHOLOGY reports — P1 "diagonalparkour-wedge",
P1B "break-not-executed", P4 "abandoned". They were session-local and no longer exist anywhere; do
not go looking. Their durable conclusions are inlined here: P1 = the 27,400-tick silent
DiagonalParkour latch (§2), P1B = the break-at-feet floor drift (§6), P4 = the ABANDONED flood (§5).)*

**Where the code lives now:** `blockpathfinder/MovePlan` (phases, needs, `resetWhen`, `failWhen`,
openable reqs) · `blockpathfinder/PhaseRunner` (`run`, `failed()`, `doneNow(bot)`) ·
`blockpathfinder/Movement` (the grounded-gated default `reached`) · `blockpathfinder/movements/*`
(each move's `plan()` carries its own envelope) · `BlockPathPlan` + `BlockPathfinder.reconstruct`
(the `floorYs` carry) · `blockpathfinder/SteerControl` (`steerViaGate`/`pastGate`) · `BotNavigator`
(FAILED→HOLD, the ABANDONED tripwire, `floorOf`) · `AllyBotEntity.place` + `BotMining` (edit
attribution).

---

## §1 The phase-execution vocabulary

A converted movement's `plan(fx,fy,fz, tx,ty,tz)` builds a `MovePlan` ONCE per step in the step's
**search-native floor cells** (§6): a list of `Phase`s plus three plan-level guards.

- **Phase = `need` × `drive` × `advanceWhen` / `done`.** Needs are geometry requirements established
  against the LIVE world each tick *before* the phase may drive: `Need.AIR` (mine while
  `bot.solidAt` — a live collision test, so it sees the bot's own edits — one break per tick, and
  **hold**), `Need.FOOTING` (place while `!solidAt`, hold one tick to re-validate), `Need.OPEN`
  (openables, plan-level; validated with `doorOpenAt`, **NOT `solidAt`** — an open door keeps a thin
  collision box, so a collision test can never observe "open"; an openable cell is never mined by an
  AIR need). **Needs are re-checked every tick → a missed edit self-heals**, and the hold suppresses
  the drive and any jump, so **mine-then-move sequencing is structural, not scripted**.
- **`resetWhen`** — the regression guard: physically back at the start after genuinely leaving it →
  cursor snaps to phase 0 (the legitimate balk-at-start retry). Checked FIRST.
- **`failWhen`** — the validity envelope (§2). Checked AFTER `resetWhen` (the reset cell is always
  inside the allowed set, so both can't be true) and BEFORE openables/needs/drive — **a plan whose
  frame reality has left must never mine, place, or press inputs.**
- **`doneNow(bot)`** — a pure accessor (terminal phase + its `done` on the CURRENT state). It exists
  because `run()`'s return is necessarily one tick stale at the follower's advance boundary (§5).

Per-tick order: `resetWhen` → `failWhen` → openable reqs → needs (hold if unmet) → `drive` →
terminal `done` / `advanceWhen`.

## §2 The validity-envelope design rule (the load-bearing statement)

> **The allowed set is exactly the cells the move's execution can LEGITIMATELY occupy while settled.
> A bot that is SETTLED — grounded, or bodily in fluid — at a foot cell outside that set is off-plan:
> no phase's `advanceWhen`/`done` can ever fire from there, so re-attempting in place is a permanent
> latch BY CONSTRUCTION. Predicates must be purely state-derived over cells the plan already carries
> — NO timers, NO motion signatures, NO world reads in the predicate.**

The "settled" clause matters twice: **airborne ticks are exempt** (a jump arc is not displacement),
and **the fluid arm (`inWater() || inLava()`) exists because a displaced GROUND-move executor that
fell into water is never "grounded"** and would otherwise churn forever below the envelope's radar.
Ground-only moves whose legitimate path crosses shallow water discriminate by the LINE test, not the
medium.

**Why it exists:** the phase framework originally had **no failure vocabulary** — `run()` returned
only done/not-done, and every driver-side replan trigger is gated on
`currentFloor.equals(settledFloor)`. A committed move that mispredicted onto an off-plan cell was a
documented "DEFERRED KNOWN RISK"; P1 saw it in-game as **27,400 ticks of total diagnostic silence**.

**Two recurring derivation traps**, both instances of the cell-quantized-length-bug family:
1. **Enumerate the transit states of the move's own physics before declaring the set.** Omitting
   Descend's LIP TRANSIT — the tick where the centre has crossed into the destination column while
   the box is still grounded on the from-block's lip — produced a first-hold false positive. That is
   a legitimate mid-step state, not displacement.
2. **A lower bound must be CONTINUOUS, not cell-quantised, wherever the stance can hover.** A move
   entered off a climbable top-out hovers on the vine's top rather than standing on it and dips
   sub-cell between jump presses; `footY()` is a cell index, so a ~0.1 dip reads as a whole cell of
   error against a band that (for a flat diagonal) has ZERO room below. Traverse took this correction
   2026-08-21, Diagonal 2026-08-25 — same stance, same reason.

## §3 Coverage (verify by `grep -l failWhen movements/`, never by quoting this list)

Verified 2026-09-02 — **HAVE an envelope:** Traverse, Ascend, Descend, Diagonal, DiagonalAscend,
DiagonalDescend, Parkour, DiagonalParkour, Climb, Fall, Pillar, Swim, StartSprintSwim, ExitWater.
**STILL LATCH ON DISPLACEMENT (open work — same idiom, each needs its own legitimate-state
analysis):** SprintSwim (and `DiagonalSprintSwim`, which inherits it), EndSprintSwim, Surface,
WalkOff, MineDown, RideBubbleColumn.

Each allowed set now lives in its move's `plan()` Javadoc with the geometry derivation beside it —
read there. Only the non-obvious *reasons* are carried here:

| Move | Reason worth carrying |
|---|---|
| **Parkour** | takeoff stand + the landing COLUMN band `(tx, min(fy,ty)+1 .. max(fy,ty)+1, tz)`, grounded-only (committed jump). The band admits a falling arc's descent touchdowns and degenerates to the exact landing stand for flat/rising cases. |
| **DiagonalParkour** | exactly TWO cells, flat-only v1 → no descent column. **Sound ONLY because the takeoff is gate-triggered (§8)**: the jump fires while the centre is still ≥ BODY_RADIUS inside the takeoff cell, so the grounded foot cell cannot spill into the diagonal's ground-level spill cell. With the pre-gate `projRaw ≥ 0.566` trigger the runup overshot into a SOLID diagonal cell outside the set (the churn specimen at (169,81,−38)). |
| **Ascend** | FROM-column feet band + EXACT landing stand, with the fluid clause. **Plus the contract tripwire: a `plan()` handed a frame with `ty != fy+1` returns a phase-less plan with `failWhen(b -> true)`** — the P1B floor-drift detector; it never executes anything. |
| **Traverse** (flat run, incl. macro/bridge) | any foot cell ON the run line. **The LINE test, not the medium, discriminates** — running through shallow water is legitimate. Catches the fell-off-the-ledge latch (bot 3 below its Traverse, ground-looping forever). |
| **Descend** | from stand + dest COLUMN feet band **including the LIP TRANSIT cell** (§2 trap 1). |
| **Diagonal** | 2×2 column admit, CONTINUOUS lower bound (§2 trap 2), plus `CORNER_LIFT_MAX` of lift above: a corner the clearance admitted can carry a floor up to full-block height, so a box straddling a corner mid-step legitimately rests up to `bandHi + 1.0` (convicted at flagship (1215,65,1223) — dirt-path floors topY 15 with full grass corners). |
| **Fall** | its default `reached` is deliberately UNGATED — Fall is not committed and its landing may be buoyant water or, since the climb arc, an arrested hang: `done` is `footMatch && (grounded() \|\| onClimbable())`. |

**One open owner ruling would widen EVERY envelope's settled-set to include `onClimbable()`** —
recorded in `NOTES-movement-physics.md` §6.1, still unresolved.

## §4 The fail→log→HOLD policy (owner-ratified 2026-07-23; STILL the live behavior)

When `phaseRunner.failed()` fires, `BotNavigator.steerAlongPath` **does NOT replan**. It logs once
per failed step (ungated `LOGGER.info`, the STUCK/logRepair idiom: `"[Orebit] step FAILED (validity
envelope) <move> step <i> phase <p>/<n> bot=<pos> — holding"`), zeroes forward, and **HOLDs with the
failed plan frozen for inspection**.

**Rationale:** a deviation is either external force (a future repair concern) or a MOVEMENT BUG, and
while the movement pathologies are being burned down **a silent auto-replan would MASK exactly the
bugs the envelope exists to surface.** The bot stalls visibly; the log carries the repro.

**The documented future step** — once the failure classes are fixed — is flipping this branch back to
`clearPlan()`: the FAILED verdict then flows into the existing planless-adoption path
(`driveToward`'s `pathPlan == null` branch → `replan()` from the LIVE floor, re-anchoring
`settledFloor`/`planStartFloor`) — normal existing machinery, **no new recovery**. `clearPlan()` is
the required form: clearing only the path dead-ends, because `PathPlan.pollWhenPlanless` early-outs
while a block plan is held. That wiring shipped once and is proven (the longrun 5→7
latch-elimination sequence), so **the HOLD is a deliberate diagnostic posture, not a missing feature.**

Known interaction (owner-ruled KNOWN/DEFERRED 2026-08-30): **a mob shove into a fail→hold produces a
statue, and that is EXPECTED.** The fix is a future envelope-replan arc, not a recovery branch.

## §5 Grounded-gated `reached` + the doneNow ABANDONED tripwire

- **Cursor advance.** The default `Movement.reached` is
  `(!commitsAcrossArrival() || b.grounded()) && exact-feet-block match`, so a committed move
  (Parkour/DiagonalParkour/WalkOff) advances **only from a real touchdown**. The airborne fly-through
  match that adopted a step mid-arc **and poisoned `settledFloor`** with a stand cell the bot never
  occupied — freezing every settled-gated replan trigger forever — is dead. A landing is grounded by
  definition, so the legitimate advance is delayed **zero ticks**. Uncommitted moves keep the ungated
  exact match byte-identically; `RideBubbleColumn` overrides.
- **ABANDONED (the P4 fix).** The `"ABANDONED <move> … (reached fired before done)"` VERBOSE line
  tripwires a cursor that moved on while the outgoing plan was mid-flight. Its old comparison read
  `lastPhaseDone` — last tick's `run()` return — which is **structurally one tick stale**: any move
  whose terminal `done` and `reached` flip on the SAME physics state (every single-phase converted
  move — the sprint-swim flood at 258 lines/run — and grounded-gated parkour landings) logged on
  **100% of normal completions**. It now also requires `!phaseRunner.doneNow(bot)`, a fresh pure
  evaluation on the CURRENT state (**258 → 18** in the longrun A/B). **The residual owed-Needs gate
  was deliberately skipped**: `doneNow` alone kills the false-positive classes, and a needs gate
  would silence genuinely-abandoned zero-need plans.

## §6 The floor-frame carry (P1B)

> **Rule: the follower NEVER re-derives a step's floor from its waypoint; it uses the floor the
> search already knew.**

`BlockPathfinder.reconstruct` fills a per-plan `int[] floorYs` (SoA, parallel to the waypoints — X/Z
ride the waypoint, only Y can differ) in both the single-waypoint and macro re-expansion branches;
reconstruct is post-search/cold, so **expansion order and returned paths stay byte-identical**.
`BlockPathPlan` exposes `floorY(int)` (alloc-free) / `floor(int)` (cold sites); seam-adoption and
splice adopt whole `BlockPathPlan` objects, so floors ride the async/splice path with **zero seam
changes**. `steerAlongPath` builds every step's frame from CARRIED floors (step 0 keeps
`planStartFloor`/live-floor). **`floorOf` is restricted to LIVE-position inversion** — a real standing
bot's feet cell is never solid, so inverting real feet is exact there.

**The pathology this kills:** `floorOf(waypoint)` returned the feet cell ITSELF whenever that cell was
"standable" — which a **break-at-feet step's** feet cell is, being solid until the plan's own AIR
needs mine it. The whole frame drifted +1: the block that should be MINED became the FOOTING (never
mined by anything), and CLIMB commanded a physically impossible 2-block jump forever (the
(87,63,−32) shore-wall jump-loop, 15k ticks, 1324 regressions). The Ascend `ty == fy+1` tripwire
(§3) is the belt-and-braces detector. Regression oracle: **`BreakAtFeetFloorCarryTest`**.

## §7 Edit attribution logging

Both real-world-edit funnels log one ungated line per ACTUAL edit (bounded by world edits, never
per-tick): `AllyBotEntity.place` → `[Orebit] place executed at (x,y,z) for step <move> -> (segTo)`;
`BotMining` break completion → the `break executed` twin. This is the discriminator for unattributed
placements (the silent 4-tall cobble pillar class): a planned pillar to an air window target vs the
PhaseRunner FOOTING reconcile vs Ascend's build drive each leave a named trail. Using it dissolved
the "random cobble" report into rational dip-bridging/step-building plus the
`WindowTargeting.airTargetOk` mid-air-centroid pillar case.

## §8 Gate-point steering (`SteerControl`) — the corner-geometry primitive

**Ratified insight: a diagonal hug past a blocked corner and a diagonal-parkour takeoff approach are
the SAME geometry — pass NEAR a corner point.** Straight line-tracking either presses into the corner
(the hug freeze) or spills laterally off the takeoff cell (the churn specimen). Hitbox overhang
matters only while grounded; support matters only at the jump tick → **aim via a GATE point and act
at the gate crossing.**

- **`steerViaGate(b, sx,sz, tx,tz, gx,gz)`** — two-leg point pursuit: aim the GATE while short of it,
  the real TARGET once past. Velocity-servo actuation (desired = `unit(aim−pos)·SERVO_GROUND_CRUISE`,
  thrust ∝ error) so off-line momentum is bled AND cross-axis POSITION is corrected (the hole the
  pure velocity-alignment `parkourRunupAlign` left). **Deliberately NO centreline recentring on
  either leg** — recentring is exactly what refuted the P5 hug (§9). Both aims are pass-through; a
  stopping consumer hands off to `recenterOnTarget` itself.
- **`pastGate(...)`** — along-track projection of bot vs gate on the s→t axis with the single-sided
  early deadband `GATE_PASS_DEADBAND = 0.05` (stateless — cannot chatter on wall pushback; fires
  early-side, the support-safe direction). **Cross-track is deliberately unconsulted.**
- **DiagonalParkour consumer:** `BODY_RADIUS = 0.3`, `GATE_MARGIN = 0.05`, `GATE_SETBACK` their sum;
  the gate = the takeoff exit corner pulled `GATE_SETBACK` back INTO the takeoff cell along the
  diagonal (≈ 0.357 along-line past centre). The runup anchors on the PLAN's own takeoff/landing
  cells (mid-path adoption cannot skew the axis); the trigger is `grounded && pastGate(...)`. The old
  `TAKEOFF_EDGE_ALONG`/`TAKEOFF_EDGE_RAW` constants are DELETED (`ParkourEnvelope` keeps its own
  private 0.40 derivation copy — `NOTES-movement-physics.md` §1.2/§2).
- **Known slack (open):** the jump now launches ~0.05–0.09 along-line earlier than the envelope
  derivation's 0.40 assumption — covered by the sprint predictor + airborne servo; **max-gap diagonal
  tiers deserve one in-game look.**
- **Open, servo-normalization backlog:** `steerViaGate` is still on the raw `SERVO_GAIN` velocity
  servo rather than the `anchoredServo`/`actuate` cascade, and it stamps **no `src=` tag**, so the
  `exec src=` field lies for steps it drives. See `DESIGN-servo-normalization.md` / `SERVO-INVENTORY.md`.

## §9 The one-side-hug Diagonal (P5) — shipped, then REVERTED; the refutation is the point

The search-side relaxation (emit a HUG diagonal at **≈ 8.648 ticks** = ×1.8667 FLAT when exactly one
corner column is clear; both-blocked stays refused per vanilla physics; both-clear byte-identical at
6.552) was implemented, tested (8 candidate-level tests) and **REVERTED after in-game refutation**:
the first real hug diagonal froze the bot at the blocked corner for 15k ticks.

**Mechanism:** the ground servo's straight-line tracking corrects the bot back toward the
takeoff→target line, exactly cancelling the wall-slide's cross-axis progress. The hug REQUIRES
leaving that line, so servo and vanilla collision reach a fixed point at the corner. **"No follower
change needed, vanilla sliding produces the hug" is REFUTED — do not re-propose it.** `Diagonal.java`
is back to both-corners-required. (The preserved `P5.patch` lived in a session scratchpad and is
gone; the `HUG_COST` derivation above is the durable part.)

**Prerequisites to re-land** (still unbuilt): re-apply the search-side emission AND give `Diagonal` a
`steer` override calling `steerViaGate` with the OPEN-side gate (corner + 0.3 body radius + margin
toward the open side — the §8 primitive's Javadoc documents this intended consumer), PLUS a hug
validity envelope so a frozen hug FAILs instead of churning.

## §10 Swim steering — cross-reference

Vertical control is `SteerControl.holdDepth`, called by each swim move's own `steer` with its pose
bias (`SUBMERGE_BIAS = 0.8` — how far below the planned depth a PRONE move rides); pitch-based drives
(`swimPitched*`) pass the SAME bias so pitch and `holdDepth` target one depth. Pure-vertical
(degenerate, `segLen≈0`) segments **station-keep** over the target column instead of thrusting — the
banked vertical-swim fix (core `306e871`). Reaches are bias-aware and pose-gated (`reachedSwim`).
`Swim` and `StartSprintSwim` have since gained envelopes; **`SprintSwim`, `DiagonalSprintSwim`,
`EndSprintSwim` and `Surface` still have none** (§3).
