# PERF-DESIGN — NavGrid build: cutting the neighbor-aware-bit cost (CONDENSED)

**Status: C1 SHIPPED (2026-07-27 → widened 08-10/08-17/08-21). C2 DROPPED. C3 is now the leading
cost and OPEN. C4 (off-thread the build) is OPEN and unowned — the biggest remaining lever.**
Original doc DRAFT 2026-07-25, grounded in a JFR forensic (§4). Companion:
`PERF-DESIGN-navgrid-edit-batching.md` — the per-EDIT `patchCell` path; this doc is the per-BUILD
`classifyInto` / `computeFlags` / `computeDepth` path. Public writeup of the shipped C1:
`docs/Optimizations/16_scattering_the_fluid.md`.

*(This doc used to say the pass was slotted before "#6 capability-aware region graphs
(`DESIGN-capability-aware-region-graphs.md` §15)". **That file was deleted.** The fact it stood for:
#6 is DEFERRED and performance-gated — its movement-predicate connectivity costs ~38 ms per
adversarial chunk of region-gen, so a faster NavGrid build is what frees the tick budget it would
spend. #6's surviving design of record is `NOTES-region-deferred.md`, the `#6` half.)*

**Where the code lives now:**
- `src/main/java/com/orebit/mod/worldmodel/pathing/NavFlags.java` — `compute`, `SIX`,
  `hasFluidNeighborGather`, `risksGravityNeighborGather`; the authoritative prose for both
  scatter-owned bits is this class's Javadoc
- `src/main/java/com/orebit/mod/worldmodel/pathing/NavSectionBuilder.java` — `classifyInto`,
  `computeFlags`, `computeDepth` (the ascending sweep that carries the scatter),
  `scatterGravityNeighbor`, `patchCell`/`patchCells`
- `src/main/java/com/orebit/mod/worldmodel/pathing/EdgeScatter.java` — the cross-CHUNK lateral fold
  (§C1 step 3), plus `neighbourRederive` on the patch path
- `src/main/java/com/orebit/mod/worldmodel/pathing/ChunkNavLoader.java` — the budgeted tick-thread
  build queue (`pathing.chunkBuildBudgetMs` default 2.0 ms, `chunkBuildsPerTick` default 64)
- Tests: `ScatterIdentityTest`, `ScatterPatchIdentityTest`, `CrossChunkScatterTest`
- Benches: `ChunkBuildBenchmark` (`navgrid` stage), `PatchStormBenchmark`

---

## §0. The goal, the target, and the three passes

The tick thread builds each novel chunk's NavGrid; a slow build directly stalls the server tick.
Committed reference: whole-column build ~1 ms surface / ~5 ms cave (`ChunkBuildBenchmark`-derived).
The owner's worst-case adversarial chunk-gen (~38 ms — NavGrid + leaf regions + merge + resource)
was **dominated by the NavGrid build**, and within it by the **neighbor-aware bits**.

| Pass | What | Cost class | Reads/output cell |
|---|---|---|---|
| 1 classify | navtype interning (palette decode + `navtypeFor` map) | LOCAL + fixed palette cost | own cell; palette-sized decode/section |
| 2 flags | `NavFlags.compute` — headroom/hazard/slow/**RISKS_GRAVITY half A** | **NEIGHBOR-AWARE (heavy)** | **~27 worst** |
| 3 depth | `floorGap` (↓ sweep) + `runUp` (↑ sweep) nibbles | NEIGHBOR-AWARE (cheap) | 1 each |

---

## §1. Candidate optimizations

**All must preserve byte-identical grids** (same packed short + depth bytes) — the build feeds the
pathfinder; any change to a flag or nibble is a behavior change, not a perf change.

### §C1 — fluid SCATTER folded into the depth sweep — **SHIPPED**

**Mechanism (unchanged since ratification, and still the shipped shape).** Replace the per-cell
**gather** (each cell scans its neighbours) with a **scatter** (each source marks the cells it
affects), folded into a sweep already being run — `computeDepth`'s ascending sweep — plus a
patch-path **gather** that must express the identical set, plus a cross-chunk lateral fold.

**Measured (`ChunkBuildBenchmark.navgrid`, paired A/B):** **CAVE −32.3%**, **SURFACE −42.2%** of
total build time. Note the shortfall against prediction: the removed method was 65.9% of CAVE and
53.1% of SURFACE (§4), so a perfect removal would have been −66%/−53%. The scatter is not free, and
the difference is the honest cost of the replacement — record it, do not re-predict from the profile
share alone.

**The predicate has been re-scoped THREE times since. The mechanism survived each; only the fact
being scattered changed.** Current semantics live in `NavFlags`'s class Javadoc — read that, not this.

1. **2026-08-10 (owner) — lava-only, unconditional, 6-directional.** The original term was
   `risksFluidFlow(y+1) || risksFluidFlow(y+2)` over 4 horizontal neighbours, where
   **flowing(F) ≡ `fluid(F)≠0 && fluid(F_below)==0`**.
   **REFUTED:** bytecode analysis of vanilla `FlowingFluid.spread` showed that flowing test is close
   to *anti*-correlated with real spreading — a fluid cell that can drain downward does not spread
   sideways, while impoundment (fluid below every cell) never matched the predicate yet always floods
   on a break. Modelling vanilla properly needs source-vs-flowing and fluid-level bits the 2-bit
   `NavBlock` fluid field did not store, so the term was re-scoped to a blunt lava keep-away zone.
   With it died the `DEPTH_COL_FLUID` per-column carry (the new predicate is stateless), and the
   vertical section seam started being crossed in **both** directions.
2. **2026-08-17 — widened to ANY fluid and moved to its own bit.** `HAS_FLUID_NEIGHBOR` (bit 4) =
   any fluid among the 6 orthogonal neighbours, a pure adjacency dilation; centre excluded.
   The bit **repurposes `PLACEABLE_NEIGHBOR`'s slot**, which was RETIRED the same day — see the §0
   addendum correction below.
3. **2026-08-21 (owner) — bit 0 `RISKY_EDIT` → `RISKS_GRAVITY`, cell-centred and SPLIT-OWNERSHIP.**
   Two ratified rules in `DESIGN-fluid-flow-prediction.md` §4.3. Consequences for this machinery:
   - **Half A** (`hasGravity(above)`) is a pure upward column read written by `NavFlags.compute`,
     served by the existing 3-row overscan. **Half B** (the other five offsets, lateral and reading
     one row DOWN) is scatter-owned — `NavSectionBuilder.scatterGravityNeighbor`.
   - **One dispatch, not two:** the sweep tests `d & NavBlock.SCATTER_MASK` (fluid bit ∪ gravity bit)
     once per cell, so an ordinary cell pays exactly the one predictable not-taken branch the fluid
     term alone used to cost; the two predicates discriminate on the cold side.
   - **The patch window widened `ly+1 → ly+2`** — the gravity gather reads one row deeper, so an edit
     can flip half B two rows ABOVE itself (the supported→unsupported transition).
     `recomputeWindow`'s box is `(lx±1, ly-3..ly+2, lz±1)` and the above-seam pass arms at
     `ly >= 14`, not `ly == 15`.
   - **`EdgeFluidScatter` → `EdgeScatter`** (step 3): one class, one face walk, both bits
     (`crossBitsAt` returns the OR). Its patch-side `neighbourRederive` re-derives **two** cells
     (`colY` and `colY+1`) — the one structural addition gravity forced, because the `+1` cell reads
     the edited cell as its own lateral neighbour's SUPPORT.

**REFUTED sub-hypothesis worth keeping — "reset the carry at the section seam" DIVERGES.** While the
flowing predicate was live, the doc claimed the per-column carry should reset at the vertical section
seam. That is wrong: `risksFluidFlow`'s lowest read is the floor cell's own row `y+1`, whose
below-read is always in-scratch or covered by the 3-row *above* overscan of the section below — never
below-section OOB air. The gather was therefore never air-optimistic downward, and a seam reset
**over-sets** the bit. Shipped as CONTINUOUS carry.
*Provenance:* the discriminator was `FluidScatterIdentityTest` fixture D (water at world y15 AND y16
with air beneath the pair; the y16 cell non-flowing only because the carry crossed the seam and saw
real fluid below it) — it fails with reset, passes with continuous carry. **That test no longer exists
on disk**; the predicate and its carry were retired by the 08-10/08-17 rulings and the fixture went
with the rename to `ScatterIdentityTest` (which exercises both seam directions for the stateless
dilation but cannot test carry-vs-reset). Re-read the evidence at `git show d6a1f87`.

**The residual optimism the scatter does NOT close by itself** is the cross-chunk *lateral* edge (a
NavGrid whose lateral neighbour grid is not in scratch). That is step 3, `EdgeScatter` — a
scan-neighbour-face-then-scatter fold that gathers nothing at runtime.

### §C2 — bit-plane precompute for the lateral neighbour scans — **DROPPED**

Build per-section `fluid`/`solid` bit-planes (4096 bits = 64 `long`s) once and compute
"has-lateral-X-neighbour" for whole 16-cell rows by shift+OR instead of per-cell scalar reads.
**Dropped for two independent reasons.** (1) The JFR shows `hasPlaceableNeighbor` early-outs on the
first solid neighbour and never registers — half the item was chasing work that isn't there (and that
bit has since been deleted outright). (2) **Standing risk class:** the project's own record is that
"clever" index/bit tricks backfire when the per-op math costs more than the reads it saves — Hilbert
curve cell indexing was **2–3× SLOWER** than linear indexing, and the neighbour-prefetch stencil
regressed **+7…+26% across ALL scenarios**. The plane *build* is itself a pass. Revisit only if a JFR
shows lateral scans still dominating *after* C1, and only under the full paired-A/B protocol.

### §C3 — fuse the vertical traversals / cut descriptor re-derivation — **OPEN, now the leading cost**

The three vertical walks (flag `y..y+3` reads, `floorGap` ↓ sweep, `runUp` ↑ sweep) are independent,
and `floorGap` re-derives the descriptor `fillScratch` already built (to read one `isStandable` bit).
Originally ranked LOW priority because depth is the cheap pass (1 read/cell) and a descriptor
re-derivation is one L1 array index. **C1 promoted it:** with the fluid gather gone, `computeDepth`'s
21–32% is the new dominant share. Still expected to be a small absolute win against real churn in
bit-exact, carefully-tuned sweep code (the depth-maintenance 15-cell-cap soundness is
per-cell-interleaved for a reason). **Measure before assuming a win.**

### §C4 — off-thread the NavGrid build — **OPEN, the biggest lever**

The classify kernel is **already written thread-safe** for this (per-thread scratch). Moving the whole
NavGrid build (classify+flags+depth) onto a worker and handing the finished `NavSection` back to the
tick thread for region building removes the **entire** NavGrid cost from the tick budget — not a
fraction of it — which is exactly the owner's stated goal (tick budget for region building).
**Risk: moderate-high** — threading, plus `NavSectionBuilder`'s reflection into `PalettedContainer`
(the most version-fragile code in the project), plus ordering the region build after its NavGrid
dependency. The region tier must stay tick-confined for memory safety, so only the NavGrid build
moves; the fragment flood does not. **Composes with C1** (a faster off-thread build is still cheaper).
Likely its own arc.

---

## §2. Sequence

1. **C1** — SHIPPED (continuous carry, then re-scoped 3×; see §C1).
2. **Re-profile after C1** — done in prediction, not yet in measurement: `computeDepth` is the
   expected new leading cost. **C3 is the follow-on**, promoted from low priority.
3. **C4** as a separate strategic arc if the tick-budget goal wants the entire NavGrid cost off-tick.
4. ~~C2~~ DROPPED (§C2).

---

## §3. Measurement plan (binding for anything in §1)

- **Benchmark:** `ChunkBuildBenchmark` `navgrid` stage (the exact 3-pass `buildAllSections`), terrain
  `@Param` UNIFORM_AIR / UNIFORM_SOLID / SURFACE / **CAVE (worst)**. `-Pprof=cpu` for the on-CPU JFR
  (`build/cpu.jfr`, read with `jfr print --events jdk.ExecutionSample`, filtered to build frames).
  This isolates the NavGrid build (stage A) from the region build (stage B `hpaLeaf`).
- **Protocol:** paired **interleaved** A/B; keep only on a ≥3% targeted win with no scenario
  regressing beyond noise. `forks=0` means one shared JVM, so a change can perturb JIT profiles
  ACROSS scenarios — confirm any single-scenario delta with pinned `-Pscenario=<X>` fresh-JVM pairs
  before believing it.
- **Bit-exact grid diff is a hard gate**, not just tests: build a column both ways, assert identical
  packed shorts + depth bytes on every scenario.
- **Watch the per-EDIT path too:** `PatchStormBenchmark` SCATTER/DIG/TOGGLE/**SEAM** must not
  regress. SEAM is the blast radius for anything touching the widened window or the second gather —
  the fluid above-seam pass alone cost **+3.5%** there.
- **Bench isolation gotcha:** use `-Pbench="ChunkBuildBenchmark.navgrid"` (a regex over
  `Class.method`) — the `shard*` benches otherwise swamp the `forks=0` sample.

---

## §4. The JFR forensic (2026-07-25) — the numbers everything above is grounded in

`ChunkBuildBenchmark.navgrid`, on-CPU JFR. The cost was **Pass 2 flag compute**, and within it a
**single method, `NavFlags.risksFluidFlow`**:

| | build/column | `NavFlags.compute` | **`risksFluidFlow`** | `computeDepth` | classify+palette |
|---|---|---|---|---|---|
| CAVE (worst) | 3060 µs | 70.9% | **65.9%** | 21.1% | 7.8% |
| SURFACE | 838 µs | 59.8% | **53.1%** | 32.3% | 7.9% |

- `risksFluidFlow` ran ~32 `at()` reads/cell (4 neighbours × 2 rows × the two calls at y+1, y+2) with
  **no early-out** — CAVE and SURFACE contain zero fluid yet it scanned every cell and returned false.
- `hasPlaceableNeighbor` did **not** register (early-outs on the first solid neighbour).
- **Palette decode (~8%)** was not worth its own candidate against the fluid scan; it is a fair
  revisit now that the total has shrunk ~⅓–⅖.
- Artifacts were session-scratchpad JFRs (`navgrid-CAVE.jfr`, `navgrid-SURFACE.jfr`) — gone; the table
  above is the surviving record.

**§0 addendum, CORRECTED 2026-09-02.** The 2026-08-11 addendum here recorded `PLACEABLE_NEIGHBOR` as
having no reader on the search path (its only consumer was the diagnostic `/bot probe`;
`MovementContext.placeable` ran its own 6-neighbour `descriptorAt` fan-out on a *different* predicate
— not-vanilla-REPLACEABLE vs the bit's not-passable-AND-fluid-free), and concluded the cheapest
optimization was deleting its computation rather than accelerating it. **That is what happened:** the
bit was RETIRED 2026-08-17 and its slot (bit 4) is now `HAS_FLUID_NEIGHBOR`. There are now **no free
flag bits at 16** — see `INVENTORY-per-move-cell-reads.md` §6.5.
