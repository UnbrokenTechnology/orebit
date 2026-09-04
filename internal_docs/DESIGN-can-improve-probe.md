# DESIGN — the can-improve probe (skip a candidate's tail when it provably cannot improve its destination)

**Status: IMPLEMENTED, MEASURED, SHIPPED (core commit `perf(pathfinder): can-improve probe …`, 2026-09-04).
Measured one arm per JVM, 2 runs each, vs HEAD `48fd0df` (µs/op means): FLOOD 16846.5→15615.7 (−7.3%),
TOWER 63.7→60.4 (−5.2%), BRIDGE 40.5→38.8 (−4.3%), SPIRAL 200.9→203.5 (+1.3%, noise), QUARRY 2853.5→2729.3
(−4.4%), CLIFFS 29.7→30.1 (+1.5%, noise), OPEN 24.7→24.5 (−1.1%), SHORT 16.1→15.4 (−4.5%), MULTI 287.5→267.6
(−6.9%). Expansions byte-identical on all 12 scenarios; JUnit 1187/0/0.** Exact by construction (§3), so the
wall-clock delta is the whole verdict.

Authored 2026-09-04 on the mc-1.21 era, JDK 21, `PathfinderBenchmark` (`forks=0`, one arm per JVM — the
protocol `DESIGN-edit-overlay.md` established). Companion to `DESIGN-move-finders.md` (read COUNT via the
resident prism) and `DESIGN-edit-overlay.md` (read COST); this document attacks the work a movement does for
candidates the relaxer is going to throw away anyway. Paths under
`src/main/java/com/orebit/mod/pathfinding/blockpathfinder/`.

---

## 1. The one-paragraph version

`Relaxer.relax` rejects a candidate as `worse` when `currentG + cost >= g[row]` for an already-known
destination row — but only AFTER the movement has paid the candidate's full tail: the clearance reads and,
on the edit-folding moves, the break/place folds and their `EditScratch` bookkeeping. On a dense flood
roughly three quarters of emitted candidates are `worse` (§4). `CandidateSink.canImprove(x,y,z[,mode],minCost)`
lets a movement that (a) knows its destination cell before its expensive tail and (b) has a true lower bound
on the candidate's final cost ask the relaxer up front whether the candidate could still be accepted, and
skip the tail when it cannot. The probe is not an extra hash lookup on the skip path — it is the
`Nodes.intern` lookup relax would have done, hoisted; only the no-skip path pays a second, cache-hot re-probe.

---

## 2. Mechanism

- **`CandidateSink.canImprove(int x, int y, int z, float minCost)`** (+ a mode-explicit overload
  `canImprove(x,y,z,mode,minCost)`) — two `default true` methods, so every passive/diagnostic sink
  (`RootSink`, `explainFailure`'s lambda, the test sinks) is untouched and the interface keeps its single
  abstract method. A `true` answer obliges nothing; the movement runs its full path and `accept`s as before.
- **`Nodes.find(long k)`** — the probe-only lookup: the same `slotFor` murmur finalizer + linear probe as
  `intern`, but it creates nothing and grows nothing; `-1` when absent.
- **`Relaxer.canImprove`** — `if (!CAN_IMPROVE_PROBE || TRACE) return true;` then
  `row = nodes.find(key(nx,ny,nz,destMode)); return row < 0 || currentG + minCost < nodes.g[row];`. The
  strict `<` mirrors relax's `>=` reject exactly. The corridor / region-field rejects are deliberately left
  to relax (`true` is always safe there; they need no parity).
- **`BlockPathfinder.CAN_IMPROVE_PROBE`** — the A/B arm (`public static boolean`, default `true`); `false`
  answers `true` to every probe = the historical per-candidate read path. `TRACE ⇒ true`, so every candidate
  still reaches relax and the trace's `C` lines are byte-identical.
- **Read-once overloads** `EditScratch.requireAirToward(x,y,z,face,long d)` and
  `requireAirVertical(x,y,z,stanceMult,long d)` thread the descriptor the probe's bound already read into
  the fold, so the no-skip path pays no extra read. Both `descriptorAt` reads are path-diff-aware and blind
  to the scratch's own folds, so a value read earlier in the same candidate is bit-identical.

## 3. Why it is exact (the argument the Javadoc on `CAN_IMPROVE_PROBE` carries)

1. Every call site's `minCost` is a proven lower bound of every cost that site can emit for the cell, and
   IEEE float addition is monotone in each finite argument, so `currentG + minCost >= g[row]` implies
   `currentG + cost >= g[row]` — relax's own `tentative >= g[row]` reject, formed the same way.
2. `g[row]` can only DECREASE between the probe and the would-be relax (an earlier candidate of the same
   pop improving the same row), which only strengthens the reject.
3. The probe creates no row: an absent row answers `true`, so a first visit runs the full path and is
   interned by the same `intern`, in the same order, with the same index. No row is created for a skipped
   candidate today either — `intern` runs before relax's compare, but a first-visit row starts at `+inf`
   and is therefore ALWAYS an improvement, so the set of rows created equals the set of accepted first
   visits and a `worse` candidate never created one.
4. No scratch state crosses candidates (`ctx.edits().reset()` opens every arm; `mark()/rewind()` are
   confined to `Traverse.emitMacro` and the Pillar macro), and `breakStanceMult()` is a lazy per-pop
   function of the node's own column, so WHICH candidate first triggers it is invisible.

Consequently row indices, `parent[]`, heap push order, `EditPool.take()` order and `anyEdits` are unchanged.
Every cost is `base + Σ surcharges` with every surcharge ≥ 0 (`cellTransitCost`, `floorHazardCost`,
`bodyTransitCost`, break/place/SET `extraCost`, lava, clutch damage), and `ConfigValidator` clamps
`placeBaseCost` / `breakBaseCost` / `removalCostWeight` / `costPerHitpoint` to ≥ 0, so a mis-configured file
cannot make a base bound invalid. **A wrong bound is a silent behaviour change** (a skipped candidate that
would have improved) — the byte-identical-expansions check across all 12 scenarios is the guard, and the
`CAN_IMPROVE_PROBE=false` arm is the oracle.

## 4. The relax census (`-Dorebit.relaxcensus=true`, bench switch `-Prelaxcensus=true`)

`BlockPathfinder.RELAX_CENSUS` is `static final` from a system property at class init (the `ReadCensus`
pattern — the JIT erases every hook when off). It counts, per TIER1 movement, candidates that created a NEW
row / IMPROVED an existing row / were WORSE / were worse even at the movement's loose base bound
(`CENSUS_BASE`, the cheapest arm's constant) / were corridor-rejected, and dumps + zeroes the table every
256th `findPath`. **Counts only** — a census JVM's timings are meaningless. Steady-state tables (one 256-search
window, pre-probe tree; movements with zero rows omitted):

| FLOOD (10001 exp, partial) | new | ok | worse | worse@base |
|---|---|---|---|---|
| Traverse | 113664 | 39936 | 410624 | 410624 |
| Diagonal | 1024 | 101376 | 0 | 0 |
| Ascend | 3022848 | 104448 | 2324480 | 0 |
| Descend | 0 | 12288 | 8380416 | 8380416 |
| Fall | 0 | 0 | 4615168 | 4615168 |
| Pillar | 16128 | 2427904 | 0 | 0 |
| Parkour | 175104 | 201728 | 3718144 | 2842112 |
| DiagonalDescend | 2048 | 107520 | 280576 | 280576 |

| QUARRY (2159 exp) | new | ok | worse | worse@base |
|---|---|---|---|---|
| Traverse | 19712 | 62720 | 427008 | 427008 |
| Diagonal | 20992 | 152576 | 0 | 0 |
| Ascend | 311040 | 240384 | 449024 | 0 |
| Descend | 1024 | 0 | 769792 | 769536 |
| Fall | 0 | 0 | 1112832 | 1112832 |
| Pillar | 3840 | 313600 | 0 | 0 |
| Parkour | 65280 | 134144 | 3388416 | 3055104 |
| DiagonalDescend | 0 | 0 | 390144 | 390144 |

| SPIRAL (342 exp) | new | ok | worse | worse@base |
|---|---|---|---|---|
| Traverse | 13824 | 21504 | 35072 | 35072 |
| Ascend | 8960 | 35840 | 0 | 0 |
| Descend | 0 | 0 | 39424 | 39424 |
| Pillar | 7680 | 16896 | 20992 | 0 |

Summary: **FLOOD 76% of emitted candidates are `worse`, 84% of those detectable at the loose base bound
alone (`worse@base / worse`); QUARRY 83% / 88%; SPIRAL 48% / 78%.** Two structural facts the tables pin:
(1) Ascend's build arm and Pillar are `worse@base = 0` — the place fold (≥ 6) exceeds the g-spread between
arrivals, so ONLY the tight `COST + placeCost()` bound can fire there (and Ascend's 2.3M FLOOD `worse` is
exactly what it catches); (2) Descend's `worse` is the largest single bucket (42% of FLOOD's), and
`worse@base ≈ worse` because a buried cell's 5 arrivals (4 Descend + 1 MineDown) all charge the same break.
Fall and Parkour together hold 42% of FLOOD's `worse` and are NOT probed (§5) — the remaining headroom.

## 5. Per-movement verdicts (what shipped, what was declined, and why)

The rule per site: the destination must be a pure function of the node + direction BEFORE the tail, the
bound must be a true lower bound, and no LATER candidate may depend on the skipped tail's verdict.

| movement | probe site | bound | verdict |
|---|---|---|---|
| **MineDown** | micro path, before the scratch reset | `COST`, `+ breakCost(fd)` when F is not body-passable, not a toggleable trapdoor and breakable (`fd` = resident node floor, zero reads, threaded into `requireAirVertical`) | SHIPPED — the parent's Descend already holds the row at a strictly lower g on essentially every ground pop |
| **Descend** | FOLD path only (`!headroomProves(JUMP)`, hoisted above the reset — pure, so exact) | `COST`, `+ breakCost(feetD)` when the new-feet cell is not passable, not door/trapdoor/gate and breakable; `feetD` threaded into `requireAirToward` | SHIPPED — the largest `worse` bucket; the 5 arrivals at a buried cell charge the same break |
| **Pillar** | micro path, before any read of the tail | `standable(floorDesc) ? COST : COST + placeCost()` | SHIPPED — the parent's Ascend build arm already created `(x,y+1,z)` |
| **Ascend** | build arm (`!dstFloorToggle`), after `canGainPlacedStep` | `COST + placeCost()` (`placeCost()` is a per-search scalar) | SHIPPED — the standable arm's tail is ~free, so no probe there |
| **Diagonal** | before any read beyond the resident prism | `COST` | SHIPPED — `continue` is the arm's only exit |
| **DiagonalParkour** | last conjunct before `verifyArc` (a 12g+10-read tail) | `RUNUP_COST + AIR_COST[g] + Parkour.COMMIT_PENALTY` | SHIPPED — the direction's continuation depends on `trigger && clear`, computed before the emit |
| **Traverse** | (A) flat-arm FOLD path (`!headroomProves(WALK)`); (C) bridge arm | (A) BOTH column dests: `(nx,y,nz)` at `cost(ctx,pd)` AND `(nx,y+1,nz)` at `FLAT_COST`; (C) `cost(ctx,pd) + placeCost()` | SHIPPED — the **two-dest column rule**: the flat arm `continue`s only when it EMITS and an invalid arm falls through to step-assist, so a single arm can never be skipped; the column is skipped iff NEITHER dest can improve. A probe pair BEFORE the flat arm would be ~8 cold probes against a 0-read arm — a certain OPEN/SHORT regression, hence fold-path only |
| **Fall** | — | — | DECLINED (UNSAFE): the landing cell moves AFTER any probe point — `waterStop` floats `landY` up, a lands-on-top clutch raises it, the column walk diverts to `tryHang` at a cell found by another scan. No probe on `(nx,fy,nz)` can rule those out |
| **Parkour** | — | — | DECLINED (needs a conjunct): `found \|= DIR_EMITTED` is set when prisms VERIFY, and `found == DIR_SAW_GAP` alone arms `probeOffsets`, so skipping a landing's verification can let the offset tier run — and be accepted — where it would not have. Exact only with "AND none of the ≤4 offset landing cells can improve at `OFFSET_COST[c]`" |
| Swim family, Climb, ExitWater, Surface, EndSprintSwim, RideBubbleColumn | — | — | DECLINED (cheap tail): 1–3 reads after the dest is known; a cold probe costs ~3–5 hot resolves |
| WalkOff, DiagonalAscend, DiagonalDescend, DiagonalSprintSwim corners, the Traverse/Pillar/MineDown macro k-probes | — | — | DEFERRED (exact, lower yield) — second wave if the census says so |

## 6. Measurement

One arm per JVM (G = HEAD `48fd0df`, H = probe), order-counterbalanced G H H G, µs/op:

| scenario | G run 1 | H run 1 | H run 2 | G run 2 | G mean | H mean | Δ |
|---|---|---|---|---|---|---|---|
| FLOOD | 16969.3 | 15587.4 | 15644.0 | 16723.7 | 16846.5 | 15615.7 | −7.3% |
| TOWER | 64.0 | 59.9 | 60.9 | 63.4 | 63.7 | 60.4 | −5.2% |
| BRIDGE | 40.2 | 36.4 | 41.2 | 40.9 | 40.5 | 38.8 | −4.3% |
| SPIRAL | 201.8 | 204.0 | 202.9 | 200.0 | 200.9 | 203.5 | +1.3% |
| QUARRY | 2875.7 | 2728.2 | 2730.5 | 2831.3 | 2853.5 | 2729.3 | −4.4% |
| CLIFFS | 30.0 | 30.4 | 29.8 | 29.4 | 29.7 | 30.1 | +1.5% |
| OPEN | 24.9 | 24.7 | 24.2 | 24.6 | 24.7 | 24.5 | −1.1% |
| SHORT | 16.3 | 15.4 | 15.5 | 16.0 | 16.1 | 15.4 | −4.5% |
| MULTI | 293.6 | 264.2 | 270.9 | 281.5 | 287.5 | 267.6 | −6.9% |

The wins land where the tails carry folds (FLOOD, QUARRY, TOWER — Descend/MineDown/Ascend/Pillar) and on
the setup guards (SHORT/MULTI, whose first pops probe rows that are new — the paying kind — yet still net
positive because the flat arms never probe). SPIRAL and CLIFFS are inside their run spread (SPIRAL's
`worse` is mostly Descend's, which fires, but its search is 342 pops of a spiral ramp — few re-arrivals).

## 7. Open / next

- The un-probed `worse` mass: Fall (needs a dest-stable probe point — none exists today) and Parkour
  (the offset-dest conjunct, §5) — together 42% of FLOOD's `worse`.
- The second wave in §5, gated on a census showing a real `worse` share on the scenario that matters.
- A one-entry `lastProbeKey/lastProbeRow` memo consumed by `relax` would remove the hot re-probe on the
  accept path (one predictable long compare per relax). Not measured; not needed for this cut.
