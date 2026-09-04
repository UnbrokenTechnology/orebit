# DESIGN — the Fall / LongFall split

> **STATUS: IMPLEMENTED, MEASURED, AND REFUTED (2026-09-04).**
> The split is built, correct and green (`LongFallEquivalenceTest` 9/9, suite 1196/0/0), and it **does not
> ship**: `MovementRegistry.SPLIT_FALLS` defaults `false`. It misses the §4.2 acceptance bar by a wide
> margin — one large win, and +4% to +53% regressions everywhere else — and neither of the two levers that
> could plausibly have rescued it does. **§7 is the verdict and the evidence, and is the section to read
> first.** The design below is preserved as authored, because what it got wrong is the useful part.
>
> **§7.3 was rewritten on 2026-09-04 after instrumenting the thing** (`LongFallStats`); its first version
> blamed the goal being below the ledge, which is wrong for four of the six regressing fixtures. The measured
> account is three separable causes, one of them an implementation confound of mine — and it surfaces a
> finding that reframes the arc (§7.3a): **the depth nibble already removes 30–91% of the scan work this
> design set out to remove**, everywhere except columns far deeper than it can see.
>
> §7.5 records a capping experiment that reproduces the split's one win. **The owner has DECLINED it** — a
> cap makes the bot physically unable to path a fall past the cap, which is a capability loss no fixture in
> the suite can see. It is kept as measurement only. The live candidate is §7.3a's step-iterated nibble.

Supersedes `DESIGN-air-nodes.md` (deleted 2026-09-03), which
proposed a general air-node graph and was set aside as too much complexity for too little return. This is
the surviving fragment of that idea: air nodes for **one movement**, for **one reason**, with the node
identity problem that sank the original solved by a mode bit that already exists.

Authored 2026-09-03 out of the depth-nibble measurement arc. Every number quoted here was measured this
session under the paired-interleaved protocol; see `PERF-ARC-STATUS.md` §6.2a–§6.2c.

---

## 1. The problem, measured

`Fall.candidates` scans **at emission time** — for every cardinal of every popped node. The scan runs
phase 1 to `maxFall` (16) and, at a lip deeper than that, phase 2 onward to `SOFT_SCAN_LIMIT` (384). Most
of those scans are thrown away: the search never uses the resulting edge.

The fixtures built this session exist to price exactly that waste:

| fixture | shape | what the scan costs |
|---|---|---|
| `GAPS` | islands over a 24-deep void | ~16 reads/cardinal, every one refused |
| `PLUNGE` | 1-wide ridge over a 20-deep HARD drop, mortal | ~19 reads/cardinal, refused by the softness gate |
| `CUSHION` | same ridge, 40-deep drop onto HAY | ~40 scan reads + a 40-cell verify walk, ACCEPTED |

On `PLUNGE` that is ~230 pops × 2 doomed cardinals ≈ 460 full descents per search, none of which
contributes to the route.

The depth nibble (`floorGap`, the low nibble of `TraversalGrid`'s parallel depth byte) exists to cheapen
those scans. Measured per job, it does so only partially — and the four bits are spent on the least
valuable of the three questions it answers (§2).

---

## 2. What the nibble actually buys (measured, and why it is the wrong fix)

`Fall`'s fast path is three separate questions wearing one field:

| job | branch | question | bits needed |
|---|---|---|---|
| 1 | `fg == 0` | "is `(nx,y-1,nz)` standable?" | **1** |
| 2 | `0 < fg < 14` | "*where* is the first standable?" — used as a coordinate | **4** |
| 3 | `fg == 14` | "no standable within 14 below?" | **1** |

Measured against an all-off baseline, four arms per JVM, order counterbalanced:

| fixture | job 1 (1 bit) | job 2 (**4 bits**) | job 3 (1 bit) |
|---|---|---|---|
| GAPS | +1.30% | +0.67% | **−13.31%** |
| FLOOD | +0.46% | −1.15% | **−2.74%** |
| TOWER | −0.28% | −1.40% | −1.52% |
| CLIFFS | **−3.41%** | +0.66% | +0.94% |
| PLUNGE | −1.34% | −0.68% | **−6.16%** |
| CUSHION | −0.39% | +1.44% | **−4.90%** |

**Job 2 — the only one that needs four bits — has never won anywhere.** It cannot even do the thing it
looks like it should: the softness gate is `(depth − safeFall) × m > (maxFall − safeFall)`, job 2 fires
only for `fg < 14`, so the worst case is `(14−3)×1.0 = 11` against a budget of `13`. **Eleven is never
greater than thirteen**, and `m < 1` only widens the margin. A hard landing inside the nibble's window is
*always* accepted, so job 2 can never reject a lethal fall cheaply — every lethal reject is at `fg ≥ 14`,
which is job 3. Job 2 removes a duplicate `packedAt` pass over cells the transit verify re-reads anyway.

**Job 3 decays as columns deepen** — −6.16% on PLUNGE's 20-deep drop, −4.90% on CUSHION's 40-deep one.
It skips a fixed 14, so its value falls as a fraction of the column. A one-shot skip is the wrong shape.

The conclusion the arc reached: the nibble is optimising the wrong thing. The scan should not be made
cheaper — it should not be *run*.

---

## 3. The design

### 3.1 `Fall` is bounded at 3

`Fall` handles depths **2–3 only** (with `Descend` handling depth 1) — precisely the region where fall
damage is provably zero *regardless of what the bot lands on*, so the landing block's identity never
has to be read to price it. 4 is not a "1 damage" landing: it could be free (hay, water, slime) or worse
than nominal, and `fallSoftness` cannot express an amplifier, so the cost genuinely is not known without
reading the cell. 3 is the only boundary that is an invariant rather than a choice.

Consequence: `Fall`'s scan is **at most 3 reads**.

### 3.2 `LongFall` is two movements and an air node

- **`LongFallStart`** emits a node at `(nx, y-4, nz, MODE_FALLING)` — the cell the bot occupies after
  falling four blocks from the ledge. It does **not** scan for the landing.
- **`LongFallLanding`** is the *only* movement emittable from `MODE_FALLING`. When that air node is
  **popped**, it runs the full downward scan and emits the landing node in `MODE_STANDING`.

`MODE_FALLING` is free: `BlockPathfinder.key` packs `mode & 0x3` and only `MODE_STANDING (0)` and
`MODE_PRONE (1)` are used — **2 and 3 are unallocated**. This is what resolves the node-identity
collision that sank `DESIGN-air-nodes`: an air cell and a bridged solid cell at the same coordinates are
distinct rows, with no relaxation of the floor invariant.

### 3.3 Why `y-4` and not the lateral cell

Two jobs, and the second is the larger:

1. **The heuristic gates the pop.** At `y-4` the octile `h` carries the Y term, so a goal *below* makes
   the air node more attractive (it pops, and that scan was worth doing) while a goal level or above
   makes it less (it sits in the open set, and the scan never happens). The search decides which falls
   are worth pricing, which is the whole point. An air node at the same `y` would inherit its parent's
   `h`, pop immediately, and defer the scan by one pop rather than avoid it.
2. **Emission becomes a bounded 4-read check.** Read `y-1 … y-4`: a landing in 1–3 emits `Fall`; nothing
   in four emits the air node. Those are the same reads bounded `Fall` needs, so `LongFall` costs
   essentially nothing extra to emit — against 19–44 reads today, and up to 384.

**This is what makes the depth nibble redundant.** The nibble exists to cheapen an emission-time scan; if
emission is a fixed 4 reads there is nothing left to cheapen. The deferred scan is a second, independent
win on top.

### 3.4 Scan deduplication (a bonus, not a goal)

Today two walk cells either side of a drop each scan the same column. As an air node, `(nx,y-4,nz,FALLING)`
is one row — popped once, scanned once. On an open cliff edge with several parents per column this is a
further multiple.

### 3.5 `pathing.longFallMinCost` — a floor, not a penalty

Damage cannot do the discouraging here, for two reasons: an **immune bot's damage terms are zero**, and
the damage is not known until after the scan we are trying to avoid (it accrues on `LongFallLanding`, not
on `LongFallStart`). So `LongFallStart` needs a cost of its own.

Two distinct quantities, named apart so the arithmetic cannot be misread:
`FALL4` = the physically-derived cost of falling the 4 blocks the air node has already descended;
`P` = `pathing.longFallMinCost`, the behavioural premium.

- `LongFallStart` costs `FALL4 + P`.
- `LongFallLanding` costs `max(0, trueFall − FALL4 − P)` — the premium is refunded, `FALL4` is not.
- Total = `max(FALL4 + P, trueFall)` — i.e. **a long fall costs at least `FALL4 + P`**.

(`FALL4` is not refunded because it was really spent — the air node genuinely sits 4 blocks lower. Only
the behavioural `P` is refunded, so a fall that is actually taken is priced at its true physical cost.)

**Consequence of the owner's `P ≈ 100–200` default, worth knowing:** for an IMMUNE bot `trueFall` is fall
ticks only, and terminal velocity makes those sublinear — roughly 13 ticks for 4 blocks against ~85 for
300. Both sit under `FALL4 + 100`, so the clamp binds on every immune fall and the bot becomes indifferent
between a 5-block drop and a 300-block one. That is the gradient-flattening case §3.5 warns about, and at
this default it is accepted deliberately: an immune bot's real costs are nearly flat anyway, and the
premium's whole job is to stop it cliff-diving for free.

Both edges are non-negative, so `g` stays monotone and no re-expansion cascade is possible. (This A* has
**no closed set** — `if (tentative >= nodes.g[row]) return;` relaxes and re-pushes unconditionally — so a
negative edge would not corrupt results, but it would buy re-expansion, which is the opposite of the
goal.)

**The clamp self-targets**, which is the property that makes this work:

| | `trueFall` | clamp binds? |
|---|---|---|
| mortal, deep fall | fall ticks **+ damage** (`costPerHitpoint`) → large | no — priced exactly, physically |
| immune, any fall | fall ticks only | **yes** — floored at `P` |

So the floor bites exactly on the immune bot that otherwise pays nothing to cliff-dive, and gets out of
the way for the mortal bot whose damage cost already discourages it. No caps-gate needed.

**Choosing `P`.** It flattens the cost gradient below itself — every fall cheaper than `P` costs `P`, so
the planner cannot distinguish a 4-block drop from a 7-block one in that band. Harmless when small; the
setting that would be actively wrong is `P` above the cost of a genuinely deep fall, which would make a
5-block and a 300-block drop indistinguishable. A principled default is the cost of the *cheapest
possible* long fall (a 4-block drop), at which the clamp never binds for a mortal bot and the term is
physically derived. Larger values buy personality at the cost of that gradient.

OWNER RULING: Prefer setting the default `P` around the cost of taking damage from a fall. With the
default costPerHitpoint of 100.0, setting `P` to 100.0 or even 200.0 means "act as if falling will
lead to taking damage".

Precedent for a behavioural base cost: `placement.placeBaseCost` (default 6) and `mining.breakBaseCost`
are the same species, so the category (behavioral premiums) is established even though the
physically-derived-costs invariant stands.

---

## 4. Rulings inherited from (deleted) `DESIGN-air-nodes` §5

| # | original question | status |
|---|---|---|
| 1 | node identity: FALLING mode vs relaxed floor invariant | **ANSWERED** — mode bit; 2/3 free in `key()` |
| 2 | which movements may target air in v1 | **ANSWERED** — only `LongFallStart` emits, only `LongFallLanding` leaves |
| 3 | scan laziness: on-pop vs eager-with-cache | **ANSWERED** — on-pop |
| 4 | cost attribution between the air node and the fall edge | **ANSWERED** — §3.5 |
| 5 | Parkour air continuations | **DISSOLVED** — out of scope; Parkour is touched only to remove its nibble read |
| 6 | WalkOff dissolution | **DISSOLVED** — out of scope, unchanged |
| 7 | clutch / hang / cushion migration | **ANSWERED — FORCED, see §4.1.** All three are deep-fall concerns, and bounding `Fall` at 3 leaves them nowhere else to live. They migrate in v1, by RELOCATION not rewrite |
| 8 | JMH acceptance bar | **ANSWERED (owner 2026-09-03)** — the standing **≥3%** bar is HELD, and ≥5% is defensible. See §4.2 |

### 4.1 Ruling 7 — what clutch / hang / cushion are, and why the migration is forced

The three deep-fall escape hatches, all of which live in `Fall` today:

- **clutch** (`ClutchModel`) — the carried-block save: a bot holding hay / water / powder snow places it
  into the landing cell to survive a drop the softness gate has already refused. Consulted ONLY after a
  refusal, so a bot with an empty bag is bit-identical.
- **hang** — a fall arrested mid-descent by grabbing a passable climbable (a vine) instead of reaching
  the ground, bounded by `HANG_MAX_DROP = 7`.
- **cushion** — the soft-landing path: the `fallSoftness` multipliers (`FALL_MULT = {1.0, 0.5, 0.2, 0.0}`)
  and `waterStop`'s floating stop.

Every one of them is about drops deeper than 3 — hang reaches 7, a soft landing is >3 by definition, a
water cushion is deep by nature. **Bounding `Fall` at 3 therefore leaves them homeless**, so the ruling
is not "migrate or defer", it is "migrate". The tests that pin them (`HangBoundTest`,
`WaterPenetrationBoundTest`, `FallSoftLandingTest`, `WaterCushionFallTest`) are the ones stage 2 must
keep green.

**Method: RELOCATE, do not rewrite.** Phase 1, phase 2, `tryLanding`, `waterStop`, the clutch branch and
the hang sweep move wholesale into `LongFallLanding` and are invoked from the air node instead of from
the ledge. Behaviour stays byte-identical; only the trigger point and the cost split change. That keeps
the ~48 existing Fall-touching assertions meaningful instead of needing re-derivation, and it keeps the
most delicate code in the project out of a rewrite it does not need.

### 4.2 Ruling 8 — the acceptance bar is HELD

Owner ruling: the standing **≥3% win, no scenario regressing beyond noise** bar applies, and a stricter
≥5% is defensible. The reasoning, recorded because it is a precedent:

> This is an architecture change, but one *intended* to reduce cost. If it does not reduce cost, it
> failed. The one argument for relaxing the bar is that it frees the depth nibble for future savings —
> but there was already a cheaper route to that (replace the nibble with a single "no standable within
> 14" bit), and jobs 1 and 2 were measured as not pulling their weight regardless. So the freed bits are
> not a reason to accept a null perf result.

Note this is a deliberate departure from precedent O5, where +4–8%/node was accepted for the diagonal
pair — that arc bought *capability*, this one buys only speed.

---

### 4.3 Rejected alternative — `LongFallContinue`

**Considered and rejected 2026-09-03.** The idea: allow a third movement out of `MODE_FALLING` that
advances the fall a fixed distance (say 16 blocks), stays in `MODE_FALLING`, and re-evaluates — so a fall
into a 50-block cave shaft could be abandoned partway instead of paying the whole scan, and the scan
would be bounded per pop.

**It breaks the Markov property that the two-node design depends on.** Fall damage is a function of the
TOTAL drop, so the cost remaining from an air node depends on how far the bot has already fallen. The
two-node design survives this only because the air node sits at a **fixed `y-4` offset from the ledge**,
which lets `LongFallLanding` recover `ledgeY = airY + 4` and makes the total drop a function of the node
alone. With `Continue`, an air node at height `h` is reachable from ledges at `h+4`, `h+20`, `h+36`, … —
**identical node identity, different accumulated damage**. A* keeps whichever arrival had the cheaper `g`
so far, and that does not predict the cheaper total. It is the same node-identity collision that sank
`DESIGN-air-nodes`, reappearing one level down.

It would also double the branching factor out of every air node, for a saving that is modest: the scan is
already paid only on POPPED nodes, so the case it addresses is "a fall we chose to evaluate turned out
useless", which costs one scan.

**If bounding scan length is ever wanted, cap the scan depth** — a policy constant in the shape of
`maxFall`, with no new movement and no identity risk.

---

## 5. Known hazards


1. **`isGoal` is mode-blind.** `Math.abs(x-gx) <= tolXZ && ...` — coordinates only. An air node at the
   goal coordinates would satisfy it and terminate the search **mid-fall**. Must be fixed as part of this.
2. **Mode-gate audit.** Every movement must refuse `MODE_FALLING`. Those gating `mode() == MODE_STANDING`
   refuse correctly; any gating `!= MODE_PRONE` would wrongly admit. This area has bitten before — the
   swim pose livelock was `currentStartMode()` being one-way.
3. **`PARTIAL_PATH` + `IRREVERSIBLE_GUARD` — RESOLVED (owner 2026-09-03).** A budget-exhausted search
   could otherwise return a partial ending **at an air node**, a pose the executor cannot stand at. The
   answer is simply to **classify `LongFallStart` as irreversible**, which it genuinely is — *even for a
   full-caps bot*. The guard's existing definition exempts a placer because it "can always pillar back
   out"; that exemption does not apply here, because there is no way to fall upward. Once `LongFallStart`
   is walked, `LongFallLanding` MUST follow. The guard then truncates before the air node by its own
   existing rule, and no special case is needed.
4. **Follower — RESOLVED (owner 2026-09-03).** Cursor fast-forward already exists (the advance site scans
   `j` beyond `waypointIndex`), so gravity carrying the bot past the air waypoint and on to the landing is
   handled without new machinery. `LongFallStart`'s drive uses the **modern actuator servo** to stay
   centred in the falling column — the standard `SteerControl.anchoredServo` cascade against the column
   centre, not a bespoke controller.
5. **Open-set growth.** Air nodes are pushed whether or not they are popped; the heap is `O(log n)` per
   push. Cheap against a 40-read scan, but it is a per-search cost and `SHORT`/`MULTI` exist to catch
   exactly that.

---

## 6. Staging, with the gate at each step

The two assumptions are independent and **must be measured separately**, or a combined A/B cannot
attribute the result:

- **A.** Splitting falls massively reduces cost.
- **B.** The depth nibble is then doing nothing.

### 6.1 The guard fixture is a PREREQUISITE, not a nicety

**A broken `LongFall` would look like a large win.** If it silently fails to emit, every deep scan
disappears and the benchmark improves dramatically — and `PLUNGE`, `CUSHION` and `GAPS` would all still
PASS their sanity checks, because none of their routes actually requires a fall (the bot walks the ridge
or the islands). A whole overnight run could report a fake 40% win.

So stage 0 adds a fixture in which **a long fall is the only route to the goal** — the goal below a ledge
with no walkable descent. If `LongFall` breaks, that fixture fails to find a path and the run stops
LOUDLY instead of getting fast. Nothing else in the suite has this property, and without it the A/B
cannot distinguish "faster because deferred" from "faster because broken".

### 6.2 Stages

| stage | change | gate |
|---|---|---|
| 0 | the §6.1 guard fixture, then baseline capture on the full suite | reference numbers + a fixture that fails loudly |
| 1 | `MODE_FALLING` + mode-gate audit + `isGoal` fix, no new movements | suite **unchanged** (pure plumbing), 1187 green |
| 2 | bound `Fall` at 3; RELOCATE the deep-fall machinery (§4.1) into `LongFallStart`/`LongFallLanding`; `longFallMinCost`; follower. **Nibble still in.** | **tests assumption A** — large wins on GAPS/PLUNGE/CUSHION/SHORELINE, `SHORT`/`MULTI` flat, guard fixture finds its path, 1187 green |
| 3 | remove `Climb.NIBBLE_GUARD`, `Parkour.NIBBLE_DOWNSCAN`, and `Fall`'s fast path; drop the `floorGap` nibble from `computeDepth`/`patchCell` | **tests assumption B** — expect ~flat, plus a `PatchStormBenchmark` *improvement* from the cheaper repair |

**Stage 4 (spending the freed bits) is explicitly NOT part of this design** (owner 2026-09-03). There are
plans for those bits in the Parkour and Swim work, but what is done with them is at our discretion and
tangential here. This design ends when the bits are free.

Note stage 3 removes only the **low** nibble. `runUp` (the high nibble) stays — it is what cut cuboid
extraction 75–80% and is not in question. The byte array itself remains, and is where any future bits
would live.

Stage 2 with the nibble **still in** is the load-bearing ordering: if splitting falls is worth what the
measurements suggest, stage 3 should then measure as *nothing*, which is a far stronger result than
"eight things changed and it got faster".

`Climb.NIBBLE_GUARD` can be deleted at any point: it is a measured **+0.57%** regression on `LATTICE`,
the only fixture in which it registers at all, and has never won anywhere.

---

## 7. What happened when it was built and measured (2026-09-04)

Everything below was measured under the standing protocol: paired arms inside one `forks=0` JVM, the full
22-scenario suite, and **every verdict run in both orders** so a position effect cannot be mistaken for an
effect. Where the two orders are quoted they agreed on the sign in every single case.

### 7.1 As-built deviations from §3 (all three forced by the code, not by taste)

1. **The air node never reaches the executed plan.** §5.3/§5.4 assumed it would and asked how the follower
   should cope. It must not: `BlockPathPlan` carries no mode at all, and `BotNavigator`/`MovePlan`/
   `PhaseRunner` dispatch on Movement IDENTITY — a `grep MODE_` across the whole follower returns nothing.
   Worse, `reconstruct`'s `feetYOf` falls through to `fy + 1` for a non-standable cell, so an air waypoint
   would have been **byte-indistinguishable from a real stand position**: the bot would have tried to stand
   in mid-air, which under the no-recovery rule is a silent permanent hold.
   So `reconstruct` **elides every `MODE_FALLING` row** and reports the merged edge as `FALL`. Consequences,
   all of which are why this is the right shape rather than a workaround:
   `edgeCost = g[n] - g[p]` spans both halves with no arithmetic; the clutch still rides the step the
   follower actually executes (had the air node survived, the landing step would have been fast-forwarded
   past and the clutch never placed); and a budget-exhausted partial whose best row is an air node truncates
   to the ledge **for free** — which the irreversibility guard could not have done, since it opens with
   `if (caps.canPlace()) return bestRow;` and the default bot places. §5.3 and §5.4 are therefore moot
   rather than solved.
2. **The mode-gate audit (§5.2) was a no-op.** The design expected gates of the form "`== MODE_STANDING` is
   safe, `!= MODE_PRONE` wrongly admits". Every one of the 21 movements is an equality WHITELIST
   (`if (ctx.mode() != MODE_X) return;`), so all 21 refuse a third value with zero edits.
3. **`releaseDrop` is a SECOND unbounded scan** this design never mentions, and it is deliberately left
   whole. It reaches the same air cell from the column's own hang node with `base = 0` / `flags = 0`, so
   splitting it would give one node identity two different first-four-block costs — the exact collision that
   sank `DESIGN-air-nodes`. Splitting it needs a fourth mode (value 3 is free) for no measurable gain.

Two real defects were found and fixed on the way, both prerequisites rather than drive-bys: `isGoal` was
coordinate-only and would have terminated the search MID-FALL on the FOUND branch (which bypasses the
irreversibility guard and the progress check entirely, so that line is the only defence on it), and
`explainFailure` enumerated movements without pinning the mode, so a dump taken after an air-node pop would
have reported every ground movement as `(nothing)` — a diagnostic that reads exactly like a total planner
collapse.

### 7.2 The result: the split fails the bar, decisively

Full suite, `longFallMinCost = 0` (at which the split is **cost-identical** to the unsplit planner by
construction, so this is a pure performance comparison), nibble on, both orders, mean of the two:

| large WIN | | ~neutral | | large LOSS | |
|---|---|---|---|---|---|
| SHORELINE | **−81.8%** | SWIM1X1 | +0.1% | SPIRAL | +7.6% |
| FLOOD | −3.4% | SETUP_MACRO | +0.7% | CLIFFS | +11.3% |
| | | TOWER | +1.6% | GAPS | +27.3% |
| | | UPOVER_OPEN | +1.8% | PLUMMET | +28.3% |
| | | OPEN | +3.2% | CUSHION | +37.4% |
| | | MULTI | +4.0% | PLUNGE | +39.2% |
| | | QUARRY / HATCHES | +4.0 / +4.3% | LATTICE | **+53.1%** |
| | | **SHORT (guard)** | **+4.5%** | | |

`SHORT` and `MULTI` are the per-search guards and they both regress ~4%: that is the structural cost of a
22nd and 23rd movement in the per-pop list, paid on every pop of every search whether or not anything falls.

### 7.3 Why — measured, after a first explanation that was wrong

**An earlier revision of this section blamed the goal being BELOW the ledge** (`dh = −37.06`, air nodes
f-decreasing, "SHORELINE is the control because its goal is horizontal"). That was wrong and is recorded
here rather than quietly deleted, because the way it was wrong is instructive: the arithmetic was right for a
goal directly below, and it was attached to fixtures whose goals are not. **PLUNGE, CUSHION, GAPS and
SHORELINE all have goals at exactly the START's Y** (20→20, 44→44, 24→24, 200→200) and LATTICE's is 24
blocks ABOVE (24→48). Only PLUMMET (44→4) and CLIFFS (48→0) are goal-below — and they are the two
*smallest* regressions in the group. The heuristic term for a level goal is `+4·(√3−√2) = +1.27` blocks, not
−4: the octile is 3-D and lets the Y recovery ride on triple-axis moves at √3, which `DiagonalAscend`
actually provides. With `W = 2` that is `df = FALL4 + W·dh = 3.16 + 2.55 = +5.7` blocks — the air node is
*dearer* than its parent on four of the six regressing fixtures.

So the question had to be measured, not derived. `LongFallStats` (counts only, armed in the benchmark's
untimed sanity dry run) reports offers, pops, and — the bottom line — **descriptor cells walked by a downward
fall scan, counted identically in both arms**:

| fixture | goal vs start | baseline scanCells | SPLIT scanCells | air emitted | air popped | defer rate | expansions | time |
|---|---|---|---|---|---|---|---|---|
| SHORELINE | level | 20,496 | **507** | 57 | **0** | **1.000** | 28 → 28 | **−82%** |
| CLIFFS | 48 below | 27 | 548 | 4 | 4 | 0.000 | 63 → 67 | +11% |
| PLUNGE | level | 2,766 | 9,430 | 461 | 338 | 0.267 | 230 → 568 | +39% |
| CUSHION | level | 14,171 | 17,790 | 461 | 338 | 0.267 | 230 → 568 | +37% |
| GAPS | level | 13,480 | 11,385 | 452 | 285 | 0.369 | 337 → 622 | +27% |
| LATTICE | 24 above | 33,316 | 33,174 | 1,496 | 860 | 0.425 | 767 → 1627 | +53% |
| PLUMMET | 40 below | 20,996 | 17,338 | 352 | 346 | 0.017 | 175 → 521 | +28% |

**Three separate causes, and they are separable.**

**(a) The deferral only ever works completely on SHORELINE.** Defer rate is 1.000 there and 0.017–0.43
everywhere else. Where the goal is below (PLUMMET) the air node is genuinely f-decreasing and pops at once,
as the original arithmetic said. Where the goal is level or above, the air node is +5.7 blocks dearer than
its parent — but that is a fixed constant, while a route that forces the heuristic to be non-monotone (a
serpentine, a detour, a lattice) makes the frontier's `f` sweep upward by far more than 5.7 blocks, and every
air node created before that sweep passes it is popped. SHORELINE is the exception because it expands 28
nodes for a 28-step plan — a perfectly greedy dive with zero exploration, so no air node ever gets its turn.
**The gate is real but it is ~5.7 blocks wide, and any detour is wider.**

**(b) Node overhead alone accounts for a large regression, and LATTICE proves it in isolation.** Its scan
totals are within 0.4% (33,316 vs 33,174) — the split did essentially *no* less scanning — yet it costs +53%.
That entire regression is 1,496 interns + heap pushes and 860 extra expansions each dispatching 23
movements. On a search with 767 useful nodes, adding 1,496 mostly-dead ones is the cost.

**(c) An implementation confound of mine, and it is large.** The split arm has **no nibble on the fall path
at all**: `Fall`'s fast path is disabled when split (its three jobs are deep-column questions and job 2 hands
back landings up to 14 down, which a depth-3 `Fall` must not emit), and `LongFallLanding` was never given an
equivalent — so its relocated scan runs raw. Measuring the baseline with `-Pnibble=nofall` shows exactly how
much that is worth:

| baseline scanCells | PLUNGE | CUSHION | GAPS | LATTICE | SHORELINE | CLIFFS | PLUMMET |
|---|---|---|---|---|---|---|---|
| nibble ON | 2,766 | 14,171 | 13,480 | 33,316 | 20,496 | **27** | 20,996 |
| nibble OFF | 9,218 | 20,623 | 31,004 | 54,183 | 21,952 | 288 | 30,096 |
| SPLIT | 9,430 | 17,790 | 11,385 | 33,174 | **507** | 548 | 17,338 |

**The split's scan totals land on the NO-NIBBLE baseline**, which is exactly what it is. On PLUNGE that is
the whole story: 2,766 → 9,430 is a 3.4× increase in scanning caused by losing the nibble, not by the design.

> **[Correction, `f9782c4`, later the same day — this paragraph conflates CELLS with TIME.** Scan cells cost
> ~1.3 ns each, so tripling PLUNGE's cells (2,766 → 9,218 on the no-nibble baseline) is ~4.8% of wall clock:
> of the split's +71 µs on PLUNGE the lost nibble is ~9 µs, and the other ~62 µs is the split's own extra
> expansions. Per-node cost does not rise with the two extra movements either — it FALLS 28–57% (PLUNGE
> 801 → 450 ns/node), because air-node pops are cheap; the regression is entirely node COUNT, and
> `split expansions − air nodes popped == baseline expansions` holds exactly on all seven fixtures. The
> confound is real, but it is not "the whole story" on PLUNGE or anywhere else; causes (a) and (b) are.
> `docs/Optimizations/17_splitting_the_fall.md` reads it this way.]**

### 7.3a The finding that reframes the arc

Read the last table again by rows rather than columns. **The depth nibble already cuts fall-scan work by
30–91%** — PLUNGE −70%, GAPS −57%, LATTICE −39%, CLIFFS −91% (288 cells down to **27**) — **and by only 7% on
SHORELINE**, because a 14-cell window skip is nothing against a 197-deep column.

That is the arc's real result, and it contradicts §6.2c's conclusion. The per-job attribution there measured
each job against an all-off baseline, so it consistently understated the field: with all three jobs on, the
field is doing most of the work `LongFall` was designed to do. **The expensive scan the split was built to
eliminate had already been eliminated — everywhere except columns far deeper than the nibble can see.** That
is why the split wins on exactly one fixture and loses on every other: SHORELINE is the only place where
there was still a large scan left to remove.

**The candidate that follows from this is the owner's own earlier proposal, and it was dropped when the
design took the air-node route: iterate the nibble as a STEP rather than a one-shot skip** — read `floorGap`
at `y`, and when it saturates, jump 14 and read again. That covers arbitrary depth at one read per 14 cells,
with no new node, no new mode, no identity risk and no capability loss. On SHORELINE it would turn ~197
reads per doomed cardinal into ~14 (≈ −93%, against the split's −97.5%) — nearly all of the split's only win,
at none of its cost. It is unmeasured and unratified; it is the obvious next experiment.

### 7.4 Both levers refuted

**Lever 1 — `pathing.longFallMinCost` (the premium this design ratified in §3.5).** Raising `g(air)` should
raise `f(air)` and throttle the pops. It does not work, and it is worse than not working:

| P | SHORELINE | PLUNGE | CUSHION | PLUMMET | GAPS | LATTICE | **CLIFFS** |
|---|---|---|---|---|---|---|---|
| 0 | −85% | +43% | +35% | +26% | +24% | +39% | +10% |
| 25 | −83% | +60% | +47% | +39% | +34% | +32% | +82% |
| 100 | −83% | +58% | +46% | +39% | +30% | **+3%** | **+2476%** |
| 200 | −83% | +57% | +45% | +41% | +30% | **+1%** | **+19989%** |

Only LATTICE behaves as the theory predicted. Everything else gets **worse**, because a premium does not stop
an air node popping on a fixture where the fall route is needed — it just makes every fall edge dearer, so
the search explores more alternatives before committing. And on CLIFFS, whose route genuinely requires falls
(fall/walk-only, damage-IMMUNE caps), it is catastrophic: 37 µs → 7.4 ms, a **250×** blow-up at the owner's
intended production setting. That is a finding about the knob itself, independent of the split, and it is why
§3.5's recommended default of 100–200 must not be adopted as written.

**Lever 2 — score the air node from the LEDGE** (`BlockPathfinder.AIR_H_AT_LEDGE`, experimental, default
off). This cancels the f-drop while changing no cost at all, so it looked like the principled fix. It is not:
PLUNGE −4%, CUSHION/PLUMMET/GAPS unchanged, LATTICE +6.5% worse, and **CLIFFS +43%** — the h inflation makes
the search less goal-directed exactly where falling is the route. Refuted.

### 7.5 Capping the phase-2 scan — measured, and DECLINED by the owner

**Owner ruling 2026-09-04: not landing this.** Capping means the bot physically cannot path a fall past the
cap, which is a real capability loss; the suite showing "no regression" only means no fixture exercises the
capability, which is a limit of the suite rather than evidence. `SOFT_SCAN_LIMIT` stays at 384 and the
numbers below are kept as measurement of where the cost lives, not as a proposal.

The split's one real win localises the cost precisely: it is the **unbounded phase-2 soft-landing scan**,
which walks to `SOFT_SCAN_LIMIT` = 384 at the lip of any drop deeper than `maxFall`. SHORELINE's entire
expense is ~197-cell walks to a seabed landing that is then refused. §4.3 already named the cheap
alternative — *"cap the scan depth, a policy constant in the shape of `maxFall`, with no new movement and no
identity risk"* — and the measurement says that alternative is simply better. Full suite, both orders,
against the shipped 384:

| | SHORELINE | CUSHION | LATTICE | FLOOD | every other scenario | PLUMMET |
|---|---|---|---|---|---|---|
| **cap 64** | **−75.8%** | +0.3% | −0.2% | +0.1% | within ±1.5% (noise) | +0.9%, still plannable |
| **cap 32** | **−82.1%** | **−10.1%** | **−7.6%** | −1.3% | within ±1.2% (noise) | **NO PATH** |

No air node, no extra pop, no new movement, no mode, no node-identity risk, and no scenario regresses.

**The cost of the cap is exactly what `PLUMMET` says it is.** At cap 32 the guard fixture stops finding a
route and aborts its own trial with *"PLUMMET did not find a path — the long fall is the ONLY route to the
goal... Do NOT read the rest of this run as a win"*, in both orders. That is the fixture doing precisely the
job §6.1 built it for, on a change §6.1 did not anticipate: a 40-block dive onto hay stops being plannable
at cap 32 and is still plannable at cap 64. Without it, cap 32 would have read as a free −82% + −10% + −8%.

DECLINED (above). What the experiment is still worth: it localises the cost to the deep column and to
nothing else, which is the same place §7.3a's step-iterated nibble attacks — and that one loses no
capability, because a stepped scan still reaches the landing, it just gets there in 1 read per 14 cells.

### 7.6 Stage 3 (removing the depth nibble) was NOT executed, and that is the correct outcome

§6.2 stages the nibble removal on assumption B — "once falls are split there is nothing left for the nibble
to cheapen". That assumption is downstream of a split that is not shipping, so removing the nibble would
delete a measured win in exchange for nothing. A fresh counterbalanced measurement settles it independently
of the split: the nibble is worth −4.5 to −6.5% on the fall-heavy fixtures, the phase-2 cap does NOT erode
that, and SHORELINE's nibble benefit actually RISES under the cap (−1.0% → −5.1%) because a bounded scan
makes the one-read window skip a larger fraction of what remains. The two are complementary
(`PERF-ARC-STATUS.md` §6.2f). The nibble stays. Note also that in the split arm Fall's own fast path is dead **by
construction** rather than by stage 3 — its three jobs are all deep-column questions and a two-read scan has
nothing to prefilter — so stage 3 could never have measured what §6.2 expected it to.

### 7.7 What is left in the tree

Everything is behind flags that default to the pre-arc behaviour, so the shipped planner is unchanged:

| flag | default | what it does |
|---|---|---|
| `MovementRegistry.SPLIT_FALLS` | `false` | the whole split; `false` selects the 21-movement `TIER1` |
| `pathing.longFallMinCost` | `0.0` | the premium; 0 makes the split cost-identical |
| `BlockPathfinder.AIR_H_AT_LEDGE` | `false` | lever 2, refuted |
| `Fall.SOFT_SCAN_LIMIT` | `384` | §7.5's cap, now a mutable arm (`-Psoftscan`) |

Kept rather than reverted because the split is *correct* and the flag is free (one static read, hoisted out
of the cardinal loop), and because §7.3 predicts exactly when it would win: any search whose goal is not
below it. If the heuristic's Y term is ever re-derived from real fall physics rather than the walk rate — the
`physically-derived-costs` invariant says it should be — `dh` shrinks from 37.06 toward 10 and the whole
picture changes. That is the condition under which this is worth re-measuring, and it is a heuristic
question, not a fall question.
