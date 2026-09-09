# Four Lenses and a Stack
*Status: ADOPTED, in part — four of eight packages shipped 2026-09-09; expansions byte-identical on 21 fixtures including the full 10,001-pop flood; the stack measures −9.6% on FLOOD, −11.2% on SPIRAL, −11.7% on CLIFFS, −4% on QUARRY and MULTI, the guards flat-to-better. One package rejected on its own numbers, one held, one pending, two never built.*

The [last chapter](22_straightening_the_dispatch.md) closed an arc with a table: FLOOD at
1,496 nanoseconds per node, QUARRY 1,218, CLIFFS 451, and a note that the numbers quoted
since the hot-path chapter were obsolete. It also left a list — the incremental overlay
apply, Fall and Parkour's un-probed candidates, the dig searches the suite cannot see.
This chapter is what happened the next time the arc was opened, five days later, with two
targets written down before anything was read: **under 500 ns per pop on terrain with no
edits, under 1,000 on the edit-heavy shapes.**

It is also a chapter about method as much as mechanism. The evening began by asking the
compiler what it had actually done with the code, which is a question this series had
never put to it directly; it continued by reading the same code through four separate
lenses and ranking what they found; and it ended by measuring four packages as one stack,
for reasons of time, and paying for that convenience in attribution. The honest
accounting of that trade is the last section.

## Where the day started

A fresh baseline at the build the last chapter ended on, one JVM, µs per operation divided
by expansions so the per-node figures are all-in, setup included:

| scenario | µs/op | pops | ns / pop |
| --- | ---: | ---: | ---: |
| FLOOD — the edit-heavy flood | 14,967 | 10,001 | **1,497** |
| QUARRY — the dig | 2,737 | 2,159 | **1,268** |
| BRIDGE | 37.7 | 58 | 650 |
| GAPS | 210.8 | 337 | 626 |
| OPEN | 23.7 | 41 | 577 |
| SPIRAL | 191.3 | 342 | 559 |
| SHORT — the cold-start guard | 14.7 | 27 | 545 |
| CLIFFS | 29.3 | 63 | 466 |
| LATTICE | 353.2 | 767 | 460 |
| SHORELINE — the deep-ocean guard | 95.9 | 28 | 3,424 |

Per-search setup, measured by the zero-expansion `SETUP` scenario, is 0.79 µs — which is
why SHORT and OPEN, at 27 and 41 pops, carry twenty to thirty nanoseconds of it per pop
and sit above CLIFFS. Two shapes were already under the no-edit target; OPEN was not, and
the two edit-heavy shapes were a third to a half over theirs.

## Reading the compiler's mind

Every chapter in this series has reasoned about the JIT — [chapter 1](01_block_reading.md)'s
megamorphic dispatch, [chapter 22](22_straightening_the_dispatch.md)'s unrolled loop — from
the outside: change the code, measure, infer what the compiler must have done. HotSpot will
simply tell you, if asked. `-XX:+PrintInlining` prints, for every compiled method, every
call site it considered and the verdict — inlined, or refused, and why. The catch is that
it prints to the VM's own terminal rather than to standard output, so under Gradle it
vanishes; routing it through `-XX:+LogVMOutput -XX:LogFile=…` captures it, and a small
script reassembles the per-compiler-thread fragments, which interleave mid-line. Two runs
were logged, one on the flood and one on open terrain, and the exact bytecode length of
every method was read out of the class files to go with them.

The rules the verdicts encode are worth stating once, because the findings are all
consequences of them. A callee of up to 35 bytecodes is inlined at any site. Up to 325, it
is inlined only at a *hot* site. Past that, never. A callee that already has its own
compiled body larger than 2,500 native bytes is refused wherever it is met. And the
whole compile unit — the root method plus everything inlined into it — is capped at
8,000 bytecodes and 18,000 IR nodes; once either is spent, every remaining site is refused
regardless of size. The definition of *hot* is the sting: a site is hot when its
invocation count divided by the caller's **interpreter** invocation count reaches 20, a
ratio measured at compile time and frozen for the life of the compiled method. A branch
that runs on a fraction of the caller's calls, or a method compiled early, can be classed
cold at a site that then executes a hundred million times, and nothing will revisit the
verdict unless something else deoptimises the method.

With that in hand, the search loop's compile looked like this.

**The loop had spent its budget before it reached its own movements.** `findPath` is
2,529 bytecodes — the largest method in the module, seven times the hot-site limit — and
it is the one root in either log whose compile unit hits *both* the bytecode cap and the
node cap. The log shows `ExitWater::candidates (245 bytes) size > DesiredMethodLimit`
at one site and `NodeCountInliningCutoff` at the partial-path tail. What spent the budget
is about 1,500 bytecodes of per-*search* prologue and epilogue living in the same method
as the per-*pop* loop: the view setup, the goal-premium probe, the root diagnostic, the
failure explainer, path reconstruction, two timing logs, the census report. The
consequence is a lottery decided by bytecode order: the swim-family bodies that sit
before the budget runs out (`SprintSwim`, `StartSprintSwim`, `Surface`, `EndSprintSwim`,
`DiagonalSprintSwim`) are inlined and `ExitWater`, a few bytes further on, is not — and
the loop's register allocation is run against an 18,000-node graph with nothing to
spare. The fix is pure code motion: move the loop into its own method and leave the
prologue and epilogue behind. It was scheduled as package P7 and, as the end of this
chapter records, was not built that night.

**The relaxer is never inlined.** `Relaxer.relax` is 441 bytecodes, and every one of its
call sites — one per candidate a movement emits, ten to sixteen per pop — reads "hot
method too big". About a hundred of those bytecodes are the census and trace branches,
which are compile-time dead behind `static final` flags but are counted *before* dead code
is eliminated; another sixty are the edit-copy tail. Slimming it under 325 would let it
inline, but the audit also says why that is a trade rather than a win: `Traverse` has eight
accept sites and is 1,374 bytecodes itself, and inlining six hundred bytecodes of
relax-plus-heuristic-plus-intern at each would push *it* toward the 8,000 cap. That goes on
the list as a measured experiment, not a free change.

**The frozen-site lottery, caught in the act.** On the flood, `relax`'s own compile refused
to inline the heuristic, the heap push, the edit-pool take, the scratch copy and the
new-row allocation — all small, all "too big", meaning cold. They sit on the improvement
branch, which the [doomed-candidate chapter](21_the_doomed_candidate.md)'s census says is
taken by about a quarter of candidates on that shape; `relax` was compiled 4.87 seconds
into the run, before that branch's ratio had reached 20; and the verdict froze. On open
terrain the identical sites read `inline (hot)`. The cost is three extra real calls per
improvement — ten nanoseconds of a 1,500-nanosecond pop, small — but it is the cleanest
demonstration in the log that *what a JVM has run decides what it runs fast*, the lesson
chapter 22 drew from a diagnostic sink, now visible at the level of a single branch.

**A coin toss per JVM.** `placeable` — the predicate behind every build arm — is 118
bytecodes and was inlined at every site on open terrain and at *no* site on the flood.
Not because of its own size: on the flood, Pillar calls it on every pop, so it was
compiled standalone early, and its standalone body inlined the layered descriptor fold and
grew past 2,500 native bytes; from that moment, every later compile that met it at a site
the profile did not rate hot refused it as "already compiled into a big method". Which
order the compiles happen in is not something the code controls. In production, the same
method will be inlined in one server's JVM and called in another's, and both will be
correct.

**Eight percent of open terrain was chunk-seam thrash — and it was not an inlining
problem at all.** `NavGridView.refill` is the miss path of the single-entry chunk cache
from [chapter 5](05_pathfinding_hot_path.md); the compiler called it rather than inlining
it at 86 sites, correctly, since a miss path should be a call. But the profile put it at
8.0% of self time on OPEN and 3.7% on CLIFFS. OPEN's walk from (8,8) to (50,50) runs
diagonally across chunk seams for its whole length, and on a seam pop the fifteen prism
reads and the movements' sixty-odd reads alternate between two chunks — A, B, A, B — so
every alternation paid a hash mix, a probe and three stores. This is the pattern the
reverted 16-slot cache in [chapter 8](08_measure_everything.md) was aimed at, and the
perf model's warning stands: the fix has to be cheaper than one extra branch on every
read. Package P6 found one.

And the rest was clean: no compile skips for our code, no deoptimisation storms, no
depth refusals (the deepest chain on the pop path is six of a permitted fifteen), and
the fourteen large movement bodies each compiled as their own root with a full budget —
exactly what one wants.

## Four lenses, thirty-four ideas, eight packages

In parallel with the audit, four read-only passes over the same source, each with one
question: what does a pop pay outside any movement body; how does the grid read path lay
out in memory and what does x86 do with it; why does the flood cost three times plain
terrain; and what work do the twenty-one movement bodies repeat among themselves on one
pop. A four-scenario CPU profile, sampled with the safepoint-bias fix from
[chapter 18](18_measure_everything_again.md), gave the bill by bucket:

| self time by bucket | FLOOD | QUARRY | CLIFFS | OPEN |
| --- | ---: | ---: | ---: | ---: |
| grid read path | ~24% | ~22% | ~22% | ~19% |
| open set + node table | ~15% | ~16% | ~13% | ~13% |
| relax + probe + heuristic | ~7% | ~8% | ~11% | ~25% |
| edit diff + overlay | ~17% | ~4% | ~1% | <1% |
| loop self + reconstruct + node resolve | ~4% | ~5% | ~9% | ~9% |
| movement bodies | ~33% | ~45% | ~44% | ~33% |

Two readings fall straight out. On the flood, a third of every pop is bookkeeping outside
any movement — the per-pop diff rebuild and overlay apply, hash probes — all of it with an
exact, byte-identical reduction available. And on open terrain a quarter of the pop is the
heuristic, which is exact by definition and cannot be rewritten without changing float
rounding: that bucket is a floor for any arc that promises byte-identical results.

The synthesis re-verified each lens's mechanisms against the cited lines and produced
thirty-four byte-identical ideas, ranked by expected nanoseconds per pop times confidence
divided by effort. It also caught two of its own inputs being wrong, which deserves
recording because one of them shaped the whole evening. The profile summary's headline
had said that 96.3% of flood pops extend the previous pop's edit chain by exactly one row
— the premise for an incremental overlay apply that the audit had ranked as "the one item
that can move FLOOD under 1,000 by itself". The number was real; it belonged to TOWER.
FLOOD's own instrumentation line reads `same=3.9% prevIsSuffix=0.0%`: consecutive flood
pops are random draws from a two-thousand-node band of equal f, and nothing about one
pop's chain predicts the next. The incremental apply was dead on the shape it was meant
for. The same-head skip that survived it pays where consecutive pops *do* share a chain —
BRIDGE at 94.7%, SPIRAL at 30.8% — and that is precisely, and only, what its benchmark
later showed. The second correction was smaller: a lens had claimed the benchmark never
folds a break, so a guard against caps-dead break arms would pay everywhere; in fact the
default caps fold bare-hand breaks, and the guard pays only on the walk-only and
place-only fixtures.

The ideas were cut into eight packages, each to be built by one agent in its own worktree
against the same base, each with the same oracle: the benchmark's sanity lines, a full
`TRACE` dump of every expansion and candidate on twenty-one fixtures — including all
10,001 pops of the flood, not a prefix — compared byte for byte against the base, the
test suite, and the relax census. In build order: P3 DESCEND (probe Descend's place arm,
skip its caps-dead break arm, read its fold path once), P5 RELAXER (reuse the stored
heuristic, memo the probe into the intern), P1 EDIT-CONST (the edit path's constant
factors), P2 EDIT-BARRIER (remove the GC write barriers from the per-pop edit scratch),
P6 READPATH (the seam thrash, a branch diet on every read, a single-section prism fill),
P4 FLAT-BODIES (five small body-level hoists), P8 CHAIN (skip the diff rebuild when the
chain's edit head is unchanged), P7 LOOP (the `findPath` split and friends), and a pair of
one-liners as P10.

## What shipped

Four packages passed the oracle and the bench, and landed as four commits.

**P3 — Descend.** The [doomed-candidate chapter](21_the_doomed_candidate.md) gave Descend a
probe on its fold path and left its *place* arm unprobed. On an open-air pillar cone that
arm was the one remaining doomed fold: every cardinal whose destination had no floor
paid a scratch reset, a five-face `placeable` scan and a place fold, then lost the relax
comparison. It is now decided before the reset, refused outright when the caps cannot
place, and probed with `COST + placeCost()` — and the break bound and the place bound
accumulate into one probe, which is a strictly tighter exact lower bound than two
sequential ones and one hash lookup instead of two. The census records the effect: Descend's
`worse` count on the flood fell from 36,404 to 2,626, about 3.4 to 0.26 per pop, with every
`new` and `improved` count unchanged. Alongside it, a cell that is blocked, not an
openable, and not breakable under these caps now `continue`s before paying the probe, the
reset and two resolves it used to spend before the break fold invalidated it — which pays
on the walk-only and place-only fixtures, and in the game on protected and unbreakable
blocks; the new-feet descriptor comes from the [prism](20_the_prism.md)'s ring resident
instead of a fresh resolve; and the resident's headroom proof lets two `requireAir` calls
be skipped when they are provable no-ops. A flags-threaded fold chain lets a caller that
already holds a cell's flags word hand it to the break fold instead of re-reading it.

**P10 — two one-liners.** `Traverse.emitMacro` resolved every run cell twice — once for the
headroom proof, once inside `requireFloor` — and now resolves it once. `Parkour.scanDirection`'s
flat and rising arms discarded the verified-prism cursor that its falling arm already
stored, so every later demand in a direction re-walked the prisms from scratch; all arms
now keep it. Exact because demands within a direction never decrease.

**P1 — the edit path's constant factors.** Four representation changes on the per-pop
diff. The all-edits bounding box, grown for every folded cell with two decodes and twelve
compares, is no longer stored: a place box and a non-place box are grown at one decode
and six compares each, and the handful of box *reads* per pop take the union — exact
because min/max is associative and the two kinds partition the cells, and pinned by a new
test against a naive per-cell fold. Five `System.arraycopy` calls in the step-edit loader
are guarded on their counts, since the common accept — one place, nothing else — made four
of them zero-length. The overlay writer memoises the section array it last wrote through,
so eighteen writes into one pillar column resolve the section once instead of eighteen
times. And `EditOverlay.rows[]`, a per-pop list of the chain's edit-bearing steps, is
deleted outright — `PathEdits` already holds the same steps in the same walk order, so the
apply replays that list instead, and eighteen barriered reference stores per flood pop
go with it.

**P6 — the read path.** The seam thrash first: `refill`'s miss path now compares the
incoming chunk key against the chunk the cache slot held *last*, and on a match swaps
the two quads — key, sections, slot, arrays, depths — with no hash and no probe. The hit
path is untouched, still one compare, so no read pays a new branch; and the quad holds
the row *object* that the overlay installs into, so a re-selected chunk sees every edit
made meanwhile. The prism's fallback fill was reordered floor-feet by cardinal rather
than all floors then all feet, so a seam straddle alternates chunks three times instead of
five. Then a branch diet: an unbuilt chunk is represented by a zero-length sentinel row
rather than `null`, so every read drops its null test and folds the "section index below
zero" and "beyond the column" tests into one unsigned compare. Then a single-section prism
fill: when the popped cell is at least one cell in from every section face — (14/16)², about
three quarters of a flat walk's pops — all fifteen prism residents are read from one section row by
constant offsets, one chunk resolve instead of fifteen. And the depth nibbles from
[chapter 9](09_depth_nibbles.md) are cached per chunk beside the packed rows, saving two
dependent object loads per nibble read; this last one carries an A/B flag and about 2 KB
of zeroed references per view, and was *not* measured on its own — it rode inside the
stack.

Every one of the four is byte-identical under the twenty-one-fixture oracle, and the test
suite is green with four new tests.

## The stack, measured

Here is the measurement, and the caveat that travels with it. The evening's timing did
not bench each package alone against the base. It ran four arms — the base, the four
packages above as one stack (call it A), A plus P2, and A plus P2 plus P5 — as a single
counterbalanced sequence, one JVM per arm-run, forward then reversed, eight runs in all.
The reason was time: four packages under the full paired protocol, on a machine that was
also running the ideation and build agents, would not have finished the same night. The
price is that the per-package attribution inside the stack is **not measured**; what each
package was predicted to buy is on record in the ranking, and remains a prediction. The
machine was also busier than for the morning baseline — the base arm read about 25%
higher in absolute terms — so only the interleaved relative deltas mean anything, and
nothing in this table should be compared against the baseline table above.

Stack A against the base, µs per operation, each cell one order's mean:

| scenario | base A / B | stack A / B | Δ order A | Δ order B | Δ pooled |
| --- | ---: | ---: | ---: | ---: | ---: |
| FLOOD | 18,903 / 18,641 | 16,929 / 16,998 | −10.4% | −8.8% | **−9.6%** |
| TOWER | 69.3 / 70.8 | 68.3 / 70.1 | −1.4% | −1.0% | −1.2% |
| BRIDGE | 42.5 / 41.3 | 41.5 / 41.7 | −2.5% | +1.1% | −0.7% |
| SPIRAL | 236.0 / 228.4 | 213.9 / 198.6 | −9.4% | −13.1% | **−11.2%** |
| QUARRY | 3,166 / 3,164 | 3,060 / 3,004 | −3.3% | −5.1% | −4.2% |
| CLIFFS | 33.4 / 32.5 | 28.7 / 29.5 | −14.1% | −9.3% | **−11.7%** |
| OPEN | 26.9 / 26.6 | 25.9 / 26.4 | −3.7% | −0.7% | −2.2% |
| SHORT — the cold-start guard | 16.9 / 16.8 | 15.9 / 16.9 | −5.9% | +0.7% | −2.6% |
| MULTI — the persistence guard | 310.6 / 319.2 | 301.4 / 302.9 | −3.0% | −5.1% | −4.0% |

The three shapes the packages named as targets — the flood for P1 and P3, the cliffs for
P3's caps-dead guard and P6, the spiral for P10 and P6 — each move about ten percent with
the same sign in both orders. QUARRY and the persistence guard move four. The cold-start
guard, OPEN and BRIDGE are flat-to-better with one order inside noise. Nothing regresses
in both orders. Applied to the morning's per-node figures — relatively, which is the only
way this table may be applied — that is roughly 1,350 ns per pop on the flood and 410 on
the cliffs: the no-edit target is met on CLIFFS, and the edit-heavy target is not yet.

## The rejects, with their numbers

Three packages were built to the same standard, passed the same byte-identity oracle, and
did not ship. The series' rule is that a refuted idea is recorded with the numbers that
refuted it.

**P2 — the write barriers.** The premise was specific: the per-pop edit scratch lives in
long-lived thread-local arrays, which sit in the old generation, so every reference stored
into them from a young object crosses a G1 region and pays the collector's post-write
barrier — a card-table check that, when the card is not already young, includes a memory
fence. The audit counted about 57 such stores per flood pop. P2 replaced the reference
stores on the replay and undo paths with plain integer indices, exactly. It was also
supposed to be gated on a diagnostic — one bench cycle under the Parallel collector, whose
barrier is a plain card mark, to see whether the flood got faster with the fence gone —
and that diagnostic was skipped in favour of benching P2 directly. Measured on top of
stack A, per order: **FLOOD +3.6% and +1.3%** — worse in both orders, on its own target —
against BRIDGE −6.3% / −5.5%, SPIRAL −6.9% / +1.8%, QUARRY −1.9% / −1.7%, OPEN and MULTI
slightly worse in both orders, SHORT mixed. The extra dependent loads on the replay path cost more than the
barriers they removed, and whether the fence was ever the cost is still unknown, because
the experiment that would have said so was never run. Rejected.

**P8 — the chain skip.** This is the survivor of the corrected headline: keep, per node
row, a pointer to the nearest edit-bearing ancestor; when consecutive pops share that
head, skip the diff rebuild and the overlay restore-and-apply entirely, and otherwise walk
only the edit-bearing rows. Its correctness depends on no ancestor having been re-parented
since a row's head was recorded, so a per-search flag trips on any improvement of an
already-expanded row and falls the search back to the historical full walk; a built-in
census check re-derives the full walk's edit sequence on every fast-path pop and counts
mismatches, which were zero on every fixture. Its own A/B — the only package that got one,
on a quiet machine, with pinned fresh-JVM pairs after the mixed run's +5…+7% guard reading
proved to be the `forks=0` layout effect from [chapter 18](18_measure_everything_again.md):
**BRIDGE −9.5% / −8.1%**, real and same-signed. FLOOD, QUARRY and SPIRAL flat with sign
flips. SHORT +0.9% / +1.9% and OPEN +0.5% / +1.7% (+1.5% pooled over twelve pinned runs) —
a consistent-sign tax of a percent or so on the setup guards, under the noise bar but
present in every pairing. The counters say why: BRIDGE has 93% same-head pops and is a
58-pop fixture; FLOOD's skip-walk trims 23.6 rows per pop to 18.4, which does not show; and
**the rewire guard trips on every SPIRAL and QUARRY search** — around pop 15 of 342 and
pop 52 of 2,159 — so those two targets get the full walk for nearly their whole length.
It meets the letter of the keep rule and helps one fixture. The prize it was built for —
the game's long plain-ground chains, where 84.6% of pops carry no edit of their own — is
one no fixture measures. It is held for the owner's ruling, with a per-row generation
stamp noted as the change that would un-trip the guard.

**P5 — the relaxer.** Two exact reuses: when a candidate improves a row that already has
a finite `g`, the row's stored `h` is the same pure function of the same cell and is read
back instead of recomputed; and the destination slot found by the [probe](21_the_doomed_candidate.md)
is remembered so that the relax that follows does not probe the hash table a second time,
valid while the table's size is unchanged since nothing ever removes a key. Byte-identical
on all twenty-four oracle files. Measured on top of the P2 arm it read QUARRY −2.6% / −3.4%,
CLIFFS +1.1% / −7.7%, and **BRIDGE +9.3% / +8.4% worse** — too entangled with a rejected
arm to call.

P5 verdict: **held**. Benched alone on top of the shipped stack, order-counterbalanced and one
JVM per arm, it is a real win and a real tax at once: OPEN −4.7% and QUARRY −2.8% in the mixed run,
QUARRY −4.9% in pinned pairs, against FLOOD +2.6% and BRIDGE +3.1% (pinned BRIDGE +2.3%), every one
of those with the same sign in both orders. The rule is no scenario worse than noise, so the commit
does not land as one piece. The two halves are independent, and the next measurement is each alone:
the stored-`h` reuse is the likely source of the OPEN/QUARRY win, and the four memo stores the probe
now makes per candidate are the likely source of the FLOOD/BRIDGE tax.

## What remains

Two packages were never built: their build agents were lost to API rate limits, and no
commit came back. P4, the five body-level hoists, stands as specified. P7 — the `findPath`
split — is the one the audit motivates most directly: until the loop is compiled in its own
method with a budget to spare, every other loop-level change is measured under a compile
the inliner has already given up on. It should be built first and alone, as its own arm.
Behind it, in order: the relaxer slimmed under 325 bytecodes as a measured trade, the
36–70-byte helpers split into fast halves so their inlining stops depending on which
shape a server saw first, `placeable` kept small for the same reason, and — if P8 is
kept — the generation stamp that would let its skip survive a re-parented row. Three
behaviour-changing ideas wait on rulings, since they alter tie order or the candidate
set: an indexed heap, a scratch-aware `placeable` for open-air macro chains, and the
nibble split from [chapter 17](17_splitting_the_fall.md).

## The lesson

Three things.

The inliner is a budget, not a threshold. This series had treated inlining as a per-method
property — small methods inline, large ones do not — and had never looked at the compile
unit as a whole. A 2,500-bytecode loop method with 1,500 bytecodes of once-per-search code
inside it spends its budget on the wrong thing, and which of its callees get inlined
becomes a function of their position in the file. The compiler will say so, in so many
words, if asked; nobody had asked.

A measured number can be attached to the wrong thing, and the way to find out is to count
before building. The 96.3% was a real measurement of a real fixture and was cited as the
motivation for the largest item in the audit; it was TOWER's. The one package built on
the corrected data delivered exactly where the corrected data said it would and nowhere
else — which is the argument for reading the instrumentation line rather than the summary
of it, and the same lesson as [chapter 18](18_measure_everything_again.md) in a smaller
key.

And stacking buys a night and costs the attribution. Four packages measured as one arm
gave a clean ten-percent verdict in the time available and left no record of what each
one bought; the two that were measured on top of the stack came back entangled with each
other. The house protocol — one package, one arm, paired and pinned — is slower for a
reason, and the reason is the paragraph this chapter could not write.
