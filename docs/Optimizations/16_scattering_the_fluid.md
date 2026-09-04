# Scattering the Fluid
*Status: ADOPTED — −32.3% on the cave column, −42.2% on the surface; the gather kept alive as the oracle.*

The [last chapter](15_batching_the_repairs.md) was about repairing the navigation grid
cheaply after the world changes. This one goes one step earlier, to *building* it in the
first place — and to a single method that turned out to be two thirds of that bill.

It is also the chapter where an optimization stopped being an optimization halfway
through. Inverting the loop made the build a third faster; it also, as a side effect
nobody had costed, fixed a correctness hole at every chunk boundary in the world. The
speed is the headline. The hole is the better story.

## The bill

Every chunk Minecraft hands us gets summarized into a nav grid on the server tick
thread, under a millisecond-scale budget, because a slow build stalls the tick directly.
The build is three passes over the 24 sections of a chunk column:

| Pass | What it computes | Neighbour-aware? |
| --- | --- | --- |
| 1 — classify | interning each block state to its [fingerprint](03_block_fingerprints.md) | no — own cell only |
| 2 — flags | the six precomputed neighbour bits stored beside each cell | **yes, heavily** |
| 3 — depth | the [floorGap and runUp nibbles](09_depth_nibbles.md) | yes, but cheap |

Pointing the CPU profiler at a benchmark that runs exactly that column build gave an
unusually blunt answer. Not "pass 2 is expensive" — a single *method* inside pass 2:

| Terrain | build / column | pass 2 (flags) | of which one method | pass 3 (depth) | pass 1 (classify) |
| --- | ---: | ---: | ---: | ---: | ---: |
| CAVE (worst) | 3060 µs | 70.9% | **65.9%** | 21.1% | 7.8% |
| SURFACE | 838 µs | 59.8% | **53.1%** | 32.3% | 7.9% |

Two thirds of a cave column's entire nav-grid build was one predicate answering one
question: *if I edit here, can a fluid flow in?*

## What the method did, and why it cost so much

The nav grid stores a "risky to edit here" bit, and one of the things that makes a cell
risky is a fluid next to the space your body would occupy. The obvious way to compute
that is the way it was written: for each cell, look at its neighbours.

Concretely, each cell asked the question twice — once for each of the two body rows above
its floor — and each ask walked the four horizontal neighbours, testing whether that
neighbour held a fluid that was **flowing**: fluid present here, no fluid directly below,
so it has nowhere to drain and will spread sideways instead.

That test short-circuits nicely. If the neighbour isn't fluid at all, the second read
never happens. Four neighbours × two rows × at most two reads is at most sixteen grid
reads per cell, and in dry terrain only eight of them actually run.

Eight reads is not much. The problem is *when* you pay them. CAVE and SURFACE contain no
fluid whatsoever — and the scan still visited all four neighbours on both rows, of every
cell, of every section, in order to return false. There is no early exit from a search
that finds nothing. The cheapest possible answer cost full price — eight reads across all
98,304 cells of a chunk column, three quarters of a million reads to say "no fluid
anywhere" — and that is the entire 65.9%.

(The design note that opened this campaign put the figure at "~32 reads/cell". Reading
the method rather than the note, the ceiling is sixteen and the dry-terrain cost is
eight; the note's own parenthetical — four neighbours, two rows, two calls — multiplies
out to sixteen. The doubling was arithmetic, not measurement, and none of the profile
numbers depend on it.)

## The inversion

The fix is the oldest trick in image processing, and it is a *direction* change rather
than an algorithm change.

The bit is a **dilation**: take the set of flowing fluid cells, grow it by one step, and
mark whatever it touches. A dilation can be computed two ways. You can **gather** —
stand on every cell in the image and ask "is any of my neighbours in the set?" — which
costs one scan per *cell*. Or you can **scatter** — stand on every cell *in the set* and
stamp the mark onto the cells it reaches — which costs one scan per *member*. Same
output, both times. But the world is overwhelmingly not fluid, so the set is tiny and the
image is enormous, and the two costs are nowhere near each other.

The gather's problem, stated in these terms, is that it is proportional to the wrong
thing. It scales with the size of the world. The scatter scales with the amount of water
in it.

And the scatter needs no pass of its own. Pass 3 already sweeps every cell of the column
bottom-to-top to compute the depth nibbles, and it already decodes each cell's
fingerprint to do so. Folding the scatter into that sweep means the fluid work rides for
free on a traversal we were running anyway:

- **Detect.** A cell is a flowing source when it holds fluid and the cell below it
  doesn't. The sweep is ascending, so "the cell below" is simply what the previous step
  saw — carried in a 256-slot scratch array, one slot per column of the section,
  allocated once per thread and reused forever, in the house style of every other
  [scratch buffer](02_reusing_memory.md) in the project.
- **Scatter.** A flowing source stamps the risky bit onto the four horizontal neighbours
  of the two rows *beneath* it — exactly the cells whose gather would have found it —
  by OR-ing into their existing flag field, navtype and other bits untouched.
- **Pay nothing otherwise.** A dry cell costs one bit test on a fingerprint the sweep had
  already decoded, plus a touch of the small carry array. The design note's estimate for
  the common case was "1 bit test and 2 scratch reads per cell", replacing eight grid
  reads and a loop.

Because the bit is OR-composed, the two halves of the old predicate could be split across
two passes without any coordination: pass 2 kept computing the gravity half per cell, and
pass 3's scatter ORs the fluid half in afterwards. Union doesn't care what order its
arguments arrive in.

## The seam the design got backwards

Every mechanical rewrite in this project carries the same obligation: **byte-identical
output or it doesn't ship**. A grid built the new way must equal a grid built the old
way, packed short for packed short. So the scatter got the same treatment the
[depth nibbles](09_depth_nibbles.md) and the [batched repairs](15_batching_the_repairs.md)
got — a fixture that builds the same block states down both pipelines and compares the
bytes.

The interesting question was the **section seam**. The column is built in 16-cell-tall
sections, and the old gather ran per section against a scratch buffer that overscans
three rows *upward* only. So a section's view of the world below it is air. The design
document reasoned from that: the per-column "was there fluid below me" carry should be
**reset at each seam**, to reproduce the gather's blindness.

That reasoning is wrong, and it is wrong in an instructive way. The gather's *lowest*
read is not below the section at all. A floor cell at local row 0 asks about rows 1 and
2; the deepest thing it reads is row 0 — its own. And a fluid cell sitting at the very
bottom row of a section is never evaluated as a *source* by that section's own gather at
all. It is evaluated by the section **below**, reaching up into it through the upward
overscan — and from down there, the cell underneath it is ordinary in-scratch data. The
gather was never air-optimistic downward for this predicate. It always saw the truth.

So the bit-identical choice is the opposite of what the document specified: a
**continuous carry, with no reset at the seam**. A reset would declare a cell flowing
that the gather knew was draining into the fluid below it, and *over*-set the risky bit —
diverging, in the conservative direction, which is exactly the kind of divergence that
never shows up as a bug and quietly makes the pathfinder refuse things.

The identity fixture that settles it is deliberately built to be the discriminator: water
at the top row of one section, water at the bottom row of the next, air beneath the pair.
The lower cell is flowing. The upper one is not — it has real fluid below it, across the
seam. A reset says otherwise. The fixture fails with the reset and passes with the
continuous carry, and the design document now carries the correction inline rather than
the original claim.

The lesson is the ch.15 lesson again, one subsystem over: the argument was read, agreed
with, and was still wrong about which cells a piece of code can see. Only building both
variants and diffing the bytes decides that.

## The half that wasn't about speed

Sections stack inside a chunk column, so the seam above is a solved problem. Chunks sit
*beside* each other, and that boundary is much harder, because the neighbour may not
exist yet.

Both the gather and the scatter are blind across a chunk face: a read one cell past
`x = 15` leaves the grid, and both implementations resolve that to air. So a lake
straddling a chunk boundary marked the cells on its own side and silently failed to mark
the cells across the line. That was a pre-existing hole — the gather had it too — but the
scatter made it addressable, because a scatter is a walk over *sources*, and sources on a
face are trivially enumerable.

The fix is a face walk with a symmetry rule. When a chunk is built next to a neighbour
that already exists:

- scan the **neighbour's** adjoining face for sources and scatter them into the new
  chunk's edge; **and**
- scan the **new chunk's** own edge for sources and scatter them into the neighbour.

When there is no neighbour yet, nothing happens and the new chunk's edge stays
optimistic — which is fine, because the neighbour's own build will later run the same
two-way reconciliation and fill it in. Whichever chunk is built second closes the face
for both.

That is the whole convergence argument, and it is what makes the result independent of
load order — which matters, because chunk load order is whatever the player's movement
and the server's threading happen to produce, and it is never the same twice. The test
that pins it is the obvious one and the only one worth having: build two adjacent chunks
in one order, build them again in the other order, and assert the shared face is
byte-identical both times.

The same walk runs at the repair site too, since a live edit on a face can create or
destroy a source that the neighbour's cells read.

## Keeping the slow version on purpose

The gather was not deleted. It is still in the tree, and it is still called — deliberately,
in two places.

The first is as the **oracle**. The identity fixtures build their reference grid by
running the retained gather over the same descriptors, then compare against what the
scatter produced. An optimization that claims to be equivalent to an older, simpler,
obviously-correct implementation is much easier to believe when the older implementation
is still executable and still being executed.

The second is more interesting: the gather is the **authority on the repair path**. When
a single block changes, the patch recomputes a small window of cells around it — and it
recomputes their risky bit with the gather, not the scatter. Three properties make that
the right call, and all three are properties the scatter lacks:

- **It clears.** The gather returns a fresh boolean, so a cell that has just lost its last
  fluid neighbour ends up with the bit *off*. A scatter can only ever OR bits on. Adding
  is easy; a scatter has no way to express removal.
- **It is order-independent.** A batch of queued edits drains in whatever order the map
  iterates. A per-cell function of the final state gives the same answer regardless;
  anything accumulating across cells does not.
- **It owns no shared state.** The build scatter's carry array is shared across the whole
  column sweep. A patch that ran the scatter over a partial window would inherit a carry
  that describes a different traversal — and could clear or set a cell on the strength of
  a neighbour it never looked at. The gather reads only the descriptors in front of it,
  so the hazard cannot arise.

Which is the general shape of the thing: **the scatter is the bulk instrument and the
gather is the precise one.** Building a whole column is millions of cells and a handful of
sources, so scattering wins by orders of magnitude. Patching one block is a couple of
dozen cells, so the gather's per-cell cost is irrelevant and its exactness is worth
everything. The optimization was never "the gather is bad" — it was "the gather is the
wrong shape *at scale*," and scale is a property of the caller, not of the method.

## The scoreboard

Measured with paired interleaved runs under the [house protocol](08_measure_everything.md),
on the chunk-build benchmark's nav-grid stage — the same three-pass column build, over
four terrain shapes (all-air, all-solid, surface, cave):

| Terrain | Δ whole nav-grid build |
| --- | ---: |
| CAVE (worst case) | **−32.3%** |
| SURFACE (the common case) | **−42.2%** |

Those are the figures recorded when the change shipped, and they are the whole build, not
the method — the method itself went from most of the bill to approximately nothing, and
what is left is the two passes that were never the problem. The patch-storm benchmark, the
guard over the repair path, stayed within noise.

It is worth reading the two numbers against the profile that predicted them, because they
do not line up the way you would expect. The profile said the method was 65.9% of CAVE and
53.1% of SURFACE, so a perfect removal would have been −66% and −53%. What landed was
−32.3% and −42.2% — both short of the prediction, which is unsurprising (the scatter is not
free and the other two passes get no faster), but *ranked the other way round*: the terrain
where the method was the larger share of the bill is the terrain that improved less. That
inversion is recorded, not explained; nothing in the measurement says why, and guessing at
a mechanism for it would be exactly the habit these chapters exist to discourage.

What the pair of numbers did settle is where to look next. The depth sweep was 21–32% of
the build before the change and is untouched by it, so with the flag pass no longer
dominating, pass 3 is now the leading cost — and it is carrying a passenger it did not have
before.

## Postscript: the mechanism outlived the predicate

The interesting epilogue is that almost everything this chapter says about *what* the bit
means has since been thrown away — twice.

The "flowing" test — fluid here, nothing below — was a model of when vanilla water spreads
sideways, and reading the actual fluid-spread code showed it was close to *anti*-correlated
with reality: a fluid that can drain downward is precisely the one not spreading sideways,
while an impounded pool with fluid under every cell never matched the test and floods the
moment you break into it. So the predicate was replaced, first by a blunt lava keep-away
zone, and later by a plain unconditional "is any of my six orthogonal neighbours a fluid at
all", with the real spreading question moved to a proper evaluation stage that runs only
when the cheap bit says it might matter.

Every one of those rewrites kept the scatter. The carry disappeared with the flowing test
that needed it; the geometry changed from four horizontal neighbours two rows down to a
symmetric six-neighbour dilation; a *second*, unrelated bit — a cave-in predicate about
gravity blocks — was later found to have exactly the same shape and now rides the same
sweep, the same neighbour-offset table and the same cross-chunk face walk, dispatched by a
single combined mask test so an ordinary cell still pays exactly one predictable
not-taken branch.

Which is the durable part. The predicate was a hypothesis about Minecraft and it was wrong.
"Compute a dilation from its sources, not at its destinations; fold it into a sweep you are
already running; keep the gather as the oracle and the repair authority" was a statement
about *shape*, and shapes survive their contents.

The [next chapter](17_splitting_the_fall.md) applies the same test in the other direction —
keep a design's reasoning, build it, and let the fixtures overrule it — to a fall-scan
redesign that was built, measured and refuted in a single night.
