# DESIGN — Persisted Invalidation Memory (CONDENSED — #5 increment C / sharding Stage 3)

**Status: SHIPPED 2026-07-22** (phases 1–3 all implemented; restart oracle PASS). The draft's
future-tense implementation plan has been cut — the mechanism now lives in code Javadoc. What survives
here is the **as-shipped record** (§0), the **layering rulings** that decide where a future capability
axis goes (§2), the parts of the spec code cites by anchor (§3/§3.2/§3.5/§4/§4b), the validation
oracle's semantics (§5), and the **owner rulings Q1–Q4** (§6).

**Where the code lives now:** `pathfinding/blockpathfinder/BotCaps.java` (`realizabilitySig(caps, inv)`,
the bit layout, `sigDominates`, `SIG_BOOL_MASK`) · `worldmodel/hpa/RegionCrossingMemory.java` (row store,
`record`'s antichain, `evictLeafTouching`/`evictCoarseTouching`, the `PROV_*` kinds) ·
`worldmodel/hpa/InvalidationRollup.java` (`foldFrom`/`foldOnce`/`faceOf`) ·
`worldmodel/persistence/CostPyramidCodec.java` (the v4 invalidation section) ·
`pathfinding/regionpathfinder/HierarchicalRegionPlan.java` (`onBlocked`'s record decision,
construction-time `capsSig`, blacklist seeding) · `worldmodel/hpa/HpaMaintenance.java` (expiry hook).
Tests: `RegionCrossingMemoryTest`, `RegionInvalPersistenceTest`, `HierarchicalCascadeTest`; bench
`RollupFoldBenchmark`. Harness: `scripts/run-autotest.ps1 -KeepWorld` (the restart oracle).

---

## §0 AS-SHIPPED record (code wins where it differs)

- **Sig (Phase 1)** — `BotCaps.realizabilitySig(inv)`: effective-place bit 1 (`canPlace && !(consumesBlocks
  && placeableBlocks<=0)`), invuln bit 4, maxBreakHardness 5..12, jump 13..16, safeFall 17..29, maxFall
  30..42, bit 43 RESERVED `hasBreath` (never set/read), **SIX** 3-bit tool-tier fields at bits 44..61 (all
  real `NavBlock.Tool` categories, ordinals 1..6 — Q2's "~5" became 6; NONE excluded as inert; zeroed when
  `!canBreak` or null inv), **`mayFall` bit 62** (2026-08-08, for `/bot roam` — set = the bot may step off a
  ledge, i.e. strictly MORE capable; appended at a free bit rather than inserted because stored sigs are
  compared bit-for-bit). Dominance = per-field masked `>=` (`sigDominates`); the bool test is a single mask
  and is bit-position-agnostic, so bit 62 joins bits 0..4 in `SIG_BOOL_MASK` at no cost. Record-site skew
  fixed at the source: `HierarchicalRegionPlan` captures `capsSig` at construction from `PathPlan`'s
  per-replan (caps, inventory) pair — that construction-time value IS every search's sig. Null-inv plans
  never record (`recordToMemory=false`); they still seed (caps-only sig). Antichain compaction lives in
  `RegionCrossingMemory.record` (skip-dominated / replace-strictly-dominated / coexist-incomparable).
- **Persistence (Phase 2)** — 24 B rows in the v4 invalidation section of every shard/coarse file
  (`CostPyramidCodec`; **file `VERSION` is 1, PINNED pre-release** — owner ruling 2026-08-09: zero wild
  installs, semantic changes append to the codec Javadoc history instead of bumping. Reset to 1 from 7 on
  the 2026-07 `packLevelKey` repack that narrowed `ry` 6→5 bits; disk is a cache; the *layout* is still
  v7's — `NOTES-region-tier.md` §4). Post-repack packing: the key mask is **55** bits, `fromKey` carries
  LEVEL in bits **55..63**, `toKey` carries provenance in **two** bits **55..56** (the draft said one spare
  bit), fragment id sits at bits **49..54**, `capsSig` 8 B. Full byte layout:
  `NOTES-perf-and-persistence.md` §1 and the `CostPyramidCodec` class Javadoc. Section header =
  `INVAL_SIG_SCHEMA_VERSION` (**1, PINNED pre-release** — same ruling; the codec Javadoc's history logs
  the semantic changes that would have bumped it: mayFall bit 62 [a v1-era section's rows carry that bit
  clear, reading as a strictly weaker prover — dropping and re-learning is the correct cache behaviour],
  sig bit 3 broadening to trapdoors then fence gates, and the trapdoor-ladder climb's planner-strength
  increase) + `INVAL_GRAPH_CLASS_ID` (0, "optimistic-v1"); mismatch drops the SECTION only.
  Assign-to-FROM sharding; L6 rows ride the coarse file. `PROV_ESCALATION` rows are SESSION-ONLY
  (filtered at every encode; `PROV_PROOF`/`PROV_ROLLED_UP` persist). Decode additionally DROPS any row
  whose TO fragment id ≥ `MAX_FRAGMENTS` — legacy V-row self-clean, which since the corner arc also
  catches the corner-cut id 61.
- **Roll-up (§4b)** — `InvalidationRollup.foldFrom` at record time from `onBlocked` (Q1/Q3 as ratified):
  constituents = the walk openings the A\* would realize (`childFlushWithParentFace` + touchesFace +
  footprint overlap; unbuilt child = always-alive optimistic constituent — the frontier property; a
  zero-constituent all-sealed face never kills — no vacuous truth). Sig-sound (constituent counts only via
  `holdsProofDominating` at ≥ S0; ESCALATION rows never count and `blameTubeConfined` never triggers a
  fold). Containment re-derived by the merge's own partition-invariant union-find
  (`containedParentFragment`) with a fragmentCount cross-check bail. Bench: `RollupFoldBenchmark`.
- **Expiry** — `RegionCrossingMemory.evictLeafTouching` hooked off `HpaMaintenance`'s block-change
  rebuild-leaf path: evicts rows whose FROM or TO region (or containing coarse ancestor — reviving
  ROLLED_UP rows) touches the changed leaf; conservative over-eviction by design.
- **Journey scoping** — two blame classes stay per-plan and are NEVER recorded: start-region rows
  (FROM == the failing search's own start region — component-scoped proof, the ravine problem; the async
  driver threads the snapshotted `searchStartFloor` through `onBlocked`'s 4-arg form) and virtual-goal
  rows (TO == V; see HPA-CASCADE.md "The virtual goal fragment"). A cold one-line `#5 record-decision`
  log per BLOCKED result makes the record/skip decision attributable. *(The start-region withholding is
  a property of EVERY optimistic crossing, not a corner-specific defect —
  `DESIGN-region-corner-crossing-v2.md` §4.6a/R39.)*

---

## §1 Goal

Learned region-crossing invalidations survive server restarts, with per-row capability-dominance
seeding, so a bot that proved a cliff unclimbable yesterday does not re-pay the discovery walk today —
while never inheriting a theorem that wasn't proven for its current situation.

## §2 Layering decisions (RATIFIED 2026-07-21/22) — where a NEW capability axis goes

This is the durable half of the design: it decides, for any future capability dimension, which of three
places it belongs in.

- **Structural boolean capability axes → separate region graphs** (future arc; modified flood-fill
  connectedness, e.g. no-place/no-break variants — `NOTES-region-deferred.md` #6). Deliberately
  symmetric/optimistic: an over-connected fragment is safe because the invalidation fallback (this
  system) provably converges — finds the goal or proves it impossible. **Only pessimism (false
  disconnection) is fatal.** Not built; this design must merely not block it.
- **Volatile / ordered / current capabilities → the invalidation signature** (tool tier, effective
  placement from inventory). Sparse, sig-labeled rows; dominance decides applicability per row.
- **Path-dependent survivability (lava transit, breath) → the search tier**, with matching sig bits
  added **ONLY when the search actually models them** — a sig bit for an unmodeled constraint is a false
  hypothesis on every recorded theorem. `takesDamage` + fall distances are already modeled and already
  in the sig; `hasBreath` is reserved-not-added.
- **Storage does not multiply with sig dimensions**: rows ∝ crossings actually proven dead; the sig is a
  64-bit label, not a partition key. Per-crossing rows form a dominance antichain (typically 1).

## §3 Signature correctness (Phase 1 — the anchor code cites)

The sig must record the conditions the failing search **actually proved under**. Before this phase it
recorded config `BotCaps` while the search consulted a per-search `InventoryView` (placement gated on
`consumesBlocks && placeableBlocks <= 0` at `MovementContext.placeable`; break cost priced at the bot's
real best tool tier via `MiningModel.Snapshot`). That mislabels theorems — dormant only because
`consumesBlocks` defaults false.

### §3.1 What the sig encodes (the rule; §0 is the shipped layout)

`realizabilitySig(caps, inv)` — the old single-arg form delegates with a null inv, so inventory-less
callers are unchanged. The `canPlace` bit is **effective-place**:
`caps.canPlace() && !(inv.consumesBlocks() && inv.placeableBlocks() <= 0)`; boolean is exactly faithful
today because the search's own gate is existence, not count (if the search ever becomes count-aware, log₂
count buckets extend the ordered-field pattern). Tool tiers are 3-bit **ordered** fields, one per
`MiningModel.Snapshot` category, dominance by the existing masked `a >= b` per-field rule, zeroed when
`!canBreak`. `hasBreath` reserves a bit position and is never set or read until the search models
submersion budgets.

### §3.2 Record-site skew — the fix, and why it is at the source

The recorded sig must come from the **failing search's** `(caps, inventory)` pair, not a stale snapshot.
The draft threaded the effective sig from `PathPlan` to the two record sites; the shipped fix is stricter
and simpler: `HierarchicalRegionPlan` captures `capsSig` **at construction** from PathPlan's per-replan
pair, and that construction-time value **is** every search the plan runs. A mid-goal inventory
improvement takes effect at the next plan rebuild — consistent with plan lifecycle generally, and the
same value the seed-side dominance test uses, so **seed and record can never disagree**.

### §3.3 Null-inventory rule, and the seed site

Searches with no `InventoryView` (headless, `/bot trace`, tests) **never record** — their placement/mining
assumptions are incoherent as a proof hypothesis (infinite blocks + bare-hand pricing). They still *seed*,
under a caps-only sig. Seeding is a dominance test at plan construction: rows the bot's sig dominates are
folded into that level's `RegionEdgeBlacklist`, which is why the search probes ONE structure, not two.

### §3.5 Antichain compaction

`RegionCrossingMemory.record` keeps the rows for one crossing as a **dominance antichain**: skip a new
row whose sig is dominated by an existing row for the same crossing; replace when the new row strictly
dominates; coexist when incomparable. This bounds per-crossing rows at the set of genuinely
incomparable proofs (typically 1) and is what keeps §2's "storage does not multiply with sig
dimensions" true.

## §4 Persistence (Phase 2 — the reserved inval section)

- **Record = 24 B**: `fromKey(8) + toKey(8) + capsSig(8)`. Level in fromKey's free high bits, provenance
  in toKey's. *(Drafting-era bit positions assumed a 56-bit key; the shipped post-repack numbers are in
  §0 — 55-bit mask, level 55..63, prov 55..56.)* Sharding: **assign-to-FROM** (matches the from-keyed
  read path); straddle eviction is boundary-aware per the ratified sharding design — **the on-disk
  straddle case was never verified**, see `NOTES-perf-and-persistence.md` §8.8. *(OPEN.)*
- **Section header**: `sigSchemaVersion (byte)` + `graphClassId (byte, = 0 "optimistic-v1")`. Cache
  semantics on either mismatch: **drop the section, re-learn.** This is the entire future migration story
  for new sig dimensions (breath, count buckets) and for capability-aware graphs (whose stores
  instantiate per-graph beside them — invalidation rows never transfer across graphs because fragment
  identities don't).
- **Write / load / expiry**: the write piggybacks the existing budgeted dirty-shard flush (recording or
  evicting marks the FROM shard dirty); load merges the section's rows into the per-dim
  `RegionCrossingMemory` (dedup/antichain) — rows are **learned facts, not derivable state**, so there is
  no live-wins interplay; expiry hooks `HpaMaintenance`'s rebuildLeaf path, evicting rows whose FROM or TO
  is the changed region and reviving rolled-up ancestors. All tick-thread. **Conservative over-eviction is
  fine (re-learn is cheap); stale-negative rows are the poison.**

### §4b Invalidation roll-up (owner overturn 2026-07-19: store ALL levels, not L0-only)

An L(n+1) crossing (A→B) is dead **iff ALL its constituent L(n) crossings are dead** — the correctness
hole otherwise being a coarse skeleton routing through a pair of coarse regions whose only fine crossing
is dead. Mechanism: on recording an L(n) invalidation, enumerate the parent crossing's constituent
crossings (face-footprint data, already persisted L0–L5 + L6 coarse) and any-alive fold; if none alive,
record the parent row (provenance = rolled-up) and recurse. On expiry, revive ancestors unconditionally
(cheap, conservative).

Two properties that are not obvious and must not be "optimized" away: an **unbuilt child is an
always-alive constituent** (the frontier property — never kill a parent on ignorance), and a
**zero-constituent all-sealed face never kills** (no vacuous truth).

`InvalidationRollup.faceOf` returns `-1` for a non-face-adjacent pair and the fold bails, which is why
diagonal (corner) blame rows are inert at roll-up and can never cause a false parent kill.

Cost was to be measured at record time (owner: *"may be cheaper than feared — not a re-flood"*); if it
ever profiles hot, the fallback is roll-up evaluation at **seed** time instead of record time — same
semantics, cost moved off the record path. Bench exists (`RollupFoldBenchmark`).

## §5 Validation — and the oracle's semantics

- Unit: round-trip (record → flush → load → seed) with sig dominance across the boundary; expiry
  round-trip; roll-up kill-set/revive; schema-version drop.
- **Restart oracle**: cliff repro two-boot run — boot 1 learns the invalidations and flushes; boot 2
  (same world dir, NOT re-copied from master, via `run-autotest.ps1 -KeepWorld`) must converge with
  materially fewer invalidations/searches (skip straight to the detour; measured 57 → 26 searches).
  Autotest stays `hpa.lazyLoad=false` per the determinism convention — orthogonal to this feature.
- **Oracle semantics (finding worth keeping).** WHICH search records a given blame varies run to run
  (async timing decides which window search hits the dead crossing first), so the oracle asserts
  **no-repeat-blames + convergence**, **never specific rows or counts**.
- Goal-shuffle regression (increment B's oracle) re-run to confirm no behavior change from the Phase-1
  sig narrowing (`consumesBlocks` is false there → sigs identical; the oracle guards exactly that).
- Perf gates: `RegionPathfinderBenchmark` (seed path), `PatchStormBenchmark` if the expiry hook touches
  grid-maintenance paths, and the §4b roll-up measurement.

## §6 Owner rulings (2026-07-22)

- **Q1 — RATIFIED (persist roll-up; escalation rows per recommendation)**: rolled-up coarse rows are
  **PERSISTED, not derived on load** — deriving on load is the same recompute cost the L0–L5
  persist-coarse fork already rejected (**loadDirect 15.3× on cave shards**). Escalated
  `blacklistCurrentHop` rows persist provenance-tagged, keeping increment B's validated semantics.
  *(Later refined: `PROV_ESCALATION` is session-only, filtered at encode — §0.)*
- **Q2 — RATIFIED: all `Snapshot` tool categories** as 3-bit ordered fields (drafted "~5"; shipped 6).
- **Q3 — RESOLVED by Q1: record-time roll-up fold** — compute when learned, keep in memory, persist like
  any row. You cannot persist rows you never computed, and seed-time is the vetoed on-load recompute.
  Measure the fold cost per protocol; it decides budgeting only, not placement.
- **Q4 — RATIFIED**: add `-KeepWorld` (skip master re-copy) to `run-autotest.ps1`. Shipped.
