# DESIGN — Fluid-flow prediction ("will breaking this cell admit fluid?") — CONDENSED

**Status: SHIPPED 2026-08-17**, plus two later ratified amendments folded in (§3's `FLUID_LEVEL`
widening 2026-08-20; §4.3's gravity reframe 2026-08-21). The per-cell edit-expectation set that §8.3
called a *prerequisite* also shipped (`NavGridUpdater.expectFloodedBreak`). What remains genuinely
open is listed in §10 and §11 — read those before extending anything here.

**Why this doc still exists after shipping.** §1 is a **bytecode-verified vanilla reference** for
fluid SPREAD that no Javadoc carries and that cost real disassembly time; §8's inexactness table and
§4.2/§8.2's owner rulings are the record of what was deliberately NOT modelled and why. The funnel's
mechanism is carried in full by `EditScratch.fluidVerdict`'s Javadoc — this doc does not restate it.

**Provenance for §1.** Disassembled with `javap -c -p` from the Loom-cached Mojang-mapped merged jar,
**MC 1.21.11** (`FlowingFluid`, `WaterFluid`, `LavaFluid`, `EmptyFluid`, `SimpleWaterloggedBlock`). A
1.20.1 read (2026-08-10) agreed structurally; names drifted (`canSpreadTo`→`canMaybePassThrough`,
`SpreadContext` added). **Versions between are unchecked** (§11.2). Several claims were additionally
corroborated by owner in-game experiments, noted inline — those experiments are the reason three
earlier drafts of this model were discarded.

Companion: `NOTES-vanilla-fluid-physics.md` covers the disjoint ENTITY-side model (how a body moves,
poses and takes damage *in* a fluid).

## Where the code lives now

- `src/main/java/com/orebit/mod/pathfinding/blockpathfinder/EditScratch.java` — `fluidVerdict` (the
  §5 funnel, all three tiers), `SLOPE_FIND` (the nether pin), `canFlowDown`, `mayEdit` (the
  fold-sited §4.3 gravity gate)
- `src/main/java/com/orebit/mod/worldmodel/navblock/NavBlock.java` — `FLUID_SOURCE` bit 52,
  `FLUID_LEVEL` bits 53–55, `isFluidMinLevel`, `isSwimmableWater/Lava`
- `src/main/java/com/orebit/mod/worldmodel/pathing/NavFlags.java` + `NavSectionBuilder.java` +
  `EdgeScatter.java` — `HAS_FLUID_NEIGHBOR` and `RISKS_GRAVITY`, both scattered
- `src/main/java/com/orebit/mod/pathfinding/blockpathfinder/PathEdits.java` / `StepEdits.java` /
  `EditSnapshot.java` — the `BROKEN_WATER` / `BROKEN_LAVA` kinds and their threading
- `src/main/java/com/orebit/mod/pathfinding/blockpathfinder/MovementContext.java` (`WATER_DESC`/
  `LAVA_DESC`, the lava-exposure term) + `movements/MineDown.java` (per-level stance + exposure)
- `src/main/java/com/orebit/mod/pathfinding/PathPlan.java` `expectOwnEdit`/`prescribedBreakKind` →
  `worldmodel/pathing/NavGridUpdater.expectFloodedBreak` — the §8.3 two-phase expectation
- `src/main/java/com/orebit/mod/CaveInCourse.java` — the live §4.3 proof course
- Tests: `worldmodel/pathing/FluidFlowVerdictTest`, `FluidExpectationTest`, `ScatterIdentityTest`,
  `ScatterPatchIdentityTest`, `CrossChunkScatterTest`, `pathfinding/PathPlanBreakKindTest`

**The problem this closed.** The planner never knew whether digging near fluid floods the cell it
digs. It routed `MineDown` through water when a dry column sat two blocks over, dug, flooded, ate a
NavGrid invalidation, and replanned — repeatedly. Pricing the *stance* (core `454c28c`) fixed the
cost of mining while already wet; it did nothing about *choosing* to get wet.

---

## §1 Vanilla facts (bytecode-verified, 1.21.11) — the reference half of this doc

### §1.1 `spread()` — TWO mechanisms, do not conflate them

```java
if (canMaybePassThrough(DOWN) && belowFluid.canBeReplacedWith(...) && canHoldSpecificFluid(...)) {
    spreadTo(below);
    if (sourceNeighborCount(pos) >= 3) spreadToSides(...);
    return;                                              // early return
}
if (state.isSource() || !isWaterHole(pos, ..., below, belowState)) spreadToSides(...);
```

**Mechanism 1 — is lateral spread ELIGIBLE?** **Necessary, not sufficient**: it decides only whether
`spreadToSides` is *called at all*. Mechanism 2 then selects the direction set — which may be zero,
one, two, three or all four directions. Nothing here ever means "fluid WILL arrive".

The down-gate is `canBeReplacedWith`, **not** "is there air below":

- `WaterFluid.canBeReplacedWith` = `direction == DOWN && !fluid.is(FluidTags.WATER)` → **false when
  water replaces water.** `EmptyFluid`'s returns `true` unconditionally.
- ⇒ the down-branch is live **only while the cell below is genuinely empty**. In a settled world that
  is never, so the else-branch governs.
- `isWaterHole(pos)` returns **true when the cell below already holds the same fluid** (an `isSame`
  check precedes the `canHoldFluid` fallback).
- `sourceNeighborCount` counts the **4 horizontal** neighbours that are **sources of this fluid**.

**Steady-state table** (what a settled NavGrid actually sees):

| fluid cell | spreads laterally? |
|---|---|
| **source** | **eligible** — `isSource()` short-circuits |
| flowing, same fluid directly below (mid-fall column) | **not eligible** |
| flowing, resting on solid | **eligible** |

A waterfall's *column* is inert; its *source* and its *pool* are eligible.

**Mechanism 2 — which directions get it** (`getSpread`):

```java
int minDist = 1000;
for (Direction d : horizontals) {
    if (!canMaybePassThrough(d)) continue;
    int dist = ctx.isHole(next) ? 0 : getSlopeDistance(next, 1, d.getOpposite(), ...);
    if (dist <  minDist) map.clear();
    if (dist <= minDist) { map.put(d, ...); minDist = dist; }
}
```

`getSlopeDistance` returns `depth` on finding a hole and recurses only while
`depth < getSlopeFindDistance()`. Starting at depth 1:

| fluid | slopeFind | dropOff | hole DETECTED to | physically REACHES |
|---|---|---|---|---|
| water | 4 | 1 | **5** | **7** |
| lava (overworld) | 2 | 2 | 3 | 3 |
| lava (nether/ultrawarm) | 4 | 1 | 5 | 7 |

**Water has a 2-cell blind band at 6–7**: it reaches a hole it cannot see, so every direction ties at
the 1000 sentinel and it spreads everywhere. *Owner-measured independently* (hole ≤5 → flows only
toward it; hole at 6–7 → spreads laterally anyway).

**`<=` means TIES ALL WIN — and this, not the winner, is what we need.** The loop keeps every
direction whose distance equals the running minimum (`map.clear()` only on a *strictly* smaller one),
so the result is a direction SET.

**Distance is shortest-path over passable cells — Manhattan in open terrain, never Euclidean.** The
recursion walks horizontal neighbours, excludes the backtrack (`d.getOpposite()` is passed down), and
returns the smallest depth at which a hole appears. *Owner-verified twice:*

- **Two holes, each 3 away** (opposite, or at 90°) → both tie → water runs in **two** straight lines.
- **One hole 1 south + 3 east** (Manhattan 4) → east and south both return depth 3 → both flow, and
  every cell on any shortest path fills, producing a **2×4 rectangle**. Euclidean distance cannot
  explain that shape; Manhattan predicts it exactly.

⇒ **The only question the planner needs is the tie test:** does the broken cell's direction **tie or
beat** the minimum over the other candidate directions? A tie is a YES. We never need the winning
direction, the flood shape, or the path fluid takes.

**Flow direction is not persisted to the blockstate.** Slope distances, hole positions and the winning
direction are recomputed from live geometry on every evaluation and stored nowhere (`SpreadContext` is
`new`'d inside `getSpread`, caches only by positional offset, and dies with the call). The observed
"beeline to a hole" is emergent, not remembered. ⇒ **There is no cheap stored fact to read instead, at
any level of the game's own model** — which is why §2 concludes the search must be reimplemented.

### §1.2 What can RECEIVE flow

`canMaybePassThrough(dir, …)` = `!isSourceBlockOfThisType(neighbourFluid)` ∧
`canHoldAnyFluid(neighbourState)` ∧ `canPassThroughWall(…)`. Note the first clause: **a direction
whose neighbour is already a source of this fluid is excluded from the spread map entirely.**

`canHoldSpecificFluid` → for a `LiquidBlockContainer`, `SimpleWaterloggedBlock.canPlaceLiquid` is
`return fluid == Fluids.WATER;` — **reference identity against the SOURCE singleton**. Lateral spread
carries `getFlowing(amount - dropOff, false)`, whose type is `Fluids.FLOWING_WATER`, a **different
object**. Therefore:

> **Flowing fluid can never enter a dry waterloggable block.** Slabs, stairs, fences, walls, panes,
> trapdoors and ladders are all **walls** to lateral spread.

*Owner-verified:* water stops dead at a bottom slab in a trench; an unwaterlogged trapdoor beside a
source behaves exactly like a full block.

**Bytecode addendum (2026-08-17, adversarial review):** the wall property holds for the *entire slope
competition*, not just entry. `getSpread`'s direction loop gates each candidate on
`canMaybePassThrough` AND `canHoldSpecificFluid(getNewLiquid(...))` *before* `isHole`/
`getSlopeDistance` run, and `getSlopeDistance`'s recursion gates every neighbour on `canPassThrough` =
`canMaybePassThrough ∧ canHoldSpecificFluid(getFlowing())` — reference-identity-false for every
`SimpleWaterloggedBlock`. So dry waterloggable partials never lower any direction's minimum, and the
funnel's passable-shape reduction matches vanilla for them exactly. The residual divergence runs the
OTHER way: `canHoldAnyFluid` excludes doors, signs, ladders, sugar cane, bubble columns and portals,
which the descriptor reads as passable — the funnel can see a drain path vanilla cannot, predicting
dry where vanilla floods. Errs dry, recoverable (§8's zero-collision-décor row).

### §1.3 `canPassThroughWall` — face occlusion, both sides

```java
if (toState.getCollisionShape(...) == Shapes.block()) return false;   // neighbour full
if (state.getCollisionShape(...)   == Shapes.block()) return false;   // OWN cell full
if (both == Shapes.empty()) return true;
return !Shapes.mergedFaceOccludes(ownShape, neighbourShape, dir);
```

The fluid's **own** shape can wall it in — which is how a waterlogged partial behaves.
*Owner-verified* on a waterlogged trapdoor, per-face exactly as `mergedFaceOccludes` predicts:

| trapdoor | shape | DOWN face | lateral face |
|---|---|---|---|
| `open=false` (horizontal, on the floor) | `box(0,0,0, 1, 3/16, 1)` | **fully covered** → no flow down | 3/16 strip → flows laterally |
| `open=true` (vertical panel) | 3/16 thick, full height, one side | 3/16 strip → flows down | **fully covered** on the facing side → no flow that way |

### §1.4 Fluid arrives LATE — the spread delay

`getSpreadDelay` returns `getTickDelay`, per fluid and dimension (bytecode-verified):

| fluid | ticks per spread step |
|---|---|
| water | **5** |
| lava, overworld | **30** |
| lava, nether (ultrawarm) | 10 |

A predicted flood is **not** present the instant the block breaks: the cell is genuinely air for at
least 5 ticks (water), plus 5 more per cell of travel — fluid three cells away takes ~15. **The diff
and the world therefore disagree for a bounded window after every fluid-verdict break.** Consequences
and the shipped answer: §8.3.

### §1.5 Fluid is event-driven (the BUD rule)

A fluid cell re-evaluates **only** on a scheduled tick or a neighbour block update, and block updates
reach the **6 orthogonal neighbours** of the changed cell. *Owner-verified:* digging a hole beside a
draining source changed nothing until an unrelated block placement delivered an update, at which point
the source immediately re-targeted the nearer hole.

Two load-bearing consequences:

1. **The fluid in the NavGrid is stable by construction.** A settled world stays settled. No fluid
   simulation is needed to keep the grid honest.
2. **The only flooding the planner must predict is flooding the bot itself causes** — its break *is*
   the update.

A corollary that killed an earlier draft: the flood does **not** trail a descending dig. Breaking
`E-1` notifies `E`, `E-2` and `E-1`'s laterals — **not** the fluid beside `E`. So each level's flood
decision is made once, when that level is broken, and at that instant the cell below is still solid ⇒
**`E` is never a hole at the moment of its own break.** It always competes on slope distance; it never
wins at 0.

---

## §2 What is storable, and what is not — the rule that forced a lazy funnel

| fact | nature | home |
|---|---|---|
| is this fluid a source | per-blockstate | **descriptor bit** (§3) |
| is this fluid at minimum level | per-blockstate | **descriptor bit** (§3) |
| is any fluid orthogonally adjacent | per-location, 6-neighbour dilation | **flag bit**, scattered (§4) |
| **drain distance / "already draining"** | 5-deep search over live geometry | **NOT STORABLE** |
| **break ORDER** | a property of the plan, not the world | **NOT KNOWABLE at classify time** |

**Why drain distance cannot be a bit** (do not re-propose it): it is a property of the
*neighbourhood*, not the block, so it cannot be a navtype — two byte-identical water blocks differ ten
metres apart. As a per-location flag it is expressible, but its invalidation radius is the slope
search: **a single edit dirties ~500 cells**, against the ~10 the scattered-flags design is budgeted
for. A two-orders-of-magnitude blowout landing on the `PatchStorm` path.

⇒ **The search is lazy: computed at candidate-emission time, never at classify time.** Build-time
would pay for every water cell in every loaded chunk (an ocean section is ~4096 searches); lazy pays
only for breaks actually folded next to fluid.

---

## §3 Descriptor bits — the rule

- **`FLUID_SOURCE`** (bit 52) — the fluid state is a source (`amount == 8`). Sourcehood needs its own
  bit because `amount == 8` alone does NOT mean source: **falling water is amount 8 and not a source.**
- **`FLUID_LEVEL`** (bits 53–55, owner-ratified 2026-08-20) — the exact `amount` 1–8, stored as
  `amount - 1`. `isFluidMinLevel` survives as the derived predicate `fluidLevel(d) == 1`, so every
  consumer written against the original one-bit `FLUID_MIN_LEVEL` still reads correctly.
  - Driver: the eye-submersion gate on `StartSprintSwim`. Vanilla grants the prone swim pose only when
    the fluid SURFACE clears `getEyeY()`, and a flowing block's surface is `amount/9` of its cell, so
    the *exact* amount — not merely "is it minimal" — is what the swim moves need. Keeping the whole
    amount rather than adding a second threshold bit means the next movement that needs a level costs
    no further descriptor bits.
  - **Measured cost: +12 navtypes on both a live 26.2 server (519 → 531) and headless 1.21.11
    (483 → 495)** — version-independent because every version has the same eight fluid amounts.
    (These are measurements, not assertions: `no-hardcoded-navtype-counts` still binds; no test
    asserts a count.)

**Deliberate choice: minimum-level is `amount == 1`, fluid-agnostic.** Overworld lava (`dropOff=2`)
also cannot spread at amount 2, but `getDropOff` is **dimension-dependent** (`isFastLava` → nether lava
is `dropOff=1`) and the descriptor is interned globally, not per-dimension. Defining the bit on the
true minimum is exact for water and nether lava and merely **conservative** for overworld lava at
amount 2 (we assume it can spread when it cannot) — the safe direction for lava. **Do not "fix" this
by making the bit dimension-aware; that breaks navtype interning.**

Both fields SPLIT navtypes (they are base fields, not derived).

---

## §4 Flag bit `HAS_FLUID_NEIGHBOR` — the frame rule

Takes **bit 4**, retiring `PLACEABLE_NEIGHBOR` (maintained since s17, read only by `/bot probe`, and
computing a predicate — `!isPassable ∧ fluid==0` — that disagreed in both directions with the
`supportsPlacement` fan-out that ignored it). Nothing in `src/main` regressed.

Computed by **scatter**, mirroring the lava term in `NavSectionBuilder.computeDepth`
(PERF-DESIGN-navgrid-build §C1): `NavFlags.compute` reads an upward-only scratch and structurally
cannot see below or laterally across a section seam, which is why these terms are scattered rather
than gathered. Same shape, same seam handling, same patch-path re-derivation.

**THE FRAME RULE: cell-centred** — "breaking THIS cell may admit fluid." Every consumer must read it
**at the cell it actually breaks**: `MineDown`/`Pillar` at their own target, `Traverse`'s
`breakThrough` at `F+1`/`F+2`, **not** at `F`. This was the explicit lesson of the `RISKY_EDIT` frame
mismatch. **Do not create a fourth frame.**

### §4.1 The lava term migrated off `RISKY_EDIT` — RATIFIED (owner, 2026-08-17)

`RISKY_EDIT` (bit 0) carried **gravity ∪ lava**, OR-composed. The lava half moved here, leaving bit 0
strictly gravity. This freed no bit; the gain was resolving the frame mismatch — the gravity term was
body-space-framed and the lava term cell-centred, and sharing one bit is what made it unfixable.

### §4.2 Lava is PRICED, not forbidden — RATIFIED (owner, 2026-08-17), reversing an earlier DISALLOW

An earlier draft made a lava neighbour an unconditional refusal, on the grounds that a wrong answer
about lava costs the bot rather than a detour. **Owner overruled it, and the objection is decisive:
the codebase already prices lava.** `NavBlock`'s damaging bit, `BotCaps.takesDamage` and the one
`pathing.costPerHitpoint` currency exist precisely so hazards are costed rather than special-cased; a
damage-immune bot is already permitted to swim in lava. A blanket DISALLOW would contradict both
`physically-derived-costs` and the standing ruling that *a costing function does not subsume a
correctness problem*. The priced model is also strictly more capable than the keep-away it replaced —
it can express "cross the lava, you are fireproof".

Two consequences that shipped with it: a distinct `PathEdits.BROKEN_LAVA` kind (lava reads as lava to
every consumer — different damage, different transit slow, no prone pose, `slopeFind`/`dropOff` 2/2
overworld), and lava's 30-tick overworld arrival lag, six times water's, widening §8.3's window.

### §4.3 The gravity term became cell-centred too — RATIFIED (owner, 2026-08-21)

§4.1 said the migration resolved "half" the frame mismatch. **That is superseded.** Each fact had one
coherent frame, but they were still two DIFFERENT frames, and the body-space one was wrong on its own
terms: it could not see a gravity block resting on the cell a bot was about to break (out of frame at
`F+3`), and consumers read it at a FLOOR cell and then folded breaks several cells away. That killed
the 2026-08-21 flagship at `(968,56,905)` — see `CaveInCourse`.

Bit 0 was **reframed and renamed**: `RISKY_EDIT` → **`RISKS_GRAVITY`**, meaning *"breaking or placing
at **THIS CELL** will cause a gravity block to fall."* Cell `C` carries it iff

- **(a)** `C` is DIRECTLY BELOW a gravity block that is currently **supported** (`C` IS that block's
  support, so breaking `C` drops it — the UNDERMINING hazard), **or**
- **(b)** `C` is ORTHOGONALLY ADJACENT to a gravity block that is currently **unsupported** (vanilla
  only drops a suspended column when a neighbouring block update pokes it, and editing `C` is that
  update — the classic CAVE-IN).

**The collapse worth recording:** the union of (a) and the *below-neighbour* case of (b) is the bare
unconditional `hasGravity(above(C))`, because `unsupported(G) ≡ isPassable(below(G)) ≡ isPassable(C)`
makes the two cases exact complements. That half ("half A") is a pure upward column read, so
`NavFlags.compute` keeps it; only the remaining five offsets ("half B") need the
scatter/gather/`EdgeScatter` apparatus.

**The gate moved with the frame.** It used to be replicated across `Pillar`/`MineDown`/`Traverse`/
`Ascend`/`Descend`/`Fall` and seeded into `EditScratch.reset(allowEdits)` from one floor cell; it now
lives inside `EditScratch`'s break/place fold, testing the flags of the cell **actually being edited**.
The openable SET bypasses survive unchanged (toggling a door/trapdoor/gate changes no cell's occupancy
for support purposes, so it cannot drop a gravity block).

⇒ There is now exactly ONE frame for every edit-hazard bit. The underwater-mining backlog's OPEN 2
(the frame mismatch) is **CLOSED, not half-closed**.

---

## §5 The evaluation funnel — the rule

Three tiers, cheapest-first, mirroring the standing resolution-layer pattern. Nearly every break exits
at tier 0. **Full mechanism, with every branch and its citation, lives in
`EditScratch.fluidVerdict`'s Javadoc — read that, not a restatement.** The rules this doc owns:

- **Tier 0a (certain, one read):** fluid directly above the break ⇒ flows, certain, **and per-fluid** —
  water above ⇒ `BROKEN_WATER`, lava above ⇒ `BROKEN_LAVA`. Vanilla falling fluid always fills the cell
  below. (The pre-2026-08-17 `wetFromAbove` tested water only, so digging under lava folded plain
  `BROKEN` — the hole this closed.)
- **Tier 0b (the common exit):** `HAS_FLUID_NEIGHBOR` clear at the **broken cell** ⇒ cannot flow.
  Exact against COMMITTED state, deliberately blind to plan-created fluid (see §8's deferred row).
- **Tier 1 (~4–6 reads per fluid neighbour):** spread ELIGIBILITY per §1.1's steady-state table — a
  min-level cell can never spread; a cell that can flow down spreads laterally only at
  `sourceNeighborCount ≥ 3`; otherwise it spreads iff it is a source or is not already draining into a
  hole. **Eligible is necessary, not sufficient.**
- **Tier 2 (rare, bounded):** the §1.1 tie test only — does the broken cell's direction **tie or beat**
  the minimum? `<=`, TIES ALL WIN. Mirrors `getSlopeDistance`: shortest path over passable cells,
  backtrack excluded, depth-capped. Branching 3, depth 4, early exit — ~100 reads worst case.

**The lava slope pin: use NETHER's `slopeFind = 4` for BOTH fluids** (owner-ratified 2026-08-17).
Dimension identity is unreachable from candidate emission (the planner-thread `NavGridView` nulls its
level; threading a dimension fact would ripple through the `findPath` ladder or pollute the caps
realizability sig), so one constant must serve both dimensions — **and the tie arithmetic decides
which one is safe.** Ties win, so a SMALLER `slopeFind` can only remove drain detections, which can
only flip verdicts toward WET: pinning overworld's 2 would predict floods in the nether that real
nether lava drains away — **phantom fluid, the §8-unrecoverable class**. Pinning 4 instead errs DRY in
the overworld (a drain at slope distance 4–5 is visible to the model but not to real overworld lava),
which §8 makes recoverable, with the 30-tick arrival lag as escape margin. Bonus: no per-fluid depth
branch in tier 2.

**NO memoisation** (owner-ratified 2026-08-17, reversing an earlier draft's per-search memo). Tier 2 is
rare and bounded, so the memo bought little — and a memo keyed on the fluid cell is **UNSOUND**: the
slope search reads through the path's own edits, which differ per *branch* of the search, not per
search. Two pops on different branches with different folded breaks near the same fluid cell would
share one verdict, and the stale answer can err WET — the unrecoverable direction.

**Read discipline — scratch FIRST, then the diff, at every tier** (owner-ratified 2026-08-17). The
candidate's own in-scratch folds are invisible to `descriptorAt` until the edge is accepted (the exact
lesson that forced the MineDown macro wet-column latch; a `Traverse` folds two breaks per step and the
second cell's verdict must see the first's). Never read the raw grid. The broken cell reads as OPEN in
its own slope competition, and per §1.5 is never a hole at the moment of its own break unless the
scratch/diff already opened the cell below it.

---

## §6 Output: THREE return states — the rule

| verdict | the break records | meaning |
|---|---|---|
| **`AIR`** | `PathEdits.BROKEN` | nothing eligible, **or** the cell's direction loses the minimum outright |
| **`WATER`** | `PathEdits.BROKEN_WATER` | the cell reads as water for every later pop on this path |
| **`LAVA`** | `PathEdits.BROKEN_LAVA` | the cell reads as lava — priced, not forbidden (§4.2) |

Note the `AIR` condition precisely: **losing outright**, not "failing to win". A tie is a flow.

**The diff constants read as SOURCES, deliberately** (owner-ratified 2026-08-17). `WATER_DESC` and
`LAVA_DESC` are built from `defaultBlockState()`, the source state, so every diff-flooded cell claims
sourcehood to later tier-1 evaluations on the same path. This errs wet (a source is always
spread-eligible), the conservative direction — and it is often literally CORRECT, not merely
conservative: a broken cell with two adjacent source neighbours genuinely becomes a new source
(vanilla's `canConvertToSource` infinite-water rule). **Do not "fix" this by swapping in a
flowing-state descriptor.**

**No verdict refuses the break — there is no feasibility case here at all.** Standing owner ruling:
*"a costing function does not subsume a correctness problem — there will always be an edge case where
the high cost is worth it."* Digging while submerged is frequently the only route; crossing lava is
legitimate for a fireproof bot. Both are priced; neither is forbidden.

**Correction (2026-08-17, adversarial review) — the pricing machinery did NOT cover the dig path.**
The earlier claim that `costPerHitpoint`/`takesDamage`/the damaging bit needed no extension is true
only for *transit through committed lava* (the swim family's `lavaSwimCellCost`). Diff-created lava is
invisible to the flags-based transit prefilters (`flagsAt` never layers `PathEdits`), and
`MineDown`/`Pillar` call no transit pricing at all — so without an explicit term a `BROKEN_LAVA`
verdict would choose the *kind* while adding **zero cost**, and a mortal bot would price a
lava-flooding shaft identically to a dry one: a free lethal offer, strictly worse than the keep-away
it replaced. The shipped extension is `MineDown`'s per-level **lava-exposure term**: for each dig
level whose occupied cells read lava through scratch+diff, charge the level's mining ticks × the
vanilla lava damage rate × `costPerHitpoint`, gated on `BotCaps.takesDamage` (an immune bot charges
nothing — the §4.2 split preserved). Physically derived, macro == micro, confined to the one move
whose own dig creates the lava it then stands in. Other moves' diff-fluid blindness stays with the
deferred PathEdits-scatter row in §8.

---

## §7 Integration points (all shipped)

- **`EditScratch` / `PathEdits` / `StepEdits` / `EditSnapshot`** — the `BROKEN_WATER`/`BROKEN_LAVA`
  kinds thread `StepEdits` → `PathEdits` / `EditSnapshot` (splice) → `sliceStep`, with
  `WATER_DESC`/`LAVA_DESC` resolution in `descriptorAt`/`descriptorOf`.
- **`NavGridUpdater` / `PathPlan`** — the per-cell edit-expectation set (§8.3), the design's one
  prerequisite reaching outside the block tier.
- **`MineDown`** — the wet-column latch latches on the funnel's per-level verdict, not just on fluid
  above, and drives the per-level mining stance.
- **`MovementContext.breakCost`** — unchanged; the stance multiplier already keys off the node's wet
  state, which the diff now reports honestly. **Region tier** — nothing; only per-break cost moved.
- **Persistence** — new descriptor bits change classification, hence the realizability signature
  schema. Per `pre-release-no-version-bumps` the constant was **not** bumped; an entry was appended to
  `CostPyramidCodec`'s sig-schema HISTORY Javadoc instead. Keep doing that.

---

## §8 Deliberate inexactness, and the principle that licenses it

> **The only unrecoverable prediction error is one where reality produces NO block change.**

Every other error emits a block update, which reaches `NavGridUpdater`, which invalidates and
replans. Phantom fluid is uniquely dangerous precisely because *nothing happens*: no block changes, so
no update fires, and the stale belief persists until the bot physically fails (planning a swim through
air). Every accepted shortcut below is chosen to err in the recoverable direction.

| accepted inexactness | direction | recoverable? |
|---|---|---|
| **§8.2** waterlogged partials ignored as spread SOURCES | errs dry | ✅ real block change → invalidation |
| zero-collision décor (torch/flower/rail) ignored as spread TARGETS | errs dry | ✅ |
| cascades past the first cell not modelled | errs dry | ✅ |
| water→lava conversion (stone/cobble/obsidian) not modelled | errs *solid*, not dry | ✅ a real block appears |
| overworld lava at amount 2 treated as able to spread (§3) | errs wet, **lava only** | conservative by intent |
| overworld lava beside a drain at slope distance 4–5 (the unified `slopeFind=4` nether pin, §5) | errs dry, **lava only** | ✅ the real flood is a block change → invalidation; 30-tick lag as escape margin |
| tier-0b flag early-out blind to PLAN-created fluid (`flagsAt` never layers `PathEdits`, so a folded `BROKEN_WATER`/`BROKEN_LAVA` neighbour never sets `HAS_FLUID_NEIGHBOR`) | errs dry | ✅ **KNOWN AND DEFERRED** to the PathEdits-scatter workflow (underwater-mining backlog OPEN 3, still unimplemented) — do NOT fix ad-hoc by scattering flags through the diff |
| water and lava both bordering one break: FIRST verdict in lateral scan order wins | arbitrary tie-break | accepted; vanilla would convert blocks, out of scope (§10) |

### §8.1 Keep the certain and the speculative in different mechanisms

The "fluid above" rule is the one **certain** clause and it is licensed to write geometry. The lateral
funnel is a prediction. **Do not merge them into one bit or one predicate:** a consumer that cannot
tell which fired must treat all cases alike, and either bakes speculative fluid (phantom water) or
loses the vertical rule's legitimate swim edges.

### §8.2 Waterlogged sources — owner-ratified inexactness (2026-08-16)

Correctly modelling a waterlogged block as a spread source requires per-face occlusion (§1.3) —
facing, half and open state, per direction. **Owner ruling: not worth the complexity.**
Naturally-generated waterlogged blocks are essentially confined to sunken shipwrecks and ocean ruins,
and there the surrounding open water dominates the prediction anyway. Excluding them errs dry, which
self-corrects. **Accepted cost, explicitly:** a bot may mine beside a waterlogged stair and take an
unexpected flood plus a replan.

### §8.3 The arrival lag — the diff leads the world by ≥5 ticks

A fluid-verdict break writes fluid into `PathEdits` immediately; vanilla delivers it 5 ticks later for
water, 30 for overworld lava, plus 5 more per cell of travel (§1.4).

**Replan churn needed NEW MACHINERY.** (An earlier draft claimed the existing epoch model absorbed
this. **Owner overruled it and the analysis was wrong** — recorded because the wrong conclusion is the
intuitive one.) The epoch model is benign only when the world ends up matching the diff. Here it does
not, twice: (1) the world writes **air** where the diff said **water** → unexpected edit →
invalidate + re-search; (2) that re-search plans with **air**, so it may commit to a route through a
cell known in advance to be about to change (walk/parkour/fall through air, versus swim rungs, no
sprint, 5× mining once the water lands); (3) the water lands → a **second** invalidation, discarding
the plan from step 2. Net: two invalidations and one plan built on a state known to be wrong.

**The fix (owner-ratified, shipped): a fluid-folded break expects EITHER outcome.** The expectation
registered for the cell is the **set** `{air, that fluid}` and neither observation invalidates. The
air phase is not an unexpected edit; it is the documented first half of a two-phase edit the planner
predicted. Properties that make this the right shape:

- **State-based, not a timer** — an expectation set keyed on a cell, released when the cell leaves the
  plan's unexecuted suffix. "Wait 5 ticks for the water" would violate `no-arbitrary-timers`.
- **It only widens what is already expected** — a break the plan did not fold still invalidates
  normally, so genuine foreign changes (another player, a mob, lava conversion) are unaffected. The
  fold kind is recovered from the plan's own `StepEdits`, so the carve-out is exactly as wide as what
  the plan actually predicted: a break folded dry still arms the plain direction, and its flood (a
  wrong dry verdict) still invalidates — §8's recoverable errs-dry direction.
- Shipped extra found in implementation: a **waterlogged** break, where vanilla leaves the water block
  with no air phase at all, is forgiven outright (previously a false foreign bump from the bot's own
  prescribed break).

**Executor exposure — real, and NOT new.** A move that consumes the predicted fluid as an affordance
can run while the cell is still air. The window **already existed in shipped code**: the vertical
`BROKEN_WATER` rule (core `454c28c`) has the same lag. Graded by what the move wants the fluid for:

| use | during the lag | severity |
|---|---|---|
| descend into the broken cell (MineDown) | a 1-block fall through air instead of water | harmless — the bot was moving there regardless |
| swim UP / buoyancy out of the cell | the move cannot act; positional `failWhen` trips | recoverable — ratified fail→log→HOLD, then the fluid lands and the replan proceeds |
| fluid as a soft landing for `Fall` | fall damage the planner priced away | **CLOSED — geometrically unreachable** |

**`Fall` softness is not exposed** (owner ruling, 2026-08-17): for predicted fluid to serve as a soft
landing the bot would have to break a cell far enough below itself that the drop hurts (>3 blocks)
*and* still reach it — but survival reach (~4.5 blocks from the eye) is approximately the same
distance at which fall damage begins, so **the bot essentially cannot create its own water landing.**
The window exists on paper and not in reachable geometry. No guard needed.

**Do not fix the remaining rows with a timer.** "Wait N ticks for the water" is exactly the
tick-counter recovery `no-arbitrary-timers` forbids, and the ratified alternative already covers it:
per-move validity envelopes are POSITIONAL, so a move whose precondition is not yet met fails its
envelope, logs once, and HOLDS — correct here, because the precondition becomes true on its own.

---

## §9 Tests

`FluidFlowVerdictTest` — tier-1's steady-state table; the receiving-side dry slab/stair/trapdoor
refusal; read-discipline scenes where an earlier folded break opens the drain that flips a later
verdict; and **the owner's two tier-2 fixtures**, which together pin the `slopeFind=4 ⇒ detect-5`
arithmetic (the single easiest thing here to get wrong): a **beeline** source with a hole at distance 3
admits only the hole direction, and a **blind band** hole at distance 6 is not found so all directions
tie ⇒ flood. Plus `FluidExpectationTest` (§8.3), `PathPlanBreakKindTest`, the `Scatter*`/
`CrossChunkScatter` identity tests (§4 patch-path re-derivation ≡ full rebuild), and `CaveInCourse`
(§4.3, live). **No test asserts a navtype COUNT.** Regression protocol unchanged: `PatchStorm` for
grid-maintenance cost, the JMH suite under the paired-interleaved A/B protocol with `SHORT`/`MULTI` as
setup guards.

---

## §10 Deferred / out of scope — STILL OPEN

- Modelling waterlogged sources exactly (§8.2).
- Flow cascades beyond the directly-broken cell.
- Water/lava block conversion (and with it, the arbitrary water-vs-lava tie-break in §8's table).
- Any attempt to precompute drain distance (§2 — wrong shape for both a navtype and a flag).
- Modelling BUD itself. BUD is *why the snapshot is valid*, not a phenomenon to encode; encoding it
  means tracking a counterfactual world, which is a second world model — rejected for the same reason
  the "certainty" concept was.

---

## §11 Open / unverified

1. **`SpreadContext.isHole` vs `isWaterHole`.** Tier 2 mirrors `getSpread`, which calls `ctx.isHole`;
   only `isWaterHole` was disassembled. Confirm they agree (particularly on below-is-same-fluid).
2. **Version drift.** 1.21.11 verified, 1.20.1 structurally agreed, everything between unchecked. The
   `spread()` shape is the thing to re-confirm at the era boundaries.
3. **`getNewLiquid`'s full body** was only partially read (the `amount - dropOff` arithmetic). Its
   source-conversion branch (`canConvertToSource`) is unexamined. Stakes are low: §6's diff constants
   already read as sources, which is the direction `canConvertToSource` would produce — reading the
   branch can refine tier-1 exactness but cannot break the model.
4. *(CLOSED — the per-cell edit-expectation set shipped; see §7 and §8.3.)*
