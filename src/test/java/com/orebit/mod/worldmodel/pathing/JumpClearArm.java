package com.orebit.mod.worldmodel.pathing;

import java.util.function.Supplier;

import com.orebit.mod.pathfinding.blockpathfinder.movements.Ascend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalAscend;
import com.orebit.mod.pathfinding.blockpathfinder.movements.DiagonalParkour;
import com.orebit.mod.pathfinding.blockpathfinder.movements.Parkour;

/**
 * The gate-2 {@link TraversalGrid#JUMP_CLEAR} CONSUMER arm shared by the benchmark and the identity tests
 * (DESIGN-jump-clear-bit.md §5 — one flag per consumer, one arm per JVM for a timing verdict). The
 * benchmark runner maps {@code -Pjumpclear=<arm>} onto the {@code jumpClear} {@code @Param} of
 * {@code PathfinderBenchmark}, which applies it here BEFORE any fixture is built or searched (the sanity
 * dry runs search). The flags only read a bit the BITS depth layout maintains, so every arm is inert
 * under {@code -Pdepth=nibble}; pair it with a bits arm.
 * <ul>
 *   <li>{@code false} — every consumer off (the benchmark's default, so the gate-1 arms stay comparable);</li>
 *   <li>{@code true} — every consumer on;</li>
 *   <li>{@code parkour} / {@code dparkour} / {@code dascend} / {@code ascend} — exactly one on:
 *       {@link Parkour#JUMP_CLEAR_PRISMS} / {@link DiagonalParkour#JUMP_CLEAR_ARC} /
 *       {@link DiagonalAscend#JUMP_CLEAR_CORNERS} / {@link Ascend#JUMP_CLEAR_TAKEOFF} (the takeoff-site
 *       family, which the three other movements' takeoff {@code y+3} reads also ride).</li>
 * </ul>
 * The identity tests flip the flags in-process and restore them in a {@code finally}, because the JUnit
 * suite shares one JVM.
 */
final class JumpClearArm {
    private JumpClearArm() { }

    /** Write the four process-global consumer flags for {@code arm}; throws on an unknown name so a typo
     *  cannot silently bench the class defaults. */
    static void apply(String arm) {
        switch (arm) {
            case "false" -> set(false, false, false, false);
            case "true" -> set(true, true, true, true);
            case "parkour" -> set(true, false, false, false);
            case "dparkour" -> set(false, true, false, false);
            case "dascend" -> set(false, false, true, false);
            case "ascend" -> set(false, false, false, true);
            default -> throw new IllegalArgumentException(
                    "jumpClear must be true|false|parkour|dparkour|dascend|ascend, got: " + arm);
        }
    }

    static void set(boolean prisms, boolean arc, boolean corners, boolean takeoff) {
        Parkour.JUMP_CLEAR_PRISMS = prisms;
        DiagonalParkour.JUMP_CLEAR_ARC = arc;
        DiagonalAscend.JUMP_CLEAR_CORNERS = corners;
        Ascend.JUMP_CLEAR_TAKEOFF = takeoff;
    }

    /** Evaluate {@code body} under the given flags, restoring the previous four afterwards. */
    static <T> T with(boolean prisms, boolean arc, boolean corners, boolean takeoff, Supplier<T> body) {
        boolean p = Parkour.JUMP_CLEAR_PRISMS;
        boolean a = DiagonalParkour.JUMP_CLEAR_ARC;
        boolean c = DiagonalAscend.JUMP_CLEAR_CORNERS;
        boolean t = Ascend.JUMP_CLEAR_TAKEOFF;
        try {
            set(prisms, arc, corners, takeoff);
            return body.get();
        } finally {
            set(p, a, c, t);
        }
    }
}
