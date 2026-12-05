package dev.autoui.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess;
import dev.autoui.logistics.FactoryScheduler;
import dev.autoui.logistics.LiveLineNetwork;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

@EventBusSubscriber(modid = AutoUi.ID)
public final class ControllerCommand {
    private static final int PAGE_SIZE = 10, MAX_PAGE = 100;
    private static final String ROOT = "/autoui controller ";

    private ControllerCommand() {}

    @SubscribeEvent
    public static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(literal("autoui")
                .then(literal("controller").requires(source -> source.hasPermission(2))
                        .then(literal("open")
                                .then(argument("x", IntegerArgumentType.integer())
                                        .then(argument("y", IntegerArgumentType.integer())
                                                .then(argument("z", IntegerArgumentType.integer())
                                                        .executes(ctx -> open(ctx, ctx.getSource().getLevel()))
                                                        .then(argument("dimension", DimensionArgument.dimension())
                                                                .executes(ctx -> open(ctx, dimension(ctx))))))))
                        .then(literal("list")
                                .executes(ctx -> list(ctx.getSource(), ctx.getSource().getLevel(), 1))
                                .then(literal("page").then(argument("page", IntegerArgumentType.integer(1, MAX_PAGE))
                                        .executes(ctx -> list(ctx.getSource(), ctx.getSource().getLevel(), page(ctx)))))
                                .then(argument("dimension", DimensionArgument.dimension())
                                        .executes(ctx -> list(ctx.getSource(), dimension(ctx), 1))
                                        .then(argument("page", IntegerArgumentType.integer(1, MAX_PAGE))
                                                .executes(ctx -> list(ctx.getSource(), dimension(ctx), page(ctx))))))));
    }

    private static int open(CommandContext<CommandSourceStack> context, ServerLevel level) throws CommandSyntaxException {
        var source = context.getSource();
        var player = source.getPlayerOrException();
        var pos = new BlockPos(IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "y"),
                IntegerArgumentType.getInteger(context, "z"));
        var host = ControllerAccess.openRemote(player, level, pos);
        if (host == null) {
            source.sendFailure(text("unavailable", "Cannot open a loaded factory controller at %s in %s.",
                    pos.toShortString(), level.dimension().location().toString()));
            return 0;
        }
        LiveLineNetwork.openConsole(player);
        source.sendSuccess(() -> text("opened", "Opened %s at %s in %s (owner: %s).",
                host.name(), pos.toShortString(), level.dimension().location().toString(), host.ownerName()), false);
        return 1;
    }

    private static int list(CommandSourceStack source, ServerLevel level, int page) {
        var dimension = level.dimension().location().toString();
        var hosts = FactoryScheduler.loadedControllerPositions(level).iterator();
        for (int skip = (page - 1) * PAGE_SIZE; skip > 0 && hosts.hasNext(); skip--) hosts.next();
        source.sendSuccess(() -> text("list", "Loaded factory controllers in %s (page %s):", dimension, page), false);
        int shown = 0;
        for (int visited = 0; visited < PAGE_SIZE && hosts.hasNext(); visited++) {
            var pos = hosts.next();
            var host = ControllerAccess.hostInfo(level, pos);
            if (host == null) continue;
            String open = ROOT + "open " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + " " + dimension;
            var location = Component.literal(pos.toShortString()).withStyle(style -> style.withColor(ChatFormatting.AQUA)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, open))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, text("open_hint", "Open controller"))));
            source.sendSuccess(() -> text("row", "%s at %s (owner: %s)", host.name(), location, host.ownerName()), false);
            shown++;
        }
        if (shown == 0) source.sendSuccess(() -> text("empty", "No loaded controllers on this page."), false);
        boolean previous = page > 1, next = page < MAX_PAGE && hosts.hasNext();
        if (previous || next) {
            var navigation = Component.empty();
            if (previous) navigation.append(pageLink(dimension, page - 1, "previous", "Previous page"));
            if (previous && next) navigation.append("  ");
            if (next) navigation.append(pageLink(dimension, page + 1, "next", "Next page"));
            source.sendSuccess(() -> navigation, false);
        }
        return shown;
    }

    private static Component pageLink(String dimension, int page, String key, String fallback) {
        return text(key, fallback).copy().withStyle(style -> style.withColor(ChatFormatting.AQUA)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, ROOT + "list " + dimension + " " + page)));
    }

    private static int page(CommandContext<CommandSourceStack> context) {
        return IntegerArgumentType.getInteger(context, "page");
    }

    private static ServerLevel dimension(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        return DimensionArgument.getDimension(context, "dimension");
    }

    private static Component text(String key, String fallback, Object... args) {
        return Component.translatableWithFallback("autoui.controller.command." + key, fallback, args);
    }
}
