# SERVO INVENTORY — SteerControl.java

**Rebuilt from scratch 2026-09-01.** Verified against `core` @ `3b5083b`, `SteerControl.java`
3,206 lines (last touched by `a666fe9`, the Pillar cascade migration). Every method, constant,
line number and caller below was read out of the live file on that commit — nothing is carried
over from the previous (2026-08-19) audit, which had gone badly stale: it still listed
`groundServo` (deleted 2026-08-24), the seven-drive swim family and the five-probe hazard
family (both deleted 2026-08-26), and its `SC:` line numbers no longer resolved. **If you are
here because CLAUDE.md told you to look for a servo to reuse: the tables in §2 and §3 are the
answer, and §5 is the list of things that no longer exist so you stop hunting for them.**

Line numbers WILL drift. Re-derive with
`grep -n "^    \(public\|private\|static\) .*(" SteerControl.java` before quoting them
anywhere.

---

## §0 The one thing to know first

There is **one control law**, and almost everything routes through it:

```
anchor a                                            (per-caller)
desired = unit(a - pos) * min(cap, gainP * |a - pos|)
err     = desired - vel                             (post-drag frame, b/t)
u       = (err + vel*(1-q))/(A*q)  -  d_est/A       (the SOLVED input, pre-drag)
```

`anchoredServo` (SC:1105) builds the desired velocity; `actuate` (SC:1227) is the shared
err → input → keys tail. **`actuate` no longer uses a linear gain.** The input is solved in
closed form from the block underfoot (`dragQ` SC:1133, `inputK` SC:1142) and carries the
disturbance feed-forward (`observeDisturbance` SC:1210, `ServoMemory`). That landed
2026-08-26 in `8ca08a8`; the water law was converted the same way 2026-08-31 in `c16ccea`.

**`SERVO_GAIN = 18` is no longer the servo gain.** It survives as a live number in exactly two
places (§4), and as the definition of a now-dead constant (§6).

Axis legend used below: **P** = position-regulated, **V** = velocity-regulated,
**P→V** = position error → capped velocity setpoint → thrust (the cascade), **—** = not
regulated by that servo.

---

## §1 Shared machinery

| Member | SC: | What it is |
|---|---|---|
| `computeGeom(b, p[, cteGain])` | 206 / 216 | Segment projection. `along` clamped to `[0,len]`; `cte` = perpendicular distance; pursuit point `q` = foot point advanced `LOOKAHEAD(1.5)/(1 + cteGain*cte)`. `cteGain` 0 on ground, `SWIM_CTE_GAIN(6.0)` in water. Degenerate segment (`len < EPS`): `q = target`, `cte` = distance to the column. **The lane-gate 4-arg overload is GONE** (deleted with the hazard family). |
| `anchoredServo(...)` | 1105 | The cascade's front half — anchor → capped desired velocity → hands off to `actuate`. Callers pass `(anchor, cap, gainP, faceX, faceZ)`. |
| `actuate(...)` | 1227 | The shared tail: §4 tag stamp (unconditional, before any early-out) → deadband → **closed-form input solve** → disturbance feed-forward → semantic yaw with the `abs(u) > 1` escape → signed forward + strafe, saturated as a VECTOR. |
| `dragQ(b)` | 1133 | `q = slipperiness(feet-1) * 0.91`, clamped to `(0,1)`. |
| `inputK(b, q)` | 1142 | `k = 1/(A*q)` with `A = GROUND_INPUT_SPEED * (0.21600002/friction^3) * 0.98`. **Sprint accel assumed** (no sprint seam); walking under-commands 23%, which converges. |
| `mediumDragQ(b)` | 405 | ONE definition of "the drag that applies right now": fluid → `swimDrag(prone)`, airborne → 0.91, grounded → `dragQ`. Read by `columnHold` and `columnSettled` so a hold and its gate can never disagree. |
| `groundArriveGain(b, p)` | 1575 | `(1-q)/q` from `max(friction_here, friction_there) * 0.91` — the per-tick ARRIVE gain. Replaced the stone-only `ARRIVE_GAIN_GROUND` constant for every caller except `parkourRunupAlign`. |
| `swimDrag / swimTerminal / swimArriveGain` | 1682 / 1696 / 1710 | Water's `q` (0.9 sprint, 0.8 upright), terminal `A*q/(1-q)` (0.180 / 0.080), gain `(1-q)/q` (0.1111 / 0.2500). |
| `proneVerticalTerminal / proneLookYFor` | 1723 / 1736 | Prone pitch ↔ vertical speed, closed form both ways (pitch commands a vertical VELOCITY, not an accel). |
| `predictAlongTouchdown(...)` | 2363 | Ballistic arc predictor, ≤30 ticks, allocation-free. Used by `parkourAirborne` + `parkourLaunchShort`. |
| `observeDisturbance / ServoMemory` | 1210 / `ServoMemory.java` | Integrating disturbance observer. `r = (vel - lastDesired)/q = d - d_est`; `d_est <- clamp(0.98*d_est + 0.35*r, +/-0.08)`. Armed only when last tick was deliverable: not saturated, not quiescent, no horizontal collision. `BotSteering.servoMemory()` defaults to `null` → observer disabled, so a test double is not silently opted in. |
| `tag / tagAlso` | 2934 / 2943 | `lastDrive` diagnostic. `tagAlso` APPENDS (for arms that run after the drive and write one input, e.g. `climbableDipRecover`). |

---

## §2 Servos on the cascade (the reuse list)

These all run `anchoredServo` → `actuate`, or `actuate` directly. **Look here first when you
think you need a new servo — the answer is usually one of these with a different anchor.**

| Servo | SC: | Mode / anchor | cap / gainP | Medium | Along | Cross | Callers |
|---|---|---|---|---|---|---|---|
| `arriveOnStep` *(private)* | 1522 | ARRIVE at the step's target centre `(p.tx, p.tz)`, semantic yaw down the step | `SERVO_GROUND_CRUISE 0.35` / `groundArriveGain` | ground | P→V | P→V | **every grounded locomotion tick** — all three `drive()` land branches (gate-armed, terminal, ordinary) |
| `arriveGrounded` | 1518 | public alias for `arriveOnStep` | same | ground | P→V | P→V | `Parkour` + `DiagonalParkour` land phases (grounded ticks; airborne keeps the ballistic servo) |
| `restHold` | 1351 | HOLD at the completed plan's FINAL waypoint centre | `SERVO_CROSS_CAP 0.13` / `SERVO_CROSS_GAIN 0.75` | ground | P→V | P→V | `AllyBotEntity:837` (STAY settle), `BotNavigator:497` |
| `stationKeep` | 750 | HOLD on the bot's **OWN** column (`floor(x)+.5, floor(z)+.5`) — never the target, the (58,133,189) rule | 0.13 / 0.75 | any (vertical branches per medium) | P→V | P→V | `PhaseRunner` unmet-need hold (stop-and-fix before mining/placing) |
| `stepOffGate` | 1392 | predicate + HOLD at the **TAKEOFF** cell centre | 0.13 / 0.75 | ground | P→V | P→V | `MovePlan.Phase.carryUncontained` |
| `columnHold` | 440 | HOLD on a caller-supplied column; **dispatches on medium** → fluid: `waterAnchoredDrive`, else `anchoredServo` | 0.13 / 0.75 (ground) | ground **or** fluid | P→V | P→V | `Pillar` steer + all four phases |
| `waterAnchoredDrive` | 2046 | station-keep on a column with water's own `A`/`q`; no cap needed (dist < 1.5 bl); facing carries the whole direction, no strafe | — / `swimArriveGain` | water / lava | P→V | P→V | `ExitWater:165` (the rise), `columnHold`'s fluid branch |
| `swimArrive` *(private)* | 1774 | ARRIVE on the waypoint. **Direction from the cte-shrunken pursuit point, SPEED from the arrive ramp** — that split is the design. Carry-through: a colinear next leg bottoms the ramp out at `cap` instead of 0 | `swimTerminal` / `swimArriveGain` | water / lava | P→V | P (pursuit) → V | via the two public wrappers below |
| ↳ `swimServo` | 2097 | prone wrapper (`declaredProne=true`); pitch owns vertical | " | water | " | " | `SprintSwim`, `DiagonalSprintSwim` |
| ↳ `uprightSwimServo` | 2108 | upright wrapper; delegates vertical to `holdDepthAt` | " | water | " | " | `Swim`, `Surface`, `StartSprintSwim`, `EndSprintSwim`, and `drive()`'s in-water branch |
| `parkourRunupAlign` | 2429 | the per-axis composition: along ARRIVE at the landing centre + cross HOLD on the jump-axis centreline, through `actuate` | 0.35 / `ARRIVE_GAIN_GROUND` along; 0.13 / 0.75 cross | ground | P→V | P→V | `DiagonalParkour:591` (the 1-tick takeoff) |
| `parkourCrossCancel` | 2481 | cross HOLD on the takeoff centreline, **along desired = 0** so the whole key budget goes to the correction | 0.13 / 0.75 | ground | V (setpoint 0, gated) | P→V | `Parkour` + `DiagonalParkour` ALIGN phase |

**Pose truth (still live, 2026-08-29):** `swimArrive` takes the caller's `declaredProne` but
steers on `declaredProne || b.prone()`. The caller constant states what the MOVE believes; the
two disagree for the length of any pose transition, and `StartSprintSwim` *is* that transition.
Both pose-gated behaviours are load-bearing — **pitch** (`faceTowards` is the only pitch write
on the path, and in the prone pose vanilla steers the whole vertical axis off the look) and
**client legality** (the `SERVO_FORWARD_MIN` floor).

---

## §3 Everything else that writes inputs

| Servo | SC: | Law | Medium | Boundary-safe | Callers |
|---|---|---|---|---|---|
| `drive` | 3109 | **the medium dispatcher**, not a law. Order: climbable-collided release → `holdClimbableStance(translating=true)` → in-water `uprightSwimServo` → `stepGateArmed` / `terminalArrive` / servo → `arriveOnStep`; `legacy` → `steerTowards` | — | n/a | `Movement.steer` default, `Traverse` (x2), `Diagonal`, `Descend` (x2), `DiagonalDescend` |
| `arriveOnTarget` | 554 | **projected-stop**: servo on `target - (pos + coast*vel)`, `coast = grounded ? 1.20 : 10.11`. Heading PINNED to the segment (braking = signed reverse), cross by strafe, deadband 0.15 **on the projection**. Climbable → falls through to `recenterOn` (vine-bounce ruling) | air / ground | **YES** | `Fall` (x3), `Descend` (x2), `DiagonalDescend` |
| `climbArrive` | 588 | `arriveOnTarget`'s law WITHOUT the climbable short-circuit (owner 2026-08-30, the `(431,66,606)` wedge / VineBridgeCourse `grab`). HORIZONTAL ONLY by contract — `holdClimbableStance` + Climb's dy regimes own Y | air / climbable | **YES** | `Climb:686` |
| `arriveProjected` *(private)* | 592 | the shared body of the two above | — | — | — |
| `parkourAirborne` | 2203 / 2218 | predictive: integrate the arc, compare touchdown to an aim point in the landing cell. **HARD INVARIANT: never brake if the full-reverse prediction lands short of `cnSafe = C - 0.5 + margin`.** Cross = P→V (0.75 / 0.13). Reads the landing's REAL top face via `surfaceTopYToward`, not a blanket +1.0 | air | **YES** (the correct braking pattern) | `Parkour` (x2), `DiagonalParkour` (x2), `WalkOff` |
| `steerViaGate` / `pastGate` | 2622 / 2661 | aim the gate until `along >= gate - 0.05`, then the target. Desired vel = dir x cruise. **Deliberate omissions: no cross line-return, no arrival ease** — pass-through by contract; a STOP consumer hands off | ground | pass-through by contract | `DiagonalParkour` runup |
| `steerTowards` | 249 | **legacy open-loop**: face the pursuit point, `setForward(1.0)`. No velocity term; convicted on ice | ground | **NO** | `Ascend` (x2), `DiagonalAscend`, `Parkour` (x2), `WalkOff`, and `drive`'s `-Dorebit.ground.drive=legacy` leg |
| `recenterOn` / `recenterOnTarget` | 383 / 307 | **legacy position-only P**: `d > deadband` → face it, `setForward(min(1,d))`; else EXACT zero (the vine-bounce guarantee). Documented conviction: standing overshoot, and the deadband zeroes output exactly where a walk-off carries max momentum | any | **NO** | `Ascend` (build hold), `MineDown`, `RideBubbleColumn` (settle), `Parkour` (hot-entry), `DiagonalParkour`, `PhaseRunner`, `settleIntoBand`, plus the degenerate fall-throughs in `steerTowards` / `arriveProjected` / `arriveOnTarget` |
| `recenterClearOf` | 374 | `recenterOnTarget` for a cell with PARTIAL collision: anchor = the free span's midpoint, tolerance = `halfSpan - BODY_RADIUS`, both from `BotSteering.clearSpan`. Inert (byte-identical to `recenterOnTarget`) wherever the span is the whole cell | any | inherits `recenterOn` | `Climb:674` (sink-in) |
| `holdDepth` / `holdDepthAt` | 2733 / 2752 | vertical bang-bang, target = the band **TOP** `ty + SWIM_RIDE(0.2) - bias`; quiet in `[depth - 0.2, depth]`, sink above `depth`, jump below. **Decided on the PROJECTED RESTING HEIGHT** `y + velY*(0.8/0.2)`, not `y` | water / lava | **YES** | `Fall:1041`; `stationKeep`'s fluid branch; `swimArrive`'s upright branch |
| `holdClimbableStance` | 2882 / 2958 | vertical P bang-bang on `[floorY, floorY+SETTLE_BAND]` with one-tick velocity feed-forward on the descend edge. Intent from the SEGMENT (`p.ty()-p.sy()`), not the live error. `translating` relaxes the sneak edge-guard; `seatedFloorBelow()` releases unconditionally | climbables | **YES** | `Climb`, `Descend` (x2), `DiagonalDescend`, `Fall`, and `drive` |
| `settleIntoBand` | 898 | the implicit settle: `recenterOn` own column + climbable vertical (below band → JUMP; in band or one tick from leaving → sneak) | climbables | **YES** | `PhaseRunner` |
| `holdUntilOverTargetColumn` | 926 | sneak-only hold; engaged iff `onClimbable && !grounded && !standableBelow && offset > 0.15` | climbables | n/a | `Descend`, `Diagonal`, `DiagonalDescend`, `Fall` |
| `clingHold` | 998 | the PLANLESS/HELD cling — sneak arrest for a bot whose feet are in a climbable with no plan. Purely VERTICAL (the zero-horizontal-input ruling) | climbables | **YES** | `BotNavigator`, `Fall` |
| `climbableDipRecover` | 988 | jump-only arm for a Traverse walking the TOP of a climbable; `tagAlso`, so it does not clobber the drive's tag. **Call AFTER the phase drive** | climbables | n/a | `Traverse` (x2), `Diagonal` |

### Predicates and gates (no inputs written)

| Member | SC: | What it answers | Callers |
|---|---|---|---|
| `columnSettled` | 467 | **the projected-resting-state gate**: `abs(offset) + abs(speed) * (q/(1-q)) <= COLUMN_DEADBAND`, `q` from `mediumDragQ`. Replaced Pillar's `atRest() && centred` gate, whose fluid exemptions made it `true` unconditionally | `Pillar:318` |
| `parkourCrossSettled` | 2505 | the same shape on the jump frame's cross axis: `abs(crossErr) + abs(crossVel) * coast < COLUMN_DEADBAND`. **NOT an instantaneous velocity test** — that was the `(278,113,352)` wedge | `Parkour`, `DiagonalParkour` |
| `holdWithinKeyBudget` | 1175 | "can the keys cancel the velocity I have?" — `u = -v*q*k`, pass iff `abs(u) <= 1`. The servo's OWN number, so it cannot drift out of agreement. VELOCITY only, never the position pull | `PhaseRunner:307` (the mining gate) |
| `inRestingPose` | 854 | one definition of "standing where the plan assumes": `(settled || climbableBelow) && (grounded || fluid || inside the [footY, footY+0.20] band)` | `PhaseRunner:176` |
| `parkourLaunchShort` | 2554 | does a non-sprint jump from the current momentum reach the landing's near edge? Short ⇒ caller injects sprint | `DiagonalParkour` |
| `pastGate` | 2661 | along-track projection >= gate - `GATE_PASS_DEADBAND(0.05)` | `DiagonalParkour` |
| `crossTrack` | 3202 | cross-track distance to the current segment. **No production caller** — tests only (`SteerControlTest`). See §5 |

### Per-tick flags (set and cleared tightly around the drive)

| Flag | SC: | Set by | Effect |
|---|---|---|---|
| `stepGateArmed` | 1438 | `PhaseRunner` around the phase drive | `drive`'s land branch anchors on the CURRENT step's target so the gate and the drive police ONE lane (the (259,78,448) two-tick limit cycle) |
| `terminalArrive` | 1459 | `BotNavigator` around step execution (`:2530`, cleared `:2533` / `:2580`) | terminal move of a seam-truncated plan, or the delivery tail → `arriveOnStep`. `stepGateArmed` keeps precedence |

---

## §4 UNCONVERTED — the actionable backlog

Two servos still use the retired actuation, `face(err); setForward(min(1, SERVO_GAIN * abs(err)))`.
Both run **in air**, where the accel is not the ground value either, so they carry the same
frame error the ground family shed on 2026-08-26 and the water family on 2026-08-31.

| Servo | SC: (the line) | What is wrong with it | Status |
|---|---|---|---|
| **`parkourAirborne`** | **2348** | Faces the raw velocity error and applies the stone-walk gain 18 to it. `SERVO_GAIN ~ 1/(A*q)` on stone at walk accel; airborne `A` is 0.026 sprint / 0.02 walk and `q` is 0.91, so the honest figure is `1/(A*q) ~ 42 / 55`. It also omits the `v*(1-q)` frame term. Its POSITION half (the touchdown predictor + the `cnSafe` floor) is correct and must survive verbatim | **UNCONVERTED.** Flagged as explicit follow-up in `c16ccea`: *"parkourAirborne's align still uses SERVO_GAIN in AIR... same bug class, different family; parkour is green, so it wants its own review rather than a drive-by."* Green under ParkourCourse / IceParkourCourse |
| **`steerViaGate`** | **2647** | Same actuation, same two faults. Its desired velocity is `dir * SERVO_GROUND_CRUISE(0.35)` — an **unreachable** cap, which is precisely the defect that made the swim family's facing collapse onto the raw pursuit direction (*"an unreachable cap does not merely saturate the throttle — it rotates the facing away from the correction"*) | **UNCONVERTED.** Pass-through by contract, one caller (`DiagonalParkour`'s runup). Green under ParkourCourse |

Anything else that still writes inputs without the cascade is in §3 and is there **by ruling**,
not by omission: `recenterOn`'s exact-zero deadband is the vine-bounce guarantee, `steerTowards`
is the `-Dorebit.ground.drive=legacy` A/B leg plus the momentum-critical direct callers, and the
vertical bang-bangs are bang-bangs because the actuators genuinely are discrete +/-0.04 impulses.

---

## §5 What no longer exists (stop looking for it)

The previous inventory listed all of these as live. They are **deleted from the file**; if a
design doc or memory mentions one, the doc is stale.

| Gone | When | Replaced by |
|---|---|---|
| `groundServo` (safe + hazard branches) | 2026-08-24 (`f215443`) | `arriveOnStep`. It faced the raw velocity error with no position term, so near a segment end its facing flipped 180 degrees per tick at saturated throttle — the slowstep limit cycle |
| `swimTowards`, `swimPitched`, `swimPitchedCentered`, `swimPitchedBraked`, `swimPitchedDirectional`, the old `swimServo` body, `uprightSwimServo`'s two branches, `swimTowardsDirectional` | 2026-08-26 (`aad348f`) | ONE law: `swimArrive`. All seven reduced to "hold full forward, face something", because `SERVO_CRUISE = 0.35` was unreachable against a 0.18 sprint terminal |
| The hazard family: `overshootHazard`, `flankHazard`, `hazardColumn`, `groundVoidColumn`, `travelFrame`, `blendLeavesLane` | ground 2026-08-20/24, swim 2026-08-26 | `groundArriveGain` (ground) and the plan's own next-leg colinearity test (the swim corner brake). They asked what was in a CELL — a question the follower has no business re-litigating after the planner priced it |
| Ramp/blend constants: `SERVO_CRUISE`, `SERVO_HAZARD_RAMP`, `SERVO_TURN_FLOOR`, `SERVO_CTE_HALT`, `SERVO_ALONG_HALT_FLOOR`, `TURN_BRAKE_STOP`, `TURN_BRAKE_RAMP`, `TURN_CRAWL_THROTTLE`, `TURN_ARRIVE_OFFSET`, `HAZARD_LOOKAHEAD`, `FLANK_DRIFT`, `LANE_ADMIT`, `CORNER_BLEND_DIST`, `CORNER_BLEND_MAX`, `CORNER_RACING_BIAS` | with the above | Emergent braking from the cascade's derived `gainP` |
| `computeGeom`'s lane-gate (4-arg) overload | 2026-08-26 | — |
| `settleOnOwnColumn` | orphan, deleted | `stationKeep` |
| The `SteerView` overload of `steerViaGate` | 2026-08-20 | the explicit 6-arg form (the segment frame must not be inherited silently) |

**Live orphan:** `crossTrack` (SC:3202) has no production caller — only `SteerControlTest`. It
is cheap and harmless; noted so nobody assumes the follower is watching cross-track drift
somewhere.

---

## §6 Constants — live values

| Constant | SC: | Value | Note |
|---|---|---|---|
| `LOOKAHEAD` | 35 | 1.5 | the one pursuit knob |
| `SWIM_CTE_GAIN` | 54 | 6.0 | kept through the 2026-08-26 rewrite ON PURPOSE — a position-anchored law CAN still cut a corner (the `mazeportal` conviction) |
| `GROUND_INPUT_SPEED` | 59 | `0.1 * 1.3` | sprint speed; the assumed value in `inputK` |
| `VANILLA_ACCEL_NUMERATOR` | 61 | 0.21600002 | `speed * (0.216/friction^3)` |
| `VANILLA_INPUT_SCALE` | 63 | 0.98 | `moveRelative`'s input scale |
| `EPS` | 66 | 1e-4 | |
| `STRAIGHT_DOT` | 68 | 0.9 | ~25 degrees, the "in line" test |
| `WATER_RISE_DEADBAND` | 73 | 0.2 | **one-sided since 2026-08-30**: the band is `[depth-0.2, depth]` |
| `SWIM_RIDE` | 99 | 0.2 | the band TOP, not its centre |
| `SUBMERGE_BIAS` | 124 | 0.0 | identity; kept as a seam |
| `SERVO_GAIN` | 142 | 18.0 | **NOT the servo gain any more** — live only at SC:2348 and SC:2647 (§4) |
| `SERVO_DEADBAND` | 145 | 0.02 | = `BotSteering.REST_HSPEED`. A "stop pushing" threshold, NEVER a "we are done" threshold |
| `SERVO_FORWARD_MIN` | 155 | 0.08 | prone client-pose legality |
| `SERVO_GROUND_CRUISE` | 165 | 0.35 | ARRIVE cap on ground |
| `SERVO_CROSS_GAIN` / `SERVO_CROSS_CAP` | 175 / 176 | 0.75 / 0.13 | the proven ground HOLD pair |
| `COLUMN_DEADBAND` | 273 | 0.15 | under the 0.2 geometric bound for a 0.6-wide box in a 1.0 cell |
| `RISE_EPS` | 283 | 0.05 | stance intent dead-zone |
| `SETTLE_BAND` | 297 | 0.20 | `[X.00, X.20]`, from the 1.8 height |
| `AIR_COAST` / `GROUND_COAST` | 486 / 487 | 10.111 / 1.2026 | `q/(1-q)` for 0.91 / 0.546 |
| `FACE_ERR_THRESHOLD` | 1034 | 1/18 ~ 0.0556 | **DEAD — no executable reader** (§7) |
| `VANILLA_HORIZONTAL_DRAG` | 1043 | 0.91 | |
| `ARRIVE_GAIN_GROUND` | 1059 | 0.8315 | stone-only; **`parkourRunupAlign` is now its ONLY reader** (deliberate — its cap must saturate; the derived ice gain 0.121 would move the crossover to 2.89 blocks and roughly halve the launch speed) |
| `OBSERVER_GAIN / LEAK / MAX / JUMP_SQ` | 1189-1199 | 0.35 / 0.98 / 0.08 / 4.0 | error pole `LEAK - GAIN = 0.63`; the clamp is deliberately NOT tuned to water's 0.014 |
| `WATER_DRAG_SPRINT / UPRIGHT / VERTICAL` | 1645-1650 | 0.9 / 0.8 / 0.8 | sprint-swim drag is numerically identical to blue ice |
| `WATER_ACCEL` | 1654 | 0.02 | no depth strider |
| `PRONE_PITCH_RATE_SHALLOW / STEEP / STEEP_AT` | 1658-1662 | 0.06 / 0.085 / -0.2 | |
| `PRONE_LOOK_Y_MAX` | 1677 | 0.9848 | sin 80 degrees |
| `PARKOUR_A_SPRINT / A_WALK` | 2123 / 2124 | 0.026 / 0.02 | air accel |
| `PARKOUR_H_DRAG / V_DRAG / GRAVITY / INPUT` | 2127-2130 | 0.91 / 0.98 / 0.08 / 0.98 | the verified recurrence |
| `PARKOUR_PREDICT_MAXT` | 2135 | 30 | latent cap |
| `PARKOUR_CELL_MARGIN` | 2140 | 0.3 | = `BotSteering.BODY_RADIUS` |
| `PARKOUR_PREDICT_DEAD` | 2143 | 0.15 | |
| `PARKOUR_CRUISE` | 2146 | 0.35 | |
| `PARKOUR_ICE_SLIP` | 2150 | 0.98 | |
| `PARKOUR_CARRY_AHEAD` | 2154 | 0.2 | |
| `PARKOUR_ICE_FALL_MARGIN` | 2160 | 0.15 | |
| `PARKOUR_JUMP_VY` | 2378 | 0.42 | |
| `GATE_PASS_DEADBAND` | 2574 | 0.05 | |
| `GROUND_DRIVE` | 136 | `-Dorebit.ground.drive` | `"servo"` (default) vs `"legacy"` |

---

## §7 Consolidated flags (what is still open)

1. **Two unconverted air servos** — §4. `parkourAirborne` (SC:2348) and `steerViaGate`
   (SC:2647). Both green under their harnesses; both want a reviewed conversion, not a
   drive-by. `parkourAirborne`'s `cnSafe` never-brake-into-the-gap invariant is
   NON-NEGOTIABLE and must survive any re-expression verbatim.
2. **`FACE_ERR_THRESHOLD` is dead code** (SC:1034). Grepped 2026-09-01 across `src/`,
   `internal_docs/` and `docs/`: the only executable reference is its own declaration.
   Everything else is Javadoc (SC:1090, SC:1127), comments (SC:1303, SC:2411, SC:2518), one
   test comment (`RestHoldTest.java:104`) and design-doc prose.
   `actuate` replaced it with the exact condition `umag > 1.0`. **Removing a field is a code
   change and needs the owner** — flagged, not deleted.
3. **The sprint assumption** (SC:1256-1260, and `inputK`). `BotSteering` has no sprint getter,
   so the SPRINT accel is assumed. Walking then under-commands by 23%
   (`achieved = 0.77 * required`), which converges geometrically; assuming walk while
   sprinting would OVER-command, which oscillates. A sprint seam would make the solve exact.
4. **The coast identity is under owner review** (raised 2026-09-01, escalated — **do not act**).
   `SteerControl` currently spells the zero-input drift sum TWO different ways, for the same
   physical quantity, in the same file:
   - `q/(1-q)` — `AIR_COAST`/`GROUND_COAST` (SC:486-487), `columnSettled` (SC:473),
     `parkourCrossSettled` (SC:2545), `holdDepthAt` (SC:2795), and by reciprocal every ARRIVE
     gain (`groundArriveGain` SC:1582, `swimArriveGain` SC:1712).
   - `1/(1-q)` — `stepOffGate` (SC:1405: `vCross / (1.0 - f)`), whose own Javadoc (SC:1366-1368)
     derives it explicitly: *"displacement uses `v_t` before the multiply — the
     `predictAlongTouchdown` recurrence — so the sum is `v/(1-f)`: x2.2 on stone at slip 0.6."*

   `predictAlongTouchdown` (SC:2367, `s += v;` — *"move happens BEFORE the drag multiply"*) and
   `NOTES-movement-physics.md:39` (*"Position advances by the post-acceleration, pre-drag
   velocity"*) both support the `1/(1-q)` reading. The two live numbers for stone are 2.20 and
   1.20 — they differ by exactly one term, i.e. by the current tick's own displacement. If the
   `q/(1-q)` spelling is wrong, it scales every ARRIVE `gainP` and every projected-stop gate.
   **Owner ruling pending; nothing here has been changed.**
5. **Untagged servos: no longer a class.** The tag rule ("a method that writes any steering
   input writes a tag in the same call") is now satisfied structurally, because every cascade
   servo tags inside `actuate` before any early-out, and the vertical/climbable holds tag at
   entry. The two §4 legacy servos are the exception: `parkourAirborne` and `steerViaGate`
   write inputs and stamp NOTHING, so the exec log's `src` is STALE for every tick they own.
   That is a second, independent reason to convert them.

---

## §8 Where the rest of the story lives

- `internal_docs/DESIGN-servo-normalization.md` — the ratified law (§2.1), the actuation layer
  (§2.2), and the gates-are-not-control-laws corollary (§8). Read its 2026-09-01 CORRECTION
  blocks: parts of §2.1, §2.3 and §8.2 were overtaken by the code.
- `internal_docs/NOTES-movement-physics.md` §1 — the vanilla constants every gain derives from.
- `docs/servos.md` — the public-facing explainer (the cascade, the drag identity, the
  disturbance observer, the gate rule), written 2026-09-01 from this same read.
- `CLAUDE.md`'s SERVOS banner — the distilled hard rule. **It is the entry point that sends
  people here, so if this file goes stale again the banner is actively harmful.**
