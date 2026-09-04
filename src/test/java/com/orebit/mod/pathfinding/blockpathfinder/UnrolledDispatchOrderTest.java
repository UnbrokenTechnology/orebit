package com.orebit.mod.pathfinding.blockpathfinder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Pins the UNROLLED per-pop dispatch in {@link BlockPathfinder#findPath} to {@link MovementRegistry#TIER1}.
 * The search calls the 21 concrete singletons directly (one statically-bound call site per movement — the
 * docs/Optimizations/01_block_reading.md §4 mechanism) instead of iterating the list, so the ORDER lives in
 * two places: the call sequence (mirrored by {@link BlockPathfinder#TIER1_UNROLLED}) and the list that
 * {@code nodes.move[]} indexes for reconstruct / trace / the census. They must agree element-for-element —
 * the order is also the cost-tie priority ({@code MovementRegistry}'s "order matters" rule), so a divergence
 * would change which move wins an equal-g destination AND mislabel every step of every plan.
 */
class UnrolledDispatchOrderTest {

    @Test
    void unrolledOrderEqualsTier1() {
        List<Movement> tier1 = MovementRegistry.TIER1;
        Movement[] unrolled = BlockPathfinder.TIER1_UNROLLED;
        assertEquals(tier1.size(), unrolled.length, "unrolled call count != TIER1 size");
        for (int i = 0; i < unrolled.length; i++) {
            assertSame(tier1.get(i), unrolled[i], "TIER1[" + i + "] = " + tier1.get(i).getClass().getSimpleName()
                    + " but unrolled call " + i + " is " + unrolled[i].getClass().getSimpleName());
        }
    }

    @Test
    void tier1HasNoDuplicateSingletons() {
        // A copy-paste slip in the unrolled block (calling one singleton twice, another never) would still
        // pass an element-wise compare if TIER1 carried the same slip; pin the list itself as a set of distinct
        // classes so the two pins are independent.
        Set<Class<?>> seen = new HashSet<>();
        for (Movement m : MovementRegistry.TIER1) {
            assertEquals(true, seen.add(m.getClass()), "duplicate movement class in TIER1: " + m.getClass());
        }
        assertEquals(MovementRegistry.TIER1.size(), seen.size());
    }
}
