package dev.autoui.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryProfiles;
import dev.autoui.logistics.FactoryProfiles.EdgeView;
import dev.autoui.logistics.FactoryProfiles.LineView;
import dev.autoui.logistics.FactoryScheduler;
import dev.autoui.logistics.WorkBudgetGovernor.Context;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

@EventBusSubscriber(modid = AutoUi.ID)
public final class ProfileCommand {
    private static final int DEFAULT_LIMIT = 5, MAX_LIMIT = 50;
    private static final double TICK_MICROS = 50_000;
    private static final Comparator<LineView> COST_ORDER = Comparator
            .comparingDouble((LineView line) -> line.timing().avgMicros()).reversed()
            .thenComparing(Comparator.comparingLong((LineView line) -> line.timing().maxMicros()).reversed())
            .thenComparing(LineView::qualifiedId);

    private ProfileCommand() {}

    @SubscribeEvent
    public static void register(RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(literal("autoui")
                .then(literal("profile").requires(source -> source.hasPermission(2))
                        .executes(context -> overview(context.getSource()))
                        .then(literal("top").executes(context -> top(context.getSource(), DEFAULT_LIMIT))
                                .then(argument("limit", IntegerArgumentType.integer(1, MAX_LIMIT)).executes(context ->
                                        top(context.getSource(), IntegerArgumentType.getInteger(context, "limit")))))
                        .then(literal("line").then(argument("lineId", StringArgumentType.string()).executes(context ->
                                line(context.getSource(), StringArgumentType.getString(context, "lineId"), 1))
                                .then(argument("page", IntegerArgumentType.integer(1)).executes(context -> line(context.getSource(),
                                        StringArgumentType.getString(context, "lineId"), IntegerArgumentType.getInteger(context, "page"))))))
                        .then(literal("reset").executes(context -> reset(context.getSource())))));
    }

    private static int overview(CommandSourceStack source) {
        var server = source.getServer();
        var lines = FactoryProfiles.lines(server);
        long running = lines.stream().filter(LineView::running).count();
        long deferred = lines.stream().filter(LineView::running).mapToLong(LineView::deferredEdges).sum();
        long online = lines.stream().filter(LineView::ownerOnline).count();
        double cost = FactoryProfiles.dispatchMicrosPerTick(server);
        say(source, String.format(Locale.ROOT,
                "AutoUI: %d lines (%d with online owner), %d running, %d paused, %d backoff edges. Dispatch %.2f us/tick (%.3f%% of 50000 us/tick).",
                lines.size(), online, running, lines.size() - running, deferred, cost, 100 * cost / TICK_MICROS));
        var budget = BudgetReport.read(FactoryScheduler.workBudget(server));
        say(source, BudgetReport.usage(budget.server()));
        say(source, BudgetReport.totals(budget.server()));
        budget.warnings(null, DEFAULT_LIMIT).forEach(message -> say(source, message));
        showTop(source, lines, DEFAULT_LIMIT, budget);
        return lines.size();
    }

    private static int top(CommandSourceStack source, int limit) {
        var budget = BudgetReport.read(FactoryScheduler.workBudget(source.getServer()));
        say(source, BudgetReport.usage(budget.server()));
        return showTop(source, FactoryProfiles.lines(source.getServer()), limit, budget);
    }

    private static int showTop(CommandSourceStack source, List<LineView> lines, int limit, BudgetReport budget) {
        var expensive = lines.stream().filter(line -> line.timing().sampled()).sorted(COST_ORDER).limit(limit).toList();
        say(source, "Top " + limit + " by measured average dispatch cost:");
        if (expensive.isEmpty()) say(source, "No sampled lines.");
        for (var line : expensive) {
            say(source, describe(line, FactoryProfiles.edges(source.getServer(), line, 1, false)));
            var context = context(line);
            say(source, BudgetReport.totals(budget.lines().get(context)));
            budget.warnings(context, 1).forEach(message -> say(source, message));
        }
        return expensive.size();
    }

    private static int line(CommandSourceStack source, String id, int page) {
        var matches = FactoryProfiles.lines(source.getServer()).stream()
                .filter(line -> id.equals(line.id()) || id.equals(line.qualifiedId()))
                .sorted(Comparator.comparing(LineView::qualifiedId)).toList();
        if (matches.isEmpty()) {
            source.sendFailure(Component.literal("Unknown AutoUI line: " + id));
            return 0;
        }
        if (matches.size() > 1) {
            say(source, "Ambiguous " + id + " (" + matches.size() + " matches). Use /autoui profile line \"dimension/owner/lineId\".");
            matches.stream().limit(DEFAULT_LIMIT).forEach(line -> say(source, line.qualifiedId()));
            return 0;
        }
        var line = matches.getFirst();
        var edges = FactoryProfiles.edges(source.getServer(), line, page, true);
        if (page > edges.totalPages()) {
            source.sendFailure(Component.literal("Edge page out of range (1.." + edges.totalPages() + ")."));
            return 0;
        }
        say(source, describe(line, edges));
        var report = BudgetReport.read(FactoryScheduler.workBudget(source.getServer()));
        var work = report.lines().get(context(line));
        say(source, BudgetReport.usage(work));
        say(source, BudgetReport.totals(work));
        report.warnings(context(line), DEFAULT_LIMIT).forEach(message -> say(source, message));
        if (edges.rows().isEmpty()) say(source, "No configured edges.");
        else if (edges.totalPages() > 1) say(source, "Edge page " + page + "/" + edges.totalPages() +
                " (local observations only; /autoui profile line \"" + line.qualifiedId() + "\" <page>).");
        for (var edge : edges.rows()) say(source, describe(edge));
        return 1;
    }

    private static Context context(LineView line) { return new Context(line.owner(), line.dimension().toString(), line.id()); }

    private static String describe(LineView line, FactoryProfiles.EdgePage page) {
        var timing = line.timing();
        String cost = timing.sampled() ? String.format(Locale.ROOT, "avg=%.2f us/turn peak=%d us/turn (%d samples)",
                timing.avgMicros(), timing.maxMicros(), timing.samples()) : "not sampled";
        return line.qualifiedId() + " \"" + line.name() + "\" " + (line.running() ? "running" : "paused")
                + " | owner=" + line.owner() + " dimension=" + line.dimension() + " anchor="
                + (line.anchor() == null ? "direct" : line.anchor().toShortString())
                + " | active edges=" + page.active() + (page.totalPages() == 1 ? "" : " on page " + page.number() + "/" + page.totalPages()) + " backoff edges=" + line.deferredEdges()
                + " bottleneck=" + (page.worst() == null ? "none observed" : page.worst()) + " | " + cost;
    }

    static String describe(EdgeView edge) {
        var diagnostic = edge.diagnostic();
        var root = diagnostic == null ? null : diagnostic.cause();
        String state = diagnostic == null || diagnostic.state() == null ? "UNOBSERVED" : diagnostic.state().name();
        return "edge=" + edge.id() + " " + edge.media() + " " + edge.from() + " -> " + edge.to()
                + " | " + state + " " + edge.backoffMultiplier() + "x"
                + (edge.lastResult() == null ? "" : " | result=" + edge.lastResult()) + " | last attempt="
                + (edge.lastAttemptNanos() < 0 ? "not sampled" : String.format(Locale.ROOT, "%.2f us", edge.lastAttemptNanos() / 1000.0))
                + (root == null ? "" : " | root=edge " + root.edge() + " node " + root.node() + " member " + root.member()
                        + " " + root.state());
    }

    private static int reset(CommandSourceStack source) {
        int count = FactoryProfiles.resetTiming(source.getServer());
        say(source, "Reset AutoUI timing samples (" + count + " lines); transport unchanged.");
        return count;
    }

    private static void say(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }
}
