# DESIGN — The arrest (braking) servo — CONDENSED

**Status: NOT BUILT.** 2026-08-18 design study; still a draft, never implemented. Verified against the
tree 2026-09-02: **no `arrest()` exists in `SteerControl`**, and the planless WAIT, the HOLD branch and
the §10-U5 emergency drop all still end in a bare `bot.setForward(0.0f)` and coast on friction.

**One of its three consumers was answered a different way, and that is the main update.** Consumer (i)
— stopping ON the seam while a seeded re-search is pending — shipped as
`DESIGN-replan-handoff.md` §11's **SEAM-PAUSE hold**: `SteerControl.restHold` station-keeps on the
terminal waypoint centre through the unified `anchoredServo` cascade, so ice drift is actively
re-centred. That is precisely this doc's "arrest with a target", built as an instance of the general
servo core instead of as a new method. **Consumers (ii) and (iii) remain open.**

**HARD CONSTRAINT on any future build** (`DESIGN-servo-normalization.md` §7): *"Its `arrest()` is a
HOLD instance of this core; if it is ever built it must be a **caller** of the cascade, never a
sibling implementation."* The bespoke `faceHorizontally` + `setForward` actuation sketched in §3 below
is therefore **superseded as an implementation** — keep the math, discard the hand-rolled actuation.
Note also that `SERVO_GAIN = 18` is known to be an approximation **in the wrong frame** (it forms the
error post-drag while the input acts pre-drag, so the servo over-commands and clips); see CLAUDE.md's
SERVOS banner and `DESIGN-servo-normalization.md` §2.2. The §2 table below was computed with the
`min(1, 18·|v|)` form, so treat its brake columns as a *lower bound on stopping distance*.

**Why this doc still exists.** The §2 stopping-distance arithmetic and the §3 convergence proof are
derivations nobody should redo; §5's hazard gates and §6's rejections are the design constraints; §7
is a live registered follow-up that has NOT shipped.

## §1 The problem

Every stand-still state the follower owns is **cut-inputs-and-coast**: the planless WAIT, the HOLD
branch (nav gave up / window BLOCKED), the U5 emergency drop, the rest-gate deferral, and the
nav-unready hold. On default ground that is fine — sprint carry decays below `REST_HSPEED = 0.02` in
~5 ticks / ~0.6 blocks. **On blue ice (drag ×0.900/tick) the same input-zeroed bot slides ~2.7 blocks
over ~26 ticks** before `atRest` admits it.

Three consumers wanted better:

- **(i)** stopping ON the clamped seam while a seeded search is in flight — **ANSWERED** by
  SEAM-PAUSE/`restHold` (above).
- **(ii)** the U5/PANIC `atRest` wait: the rest-gated planless pickup cannot fire until the slide ends;
  on ice that is ~23 ticks of dead latency *plus* ~2 blocks of uncontrolled displacement of the
  relaunch anchor. **STILL OPEN.**
- **(iii)** the motivating hazard: full speed on blue ice when the floor ahead becomes lava. U4 already
  classifies floor→fluid as move-invalidating (lava IS fluid) so U1/U5 fire the same tick — but the
  response is a friction coast that delivers the bot into the very cell the trigger just convicted.
  **STILL OPEN.**

## §2 The math — coast vs counter-thrust stopping distances

Recurrence (integration order per `NOTES-movement-physics.md`): `v_move = v − a·input`, displacement
advances by `v_move`, then `v ← v_move · q`. Braking input `= min(1, 18·|v|)` opposing motion. "Stop"
= `|v| < REST_HSPEED (0.02)`, the same threshold `atRest` reads. Ground accel/tick =
`speed · 0.21600002/f³ · input·0.98`; ground drag `q = f·0.91`. Reverse and forward authority are
identical (vanilla scales `zza` symmetrically). v₀ = the medium's walk/sprint terminal, plus 0.35 as
the worst speed the ground servo ever permits.

| Medium | v₀ | **Coast** dist/ticks | **Brake (walk thrust)** dist/ticks | Brake (sprint thrust) |
|---|---|---|---|---|
| stone (q=0.546, a=0.098) | walk 0.216 | 0.43 bl / 4 t | 0.12 bl / 2 t | 0.09 / 2 |
| | sprint 0.281 | 0.59 / 5 | 0.18 / 2 | 0.15 / 2 |
| | 0.35 | 0.73 / 5 | 0.29 / 3 | 0.22 / 2 |
| packed/plain ice (q=0.8918, a=0.0225) | walk 0.208 | 1.75 / 21 | 0.57 / 6 | 0.46 / 5 |
| | sprint 0.270 | 2.32 / 23 | 0.89 / 8 | 0.74 / 7 |
| | 0.35 | 3.05 / 25 | 1.32 / 9 | 1.13 / 8 |
| blue ice (q=0.900, a=0.0219) | walk 0.219 | 1.99 / 23 | 0.65 / 7 | 0.53 / 6 |
| | **sprint 0.284** | **2.66 / 26** | **1.00 / 8** | 0.84 / 7 |
| | 0.35 | 3.32 / 28 | 1.40 / 10 | 1.19 / 8 |

**Headline: on blue ice at sprint speed, counter-thrust stops in ~1.0 block / 8 ticks where the coast
slides ~2.7 blocks over ~26 ticks** — a ~2.7× distance cut and ~3× latency cut. On ice thrust is weak
(0.0219 b/t²) but friction is weaker (0.900 retention), which is exactly why counter-thrust wins big
there. On stone the arrest is a near-no-op (2 ticks vs 4–5) — consistent with the servo philosophy
that on normal friction the closed loop degenerates to today's behaviour.

For the ice-into-lava scenario: the lava seal at the current step's destination is typically ≥1–1.5
blocks from the bot's centre, so braking stops short of the cell where coasting slides through its near
face with ~1.7 blocks of momentum to spare. (A seal directly *under the feet* is unsavable by any brake
and is out of scope — the replan's lava-swim moves own that.)

## §3 The convergence subtlety — why PROPORTIONAL, not bang-bang

This is the one non-obvious correctness point and it must survive any rewrite.

On stone, **full-thrust reversal overshoots** a small residual velocity and the sign-alternating fixed
point `|v*| = a·q/(1+q) = 0.098·0.546/1.546 ≈ 0.035` sits **ABOVE** the 0.02 deadband — a permanent
chatter that never satisfies `atRest`. With a gain-scaled input the thrust shrinks with the error
(effective `a(v) ≈ 0.173·v` near zero on stone, strictly less than `v`), so the servo converges
monotonically into the deadband on every medium. On ice even bang-bang converges
(`0.0219·0.9/1.9 ≈ 0.010 < 0.02`), so the proportional form is safe everywhere.

Corollaries: the deadband IS `REST_HSPEED` — quiescence and `atRest` then coincide by construction on
the same tick, no second epsilon — and no timers, no state and no new constants are needed. The
target-bearing form reduces to desired-velocity 0 at the anchor, so one law serves both shapes.

**Owner ruling that binds the actuation** (2026-08-06, "no pirouettes"): heading is held and braking is
signed **REVERSE `setForward`** — the bot moon-walks the last few centimetres instead of turning around
— and cross-axis error is corrected by **STRAFE, not by yawing**.

## §4 Hook points (if built)

Each is a one-line substitution of an existing `bot.setForward(0.0f)`; none change control flow.
Planless WAIT and HOLD take the no-target form; the U5 same-tick return should brake on the drop tick
itself (the fastest tick of the slide, ~0.28 bl on ice — braking it is free). The rest-gate deferral
drains through the WAIT branch, so it needs no separate change. **Deliberately NOT hooked:** the
install-site input zeroing (those precede STEER, not a stand-still state) and anything inside
`drive()`/the movement steer path — the plan-shaped servos own those.

## §5 Hazard gates (each maps to a real failure mode)

- **Never mid-air/ballistic.** Re-read `grounded()` every tick; a bot that slides over an edge
  mid-arrest reverts to plain zero-input that tick. Air-braking a fall is `arriveOnTarget`'s job under
  a *plan*; a planless ballistic bot WAITs to touchdown.
- **Never fight the swim depth autopilot.** `inWater()/inLava()` fall back to zero-forward; `holdDepth`
  is only ever called by swim moves and `drive()`'s in-water branch, neither of which runs in a
  stand-still state, and `atRest` exempts fluids anyway.
- **Never press near a climbable.** Horizontal input near a vine trips vanilla's involuntary climb
  (`(horizontalCollision || jumping) && onClimbable → vy = +0.2`); the climbable stance servos own that
  medium.
- **Never reintroduce stale thrust.** The tick-top reset spares `zza`, so every stand-still tick must
  WRITE `setForward` — including an explicit 0 in the quiescent and fallback branches.
- **Braking direction is intrinsically safe.** Thrust strictly opposes velocity (or pulls toward the
  anchor), so an arrest can only move the bot *away* from what it was sliding toward.
- **Never hold on a damaging floor** — the same rule the existing holds carry.

## §6 Rejected / deferred variants (do not re-propose)

- **Sprint-assisted braking** (`setSprinting(true)` while braking, +30% thrust: blue-ice sprint stop
  1.00 → 0.84 bl): real but small; adds an input the tick-top reset must keep fighting plus a vanilla
  server-side sprint-cancellation edge. Not worth it for a first cut. Numbers recorded so they are not
  re-derived.
- **Jump-braking / sneak-braking:** sneak arms `maybeBackOffFromEdge` (the step-off killer) and neither
  beats reverse thrust. Rejected.
- **Pre-emptive braking while a plan still executes** (brake *before* U1 convicts anything): already
  exists where it is wanted — the ground servo's hazard ramp brakes toward planned hazard corners.
  Extending arrest into the executing path would re-litigate the already-REJECTED `steppingOff`
  pre-brake.

## §7 Registered follow-up, STILL OPEN — hazard-class floor changes as move-incompatibility

Verified open 2026-09-02: `BotNavigator.incompatibleCell` carries **no `isDamaging` check** on the
floor or body verdicts.

U4 invalidates **floor→fluid**, which is why the ice-into-**lava** scenario arms U1/U5 at all, but
"solid→different-solid stays compatible" leaves two gaps:

- a floor swapped to a **solid damaging** block (magma, campfire, cactus-adjacent shapes) stays
  "compatible": no prompt trigger, no U5, and the bot walks onto it;
- a **passable damaging** occupant appearing in a body/head cell (fire, sweet berry) passes the "must
  remain passable" test and likewise never triggers.

**The fix, and its sequencing:** extend `incompatibleCell`'s floor/body verdicts with a
`NavBlock.isDamaging` class check (the exact read `onDamagingFloor` already uses), gated on
`caps.takesDamage` so an immortal bot is bit-identical, and only in the conservative U4 direction (a
*newly* damaging cell on a previously safe step; never the reverse). **It is sequenced AFTER the
arrest servo**: once it lands, the U1 → U2 → U5 machinery arms for magma/fire exactly as for lava
today, and without a brake those triggers fire and the coast then betrays them. That ordering is the
reason the servo would ship first.

## §8 Verification sketch (if built)

Unit (`ArrestServoTest`, the `PrefixIntegrityTest` pure-static pattern with a scripted `BotSteering`
that integrates the vanilla recurrence): stop distance/ticks within the §2 table ±1 tick on
stone/packed/blue ice; monotone convergence with no deadband chatter (the §3 fixed-point cases);
medium gates write exactly forward 0 / strafe 0; quiescence ⇔ `atRest` on the same tick.

Course tile — the ice-into-lava shape, extending `ReplanCourse`'s `prefixseal` / `currentseal` /
`currentseal-on-ice` family: **`icelava`** — a ≥12-block blue-ice runway (1-wide, walled or void-flanked
so the lane is honest), bot at sprint-terminal slide mid-runway, script converts the CURRENT step's
destination floor to lava on a single epoch advance. Assert U5 fires the same tick, the bot's feet
never enter the lava cell and it takes zero damage, `atRest` within ≤12 ticks of the drop, and the
rest-gated pickup relaunches from the stopped cell onto a plan avoiding the seal. An A/B leg with the
arrest disabled documents the motivating failure (coast ~2.7 blocks → slides into the lava, sinks, and
only then rests). No JMH run needed — no planner hot path is touched.
