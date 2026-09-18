# PERF ARC — status, findings and open decisions

**Written 2026-09-03. Status: LIVE. This is the pick-up-from-zero document for the read-reduction /
performance arc.** Everything below is either owner-ratified, measured, or verified in source; where a
claim is a hypothesis it says so. Raw census output for the run analysed here sits beside this file as
`census-2026-09-03-flagship.txt`.

---

## 1. The arc, as the owner defined it

Four parts, in the owner's own framing (2026-09-03):

1. **Reduce NavGrid reads.** Pre-read a PRISM of hot cells once per pop and pass the cells (or the
   decisions derived from them) into the movements, instead of each movement independently re-reading.
   The prism's exact shape was to be decided by the census.
2. **Use the flags we already have.** Some movements manually scan cells to answer questions a resident
   bit already answers. Find and eliminate those reads outright.
3. **Block-tier flood control.** The region tier proved you only need to scan the SHELL around known
   regions (N³ → N²). Do the analogous thing at the block tier. There is no `unbuilt` binary here, but
   `bestH` serves: a pop that does not improve `bestH` means we are off the straight line, i.e. at flood
   risk; from there, cheap nodes become flood candidates. **Owner refinement:** a long flat corridor
   around a mountain is still found, because surface-area scanning pops cheap nodes only when they are
   ADJACENT to an expensive one. (This supersedes an earlier objection that the pruning was unsound — it
   is not, under the surface-area formulation.)
4. **The 6 NavFlags bits.** Either (A) find a bit not pulling its weight and replace it, or (B) widen the
   cell from 16 to 32 bits. (B) is a last resort: it slows NavGrid build and hurts cache residency.

**Prerequisite the owner set:** an accurate count of how many NavGrid cells are read per move, which
cells, and which flags — hence the census.

---

## 2. What shipped 2026-09-03

All on `core`, merged to `mc-1.21`. Every commit verified `:1.21.11:test` **1187 passed / 0 failed /
0 errors / 6 skipped**. Session baseline was `46c2a79` / `9ab1a53`.

| Commit | What |
|---|---|
| `77589c7` | §7 items 6–9: read-once seams (Climb short-circuit, DiagonalParkour deferred head read, RideBubbleColumn captured scan terminator, 11 fluid-family `built()+water()` pairs → `packedAt`+`descriptorOf`) |
| `bb4fff6` | §7.1: resolve the popped floor cell ONCE per movement. Parkour 4→1, DiagonalParkour 3→1, Ascend 3→1, Pillar 2→1. Adds `floorSurface(long)`, `reducesJump(long)`, `solidFooting(long,x,y,z)` |
| `7cad4be` | §7.4: `EditScratch.mark()/rewind()`; Traverse's macro clamp undoes a failed step instead of re-folding the whole prefix |
| `27af932` | §7.5: Traverse passes its already-read destination-floor descriptor into `requireFloor`/`requireFloorOrToggle` |
| `b8a4138` | Census scores CROSS-shaped prefetch envelopes beside the boxes |
| `0529604` | Forward `-Porebit.readcensus` into the autotest server JVM |
| `88a7118` | Inventory doc: two load-bearing corrections + §7 status banner |
| `37df9a5` | Four HEADROOM substitutions that eliminate reads outright (Traverse macro, WalkOff #7, Surface, ExitWater destination) |
| `b4055df` | ParkourCourse: arc-post mechanism + the cobweb-in-the-arc pin (expected RED) |
| `33cc9d9` | Wire Parkour's down-scan and Climb's guard to the E3 nibble, each behind its own A/B flag |
| `8281b68` | `PathfinderBenchmark` gains the `nibblePrefilter` @Param |
| `94fd67f` | `-Pnibble` plumbed to that @Param |
| `cf5d334` (mc-1.21 only) | `-Census` switch on `run-autotest.ps1` (era-owned: mc-1.21's copy of that script is ahead of core's) |

### 2.1 Items deliberately NOT done, and why

- **§7.2 (Diagonal's corners)** — no longer mechanical. The corner descriptors are already read once and
  threaded into `cellTransitCost`; the surviving duplication is ACROSS the four diagonals, which
  short-circuit independently. Hoisting the 8 shared cells turns conditional reads into unconditional
  ones — the prefetch-vs-memo trade. **Deferred to census.**
- **§7.3 (`requireBodyClear*` → `bodyTransitCost`)** — the duplicate reads live inside `EditScratch`,
  where they also FOLD EDITS, so threading a descriptor out means deciding whether the value handed back
  is pre- or post-fold. And the duplicate only fires when the hazard/slow prefilter does. **Deferred.**
- **§7.10 (the triplicated feet-water test) — WONTFIX, owner ruling 2026-09-03.** PRONE does **not**
  imply wet: vanilla dry crawling is reachable by swimming a 1-tall hallway until the water depletes
  behind you, and by the trapdoor crawl. The three source comments claiming "wet by construction" were
  WRONG and are corrected in place. Those gates are load-bearing.

---

## 3. The census (2026-09-03) — and why its per-movement numbers are NOT usable

Run: long flagship, `-MasterWorld .../autotest-world-master/world -Goal 1999,-18,1995 -BudgetTicks 60000
-BotDebug -Census`. Result **FAIL / tick budget exhausted**, 60000 ticks, bot at
`(1766.49, 20.07, 1944.59)`, 238.51 blocks XZ short, `navstat_searches=291`.

### 3.1 Headline counters

```
searches            : 365
pops                : 1,549,400
pops with edits     : 238,630  (15.4%)
read calls          : 362,089,244
distinct cell reads : 71,173,367
calls / pop         : 233.70
distinct / pop      : 45.94
amplification       : 5.09x        <-- inventory's supposed UPPER envelope was 3.52x
out-of-range calls  : 2.8%
repeat tax          : 77.0%        <-- the read-once ceiling
```

Reads/pop p50=198; **p90 = p99 = max = 511, which is the `POP_HIST` clamp** — the real tail is hidden.
Widen `POP_HIST` before the next census. Distinct/pop p50=30, p90=129, p99=181, max=234.

By accessor (calls/pop): `packedAt` 84.44 (36.1%) · `descriptorOf` 84.37 (36.1%) · `descriptorAt` 48.54
(20.8%) · `flagsAt` 10.39 (4.4%) · `built` 3.26 (1.4%) · `floorGapAt` 2.69 (1.2%).

Path-edit layer: **no edits 81.1% · bbox reject 15.9% · probe miss 1.5% · probe HIT 1.5%.**

### 3.2 THE INVALIDATION — read this before quoting any per-movement share

The autotest config pins `pathing.async=false` and `pathing.syncSearchBudgetNodes=40000` (not the 10k
default).

- **29 of 299 logged searches exhausted the cap at exactly 40,001 nodes.**
- Those 29 account for **1,160,029 of 1,386,657 logged nodes = 83.7% of all search effort.**
- 27 of the 29 fired between 12:50 and 12:53 with the bot in WATER at `~(1160,61,1352)` →
  `(1163,49,1383)`. Medium sample over that window: 4,498 water observations vs 17 air.

So ~84% of the census's pops come from FAILED, budget-exhausted searches in one water crossing. The
census's own docstring says it answers "what does an AVERAGE pop actually read" — on this run the average
pop is a failed-search pop.

**The per-movement shares are recorded for the record but must NOT be used to decide anything:**

```
DiagonalSprintSwim 33.2% (77.66/pop) | Parkour 9.2% | Traverse 8.9% | Fall 7.7% | Descend 6.9%
Ascend 4.6% | Swim 4.2% | Climb 3.1% | Pillar 2.7% | WalkOff 2.4% | Diagonal 2.3%
DiagonalParkour 2.2% | SprintSwim 2.0% | RideBubbleColumn 1.8% | Surface 1.6% | DiagonalAscend 1.6%
DiagonalDescend 1.4% | StartSprintSwim 1.0% | ExitWater 0.8% | EndSprintSwim 0.8% | MineDown 0.7%
prologue 0.9%
```

Fluid family totals 45.4%, parkour family 11.4% — a 4:1 ratio that looks decisive and **is not**, because
it is dominated by the water episode. **A verdict of "swim outranks parkour for the freed bits" was drawn
and then WITHDRAWN on exactly this ground. Do not re-draw it without a clean census.**

The terminal wedge did NOT contribute: last search 13:01:18, log ended 13:26:49, so ~25.5 min / ~30,600
ticks of wedge produced ZERO searches and ZERO pops. Verified against the search timeline, not inferred
from the `polls=0` field.

### 3.3 What DOES survive the invalidation: the prism shape

`popCover%` for the hot cells is structural — every pop reads its own floor, body column and cardinal
neighbours regardless of medium — so the ranking and the cliff should survive a re-census. Magnitudes
will move.

| envelope | cells | covered | saved/pop | ratio |
|---|---|---|---|---|
| cross15@0 | 15 | 59.8% | 139.84 | **9.32** |
| cross20@−1 | 20 | 65.2% | 152.40 | 7.62 |
| cross20@0 | 20 | 60.8% | 142.18 | 7.11 |
| cross25@−1 | 25 | 66.2% | 154.74 | 6.19 |
| 3x3x3@−1 | 27 | 68.3% | 159.67 | 5.91 |
| 3x4x3@−1 | 36 | 80.1% | 187.18 | 5.20 |
| 3x5x3@−1 | 45 | 81.1% | 189.55 | 4.21 |
| 3x6x3@−2 | 54 | 82.3% | 192.33 | 3.56 |
| 5x6x5@−2 | 150 | 87.7% | 204.98 | 1.37 |

Crosses dominate on ratio. **But the per-offset table beats every pre-baked shape.** Exactly 15 offsets
sit at ≥97.9% popCover and form a natural solid:

- `dy=0` — the full 3×3 footprint: F, 4 cardinal floors, **and the 4 diagonal floors** (all 100%)
- `dy=+1` — the 5-cell cross: centre + 4 cardinal feet (all 100%)
- `dy=+2` — centre only (100%)

Those 15 serve **142.6 of 233.70 calls/pop (61%)**, ratio ≈9.5. Beyond them coverage falls off a cliff to
43–67% — notably the diagonal FEET `(±1,+1,±1)` are only 65%, so they do NOT belong in the prism while the
diagonal FLOORS do.

```
(0,0,0) 19.776 @97.9%   (1,1,0) 13.529 @100%   (0,1,0) 13.043 @100%   (-1,1,0) 12.871 @100%
(0,1,1) 12.713 @100%    (0,1,-1) 12.692 @100%  (0,2,0) 11.671 @100%   (1,0,0)  7.989 @100%
(-1,0,0) 7.894 @100%    (0,0,-1) 7.873 @100%   (0,0,1)  7.871 @100%
(1,0,1)/(1,0,-1)/(-1,0,1)/(-1,0,-1) ~3.68 each @100%
```

**F is read 20.19 times per pop** even after `bb4fff6` — that commit removed duplicates WITHIN movements;
across ~10 movements F is still resolved 20×. This is the single strongest argument for the prism.

### 3.4 A belief to drop

The path-edit layer is **not** expensive on real terrain: 81.1% of reads see an empty diff, 15.9% are
bbox-rejected, only 3.0% reach the hash probe, and only 15.4% of pops carry edits at all. The
"2–3× on edit-heavy" figure is a **FLOOD-scenario** property, not a flagship one. A concern that the
single AABB over all path edits degrades on long edit routes is **not supported** by this data.

---

## 4. THE BIGGEST FINDING — the water search pathology

The planner spent **83.7% of its entire search budget on 29 searches that hit the 40k cap and returned
nothing usable**, 27 of them in one water crossing. Shaving cost-per-node on searches that FAIL is
optimising the wrong thing; had those 29 succeeded in ~5k nodes the run would likely have reached the
goal.

Two distinct water sites on this run:
- `~(1160,61,1352)` → `(1163,49,1383)` — the cap-exhaustion episode
- `(1766,20,1944)` — the terminal wedge (§9)

**This is the highest-value open thread in the arc, and it is a correctness question, not a perf one.**

---

## 5. The bit-elimination survey (5 sub-agents, one per movement family)

### 5.1 Taken (in `37df9a5`) — no new read site, flags already resident

| Site | Before | After |
|---|---|---|
| Traverse macro run | 3 reads/step | 1 on clear terrain |
| WalkOff #7 landing body | 2 | 0 |
| Surface bank body | 2 | 0 |
| ExitWater DESTINATION body | 2 | 0 |

**NOT applied to ExitWater's SOURCE column:** that node's floor is submerged, so its feet cell is fluid
and HEADROOM there reads NONE regardless of what sits at `y+2`/`y+3`. Substituting the bit would silently
refuse every water exit.

### 5.2 The decisive negatives

**Parkour prisms and DiagonalParkour corner columns are IRREDUCIBLE with today's bits**, for two
independent reasons either of which alone is fatal:

1. They gate on `arcPassable = passable && !isClimbable`. HEADROOM's `walkClear` has no climbable
   exclusion, so a bit-proven cell could admit a vine into a jump arc — the 2026-07-31 ruling both files
   cite. (`DiagonalParkour:250` already uses the climb-blind fast path for a SINGLE landing cell with an
   explicit "accepted" note, and deliberately never extended it to the prism.)
2. Prisms span `y+1..y+4`; HEADROOM tops out at `y+3`. Even climbable-free, the 4th layer needs a read.

**Climb / Fall / Pillar / MineDown: nothing available.** Climb's vocabulary is
`passableOrClimbable`/`isClimbable`/`hangable`, which no bit encodes. Fall's phase-2 runs past the
nibble's window, and `DEPTH_SAT` says nothing about beyond it. Pillar and MineDown fold edits into the
very column they scan and the raw planes do not layer `PathEdits` — **the self-editing movements are
permanently off-limits to raw-bit substitution.**

**Fluid family: mostly unreachable by existing bits**, because HEADROOM is fluid-EXCLUDING by
construction. Every `water` / `passable-or-fluid` / eye-submersion test is out of its reach. This
supports (does not prove) the standing proposal for a fluid-aware body-clearance field.

### 5.3 Deferred candidates (real, but need measurement)

- **Diagonal's corners** and **DiagonalDescend's corners** — 4 `descriptorAt` → 2 `flagsAt`, but reads two
  cells the movement never otherwise touches and costs **+1 read** on a hazardous/slow corner.
- **Parkour's falling down-scan** — now implemented behind a flag (§6.2), pending JMH.
- **RideBubbleColumn's `launchCorridorCost`** — up to ~108 reads/pop, collapsible via `runUp`, but needs a
  new accessor plus an `editsDisjointFromColumn` guard.
- **RideBubbleColumn Exit-A bank check** — sound, but requires moving `built()` gates onto the fallback
  branch; getting it wrong turns a cleanly-skipped cell into a live off-grid read.

---

## 6. The depth nibble — mechanism, value, consumers

`TraversalGrid` is `short[4096]` (8,192 B) PLUS a parallel `byte[4096]` depth array (4,096 B) =
**12,288 B/section**. Low nibble = `floorGap`, high nibble = `runUp`. `DEPTH_SAT = 14`,
`DEPTH_UNKNOWN = 15`.

Builder recurrence (`NavSectionBuilder`), which inspects **only** `isStandable`:

```java
gap(y) = isStandable(y-1) ? 0 : min(gap(y-1)+1, DEPTH_SAT)
colB[c] = NavBlock.isStandable(d) ? 1 : 0;   // the carry -- ALREADY a free 1-bit "standable below"
```

Measured value (`docs/Optimizations/09_depth_nibbles.md`):

| nibble | consumer | measured |
|---|---|---|
| floorGap | Fall | FLOOD −5.1%, CLIFFS −4.3%, TOWER −3.4%, **SHORT +1.2% (a real, accepted cost)** |
| runUp | cuboid extractor | TOWER −33.7%, UPOVER −35.5%/−30.4%, MULTI −32.3% |

### 6.1 WHERE floorGap's ~4% ACTUALLY COMES FROM (non-obvious)

**It is not a fall optimizer. It is a flat-ground rejector.** Without it, on ordinary ground, per cardinal:
`scanFrom = y-2`; phase-1 reads `packedAt(nx,y-2,nz)` → stone → standable → `landingY = y-2` →
`tryLanding` → the drop-column verify's FIRST iteration (`k = y-1`) hits the neighbour's own floor →
`!bodyPassable && !water` → return. That is ≈3 read-calls per cardinal, two of them edit-layered, ×4
cardinals ≈ **12 read-calls per standing pop**, purely to rediscover "there is a floor there, this is a
Descend". The nibble collapses that to one raw read and `continue`. The branch comment says it:
`if (fg == 0) continue; // standable at y-1: the scan's landing always fails verify`.

The `fg ∈ 1..13` exact-landing case only fires on genuine ledges and STILL pays the full verify walk. That
the measured wins are uniform across FLOOD/CLIFFS/TOWER (−5.1/−4.3/−3.4) rather than spiking on the
fall-heavy scenario is the signature of a per-pop constant, not a per-fall saving.

**`Descend` already computes the same fact** (`Descend.java:68`: `packedAt(nx,y-1,nz)` → `descriptorOf` →
`standable`). `dstStandable` IS `fg == 0`. The search answers it twice per cardinal per pop — which is the
observation that motivated the Lateral proposal in §8.

### 6.2 Consumers — measured and waiting

Actual consumers today: **`Fall.java:329` and `WalkOff.java:120` only** (everything else is the accessor,
the census hook, and the builder's maintenance fixpoint). Both use it primarily as the `fg == 0` reject.

`INVENTORY` §6.4 names two MORE that want it and never got it — **now wired in `33cc9d9`**:

- **Parkour's falling down-scan** — "literally the question the E3 nibble memoizes", "the dominant
  open-air cost", up to 12 reads/direction. Wired as `Parkour.NIBBLE_DOWNSCAN`.
  **Exact reject condition:** the loop can only emit if some cell in `y-1..y-capsDrop` is standable;
  `floorGap` puts the first standable at `y-fg-1`, inside the window iff `fg < capsDrop`. So
  **`fg >= capsDrop` proves the scan dead.** REJECT-ONLY — where a landing exists the intervening cells
  must still be walked, because the loop also verifies `arcPassable` and accrues `descTransit`, neither of
  which a standable-based nibble can answer. In that branch it is a net **+1 read**.
- **Climb's standability guard** — `floorStandable || belowStandable` is exactly `fg <= 1` on
  `floorGapAt(nx, y+1, nz)`. Two reads → one. Wired as `Climb.NIBBLE_GUARD`.

Both carry the same two-part trust gate `Fall` uses: honoured only when maintained (`!= DEPTH_UNKNOWN`)
AND when no path edit intersects the cells; otherwise the edit-aware reads remain authoritative.

**KEY POINT: the measured ~4% was taken with only TWO of FOUR consumers connected.** Measuring the nibble
at half its wiring and then deleting it would be the wrong order — which is why the wiring landed before
any repurposing decision.

### 6.2a The A/B VERDICT (run 2026-09-03) — one win, and it is not where it was aimed

Suite run both ways (`-Pnibble=true,false` and `false,true`) over CLIFFS/TOWER/OPEN/SPIRAL/SHORT/MULTI,
then every non-flat delta re-run as pinned fresh-JVM counterbalanced pairs.

| scenario | suite Δ (paired mean) | pinned Δ, both orders | verdict |
|---|---|---|---|
| **TOWER** | −4.2% | **−3.68%** (−3.32 / −4.04) | **REAL** — sign-stable, position effect −0.36% |
| CLIFFS | −0.4% | — | **position artifact** (see below) |
| OPEN | +0.45% | +3.29 / −0.94 | sign flips → noise |
| SPIRAL | +0.77% | −0.98 / +3.33 | sign flips → noise |
| SHORT | −1.1% | +0.92 / −0.27 | sign flips → noise |
| MULTI | −1.3% | — | inconsistent across arms → noise |

**CLIFFS is the cautionary result and belongs in the bench-order-drift file.** Arm A (`true,false`) read
34.498 vs 37.975 — a clean −9.2% on the very scenario the wiring targeted, error bars nowhere near
touching. Arm B (`false,true`) read 35.027 vs 38.234: the **same +9.2%, inverted**. Whichever arm ran
SECOND cost ~38.1 µs and whichever ran FIRST cost ~34.8 — a **+9.6% position effect** with the nibble
worth −0.4%. A single-order run would have reported a 9% win that does not exist.

**The win is TOWER, not CLIFFS, and the mechanism inverts the design premise.** `capsDrop =
min(FALL_DEPTH=3, maxFallDistance)`, so the reject fires when the first standable is ≥3 below. TOWER is
the open-air pillar cone where ~99% of expansions stand on a partial pillar over deep air, so `fg >=
capsDrop` fires almost every pop and kills the whole falling scan. CLIFFS is terraced — a landing nearly
always exists inside the window — so the reject rarely fires and the extra read is just paid. **The
floorGap nibble is an OPEN-AIR rejector, not a cliff optimizer.**

**Scope limit — this measured ONE of the two wirings.** `Climb.NIBBLE_GUARD` sits past a hard requirement
that `(nx, y+1, nz)` is climbable, and at the time of the run NO scenario placed a ladder, vine or
scaffolding, so it contributed exactly zero. That hole is now closed by the `LATTICE` fixture (§6.2b); the
A/B should be re-run over it before the guard is credited or dropped.

**What this does NOT say.** It measures the two NEW consumers only. The nibble's original consumer is
`Fall` (~4%, `docs/Optimizations/09_depth_nibbles.md`) and the HIGH nibble `runUp` is what cut cuboid
extraction 75–80%. Deleting the depth byte forfeits both. The honest reading is narrow: *Parkour's
down-scan and Climb's guard are not, by themselves, reasons to keep it.*

### 6.2b Coverage fixtures added off the back of this (`9b55485`)

The A/B exposed three families measured at zero. All three now have a scenario:

| scenario | shape | expansions | ~time | why |
|---|---|---|---|---|
| `LATTICE` | hollow tube of solid ladder curtains, 25 up over a void | 767 / 74 steps | 385 µs | the ONLY fixture with a climbable — `Climb` and its nibble guard were unmeasurable before |
| `GAPS` | 9×8 island field at y=24, gaps 1 and 3, serpentine barriers | 337 / 72 steps | 236 µs | first fixture with a gap a jump must CLEAR — Parkour's EMIT path, not just its reject path |
| `QUARRY` | 144×144 plain + 19-deep chasm + 12-high mesa, place-only | 2159 / 51 steps | 4.3 ms | expensive moves forced with a big cheap field adjacent — the surface-area premise (§7/§8) |

Two findings worth keeping from building them:

- **`GAPS` needed the heuristic to be WRONG, not merely detoured.** A plain monotone island field beelines
  at 22 expansions for a 22-step plan. A diagonal wall across the start→goal line only reached 34 — longer
  route, no extra search, because going around a band is still monotone in `h`. Alternating single
  openings (a serpentine, each leg travelling AWAY from the goal in Z) took it to 337.
- **`QUARRY`'s route is not the naive one, and that is the point.** It bridges only 2 chasm cells and
  PARKOURS the gap-3 remainder, then takes 2 place-carrying `Ascend`s + 9 `Pillar`s up the mesa = 13
  places. Parkour competes with Bridge and Ascend with Pillar, which is exactly the cheap-vs-expensive
  adjacency the flood work needs. The sanity assertion is a floor of 10, not a pin on the route shape.

**`MineDown` is still unmeasured anywhere.** The bench never calls `MiningModel.buildTable`, so `ready()`
is false and breaks price at ~0 (why CLIFFS and SHORELINE are walk-only). Baking a table is a GLOBAL and
`forks=0` shares one JVM, so every later scenario would inherit it and the FLOOD/BRIDGE/UPOVER baselines
would move. A mining-cost fixture needs that handled first — per-trial set/restore, or an accepted
re-baseline.

### 6.2c Per-JOB attribution, and the arc's conclusion (2026-09-03)

The nibble was being defended as one number. It is three questions, and they do not cost the same:

| job | branch | question | bits |
|---|---|---|---|
| 1 | `fg == 0` | "is `(nx,y-1,nz)` standable?" | **1** |
| 2 | `0 < fg < 14` | *where* is the first standable (a coordinate) | **4** |
| 3 | `fg == 14` | "no standable within 14 below?" | **1** |

Measured against an all-off baseline, four arms per JVM, order reversed:

| fixture | job 1 | job 2 (**4 bits**) | job 3 |
|---|---|---|---|
| GAPS | +1.30% | +0.67% | **−13.31%** |
| FLOOD | +0.46% | −1.15% | **−2.74%** |
| TOWER | −0.28% | −1.40% | −1.52% |
| CLIFFS | **−3.41%** | +0.66% | +0.94% |
| PLUNGE | −1.34% | −0.68% | **−6.16%** |
| CUSHION | −0.39% | +1.44% | **−4.90%** |

**Job 2 has never won anywhere, and provably cannot do the one thing that would justify it.** The
softness gate is `(depth − safeFall) × m > (maxFall − safeFall)`; job 2 fires only for `fg < 14`, so the
worst case is `(14−3)×1.0 = 11` against a budget of `13`. Eleven is never greater than thirteen, and
`m < 1` only widens it — a hard landing inside the nibble window is ALWAYS accepted. Every lethal reject
sits at `fg ≥ 14`, which is job 3. Job 2 only removes a duplicate `packedAt` pass over cells the transit
verify re-reads anyway.

**Job 3 decays as columns deepen** — −6.16% on PLUNGE's 20-deep drop, −4.90% on CUSHION's 40-deep one. It
skips a fixed 14, so its value falls as a fraction of the column: a one-shot skip is the wrong shape.

CUSHION's job-2 `+1.44%` is NOT recorded as a cost — its branch is unreachable on those columns, so no
mechanism produces it; with ~4% within-arm spread and a `forks=0` shared JVM it reads as code layout.

**Conclusion: the nibble optimises the wrong thing.** The scan should not be made cheaper, it should not
be RUN. That is `DESIGN-longfall.md`, which supersedes the deleted `DESIGN-air-nodes.md`: bound `Fall` at
3 (the provably-zero-damage region), defer every deeper scan behind a `MODE_FALLING` air node at `y-4`
that only pays when POPPED, and emission drops to a fixed 4 reads — at which point there is nothing left
for the nibble to cheapen and all four bits are free.

### 6.2d Coverage fixtures added by this arc

| scenario | commit | shape | expansions | why |
|---|---|---|---|---|
| `LATTICE` | `9b55485` | ladder-curtain tube over a void | 767 | the ONLY fixture with a climbable |
| `GAPS` | `9b55485` | island field, serpentine barriers | 337 | Parkour's EMIT path, not just its reject |
| `QUARRY` | `9b55485` | plain + chasm + mesa, place-only | 2159 | expensive moves beside a cheap field |
| `PLUNGE` | `4393808` | 1-wide ridge, 20-deep HARD drop, mortal | 230 | the refused deep fall (phase 2 + gate) |
| `CUSHION` | `0dceb0b` | same ridge, 40-deep drop onto HAY | 230 | the ACCEPTED deep fall (+ verify walk) |

Two fixture-design findings worth keeping: **GAPS needed the heuristic to be WRONG, not merely
detoured** (a plain field beelines at 22 expansions; a diagonal wall across the start→goal line only
reached 34, because going around a band is still monotone in `h`; alternating single openings took it to
337). And **QUARRY's route is not the naive one** — it bridges 2 chasm cells then PARKOURS the gap-3
remainder, then takes 2 place-carrying `Ascend`s + 9 `Pillar`s, so cheap and expensive moves genuinely
compete.

### 6.2e Defects found while measuring (none fixed)

- **`isGoal` is mode-blind** (`BlockPathfinder:1170`) — coordinates only. Harmless today; a blocker for
  any air-node design, and fixed as part of `DESIGN-longfall.md` stage 1.
- **Pre-existing slime landings are emitted uncapped, and the arrival test is vertical-blind.**
  `settled()` is satisfied by `grounded()`, true on the touch tick; `Movement.deliverable` projects only
  `velX`/`velZ`. So the bounce advances the cursor and the successor's lateral entry envelope is violated.
  `ClutchModel.PREFERENCE` excludes slime for exactly this bounce, while `Fall` accepts the same block as
  a natural landing at any depth — the two should agree. Owner-spotted; needs an in-game repro before it
  is called a wedge.
- **`IMMUNE_FALL = 4096`** claims to be "sized to the tallest world column"; the world is 384 tall, and
  `SOFT_SCAN_LIMIT = 384` in the same file uses the right number for the same purpose.
- **`DEFAULT_MAX_FALL = 16` is policy, not a nibble artifact** — its Javadoc is explicit that it is a
  full-health safety margin (damage ≈ depth−3 ⇒ ~13 at 16). Vanilla lethality is 23 (22 survives), across
  the 1.21.5 `ceil`→`floor` flip. Raising it is a live policy question that would widen every scan.

### 6.3 narrowTop and the nibble

`STANDABLE` excludes `NARROW_TOP` (`if (solid && noFluid && !isNarrowTop(d) && ...)`), and the source
records the consequence: *"a bamboo/dripstone column no longer terminates that downward scan and a Fall
over one predicts a longer drop than it takes — conservative (over-estimates damage), and accepted."* So a
tall bamboo column reads as an AIR column to the nibble. The same comment stresses the bit is *"A
SUBTRACTION ONLY — it does NOT make the cell passable"*, so such cells remain walls for transit; only the
floor-search axis is fooled.

---

## 7. The bit budget

### 7.1 The six flag bits (all spent)

`RISKS_GRAVITY` (0) · `CLEARABLE_HAZARD` (1) · `HEADROOM` (2–3, a 2-bit level) · `HAS_FLUID_NEIGHBOR` (4) ·
`SLOW_TRANSIT` (5).

Option **(A) is effectively closed**: the one dead bit (`PLACEABLE_NEIGHBOR`, scored "zero — nothing read
it") was already retired 2026-08-17 and its slot taken by `HAS_FLUID_NEIGHBOR`. Of the rest,
HEADROOM/CLEARABLE_HAZARD/SLOW_TRANSIT all grade "earning its keep"; `RISKS_GRAVITY` is weakest (a policy
gate that avoids no reads of its own) but was already moved to the fold site, which deleted the per-cell
macro pre-checks it used to cost.

### 7.2 Option (B), widening — the premise is better than folklore

`INVENTORY` §9 corrects it: `short[4096]` + `byte[4096]` = 12,288 B → `int[4096]` + `byte[4096]` =
20,480 B. That is **+67%, not +100%** — the depth array does not widen. The real cost is line density on
`CuboidExtractor.rectUniform`'s bulk scan (32 cells/line → 16), but the depth-nibble work moved 75–80% of
extraction off the `short[]`, so the historical anti-widening argument is materially weaker than when it
was made.

### 7.3 Option (C), NEW this session — repurpose a depth nibble

The nibbles are in the PARALLEL byte array, so freeing one does **not** relieve the flag-bit shortage
(different word) — but it is a home for per-cell facts that costs nothing to widen because it isn't
widening.

Owner's refinement: if the Lateral merge (§8) subsumes the `fg == 0` reject, the whole floorGap nibble
could be freed. A cheaper variant also exists: **split 1 + 3** — keep one `STANDABLE_BELOW` bit (which the
builder already computes as `colB`, so it is free to maintain) to preserve the flat-ground reject where the
measured 4% actually lives, and free 3 bits.

**⚠️ Countervailing and unresolved:** §6.2 shows Parkour and Climb want floorGap too. If their A/B is
positive, the nibble gains two consumers right as we were freeing it, and repurposing becomes wrong.
**Settle the JMH before deciding.**

### 7.4 Candidate bits (owner-designed)

- **`CAN_JUMP_OVER` / `UNINTERRUPTED_MOVEMENT`** — owner's predicate: `passable && !climbable &&
  !transit_heavy`. As a per-cell DERIVED descriptor bit it is free (pure function of packed fields, zero
  extra navtypes, the existing `withDerived` pattern) but saves NO reads — Parkour still loads each
  descriptor. **The read-saving form is a COLUMN fact anchored at the floor cell**: "cells `y+1..y+4` are
  all uninterrupted", collapsing a prism column from 4 reads to 1. Owner's framing: parkour then reads a
  1×1×4 bottom row instead of a 1×3×4 envelope.
  **One bit suffices** if `UNINTERRUPTED` also excludes slow and damaging — then a set bit answers BOTH the
  four `arcPassable` gates AND the four `cellTransitCost` calls (an all-clear column prices at zero).
  Clear → fall back to today's per-cell walk. Maintenance is a 4-row column fact, so `patchCell`'s fixpoint
  must maintain it 4 deep — cheaper than the nibble's 14, but new work `PatchStormBenchmark` should price.
  **Bonus: fixes the cobweb bug (§10) by construction rather than as a special case.**
- **`WET_2DEEP` / fluid-aware body clearance** — `INVENTORY` §6.3's actual proposal is "a body-clear
  INCLUDING fluid" variant, i.e. HEADROOM's shape with a fluid-admitting predicate: **2 bits**, four
  levels. Possibly **1 bit** if the dominant swim question is just "is this column ≥2 wet cells" (the
  prone-fit / dominance test). Which it is, is a census question.

With `CAN_JUMP_OVER` at 1 bit, **a freed 4-bit nibble fits both candidates comfortably.**

---

## 8. The Lateral / move-finder refactor (owner proposal, UNDECIDED)

> **SUPERSEDED 2026-09-04 by `internal_docs/DESIGN-move-finders.md`.** That document keeps this section's
> intent and refutes its central premise. Two things to carry over before reading the sketch below:
>
> 1. **"Traverse / Descend / Fall are mutually exclusive on a given cardinal" is FALSE.** `Descend` fires
>    on FLAT ground (`Descend.java:118-123` folds a break of the neighbour floor and steps into the hole)
>    and `Ascend` fires on flat ground too (`Ascend.java:216`, the build-a-step place arm). An if/else
>    waterfall keyed on "found a same-level floor" would delete every dig-down-and-step-in and
>    staircase-up-in-open-air edge the planner has. **A finder is a READ-SHARING pattern, not a
>    control-flow one:** read once, then run every applicable arm.
> 2. **This section understates the prize and misplaces it.** The 15-cell prism of §3.3 is not a separate
>    idea from the finder split — the `dy=+1` cross IS `Ascend`'s destination floor, `Traverse`'s
>    step-assist target, `Climb`'s grab target and `Diagonal`'s corner clearance, all at once (64.8
>    calls/pop over four cells). Prism first; finders second.
>
> Also corrected there: **`DiagonalParkour` is NOT gated on `Parkour` failing** (no coupling of any kind
> exists) — the recollection maps onto `WalkOff.eligibleTakeoff`, which re-derives Parkour's three
> prologue refusals independently.


Traverse / Descend / Fall are mutually exclusive on a given cardinal: if `(nx,y,nz)` standable → Traverse;
else if `(nx,y-1,nz)` standable → Descend; else → Fall. One "Lateral" finder could read the neighbour
column ONCE and emit whichever applies — and Descend is arguably the degenerate 1-block Fall. Same logic
for diagonals. Owner: step-assist folds in fine, and bridge-vs-fall is solved by emitting **two** nodes
(Traverse-with-bridge + Descend-or-Fall).

**Owner's architectural framing (endorsed):** we are currently using an index into the `TIER1` array as a
cheap enum. The proper fix separates **moves** (what `TIER1` returns) from **move FINDERS** (rules that
scan blocks to decide which moves are possible). One `Lateral` finder emits Ascend/Traverse/Descend/Fall.

**The concrete seam:** the dispatch loop sets `relaxer.move = mi` BEFORE calling `candidates()`, so move
identity is the registry index of the emitting class, and `reconstruct` maps it back via
`MovementRegistry.TIER1.get(...)` to pick which `plan()` the follower runs. `CandidateSink.accept` would
need a move-id parameter (an overload; existing callers keep the ambient `relaxer.move`). Multiple
emissions per direction are already normal — Swim emits six rungs.

**Owner ruling on emission order:** not a concern — most moves have different costs, ties resolve on
`h()`, and the worst case is choosing a different equal-cost optimal path.
**Consequence to remember (measurement, not correctness):** the JMH protocol compares expansion counts
against a baseline and assumes fixed search shape. Reordering emissions moves expansion counts for reasons
unrelated to speed, so this refactor **cannot be A/B'd against the current baseline** — it needs a fresh
one, with the course suite carrying the correctness burden.

**What the merge does NOT subsume:** Parkour's down-scan and Climb's guard (§6.2) are untouched by it and
would still want the nibble.

---

## 9. Open decisions

1. **Re-census.** The current one cannot decide bit priority (§3.2). Preferred fix: make `ReadCensus`
   **segmentable** — a periodic dump (every N pops, or on a wall-clock tick) so travelling pops can be
   separated from cap-exhausted-search pops in ONE run. Also widen `POP_HIST` past 511.
2. ~~**JMH A/B on the nibble wiring**~~ — **DONE 2026-09-03, §6.2a.** TOWER −3.68% confirmed pinned;
   everything else noise; CLIFFS's apparent −9.2% was a run-order artifact. Outstanding tail: re-run over
   the new `LATTICE` fixture, which is the first scenario `Climb.NIBBLE_GUARD` can register in at all.
3. ~~**3a — repurpose the nibble?**~~ — **SUPERSEDED 2026-09-03 by `DESIGN-longfall.md`.** The question
   stopped being "how few bits can answer this" once the answer became "do not run the scan". Bounding
   `Fall` at 3 makes emission a fixed 4 reads, at which point the nibble has nothing to cheapen and all
   FOUR bits are free — more than the three the repurposing needed. Note only the LOW nibble goes;
   `runUp` (75–80% of the cuboid-extraction cut) is not in question and stays.
4. **3b — the Lateral / move-finder refactor?** Still blocked on 1. Note the standing argument that any
   census taken before it reflects movements as CURRENTLY factored, so per-movement read shares are
   provisional either way.
5. **The cobweb ruling** (§10) — independent of all the above.
6. **The water pathology** (§4) — arguably ahead of everything else here.

---

## 10. Side finding: TRANSIT_HEAVY is admitted into jump arcs (probable bug)

`arcPassable(d) = passable(d) && !NavBlock.isClimbable(d)` — **no heavy-transit term**, and
`TRANSIT_HEAVY` appears NOWHERE in the arc path. Its only consumer is `noJumpFromBody`, which gates the
TAKEOFF body cells `(x,y+1,z)`/`(x,y+2,z)` and nothing else. Cobweb is `TRANSIT_HEAVY`
(`NavBlock.java:824`) and is passable by construction (`noJumpFromBody` tests it as a cell the bot's BODY
occupies). So `verifyPrisms` admits a cobweb into a jump prism and `cellTransitCost` merely SURCHARGES it.

Wrong model: a through-slow multiplier on a WALKING move is a time cost; mid-arc it is an arrest. Vanilla
scales the whole move vector including Y (`Entity.move`: `vec3 = vec3.multiply(stuckSpeedMultiplier)`) —
the same physics `noJumpFromBody` cites to refuse a cobweb takeoff, and a stronger arrest than the
climbable case `arcPassable`'s own Javadoc already excludes.

**Pinned by `b4055df`:** `ParkourCourse.arcPostCard("cobwebarc.flat3", 4, 2, COBWEB)` — a new ARC POST
mechanism (a 3-high column in a MID-GAP cell crossing the flight path, unlike the existing `gapFloor`
which sits under it). Layout `S.C.S` with a 3-cell gap, PRECISION template so a short jump genuinely
falls. Marked `expectRefusal`, EXPECTED RED, **not yet executed in-game**.

**⚠️ If the ruling is "break the cobweb" rather than "refuse the jump", the card must be re-marked** —
under `expectRefusal` a successful break-and-arrive scores FAIL. Owner has said an edit-to-air is
legitimate; note Parkour folds NO edits today, so that would be a first.

**TRANSIT_LIGHT (sweet berry, powder snow) is a different case** and should probably stay allowed — a real
slowdown, not an arrest — and the envelope already has an `occBucket` dimension for it via
`bodyTransitLight`.

---

## 11. Tooling reference (all verified working this session)

**Census.** `ReadCensus.ENABLED` is `static final` from `orebit.readcensus`, read at class-init so the JIT
erases every hook when off — it can only be armed at LAUNCH, never by a command. The DUMP is automatic at
`SERVER_STOPPING` (`OrebitCommon`), which is what makes the headless autotest a usable census scenario.

```
powershell scripts/run-autotest.ps1 \
  -MasterWorld ../orebit-autotest-world/scripts/autotest-world-master/world \
  -Goal 1999,-18,1995 -BudgetTicks 60000 -BotDebug -Census
```
Output: `run/autotest/orebit-read-census.txt`. **COUNTS ONLY — never quote ns/node from a census run.**

**⚠️ OPERATIONAL TRAP (learned the hard way 2026-09-03).** The dump only happens on a GRACEFUL stop. On
Windows the server JVM **cannot be terminated politely** — `taskkill /PID` returns *"This process can only
be terminated forcefully"* — and `/F`, like PowerShell's `Stop-Process` (which calls `TerminateProcess`),
skips JVM shutdown hooks and **silently discards the census**. If a census run wedges, LET IT RUN OUT ITS
TICK BUDGET; the harness then stops the server cleanly and the dump lands. Measure the live tick rate off a
per-tick log line to estimate the wait (this run: 20.2 ticks/sec while wedged, i.e. full speed, because a
wedged bot issues no searches).

**JMH A/B for the nibble** (order-counterbalanced per the bench-order-drift rule — JMH runs param values in
the order given, sequentially inside one `forks=0` JVM):
```
./gradlew "Set active project to 1.21.11"
./gradlew :1.21.11:jmh -Pbench=PathfinderBenchmark -Pscenario=CLIFFS -Pnibble=true,false
./gradlew :1.21.11:jmh -Pbench=PathfinderBenchmark -Pscenario=CLIFFS -Pnibble=false,true
```
Scenarios that exercise the down-scan: CLIFFS, TOWER, OPEN, SPIRAL — plus the mandatory SHORT/MULTI
guards. `Parkour.NIBBLE_DOWNSCAN` and `Climb.NIBBLE_GUARD` are separate flags on purpose (different risk
profiles); the `nibblePrefilter` @Param drives both together, and a 4-way split is a follow-up pinned run.

---

## 12. Verified-facts appendix (all read from source this session)

- `NavFlags.walkClear(d) = isPassable(d) && fluid(d)==0 && !isPortal(d)` — **byte-identical to
  `MovementContext.passable(long)`**. This is what makes HEADROOM a sound substitute for a `passable` pair,
  and what makes it useless in fluid.
- `headroomProves(flags,x,y,z,need)` = `!pathEdits.placesIntersectColumn(x, y+1, y+need, z) &&
  headroom(flags) >= need && (y & 15) + need <= 15`. PLACE edits gated (owner-ratified place-box gate,
  pinned by `SelfEditCoherenceTest`); BREAK edits fail-safe (a broken cell read solid pre-edit, so the
  proof refuses and the edit-aware fallback runs); near-section-top refused positionally.
- `CLEARABLE_HAZARD` / `SLOW_TRANSIT` at floor `(x,y,z)` cover exactly `y+1` and `y+2` — the same pair
  `bodyTransitCost` prices.
- `built(x,y,z)` ⟺ `packedAt(x,y,z) != UNBUILT` (both are `sectionAt(x,y,z) != null`).
- **`MovementContext.descriptorOf` DOES probe the path-edit diff** (`pathEdits.kindAt`) on every call,
  exactly as `descriptorAt` does. `INVENTORY` §1 claimed it was free bit-math; corrected in `88a7118`.
  Only `packedAt` / `flagsAt` / `floorGapAt` are raw.
- `descriptorAt` falls back to a LIVE block read outside the built area; `flagsAt` returns 0 and `packedAt`
  returns `UNBUILT`. Changing which a path uses is a BEHAVIOUR change on unbuilt cells, not a read saving.
  (This is why `RideBubbleColumn`'s ride scan stayed on `descriptorAt`.)
- `PathEdits.kindAt(int,int,int)` = `size==0` test → 6-compare bbox → hash + linear probe.
- `EditScratch.reset()` clears exactly seven fields (`breakCount`, `placeCount`, `doorCount`,
  `clutchKind`, `clutchCell`, `extraCost`, `valid`) and every buffer behind them is append-only with no
  dedupe — which is what makes `mark()`/`rewind()` exact.
- `MovementRegistry.TIER1` holds **21** movements. `INVENTORY` is written against 18 and has NO §3 section
  for `ExitWater`, `DiagonalAscend`, `DiagonalDescend`.
- Node key: `x:26 | z:26 | (y+512):10 | mode:2` = 64 bits. Mode values **0 and 1 used, 2 and 3 FREE.**
- `Traverse.FLAT_COST = 4.633`; `Fall.BASE_COST = FLAT_COST`; `Fall.PER_BLOCK = 2.5`;
  `Fall.SOFT_SCAN_LIMIT = 384`; `Fall.HANG_MAX_DROP = 7`.
- Parkour prisms span `y+1..y+4` — the **apex head row**, NOT descent (owner ruling 2026-08-17): sprint
  apex feet-rise `+1.2522`, bot 1.8 tall ⇒ head top ≈ `y+4.05`. All four layers are at or above takeoff,
  for every tier including falling ones.
- `ParkourEnvelope` has distinct `FLAT`/`RISE`/`FALL1`/`FALL2`/`FALL3`/`DIAG` rows, and
  `MAX_CLEARED_AIR = 3.0` is documented "+drop for a fall" — so **falling reach GROWS with drop depth**
  (more airtime; horizontal drag `QH = 0.91`). A "same reach regardless of descent" simplification is
  conservative, loses routes, and would not remove the down-scan anyway (the landing still has to be
  located to emit a node).
- Autotest config pins `pathing.async=false` and `pathing.syncSearchBudgetNodes=40000`.

## 13. 2026-09-04 — the edit overlay, deferred diff index, free wins: SHIPPED

Core commit `perf(pathfinder): edit overlay + deferred diff index + nine read-once conversions`. Full design,
mechanism and the four-arm table: `DESIGN-edit-overlay.md` (§3 mechanism, §5.4 results, §6 free wins).
Each pop writes its `PathEdits` diff into per-search overlay copies of the touched section arrays
(`NavGridView.overlayWrite`), so movement reads are raw array reads with no per-read `kindAt` probe;
`PathEdits` indexes lazily; nine intra-movement read-once conversions ride along. Expansions byte-identical
in every arm; JUnit 1187/0/0.

D (everything) vs the pre-arc baseline, µs/op means, one arm per JVM, 2 runs each:

| FLOOD | TOWER | BRIDGE | SPIRAL | QUARRY | CLIFFS | OPEN | SHORT | MULTI |
|---|---|---|---|---|---|---|---|---|
| −17.9% | −7.4% | −16.5% | −30.6% | −34.6% | −14.5% | −12.7% | −14.5% | −15.9% |

Decomposed: the branch-free read path alone −7…−10% on plain terrain (two dependent loads instead of four);
overlay + deferred index −8% FLOOD / −16% SPIRAL / −24% QUARRY with no plain-terrain regression; free wins
−2…−5% everywhere.

Two measurement rules this arc established (both now in CLAUDE.md's JMH paragraph):

1. **JFR needs `-XX:+DebugNonSafepoints`** — without it, self time is booked to the wrong inlined method
   (the §2.2 misattribution in `DESIGN-edit-overlay.md`). `-Pprof` now sets it.
2. **A/B arms run ONE PER JVM.** Flipping a flag inside one `forks=0` JVM pollutes the JIT profile and
   produced a +10…+40% second-arm penalty that looked exactly like a regression. Bench arms are
   `-Poverlay=true|false` / `-Plazy=true|false`, one value per invocation, alternated (A B C C B A).

- **2026-09-04 (later the same day) — per-pop self-column facts SHIPPED.** `MovementContext.resolveNode`
  resolves the popped node's own floor/feet/head once per pop into resident fields
  (`nodeFloorPacked/Desc/Flags`, `nodeFeetPacked/Desc`, `nodeHeadPacked/Desc`); 17 movements read them via
  zero-read overloads instead of re-resolving (46 → ~10 resolves for the node's own three cells on the flat
  standing pop). The node-invariant core of `DESIGN-move-finders.md` §4.2/§4.4 (its §9 has the detail); the
  cardinal ring is NOT done. Expansions byte-identical on all 12 scenarios; JUnit 1187/0/0. µs/op, one arm
  per JVM, 2 runs each, vs the edit-overlay HEAD `af1725f`:

  | scenario | HEAD | + node core | Δ (this stage) | morning baseline | cumulative vs morning |
  |---|---|---|---|---|---|
  | FLOOD | 17473 | 16773 | −4.0% | 21028.8 | −20.2% |
  | TOWER | 63.7 | 62.6 | −1.7% | 68.8 | −9.0% |
  | BRIDGE | 44.6 | 41.8 | −6.2% | 52.6 | −20.5% |
  | SPIRAL | 221.9 | 204.0 | −8.1% | 315.3 | −35.3% |
  | QUARRY | 3059.9 | 2986.6 | −2.4% | 4670.5 | −36.1% |
  | CLIFFS | 36.3 | 32.8 | −9.4% | 41.4 | −20.8% |
  | OPEN | 29.5 | 27.2 | −7.6% | 33.8 | −19.5% |
  | SHORT | 18.6 | 17.3 | −7.0% | 21.3 | −18.8% |
  | MULTI | 317.3 | 289.7 | −8.7% | 347.7 | −16.7% |

  Cumulative = new ÷ morning-baseline − 1, e.g. FLOOD 16773 / 21028.8 = 0.798 → −20.2%. The two stages
  compound (1 − 0.179)(1 − 0.040) = 0.788 on FLOOD, within run noise of the directly measured 0.798.

- **2026-09-04 (later still) — the cardinal ring SHIPPED; the 15-cell prism is COMPLETE.** The remaining
  12 prism cells (4 cardinal floors, 4 cardinal feet, 4 diagonal floors) are resolved once per pop in
  `MovementContext.resolveNode` into plain int fields `ringFloor0..3` / `ringFeet0..3` / `ringDiag0..3`
  behind 4-way switch accessors (no array, no per-read branch), consumed by Traverse / Ascend / Fall / Swim /
  Climb / Parkour / Diagonal / DiagonalDescend / DiagonalParkour / RideBubbleColumn / ExitWater / SprintSwim
  / Surface / WalkOff (~44 resolves/flat pop), plus Diagonal's and DiagonalDescend's corner clearance proven
  from the cardinal floor's flags word via the new `bodyProvesClearAndFree` (16 more reads/pop; exact, because
  `walkClear` IS `passable` on those two cells and the `SLOW_TRANSIT`/`CLEARABLE_HAZARD` bits are supersets
  of `cellTransitCost`'s terms). Per flat pop 176 → ~60 resolves; what remains outside the prism is
  `EditScratch` fold reads (~12/pop) and `floorGapAt` (~8/pop). `DESIGN-move-finders.md` §9.2. Expansions
  byte-identical on all 12 scenarios; JUnit 1187/0/0. µs/op, one arm per JVM, 2 runs each, vs the node-core
  HEAD `3433d4a` (SPIRAL's +1.1% is within its run spread):

  | scenario | HEAD `3433d4a` | + ring | Δ (this stage) | morning baseline | cumulative vs morning |
  |---|---|---|---|---|---|
  | FLOOD | 16740.9 | 16545.7 | −1.2% | 21028.8 | −21.3% |
  | TOWER | 62.3 | 61.9 | −0.6% | 68.8 | −10.0% |
  | BRIDGE | 42.9 | 39.6 | −7.8% | 52.6 | −24.7% |
  | SPIRAL | 202.5 | 204.7 | +1.1% | 315.3 | −35.1% |
  | QUARRY | 3017.7 | 2941.4 | −2.5% | 4670.5 | −37.0% |
  | CLIFFS | 34.1 | 29.6 | −13.1% | 41.4 | −28.5% |
  | OPEN | 30.3 | 24.9 | −17.8% | 33.8 | −26.3% |
  | SHORT | 19.2 | 15.6 | −18.7% | 21.3 | −26.8% |
  | MULTI | 294.6 | 281.2 | −4.6% | 347.7 | −19.1% |

  Cumulative = ring ÷ morning-baseline − 1, e.g. FLOOD 16545.7 / 21028.8 = 0.787 → −21.3%. Plain terrain
  is where the ring pays: CLIFFS / OPEN / SHORT are each a quarter or more below the morning baseline.

- **2026-09-04 (evening) — the can-improve probe SHIPPED.** `CandidateSink.canImprove(x,y,z[,mode],minCost)`
  (default `true`) lets a movement that knows its destination and a provable lower-bound cost skip its
  expensive tail (edit folds, prism verification) when the destination row already holds a g that
  `currentG + minCost` cannot beat — exact by construction (a strict `<` mirrors relax's `>=` reject; an
  absent row answers `true`, so no row creation changes; `TRACE ⇒ true`). `Nodes.find` is the probe-only
  lookup, `Relaxer.canImprove` implements it, `BlockPathfinder.CAN_IMPROVE_PROBE` is the A/B arm, and
  `RELAX_CENSUS` (`-Dorebit.relaxcensus`, bench `-Prelaxcensus`, `static final`) counts new/improved/worse
  per movement. Probes in MineDown (micro), Descend (fold path), Pillar (micro), Ascend (build arm),
  Diagonal, DiagonalParkour (before `verifyArc`) and Traverse (two-dest column rule on the fold path + the
  bridge arm); Fall declined (its landing cell moves after any probe point), Parkour declined (needs the
  offset-tier conjunct). Census: FLOOD 76% of emitted candidates are `worse`, 84% of those detectable at
  the loose base bound (QUARRY 83%/88%, SPIRAL 48%/78%). `DESIGN-can-improve-probe.md`. Expansions
  byte-identical on all 12 scenarios; JUnit 1187/0/0. µs/op, one arm per JVM, 2 runs each, vs the ring HEAD
  `48fd0df` (SPIRAL / CLIFFS inside their run spread):

  | scenario | HEAD `48fd0df` | + probe | Δ (this stage) | morning baseline | cumulative vs morning |
  |---|---|---|---|---|---|
  | FLOOD | 16846.5 | 15615.7 | −7.3% | 21028.8 | −25.7% |
  | TOWER | 63.7 | 60.4 | −5.2% | 68.8 | −12.2% |
  | BRIDGE | 40.5 | 38.8 | −4.3% | 52.6 | −26.2% |
  | SPIRAL | 200.9 | 203.5 | +1.3% | 315.3 | −35.5% |
  | QUARRY | 2853.5 | 2729.3 | −4.4% | 4670.5 | −41.6% |
  | CLIFFS | 29.7 | 30.1 | +1.5% | 41.4 | −27.2% |
  | OPEN | 24.7 | 24.5 | −1.1% | 33.8 | −27.6% |
  | SHORT | 16.1 | 15.4 | −4.5% | 21.3 | −27.6% |
  | MULTI | 287.5 | 267.6 | −6.9% | 347.7 | −23.0% |

  Cumulative = probe ÷ morning-baseline − 1, e.g. FLOOD 15615.7 / 21028.8 = 0.743 → −25.7%. The edit-heavy
  shapes are now a quarter (FLOOD) to two-fifths (QUARRY) below the morning baseline.

- **2026-09-04 (night) — dispatch de-megamorphization SHIPPED.** Four mechanical changes, all
  byte-identical (11/11 shape scenarios match expansion-for-expansion; JUnit 1189/0/0 — 1187 + 2 new):
  (1) the 21-way `Movement.candidates` interface-dispatch loop is UNROLLED into 21 direct calls on
  concrete-typed final singletons in exact `TIER1` order — the mechanism of
  `docs/Optimizations/01_block_reading.md` §4, one statically-bound site per receiver class, pinned by
  `MovementRegistry.TIER1_UNROLLED` + `UnrolledDispatchOrderTest`; (2) `Relaxer` is now the ONLY
  `CandidateSink` implementor in `src/main` — `RootSink` and the `explainFailure` lambda are replaced by
  `Relaxer.drivePassive` + a private `PassiveListener`, so every `out.accept` site inside the movements is
  monomorphic in production too (the root diagnostic ran on every in-game search and had made them bimorphic;
  one failure dump made them megamorphic for the rest of the JVM's life — log text unchanged); (3) `h` is
  stored per row (`Nodes.h[]`) instead of recomputed per pop; (4) the heap keys are packed `(f,g)` longs —
  one `long` compare instead of a float pair, with a written −0.0/NaN proof and a 20M-pair randomized check.
  µs/op, one arm per JVM, 2 runs each, vs the probe HEAD `badba96` (mc-1.21's merge of core `418f904`):

  | scenario | HEAD `badba96` | + dispatch | Δ (this stage) | morning baseline | cumulative vs morning |
  |---|---|---|---|---|---|
  | FLOOD | 15660.2 | 14961.3 | −4.5% | 21028.8 | −28.9% |
  | TOWER | 60.8 | 58.4 | −4.0% | 68.8 | −15.1% |
  | BRIDGE | 38.0 | 35.2 | −7.3% | 52.6 | −33.1% |
  | SPIRAL | 205.5 | 191.0 | −7.1% | 315.3 | −39.4% |
  | QUARRY | 2698.4 | 2629.2 | −2.6% | 4670.5 | −43.7% |
  | CLIFFS | 30.1 | 28.4 | −5.6% | 41.4 | −31.4% |
  | OPEN | 24.0 | 23.4 | −2.4% | 33.8 | −30.8% |
  | SHORT | 14.9 | 14.4 | −3.4% | 21.3 | −32.4% |
  | MULTI | 269.4 | 265.9 | −1.3% | 347.7 | −23.5% |

  Cumulative = dispatch ÷ morning-baseline − 1, e.g. FLOOD 14961.3 / 21028.8 = 0.711 → −28.9%. Every
  scenario except MULTI and TOWER is now ≥ 29% below the morning baseline; QUARRY is at 56% of it.

- **2026-09-04 — in-game flagship per-search timing, post-arc (measured at core `418f904`, i.e. AFTER the
  can-improve probe and BEFORE the dispatch commit above).** One long-flagship run (`-Goal 1999,-18,1995`,
  `-BudgetTicks 60000 -BotDebug`, `pathing.async=false` per the autotest pins), parsed from the `path TIMING`
  lines of `run/autotest/logs/latest.log`. **Non-determinism caveat (CLAUDE.md):** the long flagship is
  NEVER deterministic — route, distance and search count differ every run — so these are per-node cost
  distributions from ONE run, not a paired comparison and not a verdict on the route. Verdict of the run
  itself: `result=FAIL reason=tick budget exhausted ticks=60000`, `alive=true`, `navGaveUp=false`,
  `navstat_outcome=in-progress`, 33 blocks XZ short of the goal, `navstat_searches=283`,
  `navstat_expansionsTotal=402613`, `navstat_capHit=3`, `navstat_partial=3`, `navstat_routeEfficiency=1.44`.
  Post-arc: 285 timed searches (9 with ≥10k expansions, 276 carrying edits), 404,439 expansions, 917.1 ms of
  total search wall-clock. The "pre-arc reference" is `run3-longsync-console.log` (2026-08-19) — a DIFFERENT
  corridor (`(60,179,253)→(200,133,337)`, 27 searches), so it is a loose reference only. Per-search ns/node
  is total-time ÷ expansions, so tiny searches (setup-dominated) inflate the top of the distribution; the
  ≥1k / ≥10k rows are the per-node cost that matters at scale.

  | set | n | min | median | p90 | max | mean |
  |---|---|---|---|---|---|---|
  | post-arc, all searches | 285 | 806 | 5846 | 17862 | 125900 | 8660 |
  | post-arc, ≥1,000 expansions | 48 | 806 | 2443 | 2899 | 23064 | 2729 |
  | post-arc, ≥10,000 expansions | 9 | 971 | 1582 | 3012 | 3141 | 2047 |
  | pre-arc ref, all searches | 27 | 2976 | 6320 | 16791 | 50977 | 10911 |
  | pre-arc ref, ≥1,000 expansions | 8 | 2976 | 4321 | 16919 | 36412 | 8570 |
  | pre-arc ref, ≥10,000 expansions | 3 | 2976 | 3171 | 3941 | 4133 | 3427 |

  By expansion bucket (post-arc):

  | bucket | n | median µs | median ns/node | max µs |
  |---|---|---|---|---|
  | 0–100 | 139 | 323 | 9921 | 1134 |
  | 100–1000 | 98 | 992 | 3161 | 3639 |
  | 1000–10000 | 39 | 5082 | 2445 | 65757 |
  | 10000–40000 | 6 | 47847 | 2836 | 56411 |
  | 40000–∞ | 3 | 57016 | 1425 | 63274 |

  Searches with ≥ 10,000 expansions (post-arc):

  | # | expansions | total µs | ns/node | edits | result | from → to |
  |---|---|---|---|---|---|---|
  | 1 | 40001 | 57015.5 | 1425 | +edits | PARTIAL-29wp | (356, 47, 410) → (359, 31, 423) |
  | 2 | 24002 | 30598.2 | 1275 | +edits | FOUND-53wp | (434, 67, 608) → (464, 65, 631) |
  | 3 | 26611 | 25841.5 | 971 | +edits | FOUND-49wp | (434, 67, 611) → (464, 65, 631) |
  | 4 | 40001 | 63274.3 | 1582 | +edits | PARTIAL-17wp | (928, 54, 1094) → (936, 72, 1096) |
  | 5 | 40001 | 55051.0 | 1376 | +edits | PARTIAL-17wp | (928, 54, 1094) → (936, 72, 1096) |
  | 6 | 17959 | 56411.3 | 3141 | +edits | FOUND-42wp | (1904, 9, 1999) → (1946, -5, 1999) |
  | 7 | 18188 | 52084.3 | 2864 | +edits | FOUND-38wp | (1908, 6, 1997) → (1946, -5, 1999) |
  | 8 | 17628 | 52530.4 | 2980 | +edits | FOUND-35wp | (1911, 3, 1994) → (1946, -5, 1999) |
  | 9 | 15524 | 43609.3 | 2809 | +edits | FOUND-31wp | (1915, 0, 1993) → (1946, -5, 1999) |

  Reading: the three 40k-node cap-hit floods ran 1275–1582 ns/node (55–63 ms each) against the owner's
  pre-arc ~100–150 ms recollection for the same class of search; the ≥1k-expansion population (48 searches)
  sits at median 2443 / p90 2899 ns/node. 39% of all searches are <100 expansions (setup-dominated, ~10 µs
  per node as logged). 5 further `FOUND-0wp` lines (start already at goal, 110–305 µs of setup, logged as
  `- ns/node`) were excluded as having no per-node cost.

- **2026-09-04 evening — Lateral head sharing: REFUTED** (DESIGN-move-finders.md §10). Built exactly to
  design, byte-identical, and +5.2…+5.8% on OPEN/SHORT/CLIFFS, flat on edit-heavy. Not landed. Lesson:
  sharing pays for reads, not for predicates over resident values.

## 14. 2026-09-09 — four lenses, a JIT audit, and a four-commit stack: P3 / P10 / P1 / P6 SHIPPED; P2 rejected; P8 held; P5 pending; P4 / P7 open

Core commits `bcabdcc` (P3 Descend) → `9f1d0aa` (P10 Traverse/Parkour one-liners) → `757a34d` (P1 edit-path
constants) → `70d0115` (P6 read path) = **STACK_A**. Base: mc-1.21 `9026358` (the merge of the §13 dispatch
commit). Targets set at the start of the evening: **< 500 ns/pop on no-edit shapes, < 1,000 on edit-heavy**.
Every commit is byte-identical under the E/C trace oracle (a throwaway `TraceOracleTest` driving every
`PathfinderBenchmark` fixture with `BlockPathfinder.TRACE=true` — 21 files per arm incl. the FULL 10,001-pop
FLOOD trace, `cmp` whole-file) plus the sanity lines and the relax census (only Descend's `worse` column
moves, and only under P3); JUnit 0 failures throughout (+4 `PathEditsBoxTest`). Session material (ideation,
reports, benches, traces) is in the session scratchpad `perf2/` — NOT in the repo; the durable record is
this section and `docs/Optimizations/23_four_lenses_and_a_stack.md`.

### 14.1 Fresh baseline at `9026358` (`perf2/baseline-1.txt`, JMH, one JVM, `-Pnibble=true`)

ns/pop = µs/op ÷ expansions (all-in, setup included — the chapter-22 convention). TOWER and MULTI are
listed for completeness; TOWER is macro-setup dominated (28 pops, 27 of them edit pops).

| scenario | µs/op | ± | pops | ns/pop |
|---|---|---|---|---|
| FLOOD | 14967.1 | 429.8 | 10001 | **1497** |
| QUARRY | 2736.7 | 153.9 | 2159 | **1268** |
| BRIDGE | 37.70 | 1.95 | 58 | 650 |
| GAPS | 210.8 | 8.3 | 337 | 626 |
| OPEN | 23.67 | 0.26 | 41 | 577 |
| SPIRAL | 191.3 | 8.3 | 342 | 559 |
| SHORT | 14.72 | 0.25 | 27 | 545 |
| CLIFFS | 29.34 | 1.35 | 63 | 466 |
| LATTICE | 353.2 | 6.3 | 767 | 460 |
| SHORELINE | 95.88 | 0.51 | 28 | 3424 |
| TOWER | 61.02 | 8.39 | 28 | ~2180 |
| MULTI | 265.0 | 5.1 | 198 (27+72+27+72) | ~1339 |
| SETUP | 0.793 | 0.036 | 0 | — (per-search fixed cost) |
| SETUP_MACRO | 2.632 | 0.043 | 0 | — |

**Absolute-number caveat for the stack bench in §14.4:** its HEAD arm read ~25% above this baseline in
absolute terms (FLOOD 18903 / 18641 vs 14967; a busier machine that evening). Only the interleaved RELATIVE
deltas from that table are meaningful; never compare its µs/op against this baseline or against §13.

### 14.2 Ideation → 34 ranked ideas → 8 packages

Inputs, all read-only against `9026358`: four code lenses (`lens-core-loop.md` — the per-pop fixed cost;
`lens-data-layout-jit.md` — the NavGrid read path's layout + x86/JIT mechanics; `lens-edit-path.md` — why
FLOOD/QUARRY cost 3× plain terrain; `lens-movement-bodies.md` — duplicate work across the 21 bodies on one
pop), a four-scenario JFR CPU profile (`profile-summary.md`, `-XX:+DebugNonSafepoints`; ~1,100 in-search
samples per 24 s run, so ±1 pt), and a C2 inlining audit (`jit-audit.md`, §14.3). The synthesis
(`ranked-ideas.md`) re-verified every mechanism on the cited lines, deduped 34 byte-identical ideas ranked by
expected ns/pop × confidence ÷ effort (its §3), and cut them into packages (its §4). Two of its corrections
matter for reading the rest of this section:

1. **The profile summary's headline "FLOOD `prevIsSuffix=96.3%`" was a misattribution** — 96.3% is TOWER's
   figure; FLOOD's `instr-FLOOD.log` reads `same=3.9% prevIsSuffix=0.0%` (consecutive FLOOD pops are random
   draws from a ~2,000-node f-band). So the JIT audit's c8 "incremental apply for chain-extending pops — the
   ~500 ns between FLOOD and <1000" is DEAD on FLOOD; the same-head skip pays on BRIDGE (94.7% same) and
   SPIRAL (30.8%), the skip-walk on QUARRY. P8's own A/B (§14.6) then measured exactly that.
2. **"No bench pop ever folds a break" (edit-path lens §4) was wrong** — `breakCost` with `inventory == null`
   is finite bare-hand ticks, so the BREAK_PLACE fixtures do fold breaks; E4's caps-dead-arm guard pays only
   on walk-only / place-only caps (CLIFFS, QUARRY, GAPS, SHORELINE) and in-game on protected/unbreakable cells.

| package | idea ids | predicted (ranked-ideas §3/§4) | outcome |
|---|---|---|---|
| P1 EDIT-CONST | E1 + E6/CL-10 + E2 + CL-2(a) | FLOOD −10…−13%, QUARRY −3…−5%, plain 0 | **SHIPPED** `757a34d` |
| P2 EDIT-BARRIER | CL-2(b)(c) | FLOOD −10…−25% more, IF the G1 post-barrier fence is real (P0) | built, byte-identical, **REJECTED** (§14.6) |
| P3 DESCEND | MB-B + E4(Descend) + MB-A + MB-Q | FLOOD −4…−7%, CLIFFS −15…−25%, QUARRY −5…−7%, OPEN/SHORT −3…−5% | **SHIPPED** `bcabdcc` |
| P4 FLAT-BODIES | MB-F + MB-G + MB-E + E4(Ascend) + MB-L | CLIFFS −6…−12%, OPEN/SHORT −3…−6%, water −5% | no commit (agent lost to rate limits) — **OPEN** |
| P5 RELAXER | arm A: CL-H + MB-N; arm B: CL-1 | OPEN/CLIFFS −12…−22%, FLOOD −4…−7% | arm A built, byte-identical, **HELD** (§14.6: QUARRY −4.9% pinned, but FLOOD/BRIDGE +2…+3% both orders); arm B not attempted |
| P6 READPATH | D5 + c5 + D4 + D3 (+ D2a) | OPEN −8…−12%, CLIFFS −6…−9%, all −3…−5% | **SHIPPED** `70d0115` |
| P7 LOOP | c1 + CL-8 (+pin test) + CL-7 + reconstruct de-boxing (+ CL-11) | all −3…−8% | no commit (rate limits) — **OPEN**, motivated by §14.3 fact 1 |
| P8 CHAIN | CL-3 + E5 + overheads fix A/B (`editHead[]`, `expanded[]`, `chainsRewired`, same-head skip, skip-walk, counters) | BRIDGE −10…−15%, SPIRAL −5…−9%, QUARRY −4…−6%, FLOOD −1%; in-game potentially the largest | built, byte-identical, own A/B, **HELD for an owner ruling** (§14.6) |
| extras | P9 D1 (descriptors `static final`, needs the >1024 ruling); P10 MB-H + MB-M | — / SPIRAL/QUARRY/BRIDGE −8…−15 ns | P9 not attempted; **P10 SHIPPED** `9f1d0aa` |

P0 DIAG-GC (a `-XX:+UseParallelGC` vs G1 bench cycle, no source change, meant to DECIDE P2) was skipped in
favour of A/B-ing P1 vs P1+P2 directly — which is why P2's premise was never confirmed (§14.6). Rejected
ideas and the behaviour-changing list (CL-16 indexed heap, E11/MB-D structural, D7 nibble split) are in
`ranked-ideas.md` §6 / §3 — not built, need owner rulings.

### 14.3 Verified facts — the C2 inlining audit and the profile (all read from `jit-*.vm.log` / `cpu-*.jfr` at `9026358`, JDK 21)

Tooling (scratch worktree `orebit-jit`, NOT committed): `-Pjitlog=<file>` on the `jmh` task routes
`-XX:+PrintCompilation -XX:+PrintInlining` through `-XX:+LogVMOutput -XX:LogFile` (HotSpot writes them to its
tty, which Gradle's `showStandardStreams` never captures); `jitsplit.py` reassembles the per-compiler-thread
streams, `jitparse.py` lists every negative verdict / deopt / C2 root, `bcsize.py` reads the exact `Code`
lengths from the class files. HotSpot rules observed and matched to their verdict strings (JDK 21
`bytecodeInfo.cpp`): `MaxInlineSize=35` at a cold site ("too big"), `FreqInlineSize=325` at a hot site ("hot
method too big"), `InlineSmallCode=2500` native bytes ("already compiled into a big method"),
`DesiredMethodLimit=8000` inlined bytecodes per compile unit, `NodeCountInliningCutoff=18000` IR nodes,
`MaxInlineLevel=15`. **Site hotness is `profile.count(bci) / interpreter_invocation_count(caller) ≥ 20`** — a
ratio against the caller's INTERPRETER invocations, frozen for the life of the nmethod.

1. **`findPath` (2,529 bytecodes, 7× `FreqInlineSize`) exhausts the C2 inline budget** — the ONLY
   `com.orebit` root in either log that does: `ExitWater::candidates (245 bytes) size > DesiredMethodLimit` at
   bci 1742, `octile` ×3 + `lastReversibleRow` refused with `NodeCountInliningCutoff`/`DesiredMethodLimit`
   at bci 2113–2308, `ThreadLocal::get` at 2340; OPEN additionally loses `DiagonalSprintSwim::candidates`
   (315). ~1,500 bytecodes of per-SEARCH prologue/epilogue share the method with the per-POP loop
   (`GoalForcedCost.probe` 592, `reconstruct` 624, `logRoot` 439, `explainFailure` 270,
   `collectRealizedCrossings` 281, `logTiming` ×2 …). Consequence: **which sub-325-byte movements inline is
   decided by bytecode ORDER** — the swim bodies before bci ~1640 (`SprintSwim` 125, `StartSprintSwim` 158,
   `Surface` 169, `EndSprintSwim` 99, `DiagonalSprintSwim` 315) are in, `ExitWater` is out — and the loop's
   register allocation runs against an 18k-node graph. Fix = c1 (pure code motion: loop → `searchLoop`), the
   motivation for P7.
2. **`Relaxer.relax` (441 bytecodes) is never inlined** — "hot method too big" at every `accept` site (7
   roots on FLOOD, every movement root on OPEN): one real call per emitted candidate (~10–16/pop). ~100 of
   its bytecodes are the `RELAX_CENSUS` block + `TRACE` branches (compile-time dead, but size is measured
   BEFORE dead-code elimination), ~60 the edit-copy tail. Slimming it under 325 (c2) is a measured trade:
   `Traverse` (1,374 B, 8 accept sites) / `Climb` (1,558) could then hit `DesiredMethodLimit` themselves.
3. **The frozen-profile lottery, seen live:** on FLOOD, `relax`'s own unit refused `h` (238), `Nodes.push`
   (147), `EditPool.take` (77), `EditScratch.copyInto` (45) and `newRow` (116) as "too big" — they sit on the
   ~24%-of-candidates improvement branch and `relax` was C2-compiled at 4.87 s, before that branch's ratio
   reached 20; on OPEN the same sites read `inline (hot)`. So on the edit-heavy shape every improvement pays
   three extra real calls (~10 ns of a ~1,500 ns pop). Small.
4. **`MovementContext.placeable` (118 B) is compile-ORDER dependent:** never inlined on FLOOD ("already
   compiled into a big method" at `Ascend@44/@97`, `Pillar@30`, `Descend@30`, `requireFootingOn`,
   `requireFloor` — its standalone nmethod inlines the layered `descriptorAt` fold past 2,500 native bytes,
   and once that nmethod exists every later non-frequent site refuses it), always inlined on OPEN. In
   production a coin toss per JVM. Fix = c4 (keep its standalone body small).
5. **`NavGridView.refill` (111 B) is a real call at 86 sites — correctly, it is the chunk-cache MISS path —
   but 8.0% SELF / 8.9% inclusive on OPEN and 3.7% on CLIFFS**: the (8,8)→(50,50) walk hugs chunk seams and
   the ring reads alternate chunks A,B,A,B, so a seam pop pays murmur + probe + 3 stores per alternation. Not
   an inlining problem — a miss-rate problem; fixed by P6's c5 previous-chunk quad + D4 ring order.
6. Small hot helpers of 36–70 bytecodes (`headroomProves` 47, `ringFloorPacked` 48, `bodyProvesClearAndFree`
   55, `bodyTransitCost` 64/68, `accept` 39/41, `EditScratch.reset` 37, `requireBodyClearToward` 61,
   `directionalTopY` 55, `requireFloor` 53, `descriptorOf` 138 / `descriptorAt` 145 at their UNBUILT-fallback
   sites) are refused at FLOOD-profile-cold sites and inlined on OPEN — a robustness exposure in production
   (one JVM sees every shape; a compile made during a flood-shaped minute stays cold-compiled for the walk
   that follows; no deopt fires when a branch merely becomes hot). c3 (≤35-byte fast halves) is the fix; ~0
   on the single-shape bench.
7. **Clean bill otherwise:** no `COMPILE SKIPPED` for our code (only `net.minecraft` lambdas), level-4
   `made not entrant` peaks at 3 (one-off uncommon traps during the sanity → warmup transition), no
   "inlining too deep" on the pop path (deepest chain ≈ 6 of 15), no method within 3× of
   `DontCompileHugeMethods`. The 14 large movement bodies (`Traverse` 1,374 … `Parkour` 460) are each their
   own C2 root with a full budget — expected and good.
8. **Profile buckets (SELF, ±2 pt):** grid read path ~24% FLOOD / 22% QUARRY / 22% CLIFFS / 19% OPEN
   (`slotAt` is #1 SELF at 11.4–11.7% on the first three — the VOLUME of ~230 reads/pop, not a slow read);
   open set + node table 13–16%; relax + `canImprove` + `h` 7–11% but **25% on OPEN** (`Relaxer.h` 16.8%
   SELF / 20.6% inclusive — nearly every accepted OPEN candidate is a NEW row, and `h` is a floor for a
   byte-identical arc: any algebraic rewrite changes float rounding); edit diff + overlay **17% on FLOOD**
   (`growPlaceBox` 4.3%, `overlayWrite` 4.5%, `StepEdits.doorSetCount` 3.8% — a trivial getter booking the
   cache miss of the first field load per chain-walked `StepEdits`), <1% elsewhere; movement bodies 33–45%
   (Parkour the largest single body everywhere, **29.7% inclusive on QUARRY**).

### 14.4 SHIPPED — STACK_A, per commit

- **`bcabdcc` P3 DESCEND** (`movements/Descend.java`, `movements/MineDown.java`, `EditScratch.java`; ideas
  MB-B, E4, MB-A.1–3, MB-Q). `Descend.candidates` runs an indexed cardinal loop (CARDINALS order ==
  `resolveNode`'s ring order). **E4:** on the fold path (dest JUMP headroom unproven) a new-feet cell that is
  blocked, not an openable kind and not `breakable` under these caps now `continue`s before the probe, the
  reset and the two-three resolves that `requireAirToward`'s break arm used to spend before invalidating —
  pays on walk-only / place-only caps and on protected/unbreakable cells. **MB-B:** the PLACE arm
  (`!dstStandable && !trapdoorSetFloors`) is decided before the reset, refused outright on `!caps.canPlace()`
  (`placeable`'s first test), and PROBED with `COST + placeCost()`; the fold-path break bound and the place
  bound accumulate into ONE probe (`extraCost` carries both) — strictly tighter than two sequential probes,
  one `Nodes.find` instead of two. Census FLOOD: Descend `worse` 36,404 → 2,626 (~3.4 → ~0.26/pop);
  TOWER/UPOVER 3,668 → 1,150; every `new`/`ok` unchanged. **MB-A:** the new-feet descriptor comes from the
  ring resident (`descriptorFrom(ringFloorPacked(i))`, UNBUILT fallback preserved); when that resident's
  WALK headroom proves (nx,y+1)/(nx,y+2) passable the two `requireAir*` calls are skipped (the
  `Traverse.emitMacro` idiom); and a flags-threaded fold chain `requireAirToward(…,d,flags)` →
  `foldBreakOrFail(…,flags)` → `addBreak(x,y,z,flags)` (plain overloads pass a `FLAGS_UNREAD` sentinel
  resolved inside `addBreak`, on the break-fold path only — no read-path branch) saves the gravity-gate
  re-read. **MB-Q:** MineDown's micro path reads `nodeFloorFlags()` / `nodeFeetDesc()` for the same two
  terms and prices the resident floor via the split-out `lavaExposureOf`.
- **`9f1d0aa` P10** (`movements/Traverse.java`, `movements/Parkour.java`; MB-H, MB-M). `Traverse.emitMacro`
  resolves each run cell once (k==1 uses the caller's `pd`/`startFlags`; k≥2 one `packedAt` → `flagsFrom` +
  `descriptorFrom`, feeding `requireFloor(x,y,z,d)`). `Parkour.scanDirection`'s flat and rising arms now
  store `verifyPrisms`' cursor (`verified`/`verifiedTransit`) as the falling arm already did — demands
  within a direction are non-decreasing, reads pure, transit sum accumulated column-ascending either way.
- **`757a34d` P1 EDIT-CONST** (`PathEdits.java`, `StepEdits.java`, `EditOverlay.java`,
  `BlockPathfinder.java`, + `PathEditsBoxTest`; E1, E6/CL-10, E2, CL-2(a)). **E1:** the all-edits box is no
  longer stored — `add`/`addSnapshot` grow a PLACE box for places and a NON-place box for breaks/door-sets
  (1 decode + 6 compares per cell instead of 2 + 12 per place); `editMin*/editMax*`, `boxContains`,
  `kindAt(x,y,z)` return/test the union (6 min/max per box READ, a handful per pop). **E6:** the five
  `System.arraycopy` calls in `StepEdits.load` are guarded on their counts (a FLOOD accept skipped four
  zero-length intrinsics). **E2:** `EditOverlay.write` memoises the last `(chunkKey, sectionIndex)` → overlay
  array (keyed on the same pair `overlayWrite` resolves, via the new `NavGridView.minY()`); a hit is
  `prev = o[idx]; o[idx] = masked` with no view call; forgotten at `begin()`/`end()`. **CL-2(a):**
  `EditOverlay.rows[]`/`rowCount`/`pushRow` deleted — `apply` replays `PathEdits`' pending list
  `pendingCount()-1..0` (root→current, identical order), removing ~18 barriered reference stores per FLOOD pop.
- **`70d0115` P6 READPATH** (`NavGridView.java`, `MovementContext.java`, + bench wiring in
  `PathfinderBenchmark`/`BenchmarkRunnerTest`; D5, c5, D4, D3, D2a). **D5:** cached rows are never null — an
  unbuilt chunk is the zero-length `CC_UNBUILT`/`EMPTY_ROW`/`EMPTY_DEPTHS` sentinel — so a read is the key
  compare + ONE `Integer.compareUnsigned(sectionIndex, row.length)` + the per-section null test (−2 branches
  per `packedAt`/`flagsAt`/`descriptorAt`/`floorGapAt`). **c5:** `refill`'s miss path first compares the key
  against the chunk the slot LAST held and swaps the two `(key, sections, slot, arrays, depths)` quads — no
  murmur, no probe — for the A,B,A,B seam alternation; the hit path keeps its single compare; the quad holds
  the `ccArrays` ROW object, which `overlayWrite`/`clearOverlays` mutate in place. **D4:** the fallback ring
  order is floor0,feet0,floor1,feet1,… (≤ ~3 alternations per one-seam straddle instead of 5). **D3:**
  `NavGridView.prismRowAt` — when `1 ≤ x&15 ≤ 14`, `1 ≤ z&15 ≤ 14`, `y&15 ≤ 13` and the section is built,
  `resolveNode` fills all 15 residents from ONE read row with offset loads (idx + {0,+256,+512,±1,±16,+257,
  +255,+272,+240,+17,−15,+15,−17}); under `ReadCensus.ENABLED` the per-read path is taken so counts are
  unchanged. **D2a:** `ccDepths` rows (chunk row → depth `byte[]` → cell, two dependent loads fewer per
  nibble read; depth is never overlaid), behind `NavGridView.DEPTH_VIA_CACHE` (default true; bench
  `-Pdepthcache=true,false`; ~2 KB zeroed refs per view). The depth-cache A/B was NOT run separately — it
  shipped inside STACK_A's measurement.

**STACK_A vs HEAD** (`perf2/bench-stack-sum.txt`; µs/op, one JVM per arm, order A = HEAD SA SB SC, order B
= the reverse; each cell is that order's mean, Δ pooled over both):

| scenario | HEAD A / B | STACK_A A / B | Δ order A | Δ order B | Δ pooled |
|---|---|---|---|---|---|
| FLOOD | 18903.2 / 18640.5 | 16929.0 / 16998.2 | −10.4% | −8.8% | **−9.6%** |
| TOWER | 69.3 / 70.8 | 68.3 / 70.1 | −1.4% | −1.0% | −1.2% |
| BRIDGE | 42.5 / 41.3 | 41.5 / 41.7 | −2.5% | +1.1% | −0.7% |
| SPIRAL | 236.0 / 228.4 | 213.9 / 198.6 | −9.4% | −13.1% | **−11.2%** |
| QUARRY | 3165.6 / 3164.4 | 3060.4 / 3003.7 | −3.3% | −5.1% | −4.2% |
| CLIFFS | 33.4 / 32.5 | 28.7 / 29.5 | −14.1% | −9.3% | **−11.7%** |
| OPEN | 26.9 / 26.6 | 25.9 / 26.4 | −3.7% | −0.7% | −2.2% |
| SHORT | 16.9 / 16.8 | 15.9 / 16.9 | −5.9% | +0.7% | −2.6% |
| MULTI | 310.6 / 319.2 | 301.4 / 302.9 | −3.0% | −5.1% | −4.0% |

Reading: the three targets the packages named — FLOOD (P1/P3), CLIFFS (P3's E4 + P6), SPIRAL (P10/P6) —
each move ~10% with the same sign in both orders; QUARRY/MULTI −4%; the guards (SHORT/OPEN) and BRIDGE are
flat-to-better with one order inside noise. Nothing regresses in both orders. Applied to the §14.1 baseline
(relative only) that puts FLOOD at ~1,350 ns/pop and CLIFFS at ~410 — the no-edit target is met on CLIFFS,
the edit-heavy one is not yet.

### 14.5 Measurement-protocol note — the stack was benched AS A STACK

The evening's timing ran HEAD / STACK_A / STACK_A+P2 (STACK_B) / STACK_A+P2+P5 (STACK_C) as one 8-run
counterbalanced sequence (A B C D then D C B A, one JVM per arm-run, the nine-scenario mixed set), NOT each
package alone against HEAD. Reason: time — four packages × the paired protocol on a machine that was also
running the ideation and build agents would not have finished the same night. Consequences, stated so
nobody reads more into §14.4 than it holds: (1) **per-package attribution inside STACK_A is NOT measured** —
the packages' own predicted wins are in `ranked-ideas.md` §3 and are predictions; (2) the P2 and P5
readings in §14.6 are each measured on top of the previous arm, not against HEAD; (3) the only package with
its own HEAD-vs-arm A/B is P8 (`bench-w2-summary.md`, mixed + pinned, quiet machine). The mixed-set
`forks=0` trap from §13 still applies: a suspicious single-scenario delta needs pinned `-Pscenario=<X>`
fresh-JVM pairs before it is believed — P8's guards were re-measured exactly that way.

### 14.6 NOT shipped

- **P2 EDIT-BARRIER — REJECTED.** Commit `75d0fe7` in `../orebit-p1` (CL-2(b) `pendingSteps` → `int[]
  pendingRows` + a per-pop `editsRef`; CL-2(c) packed `(slot<<8 | sectionIndex)` overlay locators in the undo
  record + `NavGridView.overlayRestore`). Byte-identical (same 21-file oracle). Premise: G1's post-write
  barrier on every cross-region reference store into the long-lived ThreadLocal scratch arrays (~57 stores
  per FLOOD pop) — a premise the P0 G1-vs-Parallel diagnostic was meant to confirm and never did. Measured
  STACK_B vs STACK_A (computed from the per-order means in `bench-stack-sum.txt`): **FLOOD +3.6% / +1.3%
  (pooled +2.4%) — worse in both orders, on its own target**; BRIDGE −6.3% / −5.5% (−5.9%); SPIRAL −6.9% /
  +1.8% (−2.7%); QUARRY −1.9% / −1.7%; CLIFFS −1.0% / +1.0%; OPEN +3.5% / +1.1%; SHORT +4.4% / −1.8%;
  MULTI +2.9% / +1.9%; TOWER +2.8% / +0.4%. The extra dependent loads on the replay/restore paths cost more
  than the barriers it removed. Not landed; the branch stays for the record.
- **P8 CHAIN — HELD for an owner ruling.** Commit `e96317b` in `../orebit-p8` (`BlockPathfinder.java` +238
  lines, `ChainSkipIdentityTest` committed): `Nodes.editHead[]`/`expanded[]`, a `chainsRewired` per-search
  flag tripped by an improvement of an already-EXPANDED row (exempt when the new edge carries no edits and
  the heads agree), a same-head skip (no reset/restore/walk/apply at all) and a skip-walk
  (`n = editHead[parent[n]]`), `CHAIN_SKIP` A/B flag, `[ChainCensus]` counters with a built-in `mismatch`
  exactness check (0 on every fixture). Byte-identical. **Own A/B** (HEAD vs P8, A B B A, pinned fresh-JVM
  pairs after the mixed run's +5–7% guard reading proved to be the `forks=0` layout effect): **BRIDGE −9.5% /
  −8.1%** (real, same sign both orders); FLOOD +1.5% / −2.1%, QUARRY +1.6% / −1.6%, SPIRAL −7.4% / +4.9% —
  flat with sign flips; SHORT +0.9% / +1.9%, OPEN +0.5% / +1.7% (8 runs; +1.5% pooled over 12) — a
  consistent-sign ~1–1.5% tax on the setup guards, under the noise bar. Counters: BRIDGE 93% same-head pops;
  FLOOD 3.9% same-head + 18.4 rows/skip-walk pop (was 23.6); **the rewire guard trips on EVERY SPIRAL (pop
  ~15 of 342, 195 events/search) and QUARRY (pop ~52 of 2,159, 864 events) search**, so those two targets
  get the historical full walk after the trip. Meets the letter of the keep rule (one declared target ≥3%
  both orders, nothing beyond noise) but helps one 58-pop fixture and costs ~1% on the guards; the claimed
  in-game prize (84.6% edit-free pops on 30–150-row chains, §3.1/§13) is unmeasured by any fixture.
  Follow-up recorded, not built: a per-row generation stamp (per-chain invalidation instead of the sticky
  per-search flag) would recover SPIRAL/QUARRY; CL-4 chain-cached boxes rides the same guard.
- **P5 RELAXER arm A — HELD (built, byte-identical, not landed).** Commit `c03528b` in `../orebit-p5` (`BlockPathfinder.java` only, +77/−23):
  **CL-H** — `relax` reuses `nodes.h[row]` when the row's old `g` is finite instead of recomputing `h`
  (exact: `g`/`h` are written only at the start-row seed and in relax's improvement branch, `h` is a pure
  function of (x,y,z) and per-search finals, strict FP makes the recompute bit-identical); **MB-N** —
  `canImprove` records `(probeKey, probeSlot, probeRow, probeMapSize)` and `relax` reuses the slot/row when
  the key and `mapSize` still match (`mapSize` changes only in the extracted `insertAt`, nothing removes a
  key). Byte-identical on all 24 oracle files incl. the relax census. In the 4-arm stack, STACK_C vs
  STACK_B (computed from the per-order means): QUARRY −2.6% / −3.4%; CLIFFS +1.1% / −7.7% (mixed); FLOOD
  −4.9% / +1.4%; OPEN +2.6% / −4.1%; SHORT +1.8% / −3.0%; MULTI +1.1% / −4.5%; SPIRAL +3.8% / +3.8%; **BRIDGE
  +9.3% / +8.4% worse than the P2 arm**; TOWER 0.0% / +1.6%. Too entangled with the rejected P2 arm to call.
  **P5 verdict (pinned SA vs SA+P5, one arm per JVM, A B B A): HELD — not landed.** Mixed 6-scenario run
  (both orders / pooled): OPEN −2.2% / −7.1% / **−4.7%**, QUARRY −3.4% / −2.1% / −2.8%, CLIFFS −0.7% / −0.4%,
  SHORT −1.2% / +2.0%, but FLOOD **+1.0% / +4.3% / +2.6%** and BRIDGE **+1.5% / +4.6% / +3.1%** — same sign in
  both orders. Pinned fresh-JVM pairs: QUARRY −5.1% / −4.7% (**−4.9%**), BRIDGE +3.5% / +1.2% (**+2.3%**). A
  real QUARRY/OPEN win against a real FLOOD/BRIDGE tax at the noise edge, so it fails the "no scenario worse
  than noise" rule as one commit. Next step: split the halves and bench each alone — the stored-`h` reuse
  (CL-H) is the OPEN/QUARRY candidate, the four memo stores per probed candidate (MB-N) are the likely
  FLOOD/BRIDGE tax. Commit `c03528b` in `../orebit-p5`; stack worktree `../orebit-stack-a5` = STACK_A + P5.
- **P4 FLAT-BODIES, P7 LOOP — never built.** Their build agents produced no commits (rate-limit
  casualties). Both remain exactly as specified in `ranked-ideas.md` §4; P7's motivation is §14.3 fact 1
  (c1 is the precondition for every loop-level change getting a fair compile; CL-8 mode-split dispatch is
  verified line-by-line on all 21 `candidates` prologues).
- Not attempted: P0 DIAG-GC, P5 arm B (CL-1/c2 relax split — its own arm, watch `Traverse`/`Climb` trees),
  P9 D1 (needs the >1024-navtype ruling), MB-I / MB-C / CL-4 / CL-9 / CL-6 / E9 / CL-13, c3/c4 robustness
  splits.

### 14.7 Open after this session

- **Owner rulings:** P8 keep-or-drop (§14.6); D1 (`NavBlock` descriptors `static final` — throw or clamp
  above 1024); the behaviour-changing list (CL-16 indexed heap FLOOD −4…−5% but plateau tie order; E11/MB-D
  scratch-aware `placeable` for open-air macro Pillar/bridge; D7 nibble split + JUMP_CLEAR, rulings R1–R5).
- **Next builds, in the synthesis' order:** P7 LOOP (c1 first, alone, as its own arm) → P4 FLAT-BODIES → P5
  arm B → c3/c4 → the §14.6 P8 generation stamp if P8 is kept.
- **Era-owned plumbing:** the `-Pdepthcache` Gradle property pass-through landed on `mc-1.21` as `f83ccef` (one line on the `jmh` task,
  beside the `-Poverlay`/`-Plazy` hooks; it is deliberately NOT on `core`, whose `build.gradle.kts` carries none of the bench
  arms); the `-Pjitlog` hook and the `jitsplit.py`/`jitparse.py`/
  `bcsize.py` tooling (scratch only; worth promoting to `internal_docs/tools/` if the audit is repeated).
- **Not re-measured:** in-game per-search timing (§13's flagship table is still the live-game reference);
  the CLAUDE.md JMH paragraph's "~600–900 ns/node" and its `@Param` scenario list (QUARRY, GAPS, LATTICE,
  PLUNGE, CUSHION, HATCHES exist and are not listed) are stale and out of this record's scope.

## 15. 2026-09-17/18 overnight — the water-surface-flood arc: gates 1–3 BUILT (exact), gate 4 REFUTED

Owner's design: `DESIGN-water-surface-flood.md` (four gates: `DEEP_4` → `JUMP_CLEAR` → `SUBMERGED` → water-scoped
flood suppression, plus the "part 3.5" `COAST` fixture) with `DESIGN-jump-clear-bit.md` as gate 2's reference.
Built overnight on branch `water-surface-flood` (worktree `../orebit-wsf`, off `mc-1.21`@34c39c0) by workflow
agents: five code cartographers → a four-agent soundness panel → three parallel builders → two parallel
builders → merge/oracle agents → gate 4. Everything below was VERIFIED (tests, trace oracle, fuzz, JMH) unless
marked otherwise. Gate 4's fate is the headline; read §15.5 first if short on time.

### 15.1 Rulings made overnight (the doc left them open; owner to confirm or overturn)

| # | ruling | why |
|---|---|---|
| R1 | low nibble = bit0 `STANDABLE_BELOW`, bit1 `JUMP_CLEAR`, bit2 `DEEP_4`, bit3 `SHELL` (was a temporary `DEEP_14` arm in gate 1, deleted by gate 3); `runUp` nibble frozen; UNKNOWN = bit0∧bit2 (the 0xFF fill already yields it); every reader tests the pair first | the doc's §3.3 scheme; no free bit remains |
| R-DEEP4 | a set `DEEP_4` certifies four BUILT cells that are scan-TRANSPARENT: `!isStandable && !(isPassable && isClimbable) && fluid()==0`; NO seed-row claim (the sweep's counter starts at 0 at the lowest built row) | makes iterated hops provably byte-identical to Fall's legacy scan in BOTH phases: the depth-consumers map found today's job 3 is vine-blind by design and its seed row claims non-standability over unbuilt cells |
| R-JOB2 | Fall's exact-landing branch (`0<fg<14`) deleted, as the doc planned | it was also a latent bug: it bypassed `ballisticLandable`, emitting trample-unsafe (farmland/turtle-egg) landings the legacy scan refuses; no JMH fixture has farmland, so the suite stays identical |
| R3 | Climb guard = two `STANDABLE_BELOW` reads (levels y and y−1), same depth row | the doc's R3 |
| R-SHELL | `SUBMERGED` is stored INVERTED as `SHELL` (1 = some orthogonal neighbour is not swimmable water, or the cell is not water); built as a GATHER at water cells inside computeDepth's existing rare-source branch; unbuilt/off-chunk/null neighbours count as shell; EdgeScatter re-derives face cells exactly (set AND clear) at reconcileBuild/reconcileEdit | the doc's literal "assume 1, every non-fluid cell scatters 0" inverts the reason the scatter pattern is cheap (6 writes from ~every dry cell) and reads UNKNOWN (0xFF) as "submerged" — the unsafe direction. Inverted, 0xFF reads shell = never prune, and the common cell keeps its one not-taken branch |
| R-WATER | "water" for `SHELL` = `NavBlock.isSwimmableWater` (kelp/seagrass yes; lava, bubble columns, waterlogged solids no) | the swim moves' own predicate (`MovementContext.water`) |
| R-SUPPRESS | suppression implemented once, movement-agnostic, in `BlockPathfinder.Relaxer` before intern, comparing plain weighted octile (same function/goal as the Relaxer's h, no tie/region/premium terms), STRICT `>` | movements never see h; in-place pose toggles have equal h and must survive; Capture-sink unit tests untouched |

### 15.2 Gate 1 — predicate-bit depth byte (commit `7eb4e4b`)

`TraversalGrid.DEPTH_LAYOUT_BITS` (class default **false** = today's nibble path byte-for-byte; the bench arm
flips it). Builder `sweepFloorBits` (standable carry + transparent-run counter), patch `patchFloorBits` (bounded
exact recompute, the stored-value fixpoint early-out is unsound for predicate bits), read seam
`NavGridView.depthByteAt` (both `DEPTH_VIA_CACHE` arms) + `ReadCensus.K_DEPTHBYTE`. Consumers: Fall
(`DEEP_MODE` = `DEEP4_ITER` / `DEEP4_SINGLE`; iter hops through BOTH phases, each hop past the phase-1 window
carrying its own `editsDisjointFromColumn`), WalkOff, Parkour `NIBBLE_DOWNSCAN` (`DEEP_4` ⇒ scan dead, exact
because `capsDrop ≤ 3`), Climb (R3). One fixture change: `buildPoolColumn` / NavWarmup's pond column no longer
share one air section across two slots (water is non-transparent, so a shared instance above water is
slot-variant under bits).
**Exactness:** `DepthNibbleTest` (independent brute-force oracle, both seams, edges, 600-patch storm, unswept
contract), `DepthIdentityTest` (nibble vs bits in every DEEP mode, maintained vs erased, ALL 22 scenarios incl.
`COAST`, with a shape guard), `ScatterIdentityTest` mirror, `TraceOracleTest` (§15.7) 22/22 SAME for
nibble vs deep4iter / deep4 / deep14.

### 15.3 Gate 2 — `JUMP_CLEAR` (commit `ced2b69`, merged `db6b29f`)

`NavSectionBuilder.uninterrupted(d)` = passable ∧ !climbable ∧ transitSlow==NONE ∧ !damaging (damage NOT
caps-gated) — one predicate for sweep, patch window, oracle and consumers; pinned per live navtype that
uninterrupted ⇒ arcPassable with `cellTransitCost` bit-exactly +0f under mortal/immune/BREAK_PLACE caps.
Builder: 4-deep delay line (`DEPTH_COL_U`) OR-ing bit1 into row y−4 (into `below` for y<4). Patch:
`patchJumpClear` = 7 decodes (rows c−3..c+3) + sliding-window AND over the four targets, authoritative
set/clear, UNKNOWN targets untouched. Consumers (all fast-path ACCEPT with today's walk as fallback, each behind
its own flag, each gated by `editsDisjointFromColumn(x,y+1,y+4,z)`): `Parkour.JUMP_CLEAR_PRISMS`
(verifyPrisms columns, emitRising landing/takeoff, emitOffset cover columns), `DiagonalParkour.JUMP_CLEAR_ARC`,
`DiagonalAscend.JUMP_CLEAR_CORNERS` (c2,c3,c5,c6 — c1/c4 were already resident), `Ascend.JUMP_CLEAR_TAKEOFF`
(the y+3 srcClear sites incl. the same-level DEST column, plus the three jump takeoffs). The node's byte is
cached lazily per pop (`nodeDepthByte = -1` in resolveNode: one int store per pop, read only on demand).
Class defaults of the four consumer flags are TRUE (inert under the nibble layout). **Exactness:** each flag
alone and all-on vs all-off byte-identical on every scenario (`DepthIdentityTest`); `JumpClearEngagementTest`
proves each fast path actually fires (stale-SET-bit scenes); `PatchStormBenchmark` gained `ARC`
(cobweb/air/vine/air cycle isolating the window); trace oracle 22/22 SAME with all four flags on.
Things the design doc got wrong against the current tree (from the cartographers): P10's cursor keep and the
Diagonal/DiagonalDescend flags fast path had already shipped (its "free wins"); DiagonalAscend's corner cost is
4 reads not 6; Ascend has a third y+3 site; the node's depth byte is NOT "one more index into a resolved
section" (packed and depth rows are separate arrays).

### 15.4 Gate 3 — `SHELL` (commit `da4a982`, merged `bfb0c52`)

Per R-SHELL/R-WATER. `TraversalGrid.setShell` is the first non-monotone depth write (single-writer tick
thread, one byte). Patch: `recomputeWindow` → `rederiveShellCell` (authoritative). Cross-chunk:
`EdgeScatter.rederiveShell` rides the existing face walk (per-reader, exact, both chunks, also across a section
hole). Read seam: `NavGridView.shellAt`, `MovementContext.shellAt` / `editsDisjointFromBox` /
`sourceInterior(feetDesc,x,y,z)`. `/bot probe` prints the decoded depth bits. `-Pshell=true|false` arm
(`NavSectionBuilder.SHELL_MAINTAIN`). **Exactness:** `ShellBitTest` (2×2 chunks, all 24 build orders,
whole-world brute oracle, lone-chunk pessimism then per-neighbour clearing, patch == rebuild through the exact
collect/drain/reconcile sequence), `DepthNibbleTest` water scenes, identity suites in both layouts, trace oracle
22/22 SAME with the bit on and off (unread by the search). Fixtures: `PatchStormBenchmark` `WATER` + `POND`,
`ChunkBuildBenchmark` `OCEAN`. **Known gap (accepted, needs a ruling):** a face water cell keeps its interior
claim after the chunk across the face is UNLOADED (the search cannot enter an unbuilt chunk; a monotone SET
walk at unload would close it). **EdgeScatter build-reconcile cost is unmeasured** by any bench (every face cell
now pays a depth-byte read + navtype decode at reconcileBuild).

### 15.5 Gate 4 — water-scoped flood suppression: REFUTED twice (branch `wsf-g4`, commit `ab927e1`, NOT merged)

**(a) Unsound.** Soundness panel (prover / fuzzer / adversary / judge; `scratchpad/proof/verdict.md`,
simulators `judge_fuzz.py`, `judge_adv.py`, `judge_hunt.py`, `judge_q2.py`): the rule "from a node whose 6
orthogonal neighbours are all water, drop every candidate whose destination has strictly higher h" loses
reachability on ordinary geometry. The 6-neighbour bit sees an OPENING (water) but not the obstruction that
makes it one: the cell in front of a hole in a wall is interior while the only step through the hole is cardinal
and h-increasing → dropped → a sealed room with its opening on the goal's far side is proven unreachable.
Also: a 15-cell "star" (minimal), a lidded pocket (RISE needs feet+3 clear, the bit looks one up), a chimney
junction with a level/below goal, and the flowing-water-head pose (feet full water, head amount-3 flow — the
flagship bot's own pose at (1837,−10,1854)). Cardinal-only, 26-neighbour and destination-interior narrowings
all still fail (fuzz: base rule 31/2,094 worlds unreachable; cardinal-only 28). The only fuzz-clean variant
(`dstF`: source AND destination fully submerged in amount-8 water; 0/4,233) has no completeness proof (the
global "shell layer is reachable and connected" lemma is unproven) and UNBOUNDED suboptimality (+3.93 ticks per
cell of distance to the nearest shell: a (2R+1)³ room costs +3.93·(R−1); an N=20 open cube ×1.42). The doc's
§0.3 argument ("cells around an obstruction are shell") is true but irrelevant — the necessary h-increasing move
need not START at a shell cell. The gate-4 builder independently constructed the same aperture counterexample
and pinned it: `WaterFloodSuppressionTest` — 2×2 hole: OFF finds 178.70, `MODE_ALL` unreachable, `MODE_CARDINAL`
finds at +8.86 (a 3-axis corner move squeezes through); 1×1 hole: both modes unreachable.

**(b) Ineffective on the pathology it targets.** On `COAST` (§15.7; mortal walk-only, 40k cap, beach → cliff
plateau with a 46-block staircase detour and open ocean on the beeline): OFF 40,001 pops, ON 40,001 pops,
CARDINAL 40,001 pops. ON suppressed 129,952 of 558,110 candidates (24%) and interned ~9% fewer rows — and
changed NOTHING about which cells were popped (wet pops 39,988 vs 39,987, deepest wet floor y=31 on every arm).
Mechanism: the flood is made of h-DECREASING expansions. Every water cell goal-ward of the beach face (a shell
wall at every depth spanning the whole z range) and under the surface (a shell highway) is reachable by
h-non-increasing moves, so an h-increase rule prunes only the open set's retreating fringe, never a pop. The
design's premise — that the wasted expansions in the 09-01 flagship water crossing were h-increasing — was an
assumption, and it is false: **the flood is A\* doing its job with a heuristic that cannot see that the water is
a dead end.** The lever is heuristic information (the region tier's `RegionCostField` that `/bot rtrace` already
A/Bs, or a per-search dead-end signal), not candidate pruning. Per the doc's own rule a failed gate is a STOP;
nothing else was built. Also verified along the way: SWIMPOOL/SWIM1X1/SHORELINE plans are byte-identical
OFF/ON (31/31/28 pops) — those fixtures never flood; oxbow channels of width 1–3 keep cost (ε = 0);
a goal in water is found identically.

### 15.6 Measurements (JMH, JDK 21, one arm per JVM, A B C D D C B A, full 22-scenario suite, 00:03–01:10 on 2026-09-18)

Arms: **A** `-Pdepthlayout=nibble` (today) · **B** `deep4iter` (gate 1, JUMP_CLEAR consumers off) · **C** `deep4iter
-Pjumpclear=true` (gates 1+2) · **D** `deep4` single-shot (gate 1, one hop). All with `-Pnibble=true`, SHELL
maintained (unread). Each cell is "order-1 delta / order-2 delta (pooled)" vs A. **Noise floor tonight:** the
untouched `RegionPathfinderBenchmark` rows in the same JVMs moved −9…+7% per order and up to ±7% pooled, so a
pooled delta under ~5% with a sign flip between orders is noise; same-sign in both orders is the bar.

| scenario | A µs | B gate 1 | C gates 1+2 | D deep4 single |
|---|---|---|---|---|
| SHORELINE | 94.1 | −6.1 / −11.9 (**−9.0**) | −10.6 / −13.5 (**−12.0**) | −2.5 / −0.1 (−1.3) |
| CUSHION | 143.6 | −2.8 / −1.9 (−2.3) | −7.6 / −10.7 (**−9.1**) | +4.6 / +4.6 (+4.6) |
| LATTICE | 317.1 | −8.9 / −5.9 (**−7.4**) | −8.5 / −3.4 (**−6.0**) | +6.2 / +7.9 (+7.0) |
| QUARRY | 2566 | +0.5 / +3.4 (+1.9) | −6.7 / −3.4 (**−5.0**) | −1.3 / +2.1 (+0.4) |
| UPOVER_WALL | 95.6 | +2.2 / +0.2 (+1.2) | −6.5 / −2.9 (**−4.7**) | −7.7 / +1.2 (−3.4) |
| GAPS | 192.5 | +5.1 / +6.6 (**+5.9**) | −2.6 / −5.8 (**−4.2**) | +11.9 / +12.1 (+12.0) |
| BRIDGE | 33.2 | −2.9 / −1.2 (−2.1) | −4.4 / −1.2 (−2.9) | −1.6 / −0.1 (−0.8) |
| MULTI | 266.0 | −4.3 / +0.6 (−2.0) | −14.2 / −1.4 (−8.1) | −11.3 / +0.5 (−5.8) |
| FLOOD | 14494 | +2.1 / +1.2 (+1.7) | −12.7 / −0.4 (−6.9) | −6.0 / +3.8 (−1.4) |
| COAST | 19790 | +1.6 / +2.8 (+2.2) | −4.3 / +1.3 (−1.6) | −2.7 / +0.4 (−1.2) |
| TOWER | 63.3 | +5.4 / +2.1 (**+3.8**) | −5.2 / +1.8 (−1.7) | +0.8 / +1.2 (+1.0) |
| UPOVER_OPEN | 103.8 | +8.8 / +0.8 (+4.8) | −2.7 / +1.4 (−0.7) | +2.2 / +1.9 (+2.0) |
| HATCHES | 73.8 | +3.8 / −1.0 (+1.4) | +9.8 / +4.4 (**+7.1**) | +3.3 / +2.7 (+3.0) |
| PLUNGE | 123.8 | +5.1 / +0.9 (+3.0) | +10.0 / +1.3 (**+5.6**) | +3.7 / +22.2 (+13.0) |
| SETUP_MACRO | 3.30 | +5.3 / +2.5 (+3.9) | +8.6 / +2.3 (+5.5) | −1.1 / +10.4 (+4.6) |
| SPIRAL | 186.2 | −4.0 / +0.2 (−2.0) | +0.3 / +3.2 (+1.7) | +0.8 / +9.7 (+5.2) |
| SHORT (guard) | 14.18 | +4.8 / −1.5 (+1.7) | −3.0 / +0.9 (−1.1) | −5.7 / −3.4 (−4.5) |
| SETUP (guard) | 0.97 | −2.2 / −0.5 (−1.4) | −0.1 / −0.9 (−0.5) | −9.8 / +9.1 (−0.7) |
| OPEN | 22.9 | +0.9 / +1.0 (+0.9) | −4.2 / +2.3 (−1.0) | −3.5 / +0.1 (−1.7) |
| CLIFFS | 24.9 | +2.4 / −0.4 (+1.0) | −4.5 / +0.8 (−1.9) | −2.6 / +0.1 (−1.2) |
| SWIMPOOL | 21.5 | +5.3 / −0.6 (+2.4) | +5.7 / −0.4 (+2.7) | −2.2 / +7.4 (+2.6) |
| SWIM1X1 | 18.0 | −0.2 / −0.2 (−0.2) | +3.2 / −0.7 (+1.2) | −2.1 / −0.6 (−1.3) |

Reading: **gate 1 alone** is the doc's predicted shape — real wins where iterated `DEEP_4` hops through deep air
(SHORELINE's 96-cell phase-2 scans, LATTICE's void, CUSHION's 40-deep drop) and a real cost on the fixtures
whose columns are 5–14 deep and were one `DEEP_14` hop before (GAPS +6%, TOWER +4%). **Gates 1+2** turn GAPS
into a win (−4%) and add QUARRY −5% / UPOVER_WALL −5% / CUSHION −9% / SHORELINE −12% with the SHORT/SETUP guards
flat; the FLOOD/MULTI order-1 readings (−13%/−14%) did not reproduce in order 2 (−0.4%/−1.4%) and are NOT
claimed. **Single-shot `DEEP_4` (D) is strictly worse than iterated** (GAPS +12%, PLUNGE +13%, LATTICE +7%) —
the doc's open question is settled: iterate. **Same-sign regressions under C that need pinned fresh-JVM
confirmation before a keep call:** HATCHES +7.1% (many partially blocked prism columns ⇒ the bit read plus the
fallback walk — the design's "clear" column), PLUNGE +5.6% (a 20-deep mortal drop = five `DEEP_4` hops where
`DEEP_14` was one — the doc's §1 "Regression Note" class, exactly), SETUP_MACRO +5.5% (0-expansion, the
cuboid/goal-probe setup — no depth read should be on that path; suspect layout noise).

**Pinned fresh-JVM pairs, C vs A** (`-Pscenario=HATCHES,PLUNGE,SETUP_MACRO,GAPS,QUARRY,SHORELINE,SHORT`,
A C C A A C C A, 01:31–01:51; per-pair deltas then pooled): QUARRY −5.9 / −4.1 / −1.1 / −9.0 (**−5.1%**),
SHORELINE −10.4 / −5.6 / −2.5 / −4.1 (**−5.7%**), GAPS −1.2 / −3.8 / −6.3 / +1.0 (−2.6%), SETUP_MACRO −0.5 /
+1.1 / +1.2 / −1.7 (**0.0%** — the suite's +5.5% was layout noise), SHORT +2.6 / +0.3 / −0.6 / +4.1 (+1.6%,
inside noise; the one new flat-pop cost is the `nodeDepthByte = -1` store). **HATCHES and PLUNGE are
INCONCLUSIVE tonight:** their JMH error bars in BOTH arms were 20–75% of the mean (HATCHES 83 ± 18, PLUNGE
184 ± 138 in single runs — bimodal timing on those two fixtures, not seen in the full-suite runs where PLUNGE
read ±2.5), and the pair deltas swing −12.6…+44.4%. No regression can be called on them either way; a quiet-
machine re-run is needed if the owner wants the PLUNGE five-hop cost quantified. **Search-side verdict for
gates 1+2: KEEP** (targeted wins ≥3% on QUARRY/SHORELINE/CUSHION/UPOVER_WALL/LATTICE with same sign in every
order, guards flat, no confirmed regression). The build-side verdict is below and it BLOCKS landing until fixed.

**PatchStormBenchmark** (ns/patch, A B C C B A, 01:10–01:25): **A** nibble · **B** bits + `SHELL` maintained ·
**C** bits, `SHELL_MAINTAIN=false`. Order-1 readings of B on the four dry scenarios (+15…+18%) collapsed to
≈0% in order 2 — a position effect (B ran second in the first cycle, straight after the pathfinder phase); the
same-sign rows are the verdict:

| scenario | A ns | B bits + SHELL | C bits, no SHELL |
|---|---|---|---|
| WATER (ocean column, water↔stone/air) | 1986 | +19.0 / +19.5 (**+19.3**) | +2.3 / +0.3 (+1.3) |
| POND (lake in strata, water↔stone) | 2233 | +10.3 / +8.9 (**+9.6**) | +3.4 / +4.4 (+3.9) |
| ARC (air↔cobweb/vine, the JUMP_CLEAR window) | 2137 | +5.3 / +2.8 (+4.1) | +3.8 / +3.2 (+3.5) |
| SCATTER | 2180 | +17.7 / +0.1 | +2.7 / +0.4 (+1.5) |
| DIG | 2188 | +15.6 / −0.4 | +1.3 / −1.4 (−0.1) |
| TOGGLE | 1986 | +17.0 / −0.3 | +2.2 / −1.7 (+0.2) |
| SEAM | 2569 | +15.4 / +0.8 | +2.0 / +0.6 (+1.3) |

Reading: the gate-1+2 repair (`patchFloorBits` + `patchJumpClear`, arm C) costs +1…+4% per patch — inside the
standing ≤+10% bar and the design's own ≤+5% expectation. **`SHELL` maintenance fails gate 3's own criterion:**
+19% on every water patch and +10% on the pond, same sign both orders, for a bit nothing reads now that gate 4
is refuted. Recommendation: `SHELL_MAINTAIN` default false (one line; the bit then reads "shell" everywhere,
i.e. safe) or delete the bit outright before landing.

**ChunkBuildBenchmark `navgrid` stage** (µs per 24-section column: classify + flags + depth; A B C C B A,
01:25–01:31), same arms:

| terrain | A µs | B bits + SHELL | C bits, no SHELL |
|---|---|---|---|
| SURFACE | 364 | +35.0 / +28.1 (**+31.6**) | +37.1 / +34.5 (**+35.8**) |
| OCEAN | 441 | +66.8 / +61.8 (**+64.3**) | +49.5 / +47.9 (**+48.7**) |
| CAVE | 1415 | +9.5 / +2.4 (+6.0) | +6.8 / +11.8 (**+9.3**) |

**This is the night's real regression and it is the bits SWEEP, not SHELL:** with SHELL off the navgrid stage is
+36% on SURFACE and +49% on OCEAN (CAVE, dominated by classify/flags over a mixed palette, +9%). Cause (read
from the code, not yet profiled): per cell the bits sweep decodes the 64-bit descriptor and evaluates
`isStandable`, `scanTransparent` (3 field tests) and `uninterrupted` (5 field tests) plus two saturating
counters and the delay-line read-modify-write into row y−4, where the nibble sweep decoded once and tested
`isStandable`. The classify pass has ~1024 navtypes at most, so all four predicates are a function of the
10-bit navtype: a per-navtype class byte table (L1-resident) turns the per-cell work into one byte load and
a few bit ops. Built and measured as the next step (§15.6a); the arc does not land with this regression.

**§15.6a — the class table did NOT fix it** (commit `6d3885a`: `NavSectionBuilder.DEPTH_CLASS`, one byte load per
cell for standable/transparent/uninterrupted/water/scatter; the JUMP_CLEAR carry moved from an ascending delay
line with a second depth write into the descending runUp sweep's existing store; byte-identical, 1228/0/0).
Re-bench A C C A, 02:04–02:09, landing config (bits, SHELL off) vs nibble: **SURFACE +28.2 / +29.0 (+28.6%),
OCEAN +32.4 / +33.4 (+32.9%), CAVE +35.8 / +36.2 (+36.0%)**. So the per-cell predicate arithmetic was not the
cost. What remains structurally different per cell: the bits ascending sweep carries two per-column arrays
(standable + transparent run) instead of one count, and the bits descending sweep adds the JUMP_CLEAR carry
(load/test/min/store + OR) to every cell of the runUp sweep — on SURFACE/OCEAN that is every sky cell of a
24-section column. The nibble sweep is ~10 ops per cell; the depth pass is evidently a large enough share of
the navgrid stage that +6…+10 ops per cell over two sweeps is +30%. **Not landed with the bits layout as the
default.** Next step (not built): a per-section uniform-air/uniform-solid fast path in BOTH depth sweeps (the
classify pass already knows uniform sections; in a uniform-air section every row past the first four is the
saturated byte and JUMP_CLEAR is decidable from the section above), and/or a JFR attribution of the navgrid
stage under both arms (`-Pprof=cpu` on `ChunkBuildBenchmark.navgrid -Pscenario=SURFACE`) before any further
change.

**§15.6b — JFR attribution of the navgrid stage (SURFACE, `-Pprof=cpu`, one JVM per arm, 02:15; samples whose
stack contains the build):** nibble arm 827 samples — `sweepFloorNibble` 55.5% inclusive (44.1% self +
`NavBlock.descriptor` 11.5%), `sweepRunUp` 23.1%, classify 12.9%, flags 3.4%: **the depth pass is ~78% of the
navgrid stage on a sky-dominated column** (classify and flags already bypass uniform-air sections; the depth
sweeps do not). Bits arm 898 samples — `sweepFloorBits` 41.4%, `sweepRunUpAndJumpClear` 42.8%. Scaling by the
measured column times (436 µs vs 563 µs): ascending sweep 242 → 233 µs (the class table BEAT the nibble's
descriptor decode), descending sweep 101 → 241 µs (**2.4×**). The whole +29% is the JUMP_CLEAR carry riding the
descending sweep over every cell of the column — the nibble sweeps run at ~2.5 ns per cell, so ~6 extra ops per
cell is +140 µs per 24-section column. Conclusion: **there is no per-cell budget for a fourth column fact; the
bit is affordable only by NOT visiting cells** — a uniform-section fast path in both depth sweeps (the classify
pass already knows a section is uniform air/solid: in uniform air every row past the first four is the saturated
byte and JUMP_CLEAR is decidable from the section above; in uniform solid every row is STANDABLE_BELOW with runUp
saturating), which would also cut the nibble arm's own sky cost. Not built tonight. Until then the bits layout
stays flag-OFF in-game.

### 15.6c Landed (02:20–02:45)

Gates 1–3 + the class table are on `core` (replayed as `86d95cb…6095ffd`: the work branch descends from
`mc-1.21`, so a merge would have dragged the era lineage onto core — the landing agent cherry-picked only the
arc's commits, holding core's `build.gradle.kts`), merged into `mc-1.21` (`77a140d`) and `main` (`7c00295`).
Gates: mc-1.21 `:1.21.11:test` 1227/0/0, `chiseledCompileCommon` all 28 versions green, main `:26.2:compileJava`
green. **Defaults as landed: `DEPTH_LAYOUT_BITS=false` (today's nibble behaviour in-game), `DEEP_MODE=DEEP4_ITER`,
the four JUMP_CLEAR consumer flags true (inert under nibble), `SHELL_MAINTAIN=false`.** The bench arms
(`-Pdepthlayout`, `-Pjumpclear`, `-Pshell`) and the trace-oracle `test`-task forwards are era-owned on mc-1.21
only. Gate 4 stays on `wsf-g4`. Nothing pushed.

### 15.7 Tooling that landed with the arc

- **`TraceOracleTest` + `scripts/trace-oracle.ps1 -Arm <name> [-Pins "Class.FIELD=value;…"]` +
  `scripts/trace-diff.ps1 -A <arm> -B <arm>`** — the rebuilt cross-invocation byte-identity oracle: all 22
  scenarios with `BlockPathfinder.TRACE` on, E/C lines + a footer (expansions/partial/budgetHit/found/cost
  bits/steps), one arm per gradle invocation (refuses to run if `MiningModel` is already baked), extra pins via
  `-Ptracepin.<Class>.<FIELD>=<value>` (reflection; `static final` fails loudly), files under
  `versions/1.21.11/build/trace-oracle/<arm>/` (COAST 27 MB, FLOOD 6.7 MB). An ungated sibling test pins the
  scenario table against the bench's `@Param` so a new scenario cannot be missed.
- **`COAST`** — the water-flood fixture (DenseWorld, chunks 0..3, y 0..63): ocean x 0..31 / z 0..51 / y 3..40,
  beach x 32..35 at y=40, plateau x ≥ 36 to y=52 with a sheer 12-high face, headland x 0..35 / z 52..63 to
  y=52, the ONLY way up a 1-wide staircase at x=36, z 0..11 (floor y=40+z); start (34,40,46), goal (4,52,60);
  `COAST_CAPS` mortal walk-only, maxNodes 40,000. Unfixed: 40,001 pops, wet share 1.000, ~510 ns/pop. The
  drained copy (`buildCoastWorld(null)`) FINDS in 309 pops / 123 steps, which is the sanity's reachability
  proof. The sanity is arm-aware and tallies a traced census (`outcomes={OK,worse,suppressed}`).
- `PatchStormBenchmark` `WATER` / `POND` / `ARC`; `ChunkBuildBenchmark` `OCEAN`; `-Pdepthlayout`, `-Pjumpclear`,
  `-Pshell` (and `-Pflood` on `wsf-g4`) arms; `BenchFixtureSmokeTest`; `/bot probe` depth-byte decode.
- **Trap: `-Pdepth` cannot be a Gradle property name.** Gradle's `Project` has a built-in `depth` property (the
  project's nesting level), so `project.property("depth")` returns `1` for every version node and the bench arm
  silently read `depthLayout = "1"`. The Gradle-side name is `-Pdepthlayout` (system property stays `depth`).

### 15.8 Open for the owner (in order of consequence)

1. **Gate 4 is dead as designed.** Decide: delete `wsf-g4`, or keep the counterexample tests as a guard against
   re-proposal. Recommendation: keep `WaterFloodSuppressionTest`'s worlds (they are cheap and pin the four
   failure classes) and delete the suppression code.
2. **Landing shape for gates 1–3** (after §15.6): if the bits layout wins, delete the nibble arm (the losing arm
   never stays) — `DepthArm`, `Fall`'s nibble block, `computeDepth`'s nibble sweep, `patchFloorGap`'s nibble
   branch, `floorGapAt`; if it loses, revert gates 1–3 entirely (the `SHELL` bit has no consumer now).
3. **`SHELL` without a consumer:** it costs a gather per water cell at build and a re-derive per water cell per
   patch (§15.6). With gate 4 refuted it is pure cost until a heuristic-side consumer exists — default
   `SHELL_MAINTAIN=false`, or drop the bit and keep bit3 free.
4. The job-2 trample-landing correction (R-JOB2) is a behaviour change in-game on farmland under ledges.
5. The chunk-UNLOAD `SHELL` gap (§15.4) if the bit stays.
6. The real water-flood fix: heuristic information (region cost field as the block-tier h floor, or a
   per-search "water body is a dead end" signal). Not designed; `COAST` is the fixture to measure it on.
