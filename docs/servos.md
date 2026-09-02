# Servos

The [pathfinder](./pathfinding.md) produces a list of cells and [movements](./movements.md).
Something still has to make a body arrive at those cells. That something is the **servo
layer** — a handful of per-tick control laws in `SteerControl` that convert *"where the bot
should be"* into the keys a player would press.

It is the smallest part of the navigation stack and, by a wide margin, the part that has
been rewritten the most times. This page is the record of what it does and why, including
the mistakes — because roughly fifteen separate defects in this project have turned out to
have exactly one root cause, and it is worth understanding once rather than rediscovering
it in every family of movements.

## Why a servo at all

The bot has no velocity setter. It is a real `ServerPlayer` running the real vanilla player
tick, and everything it does it does by pressing forward, strafe, jump and sneak — exactly
the inputs a human sends. Vanilla then integrates: friction, buoyancy, step assist,
slipperiness, the involuntary climb, all of it happens *to* the bot rather than being
scripted by it.

That is a deliberate design choice, not an accident of the API. Driving by input means
medium-specific behaviour falls out of vanilla for free: holding jump makes the bot hop on
land and swim upward in water, one mechanism for both. Teleporting momentum instead would
mean re-implementing every one of those behaviours, per version, forever.

The price is that **every controller here is a closed loop over a plant it does not
command directly.** You ask for a velocity; you get to press a key; vanilla decides what
that key was worth this tick, on this block, in this fluid, at this speed. Getting from
"the plan says stand at $(x, z)$" to "press W at 0.84" is the whole problem.

## The two failure modes

Before the law, the two ways of getting it wrong — because almost every servo bug in this
project has been one of them, and they are not symmetrical opposites so much as two
different ways to write a controller that is blind to half its own state.

### Position-only

A pure P-controller: look at how far you are from where you want to be, press forward
proportionally. In this codebase that is `recenterOn`, which is literally

```
if (distance > deadband) { face the target; setForward(min(1, distance)); }
else                     { setForward(0); }
```

It is blind three ways.

**It settles at a standing offset under any constant push.** Its output shrinks as it
closes; a current does not. Where the two curves cross is a stable attractor short of the
target, and the bot sits there indefinitely. Convicted on the flagship at `(481,41,585)`:
a flooded `Pillar` sat 0.371 off-centre in $x$ while the servo commanded exactly
$\min(1, \sqrt{0.371^2 + 0.200^2}) = 0.42$ — the observed throttle, to the digit — for
**1,056 consecutive ticks**. Off-centre, the bot's 0.6-wide box overlapped the neighbouring
column, whose stone sat exactly at head height ($41.200 + 1.8 = 43.000$), so every jump
impulse was eaten by a ceiling collision and the pillar could never rise.

**Its dead-band goes silent exactly where the momentum is largest.** Convicted on a `Fall`
into `(82,115,218)`: the bot left the lip 0.063 past the target centre carrying
$-0.105$ b/t, and the servo — inside its dead-band — commanded `0.00` while the carry was
at its peak, then ramped $0.23 \to 0.35 \to 0.42$ as the error *grew*, reproducing
$\min(1, d)$ to the digit, and settled 0.45 past centre.

**Rotation is its only lever,** because it faces its position error and presses forward.
Arriving with cross-axis momentum it chases its own overshoot: a measured hold produced a
smooth ~200° facing sweep (yaw 174 → 126) with throttle ramping 0.16 → 0.48, both exactly
as the law predicts.

### Velocity-only

The mirror image: drive the *velocity* to a setpoint, with no position term at all. It
cannot see where it is, so it walks away from the place it was supposed to be holding.

Convicted twice, on two different axes, in two different families.

- **The rear-lip walk-out at `(419,66,596)`.** The step-off gate's arrest law had an along-axis
  setpoint of identically zero and no position term, so forward carry became along-error
  $-v_{\text{along}}$ → a full-key **reverse**. Standing near the rear lip of the cell it was
  supposed to be holding, one reverse tick walked the bot out of it, the gate self-disengaged,
  and the move's validity envelope fired.
- **The 180°-per-tick limit cycle.** Near a target the scheduled speed drops *below* the
  residual velocity, so the sign of $(\text{desired} - \text{actual})$ flips every tick. The
  old ground servo faced that error, so the bot spun 180° per tick at full throttle and sat in
  a $\pm 0.0346$ oscillation 0.45 short of a target it was driving at `fwd=1.00`. It never
  descended the last 1/16 of a block onto a slab, so the step could never complete.

Notice that the second one is not a slow-block quirk. It is *how that servo always arrived* —
a full-height destination merely hides it, because the foot cell flips on the centre crossing
and the step completes while the servo is still parked short.

## The cascade

The fix for both is the same law, and it is one law: **position error sets a desired
velocity; the velocity error sets the thrust.** Both terms are always present. Neither
half is allowed to run alone.

$$
\begin{aligned}
\mathbf{e}_p &= \mathbf{a} - \mathbf{p} && \text{position error to the anchor}\\[2pt]
\mathbf{v}_d &= \hat{\mathbf{e}}_p \cdot \min(\text{cap},\; g_P\,\lVert \mathbf{e}_p \rVert) && \text{desired velocity}\\[2pt]
\mathbf{e}_v &= \mathbf{v}_d - \mathbf{v} && \text{velocity error}\\[2pt]
u &= f(\mathbf{e}_v,\, \mathbf{v},\, \text{medium}) && \text{the input, solved — see below}
\end{aligned}
$$

It is stateless, allocation-free, and per-tick. Everything interesting about a given servo
is in **two numbers and a point**: the anchor $\mathbf{a}$, the speed cap, and the position
gain $g_P$. Three modes fall out of those alone:

| Mode | Anchor | Cap | What it does |
|---|---|---|---|
| **PASS-THROUGH** | a moving pursuit point on the planned line | an unreachable cruise ceiling | the cap saturates, $g_P$ never engages, the bot travels |
| **ARRIVE** | a fixed point (a waypoint centre, a landing column) | the medium's terminal speed | braking is *emergent* — as $\mathbf{p} \to \mathbf{a}$, $\mathbf{v}_d \to 0$ |
| **HOLD** | a fixed point, with a small **achievable** cap | e.g. 0.13 b/t on ground | station-keeping: at the anchor it actively brakes external push |

Two properties are worth naming because they are what the old laws lacked.

**Braking needs no brake.** There is no ramp constant, no deceleration schedule, no
"approaching target" branch. Past the anchor, $\hat{\mathbf{e}}_p$ simply reverses, and the
overshoot is answered by position-anchored reverse thrust. Every hazard speed-ramp constant
this project used to carry — seven of them — was deleted when this landed, because the
behaviour they were hand-scheduling now falls out of the geometry.

**A position-anchored law cannot walk away from its anchor.** That is the structural
guarantee, and it is why the `(419,66,596)` walk-out became geometrically impossible rather
than merely unlikely: from inside the from-cell the desired velocity always points *back
into* it, with magnitude at most the HOLD cap.

### The gain is physics, not a tuning knob

Here is the piece of math the whole design rests on, and the reason the gains were never
tuned.

Vanilla applies a multiplicative drag $q$ to horizontal velocity every tick. On the ground
that is $q = \text{blockFriction} \times 0.91$; in the air it is $0.91$; in water it is
$0.9$ while sprint-swimming and $0.8$ otherwise. So with the keys released, each tick's
displacement is $q$ times the last one. The total remaining travel — the **coast** — is a
geometric series:

$$
\text{coast} \;=\; q + q^2 + q^3 + \cdots \;=\; \frac{q}{1-q}
$$

That single number is startlingly large in some media and startlingly small in others:

| Medium | friction | $q$ | coast (blocks per b/t) | $g_P = \frac{1-q}{q}$ |
|---|---|---|---|---|
| stone / dirt | 0.600 | 0.546 | **1.20** | 0.831 |
| slime | 0.800 | 0.728 | 2.68 | 0.374 |
| blue ice | 0.989 | 0.900 | **9.00** | 0.111 |
| air | — | 0.910 | **10.11** | 0.099 |
| water, upright | — | 0.800 | 4.00 | 0.250 |
| water, sprint-swimming | — | 0.900 | **9.00** | 0.111 |

Now ask the design question: *at distance $d$ from the anchor, what speed should I want?*
Answer: exactly the speed from which a pure-drag coast stops **on** the anchor. That is
$s \cdot \text{coast} = d$, so

$$
s \;=\; \frac{d}{\text{coast}} \;=\; \frac{1-q}{q}\, d
\qquad\Longrightarrow\qquad
\boxed{\;g_P = \frac{1-q}{q}\;}
$$

Which is to say: the cascade's schedule $\min(\text{cap},\, g_P d)$ is not an easing curve
someone liked the shape of. It is the statement *"go as fast as I can while still being
able to stop here by doing nothing"* — full speed until $\text{cap}/g_P$ blocks out, then
an ease that is exactly the physics.

Every consequence of the table above falls out of that one substitution. A bot walking off a
lip goes from $q = 0.546$ to $q = 0.91$ in one tick: a harmless $0.105 \times 1.20 = 0.13$
block coast becomes a $1.06$ block coast the instant its feet are unsupported — an ~8×
step, which is the entire reason walk-offs overshoot. A sprint-swimming bot is driving on a
surface as slippery as blue ice. And the gain is read from the block under the feet *per
tick*, not baked in: for a while it was hard-coded to stone's 0.831, which was right for
exactly one surface.

## Actuation: the head points where you are going

Knowing the desired velocity is half the job. The other half is deciding which keys express
it — and here the rule is that **yaw is semantic**.

The head faces the step's target, or the direction of travel. It does *not* face the error
vector, because that produces a bot that pirouettes off every ledge to shave a centimetre.
Instead the error is resolved in the facing frame and both channels are driven:

$$
\texttt{setForward} = \mathbf{u}\cdot\hat{\mathbf{h}},
\qquad
\texttt{setStrafe} = \mathbf{u}\times\hat{\mathbf{h}}
$$

Forward is **signed** — a backpedal is legal, and braking is a moon-walk rather than a spin.
The pair is saturated **as a vector**, never per-component, because clamping the two
independently would tilt the commanded direction exactly when the correction matters most.

There is one escape hatch. When the required input exceeds full throttle, no decomposition
can deliver it, and sprint authority exists only *forward* (vanilla requires forward input
to sprint at all). So the servo yaws onto the correction precisely when $\lvert u \rvert > 1$.
That condition used to be a hand-set threshold standing in for the same idea; it is now
exact, which was a free consequence of the next section.

Cross-axis error was very nearly not corrected at all. The first cut of the projected-arrival
servo dropped it, reasoning that a cardinal step's lateral drift is negligible — measured at
$\lvert v_x \rvert \approx 0.0003$ per tick. That was re-measured and refuted: it is
negligible per *tick* and decisive per *move*, because with a pinned heading nothing bleeds
it. $0.026$ b/t of carry, decaying only by air drag across a 3-block drop, integrated into
$+0.344$ blocks of displacement, and the landing miss went from 0.001 to 0.199.

## Solving the input instead of guessing at it

For a long time the last step of the cascade was a fixed linear gain:

```
thrust = min(1, SERVO_GAIN * |velocityError|)      // SERVO_GAIN = 18
```

This was wrong, and wrong *systematically* rather than incidentally — it was in the wrong
**frame**.

Vanilla's ground tick is

$$
v_{t+1} \;=\; \bigl(v_t + A\,u\bigr)\, q
$$

with friction applied at the **end**. So the velocity the servo reads — and therefore the
error it forms — is a *post-drag* quantity, while the input $u$ it computes acts *pre-drag*.
Solving that recurrence for the input that lands exactly on a desired velocity $d$:

$$
u \;=\; \frac{d - v\,q}{A\,q}
\qquad\text{and since } e = d - v, \qquad
\boxed{\;u \;=\; \frac{e + v\,(1-q)}{A\,q}\;}
$$

**No linear gain can express this**, because of the $v(1-q)$ term. The old constant 18 is
roughly $1/(A q) = 18.7$ on stone at walking accel — which is what you get if you assume the
error is *already* pre-drag. So the servo over-commanded by the whole $v(1-q)$ term, and the
`min(1, …)` quietly clipped the excess to full throttle.

Both constants in that expression come from the block under the feet, so ice, slime and soul
sand fall out of one expression rather than out of cases:

$$
q = \text{friction} \times 0.91,
\qquad
A = \underbrace{(0.1 \times 1.3)}_{\text{sprint speed}} \times \frac{0.21600002}{\text{friction}^3} \times 0.98
$$

That last term is why ice steers badly and why the old gain had no idea: on ice
(friction 0.98) $A = 0.030$ against stone's $0.130$ — **a quarter of the authority**, from
a constant that could not see the difference.

One assumption is deliberately left visible: the seam has no sprint getter, so the *sprint*
accel is assumed. Walking then under-commands by 23% ($\text{achieved} = 0.77 \times
\text{required}$), which converges geometrically over a couple of ticks. Assuming the walk
value while sprinting would **over**-command — the exact failure this change removed.
Under-command is self-correcting; over-command oscillates.

> **Where the old gain still lives.** The constant `SERVO_GAIN = 18` is retired from the
> core, from the ground family, and (as of the swim rewrite) from the water family. Two
> servos still use the legacy $\min(1,\ 18 \lvert e \rvert)$ form: the predictive **parkour
> airborne** servo and the **gate-pursuit** drive. Both operate in air, where the accel is not
> the ground value either — the same bug class, a different family. They are green under their
> harnesses and are flagged for their own review rather than a drive-by conversion.

### What that cost in water

The swim drive was converted separately, and its arithmetic is the cleanest illustration of
why a constant in the wrong frame is not a rounding error.

`SERVO_GAIN = 18` is $1/(Aq)$ evaluated on **stone**. Water's constants are not close:
$A = 0.02$, $q = 0.9$ prone or $0.8$ upright, so the correct figure is $1/(Aq) = 55.6$ or
$62.5$. The swim servo therefore **under-commanded by 3.1–3.5× on every tick**, disturbance
or none.

That deficit was a flagship freeze. At the stall at `(492,37,576)`, the desired speed was
$g_P d = 0.111 \times 0.357 = 0.0397$ b/t with $v = 0$, so the old law commanded
$\min(1, 18 \times 0.0397) = 0.71$ — matching the logged `fwd=0.70` exactly. And
$0.02 \times 0.70 = 0.014$ b/t of thrust is *precisely* the water push it was fighting.
Equal and opposite: a stable attractor, and an arrival test that could never be satisfied.
The bot sat there for **29,121 ticks** at full-looking throttle with velocity pinned at
`0.0000`.

The correct solve asks for $0.0397 \times 55.6 = 2.21$ — i.e. saturation. Full throttle puts
$0.02$/tick against a $0.014$/tick push and the bot simply leaves.

## Disturbance awareness

Look again at the cascade: **every term in it vanishes as the error does.** That is a
structural problem, not a tuning one. Under a *constant* external push — flowing water, a
bubble column, a mob leaning on you — the thrust the servo schedules shrinks with the
remaining distance while the push does not, and where those two curves cross is a stable
attractor short of the anchor. A correct gain does not fix it. Nothing in the law survives at
zero error to oppose a force that does.

The answer is a **disturbance observer**: estimate the push, and feed it forward.

### The feed-forward is free

Model the push as an unknown per-tick velocity increment $d$ entering in the same frame the
input does. Vanilla adds fluid push in `baseTick`, *before* `travel` applies the input accel,
and friction lands at the end of the tick — so both are pre-drag, in one frame. That makes
the correction **exact rather than approximate**. The tick becomes

$$
v_{t+1} \;=\; \bigl(v_t + d + A\,u\bigr)\,q
$$

and solving the same recurrence for the same target $d_{\text{des}}$ gives

$$
u \;=\; \underbrace{\frac{e + v(1-q)}{A\,q}}_{\text{the existing solve}} \;-\; \underbrace{\frac{d}{A}}_{u_{\text{ff}}}
$$

One additive term. **No new gain, no new tuning, no new branch** — it drops into the closed
form the servo was already computing.

### Estimating $d$

The observer needs the push, which nobody measures. But the servo already knows what velocity
it *solved for* last tick, so the discrepancy is available for free.

With the feed-forward already active on estimate $\hat{d}$, the input delivered is
$A u = d_{\text{des}}/q - v - \hat{d}$, so next tick's velocity is

$$
v_{t+1} \;=\; \bigl(v + d + d_{\text{des}}/q - v - \hat{d}\bigr)\,q \;=\; d_{\text{des}} + (d - \hat{d})\,q
$$

Rearranged, the measurable residual is exactly the **error in the estimate**:

$$
r \;=\; \frac{v_{\text{measured}} - d_{\text{des}}}{q} \;=\; d - \hat{d}
$$

which is why the estimate **integrates** rather than averaging:

$$
\hat{d} \;\leftarrow\; \operatorname{clamp}\bigl(\lambda\,\hat{d} + \gamma\,r,\; \pm d_{\max}\bigr),
\qquad \gamma = 0.35,\ \lambda = 0.98,\ d_{\max} = 0.08
$$

A plain low-pass filter cannot work here, and it is worth seeing why: the moment
compensation starts working the bot lands on its target, the residual goes to zero, the
estimate decays, and the push comes straight back — a slow oscillation. What the residual
measures is not the disturbance but the *shortfall of the guess*, so the guess must
accumulate it and hold once it is right. That is classical integral action, and removing a
standing offset is precisely what integral action is for.

The dynamics are one line. With $e = d - \hat{d}$:

$$
e_{t+1} \;=\; d(1-\lambda) + (\lambda - \gamma)\,e
$$

so the pole is $\lambda - \gamma = 0.63$ — convergence to within 5% in about six ticks — and
the equilibrium leaves a standing residual of
$d(1-\lambda)/(1-\lambda+\gamma) \approx 5\%$ of the push (the code records this as
$(1-\lambda)/\gamma \approx 6\%$; against water's $0.014$/tick that is $\sim\!0.0008$ b/t,
far inside any arrival tolerance). The leak $\lambda$ is what buys that: it lets a stale
estimate fade when the bot leaves whatever was pushing it, at the cost of that residual.

$\gamma = 0.35$ is small deliberately. The push is not smooth — a bounding-box-averaged fluid
force changes discontinuously as the body crosses a cell plane — and a fast observer chases
the alternation and goes anti-phase instead of tracking its mean.

### Three arming rules

The observer must measure **the world**, not itself. So the residual is believed only when
last tick's solution was actually deliverable:

- **not saturated** ($\lvert u \rvert \le 1$) — a clipped tick's shortfall is our own doing;
- **not quiescent** — a tick that commanded nothing proves nothing;
- **no horizontal collision** — *a wall is not a force to fight.* Compensating for a wall just
  presses harder into it.

Plus a position-jump check (a teleport or re-seat drops the estimate outright) and the
authority clamp $d_{\max} = 0.08$, which is deliberately **not** tuned to water's $0.014$: the
observer is medium-agnostic by design and must also answer bubble columns and mob shove, so
the bound is on how much correction the servo may ever attribute to the world — not on which
force it happens to be.

That medium-agnosticism has a nice second-order payoff. A `Pillar` in flowing water used to
have its centring precondition *exempted*, on the stated grounds that "a flowing column could
never satisfy it." That was a claim about the servo, not about the geometry. With a servo that
can hold a centre against a current, the gate became satisfiable and the exemption it
justified could simply be deleted — one law, every medium, no special cases.

## Gates are a different problem from control laws

Everything above governs **what the servo drives toward**. A completion test — *when is this
phase finished?* — is a different question, and the same tolerances do not serve both.

The rule, learned the expensive way: **a completion test must not name an instantaneous
velocity.**

The parkour alignment phase shipped with a gate that had a position term *and* a velocity
term, which sounds like it satisfies everything on this page:

```java
return Math.abs(crossErr) < COLUMN_DEADBAND && Math.abs(crossVel) < SERVO_DEADBAND;
```

It wedged the long flagship at `(278,113,352)` inside 600 ticks:

```
phase=0/5 src=parkour:align x=278.465 vel=(-0.0346,0) yaw=-90 fwd=1.00
phase=0/5 src=parkour:align x=278.528 vel=(+0.0346,0) yaw=+90 fwd=1.00
phase=0/5 src=parkour:align x=278.465 vel=(-0.0346,0) yaw=-90 fwd=1.00
```

The bot sat **0.035** off the centreline — comfortably inside the 0.15 position tolerance —
while its cross velocity chattered at $\pm 0.0346$, permanently outside the 0.02 velocity
band. Forever.

There were two defects, and the more interesting one is that the first published explanation
of this incident was **wrong**. It blamed an "actuator quantum" — one tick of the smallest
useful input supposedly moving velocity by more than the band, making the gate unsatisfiable.
There is no quantum; `setForward` takes a continuous float, and a partial-throttle tick settles
this state exactly. Worked from the convicted numbers ($A = 0.098$ walking, $q = 0.546$):

| quantity | value |
|---|---|
| `crossVel`, `crossErr` | $-0.0346$, $+0.0350$ → desired $= 0.75 \times 0.035 = 0.0263$ |
| error, post-drag frame | $0.0263 - (-0.0346) = 0.0609$ |
| commanded $\min(1,\,18 \times 0.0609)$ | $1.095 \to$ **clipped to 1.000** → next $v = +0.0346$, reverses |
| **exact** input $\dfrac{e + v(1-q)}{Aq}$ | **0.844** → next $v = +0.0263 =$ desired, **settles** |
| implied correct gain here | 13.86, not 18 |

So defect one was the frame bug of the previous section — the servo over-commanded, the clip
sent full throttle, and full throttle happened to reverse this particular velocity almost
symmetrically. Hence the clean 2-cycle.

But defect two survives a perfect servo, and it is the general lesson: **a test that reads
instantaneous velocity is hostage to whatever transient the servo is in.** A phase whose
advance condition is unsatisfiable is a wedge by construction — no timer, no recovery, no
retuning rescues it.

The right shape asks where the bot will **end up**, not where it is:

$$
\lvert \text{offset} \rvert + \lvert v \rvert \cdot \text{coast} \;<\; \text{tolerance},
\qquad \text{coast} = \frac{q}{1-q}
$$

That is the projected resting position — the same coast identity the gains came from, used as
a predicate. It is smooth in the state, so it cannot chatter; it needs no tolerance of its own
beyond the geometric one the phase already has; and it separates the real cases cleanly:

| state | offset | cross vel | projected | verdict |
|---|---|---|---|---|
| flagship step-10 entry (a +Z ascent feeding an +X jump) | 0.011 | 0.130 | **0.167** | align — it launched 0.181 off and lost the jump |
| the `(278,113,352)` chatter | 0.035 | 0.0346 | **0.077** | settle — harmless, and releasing avoids the wedge |

Note why the servos themselves use the same 0.02 dead-band safely: they are
**position-anchored**, so a transient costs them a little thrust and nothing else — the
position term keeps pulling regardless. *The dead-band is fine as a "stop pushing" threshold
and wrong as a "we are done" threshold.*

The same shape now appears wherever a controller has to decide something about a moving body:
the in-place column settle gate, the depth autopilot's choice of impulse (it decides on the
projected resting *height*, not the current one), and the mining hold — which asks the servo's
own question, *can the keys cancel the velocity I have this tick?* ($\lvert u \rvert \le 1$
with $e = -v$), rather than a hand-set speed threshold. Mining while carrying momentum the
servo cannot cancel is unstable in both directions: the break's reach and progress are
evaluated from a moving body, and the aim competes with the drive for the yaw.

## The inventory

What actually exists today. Everything above the divider runs the cascade.

| Servo | Mode / anchor | Medium | Driven by |
|---|---|---|---|
| `arriveOnStep` | ARRIVE at the step's target centre, cap 0.35, gain from the live friction | ground | every grounded locomotion tick — the land branch of `drive`, plus the parkour landing |
| `restHold` | HOLD at the completed plan's final cell centre | ground | arrival settle — "stand *exactly* there" |
| `stationKeep` | HOLD on the bot's **own** column | any (vertical hold per medium) | the phase runner's stop-and-fix hold, before mining or placing |
| `stepOffGate` | HOLD at the **takeoff** cell centre | ground | a step-off carrying cross momentum, until the coast prediction is contained |
| `columnHold` | HOLD on a caller-supplied column | ground **or** fluid | in-place vertical moves (pillaring) |
| `waterAnchoredDrive` | station-keep on a column, water's own $A$ and $q$ | water / lava | the fluid branch of `columnHold`; the water exit's rise |
| `swimArrive` | ARRIVE on the waypoint; direction from the pursuit point, speed from the arrive ramp | water / lava | every swim move, and any ground move caught submerged |
| `parkourRunupAlign` | per-axis: ARRIVE along the jump axis + HOLD on its centreline | ground | the diagonal-parkour takeoff tick |
| `parkourCrossCancel` | HOLD on the takeoff centreline, zero along-velocity | ground | the pre-run-up alignment phase |
| **—** | | | |
| `arriveOnTarget` / `climbArrive` | the **projected-stop** law: servo on $\text{target} - (\text{pos} + \text{coast}\cdot v)$ | air / ground | airborne falls, descents, the climb approach |
| `parkourAirborne` | predictive: integrate the ballistic arc, compare touchdown to the landing | air | parkour arcs, walk-off arcs |
| `holdDepth` | vertical bang-bang on the **projected resting height** | water / lava | every fluid-capable move |
| `holdClimbableStance` | vertical band hold with velocity feed-forward | climbables | ladders, vines, scaffolding |
| `recenterOn` | *legacy position-only P law* | any | ~12 remaining in-place holds, several encoding ratified carve-outs |
| `steerTowards` | *legacy open-loop walk* | ground | momentum-critical direct callers, and the `-Dorebit.ground.drive=legacy` A/B leg |

The projected-stop law in the second block is worth a note: it is the same physics arriving by
a different route. Rather than scheduling a desired velocity from the position error, it
servos on where the bot *will stop* — $\text{pos} + \text{coast} \times v$ — which makes it
velocity-aware with no gain at all, and self-correcting in both directions (undershoot
projects short and drives forward; overshoot projects long and drives back). With
$g_P = 1/\text{coast}$ the two laws are algebraically the same thing.

Its dead-band is evaluated on the **projection**, which matters more than it sounds: on a
climbable, any horizontal input near a vine trips vanilla's involuntary climb
(`(horizontalCollision || jumping) && onClimbable → vy = +0.2`, a full block every five
ticks). A settled bot projects onto itself and still commands exactly zero — so the
zero-input guarantee that ruling depends on survives the conversion intact.

## What is still open

Two things, stated plainly because this page is a record and not a brochure.

**The old gain survives in two air servos.** The predictive parkour servo and the gate-pursuit
drive still use `min(1, 18·|err|)`. Air's accel is not the ground value, so they carry the
same frame error the ground and water families have shed. They are green under their harnesses;
they want their own review, not a drive-by conversion.

**The sprint assumption.** The steering seam exposes no sprint getter, so $A$ is computed at
the sprint value. That biases every ground command toward under-commanding when the bot walks
— the self-correcting direction, chosen on purpose — and a sprint seam would make the solve
exact.

---

*See also: [Movements](./movements.md) for the vocabulary these servos execute, and
[Pathfinding](./pathfinding.md) for how a plan gets built and handed to them.*
