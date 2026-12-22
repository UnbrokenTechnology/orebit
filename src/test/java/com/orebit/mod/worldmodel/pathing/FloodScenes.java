package com.orebit.mod.worldmodel.pathing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * The FLOODING fixtures (future-work Idea 6, owner brief 2026-12-21): synthetic worlds in which the
 * block-tier A* floods — "the required move is expensive and there are a lot of cheap moves that move in
 * the wrong direction" — plus the scenes where a cure for flooding could LOSE (the island, the
 * wall-hugging detour, plain open ground). Shared by {@link FloodBenchmark} (JMH time) and
 * {@link FloodSceneTableTest} (deterministic nodes / route cost table), so both read the same worlds.
 *
 * <p>Every world spans chunks -4..4 (x,z in [-64,79], y in [0,63]) and is ringed by a full-height solid
 * border {@link #BORDER} blocks thick, so no expansion ever probes outside built terrain (the synthetic
 * {@link NavGridView} has no live level to fall back to).
 *
 * <p>All scenes run with no corridor (pure micro search) and a node cap of {@link #NODE_CAP} — the async
 * planner's memory backstop — so a flood shows as a node COUNT rather than as a budget-truncated partial.
 */
final class FloodScenes {

    private FloodScenes() {}

    /** Node cap for every scene: BlockPathfinder's async-mode backstop (262,144). */
    static final int NODE_CAP = 262_144;
    static final int MIN_C = -4, MAX_C = 4;
    static final int LO = MIN_C * 16, HI = MAX_C * 16 + 15;   // -64 .. 79
    static final int BORDER = 8;

    /** Walk/swim only — no break, no place (the lake and yard scenes). */
    static final BotCaps MOVE_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL,
            true, BotCaps.DEFAULT_COST_PER_HITPOINT, false, false, BotCaps.UNBREAKABLE, false,
            NODE_CAP, BotCaps.DEFAULT_GREEDY_WEIGHT);
    /** Place-capable, break OFF (the pillar scene: the required move is the expensive Pillar). */
    static final BotCaps PLACE_CAPS = new BotCaps(1, BotCaps.DEFAULT_SAFE_FALL, BotCaps.DEFAULT_MAX_FALL,
            true, BotCaps.DEFAULT_COST_PER_HITPOINT, false, true, BotCaps.UNBREAKABLE, false,
            NODE_CAP, BotCaps.DEFAULT_GREEDY_WEIGHT);

    /** A world as a pure function of the cell. */
    interface BlockFn {
        BlockState at(int x, int y, int z);
    }

    /** One scene: world + endpoints + caps. */
    record Scene(String name, String what, BlockFn world, BlockPos start, BlockPos goal, BotCaps caps) {
        NavGridView build() {
            return FloodScenes.build(world);
        }
    }

    static final BlockState AIR = Blocks.AIR.defaultBlockState();
    static final BlockState STONE = Blocks.STONE.defaultBlockState();
    static final BlockState WATER = Blocks.WATER.defaultBlockState();

    static boolean border(int x, int z) {
        return x < LO + BORDER || x > HI - BORDER || z < LO + BORDER || z > HI - BORDER;
    }

    // ---------------------------------------------------------------------------------------------
    // Lake geometry (shared by LAKE / LAKE_LADDER / ISLAND_AHEAD / ISLAND_BEHIND): high ground with its
    // top floor at y=12 everywhere, and a basin x,z in [-40,40] carved into it: stone floor at y=0, water
    // y 1..8, air y 9..12. The basin wall stands 4 above the waterline, so a swimmer cannot leave anywhere
    // except by the scene's one exit.
    // ---------------------------------------------------------------------------------------------
    static final int BASIN = 40, WATER_TOP = 8, LAND_TOP = 12;

    static boolean inBasin(int x, int z) {
        return Math.abs(x) <= BASIN && Math.abs(z) <= BASIN;
    }

    static BlockState lakeBase(int x, int y, int z) {
        return lakeBase(x, y, z, BASIN);
    }

    /** The basin with half-width {@code half} (x,z in [-half,half]). */
    static BlockState lakeBase(int x, int y, int z, int half) {
        if (border(x, z)) return STONE;
        if (Math.abs(x) > half || Math.abs(z) > half) return y <= LAND_TOP ? STONE : AIR;
        if (y == 0) return STONE;
        return y <= WATER_TOP ? WATER : AIR;
    }

    /**
     * LAKE: a basin of half-width {@code half}; the only way out is a 2-wide staircase cut into the EAST
     * shore near the south end (z = half-10, half-9), away from the goal.
     */
    static BlockFn lakeStairs(int half) {
        return (x, y, z) -> {
            if ((z == half - 10 || z == half - 9) && x > half && x <= half + 4 && !border(x, z)) {
                int top = WATER_TOP + (x - half - 1);    // first step = the bank at the waterline, then +1 each
                return y <= top ? STONE : AIR;
            }
            return lakeBase(x, y, z, half);
        };
    }

    /**
     * LAKE_LADDER: a basin of half-width {@code half}; the only way out is a ladder on the NORTH wall, on
     * the start->goal line, standing on a two-block ledge at the waterline.
     */
    static BlockFn lakeLadder(int half) {
        final BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.SOUTH);
        return (x, y, z) -> {
            if (x == 0 && z == -half && y > WATER_TOP && y <= LAND_TOP) return ladder;
            if (x == 0 && (z == -half || z == -half + 1) && y >= 1 && y <= WATER_TOP) return STONE;
            return lakeBase(x, y, z, half);
        };
    }

    /**
     * The island (centre {@code (ix,iz)}): a 9x9 stone base flush with the waterline, a 3-wide staircase on
     * it rising north to y=12, and a 3-wide bridge slab at y=12 from the stair head north to the shore.
     * Swimmers pass freely under the bridge (3 air cells between water and slab).
     */
    static BlockState lakeIsland(int x, int y, int z, int ix, int iz) {
        int dx = x - ix, dz = z - iz;
        if (inBasin(x, z) && !border(x, z)) {
            if (Math.abs(dx) <= 1) {
                if (dz <= 3 && dz >= 0) {                      // stairs: dz=3 -> top 9 ... dz=0 -> top 12
                    int top = LAND_TOP - dz;
                    if (y >= 1 && y <= top) return STONE;
                    if (y > top) return AIR;
                }
                if (dz < 0 && y == LAND_TOP) return STONE;     // the bridge to the north shore
            }
            if (Math.abs(dx) <= 4 && Math.abs(dz) <= 4 && y >= 1 && y <= WATER_TOP) return STONE;
        }
        return lakeBase(x, y, z);
    }

    // ---------------------------------------------------------------------------------------------
    // Dry-land geometry: stone floor at y=0, air above.
    // ---------------------------------------------------------------------------------------------
    static BlockState plainBase(int x, int y, int z) {
        if (border(x, z)) return STONE;
        return y == 0 ? STONE : AIR;
    }

    /** YARD: a walled square (walls 4 high) with ONE 2-wide gate in the east wall near the south end. */
    static BlockState yard(int x, int y, int z) {
        boolean onWall = (Math.abs(x) == 40 && Math.abs(z) <= 40) || (Math.abs(z) == 40 && Math.abs(x) <= 40);
        if (onWall && y >= 1 && y <= 4 && !(x == 40 && (z == 30 || z == 31))) return STONE;
        return plainBase(x, y, z);
    }

    static final int CLIFF = 24;

    /** PLATEAU: a {@link #CLIFF}-high cliff across the whole world at z=-40; everything north of it is high ground. */
    static BlockState plateau(int x, int y, int z) {
        if (!border(x, z) && z <= -40) return y <= CLIFF ? STONE : AIR;
        return plainBase(x, y, z);
    }

    /** WALLHUG: one free-standing wall (4 high) at z=-10, x in [-30,12], square across the start->goal line. */
    static BlockState wallHug(int x, int y, int z) {
        if (z == -10 && x >= -30 && x <= 12 && y >= 1 && y <= 4) return STONE;
        return plainBase(x, y, z);
    }

    /** FOREST: open ground with 4% of columns a 3-high "trunk" — ordinary easy terrain (seeded). */
    static BlockFn forest(long seed) {
        final boolean[] trunk = new boolean[(HI - LO + 1) * (HI - LO + 1)];
        Random r = new Random(seed);
        for (int i = 0; i < trunk.length; i++) trunk[i] = r.nextInt(100) < 4;
        return (x, y, z) -> {
            if (!border(x, z) && y >= 1 && y <= 3 && trunk[(x - LO) * (HI - LO + 1) + (z - LO)]
                    && !(Math.abs(x - 40) <= 1 && Math.abs(z - 40) <= 1)
                    && !(Math.abs(x + 40) <= 1 && Math.abs(z + 40) <= 1)) {
                return STONE;
            }
            return plainBase(x, y, z);
        };
    }

    /** Every scene, in report order. */
    static Map<String, Scene> all() {
        Map<String, Scene> m = new LinkedHashMap<>();
        put(m, new Scene("LAKE", "water volume 49x49x8, exit = stairs on the far east shore",
                lakeStairs(24), new BlockPos(0, 4, 10), new BlockPos(0, 12, -56), MOVE_CAPS));
        put(m, new Scene("LAKE_BIG", "water volume 81x81x8, same exit (the unchanged search hits its node cap)",
                lakeStairs(40), new BlockPos(0, 4, 20), new BlockPos(0, 12, -56), MOVE_CAPS));
        put(m, new Scene("LAKE_LADDER", "water volume 49x49x8, exit = a ladder (expensive Climb) on the goal side",
                lakeLadder(24), new BlockPos(0, 4, 10), new BlockPos(0, 12, -56), MOVE_CAPS));
        put(m, new Scene("YARD", "dry walled yard, exit = one gate far to the side",
                FloodScenes::yard, new BlockPos(0, 0, 20), new BlockPos(0, 0, -52), MOVE_CAPS));
        put(m, new Scene("PLATEAU", "dry plain under a 24-high cliff, exit = Pillar (expensive) anywhere",
                FloodScenes::plateau, new BlockPos(0, 0, 20), new BlockPos(0, CLIFF, -52), PLACE_CAPS));
        put(m, new Scene("ISLAND_AHEAD", "lake, only exit on a mid-lake island lying TOWARDS the goal",
                (x, y, z) -> lakeIsland(x, y, z, 0, 0),
                new BlockPos(0, 4, 30), new BlockPos(0, 12, -56), MOVE_CAPS));
        put(m, new Scene("ISLAND_BEHIND", "lake, only exit on a mid-lake island lying AWAY from the goal",
                (x, y, z) -> lakeIsland(x, y, z, -20, 20),
                new BlockPos(20, 4, -25), new BlockPos(20, 12, -56), MOVE_CAPS));
        put(m, new Scene("WALLHUG", "open plain, one free-standing wall across the line",
                FloodScenes::wallHug, new BlockPos(0, 0, 30), new BlockPos(0, 0, -50), MOVE_CAPS));
        put(m, new Scene("FOREST", "open plain with scattered trunks, diagonal crossing (easy terrain)",
                forest(42L), new BlockPos(-40, 0, -40), new BlockPos(40, 0, 40), MOVE_CAPS));
        return m;
    }

    private static void put(Map<String, Scene> m, Scene s) {
        m.put(s.name(), s);
    }

    /** Classifies a {@link BlockFn} world into a synthetic nav grid (fresh sections per chunk). */
    static NavGridView build(BlockFn fn) {
        return build(fn, MIN_C, MAX_C);
    }

    /** As {@link #build(BlockFn)} over chunks {@code minC..maxC} on both axes. */
    static NavGridView build(BlockFn fn, int minC, int maxC) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = minC; cx <= maxC; cx++) {
            for (int cz = minC; cz <= maxC; cz++) {
                NavSection[] column = new NavSection[4];
                for (int s = 0; s < 4; s++) {
                    PalettedContainer<BlockState> states = new PalettedContainer<>(
                            AIR, Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
                    boolean onlyAir = true;
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            for (int y = 0; y < 16; y++) {
                                BlockState b = fn.at(cx * 16 + x, s * 16 + y, cz * 16 + z);
                                if (b != AIR) {
                                    states.set(x, y, z, b);
                                    onlyAir = false;
                                }
                            }
                        }
                    }
                    NavSection sec = NavSection.create(BlockPos.ZERO);
                    NavSectionBuilder.classifyInto(states, onlyAir, sec.getTraversalGrid());
                    column[s] = sec;
                }
                NavSectionBuilder.computeDepth(column);
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        return new NavGridView(0, chunks); // minY=0, synthetic (no live level)
    }
}
