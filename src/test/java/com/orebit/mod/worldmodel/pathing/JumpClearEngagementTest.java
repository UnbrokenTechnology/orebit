package com.orebit.mod.worldmodel.pathing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.pathfinding.blockpathfinder.CandidateSink;
import com.orebit.mod.pathfinding.blockpathfinder.EditScratch;
import com.orebit.mod.pathfinding.blockpathfinder.Movement;
import com.orebit.mod.pathfinding.blockpathfinder.MovementContext;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalAscend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalParkour;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour;
import com.orebit.mod.worldmodel.navblock.NavBlock;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Proves the gate-2 {@link TraversalGrid#JUMP_CLEAR} fast paths actually ENGAGE — so
 * {@code DepthIdentityTest}'s ON == OFF identity cannot be passing vacuously — one scene per consumer,
 * under the BITS layout with {@link BotCaps#DEFAULT} (no edits, so the trust gate is always disjoint).
 * The observation is the trust model itself: the bit is committed LIVE state, and a consumer that takes
 * the fast path never reads the cells it certifies. So a navtype poked straight into a grid WITHOUT the
 * patch repair (a deliberately stale-SET bit) is seen by the per-cell walk and not by the fast path: with
 * the consumer flag ON the movement emits a candidate its OFF arm refuses. The same scene un-poked must
 * emit identical candidates (position + bit-exact cost) either way — the per-movement form of the identity.
 *
 * <p>Read-counting would be the other proof, but {@code NavGridView} and {@code MovementContext} are both
 * final; a poked cell is the observable a final read seam still allows, and it doubles as the pin on what
 * "trusting the bit" means (a stale bit is honoured exactly like a stale HEADROOM flag would be, until the
 * patch repair lands — the edit-epoch machinery is what re-searches).
 */
class JumpClearEngagementTest {

    private static boolean bootstrapped;

    @BeforeAll
    static void boot() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            bootstrapped = true;
        }
    }

    private static final class Sink implements CandidateSink {
        final List<String> out = new ArrayList<>();

        @Override
        public void accept(int x, int y, int z, float cost, EditScratch edits) {
            out.add(x + "," + y + "," + z + "|" + Float.floatToIntBits(cost));
        }
    }

    private static List<String> candidates(Movement m, NavGridView view, int x, int y, int z) {
        MovementContext ctx = new MovementContext(view, BotCaps.DEFAULT);
        ctx.resolveNode(x, y, z);
        Sink s = new Sink();
        m.candidates(ctx, x, y, z, s);
        return s.out;
    }

    /** Write a navtype into the LIVE grid with NO depth repair — the depth byte above/below stays stale. */
    private static void poke(NavGridView view, int x, int y, int z, BlockState st) {
        NavSection[] col = view.sectionMap().get(NavStore.key(x >> 4, z >> 4));
        TraversalGrid g = col[y >> 4].getTraversalGrid();
        g.set(x & 15, y & 15, z & 15, NavBlock.navtypeFor(st) & 0xFFFF, g.flags(x & 15, y & 15, z & 15));
    }

    /** One chunk (x,z 0..15; y 0..63): a stone plate at {@code floorY}, then the listed air/stone cells. */
    private static NavGridView floorWorld(int floorY, int[][] airCells, int[][] stoneCells) {
        PathfinderBenchmark.DenseWorld w = new PathfinderBenchmark.DenseWorld(0, 0);
        w.fillAll(floorY, floorY, Blocks.STONE.defaultBlockState());
        for (int[] c : airCells) w.set(c[0], c[1], c[2], Blocks.AIR.defaultBlockState());
        for (int[] c : stoneCells) w.set(c[0], c[1], c[2], Blocks.STONE.defaultBlockState());
        return w.build();
    }

    /**
     * One consumer: the clean scene is identical ON vs OFF (and emits something), and the poked scene
     * emits with the flag ON what it refuses with the flag OFF.
     */
    private static void assertEngages(String name, Movement m, java.util.function.Supplier<NavGridView> scene,
                                      int[] node, int[] pokeCell, BlockState pokeState,
                                      boolean p, boolean a, boolean c, boolean t) {
        DepthArm.withLayout(true, () -> {
            NavGridView clean = scene.get();
            List<String> off = JumpClearArm.with(false, false, false, false,
                    () -> candidates(m, clean, node[0], node[1], node[2]));
            List<String> on = JumpClearArm.with(p, a, c, t,
                    () -> candidates(m, clean, node[0], node[1], node[2]));
            assertTrue(!off.isEmpty(), name + ": the clean scene must emit (fixture broken?)");
            assertEquals(off, on, name + ": clean scene diverged ON vs OFF");

            NavGridView poked = scene.get();
            poke(poked, pokeCell[0], pokeCell[1], pokeCell[2], pokeState);
            List<String> pokedOff = JumpClearArm.with(false, false, false, false,
                    () -> candidates(m, poked, node[0], node[1], node[2]));
            List<String> pokedOn = JumpClearArm.with(p, a, c, t,
                    () -> candidates(m, poked, node[0], node[1], node[2]));
            assertTrue(pokedOff.isEmpty(), name + ": the per-cell walk must refuse the poked cell, got " + pokedOff);
            assertEquals(on, pokedOn, name + ": the fast path did not engage (it read the poked cell)");
        });
    }

    /** Parkour: a flat gap-2 jump — verifyPrisms' gap-column prisms and emitOffset's cover columns. */
    @Test
    void parkourPrismsEngage() {
        assertEngages("Parkour.JUMP_CLEAR_PRISMS", new Parkour(),
                () -> floorWorld(0, new int[][] { { 6, 0, 8 }, { 7, 0, 8 } }, new int[0][]),
                new int[] { 5, 0, 8 }, new int[] { 6, 2, 8 }, Blocks.VINE.defaultBlockState(),
                true, false, false, false);
    }

    /** DiagonalParkour: a diagonal gap-2 jump — verifyArc's prism (vine in the gap cell's column). */
    @Test
    void diagonalParkourArcEngages() {
        assertEngages("DiagonalParkour.JUMP_CLEAR_ARC (prism)", new DiagonalParkour(),
                () -> floorWorld(0, new int[][] { { 6, 0, 6 }, { 7, 0, 7 } }, new int[0][]),
                new int[] { 5, 0, 5 }, new int[] { 6, 2, 6 }, Blocks.VINE.defaultBlockState(),
                false, true, false, false);
    }

    /** DiagonalParkour: the same jump, vine in a swept CORNER column — cornerColumnCost's fast path. */
    @Test
    void diagonalParkourCornerEngages() {
        assertEngages("DiagonalParkour.JUMP_CLEAR_ARC (corner)", new DiagonalParkour(),
                () -> floorWorld(0, new int[][] { { 6, 0, 6 }, { 7, 0, 7 } }, new int[0][]),
                new int[] { 5, 0, 5 }, new int[] { 6, 2, 5 }, Blocks.VINE.defaultBlockState(),
                false, true, false, false);
    }

    /** DiagonalAscend: a raised diagonal block — the corner column c2 read. */
    @Test
    void diagonalAscendCornersEngage() {
        assertEngages("DiagonalAscend.JUMP_CLEAR_CORNERS", new DiagonalAscend(),
                () -> floorWorld(0, new int[0][], new int[][] { { 6, 1, 6 } }),
                new int[] { 5, 0, 5 }, new int[] { 6, 2, 5 }, Blocks.VINE.defaultBlockState(),
                false, false, true, false);
    }

    /**
     * Ascend: a step up from a floor at {@code y&15 == 13}, where the source HEADROOM_JUMP proof is
     * refused positionally and the takeoff {@code y+3} (section-row 0 above the seam) would be
     * {@code requireAir}'d — a stone poked there folds a break the walk-only caps cannot make.
     */
    @Test
    void ascendTakeoffEngages() {
        assertEngages("Ascend.JUMP_CLEAR_TAKEOFF", new Ascend(),
                () -> floorWorld(13, new int[0][], new int[][] { { 6, 14, 5 } }),
                new int[] { 5, 13, 5 }, new int[] { 5, 16, 5 }, Blocks.STONE.defaultBlockState(),
                false, false, false, true);
    }

    /** Parkour's takeoff {@code y+3} rides the same node-resident bit as Ascend's (the TAKEOFF flag). */
    @Test
    void parkourTakeoffRidesTheTakeoffFlag() {
        assertEngages("Parkour takeoff via Ascend.JUMP_CLEAR_TAKEOFF", new Parkour(),
                () -> floorWorld(13, new int[][] { { 6, 13, 8 }, { 7, 13, 8 } }, new int[0][]),
                new int[] { 5, 13, 8 }, new int[] { 5, 16, 8 }, Blocks.STONE.defaultBlockState(),
                false, false, false, true);
    }
}
