# The Doomed Candidate
*Status: ADOPTED — shipped 2026-09-04; expansions byte-identical on all 12 scenarios; −7.3% on the edit-heavy flood, −6.9% on the persistence guard, −4…−5% on TOWER, BRIDGE, QUARRY and SHORT.*

The [last chapter](20_the_prism.md) was about reading fewer cells. This one is about
a different kind of waste, one that no read count can see: work done on candidates
that the search was always going to throw away.

A\* expands a node by asking every movement to emit its candidates — "from here you
could step to *there*, and it would cost *this much*." Each candidate then goes
through **relaxation**: the search looks up the destination cell's row in its table,
adds the candidate's cost to the current node's `g`, and compares that tentative
total against the `g` the row already holds. If the tentative total isn't smaller,
the candidate is *worse* — some earlier arrival already reached that cell more
cheaply — and it's discarded on the spot.

The problem is the word *then*. By the time a candidate reaches relaxation, the
movement has already paid for it in full: the clearance reads that prove the cell is
enterable, and on the moves that dig or build, the whole break-or-place fold — pricing
the block, recording the planned edit, bookkeeping the scratch. All of that happens
*before* the one comparison that decides whether any of it mattered. On a dense flood,
as the census below shows, three candidates in four lose that comparison.

## Counting the losers

Counting was the first step, and like the [read census](18_measure_everything_again.md)
before it, the counter is a compile-time switch — a `static final` flag read from a
system property at class initialisation, so with it off the JIT erases every hook and
the production loop is untouched. With it on, every candidate that reaches relaxation
is tallied per movement into one of four buckets: it created a **new** row, it
**improved** an existing row, it was **worse**, or it was worse *even at the movement's
loosest base cost* — the constant its cheapest arm charges, before any surcharge. That
last column is the interesting one: it counts the rejections a movement could have
predicted before doing any work at all. The tables below are one steady-state window of
256 searches each, from the design note's census; movements that emitted nothing are
omitted.

**FLOOD** — the warm, edit-heavy flood, 10,001 expansions, partial:

| movement | new | improved | worse | worse at base |
| --- | ---: | ---: | ---: | ---: |
| Traverse | 113,664 | 39,936 | 410,624 | 410,624 |
| Diagonal | 1,024 | 101,376 | 0 | 0 |
| Ascend | 3,022,848 | 104,448 | 2,324,480 | 0 |
| Descend | 0 | 12,288 | **8,380,416** | 8,380,416 |
| Fall | 0 | 0 | 4,615,168 | 4,615,168 |
| Pillar | 16,128 | 2,427,904 | 0 | 0 |
| Parkour | 175,104 | 201,728 | 3,718,144 | 2,842,112 |
| DiagonalDescend | 2,048 | 107,520 | 280,576 | 280,576 |

**QUARRY** — a dig-heavy descent, 2,159 expansions:

| movement | new | improved | worse | worse at base |
| --- | ---: | ---: | ---: | ---: |
| Traverse | 19,712 | 62,720 | 427,008 | 427,008 |
| Diagonal | 20,992 | 152,576 | 0 | 0 |
| Ascend | 311,040 | 240,384 | 449,024 | 0 |
| Descend | 1,024 | 0 | 769,792 | 769,536 |
| Fall | 0 | 0 | 1,112,832 | 1,112,832 |
| Pillar | 3,840 | 313,600 | 0 | 0 |
| Parkour | 65,280 | 134,144 | **3,388,416** | 3,055,104 |
| DiagonalDescend | 0 | 0 | 390,144 | 390,144 |

**SPIRAL** — a spiral ramp climb, 342 expansions:

| movement | new | improved | worse | worse at base |
| --- | ---: | ---: | ---: | ---: |
| Traverse | 13,824 | 21,504 | 35,072 | 35,072 |
| Ascend | 8,960 | 35,840 | 0 | 0 |
| Descend | 0 | 0 | 39,424 | 39,424 |
| Pillar | 7,680 | 16,896 | 20,992 | 0 |

The summary line, from the same census: **on FLOOD, 76% of emitted candidates are
worse, and 84% of those were detectable at the loose base bound alone; QUARRY 83% and
88%; SPIRAL 48% and 78%.** Two structural facts sit in the tables:

- **Ascend's build arm and Pillar are zero in the last column.** Both place a block,
  and the place fold costs at least 6 ticks — more than the spread in `g` between
  successive arrivals at the same cell. So the loose base bound never fires for them;
  only a tight bound that *includes* the place cost can. Ascend's 2.3 million `worse`
  candidates on FLOOD are exactly what such a bound catches.
- **Descend's `worse` is the single largest bucket** — 42% of FLOOD's, and its base
  column equals its worse column almost exactly. A buried cell is reached five ways
  (four Descends from its neighbours and one MineDown from above), and every one of
  them charges the same break for the same block. Four of the five are doomed the
  moment they are emitted.

And one fact about what the tables *don't* fix: Fall and Parkour together hold 42% of
FLOOD's `worse`, and for reasons that come later, neither is probed.

## Ask before you pay

The mechanism is a single question the candidate sink can now answer:

```java
// Could a candidate at (x, y, z) whose final cost is AT LEAST minCost
// still be accepted? true obliges nothing; false means "skip the rest".
boolean canImprove(int x, int y, int z, float minCost) {
    int row = nodes.find(key(x, y, z, mode));      // lookup only — creates nothing
    return row < 0 || currentG + minCost < nodes.g[row];
}
```

A movement that (a) knows its destination cell before its expensive tail and (b) can
name a true lower bound on the candidate's final cost asks this *first*, and skips the
tail when the answer is no. The default implementation answers `true`, so every
passive sink — the diagnostics, the test doubles — is untouched, and a `true` answer
obliges nothing: the movement runs exactly the path it always did and calls `accept`
as before.

The lookup is the [same open-addressed probe](04_custom_hash_map.md) relaxation
itself uses — the same hash finaliser, the same linear walk — with one difference: it
never inserts and never grows. And the probe is not an *extra* lookup on the skip
path. Relaxation would have done that same probe a moment later, so a skipped
candidate has simply had its one lookup hoisted; only a candidate that survives the
probe pays a second, cache-hot lookup when it reaches relaxation for real.

Two details keep the no-skip path free. First, where a bound needs a block
descriptor — Descend has to read the cell it would step into to know whether a break
is in the price — the descriptor it read for the bound is threaded straight into the
fold, so the survivor pays no extra read. Second, the whole thing sits behind one
flag: turned off, every probe answers `true` and the loop is the historical
per-candidate read path, which is what makes the flag the A/B oracle. The in-game
trace forces the same `true`, so a trace dump still shows every candidate the old
search would have shown.

## Why it is exact

An optimisation that skips work has to argue that the skipped work would have
produced nothing. Here the argument has four parts, and the design review insisted on
all four being written down before the measurement was believed.

1. **The reject is relaxation's own.** Every probe site's `minCost` is a proven lower
   bound on every cost that site can emit for that cell, and IEEE float addition is
   monotone in each finite argument. So `currentG + minCost >= g[row]` implies
   `currentG + cost >= g[row]` — the exact comparison relaxation would have made,
   formed the same way. The strict `<` in the probe mirrors the `>=` in the reject.
2. **The row can only get harder to beat.** Between the probe and the would-be
   relaxation, `g[row]` can only *decrease* — an earlier candidate of the same pop
   improving the same row — which only strengthens a `no`.
3. **Row creation is unchanged.** An absent row answers `true`, so a first visit runs
   the full path and is interned by the same call, in the same order, with the same
   index it always got. And no row was ever created for a doomed candidate before:
   a fresh row starts at `+inf` and is therefore *always* an improvement, so the set
   of rows created equals the set of accepted first visits, probe or no probe.
4. **Nothing leaks between candidates.** Every movement arm opens by resetting its
   edit scratch, and the one lazily-computed per-pop fact (the break stance
   multiplier) is a function of the node's own column, so *which* candidate triggers
   it first is invisible.

Together those mean the row indices, the parent links, the heap push order and the
edit-pool take order are all identical — which is what "byte-identical" means in the
status line. Every cost in the system is a base plus non-negative surcharges, and the
configuration validator clamps every configurable price to zero or above, so a
mis-configured file cannot make a base bound invalid either.

The flip side is stated just as plainly in the design note: **a wrong bound is a
silent behaviour change.** A skipped candidate that *would* have improved its row
produces no error, no log line, just a slightly different path. The guard is the
byte-identical-expansions check across all twelve scenarios, and the oracle is the
flag.

## Where it fires, and where it must not

The rule for a probe site has three clauses: the destination must be a pure function
of the node and the direction *before* the tail; the bound must be a true lower bound;
and no *later* candidate may depend on the skipped tail's verdict. Seven movements
passed.

| movement | probe site | bound |
| --- | --- | --- |
| MineDown | before the scratch reset | base, plus the break cost when the floor is solid and breakable |
| Descend | the fold path only | base, plus the break cost when the new feet cell is solid and breakable |
| Pillar | before any read of the tail | base, plus the place cost unless the cell already has a floor |
| Ascend | the build arm only | base plus the place cost |
| Diagonal | before any read beyond the resident prism | base |
| DiagonalParkour | just before the arc verification | run-up plus the air cost for the gap plus the commit penalty |
| Traverse | the fold path and the bridge arm | see below |

Two of those rows carry a story. **Ascend probes only its build arm** — the arm that
places a block to make a step — because the standable arm's tail is nearly free and a
probe before it would cost more than it saved. **Traverse has the two-destination
column rule.** A flat step can land in one of two cells — the target cell, or the cell
above it via step-assist — and the flat arm only `continue`s when it *emits*; an
invalid arm falls through to the step-assist arm. So a single arm can never be skipped
alone: the column is skipped only when *neither* destination can improve. And even
that pair of probes lives on the fold path only. Putting it before the flat arm would
put roughly eight cold probes in front of an arm that does zero reads — a certain
regression on the plain-terrain guards.

Then the two that were declined, both for the third clause.

**Fall.** A fall's landing cell is not known until the scan is over — and it keeps
moving *after* every point a probe could sit. Water floats the landing up; a carried
soft-landing block that lands on top raises it by one; the column walk can divert to a
hang at a cell found by a different scan entirely. No probe on the cell the scan
*expects* to land in can rule any of those out, so there is no exact probe point. Fall
holds close to a quarter of FLOOD's `worse` and it stays unprobed until it has a destination
that stands still.

**Parkour.** Parkour's direction loop remembers whether it *emitted* a landing, and a
direction that saw a gap but emitted nothing arms the *offset* tier — the jumps that
land a cell to the side. Skipping a landing's verification because it can't improve
would leave that flag unset, and the offset tier would run — and could be accepted —
where it never would have before. That is a behaviour change, silent, exactly the kind
the status line promises not to make. The probe is exact only with an extra conjunct
("and none of the up-to-four offset landings can improve at their own costs"), which
was not built in this cut.

The fluid family, Climb, ExitWater and the rest were declined for a cheaper reason:
one to three reads after the destination is known, against a cold probe that costs
about three to five hot resolves. There is nothing there to skip.

## The scoreboard

Measured one arm per JVM, order-counterbalanced G H H G — the baseline, the probe, the
probe again, the baseline again — two runs per arm, µs per operation. This is the one
chapter that shows the raw runs beside the means, because the order matters: read the
G columns against each other and the H columns against each other, and the run-order
drift the [protocol chapter](18_measure_everything_again.md) warned about is visible
in the table itself.

| scenario | G run 1 | H run 1 | H run 2 | G run 2 | G mean | H mean | Δ |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| FLOOD | 16,969.3 | 15,587.4 | 15,644.0 | 16,723.7 | 16,846.5 | 15,615.7 | **−7.3%** |
| TOWER | 64.0 | 59.9 | 60.9 | 63.4 | 63.7 | 60.4 | **−5.2%** |
| BRIDGE | 40.2 | 36.4 | 41.2 | 40.9 | 40.5 | 38.8 | −4.3% |
| SPIRAL | 201.8 | 204.0 | 202.9 | 200.0 | 200.9 | 203.5 | +1.3% (in spread) |
| QUARRY | 2,875.7 | 2,728.2 | 2,730.5 | 2,831.3 | 2,853.5 | 2,729.3 | −4.4% |
| CLIFFS | 30.0 | 30.4 | 29.8 | 29.4 | 29.7 | 30.1 | +1.5% (in spread) |
| OPEN | 24.9 | 24.7 | 24.2 | 24.6 | 24.7 | 24.5 | −1.1% |
| SHORT — the cold-start guard | 16.3 | 15.4 | 15.5 | 16.0 | 16.1 | 15.4 | −4.5% |
| MULTI — the persistence guard | 293.6 | 264.2 | 270.9 | 281.5 | 287.5 | 267.6 | **−6.9%** |

The wins land where the tails carry folds — FLOOD, QUARRY and TOWER, which is
Descend, MineDown, Ascend and Pillar doing what the census said they would. SPIRAL
and CLIFFS are inside their run spread: SPIRAL's `worse` is mostly Descend's, which
does fire, but its search is 342 pops up a ramp with few second arrivals, so there is
little to skip.

The guards deserve a sentence, because on paper they should have lost. A tiny search
is mostly first visits, and a first visit is the *paying* kind of probe: the row is
absent, the answer is `true`, and the candidate then pays its normal lookup at
relaxation too. SHORT and MULTI still came out −4.5% and −6.9%, and the reason is
where the probes *aren't*: the flat walking arms never probe at all, so a plain walk
pays nothing and the guards only see the savings from the few folds they do carry.

Against the morning baseline this arc has been measuring from, the arc's status log
puts FLOOD at −25.7%, QUARRY at −41.6% and SPIRAL at −35.5% after this change — the
edit-heavy shapes now a quarter to two fifths below where the day started.

## What is still on the table

The census is honest about the remainder. Fall and Parkour hold 42% of FLOOD's `worse`
candidates and neither has an exact probe point today; Fall needs a landing cell that
stops moving, Parkour needs the offset conjunct. A second wave of cheaper sites —
WalkOff, the diagonal vertical pair, the macro k-probes — is exact but low-yield, and
waits on a census showing a real `worse` share on a scenario that matters. And on the
accept path there is one hot re-probe left: a survivor looks its row up twice, once to
ask and once to relax. A one-entry memo of the last probe would collapse that to a
single predictable compare. It is unmeasured, and it wasn't needed for this cut.

What *was* needed next was something the census could not see at all. Every pop
calls twenty-one movements through one interface, and every one of those calls has
been megamorphic since the day the third movement was written. The
[next chapter](22_straightening_the_dispatch.md) applies the oldest lesson in this
series to the top of the search loop.
