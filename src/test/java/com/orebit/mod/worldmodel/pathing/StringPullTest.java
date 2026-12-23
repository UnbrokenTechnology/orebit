package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.Debug;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathPlan;
import com.orebit.mod.pathfinding.blockpathfinder.BlockPathfinder;
import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.PlanReplay;
import com.orebit.mod.pathfinding.blockpathfinder.PullProbe;
import com.orebit.mod.pathfinding.blockpathfinder.RegionBound;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What string-pulling may and may not do. The refusal tests come in pairs: the same detour in a world where
 * the shortcut is legal (it must be taken) and in one where it is not (it must be left alone), so a pull that
 * never does anything cannot pass. Every result is replayed step by step by {@link PlanReplay}.
 */
class StringPullTest {

    private static final int GROUND = 12;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BlockPathfinder.LOG_TIMING = false;
        Debug.ENABLED = false;
    }

    @AfterEach
    void restore() {
        BlockPathfinder.SHELL_SCAN = true;
        BlockPathfinder.STRING_PULL = true;
    }

    /** Flat ground at {@link #GROUND}, 4 blocks thick, with one pit of {@code fill} {@code depth} deep where {@code in}. */
    private static NavGridView ground(BiPredicate<Integer, Integer> in, BlockState fill, int depth) {
        return FloodScenes.build((x, y, z) -> {
            if (x < -24 || x > 39 || z < -24 || z > 39) return FloodScenes.STONE;
            if (y > GROUND) return FloodScenes.AIR;
            return in.test(x, z) && y > GROUND - depth ? fill : FloodScenes.STONE;
        }, -2, 2);
    }

    private static BlockPos at(int x, int z) {
        return new BlockPos(x, GROUND, z);
    }

    private static PullProbe.Result pull(NavGridView grid, BlockPos... via) {
        return checked(grid, FloodScenes.MOVE_CAPS, PullProbe.pull(grid, FloodScenes.MOVE_CAPS, null,
                PullProbe.nodeCap(), via), via[0]);
    }

    private static PullProbe.Result checked(NavGridView grid, BotCaps caps, PullProbe.Result r, BlockPos start) {
        assertNull(PlanReplay.check(grid, start, r.after(), caps));
        assertTrue(r.after().cost() <= r.before().cost(), r.before().cost() + " -> " + r.after().cost());
        assertEquals(last(r.before()), last(r.after()), "the end of the route may not move");
        return r;
    }

    private static BlockPos last(BlockPathPlan p) {
        return p.waypoint(p.size() - 1);
    }

    private static List<String> moves(BlockPathPlan p) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < p.size(); i++) out.add(p.movement(i).getClass().getSimpleName());
        return out;
    }

    private static boolean enters(BlockPathPlan p, BiPredicate<Integer, Integer> area) {
        for (int i = 0; i < p.size(); i++) if (area.test(p.waypoint(i).getX(), p.waypoint(i).getZ())) return true;
        return false;
    }

    /** A pool 7 deep (z) reaching from the west rock to x=8; the detour walks round its east end. */
    private static final BiPredicate<Integer, Integer> POOL = (x, z) -> x <= 8 && z >= 6 && z <= 12;
    private static final BlockPos[] ROUND_THE_POOL = {at(0, 0), at(12, 0), at(12, 18), at(0, 18)};

    @Test
    void noPullAcrossLava() {
        PullProbe.Result dry = pull(ground(POOL, FloodScenes.STONE, 3), ROUND_THE_POOL);
        assertTrue(enters(dry.after(), POOL), "control: with solid ground there the shortcut goes straight across");
        assertTrue(dry.cuts() > 0);

        PullProbe.Result lava = pull(ground(POOL, Blocks.LAVA.defaultBlockState(), 3), ROUND_THE_POOL);
        assertFalse(enters(lava.after(), POOL), "pulled into lava: " + moves(lava.after()));
        assertTrue(lava.after().cost() < lava.before().cost(), "the corner itself can still be cut");
    }

    @Test
    void noPullAcrossAHotFloor() {
        PullProbe.Result r = pull(ground(POOL, Blocks.MAGMA_BLOCK.defaultBlockState(), 1), ROUND_THE_POOL);
        for (int i = 0; i < r.after().size(); i++) {
            BlockPos w = r.after().waypoint(i);
            boolean lands = POOL.test(w.getX(), w.getZ());
            assertFalse(lands, "stands on magma at " + w);
        }
    }

    @Test
    void pullThroughWaterSwims() {
        PullProbe.Result r = pull(ground(POOL, FloodScenes.WATER, 4), ROUND_THE_POOL);
        assertTrue(enters(r.after(), POOL), "deep water is quicker than the walk round it");
        assertTrue(moves(r.after()).stream().anyMatch(m -> m.contains("Swim")), moves(r.after()).toString());
        assertTrue(r.saved() > 5f, "saved " + r.saved());
    }

    /**
     * A cliff the detour descends by its stairs (at x = 12..): a 2-block drop is an ordinary move and is taken
     * as a shortcut; a drop past the bot's maximum is offered by no move, so the route keeps to the stairs
     * (taking several of them at once, up to the 3 blocks that do no damage, is fair).
     */
    @Test
    void noPullOverADropTheMovesRefuse() {
        PullProbe.Result low = cliff(2);
        assertEquals(2, deepestDrop(low.after()), "control: a 2-block drop is taken: " + moves(low.after()));
        assertTrue(low.saved() > 5f, "saved " + low.saved());

        PullProbe.Result high = cliff(BotCaps.DEFAULT_MAX_FALL + 4);
        assertTrue(deepestDrop(high.after()) <= 3, "left the cliff: " + moves(high.after()));
        assertTrue(high.after().waypoint(high.after().size() - 1).getY() == 5, "and still gets down");
    }

    private static int deepestDrop(BlockPathPlan p) {
        int deepest = 0;
        for (int i = 1; i < p.size(); i++) deepest = Math.max(deepest, p.floorY(i - 1) - p.floorY(i));
        return deepest;
    }

    /** High ground north of z=0, {@code h} lower south of it, stairs down along the face from x=12 east. */
    private static PullProbe.Result cliff(int h) {
        final int top = 4 + h;
        NavGridView grid = FloodScenes.build((x, y, z) -> {
            if (x < -24 || x > 39 || z < -24 || z > 39) return FloodScenes.STONE;
            int floor = z <= 0 ? top : 4;
            if ((z == 1 || z == 2) && x >= 12) floor = Math.max(4, top - (x - 12));
            return y <= floor ? FloodScenes.STONE : FloodScenes.AIR;
        }, -2, 2);
        final int foot = 12 + h + 1;
        BlockPos start = new BlockPos(0, top, -4);
        return checked(grid, FloodScenes.MOVE_CAPS, PullProbe.pull(grid, FloodScenes.MOVE_CAPS, null,
                PullProbe.nodeCap(), start, new BlockPos(12, top, 0), new BlockPos(foot, 4, 1),
                new BlockPos(foot, 4, 6), new BlockPos(0, 4, 6)), start);
    }

    /** Another route of exactly the same cost exists; the one there is stays, step for step. */
    @Test
    void aTieKeepsTheRoute() {
        NavGridView grid = ground((x, z) -> false, FloodScenes.STONE, 1);
        PullProbe.Result r = pull(grid, at(0, 0), at(0, 10), at(10, 20));     // straight then diagonal
        PullProbe.Result other = pull(grid, at(0, 0), at(10, 10), at(10, 20)); // diagonal then straight
        assertEquals(r.before().cost(), other.before().cost(), 0.01f, "fixture: the two must tie");
        assertEquals(0, r.cuts());
        assertSame(r.before(), r.after());
        assertSame(other.before(), other.after());
        assertEquals(0, r.expansions(), "a route at its least possible cost is not even searched");
    }

    @Test
    void nothingToPull() {
        // a 1-wide winding corridor: every step is forced
        BiPredicate<Integer, Integer> open = (x, z) -> (z == 0 && x >= 0 && x <= 10) || (x == 10 && z >= 0 && z <= 10)
                || (z == 10 && x >= 0 && x <= 10) || (x == 0 && z >= 10 && z <= 20);
        NavGridView maze = FloodScenes.build((x, y, z) -> y <= GROUND || !open.test(x, z) || y > GROUND + 3
                ? FloodScenes.STONE : FloodScenes.AIR, -2, 2);
        PullProbe.Result r = pull(maze, at(0, 0), at(0, 20));
        assertEquals(0, r.cuts());
        assertSame(r.before(), r.after());
    }

    /**
     * A ravine 5 wide is bridged by placing blocks, then the route wanders. The wander is straightened, the
     * bridge is not touched, and no shortcut places anything.
     */
    @Test
    void editsStayWhereTheyAreAndShortcutsAddNone() {
        NavGridView grid = FloodScenes.build((x, y, z) -> {
            if (x < -24 || x > 39 || z < -24 || z > 39) return FloodScenes.STONE;
            return y <= GROUND && !(z >= 4 && z <= 9) ? FloodScenes.STONE : FloodScenes.AIR;
        }, -2, 2);
        PullProbe.Result r = checked(grid, FloodScenes.PLACE_CAPS, PullProbe.pull(grid, FloodScenes.PLACE_CAPS, null,
                PullProbe.nodeCap(), at(0, 0), at(0, 14), at(14, 14), at(14, 30), at(0, 30)), at(0, 0));
        assertTrue(edits(r.before()).size() > 0, "fixture: the ravine must need placed blocks");
        assertEquals(edits(r.before()), edits(r.after()));
        assertTrue(r.saved() > 20f, "the wander behind the bridge is pulled, saved " + r.saved());
    }

    /** Level ground cut by a bottomless ravine (z 4..9) that a natural bridge crosses at x 12..14. */
    private static NavGridView ravine() {
        return FloodScenes.build((x, y, z) -> {
            if (x < -24 || x > 39 || z < -24 || z > 39) return FloodScenes.STONE;
            return y <= GROUND && !(z >= 4 && z <= 9 && !(x >= 12 && x <= 14)) ? FloodScenes.STONE : FloodScenes.AIR;
        }, -2, 2);
    }

    private static PullProbe.Result pullPlacing(NavGridView grid, BlockPos... via) {
        return checked(grid, FloodScenes.PLACE_CAPS,
                PullProbe.pull(grid, FloodScenes.PLACE_CAPS, null, PullProbe.nodeCap(), via), via[0]);
    }

    /** A bot that may dig, walking round a wall: digging through is one legal move and never a shortcut. */
    @Test
    void aShortcutNeverDigs() {
        NavGridView grid = FloodScenes.build((x, y, z) -> y <= GROUND || (z == 5 && x <= 12 && y <= GROUND + 4)
                || x < -24 || x > 39 || z < -24 || z > 39 ? FloodScenes.STONE : FloodScenes.AIR, -2, 2);
        PullProbe.Result r = checked(grid, BotCaps.BREAK_PLACE, PullProbe.pull(grid, BotCaps.BREAK_PLACE, null,
                PullProbe.nodeCap(), at(0, 0), at(13, 1), at(13, 9), at(0, 10)), at(0, 0));
        assertEquals(List.of(), edits(r.before()), "fixture: the detour must dig nothing");
        assertEquals(List.of(), edits(r.after()));
    }

    /**
     * The route builds itself a stand in the middle of the ravine and leaves it by the natural bridge right
     * beside it. The edit-free way would skip the building, but the steps that build are not the pull's to drop.
     */
    @Test
    void aShortcutNeverSkipsAnEdit() {
        PullProbe.Result r = pullPlacing(ravine(), at(11, -1), at(11, 6), at(11, 14));
        assertTrue(edits(r.before()).size() > 0, "fixture: the first leg must build");
        assertEquals(edits(r.before()), edits(r.after()));
    }

    /**
     * The route pillars up a 3-high ledge, comes down elsewhere and ends west of its own pillar. The straight way
     * down drops through the pillar's cells: open in the world as it is, not once the pillar stands.
     */
    @Test
    void aShortcutGoesRoundTheBlocksTheRoutePlaced() {
        NavGridView grid = FloodScenes.build((x, y, z) -> {
            if (x < -24 || x > 39 || z < -24 || z > 39) return FloodScenes.STONE;
            return y <= (x >= 6 ? GROUND + 3 : GROUND) ? FloodScenes.STONE : FloodScenes.AIR;
        }, -2, 2);
        BlockPos start = at(0, 0), up = new BlockPos(9, GROUND + 3, 0);
        PullProbe.Result climb = pullPlacing(grid, start, up);
        BlockPos pillar = null;
        for (int i = 0; i < climb.before().size() && pillar == null; i++) {
            if (climb.before().edits(i) != null) pillar = climb.before().edits(i).placePos(0);
        }
        assertTrue(pillar != null && pillar.getX() < 6, "fixture: the climb must place a block, got " + pillar);
        final int px = pillar.getX(), pz = pillar.getZ();
        PullProbe.Result r = pullPlacing(grid, start, up, at(px, pz + 6), at(px - 6, pz + 6), at(px - 6, pz));
        assertEquals(edits(r.before()), edits(r.after()));
        assertTrue(r.saved() > 20f, "the way down is pulled past the pillar, saved " + r.saved());
    }

    private static List<String> edits(BlockPathPlan p) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < p.size(); i++) {
            if (p.edits(i) == null) continue;
            for (int k = 0; k < p.edits(i).placeCount(); k++) out.add("place " + p.edits(i).placePos(k));
            for (int k = 0; k < p.edits(i).breakCount(); k++) out.add("break " + p.edits(i).breakPos(k));
        }
        return out;
    }

    @Test
    void aShortcutStaysInsideTheSearchCorridor() {
        NavGridView grid = ground((x, z) -> false, FloodScenes.STONE, 1);
        BiPredicate<Integer, Integer> west = (x, z) -> x < 8;
        BlockPos[] via = {at(10, 0), at(14, 0), at(14, 24), at(-6, 24)};
        assertTrue(pull(grid, via).after().cost() < pull(grid, via).before().cost());
        PullProbe.Result r = PullProbe.pull(grid, FloodScenes.MOVE_CAPS, new RegionBound(8, 39, 0, 63, -24, 39),
                PullProbe.nodeCap(), via);
        int crossed = 0;
        for (int i = 0; i < r.after().size(); i++) {
            BlockPos w = r.after().waypoint(i);
            if (west.test(w.getX(), w.getZ()) && w.getZ() != 24) crossed++;
        }
        assertEquals(0, crossed, "a shortcut left the corridor");
    }

    /** Stopped at any node count, what is left is a legal route no dearer than the input. */
    @Test
    void stoppingEarlyLeavesALegalRoute() {
        NavGridView grid = ground(POOL, FloodScenes.WATER, 4);
        for (int budget : new int[] {0, 1, 7, 20, 40, 80, 160}) {
            PullProbe.Result r = checked(grid, FloodScenes.MOVE_CAPS,
                    PullProbe.pull(grid, FloodScenes.MOVE_CAPS, null, budget, ROUND_THE_POOL), at(0, 0));
            assertTrue(r.expansions() <= budget, r.expansions() + " > " + budget);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The condition
    // ---------------------------------------------------------------------------------------------

    private static BlockPathPlan search(NavGridView grid, BlockPos from, BlockPos to, BotCaps caps, boolean pull) {
        BlockPathfinder.STRING_PULL = pull;
        return BlockPathfinder.findPath(grid, from, to, caps, null);
    }

    @Test
    void routesTheScanShapedArePulled() {
        for (String name : new String[] {"LAKE", "ISLAND_BEHIND"}) {
            FloodScenes.Scene s = FloodScenes.all().get(name);
            NavGridView grid = s.build();
            float raw = search(grid, s.start(), s.goal(), s.caps(), false).cost();
            assertEquals(0, BlockPathfinder.lastPull().expansions, name + " switched off");
            BlockPathPlan pulled = search(grid, s.start(), s.goal(), s.caps(), true);
            assertTrue(BlockPathfinder.lastPull().cuts > 0, name);
            assertTrue(pulled.cost() < raw, name + ": " + raw + " -> " + pulled.cost());
            assertNull(PlanReplay.check(grid, s.start(), pulled, s.caps()), name);
        }
    }

    @Test
    void aRouteTheScanDidNotTouchIsLeftAlone() {
        for (String name : new String[] {"FOREST", "PLATEAU", "YARD", "WALLHUG"}) {
            FloodScenes.Scene s = FloodScenes.all().get(name);
            search(s.build(), s.start(), s.goal(), s.caps(), true);
            assertEquals(0, BlockPathfinder.lastPull().expansions, name);
        }
    }

    /** Whole searches in deep water, digging allowed in half: every pulled route is legal and no dearer. */
    @Test
    void pulledDeepWaterRoutesAreLegal() {
        int cuts = 0;
        for (int seed = 1; seed <= 12; seed++) {
            java.util.Random r = new java.util.Random(seed * 7919L);
            FloodScenes.BlockFn world = ShellScanTest.deepWater(r);
            NavGridView grid = FloodScenes.build(world);
            for (int k = 0; k < 4; k++) {
                BlockPos from = ShellScanTest.randomWater(world, r), to = ShellScanTest.randomWater(world, r);
                BotCaps caps = k % 2 == 0 ? FloodScenes.MOVE_CAPS : BotCaps.BREAK_PLACE;
                BlockPathPlan raw = search(grid, from, to, caps, false);
                if (raw == null || BlockPathfinder.lastWasPartial()) continue;
                BlockPathPlan pulled = search(grid, from, to, caps, true);
                cuts += BlockPathfinder.lastPull().cuts;
                String what = "seed " + seed + "." + k;
                assertNull(PlanReplay.check(grid, from, pulled, caps), what);
                assertTrue(pulled.cost() <= raw.cost() + 0.01f, what + ": " + raw.cost() + " -> " + pulled.cost());
            }
        }
        assertTrue(cuts > 10, "cuts " + cuts);
    }
}
