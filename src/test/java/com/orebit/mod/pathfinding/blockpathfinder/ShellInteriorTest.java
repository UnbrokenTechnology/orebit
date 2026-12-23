package com.orebit.mod.pathfinding.blockpathfinder;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Which cells {@link BlockPathfinder#isInterior} takes for the inside of a volume. */
class ShellInteriorTest {

    private static int box(int minY, int maxY) {
        int ways = 0;
        for (int x = -1; x <= 1; x++) for (int y = minY; y <= maxY; y++) for (int z = -1; z <= 1; z++) {
            if (x != 0 || y != 0 || z != 0) ways |= BlockPathfinder.wayBit(x, y, z);
        }
        return ways;
    }

    @Test
    void openWaterIsInteriorAndItsSurfacesAreNot() {
        assertTrue(BlockPathfinder.isInterior(box(-1, 1), false));
        assertFalse(BlockPathfinder.isInterior(box(-1, 0), false), "water surface");
        assertFalse(BlockPathfinder.isInterior(box(0, 1), false), "bed");
        assertFalse(BlockPathfinder.isInterior(box(-1, 1) & ~BlockPathfinder.wayBit(1, 1, 0), false), "one way blocked");
    }

    @Test
    void theStraightWaysAreNotNeeded() {
        int straightUp = BlockPathfinder.wayBit(0, 1, 0) | BlockPathfinder.wayBit(0, -1, 0);
        assertTrue(BlockPathfinder.isInterior(box(-1, 1) & ~straightUp, false));
    }

    @Test
    void floorsAndSlopesAreShell() {
        assertFalse(BlockPathfinder.isInterior(box(0, 0), false), "floor");
        // Up on one side and down on the other: both ways along every axis, but not inside anything.
        int slope = box(0, 0) & ~BlockPathfinder.wayBit(1, 0, 0) & ~BlockPathfinder.wayBit(-1, 0, 0)
                | BlockPathfinder.wayBit(1, 1, 0) | BlockPathfinder.wayBit(-1, -1, 0);
        assertFalse(BlockPathfinder.isInterior(slope, false));
    }

    @Test
    void aStanceHoldingPartOfTheCellsMovesIsNotShell() {
        int upDown = BlockPathfinder.wayBit(0, 1, 0) | BlockPathfinder.wayBit(0, -1, 0);
        assertTrue(BlockPathfinder.isInterior(upDown, true));
        assertFalse(BlockPathfinder.isInterior(upDown, false), "a real shaft");
    }
}
