# Orebit configuration — `config/orebit.properties`

> Phase 1 (Agency Layer) owner-facing config. This is the canonical reference for every key the server owner
> can set. The subsystem lives in `config/` (`Config`, `ConfigKeys`, `ConfigValidator`, `ConfigLoader`,
> `ProtectedBlocks`) and is read by the pathfinder (via `BotCaps`), the follower (conjured block + the
> runtime-wired survival flags), the mining-tick model (`MiningModel`), the nav/region maintenance pipeline
> (`ChunkNavLoader`, `HpaMaintenance`, `RegionPersistence`/`RegionShardLoader`/`RegionEvictor`), and the
> ability executors (`BotCrafter`/`BotFarmer`/`BotFighter`/`BotBuilder`).
> Defaults reproduce today's stock follower behaviour **with one deliberate
> exception** — `mining.protectedBlocks` defaults to a broad "don't wreck the build" set
> (`ProtectedBlocks.DEFAULT_SPEC`) rather than empty, so a fresh install routes *around* player-placed and
> decorative blocks instead of mining through them. Every other key still generates a behaviour-neutral file.

## File location

```
<server run dir>/config/orebit.properties
```

The run/config directory is resolved through the `ConfigDir` platform seam (it reads the dir off the
`MinecraftServer` the loader hands us), so the same code works on the multi-loader mc-1.21 era and the
pure-Fabric 26.x era, and on both dedicated servers and integrated single-player worlds (each resolves to its
own run dir). A dedicated server's file is at `<server>/config/orebit.properties`; an integrated world resolves
to the client run dir's `config/`.

## Format

Plain `java.util.Properties` (JDK built-in — **zero new dependencies**):

- `key=value`, one per line.
- `#` starts a comment line.
- Flat, dotted, namespaced keys (`survival.*`, `placement.*`, `mining.*`, `pathing.*`, `hpa.*`, `doors.*`,
  `crafting.*`, `farming.*`, `combat.*`, `building.*`) — the namespace is purely lexical (a dotted prefix),
  `Properties` has no real sections. `ConfigKeys` lists every key exactly once, in the order
  `ConfigLoader.writeDefault` emits them; this document follows the same order.

On first run (file missing) Orebit **writes a fully-commented default** documenting every key, then uses
`Config.DEFAULT`. On a read/parse error it logs a warning and falls back to defaults — it never crashes server
start. Out-of-range or unparseable individual values are clamped/defaulted with a one-line warning (see
**Validation** below), never fatal.

## Keys

### `survival.*` — does the bot have a body that can be hurt / starve / drown?

| Key | Type | Default | Effect | Example |
|---|---|---|---|---|
| `survival.takesDamage` | boolean | `false` | Bot takes damage at all (fall, mobs, fire, …). `false` = invulnerable. | `survival.takesDamage=true` |
| `survival.hunger` | boolean | `false` | Bot has a hunger bar that depletes. | `survival.hunger=true` |
| `survival.needsBreath` | boolean | `false` | Bot needs air underwater (can drown). | `survival.needsBreath=true` |

> Note (updated): the survival flags are now **wired at runtime** — the bot runs the full vanilla player
> tick in SURVIVAL, with `takesDamage` driving both invulnerability flags, `needsBreath` gating
> `decreaseAirSupply`, and `hunger` gating `causeFoodExhaustion`. `takesDamage` also rides into
> `BotCaps.takesDamage` so the planner prices damage (the fall window + the pass-through hazard
> surcharge are caps-honest: an immune bot pays neither).

### `placement.*` — may the bot place blocks, and what does it place?

| Key | Type | Default | Effect | Example |
|---|---|---|---|---|
| `placement.canPlace` | boolean | `true` | Bot may place blocks (bridge a gap, pillar up). → `BotCaps.canPlace`; a `false` here makes the A* never emit place-moves. | `placement.canPlace=false` |
| `placement.consumesBlocks` | boolean | `false` | Placing draws a real block from the bot's inventory. `false` = infinite conjured supply (today's behaviour). When `true`: placement feasibility becomes a path constraint (the bot needs enough carried blocks) **and** a place charges an inventory premium tick cost. | `placement.consumesBlocks=true` |
| `placement.conjuredBlock` | block id (`namespace:path`) | `minecraft:cobblestone` | The throwaway block the bot conjures/places when `consumesBlocks=false`. Must resolve to a real block on the running version or it's rejected back to cobblestone. | `placement.conjuredBlock=minecraft:dirt` |
| `placement.removalCostWeight` | float `>= 0.0` | `1.0` | Removal premium: every placement is charged extra by the placed block's mine-out time (ticks, `MiningModel.fastestTicks`) × this weight — "the cost of potentially mining it out later" — so a mixed inventory favors dirt/cobblestone over obsidian. The premium is precomputed once per pathfind in `BotInventory.feasibility` over the representative placed block (the softest carried placeable when `consumesBlocks`, else the conjured block) and read as a scalar field in `MovementContext.placeCost` (hot-path-safe). `1.0` = full mine-out cost, `0` = disabled. | `placement.removalCostWeight=2.0` |
| `placement.placeBaseCost` | float `>= 0.0` | `6.0` | Flat per-placement base cost (ticks) — a **behavioral "reluctance to place" penalty, NOT a physical place time** (placing is ~1 tick in-game). `6` ≈ the place interaction plus a few ticks of positioning/facing overhead beyond the bare move, plus a bias against needless scaffolding, so A* prefers walking/digging over building when a comparable route exists. Threaded onto the per-search `InventoryView` (same path as the removal premium) and read as a scalar in `MovementContext.placeCost`; headless/trace/test searches (no snapshot) fall back to the static `MovementContext.PLACE_BASE_COST` default, which equals `6.0`. **Coupling:** `GoalForcedCost`'s anti-flood pillar premium derives from the static default (`PILLAR_STEP_COST = Pillar.COST + PLACE_BASE_COST ≈ 4.633 + 6 ≈ 10.6`), so lowering the default lowers the premium → the open-air-pillar search explores more (an intended, build-happier trade — measure when changing). A per-bot `placeBaseCost` changes actual path g-cost only, never the heuristic probe (no bot context). Lower → more build-happy; raise → discourage placing. | `placement.placeBaseCost=12.0` |

### `mining.*` — may the bot mine, what can it mine, how long does it take?

| Key | Type | Default | Effect | Example |
|---|---|---|---|---|
| `mining.canMine` | boolean | `true` | Bot may mine (break) blocks in its way. → `BotCaps.canBreak`; `false` makes the A* never emit break-moves. | `mining.canMine=false` |
| `mining.consumesTools` | boolean | `false` | Mining wears down (damages, eventually consumes) the bot's real tools. `false` = no wear (today). | `mining.consumesTools=true` |
| `mining.maxHardness` | int `0..255` | `255` | Hardest block the bot may mine (quantized `NavBlock` hardness). `255` = mine anything breakable (today's insta-mine cap); lower values let a weak bot mine only soft blocks. → `BotCaps.maxBreakHardness`, gates `MovementContext.breakable()`. | `mining.maxHardness=3` |
| `mining.ticksByHardness` | boolean | `true` | Mining time scales with block hardness/tool (the physically-derived tick model) vs. a flat per-block time. | `mining.ticksByHardness=false` |
| `mining.ticksToMineFlat` | int `>=0` | `0` | Ticks to mine one block when `ticksByHardness=false`. Ignored when `ticksByHardness=true`. `0` = insta-mine (matching today's flat behaviour). | `mining.ticksToMineFlat=20` |
| `mining.breakBaseCost` | float `>=0` | `0.0` | Flat surcharge (ticks) added to **every break the planner folds**, on top of the real mining time — the mining-side mirror of `placement.placeBaseCost`: a behavioral "reluctance to edit the world" penalty. Raise it to discourage gratuitous digging and hazard punch-throughs (breaking through a berry bush/cobweb instead of wading). Rides the per-pathfind inventory snapshot (`MovementContext.InventoryView.breakBaseCost` → `breakCost()`), never `BotCaps`. | `mining.breakBaseCost=12` |
| `mining.protectedBlocks` | comma list of block ids + `#`tags | *(broad default set — `ProtectedBlocks.DEFAULT_SPEC`, NOT empty)* | Blocks the bot must **NEVER break — nor clear/replace with a placement** (filling a cell destroys its occupant, so the `OPEN_PLACE` bit and both live place paths refuse protected occupants too). **Default (deliberate, the one non-neutral default):** a broad "don't wreck the build" set — logs/planks, cobblestone variants, stairs/slabs/walls, fences/gates, doors+trapdoors, glass, carpets, ladders, cultivated plants (NOT wild grass/fern), work stations + chests, torches/lanterns/campfires, glowing blocks, redstone components, beds/signs/banners. An **ABSENT** key parses `DEFAULT_SPEC` (in `ConfigValidator`, at load — the block registry + datapack tags are bound then, NOT at `Config.DEFAULT` static-init, which is why the `Config` record still holds `ProtectedBlocks.EMPTY` and the validator/loader route the default string); a **PRESENT** key (even empty) is honored verbatim, so an existing config keeps what it set and only new/omitting configs get the set. Doors: protection blocks BREAKING only — the hand door OPEN/CLOSE toggle (separate edit path, `MovementContext.doorSetClears`/executor `setDoorOpen`, no PROTECTED check) still operates wooden/copper doors; iron doors route around. Portability: tags preferred (fail silently when absent) with old+new names composed across renames (`#carpets`+`#wool_carpets`, `#wooden_doors`+`#doors`+`iron_door`, `#small_flowers`+`#tall_flowers`+`#flowers`, `#signs`+`#all_signs`); version-variant ids (froglights 1.19, sculk sensors 1.19/1.20, crafter/copper bulbs 1.21) warn+skip on older versions. Entries are exact block ids (`minecraft:chest`) or block tags (`#minecraft:beds`); malformed/unknown entries warn and are skipped individually. Enforced **both sides** (the planner/executor parity rule): planner-side the list is folded into the `NavBlock` classification fingerprint at config install (`NavBlock.applyProtected` sets the PROTECTED descriptor bit, splitting matching states into their own navtypes — the derived BREAKABLE bit excludes them, so `MovementContext.breakable`/`breakableThrough`/MineDown/the `GoalForcedCost` dig face all refuse in one bit test and routes are planned *around* protected blocks); execution-side every **pathing-motivated** live break re-checks the LIVE state via `Config.mayBreak` — the immediate hard backstop that also covers stale grids. The `mayBreak` call sites are exactly `AllyBotEntity.applyEdits`/`place`, `BotNavigator`'s edit replay + occupant clear, `BotGatherer`'s LOS-occluder dig, and `BotBuilder`'s mismatch clear. **`BotMining` deliberately does NOT consult it** (owner ruling 2026-07-29: the deliberate task hands behind `/bot gather` / a harvest / `/bot mine` / a table reclaim are exempt, so protecting logs never refuses `/bot gather wood`; `BotMining` only refuses vanilla-unbreakables without the opt-in). **Changing this list requires a server restart** (or waiting for chunks to rebuild) for the *planner* to fully see it: protected-ness is baked into cached nav-grid navtypes at classification time; `/bot config reload` re-derives the table + warns, and the execution-side refusal applies immediately. A `#tag` that doesn't exist on the server parses fine and matches nothing. | `mining.protectedBlocks=minecraft:chest, #minecraft:beds, minecraft:diamond_ore` |
| `mining.allowUnbreakable` | boolean | `false` | Bot may mine **vanilla-unbreakable** blocks (negative destroy time — bedrock, barriers, end portal frame/gateway, command blocks, …; detected by the hardness sign at classification time, never a hardcoded block list) at the **tool-derived** stand-in cost `MiningModel.unbreakableTicks(tier)` (see `mining.unbreakableHardness`). Both sides honor it: planner (`BotCaps.allowUnbreakable` → `MovementContext.breakable`/`breakableThrough`/`breakCost` at the bot's best pickaxe tier, `GoalForcedCost` grind face at the fastest-tier admissible bound) and executor (`BotMining` grinds at the same tick rate — its pickaxe tier from the same canonical-`STONE` probe the planner snapshot uses, so parity holds — then forces the edit past the survival path's own refusal; `Config.mayBreak` gates the legacy `applyEdits` path). **Its own axis**: deliberately *not* subject to `mining.maxHardness` (the 255 sentinel doesn't order against real hardness). `mining.protectedBlocks` **always overrides**. Hot-reloadable (no descriptor bit — rides caps + the re-baked table). | `mining.allowUnbreakable=true` |
| `mining.unbreakableHardness` | int `>= 1` | `3200` | The **synthetic pseudo-hardness** the `allowUnbreakable` stand-in derives its cost from (vanilla-unbreakable blocks have no real destroy time). Threaded into `MiningModel.buildTable`; `MiningModel.unbreakableTicks` feeds it through the SAME closed-form real blocks use — assuming the **pickaxe** category with a correct tool required (every vanilla-unbreakable block is pickaxe-family) — so a better pickaxe **tier** digs faster (diamond `hardness/5·20·1.5/8`) and bare hands pay the 5× no-harvest penalty. On the same quantized scale as real blocks (obsidian, the hardest, is ~250) but **may exceed 255** (it is NOT stored in the 8-bit descriptor hardness field, which stays pinned to the 255 unbreakable sentinel — the compute is separate). Default `3200` reproduces the old fixed cost for the common case: a diamond pickaxe grinds one block in exactly `3200/5·20·1.5/8 = 2400` ticks (2 min). Both the planner cost and the executor grind rate read it (parity). NOT in `BotCaps` — a `MiningModel` bake-time static, read only on the cold break-cost paths. | `mining.unbreakableHardness=250` |

### `pathing.*` — the A\* search knobs, plus the nav-pipeline scheduling budgets

> Only the first four (`syncSearchBudgetNodes`, `greedyWeight`, `costPerHitpoint`, `boxedInScanRadius`) are
> carried on `BotCaps` into `BlockPathfinder`. The rest are the boot/warm-up switch, the async-pool trio, and
> the per-tick pipeline budgets/gates — each row states its consumer.

| Key | Type | Default | Effect | Example |
|---|---|---|---|---|
| `pathing.syncSearchBudgetNodes` | int `> 0` | `10000` | A\* node-expansion ceiling per search. → `BotCaps.maxNodes`. Higher = can route farther at a slower worst case; lower = bails sooner (partial-path return then walks + replans). | `pathing.syncSearchBudgetNodes=20000` |
| `pathing.greedyWeight` | float `>= 1.0` | `2.0` | Heuristic greediness weight (multiplies the tick-unit octile). `1.0` = admissible/optimal/slow; higher beelines (far fewer nodes, paths no longer guaranteed optimal). → `BotCaps.greedyWeight`. | `pathing.greedyWeight=3.0` |
| `pathing.costPerHitpoint` | float `>= 0.0` | `100.0` | **The ONE damage-pricing knob**: ticks the planner considers 1 HP of damage to be worth. → `BotCaps.costPerHitpoint`. Every damage-as-cost term is priced in it: the pass-through hazard surcharge (`MovementContext.cellTransitCost` — 1 HP per damaging body cell transited: fire, berry bush, powder snow) and the fall-damage penalty (`Fall`/`Parkour` — 1 HP per block dropped past `safeFallDistance`). **Break-even intuition:** 1 HP buys `costPerHitpoint / 4.633` walk-blocks of detour (≈ 21.6 at the default), so 4 hazard cells justify an ~86-block detour. The pre-unification hardcodes (40/hazard-cell, 10/excess-fall-block) bought only ~9 / ~2 blocks — a bush MAZE was rationally plowed through lethally because cumulative death was never priced. Raise for a more self-preserving bot; only meaningful with `survival.takesDamage=true` (an immune bot's damage terms are zero). Ratified successor (not built): a cumulative health-aware damage *budget* per path. | `pathing.costPerHitpoint=500` |
| `pathing.boxedInScanRadius` | int `1..16` | `3` | Half-extent (in region cells, applied at every pyramid level `0..MAX_COARSE_LEVEL`) of the **proactive boxed-in seal scan** (`PathPlan.maybeProactiveBoxedIn`). → `BotCaps.boxedInScanRadius`. At each level the goal-rooted sealed-probe floods a `(2R+1)³` region box centred on the goal region: `R=3` (default) = a 7-region box catching seals from ~16 blocks (L0) to ~7k blocks (L6, 1024-block regions). Larger = catches bigger tombs but scans a wider box each time the bot picks a goal — a **plan-entry** cost (each per-level field is `(2R+1)³ · MAX_FRAGMENTS` floats and the flood is box-bounded), never a per-node one. Like `maxNodes`/`greedyWeight` it is a search knob riding on `BotCaps`, but is excluded from the realizability signature. | `pathing.boxedInScanRadius=5` |
| `pathing.warmup` | boolean | `true` | Run a short synthetic pathfinder warm-up at server start (`NavWarmup`): ~250-500 searches over a private in-memory fixture, SYNCHRONOUS in the `SERVER_STARTED` hook (before any player can join), so the bot's FIRST real search doesn't run JIT-cold (a one-time ~16-30 ms tick stall otherwise; measured ~0.7 ms with warm-up, E5 harness). Costs ~0.4-0.6 s of startup wall-clock only — boot-only, zero effect on any search after boot. NOT read into `BotCaps`; read once by `OrebitCommon`'s hook. | `pathing.warmup=false` |
| `pathing.warmupBudgetMs` | int `>= 0` | `1500` | Hard wall-clock cap (ms) on that warm-up pass; it usually stops earlier (plateau detection on the short-search mean, min 4 / max 8 rounds — typically ~380-530 ms). `0` disables the warm-up entirely. | `pathing.warmupBudgetMs=3000` |
| `pathing.async` | boolean | `true` | Run window searches on the **background planner pool** instead of the server tick thread (s44; `internal_docs/DESIGN-background-pathfinding.md`). The tick thread submits a `SearchRequest` and adopts the result at the **same settled boundary** plans already swap at, so searches stop costing tick time (measured complex-path tick ~8-16 ms sync → ~3 ms async); plans arrive 1-3 ticks after they're requested (the bot keeps walking its current plan meanwhile). `false` = today's synchronous behaviour, **byte-identical** to pre-s44. **Requires a server restart to change** (the pool is built once at init; `/bot config reload` won't rebuild it). NOT read into `BotCaps` — consumed by `PathPlan`/`PlanExecutor`. | `pathing.async=false` |
| `pathing.maxThreads` | int `>= 1` | `2` | Background planner **pool size** when `async=true`. Clamped to a `[1, 64]` sanity rail at parse, then **re-clamped to `[1, cores − 2]` at pool start** (the host core count isn't known at validate time). Bots share the pool; raise it on a multi-tenant server (many bots) to cut search tail latency, lower it to `1` on a constrained host — like view-distance, it trades bot responsiveness against server CPU headroom. **Requires a server restart to change.** | `pathing.maxThreads=4` |
| `pathing.asyncSearchBudgetMs` | int `>= 1` | `250` | Wall-clock budget (ms) per background search when `async=true` — the **time-based cap that replaces `pathing.syncSearchBudgetNodes`** as the effective search limit (checked every 256 pops; `pathing.syncSearchBudgetNodes` degrades to `TIME_MODE_NODE_BACKSTOP` ≈ 262k, a memory-only backstop). A search that exhausts the budget returns its best partial path — the bot walks it and replans, converging on far goals (an in-game 13.6k-node search FOUND past the old 10k node cap). Bigger budgets escape bigger dead-ends at the cost of longer worst-case plan latency (the tick is never stalled either way). Sync mode (`async=false`) ignores this — the node cap rules. | `pathing.asyncSearchBudgetMs=300` |
| `pathing.shellCheapTicksPerBlock` | float `>= 0` | `8.0` | The block-tier **shell search** cutoff (`BlockPathfinder.SHELL_SEARCH`, future-work Idea 6): a move is CHEAP when it folds no break/place/toggle and costs at most this many ticks **per block travelled**; every other move is EXPENSIVE. At 8.0 the cheap set is Traverse, the Diagonal family, Ascend, Descend, Fall, SprintSwim, DiagonalSprintSwim, Parkour, DiagonalParkour, Swim rise/sink and Climb down; lateral upright Swim (9.1), Climb up (8.5) and every edit-carrying move (Pillar, MineDown, break-through, door toggles) are expensive. A cheap move that is not towards the goal (a new closest-so-far on its path AND on a shortest line to the goal, or the best any cheap move at that node can do when none is on that line) is searched only within 2 cheap steps of a shell node (a node whose cheap moves are not symmetric about any axis: a wall, bank, ledge, corridor); gated nodes are parked and released if the search would otherwise run dry. Measured cost: routes hug walls (LAKE +51%, YARD +83% route ticks for 11× / 8× fewer expansions); see the `BlockPathfinder.SHELL_SEARCH` Javadoc. `0` switches the shell search off (the pre-shell search exactly). Read once per search. | `pathing.shellCheapTicksPerBlock=0` |
| `pathing.stringPullShellShare` | float `>= 0` | `0.1` | **String-pulling** condition (`BlockPathfinder.STRING_PULL_SHELL_SHARE`, pass = `StringPull`): a FOUND route is pulled when at least this share of its steps are shell-scan steps (cheap, not towards the goal), counted 0 when the search parked nothing. Each shortcut is a small A\* over the real `TIER1` moves from one exact route node (cell + mode) to another, edit-free, taken only when strictly cheaper; edit-bearing steps are never replaced or spanned. Capped at 4,096 nodes and by the search's own node/time budget. `0` = always, `> 1` = never. Partials are not pulled. |
| `pathing.chunkBuildBudgetMs` | float `(0, 1000]` | `2.0` | **Primary** per-level per-tick wall-clock budget (ms) for draining the NavGrid chunk-build queue (`ChunkNavLoader`, at `onWorldTickEnd`). Elapsed is checked **after each column**, so worst-case overshoot is one column (both drain paths — FIFO and bot-vicinity-nearest). Per-column build cost swings ~15× with terrain (surface ~1 ms, cave ~5 ms — `ChunkBuildBenchmark`), which the old fixed COUNT couldn't adapt to (8 cave columns = ~41 ms of a 50 ms tick); a time budget drains as many columns as safely fit. Bounded above by the `pathing.chunkBuildsPerTick` count backstop. The ceiling is a generous 1 s (not half-a-tick) so the **headless autotest can pin a high budget that never binds** — see the determinism note below. Not read into `BotCaps`. | `pathing.chunkBuildBudgetMs=4.0` |
| `pathing.chunkBuildsPerTick` | int `>= 1` | `64` | **COUNT BACKSTOP** on NavGrid chunk builds per level per tick — **no longer the primary gate** (that is `pathing.chunkBuildBudgetMs`). Keeps a burst of cheap all-air columns from draining unbounded inside the time budget. Default `64` is a safety ceiling, not a per-tick target (was `8` when it was the primary count gate). Not read into `BotCaps`. | `pathing.chunkBuildsPerTick=128` |
| `pathing.hpaFlushBudgetMs` | float `(0, 1000]` | `1.0` | Per-level per-tick wall-clock budget (ms) for the HPA\* region-tier **dirty-leaf flush** (`HpaMaintenance.flush`, at `onWorldTickEnd`) — the region-tier analog of `pathing.chunkBuildBudgetMs`. Elapsed checked after each leaf. A leaf rebuild is ~0.15–1.8 ms, so `1.0` usually drains the (typically small) dirty set fully; a bulk edit (TNT / fill) amortizes over a few ticks. Bounded above by the hardcoded `HpaMaintenance.MAX_LEAVES_PER_TICK` count backstop (`64`). Not read into `BotCaps`. | `pathing.hpaFlushBudgetMs=2.0` |
| `pathing.regionShardLoadBudgetMs` | float `(0, 1000]` | `2.0` | Per-level per-tick wall-clock budget (ms) for the Stage-2 **region-shard lazy-load** drain (`RegionShardLoader`) — the region-persistence analog of `pathing.chunkBuildBudgetMs`. When `hpa.lazyLoad` is on, a coarse-only startup pages shard leaves in on demand; each whole-shard load is atomic (measured ~11–34 ms, tick-safe now the on-disk format is un-gzipped) and this budget bounds how many shards one tick pages in, with a hardcoded ≥1-per-tick count backstop so progress is always guaranteed. Elapsed is checked after each shard (worst-case overshoot one shard). **Ignored under eager-load-all** (`hpa.lazyLoad=false`, the default — no shard is ever requested). Not read into `BotCaps`. | `pathing.regionShardLoadBudgetMs=4.0` |
| `pathing.navReadyRadiusChunks` | int `0..64` | `4` | Radius (in chunks) of the ring around the bot whose NavGrid must be BUILT before the bot plans a path — `N` ⇒ a `(2N+1)²` chunk ring. NavGrids build asynchronously over a few ticks after chunks load and the planner reads an unbuilt cell as AIR, so planning too early picks a truncated-world target (the cold-start canopy bug). The bot **HOLDS** (does not plan) until the ring is built. Default `4`: the block-tier sliding window spans `PathPlan.WINDOW` (=4) level-0 regions — each a 16-block chunk — so the far window target sits up to 3 chunks ahead; `4` covers that window plus a 1-chunk margin (and ⊇ the gather SCAN volume, radius 3). `0` disables the gate (plan immediately, pre-gate behaviour). Not in `BotCaps` — read per readiness poll by `BotNavigator`, `BotGatherer`, and the `BoxedInCourse`/`ParkourCourse` harnesses. | `pathing.navReadyRadiusChunks=0` |
| `pathing.navReadyTimeoutTicks` | int `1..72000` | `150` | How many consecutive ticks the bot waits for that readiness ring before giving up and telling the owner it can't get terrain data. A give-up **BACKSTOP only** — the gate itself is state-based (it polls real `NavStore` residency and proceeds the instant the ring is built), so on a healthy server the wait is 1–2 ticks and this never fires. It exists so a genuinely un-loadable area (world border, permanently missing chunk) fails cleanly instead of hanging. Default `150` (~7.5 s at 20 t/s). Same consumers as the radius. | `pathing.navReadyTimeoutTicks=300` |

> **Determinism convention — the headless autotest pins HIGH budgets (`internal_docs`-durable, do not lose this):**
> The time-budget drains (`ChunkNavLoader`, `HpaMaintenance.flush`) are wall-clock-scheduled, so the *number*
> of columns/leaves drained per tick varies run-to-run with machine timing. That is fine — even good — in
> production (adaptive scheduling), but it would make the headless autotest (`scripts/run-autotest.ps1`) a
> non-reproducible regression oracle: a different per-tick drain count can shift when nav/region data becomes
> available and thus which skeleton a mid-run search reads. The ratified pin for a determinism run is
> **`pathing.chunkBuildBudgetMs = 100`** and **`pathing.hpaFlushBudgetMs = 100`** (high — never bind) with
> **`pathing.chunkBuildsPerTick = 8`** (and the hardcoded `MAX_LEAVES_PER_TICK = 64` for the flush). With the
> ms budgets never binding, the **fixed count backstops govern**, so per-tick drain counts are identical
> across same-seed runs. Production uses the low defaults (`2.0` / `1.0`) for adaptive scheduling; the
> autotest trades that for reproducibility. The generous 1 s clamp ceiling on the two ms keys exists
> precisely so `100` is a legal, un-clamped value — `TimeBudgetConfigTest.highBudgetForAutotestDeterminismIsAcceptedNotClamped`
> guards exactly that. **Note (verified against the tree):** the autotest template
> `scripts/autotest/orebit.properties` currently pins only `pathing.async=false` and
> `pathing.syncSearchBudgetNodes=40000` — the three drain keys above are NOT in the template, so an autotest
> run today uses the low adaptive defaults. Add them to the template when a drain-timing-sensitive
> regression needs the pin.

### `hpa.*` — the persisted region tier

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `hpa.persistIntervalTicks` | int `0..16000000` | `6000` | Cadence (server ticks) of the background crash-insurance flush of the persisted HPA region tier, and only for dimensions with shards marked dirty since their last flush. **A safety net only** — the authoritative flush runs on a graceful `SERVER_STOPPING` regardless (the primary trigger for the idle-auto-stop deployment). `0` disables the periodic flush (stop flush still runs). Not read into `BotCaps`; read per tick by `RegionPersistence.tick`. The pass this interval TRIGGERS is itself spread across ticks under `hpa.persistFlushBudgetMs` (it no longer writes every dirty shard in one tick). **On-disk layout is `.mca`-style SHARDED** (`NOTES-perf-and-persistence.md`), not the old per-dimension `hpa.bin`/`res.bin` blobs: `<world>/orebit/<dim>/hpa.<X>.<Z>.bin` (cost levels 0–5 for the level-5 shard at `X=chunkX>>5, Z=chunkZ>>5`) + `hpa.coarse.bin` (cost level 6) + `res.<X>.<Z>.bin` (resource levels 0–5) + `res.coarse.bin` (resource levels 6–21, the global `/bot find`/`report` tally). Persisted files are a **cache** — a bad magic / version / IO error treats the file as absent and the live world rebuilds it. The startup load path is chosen by `hpa.lazyLoad`: eager `RegionPersistence.loadAll` (default) vs. coarse-only + on-demand shard paging. | `hpa.persistIntervalTicks=1200` |
| `hpa.persistFlushBudgetMs` | float `(0, 1000]` | `2.0` | Per-level per-tick wall-clock budget (ms) for that periodic crash-insurance flush drain (`RegionPersistence.tick`) — the persistence analog of `pathing.hpaFlushBudgetMs`. The interval TRIGGERS the pass; this budget then bounds how much of the dirty-shard backlog is written each tick, the pass RESUMING on later ticks until it clears (the two coarse files written LAST, deferred to a later tick if the budget is spent). That turns the old one-tick flush spike (a whole dimension's dirty shards + both coarse files at once, measured ~1.9 s) into a steady trickle. Elapsed checked after each shard (worst-case overshoot one shard), with a hardcoded ≥1-shard-per-tick backstop so progress is guaranteed. Atomicity isn't required — each shard file is an independent atomic replace and the `SERVER_STOPPING` flush is authoritative — so spreading writes across ticks is safe. Not read into `BotCaps`. | `hpa.persistFlushBudgetMs=8.0` |
| `hpa.lazyLoad` | boolean | `false` | Page the persisted region tier in **lazily** (Stage-2 bounded region RAM): at server start load ONLY the per-dimension coarse levels (`RegionPersistence.loadCoarseOnly`, which also indexes the shard files by parsing `(X,Z)` out of their filenames) and stream each per-shard leaf file in on demand as the planner touches it (the atomic `RegionShardLoader`, budgeted by `pathing.regionShardLoadBudgetMs`) — instead of eager-loading every shard up front (`loadAll`). Bounds RAM to the coarse tier + the shards actually visited. **Default `false`** — eager-load-all stays the shipped behaviour until the whole bounded-RAM stage is in-game-verified. **Requires a server restart to change** (it governs the startup load path; read once in `OrebitCommon`'s `onServerStarted` hook). | `hpa.lazyLoad=true` |
| `hpa.residentLeafCap` | int `>= 0` | `0` | The Stage-2 **bounded region RAM** target: the maximum number of resident BUILT level-0 cost leaves (the dominant region-tier RAM cost, ~1.6–5.8 KB each) the cold-shard evictor (`RegionEvictor`) keeps paged in. **Default `0` = UNBOUNDED / eviction OFF** — the evictor is a no-op, so bounded RAM stays opt-in until the stage is in-game-verified. A positive value bounds RAM: once the resident built-leaf count exceeds it, the evictor pages the coldest shards whose backing chunk columns are **all currently unloaded** (LRU by last-touch, flushing any dirty shard first) back to disk — keeping the coarse (level-6) tier resident, so long-range planning still works over evicted regions — and the clobber-guard + `RegionShardLoader` page them back in on demand (byte-identical round-trip). Pairs naturally with `hpa.lazyLoad` (eviction converts an eager-loaded shard into a persisted-non-resident one either way). Read once per eviction sweep off `onWorldTickEnd`, never on the search hot path. | `hpa.residentLeafCap=4096` |

### `doors.*` — how does the bot deal with doors (and trapdoors and fence gates) in its path?

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `doors.toggle` | boolean | `true` | The bot may OPEN/CLOSE hand-toggleable **doors, trapdoors AND fence gates** (wood/copper doors+trapdoors, every gate — the owner-ratified single family key, DESIGN-trapdoors.md §5, DESIGN-fence-gates.md §3) by right-clicking, preferring that over smashing them or routing around. **The only ability-style key that rides `BotCaps`** — `Config.toBotCaps()` folds it into `BotCaps.mayToggleDoors`, which `MovementContext.mayToggleDoors`/`doorSetClears`/`canToggleExitDoor` (and the trapdoor twins `trapdoorSetClears`/`trapdoorSetFloors`/`trapdoorSetClearsVertical`, and the face-agnostic gate arm `gateSetClears`) gate the planner's cheap toggle edit on, and which occupies **bit 3 of the realizability signature** (`BotCaps.realizabilitySig`) — so a toggles-on and a toggles-off search record distinct crossing theorems. Default `true` (DOORS P3: the follower operates doors for real — opens a closed door before crossing, closes it again on a hallway-corner exit; trapdoors ride the same executor pre-pass — open a hatch to drop through, close one into a floor; fence gates too — opened to walk through, never closed behind). Set `false` as a kill-switch to fall back to P1 behaviour (an already-open door/hatch/gate is walked through, a closed one is mined — or routed around when protected; note a closed FENCE GATE then becomes a **hard wall** under the default config, since `#minecraft:fence_gates` is in `mining.protectedBlocks` and the toggle was the only way through — DESIGN-fence-gates.md §3). Iron doors and iron trapdoors are never hand-toggleable regardless; no iron fence gate exists. Note the OPEN/CLOSE path never consults the PROTECTED bit, so protecting doors/trapdoors/gates (the default set does) blocks BREAKING them only, not operating them. | `doors.toggle=false` |

### `crafting.*` — how does `/bot craft` deal with 3x3 recipes needing a table?

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `crafting.placeTable` | boolean | `true` | When a 3x3 recipe needs a crafting table and none is within `crafting.tableSearchRadius`, the bot may PLACE a temporary one from its inventory — crafting the table itself first (a 2x2 craft from planks) when it only carries the makings (DESIGN-bot-abilities.md §3.5, the owner's "conditionally place-then-break" note). `false` → the bot refuses instead ("no crafting table nearby"). Executor-read (`BotCrafter`), hot-reloadable, never in `BotCaps`. | `crafting.placeTable=false` |
| `crafting.reclaimTable` | boolean | `true` | After crafting on a temporary table the bot itself placed, break it (timed, real drops) and take it back. A deliberate task break — `mining.protectedBlocks` is a PATHING policy and never gates the hands (owner ruling), so no waiver machinery is needed. `false` → placed tables stay in the world and the bot says where. | `crafting.reclaimTable=false` |
| `crafting.tableSearchRadius` | int `0..48` | `16` | How far (blocks) `/bot craft` looks for an existing crafting table before considering placing one — the resource layer's live section sweep (`ResourceScan.nearestLoadedCell`; only loaded chunks are seen; the 48 ceiling matches the sweep volume, a wider radius would silently find nothing). `0` disables the search entirely. | `crafting.tableSearchRadius=32` |

### `farming.*` — how does `/bot farm` tend the fields?

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `farming.workRadius` | int `4..48` | `16` | Horizontal half-extent (blocks) of the box a farm pass surveys around where the command was issued (vertical band fixed ±4). `/bot farm` is a PERSISTENT, follow-like state: each work cycle harvests every mature known crop in the box (a deliberate task break — maturity is the farmer's own rule), replants/plants bare farmland from carried seeds, sweeps up its own drops (item-lifecycle, no timers) — then WATCHES the farm, re-surveying on a 10s debounce so later-maturing crops get tended too, until another command switches the mode. Executor-read (`BotFarmer`), fully hot. | `farming.workRadius=8` |
| `farming.till` | boolean | `true` | A work cycle may TILL new ground (grass/dirt/dirt path, air above, water in the vanilla 9×9×2 hydration box — Chebyshev 4 at the cell's Y and Y+1, waterlogged counts) when the bot carries a hoe AND seeds — i.e. it may EXPAND the farm. `false` = tend existing farmland only. Tilling/planting run the REAL vanilla use path (`ItemStack#useOn` — durability, sounds, its own gates) and are verified by re-reading the block. | `farming.till=false` |

### `combat.*` — does the bot defend itself?

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `combat.defend` | boolean | `true` | While any mob has DECLARED the bot its target (`Mob#getTarget() == bot` — the mob's own state, never a proximity heuristic), a pre-dispatch combat interrupt consumes the tick: the current activity pauses in place and resumes when the threat is gone. Per-mob strategies: creeper knockback discipline (standoff ≥4 while recharging, full-charge sprint hits, disengage past the 7-block keep-swelling bound), skeleton rush, melee default — all constants source-verified. Naturally QUIESCENT while `survival.takesDamage=false` (mobs never target an abilities-invulnerable player). | `combat.defend=false` |
| `combat.scanRadius` | int `8..32` | `16` | Half-extent (blocks) of the per-tick threat scan box. A mob targeting from farther is engaged when it closes in (it is pathing to the bot by definition). | `combat.scanRadius=24` |

### `building.*` — how does `/bot build` execute schematics?

| Key | Type / range | Default | Meaning | Example |
| --- | --- | --- | --- | --- |
| `building.clearMismatches` | boolean | `true` | A build may BREAK blocks occupying a schematic cell with the wrong state (a timed survival break, real drops; `mining.protectedBlocks` STILL refuses — refused cells are counted in the final report, never forced). `false` = the build only places into empty cells and reports the occupied ones. Executor-read (`BotBuilder`), fully hot. | `building.clearMismatches=false` |

## Mapping to `BotCaps`

`Config.toBotCaps()` folds the placement / mining / pathing knobs into the capability gate the block-tier A\*
threads per search:

- `canBreak = mining.canMine`, `maxBreakHardness = mining.maxHardness`,
  `allowUnbreakable = mining.allowUnbreakable`
- `canPlace = placement.canPlace`
- `maxNodes = pathing.syncSearchBudgetNodes`, `greedyWeight = pathing.greedyWeight`,
  `boxedInScanRadius = pathing.boxedInScanRadius` (the proactive boxed-in seal-scan box half-extent
  `PathPlan` reads off `caps`; a search knob, excluded from the realizability signature)
- `costPerHitpoint = pathing.costPerHitpoint` — the unified ticks-per-HP damage price every
  damage-as-cost term reads (hazard transit + fall damage)
- `mayToggleDoors = doors.toggle` (the one ability-namespace key on `BotCaps`; unlike
  `boxedInScanRadius` it IS in the realizability signature, bit 3)
- `jumpHeight = 1` (fixed; not yet an owner knob)
- `takesDamage = survival.takesDamage`, which also derives the fall window: a mortal bot gets the
  default safe/max fall distances, an immune bot gets unlimited (`IMMUNE_FALL` — every drop free).

`consumesBlocks`/`consumesTools`, the tick model, and the `hunger`/`needsBreath` flags are **not** in
`BotCaps`: they drive the follower body and the mining-tick model (`MiningModel`), not move generation, so
their consumers read `Config`/`ConfigLoader` directly. The exception is `survival.takesDamage`, which DOES
ride into `BotCaps.takesDamage` — the planner prices damage as cost (fall window, pass-through hazard
surcharge), so mortality is a move-generation fact too.

## How changes are picked up (restart vs. hot-reload)

- **At server start:** `OrebitCommon.init`'s `onServerStarted` hook calls `ConfigLoader.load(server)` once —
  parse + validate into a `Config`, derive a `BotCaps`, then build the `MiningModel` tick tables. Both the
  `Config` and `BotCaps` are cached in statics (`ConfigLoader.config()` / `ConfigLoader.botCaps()`).
- **Hot-reload (no restart):** run **`/bot config reload`** in-game. It re-reads the same file, re-installs the
  cached `Config` + `BotCaps`, and re-bakes the `MiningModel` tick tables (so a changed `ticksByHardness` /
  `ticksToMineFlat` model takes effect immediately), re-bakes the region tier's forward place model
  (`RegionPlaceModel.bakeForward(placeBaseCost, removalCostWeight)`), and re-derives the protected-block
  table. The command confirms with the new `maxNodes`, `greedyWeight`, `costPerHitpoint`, `canMine`,
  `canPlace`.
- **Exception — `mining.protectedBlocks` needs a restart to fully apply:** the list is baked into the
  `NavBlock` classification fingerprint (the PROTECTED descriptor bit) and nav-grid sections cache the
  navtypes they were classified with, so grid data built before a list change keeps the old fingerprints
  until its chunks rebuild. A `/bot config reload` re-derives the table (fresh classifications are
  correct), logs a staleness warning, and the **execution-side refusal applies immediately** — so a
  reload is safe, just not planner-complete until restart/rebuild. `mining.allowUnbreakable` has no such
  caveat (it rides `BotCaps`, not the fingerprint — fully hot-reloadable).
- **Exception — the `pathing.async` trio needs a restart:** `pathing.async` and `pathing.maxThreads` size
  and build the background planner pool **once at init**, so a `/bot config reload` cannot switch sync↔async
  or resize the pool (the reload does drain the pool before rebaking the shared cost tables — see
  `internal_docs/DESIGN-background-pathfinding.md`). `pathing.asyncSearchBudgetMs` is read per search, so a reload
  does change it live while async is already on — but toggling async itself is restart-only.
- **Exception — `hpa.lazyLoad` needs a restart:** it selects the STARTUP load path
  (`RegionPersistence.loadCoarseOnly` + on-demand shard paging vs. `loadAll`), read once in
  `OrebitCommon`'s `onServerStarted` hook, so a reload cannot switch an already-loaded tier. The rest of the
  `hpa.*` group is hot (`persistIntervalTicks`/`persistFlushBudgetMs` are read per flushing tick,
  `residentLeafCap` per eviction sweep), as are the `pathing.*` per-tick budgets and the `navReady*` gate.
- **`doors.toggle` is hot** the same way the other `BotCaps` knobs are: the reload re-derives `botCaps`, and
  the follower reads the live cache per replan — so it applies on the bot's next plan.
- **`crafting.*` / `farming.*` / `combat.*` / `building.*` are fully hot:** the ability keys are
  executor-read (`BotCrafter`/`BotFarmer`/`BotFighter`/`BotBuilder`) per run/phase/tick, so a
  `/bot config reload` applies to the next `/bot craft` / `/bot farm` / threat / `/bot build`. The reload also re-bakes the `/bot craft` RECIPE INDEX
  (`RecipeIndex.bake`) as a courtesy, so a datapack `/reload`'s recipe changes are picked up
  without a server restart (the index otherwise bakes once at `SERVER_STARTED`).
- **When it takes effect on the bot:** the follower reads the live `ConfigLoader` cache **per replan**
  (`caps()` → `ConfigLoader.botCaps()`, `placeBlock()` → `ConfigLoader.config().conjuredBlockState()`), so a
  reload applies on the bot's **next plan** — no per-tick or per-A\*-node cost (the parse is paid once; the hot
  loop reads search-start locals).

## Validation (clamp-and-warn, never crash)

`ConfigValidator` parses each key into the typed `Config`, emitting a one-line warning for anything it has to
fix, and never failing the load:

- `pathing.syncSearchBudgetNodes` clamped to `>= 1`.
- `pathing.greedyWeight` clamped to `>= 1.0`.
- `pathing.costPerHitpoint` clamped to `>= 0.0` (the `weightNonNeg` helper).
- `pathing.warmupBudgetMs` clamped to `0..60000`.
- `pathing.maxThreads` clamped to `1..64` (a sanity rail — the real `[1, cores − 2]` clamp happens at pool
  start, where the host core count is known).
- `pathing.asyncSearchBudgetMs` clamped to `1..10000` (a >10 s per-search budget is treated as a config typo).
- `pathing.chunkBuildBudgetMs` / `pathing.hpaFlushBudgetMs` / `pathing.regionShardLoadBudgetMs` /
  `hpa.persistFlushBudgetMs` clamped to `0.1..1000.0` (positive float; the `floatClamped` helper — all four
  per-tick drain budgets share the rail). The generous 1 s ceiling admits the high, never-binding
  determinism pin (`100`).
- `pathing.chunkBuildsPerTick` clamped to `1..4096` (the count backstop; `0` would stall the nav pipeline).
- `pathing.navReadyRadiusChunks` clamped to `0..64` (`0` disables the readiness gate; the ceiling is a typo rail).
- `pathing.navReadyTimeoutTicks` clamped to `1..72000` (~1 hour ceiling; a give-up backstop, never `0`).
- `pathing.boxedInScanRadius` clamped to `1..16` (a plan-entry cost knob; `0` would be a degenerate 1-cell box,
  a wide box just costs more at plan-entry).
- `pathing.async` is a boolean (defaults to `Config.DEFAULT` on anything that isn't exactly `true`/`false`).
- `hpa.persistIntervalTicks` clamped to `0..16000000` (`0` disables the periodic flush; the ~9.5-day ceiling
  is a typo rail).
- `hpa.residentLeafCap` clamped to `0..Integer.MAX_VALUE` (`0` = unbounded / eviction off; no meaningful
  upper rail — a large cap simply never binds).
- `hpa.lazyLoad` is a boolean (same true/false-or-default rule).
- `doors.toggle` is a boolean (same rule).
- `mining.maxHardness` clamped to `0..255` (`BotCaps.UNBREAKABLE` is the ceiling constant).
- `mining.ticksToMineFlat` clamped to `0..Integer.MAX_VALUE`.
- `mining.unbreakableHardness` clamped to `1..10000000` (the synthetic pseudo-hardness deliberately may
  exceed 255 — it is not stored in the 8-bit descriptor field).
- `placement.removalCostWeight`, `placement.placeBaseCost`, and `mining.breakBaseCost` clamped to `>= 0.0`
  (the `weightNonNeg` helper).
- `mining.protectedBlocks` parsed per entry (`ProtectedBlocks.parse`): each malformed id / tag warns and is
  skipped individually — the remaining entries still apply. An **absent** key parses `ProtectedBlocks.DEFAULT_SPEC`
  (the broad default set); a **present** key (even empty) is honored verbatim. On older MC versions the
  version-variant ids in the default set warn+skip (harmless); missing tags are silent.
- `crafting.tableSearchRadius` clamped to `0..48` (`0` disables the search; the ceiling matches the live-scan
  sweep volume).
- `farming.workRadius` clamped to `4..48` (a garden to a large field).
- `combat.scanRadius` clamped to `8..32` (the floor covers melee threats; the ceiling bounds the
  per-tick entity query).
- Booleans default to their `Config.DEFAULT` value on anything that isn't exactly `true`/`false`.
- `placement.conjuredBlock` falls back to `minecraft:cobblestone` if it doesn't resolve to a real block on the
  running version.
- A missing key uses its default; a missing file writes the commented default and uses `Config.DEFAULT`.

## Example: a weak survival bot

```properties
# A fragile bot that can be killed, mines only soft blocks slowly with real tools,
# bridges from its own inventory, beelines harder to save CPU, and treats its
# hitpoints as very expensive (detours far around hazards and big drops).
survival.takesDamage=true
survival.hunger=true
placement.consumesBlocks=true
placement.conjuredBlock=minecraft:dirt
mining.consumesTools=true
mining.maxHardness=3
mining.ticksByHardness=true
pathing.greedyWeight=3.0
pathing.costPerHitpoint=500
```
