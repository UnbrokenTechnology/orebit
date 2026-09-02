# DESIGN — Fence Gates (CONDENSED — the arc SHIPPED; full original text in git history)

**Status: SHIPPED + live-verified; the openable family (doors / trapdoors / gates) is COMPLETE.**
Landed 2026-08-09 in a single session — core `812611f` (38 files, +2554/−119) → mc-1.21 `0aaa3fd` +
main `17ffe54`. Gates on the merged commits: **882 tests / 0 failures**, `chiseledCompileCommon`
green 1.17.1→1.21.11, 26-era green on JDK 25 (`FenceGateBlock` is bytecode-identical at 26.x).
**`GateCourse` live harness: 4/4 PASS on the first run** (§7) — the "run pending" state recorded in
earlier revisions of this doc, in CLAUDE.md and in `DESIGN-trapdoor-ladder-climb.md` is **STALE**.
**Perf verdict: FLAT** — a counterbalanced 6+6 pinned cycle over SHORT/MULTI/CLIFFS/FLOOD/HATCHES
showed no scenario beyond noise; a suspicious CLIFFS +2.4% (p≈0.13) was adjudicated with a dedicated
CLIFFS-only counterbalanced cycle → +0.6%, t=0.97, i.e. noise. (Unlike trapdoors' accepted +2–3.5%.)

Gates are the third openable kind on the shared-bit pattern and by design the **degenerate** case: no
blocked-face model, no residual clearance, no exit machinery. The family shape decision holds —
**arms only, NO new movement classes, and no per-movement file edits at all.**

**Where the code lives now:** `worldmodel/navblock/NavBlock` (classification, `withGateOpen`,
`isGate`/`gateOpen`) · `blockpathfinder/MovementContext.gateSetClears` · `blockpathfinder/EditScratch`
(the gate arm in `requireAirToward`/`requireUpperBodyToward`, `setGate`) · `platform/WorldEdits
.setGateOpen`, `BotSteering`/`AllyBotEntity`, `MovePlan.requireGate`, `PhaseRunner`, `BotNavigator`,
`NavGridUpdater.consumeExpectedToggle` · `GateCourse` + `scripts/run-gate.ps1` + `scripts/gate/`.

---

## §1 Vanilla facts (bytecode-verified 1.17.1 → 26.2, 17 versions) — expensive to re-derive

- **Properties:** exactly `FACING` / `OPEN` / `POWERED` / `IN_WALL` across the whole range. **No
  `WATERLOGGED` at any version** (the class never implements `SimpleWaterloggedBlock`).
- **Collision:** closed = a centred plate along `FACING.axis`, **24/16 tall × 4/16 thick**
  (`box(0,0,6→16,24,10)` Z-flavor / `(6,0,0→10,24,16)` X-flavor). Open = **`Shapes.empty()` — zero
  hitbox**, confirmed in every fully-decompiled version. **`IN_WALL` is never read in
  `getCollisionShape`** — the 3px lowering is outline/occlusion only. **The outline (`getShape`)
  ignores `OPEN`, so a classifier must read *collision*** (ours does).
- **Single block, no half property.** Closed collision protrudes **8/16 into the cell above**, like
  fences. An open gate in a 1-tall hallway is pure air (owner edge case #1).
- **No `setOpen` convenience at any version** (like `TrapDoorBlock`, unlike `DoorBlock`) → the
  executor is setBlock-only. Vanilla's use handler flips `FACING` on close→open only when
  `FACING == its opposite`, i.e. **always 180°, so `FACING.axis` is invariant for the block's
  lifetime**; and collision is empty before `FACING` is consulted when open ⇒ **facing is
  behaviorally irrelevant, and the executor writes `OPEN` with `FACING` as-read at every version.**
  Sound APIs churned three times across the range (levelEvent → SoundEvents fields → WoodType) —
  irrelevant to a setBlock executor; bot toggles are silent, the same accepted family limitation.
- **Redstone** forces `OPEN := signal` in both directions (`neighborChanged`, server-only); wind
  charges toggle unpowered gates (1.20.3+). External changes ride the same own-toggle-vs-foreign
  machinery doors/trapdoors use.
- **No iron variant.** All-wood roster (8 at 1.17.1 → 12 from 1.21.2, stable through 26.2, no 26.x
  `ColorCollection` collapse), all hand-toggleable, `instanceof FenceGateBlock` complete and
  subclass-free ⇒ **hand-toggleable bit 50 is set UNCONDITIONALLY for gates.**

## §2 Descriptor — zero new bits (owner-ratified)

Kind `OPEN_GATE` (`openable` bits 14–15, value 3) was **already assigned** by the trapdoor arc. The
generic collision path already yields exactly the owner's model: **closed = `SHAPE_OTHER`, topY = 24,
NARROW_TOP, collision, not standable, not passable; open = `SHAPE_EMPTY`, passable.** This arc added
only:

- **bit 43** (shared open) ← blockstate `OPEN`; **bit 50** ← unconditional (§1).
- **`FACING` is deliberately NOT packed** — a ratified deviation from the owner's brief ("there's
  already facing"): facing is behaviorally void for gates (§1) and packing it would 4× the gate
  navtypes for zero consumers. **One line to add if a consumer ever appears.** `POWERED`/`IN_WALL`
  are unread and collapse in dedup (IN_WALL is collision-invariant).
- **`withGateOpen`** — the third `withOpenableOpen` arm, and **required, not cosmetic: the door
  bit-flip fallback would MIS-ROUTE gates.** Re-derives geometry both directions (open → `SHAPE_EMPTY`
  / topY 0 / passable / ¬narrow / ¬collision + bit 43; closed → the inverse). **Pinned bit-for-bit
  against the interned real states** over every registered gate state.
- Accessors `isGate(d)`, `gateOpen(d)`.

## §3 Movement model — closed gate is a whole-cell blocker, open gate is air

The centred 4/16 plate leaves 6/16 each side; **a 0.6-wide (9.6/16) bot cannot squeeze past ⇒
approach direction never matters.** No blocked-face model, no residual-clearance interaction (closed
topY 24 caps the cell outright; open contributes nothing), no exit machinery, no panel geometry.

The ONE new planner behavior is a **face-agnostic toggle-for-passage fold**:
`MovementContext.gateSetClears(d)` = `caps.mayToggleDoors ∧ isGate ∧ handToggleable ∧ ¬gateOpen`,
folded in `EditScratch.requireAirToward` / `requireUpperBodyToward` as a third arm after the
door/trapdoor arms. **The result is passable by construction** (open = empty collision) — **no
post-toggle re-evaluation**, which is what makes gates the degenerate case. Toggling bypasses
`PROTECTED` as for doors/trapdoors, which matters here: **`#minecraft:fence_gates` is in the default
`mining.protectedBlocks`, so the toggle fold is the only way through a closed gate under default
config** (no break fallback); with `doors.toggle` off a closed gate is a hard wall the planner routes
around — correct and conservative.

**No per-movement file edits.** Every movement inherits the fold through the existing
`requireAirToward`/`requireUpperBodyToward` chain, and standing/landing refusals are already netted by
existing gates: Ascend (dest not standable + rise 24 > `JUMP_RISE` 20), Parkour arcs
(`overJumpable = topY ≤ 16` at every gap column), Fall/Pillar (`bodyPassable`). Diagonal keeps its
ratified passable-only carve-out. **The Ascend same-level-jump arm and its `SAME_LEVEL_MAX_START_TOP`
short-circuit are untouched** — the JFR +5% lesson from the trapdoor arc: gates add **no new candidate
generation anywhere**, only a branch inside the already-cold non-passable-openable fold path. Swim:
`Surface`/`EndSprintSwim` destination predicates already admit an open gate and refuse a closed one
(owner edge case #3) — pinned by tests, zero code.

## §4 Executor chain

- **`platform/WorldEdits.setGateOpen(level,pos,actor,open)`** — a version-STABLE `src/` platform class
  (verified: **zero overlay flavors needed**): guard `instanceof FenceGateBlock`, write
  `state.setValue(OPEN, open)` **with `FACING` as-read** (§1), setBlock flags matching
  `setTrapdoorOpen`. Silent (the API churned 3×, same family ruling). No iron exclusion (none exists).
- `BotSteering.setGateOpen` default no-op (keeps test doubles compiling — the trapdoor pattern);
  `AllyBotEntity` override: `lookAtCell` + `expectOwnToggle` **before** the edit + the `WorldEdits`
  call.
- **`AllyBotEntity.doorOpenAt` must include `FenceGateBlock`** (recon-flagged CRITICAL) — without it
  the `Need.OPEN` readback never observes "open" and PhaseRunner re-issues the toggle forever.
- `MovePlan`'s `Req` door/trapdoor boolean became a 3-way kind (`requireGate` added); `PhaseRunner`
  got 3-way verb dispatch (`isOpenableCell` was already kind-generic); `BotNavigator`'s injection
  dispatch and legacy `applyEdits` replay each gained the third `instanceof` arm.
- **`NavGridUpdater.consumeExpectedToggle` must include `FenceGateBlock`**, else every own gate toggle
  reads as a foreign world change and burns a re-search.

## §5 Region tier — NOTHING TO DO (verified, not assumed)

`floodPassable(d) = isPassable(d) || openable(d) != OPEN_NONE` already admits closed gates (shipped
with the openable-as-air flood, `DESIGN-trapdoors.md` §8b, owner-ratified including the iron
rationale). `OpenableFloodConnectivityTest.closedFenceGate_connects` / `plainFence_staysSealed` pin
both sides. The owner's "ensure the region tier treats gates as passable" requirement was already
satisfied before this arc began.

## §6 Persistence

**All persistence versions are PINNED AT 1 pre-release** (owner ruling 2026-08-09 — zero wild
installs). What the arc would otherwise have done survives as **dated history entries in the codec
Javadoc**, not live constants: `CostPyramidCodec.VERSION` **needed no bump anyway** (gate
classification changes no flood output — gates were already flood-passable, §5);
`INVAL_SIG_SCHEMA_VERSION` **3 → 4 semantically**, because sig bit 3 (`mayToggleDoors`) broadens
again (doors → +trapdoors at v3 → +gates at v4, **now the COMPLETE family**) and a persisted
"unrealizable even with toggling" negative recorded under v3 semantics can be false once gates toggle
— the same precedent that forced v3. Stale dev caches: delete `<world>/orebit/`.

## §7 Tests + the live course

Unit/planner (trapdoor idioms: Bootstrap + interned real states over a synthetic `NavGridView`;
FakeBot `BotSteering` double) — each test's Javadoc states what it pins:
- **`GateClassificationTest`** — §2 geometry/kind/bit pins; **facing / powered / in_wall / wood-type
  collapse assertions** (all intern to one navtype per open-state, which is what makes the
  FACING-not-packed decision observable); the `withGateOpen` **bit-identity sweep** both directions.
- **`GateToggleTest`** — a corridor through a closed gate plans **exactly one `SET_OPEN`**; an
  already-open gate plans **zero**; `mayToggleDoors=false` + default-protected ⇒ **no route through**;
  Ascend-onto-gate and Parkour-over-gate refusals; `Surface`/`EndSprintSwim` water-exit into an open
  gate OK, closed refused.
- **`PhaseRunnerGateTest`** — the `Need.OPEN` pre-pass issues the gate verb; readback clears it.
- **`NavGridToggleForgivenessTest`** — the own-toggle forgiveness KIND rule
  (`NavGridUpdater.forgivableToggle`): a gate OPEN flip is forgiven like a door/trapdoor flip; broken
  gates and non-openable same-block flips are not. The slot/`foreignVersion` machinery around it is
  welded to a live `ServerLevel`, so **no-epoch-churn end-to-end is a live-harness assertion, not a
  unit one.**

**Live harness — `GateCourse`: 4/4 PASS, first run (2026-08-09).** `opencross` (bot opens and
crosses, **exactly one own toggle**) · `alreadyopen` (**zero SETs**) · `exttoggle` (an external
mid-approach re-close is re-opened, **no livelock**) · `toggleoff` (an honest `navGaveUp` with the
gate untouched — also the **live proof that the capability-blind openable-as-air region flood (§5) is
absorbed by `RegionEdgeBlacklist`**: 3 repair generations + a post-mortem, exactly as ratified).

Two deliberate deviations from the TrapdoorCourse clone, both still true: (1) TrapdoorCourse has no
per-tile config, so the toggle-off tile installs `doors.toggle=false` through the real owner mechanism
(rewrite `config/orebit.properties` + `ConfigLoader.reload`, the `/bot config reload` path) and **runs
LAST**; (2) its refusal verdict follows the BoxedInCourse tomb convention (PASS on a `navGaveUp`
give-up with the gate untouched; timeout-without-give-up = FAIL), with the goto gated on
BoxedInCourse's nav-residency check so a premature give-up cannot fake the refusal. The course runs
`mining.canMine=false` — no gate tile needs a MineDown arm, and no-break makes the toggle-off hard
wall exact (no dig-around route).

⚠️ **KNOWN TRAP — `GateCourse` self-poisons the config.** `toggleoff` never reverts
`doors.toggle=false` and **the Gradle `runGate` task does NOT re-seed the run dir**, so a bare
`:fabric:<ver>:runGate` scores a **FALSE 2/4** (`opencross` and `exttoggle` "fail" with the gate never
opened) that reads exactly like a planner/region regression. **Always launch via
`scripts/run-gate.ps1`** (JAVA_HOME → JDK 21). Discriminator:
`grep doors.toggle run/gate/config/orebit.properties` — `false` means the run was invalid.

## §8 Deferred / out of scope (still open)

- **Pillar-shaft vertical gate fold** (a closed gate capping a pillar column) — skipped; conservative
  refusal routes around, one fold-site on demand. Fall-through-a-closed-gate likewise (an *open* gate
  already falls through as plain air).
- **Diagonal corner topY seam** (pre-existing; gates merely share it with fences and walls): corner
  FLOOR cells are never topY-tested, so a fence/wall/closed-gate in a corner floor cell protrudes 0.5
  into the swept feet path unmodeled — within step-assist, likely stutter not wedge; **runtime
  severity unverified.** Filed on the open-bugs register (#8), not this arc.
- Close-gate-behind (family-wide: never close behind); `IN_WALL` awareness (visual only,
  collision-invariant per §1); crawl-height traversal (no Crawl movement exists); gate sounds (the
  setBlock executor is silent, family-wide).

## §9 Owner-brief deltas (ratified)

1. The region-tier requirement and GATE-kind classification were **already shipped** by the trapdoor
   arc — the brief asked for work that was done.
2. **FACING not packed** (§2) — verified behaviorally void; a deliberate deviation from the brief,
   chosen to keep navtypes minimal. One-line reversal if ever wanted.
3. **`INVAL_SIG_SCHEMA_VERSION` 3→4 semantics** (§6) — required by the same rule that forced v3;
   ships as codec-Javadoc history under the pre-release version pin.
4. Pillar/Fall vertical folds deferred (§8).
