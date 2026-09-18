# DESIGN — Depth-byte rework (`DEEP_4`/`JUMP_CLEAR`/`SUBMERGED`) and water-scoped surface-area flood control

> **STATUS UPDATE 2026-09-18 (overnight implementation, branch `water-surface-flood`; full record in
> `PERF-ARC-STATUS.md` §15).** Gates 1–3 are BUILT and byte-identical on all 22 JMH fixtures (trace oracle,
> every arm); their timings are in §15. **Gate 4 is REFUTED on both of its claims** and must not ship as
> written: (a) the suppression rule is UNSOUND — a cell in front of a hole in a wall is "interior" (the hole
> is water) while the only step through is cardinal and h-increasing, so a sealed room with its opening on
> the goal's far side is proven unreachable; the lidded pocket (RISE needs feet+3 clear, the bit looks one
> up), the chimney junction with a level/below goal, and the flowing-water-head pose fail the same way;
> cardinal-only, 26-neighbour and destination-interior narrowings all still fail, and the one fuzz-clean
> variant (both endpoints in FULL amount-8 water) has no completeness proof and unbounded suboptimality;
> (b) it is INEFFECTIVE on the pathology it targets — on the new `COAST` fixture the flood is made of
> h-DECREASING expansions (every water cell goal-ward of the beach face, which is a shell wall at every
> depth), so ON and OFF both exhaust 40,001 pops. The premise in §0/§4 that the wasted expansions are
> h-increasing was wrong. The code is parked on branch `wsf-g4` behind `WATER_FLOOD_SUPPRESS=false` with the
> counterexamples pinned in `WaterFloodSuppressionTest`; the `SHELL` bit (gate 3) is maintained but unread.
> §3's polarity/mechanism was also changed at build time (stored inverted as `SHELL`, a gather at water
> cells — see `PERF-ARC-STATUS.md` §15 for why the literal "non-fluid scatters 0" was not built).

**Status: DRAFT / UNRATIFIED. Nothing implemented, nothing measured.** Written 2026-09-17 as a pickup
document for a fresh context window. Four gated stages sharing one resource (the parallel depth byte's
spare bits); each stage is built, JMH A/B'd per the CLAUDE.md perf process (paired interleaved runs, ≥3%
targeted win, ~~no scenario regression~~, tests green), and reported before the next stage starts. A failed
gate is a STOP, not a reason to speculatively continue into stages that assumed it would land.

NOTE: "no scenario regression" is the GENERAL rule of thumb, but for gate 1 we're willing to accept a small
regression. Details below in section 1 ("Gate 1 - DEEP_4")

Supersedes nothing; extends `internal_docs/DESIGN-jump-clear-bit.md` (still DRAFT/UNRATIFIED itself, R1–R5
open) by sequencing it behind a depth-nibble change that doc did not assume, and adds the two new bits
(`SUBMERGED`, `DEEP_4` in place of the exact-count nibble) plus the actual flood-control consumer that
motivated the whole arc.

---

## 0. Why this exists

`PERF-ARC-STATUS.md` §1 item 3 names "block-tier surface-area flood control" as one of the owner's four
perf-arc parts, gated on "no node-count work beyond the ratified surface-area design, and that only with
full admissibility proof" (owner ruling, 2026-09-04). Two earlier attempts at the general (land) version of
this are already DEFERRED with real, measured reasons: [[cheap-flood-futility-proof]] (#5 — even a fully
stripped movement-predicate recon only bought ~3.3× per-cell, not the 10–100× hoped for, because per-cell
cost is dominated by movement evaluation, not search bookkeeping — Parkour's envelope enumeration, Fall's
down-scan) and [[capability-aware-flood-intent]] (#6 — sound in principle, but a real project blocked on
making the region tier directed end-to-end for one-way `Fall` edges; explicitly "do not build eagerly").

A 2026-09-17 design conversation found that **water is a structurally different, much easier case** than
general land flooding, for reasons that don't apply to #5/#6:

1. `Swim`/`SprintSwim`'s lateral and sink moves are an **exact** match for plain 6-connected fluid-cell
   adjacency — no movement-predicate evaluation needed, unlike #5's bottleneck (the "is this cell fluid"
   test is a single resident bit, not an envelope/down-scan). Only `Swim`'s RISE candidate needs one extra
   cheap check (`bodyClear(x,y+3,z)`, headroom two cells up) that pure adjacency can't see — moot for the
   design below, since no separate connectivity proof is ever computed (see §5).
2. `DiagonalSprintSwim` is real and makes the swim graph fully **26-connected** (the 6 `Swim`/`SprintSwim`
   faces + 12 edges + 8 corners it owns), however it does not have any influence on the actual connectivity
   of the graph. A diagonal move requires that its orthogonal pass-through cells be empty. As a result,
   the moves serves only as a more optimal way to reach the same target node (faster, less distance) but
   plays no role in determining correctness of a route.
3. Any obstruction that would force a genuine "must move away from goal" detour (an oxbow lake's far bend,
   a submerged pillar, a trapdoor sitting mid-lake) is *itself non-water*, so the cells around it are
   automatically shell cells (touching a non-water neighbor) — the land case's worst failure mode, an escape
   hiding in the interior with no local signal (see the parkour-via-staircase counterexample in
   [[surface-area-flood-escape-examples]]), cannot occur in water: anything that isn't fluid is
   unconditionally part of the boundary by construction.

The mechanism settled on (§5) is deliberately **not** a flood-fill, BFS, or separate connectivity proof —
those were considered and rejected as unnecessarily expensive/complex earlier in the same conversation. It
is a one-line candidate-emission filter riding a single new resident bit.

---

## 1. Gate 1 — replace the depth nibble's exact count with `DEEP_4`

**Today:** `TraversalGrid`'s parallel depth byte, low nibble = `floorGap` — 0–13 exact distance to the first
standable cell below, 14 = `DEPTH_SAT` (nothing standable within 14), 15 = `UNKNOWN`. High nibble = `runUp`,
untouched by this gate.

**Why this is believed safe to gut, not just believed possible:** the 2026-09-03 per-job ablation
(`PERF-ARC-STATUS.md` §6.2c) already measured this exact 4-bit field's three conceptual jobs separately
(JMH, four arms, order-reversed, over GAPS/FLOOD/TOWER/CLIFFS/PLUNGE/CUSHION): **job 2 (the exact 1–13
count) never wins anywhere** — it only removes a duplicate `packedAt` pass the verify-walk pays regardless.
**Job 3 (the binary "nothing within N" cap) gives real, depth-dependent wins**: GAPS −13.31%, PLUNGE
−6.16%, CUSHION −4.90%, at N=14. The doc's own conclusion: *"the nibble optimises the wrong thing."* This
gate is the same shape of change (collapse the exact count to one boundary test) at a smaller N, plus a
second use for the same bit.

**The owner's two refinements to fold in:**
- **Smaller N raises the hit rate.** `DEEP_14` only pays off on columns ≥14 deep; most columns aren't. A
  smaller cap (proposed: 4) is more often actionable, and can be **iteratively re-probed** — check at `y`,
  and if set, jump the scan to `y−4` and re-check, `y−8`, `y−12`, … — trading one big guaranteed skip for
  several smaller ones with a much higher per-hop hit rate. **Open, needs its own measurement, not assumed:
  is iterated `DEEP_4` actually cheaper in aggregate than single-shot `DEEP_14` on deep columns**, or does
  per-hop overhead eat the higher hit rate? Gate 1's JMH matrix should include: today's 4-bit exact nibble
  (baseline) / single-shot `DEEP_14` (already measured, the job-3 reference) / single-shot `DEEP_4` /
  iterated `DEEP_4`.
- **`DEEP_4` does double duty as a mortal-fall-damage proxy.** Vanilla fall damage starts at 4 blocks — so a
  clear `DEEP_4` bit is simultaneously "this scan can skip 4" and "this landing, if taken, is guaranteed to
  price extra cost for a mortal bot," usable as a cheap pre-scan filter before the real damage-cost
  computation runs. Not yet scoped which consumer(s) would read it this second way — not required for the
  gate to land, but a follow-up after this entire arc.

**Regression Note:** For a fall that is 5-14 blocks, DEEP_4 will do 2+ checks where DEEP_14 (or the existing
depth nibble) only does one. That's a real candidate for a minor regression. Eliminating the high-fidelity
4-bit value and replacing it with a single bit with iterated hops could lead to a 1-5% regression in
the short term. However we expect this regression to be more than compensated by the JUMP_CLEAR bit (Gate 2),
so if a regression is not outrageous then the value of freeing three bits in our data structure should
be worth continuing.

**Consumers to re-point** (per `DESIGN-jump-clear-bit.md` §3.4, all currently keyed off the nibble):
`Fall` jobs 1/2/3, `WalkOff` (`fg==0` reject, unaffected — that's `STANDABLE_BELOW`, a separate bit, see
§3), `Parkour.NIBBLE_DOWNSCAN` (`fg >= capsDrop`, `capsDrop = min(3, maxFallDistance)` — already wants a
shallow answer close to `DEEP_4`, not the `DEEP_14` proxy `DESIGN-jump-clear-bit.md` R2 treats as a
compromise), `Climb.NIBBLE_GUARD` (`fg<=1`, shallow, unaffected by the deep-end change).

**Gate criteria:** real win on the fixtures job 3 already won (GAPS/PLUNGE/CUSHION) plus CLIFFS/FLOOD
(§6.2a), zero regression on SHORT/MULTI, `DepthIdentityTest`/`ScatterIdentityTest`-equivalent byte-identical
emission where the design claims fast-path-accept semantics, full `PatchStormBenchmark` suite within its
bar (§4.3's existing ≤+5%/≤+8% figures are the reference scale, not a hard carry-over — re-measure).

---

## 2. Gate 2 — `JUMP_CLEAR`

Adopt `internal_docs/DESIGN-jump-clear-bit.md` as the reference design — **do not re-derive it**, but do
**re-derive its §3.2 byte-layout table against gate 1's actual result**, not against the `DEEP_14` baseline
it was written against. That doc's R1–R5 open rulings (byte layout, bit-3 spend, Climb guard fallback,
cobweb ruling, `softLandingScanLimit` sequencing) are prerequisites for this gate, not optional reading.

Owner's back-of-envelope, stated for the record and to be checked, not assumed (ignoring diagonal parkour):
**per cardinal direction**, today's prism scan checks 4 cells OUT (the gap columns) × 4 cells UP (the
vertical clearance at each one) = 16 cell-reads, × 4 cardinal directions = **64 cells total**. `JUMP_CLEAR`
replaces each out-column's 4-cell vertical check with one bit read, so the after-state is 4 reads per
direction × 4 directions = **16 cells total**. Savings: 64 − 16 = 48 cells, × an assumed ~1.5 ns/read =
**~72 ns/pop**, which against the arc's own §14 ns/pop figures (CLIFFS ~450, FLOOD ~1500) would be ~16% off
the fastest scenario and ~5% off the slowest. Treat as a rough sanity bound, not a target — the actual
number depends on how often the prism is even demanded (§2.1 of the design doc: "an EMIT-path bit, not a
flat-pop bit" — the canonical flat pop never reaches it).

**Gate criteria:** real win on GAPS/QUARRY (the design doc's own named emit-path fixtures), zero regression
SHORT/MULTI, byte-identical expansions (the design's own "every arc consumer is a fast-path ACCEPT with
today's fallback" contract, §5).

---

## 3. Gate 3 — `SUBMERGED`

**Definition (v1, deliberately narrow):** a water cell whose all 6 orthogonal neighbors are also water — an
"interior water" test. **Not derivable from the existing `HAS_FLUID_NEIGHBOR` bit** — that bit is set when
*at least one* neighbor is fluid (a dilation of the fluid set outward, used for the break-flood-risk
prefilter), which is nearly the opposite predicate; a water cell touching 3 water + 3 solid neighbors sets
`HAS_FLUID_NEIGHBOR` too, so it carries no information about whether all 6 are fluid.

**Build mechanism (owner's proposal this session, the sound direction):** assume submerged (bit = 1) by
default; any *non-fluid* cell scatters a 0/not-submerged claim to its 6 neighbors. This is the correct
polarity because it works incrementally under edits (placing a block only ever needs to clear the bit on
its neighbors, never needs to re-derive a positive claim that depends on all 6 neighbors already being
known) — and it is not a new technique, it's a third instance of the exact scatter pattern already proven
by `HAS_FLUID_NEIGHBOR` and `RISKS_GRAVITY`'s half B (`NavFlags.java`: same `SIX`-offset table, build-time
scatter in `NavSectionBuilder`, patch-time gather, cross-chunk closure via `EdgeScatter`). Follow that
template, not a new one.

**Future extension, explicitly out of scope for this gate:** generalizing past water to "any cheap-to-
transit medium" (leaves, other fast-break blocks) for a broader surface-area-flood use case. Note it, don't
build it here.

**Gate criteria — deliberately does NOT require a search-time win yet.** The question for this gate is
narrower: does the bit's build-time scatter and patch-time gather/`EdgeScatter` maintenance cost meaningfully
hurt NavGrid build or patch time? Measure against `PatchStormBenchmark`'s existing bar (SCATTER/DIG/
TOGGLE/SEAM, ≤+10% standing threshold used elsewhere in this arc). Gate 4 is where the search-time payoff
gets proven.

---

## 4. Gate 4 — water-scoped surface-area flood suppression

**Mechanism (agreed this session — this is the whole point of the arc, and it is NOT a flood-fill, BFS, or
separate connectivity proof):** at candidate-emission time, suppress a water move whose source node has
`SUBMERGED` set (all 6 neighbors water) **and** whose destination increases h. A node with `SUBMERGED` clear
(touches ≥1 non-water cell — any shell cell) is **never** suppressed, regardless of h.

**Soundness argument (to be written up formally as part of this gate — the arc's own ruling requires a full
admissibility proof before any node-count-reducing prune, not just an A/B win):**
- Any obstruction that forces a genuine h-increasing detour is itself non-water; cells adjacent to it are
  shell cells (`SUBMERGED` clear) and are never suppressed. This is why the oxbow-lake case (must move away
  from goal at the loop's far bend) and the submerged-pillar case (must detour around an obstruction) both
  resolve correctly — the necessary detour route hugs a non-water surface at exactly the point it needs to,
  by construction, not by any special-case handling.
- A goal inside water, or inside an otherwise-isolated submerged structure, needs no separate handling
  either: a direct h-reducing approach toward it is never suppressed by this rule regardless of interior-
  ness, so there is no missed-escape failure mode symmetric to the land case's hidden-interior-escape
  problem (see [[surface-area-flood-escape-examples]] for why that problem is real on land and does not
  recur here).
- `Swim`'s RISE headroom nuance (§0.1) does not need resolving for this design: since no connectivity proof
  is computed, an unrealizable RISE simply fails its own real movement-predicate check as it does today —
  this rule never claims a RISE is possible, it only ever declines to *emit* moves that wouldn't help even
  if realizable.
- **OPEN, NOT PROVEN — does `DiagonalSprintSwim`'s 26-connectivity (§0.2) break the argument above?** That
  argument implicitly assumed only cardinal movement, where "touches the obstruction" and "is orthogonally
  adjacent to it" are the same thing. A diagonal/corner move can approach an obstruction along a path that's
  never orthogonally adjacent to it — only diagonally — which `SUBMERGED` (defined on the 6 orthogonal
  neighbors only) would not see, so a node the bit still calls interior could in principle have a
  genuinely-necessary h-increasing diagonal escape wrongly suppressed. **Tentative, UNVERIFIED reasoning
  that the risk is bounded, not a proof:** `DiagonalSprintSwim`'s own corner-clearance rule (every swept
  orthogonal sub-cell must be water) means a bot generally cannot slip diagonally past even a single-cell
  obstruction without either (a) being forced through a sub-cell that IS orthogonally adjacent to it — a
  shell cell, never suppressed — or (b) routing far enough away that the detour's h cost is negligible
  rather than the large excursion this design actually targets. This has only been sketched, not proven, and
  is the single biggest hole in this design's claim to a "full admissibility proof." Close it before Gate 4
  ships — either with a real proof, a constructed counterexample, or an explicit scope narrowing (e.g.
  suppression applies only to cardinal `SprintSwim`/`Swim` candidates, never to `DiagonalSprintSwim` ones,
  until this is resolved).

**New JMH fixture needed (owner's "part 3.5" — build before or alongside this gate's measurement, not
after).** None of the existing `PathfinderBenchmark` scenarios (`TOWER OPEN UPOVER_OPEN UPOVER_WALL SHORT
MULTI FLOOD CLIFFS BRIDGE SPIRAL SETUP SETUP_MACRO SWIMPOOL SWIM1X1 SHORELINE`, plus the newer
`GAPS`/`QUARRY`/`LATTICE`) is shaped like the real-world pathology this gate targets — a large, genuinely
useless body of water between a mortal bot and a cheap land route. The closest real evidence is the 09-01
flagship census (`PERF-ARC-STATUS.md` §3.2/§4): 27 of 29 cap-hit searches, 83.7% of the whole run's node
budget, burned in one four-minute water crossing. Proposed shape: a coastal cliff with a staircase/ramp
~50 blocks along the shore, open ocean directly on the straight line toward the goal, sized so the
unfixed search actually exhausts a meaningful node/time budget (not just registers as noise) — matching the
"cliff with a staircase 50 blocks to the left and an ocean behind us" framing from this session.

**Gate criteria:** real win on the new fixture; zero regression on the existing water fixtures
(`SWIMPOOL`/`SWIM1X1`/`SHORELINE`) — this must not change behavior where there's no genuine flood to prune;
zero regression `SHORT`/`MULTI`; no behavior change on any fixture where the goal is actually in water.

---

## 5. Parked, not part of this plan

- **`WET_2DEEP`** (fluid-aware `HEADROOM` variant, `PERF-ARC-STATUS.md` §7.4/`DESIGN-jump-clear-bit.md` R2)
  — only collapses a single feet+head probe to one read, versus `JUMP_CLEAR`'s 4→1, `DEEP_4`'s 4→1(ish), and
  `SUBMERGED`'s 6→1. Session verdict: probably not worth a bit on that value density. Leave the byte's last
  free bit open rather than spend it here pre-emptively.
- **General (land) surface-area flood control.** Not solved by this plan and not attempted by it. Water
  works because of the three structural properties in §0; general terrain has none of them (an escape can
  sit inside an otherwise-uniform cuboid, reachable only via a multi-cell parkour jump from a completely
  different, non-adjacent point — see [[surface-area-flood-escape-examples]]). Do not generalize this
  design past water without solving that problem on its own terms first.

---

## 6. Open rulings before implementation starts

- [ ] `DESIGN-jump-clear-bit.md` R1–R5 (byte layout, bit-3 spend, Climb guard fallback, cobweb ruling,
      `softLandingScanLimit` sequencing) — gate 2 depends on at least R1–R3, and R1 needs re-deriving against
      gate 1's actual shape rather than the `DEEP_14` baseline it was written against.
- [ ] Iterated vs. single-shot `DEEP_4` (§1) — genuinely open, needs its own JMH comparison.
- [ ] `DEEP_4`'s second use as a mortal-fall-damage proxy (§1) — which consumer(s), if any, read it that way;
      not required for gate 1 to land, but should be scoped before it's forgotten.
- [ ] Exact final byte layout / which bit (if any) ends up free — depends on gate 1's actual bit count, not
      assumed up front; re-derive after gate 1, don't carry forward today's guess.
- [ ] Gate 4's new JMH fixture — build and review before or alongside gate 4's measurement pass.
- [ ] **Gate 4's diagonal-corner soundness gap (§4)** — whether `DiagonalSprintSwim`'s 26-connectivity can
      hide a genuinely-necessary escape from a `SUBMERGED`-flagged node (the bit only tests 6 orthogonal
      neighbors). Currently only a sketched, unverified argument that the risk is bounded — needs a real
      proof, a counterexample, or a scope narrowing before Gate 4 ships. This is the biggest open hole in the
      admissibility case the arc's own ruling requires.

## References

`internal_docs/DESIGN-jump-clear-bit.md` · `internal_docs/PERF-ARC-STATUS.md` §1/§6.2c/§7.4/§14 ·
`internal_docs/DESIGN-longfall.md` (refuted sibling — different mechanism, same `Fall`/floorGap territory) ·
memory `[[surface-area-flood-escape-examples]]` · memory `[[cheap-flood-futility-proof]]` (#5) · memory
`[[capability-aware-flood-intent]]` (#6) · `NavFlags.java` (the `HAS_FLUID_NEIGHBOR`/`RISKS_GRAVITY`
scatter/gather template `SUBMERGED` should follow) · `Swim.java`/`SprintSwim.java` (movement predicates this
whole plan is grounded in).
