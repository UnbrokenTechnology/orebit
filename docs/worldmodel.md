# World Model

The world model is how Orebit perceives Minecraft efficiently enough to plan over
millions of blocks without slowing the game. It has two resolutions: a **recomputed
fine layer** (per-block nav data, near the bot) and a **coarse region layer** (a
fixed-grid cost pyramid spanning the explored world).

## Block-Level

To rapidly evaluate what movements are possible from a block, we precompute a
**NavBlock** — a behavioral fingerprint of a block state, packed into a single
64-bit `long`.

> **Note:** an earlier design stored a fixed 8-bit bitfield per block (stand
> height / headroom / slow / hardness). That has been **superseded**: the property
> set pathfinding actually needs (height, shape, climbable, fluid, gravity,
> damaging, slowing, replaceable, hardness, best tool, tool-required, openable,
> portal) is far larger than 8–16 bits, so we pack it into a 64-bit descriptor and
> store an **index into a descriptor table** per cell instead of inlining the data.

Key decisions:

- **Identity is per-`BlockState`, not per-`Block`.** Orientation changes navigation:
  north-facing stairs can be ascended from the south but not the north; growth stages
  change whether you can walk through or stand on a block. Keying on the block alone
  loses this. The openable family shows how tightly the fingerprint packs: doors,
  trapdoors, and fence gates are told apart by one small "openable kind" field, and
  share common facing / top-or-bottom-half / open / hand-toggleable fields (stairs
  reuse the same facing and half slots; a fence gate packs only open +
  hand-toggleable — its facing is behaviorally void, since a closed gate blocks
  every crossing alike and an open one is just air) — so a trapdoor's whole navigation identity,
  which wall its open panel hugs, which half its closed plate sits in, and whether
  the bot may toggle it by hand, costs no new bits at all.
- **The packed `long` is simultaneously the data and the dedup key.** Two block states
  that pack to the same bits behave identically to the pathfinder, so they *are* the
  same **navtype**. That behavioral dedup collapses Minecraft's ~28,000 block states
  into a few hundred distinct fingerprints (**roughly 400–600**, and the exact number
  moves with the Minecraft version and with how many blocks you protect), so the index fits
  comfortably in a `short` and the whole descriptor table is a few kilobytes — small
  enough to live in L1 cache. Every question the planner asks ("is this damaging?",
  "how slow is walking through it?", "is it climbable?", "is it a portal?", "has the
  server owner [protected it](world_edits.md#protected-blocks)?") is one
  array read and a shift-and-mask. The full story of the fingerprint — including the
  speculative field that cost half the table — is in
  [Block Fingerprints](Optimizations/03_block_fingerprints.md).
- **The grid entry is one `short` per cell**, holding *both* resolutions the planner
  reads: the low **10 bits** are the navtype index (1024 possible — ~1.7× headroom
  over the measured count), and the high **6 bits** are precomputed
  *neighbour-property flags* — walkable headroom above the floor (that one takes two
  bits), "breaking or placing **here** will drop a gravity block", "there's fluid
  touching this cell, so opening it up may flood it", "there's a
  walk-through hazard in the body space", "there's something in the body space that
  slows you as you pass through it".
  Most of these are multi-cell facts the movement code would otherwise re-derive on
  every search expansion; computing them once at build time turns them into a single
  masked array access. That accounts for all sixteen bits exactly — **the cell is
  full**, which is why new per-cell facts have to earn their place by displacing
  something rather than being added on the side.
- **A parallel depth byte per cell** rides beside the `short` grid — two nibbles
  answering the two *vertical* questions the search asks most: how far down is the
  first standable floor (consumed by falling moves — one read instead of a downward
  scan), and how many identical cells sit directly above (consumed by the
  macro-movement layer's uniform-cuboid proofs). Keeping it a *separate* array —
  rather than widening the hot `short` — is deliberate: the millions-of-reads path
  keeps its cache density, and only depth's few consumers touch the second array.
  The measurements are in [Depth Nibbles](Optimizations/09_depth_nibbles.md).

This per-block nav data is **recomputed when a chunk loads** (deterministic, sub-ms
per chunk) rather than saved to disk, and patched in place when a block changes
(the depth nibbles repair with a bounded fixpoint walk — at most 15 cells up or down
one column). Uniform sections (≈60% are all-air) are classified once and filled, not
scanned. Sections are built by chunk column, and each section's build **overscans
three rows into the section above**, so the precomputed neighbour flags are exact
across vertical section seams — a hazard sitting just across the boundary is seen,
not defaulted to air.

## Region-Level

Above the block layer, the world is divided into a **fixed cubic grid** of
16×16×16-block regions (an implicit octree — parents are simply the 2×2×2 group of
their children, until a cell grows tall enough to span the whole world vertically, at
which point there is nothing left to halve and the tree flattens into a quadtree),
not semantic flood-filled regions. A fixed grid makes block→region assignment trivial
(coordinate math), makes block place/break updates O(1), and gives a clean
merge-of-children aggregation up the pyramid.

The core design commitment: **store cost, not connectivity.** In Minecraft every
block is *technically* traversable — you can always mine through — so the region
lattice is never "disconnected"; the only honest question is *how expensive* a
crossing is. Storing costs also sidesteps the classic hierarchical-pathfinding
maintenance trap: precomputed *entrances* (border-crossing transition nodes) can be
created, split, or merged by any single block edit, while a cost is just a scalar
recomputed from the region when the region changes.

What each region stores:

- **Fragments** — the region's passable space, as its 6-connected components (usually
  one; a handful in cave systems), each recording which of the region's faces it
  reaches and the 2D footprint of that opening on the face. Two cells in the same
  fragment are cheaply traversable; different fragments mean an expensive dig between
  them. **Every** component is kept, however small. An earlier version discarded any
  component with nowhere to stand, which quietly erased real structure: a region
  bisected by a wall read as a single uniform box with both halves "connected", and
  isolated water pockets were invisible to the region layer entirely. Keeping all the
  components and *annotating* each one with what it is (below) recovers that truth at
  no extra cost, because the flood computes the components either way — the change was
  from a filter to a label.

  A region that is **truly** uniform still stores no fragments at all, just its kind:
  **solid** (nothing passable — mine through, cost from average hardness), **air**
  (every cell passable, no floor anywhere, and provably dry — a one-way chute, where
  falling in is cheap and pillaring out is dear), or **water** (every cell passable,
  no floor, all water — a symmetric swim). Anything less uniform than that takes the
  fragment path and gets exact per-fragment types: an ocean *surface* slab, or a
  pillar standing in open air, used to be flattened into a blind uniform kind and now
  keeps honest, disjoint footprints.
- **Two type bits per fragment — S and W.** They are independent existence claims,
  not a partition, so a component that mixes media stays one fragment:
    - **W (*has water*)** — the component contains at least one water cell.
    - **S (*surfaceable*)** — some cell of the component is a place the bot can *be*,
      with air above it. Footing is a standable floor directly below, or water at the
      cell to tread, or a climbable to grip; headroom must be air, not more water.

  Four rows fall out: dry land is S, an ocean surface is S·W, a submerged floor or a
  sealed underwater pocket is ¬S·W, and open air with no footing anywhere is ¬S·¬W.
  The two bits then earn their place twice over.

  They **price** transit. A fragment carrying water swims its horizontal leg at 0.77
  of the walk rate — sprint-swimming genuinely beats walking — and a fully submerged
  ¬S·W fragment, where the vertical leg is *provably* swum rather than walked, swims
  in all three axes at that one rate. A merely wet fragment gets only the horizontal
  discount: W is an *existence* bit, and a fragment that happens to contain water is
  no proof its vertical extent is water, so discounting the climb through a wet cave
  with a dry floor once manufactured phantom ascents the bot could not perform.

  And they **gate**. A ¬S·¬W fragment is pure air with nothing to stand on and
  nothing to swim in, so a bot that cannot place blocks may only *fall* into it —
  entering it sideways or from below is physically impossible for that bot, and those
  edges are never offered. (A bot that can place blocks keeps them, priced as the
  pillaring it would actually have to do.) This is the old whole-region air gate,
  relocated to the individual fragment where it is exact.
- **What counts as open space to the flood.** The region-level flood is deliberately
  more generous than the block layer. Doors, trapdoors and fence gates — iron ones
  included — flood *as air*, and so do climbables: ladders, scaffolding, and the vine
  family. A ladder is passable on five of its six faces and the sixth adjoins a wall
  by definition, which makes it arguably more open than air; a closed door is just a
  wall the bot opens as it walks through. The optimism is bounded rather than
  unchecked — the region layer only proposes a corridor, and the block layer refuses
  any crossing it cannot actually realize, with the refusal recorded so the region
  search stops proposing it.

  A climbable also counts as **footing** for the S bit, for exactly the reason water
  does: vanilla holds the bot on a rung indefinitely, so it is somewhere you can
  arrive, not merely somewhere you fall through. Without that term a bare vine shaft
  is ¬S from top to bottom, which types it as pure air — a one-way chute the region
  layer will not route *up*. Measured on a 200-rung shaft: the region search reported
  the goal at the top as unreached and aimed its window at the ground some 320 blocks
  *below*, after which the block layer exhausted itself trying to path down through
  open void.
- **A hard cap of 61 fragments, and an honest sentinel when it trips.** Adversarial
  terrain — a checkerboard of blocks, a cloud of speckle — can shatter one region into
  hundreds of components, inflating both the stored record and the number of nodes the
  region search has to expand. So the count is capped: past 61 components the region
  **collapses**, discarding its fragment structure and becoming a single homogeneous
  mass whose crossing cost is derived from its passable-cell fraction (more air,
  cheaper to cross). That is safe precisely because the block layer is always the
  source of truth. The cap is 61 rather than a round 64 because the search's 6-bit
  fragment-id field reserves its top three values as sentinels: the virtual goal node,
  the search root's non-existent predecessor, and the virtual fragment an optimistic
  corner-cut routes through.

  A collapsed region and a region that honestly has nothing passable both end up
  holding zero fragment records, but they are not the same region, and the on-disk
  format keeps them apart: the 6-bit fragment-*count* field spends its top value, 63,
  as a "collapsed" sentinel, which frees 0 to mean an honest zero. Before that, every
  zero-count region was re-flagged as collapsed when it loaded, so a region's content
  signature drifted across a save-and-reload. It is the same trick the depth nibbles
  above use: most of a small field counts exactly, and its top values are spent
  saying the things a count cannot.
- **Costs derived, not stored — and tool-aware.** A region stores only geometry
  (fragment footprints), the two type bits above, and a pair of 4-bit nibbles —
  average solid hardness and passable-cell fraction; the actual crossing
  costs are computed from those on demand, so a single block edit never invalidates a
  stored cost table. Crucially, the dig cost is priced in the **same currency the bot
  uses**: the hardness nibble is turned into real mining ticks against the bot's
  *actual* tools at plan time, and the model is deliberately two-term — you pay to
  walk the tunnel *and* to break the two-block-tall body in the way — so **digging is
  never cheaper than walking the same distance** for any tool. (An earlier flat,
  tool-blind dig cost priced soft dirt below a walk, which had the bot happily tunnel
  straight down through a hillside instead of strolling to the cave mouth twenty
  blocks over. The [region-heuristic chapter](Optimizations/11_region_heuristic.md)
  follows where honest dig-versus-walk costs lead.) The recomputed block layer still
  supplies final exactness on approach.
- **A pyramid of coarser levels** — parent regions merge their children's fragments,
  so the same machinery plans at 16, 32, 64… blocks per cell, and a route across
  tens of thousands of blocks is a short search at a high level. A merged fragment's
  type bits are the OR of the pieces fused into it: a coarse fragment claims a surface
  or water if any part of it had one.

Regions whose chunks aren't loaded yet default to **optimistically cheap** — the
planner assumes unexplored terrain is crossable and lets the fine layer correct it
on approach. (The alternative — assuming the worst — could refuse a route that
actually exists.)

Two more pieces round out the layer:

- **Portals as local facts.** A Nether portal is indexed in the chunk that contains
  it, not in a global portal table (technical players build tens of thousands). The
  bot uses the index to follow its owner across dimensions: find the nearest known
  portal, path to it, walk in.
- **Resource octree** — per region, a sparse count histogram over tracked
  resource classes (ores, logs, chests, crops), rolled up the same pyramid, so "find
  the nearest diamonds" ascends until a super-region contains some, then descends
  into the densest children. This backs [`/bot find` and `/bot gather`](gathering.md)
  and the `/bot report` abundance compass, and it's tallied in the *same* single
  classify pass that builds the nav grid — so it costs no extra world scan.

The fine nav grid costs no disk at all (recomputed). The coarse layer **persists**:
each dimension's cost and resource pyramids — along with the
[learned dead-end crossings](pathfinding.md#region-level) the region planner
accumulates — are written to `<world>/orebit/<dim>/`, split
into per-region shard files (one per 32×32-chunk area, the same footprint as a vanilla
`.mca` region) plus a small per-dimension summary, so a restart doesn't have to re-explore
and the bot still knows the lay of distant land it visited sessions ago. The files are a
rebuildable cache — safe to delete, and if one is missing or corrupt the layer just rebuilds
it from the live world. Full detail — what's written where, and what an admin can safely do
with it — is on the [Saved Data](persistence.md) page.
