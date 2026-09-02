# DESIGN — async step-transition safety (the "mid-air adoption" ruling) — CONDENSED

**Status: SHIPPED 2026-07-31**, then **partly superseded 2026-08-20**. §2's `Ascend.reached`
grounded-gate is live and load-bearing. §3's follower CAUTION GATE is **DELETED** — subsumed by
`DESIGN-replan-handoff.md` §11's uniform seam truncation + SEAM-PAUSE hold, which prevents the cursor
entering seam+1 under a pending search at all, so a per-transition risk gate has nothing left to
guard. The suspect-flag plumbing, the independent `impacted` evaluation and the budget-scaled seam box
all survive. Supersedes the old pending-rulings item "mid-air adoption".

**Why this doc still exists after shipping.** §4 is a register of **rejected** designs from an
adversarial pass — three of them (E1, E2, E8) are traps a future agent will otherwise re-propose — and
§5 carries what is still open.

## Where the code lives now

- `.../blockpathfinder/movements/Ascend.java` `reached` — the §2 fix (its Javadoc carries the full
  argument and the log conviction)
- `src/main/java/com/orebit/mod/pathfinding/AsyncWindowSearch.java` — `pendingSuspect` /
  `lastDrainSuspect` (retry inheritance), `drainPending`'s budget-scaled adoption box
- `src/main/java/com/orebit/mod/BotNavigator.java` — `stepCommitsRisk` (now the §3 horizon walk's stop
  predicate; it once also fed this doc's CAUTION gate), and the `refreshWindow` site that evaluates
  `impacted` INDEPENDENTLY of `consumed`
- `PathPlan.searchPending()` survives as a public accessor with **no live consumer** since §11 — do
  not assume a gate reads it.

## §1 The problem

`grounded` at search-SUBMIT time says nothing about the world at ADOPTION or at STEP COMMITMENT. With
`pathing.asyncSearchBudgetMs` raised to 500–1000 ms and long windows, the gap between "search
launched" and "result lands" is 10–20+ ticks of the bot executing the OLD plan — including launching
committed jumps. Three danger windows: (i) step transitions while ballistic, (ii) adoption while
ballistic, (iii) committing to danger while a search is outstanding.

## §2 The convicted step-transition bug and its fix (LIVE)

**Conviction** (deterministic repro, owner world + owner config, `-Start 29,143,198 -Goal 34,144,194`):
the vine-topout `Ascend` steers by HELD JUMP; the tick its feet touched the takeoff cell the
follower's reached-scan fired (an uncommitted move's default `reached` is an UNGATED feet-block match)
and abandoned the Ascend mid-phase — *"ABANDONED Ascend … reached fired before done"* — while the held
jump had just launched a fresh 0.42 vertical hop. The next step's Parkour plan was built AIRBORNE
(*"PLAN Parkour … grounded=false"*), its grounded run-up never ran, the gap-4 jump executed as a
standing vertical hop with air drift, and the envelope correctly failed it → fail→HOLD.

**THE RULE: `Ascend.reached` adopts the grounded-gated committed-move idiom.** Completing a jump-up is
inherently a grounded event; the transition then fires on the first grounded steer tick BEFORE that
tick's drive can re-press jump (the scan runs pre-drive, so no bunny-hop). Cost: the ballistic ticks
only.

**Deliberately NOT a global anchor gate on transitions** — see §4-E1 and §4-E2.

## §3 Pending-search caution — what survived and what was deleted

**DELETED (2026-08-20).** The caution gate itself: *at the one step-transition site, when a search was
pending AND the next step `stepCommitsRisk` AND the bot was in a stable medium AND not on a damaging
floor, defer the transition and stand at the just-settled anchor.* `DESIGN-replan-handoff.md` §11
truncates the walked plan at the seam whenever a seeded search is pending, so the cursor can never
reach the transition the gate guarded; the SEAM-PAUSE `restHold` is a strictly better stop (an
anchored station-keep rather than a bare input drop) and applies to ANY pending seeded search, not
just committing next steps. Do not reinstate the gate beside it.

**SURVIVING RULES (all follower-side, tick-rate, state-based — no timers):**

- **Suspicion is a property of the launch site and is INHERITED by retries.** A search is *suspect*
  when its launch site implies the CURRENT plan may be invalid: terrain-impacted refresh, repair
  resubmit, blocked-null. Routine: fresh plan, forward-slide, cascade re-derive, P4 pre-plan. A RETRY
  resubmit inherits the drained search's flag via `lastDrainSuspect`, so a retried suspect search
  stays suspect. The flag lives with the handle until the drain classifies it — which is what covers
  the finished-but-undrained window (§4-E5).
- **`impacted` is evaluated INDEPENDENTLY of `consumed`, never short-circuited behind it** (§4-E6).
  The old `consumed || impacted` form laundered a window that was BOTH as a routine consumed-plan
  refresh. This is still the shape at the `refreshWindow` site and must stay.
- **Safe-step drift reconciliation — the adoption seam's OUTER box scales with the configured
  budget:** `max(3, ceil(budgetSec × 6.0))` (sprint 5.6 b/s + margin) in `drainPending`. A bot that
  legitimately walked the shared corridor during a long search is still CONSIDERED; adoption still
  requires exact on-plan membership, so the widened box only lets the existing mid-plan-entry
  mechanism do its job, else the honest RETRY-from-actual-floor. This is what breaks §4-E4's storm.

## §4 Adversarial findings and their dispositions (the rejection register)

- **E1 — a global anchor-deferral on transitions starves Traverse→Fall.** A `Traverse`→`Fall` handoff
  NEEDS the airborne transition — Fall's drop-control is what reaches the anchor. **Global transition
  gate REJECTED; the fix is scoped per-move (§2).** The general class — an uncommitted `reached`
  firing mid-ballistic into a next-step build — **remains OPEN**; each member needs its own physics
  argument (§5.1).
- **E2 — `onClimbable` reads true for one tick mid-hop in canopy**, defeating any `planAnchor`-based
  gate. **No planAnchor-based transition gate; grounded only, per-move.**
- **E3 — a caution hold on magma/lava kills the bot.** The gate carried `!onDamagingFloor()` and a
  stable-medium requirement. Moot with the gate deleted, but the rule generalizes: **any new hold must
  refuse a damaging floor.**
- **E4 — walk-outruns-the-seam retry storm at big budgets.** Mitigated by the budget-scaled seam box
  (§3); see §5.3.
- **E5 — a done-but-undrained suspect escapes at touchdown.** Closed by the flag living until the
  drain classifies (pending stays non-null).
- **E6 — the `consumed || impacted` short-circuit launders suspect.** Closed; §3.
- **E7 — fail→HOLD × caution deadlock / log-masking.** No interaction: a held runner returned from the
  fail branch before reaching the transition block. The pre-existing HOLD-never-drains latch is
  unchanged (deliberate owner policy).
- **E8 — gating ADOPTION recreates the parked-veto wedge and loses paid boundary results.**
  **Adoption is NOT gated.** (Under §11 adoption is *deferred to a move boundary*, which is a
  different mechanism — it never discards a paid result.)

## §5 Open / non-goals (each deliberate)

1. **OPEN:** the general uncommitted-airborne-transition class (E1's flip side) — per-move physics
   work, still unstarted.
2. **Open headroom:** suspect vs routine now differ only in retry inheritance; a stronger suspect
   response (e.g. also deferring edits) is headroom the plumbing supports and nothing uses.
3. **Partially mitigated:** the E4 storm for LONG safe-step stretches at 1000 ms+ budgets is reduced
   by seam scaling, not eliminated; the true fix if it ever bites is the planless-WAIT terminus
   behaviour that already bounds it.
4. **Known, owner-deprioritized:** fail→HOLD's ambient-refresh leak.
5. **Sync mode:** `searchPending()` is always false — searches resolve within their tick, so no doubt
   window exists and behaviour is byte-identical.

## §6 Verification

Oracles: the deterministic owner-world repro (vine approach → gap-4; was FAIL with the bot holding on
the forest floor) must PASS, and the control (start on the takeoff cell) must stay PASS. Follower-side
only — no search-emission changes, no JMH exposure.
