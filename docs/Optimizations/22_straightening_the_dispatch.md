# Straightening the Dispatch
*Status: ADOPTED — shipped 2026-09-04; expansions byte-identical on 11 of 11 shape scenarios; −1…−7% across the suite, and the arc's close: the edit-heavy flood 29% and the dig-heavy quarry 44% below the morning baseline.*

The [first chapter](01_block_reading.md) of this series spent its biggest single win
on a Java detail. Reading a block through Minecraft's palette went through a method
with four possible implementations, and the JIT — which inlines a call site with one
or two receivers and gives up past that — could only ever *dispatch* it. Switching on
the concrete palette type, so that each branch called one known class, took a block
read from 600 nanoseconds to under ten. "Avoiding megamorphism" was §4 of that page,
and it produced a 62× speedup.

Then, for a year, the search loop at the heart of the pathfinder did the same thing
on every single node it expanded. Twenty-one movements implement one `Movement`
interface, they live in a list, and the loop walked the list:

```java
for (Movement m : TIER1) {
    m.candidates(ctx, x, y, z, relaxer);   // one call site, 21 receivers
}
```

One call site, twenty-one possible receivers. Same disease as chapter 1; and, it turns
out, a second infection nobody had noticed underneath it. This chapter is the cure for
both, the honest reason the cure is worth single-digit percent rather than another 62×,
and the number the whole six-chapter arc was working toward: what a search costs in
the live game now.

## Four mechanical changes, all byte-identical

**1. Unroll the loop.** The list walk is replaced by twenty-one direct calls, in
exactly the registry's order — Traverse, Diagonal, Ascend, Descend, Fall, Pillar,
MineDown and on down to DiagonalDescend — and the singletons themselves are typed as
their concrete classes rather than as the interface:

```java
relaxer.move = 0; TRAVERSE.candidates(ctx, x, y, z, relaxer);
relaxer.move = 1; DIAGONAL.candidates(ctx, x, y, z, relaxer);
relaxer.move = 2; ASCEND.candidates(ctx, x, y, z, relaxer);
// ... 18 more, one statically-bound call site per class
```

Every site now has one receiver, its class is final, and the JIT binds it statically
and inlines what it likes. The order is load-bearing — it is the tie priority between
equal-cost moves, and the row's movement index feeds path reconstruction and the
trace — so a parallel array of the twenty-one singletons exists purely to be
compared against the registry by a test. Adding a movement is now four edits, and
the test fails until all four agree.

**2. One sink, in production.** The movements hand their candidates to a
`CandidateSink`, and the search's relaxer is the implementation that matters. But it
was not the *only* one. A root-node diagnostic — the line in the log that decomposes
every candidate's cost from the start cell — ran on every in-game search through its
own sink class, and the failure explainer used a third, a lambda. That is what the
JIT sees: from the first search of the JVM's life, every `accept` site inside the
movements — more than fifty of them — had two receiver classes, so each carried a
type guard; and the first search that *failed* loaded the third and made every one
of those sites megamorphic for the rest of the process. The log text never changed,
so nothing looked wrong.

The fix keeps both diagnostics and deletes both sinks. The relaxer gains a *passive
mode*: a listener field, null throughout the search loop, that its accept overloads
check first and hand the candidate to, returning before relaxation touches anything.
The probe from the [last chapter](21_the_doomed_candidate.md) is made to answer
`true` for the duration by setting the current `g` to negative infinity, so the
movements emit exactly what the old always-`true` sinks saw. The check costs one
loop-invariant, always-false-in-search field test at each site — the same price as
the type guard the second class used to cost, without the guard's deoptimisation
cliff. There is now exactly one implementor in the production tree, and the
interface's documentation says so in bold, because the property is load-bearing and
invisible.

**3. Store the heuristic.** Each pop re-evaluated the heuristic for the popped cell to
drive the closest-approach bookkeeping. But relaxation had already computed that
exact value when it wrote the row's `f`. So `h` is stored beside `f` and `g`, and the
pop reads it back. One rule travels with that field: `h` is *never* derived as
`f − g`. Float rounding makes that a different number, and a different number changes
which node counts as "closest" on a budget-hit partial path.

**4. Pack the heap key.** The open set orders nodes by smallest `f`, ties broken
toward the larger `g` ([chapter 6](06_fewer_nodes.md)'s dive-at-the-goal rule), and
it kept those as two parallel `float` arrays beside the row array, so every sift did a
float compare, an equality test, and a second compare. The two floats are now one
`long`: a monotone float-to-integer map of `f` in the high word, and `0x7FFFFFFF`
minus the same map of `g` in the low word, so that "smaller `f`, ties to larger `g`"
is a single signed integer compare. The written proof covers the corners — `−0.0` is
folded onto `+0.0` by adding `0f` before the bit cast, so the two zeros compare equal
exactly as they do under `==`; the low word cannot overlap the shifted high word; and
NaN provably never reaches the heap, because `g` is a sum of finite non-negative
costs and `h` is finite arithmetic over coordinates. A twenty-million-pair randomised
check agrees with the proof.

All four are mechanical. Eleven of eleven shape scenarios match the previous build
expansion for expansion, and the test suite is green with two new tests.

## The packing that was flat in chapter 8 — and what this one is not

[Chapter 8](08_measure_everything.md)'s scoreboard has a row that reads *Heap key
packing — flat — reverted (simpler code wins)*. The reader is owed a reconciliation.

That experiment packed a different pair: the row index and the score, on the theory
that the heap's memory traffic was the cost. It measured flat, and the chapter's
reading — the heap is small, hot, and hitting cache either way — still stands.
Nothing about that verdict is being overturned here. This packing leaves the row array
alone and folds the *tie-breaker* into the score, which changes what a sift
*computes*, not what it touches: three floating-point comparisons become one integer
comparison, and the second array's loads and stores disappear from every level of
the sift.

But there is a second, plainer point. This packing did **not** ship on its own
measurement. It landed inside a bundle of four changes measured as one arm, and the
bundle was accepted on the house rule — a targeted win of 3% or more, the guards flat,
the output byte-identical. Its individual contribution is therefore *not separated*
from the unrolling, the single sink and the stored heuristic, and this chapter does
not credit it alone. If the question "was the packing itself worth anything" ever
matters, the answer is a two-arm re-measure with the packing off and on, which has
not been run. Until then the honest attribution is: the four changes together.

## The scoreboard

Measured one arm per JVM, two runs per arm, µs per operation, against the build with
the [probe](21_the_doomed_candidate.md) already in it:

| scenario | before | after | Δ |
| --- | ---: | ---: | ---: |
| FLOOD | 15,660.2 | 14,961.3 | **−4.5%** |
| TOWER | 60.8 | 58.4 | −4.0% |
| BRIDGE | 38.0 | 35.2 | **−7.3%** |
| SPIRAL | 205.5 | 191.0 | **−7.1%** |
| QUARRY | 2,698.4 | 2,629.2 | −2.6% |
| CLIFFS | 30.1 | 28.4 | −5.6% |
| OPEN | 24.0 | 23.4 | −2.4% |
| SHORT — the cold-start guard | 14.9 | 14.4 | −3.4% |
| MULTI — the persistence guard | 269.4 | 265.9 | −1.3% |

Every scenario moved the right way, nothing regressed, the guards are flat-to-better.
And that is the whole result — one to seven percent — from the same mechanism that
produced 62× in chapter 1. Why so different?

Because what sits behind the call site is different. Chapter 1's megamorphic call was
`palette.get()`: a few nanoseconds of array lookup behind a dispatch that cost about
as much as the work itself, invoked once per block over millions of blocks. Removing
the dispatch removed most of the cost. Here the call is `candidates()`: twenty-one
calls per pop into bodies that each do real work — dozens of reads, predicates, folds.
Dividing the per-pop cost from the cumulative table below by twenty-one puts the
*average* body at somewhere between roughly twenty and seventy nanoseconds (FLOOD's ~1,500
ns per node across twenty-one calls; CLIFFS' ~450), and the dispatch overhead is a
small slice of that. What the JIT gains from a monomorphic site is the *option* to
inline and specialise, and the value of that option scales with how much of the
callee's cost was the call — which here is not much. A cure for the same disease is
not a promise of the same recovery.

The part the benchmark cannot see is the sink. The bench never runs the root
diagnostic, so its `accept` sites were monomorphic in *every* benchmark run this
series has ever reported; only the live game had the bimorphic sites, and only a
failed search ever produced the megamorphic ones. The −1…−7% above is the unrolling,
the stored `h` and the packed key. Whatever the single-sink change is worth, it is
worth it in production and nowhere in this table.

## The arc, end to end

Every table in the last four chapters was reported against one "morning baseline" —
the build at the start of the day, µs per operation — so the stage deltas compound.
Here is the cumulative column after this chapter, from the arc's status log:

| scenario | morning baseline | after this chapter | cumulative Δ |
| --- | ---: | ---: | ---: |
| FLOOD | 21,028.8 | 14,961.3 | **−28.9%** |
| TOWER | 68.8 | 58.4 | −15.1% |
| BRIDGE | 52.6 | 35.2 | **−33.1%** |
| SPIRAL | 315.3 | 191.0 | **−39.4%** |
| QUARRY | 4,670.5 | 2,629.2 | **−43.7%** |
| CLIFFS | 41.4 | 28.4 | −31.4% |
| OPEN | 33.8 | 23.4 | −30.8% |
| SHORT — the cold-start guard | 21.3 | 14.4 | **−32.4%** |
| MULTI — the persistence guard | 347.7 | 265.9 | −23.5% |

Every scenario except TOWER and MULTI is at least 29% below where the day started;
QUARRY is at 56% of it. As a compounding check, FLOOD's five stage deltas — −17.9%
(the [overlay](19_overlaying_the_edits.md)), −4.0% and −1.2% (the two
[prism](20_the_prism.md) stages), −7.3% (the [probe](21_the_doomed_candidate.md)),
−4.5% (this chapter) — multiply out to 0.689, against the directly measured 0.711:
within run noise, the same agreement the status log found after two stages.

In per-node terms — bench time divided by the scenario's expansion count, so all-in,
setup included — that is FLOOD **2,103 → 1,496 ns per node**, QUARRY 2,163 → 1,218,
SPIRAL 922 → 558, BRIDGE 907 → 607, CLIFFS 657 → 451. SHORT's 789 → 533 is 27
expansions and mostly setup, as the cold-start guard always is. The
[hot-path chapter](05_pathfinding_hot_path.md)'s "~700 ns per node" and the
"~600–900 ns" band quoted since are pre-arc figures; this table replaces them.

## What it bought in the game

A benchmark over synthetic terrain is a claim about the real workload, and the arc
closes by checking it. One long flagship run — the 2,700-block end-to-end course, with
the search pinned to the synchronous tick-thread mode the harness uses — was made at
the build with the probe in and this chapter's changes *not yet* in, and every search's
timing line was parsed out of its log.

The caveats travel with the numbers. The flagship course is never deterministic —
route, distance and search count differ on every run — so this is a *per-node cost
distribution from one run*, not a paired comparison, and not a verdict on the route.
The run itself did not pass: tick budget exhausted with the bot 33 blocks short of the
goal, alive, still planning, route efficiency 1.44. It has nothing to say about
movement; it has 285 timed searches, 404,439 expansions and 917.1 ms of total search
wall-clock to say about cost.

| set | n | min | median | p90 | max | mean |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| post-arc, all searches (ns / node) | 285 | 806 | 5,846 | 17,862 | 125,900 | 8,660 |
| post-arc, ≥1,000 expansions | 48 | 806 | **2,443** | 2,899 | 23,064 | 2,729 |
| post-arc, ≥10,000 expansions | 9 | 971 | **1,582** | 3,012 | 3,141 | 2,047 |
| pre-arc reference, all searches | 27 | 2,976 | 6,320 | 16,791 | 50,977 | 10,911 |
| pre-arc reference, ≥1,000 expansions | 8 | 2,976 | 4,321 | 16,919 | 36,412 | 8,570 |
| pre-arc reference, ≥10,000 expansions | 3 | 2,976 | 3,171 | 3,941 | 4,133 | 3,427 |

The pre-arc reference rows are a *different* corridor, logged in August with 27
searches, and are a loose reference only. The top of the distribution is
setup-dominated: 139 of the 285 searches were under 100 expansions, at a logged
median of 9,921 ns per node, which is a few hundred microseconds of per-search setup
divided by a few dozen pops. The rows that matter at scale are the ≥1,000 and
≥10,000 populations, and those are where the search runs in the low thousands.

The nine searches with at least ten thousand expansions:

| # | expansions | total µs | ns / node | result |
| --- | ---: | ---: | ---: | --- |
| 1 | 40,001 | 57,015.5 | 1,425 | partial, budget hit |
| 2 | 24,002 | 30,598.2 | 1,275 | found |
| 3 | 26,611 | 25,841.5 | 971 | found |
| 4 | 40,001 | 63,274.3 | 1,582 | partial, budget hit |
| 5 | 40,001 | 55,051.0 | 1,376 | partial, budget hit |
| 6 | 17,959 | 56,411.3 | 3,141 | found (dig to a buried goal) |
| 7 | 18,188 | 52,084.3 | 2,864 | found (dig to a buried goal) |
| 8 | 17,628 | 52,530.4 | 2,980 | found (dig to a buried goal) |
| 9 | 15,524 | 43,609.3 | 2,809 | found (dig to a buried goal) |

Two populations. The three 40,001-node cap-hit floods ran at **1,376–1,582 ns per
node — 55 to 63 ms each**. The owner's recollection of that class of search before
the arc is 100–150 ms; a recollection, labelled as one, and consistent with the
pre-arc reference's ≥10k median of 3,171. The four searches at the bottom are
another shape entirely: the same dig toward one buried goal, re-planned from four
successive positions, at 2,809–3,141 ns per node. That is mining-heavy search —
every candidate pricing a break — and it is the shape the benchmark suite has never
priced. QUARRY is the nearest thing to it, and QUARRY is where the arc's cumulative
column is deepest; the in-game number says there is still a factor of two between
a dig and a flood.

## The lesson

Three things, in the order the chapter found them.

The JIT's inlining rules are the same at the top of the search loop as at the bottom
of a block read. Chapter 1 learned them for a palette lookup; the loop that calls
twenty-one movements per pop had been paying the same tax the whole time, in plain
sight, in a `for` loop that reads as idiomatic Java. Megamorphism is not a property
of a class — it's a property of a *call site*, and the fix is always the same: one
site per receiver.

A diagnostic that runs in production is part of the production type profile. The root
sink never appeared in a benchmark, never appeared in a profile, and never changed a
log line; it simply meant that the type profile the live game's JIT compiled against
was never the one the benchmark measured. The same fact, seen from the other side, is
the [protocol chapter](18_measure_everything_again.md)'s "one arm per JVM" rule — a
flag flipped inside one JVM invented a +10…+40% regression because the first arm's
type profiles shaped the second arm's code. Type profiles are state. What has run in
a JVM decides what runs fast in it.

And the recovery from a cured disease is bounded by how sick the patient was. The
mechanism from chapter 1 bought 62× there and 1–7% here, and both numbers are right.

What is still on the table, for whoever opens the next arc: the incremental
edit-overlay apply that the [overlay chapter](19_overlaying_the_edits.md) left for
later; Fall and Parkour's un-probed 42%; the dig searches above, which the suite
cannot see; and the water-search pathology that [chapter 18](18_measure_everything_again.md)
closed on, which is not a performance question at all. The [next chapter](23_four_lenses_and_a_stack.md)
is what happened when the arc reopened five days later.
