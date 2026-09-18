package com.orebit.mod.worldmodel.pathing;

import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;

/**
 * The depth-byte LAYOUT arm shared by every benchmark and identity test (gate 1 of the water-surface-flood
 * arc, DESIGN-water-surface-flood.md §1): one string names both the storage layout
 * ({@link TraversalGrid#DEPTH_LAYOUT_BITS}) and, for the bits layout, {@code Fall}'s window-skip shape
 * ({@link Fall#DEEP_MODE}). The benchmark runner maps {@code -Pdepth=<arm>} onto the {@code depthLayout}
 * {@code @Param} of {@code PathfinderBenchmark}, {@code PatchStormBenchmark} and {@code ChunkBuildBenchmark};
 * each applies it here BEFORE building any fixture (a grid must be built and read under one layout).
 * <ul>
 *   <li>{@link #NIBBLE} — the historical exact floorGap nibble (the default when no arm is given, so the
 *       existing suite numbers stay comparable).</li>
 *   <li>{@link #DEEP14} — bits layout, one fourteen-row hop ({@code ==} the nibble's job 3).</li>
 *   <li>{@link #DEEP4} — bits layout, one four-row hop.</li>
 *   <li>{@link #DEEP4ITER} — bits layout, iterated four-row hops.</li>
 * </ul>
 * One arm per JVM for a timing verdict (the bench-order rule); the identity tests flip it in-process and
 * restore it in a {@code finally}, because the JUnit suite shares one JVM.
 */
final class DepthArm {
    static final String NIBBLE = "nibble";
    static final String DEEP14 = "deep14";
    static final String DEEP4 = "deep4";
    static final String DEEP4ITER = "deep4iter";

    private DepthArm() { }

    /** Write the process-global statics for {@code arm}; throws on an unknown name so a typo cannot
     *  silently bench the class defaults. */
    static void apply(String arm) {
        switch (arm) {
            case NIBBLE -> TraversalGrid.DEPTH_LAYOUT_BITS = false;
            case DEEP14 -> {
                TraversalGrid.DEPTH_LAYOUT_BITS = true;
                Fall.DEEP_MODE = Fall.DEEP14;
            }
            case DEEP4 -> {
                TraversalGrid.DEPTH_LAYOUT_BITS = true;
                Fall.DEEP_MODE = Fall.DEEP4_SINGLE;
            }
            case DEEP4ITER -> {
                TraversalGrid.DEPTH_LAYOUT_BITS = true;
                Fall.DEEP_MODE = Fall.DEEP4_ITER;
            }
            default -> throw new IllegalArgumentException(
                    "depthLayout must be nibble|deep14|deep4|deep4iter, got: " + arm);
        }
    }

    /** Run {@code body} under the given layout, restoring the previous layout and Fall mode afterwards. */
    static void withLayout(boolean bits, Runnable body) {
        boolean savedLayout = TraversalGrid.DEPTH_LAYOUT_BITS;
        int savedMode = Fall.DEEP_MODE;
        try {
            TraversalGrid.DEPTH_LAYOUT_BITS = bits;
            body.run();
        } finally {
            TraversalGrid.DEPTH_LAYOUT_BITS = savedLayout;
            Fall.DEEP_MODE = savedMode;
        }
    }

    /** Run {@code body} once under each layout (nibble first, then bits), restoring afterwards. */
    static void forBothLayouts(Runnable body) {
        withLayout(false, body);
        withLayout(true, body);
    }
}
