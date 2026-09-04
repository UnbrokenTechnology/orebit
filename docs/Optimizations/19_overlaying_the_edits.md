# Overlaying the Edits
*Status: ADOPTED — shipped 2026-09-04; search results byte-identical in every arm; −18…−35% on edit-heavy searches, −13…−17% on plain terrain (TOWER −7%).*

The [hot-path chapter](05_pathfinding_hot_path.md) ended on a six-integer bounding box. Every cell
the pathfinder reads has to be read *as the path will have edited it* — a move that pillars up
stands on a block that does not exist yet — so every read consulted the path's planned-edit diff
first, and the box was the cheap way to say "nothing here" without hashing. It cut the build-heavy
search by 17%. Then [chapter 8](08_measure_everything.md) tried the obvious next step — decide
*once per node* whether any of its reads can intersect the box, and skip the probe entirely — and
the counting probe returned `p = 0.000`: a pillaring node stands on its own edit, at distance
zero. A whole-path gate was never going to fire.

This chapter takes the other way out. If the question "is this cell edited?" cannot be skipped,
stop asking it. Before a node is expanded, write its planned edits **into a private copy of the
map**; let the movements read the map raw; undo the writes before the next node. The diff still
exists — it is still the authority — but no per-cell read ever looks at it again.

It is also the chapter where the first implementation regressed every plain-terrain scenario by
14–19% for one extra branch per read, and where the fix left the read path *shorter than it had
been before the arc started*. Both halves are worth the telling.

A word on protocol, because two rules changed this week and the tables below cannot be read
without them. Every number here is a paired A/B on the JMH suite, two runs per arm, means in µs
per search — and **one arm per JVM**, alternated `A B C C B A`. Flipping the flag inside a single
JVM produced a +10…+40% "whichever arm ran second" penalty that looked exactly like a regression
and was JIT profile pollution. Separately, the CPU profiler that motivated the arc turned out to
be booking time to the wrong line, and now runs with `DebugNonSafepoints` on. Both stories are
told in [Measure Everything, Again](18_measure_everything_again.md); here they are simply the
ground the numbers stand on.

<!-- sources: internal_docs/DESIGN-edit-overlay.md (EO) §2–§7; PERF-ARC-STATUS.md §3.4, §13 first bullet; commit af1725f -->

## How often the question is worth asking

The first thing to do was count. The pathfinder's read path was instrumented to record, per node
expansion, how many times the diff was consulted and what each consultation answered — box
reject, hash probe hit, hash probe miss. One instrumented run per scenario, counters in the
benchmark's untimed dry run:

<!-- EO §2.1, first table -->
| Scenario | probes / pop | box reject | column-mask rejectable | probe hit |
| --- | ---: | ---: | ---: | ---: |
| FLOOD (warm, edit-heavy flood) | 287 | **91.2%** | — | 8.8% |
| TOWER (pillar straight up) | ~300 | 86.2% | — | 13.8% |
| BRIDGE (gap-bridging) | 95 | **99.3%** | — | — |
| SPIRAL (a climb with edits) | 91 | 86.1% | 6.5% | 7.1% |
| QUARRY (dig-heavy descent) | 242 | 72.3% | 20% | 6% |

Two readings. First, the probe is almost never *useful*: even on FLOOD, where every node carries
edits, nine probes in ten answer "not in the box" — after six compares the read path paid for
anyway. The box from chapter 5 was doing its job; the job was simply worth less than it looked.
Second, a *cheaper* per-read filter — a 16×16 column mask, considered and never built — would have
converted at most 6.5–20% of the remaining probes, on two scenarios of five. Making the question
cheaper attacks the wrong term. The only move that scales is not asking.

The same run recorded the *shape* of the diff, because that decides what the write side has to
look like:

<!-- EO §2.1, second table -->
| Scenario | chain depth / pop | edit-bearing steps / pop | cells written / pop | consecutive pops share the chain? |
| --- | ---: | ---: | ---: | --- |
| FLOOD | 23.6 | 18.4 | 18.4 | **no** — common suffix 0.00 |
| TOWER | — | — | — | 96.3% *extend* the previous chain |
| BRIDGE | — | — | 1.8 | 94.7% same chain |

There was a tempting design here: keep the previous node's writes in place and patch the
difference, since a search mostly expands children of what it just expanded. FLOOD killed it. It
is the one scenario with a real per-node write bill, and on it consecutive expansions share
**nothing** — they are siblings in a cone of partial pillars, not parent and child. So the design
is the simple one: full undo, full re-apply, every node. TOWER's 96% chain extension would benefit
from an incremental path, but its cells-per-pop is small enough that the results below show it
flat either way, and the incremental path adds a branch to every node's prologue that every
scenario would pay. It stays on the table.

One number from this round is recorded for the [next chapter's](18_measure_everything_again.md)
benefit rather than this one's. The CPU profile that started the arc booked `PathEdits.kindAt` —
the probe — at **36.7%** of FLOOD's self time (41.1% on TOWER). After the overlay removed every
per-read probe, the same profile showed it at **0%** and the section-resolve step at 15.5% — and
FLOOD's wall clock had moved about 6%. The sampler was snapping to the nearest safepoint and
booking the expensive resolve to the cheap probe that followed it. The probe was never 37% of
anything; it was the safepoint after the expensive part.

## Write the future into a private copy

A [nav-grid section](../worldmodel.md) is a `short[4096]`: sixteen bits per cell, of which the
low ten index the cell's [fingerprint](03_block_fingerprints.md) and the high six are the
precomputed neighbour flags. The per-search view of the grid already keeps an open-addressed
chunk cache, so that a cell read resolves its chunk without boxing a key
([chapter 5](05_pathfinding_hot_path.md)). The overlay adds one thing to each cached chunk: a
row of **per-section read-array pointers** — one `short[4096]` reference per section, filled once
when the chunk first enters the cache.

That row is the whole trick. Attaching an overlay is a pointer swap. The first time a search
edits a cell in some section, the section's live array is copied into a pooled `short[4096]`,
the copy is installed in the cached row *in place of* the live pointer, and the edit is written
into the copy — the **fingerprint bits only**; the six flag bits stay exactly what the live grid
holds, which is exactly what the per-read fold used to leave them, since it never touched flags
either. Whether a section reads live or copy is decided when the pointer is installed, never per
read. When the search ends, the live pointers go back and the copies return to the pool.

The write side runs once per node, right where the diff was already being rebuilt. The
pathfinder walks the node's ancestry from the current node back to the root, as before, and the
same walk pushes every edit-bearing step onto a stack. Then the stack is applied **root-first**:
the splice baseline (the oldest history), then each step's door-toggles, breaks and places. Every
write records `(array, index, previous value)` in an undo list, and the undo list is replayed
newest-first before the next node's walk. A `finally` restores at search exit, so a search that
throws cannot leak a copy into the next search on that thread.

Why is this exact? The old diff folded *first-seen-wins* walking current → root: the nearest edit
to the node is the one that counts. A sequence of plain overwrites in the *reverse* order leaves,
at every cell, the write the fold would have kept — last-wins in reverse is first-wins forward.
And the value written is a real fingerprint index whose descriptor is byte-for-byte the constant
the fold used to return: "placed block", "air", "water", "lava", resolved once through a
boxing-free reverse lookup on the descriptor table — a Murmur3-finalised open-addressed map of
8192 slots over the ≤1024 fingerprints, the [same shape](04_custom_hash_map.md) as every other
hot map in the project. So reading the overlaid cell and decoding its fingerprint gives the same
64-bit descriptor the layered read would have computed. Flags agree on both paths because neither
path changes them.

Not every cell can be represented. A section that is not built yet, a chunk that fell off a
saturated chunk cache, an opened door whose toggled state was never interned as a fingerprint —
in each case the apply reports failure, and the node's reads fall back to the historical per-read
fold, exactly the code that ran before. Partial writes already made are harmless under it: a
layered read consults the diff first for every edited cell, and an un-edited cell reads the same
value from either array. The switch is one predictable branch per read — the same
`if (edits are non-empty)` branch that was always there, renamed. Every context outside the search
loop — tests, the coarse-tier mini-searches, the post-mortem that explains a failed search, the
`/bot probe` command — stays on the fold, because the layered flag defaults to *on* and only the
search loop flips it off, per node, after a successful apply.

Some reads deliberately never see the overlay:

<!-- EO §3.4 -->
| Reader | Reads | Why it must stay live |
| --- | --- | --- |
| the cuboid extractor's bulk scans | live section arrays | the [macro layer](07_cuboid_macro_movements.md) scans raw arrays that never carried edits and reconciles the diff afterwards; the scan must match that contract |
| the extractor's seed cell | live | the seed must match the un-layered bulk scan, or an edited start cell grows a cuboid of the wrong material — a pillar top seeding cobblestone against an air scan |
| the depth nibbles, "is this built?" | live | the [depth nibble](09_depth_nibbles.md) is maintained on the live grid and describes the un-edited world; "built" asks whether a section exists, not what is in it |
| the door-toggle base read | live | the per-read fold toggled the *live* door's geometry, so the overlay's toggle reads the same base |

And it is thread-safe by construction rather than by locking: the live section is never written,
the copies come from a per-thread pool, the undo record is per-thread, and the background
planner's view already forbids live-chunk access. A planner thread's overlay is invisible to the
tick thread and to every other planner; the reclamation epoch rule from
[the background chapter](10_background_pathfinding.md) is untouched, because the copy is taken
from an array the view already held.

## Then don't build the index either

With the movements reading the overlay, the diff's hash table has exactly **two** consumers per
node: the macro layer's edit-shrink, and the fallback above. On most nodes neither fires. Yet the
diff was still hashing every cell of every step on every node — the instrumented run counted
~18 cells per pop on FLOOD, and the (misattributed, but the work is real) profile had put that
hashing at 12.8%.

So the index is deferred. Adding a step to the diff now appends it to a pending list, counts its
cells, and updates the two **bounding boxes eagerly** — the all-edits box and the placed-only box,
because those are consulted on effectively every node and cost six compares per cell. The hash
table and dense list are materialised on the first actual demand — a fallback probe, an edit
enumeration — by replaying the pending steps in the same order with the same first-seen-wins fold.
An index built on demand is byte-identical to one built eagerly; it is just usually not built.
This shipped as its own benchmark arm, because it is independently revertible.

## The first version, and the +19% it cost

Three arms — A the baseline, B the overlay, C the overlay plus the deferred index:

<!-- EO §5.1 -->
| Scenario | A (baseline) | B (overlay) | C (+ deferred index) | B vs A | C vs A |
| --- | ---: | ---: | ---: | ---: | ---: |
| FLOOD | 21028.8 | 20654.9 | 19728.7 | −1.8% | **−6.2%** |
| TOWER | 68.8 | 66.3 | 68.9 | −3.6% | +0.1% |
| BRIDGE | 52.6 | 61.4 | 59.5 | +16.7% | **+13.2%** |
| SPIRAL | 315.3 | 277.0 | 262.3 | −12.1% | **−16.8%** |
| QUARRY | 4670.5 | 3670.3 | 3528.4 | −21.4% | **−24.5%** |
| CLIFFS (fall-heavy descent) | 41.4 | 49.7 | 49.1 | +20.0% | **+18.8%** |
| OPEN (flat open ground) | 33.8 | 40.2 | 38.9 | +18.9% | **+15.1%** |
| SHORT — the cold-start guard | 21.3 | 25.2 | 24.4 | +18.3% | **+14.4%** |
| MULTI — the persistence guard | 347.7 | 344.7 | 341.5 | −0.9% | −1.8% |

The split is perfectly clean, and it is a verdict. Every scenario whose nodes carry edits wins in
proportion to its edit density — QUARRY, then SPIRAL, then FLOOD. Every scenario whose nodes carry
**no** edits loses 14–19%. And on those scenarios there is nothing to write: the overlay's write
bill is zero. So this is not the overlay costing something. It is the *read path itself* getting
more expensive.

The diff said why. The first implementation's cell read loaded a per-view "current overlay"
field and null-tested it on every read: resolve the section, load the overlay reference, branch,
pick the array. On a node with no edits that is one extra field load and one extra branch *per
read*, on top of the old chain. A flat standing node issues about 176 section resolves — the
static read map's count for the canonical flat standing pop, over 29 distinct cells. It does not
need to mispredict to cost 15% — it only needs to be there. This is the same defect class as the
neighbour-prefetch stencil that [chapter 8](08_measure_everything.md) reverted at +7…+26% for one
bounds branch on every read, and the same order of magnitude.

The fix is the design described above — and the point is that it had not been built that way the
first time. Cache the per-section arrays *in the chunk-cache slot*, swap the pointer at attach
time, and the read path has no overlay branch at all. Two dependent loads where the baseline had
four:

```java
// before: section object → its grid object → its raw array → the cell
short v = cacheSections[section].getTraversalGrid().raw()[idx];

// after: the cached array pointer (live or overlay copy, decided at attach) → the cell
short v = cacheArrays[section][idx];
```

Nothing about *which* array is in that slot is visible to the read. The overlay became a
property of the cache, not of the read.

## The scoreboard

Four arms, same protocol. **orig** is the pre-arc baseline — column A of the table above. **A** is
the branch-free read path alone, with the overlay and the deferred index both switched off. **C**
is overlay plus deferred index. **D** is C plus nine small read-once conversions inside individual
movements, described in the next section.

<!-- EO §5.4 -->
| Scenario | orig | A (read path) | C (+ overlay, index) | D (+ free wins) | D vs orig |
| --- | ---: | ---: | ---: | ---: | ---: |
| FLOOD | 21028.8 | 19273.3 | 17789.4 | 17273.8 | **−17.9%** |
| TOWER | 68.8 | 66.6 | 64.2 | 63.7 | −7.4% |
| BRIDGE | 52.6 | 47.5 | 45.8 | 43.9 | **−16.5%** |
| SPIRAL | 315.3 | 280.0 | 234.1 | 218.8 | **−30.6%** |
| QUARRY | 4670.5 | 4168.6 | 3155.8 | 3056.4 | **−34.6%** |
| CLIFFS | 41.4 | 37.3 | 37.1 | 35.4 | −14.5% |
| OPEN | 33.8 | 31.2 | 30.4 | 29.5 | −12.7% |
| SHORT — cold-start guard | 21.3 | 19.8 | 19.1 | 18.2 | −14.5% |
| MULTI — persistence guard | 347.7 | 324.8 | 303.5 | 292.3 | −15.9% |

The decomposition is the interesting part, because each column answers a different question:

- **The read path alone (A vs orig) is worth −7…−10% on plain terrain** (TOWER, the pillar cone,
  −3%). That is the cost model
  from the diagnosis, confirmed from the other side: two dependent loads instead of four. It is
  also what erased the earlier regression — the plain-terrain arms came back *below* the baseline,
  because the read chain is now shorter than the one the project started this arc with.
- **Overlay plus deferred index (C vs A): −8% FLOOD, −16% SPIRAL, −24% QUARRY**, and this time no
  plain-terrain scenario moved beyond noise. The guards are flat-to-better.
- **The free wins (D vs C): −1…−7%, typically −3…−5%** (TOWER −0.8%, SPIRAL −6.5%).

Expansion counts are identical in every arm — FLOOD 10,001, QUARRY 2,159, SPIRAL 342, BRIDGE 58,
CLIFFS 63, SHORT 27, MULTI 27 and 72 — with the same plans out. That is the property that makes a
wall-clock A/B on this code mean anything at all: the search did exactly the same work in exactly
the same order, and only the price of the work changed.

Read as per-node figures (ALL-IN — search time divided by expansions, so setup is inside them),
FLOOD went from ~2,100 to ~1,730 ns/node and QUARRY from ~2,160 to ~1,420. The keep rule the arc
was measured against: a ≥3% targeted win on the edit-heavy set, no plain-terrain scenario
regressing beyond noise, the guards flat, the suite green. The first version failed the second
clause outright; the shipped one passes all four.

## Nine small reads that rode along

The D column bundles nine conversions that have nothing to do with the overlay except that they
were found by the same read map. Each is a movement resolving the *same cell twice inside its own
body* — Ascend's build-a-step-up arm alone paid twelve redundant resolves per node; the swim
family's dry-ground sweep eight; a shared "can I jump from this body?" predicate six across four
takeoff moves; the break-fold's hazard check five; Pillar three. Each got an overload that accepts
the descriptor already in hand instead of the coordinates, delegating to the exact body the
coordinate form ran. About 37 resolves per flat node, no behaviour change: **176 → ~139** —
read-map figures, counted on the canonical flat standing pop in source; the in-game census in the
[next chapter](20_the_prism.md) averages over every pop of a real run and uses a different
denominator.

What is left after that is *cross*-movement repetition — the bot's own floor cell still resolved
by ten different movement classes, none of which can see that another already did. That is not an
overlay problem, and it is the [next chapter](20_the_prism.md).

## What it did not buy

One number from a different instrument keeps this chapter honest. A read census on the long
in-game flagship route — not the benchmark — found that **81.1%** of reads see an empty diff,
15.9% are box-rejected, only 3.0% reach a hash probe, and only **15.4%** of nodes carry any edit at
all. The "2–3× on edit-heavy" cost of the old path was a FLOOD-shaped property, not a flagship
one. So on ordinary terrain the overlay's write side is nearly idle, and what the game actually
collects from this chapter is the *read path* — the −7…−10% that had nothing to do with edits and
was only found because the first version was slow. The edit-heavy −18…−35% is real, and it is
what a bot digging or pillaring pays; it is just not what a bot walking pays.

## The lesson

Two, and they are the two halves of the chapter.

The first is the guard scenarios' lesson, restated with a bigger number attached. An edit-heavy
win that taxes every plain read is not a win, and there is no way to know from the design whether
it does — the first implementation's per-read branch was one line, looked free, and cost 19%.
SHORT and OPEN said so inside a day. The tables in this series carry guard rows for exactly that
reason.

The second is uncomfortable, and it is why the [previous chapter](18_measure_everything_again.md)
exists: the thing the profiler said was 37% of the search was about 6% of it. The arc was *right* to attack the edit layer — the
four-arm table proves the layer was worth −8…−24% where edits exist — but it was right for a
reason the instrument had not actually given it. Everything else in this chapter was measured by
wall clock, and wall clock is the only number on this hot path that has not yet lied.
