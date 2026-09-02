# DESIGN — Boxed-in reachability: the reverse-flood negative proof + the block-A\* prune (CONDENSED)

**Status: SHIPPED (2026-07-27).** Both halves are live: the goal-rooted reverse-Dijkstra
negative-reachability proof and the block-A\* hard reject that consumes it. **§14 is the mechanism
that actually runs** (the multi-level PROACTIVE goal-box scan). §2–§5 are the soundness argument and
the model it rests on — keep them: they are the reason `INFINITE` is a *proof* rather than a
heuristic, and breaking them breaks find-path-iff-exists.

> **NUMBERING WARNING.** This doc calls the reverse-flood proof **#4** and the block-A\* prune **#5**,
> and the code Javadocs follow it (`BlockPathfinder`: *"#4/#5, DESIGN-boxed-in-reachability §5"*).
> The region-tier work register uses a DIFFERENT #5: **"#5 cheap-flood futility proof"**, a block-tier
> perf item that was built, measured and **REVERTED/DEFERRED 2026-07-27** (the cheap recon turned out
> only ~3.3× cheaper than a flooding A\*, not the 10–100× the premise needed, and the ledge/bridge
> problem stayed unsolved). It is unrelated to anything in this file. Both docs agree on **#6** =
> capability-aware region graphs (DEFERRED).

**Where the code lives now:**
- `src/main/java/com/orebit/mod/pathfinding/PathPlan.java` — `maybeProactiveBoxedIn` (the proactive
  multi-level scan, at plan ctor and on a gated `onBotMoved`), `harvestBoxedInProof` (the reactive L0
  give-up backstop), the `boxedInProven` bit
- `src/main/java/com/orebit/mod/pathfinding/regionpathfinder/RegionPathfinder.java` —
  `isSealedWithin` (verdict-only), `costToGoalField(…, int level)`, the closed-flood stats
- `src/main/java/com/orebit/mod/pathfinding/regionpathfinder/RegionCostField.java` — `markInfinite`,
  `isBlocked`
- `src/main/java/com/orebit/mod/pathfinding/blockpathfinder/BlockPathfinder.java:1119-1125` — the hard
  reject at the relax/accept path
- `src/main/java/com/orebit/mod/BotNavigator.java` — surfaces the honest boxed-in give-up in owner
  chat + autotest reporting
- Config: `pathing.boxedInScanRadius` (default 3, clamped 1..16) → `BotCaps.boxedInScanRadius`
- Tests: `BoxedInReachabilityTest`; course: `BoxedInCourse` (armed by `-Dorebit.boxedin`)

> **OWNER RULINGS 2026-07-25 (decisive):**
> - **Boxed-in is NEVER persisted — recompute-only.** Reachability is a property of *(goal, start)*: a
>   bot that starts *inside* the box reaches the "boxed-in" goal trivially, so persisting would require
>   keying on the starting position, which blows up storage — and it is cheap to recompute. The
>   `INFINITE` set is per-search and ephemeral. No durable rows, no restart oracle, no terrain-bump
>   invalidation. (The durable rows in this arc are the **crossing invalidations** of the evidence
>   model — a property of a *crossing*, legitimately durable. Keep the two mechanisms distinct.)
> - **Soundness = the entire boxing perimeter must be built.** Any **unbuilt** perimeter region → stay
>   optimistic → do NOT declare boxed-in.
> - **Harvest when we are struggling** — "if we're having trouble finding the goal, pause to make sure
>   it's actually possible." Folded into the plan-entry/approach check (§14), not a separate terminal
>   trigger.

---

## §1. Why the cost field could not be harvested as-is

`costToGoalField` is **edge-expansion clipped by a bounding box**, not a swept census: `expandNode`
only `ensureNode`s the six face-neighbours of *settled* nodes, so an in-box region not graph-adjacent
to the reached set is never considered and never labeled. The box exists to **stop** the flood, never
to **enumerate** a negative claim. Three concrete blockers in the pre-#4 field: it never represented
"infinite" (`costAt` always returned a floored-optimistic value — the frontier floor was explicitly
*"guidance, never exclusion"*); there was no built-membership over unreached in-box slots (all baked
metadata is keyed off *reached* slots); and the two in-box "unlabeled" kinds — walled-off-and-built vs
unbuilt/unresident — were indistinguishable. So the harvest is **"add a swept condition, then
harvest"**, not "harvest existing".

---

## §2. The soundness argument (the load-bearing section)

The owner's invariants are **find-path-iff-exists** and **prove-nonexistence**. A false `INFINITE`
(claiming a reachable region dead) would make §5 prune a valid route — a correctness bug and a false
give-up. So every `INFINITE` label must be a *proof*. Three legs:

**Leg 1 — region-tier optimism makes region-unreachable a SOUND witness for block-unreachable.** The
region graph *over-connects* reality: merged pockets (the L0 flood connects on passability, so a shelf
and the cliff-top above it merge through the open air column), footprint-overlap crossings, and an
always-connected dig fallback. Therefore, under matched caps, `Reachable_region ⊇ Reachable_block`.
Contrapositive: **`R ∉ Reachable_region ⟹ R ∉ Reachable_block`.** If even the optimistic coarse flood
cannot connect `R` to the goal, the stricter block tier cannot either. The reverse flood is
caps-conditioned by construction (drops mine edges for `!canBreak`, gates air fragments for
`!canPlace`), so the witness is caps-correct. *Corollary:* a **break-capable** bot is almost never
boxed-in — `expandNode` always emits a dig-through edge for it. The target case is **no-break** bots
on real walls.

**Leg 2 — the closed flood computes the component EXACTLY.** Leg 1 needs the *whole* component. The
flood can stop three ways: heap exhaustion, the fat-skeleton early-exit, or the 20k-expansion
backstop. Only **heap exhaustion** guarantees completeness — the other two are prefixes. And
completeness *within the box* is completeness *period* only if the component never left the box:
`relaxFrag` rejects out-of-box targets, so if that reject **ever fired**, a reached region was
adjacent to an out-of-box region and a corridor could exit-and-re-enter. Hence:

> **closedFlood ≡ terminated by heap exhaustion (not early-exit, not backstop) AND the out-of-box
> reject never fired during the build.**

Under a closed flood, `reached` = the exact caps-conditioned goal-connected component.

**Leg 3 — the no-escape guard closes the unbuilt hole.** An `UNBUILT` region
(`fragmentRecord == null`) is optimistically passable; the harvest must never claim anything about
terrain it has not classified. If the flood provably expands *through* optimistic-unbuilt regions all
unbuilt-reachable regions are already in `reached` and the guard is redundant — but to be **robust
regardless**, require every in-box neighbour of `R` to be built. Cheap (≤6 `fragmentRecord` reads) and
it makes the proof independent of the unbuilt-expansion question.

**The sound label:**
`INFINITE(R) ⟺ closedFlood ∧ built(R) ∧ ¬reached(R) ∧ (∀ in-box neighbour N: built(N))`.
Everything else stays **optimistic**. Strictly conservative: we prove `INFINITE` for a subset of the
truly-disconnected built regions and stay silent on the rest. **No false give-up is possible.**

---

## §3. The harvest mechanism

Additions to `costToGoalField` / `RegionCostField`, **all tick-thread** (the field builds on the tick
thread; no planner-pool exposure):

- **Closed-flood flag.** A `LAST_FIELD_STATS` slot for `outOfBoxRejected` (set when `relaxFrag`
  returns false for the box reason) plus an exhaustion flag (loop exited with `heapSize == 0`, neither
  break). `closedFlood = !earlyExit && !backstopHit && !outOfBoxRejected`. **When a harvest is wanted
  the flood must run WITHOUT the fat-skeleton early-exit** (a harvest-mode flag suppressing `marking`)
  so it drains to exhaustion. That is the extra cost.
- **INFINITE tri-state on `RegionCostField`.** Per-region {SETTLED, INFINITE, OPTIMISTIC-UNKNOWN},
  default OPTIMISTIC. After a closed harvest flood, `markInfinite` sweeps the box's built regions and
  sets `INFINITE` where `reachedFrags == 0` and all in-box neighbours are built. `costAt` keeps its
  floored-optimistic value for everything; `isBlocked(rx,ry,rz)` returns true **only** for INFINITE.
  A field built by the normal per-search path carries no INFINITE set at all — the array stays `null`
  and `isBlocked` is one null check. The field already rides read-only to the async `SearchRequest`,
  so the tri-state rides with it; no new plumbing.
- **Frontier optimization — NOT SHIPPED, still available.** Instead of sweeping the whole box, mark
  only the *frontier*: regions `expandNode` evaluated a face toward but emitted no caps-legal crossing
  into (the proven-wall set). Sufficient for §5, since block-A\* can only flood *into* a region across
  its frontier. Add it only if the whole-box sweep profiles hot.

---

## §4. When the harvest runs

> **Superseded in SHAPE by §14** — the reactive terminal-flood trigger below became a **proactive,
> multi-level, goal-centered scan at plan entry**, and §4.1's coarse fast-filter was absorbed into it
> as the scan's coarse levels. Read §14 for what runs. The two ROLES below survive intact.

**§4.1 — the coarse walk-only fast-filter (cheap, first).** For a **no-break** bot, "is the goal's
coarse fragment sealed?" is an `O(1)` structural test: fetch the goal fragment's record and its
neighbours' and test `RegionFragments.touchesFace` on both halves of each shared face (coarse
`faceMask` is rolled up by `PyramidMerger`). No open shared face with any built neighbour ⇒ boxed-in
at that scale — an immediate structural BLOCKED that serves "see massive obstacles from afar" and
skips the L0 flood entirely. Sound only on the **no-break** axis (§8).

**§4.2 — the L0 harvest as the give-up arbiter (general).** When the driver reaches a *terminal*
flood, run the **closed** L0 harvest flood once and use it as the discriminator:
- **INFINITE(goal region), or the terminal crossing lands in an INFINITE region** → the goal is
  structurally unreachable under these caps → **BLOCKED**: the honest, principled give-up.
- **Not INFINITE** (open flood, or reachable within the component) → the flood was a **budget**
  artifact, not a wall → no structural claim; the in-journey reroute handles it and a residual budget
  give-up is acceptable.

This is the **structural-BLOCKED vs budget-unproven** discriminator. `PathPlan` exposes it as the
"last region-tier give-up was a proof, not a budget artifact" bit consumed by the driver
(`BotNavigator.navGaveUp` + the boxed-in verdict).

---

## §5. The block-A\* prune (and the region-A\* crossing invalidation)

Before this the region field was a **dead soft-max**: `h()` guarded on `rc < UNREACHED`, which never
held, so a provably-dead region's cells were merely deprioritised and then still expanded. Replaced
with a **hard reject**:

- **Block-A\* hard reject.** At the relax/accept path — the same site as the existing `RegionBound
  confineBound` geometric reject — reject any candidate cell whose enclosing L0 region has
  `field.isBlocked(rx,ry,rz)`. Keyed on a reachability set instead of a geometric box; identical shape
  to machinery that already existed. This is what stops the flood *into* provably-dead regions (the
  cone-of-partial-pillars / cliff-face flood).
- **Region-A\* crossing invalidation.** A crossing whose TO-region is `INFINITE` is unrealizable under
  these caps → invalidate it (same machinery as blame). A **structural** proof, not a budget artifact.
- **Optimism preserved (INV BR-3).** Everything not `INFINITE` keeps the floored-optimistic `costAt`.
  The prune only ever *removes* provably-dead expansion; no f-value on a non-INFINITE cell changes, so
  non-pruned searches are **byte-identical**, and an ordinary search carries no INFINITE set at all.

---

## §6. The optimism boundary (checklist)

| region state | label | rationale |
|---|---|---|
| out-of-box (`regionIndex < 0`) | OPTIMISTIC | never considered — say nothing |
| open flood (early-exit / backstop / out-of-box reject fired) | OPTIMISTIC (all) | component not proven complete — no harvest at all this build |
| in-box, unbuilt (`fragmentRecord == null`) | OPTIMISTIC | unclassified terrain — never claim |
| in-box, built, reached | SETTLED (cost) | in the component |
| in-box, built, unreached, an unbuilt/out-of-box neighbour | OPTIMISTIC | possible escape hatch — conservative |
| in-box, built, unreached, all in-box neighbours built, **closed flood** | **INFINITE** | provably disconnected (§2) |

---

## §7. Persistence — NONE (recompute-only)

Per the owner ruling in the banner: the `INFINITE` set lives **only on the per-search
`RegionCostField`**, is consumed by §5's prune within that search, and is discarded. No
`RegionCrossingMemory` write, no restart oracle, no terrain-bump invalidation — there is nothing
durable to invalidate, so the permanent-cage risk is gone by construction.

---

## §8. Coarse boxed-in and the "see obstacles from afar" invariant

The **walk-only, no-break** coarse check is trivial and ships (as §14's coarse scan levels): a sealed
goal region at a coarse level is a massive obstacle seen from afar. The **caps-general** coarse proof
is *not* answerable from existing accessors — dig-out is always available to break-capable bots, there
is **no per-face unbreakable-seal bit** on the fragment record, and coarse collapse (`fc == 63`) reads
as optimistic passable mass. Closing that needs either the per-face seal bit or the region-tier
connectivity pass of **#6 — DEFERRED, see `NOTES-region-deferred.md` §6/§8**.

---

## §9. Relationship to the deferred #6

#6 (capability-aware region graphs — DEFERRED; design of record `NOTES-region-deferred.md`) would bake
capability into the graph so a no-cap bot's cliff shelf and cliff top become **different fragments**:
the disconnection becomes structural, visible at construction, so the region-A\* heap-exhausts to a
true BLOCKED without ever flooding and this harvest never needs to run for that case. But this arc
remains necessary regardless — for **optimistic unbuilt terrain** (both tiers stay optimistic there by
design), for **coarse-collapse** regions, and as the **block-tier** prune (#6 is a region-tier
construction). **#6 would reduce how often the harvest fires; it does not replace it.**

---

## §10. Invariants

- **BR-1 (soundness).** `INFINITE` is set only under the §2 conjunction; a false INFINITE is
  impossible by the optimism-⊇ + closed-flood + no-escape-guard argument. No reachable region is ever
  pruned.
- **BR-2 (optimism boundary).** Out-of-box, unbuilt, open-flood and escape-hatch regions stay
  optimistic (§6). The harvest never claims anything outside a closed flood.
- **BR-3 (byte-identical non-pruned search).** §5 is a pure reject of INFINITE cells; no f-value on
  any non-INFINITE cell changes → non-pruned searches expand identically.
- **BR-4 — VOID (superseded by the never-persist ruling).** There are no durable INFINITE rows, so
  there is no terrain-change invalidation to perform. **If persistence is ever revisited this
  invariant returns:** an INFINITE proof must never outlive the terrain that made it true.
- **BR-5 (tick-confinement).** The harvest builds on the tick thread (like the field itself); the
  async planner reads the tri-state read-only via `SearchRequest`. No planner-pool thread touches
  `RegionGrid`.

**The soundness regression to preserve if this code is ever touched:** a fixture whose route leaves and
re-enters the box must **not** produce INFINITE — the out-of-box reject fires, so the flood is not
closed and the harvest is disabled. Coverage lives in `BoxedInReachabilityTest` (walled pocket →
INFINITE; corridor-out → not; unbuilt-neighbour pocket → optimistic; the BR-3 byte-identical guard;
`isSealedWithin` at L0 sealed/connected/unbuilt-border; a coarse rolled-up interior-pocket seal that
closes at BOTH L0 and L1, validating that the level-parameterized flood reads coarse fragments) and in
the `BoxedInCourse` headless course, which covers the end-to-end give-up-vs-wander case.

---

## §13. Decisions log

*(§11 "increments and test plan" and §12 "perf" were folded into §10's regression paragraph and §14's
perf paragraph respectively when this doc was condensed — nothing cites those anchors.)*

- **D1** — "Add a swept condition, then harvest", not "harvest existing" (§1): closed-flood flag,
  INFINITE tri-state, no-escape guard.
- **D2** — Soundness rests on region-tier optimism (`Reachable_region ⊇ Reachable_block`) +
  closed-flood completeness + the no-escape guard (§2). INFINITE is a proof, never a heuristic.
- **D3** — `closedFlood = heap-exhaustion ∧ ¬earlyExit ∧ ¬backstop ∧ ¬outOfBoxRejected`; the harvest
  flood suppresses the fat-skeleton early-exit so it drains fully.
- **D4** — §5 is a HARD reject at the block-A\* accept path (replacing the dead soft-max);
  non-INFINITE cost values unchanged → byte-identical non-pruned search (BR-3).
- **D5** — The proof is the **arbiter** of a terminal flood: INFINITE → structural BLOCKED;
  not-INFINITE → budget artifact.
- **D6** — The coarse walk-only no-break filter is the front line; caps-general coarse is deferred
  into #6.
- **D7** — #6 reduces the harvest's frequency but does not replace this arc (§9).
- **D8** — Boxed-in is **never persisted** (owner, 2026-07-25): recompute-only, per-search, ephemeral.

---

## §14. AS BUILT (2026-07-27) — the multi-level PROACTIVE goal-box scan

Increment 1 first shipped §4.2's mechanism as a single **L0** harvest rooted at the window target
(reactive) plus a proactive L0 probe rooted at the journey goal over an `around(bot, goal, pad=3)` box.
Owner-directed grounding evolved that into what ships — four changes, all owner-directed:

1. **PROACTIVE, at plan entry** (owner: *"do the boxed-in check at the very beginning… the reverse
   Dijkstra is fast"*). A goal walled by BUILT solid with optimistic-UNBUILT terrain between it and the
   bot never reaches a region-tier give-up — the unbuilt reads as passable AIR, `PARTIAL_PATH` keeps
   the forward search RUNNING, and the bot wanders forever. So the check runs **before** committing an
   optimistic skeleton (`PathPlan` ctor) and, gated, as the bot approaches (`onBotMoved`) — not only at
   a terminal flood.
2. **MULTI-LEVEL coarse→fine** (owner: *"small box around the goal at L5; if not boxed-in, L4; … down
   to L0"*). A tomb is not inherently L0 — a pocket large enough to flood L0 but ringed by solid seals
   only at a coarser level (a 1024³ obsidian box is an L3/L4 seal). The scan runs
   `level = MAX_COARSE_LEVEL(6) → 0`, flooding at each level over a small goal-centered box, and takes
   the **first CLOSED flood**. This unifies §4.1's coarse filter and §4.2's L0 harvest into one
   descending scan and generalizes both.
3. **Small GOAL-centered box** (`RegionBox.around(goalRegion, goalRegion, radius)`), NOT
   `around(bot, goal, pad=3)`. The bot↔goal span made the L0 field array
   (`dimX·dimY·dimZ·MAX_FRAGMENTS`, sized to the box) explode for a far goal — a 100k-away goal → a
   ~6250-region-long corridor → **tens of MB of alloc + fill on the tick thread**. Goal-centering makes
   the scan **distance-INDEPENDENT**: a 100k-away goal probes exactly as cheaply as a near one.
   *(Rolling the SEARCH up to a coarser level for far goals — "don't build a 10M-block skeleton" — is a
   separate, still-open item.)*
4. **Verdict = `closedFlood`, not `isBlocked(bot)`.** With a small goal box the bot is typically
   OUTSIDE it, so its region carries no INFINITE mark. But a CLOSED flood at any level already proves
   the goal's caps-legal component is SEALED within the box — unreachable from **any** exterior cell,
   so the bot's position is irrelevant. `RegionPathfinder.isSealedWithin(...)` returns exactly that,
   VERDICT-ONLY.

**Monotone soundness (the load-bearing property of the descent).** "Sealed at level N" is a hard,
monotone proof: if the goal's level-N component has no caps-legal crossing leaving a box centered on
it, nothing at any *finer* scale can escape either. Region-tier optimism (§2 Leg 1) only ever
*over*-connects, so a coarse CLOSED flood is a real seal (no false INFINITE); a coarse NOT-closed is a
*soft* signal (over-connection may hide a finer seal) → **descend**. Hence the first close at any level
is sound, and L0 is the precise floor. A seal larger than the L6 box (~7k blocks at radius 3) falls
through to the give-up backstop.

**Caps.** Coarse crossings are **walk-sound for no-dig bots** (the common boxed-in case — `faceMask`
roll-up). For **dig** bots the coarse view is optimistic about dig-through (no unbreakable-seal bit), so
a dig bot's coarse flood stays open → the scan descends/proceeds (correct: a breakable-walled region is
not a tomb for a digger). A dig bot's genuinely-unbreakable tomb is the rare residual **deferred to #6**
(`NOTES-region-deferred.md` §8) — `BoxedInCourse` encodes that as a known non-sealing case.
**The scan never produces a false give-up**; worst case it descends a level.

**Level-parameterization.** `costToGoalField` gained an `int level` (12-arg overload; the 10/11-arg
delegates pass `level = 0` and are **byte-identical**, since every region derivation was already
`regionX(w,0)`). `level > 0` floods the coarse fragment pyramid; `bakeSlabs`/`markInfinite` and the
per-cell `costAt`/`isBlocked` reads are L0-only, so a `level > 0` build is VERDICT-ONLY (read
`closedFlood`, never the field). The goal dig-flood multi-seed is L0-only too (no resident section at
coarse), so a coarse break-capable build falls back to the single nearest-centroid seed — acceptable
for a gross-seal probe. `ensureLevel(level,…)` builds the coarse node on demand.

**The reactive L0 harvest is RETAINED** (`harvestBoxedInProof`) as the region-tier give-up backstop: it
roots at the window target and **persists the harvested `RegionCostField`** (in memory, for the
journey) so §5's `isBlocked` prune has teeth on a continuation search. The proactive multi-level scan
is verdict-only (no field persisted → a NOT-boxed verdict leaves every subsequent block search
byte-identical, INV BR-3).

**Perf (measured, JMH `RegionFieldBuildBenchmark`).** A radius-3 box ≈ `boxSize = 7` → **~510 µs per
level** (worst-case EXHAUST); the scan is up to ~5 full-Y levels + 2 collapsed coarse ones → **~2–3 ms
per scan**, once per journey and gated by the goal-neighbourhood build signal. **Dominated by the
per-level `RegionCostField` alloc+fill, not the flood.** A **field-less verdict-only mode** (the coarse
levels never read the field, only `closedFlood`) would drop it to sub-ms by skipping that alloc — **an
open fast-follow, not a blocker.** The hot search path is unchanged (level-0 byte-identical; JMH
region-search flat). The block-A\* prune itself is a net **win** (one `isBlocked` array read at the
accept path removes the expansions it prevents), but it adds a data-dependent branch to a branch-dense
path, so any change here must show no regression on **non-boxed** scenarios.

**Config.** Coarsest level = `RegionAddress.MAX_COARSE_LEVEL` (6); per-level box radius =
`pathing.boxedInScanRadius` (default 3, clamped 1..16), read off `caps.boxedInScanRadius()` — rides
`BotCaps` like `maxNodes`, and is **excluded from the realizability signature**.
