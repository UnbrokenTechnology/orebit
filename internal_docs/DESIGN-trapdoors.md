# DESIGN — Trapdoors (CONDENSED — the arc SHIPPED; full original text in git history)

**Status: SHIPPED + live-verified.** Landed 2026-08-09 (core `a05dd35` → mc-1.21 `fbcc14a` + main
`439f006`). 854 tests / 0 failures on the merged commit; `chiseledCompileCommon` green
1.17.1→1.21.11; 26-era green on JDK 25. **`TrapdoorCourse` live follower proof: 7/7 tiles PASS.**
Perf residual **accepted by the owner 2026-08-08** ("the cost of the capability"): ~+2–3.5% on
vertical-heavy scenarios (CLIFFS +2.0%, SPIRAL ~+2.8%, UPOVER_OPEN ~+3.5%, UPOVER_WALL ~+2.7%),
SHORT −1.3%, MULTI/BRIDGE/swims/FLOOD/PatchStorm ~0.

**The shape decision that governs the whole openable family: arms only, NO new movement classes.**
Trapdoors reuse the shipped DOORS machinery (SET edits, `Need.OPEN` executor pre-pass, the
`doors.toggle` caps gate) and add classification bits, clearance rules, folds on existing movements
and one executor verb. Nothing here introduced a `Movement`. The two later openable arcs
(`DESIGN-fence-gates.md`, `DESIGN-trapdoor-ladder-climb.md`) held the same line.

**Where the code lives now:** `worldmodel/navblock/NavBlock` (classification, `withTrapdoorOpen`,
`withOpenableOpen`, `trapdoorBlockedFace`, `floodPassable`) · `blockpathfinder/MovementContext` (the
residual-clearance rules, `openTrapdoor`, `bodyPassable`, `trapdoorEntryClear`/`trapdoorSetClears`) ·
`blockpathfinder/EditScratch` (`requireAirToward`/`requireUpperBodyToward`/`requireFloorOrToggle`/
`setTrapdoor`) · `blockpathfinder/movements/` (Traverse, Ascend, Diagonal, Descend, Fall, Pillar,
MineDown, Climb) · `MovePlan`+`PhaseRunner` (`requireTrapdoor`/`Need.OPEN`) · `platform/WorldEdits`,
`BotSteering`/`AllyBotEntity`, `BotNavigator`, `PathPlan` · `worldmodel/hpa/FragmentLeafComputer`
(§8b) · `TrapdoorCourse` + `scripts/run-trapdoor.ps1`.

---

## §1 Vanilla facts (bytecode-verified 1.17.1 → 26.2; 13 versions javap'd) — expensive to re-derive

Blockstate `facing` / `half` / `open` / `powered` / `waterlogged` — the property SET is drift-free
across the range (only FACING's Java type changes at 1.21.2; serialized names stable).

**Collision shapes, numerically constant across the range** (explicit AABBs ≤1.21.4; `SHAPES =
Shapes.rotateAll(Block.boxZ(16,13,16))` from 1.21.5, equivalence verified) — **6 distinct shapes**:
- **closed, half=BOTTOM** → `(0,0,0, 16,3,16)` — a **3/16 floor plate**.
- **closed, half=TOP** → `(0,13,0, 16,16,16)` — flush with the cell top; **13/16 gap beneath**.
- **open** → a **3/16-thick full-height panel on the wall opposite `facing`** (facing=N → the south
  strip z 13..16). `half` does NOT affect the open shape. getShape == collision == support.

Hand-toggle works for every trapdoor except IRON at every version (copper, added 1.20.3, IS
hand-openable). The gate is `material==METAL` ≤1.19.4 / `BlockSetType.canOpenByHand()` ≥1.20, and
`Blocks.IRON_TRAPDOOR` is the **complete** vanilla exception set — so the door idiom
`block != Blocks.IRON_TRAPDOOR` is range-stable and vanilla-complete. **`TrapDoorBlock` has NO
`setOpen` convenience at any version** (unlike `DoorBlock`) → §7. Redstone forces `OPEN := signal` on
powered-flag CHANGE, both directions, under anyone's feet; wind charges toggle unpowered trapdoors
from 1.20.3. Toggling never changes `waterlogged`. `instanceof TrapDoorBlock` is a complete, stable
detector (26.x collapses the copper `Blocks` fields into a `WeatheringCopperCollection`, but the
blocks stay individually registered and unwaxed copper extends `TrapDoorBlock`).

Fit math (drives §4): pose fit = `noCollision(bbox.deflate(1.0E-7))`, STRICT AABB overlap; body 1.8
standing / 1.5 crouch / 0.6 crawl. **A 1.8 bot fits a 1.8125 gap (even 1.8 exactly) and fails 1.625
standing** — vanilla would auto-CROUCH there; we have no crouch mode, so we refuse (§10).

Vanilla mobs map `#trapdoors` → `PathType.TRAPDOOR` **state-blind** (OPEN never read) — the "mobs fall
in the hole" bug. **Do not copy.**

## §2 Descriptor — ZERO new bits (owner-ratified)

Shared fields discriminated by `openable` (bits 14–15: `0 NONE / 1 DOOR / 2 TRAPDOOR / 3 GATE`):
**facing** bits 8–9 (stair XOR door XOR trapdoor XOR ladder) · **half** bit 10 (stair XOR trapdoor,
1 = TOP; slabs do NOT use it — slab-ness is `SHAPE_SLAB_*`) · **open** bit 43 (door XOR trapdoor XOR
gate) · **toggleable** bit 50 = generic hand-toggleable, set for every `TrapDoorBlock` except
`Blocks.IRON_TRAPDOOR`. **Kind discrimination is `openable`, NOT a new bit.** `POWERED` stays unread
(powered variants dedup; redstone re-forcing is an external change the grid repatch absorbs).

Geometry keeps the generic derivation: closed-bottom → topY 3, `SHAPE_PARTIAL_LOW`, STANDABLE;
closed-top → topY 16, `SHAPE_OTHER`, STANDABLE; open → topY 16, `SHAPE_OTHER` + NARROW_TOP, not
standable.

**`withTrapdoorOpen(d, open)`** — unlike `withDoorOpen` (a bit-43 flip), it must **RE-DERIVE
geometry** (topY, shape, NARROW_TOP, then STANDABLE/BREAKABLE/COLLISION/OPEN_PLACE); non-geometry
fields carry over. **Pinned bit-for-bit against the interned real states** over all 2688 state×target
pairs. `NavBlock.withOpenableOpen` dispatches door/trapdoor/gate. `PathEdits.SET_OPEN`/`SET_CLOSED`
are reused — **no new edit kinds**.

Navtype budget: the facing×half×open splits are a low-tens addition against the **1024 cap** (the
10-bit navtype field — the one durable number here). Never write down a live navtype count: it moves
with the MC version *and* at runtime with `mining.protectedBlocks`. Measure it from the boot line
`[Orebit] NavBlock: … states -> … navtypes`.

## §3 Blocked-FACE model (6-way)

`trapdoorBlockedFace(d)` is derived at query time (like `doorBlockedEdge`), never stored: closed
BOTTOM → **DOWN**; closed TOP → **UP**; open → the cardinal **opposite facing** (the wall the panel
hugs). Encoding 0..3 = the door-edge cardinal convention, 4 = UP, 5 = DOWN. The other 5 faces are
crossable subject to §4; crossing the blocked face needs a SET fold (§5) — **toggling always clears
the crossed face** (closed↔open swaps the blocked face to a perpendicular set), the door principle.
Iron (toggleable=0): the blocked face is a wall, so the break-fold applies — subject to PROTECTED
(default config protects all trapdoors from BREAKING; **the toggle path bypasses PROTECTED** per the
ratified door stance, since toggling does not destroy the block).

## §4 Clearance model — generalized residual (owner ruling 2)

Integer 16ths; floor topY `t`; body cells c1 = floor+1, c2 = floor+2.

- **Crossing height (2026-12-24)**: the body crosses a cell boundary at `L = max(start topY, dest topY)`, and it is
  in BOTH columns at that height. So the dest is checked at L (stepping down off a full floor under a ceiling that
  only fits the lower floor is refused), and when the move rises, so is the bot's own column
  (`MovementContext.leaveCell`). A panel that ends at or below L is no obstacle: a jump onto a full block goes over a
  trapdoor panel in its own feet cell. The reverse, dropping past a panel on the near wall, is refused although it
  fits, because it only fits within 0.0125 of the cell's centre and the arrival servo stops up to 0.15 short.
- **Exact-fit rule**: body top = `t/16 + 1.8` above the floor-cell base. Therefore **c2 is not
  consulted at all when `t ≤ 3`** (body top ≤ 1.9875 < 2.0) — this admits standing on a floor plate
  in a 2-tall hallway with a hard ceiling. Otherwise c2 admits: passable (edit-aware), OR
  open-trapdoor, OR a **uniform high ceiling** `ceilingMinY(c2) ≥ t − 3` (the integer-conservative
  form of −3.2).
- **`ceilingMinY(d)`** — derived; only shapes whose collision is confined to a FULL-footprint band at
  the cell top qualify: **closed-TOP trapdoor → 13; `SHAPE_SLAB_TOP` → 8; everything else → 0.
  Top-half STAIRS are deliberately 0** — their riser descends to the floor on one side, unsound
  without direction math. Worked: full floor (t=16) under a closed-top trapdoor (13 ≥ 13 ✓) but NOT
  under a top slab (8 < 13 → refuse); slab floor (t=8) under a top slab (8 ≥ 5 ✓); plate floor — c2
  irrelevant.
- **c1** must be passable OR **open-trapdoor**. **ANY closed trapdoor in c1 bisects → blocked** (this
  is what refuses the 1.625 double-plate hallway and both head-bisection cases).
- **Stacked-panel soundness (owner edge case)**: a cell holds at most one 3/16 panel against one
  wall, so a single panel leaves 13/16 and **two open panels in c1/c2 on OPPOSITE walls leave a
  10/16 = 0.625 slot — strictly wider than the 0.6 body, admitted.** The follower threads a ±0.0125
  centre window; panels parallel to travel act as guide rails. The per-cell blocked-face check still
  applies independently in each cell: a panel ACROSS travel is a face crossing regardless of width.
- **Open-trapdoor cells are body-passable for occupancy and transit** (Traverse bodies, Fall/Climb
  columns, Pillar shafts) in every direction EXCEPT across their blocked face — a predicate
  (`openTrapdoor(d)`), not a descriptor change. **Diagonal is the one carve-out**: its corner/body
  cells do NOT get the open-panel exemption, because a diagonal path is not wall-parallel so the
  guide-rail argument fails and corner-clip math would be needed. Diagonal stays passable-only.
- A jump needs headroom up to L like any other step; a ceiling above that only cuts off the top of the arc. The
  HEADROOM_JUMP bit is the fast proof. **The HEADROOM grid flags
  are untouched** — cells containing trapdoors/top-slabs never had the flag, so flag-proven paths are
  byte-identical; the residual rules live only in the exact fallback.

## §5 Edit folds (planner) — the most-cited section

- Reuse `SET_OPEN`/`SET_CLOSED` + the `EditScratch` **doors[] channel** + `DOOR_TOGGLE_COST` (6.0) +
  the latest-wins fold. **The per-door two-half dedup in `setDoor` is DOOR-gated**; trapdoors are
  single-cell (`setTrapdoor`). Caps gate: `BotCaps.mayToggleDoors` (`doors.toggle`, sig bit 3)
  governs trapdoors too — **owner-ratified single family key**, later broadened to gates.
- **Face-aware entry**: `requireAirToward` grows a trapdoor case — blocked cell + toggleable trapdoor
  + crossing its blocked face → fold SET(opposite), then evaluate the **TOGGLED** descriptor for the
  rest of the candidate. Blocked cell whose crossed face ≠ blocked face + §4 admits → **FREE pass, no
  edit**.
- **TOGGLE-FOR-CLEARANCE — the second fold trigger, required not optional (owner ruling 5).** The SET
  fold fires on BOTH: (a) crossing the blocked face; (b) **a toggleable CLOSED trapdoor in a body
  cell failing §4.** A bisecting plate is a CLEARANCE failure, not a face crossing — its blocked face
  is UP/DOWN while travel is horizontal, so the face rule alone never fires. Trigger (b) folds
  SET_OPEN and re-evaluates with the toggled descriptor: if the opened panel lands on the wall the bot
  comes in through, **the candidate REFUSES** — closed-blocks-headroom / open-blocks-travel is genuinely
  impassable without breaking. On the FAR wall it is fine (2026-12-24): the bot steps in and then turns
  away, or closes it again (next point).
- **Multiple SETs per step**: a vertically-sandwiched pair (closed-TOP feet cell + closed-BOTTOM head
  cell, the owner's needle case) folds **TWO SET_OPENs in one candidate at 2× DOOR_TOGGLE_COST**,
  then admits via the stacked-panel rule. **The doors buffer (historically sized 2) GROWS on demand**
  like the StepEdits arrays — a door exit-toggle plus a trapdoor pair is 3 SETs in one step and must
  not overflow or silently drop.
- **`requireFloorOrToggle`**: a dest floor cell that is not standable but IS a toggleable OPEN
  trapdoor → fold SET_CLOSED; the toggled state is standable by construction, and **the movement's
  rise/topY math MUST use the toggled topY**.
- **Within-candidate toggled-descriptor threading**: folds expose the effective descriptor so later
  checks in the SAME candidate see toggled geometry (`PathEdits` shadowing only covers ANCESTOR
  steps). Concretely: closing an open half=BOTTOM panel turns the feet cell into a plate → the
  correct emission is the **dy=+1 step-assist** candidate (`rise(1,3,16)=3 ≤ 9`) and the flat dy=0
  candidate must self-refuse on post-toggle geometry; half=TOP → the **Ascend jump-onto-hatch**
  candidate (`rise(1,16,16)=16 ∈ (9,20]`). **No new movement is needed — the folds land on existing
  arms.**
- **Exit-face context**: `setCurrentDoorEdge` generalizes to an openable context — a feet-cell OPEN
  trapdoor contributes its panel face, and exit crossings across it fold the SET like doors. **Every
  hand-toggleable own-cell panel may be closed, through the body (owner, 2026-12-24)**: open the door, step
  into its space, close it, go on. Vanilla allows it: a box that already overlaps the player does not stop a
  horizontal move (`VoxelShape.collideX`), and `Player.updatePlayerPose` ducks or crawls when a lower pose fits
  under the plate. The plate only limits how far the bot can RISE on the way out (`exitLiftLimit`). Iron and
  flag-off stay blocked. Moves that fold no toggle (Fall, WalkOff, Parkour, the diagonals) refuse to leave
  through a panel.
- **Vertical family folds**: **MineDown** gains a toggle arm (floor cell is a toggleable closed
  trapdoor → SET_OPEN instead of a break); **Pillar's** overhead cell (y+3) gains air-or-SET_OPEN
  (the opened panel is wall-hugging, clear for the 0.6 shaft); **Fall's** column scan passes
  open-trapdoor cells, and closed trapdoors remain landings.
- **The floorGap depth nibble reflects the REAL grid; SET-edited cells must not be trusted through
  the nibble fast path** — same edit-awareness pattern as the break-a-floor path.

## §6 Movement deltas (all arms on existing classes; each move's Javadoc carries its own detail)

| Move | Delta |
|---|---|
| Traverse | §4 body checks; entry/exit face folds; `requireFloorOrToggle` on dest. A macro run makes the single step's own checks per cell, only toggles in its first cell (the one in reach), and ends in a cell whose panel is on its far wall. With a trapdoor in the dest feet cell both the walk past it and the step onto its plate are offered. |
| **Diagonal** | **bug fix, owner-ratified: the missing rise gate** — refuse when `rise(0, destTopY, startTopY) > STEP_ASSIST_MAX_RISE`. Before this it emitted physically unwalkable plate/carpet → full-block diagonals. |
| **Ascend** | **new same-level jump arm** (owner ruling 4): dy=0, `rise ∈ (STEP_ASSIST_MAX_RISE, JUMP_RISE]` (plate→full 13, carpet→full 15), MODE_STANDING, standard jump gates, dest standable + §4 body; costed like the +1 jump. Lets a bot step out of a flush-sunk hatch pocket; fixes the carpet-lip pocket. **Carries a MANDATORY perf guard: the candidate-set-equivalent `SAME_LEVEL_MAX_START_TOP ≤ 6` takeoff short-circuit** — without it the arm cost +5.6% SHORT / +4.9% CLIFFS (JFR-attributed, `Ascend.candidates` self 3.1%→9.0%). **Do not remove it.** |
| Descend | §4 on the dest column; face folds on the lower cells. |
| Fall | column scan admits open-trapdoor cells; landings on closed trapdoors unchanged. **Depth stays whole-cell** — the known optimistic edge, §10. |
| Pillar | overhead air-or-toggle. Start gate (`floorSurface==16`) unchanged — **pillaring off a 3/16 plate stays refused** (physically correct). |
| MineDown | the toggle arm — "stand on hatch, open it, drop through". |
| WalkOff | inherits §4/standability verdicts; no bespoke changes. |
| Climb | open-trapdoor cells are body-passable → climbing through open hatches plans naturally. (The vanilla ladder rule shipped later — `DESIGN-trapdoor-ladder-climb.md`.) |
| Parkour / DiagonalParkour | takeoff rows already read real topY; the landing gate admits closed trapdoors; the envelope keeps the full-block landing assumption (§10); arc prisms stay conservative (open panels in the arc refuse). "Close hatch then parkour from it" works via the ARRIVING move's `requireFloorOrToggle`. |
| Swim family / Surface / RideBubbleColumn | unchanged; waterlogged trapdoor cells remain conservative walls (§10). |

## §7 Executor / follower — the second most-cited section

- **`WorldEdits.setTrapdoorOpen(level,pos,actor,open)`** — hand-rolled authoritative write (house
  stance: no interaction stack): guard `instanceof TrapDoorBlock && != IRON_TRAPDOOR`, no-op when
  already at target, `setBlock(pos, state.setValue(OPEN, open), flags)`. Single block, no two-half
  sync. **Shipped SILENT (no sound / no `GameEvent`)** — those surfaces were javap-proven UNSTABLE
  across 1.17.1→26.2, so the family-wide ruling is a setBlock-only executor with silent bot toggles
  as an accepted limitation.
- `BotSteering.setTrapdoorOpen`; `AllyBotEntity` impl = `lookAtCell` + the `WorldEdits` call, exactly
  like `setDoorOpen` (no swing).
- **`doorOpenAt` is a PROPERTY readback, NOT `solidAt`** — an open door/trapdoor keeps a thin
  collision box, so a collision test can never observe "open". Widened to every openable kind. Without
  this readback the `Need.OPEN` requirement never clears and PhaseRunner re-issues forever.
- **PhaseRunner**: the openable pre-pass covers trapdoor cells, **re-validated per tick against the
  live OPEN property** — an externally re-flipped trapdoor is simply re-toggled next tick (the
  anti-trick property, **no timers**). `isDoorCell` generalizes so **`Need.AIR` never mines a cell
  governed by a SET req**. `BotNavigator` injects trapdoor SETs identically to door SETs;
  `applyEdits` replays them via the openable dispatch.
- **Own-edit forgiveness (this also fixed a pre-existing DOORS gap)**: own SET executions arm
  `expectOwnToggle` → `NavGridUpdater.expectToggle`, and `PathPlan.prescribesEdit` covers doorSets.
  Before this, **every own toggle counted as a foreign world change and burned one wasted re-search.**
- **Corridor test** (`movementBlockedAt`) stays geometry-based — open panels parallel to travel pass,
  plates below the 9/16 corridor floor are not swung at. **No block-type gates added** (owner rule).

## §8 Maintenance, persistence, cleanup

- External toggles (player / redstone / wind) already flow: `LevelChunkMixin` → `BlockChangeEvents` →
  `NavGridUpdater.onBlockChanged` → navtype differs → patch + `editEpoch` bump → `planImpacted` →
  window re-search. Verified chain; nothing new was needed.
- **Persistence versions are PINNED AT 1 pre-release** (owner ruling 2026-08-09 — zero wild installs).
  The bumps this arc would have made (`CostPyramidCodec.VERSION` 1→2 for the classification-semantics
  change; `INVAL_SIG_SCHEMA_VERSION` 2→3 for bit 3's broadened meaning) survive **as dated history
  entries in the codec Javadoc**, not live constants. Stale dev caches: delete `<world>/orebit/`.
- **The dead `anyDoor` section gate was REMOVED** (owner-queued, measured useless): the per-pop
  openable context is now an unconditional feet-cell descriptor read. **Do NOT add any
  `anyTrapdoor`/`anyOpenable` section prefilter bit — standing hard rule** (the no-anyX ruling).
  `RideBubbleColumn`'s Javadoc cites this section for that removal.

## §8b Region-tier openable-as-air flood (RATIFIED 2026-08-09)

The region tier's leaf flood treats **ALL openable cells — doors, trapdoors, fence gates, INCLUDING
the iron variants the bot cannot toggle — as PASSABLE** for connectivity. Owner rationale: an
openable blocks at most 1 of 6 faces — *"5/6 faces are passable — there's a chance you can path
through it just fine — and if you can't, we'll figure that out and invalidate."* The region tier is
deliberately optimistic; unrealizable hops are absorbed by `RegionEdgeBlacklist` + capsSig-keyed
persisted invalidations (`mayToggleDoors` is sig bit 3).

Mechanism: ONE predicate, `NavBlock.floodPassable(d)` = `isPassable(d) || openable(d) != NONE` (later
widened with a CLIMB disjunct — `DESIGN-trapdoor-ladder-climb.md` §6), with **connectivity-only
consumers**: the `FragmentLeafComputer` flood masks and `RegionGrid.goalDigSeeds`' exposed-goal /
pocket-touch tests, so a goal standing in a doorway/hatch cell resolves into the fragment it belongs
to. **`standable[]` and every other mask keep their exact predicates** — a closed-bottom trapdoor
stays a FLOOR, fragment typing undisturbed. One accepted optimism: a WATERLOGGED openable reads as a
water cell in the type source while the swim family still treats it as a wall (§10). Plain fences are
NOT openable and correctly stay walls. **The block tier is untouched — movements keep exact geometry
(§3–§6).** Pinned by `OpenableFloodConnectivityTest` (real-BlockState scenes with sealed fence/stone
controls).

## §9 Tests & verification

Planner suite (scenes from real BlockStates via `classifyInto`) — each test's own Javadoc states what
it pins: `TrapdoorClassificationTest` (all 6 shapes × wood/iron/copper × waterlogged, the
`withTrapdoorOpen` bit-identity sweep, the blocked-face table) · `TrapdoorClearanceTest` (the owner's
§4 cases, incl. 1.625 double-plate refused and full-floor-under-top-slab refused) ·
`TrapdoorToggleTest` (open/close-to-progress, flush-hatch pocket, hatch-drop, Pillar-through-hatch,
iron refusal, **`doors.toggle=false` byte-identity**) · `TrapdoorParkourTest` ·
`AscendSameLevelJumpTest` + `DiagonalRiseGateTest` (the two ratified behavior changes) ·
`PhaseRunnerTrapdoorTest` (SET toggled not mined; external mid-run flip re-toggled) ·
`OpenableFloodConnectivityTest` ·
`TightSpacesTest` (every door and trapdoor state in a straight or turning passage, every neighbouring pair, and
random corridors: routes are replayed against vanilla's collision boxes and compared with an exhaustive search).
In game: `TrapdoorCourse`, the TIGHT family.

**§9-3b `TrapdoorSandwichTest`** — the owner edge case that RATIFIED §5's TOGGLE-FOR-CLEARANCE
trigger, so its five arms are load-bearing. A 1-wide 2-tall hallway, one column holding a closed-TOP
trapdoor in the feet cell AND a closed-BOTTOM trapdoor in the head cell, facings opposite and
perpendicular to the corridor: (a) both closed → path found, **exactly TWO SET_OPENs** at 2× toggle
cost; (b) both already open → free pass, **zero edits** (the 10/16 needle admits the 0.6 body);
(c) adversarial — one trapdoor facing ALONG the corridor so its open panel blocks travel → **the
column is REFUSED** (no toggle chain works); (d) same-wall variant (13/16 slot) → admitted;
(e) three-SETs-in-one-step (a door exit toggle + the pair) → **no overflow** (the grow test).

**Live follower proof — `TrapdoorCourse` (`scripts/run-trapdoor.ps1`): 7/7 PASS** under full vanilla
physics — hallway-open, hallway-close (stands the §5 plate node), flush-hatch pocket (the same-level
jump arm live), hatch-drop (MineDown toggle arm), close-then-parkour (3/16 takeoff row), the §9-3b
sandwich needle (CC→OO, threads the 10/16 slot at full walk speed, z pinned at cell centre),
external-toggle trick (re-toggles ONE tick after the flip). Zero follower bugs. **Two behavior
findings, both correct per §5/§6:** a flat 3-gap Parkour legally clears an open panel lying below its
arc, and **Descend's toggle fold legally preempts MineDown's hatch-drop whenever an adjacent floor
exists at hatch level.**

⚠️ **Harness trap:** always launch a course through its `scripts/run-<name>.ps1` prep script, never
the bare Gradle `run<Name>` task — the task launches but does not re-seed the run dir's
`config/orebit.properties`. (Convicted on `GateCourse`, which self-poisons `doors.toggle=false`.)

Perf protocol for anything touching this code: paired interleaved A/B on the full
`PathfinderBenchmark` suite (SHORT/MULTI guards included) + `PatchStormBenchmark`. The trapdoor-heavy
**`HATCHES` scenario** (~90 µs/op, 14 SET_OPENs sanity-pinned) is a standing guard. **Bench-protocol
lesson recorded here:** single unpaired full-suite runs after long sessions are direction-mixed
garbage (swims "improved" 15%); settling machines drift monotonically and a fixed B-first pair order
systematically penalizes B — **counterbalance the order and prefer the settled tail.**

## §10 DEFERRED (explicit — still open)

- **Fall fractional-depth correction** — plate landings are measured whole-cell, so a landing on a
  3/16 plate is under-priced by 13/16 of a block (up to ~0.8 HP). **The one known non-conservative
  edge in the arc.** Owner deselected for v1; document, revisit.
- **Landing-aware parkour envelope** — plate landings judged as flat; conservative, owner deselected.
- **TrapdoorCrawl / Crawl / crouch modes** — incl. the 1.625 hallway (vanilla auto-crouch fits 1.5)
  and close-on-own-head crawl entry. The node key has a spare mode value when the day comes.
- **Waterlogged trapdoor swim modeling** — cells stay conservative walls to the swim family (the §8b
  type-source optimism is the other half of this).
- **Dropping past a panel on the near wall** (§4): needs an arrival servo that aims at the middle of the free space.
- **Crawling as a route** (owner ruling 2026-12-24): closing a hatch on oneself changes the node: same cell, now PRONE.
  Today the crawl happens inside one step that must end upright, so a 1-tall hole on land is never entered. Needs an
  in-place close (STANDING to PRONE), a dry prone step and a stand-up; every PRONE move but `Surface` is water-only.
  One random corridor in 5,000 also needs two plates closed at once (`TightSpacesTest`).
- **Region-tier capability/cost awareness of openables** — flood CONNECTIVITY is handled (§8b), but
  fragments remain capability-blind (an iron door reads the same as an oak one — the capsSig
  invalidation memory is what learns the difference per bot) and leaf/edge costs price no toggle.

*(Two original §10 items have SHIPPED: the open-trapdoor-above-ladder climb rule →
`DESIGN-trapdoor-ladder-climb.md`; fence-gate toggling → `DESIGN-fence-gates.md`. The openable family
is complete.)*

## §11 Owner rulings log (2026-08-08 / 2026-08-09) — the reasoning, not the narrative

1. **Share facing/half/open bits; NO new toggleable-kind bit.** `openable` (14–15) is the ratified
   kind enum (NONE/DOOR/TRAPDOOR/GATE covers the complete vanilla toggleable family); bit 50 is
   generic hand-toggleable. Slab-half verified a non-issue (slabs use shape classes).
2. **Clearance: generalized residual** — trapdoors plus uniform top-band shapes (SLAB_TOP=8);
   **top-half stairs excluded as unsound.**
3. **Toggling rides `doors.toggle` / `mayToggleDoors` (sig bit 3)** — one family key, not a per-kind
   knob.
4. **v1 scope:** same-level jump arm IN; Diagonal rise gate IN; Fall fractional depth OUT;
   landing-aware envelope OUT.
5. (second round) The vertically-sandwiched opposite-hinge pair is a **required** test case (§9-3b);
   it ratified the TOGGLE-FOR-CLEARANCE trigger (§5), the stacked-panel soundness note + the Diagonal
   carve-out (§4), and the grow-on-demand doors buffer (§5).
6. (2026-08-09) **Region-tier openable-as-air** (§8b), iron included — *"5/6 faces are passable…
   and if you can't, we'll figure that out and invalidate."*
7. (2026-08-08) **Perf residual ACCEPTED** as the price of the capability (~+2–3.5% vertical-heavy).
