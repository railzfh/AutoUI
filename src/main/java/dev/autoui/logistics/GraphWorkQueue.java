package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.WorkBudgetGovernor.Context;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class GraphWorkQueue {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Map<MinecraftServer, Dispatcher> QUEUES = new WeakHashMap<>();

    private GraphWorkQueue() {}

    static void submit(ActiveGraph graph, String line, UUID ticket, int estimate, int bytes, Supplier<String> currentError,
                       Consumer<Compiler> execute, Consumer<String> refuse) {
        var player = graph.scope().player();
        var playerLevel = player.serverLevel();
        var level = graph.scope().level();
        var server = level.getServer();
        var connection = player.connection;
        if (connection == null) return;
        var context = context(graph.scope(), line);
        BooleanSupplier current = () -> player.connection == connection && player.serverLevel() == playerLevel
                && connection.getConnection().isConnected() && server.getPlayerList().getPlayer(player.getUUID()) == player;
        QUEUES.computeIfAbsent(server, key -> new Dispatcher(FactoryScheduler.workBudget(key)))
                .submit(context, player.getUUID(), player, ticket, estimate, bytes, server.getTickCount(), current,
                        currentError, execute, refuse);
    }

    static boolean admit(WorkBudgetGovernor governor, Context context, int estimate, Runnable execute) {
        // An oversized estimate requires a fresh compile lane. The one admitted operation may overrun it;
        // record the actual work and let the next owner use a fresh tick, never restart an admitted build.
        int reserved = Math.max(1, Math.min(estimate, governor.limits().compile()));
        try (var work = governor.work(context)) {
            if (!work.compile(reserved)) return false;
            try {
                execute.run();
                return true;
            } finally {
                work.releaseCompile(reserved);
            }
        }
    }

    static WorkBudgetGovernor budget(MinecraftServer server) {
        var governor = FactoryScheduler.workBudget(server);
        governor.beginTick(server.getTickCount());
        return governor;
    }

    static Context context(ServerLevel level, UUID owner, String line) {
        return context(level, owner, null, line);
    }

    static Context context(ServerLevel level, UUID owner, UUID controllerId, String line) {
        return new Context(owner, level.dimension().location().toString(), controllerId, line);
    }

    static Context context(ProbeScope scope, String line) {
        return context(scope.level(), scope.owner(), scope.hostId(), line);
    }

    static void tick(MinecraftServer server) {
        var backlog = QUEUES.get(server);
        if (backlog != null) backlog.pump(server.getTickCount());
    }

    static void drop(ServerPlayer player) {
        var backlog = QUEUES.get(player.serverLevel().getServer());
        if (backlog != null) backlog.entries.drop(player.getUUID(), player);
    }

    static void stop(MinecraftServer server) { QUEUES.remove(server); }

    static void refreshAfterReceipt(ServerPlayer player) {
        try {
            LiveLineNetwork.syncActive(player);
        } catch (RuntimeException unavailable) {
            LOGGER.debug("Unable to refresh after graph work", unavailable);
        }
    }

    static final class Dispatcher {
        private final GraphWorkBacklog entries = new GraphWorkBacklog();
        private final WorkBudgetGovernor governor;

        Dispatcher(WorkBudgetGovernor governor) { this.governor = governor; }

        void submit(Context context, Object connection, UUID ticket, int estimate, int bytes, int tick,
                    BooleanSupplier connected, Supplier<String> currentError, Consumer<Compiler> execute, Consumer<String> refuse) {
            submit(context, context.owner(), connection, ticket, estimate, bytes, tick, connected, currentError, execute, refuse);
        }

        void submit(Context context, UUID actor, Object connection, UUID ticket, int estimate, int bytes, int tick,
                    BooleanSupplier connected, Supplier<String> currentError, Consumer<Compiler> execute, Consumer<String> refuse) {
            if (!connected.getAsBoolean()) return;
            governor.beginTick(tick);
            var compiler = new Compiler(governor, context);
            Consumer<String> reply = error -> { if (connected.getAsBoolean()) refuse.accept(error); };
            entries.submit(new GraphWorkBacklog.Job(actor, ticket, connection, bytes,
                    () -> {
                        if (!connected.getAsBoolean()) return "stale";
                        try {
                            return currentError.get();
                        } catch (RuntimeException lostAuthority) {
                            LOGGER.debug("Unable to authorize graph work {}", ticket, lostAuthority);
                            return "denied";
                        }
                    }, action -> admit(governor, context, estimate, action), () -> {
                        try {
                            execute.accept(compiler);
                        } catch (RuntimeException unknown) {
                            LOGGER.warn("Unable to complete graph work receipt {}", ticket, unknown);
                            reply.accept("edit_reply_unknown");
                        }
                    }, reply), tick);
        }

        void pump(int tick) {
            governor.beginTick(tick);
            entries.pump(tick);
        }
    }

    record Target(ActiveGraph graph, Line line, UUID revision) {
        Target(ActiveGraph graph) { this(graph, graph.line(), graph.line().graphRevision); }

        String error(ActiveGraph now, String stale) {
            if (now == null || now.scope() == null) return "denied";
            if (!sameTarget(now) || !revision.equals(line.graphRevision)) return stale;
            return graph.scope().sameAuthority(now.scope()) ? null : "denied";
        }

        boolean sameTarget(ActiveGraph now) {
            return now != null && Objects.equals(LiveLineNetwork.token(graph), LiveLineNetwork.token(now))
                    && Objects.equals(graph.selectionId(), now.selectionId())
                    && now.data() == graph.data() && now.owner() == graph.owner() && now.line() == line;
        }
    }

    record Compiler(WorkBudgetGovernor governor, Context context) {
        static final Compiler DIRECT = new Compiler(null, null);

        <T> T prepare(String line, Function<CompileBudget, T> operation) {
            return prepare(line, CompileBudget.candidate(), operation);
        }

        <T> T prepare(String line, CompileBudget budget, Function<CompileBudget, T> operation) {
            if (governor == null) return operation.apply(budget);
            try (var work = governor.work(new Context(context.owner(), context.dimension(), context.controllerId(), line))) {
                work.recordCompile(0); // Attribute the elapsed preparation to this graph, not the active canvas of a batch.
                long before = budget.used();
                try {
                    return operation.apply(budget);
                } finally {
                    work.recordCompile(Math.toIntExact(budget.used() - before));
                }
            }
        }
    }

    static int estimate(DagGraph graph) {
        long nodes = graph.nodes().size();
        long units = 64 + 112 * nodes + 70L * graph.edges().size() + 8L * graph.ports().size()
                + 64L * graph.policies().size() + 8L * graph.layout().size() + nodes * ((nodes + 63) / 64)
                + 2 * graph.materialRuleWork();
        return (int) Math.min(Integer.MAX_VALUE, units);
    }

    static long geometry(DagGraph graph) {
        return (long) graph.nodes().size() + graph.edges().size() + graph.ports().size();
    }

    static long publicationUnits(DagGraph graph) {
        return geometry(graph) + graph.materialRuleWork();
    }

    static DagLineState prepareState(CompileBudget budget, DagGraph graph, Map<Integer, DagLineState.Device> devices,
                                     Map<Integer, Map<Integer, DagLineState.Device>> members) {
        budget.reserve(4 * geometry(graph) + (long) members.size() * ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE);
        return new DagLineState(graph, devices, members);
    }
}
