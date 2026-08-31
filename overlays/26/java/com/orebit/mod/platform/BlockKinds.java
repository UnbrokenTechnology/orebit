package com.orebit.mod.platform;

import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.TurtleEggBlock;

/**
 * Version overlay (MC 26.x): the farmland block class {@code FarmBlock} was renamed to
 * {@code FarmlandBlock} at <b>26.x</b> (jar-verified: 26.2's unobf jar carries
 * {@code FarmlandBlock.class}, no {@code FarmBlock}); {@code BambooStalkBlock} (1.19.3+) and
 * {@code TurtleEggBlock} are unchanged. Overrides the {@code overlays/1.19.3} flavor for 26.x.
 * See the {@code overlays/1.17} baseline for the contract.
 */
public final class BlockKinds {
    private BlockKinds() {}

    public static boolean isBambooStalk(Block block) {
        return block instanceof BambooStalkBlock;
    }

    /** A ballistic landing mutates this block (farmland trample / turtle-egg break). */
    public static boolean isTrampleUnsafe(Block block) {
        return block instanceof FarmlandBlock || block instanceof TurtleEggBlock;
    }
}
