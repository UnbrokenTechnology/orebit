package com.orebit.mod;

import com.orebit.mod.pathfinding.Destination;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import com.orebit.mod.config.ConfigLoader;
import com.orebit.mod.farming.CropKind;
import com.orebit.mod.farming.CropKinds;
import com.orebit.mod.platform.BotInventory;
import com.orebit.mod.platform.FluidRead;
import com.orebit.mod.platform.ItemLookup;
import com.orebit.mod.platform.ItemUse;
import com.orebit.mod.platform.Worlds;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The {@code /bot farm} machine, owned by {@link AllyBotEntity} (the {@link BotGatherer} component
 * pattern — DESIGN-bot-abilities.md §2.1/§4): a PERSISTENT farming state, follow-like — the bot
 * TENDS the farm around where the command was issued and then KEEPS tending it: when a work cycle
 * finds nothing left to do it enters WATCH and re-surveys on a debounced cadence, so crops that
 * mature later get harvested and replanted indefinitely, until any other command switches the
 * mode (exactly how FOLLOW ends). It harvests every fully-grown crop (a deliberate task break —
 * real drops, auto-picked-up; maturity is this machine's own contract), replants each harvested
 * cell from carried/collected seeds, plants any bare farmland it can seed, and — when it carries
 * a hoe and {@code farming.till} allows — tills hydrated ground (the exact vanilla water rule:
 * any water fluid in the 9×9×2 box, Chebyshev radius 4 at the cell's Y and Y+1, diagonals
 * included, waterlogged counts) and plants that too. Only genuinely BARREN ground (no farmland,
 * no crops, no hydrated tillable anywhere in the box, and nothing ever done) ends the run with
 * "nothing to farm here" — a mis-aimed command, not a farm.
 *
 * <p>Everything is state-verified, never assumed: a till/plant is performed via the REAL vanilla
 * use path ({@link ItemUse#useOnTop} — {@code ItemStack#useOn}, the same code a right-click
 * runs, with its own air-above/canSurvive gates + durability) and then confirmed by re-reading
 * the block; a cell that refuses is blacklisted for the run. Movement rides
 * {@link BotNavigator#driveToward} + the {@code navGaveUp} protocol. Farmland is only ever
 * WALKED on (trampling needs {@code fallDistance > 0.5} — a jump; flat-farm driving never
 * tramples).
 */
final class BotFarmer {

    private final AllyBotEntity bot;

    /** Phases of a {@code /bot farm} run. Stepped one phase per tick by {@link #farmLoopTick}.
     *  SWEEPUP chases the cycle's own drops (yield + seeds, which carry vanilla's pickup delay)
     *  by ITEM LIFECYCLE — the gather-COLLECT pattern, no timers — before the cycle ends, so a
     *  cycle never ends with its harvest lying on the field or its replant unseeded. WATCH is the
     *  persistent idle: stand at the farm and re-survey on a debounced cadence (crop growth is
     *  random-tick — multi-minute medians — so the 10s poll granularity loses nothing). */
    private enum FarmPhase { SURVEY, WORK, SWEEPUP, WATCH }

    /** What a queued work cell needs done. */
    private enum TaskKind { HARVEST, PLANT, TILL }

    /** One actionable cell (crop cell for HARVEST; the SOIL cell for PLANT/TILL). */
    private record FarmTask(TaskKind kind, BlockPos cell) {}

    /** Player interaction reach (blocks, eye→block-centre) — the shared work-cell bound. */
    private static final double FARM_REACH = 4.5;
    /** Vertical survey band around the anchor (farms are flat-ish; ±4 covers terraces). */
    private static final int SURVEY_DY = 4;
    /** WATCH re-survey debounce (ticks) — paces the idempotent world re-poll (the BotNavigator
     *  TERRAIN_RECHECK pattern; crop growth medians are minutes, so 10s granularity is free).
     *  NOT a stuck-detector: nothing is inferred from its expiry, it only spaces a re-look. */
    private static final int WATCH_RECHECK_TICKS = 200;

    private FarmPhase farmPhase;        // current phase (null = inactive)
    private BlockPos farmAnchor;        // where /bot farm was issued — the survey centre
    private final ArrayDeque<FarmTask> workQueue = new ArrayDeque<>();
    /** Cells that refused their action this run (planting failed, unreachable, …) — skipped. */
    private final HashSet<Long> refusedCells = new HashSet<>();
    private int harvested;              // mature crops broken (lifetime — the observation seams)
    private int planted;                // seeds planted, crop verified present (lifetime)
    private int tilled;                 // blocks turned to farmland, verified (lifetime)
    private int cycleHarvested;         // per-cycle slices of the above (the WATCH-transition chat)
    private int cyclePlanted;
    private int cycleTilled;
    /** Whether the box ever showed FARM SUBSTRATE (farmland / a known crop / hydrated tillable) —
     *  distinguishes "watch this farm" from "there is no farm here" when a survey comes up empty. */
    private boolean sawFarmSubstrate;
    /** WATCH: ticks since the last re-survey (the debounced poll pacing). */
    private int watchTicks;
    /** Whether the LAST completed WORK sweep did anything — gates the one follow-up re-survey. */
    private boolean sweepActed;
    /** SWEEPUP: the drop currently being chased (lifecycle-tracked; null = pick the next one). */
    private net.minecraft.world.entity.item.ItemEntity sweepDrop;
    /** SWEEPUP: drops proven unreachable this run (by entity id) — skipped. */
    private final HashSet<Integer> refusedDrops = new HashSet<>();
    /** Forensics only: the last front task logged (Debug-gated change detector). */
    private FarmTask lastLoggedTask;
    /** Reused cursor for the survey/hydration scans (no per-cell allocation). */
    private final BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();

    BotFarmer(AllyBotEntity bot) {
        this.bot = bot;
    }

    // ---- Read-only observation seams (headless harness only; NO logic change) -------------------

    /** Current farm phase name for the harness ({@code "IDLE"} when no run is active). Read-only. */
    String phaseName() {
        return farmPhase == null ? "IDLE" : farmPhase.name();
    }

    /** Mature crops harvested this run. Read-only. */
    int harvestedCount() {
        return harvested;
    }

    /** Seeds planted (crop verified present) this run. Read-only. */
    int plantedCount() {
        return planted;
    }

    /** Cells tilled to farmland (verified) this run. Read-only. */
    int tilledCount() {
        return tilled;
    }

    /** {@code /bot farm} entry point (mode switch/plan reset live on {@link AllyBotEntity#startFarm}). */
    void startFarm() {
        this.farmAnchor = bot.blockPosition().immutable();
        this.workQueue.clear();
        this.refusedCells.clear();
        this.harvested = 0;
        this.planted = 0;
        this.tilled = 0;
        this.cycleHarvested = 0;
        this.cyclePlanted = 0;
        this.cycleTilled = 0;
        this.sawFarmSubstrate = false;
        this.watchTicks = 0;
        this.sweepActed = true; // let the first survey run unconditionally
        this.sweepDrop = null;
        this.refusedDrops.clear();
        bot.navigator().clearNavGaveUp();
        this.farmPhase = FarmPhase.SURVEY;
    }

    /** One tick of the {@code /bot farm} state machine — dispatch to the current phase. */
    void farmLoopTick() {
        if (farmPhase == null) { bot.setMode(AllyBotEntity.Mode.STAY); return; } // defensive
        final ServerLevel level = (ServerLevel) Worlds.of(bot);
        switch (farmPhase) {
            case SURVEY -> farmSurvey(level);
            case WORK -> farmWork(level);
            case SWEEPUP -> farmSweepUp(level);
            case WATCH -> farmWatch(level);
        }
    }

    /**
     * SURVEY: one pass over the work box (radius {@code farming.workRadius}, ±{@value #SURVEY_DY}
     * vertically) collecting actionable cells — harvests first (they fund the replants), then
     * bare-farmland plants, then hydrated tills — each nearest-first. Nothing actionable (after a
     * sweep that did something) → report the tally + STAY.
     */
    private void farmSurvey(ServerLevel level) {
        bot.setForward(0.0f);
        if (!sweepActed) { // the previous sweep did nothing new — this CYCLE is complete
            endCycle(level);
            return;
        }
        sweepActed = false;
        workQueue.clear();
        final int radius = ConfigLoader.config().workRadius();
        final BotInventory inv = new BotInventory(bot);
        final boolean haveHoe = findHoeSlot(inv) >= 0;
        final boolean mayTill = haveHoe && ConfigLoader.config().till();
        final List<FarmTask> harvests = new ArrayList<>();
        final List<FarmTask> plants = new ArrayList<>();
        final List<FarmTask> tills = new ArrayList<>();
        final BlockPos a = farmAnchor;
        for (int dy = -SURVEY_DY; dy <= SURVEY_DY; dy++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    scratch.set(a.getX() + dx, a.getY() + dy, a.getZ() + dz);
                    if (refusedCells.contains(scratch.asLong())) continue;
                    final BlockState state = level.getBlockState(scratch);
                    final CropKind kind = CropKinds.byState(state);
                    if (kind != null || state.is(Blocks.FARMLAND)) {
                        sawFarmSubstrate = true; // a crop (any age) or farmland = a real farm here
                    }
                    if (kind != null && kind.isMature(state)) {
                        harvests.add(new FarmTask(TaskKind.HARVEST, scratch.immutable()));
                        continue;
                    }
                    if (state.is(Blocks.FARMLAND)
                            && level.getBlockState(scratch.above()).isAir()
                            && haveAnySeed(inv)) {
                        plants.add(new FarmTask(TaskKind.PLANT, scratch.immutable()));
                        continue;
                    }
                    if (mayTill && isTillable(state)
                            && level.getBlockState(scratch.above()).isAir()
                            && nearWater(level, scratch)
                            && haveAnySeed(inv)) {
                        tills.add(new FarmTask(TaskKind.TILL, scratch.immutable()));
                    }
                }
            }
        }
        sortNearestFirst(harvests);
        sortNearestFirst(plants);
        sortNearestFirst(tills);
        workQueue.addAll(harvests);
        workQueue.addAll(plants);
        workQueue.addAll(tills);
        if (workQueue.isEmpty()) {
            // Nothing block-actionable — but the cycle's own drops may still lie on the field
            // (pickup delay / rolled away). Sweep them up first; SWEEPUP returns here when the
            // field is clear, and only then does an empty survey end the CYCLE.
            if (nextFieldDrop(level) != null) {
                sweepDrop = null;
                farmPhase = FarmPhase.SWEEPUP;
                return;
            }
            endCycle(level);
            return;
        }
        farmPhase = FarmPhase.WORK;
    }

    /**
     * SWEEPUP: collect the pass's remaining drops by LIFECYCLE (the gather-COLLECT rules —
     * removed → next; airborne → stand and wait; grounded → drive to its LIVE position;
     * unreachable → skip honestly). Field clear → re-survey (picked-up seeds fund the replants;
     * {@code sweepActed} rides the pickup so the survey actually runs).
     */
    private void farmSweepUp(ServerLevel level) {
        if (sweepDrop == null || sweepDrop.isRemoved() || refusedDrops.contains(sweepDrop.getId())) {
            if (sweepDrop != null && sweepDrop.isRemoved()) {
                sweepActed = true; // something reached the inventory (or despawned — re-survey is cheap)
            }
            sweepDrop = nextFieldDrop(level);
            if (sweepDrop == null) {
                bot.navigator().clearPlan();
                farmPhase = FarmPhase.SURVEY;
                return;
            }
            if (Debug.ENABLED) { // cold, fires only on target CHANGE — sweep-chase forensics
                OrebitCommon.LOGGER.info("[Orebit] farm sweep chasing {} x{} at ({}, {}, {})",
                        ItemLookup.idOf(sweepDrop.getItem().getItem()), sweepDrop.getItem().getCount(),
                        String.format("%.2f", sweepDrop.getX()), String.format("%.2f", sweepDrop.getY()),
                        String.format("%.2f", sweepDrop.getZ()));
            }
        }
        if (!com.orebit.mod.platform.EntityState.onGround(sweepDrop) && !sweepDrop.isInWater()) {
            bot.setForward(0.0f); // mid-air: it lands within ticks
            return;
        }
        final boolean arrived = bot.navigator().driveToward(Destination.block(sweepDrop.blockPosition()));
        // Standing ON a live drop with NO free slot = it can never land in us (vanilla only merges
        // into free/partial space; a full inventory would stand here forever) — leave it honestly.
        // With a free slot, standing here is finite: the pickup delay expires and vanilla takes it.
        if (arrived && bot.getInventory().getFreeSlot() < 0) {
            refusedDrops.add(sweepDrop.getId());
            return;
        }
        if (bot.navigator().navGaveUp()) {
            refusedDrops.add(sweepDrop.getId());
            bot.navigator().clearNavGaveUp();
            bot.navigator().clearPlan();
        }
    }

    /** The nearest live drop in the work box worth sweeping (any item — a farm pass cleans its
     *  field; junk walked over is harmless), or {@code null} when the field is clear. */
    private net.minecraft.world.entity.item.ItemEntity nextFieldDrop(ServerLevel level) {
        final int radius = ConfigLoader.config().workRadius();
        final BlockPos a = farmAnchor;
        final net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(
                a.getX() - radius, a.getY() - SURVEY_DY, a.getZ() - radius,
                a.getX() + radius + 1, a.getY() + SURVEY_DY + 1, a.getZ() + radius + 1);
        net.minecraft.world.entity.item.ItemEntity nearest = null;
        double bestD = Double.MAX_VALUE;
        for (net.minecraft.world.entity.item.ItemEntity e : level.getEntitiesOfClass(
                net.minecraft.world.entity.item.ItemEntity.class, box,
                net.minecraft.world.entity.item.ItemEntity::isAlive)) {
            if (refusedDrops.contains(e.getId())) continue;
            final double d = e.distanceToSqr(bot.getX(), bot.getY(), bot.getZ());
            if (d < bestD) { bestD = d; nearest = e; }
        }
        return nearest;
    }

    /**
     * WORK: drain the queue nearest-cell-by-cell. Each task re-validates its cell's LIVE state
     * (someone may have beaten us to it), drives within reach, acts through the real vanilla
     * paths, and VERIFIES by re-reading the world. Queue drained → one re-survey (harvest drops
     * fund replants; a till exposes a plant) — the re-survey ends the run when nothing new shows.
     */
    private void farmWork(ServerLevel level) {
        final FarmTask task = workQueue.peekFirst();
        if (task == null) {
            farmPhase = FarmPhase.SURVEY;
            return;
        }
        if (Debug.ENABLED && !task.equals(lastLoggedTask)) { // cold, fires only on front-task CHANGE
            lastLoggedTask = task;
            OrebitCommon.LOGGER.info("[Orebit] farm work {} at ({},{},{}) queue={}",
                    task.kind(), task.cell().getX(), task.cell().getY(), task.cell().getZ(),
                    workQueue.size());
        }
        final BlockPos cell = task.cell();
        // Re-validate against the LIVE world; a stale task just drops.
        final BlockState state = level.getBlockState(cell);
        final boolean stillValid = switch (task.kind()) {
            case HARVEST -> {
                final CropKind kind = CropKinds.byState(state);
                yield kind != null && kind.isMature(state);
            }
            case PLANT -> state.is(Blocks.FARMLAND) && level.getBlockState(cell.above()).isAir();
            case TILL -> isTillable(state) && level.getBlockState(cell.above()).isAir();
        };
        if (!stillValid) {
            // The break lands in mining.tick AFTER this machine (the gatherMine ordering rule), so
            // a HARVEST completion is observed HERE, at the top of the next tick: mature → air
            // while its task was front-of-queue = our harvest. Count it; the bare farmland is
            // replanted by the follow-up re-survey (NOT immediately — the drops carry vanilla's
            // ~10-tick pickup delay, so the seeds aren't in the inventory yet).
            if (task.kind() == TaskKind.HARVEST && state.isAir()) {
                countHarvest();
            }
            workQueue.pollFirst();
            return;
        }
        if (!withinReach(cell)) {
            final boolean arrived = bot.navigator().driveToward(Destination.inReachOf(cell, FARM_REACH));
            if (!arrived && bot.navigator().navGaveUp()) {
                refusedCells.add(cell.asLong());
                workQueue.pollFirst();
                bot.navigator().clearNavGaveUp();
                bot.navigator().clearPlan();
            }
            return;
        }
        bot.setForward(0.0f);
        final BotInventory inv = new BotInventory(bot);
        switch (task.kind()) {
            case HARVEST ->
                // Timed break through the hands (instant for hardness-0 crops, real drops). A
                // deliberate task break — mining.protectedBlocks is a PATHING policy and does not
                // gate the hands (owner ruling); MATURITY is this machine's own contract (only
                // fully-grown crops are ever queued). Completion is observed by the NEXT tick's
                // re-validate above (mature → air), which counts it.
                bot.mining().request(cell);
            case PLANT -> {
                final int seedSlot = findAnySeedSlot(inv);
                if (seedSlot < 0) {
                    // Out of seeds RIGHT NOW (fresh harvest drops carry a pickup delay) — drop the
                    // task WITHOUT blacklisting the cell: the follow-up re-survey re-lists it once
                    // seeds have been walked over and picked up.
                    workQueue.pollFirst();
                    return;
                }
                bot.lookAtCell(cell.getX(), cell.getY(), cell.getZ());
                inv.equipSlot(seedSlot);
                ItemUse.useOnTop(bot, cell);
                bot.swing(InteractionHand.MAIN_HAND);
                if (!level.getBlockState(cell.above()).isAir()) { // the crop appeared — verified
                    planted++;
                    cyclePlanted++;
                    sweepActed = true;
                } else {
                    refusedCells.add(cell.asLong()); // vanilla refused (light/soil) — don't loop
                }
                workQueue.pollFirst();
            }
            case TILL -> {
                final int hoeSlot = findHoeSlot(inv);
                if (hoeSlot < 0) { // hoe broke mid-run
                    refusedCells.add(cell.asLong());
                    workQueue.pollFirst();
                    return;
                }
                bot.lookAtCell(cell.getX(), cell.getY(), cell.getZ());
                inv.equipSlot(hoeSlot);
                ItemUse.useOnTop(bot, cell);
                bot.swing(InteractionHand.MAIN_HAND);
                if (level.getBlockState(cell).is(Blocks.FARMLAND)) { // verified
                    tilled++;
                    cycleTilled++;
                    sweepActed = true;
                    // Plant it right away next tick, from where we stand.
                    workQueue.pollFirst();
                    workQueue.addFirst(new FarmTask(TaskKind.PLANT, cell));
                    return;
                }
                refusedCells.add(cell.asLong());
                workQueue.pollFirst();
            }
        }
    }

    /** End the pass: tally chat + STAY. */
    /**
     * End one work CYCLE: report what it did (once, on the transition), then WATCH the farm for
     * more work — the persistent, follow-like state (the bot stays in FARM until another command
     * switches the mode). Only genuinely barren ground (no farm substrate ever seen, nothing ever
     * done) ends the run: that's a mis-aimed command, and watching dirt would never change it.
     */
    private void endCycle(ServerLevel level) {
        if (!sawFarmSubstrate && harvested == 0 && planted == 0 && tilled == 0) {
            bot.chat("nothing to farm here.");
            bot.setMode(AllyBotEntity.Mode.STAY);
            return;
        }
        if (cycleHarvested > 0 || cyclePlanted > 0 || cycleTilled > 0) {
            bot.chat("farm: harvested " + cycleHarvested + ", planted " + cyclePlanted
                    + ", tilled " + cycleTilled + " — watching the farm.");
        }
        cycleHarvested = 0;
        cyclePlanted = 0;
        cycleTilled = 0;
        watchTicks = 0;
        bot.navigator().clearPlan();
        farmPhase = FarmPhase.WATCH;
    }

    /**
     * WATCH: the persistent idle — stand at the farm, face the owner, and re-survey every
     * {@link #WATCH_RECHECK_TICKS} (a debounced idempotent world re-poll; crop growth shows up as
     * new HARVEST work, a restocked seed pouch as new PLANT work). Per-run blacklists are cleared
     * before each re-look — a cell that failed before (darkness, missing seeds) gets a fresh,
     * cheap re-check under current conditions.
     */
    private void farmWatch(ServerLevel level) {
        bot.setForward(0.0f);
        bot.lookAtPlayer(bot.owner());
        if (++watchTicks >= WATCH_RECHECK_TICKS) {
            watchTicks = 0;
            refusedCells.clear();
            refusedDrops.clear();
            sweepActed = true; // grant the re-survey (the fresh look IS the point of WATCH)
            farmPhase = FarmPhase.SURVEY;
        }
    }

    /** HARVEST completion accounting: called by the re-validate drop path in {@link #farmWork}. */
    private void countHarvest() {
        harvested++;
        cycleHarvested++;
        sweepActed = true;
    }

    /**
     * The vanilla farmland hydration test, verbatim (FarmBlock#isNearWater): ANY water fluid in
     * the 9×9×2 box — Chebyshev radius 4 horizontally (diagonals included), at the cell's own Y
     * and Y+1; waterlogged blocks count; intervening blocks are irrelevant.
     */
    private boolean nearWater(ServerLevel level, BlockPos cell) {
        final BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy <= 1; dy++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dx = -4; dx <= 4; dx++) {
                    m.set(cell.getX() + dx, cell.getY() + dy, cell.getZ() + dz);
                    if (FluidRead.isWater(level, m)) return true;
                }
            }
        }
        return false;
    }

    /** The hoe-tillable ground set (HoeItem TILLABLES → farmland; coarse/rooted dirt excluded —
     *  they till to plain dirt, a two-step the farmer doesn't chase in v1). */
    private static boolean isTillable(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.DIRT_PATH);
    }

    /** First storage slot holding any hoe (id suffix {@code _hoe} — the ItemClasses convention). */
    private static int findHoeSlot(BotInventory inv) {
        return inv.findSlotMatching(s -> ItemLookup.idOf(s.getItem()).endsWith("_hoe"));
    }

    /** First storage slot holding any known crop seed (registration order via the id match). */
    private static int findAnySeedSlot(BotInventory inv) {
        return inv.findSlotMatching(s -> CropKinds.isSeedItem(s.getItem()));
    }

    private static boolean haveAnySeed(BotInventory inv) {
        return findAnySeedSlot(inv) >= 0;
    }

    private void sortNearestFirst(List<FarmTask> tasks) {
        final double bx = bot.getX(), by = bot.getY(), bz = bot.getZ();
        tasks.sort((p, q) -> Double.compare(distSq(p.cell(), bx, by, bz), distSq(q.cell(), bx, by, bz)));
    }

    private static double distSq(BlockPos p, double x, double y, double z) {
        final double dx = p.getX() + 0.5 - x, dy = p.getY() + 0.5 - y, dz = p.getZ() + 0.5 - z;
        return dx * dx + dy * dy + dz * dz;
    }

    /** True when {@code cell}'s centre is within {@link #FARM_REACH} of the bot's eyes. */
    private boolean withinReach(BlockPos cell) {
        final double dx = cell.getX() + 0.5 - bot.getX();
        final double dy = cell.getY() + 0.5 - bot.getEyeY();
        final double dz = cell.getZ() + 0.5 - bot.getZ();
        return dx * dx + dy * dy + dz * dz <= FARM_REACH * FARM_REACH;
    }
}
