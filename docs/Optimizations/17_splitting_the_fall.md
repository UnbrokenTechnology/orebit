# Splitting the Fall
*Status: REFUTED — built and measured 2026-09-04; correct and green, cost-identical at its default; one −82% win against +4…+53% everywhere else; ships default-off.*

The [depth-nibble chapter](09_depth_nibbles.md) ended with a modest win and a large one: a
nibble answering "how far down is the floor?" bought about −4% on fall-heavy scenarios, and
its sibling answering "how far up is this run uniform?" erased three quarters of the cuboid
extraction bill. This chapter goes back to the modest half, asks what it is actually *for*,
and then builds, measures and rejects the design that was supposed to make it unnecessary.

It is the first chapter in this series about an arc that lost. [Measure Everything](08_measure_everything.md)
recorded five convincing ideas that measured slower; those were afternoons. This one was a
design review, an overnight build, seven new fixtures and two rescue levers — same verdict.
The design's reasoning is kept, because what it got wrong is the useful part.

## Where a fall's cost really is

When the search pops a node on solid ground, every movement gets a turn to emit candidates.
The Fall movement's turn is expensive in a particular way: for each of the four cardinal
neighbours it scans *down* the column until it finds a landing. Phase one runs to the bot's
maximum survivable drop, sixteen cells; if the lip is deeper, phase two carries on looking
for something soft — water, hay — to a limit of 384 cells (design note §1; the constant is
still 384 in the shipped tree). Most of those scans are thrown away: the landing is refused
as lethal, or accepted and never sits on the path. Three fixtures price that waste:

| Fixture | Shape | What the scan costs |
| --- | --- | --- |
| GAPS | islands over a 24-deep void | ~16 reads per cardinal, every one refused |
| PLUNGE | 1-wide ridge, 20-deep hard drop, mortal bot | ~19 reads per cardinal, refused by the softness gate |
| CUSHION | the same ridge, 40-deep drop onto hay | ~40 scan reads plus a 40-cell verify walk, accepted |

On PLUNGE that is roughly 230 pops × 2 doomed cardinals ≈ 460 full descents per search,
none contributing to the route (design note §1). The nibble makes those descents cheaper;
the arc's first question was whether that is the right thing to make cheaper.

## The nibble, re-measured — and the run that lied

Paired runs, both orders, over CLIFFS, TOWER, OPEN, SPIRAL and the two guards, every
non-flat delta re-run as pinned fresh-JVM pairs (status record §6.2a):

| Scenario | Suite Δ | Pinned Δ, both orders | Verdict |
| --- | ---: | ---: | --- |
| TOWER | −4.2% | **−3.68%** (−3.32 / −4.04) | real, sign-stable |
| CLIFFS | −0.4% | — | position artifact (below) |
| OPEN | +0.45% | +3.29 / −0.94 | sign flips → noise |
| SPIRAL | +0.77% | −0.98 / +3.33 | sign flips → noise |
| SHORT — the cold-start guard | −1.1% | +0.92 / −0.27 | sign flips → noise |
| MULTI — the persistence guard | −1.3% | — | inconsistent → noise |

CLIFFS is the set-piece. Arm A read 34.498 µs against 37.975 — a clean −9.2% on the very
scenario the nibble was aimed at, error bars nowhere near touching. Arm B, the same builds
in the opposite order, read 35.027 against 38.234: the **same 9.2%, inverted**. Whichever
build ran *second* cost about 38.1 µs and whichever ran *first* about 34.8 — a +9.6%
position effect around a true worth of −0.4% (status record §6.2a). A single-order run
would have reported a 9% win that does not exist. Hold on to that number; the
[next chapter](18_measure_everything_again.md) is about it.

The real win, TOWER, inverts the design premise. The nibble's reject fires when the first
standable cell is three or more below. TOWER is the open-air pillar cone from
[the macro chapter](07_cuboid_macro_movements.md), where nearly every expansion stands over
deep air, so the reject fires on almost every pop; CLIFFS is terraced, a landing nearly
always exists inside the window, and the extra read is simply paid. **The floorGap nibble
is an open-air rejector, not a cliff optimizer** (status record §6.2a).

## Three questions wearing one field

The nibble had been defended as one number. It is three branches: job 1, `fg == 0`, "is
the cell one below standable?" — one bit; job 2, `0 < fg < 14`, "*where* is the first
standable cell?" — a coordinate, four bits; job 3, `fg == 14`, "nothing standable within
fourteen?" — one bit. Each measured alone against an all-off baseline, four arms per JVM,
order counterbalanced (status record §6.2c):

| Fixture | Job 1 (1 bit) | Job 2 (4 bits) | Job 3 (1 bit) |
| --- | ---: | ---: | ---: |
| GAPS | +1.30% | +0.67% | **−13.31%** |
| FLOOD | +0.46% | −1.15% | **−2.74%** |
| TOWER | −0.28% | −1.40% | −1.52% |
| CLIFFS | **−3.41%** | +0.66% | +0.94% |
| PLUNGE | −1.34% | −0.68% | **−6.16%** |
| CUSHION | −0.39% | +1.44% | **−4.90%** |

Job 2 — the only one that needs four bits — has never won anywhere; its best is −1.4%. And
it provably cannot do the one thing that would justify it. The softness gate that refuses a
lethal landing is

$$
(\text{depth} - \text{safeFall}) \times m > (\text{maxFall} - \text{safeFall})
$$

and job 2 fires only for `fg < 14`, so its worst case is $(14-3) \times 1.0 = 11$ against
a budget of $16-3 = 13$. Eleven is never greater than thirteen, and a softer landing
($m<1$) only widens the margin. A hard landing inside the nibble's window is *always*
accepted; every lethal reject sits at `fg ≥ 14`, which is job 3 (status record §6.2c). Job
3 pays, and decays as columns deepen — −6.16% on PLUNGE's 20-deep drop, −4.90% on CUSHION's
40-deep one — because it skips a fixed fourteen cells. QUARRY is recorded as unresolved:
all three jobs read positive, yet the whole fast path measured −1.68%, below what a 4.2 ms
fixture with ~1% error bars can resolve (the per-job commit).

The conclusion drawn from that table: the nibble is optimising the wrong thing. The scan
should not be made *cheaper*. It should not be *run*.

## The design: don't make the scan cheaper, don't run it

Three parts (design note §3). **Bound Fall at three**: drops of two or three cells are the
region where fall damage is provably zero whatever the bot lands on, so the landing never
needs reading; Fall's scan becomes at most three reads. **Defer everything deeper behind an
air node**: a new movement emits a node at `(x, y−4, z)` in a new "falling" mode — the cell
occupied after dropping four blocks — without scanning; the only movement that can leave a
falling node runs the full scan when that node is *popped*. The mode bit was free (two of
four values unused), so an air cell and a bridged solid cell at the same coordinates stay
distinct rows. **Let the heuristic gate the pop**: at `y−4` the node carries the Y term, so
a goal below makes it attractive (it pops, and the scan was worth doing) while a level or
higher goal leaves it in the open set, unscanned. Emission drops to a fixed four reads —
against 19–44 today and up to 384 — leaving nothing for the nibble to cheapen (§3.3).

One as-built deviation matters (design note §7.1): the air node never reaches the executed
plan, because the follower dispatches on movement identity and an air waypoint would have
been indistinguishable from a real standing position — the bot would have tried to stand in
mid-air. Reconstruction elides every falling row and reports the merged edge as a single
Fall. The whole thing was correct and green before a single timing run.

## The result: one win, and a graveyard

Full 22-scenario suite, premium at zero (at which the split is cost-identical to the
unsplit planner by construction — a pure performance comparison), nibble on, both orders,
mean of the two (design note §7.2):

| Large win | | Neutral | | Large loss | |
| --- | ---: | --- | ---: | --- | ---: |
| SHORELINE | **−81.8%** | SWIM1X1 | +0.1% | SPIRAL | +7.6% |
| FLOOD | −3.4% | SETUP_MACRO | +0.7% | CLIFFS | +11.3% |
| | | TOWER | +1.6% | GAPS | +27.3% |
| | | UPOVER_OPEN | +1.8% | PLUMMET | +28.3% |
| | | OPEN | +3.2% | CUSHION | +37.4% |
| | | MULTI — persistence guard | +4.0% | PLUNGE | +39.2% |
| | | QUARRY / HATCHES | +4.0 / +4.3% | LATTICE | **+53.1%** |
| | | **SHORT — cold-start guard** | **+4.5%** | | |

SHORELINE is the deep-ocean water-refusal guard — a one-wide highway over a hundred-deep
sea, where every pop probes cardinals that scan ~197 cells to a seabed landing that is then
refused. It is the fixture the design was built for and it won by four fifths. Everything
that actually falls got worse, and both guards regressed about 4%: the structural cost of a
22nd and 23rd movement in the per-pop list, paid on every pop whether or not anything falls
(design note §7.2).

## Why — after a first explanation that was wrong

The first explanation was that the goal sits *below* the ledge. The arithmetic is clean:
the heuristic charges vertical distance at the walk rate — 4.633 ticks per block times a
greedy weight of 2.0, or 9.27 per block — while a fallen block costs 2.5. An air node four
blocks down carries $\Delta g = +14.6$ against $\Delta h = -37.06$: its $f$ *drops* by
about 22 and it pops at once, deferring nothing (status record §6.2f).

Right for a goal directly below; attached to fixtures whose goals are not. PLUNGE, CUSHION,
GAPS and SHORELINE all have goals at the start's own height (20→20, 44→44, 24→24, 200→200),
and LATTICE's is 24 blocks *above*. Only PLUMMET and CLIFFS are goal-below — the two
smallest regressions in the group. For a level goal the term is
$+4(\sqrt{3}-\sqrt{2}) = +1.27$ blocks, not −4 (the octile is three-dimensional); with the
weight, $\Delta f = +5.7$ blocks, so the air node is *dearer* than its parent on four of the
six regressing fixtures (design note §7.3). The story had to be instrumented — counts only,
the bottom line being descriptor cells walked by a downward scan, counted identically in
both arms (design note §7.3):

| Fixture | Goal vs start | Baseline scan cells | Split scan cells | Air emitted | Air popped | Defer rate | Expansions | Time |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| SHORELINE | level | 20,496 | **507** | 57 | **0** | **1.000** | 28 → 28 | **−82%** |
| CLIFFS | 48 below | 27 | 548 | 4 | 4 | 0.000 | 63 → 67 | +11% |
| PLUNGE | level | 2,766 | 9,430 | 461 | 338 | 0.267 | 230 → 568 | +39% |
| CUSHION | level | 14,171 | 17,790 | 461 | 338 | 0.267 | 230 → 568 | +37% |
| GAPS | level | 13,480 | 11,385 | 452 | 285 | 0.369 | 337 → 622 | +27% |
| LATTICE | 24 above | 33,316 | 33,174 | 1,496 | 860 | 0.425 | 767 → 1627 | +53% |
| PLUMMET | 40 below | 20,996 | 17,338 | 352 | 346 | 0.017 | 175 → 521 | +28% |

Three separable causes.

**The deferral only works completely on SHORELINE** — defer rate 1.000 there, 0.017–0.43
everywhere else. The +5.7-block gate is real but fixed, and any route that makes the
heuristic non-monotone — a serpentine, a detour, a lattice — sweeps the frontier's $f$
upward by far more, popping every air node created before the sweep passes; SHORELINE
expands 28 nodes for a 28-step plan, a perfectly greedy dive (design note §7.3). As a
model: the gate is 26 ticks, racing the heuristic's *underestimate* of the route — LATTICE
72 ticks (defer 0.425), GAPS 330 (0.369), PLUNGE 805 (0.267) (the instrumentation commit).

**Node overhead alone is a large regression, and LATTICE proves it in isolation.** Its scan
totals are within 0.4% of baseline — no less scanning — yet it costs +53%: 1,496 node
interns and heap pushes plus 860 extra expansions, each dispatching 23 movements (design
note §7.3). The identity *split expansions − air nodes popped = baseline expansions* holds
exactly on all seven fixtures: every added expansion is a popped air node, and on CUSHION
18 of 338 yield an edge (the instrumentation commit).

**An implementation confound, real but smaller than it looked.** The split arm had no
nibble on its fall path, so its scan totals land on the no-nibble baseline (design note
§7.3). The first write-up called that "the whole story" on PLUNGE; the follow-up corrected
it: scan cells cost ~1.3 ns each, so tripling PLUNGE's cells is ~9 µs of the split's +71 µs.
Per-node cost actually *fell* 28–57% (air-node pops are cheap); the regression is entirely
node count (the instrumentation commit).

The generalisable lesson is a heuristic lesson, not a fall lesson: **a deferral only pays if
the deferred node is not popped, and what decides that is the heuristic, not the movement.**
Before deferring anything behind a node, check the sign of $\Delta h$ (status record §6.2f).

## Both levers, refuted

The first lever is the premium the design itself ratified — a behavioural floor on the air
node so an immune bot cannot cliff-dive for free. Raising $g$ should throttle the pops
(design note §7.4):

| Premium | SHORELINE | PLUNGE | CUSHION | PLUMMET | GAPS | LATTICE | CLIFFS |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 | −85% | +43% | +35% | +26% | +24% | +39% | +10% |
| 25 | −83% | +60% | +47% | +39% | +34% | +32% | +82% |
| 100 | −83% | +58% | +46% | +39% | +30% | **+3%** | **+2476%** |
| 200 | −83% | +57% | +45% | +41% | +30% | **+1%** | **+19989%** |

Only LATTICE behaves as predicted. A premium does not stop an air node popping where the
fall route is *needed*; it makes every fall edge dearer, so the search explores more first.
On CLIFFS, whose route requires falls, it is catastrophic — 37 µs to 7.4 ms, **250×**, at
the setting proposed as the production default (design note §7.4).

The second lever scores the air node's heuristic from the *ledge*, cancelling the $f$-drop
at no cost — the principled fix, on paper. PLUNGE −4%, CUSHION/PLUMMET/GAPS unchanged,
LATTICE +6.5% worse, CLIFFS +43%: inflating $h$ makes the search less goal-directed exactly
where falling is the route (design note §7.4). A third knob, the ledge-to-air distance at
4/8/16, confirmed the gate model exactly (LATTICE's popped air nodes 860 / 514 / 19) but
rescued nothing: emission cost scales with distance, and 4 was best on six of eight
fixtures (the knob-sweep commit).

## The finding that reframes the arc

Read the confound by rows instead of columns (design note §7.3a):

| Baseline scan cells | PLUNGE | CUSHION | GAPS | LATTICE | SHORELINE | CLIFFS | PLUMMET |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| nibble on | 2,766 | 14,171 | 13,480 | 33,316 | 20,496 | **27** | 20,996 |
| nibble off | 9,218 | 20,623 | 31,004 | 54,183 | 21,952 | 288 | 30,096 |
| split | 9,430 | 17,790 | 11,385 | 33,174 | **507** | 548 | 17,338 |

The depth nibble already cuts fall-scan work by 30–91% — PLUNGE −70%, GAPS −57%, LATTICE
−39%, CLIFFS −91% — and by only 7% on SHORELINE, where a fourteen-cell skip is nothing
against a 197-deep column. **The expensive scan the split was built to eliminate had
already been eliminated — everywhere except columns far deeper than the nibble can see**,
which is why the split wins on exactly one fixture (design note §7.3a).

## The cap that would have won, and why it isn't shipping

The one win localises the cost precisely: the unbounded phase-two scan. The design's own
rejected-alternatives section had named the cheap fix — cap the scan depth, a policy
constant with no new movement and no identity risk. Full suite, both orders, against the
shipped 384 (design note §7.5):

| Cap | SHORELINE | CUSHION | LATTICE | FLOOD | Every other scenario | PLUMMET |
| ---: | ---: | ---: | ---: | ---: | --- | --- |
| 64 | **−75.8%** | +0.3% | −0.2% | +0.1% | within ±1.5% (noise) | +0.9%, still plannable |
| 32 | **−82.1%** | **−10.1%** | **−7.6%** | −1.3% | within ±1.2% (noise) | **no path** |

Nothing regresses. And PLUMMET — the guard fixture built before any timing run, in which a
40-block dive onto hay is the *only* route to the goal, so a silently non-emitting split
would fail loudly — aborted its own trial at cap 32, in both orders. Built to catch one
false win, it caught an unrelated capability loss; without it, cap 32 would have read as a
free −82% / −10% / −8%. Build the loud fixture before the measurement (status record §6.2f).

The owner declined the cap: the bot physically cannot plan a fall past it, a capability loss
no fixture in the suite can see, so "no regression" says only that no fixture exercises the
capability. The limit stays at 384 (design note §7.5). A configurable version was proposed
alongside it and is, as of this writing, recorded rather than ratified.

## The nibble, measured against the cap

Nibble on versus off at each cap, counterbalanced, negative meaning the nibble pays for
itself (status record §6.2f):

| | PLUNGE | CUSHION | GAPS | PLUMMET | FLOOD | SHORELINE | CLIFFS | SHORT |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| at cap 384 | −4.8% | −6.4% | −4.5% | −6.0% | −6.5% | −1.0% | +0.8% | **+1.4%** |
| at cap 64 | −5.8% | −5.5% | −4.5% | −6.2% | −1.8% | **−5.1%** | +0.1% | **+1.0%** |

The nibble pays, the cap does not erode it, and SHORELINE's benefit *rises* under the cap
because a bounded scan makes the one-read skip a larger fraction of what remains. It costs
a real +1.0–1.4% on the cold-start guard — one extra read on every pop that never falls.
The first version of that table was single-order and wrong by enough to invert the verdict:
CLIFFS −10.3%, GAPS −13.5%, PLUNGE −14.8%, CUSHION −13.8%; reversing the order flipped all
four to *positive* (+11.9%, +4.4%, +5.2%, +1.0%). The position effect in this suite is about
ten percentage points, twice the ±5% the protocol had assumed (status record §6.2f). Every
number above is the mean of both orders; the [next chapter](18_measure_everything_again.md)
is about what that does to the protocol.

## The scoreboard

| Candidate | Sounded like | Measured | Verdict |
| --- | --- | ---: | --- |
| The Fall / air-node split | stop running the scan | **−82% SHORELINE; +4…+53% everywhere else** | refuted |
| Behavioural premium on the air node | throttle the pops | CLIFFS **250×** slower at the proposed default | refuted |
| Score the air node from the ledge | cancel the $f$-drop | CLIFFS +43%, LATTICE +6.5% | refuted |
| Ledge-to-air distance 8 / 16 | fewer pops | 4 best on 6 of 8 | refuted as a rescue; kept as a model |
| Scan cap 64 | bound the deep column | **−75.8% SHORELINE**, nothing regresses | wins — **declined**, capability |
| Delete the depth nibble (stage 3) | freed bits | not run | correctly not run |
| The nibble itself | cheaper scans | −4.5…−6.5% fall-heavy; +1.0–1.4% SHORT | **stays** |

Everything the arc built sits behind flags defaulting to pre-arc behaviour, so the shipped
planner is unchanged (design note §7.7). The code is kept because the analysis predicts
exactly when it would win: if the heuristic's Y term is ever re-derived from real fall
physics instead of the walk rate, $\Delta h$ shrinks from 37 toward 10 and the picture
changes. That is a heuristic question, not a fall question.

The candidate that follows from the reframing is the one the design walked past: iterate
the nibble as a *step* — read the gap at the lip, and when it saturates, jump fourteen and
read again. One read per fourteen cells, arbitrary depth, no new node, no capability loss;
on SHORELINE, ~197 reads per doomed cardinal become ~14, about −93% against the split's
−97.5%. It is unmeasured (design note §7.3a) — and given how this chapter went, that is the
only honest word for it.

## Sources

- *design note* — `internal_docs/DESIGN-longfall.md` (§1, §3, §7.1–§7.7; §7 was written on
  branch `longfall-arc` and is carried on `core` with this chapter, with §7.3's confound
  paragraph annotated from `f9782c4`). *status record* — `internal_docs/PERF-ARC-STATUS.md`:
  §6.2a–§6.2c on `core`, §6.2f on `longfall-arc`.
- *the per-job commit* `1c5275c`; *the instrumentation commit* `f9782c4`; *the knob-sweep
  commit* `8cc9ff6`. Scan limit 384: `Fall.java` on `core`, `SOFT_SCAN_LIMIT`. The branch: 7
  commits, 21 files, ~2,200 lines added (`git diff --stat core...longfall-arc`).
