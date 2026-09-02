# CLAUDE.md repo-map corrections — EMPTY (all applied 2026-09-02)

**There is nothing outstanding.** Every correction this file carried was applied to CLAUDE.md on `core`
by owner authorisation on 2026-09-02, and the file is kept only so the workflow it documents survives.

## What this file is for
CLAUDE.md's Repo map drifts from the tree as code lands. This is the staging area for corrections:
verify a claim against the tree, write the ready-to-apply diff here, and let the owner decide. **Do not
edit CLAUDE.md directly without the owner's say-so** — it is their instruction file.

## The rule that matters when you next use it
This doc is a **diff against a moving target**, so it rots faster than anything else in `internal_docs/`.
Its 2026-08-07 revision asserted in its header that all 15 of its items were unapplied; **five had in
fact been applied**, and one of the "corrections" (the command roster, which it gave as 20) had itself
gone stale before anyone acted on it. So:

- **Re-verify every item against the tree before proposing it.** Never carry an item forward on the
  strength of this file's own header.
- **Delete an item the moment it lands.** An applied item left here is indistinguishable from a live one.
- Prefer `ls`/`grep` over reading the previous revision. The tree is the authority; this file is not.

## Applied 2026-09-02 (13 items, then removed)
Abilities arc + harness suite added to the root-package bullet · command roster 17→22 (+ the `census`
read-counter surface) · the false "`NavSectionBuilder.build()` is an inert benchmark" gotcha deleted and
`PendingPatches` added · `FakeNetworkHandler` removed (it does not exist) · invalidation-memory and
residency classes added to the hpa bullet · `RegionCostField`/`RegionPlaceModel`/`RegionHeuristic` added
and the `SimpleRegionHeuristic`-is-a-stub claim corrected · the cascade bullet amended for the shipped
rolling-skeleton increment A · 14 unlisted config keys · `DimensionId`/`ItemLookup`/`ToolEnchants`,
`overlays-fabric/`, and `LevelChunkMixin` · the persistence class roster + invalidation section ·
`DropModel` and the stale `res.bin` → sharded `res.<X>.<Z>.bin` · GateCourse "live run pending" → 4/4
verified · the `SearchRequest`/`PlanHandle` API drift.

Detail is in the commit that applied them; do not reconstruct it here.
