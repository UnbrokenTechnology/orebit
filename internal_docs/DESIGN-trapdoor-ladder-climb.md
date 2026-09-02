# DESIGN — Trapdoor-Ladder Climb (CONDENSED — the arc SHIPPED; full original text in git history)

**Status: SHIPPED + live-verified.** Landed 2026-08-09 — core `217a21f` (26 files, +2032/−69) →
mc-1.21 `83d3677` + main `ef01c94`; the same-day climbable-as-air follow-up (§6) is core `fa5c58c` →
mc-1.21 `159aa7e` + main `b2208d6`. Gates on the merged commits: **898 → 901 tests / 0 failures**,
26-era `chiseledCompile` green. **`ShaftCourse` live: all four owner scenarios PASS undamaged**, then
a post-follow-up rerun at **6 PASS / 1 expected gap**. Closes `DESIGN-trapdoors.md` §10's deferred
"ladder-climb rule".

**Perf residual — ACCEPTED by the owner 2026-08-09** ("the cost of the feature"): counterbalanced 6+6
A/B → SHORT +1.7% (t=2.13), CLIFFS +2.2% (t=2.49), HATCHES +2.8% (t=1.54), FLOOD +1.0%, MULTI noise.
**Sign-consistent across BOTH orders — REAL**, unlike the gate arc's noise. Cause: the top-entry arm's
4-cardinal `packedAt`+`descriptorOf` probes on every grounded Climb expansion (a *neighbor* rule must
read before its almost-always-false `isTrapdoor` prefilter can reject). **Named recovery candidate
for the perf arc: cross-movement per-pop neighbor memoization** (new machinery — owner design review
first).

**Where the code lives now:** `worldmodel/navblock/NavBlock` (ladder FACING packing, `isLadder`,
`ladderFacing`, `floodPassable`'s CLIMB disjunct) · `blockpathfinder/MovementContext
.trapdoorClimbable` · `blockpathfinder/movements/Climb` (the mouth continue, §3.4 EXIT-TOP, §3.8
TOP-ENTRY, the mouth SET_OPEN arms) · `blockpathfinder/EditScratch` (the shared mouth fold) ·
`AllyBotEntity.climbableBelow()` / `BotSteering` · `worldmodel/hpa/FragmentLeafComputer` ·
`ShaftCourse` + `scripts/run-shaft.ps1`.

*(The original pointed at two recon reports, "trapdoor-ladder vanilla" and "trapdoor-ladder bot" —
session-scratchpad files that never existed in `internal_docs/` and are gone; do not go looking.
Their durable facts are §1 and §5 below.)*

---

## §1 The vanilla rule (bytecode-pinned, 1.17.1 → 26.2, drift-free) — expensive to re-derive

`LivingEntity.onClimbable()`: the feet-cell state is in `#minecraft:climbable`, **OR** the hardcoded
`trapdoorUsableAsLadder(pos, state)`, which requires all three: the feet cell is **any**
`TrapDoorBlock` (wood **AND iron** — plain `instanceof`) with **`OPEN == true`**; the cell **directly
below** is exactly **`Blocks.LADDER`** (block identity — vines and scaffolding do NOT qualify); and
**`LadderBlock.FACING == TrapDoorBlock.FACING`** (`HALF` and waterlogging not consulted).

**Climbability of the trapdoor cell is therefore NEIGHBOR-DEPENDENT — it can never be a descriptor
bit.** Consumption is the generic `LivingEntity.travel` physics: the +0.2/tick rise gates on
`horizontalCollision || jumping` (the bot must press into the face or hold jump; occupancy alone only
clamps descent to −0.15). The clientless bot runs the full vanilla tick, so the executor climbs for
free **once the follower keeps the right inputs held** (§5).

**Ladder collision geometry** (1.21.11, source-verified; costs a session to re-derive):
`LadderBlock.SHAPES = rotateHorizontal(Block.boxZ(16,13,16))` with **no `getCollisionShape`
override**, so a ladder's **3/16 plate is REAL collision**, full cell height, against its support wall
(`facing=EAST` → plate on the WEST side, `x ∈ [cell, cell+0.1875]`, top face at the cell top). A bot
walking a ladder's top is genuinely standing on that shelf. **A 0.6-wide body centred in the cell
reaches back to `cell+0.2` and clears the plate edge by only 0.0125** — a twelfth of
`SteerControl.COLUMN_DEADBAND` (0.15), which is why a centre-seeking servo can legally park with the
body still ON the plate. That same 0.0125 is what `MovementContext.hangable` names, but **`hangable`'s
knife-edge is about BALLISTIC FALL ARREST only** (owner, 2026-08-27) — feet arriving at speed may
catch the plate instead of hanging. It says nothing about entry direction: Climb's §3.5 SINK-IN enters
the same cell from the same side **from rest, grounded and servo-positioned**, and is a supported
move. Quoting `hangable` as a general refusal cost a session's diagnosis once; both sites now state
their scope.

## §2 Descriptor — ladder FACING joins shared bits 8–9 (owner-ratified, zero new bits)

`LadderBlock` packs `FACING` into the shared facing bits 8–9 (stair XOR door XOR trapdoor XOR
ladder), expanding one ladder navtype into 4. Vines and scaffolding do NOT pack facing (the vanilla
rule is ladder-identity-only). Accessor `ladderFacing(d)` is meaningful only under `isLadder`, and
every registered ladder state's descriptor is pinned against the classifier (facing × waterlogged
sweep). No codec bump — classification alone changed no flood output.

**Discriminator `isLadder(d)` = `CLIMB_BIT ∧ SHAPE_OTHER`, uniqueness PROVEN** over the full interned
table (488 navtypes at proof time, protection-split rows included). The uniqueness assertion is a
standing test, not a comment.

## §3 Planner — Climb learns the neighbor rule

New predicate **`trapdoorClimbable(dFeet, dBelow)`** =
`openTrapdoor(dFeet) ∧ isLadder(dBelow) ∧ trapdoorFacing(dFeet) == ladderFacing(dBelow)`. All tests
hide behind the almost-always-false `openTrapdoor` bit test; **Climb runs it per-pop, not per-read;
trapdoor-free worlds stay byte-identical.** Shipped emission sites in `Climb`:

- **Climb-continue up** — the entered feet cell may be climbable OR trapdoor-climbable; the below cell
  for the entered rung is the CURRENT node's feet cell, already in hand (**zero extra reads**).
- **§3.4 EXIT-TOP** — from a rung whose above cell is a trapdoor-climbable mouth, the climb continues
  through the mouth and EXIT-TOP fires FROM the mouth cell onto the rim.
- **§3.8 TOP-ENTRY (new this arc)** — from real footing, one lateral step off the rim INTO the shaft,
  then descend. **`TOP_ENTRY_COST = FLAT + SINK_IN ≈ 13.3`** — implementer-derived; the owner never
  priced it.
- **§3.5 SINK-IN** — the descent into a climbable cell from rest (pre-existing; named because §1's
  `hangable` scoping note attaches to it).

## §4 Edit folding — opening the hatch to climb (owner-ratified scope)

**One shared emission covers both directions**, gated `caps.mayToggleDoors ∧ handToggleable`: when
the cell above a ladder rung holds a CLOSED trapdoor that WOULD be trapdoor-climbable if open
(`isTrapdoor ∧ ¬open ∧ isLadder(below) ∧ facings equal`), fold `SET_OPEN` on the mouth cell via the
existing `EditScratch` openable fold. Climb was previously edit-free, so its `plan()` now surfaces the
`requireTrapdoor` / `Need.OPEN` pre-pass need — the MovePlan/PhaseRunner machinery is
movement-agnostic and carries it unchanged. An **IRON** closed mouth refuses and routes around / gives
up honestly, while an **iron OPEN mouth climbs fine** (§1: the vanilla rule takes any `TrapDoorBlock`;
only *toggling* is iron-excluded).

⚠️ **Implementation note worth keeping:** the from-below arm originally sat on an **unreachable
stance** — a closed plate fails the head gate one rung down — and had to be refit. The planner tests
caught it; a future edit here should re-check the stance, not just the fold. Scope rule applied: add
a top-entry toggle arm ONLY if existing arms provably cannot reach the geometry — **no speculative
arms**.

## §5 Follower

`AllyBotEntity.climbableBelow()` reads `BlockTags.CLIMBABLE`, which is **false on a trapdoor mouth**,
and it gates `Climb.reached` and the top-out jump-hold — without a fix the final node **livelocks**
(the measured curtain-case shape). Fix shipped: the seam **mirrors the §1 vanilla rule exactly**.
Prefer vanilla logic over a hand-rolled copy where practical — the bot IS a `LivingEntity` and
`onClimbable()` is the very predicate physics uses; where the check concerns a cell the bot is not yet
inside, mirror §1 (live tick-thread reads are legal there). Keep the jump-hold / press-into-face input
shape the physics needs. **NO timers, no recovery** — a stalled climb falls to the existing
validity-envelope / log-and-hold rules.

**OPEN, on this same seam (not this arc's bug):** `standableBelow()`'s Javadoc contract (owner ruling
2026-08-02) specifies a **TWO-cell** Y window (`footY()-1` AND `footY()-2` — a hanging bot sits low in
its feet cell), while `AllyBotEntity.standableBelow()` probes **one**. In the geometry the ruling was
written for, the impl answers `false` and the "walk off, don't cling" narrowing never fires.
`ClimbableWalkOffStanceTest`'s double hard-codes `standable = true`, i.e. it encodes the CONTRACT
while the impl encodes something else — which is why the suite is green either way. **NOT fixed:**
correcting it widens the lateral cling everywhere; owner's call.

## §6 Region tier & persistence — climbable-as-air (owner follow-up ruling 2026-08-09)

The arc's first cut said "region tier: ZERO work". **Superseded the same day.**
`NavBlock.floodPassable` gained the CLIMB disjunct: **`isPassable || openable != NONE || climbable`.**
Owner: *"a ladder is passable on 5/6 faces, and the other face adjoins a wall by definition. You can
always walk past a ladder, and it's arguably MORE passable than air since you can climb up and down
it."* Ladder (`SHAPE_OTHER`) and scaffolding (`SHAPE_FULL`) rows join fragment membership + goal
resolution; vines were already `SHAPE_EMPTY` passable. **Flood MEMBERSHIP + goal resolution ONLY —
`standable[]` and every block-tier predicate are untouched**; the optimism is absorbed by
`RegionEdgeBlacklist` + capsSig invalidations (the `DESIGN-trapdoors.md` §8b pattern). Pinned by
`ClimbableFloodConnectivityTest`.

**Persistence: all versions PINNED AT 1 pre-release** (owner ruling 2026-08-09). The
`INVAL_SIG_SCHEMA_VERSION` 4→5 this arc would have made (planner-strength staleness: a persisted
negative crossing recorded pre-arc can now be realizable) ships as the **v5 history entry in the
`CostPyramidCodec` Javadoc** while the constant stays 1 — this arc was the ruling's first applied use.
Stale dev caches carry ladder-blind connectivity until rebuilt: delete `<world>/orebit/`.

**The "half-fix asymmetry" this section originally recorded is RESOLVED — do not re-derive it.** It
claimed bottom-up bare shafts planned only when the ladder reached rim level, and that a ladder
stopping below a bare mouth was a two-sided block-tier gap. That was **wrong for 18 days and was
CLOSED 2026-08-27** (core `e528b7d`): `Traverse.candidates` already admits a climbable floor
(`built && !standable && ctx.climbableFloorAt(...)`) and Climb's §3.5 SINK-IN already emits the
descent, so **the planner produced a full route into a bare rim-level shaft every time.** What
actually failed was the FOLLOWER — the 0.0125 plate margin inside `COLUMN_DEADBAND` (§1) — fixed by
`BotSteering.clearSpan` / `SteerControl.recenterClearOf` / `seatedFloorBelow`. Live
`control-plain-topdown` went GAP→PASS. **No new emission was needed; the proposed "bare-ladder
top-entry emission mirroring the §3.8 arm" would have been machinery for a problem that did not
exist.** Standing lesson: "nav gives up / times out" was read as a planner refusal without once
dumping the plan; the trace showed a 10-waypoint plan and `WP i=0/10 Climb` on the first look.

⚠️ **Known stale Javadoc, not yet swept:** `ShaftCourse`'s Javadoc still describes
`control-plain-topdown` as recording GAP for a pre-existing block-tier gap, and `Climb`'s class
Javadoc still says "no plain-ladder top-entry exists at all". **Both are now false.**

## §7 Tests + live course

Unit/planner — **`LadderClassificationTest`** (facing ×4, waterlogged sweep, bit-identity vs interned
states, and the **`isLadder` uniqueness assertion over the whole table**) and
**`TrapdoorLadderClimbTest`** (11): bottom→top open (route found, feet pass through the mouth,
**zero edits**); bottom→top closed (**exactly one SET_OPEN** at the mouth); **facing-MISMATCH control
refuses**; **iron-closed control refuses**; plain-shaft controls; top→bottom variants;
`mayToggleDoors=false` closed control refuses.

**Live course — `ShaftCourse`** (`-Dorebit.shaft`; `scripts/run-shaft.ps1`; result
`run/shaft/orebit-shaft-result.properties`): flat stone layers, a 1×1 bore (~10 deep), a full ladder
column, a trapdoor mouth with facing == ladder facing (a per-tile PROBE dumps the placed mouth+rung
states as the facing double-check). Seven tiles: top→bottom and bottom→top × OPEN/CLOSED, two
plain-shaft controls, and an iron-closed refusal control (honest `navGaveUp` behind the nav-readiness
gate, hatch untouched, zero toggles, never past the mouth plane). **Results:** the four owner
scenarios PASS undamaged (~90–100 ticks each; closed hatches self-opened, **exactly one toggle each**;
the iron control refused honestly); the climbable-as-air rerun scored **6 PASS / 1 expected gap** with
`control-plain-bottomup` flipping GAP→PASS, and `control-plain-topdown` followed 2026-08-27 (89 ticks,
`closest=0.03`, undamaged) — §6.

**Verification-design fact worth keeping: arrival is asserted alive at FULL health for the WHOLE
trial — a per-tick MINIMUM-health watch, NOT an arrival sample.** The peaceful course world
regenerates (naturalRegeneration default-on + hunger-off pins food full → saturated fast-regen,
javap-verified `FoodData.tick`), so an arrival-only sample would let a small recovered fall heal back
to full inside the budget. The minimum-health watch IS the climbed-vs-fell discriminator (a 10-deep
plummet costs real HP under `takesDamage=true`). Closed tiles assert exactly one own toggle via a
per-tick hatch watch; **no tile carries redstone, so every state change is bot-authored.**

⚠️ **Harness trap (family-wide):** launch a course through its `scripts/run-<name>.ps1` prep script,
never the bare Gradle `run<Name>` task — the task launches but does not re-seed the run dir's
`config/orebit.properties`.

## §8 Deferred / out of scope

- **Vines/scaffolding facing packing** — the vanilla rule is ladder-only, so there is nothing to pack.
- **Any Climb macro/run compression** — Climb stays per-cell rungs.
- **The `SHAPE_OTHER` flood census — PARKED pending owner.** 36 opaque groups / ~14k states, all
  bucketed: steppable décor (pots/candles/pickles/buds, all ≤ step-assist) is the only admission
  candidate and mainly for goal/seed resolution, since the volumetric flood already bridges isolated
  cells; full-height narrow posts (bamboo/dripstone/chains/rods) genuinely seal and stay sealed;
  waterlogged standables (stairs/slabs) read opaque via the deliberate swim-model `noFluid` rule.
- *(Closed since: ladder-column region-flood blindness → §6's ruling; the block-tier bare-ladder
  top-entry → never a gap, §6.)*

## §9 Rulings log (2026-08-09)

1. **Ladder FACING into the shared bits** (1 navtype → 4) — owner-ratified in the brief.
2. **Edit folding may OPEN a trapdoor to enable the climb** — owner-ratified in the brief.
3. **Iron trapdoors climb when open, refuse toggling when closed** — the vanilla `instanceof` rule
   plus the family hand-toggleable rule; not a special case.
4. `INVAL_SIG_SCHEMA_VERSION` 4→5 — **SUPERSEDED the same day** by the pre-release pin-at-1 ruling;
   ships as a codec-Javadoc history entry instead (§6).
5. (follow-up, post-merge) **Climbable-as-air region flood** — *"a ladder is passable on 5/6 faces,
   and the other face adjoins a wall by definition… arguably MORE passable than air."* Scaffolding and
   vines included. **Flood membership + goal resolution only** (§6).
6. **Perf residual ACCEPTED** (+1.7–2.8%, sign-consistent and real) as the cost of the feature; the
   owner flagged a coming perf pass targeting a 10–20% per-node clawback, with the top-entry probe
   memoization on its candidate list.
