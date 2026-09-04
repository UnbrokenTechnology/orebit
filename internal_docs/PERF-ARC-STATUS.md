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
