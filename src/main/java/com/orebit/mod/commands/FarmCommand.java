package com.orebit.mod.commands;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;

import com.orebit.mod.platform.CommandFeedback;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * {@code /bot farm} — tend the farm around the bot, <b>persistently</b> (DESIGN-bot-abilities.md §4):
 * harvest every fully-grown crop in {@code farming.workRadius}, replant from carried/collected
 * seeds, plant bare farmland, and (with a hoe, {@code farming.till} allowing) till hydrated
 * ground and plant that too. Reports the harvest/plant/till tally at the end of each work CYCLE.
 *
 * <p><b>Not a single pass</b> (this Javadoc used to say "one tending pass … holds when nothing
 * actionable remains", which the machine has not done for some time): running out of work enters
 * {@code FarmPhase.WATCH}, the persistent idle, which re-surveys the world every
 * {@code WATCH_RECHECK_TICKS} (200) so crops that mature later are harvested without a new command.
 * The bot stays in FARM mode until something else takes it out. See {@link com.orebit.mod.BotFarmer}.
 *
 * <p>Hands off to {@link com.orebit.mod.AllyBotEntity#startFarm}, the {@code FARM}-mode state machine.
 */
public final class FarmCommand implements BotCommand {

    @Override
    public void contribute(LiteralArgumentBuilder<CommandSourceStack> bot) {
        bot.then(Commands.literal("farm")
                .executes(ctx -> OrebitCommands.act(ctx, (b, player, src) -> {
                    b.startFarm();
                    CommandFeedback.send(src, "farming around " + b.blockPosition().getX()
                            + "," + b.blockPosition().getY() + "," + b.blockPosition().getZ() + "…");
                })));
    }
}
