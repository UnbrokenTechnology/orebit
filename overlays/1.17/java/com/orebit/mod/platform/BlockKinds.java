package com.orebit.mod.platform;

import net.minecraft.world.level.block.BambooBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.TurtleEggBlock;

/**
 * Version-selected block-class identity checks whose {@code Block} subclass was renamed.
 *
 * <p>The bamboo stalk block class was {@code BambooBlock} until <b>1.19.3</b> renamed it to
 * {@code BambooStalkBlock}. This is the OLDEST baseline flavor (MC 1.17 era): {@code BambooBlock}.
 * The overlay eras compose (build.gradle.kts), so this is supplied to every build through 1.19.2
 * and then OVERRIDDEN by the {@code BambooStalkBlock} flavor in {@code overlays/1.19.3}. Callers
 * use a plain static call
 * (monomorphic, JIT-inlinable) instead of naming the version-specific class.
 *
 * <p>{@link #isTrampleUnsafe}: the TRAMPLE-UNSAFE identity classes (owner ruling 2026-08-31 —
 * blocks a ballistic landing MUTATES: farmland tramples to dirt, turtle eggs break). The farmland
 * class is {@code FarmBlock} through 1.21.11 and renamed {@code FarmlandBlock} at <b>26.x</b>
 * (jar-verified on the 26.2 unobf jar); {@code TurtleEggBlock} is range-stable. Hence the
 * {@code overlays/26} flavor.
 */
public final class BlockKinds {
    private BlockKinds() {}

    public static boolean isBambooStalk(Block block) {
        return block instanceof BambooBlock;
    }

    /** A ballistic landing mutates this block (farmland trample / turtle-egg break). */
    public static boolean isTrampleUnsafe(Block block) {
        return block instanceof FarmBlock || block instanceof TurtleEggBlock;
    }
}
