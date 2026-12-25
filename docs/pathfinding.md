# Pathfinding

Orebit navigates with a **two-tier hierarchical A\***: a coarse **region** planner
routes across the [region grid](./worldmodel.md#region-level) — out to goals
thousands of blocks away — and a fine **block** planner computes the exact movements
for the stretch the bot is currently crossing. This page documents how the tiers
cooperate, the movement vocabulary, the cost model, and how a plan actually gets
executed.

## Region-level

The region planner runs A\* over the fixed-grid cost pyramid, and it is **stateful**:
a goal gets a *stack* of plans, one per pyramid level, each level navigating within a
window handed down from the level above. The top level routes coarsely toward the
goal; each finer level plans from the bot toward a sub-goal a few cells along its
parent's route; the bottom level's output — an ordered list of regions, the *region
skeleton* — is what the block planner follows.

The point of the stack is **re-planning only at the scale that changed**. As the bot
walks, each level checks a cheap question — "am I still inside my window?" — and only
the level whose window the bot exited re-plans (the leaf level often, the coarse
levels rarely). A medium-sized obstacle is re-routed at the level whose cells match
its size, and the thousand-block macro route isn't re-derived twenty times a minute
because the bot stepped around a tree. The top level *slides* toward far goals and
*collapses* as the bot nears them, which is what lets one mechanism cover everything
from "come here" to a cross-continent trek.

Four robustness rules matter in practice:

- **Commit to the skeleton.** Once the bot is executing a region route, near-equal
  alternatives are not allowed to flip-flop it mid-route; the plan re-routes when
  reality disagrees, not when a fresh search would score 2% cheaper.
- **Repair by blacklist — and remember it.** If a promised region crossing turns out
  unrealizable at the block level (the coarse tier is optimistic about unexplored
  terrain — see the world-model page), that specific crossing is blacklisted and the
  level re-plans around it, escalating to coarser levels only if the local repair
  fails. These learned dead ends aren't scratch notes for one search: they're kept for
  the capability profile that proved them (a crossing impossible for a no-dig bot may
  be fine for one that mines) and **saved with the [region map](persistence.md)**, so
  a restarted server doesn't march the bot back into a dead end it already paid to
  discover.
- **A dead approach isn't a dead destination.** When the planner rules a way in
  unrealizable, it remembers *which direction the bot was coming from* — so ruling out
  one approach to a place leaves every other approach to it open. This matters most
  when the goal shares a region with the obstacle guarding it: a goal on top of a cliff
  the bot is standing beneath is, to the coarse planner, "right here", so the direct
  climb straight up looks trivial and the fine search floods against the cliff face.
  Because approaches are tracked separately, the planner blames only *that* approach —
  the straight-up one — and reroutes the long way around to the staircase, instead of
  concluding the whole destination is unreachable and giving up.
- **Buried goals get dug to.** A goal with no open space around it at all — an ore
  seam, a sealed room — is still a real goal: the region planner enumerates the
  reachable pockets *around* it, prices the dig from each (for a bot allowed to
  mine), and routes to the cheapest approach. `/bot goto` at an underground
  coordinate tunnels there; it doesn't refuse because no corridor happens to exist
  yet.

## The sliding window

Neither tier is useful alone. The region skeleton knows the shape of a
thousand-block journey but nothing about where to put a foot; the block search
knows exactly where to put a foot but floods the world if you point it a thousand
blocks away. The **driver** is the piece between them, and it is where most of the
interesting engineering lives.

Its rule is short: **the block tier never searches past four consecutive skeleton
regions.** A region is 16 blocks on a side, so a window is sixty-odd blocks of
route — short enough that a search stays inside terrain the server has actually
loaded and costs a fraction of a millisecond on an easy hop, long enough that the
bot isn't re-deciding its life every step. A cross-continent trek is therefore
never one enormous search; it is a long series of short ones, each handed its aim
by the skeleton.

Inside a window the block search is **unconfined**. The skeleton is a hint, not a
cage: the search may wander a few regions off it if that is where the real route
goes, because the things that used to need a corridor to stop them flooding — the
region-informed heuristic, the goal premium, the macro cuboids — now do that job
directly. The only box the window imposes is a growth cap on how large a single
macro cuboid may get, so a flat world can't grow one without bound.

### Where the window aims

The target for the current window is chosen from the skeleton, far end first:

- If the goal's region (**and its fragment** — see the world-model page) is inside
  the window, the target is the real goal cell, unprojected. The fragment check
  matters: a region can appear in the window at one pocket while the goal sits in a
  *different* pocket of that same region reachable only by a loop, and aiming
  straight at the goal there un-confines the search into exactly the flood the
  window exists to prevent.
- Otherwise the target is the **portal cell** of the farthest usable window step —
  the real on-face boundary cell the coarse route enters that region through. It is
  deliberately not a region *centre*: centres land inside rock, or in mid-air over a
  cave the bot can only fall through, and a target you can't stand at makes the
  block search hunt the whole open volume for one.
- A portal cell buried in breakable stone is still aimed at *raw* when the bot may
  mine — the search digs to it. Snapping to the nearest open cell instead would
  throw away the far step's routing information, and in a buried stretch it collapses
  to a cell a block from the bot's feet.
- Only if no window step yields a usable cell does the driver fall back: snap inside
  the portal's own footprint, then finally the far region's centre projected down to a
  standable column. Targets that land in swimmable water get their height re-derived
  within that water column toward the bot's own level, so a bot crossing an ocean
  isn't repeatedly told to aim at the sea floor.

### Committing, and the wiggle problem

The block search doesn't know regions exist, so a block path routinely weaves back
and forth across a region boundary — `A→B→A→B→A→B→C`. Advancing the window the
first time the bot's feet land in the next region would replan on every one of
those dips.

So the driver tracks the furthest skeleton step the bot has **committed** to, and
advances only on a test that answers the real question: *does the path still go
back?* A step counts as committed when **none of the active block plan's remaining
waypoints** land in any skeleton region between the old commit point and the new
one. That advances `A→B→A→B→A→B→C` to B exactly once — on the final entry, after
which the rest of the path stays in B and C — and to C when the path stays in C. A
transient dip backwards never retreats the cursor and never triggers a search.
(Digging *within* one region is exempt: two skeleton steps that share a region but
not a fragment are a tunnel the bot mines between, where there is no boundary to
thrash on, so reaching the new fragment commits immediately.)

### Sliding forward before paying for a search

The window target is a place, and the bot may already be standing at it — a
boundary cell one block into the next region is routinely "reached" while the bot
is still technically in the previous one. Searching for a path to where you already
are returns a valid, empty, unwalkable plan, and the bot starves.

The fix is not a hand-tuned approach radius. **The block tier already has a
definition of "reached" for these waypoints** — within one block horizontally and two
vertically (the real destination has to be reached exactly) — and
the driver simply borrows it: at target-selection time, before any search is
launched, a target the bot already satisfies by that same test is committed and the
window slid forward, repeatedly, until the target is genuinely ahead. The search's
own arrival tolerance *is* the commit radius. This replaced two earlier mechanisms
that each paid for the empty search first, and a tick-counting debounce that has
since been deleted along with them.

One case deliberately does **not** slide: while the current window plan is a
[partial](#block-level), the window stays put and the bot walks the partial all the
way to its terminus before anything is re-evaluated. Sliding mid-partial re-searches
from a fresh intermediate cell on every boundary crossing, and the bot never
settles at the dead end where the bad region crossing would finally get diagnosed.

### Settled boundaries

Plans change at exactly one kind of moment: a **settled boundary**. The bot has
walked its plan to the end of what it is allowed to execute, it is standing where
it settled, and it is in a medium it actually controls — on the ground, floating in
water or lava, or holding a climbable. Ballistic states are excluded on purpose: a
bot mid-jump or mid-fall defers the few ticks to touchdown, because adopting a plan
from an airborne cell frames the plan's first step from a position the bot is
already falling past.

Everything else keys off that event. Running out of plan is itself a settle event,
not a special case. The replan triggers are all facts about the world, never
clocks: the window committed forward, the plan was consumed, a search came back
BLOCKED, the cascade re-derived the skeleton, or the terrain changed **under this
plan specifically** — the driver fingerprints the chunk versions of the columns its
current path traverses and only re-searches when one of *those* changes, counting
only edits the bot didn't make itself, so a plan is neither disturbed by a house
being built 50,000 blocks away nor re-triggered by executing its own mining.

### Repair, and one attempt per fact

BLOCKED means something specific: a search returned no path *after genuinely
exploring*. That is a new fact about the world, and the driver counts it. Exactly
one repair runs per BLOCKED result — not one per N ticks — because identical inputs
deterministically fail identically, so retrying between results is pure waste. The
repair blacklists a crossing and re-searches; the next attempt waits for the next
new fact.

Which crossing gets blamed is not a guess. A failed search reports the region
crossings its surviving search tree actually *realized*, and the blame lands on the
**first window hop it never managed to realize** — the ones it did make are
exonerated by evidence. Blindly condemning the first hop mis-blacklisted realizable
crossings whenever a search died deeper in the window.

Two guards keep the blame honest. A search that dies at the start — one expansion,
the bot's own feet and head emit no moves because it is buried — proves nothing
about any hop, so it never touches the blacklist. It gets no automatic escape
routine either: the bot reports exactly what its own cells contain, once, and holds.
Each way a bot can get entombed then gets a fix designed from that report — a
guessed-at rescue subroutine is precisely the class of bandaid this engine removes.

And the cascade only re-derives a skeleton for a bot that is off its window **and**
off its plan: the deviation test asks the block plan whether it vouches for where
the bot is standing, rather than measuring a distance, so a deliberate excursion —
lining up a fall, clipping the corner of a neighbouring region — isn't mistaken for
the bot going astray.

## Block-level

Within the current window of the skeleton, A\* runs over the recomputed nav grid,
expanding **movements** (below). This search is the hot path, and it's been through
several rounds of measured optimization — the
[hot-path](Optimizations/05_pathfinding_hot_path.md),
[fewer-nodes](Optimizations/06_fewer_nodes.md),
[macro-movement](Optimizations/07_cuboid_macro_movements.md), and
[depth-nibble](Optimizations/09_depth_nibbles.md) chapters tell that story in full, and the
[edit-overlay](Optimizations/19_overlaying_the_edits.md),
[prism](Optimizations/20_the_prism.md),
[doomed-candidate](Optimizations/21_the_doomed_candidate.md) and
[dispatch](Optimizations/22_straightening_the_dispatch.md) chapters carry it through the
2026-09 hot-path arc.
(Even the *first* search after boot is covered: the server warms the pathfinder up on
synthetic terrain at startup — `pathing.warmup` — so no player pays the JIT compiler's
one-time ~22 ms bill.) By default it runs **[off the server tick entirely](Optimizations/10_background_pathfinding.md)**,
on a pool of background worker threads with a wall-clock time budget instead of a node
cap — so a big flood no longer has to fit between two frames (`pathing.async`, on by
default; set it `false` for the old synchronous tick-thread search); the architecture
is [below](#planning-off-the-tick). The load-bearing pieces:

- **Weighted search, not provably-optimal search.** The heuristic is 3D octile
  distance scaled by a configurable greed weight (default `2.0`), plus a microscopic
  straight-line tie-break so the search threads obstacle fields instead of drowning
  in equal-cost alternatives. A bot needs a good path *now*, not a certificate of
  optimality.
- **Big open volumes are searched along their surface.** A lake whose only way out is a
  ladder is full of cheap swims that lead nowhere, and a plain search visits all of
  them. Every exit touches the surface, so a cell from which cheap moves lead off in
  every diagonal direction is skipped unless the step into it heads for the goal, or
  follows the start or an expensive move. It goes by move cost, not by block type, so
  it is not a water rule; floors and stairs are never "inside" anything. Such a route
  hugs the surface, so afterwards it is **pulled taut**: stretches of it are replaced by
  shortcuts built from the same moves at the same prices, and only where that is cheaper.
- **A heuristic that can read the map.** Octile distance is topology-blind — it
  points straight at a goal behind a wall and floods the open volume hunting a way
  through. So the block heuristic also consults the region tier: a goal-rooted flood
  over the coarse graph yields a **cost-to-goal estimate per region**, and the search
  takes the *larger* of it and the straight-line distance (both measured the same way,
  so they only differ where the region route makes a detour). A cell whose region loops
  back to the goal now reads high and is deprioritised instead of flooded — and a
  *buried* goal (an ore in no air pocket at all) is reached by seeding that flood from
  the pockets that can dig to it. The flood itself stops as soon as it has priced the
  neighbourhood of the route it found, and any region it never settled reads a provable
  lower bound anchored on the goal rather than a blank — so the guidance never simply
  runs out at the edge of the map, even when the search is forced into a wide detour.
  The [region-heuristic chapter](Optimizations/11_region_heuristic.md) tells the whole
  story; [what building that field costs](Optimizations/12_field_build.md) got its own
  chapter.
- **A goal premium that respects building.** Distance heuristics are blind to the
  fact that a goal floating over open air must be *built to* — so the search adds the
  provable placement cost of the forced climb below the goal into the estimate,
  taking the cheapest of the goal's approachable faces (faces on the far side of the
  approach are excluded, since reaching them means paying to pass the goal first —
  with the vertical build face always kept, because a floating goal forces the climb
  no matter where you come from).
- **Macro moves.** Long uniform runs (a pillar up open air, a fall down a shaft, a
  straight dig) are collapsed into single multi-block jumps, validated by a maximal
  uniform cuboid rather than a blind 1-D scan.
- **A mutable-world overlay.** Moves that break or place blocks change the world the
  *rest of the path* must be planned against. Each candidate path carries a compact
  diff of its planned edits, and every geometry read consults the diff before the
  grid — so a later move correctly sees the block an earlier move plans to place.
- **Honest partial paths.** When the search exhausts its budget, it returns its best
  progress instead of failing — but only if that progress *genuinely gets closer to
  the goal*, measured geometrically, so a cheap-but-sideways wander doesn't count —
  and truncated to the last *reversible* point, so a bot that can't place blocks is
  never marched off a ledge it can't climb back from on the strength of an unfinished
  plan. The bot walks a partial to its end and replans from there, converging on far
  goals in strides; a search whose best effort got no closer reports failure instead
  of walking it.

### Movements

Each movement is a small strategy object that knows its geometry, computes its cost
(in game ticks) for the search, and knows how to steer the bot through itself at
execution time. The current vocabulary — see [Movements](movements.md) for the full
per-movement reference, with every cost constant and its derivation:

| Movement        | Meaning                                                                    |
|:----------------|:---------------------------------------------------------------------------|
| Traverse        | Walk one block horizontally (step-assist onto slabs/stairs; may break or place to pass) |
| Diagonal        | Move diagonally across a corner (with corner-clearance checks)             |
| Ascend          | Step up one block (jump, possibly placing a step)                          |
| Descend         | Step down one block                                                        |
| Fall            | Drop multiple blocks off an edge (damage priced as cost, capped at lethal) |
| WalkOff         | Walk a one-block gap and land one down — the no-jump gap cross for spots where a jump is refused |
| Pillar          | Jump and place beneath yourself — straight up in the same column           |
| MineDown        | Dig the block underfoot and drop one — straight down in the same column    |
| Climb           | Ascend or descend a ladder, vine, or scaffolding                           |
| Parkour         | Sprint-jump a gap to a flat (1–3), rising (1–2), or falling (1–4) landing — plus offset landings one cell off the line |
| DiagonalParkour | The same running jump along a diagonal (gaps 1–2)                          |
| Swim            | Upright paddling through fluid — four lateral steps plus a straight rise and a straight sink (slow) |
| Sprint-swim     | Fast prone swimming — lateral travel only, and water only                  |
| Diagonal sprint-swim | The same stroke along 2- and 3-axis diagonals — true 3D corner-cutting underwater |
| Start / end sprint-swim | The in-place transitions into and out of the prone swimming pose  |
| Surface         | Crawl out of a submerged tunnel onto a bank and stand up as you emerge     |
| Ride bubble column | Step into an upward bubble column and let it carry you — the free elevator |

The pose-transition rows are worth a note: sprint-swimming is *stateful* (you must be in
deep water to start it, but can continue through shallows), so the search's node identity
includes the bot's pose — going prone is a real search edge, not a bookkeeping trick.
The division of labour between the two swim families follows one rule: **fluid is a
medium, not a pose.** The prone sprint-swim is fast *lateral* travel and nothing else;
everything a bot does in fluid upright — entering it from dry land, rising, sinking —
belongs to the plain Swim rungs. That is why the vertical axis and the pose transitions
both stand alone: a bot rises up a one-block waterfall upright, and stands up again
underwater rather than having to reach the surface first.

Lava rides the *same* vocabulary — there is no lava-only movement. The upright rungs work
in either fluid; only the prone sprint-swim is water-only, because vanilla will not let a
player enter the swimming pose in lava at all. What separates the two fluids is price, not
geometry: a lava cell is charged the same swim rung scaled by lava's much slower
locomotion, plus the damage it deals in the shared health currency — so a mortal bot
routes the long way around a lava lake, and a bot that can't be hurt simply swims it.

**Planned, extensible** (added later through the same interface): Crawl (1-tall gaps),
wall-clutch, boat/minecart. Profiling shows the movement-geometry logic is only ~4% of
a node expansion, so the vocabulary can keep growing without the search getting fatter.

Portals are handled above this vocabulary: known Nether portals are indexed per
chunk, and when its owner changes dimension the bot paths to the nearest known portal
and walks in.

### Folded interactions

Breaking blocks, placing blocks, and toggling doors, trapdoors, and fence gates are
**not separate moves** — they don't change your position. Instead they are folded
into the movement that needs them, as edits that add cost and validity requirements:

- *Traverse, breaking the block in the way* — costs the real mining time (block
  hardness against the best tool in the bot's inventory), plus a configurable flat
  surcharge per break (`mining.breakBaseCost` — a "reluctance to edit the world").
- *Ascend / Pillar, placing a block beneath* — requires a block to place (from the
  bot's real inventory, if the server configures it that way).
- *Walking through a hazard, or punching it out first* — where a movement's body would
  pass through a berry bush, cobweb, or fire cell, the planner prices both options at
  the same node — the pass-through surcharge versus the real break time — and folds
  whichever is cheaper. A sword-carrying bot cuts the web; a bare-handed one wades.
- Parkour and Fall, by contrast, are **edit-free by rule**: you can't mine or place
  mid-jump, so a gap that would need it simply isn't a parkour candidate.

The edits themselves execute like a player's — real mining time with the crack
overlay, real drops and tool wear, and hard refusals for owner-protected blocks; see
[Breaking & Placing](world_edits.md).

### Cost model

Costs are in **game ticks** and parameterized on the bot's configured capabilities
and inventory. Every movement is priced from vanilla's own rates: a flat walk is the
ruler at ~4.6 ticks per block; upright swimming is appreciably slower than that, and
its rise/sink rungs are derived from vanilla's in-fluid physics rather than any
published speed; prone sprint-swimming is the one move *cheaper* than walking, since it
travels at a land sprint's speed — so a bot will happily use a river as a highway.
Mining cost is the real vanilla mining time for the block and
tool; hazards are *costs, not walls* — a mortal bot pays a stiff surcharge per
fire or berry-bush cell it would pass through (an invulnerable one doesn't), cobwebs
charge everyone the slowdown physics imposes, and a fall past the safe distance is
priced by its damage rather than forbidden, up to the lethal cap. All damage shares
one exchange rate — `pathing.costPerHitpoint`, ticks per hitpoint — so "how much is
the bot's health worth" is a single number the server owner sets. Because every block
is *technically* mineable, the engine reasons in cost, never hard "blocked/clear" —
it just prefers walking down the hall to tunnelling through the wall. (The exceptions
are deliberate: owner-[protected blocks](world_edits.md#protected-blocks) are never
broken at any price, and vanilla-unbreakable blocks are walls unless the server opts
the bot into a two-minute-per-block grind.)

Notably, the **cost of placing a block is behavioral, not physical**: placing is
near-instant in-game, but a bot that scaffolds at every excuse is obnoxious, so
placement carries a configurable reluctance (plus a premium scaled by how hard the
placed block would be to mine back out — a bot carrying dirt and obsidian bridges
with the dirt). Server owners can tune all of this; see
[Configuring Orebit](configuration.md).

## Planning off the tick

A Minecraft server tick is 50 ms shared by the whole world, so for years the
question was "how do we make the search fit in it". By default it doesn't try any
more: window searches run on a small pool of background threads. The
[measurement story](Optimizations/10_background_pathfinding.md) — the cold-start
warm-up, the 8–16 ms → ~3 ms tick result, the 13,600-node search that used to be
impossible — has its own chapter. This section is the architecture, and the
architecture is mostly about **staying correct** while the world moves under a
search that no longer runs inside the world's own clock.

### The handoff

The pool is fixed at startup: daemon threads, two by default, clamped to
*cores − 2* and never fewer than one, running a notch below the tick thread's
priority. Fixed because each thread's search scratch — node table, heap, edit arena
— then grows once and serves that thread forever, which is the
[zero-allocation regime](Optimizations/02_reusing_memory.md) the hot path depends
on, multiplied by N.

The tick thread's whole job is a clean handoff. It packages an **immutable
request** — start cell, window target, the capability gate, a copy of the
inventory, the heuristic field, the budget — and gets back a one-slot mailbox it
polls. The request carries the level for *identity only*: it keys the nav-grid
chunk map, and is never dereferenced for a block. One search in flight per bot,
newest wins; superseding is advisory, so a request already running finishes and its
result is simply never adopted.

Two failure kinds are kept strictly apart, because conflating them is a real bug: a
search that ran and proved there is no path is **BLOCKED**, and blacklists a
skeleton crossing. A search that never ran — the queue was full, the worker threw —
is **rejected**, and is retried at the next boundary. Blacklisting a perfectly good
crossing because a thread pool hiccuped would poison the route for the rest of the
journey.

### The one genuinely dangerous part

Workers are readers and nothing else. They never mutate the world model, never touch
the section pool, and read through a **background grid view with no live-world
fallback** — a probe outside the built nav data reads air rather than reaching into
a vanilla chunk off-thread. The direction of that error is "the search plans a
little less at the unexplored frontier", never "the search plans through terrain
that isn't there".

That leaves exactly one hazard, and it's worth stating plainly because the fix is
the prettiest part of the design. The nav grid **recycles** section objects: when a
chunk unloads, its sections go back to a pool and the next chunk to load refills
them with its own blocks. A worker still reading one would not read stale data — it
would read *another chunk's* data interpreted as this chunk's. Not a wrong path; an
insane one.

The reflex — lock the grid — would undo the entire hot path, which reads the grid
millions of times per search. But reads were never the problem. **Reclamation** is.
So only reclamation is coordinated: a global epoch counter ticks once per tick, and
each worker publishes the epoch it started its search at (two uncontended writes per
search, nothing per node). Displaced sections aren't recycled; they're *retired*
into a grace list tagged with the epoch. Once a tick the tick thread finds the
oldest epoch any worker is still stamped with and frees only the batches retired
strictly before it. A section cannot reach a new chunk until every search that could
be holding it has finished. With async off, nothing is ever in flight and everything
drains on the next tick — the deferral is invisible.

### The budget is time, and the determinism switch

Once the search is off the tick, "stop after 10,000 nodes" can be replaced by the
thing it was always a proxy for: **stop after this many milliseconds**
(`pathing.asyncSearchBudgetMs`, default 250). The loop tests the deadline every 256
pops — one predictable branch per pop, a clock read a fraction of a percent of the
time — and returns its best partial when it expires.

The node cap doesn't vanish; it changes jobs. In time mode it becomes a pure
*memory* ceiling of 262,144 rows, bounding a worker's node table rather than its
ambition. And a budget of zero means node-cap-only, which is byte-for-byte the old
synchronous behaviour — that's what keeps benchmarks and unit tests
timing-independent, and it's what `pathing.async = false` runs (with its own node
cap, `pathing.syncSearchBudgetNodes`, default 10,000). A search that *completes*
under its deadline is identical to one that never had a deadline; the clock only
decides where a *partial* truncates, and partials are replanned at the next boundary
by construction.

### Splicing: seed → accept → adopt

A background search finishes some time after it was asked for, and by then the bot
has moved. Adopting the answer is a three-step contract, and it is a first-class
primitive rather than a special case of the driver — the same one the future
cross-dimension portal router will reuse to join leg N to leg N+1.

**Seed.** The later search is handed the earlier plan's **not-yet-applied edits**
as a baseline, so it prices the world as it *will be* when the bot arrives, not as
it is now. That snapshot is a latest-wins fold of the plan's unexecuted steps: walk
them last-to-first, first-seen-wins per cell, so a cell edited twice resolves to the
edit of the later step — the state after executing all of them in order. It is a
flat *copy*, not a reference, because the plan it came from may be discarded at any
window swap and the search reading it may be on another thread.

The ordering inside the search is load-bearing. When the search rebuilds the edit
diff for a candidate node, it walks that node's own ancestor chain first and folds
the baseline in **afterwards**. First-seen-wins then makes the path's own edits
correctly *shadow* the baseline, because the baseline is the older history. Fold it
first and a block the new path plans to break stays sealed behind an inherited
promise.

**Accept.** The later search started from a *predicted* cell. At the boundary the
prediction is tested against where the bot actually stands: Chebyshev distance
across all three axes, within 3 blocks. Inside that, the adopted plan's own window
machinery absorbs the small start error. Outside it, the prediction was wrong and
the plan is discarded **wholesale** — a rejected plan is never repaired, it is
re-searched from the bot's real floor. The tolerance is deliberately smaller than a
region, so arriving in a parallel tunnel is rejected rather than walked from the
wrong corridor.

Acceptance has a second half that pure geometry misses: the bot must also be either
*at* the cell the search started from or standing somewhere *on the resulting plan*.
If it walked ahead while the search ran, the follower simply enters the new plan
part-way along; if it is neither, the result is dropped and re-requested from where
the bot really is.

**Adopt.** Only at a settled boundary, and only between movements. A verdict reached
while a movement is still executing is *armed* rather than applied: the follower
truncates its current plan at that move — "the plan now ends when this movement
ends" — and the swap consummates the moment the move completes. No plan ever changes
under a bot mid-jump.

### No pause at the seam

Adopting a finished search at a boundary is correct but still leaves a beat where
the bot arrives and waits. So the driver plans ahead. Once the current window's plan
is more than half walked, it submits the **next** window's search early, starting
from the plan's predicted end cell and seeded with the edits not yet applied. The
result **parks**: the bot hasn't reached the predicted start yet, so there is
nothing to adopt. Each subsequent boundary re-tests the parked plan's seam, and on
acceptance it is adopted with no search pause at all — the bot flows through the
seam.

Parking is conservative in every direction. One pre-plan attempt per window target,
so a failed or parked precompute isn't resubmitted every tick. A parked plan is
dropped outright if the window target moves on, if the walked plan is refreshed
because terrain changed, or if the plan it was anchored to is discarded — its start
was one of that plan's waypoints, and a prediction resting on a dead plan is worse
than no prediction.

## Execution

A plan is worthless if the bot can't walk it, and Minecraft movement is too messy for
"teleport along the waypoints." The bot is a real server-side player entity running
the full vanilla player tick, and execution is deliberately **reactive**: every tick,
each subsystem looks at what is *currently true* and drives toward what the plan
wants, rather than trusting a remembered checklist.

- **Multi-step movements are phase plans.** A pillar is "jump, then place under
  yourself, then land"; a parkour jump is "run, take off, land." Movements that need
  this declare an ordered list of phases, each with the geometry it must establish
  (a cell that must be air, a cell that must be footing) and the inputs to hold. The
  runner re-checks every requirement against the live world each tick — if a block
  the plan believed broken is still there, it mines it again; if a pillar's footing
  never took and the bot fell back down, the phase cursor resets and it re-attempts.
- **Mining takes real time.** The bot digs like a player: equips its fastest tool,
  faces the block, shows the crack overlay, and breaks the block on the exact tick
  vanilla mining would — with proper drops, XP, and tool wear. A break continues
  only while the mover keeps requesting it, exactly like holding the mouse button.
- **Re-planning is boundary-gated.** The bot re-plans when it commits past a window
  boundary or when the world genuinely invalidates the plan — not on a timer, and
  not because a transient mid-jump position looked wrong. Every trigger listed
  under [settled boundaries](#settled-boundaries) is a fact about the world; there
  are no tick-counting stuck detectors and no off-course recovery mode. A bot with
  no plan **waits** for one rather than improvising a straight line at the goal,
  because improvising is how a bot walks off the ledge its planner had already
  refused.
