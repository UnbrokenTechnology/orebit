package com.orebit.mod.pathfinding.blockpathfinder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

/**
 * Pins the all-edits bounding box {@link PathEdits} exposes ({@code editMin*}/{@code editMax*},
 * {@link PathEdits#boxContains}) to the naive fold over EVERY cell of every folded step — the contract the
 * cuboid edit-shrink ({@code NavGridCuboidsView.applyEditShrink}) and the nibble trust gate
 * ({@code MovementContext.editsDisjointFromColumn}) rely on. The box is now DERIVED as the union of the
 * PLACE-only box and a NON-place box (perf: one decode + six compares per folded cell instead of two + twelve),
 * so this guards the union against both the mixed case and the two degenerate ones (no places / no
 * non-places), in both the lazy and the eager index modes. No MC bootstrap needed — {@link BlockPos#asLong}
 * is pure bit math.
 */
class PathEditsBoxTest {

    private static final long[] NO_CELLS = new long[0];

    @AfterEach
    void restoreLazy() {
        PathEdits.LAZY_INDEX = true;
    }

    /** The reference fold: min/max over every cell of every step, places, breaks and door-sets alike. */
    private static int[] naiveBox(List<StepEdits> steps) {
        int[] b = { Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                    Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE };
        for (StepEdits se : steps) {
            for (int i = 0; i < se.placeCount(); i++) grow(b, se.placeAt(i));
            for (int i = 0; i < se.breakCount(); i++) grow(b, se.breakAt(i));
            for (int i = 0; i < se.doorSetCount(); i++) grow(b, se.doorSetAt(i));
        }
        return b;
    }

    private static void grow(int[] b, long pos) {
        int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
        b[0] = Math.min(b[0], x); b[1] = Math.min(b[1], y); b[2] = Math.min(b[2], z);
        b[3] = Math.max(b[3], x); b[4] = Math.max(b[4], y); b[5] = Math.max(b[5], z);
    }

    private static void assertBox(int[] expect, PathEdits e) {
        assertEquals(expect[0], e.editMinX(), "minX");
        assertEquals(expect[1], e.editMinY(), "minY");
        assertEquals(expect[2], e.editMinZ(), "minZ");
        assertEquals(expect[3], e.editMaxX(), "maxX");
        assertEquals(expect[4], e.editMaxY(), "maxY");
        assertEquals(expect[5], e.editMaxZ(), "maxZ");
        // boxContains agrees with the six getters on the corners and just outside them
        assertTrue(e.boxContains(expect[0], expect[1], expect[2]));
        assertTrue(e.boxContains(expect[3], expect[4], expect[5]));
        assertFalse(e.boxContains(expect[0] - 1, expect[1], expect[2]));
        assertFalse(e.boxContains(expect[3], expect[4] + 1, expect[5]));
        assertFalse(e.boxContains(expect[3], expect[4], expect[5] + 1));
    }

    private static void check(List<StepEdits> steps) {
        int[] expect = naiveBox(steps);
        for (boolean lazy : new boolean[] { true, false }) {
            PathEdits.LAZY_INDEX = lazy;
            PathEdits e = new PathEdits();
            e.reset();
            for (StepEdits se : steps) e.add(se);
            assertBox(expect, e);
            // the box survives (and does not change under) the deferred index materialisation
            e.editCount();
            assertBox(expect, e);
            // and a reset + re-fold of a different list starts from a clean box (no stale extent)
            e.reset();
            e.add(EditFixtures.step(NO_CELLS, new long[] { BlockPos.asLong(1000, 200, -1000) }));
            assertEquals(1000, e.editMinX());
            assertEquals(1000, e.editMaxX());
            assertEquals(200, e.editMinY());
            assertEquals(-1000, e.editMaxZ());
        }
    }

    @Test
    void mixedPlacesBreaksAndDoorSets() {
        // places extend far -X / +Y; breaks extend +X / -Y; the door-set extends -Z and +Z on its own
        check(Arrays.asList(
                EditFixtures.step(new long[] { BlockPos.asLong(20, 60, 5), BlockPos.asLong(25, 58, 6) },
                                  new long[] { BlockPos.asLong(-4, 70, 5) }),
                EditFixtures.doorSetStep(true, BlockPos.asLong(10, 64, -30), BlockPos.asLong(10, 64, 40)),
                EditFixtures.step(NO_CELLS, new long[] { BlockPos.asLong(3, 75, 7) }),
                EditFixtures.wetBreakStep(BlockPos.asLong(30, 50, 9))));
    }

    @Test
    void placesOnly() {
        check(Arrays.asList(
                EditFixtures.step(NO_CELLS, new long[] { BlockPos.asLong(8, 1, 8), BlockPos.asLong(8, 2, 8) }),
                EditFixtures.step(NO_CELLS, new long[] { BlockPos.asLong(9, 3, 7) })));
    }

    @Test
    void breaksAndDoorSetsOnly() {
        check(Arrays.asList(
                EditFixtures.step(new long[] { BlockPos.asLong(8, 1, 8), BlockPos.asLong(-8, 2, 8) }, NO_CELLS),
                EditFixtures.doorSetStep(false, BlockPos.asLong(0, 64, 12)),
                EditFixtures.lavaBreakStep(BlockPos.asLong(3, -20, 3))));
    }

    @Test
    void shadowedCellsStillCountForTheBox() {
        // The same cell placed on one step and broken on another: first-seen-wins picks ONE kind for the
        // table, but the box covers the cell either way — and a place nearer the node still shadows a break.
        long cell = BlockPos.asLong(5, 5, 5);
        List<StepEdits> steps = Arrays.asList(
                EditFixtures.step(NO_CELLS, new long[] { cell }),
                EditFixtures.step(new long[] { cell, BlockPos.asLong(50, 5, 5) }, NO_CELLS));
        check(steps);
        PathEdits e = new PathEdits();
        for (StepEdits se : steps) e.add(se);
        assertEquals(PathEdits.PLACED, e.kindAt(5, 5, 5));
        assertEquals(PathEdits.BROKEN, e.kindAt(50, 5, 5));
        assertEquals(PathEdits.NONE, e.kindAt(51, 5, 5));
        assertTrue(e.placesIntersectColumn(5, 0, 10, 5));
        assertFalse(e.placesIntersectColumn(50, 0, 10, 5));
    }
}
