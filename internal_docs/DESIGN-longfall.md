# DESIGN — the Fall / LongFall split

**Status: DRAFT, nothing implemented.** Supersedes `DESIGN-air-nodes.md` (deleted 2026-09-03), which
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
