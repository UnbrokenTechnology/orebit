package com.orebit.mod.worldmodel.pathing;

import com.orebit.mod.pathfinding.blockpathfinder.movements.Fall;

/**
 * The depth-byte A/B arms shared by every benchmark and identity test (gates 1 and 3 of the
 * water-surface-flood arc, DESIGN-water-surface-flood.md §1/§3). Two independent statics:
 * <ul>
 *   <li><b>Layout</b> ({@link #apply}; the {@code depthLayout} {@code @Param} ← {@code -Pdepth=}): one string
 *       names both the storage layout ({@link TraversalGrid#DEPTH_LAYOUT_BITS}) and, for the bits layout,
 *       {@code Fall}'s window-skip shape ({@link Fall#DEEP_MODE}). {@link #NIBBLE} is the historical exact
 *       floorGap nibble (the default, so the existing suite numbers stay comparable); {@link #DEEP4} the bits
 *       layout with one four-row hop; {@link #DEEP4ITER} the bits layout with iterated four-row hops. (The
 *       gate-1 {@code deep14} arm was deleted by gate 3, which repurposed its bit as SHELL.)</li>
 *   <li><b>Shell maintenance</b> ({@link #applyShell}; the {@code shellMaintain} {@code @Param} ←
 *       {@code -Pshell=}): {@link NavSectionBuilder#SHELL_MAINTAIN} — {@code true} runs the build gather, patch
 *       re-derive and EdgeScatter face re-derive of the SHELL bit, {@code false} skips them all and writes every
 *       water cell SHELL (the fail-safe). Bits layout only; irrelevant under the nibble layout. The CLASS
 *       default is {@code false} (2026-09-18: nothing merged reads the bit, and maintaining it costs
 *       PatchStorm WATER +19% / POND +10%), so {@link #withLayout}{@code (true, …)} pins it ON — the bits
 *       oracles and identity tests all prove the MAINTAINED bit; the {@code -Pshell=false} arm and
 *       {@link #withShell}{@code (false, …)} are the only ways to run the bits layout unmaintained.</li>
 * </ul>
 * Each benchmark applies both BEFORE building any fixture (a grid must be built and read under one layout /
 * one maintenance mode). One arm per JVM for a timing verdict (the bench-order rule); the identity tests flip
 * them in-process and restore them in a {@code finally}, because the JUnit suite shares one JVM.
 */
final class DepthArm {
    static final String NIBBLE = "nibble";
    static final String DEEP4 = "deep4";
    static final String DEEP4ITER = "deep4iter";

    private DepthArm() { }

    /** Write the process-global LAYOUT statics for {@code arm}; throws on an unknown name so a typo cannot
     *  silently bench the class defaults. */
    static void apply(String arm) {
        switch (arm) {
            case NIBBLE -> TraversalGrid.DEPTH_LAYOUT_BITS = false;
            case DEEP4 -> {
                TraversalGrid.DEPTH_LAYOUT_BITS = true;
                Fall.DEEP_MODE = Fall.DEEP4_SINGLE;
            }
            case DEEP4ITER -> {
                TraversalGrid.DEPTH_LAYOUT_BITS = true;
                Fall.DEEP_MODE = Fall.DEEP4_ITER;
            }
            default -> throw new IllegalArgumentException(
                    "depthLayout must be nibble|deep4|deep4iter, got: " + arm);
        }
    }

    /** Write the SHELL-maintenance static for {@code arm} ({@code "true"} / {@code "false"}); throws on
     *  anything else. */
    static void applyShell(String arm) {
        switch (arm) {
            case "true" -> NavSectionBuilder.SHELL_MAINTAIN = true;
            case "false" -> NavSectionBuilder.SHELL_MAINTAIN = false;
            default -> throw new IllegalArgumentException("shellMaintain must be true|false, got: " + arm);
        }
    }

    /** Run {@code body} under the given layout, restoring the previous layout, Fall mode and shell
     *  maintenance afterwards. The bits leg pins SHELL maintenance ON (the class default is off): every
     *  bits oracle asserts the maintained bit. Nest {@link #withShell}{@code (false, …)} to test the
     *  unmaintained fail-safe. */
    static void withLayout(boolean bits, Runnable body) {
        boolean savedLayout = TraversalGrid.DEPTH_LAYOUT_BITS;
        int savedMode = Fall.DEEP_MODE;
        boolean savedShell = NavSectionBuilder.SHELL_MAINTAIN;
        try {
            TraversalGrid.DEPTH_LAYOUT_BITS = bits;
            if (bits) NavSectionBuilder.SHELL_MAINTAIN = true;
            body.run();
        } finally {
            TraversalGrid.DEPTH_LAYOUT_BITS = savedLayout;
            Fall.DEEP_MODE = savedMode;
            NavSectionBuilder.SHELL_MAINTAIN = savedShell;
        }
    }

    /** Run {@code body} with SHELL maintenance pinned to {@code maintain}, restoring afterwards. */
    static void withShell(boolean maintain, Runnable body) {
        boolean saved = NavSectionBuilder.SHELL_MAINTAIN;
        try {
            NavSectionBuilder.SHELL_MAINTAIN = maintain;
            body.run();
        } finally {
            NavSectionBuilder.SHELL_MAINTAIN = saved;
        }
    }

    /** Run {@code body} once under each layout (nibble first, then bits), restoring afterwards. */
    static void forBothLayouts(Runnable body) {
        withLayout(false, body);
        withLayout(true, body);
    }
}
