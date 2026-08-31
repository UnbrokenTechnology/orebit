# DESIGN: Air nodes — decomposing "step off and fall" into "move to air, then Fall"

**Status: DRAFT — pre-ratification (2026-08-31).** Written for owner review after the hang-sourced-Fall
wedge (flagship attempt 5, (627,·,837/838)); nothing here is implemented. The immediate wedge is fixed
in-model (`hangdrop` card + the fall-phase `holdUntilOverTargetColumn`), which does not prejudge this
design — hang exits belonging to the cling is a strict subset of it.

## 1. The problem with the fused Fall

Today `Fall` (and its relatives `WalkOff`, and the descending tiers of `Parkour`) fuse two physically
distinct acts into one edge: a LATERAL entry (walk off a lip, cling-step off a vine, arc over a gap)
and a VERTICAL drop. The planner prices the fused edge as if the entry deposits the bot at the top of
the destination column; the follower then has to make that true with whatever lateral authority the
entry stance actually has.

That smuggled lateral component is the root of a whole wedge family:

- **The hang release (attempt 5):** a hang has NO lateral authority. Released with vel≈0, air control
  (~0.02 b/t²) needs 4–5 blocks of drop per column of drift, so the bot entered the target column
  below its curtain's gap and bobbed on the lower run forever. (The proximate defect was the walkoff
  phase being skipped for airborne starts — but the deep defect is that the *edge shape* demanded a
  lateral entry the stance couldn't produce.)
- **WalkOff's ballistic cross:** an entire movement class exists only because the fused model needs a
  special case for "the entry needs momentum".
- **`Fall Is Not Vertical` (ratified):** the planner must never model fall parabolas — yet the fused
  edge IS a parabola in one edge. The ratification is honoured today by servo heroics, not by the
  model.

## 2. The proposal (owner's sketch, 2026-08-31)

Let AIR CELLS be valid node targets. Any movement may end "standing on air":

| Entry | Owner | Physical act |
|---|---|---|
| walk off a lip into the adjacent air cell | Traverse / Diagonal | full-speed step-off — the lateral is spent while GROUNDED, where authority is real |
| cling-step off a climbable into air | Climb (lateral) | sneak-held cling to the boundary; losing the cling IS the crossing (the V./../.V argument — no target-column climbable needed) |
| swim out of a waterfall / column side | swim family | the water exit deposits the bot in air |
| jump an arc that ends in air | Parkour | clears a gap and keeps falling — e.g. gap-cross into a deep water landing |

From an air node, exactly ONE movement is emitted: **Fall — now truly straight down** — whose landing
scan (standable / water / hang / clutch) is the air node's own column. Many air nodes emit nothing
(no safe landing) and are dead ends the search never profits from.

What this buys:

- Every entry mode has its rightful owner and its own vetted servo; Fall's follower becomes a pure
  vertical drop-control with no lateral demand at all.
- `Fall Is Not Vertical` becomes true by construction, not by servo.
- WalkOff likely dissolves: Traverse-to-air (with the honey/no-jump entry condition) + Fall.
- New routes: Parkour-over-gap into a deep-water landing far below; swim-out-of-a-waterfall exits;
  hang exits into open air (currently physically indeterminate) become Climb-to-air + Fall with an
  exact release point.

## 3. The perf question (the owner's stated concern)

Fear: air nodes explode the frontier, and Parkour emitting air continuations at every gap distance
multiplies the expensive vertical landing scans (SHORELINE's pathology is ~197-cell scans to refused
water landings).

**Proposed structural answer: the landing scan is the AIR NODE's property, evaluated lazily when the
node is POPPED — never the entering edge's property.**

1. *Emitting* an air node is nearly free: its passability is already proven by the entering move's
   own clearance checks (a Parkour arc that ends in air has already verified those cells).
2. The scan runs only if A\* actually pops the air node. Air nodes carry the committed fall's cost
   basis (entry cost + at least one block of drop + unknown-landing pessimism/optimism per the
   ruling below), so they rank behind every solid continuation and mostly never pop.
3. **Deduplication — the sleeper win:** today every popped ledge cell rescans its four neighbour
   columns independently; three ledge cells around one pit scan the same column three times. One
   air node per column scans ONCE, shared by every entry edge that targets it. On fall-heavy shapes
   (CLIFFS) this could be a net reduction.

Canaries: **CLIFFS** (fall/walk-only) and **SHORELINE** (the water-refusal guard — its per-pop
cardinal scans are exactly what would migrate into air-node pops; the refusal must stay cheap or be
cached per column). Full paired interleaved A/B on the whole suite per the standing protocol, plus a
new fixture if CLIFFS doesn't exercise multi-entry dedup.

## 4. The surgery (honest scope)

- **Node identity:** the key is `(x,y,z,mode)` with STANDING/PRONE and an implicit standable-floor
  invariant. Air nodes need either a FALLING mode bit or relaxing the invariant — touching dedup,
  the plan-frame convention (`fromFootY`/`toFootY` presume floors), reconstruct's `feetYOf`, and
  every envelope's band arithmetic.
- **Fall's entanglements migrate:** clutch emission (place-on-the-way-down), hang arrest (§3.1),
  the water cushion arc, softness gates, the release-drop — each either moves onto the air-node
  Fall or stays as a fused special case during transition.
- **Region tier:** unchanged in structure (fragments don't model moves), but edge realization costs
  shift; persisted invalidation sigs are caps-derived only, so no schema impact expected.
- **Follower:** into-air steps need a `done` that fires airborne over the target column (a new
  completion class — today only settled states complete steps); the subsequent Fall begins already
  airborne, which is exactly the shape the walkoff-skip bug punished — the phase model must treat
  airborne-begin as the NORMAL case for air-node Falls.

## 5. Open rulings needed (owner)

1. Node identity: FALLING mode bit vs relaxed floor invariant?
2. Which movements may target air in v1? (Traverse/Climb only first, Parkour later?)
3. Scan laziness: on-pop as proposed, or eager-with-cache?
4. Cost attribution: how much of the fall is priced into the air node itself (ranking pressure) vs
   the Fall edge (honesty)? Unknown-landing air nodes: optimistic (frontier style) or refused?
5. Parkour: air continuations only where the aligned scan found no solid landing, or always?
6. WalkOff: dissolve into Traverse-to-air + Fall, or keep during transition?
7. Clutch/hang/cushion: migrate in v1 or keep the fused Fall alongside until parity?
8. JMH acceptance: the standing ≥3%-win-no-regression bar, or a relaxed bar given this is a
   correctness/architecture arc (owner precedent O5 accepted +4–8%/node for the diagonal pair)?

## 6. Staging sketch

1. (DONE, separate) `hangdrop` card + fall-phase hold — un-wedges the flagship in-model.
2. Design ratification of §5.
3. v1: air nodes reachable from Traverse/Climb only; fused Fall retained for everything else;
   JMH A/B + course sweep.
4. v2: Parkour-to-air + WalkOff dissolution; flagship soak.
5. v3: clutch/hang/cushion migration; delete the fused edges.
