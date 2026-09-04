# The Prism
*Status: MIXED — the 15-cell prism ADOPTED (shipped 2026-09-04 in two stages; byte-identical search results; a flat node from 176 section resolves to ~60, plain terrain −13…−19% at the second stage); the Lateral head-sharing layer built on top of it REFUTED (+5% plain terrain, not landed).*

The [last chapter](19_overlaying_the_edits.md) made a cell read cheaper and issued exactly as
many of them. This one is about issuing fewer.

The instrument that sized the problem was a read census: a counter behind every grid accessor,
compiled out entirely when off, run on the long in-game flagship route. Across 1,549,400 node
expansions it counted **362,089,244 read calls against 71,173,367 distinct cells — 233.70 calls
per pop, 45.94 distinct cells per pop, a 5.09× amplification.** Put the other way, **77% of all
reads were repeats**: the same cell, the same pop, resolved again by code that could not see it
had already been resolved. That 77% is the ceiling on what "read once" can ever buy, and it is the
number this chapter chases.

It is also a chapter with a refutation in it. The prism — resolve the hot cells once, hand the
values to the movements — was designed as the first of two layers, and the second layer, which
would have shared *predicates* the way the first shared *reads*, was built exactly as designed,
measured, and thrown out at +5%. The mechanism of that loss is the most transferable thing here.

Protocol, as in the last chapter: paired A/B on the JMH suite, two runs per arm, means in µs per
search, **one arm per JVM**, alternated. Every stage below reports byte-identical expansion
counts on all twelve scenarios before its wall clock is quoted.

<!-- sources: internal_docs/DESIGN-move-finders.md (MF) §1–§4, §9, §10; PERF-ARC-STATUS.md §2, §3.1–3.4, §5.1–5.2, §13 second and third bullets; commits bb4fff6, 37df9a5, af1725f, 9bd387f, 8ab2ba1, 7dc52ca -->

## Twenty reads of the cell you are standing on

A census is only as good as the run it counts, and this run had a defect the
[previous-but-one chapter](18_measure_everything_again.md) records in full: 84% of its pops came
from twenty-nine searches that exhausted their budget in one water crossing. Every per-*movement*
share it produced was withdrawn on that ground. What survives is the per-*offset* view — how often
a pop reads the cell at `(dx, dy, dz)` relative to itself — because every pop reads its own floor,
its own body column and its cardinal neighbours regardless of what medium it is in. The shape is
structural; only the magnitudes are suspect.

And the shape has one number in it that needs no defence. The bot's own floor cell — call it F,
offset `(0,0,0)` — is resolved **20.19 times per pop**. Not before an earlier pass had removed
every duplicate *inside* a movement (Parkour had been resolving it four times on its own; Ascend
three; Pillar two); after. Twenty different reads of one cell, from ten different movement classes,
each taking bare `(x, y, z)` integers and each with no way to know the others exist.

By accessor, per pop: `packedAt` 84.44 calls, `descriptorOf` 84.37, `descriptorAt` 48.54,
`flagsAt` 10.39, `built` 3.26, `floorGapAt` 2.69. The second of those costs no section resolve —
it is a table index on a value already read — so the resolve-bearing traffic is about **146
resolves per pop**. A "resolve" here is the whole read path: a range check, an open-addressed
chunk-cache probe, a section lookup, an array index, and — until the last chapter — the
edit-diff box test on top.

Two denominators run through this chapter and must not be confused. The census figures —
233.70 calls, ~146 resolves, F read 20.19 times — are in-game *averages over every pop* of the
flagship run, water included. The figures the stages below are scored in — 176 section resolves
per pop, F resolved 27 times — come from the static *read map*: a count of what the source issues
on one canonical flat standing pop. Both are right for their own pop; the read map is the one a
code change can be checked against resolve-for-resolve, the census the one that says how much of
the real workload it touches.

The per-offset dump is the figure of the chapter. Exactly fifteen offsets sit at ≥97.9% pop
coverage, and they form a natural solid:

```
dy = 0    (0,0,0)  19.78 calls/pop @ 97.9%          ← F
          (±1,0,0) (0,0,±1)   ~7.9 each  @ 100%     ← the four cardinal floors
          (±1,0,±1)           ~3.7 each  @ 100%     ← the four diagonal floors
dy = +1   (0,1,0)             13.04      @ 100%     ← feet
          (±1,1,0) (0,1,±1)   12.7–13.5  @ 100%     ← the four cardinal feet cells
dy = +2   (0,2,0)             11.67      @ 100%     ← head
```

A full 3×3 footprint at floor level, a five-cell cross one up, a single cell two up. Those
fifteen cells serve **142.6 of the 233.70 calls per pop — 61%** — a ratio of about 9.5 reads
saved per cell filled. The census also scored every pre-baked envelope shape against the same
data, and none of them came close:

<!-- PAS §3.3 -->
| Envelope | cells | pops covered | calls saved / pop | saved per cell |
| --- | ---: | ---: | ---: | ---: |
| 15-cell cross at dy=0 | 15 | 59.8% | 139.84 | **9.32** |
| 20-cell cross at dy=−1 | 20 | 65.2% | 152.40 | 7.62 |
| 3×3×3 box at dy=−1 | 27 | 68.3% | 159.67 | 5.91 |
| 3×5×3 box at dy=−1 | 45 | 81.1% | 189.55 | 4.21 |
| 5×6×5 box at dy=−2 | 150 | 87.7% | 204.98 | 1.37 |

Beyond the fifteen, coverage falls off a **cliff** — to 43–67% — and the cliff has reasons.
The diagonal feet cells `(±1,+1,±1)` sit at 65%: they are one rarer movement's destination floor.
The cardinal head cells at 64–67%: a precomputed headroom bit already answers for them, so most
pops never read them. The `dy = −1` ring at 54% — and that one is suspect, because the movements
that read it are all switched off while swimming, and 84% of this census was swimming. It is the
one open measurement in the shape, and the prism was built as fifteen with that ring left as a
question rather than a guess.

The four cardinal feet cells are the discovery that made the prism one arc rather than several.
`(nx, y+1, nz)` is simultaneously Ascend's destination floor, Traverse's step-assist target,
Climb's lateral grab target, and the corner-clearance cell for both flat diagonals. A prologue
scoped to the bot's *own* column — floor, feet, head, 44.5 calls per pop — would have missed all
of it. The prism is three times that and contains it.

## Stage 0: the reads that were already free

Before any structure moved, two rounds of purely local fixes went in, each verified
expansion-for-expansion and none of them timed on its own — they are count-only, and their wall
clock is inside the last chapter's "free wins" column.

The first round was the read-once seams: the intra-movement duplicates above (Parkour 4 → 1,
DiagonalParkour 3 → 1, Ascend 3 → 1, Pillar 2 → 1 resolves of F), a mark-and-rewind on the
edit scratch so Traverse's macro clamp undoes a failed step instead of re-folding the whole
prefix, and Traverse threading the destination descriptor it had already read into the predicates
that used to re-read it.

The second round eliminated reads outright by asking a bit that was already resident. The nav
grid carries a precomputed HEADROOM flag on every cell — "the body cells above me are
walk-clear" — and four sites were reading those cells to answer exactly that question:
Traverse's macro run (3 reads per step → 1 on clear terrain), WalkOff's landing body (2 → 0),
Surface's bank body (2 → 0), ExitWater's destination body (2 → 0). Each substitution is exact
because the bit is defined as byte-for-byte the predicate being replaced, and every site falls
through to the old reads when the proof fails.

Two negatives from that survey matter more than the four positives, because they are permanent.
The substitution was **deliberately not applied to ExitWater's source column**: that node's floor
is submerged, so its feet cell is fluid and the headroom bit there reads *none* regardless of what
sits above — substituting it would silently refuse every exit from water. And the Parkour family's
arc prisms are irreducible by any existing bit: the arc test excludes climbable blocks (a
standing ruling — a bit-proven cell could admit a vine into a jump arc) and the headroom bit does
not; and the arcs span four cells up while the bit vouches for at most three. Pillar and MineDown, which fold their own edits into
the very column they scan, are off-limits to raw-bit substitution altogether.

## Registers, not a scratch

The naive statement of the prism is "fill a scratch array with the fifteen cells once per pop;
movements read the scratch." The owner's design review rejected that framing before it was built,
and the reasoning is the technical centre of the chapter.

Fifteen naive reads would cost what the prism saves, so the fill must resolve the section *once*
and index into it — all fifteen cells span `dy = 0..+2` and `dx, dz = ±1`, so a typical fill is
one section resolve (four chunks × two sections in the worst case, on a corner). That part is
mechanical. The representation is not. The nav grid is *already* L1-resident by design — a
section is 8 KB, the descriptor table a few KB — so a scratch array that is merely *another*
L1-resident array trades one L1 load for another. What the prism actually removes is not memory
latency; it is the **read path** — the range check, the chunk probe, the section lookup, the
index. Any representation removes that. Registers remove the remaining load on top, and that is
the target.

Stated honestly, fifteen 64-bit values cannot all be register-resident: x86-64 has about
fourteen usable general-purpose registers. They never need to be. The **node-invariant core** —
floor, feet, head and the flags word — is live across the whole pop, four values. The
**per-direction cells** are live only inside one loop iteration and get register-allocated
naturally. The only place a wide set is genuinely co-live is the diagonal corner test, which wants
a cardinal floor and a diagonal floor together. *Target the live set, not the cell count.*

And the mechanism that puts a value in a register is **inlining**, not the parameter list. A value
is register-allocated because it is a local in an inlined frame; passing it as an argument helps
only insofar as the callee inlines, and HotSpot stops inlining a hot callee past a few hundred
bytecodes. So one monolithic method folding four movements into a single body would defeat the
goal — it blows the inline budget, and the values fall back to the calling convention and the
stack. The shape that follows: a thin resolver that materialises the cells into fields, and small
arm methods taking only the three-to-five values they need.

Which is where [chapter 8](08_measure_everything.md) has to be answered, because a prism fill is
a prefetch stencil by another name, and the stencil regressed +7…+26%. The stencil failed
because it paid on every read whether or not the value was reused. The prism's defence is that the
census says the reuse is 5.09× — and that defence is an argument, not a measurement, which is why
the stages below were gated on the cold-start guard at each step.

## Stage 1: the node's own three cells

The first stage resolves the popped node's own floor, feet and head once per pop — three packed
reads — into resident fields on the movement context: packed value, descriptor and flags for the
floor, packed value and descriptor for feet and head. Seventeen movements then read those through
**zero-read overloads** of predicates they already called:

```java
// before: every takeoff movement re-resolved the cell it was standing on
boolean solidFooting(int x, int y, int z) {
    long floor = descriptorAt(x, y - 1, z);   // range check, chunk probe, section, index
    long feet  = descriptorAt(x, y, z);       // ... and again
    return standable(floor) && !fluid(feet);
}

// after: the pop resolved both once; the predicate is bit tests on values already in hand
boolean solidFooting(long floorDesc, long feetDesc) {
    return standable(floorDesc) && !fluid(feetDesc);
}
```

The overload delegates to the exact body the coordinate form ran; only the reads are gone. On the
canonical flat standing pop the node's own three cells drop from **46 section resolves to
about 10**.

<!-- MF §9.1 / PAS §13, vs the edit-overlay head -->
| Scenario | overlay head | + node core | Δ |
| --- | ---: | ---: | ---: |
| FLOOD | 17473 | 16773 | −4.0% |
| TOWER | 63.7 | 62.6 | −1.7% |
| BRIDGE | 44.6 | 41.8 | −6.2% |
| SPIRAL | 221.9 | 204.0 | **−8.1%** |
| QUARRY | 3059.9 | 2986.6 | −2.4% |
| CLIFFS | 36.3 | 32.8 | **−9.4%** |
| OPEN | 29.5 | 27.2 | −7.6% |
| SHORT — cold-start guard | 18.6 | 17.3 | −7.0% |
| MULTI — persistence guard | 317.3 | 289.7 | **−8.7%** |

Nine of nine down, both guards included — the fill is three reads and the reuse is real. The
compounding with the last chapter checks out: FLOOD's two stage deltas multiply to
`(1 − 0.179)(1 − 0.040) = 0.788`, and the directly measured ratio against the pre-arc baseline
is 16773 / 21028.8 = 0.798 — within run noise.

## Stage 2: the cardinal ring, and corners from bits

The second stage fills the remaining twelve cells — four cardinal floors, four cardinal feet,
four diagonal floors — as **plain integer fields**, `ringFloor0..3`, `ringFeet0..3`,
`ringDiag0..3`, behind four-way switch accessors. No array, no per-read branch; a movement's read
of a ring cell compiles to a register move or a field load, and the switch on a loop-constant
direction folds:

```java
int ringFloorPacked(int dir) {
    switch (dir) {
        case 0:  return ringFloor0;
        case 1:  return ringFloor1;
        case 2:  return ringFloor2;
        default: return ringFloor3;
    }
}
```

Fourteen movements consume the ring — about 44 resolves saved per flat pop. And one further trick
rides on it: Diagonal and DiagonalDescend used to read their two corner cells to prove the corner
clear and hazard-free. The cardinal floor's *flags word* — already resident in the ring — proves
the same thing, because the walk-clear bit on those cells *is* the passability predicate, and the
slow-transit and clearable-hazard bits are supersets of every term the transit-cost function
checks. A flags word that proves clear-and-free proves the old predicate's every branch. Sixteen
more reads per pop gone, exactly.

With the ring the fifteen-cell prism is complete. A flat standing pop went from **176 section
resolves to about 60**. What remains outside the prism is the edit-fold reads inside the break and
place scratch (~12 per pop) and the depth-nibble reads (~8 per pop).

<!-- MF §9.2 / PAS §13, vs the node-core head -->
| Scenario | node-core head | + ring | Δ |
| --- | ---: | ---: | ---: |
| FLOOD | 16740.9 | 16545.7 | −1.2% |
| TOWER | 62.3 | 61.9 | −0.6% |
| BRIDGE | 42.9 | 39.6 | −7.8% |
| SPIRAL | 202.5 | 204.7 | +1.1% (in run spread) |
| QUARRY | 3017.7 | 2941.4 | −2.5% |
| CLIFFS | 34.1 | 29.6 | **−13.1%** |
| OPEN | 30.3 | 24.9 | **−17.8%** |
| SHORT — cold-start guard | 19.2 | 15.6 | **−18.7%** |
| MULTI — persistence guard | 294.6 | 281.2 | −4.6% |

Plain terrain is where the ring pays. That is not a surprise once the two stages are read
together: the edit-heavy scenarios spend their pops inside the macro layer and the edit folds,
which the prism does not touch, while a flat pop *is* the fifteen cells — read the footprint,
read the cross, decide, move on. The cold-start guard, which regressed on every previous idea of
this shape, is the single largest win in the table.

## The sharing that measured backwards

The prism was designed as the first of two layers. The second was a set of *finders*: regroup the
movements by probe geometry so that the ones scanning the same cells share not just the reads but
the **predicates** over them. The first finder — the "Lateral head" — was built exactly as
designed: per cardinal, the exit test, the floor descriptor and flags, the walk-clearance proof,
the feet descriptor and flags, and the floor gap, all derived once per standing pop and consumed
inside each class's own loop with its order preserved. It removed **42 duplicated predicate
evaluations, 8 resolves and 8 descriptor lookups** per flat pop. Expansions byte-identical on all
twelve scenarios.

It was measured against a later head than the ring's — after both the
[candidate probe](21_the_doomed_candidate.md) and the
[dispatch change](22_straightening_the_dispatch.md) of the next two chapters had landed, so the
absolute column is lower — same protocol:

<!-- MF §10 -->
| Scenario | head | + Lateral head | Δ |
| --- | ---: | ---: | ---: |
| FLOOD | 14969.9 | 14893.6 | −0.5% |
| TOWER | 58.6 | 59.5 | +1.5% |
| BRIDGE | 37.1 | 38.4 | +3.6% |
| SPIRAL | 212.8 | 210.5 | −1.1% |
| QUARRY | 2735.1 | 2749.8 | +0.5% |
| CLIFFS | 28.1 | 29.7 | **+5.8%** |
| OPEN | 23.5 | 24.7 | **+5.2%** |
| SHORT — cold-start guard | 14.6 | 15.4 | **+5.3%** |
| MULTI — persistence guard | 270.1 | 276.1 | +2.2% |

Rejected, not landed. The mechanism is the prefetch-versus-memo trade from
[chapter 8](08_measure_everything.md), one level up. The head layer is an unconditional prologue
— on the order of 140 operations for all four cardinals, every standing pop — replacing per-class
work that was *conditional*: each movement evaluated its predicates only for the directions that
survived its earlier gates, and short-circuited the rest. And because every consumer already had
the resident prism values, what was left to share was cheap ALU work over registers. Hoisting it
made it unconditional, and unconditional is more.

The rule that falls out is two-sided, and it is the durable output of the refutation: **sharing
pays for reads — a resolve is on the order of a nanosecond plus the edit layer — not for
predicates over values that are already resident.** Hoisting a read is a win. Hoisting a predicate
is a prefetch, and this series already knows how prefetches go. The finder taxonomy survives as a
proposal about code shape; on the numbers, the prism was the whole read-sharing win.

## The scoreboard

<!-- stage deltas: MF §9.1, §9.2, §10; cumulative column: PAS §13 (ring ÷ morning baseline − 1) -->
| Stage | What | Measured | Verdict |
| --- | --- | ---: | --- |
| 0 | read-once seams + four headroom substitutions | count-only (inside ch.19's D column) | kept |
| 1 | the node's own floor / feet / head, resident | **−2…−9%**, all nine down | **kept** |
| 2 | the cardinal ring; corners proven from flags | **−13…−19%** plain terrain; edit-heavy flat to −3% | **kept** |
| — | Lateral head: predicates shared per cardinal | **+5%** plain terrain | rejected |

And the cumulative column, against the same pre-arc "morning baseline" every table in this run
of chapters divides by:

| Scenario | morning baseline | after the ring | cumulative |
| --- | ---: | ---: | ---: |
| FLOOD | 21028.8 | 16545.7 | −21.3% |
| TOWER | 68.8 | 61.9 | −10.0% |
| BRIDGE | 52.6 | 39.6 | −24.7% |
| SPIRAL | 315.3 | 204.7 | **−35.1%** |
| QUARRY | 4670.5 | 2941.4 | **−37.0%** |
| CLIFFS | 41.4 | 29.6 | **−28.5%** |
| OPEN | 33.8 | 24.9 | **−26.3%** |
| SHORT — cold-start guard | 21.3 | 15.6 | **−26.8%** |
| MULTI — persistence guard | 347.7 | 281.2 | −19.1% |

Two chapters in, the plain-terrain scenarios — the ones that stand for what a bot does most of
the day — are each a quarter or more below where the week started, and the cold-start guard,
which exists to veto changes like these, is among the largest gains.

## The lesson

The census's one durable output was a *shape*: fifteen cells and a cliff. Everything it said
about *which movement* was expensive was poison, for reasons the
[instrument chapter](18_measure_everything_again.md) lays out, and a prism designed from those
per-movement numbers would have been shaped by a drowning bot. Ask a census what the average pop
reads, and first ask what the average pop *is*.

The second lesson is the two-sided rule above, and it is worth restating because it was learned
by building the wrong half. Reads and predicates look alike in source — both are a method call
on a cell — and they are nothing alike in cost. A read is a chain of dependent loads that no
amount of speculation hides; a predicate over a resident value is a handful of ALU ops the core
retires several of per nanosecond. Share the first freely. Share the second only where it was
being evaluated unconditionally anyway — and measure, because the cold-start guard is the only
thing in the room that can tell the two apart.

What is left in a pop, after the reads are shared, is work spent on candidates the search is about
to throw away: on a dense flood, three in four emitted moves lose the comparison against a row
that already holds a better route — *after* paying their full price. That is the
[next chapter](21_the_doomed_candidate.md).
