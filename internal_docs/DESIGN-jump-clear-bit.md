# DESIGN — `JUMP_CLEAR`: the uninterrupted-column bit, and the depth-nibble split it rides on

**Status: DRAFT / UNRATIFIED. Nothing implemented, nothing measured for this design.** Owner's idea
(2026-09-04, verbatim intent): *"one bit for 'can we jump over this cell' lets us scan just the line to the
parkour destination instead of the whole envelope."* This completes the candidate sketched in
`PERF-ARC-STATUS.md` §7.4 and spends the low depth nibble the way §7.3 ("split 1 + 3") proposed.

Every count below is read from source at `core@9bd387f` (the post-`resolveNode` tree) or from the read map
(`scratchpad/perf/readmap.md`, taken at `02890ac` — its per-direction counts are unchanged by `9bd387f`,
which only made the node's own three cells resident). Provenance is named per number: **measured** = a
JMH/census figure already in the record; **counted** = read off the code; **inferred** = an estimate.

Related: `DESIGN-longfall.md` §7.3a (branch `longfall-arc` — the nibble-ON/OFF scan-cell table this design
must not regress), `DESIGN-move-finders.md` §4.4 (the register prism — §2.7 here shows how the two compound),
`PERF-ARC-STATUS.md` §6 / §6.2c / §7 / §10.

---

## 1. The predicate

### 1.1 What the four consumers actually test

The jump-arc family gates every prism cell on **`arcPassable`** and prices it with **`cellTransitCost`**
(`MovementContext.java:1682`, `:1991`):

```
passable(d)       = NavBlock.isPassable(d) && NavBlock.fluid(d) == 0 && !NavBlock.isPortal(d)   (MC:1381)
arcPassable(d)    = passable(d) && !NavBlock.isClimbable(d)                                     (MC:1682)
cellTransitCost(d)= (takesDamage && isDamaging(d) && isPassable(d) ? costPerHitpoint : 0)
                  + {HEAVY: WEB_TRANSIT_COST, LIGHT: LIGHT_TRANSIT_COST, FLUID: FLUID_TRANSIT_COST}[transitSlow(d)]
```

`NavFlags.walkClear` (`NavFlags.java:338`) is byte-identical to `passable(long)` (PERF-ARC-STATUS §12) —
so HEADROOM proves passability but is **climb-blind** (a vine is `SHAPE_EMPTY`) and **cost-blind** (it says
nothing about damage/slow). That is exactly why the arc family cannot use HEADROOM for its prisms today.

### 1.2 `UNINTERRUPTED` (per cell) and `JUMP_CLEAR` (per column)

```
uninterrupted(d) = passable(d) && !isClimbable(d) && transitSlow(d) == TRANSIT_NONE && !isDamaging(d)
JUMP_CLEAR(x,y,z) = uninterrupted(x,y+1,z) && … && uninterrupted(x,y+4,z)      (all four BUILT)
```

A **set** bit therefore proves, for every caps configuration: all four cells `arcPassable` (the two
clearance terms) AND `cellTransitCost == 0` for all four (the damage term needs `isDamaging`, the slow term
needs `transitSlow != NONE` — both excluded; fluid is already excluded by `passable`). Excluding damaging
*unconditionally* (not `takesDamage`-gated) is what keeps the bit caps-independent: an immune bot over a
fire column just takes the fallback walk. **A clear bit proves nothing** — the consumer runs today's
per-cell walk unchanged. This is the HEADROOM contract (fast-path ACCEPT only), and it is what makes every
consumer byte-identical in emission (§5).

### 1.3 Why four rows, anchored at the floor cell

Every arc prism in the tree spans **`y+1..y+4` relative to the takeoff FLOOR `y`**: `Parkour.verifyPrisms`
(`Parkour.java:975–1006`, four reads `p1..p4`), `emitOffset`'s cover columns (`:1170–1178`, `k = 1..4`),
`DiagonalParkour.verifyArc` (`:335–350`) and `cornerColumnCost` (`:373–381`, `k = 1..4`). `y+4` is the apex
head row (owner ruling 2026-08-17: sprint apex feet-rise 1.2522, head top ≈ `y+4.05`). Rising landings sit at
`y+1` and their body is `y+2..y+3` plus `y+4` at the two end columns (`emitRising`, `:1043–1060`) — still
inside `y+1..y+4` of the takeoff floor. So one column fact of height 4, anchored at the cell the scan
already resolves (the node-level cell of each gap column), covers every prism the family reads.

The bit is anchored at ANY cell, not just standable floors — a gap column's node-level cell is air/fluid and
its bit describes the four cells above it. Nothing about the anchor cell itself is encoded.

### 1.4 What the bit does NOT answer

- **Edits.** The depth array is read from the LIVE grid, never through the per-search overlay
  (`NavGridView.java:107` — the bulk seams "deliberately keep reading the LIVE grid"). A PLACE folded by
  an earlier step of this path reads as air in the bit → wrong-admit. So every consumer keeps the nibble's
  trust gate: honour the bit only when `editsDisjointFromColumn(x, y+1, y+4, z)` (`MC:1192`, six compares
  against the `PathEdits` bbox, over-conservative only). BREAK edits are fail-safe without it (the broken
  cell read solid pre-edit → bit clear → fallback). Do NOT extend `overlayWrite` to maintain the bit per
  pop: that is hot-path maintenance to save a predicted-true bbox test.
- **UNBUILT.** `floorGapAt`-style reads return UNKNOWN where the section is unbuilt (`NavGridView:300`);
  the low-nibble UNKNOWN encoding (§3.3) makes the bit read "no claim" there. A built anchor with an unbuilt
  section above never has the bit set (§4.1 — the delay line only writes after four built rows).
- **The node-level cell** (`overJumpable`, standable-vs-gap) — still read from the packed slot as today;
  the bit is the SECOND resolve of the same cell (a chunk-cache key compare + one byte index).
- **Section-top rows: NOT a limitation.** Unlike HEADROOM (`headroomProves`' positional clause
  `(y & 15) + need <= 15`, `MC:1266–1269`, which refuses 12.5–18.75% of floor cells because single-section
  producers leave flags air-optimistic), the depth sweep is a per-column carry across sections and
  single-section producers leave the depth byte UNKNOWN. The bit is **seam-exact by construction and
  self-describing when unmaintained**; it needs no positional guard. This is the one place it beats
  HEADROOM even on the reads HEADROOM already covers (§2, Ascend row).

---

## 2. Read sites retired (per direction / per emit)

Counts are section resolves (`packedAt`/`descriptorAt`/`flagsAt`/depth — one `sectionAt` each). "Set" =
bit set and edits disjoint; "clear" = today's walk plus the one bit read that failed to prove.

| site | today (counted) | with bit — set | with bit — clear | notes |
|---|---|---|---|---|
| **Parkour flat pop** (per cardinal) | 1 (`scanDirection:707`, standable at c=1 → return) | 1 | 1 | **zero change** — the prism is never reached on flat ground |
| **Parkour aligned flat landing at gap g** — `verifyPrisms` (`:975`) | 4g (+ re-walk per later demand: flat/rising arms discard the cursor, `:682–686`) | g | 5g | GAPS's emit path; a gap-3 landing 12 → 3 |
| **Parkour falling landing at column c** — `verifyPrisms(c)` (`:923`) | 4c | c | 5c | the down-scan (`y−1..y−3`) is untouched — it reads cells BELOW |
| **Parkour rising** — `emitRising` landing body + end-column `y+4` (`:1043–1060`) | 4 | 1 (bit at the landing floor `(cx,y+1,cz)`: its rows `y+2..y+5` ⊇ `y+2..y+4`; takeoff `y+4` from the node's own bit, §2.7) | 5 | over-strict at `y+5` on the set side only |
| **Offset tier** — `emitOffset` cover columns (`:1162–1178`; `OFFSET_COVER` = 4 columns for (2,±1), 6 for (3,±1)) | 5/column → 20 / 30 | 2/column → 8 / 12 | 6/column | the floor read and the bit are the same cell |
| **DiagonalParkour gap column k** — `verifyArc` prism + `cornerPairCost` (`:335–355`) | 4 + 2×(1+4) = 14 | 1 + 2×(1+1) = 5 | 19 | corner columns' node-level read (`overJumpable`) stays |
| **DiagonalParkour final transition** — `cornerPairCost` at the emit (`:286`) | 10 | 4 | 14 | landing at gap g: 14g+10 → 5g+4 (g=2: 38 → 14) |
| **DiagonalAscend corner columns** `c1..c6` (`:114–139`, conditional on a standable `(dx,1,dz)`) | 6 | 2 (bits at `(nx,y,z)`,`(x,y,nz)`; clear-4 ⇒ clear-3, `arcPassable` + zero cost) | 8 | over-strict at `y+4` on the set side |
| **Ascend takeoff `y+3`** — `srcClear` refused positionally at `y&15 ∈ {13,14,15}` → `requireAir(x,y+3,z)` ×4 (`Ascend:121`, `:223`) | 4 at 3/16 of rows (readmap §9: the "+7" with the three jump takeoffs) | 0 (node-resident bit, §2.7) | 4 | the bit has no positional clause (§1.4) |
| **Parkour / DiagonalParkour / DiagonalAscend takeoff `y+3`** at the same rows (`Parkour:617`, `DP:176`, `DA:78`) | +1 each | 0 | +1 | same resident bit |
| **Diagonal corners** `c1..c4` (`Diagonal:84–90`, `passable` at `y+1,y+2`, unconditional, 16/pop) | 4/diagonal | 2 (bit set ⇒ passable + zero cost) | 6 | **but see §2.6 — the flags word already answers this at the same price; not this bit's win** |
| **DiagonalDescend corners** (`:82–90`, conditional on a passable diagonal cell) | 4 | 2 | 6 | same remark |
| **Cobweb-in-arc** (§10 bug) | admits a `TRANSIT_HEAVY` prism cell, surcharges it | set bit ⇒ no cobweb, by construction | **fallback still admits** | NOT fixed by the bit alone — §2.5 |

### 2.1 The honest shape of the win

**This is an EMIT-path bit, not a flat-pop bit.** On the canonical flat pop `Parkour` and `DiagonalParkour`
end every direction at column 1 (readmap §1.13–14) and never demand a prism; `DiagonalAscend`'s corners are
conditional on a raised diagonal; `Ascend`'s `y+3` is already flag-proven on 13/16 of rows. The per-flat-pop
saving is therefore ≈ (4−1)·3/16 + 3·3/16 ≈ **1.1 resolves** (Ascend + the three takeoffs at section-top
rows) — inferred, and small. The `SHORT`/`MULTI` guards must show **zero cost** (no new unconditional read
lands on the flat path).

The win concentrates where prisms are demanded: `GAPS` (337 pops, "the first fixture with a gap a jump must
CLEAR"), `QUARRY` (bridges 2 then PARKOURS gap-3), and any direction that emits several landings — the flat
and rising arms re-walk `1..n` on every demand (`Parkour:682–686`), so a direction that emits a flat AND a
falling landing pays the prisms twice today and once-per-column with the bit.

### 2.2 The offset tier is the largest single site

`emitOffset` is 20–30 reads per accepted shape today, all prism cells. It fires only when a direction saw
an open gap and emitted nothing (`DIR_SAW_GAP` alone) — rare on ground, **every direction of every
expansion on an open-air node** (class Javadoc cost note; TOWER's ~99%-off-column cone). `probeOffsets`
itself reads floor cells only (≤4 per direction) and demands `emitOffset` just on a standable hit, so the
per-pop TOWER cost is the probe, not the emit; the bit halves the emit when it does fire.

### 2.3 `verifyPrisms` re-walk (a free win that is NOT this bit)

Storing the returned cursor in the flat and rising arms (`Parkour:761`, `:781`, `:796`, `:849` discard it)
removes the re-walk independently. Take it first — it shrinks the baseline the bit is measured against and
is a one-line change per arm with byte-identical emission (the class Javadoc already says so).

### 2.4 `NIBBLE_DOWNSCAN` — the one Parkour read the bit does NOT touch

`Parkour:903–906` reads `floorGap` at the gap column and rejects the falling scan when `fg >= capsDrop`
(`capsDrop = min(FALL_DEPTH=3, maxFallDistance)`, `:639`). That is a fact about cells BELOW the anchor and is
served by the floor bits of §3, not by `JUMP_CLEAR`.

### 2.5 The cobweb bug (§10) is fixed by the bit only on the fast path

`uninterrupted` excludes `TRANSIT_HEAVY`, so a set bit proves no cobweb in the prism. But a cobweb column
CLEARS the bit and the consumer falls back to `arcPassable`, which has no heavy-transit term — the jump is
still offered and merely surcharged. PERF-ARC-STATUS §7.4's "fixes the cobweb bug by construction" holds
only if the fallback is aligned: `arcPassable(d) := passable(d) && !isClimbable(d) && transitSlow(d) !=
TRANSIT_HEAVY`. That is a BEHAVIOUR change (an arrest, not a time cost — vanilla scales the whole move
vector including Y), pinned by the un-run `cobwebarc.flat3` card, and needs the §10 ruling
(refuse vs. break). The bit does not decide it; it only removes the reason to leave it undecided.

### 2.6 Diagonal / DiagonalDescend corners: the cheaper answer already exists

`Diagonal:84–90` reads four corner descriptors to test `passable` at `y+1,y+2` of the two cardinal floor
cells and price them. The cardinal floor cell's **flags word** already carries exactly that:
`headroom ≥ WALK` ⇒ `walkClear(y+1) ∧ walkClear(y+2)` = `passable` (byte-identical), and
`!clearableHazard ∧ !slowTransit` ⇒ both `cellTransitCost` terms are 0 (the two bits cover exactly `y+1,y+2`,
§12). With `placesIntersectColumn` and the positional clause it is `headroomProves(flags, nx, y, z, WALK)`
plus two bit tests — **2 flags reads replace 4 descriptor reads today, no new bit**, and under the register
prism (`DESIGN-move-finders` §4.4) those two cells are resident, so the corners become **zero reads**.
`JUMP_CLEAR` matches that count but cannot beat it. Record as a free win beside §2.3; do not credit it to
this design.

### 2.7 One more resident value in the prologue

`resolveNode` (`MC:664`) resolves F / feet / head once per pop. Adding the node's own depth byte
(`nodeDepth`, one more index into a section already resolved — no new `sectionAt`) gives `JUMP_CLEAR` at the
takeoff to `Ascend`'s `y+3`, the three jump takeoffs' `y+3`, and `emitRising`'s takeoff `y+4`. Under the
prism, the cardinal-floor depth bytes ride the same resolved slots as their packed shorts, which is what
makes the DiagonalAscend and offset-column counts above approach zero rather than one.

---

## 3. Where the bit lives: the low-nibble split

### 3.1 Today

`TraversalGrid`: `short[4096]` (6 flag bits + 10-bit navtype — **no spare bit**, `:29–36`) plus a parallel
`byte[4096]`: low nibble `floorGap` (0–13 exact / 14 `DEPTH_SAT` / 15 `DEPTH_UNKNOWN`), high nibble `runUp`.
Builder (`NavSectionBuilder.computeDepth`, `:444–560`): ascending sweep `gap(y) = standable(y−1) ? 0 :
min(gap(y−1)+1, 14)` carried in `colA[c]`, with `colB[c] = isStandable(d)` — the carry §7.3 called "already
a free 1-bit standable-below"; descending sweep for `runUp`.

### 3.2 Proposed byte layout

```
bit 7..4  runUp            UNCHANGED (4 bits, saturating count — the cuboid extractor's −30…−36%)
bit 3     DEEP_3   (opt.)  no standable in y−1..y−3   — or SPARE (ruling R2)
bit 2     DEEP_14          no standable in y−1..y−14  (== today's fg ≥ DEPTH_SAT, job 3)
bit 1     JUMP_CLEAR       y+1..y+4 all uninterrupted (§1.2)
bit 0     STANDABLE_BELOW  (x,y−1,z) standable        (== today's fg == 0, job 1)
```

### 3.3 UNKNOWN keeps a representation without spending a bit

`STANDABLE_BELOW ∧ DEEP_14` is contradictory (a standable at `y−1` is inside the 14-window), so the reset
fill `0xFF` (`DEPTH_UNKNOWN_BYTE`) already reads as UNKNOWN under `(n & 0b0101) == 0b0101`. No writer ever
produces the pair; every reader tests one mask. `runUp`'s nibble and its own 15-sentinel are untouched.
Column-built grids write all bits; single-section producers (`classifyInto`, headless tests, the 5-arg
`patchCell`) never touch the byte and stay all-UNKNOWN — the same "correctness by fallback" the nibble has.

### 3.4 Job mapping — what each consumer becomes

| consumer | today | new | behaviour |
|---|---|---|---|
| `Fall` job 1 (`fg == 0` reject, `Fall:365`) | 1 nibble | `STANDABLE_BELOW` | identical |
| `Fall` job 3 (`fg == 14` → `scanFrom = y−15`, `:386`) | 1 nibble | `DEEP_14` | identical; also preserves §7.3a's step-iteration candidate (read the bit at `y`, `y−14`, `y−28`, …) |
| `Fall` job 2 (`0 < fg < 14` exact landing, `:370`) | 1 nibble, zero scan | **gone**: legacy phase-1 scan from `y−2` | emission byte-identical (the legacy path IS the reference `DepthIdentityTest` pins nibble-on against); cost §3.5 |
| `Fall` UNKNOWN / edits overlap | legacy | legacy | identical |
| `WalkOff:120` (`fg == 0` reject) | 1 nibble | `STANDABLE_BELOW` | identical |
| `Parkour.NIBBLE_DOWNSCAN` (`fg ≥ capsDrop`, `:905`) | 1 nibble | `DEEP_3` if bit 3 is spent; else `DEEP_14` as a sufficient proxy (deep-14 ⇒ deep-3) | reject-only either way; the proxy loses the `fg ∈ 3..13` rejects (§3.6) |
| `Climb.NIBBLE_GUARD` (`fg ≤ 1` at `(nx,y+1,nz)`, `:585–592`) | 1 nibble answers both levels | `STANDABLE_BELOW` at `(nx,y+1,nz)` answers "`(nx,y,nz)` standable"; the `y−1` level needs one explicit read | walkable case 1 read (unchanged); the rare mid-air-cling case 1 → 2. Not expressible in 1 bit; the guard sits behind a hard `isClimbable(feet)` requirement and contributed zero on every fixture but LATTICE (§6.2a) — accepted loss, ruling R3 |

### 3.5 What job 2 costs to lose (quantified)

Job 2 fires only at a genuine ledge with the first standable 2–14 below. Without it, phase 1 walks
`y−2 … y−1−fg` (= `fg` reads, ≤ 13) to the same landing, then `tryLanding` runs its verify walk exactly as
it does today (`§6.2c`: job 2 "only removes a duplicate `packedAt` pass over cells the transit verify
re-reads anyway"). **Measured** per-job time deltas for job 2 alone: GAPS +0.67, FLOOD −1.15, TOWER −1.40,
CLIFFS +0.66, PLUNGE −0.68, CUSHION +1.44 — all inside the ±1.5% arm spread; it "has never won anywhere".
The scan-cell view (`DESIGN-longfall` §7.3a, nibble ON/OFF): the deep-column fixtures (PLUNGE 2,766 vs 9,218;
GAPS 13,480 vs 31,004; CUSHION; PLUMMET) are job-3 territory (`fg ≥ 14`) and lose nothing; the one fixture
whose columns are 2–14 deep is **CLIFFS** (27 vs 288 cells, terraced 1–3-block drops) — its job-1 share
(`fg == 0` on terrace tops, −3.41% measured) is kept and its job-2 share (1–3 reads per ledge cardinal) is
the whole exposure. **Inferred bound: ≤ +1% on CLIFFS, nothing elsewhere.** Gate: a pinned CLIFFS pair.

### 3.6 `N` for the deep bit — why 14, and why a second deep bit is a ruling

`DEEP_14` (= `DEPTH_SAT`) is not negotiable: it IS job 3, the one measured win (GAPS −13.3%, PLUNGE −6.2%,
CUSHION −4.9%, FLOOD −2.7%), the thing §7.3a's step-iterated scan needs at every step, and the open-air
rejector TOWER's cone stands on. Parkour's down-scan wants `fg ≥ 3`. `DEEP_14 ⇒ DEEP_3`, so one bit serves
both as a reject-only proxy — but the proxy fires only over ≥14-deep air, and TOWER's partial pillars are
1–13 tall for most of the search, so the measured −3.68% (§6.2a, the ONLY win of the `NIBBLE_DOWNSCAN`
wiring) may live largely in `fg ∈ 3..13`. Which it is can be counted today with a `fg` histogram at
`Parkour:904` under the census (counts only), no new code. Ruling R2: spend bit 3 on `DEEP_3` (exact,
zero extra builder cost — it is derived from the same `colA` counter) or keep it spare.

---

## 4. Maintenance

### 4.1 Builder — `JUMP_CLEAR` as a 4-deep delay line in the existing ascending sweep

> **Amended 2026-09-18 (build-cost fix, `perf(depth): per-navtype class table`).** As shipped, the bit is
> NOT a delay line in the ascending sweep any more: the delay line cost a second read-modify-write into row
> `y−4` on every open-air cell (the commonest cell of a surface/ocean column) plus the seam branch, which
> was part of the +36–49% column-build regression the bits layout measured. The bit is now written by the
> **descending** runUp sweep (`NavSectionBuilder.sweepRunUpAndJumpClear`), which sees the cells above first:
> a per-column carry `colU[c]` = consecutive uninterrupted cells strictly above (saturating at 4), and
> `JUMP_CLEAR = (colU == 4)` OR-ed into the runUp store that sweep already makes — zero extra depth
> writes. The carry resets to 0 above the top built section and at a column hole, so the boundary rules
> below hold unchanged; the ascending sweep stores bit 1 = 0 on every cell it reaches, and an unreached
> cell holds the `0xFF` UNKNOWN fill (`0xF | JUMP_CLEAR == 0xF`), so OR is authoritative. Every per-cell
> predicate in both sweeps is now one bit of a per-navtype class table (`NavSectionBuilder.depthClasses`,
> sized by `TraversalGrid.NAVTYPE_CAPACITY`, refilled when `NavBlock.navtypeCount()` grows); the descriptor
> is decoded only inside the scatter branch. Output bytes are unchanged (`DepthNibbleTest` oracle,
> `ScatterIdentityTest` mirror — which keeps the delay-line formulation as an independent derivation).
> The text below is the original design as ratified.

The ascending sweep already decodes every cell's descriptor `d` for the standability carry (`:487–490`).
Add a per-column saturating counter `colU[c]` (a third `ThreadLocal<int[256]>` beside `DEPTH_COL_A/B`):

```
u        = uninterrupted(d)                       // one mask test on the already-decoded long
colU[c]  = u ? min(colU[c] + 1, 4) : 0
if (colU[c] == 4) depth[idx − 4·256] |= JUMP_CLEAR   // the cell FOUR rows below: rows y−3..y are all clear
```

When `y < 4` the target row is `y+12` of `sections[i−1]` (the sweep already holds `below`; ≤1 seam,
same chunk column). The floor bits of row `y` are written in the same iteration from `colA/colB` exactly as
the nibble is today (`STANDABLE_BELOW = colB != 0`, `DEEP_14 = gap ≥ 14`, `DEEP_3 = gap ≥ 3`), with bit 1
initially 0 — so the top four rows of a built column, which the delay line never reaches, stay "not
proven" (conservative; the fallback reads UNBUILT above and refuses, as today). A `null` slot ends the
sweep as it does now. Cost: one mask test + one increment + one conditional OR per cell — **inferred** as
within the noise of a pass that already does a descriptor decode, a scatter mask test and a byte store per
cell. Seam behaviour needs no overscan at all (§1.4).

### 4.2 `patchCell` / `patchCells` — bounded windows replace the stored-value fixpoint

Today's `patchFloorGap` (`:904–925`) walks ≤15 cells up with an early-out on `stored == recomputed`. Storing
predicates instead of the count makes that shortcut unsound (equal bits do not imply equal gaps above), so:

- **Floor bits** after a navtype change at `c`: recompute the exact gap by scanning down from `c−1`
  (≤14 reads, early-out at the first standable), then run the builder recurrence locally (the counter in a
  local, not in the byte) over `c+1 …`, writing the three bits and stopping at the first standable cell
  above (the recurrence resets to 0 there and nothing beyond changes) or after 14 cells; ≤1 seam into
  `above`. Inside stone both scans stop at 1 read; the worst case is an air column, ≤14 down + ≤14 up —
  the same bound as today's sweep without its saturation early-out.
- **`JUMP_CLEAR`** after a change at `c`: only cells `c−1 … c−4` can flip. Read `uninterrupted` for rows
  `c−3 … c+3` (7 decodes; ≤1 seam into `above` when `ly ≥ 13`, ≤1 into `below` when `ly ≤ 3`) and
  sliding-window-AND the four targets. Fixed, no fixpoint, 7 reads + 4 byte RMWs.
- `runUp` is untouched.

`patchCells` (`:805`) keeps its per-cell immediate repair (each repair sees exactly one un-repaired change),
so the batch argument is unchanged.

**One hazard to close before staging:** the 5-arg neighbour-less `patchCell` (`:641`) cannot reach the four
cells below a seam (`ly ≤ 3`, `below == null`) — a stale SET `JUMP_CLEAR` there is a wrong-admit, where a
stale nibble was merely an UNKNOWN or a slow answer. Verify every caller of the 5-arg form runs on
single-section (all-UNKNOWN) grids only; `NavGridUpdater`'s drain uses the 7-arg shape with `above`/`below`
(`PatchStormBenchmark` header: "exactly `NavGridUpdater`'s call shape").

### 4.3 Pricing

`PatchStormBenchmark` (SCATTER / DIG / TOGGLE / SEAM; **measured** baseline ~1.4–2.1 µs/patch, the nibble
itself cost ≤ +1.8–3% ns/patch). Inferred delta for this design: the floor-bit repair is within today's
bound; `JUMP_CLEAR` adds 7 decodes + 4 stores ≈ 20–60 ns; SEAM pays both seams. Expect **≤ +5% ns/patch on
SCATTER/DIG/TOGGLE, ≤ +8% on SEAM**, against the benchmark's standing ≤ +10% bar. Add a fifth scenario or a
state cycle that toggles `uninterrupted` without toggling standability (air ↔ cobweb, air ↔ vine) — the
current stone/air cycle flips both and does not isolate the new window.

---

## 5. Exactness and behaviour

- **Every arc consumer is a fast-path ACCEPT with today's fallback** — the HEADROOM contract. Set ⇒ the
  four cells are `arcPassable` with zero `cellTransitCost` under every caps (§1.2); clear ⇒ the walk that
  ran before. Emission and cost are therefore byte-identical; **expansions must match to the node** in every
  A/B arm, and any drift is a bug in the proof, not a tuning outcome.
- **`Fall` losing job 2 changes scan COST, not results.** Nibble-on is pinned byte-identical to nibble-off
  (`DepthIdentityTest`), and the split leaves job 1 and job 3 exact, so the only path that changes is
  `fg ∈ 1..13` reverting to the reference walk. Hang detection differs in ORDER only (the legacy phase-1 sees
  a hangable at `y−2..` before the landing; job 2 reached it via `tryLanding`'s divert) and the identity
  test already covers that equivalence.
- **Over-strictness is one-sided.** `emitRising`'s landing bit covers `y+5`, DiagonalAscend's `y+4`: a
  blocked extra row only sends those consumers down the fallback, never refuses a candidate.
- **`arcPassable` alignment (§2.5) is the one BEHAVIOUR change in the vicinity and is deliberately NOT part
  of this design's A/B** — it changes candidate sets and must be measured and ruled on its own.
- **A/B protocol.** One flag per consumer (`Parkour.JUMP_CLEAR_PRISMS`, `DiagonalParkour.JUMP_CLEAR_ARC`,
  `DiagonalAscend.JUMP_CLEAR_CORNERS`, `Ascend.JUMP_CLEAR_TAKEOFF`; `Fall.NIBBLE_LANDING=false` is already the
  job-2-off arm), **one arm per JVM** (§13 rule — flipping in-JVM produced a +10…+40% phantom), order
  A B C C B A. Fixtures: GAPS, QUARRY (emit paths), TOWER (offset tier + the `fg ∈ 3..13` question), SPIRAL,
  CLIFFS (job-2 loss), PLUNGE/CUSHION/PLUMMET (job 3 intact), LATTICE (Climb guard), plus the mandatory
  SHORT/MULTI guards at zero cost, plus all four PatchStorm scenarios.

---

## 6. Staging, with the gate at each step

0. **Instrument, no code change:** `fg` histogram at `Parkour:904` and at `Fall:361` under the census on
   TOWER/CLIFFS/GAPS → decides R2 and confirms §3.5's CLIFFS exposure.
1. **Free wins first, separately measured:** store `verifyPrisms`' cursor in the flat/rising arms (§2.3);
   Diagonal/DiagonalDescend corners off the cardinal flags word (§2.6). Gate: expansions identical, no
   scenario regresses.
2. **Nibble split** (§3) with `JUMP_CLEAR` computed but unread. Gates: `DepthNibbleTest`/`DepthIdentityTest`/
   `ScatterIdentityTest` rewritten to the bit API and green; `Fall`/`WalkOff`/`Climb`/`Parkour` consumers on
   the new bits with expansions identical on every fixture; PatchStorm within the §4.3 bar; CLIFFS pinned
   pair within ±1.5%.
3. **`JUMP_CLEAR` consumers**, one flag at a time, in the §5 protocol. Keep each on a ≥3% targeted win on
   its fixture (GAPS/QUARRY for the prisms, TOWER for the offsets) with SHORT/MULTI flat.
4. **`arcPassable` alignment + `cobwebarc.flat3` run** — only after the §10 ruling, as its own arc.

## 7. Open rulings for the owner

- **R1 — byte layout ratification** (§3.2/§3.3): split the low nibble into `STANDABLE_BELOW` /
  `JUMP_CLEAR` / `DEEP_14` with UNKNOWN as the contradictory pair, `runUp` untouched. Alternative rejected
  here: widening the `short` (PERF-ARC-STATUS §7.2) — the bit is a column fact, and the depth byte is the
  right home because it does not tax the extractor's bulk scan.
- **R2 — bit 3:** `DEEP_3` (exact Parkour down-scan reject, zero builder cost) or spare for
  `WET_2DEEP` (§7.4). Decide from the stage-0 histogram.
- **R3 — Climb guard fallback:** accept the 1 → 2 read on the mid-air-cling case, or keep it on an exact
  `(nx,y−1,nz)` read only (the guard is behind a climbable-feet requirement and measured zero everywhere but
  LATTICE).
- **R4 — cobweb (§2.5 / §10):** refuse vs. break — the bit makes the fast path cobweb-free either way; the
  fallback's admission is the ruling.
- **R5 — `pathing.softLandingScanLimit`** (PERF-ARC-STATUS §6.2f) is independent of this design but shares
  `Fall`; land it first or after, not interleaved, so the CLIFFS/SHORELINE pairs attribute cleanly.
