# CLAUDE.md repo-map corrections (proposed — owner review; do NOT auto-apply)

Each item is a ready-to-apply diff to CLAUDE.md's Repo map / gotchas. **Every claim below was
re-verified against `core` HEAD on 2026-09-02** by listing the actual files, not by re-reading the
previous revision of this doc.

> **Maintenance note.** This doc is a *diff against a moving target*, so it rots faster than anything
> else in `internal_docs/`. The 2026-08-07 revision asserted in its header that all 15 items were
> unapplied; five of them had in fact been applied, and one of the "corrections" (the command roster)
> had itself gone stale. **When you touch this file, re-verify against the tree and delete what
> landed** — do not carry an item forward on the strength of the previous header.

## Applied since the last revision — items REMOVED from this doc
Movement roster 14→18 and the re-cut swim vocabulary; the doors/trapdoors toggle thread; the
persistence bullet's sharded `.mca`-style rewrite; the `worldmodel/region/` deletion notice; and the
4-value `transitSlow` field (lava FLUID, water deliberately NONE). All five now read correctly in
CLAUDE.md.

---

## 1. Root package is missing the abilities arc and the harness suite
CLAUDE.md's root-package bullet lists `BotGatherer`/`BotMining` but not their siblings. All verified
present under `src/main/java/com/orebit/mod/`:
- **Abilities:** `BotFarmer`, `BotCrafter`, `BotFighter`, `BotBuilder`, plus the combat strategy
  family `MobStrategy` (abstract) → `MeleeStrategy`/`CreeperStrategy`/`SkeletonStrategy`. Worth naming
  as a textbook instance of the house "strategy over conditionals" rule.
- **Harnesses:** `HeadlessAutotest` (the `-Dorebit.autotest` end-to-end harness itself — currently only
  described via `scripts/run-autotest.ps1`), `WorldReplay` (`-Dorebit.replay`), `NavJourneyStats`
  (per-journey search-health accumulator feeding `/bot stats` + the autotest result file),
  `SlowTickMonitor` (slow-tick attribution: ourOps/gc/other + per-phase buckets).
- **Course harnesses (14, all self-armed synthetic single-pathology courses):** `BoxedInCourse`,
  `CaveInCourse`, `GateCourse`, `IceCourse`, `IceParkourCourse`, `LadderShaftCourse`, `ParkourCourse`,
  `ReplanCourse`, `ShaftCourse`, `StaircaseCourse`, `SwimCourse`, `SwimMineCourse`, `TrapdoorCourse`,
  `VineBridgeCourse`.

## 2. commands/: roster is 22, not the 17 listed
Unlisted in CLAUDE.md: `/bot stats` (NAVSTATS current + last-completed journey tables), `/bot farm`,
`/bot craft`, `/bot build` (the abilities-arc surface), `/bot census`.
Live roster verified from `commands/*Command.java` on 2026-09-02 (22): build, census, come, config,
craft, debug, drop, farm, find, follow, gather, goto, here, mine, probe, report, roam, rtrace, spawn,
stats, stay, trace. (`BotCommand` is the Strategy interface; `ParsedCommand` is a leftover stub of the
old chat-parsing design.)
*The 2026-08-07 revision of this item said "20" and omitted roam + census — it had itself gone stale.*

## 3. Gotcha "BROKEN: `NavSectionBuilder.build()` is an inert benchmark" is FALSE
No `build()` method exists on the class (grep: 0 hits). The live API is
`classifyInto`/`classifyNavtypes` + `tallyResources` + `computeFlags` + `computeDepth` +
`patchCell(s)`, driven by `ChunkNavBuilder`; only a `sink` field and legacy reflection helpers remain
for the JMH reference bench. **Delete the gotcha.** Also add REAL `worldmodel/pathing/PendingPatches`
(per-level open-addressed dirty-cell queue behind `NavGridUpdater` → `patchCells` flush barriers;
`PERF-DESIGN-navgrid-edit-batching.md` §4.2).

## 4. `FakeNetworkHandler` does not exist
CLAUDE.md's root bullet lists "`FakeNetworkHandler` + `FakeClientConnection` (suppress I/O)". There is
no `FakeNetworkHandler` anywhere in the tree — neither `src/` nor any overlay era. The bullet should
name `FakePlayerEntity` + `FakeClientConnection` only, both overlay-resident.

## 5. Invalidation-memory classes missing from the hpa bullet
Add REAL `worldmodel/hpa/RegionCrossingMemory` (per-dim dead-crossing store: per-level rows tagged
with a caps `realizabilitySig` + provenance PROOF/ESCALATION/ROLLED_UP; `holdsProofDominating`,
`evictLeafTouching`) and `InvalidationRollup` (the parent-fold; also `containedParentFragment` behind
`RegionGrid.containedFragment`). Spec: `DESIGN-persisted-invalidation-memory.md` §4b.
Correspondingly `BotCaps` gained `realizabilitySig()`/`sigDominates` (packed caps + tool tiers) plus
fields `maxNodes`/`greedyWeight`/`mayToggleDoors` (the old `MAX_EXPANSIONS`/`H_WEIGHT` statics
migrated onto caps).

## 6. regionpathfinder: three unlisted REAL classes + a wrong stub claim
Add REAL: `RegionCostField` (dense per-(region,fragment) cost-to-goal field from
`RegionPathfinder.costToGoalField` — the `/bot rtrace` A/B heuristic field), `RegionPlaceModel`
(place-side sibling of `RegionMineModel` — capability-aware pillar/bridge per-block cost),
`RegionHeuristic` (the strategy interface).
"STUBS: … the `regionpathfinder/heuristics/` specs" is wrong for one file: `SimpleRegionHeuristic` is
REAL (the ratified default); the other four variants remain stubs.

## 7. Rolling skeleton — landed, but the cascade bullets predate it
CLAUDE.md describes `HierarchicalRegionPlan` as "a stack of per-level skeletons, re-plan only the level
whose window the bot exited" — that predates the rolling-skeleton arc, which is committed on `core`.
The window base is now the committed cursor (L≤1); `RegionPathPlan.splice` splices-and-extends the L0
skeleton (head drop + 1-hop tail suffix, cursors shifted never reset) toward L1's advancing hand-down;
and `onBotMoved` returns a three-way verdict `UNCHANGED`/`EXTENDED`(shift)/`SWAPPED`, where EXTENDED
keeps the live block plan and falls through to the commit-slide (head-drop read back via
`lastExtensionShift()`). Spec: `DESIGN-rolling-skeleton.md`.

## 8. Config surface: unlisted keys
Beyond CLAUDE.md's listed set, `ConfigKeys` also has: `placement.removalCostWeight`,
`placement.placeBaseCost`, `mining.unbreakableHardness` (named in CLAUDE.md prose but absent from its
key list), `pathing.greedyWeight`, `pathing.chunkBuildsPerTick`, `pathing.chunkBuildBudgetMs`,
`pathing.navReadyRadiusChunks`, `pathing.navReadyTimeoutTicks`, `pathing.hpaFlushBudgetMs`,
`pathing.regionShardLoadBudgetMs`, `hpa.persistFlushBudgetMs`, `hpa.lazyLoad`, `hpa.residentLeafCap`,
`doors.toggle`.

## 9. platform/overlays roster drift
- Add version-DIVERGENT adapters: `DimensionId`, `ItemLookup` (CLAUDE.md's commands bullet already
  refers to "the `platform/ItemLookup` id seam" — the adapter list just omits it), `ToolEnchants`
  (the silk-touch seam).
- `overlays-fabric/<era>/` exists (1.17, 1.19: `FabricCommandRegistrar`) alongside `overlays/` and
  `overlays-forge/`; the Overlay-strategy section mentions only the other two.
- "MIXINS: minimal" still holds but is no longer zero-detail: `LevelChunkMixin` ships in overlays
  (1.17 + 1.21.5 flavors).

## 10. Persistence bullet: classes still unnamed
The sharded-format rewrite landed, but these REAL classes are still unlisted:
`worldmodel/persistence/CostPyramidCodec`, `ResourcePyramidCodec`, `RegionShardLoader` (lazy page-in,
`pathing.regionShardLoadBudgetMs`), `RegionReconciler` (straddle-cell re-derive after lazy load),
`RegionEvictor` (cold-shard LRU eviction, OFF at `hpa.residentLeafCap=0`); plus
`worldmodel/hpa/RegionShardResidency`, `ShardRowIndex`, `StraddleSet`.
Cost files also carry an **invalidation section** (sig-tagged 24-byte `{fromKey,toKey,capsSig}` rows,
assign-to-FROM, merged into `RegionCrossingMemory` on load; `PROV_ESCALATION` never persisted).
⚠️ All persistence `VERSION` constants are **PINNED AT 1 pre-release** (owner ruling 2026-08-09).
Do not "restore" the interim 7/v4 values and do not bump — semantic changes append to the codec
Javadoc history instead.

## 11. worldmodel/resource: one unlisted REAL class
`DropModel` (output-item → source resource + tool condition SILK_REQUIRED/NO_SILK/EITHER — the
stone-vs-cobblestone gather seam). `ItemClasses` is listed only parenthetically under `/bot drop`;
both belong in the resource-layer bullet proper.

## 12. Two stale "pending" claims in the openable-family sentence
- CLAUDE.md's fence-gate clause ends "`GateCourse` harness beside `TrapdoorCourse`, **live run pending**".
  It ran: core `812611f` records "GateCourse live harness **4/4**" (opencross / alreadyopen / exttoggle /
  toggleoff, incl. the external-retoggle anti-trick and the honest toggle-off give-up). The openable family
  is complete and verified. `DESIGN-trapdoor-ladder-climb.md` carried the same stale claim and is now fixed.
- ⚠️ Trap worth carrying into CLAUDE.md alongside it: a bare `runGate` **self-poisons its config** and
  scores a false 2/4 that reads exactly like a planner regression. Always use `scripts/run-gate.ps1`.

## 13. Async/search API drift (minor)
`SearchRequest` carries per-request goal tolerances (`goalTolXZ`/`goalTolY`) + `budgetNanos`;
`BlockPathfinder` has `DEFAULT_GOAL_TOL_XZ=1`/`DEFAULT_GOAL_TOL_Y=2`; `PlanHandle` also reports
`wasPartial`/`wasBudgetHit`/`expansions`/`realizedCrossings` (the blame input).
