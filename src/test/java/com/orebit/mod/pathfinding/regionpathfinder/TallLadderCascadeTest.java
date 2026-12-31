package com.orebit.mod.pathfinding.regionpathfinder;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.orebit.mod.pathfinding.blockpathfinder.BotCaps;
import com.orebit.mod.worldmodel.hpa.PyramidMerger;
import com.orebit.mod.worldmodel.hpa.RegionGrid;
import com.orebit.mod.worldmodel.pathing.NavSection;
import com.orebit.mod.worldmodel.pathing.NavSectionBuilder;
import com.orebit.mod.worldmodel.pathing.NavStore;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * A 200-rung ladder in the open, for a bot that cannot place blocks. The coarse route goes up through 32-block
 * regions and hands the 16-block search a point in the middle of one: in the air, and often in another 16-block region
 * than the ladder. The finer route must go up the ladder wherever in the coarse region it stands.
 */
class TallLadderCascadeTest {

    private static final int FLOOR = 60, RUNGS = 200, SECTIONS = 20, R = 5;

    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static PalettedContainer<BlockState> air() {
        return new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 12, 20, 24})
    void theRouteGoesUpTheLadder(int at) {
        ConcurrentHashMap<Long, NavSection[]> chunks = new ConcurrentHashMap<>();
        for (int cx = -R; cx <= R; cx++) {
            for (int cz = -R; cz <= R; cz++) {
                NavSection[] column = new NavSection[SECTIONS];
                for (int i = 0; i < SECTIONS; i++) {
                    PalettedContainer<BlockState> s = air();
                    if (cx == at >> 4 && cz == at >> 4) {
                        for (int y = 0; y < 16; y++) {
                            int wy = i * 16 + y;
                            if (wy == FLOOR) {
                                s.set(at & 15, y, at & 15, Blocks.STONE.defaultBlockState());
                            } else if (wy > FLOOR && wy <= FLOOR + RUNGS) {
                                s.set(at & 15, y, at & 15, Blocks.LADDER.defaultBlockState());
                                s.set((at & 15) + 1, y, at & 15, Blocks.STONE.defaultBlockState());
                            }
                        }
                    }
                    column[i] = NavSection.create(new BlockPos(cx << 4, i * 16, cz << 4));
                    NavSectionBuilder.classifyInto(s, false, column[i].getTraversalGrid());
                }
                chunks.put(NavStore.key(cx, cz), column);
            }
        }
        RegionGrid grid = RegionGrid.headless(0, chunks);
        for (int cx = -R; cx <= R; cx++) {
            for (int cz = -R; cz <= R; cz++) {
                for (int i = 0; i < SECTIONS; i++) {
                    grid.rebuildLeaf(cx, i, cz);
                    PyramidMerger.mergeUpFragments(grid.pyramid(), cx, i, cz);
                }
            }
        }
        HierarchicalRegionPlan plan = HierarchicalRegionPlan.build(grid, 0, new BlockPos(at, FLOOR, at),
                new BlockPos(at, FLOOR + RUNGS - 1, at), BotCaps.DEFAULT);
        assertFalse(plan.isFailed());
        RegionPathPlan route = plan.l0Skeleton();
        assertNotNull(route);
        assertTrue(route.size() > 3, () -> "route of " + route.size());
        for (int i = 1; i < route.size(); i++) {
            assertTrue(route.ry(i) == route.ry(i - 1) + 1 && route.rx(i) == at >> 4 && route.rz(i) == at >> 4,
                    "step " + i + " goes to region " + route.rx(i) + "," + route.ry(i) + "," + route.rz(i));
        }
    }
}
