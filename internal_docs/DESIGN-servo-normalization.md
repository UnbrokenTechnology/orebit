# DESIGN — Servos: the one control law

**Status: SHIPPED. This is a RULE SET, not a plan.** The normalization was ratified 2026-08-19 and
landed across the ground, water and in-place families between 2026-08-20 and 2026-09-01. Rewritten
2026-09-01 against `core` @ `3b5083b`; every line below was read out of the live
`SteerControl.java` (3,206 lines) on that commit. The migration plan, the phased rollout and the
per-servo migration table that used to live here are **deleted** — they described a journey that is
over, and readers were mistaking the migration table for an inventory of servos that no longer
exist.

*Section numbers are load-bearing: code Javadoc and `CLAUDE.md` cite §2.1, §2.2, §2.4, §2.5, §2.6,
§3, §4 and §8 by anchor, so this rewrite preserves what each number means. Do not renumber without
fixing the citations (`grep -rn "DESIGN-servo-normalization" src/ internal_docs/ CLAUDE.md`).*

---

## §1 What this file is for

A **servo** is a per-tick controller that converts *"where the bot should be"* into the keys a
player would press. The bot has no velocity setter — it presses forward/strafe/jump/sneak and
vanilla integrates — so every servo is a closed loop over a plant it does not command directly.

This document is **the rules a contributor must follow** when writing or touching anything that
moves the bot. It is deliberately short. The other two halves live elsewhere:

- **What exists right now** — every servo, its anchor, its medium, its callers, and the list of
  things that were deleted so you stop hunting for them: **`internal_docs/SERVO-INVENTORY.md`**.
- **Why the physics is what it is** — the coast identity, the input solve, the observer algebra,
  the convictions in full: **`docs/servos.md`** (public).
- The distilled version is the 🚨 SERVOS banner in `CLAUDE.md`.

**Rule of first resort: do not write a new servo.** The answer is almost always an existing one
with a different anchor — `SERVO-INVENTORY.md` §2 is that list. A new servo is a new place for §3's
two failure modes to reappear.

---

## §2 The one control law

### §2.1 The cascade, and the input solve

One position→velocity→thrust cascade, per tick, stateless, allocation-free. `anchoredServo`
(`SteerControl:1105`) builds the desired velocity; `actuate` (`:1227`) is the shared
error→input→keys tail.

```
anchor a                                      (per-caller — the anchor, the cap and gainP are
desired = unit(a − pos) · min(cap, gainP·|a − pos|)      the ONLY things that distinguish servos)
err     = desired − vel                       (POST-drag frame, blocks/tick — what velX() returns)
u       = (err + vel·(1−q))·k  −  d_est/A     (the SOLVED input, PRE-drag, in key units)
```

**No linear gain is correct here.** Vanilla's ground tick is `v' = (v + A·u)·q` with friction at
the **end**, so the velocity the servo reads is post-drag while the input it computes acts pre-drag.
Solving that recurrence gives `u = (d − v·q)/(A·q)`, i.e. `u = (err + v·(1−q))·k` — and the
`v·(1−q)` term is exactly what no constant can express. `SERVO_GAIN = 18` is ≈ `1/(A·q) = 18.7` on
stone at walk accel, which is the right number *only if the error were already pre-drag*; it is
not, so that form systematically **over-commands** and `min(1, …)` clips the excess to full
throttle. Convicted at `(278,113,352)`: the exact input was 0.844, the gain asked for 1.095, the
clip sent 1.000, and full throttle reversed the velocity almost symmetrically — a permanent 2-cycle
(`actuate`'s own comment, `:1234–1260`).

**Both constants come from the medium, every tick — never from a constant:**

| | drag `q` | accel `A` / scale `k = 1/(A·q)` |
|---|---|---|
| ground | `dragQ(b)` `:1133` = `slipperiness(feet−1) · 0.91` | `inputK(b,q)` `:1142` = `1/(A·q)`, `A = 0.1·1.3 · (0.21600002/friction³) · 0.98` |
| water / lava | `swimDrag(prone)` `:1682` = 0.9 prone, 0.8 upright | `A = WATER_ACCEL = 0.02` (`swimArrive:1894`, `waterAnchoredDrive:2074`) |

That is why ice steers badly and why a fixed gain could not know: at friction 0.98, `A = 0.030`
against stone's `0.130` — a quarter of the authority.

**`gainP` is physics, not a tuning knob.** `gainP = (1−q)/q` is the speed from which a pure-drag
coast stops exactly ON the anchor, so `min(cap, gainP·d)` means *"go as fast as I can while still
being able to stop here by doing nothing"*. `groundArriveGain` (`:1575`) and `swimArriveGain`
(`:1710`) derive it per tick from the medium. **Do not tune a gain; derive it** — future media get
their numbers from `NOTES-movement-physics.md` §1. (See §6: the coast identity itself is under
owner review.)

**`cap` must be ACHIEVABLE in the medium** for any servo that is meant to converge. An unreachable
cap does not merely saturate the throttle — *it rotates the facing away from the correction*
(`:1595`), because the error becomes dominated by its `dir·cap` term and collapses onto the raw
pursuit direction. That is what made all seven retired swim drives reduce to "hold full forward,
face something" against a 0.18 b/t sprint terminal. PASS-THROUGH is the one deliberate exception:
it *wants* the cap unreachable so `gainP` never engages and the bot simply travels.

Three modes fall out of the anchor and cap alone: **PASS-THROUGH** (moving pursuit point,
unreachable cruise ceiling), **ARRIVE** (fixed point, terminal cap — braking is *emergent*, no ramp
constants, no brake branch), **HOLD** (fixed point, small achievable cap — station-keeping that
actively brakes external push at the anchor).

### §2.2 Actuation — the head points where you are going

**Yaw is SEMANTIC.** The head faces the step's target or the direction of travel; it does *not*
face the error vector, because a sub-saturation correction would then pirouette the bot off ledges.
The input is resolved in the facing frame and both channels are driven:

```
setForward = u · heading      (SIGNED — backpedal is legal; braking is a moon-walk, not a spin)
setStrafe  = u × heading
saturated as a VECTOR, never per-component
```

Clamping the two channels independently would tilt the commanded direction exactly when the
correction matters most.

**The escape hatch is exact, not a threshold.** The servo yaws onto the correction precisely when
`|u| > 1` — "more than full input is required", which is also when sprint authority (forward only)
is the only channel left. `FACE_ERR_THRESHOLD` was the hand-set stand-in for this and is now dead
code (§5).

**Coexisting rulings that override the above and must survive any rewrite:**
- **Climbables: zero horizontal input** (2026-07-31 vine-bounce). Any horizontal input near a
  climbable trips vanilla's involuntary climb, so a settled bot must command *exactly* zero — not
  "small". `recenterOn`'s exact-zero dead-band and `arriveOnTarget`'s dead-band-on-the-projection
  both exist to keep that guarantee.
- **`SERVO_FORWARD_MIN` (0.08)** — prone client-pose legality; the servo never fully releases W
  while prone-sprint-swimming.
- **Pitch belongs to the depth target** in water, not to the horizontal law; in the prone pose
  vanilla steers the whole vertical axis off the look, so `faceTowards` is the only pitch write on
  the swim path.

### §2.3 The disturbance feed-forward

**Every term of the cascade vanishes as the error does.** That is structural, not a tuning fault:
under a *constant* external push (flowing water, a bubble column, a mob leaning on you) the
scheduled thrust shrinks with the remaining distance while the push does not, and the crossing
point is a stable attractor short of the anchor. A correct gain does not fix it — nothing in the
law survives at zero error to oppose a force that does. That is the flagship `(492,37,576)` freeze.

The answer is one additive term, and **no new gain**: carrying a per-tick disturbance `d` through
the same recurrence `actuate` already solves gives `u_ff = d/A`. It is *exact* rather than
approximate because vanilla adds fluid push in `baseTick`, before `travel` applies the input accel
— both pre-drag, one frame.

`d` is estimated by an **integrating** observer (`observeDisturbance:1210`, `ServoMemory`):
`r = (vel − lastDesired)/q` is the error in the estimate, and
`d_est ← clamp(0.98·d_est + 0.35·r, ±0.08)`. It must integrate, not average: a low-pass would decay
to zero the moment compensation started working and hand the push straight back.

**It arms only when last tick's solve was actually deliverable** — not saturated (`|u| ≤ 1`), not
quiescent, and **no horizontal collision** (*a wall is not a force to fight*; compensating for one
just presses harder into it), plus a position-jump reset for a teleport or re-seat.
`BotSteering.servoMemory()` defaults to `null` (`BotSteering:348`), so the observer is off unless a
real bot supplies memory and a test double is never silently opted in.

**Rule for a new input-writing law:** either feed the observer completely — record what you
*solved for* (`lastDesired`, `lastX/Z`) and re-arm under those three conditions — or leave
`ServoMemory` untouched. A half-fed observer measures itself instead of the world.

### §2.4 Per-axis composition — when one anchor will not do

`parkourRunupAlign` (`:2429`) is two instances of the same cascade in the jump-axis frame, sharing
`actuate`: **ARRIVE** on the along axis at the landing centre, **HOLD** on the cross axis on the
jump-axis centreline. Why not one isotropic ARRIVE at the landing: an isotropic law converges cross
error only linearly over the remaining distance — the intercept happens *at* the anchor — so a
long jump would launch while still displaced off-axis, breaking the planner's 1-wide-corridor
assumption. The per-axis form makes cross convergence independent of jump length.

**Rule:** compose per-axis *through* `actuate`. There is exactly one copy of the actuation math and
a second one is a defect, not a variant.

### §2.5 One lane, one law — gate-armed drives

While the step-off gate is armed for the current step, the drive anchors on the **current** step's
target (`arriveOnStep`, via the `stepGateArmed` flag `:1438`), so the refusal predicate, the
centring actuation and the drive all police **one** lane definition.

The conviction (`:1429`): at `(259,78,448)` the bot sat in a bit-identical two-tick limit cycle for
46,000 ticks — the pursuit drive steering for the *next* waypoint's racing line, alternating with
the gate's HOLD restoring the pre-drive state, both saturated, no geometry involved.

**The generalisation is the rule:** a refusal predicate and the drive it polices must measure the
same line — and a refusal predicate without a centring actuation deadlocks.

### §2.6 Arrival settle — HOLD at the final plan cell

On plan completion the bot does not drop its inputs wherever it first clipped the arrival radius.
The arrival captures a settle anchor — the completed plan's **final waypoint cell**, deliberately
not the come target — and STAY drives `restHold` (`:1351`) in HOLD at that cell's centre, ground
pair `SERVO_CROSS_CAP 0.13` / `SERVO_CROSS_GAIN 0.75`. *"If you tell the bot to stand in a specific
location, you want it to stand exactly there"* (owner) — e.g. holding exact afk coordinates. The
dead-band quiescence is the rest state, and the anchored pull re-centres an externally pushed bot.

Conviction: IceCourse `icediag`'s plan ends at `(45,151,45)`; pre-fix the bot parked on the cell's
near corner at x ≈ 45.19, and the "passes" were delivered by accidental post-STAY ice glide rather
than by the controller (`RestHoldTest`).

Scope: **land arrivals only** (grounded, not in water, not on a climbable), anchor armed only at
true arrival and cleared on every mode change / new command, so mid-plan rest states never see it.
Command `/bot stay` — no plan, no anchor — is unchanged.

---

## §3 Position-only and velocity-only servos are DEPRECATED

They are **deviations from the ideal, not alternatives.** New code must not add either. The few
that survive in the tree are carve-outs by explicit ruling (listed with their reasons in
`SERVO-INVENTORY.md` §3/§4) — they are not precedent.

**POSITION-ONLY** — a pure P-controller: `if (d > deadband) { face target; setForward(min(1,d)); }`.
It is blind to its own motion.

> *Failure signature: a **standing offset** under any constant disturbance.* Its output shrinks as
> it closes; the push does not; where the curves cross is a stable attractor short of the target.
> Convicted at `(481,41,585)` (`SteerControl:427`): a flooded `Pillar` sat 0.371 off-centre with the
> servo commanding exactly `min(1, √(0.371² + 0.200²)) = 0.42` — the observed throttle, to the digit
> — for **1,056 consecutive ticks**; off-centre, its box overlapped a neighbouring column whose
> stone sat at head height, so every jump impulse was eaten and the pillar could never rise.
> Second signature: its dead-band goes silent **exactly where the momentum is largest** — the `Fall`
> into `(82,115,218)`, where it commanded 0.00 at peak carry (`:500`).

**VELOCITY-ONLY** — a velocity setpoint (zero, or a cruise direction) with no position term. It
cannot see where it is, so it walks away from the place it was supposed to hold.

> *Failure signature: a **180°-per-tick facing flip at saturated throttle** near a target.* As the
> bot closes, the scheduled speed drops below the residual velocity, so the sign of
> `(desired − actual)` flips every tick — and a law that faces its error spins with it.
> Convicted twice: the rear-lip walk-out at `(419,66,596)`, where an along setpoint of identically
> zero turned forward carry into a full-key **reverse** that walked the bot out of the very cell it
> was holding, the gate self-disengaged and the move's validity envelope fired (`:1380`); and the
> deleted `groundServo`'s slowstep limit cycle.

**The replacement is always an anchored HOLD** — the same §2.1 cascade with a small achievable cap.
On ground the proven pair is `SERVO_CROSS_CAP 0.13` / `SERVO_CROSS_GAIN 0.75`; only the anchor
changes (the takeoff cell centre for a step-off carry, the bot's **own** column for a station-keep,
the final plan cell for the arrival settle). The structural guarantee is what makes this a rule and
not a preference: **a position-anchored law cannot walk away from its anchor** — from inside the
cell the desired velocity always points back into it, bounded by the cap, so the `(419,66,596)`
walk-out became geometrically impossible rather than merely unlikely.

---

## §4 Every method that writes a steering input writes a tag

`tag()` (`:2934`) stamps `lastDrive`, which is the exec log's `src` field. The rule:
**a method that writes any steering input writes a tag in the same call, unconditionally, before
any early-out** — including the path where it decides to write nothing (a drive that ran and chose
to write zero still names itself). An untagged tick reads the *previous* servo's `src`, which
silently points a diagnosis at the wrong code and has cost real time.

Cascade servos get this for free: `actuate` stamps before any input write or return (`:1232`).
`tagAlso` (`:2943`) **appends** instead, for an arm that runs *after* the drive and writes one
input (`climbableDipRecover`). Tagging is a static field write — allocation-free, per the hot-path
rule.

---

## §5 Known deviations — the backlog

Two servos still run the retired actuation `faceHorizontally(err); setForward(min(1, SERVO_GAIN·|err|))`.
Both are in **air**, where the accel is not the ground value either, so they carry the same frame
error the ground family shed on 2026-08-26 and the water family on 2026-08-31.

| Servo | line | What is wrong |
|---|---|---|
| `parkourAirborne` | `:2348` | Faces the raw velocity error and applies the stone-walk gain 18. Airborne `A` is 0.026 sprint / 0.02 walk against `q = 0.91`, so the honest `1/(A·q)` is ~42/55 — and the `v·(1−q)` frame term is omitted outright. Its **position** half (the touchdown predictor and the `cnSafe` never-brake-into-the-gap floor) is correct and must survive any re-expression **verbatim**. |
| `steerViaGate` | `:2647` | Same actuation, same two faults. Its desired velocity is `dir · SERVO_GROUND_CRUISE (0.35)` — an **unreachable** cap, precisely the defect that collapsed the swim family's facing onto the raw pursuit direction (§2.1). |

**Both also stamp no `src` tag** — verified 2026-09-01: neither method body contains a `tag()` call
(the file's stamps jump from `:2065` straight to `:2934`). So the exec log's `src` is **stale for
every tick they own**. Reading a trace through a parkour arc or a diagonal-parkour runup, `src`
names whatever ran before them. That is an independent second reason to convert them, and a trap
worth knowing *before* you trust a trace.

Both are green under `ParkourCourse` / `IceParkourCourse`. They want their own reviewed conversion,
not a drive-by.

Also standing:

- **A KNOWN-WRONG prediction is knowingly retained in `parkourCrossSettled`** (owner ruling 2026-09-02).
  It predicts cross drift with the pre-correction `q/(1−q)` coefficient AND asks the wrong question
  entirely — a resting-place test, at GROUND drag, over an INFINITE horizon, about a bot one tick from
  leaving the ground. What decides whether the jump lands in-lane is drift over the **flight**: finite
  (~11–16 ticks), at **air** drag (q = 0.91), actively corrected by `parkourAirborne`. Open-loop that sum
  is `(1−0.91¹²)/(1−0.91) = 7.53·vCross`, so neither 1.20 nor 2.20 is right. **Do not swap the
  coefficient** — a five-run parkour bisect showed the corrected value costs 5.3% of takeoff speed and
  fails `perpdiag.fall2g2`, because cross-cancel is serialised AHEAD of the run-up so every tightening is
  paid for in launch speed. See the banner comment at the call site. The real fix is the destination-
  velocity arc below, not a better threshold.
- **DESTINATION VELOCITY — proposed and TABLED** (owner 2026-09-02, behind the pending perf arc). Servos
  today target a position and always schedule desired velocity → **0** at the endpoint; the next move
  re-accelerates from rest. Giving a move a *terminal* velocity ("reach the endpoint facing the next
  move's endpoint, at full speed") would dissolve three symptoms of that one missing term: the cross-gate
  trade-off above, the "preserve momentum if the next block is inline" look-ahead hack, and a residual ~5%
  takeoff-speed loss (`perpdiag.fall3g2` 0.4606 → 0.4375, survives the cross-gate revert; suspected
  `groundArriveGain` easing on an approach that is not an arrival). **Prerequisite:** settle the
  unreachable ground cap first — `SERVO_GROUND_CRUISE = 0.35` against a real stone terminal of
  `A·q/(1−q) = 0.153` b/t. Water already derives its cap (`swimTerminal`, `:1836`); there is no
  `groundTerminal`. A destination velocity means nothing while every schedule saturates.
- **`FACE_ERR_THRESHOLD` (`:1034`) is dead code** — no executable reader; `actuate` replaced it with
  the exact `|u| > 1`. Removing a field is a code change and needs the owner. *(Deleted 2026-09-01 on
  owner ruling, along with `BotManager.removeAllBots` and `SteerControl.crossTrack`.)*
- **The sprint assumption** (`inputK`): `BotSteering` has no sprint getter, so the sprint accel is
  assumed. Walking then **under**-commands by 23% (`achieved = 0.77 · required`), which converges
  geometrically. Assuming walk while sprinting would **over**-command, which oscillates. The
  direction is deliberate; a sprint seam would make the solve exact.

---

## §6 Open question — do not resolve

`SteerControl` currently spells the zero-input drift sum **two different ways for the same physical
quantity**: `q/(1−q)` (`AIR_COAST`/`GROUND_COAST` `:486–487`, `columnSettled` `:473`, and by
reciprocal every ARRIVE gain) versus `1/(1−q)` (`stepOffGate` `:1405`, whose own Javadoc derives it
from the vanilla integration order). The two live stone numbers are 2.20 and 1.20 — exactly one
term apart. **Raised 2026-09-01 and escalated to the owner; under separate investigation. Do not
act on it in either direction, and do not treat either spelling as settled.** Detail and citations:
`SERVO-INVENTORY.md` §7.4.

---

## §7 Where the rest lives

- **`internal_docs/SERVO-INVENTORY.md`** — what exists: §2 the reuse list (cascade servos), §3
  everything else that writes inputs, §5 what was deleted, §6 live constant values. Rebuilt
  2026-09-01 against the same commit as this file.
- **`docs/servos.md`** — the public explainer: the coast derivation, the input solve, the observer
  algebra, the convictions in full.
- **`internal_docs/NOTES-movement-physics.md`** §1 — the vanilla constants every gain derives from.
- **`internal_docs/DESIGN-arrest-servo.md`** — the braking study. Its `arrest()` is a HOLD instance
  of this core; if it is ever built it must be a **caller** of the cascade, never a sibling
  implementation.
- **`CLAUDE.md`** 🚨 SERVOS — the distilled banner, and the entry point that sends people here.

---

## §8 Gates and completion tests are NOT control laws

§2 governs the **law** — what the servo drives toward. This governs the **test** — when a phase, a
move or a re-centre may declare itself finished. They are different problems and the same
tolerances do not serve both. A control-law fix does not fix a gate.

**The rule: a completion test must not name an instantaneous velocity.** An instantaneous-velocity
gate is hostage to whatever transient the servo happens to be in, so a saturated or over-commanding
servo can hold it unsatisfied indefinitely — and a phase whose advance condition is unsatisfiable
is a **wedge by construction**. No timer, no recovery and no servo tuning rescues it, and per the
no-recovery rule none should be added to try.

**Gate on the projected resting state instead:**

```java
double coast = q / (1.0 - q);                       // q from mediumDragQ(b) — the medium's own drag
return Math.abs(offset) + Math.abs(velocity) * coast < tolerance;
```

It answers *"where will I end up"*, which is what the caller actually wants; it is smooth in the
state, so it cannot chatter; and it needs no tolerance of its own beyond the geometric one the
phase already has.

The conviction — `(278,113,352)`, a gate that had both a position **and** a velocity term and still
wedged the long flagship inside 600 ticks (`:2516`): the bot sat **0.035** off the centreline, deep
inside `COLUMN_DEADBAND (0.15)`, while a saturated cross correction flipped its velocity between
±0.0346 every tick, permanently outside `SERVO_DEADBAND (0.02)`. The phase never advanced. Note
that the servos themselves use `SERVO_DEADBAND` safely, because they are **position-anchored** — a
transient costs them a little thrust and nothing else. *The dead-band is fine as a "stop pushing"
threshold and wrong as a "we are done" threshold.*

Live implementations to copy rather than reinvent: `columnSettled` (`:467`), `parkourCrossSettled`
(`:2505`), `holdDepthAt` (`:2795` — the same rule applied to a *decision variable*: it decides on
the projected resting **height** `y + velY·(0.8/0.2)`, not on `y`), and `holdWithinKeyBudget`
(`:1175`), which asks the servo's own question — *can the keys cancel the velocity I have?*
(`|u| ≤ 1` with `err = −v`) — instead of a hand-set speed threshold, so a gate and its servo can
never drift out of agreement.

**Generalisation.** Read every completion test in the follower against this: `Movement.reached` /
`atWaypoint`'s containment band, `Swim.reachedSwim`'s band, every `PhaseRunner` advance condition,
every `failWhen` envelope. A test that names an instantaneous velocity — or a distance smaller than
one tick of travel at the speed in play — is the same bug. See the `cell-quantized-length-bugs`
memory: that is this rule in the position axis.
