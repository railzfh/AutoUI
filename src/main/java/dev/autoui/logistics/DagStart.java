package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.WorkBudgetGovernor.Work;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.util.function.Consumer;

/** An explicit Start, bound to the selected graph and connection that requested it. */
final class DagStart {
    static final String WAITING = "resume_pending";
    private static final int INLINE_PAIRS = 4, MAX_WAIT_TICKS = 20 * 60;
    private final GraphWorkQueue.Target target;
    private final DagLineState dag;
    private final DagResume cursor;
    private final FactoryController.Entity controller;
    private final ServerGamePacketListenerImpl connection;
    private final boolean autoResume;
    private final long submitted;
    private final Consumer<String> complete;

    private DagStart(ActiveGraph graph, long tick, Consumer<String> complete) {
        this.target = new GraphWorkQueue.Target(graph);
        this.dag = graph.line().dag;
        this.cursor = new DagResume(graph.line());
        this.controller = FactoryController.loaded(graph.scope().level(), graph.owner().controllerPos);
        this.connection = graph.scope().player().connection;
        this.autoResume = graph.line().autoResume;
        this.submitted = tick;
        this.complete = complete;
    }

    static String request(ActiveGraph target, WorkBudgetGovernor governor, long tick, boolean allowWait,
                          Consumer<String> complete) {
        var line = target.line();
        var blocked = LiveLineService.structuralBlocker(target.scope(), line);
        if (blocked != null) return blocked.diagnostic();
        if (line.dag.dispatching) return "edit_conflict";
        if (line.running) return "ok";
        if (line.start != null) return allowWait ? WAITING : "graph_busy";
        var start = new DagStart(target, tick, complete);
        line.start = start;
        String result = null;
        if (line.dag.ordered.size() <= INLINE_PAIRS) {
            governor.beginTick(tick);
            var scope = target.scope();
            try (var work = governor.work(GraphWorkQueue.context(scope.level(), scope.owner(), line.id))) {
                if (work.maintenance(1)) result = start.advance(scope, work, tick, 2 * INLINE_PAIRS);
            }
        }
        if (result != null || !allowWait) {
            if (line.start == start) line.start = null;
            return result != null ? result : "graph_busy";
        }
        return WAITING;
    }

    void tick(ProbeScope scope, Work work, long tick, int quantum) {
        var result = advance(scope, work, tick, quantum);
        var line = target.line();
        if (result != null && line.start == this) {
            line.start = null;
            if (line.running) line.nextTurn = tick;
            complete.accept(result);
        }
    }

    private String advance(ProbeScope scope, Work work, long tick, int quantum) {
        String error = error(scope);
        if (error != null) return error;
        if (tick - submitted >= MAX_WAIT_TICKS) return "graph_busy";
        var line = target.line();
        var ready = cursor.probe(scope, line, work, quantum, this::current);
        // Reacquire the real player's authority after the last third-party callback.
        error = error(scope);
        if (error != null) return error;
        if (ready == null) return null;
        if (ready.runnable()) LiveLineService.publishStart(target.graph().data(), line);
        return ready.diagnostic();
    }

    private String error(ProbeScope scope) {
        var original = target.graph();
        var player = original.scope().player();
        if (!original.scope().sameAuthority(scope) || player.serverLevel() != scope.level()) return "denied";
        if (player.connection != connection || connection != null && (!connection.getConnection().isConnected()
                || scope.level().getServer().getPlayerList().getPlayer(player.getUUID()) != player)) return "denied";
        String error = target.error(ControllerAccess.activeGraph(player), "edit_conflict");
        if (error != null) return error;
        if (FactoryController.loaded(scope.level(), original.owner().controllerPos) != controller) return "denied";
        if (target.line().start != this) return "edit_conflict";
        return current() ? null : "edit_conflict";
    }

    private boolean current() {
        var line = target.line();
        var owner = target.graph().owner();
        return line.start == this && line.dag == dag && target.revision().equals(line.graphRevision)
                && line.autoResume == autoResume && owner.active() == line
                && target.graph().scope().level() == target.graph().scope().player().serverLevel()
                && ControllerAccess.canAct(target.graph().scope().player());
    }

    static void reject(Line line, String error) {
        var start = line.start;
        line.start = null;
        if (start != null) start.complete.accept(error);
    }
}
