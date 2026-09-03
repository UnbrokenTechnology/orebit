package com.orebit.mod;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.orebit.mod.commands.OrebitCommands;
import com.orebit.mod.config.ConfigLoader;
import com.orebit.mod.pathfinding.async.PlanExecutor;
import com.orebit.mod.pathfinding.blockpathfinder.MiningModel;
import com.orebit.mod.pathfinding.blockpathfinder.ReadCensus;
import com.orebit.mod.pathfinding.regionpathfinder.RegionPlaceModel;
import com.orebit.mod.platform.PlatformEvents;
import com.orebit.mod.platform.Worlds;
import com.orebit.mod.worldmodel.hpa.HpaMaintenance;
import com.orebit.mod.worldmodel.persistence.RegionEvictor;
import com.orebit.mod.worldmodel.persistence.RegionPersistence;
import com.orebit.mod.worldmodel.persistence.RegionShardLoader;
import com.orebit.mod.worldmodel.pathing.ChunkNavLoader;
import com.orebit.mod.worldmodel.pathing.NavGridUpdater;
import com.orebit.mod.worldmodel.pathing.NavReclaim;
import com.orebit.mod.worldmodel.pathing.NavWarmup;

import net.minecraft.server.level.ServerLevel;

/**
 * Loader-agnostic entry point. Each platform module (fabric, forge, neoforge) calls
 * {@link #init(PlatformEvents)} from its native initializer, passing an implementation
 * that bridges that loader's events to ours.
 */
public final class OrebitCommon {
    public static final String MOD_ID = "orebit";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private OrebitCommon() {}

    public static void init(PlatformEvents events) {
        // Owner capability config (PRD §10 Phase 1a): load config/orebit.properties
        // from the run dir once the server is up (the MinecraftServer is the loader-agnostic anchor the
        // ConfigDir seam reads the run dir from), generating a commented default file on first run. This
        // installs the active Config + the derived BotCaps the pathfinder and follower read; defaults
        // reproduce today's behaviour, so nothing changes until the owner edits the file.
        events.onServerStarted(ConfigLoader::load);

        // Mining tick/feasibility table (PRD §10 Phase 1c-1d):
        // precompute the resident mining-tick tables ONCE the block registry (and thus the NavBlock navtype
        // table) is populated. Referencing MiningModel.buildTable() forces NavBlock's static-init first, so
        // the tables cover every navtype/field-key. Threads the loaded mining-time config (ticksByHardness /
        // ticksToMineFlat) — registered AFTER ConfigLoader::load above, so the active Config is already
        // installed here. Off any hot path (one-time at server start); the A* then reads the table by index,
        // never recomputing mining time per node (favour-cpu-over-ram). Re-baked on /bot config reload too
        // (ConfigLoader.reload) so a changed mining-time model takes effect without a restart.
        events.onServerStarted(server -> MiningModel.buildTable(
                ConfigLoader.config().ticksByHardness(), ConfigLoader.config().ticksToMineFlat(),
                ConfigLoader.config().unbreakableHardness()));

        // Region-tier FORWARD place model (owner ruling 2026-08-02) — the place-side sibling of the bake above,
        // and baked here for exactly the same reason: the pathfinder must NOT touch ConfigLoader itself, because
        // Config.DEFAULT holds a Block and reading it from a search initializes the Blocks registry (measured:
        // it broke 368 headless tests with ExceptionInInitializerError). Inventory-blind by design so the region
        // skeleton's shape is stable as the bot's gear changes, but config-aware via these two knobs. Re-baked on
        // /bot config reload (ConfigLoader.reload) like the mining table.
        events.onServerStarted(server -> RegionPlaceModel.bakeForward(
                ConfigLoader.config().placeBaseCost(), ConfigLoader.config().removalCostWeight()));

        // Craftable-recipe index (DESIGN-bot-abilities.md §3.3): enumerate the server's shaped +
        // shapeless crafting recipes into the version-free RecipeIndex behind /bot craft. Recipes
        // are DATAPACK-loaded per server (they don't exist at static-init or under a bare registry
        // bootstrap), and SERVER_STARTED fires after the datapack load — the same window the
        // MiningModel bake above relies on. One cold enumeration per boot; a datapack /reload is
        // picked up on the next /bot config reload (ConfigLoader.reload re-bakes as a courtesy).
        events.onServerStarted(com.orebit.mod.crafting.RecipeIndex::bake);

        // Farmable-crop kinds (DESIGN-bot-abilities.md §4): resolve each CropKind's vanilla
        // block/item through the id seams once the registries are bound. Registry-only (no
        // datapack dependency); unit tests bake the same table under Bootstrap.
        events.onServerStarted(server -> com.orebit.mod.farming.CropKinds.bake());

        // Boot-time pathfinder JIT warm-up (worldmodel.pathing.NavWarmup): ~500 synthetic
        // searches over a private in-memory fixture so the first REAL search doesn't run interpreted/C1-cold
        // (~16 ms for a 2-node search — landing on a live player tick, since the
        // bot spawns on join). SYNCHRONOUS on the server thread deliberately: JIT warmth is JVM-global, but
        // the ThreadLocal search scratch and the unsynchronized NavSectionPool are tick-thread-confined.
        // Registered AFTER ConfigLoader::load (reads the pathing.warmup keys + the owner's real BotCaps) and
        // AFTER MiningModel.buildTable (movements price breaks from its table; NavWarmup refuses to run
        // un-baked). SERVER_STARTED fires before the tick loop serves players, so no real search races it.
        events.onServerStarted(server -> {
            if (ConfigLoader.config().warmup()) {
                NavWarmup.run(ConfigLoader.config().warmupBudgetMs());
            }
        });

        // Background planner pool (DESIGN-background-pathfinding.md §3): started once, AFTER ConfigLoader::load
        // (reads pathing.async/maxThreads/asyncSearchBudgetMs) and after the warm-up above (JIT is warm before
        // the first submitted search; each pool thread warms its own ThreadLocal scratch as it starts). When
        // pathing.async=false this never runs, PlanExecutor.instance() stays null, and every search remains
        // synchronous on the tick thread, node-capped by pathing.syncSearchBudgetNodes.
        events.onServerStarted(server -> {
            if (ConfigLoader.config().asyncPathing()) {
                PlanExecutor.start(ConfigLoader.config().maxThreads(), ConfigLoader.config().asyncSearchBudgetMs());
            }
        });

        // World-model persistence (NOTES-perf-and-persistence.md §2/§5): eager-load every dimension's persisted
        // HPA region tier (cost fragments + resource tallies) at server start so the bot's memory of explored
        // terrain survives a restart — the point of the Exaroton-style idle-auto-stop deployment. Registered
        // AFTER ConfigLoader::load (loadAll itself needs no config, but the periodic flush below reads
        // hpa.persistIntervalTicks). SERVER_STARTED runs on the tick thread before any player joins, so the
        // interning + coarse-level replay race nothing. Missing/corrupt files rebuild from the live world.
        //   hpa.lazyLoad (Stage-2 bounded region RAM) switches the startup load path: TRUE = coarse-only startup
        // (loadCoarseOnly loads only the per-dimension coarse levels + indexes the shard files, and
        // RegionShardLoader pages shards in on demand — bounds RAM); FALSE (the shipped default until the whole
        // stage is in-game-verified) = the eager loadAll above. loadCoarseOnly needs the config, so this stays
        // registered after ConfigLoader::load.
        events.onServerStarted(server -> {
            if (ConfigLoader.config().lazyLoad()) {
                RegionPersistence.loadCoarseOnly(server);
            } else {
                RegionPersistence.loadAll(server);
            }
        });

        // The authoritative flush: on a graceful stop, after the tick loop halts (no concurrent writer), write
        // every explored dimension's region tier. This is the PRIMARY persistence trigger for the auto-stop /
        // restart deployment (clean shutdown). Loaders not wiring onServerStopping (the interface default is a
        // no-op) still get crash-insurance from the periodic flush below.
        events.onServerStopping(RegionPersistence::flushAll);

        // Drop the persistence bookkeeping AFTER the authoritative flush above (callbacks fire in registration
        // order). This releases the ServerLevel map keys the dirty/tick maps hold, so on an integrated-server
        // world reload in the same JVM (exit-to-menu then load another world) the old levels can be GC'd —
        // matching the RegionGrid.clear/HpaMaintenance.clear server-stop teardown idiom. flushAll already
        // removes each level from DIRTY_SHARDS/COARSE_DIRTY but leaves TICKS_SINCE_FLUSH; clear() drops all three.
        events.onServerStopping(server -> RegionPersistence.clear());

        // Read census auto-dump (ReadCensus — armed only by -Dorebit.readcensus=true, otherwise this lambda's
        // body is a constant-false branch). Exists so the HEADLESS autotest is a usable census scenario: it
        // drives real frozen-master terrain reproducibly but has no chat surface to run `/bot census dump`
        // from, so without a stop hook its numbers would die with the JVM. Interactive sessions can still
        // dump on demand (and mid-session, which the stop hook cannot do) via the command.
        events.onServerStopping(server -> {
            if (ReadCensus.ENABLED) {
                LOGGER.info("[Orebit] read census: {}",
                        ReadCensus.dump(new java.io.File("orebit-read-census.txt")));
            }
        });

        // SLOWTICK telemetry heartbeat (SlowTickMonitor) — a DIAGNOSIS instrument, no behaviour change. Registered
        // FIRST among the onWorldTickEnd hooks (loader seams fire them in registration order) so it rolls the
        // per-server-tick boundary — emitting the just-closed tick's attribution line + resetting the phase
        // accumulators — BEFORE any phase hook below accumulates into the new tick. Runs unconditionally every
        // level every tick so an idle tick still advances the boundary (else empty ticks collapse into one false
        // "slow" tick). Multi-dimension double-counting is avoided by keying on the server tick number: the
        // 2nd/3rd dimension's tick-end this server tick shares the number and never re-rolls.
        events.onWorldTickEnd(SlowTickMonitor::onLevelTickEnd);

        // Budgeted periodic flush (crash insurance): once per level-tick advance a per-dimension counter and,
        // every hpa.persistIntervalTicks, re-write only dimensions marked dirty since the last flush. Wired for
        // ALL loaders/eras here (unlike onServerStopping), so even an impl that leaves onServerStopping on the
        // default no-op still persists recent state. Cheap when clean (one counter bump + a dirty-set test).
        events.onWorldTickEnd(level -> { final long t = System.nanoTime(); RegionPersistence.tick(level); SlowTickMonitor.persist(t); });

        // Stage-2 on-demand region-shard lazy-load drain (NOTES-perf-and-persistence.md §4):
        // once per level-tick, page in any shards the clobber-guard / RegionGrid.ensureLeaf requested, atomically
        // and under the pathing.regionShardLoadBudgetMs budget. Registered unconditionally: under eager-load-all
        // (hpa.lazyLoad=false) the residency's persisted-shard index is empty, so nothing is ever requested and
        // this is a cheap per-tick queue-empty test. Sits beside RegionPersistence::tick / HpaMaintenance::flush.
        events.onWorldTickEnd(level -> { final long t = System.nanoTime(); RegionShardLoader.drain(level); SlowTickMonitor.shardLoad(t); });

        // Stage-2 cold-shard EVICTION (NOTES-perf-and-persistence.md §4): once per
        // level-tick, if resident built L0 cost leaves exceed hpa.residentLeafCap, page the coldest FULLY-UNLOADED
        // shards back to disk (LRU, flush-if-dirty first, keep the coarse tier resident) until back under cap. This
        // is the half that actually BOUNDS live region RAM; the RegionShardLoader drain above pages evicted shards
        // back in on demand. Registered unconditionally: with hpa.residentLeafCap=0 (the default) it is a no-op
        // (eviction off). Sits beside RegionPersistence::tick / RegionShardLoader::drain.
        events.onWorldTickEnd(level -> { final long t = System.nanoTime(); RegionEvictor.sweep(level); SlowTickMonitor.evict(t); });

        // NavSection retirement drain (DESIGN-background-pathfinding.md §4.1): once per level-tick, advance
        // the reclamation epoch and return retired sections to the pool once no in-flight background search
        // can still hold them. With async off this degrades to a one-tick recycle deferral (minActiveStamp()
        // is MAX_VALUE with no executor) — behaviourally invisible, so it is registered unconditionally.
        events.onWorldTickEnd(level -> NavReclaim.tick(PlanExecutor.minActiveStamp()));

        // World-model pipeline (PRD Phase 1): recompute a per-chunk nav grid on load and store it
        // (NavStore), recycling on unload. NavBlock is now a short-indexed packed-long table (the
        // old byte index overflowed) and the section reader is the self-degrading SectionPalette, so
        // this is safe across loaders/versions. Builds are deferred to the tick thread and budgeted
        // (ChunkNavLoader.MAX_BUILDS_PER_TICK) so idle players take no measurable hit. Nothing
        // consumes the grid yet — the pathfinder is the next milestone.
        ChunkNavLoader.register(events);

        // Block-update hook: keep the nav grid live as the world changes (player/bot mining, building,
        // pistons, fluids) by patching the changed cell + its within-section neighbourhood — no whole-
        // chunk rebuild. The trigger is the setBlockState mixin (overlay) firing BlockChangeEvents; until
        // that overlay lands this is inert. Retires the follower's per-replan refreshNavData shim.
        NavGridUpdater.register();

        // Deferred block-edit drain, the world-tick-end catch-all flush barrier
        // (PERF-DESIGN-navgrid-edit-batching.md §4.4): NavGridUpdater queues tracked block changes
        // instead of patching inline; the read paths drain on entry (NavGridView ctor, bot tick start),
        // and this catch-all guarantees the queue is empty across tick boundaries (bounded memory; next
        // tick starts clean). ORDER IS LOAD-BEARING: this MUST be registered BEFORE the
        // HpaMaintenance::flush hook below — its leaf recomputes read the patched grids, and the loader
        // seams fire world-tick-end listeners in registration order (Fabric's END_WORLD_TICK is an
        // array-backed event invoked in registration order; the Forge/NeoForge bridges register a single
        // handler per callback on an ordered bus the same way). One static int test per level per tick
        // when clean.
        events.onWorldTickEnd(NavGridUpdater::flush);

        // HPA* region-tier maintenance (PRD §6.3–6.5 Phase 3; HPA-IMPLEMENTATION.md §10/§12 "3f"):
        // attach the block-change listener that marks the containing level-0 leaf dirty so the cost
        // pyramid stays live as the world changes. Like NavGridUpdater, this is inert until the
        // setBlockState mixin overlay fires BlockChangeEvents, so registering it is harmless. The
        // debounced, budgeted recompute side (HpaMaintenance.flush) is driven from the world-tick-end
        // cadence below — the same cadence ChunkNavLoader drains its build queue on.
        HpaMaintenance.register();

        // World-tick-end drain for the HPA* dirty-leaf backlog: recompute up to MAX_LEAVES_PER_TICK
        // dirty leaves' faces and re-merge their ancestors, once per level per tick. A separate listener
        // (not folded into ChunkNavLoader's tick hook) keeps the region tier's wiring self-contained and
        // ChunkNavLoader untouched. No-op when nothing is dirty / no pyramid exists for the dimension.
        // (SLOWTICK: timed as the hpaFlush phase.)
        events.onWorldTickEnd(level -> { final long t = System.nanoTime(); HpaMaintenance.flush(level); SlowTickMonitor.hpaFlush(t); });

        // Deterministic /bot come|stay|follow|here command surface (no LLM). The common command tree
        // builds on vanilla Brigadier; the loader seam only translates WHEN registration fires.
        OrebitCommands.register(events);

        events.onPlayerJoin(player -> {
            // CRITICAL: placeNewPlayer makes the bot a real PlayerList member, so the join
            // event fires for the bot too. Without this guard, spawning a bot spawns a bot
            // for the bot, ad infinitum (OOM). Never spawn a bot for one of our own bots.
            if (player instanceof FakePlayerEntity) {
                return;
            }
            LOGGER.info("[Orebit] Player {} connected.", player.getName().getString());
            // Defer the spawn to the next server tick. Since 1.20.2 the join handshake gained
            // a configuration phase, so JOIN fires while the client is still entering the PLAY
            // phase; spawning immediately races that transition.
            // Server via the level — Entity.getServer() was removed in MC 1.21.9.
            ((ServerLevel) Worlds.of(player)).getServer().execute(() -> BotManager.spawnBotFor(player));
        });

        events.onPlayerDisconnect(player -> {
            if (player instanceof FakePlayerEntity) {
                return; // our own bot leaving — nothing to clean up for it
            }
            LOGGER.info("[Orebit] Player {} disconnected.", player.getName().getString());
            // Marshal the teardown onto the SERVER THREAD (mirrors the deferred spawn in onPlayerJoin).
            // This event fires on the network (Netty) thread; removeBotFor -> PlayerList.remove(bot) mutates
            // the player list + entity section manager and SAVES the bot's player data. Doing that off-thread
            // races the server thread — most visibly on Save & Exit, where IntegratedServer.halt saves player
            // data at the same instant: the two saves collide on the bot's <uuid>.dat rename
            // (NoSuchFileException) and the concurrent PlayerList mutation kills the shutdown before it
            // completes. The server may already be stopping, in which case the task simply never runs (the
            // whole server is going away) — either way the bot is never removed off-thread.
            ((ServerLevel) Worlds.of(player)).getServer().execute(() -> BotManager.removeBotFor(player));
        });

        // Headless end-to-end scenario harness (the :fabric:<ver>:runAutotest run config): spawns one
        // bot on a known-seed dedicated server, drives one goto, writes a result file, halts. INERT
        // unless the JVM was launched with -Dorebit.autotest (register() is a single property read in
        // production). Registered LAST deliberately: its SERVER_STARTED hook must run after the config /
        // mining-table / warm-up / planner-pool installs above (loader events fire in registration order).
        HeadlessAutotest.register(events);

        // Headless parkour-movement diagnostic (the :fabric:<ver>:runParkour run config): builds a synthetic
        // sky course and drives the bot through isolated single-jump challenges, logging trajectories. Same
        // inert-unless-armed discipline (-Dorebit.parkour); registered after the autotest hook for the same
        // registration-order reason.
        ParkourCourse.register(events);

        // Headless swimming-movement diagnostic (the :fabric:<ver>:runSwim run config): builds a grid of
        // water tanks and drives the bot through isolated swim challenges (cross/dive/rise/prone-thread/
        // bubble-column/kelp/fence), logging trajectories + water state. Same inert-unless-armed discipline
        // (-Dorebit.swim); registered after the parkour hook for the same registration-order reason.
        SwimCourse.register(events);

        // Headless ground-movement (blue-ice / lava) diagnostic (the :fabric:<ver>:runIce run config): builds
        // 1-wide blue-ice paths flanked by lethal lava-curtain walls and drives the bot across them, so the
        // near-frictionless-turn OVERSHOOT (Traverse/Descend/Diagonal sliding off the path into the lava) is a
        // clear PASS/FAIL. Same inert-unless-armed discipline (-Dorebit.ice); registered after the swim hook.
        IceCourse.register(events);

        // Headless ICE-PARKOUR diagnostic (the :fabric:<ver>:runIceParkour run config): sprint-parkours the bot
        // onto ICE/BLUE_ICE landings and measures whether it overshoots off the far end (momentum it can't brake
        // on near-frictionless ground). Same inert-unless-armed discipline (-Dorebit.iceparkour).
        IceParkourCourse.register(events);

        // Headless REAL-WORLD replay diagnostic (the :fabric:<ver>:runReplay run config): loads the owner's
        // hand-built "Swims" world (copied into world/ by scripts/run-replay.ps1, NOT regenerated) and replays
        // the exact reported-failing sequence (/bot stay; /tp Dev_bot 14 -56 1; /bot goto -3 -56 1), tracing the
        // trajectory + water state to reproduce the ejection the synthetic SwimCourse can't. Inert unless armed
        // (-Dorebit.replay); registered last.
        WorldReplay.register(events);

        // Headless BOXED-IN diagnostic (the :fabric:<ver>:runBoxedin run config): builds a sealed bedrock tomb
        // + an open stone platform and drives one goto to each, proving the multi-level proactive boxed-in scan
        // gives up honestly on the sealed goal (navGaveUp + boxedInProven) and reaches the open goal. Same
        // inert-unless-armed discipline (-Dorebit.boxedin); registered last.
        BoxedInCourse.register(events);

        // Headless TRAPDOOR-ARC diagnostic (the :fabric:<ver>:runTrapdoor run config): boxed 1-wide corridors
        // whose only route runs through a trapdoor (open-to-progress, close-to-progress, the flush pocket,
        // the MineDown hatch-drop, close-then-parkour, the §9-3b sandwich needle, and an external mid-crossing
        // re-flip) — the live follower proof of DESIGN-trapdoors.md §9. Same inert-unless-armed discipline
        // (-Dorebit.trapdoor).
        TrapdoorCourse.register(events);

        // Headless FENCE-GATE-ARC diagnostic (the :fabric:<ver>:runGate run config): boxed 1-wide corridors
        // whose only route runs through a fence gate (open-to-cross with exactly one own toggle, the
        // already-open zero-SET control, an external mid-approach re-close, and the doors.toggle=false
        // hard-wall refusal control) — the live follower proof of DESIGN-fence-gates.md §7. Same
        // inert-unless-armed discipline (-Dorebit.gate).
        GateCourse.register(events);
        SubmergeTruthCourse.register(events);


        // Headless TRAPDOOR-LADDER-ARC diagnostic (the :fabric:<ver>:runShaft run config): floating stone
        // slabs bored with 1x1 ladder shafts whose mouth holds an equal-facing trapdoor (open/closed x
        // topdown/bottomup with own-toggle counting, plain-shaft pre-existing-gap controls, and the
        // iron-closed honest-refusal control) — the live follower proof of DESIGN-trapdoor-ladder-climb.md
        // §7. Same inert-unless-armed discipline (-Dorebit.shaft).
        ShaftCourse.register(events);

        // Headless ITERATED-ASCEND diagnostic (the :fabric:<ver>:runStaircase run config): free-standing
        // stone staircases of 1/2/4/8 back-to-back steps, plus a snowy-tread clone of the field surface
        // (zero-collision snow[layers=1] in every feet cell) and a flat-spaced control — the live repro for
        // the 2026-08-10 wedge where the bot ends a climb grounded one block ABOVE the Ascend's intended
        // landing and fail->holds. Same inert-unless-armed discipline (-Dorebit.staircase).
        StaircaseCourse.register(events);

        // Headless MEDIUM-AWARE STATION-KEEPING diagnostic (the :fabric:<ver>:runSwimMine run config): a
        // sealed bedrock tank whose only route east is a flat Traverse out of OPEN WATER — the bot floating
        // with eight cells of water and nothing standable beneath it — through two stone cells it must mine
        // from that float. The live physics proof that SteerControl.stationKeep's fluid branch (the depth
        // autopilot) actually holds a submerged bot for the ~282 ticks the break takes, where the old
        // zero-input hold sank it out of the Traverse's admitted band in ~40. Plus a ladder-hang plug
        // control for the climbable branch. Same inert-unless-armed discipline (-Dorebit.swimmine).
        SwimMineCourse.register(events);

        // Headless SEAM-ANCHORED-REPLAN diagnostic (the :fabric:<ver>:runReplan run config): boxed Traverse
        // corridors the course seals mid-leg to force a seam-seeded mid-motion re-search — a no-edit zero-swap
        // control, the pure-ADOPT detour (park across boundaries, install cursor-0 at the seam), and the
        // U-turn reversal (the 2026-08-18 wedge's own shape, adopted via the seam/on-plan pump and walked
        // back cleanly) — the live follower proof of DESIGN-replan-handoff.md §9.2 (a)-(c); §9.2(d) PANIC is
        // deliberately absent (not deterministically forcible from a harness — see the class Javadoc). Same
        // inert-unless-armed discipline (-Dorebit.replan); run once per pathing.async mode for full coverage.
        ReplanCourse.register(events);
        VineJumpProbe.register(events);
        VineBridgeCourse.register(events);
        LadderShaftCourse.register(events);
        CaveInCourse.register(events);
    }
}
