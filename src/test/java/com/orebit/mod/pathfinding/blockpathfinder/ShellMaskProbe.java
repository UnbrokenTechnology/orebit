package com.orebit.mod.pathfinding.blockpathfinder;

/** Test-only door onto the package-private shell-mask rules of {@link BlockPathfinder}. */
public final class ShellMaskProbe {
    private ShellMaskProbe() {}

    public static boolean shell(int mask) {
        return BlockPathfinder.shellMask(mask);
    }

    public static boolean verdict(int mask, boolean sawInPlace) {
        return BlockPathfinder.shellVerdict(mask, sawInPlace);
    }
}
