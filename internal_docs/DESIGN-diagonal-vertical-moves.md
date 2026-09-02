# DESIGN — DiagonalAscend + DiagonalDescend (the dry 3-axis moves) + vertex-gate fidelity (CONDENSED)

**Status: SHIPPED 2026-08-29** (owner acceptance O5), amended 2026-08-31 (the arc rule, below).
Companion to `DESIGN-region-corner-crossing-v2.md` §2.1, which named these as the fast-follows that
make the 3-axis vertex chain real.

**Verification:** unit 1175/0 → **1189/0**; parkour **112/112** — `diagstair` (7 forced
DiagonalAscends), `diagstair2x`, `diagdescend` and the 3-axis vertex pin `regioncornerXYZ` all PASS;
both prior region pins hold; full nine-family sweep at baseline; 3-reviewer adversarial pass, no
blockers/majors.

**Perf (owner-accepted, O5 — 3 paired counterbalanced A/B rounds + pinned fresh-JVM confirmations):**
ground scenarios ~+4–8%/node (the price of two always-on `candidates()` per standing pop; a
DiagonalDescend probe reorder cut CLIFFS +14% → ~+6% and zeroed SETUP), SPIRAL +10–16% (live
diagonal-vertical geometry — legitimate branching), swim family noise (pinned: SWIM1X1 +0.6%,
SWIMPOOL −2.6% — the forks=0 cross-scenario JIT-layout phantom), region tier ≤±2% except ZERO_CAP
+4.4% (no-place only). **In the perf model's currency the ~2 µs/node upper band becomes ~2.1–2.2 µs.**

**Where the code lives now:** `blockpathfinder/movements/DiagonalAscend` + `DiagonalDescend` (each
class doc carries its own mechanism) · `blockpathfinder/MovementRegistry` (both appended at the END
of `TIER1`) · `regionpathfinder/RegionPathfinder.edgeRouteExists` (the D7 two-leg test inside
`vertexPreconditions`) · `ParkourCourse` (the four movement cards) ·
`scripts/run-vinebridge.ps1 -Variant vineup` (the arc-rule card).

---

## Owner rulings (2026-08-29)

| # | Ruling |
|---|---|
| O1 | The vertex gate's conservative edge arm was a wrong deviation — the design intended 3-axis moves as imminent, so vertex connectivity gets full §4.1 precondition-3 fidelity in this arc |
| O2 | **No folded edits** on either move: grid-aligned edits are per-axis by necessity, and per-axis editing is `Ascend`+`Traverse`'s job. Geometry is a precondition; a changed world is the envelope's business (the `Diagonal` doctrine) |
| O3 | Emission windows mirror `Ascend`'s ownership carve-outs: `DiagonalAscend` emits only for `STEP_ASSIST_MAX_RISE < rise ≤ JUMP_RISE` (double emission is only waste, not a correctness threat — avoid it anyway) |
| O4 | `DiagonalDescend` mirrors **`Descend`'s** servo shape (controlled step-down, projected-stop braking via `arriveOnTarget`), NOT `WalkOff` — WalkOff is the honey-gap edge case with weird history |
| O5 | **Perf cost ACCEPTED, ship**: "the perf cost is acceptable — plus I'm about to begin an arc to improve perf drastically." The remaining cost is genuine candidate evaluation (1-resolve rejects per direction are in place; the section-prefilter-bit lever is off the table per the standing no-anyX ruling) |

## Orchestrator decisions within those rulings (D1–D8)

| # | Decision |
|---|---|
| D1 | **Cost = `Traverse.FLAT_COST · √2` ≈ 6.552 for BOTH moves** ("a diagonal walk step whose jump/drop overlaps the motion"). The octile's 3-axis term is `FLAT·√3` ≈ 8.02, so h mildly OVER-estimates these steps — the SAME relationship cardinal `Ascend` (4.633) already has to its 2-axis octile term (6.55), and deliberate per the heuristic's own doctrine ("verticality carries no special penalty… base cost = a walk step"; the search is weighted/greedy by design) |
| D2 | **DiagonalAscend corner-column sweep = `y+1..y+3`, strict passable** — mirrors `Ascend`'s `HEADROOM_JUMP` bar and its truncated-apex sufficiency argument (a y+4 ceiling caps feet at +1.2, still ≥ +1.0; the apex head pokes 0.05 into y+4, which cardinal Ascend already accepts over its own columns). **`DiagonalParkour`'s `y+1..y+4` is the BALLISTIC-gap contrast** (full apex mid-gap at sprint speed) and deliberately NOT copied. Corner cells priced at the full per-cell rate, Diagonal-style |
| D3 | **DiagonalDescend sweep = flat `Diagonal`'s corner rule at the start level (`y+1, y+2`)** + `Descend`'s dest-column gates; `commitsAcrossArrival` stays false (Descend precedent) |
| D4 | **The `dy=+1, rise ≤ 9` diagonal remains UNOWNED** (e.g. full block → slab-one-up diagonally, rise 8): cardinal `Ascend` defers that band to Traverse's step-assist, but no diagonal move emits it — a pre-existing hole (never routable before either), documented, not closed |
| D5 | **No same-level jump arm, no trapdoor arm, no build arm** on the new moves (v1) — those are the edit-folding families O2 excludes; the plate-takeoff same-level nicety can follow if a card ever wants it |
| D6 | **Registry: append both at the END of `TIER1`** (order = cost-tie priority; appending is the registry's own stated safe form) |
| D7 | **Vertex edge-gate fidelity = the two-leg test.** Corrected geometry: A→E is itself a 2-axis corner, not a face hop. Reject the vertex iff for some edge region E there is a fragment `fe` with (i) `fe` qualifying as the D-side of the corner-2 A→E (`cornerFragQualifiesD` with the matching axis pair — corner-touch evidence, no footprint overlap, exactly as corner-2 tests it) AND (ii) `fe` offering a gate-passing face route into D (mirror `faceRouteExists`' arms with E as source: unbuilt-D ⇒ routable; uniform-D arms incl. the `f != 2` air-gate exemption and `canBreak` fallbacks; MIXED-D via `touchesFace(opp)` + type gate + `footprintsOverlap` against ANY `fd`). Uniform/unbuilt E: no record ⇒ no corner-2 into E ⇒ **E contributes NO rejection** — this deliberately drops the old gate's uniform-WATER auto-reject (a water E with no face access is locally unreachable, so it cannot substitute for the vertex; the reachable-water case is covered by the face arm). **Two-leg over one-leg because the owner's complaint was OVER-rejection**; it stays an under-approximation of full routability (E→D via a further intermediate is uncovered), acceptable for an economy gate |
| D8 | **Course fixtures that DiagonalAscend would bypass get substrate fixes, not looser assertions** (the don't-weaken-the-model-for-an-outdated-test rule): `ascvine.pin`/`ascvine.face` and `diagvine.top` — close the bypass in the GEOMETRY so each card keeps pinning what it pins |

## Mechanism (the contract; each class doc carries the detail)

**DiagonalAscend** (`(±1,+1,±1)`, STANDING↔STANDING): Ascend's takeoff gates verbatim
(`MODE_STANDING`, `jumpHeight() ≥ 1`, `reducesJump`, `noJumpFromBody`, `solidFooting`) plus source
`HEADROOM_JUMP` as a **REFUSAL** (`!srcClear ⇒ continue` — O2 forbids the `requireAir` fold). Dest
floor at `y+1` must be **ALREADY standable** (D5); rise window per O3 with `sTop` directional on a
stair start; both corner columns swept per D2, descriptors read once and re-used for pricing; cost in
the **non-folding Diagonal form** throughout. `plan()` = Ascend's BUILD-less CLIMB shape
(`arrestCarryFrom`, held jump gated `footY < landFootY` — the vine-elevator discriminator —
`launched[]`-armed `resetWhen`, grounded-gated `reached`), `failWhen` = Ascend's height bands ×
Diagonal's 2×2 column admit with the face-press allowance on non-start columns.

**DiagonalDescend** (`(±1,−1,±1)`): Descend's candidates mirrored diagonally + the D3 sweep; `plan()`
= Descend's phase shape (full-drive CLEAR, `arriveOnTarget` projected-stop STEP, settled-not-grounded
done) with the 2×2 admit and Descend's lip-transit band; **no needs** (O2).

**Vertex gate**: `edgeRegionLooksRoutable` replaced by the D7 two-leg test — a **single definition
site**, so all three evaluation sites inherit it; per-precondition stats unchanged.

**Movement cards** (all `Template.OFFSET` — REACH fills corner cell A and voids diagonal forcing, the
DIAG_TOP-documented trap): `diagstair.walkin` (base (−64,32), rd=(1,1), jd=(1,7,1), stairBase=0 — **no
region boundary anywhere**; 7 forced DiagonalAscends) · `diagstair2x.walkin` (base (−39,32),
stairBase=3, jd=(1,10,1) — X+Y corner-2 on the final step only) · **`regioncornerXYZ.walkin`** (base
(−39,−23), stairBase=3, jd=(1,10,1): takeoff (−33,159,−17) rx −3/ry 13/rz −2 → landing (−32,160,−16)
rx −2/ry 14/rz −1 — **all three axes cross on the one step, none elsewhere**; the vertex-chain pin) ·
`diagdescend.walkin` (descendRunway rd=(1,1) + flat diagonal jd=(1,0,1) — one forced DiagonalDescend
chained into a diagonal jump; a full stairDown branch is future work).

## Amendment 2026-08-31 — the arc rule applies to DiagonalAscend (owner-ratified)

The v1 design ported cardinal Ascend's TAKEOFF gates but **not the 2026-07-31 arc rule**
(`MovementContext.arcPassable`: a jump arc must not fly through a climbable) to the swept cells.
Convicted on the 2026-08-30 flagship at (207,118,297): a vine in the landing feet cell arrests the arc
at touchdown, the drive's held jump becomes vanilla's climb, and the bot rides the curtain top in a
**permanent never-grounded hover** — silent, because the envelope gates on grounded/water/lava.
Deterministic card: `run-vinebridge.ps1 -Variant vineup` (9 cuts; the race needs cruise carry
cross-axis against the step, an intermediate-waypoint landing, and a bare crossed corner).

Fix: corner cells c1–c6 → `arcPassable` (**mask widening, zero new reads**); the landing FEET cell is
always arc-checked when built (the headroom bit is passability-aligned and climb-blind); the landing
HEAD keeps the flags fast path (Parkour's landing-body idiom — `onClimbable` is a feet-block test);
**UNBUILT stays optimistic**. Vined diagonals compose from the vetted vocabulary instead (Traverse-in
/ Climb-up / Traverse-out) — the vineup card's cuts 4/6/8 show the planner finding those routes
whenever the cells offer them. **`DiagonalDescend` is NOT arc-gated**: it is a walk-off, not a jump,
and inherits Descend's deliberate settled-on-climbable handling.

## Known residuals

- **D4's unowned `dy=+1, rise ≤ 9` diagonal band** — pre-existing, never routable before either.
- The descending-staircase `buildTile` branch — deferred.
- **DiagonalDescend's corner cell at START-FLOOR level is unswept and unpriced** (review 2026-08-29):
  on an off-centre crossing the descending feet can transit `(nx,y,z)`/`(x,y,nz)`. Verified BENIGN for
  clearance (a solid there is landable support inside the envelope's corner band; `arrestCarryFrom`
  containment makes corner-only free-fall unreachable), but **a passable hazard there is transited
  unpriced** — a one-cell search-preference error, accepted v1, documented at the sweep site.
- **An isolated vine curtain reachable ONLY by jumping into it has no route post-arc-rule** (logged
  open) — would need a diagonal/lateral jump-grab Climb edge, built only if terrain demands it.
- **A pre-existing positional degeneracy** exposed by the slowstep incident (registration-order base
  shift), confirmed corner-free from the failing run's log (zero corner ids, all face hops, and a
  FAIL-exhausted block search that strictly-additive candidates cannot un-fail): a no-place bot whose
  takeoff cell sits on a region's first column (x ≡ 0 mod 16) near a V-approach window FAIL-exhausts
  and cycles V-approach hop identities through the blacklist (the key is wider than `(region,frag)`,
  so one physical crossing consumes several repair generations) before an honest give-up. Registered
  in the open-bugs register; not chased in this arc.
- **The `vinebridge` harness JVM never exits** after a run (open, 2026-09-01) — kill it manually.
- Roster staleness: SUBSYSTEMS/MOVEMENT-DESIGN and CLAUDE.md still say "18" movements; CLAUDE.md is
  owner-maintained — flagged, not edited. `MovementRegistry.TIER1` is the source of truth and, per the
  no-hardcoded-counts rule, should be read there rather than quoted.
