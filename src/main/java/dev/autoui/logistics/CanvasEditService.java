package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagGraphEditing.Refused;
import dev.autoui.logistics.CanvasGraphEdits.Configuration;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineService.Readiness;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

import static dev.autoui.logistics.LineRequestLimits.Lane.GRAPH_WRITE;
import static dev.autoui.logistics.LineRequestLimits.Lane.RUN_STOP;
import static dev.autoui.logistics.productivity.CanvasEditNetwork.HISTORY_LIMIT;

/** Server validation and bounded proof of which graph configurations this connection may restore. */
final class CanvasEditService {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private CanvasEditService() {}

    static DagNetwork.Reply jump(ServerPlayer player, DagNetwork.JumpRequest request) {
        if (request == null || !request.valid()) return DagLineView.emptyReply("invalid");
        var current = ControllerAccess.activeGraph(player);
        var error = current.targetError(request.expectedLine());
        if (error != null) return DagLineView.emptyReply(error);
        var scope = current.scope();
        var owned = current.owner();
        var target = owned.byId(request.peerLine());
        var source = current.line();
        var base = source.graphRevision;
        var targetRevision = target == null ? null : target.graphRevision;
        if (target == null || DagHandoffView.links(scope, owned, current.line(), request.node()).stream().noneMatch(link ->
                link.endpoint().line() == target && link.endpoint().node() == request.peerNode())) {
            return DagLineView.emptyReply("denied");
        }
        var checked = ControllerAccess.activeGraph(player);
        if (!scope.sameAuthority(checked.scope())) return DagLineView.emptyReply("denied");
        if (checked.data() != current.data() || checked.owner() != owned || checked.line() != source
                || !base.equals(checked.line().graphRevision) || owned.byId(target.id) != target
                || !targetRevision.equals(target.graphRevision)) return DagLineView.emptyReply("stale");
        LiveLineService.selectLine(current.data(), owned, target.id);
        // Selection deliberately rotates the target revision. Guard the reply with that new revision.
        var allowed = PagedNetwork.graphGuard(player, target.id, target.graphRevision);
        DagNetwork.Reply reply;
        try {
            reply = DagLineView.reply(scope, owned, target, "ok", LiveLineService.readiness(scope, target), request.peerNode());
        } catch (RuntimeException unavailable) {
            reply = DagLineView.compactReply(target, "ok", GraphState.UNAVAILABLE);
        }
        return allowed.getAsBoolean() ? reply : DagLineView.emptyReply("stale");
    }

    static Result handle(ServerPlayer player, Request request) {
        var error = admissionError(player, request);
        return error == null ? apply(player, request) : failure(request.ticket(), error);
    }

    private static String admissionError(ServerPlayer player, Request request) {
        return admissionError(player, request, GRAPH_WRITE);
    }

    private static String admissionError(ServerPlayer player, Request request, LineRequestLimits.Lane lane) {
        if (!LineRequestLimits.admit(player, lane)) return "throttled";
        if (request.change() instanceof Apply apply && switch (apply.operation().op()) {
            case ADD_NODE, ADD_MEMBER -> true;
            default -> false;
        }) return "denied";
        return null;
    }

    static void enqueue(ServerPlayer player, Request request) {
        var lane = request.change() instanceof Run run && !run.start() ? RUN_STOP : GRAPH_WRITE;
        var error = admissionError(player, request, lane);
        if (error != null) {
            PagedNetwork.sendEdit(player, failure(request.ticket(), error));
            return;
        }
        if (request.change() instanceof Run run) {
            var result = run(player, request.ticket(), run);
            PagedNetwork.sendEdit(player, result);
            LiveLineNetwork.syncActive(player);
            return;
        }
        if (request.change() instanceof Copy) {
            PagedNetwork.sendEdit(player, apply(player, request));
            return;
        }
        boolean usesHeld = request.change() instanceof Apply apply && apply.operation().op() == DagNetwork.Op.SET_HELD;
        enqueue(player, request.ticket(), request.change() instanceof Restore, usesHeld,
                compiler -> deliver(player, apply(player, request, compiler), true));
    }

    static void enqueue(ServerPlayer player, Ticket ticket, boolean restore, boolean usesHeld,
                        Consumer<GraphWorkQueue.Compiler> execute) {
        var graph = ControllerAccess.activeGraph(player);
        var error = graph.targetError(ticket.line());
        if (error != null) {
            PagedNetwork.sendEdit(player, failure(ticket, error));
            return;
        }
        var target = new GraphWorkQueue.Target(graph);
        if (!target.revision().equals(ticket.expectedRevision())) {
            PagedNetwork.sendEdit(player, new Result(ticket.id(),
                    DagLineView.compactReply(target.line(), "edit_conflict", GraphState.PENDING), null, null));
            return;
        }
        var held = usesHeld ? player.getMainHandItem().copy() : null;
        int estimate = restore ? Integer.MAX_VALUE : GraphWorkQueue.estimate(target.line().dag.graph);
        GraphWorkQueue.submit(player, ticket.line(), ticket.id(), estimate, 0, () -> {
            var changed = target.error(ControllerAccess.activeGraph(player), "edit_conflict");
            if (changed != null) return changed;
            return held != null && !ItemStack.matches(held, player.getMainHandItem()) ? "filter_sample_changed" : null;
        }, execute, diagnostic -> PagedNetwork.sendEdit(player, failure(ticket, diagnostic)));
    }

    static void deliver(ServerPlayer player, Result result, boolean refresh) {
        PagedNetwork.sendEdit(player, result);
        if (refresh && result.applied()) GraphWorkQueue.refreshAfterReceipt(player);
    }

    static Result apply(ServerPlayer player, Request request) {
        return apply(player, request, GraphWorkQueue.Compiler.DIRECT);
    }

    static Result apply(ServerPlayer player, Request request, GraphWorkQueue.Compiler compiler) {
        return transact(player, request.ticket(), tx -> switch (request.change()) {
            case Run run -> {
                if (run.start()) {
                    var graph = tx.line().dag;
                    var ready = LiveLineService.start(tx.scope(), tx.data(), tx.line());
                    if (!ready.runnable()) requireCurrent(tx, graph);
                    yield tx.project(ready.diagnostic(), ready, null);
                }
                LiveLineService.stop(tx.data(), tx.line());
                yield tx.reply("ok", null, null);
            }
            case Copy copy -> {
                if (!tx.line().dag.valid()) throw new Refused("invalid");
                yield tx.reply("ok", null, tx.session().copy(CanvasGraphEdits.edge(tx.line().dag, copy.edge())));
            }
            default -> tx.editReply(edit(tx, request.change(), compiler));
        });
    }

    private static Result run(ServerPlayer player, Ticket ticket, Run run) {
        var target = ControllerAccess.activeGraph(player);
        var error = target.targetError(ticket.line());
        if (error != null) return failure(ticket, error);
        var line = target.line();
        if (!line.graphRevision.equals(ticket.expectedRevision())) {
            return new Result(ticket.id(), DagLineView.compactReply(line, "edit_conflict", GraphState.PENDING), null, null);
        }
        if (run.start()) {
            var server = target.scope().level().getServer();
            var diagnostic = DagStart.request(target, FactoryScheduler.workBudget(server), server.getTickCount(),
                    LiveLineNetwork.canWaitForStart(player), result -> LiveLineNetwork.finishStart(player, result));
            if (!target.scope().sameAuthority(ControllerAccess.activeGraph(player).scope())) return failure(ticket, "denied");
            if (!ticket.expectedRevision().equals(line.graphRevision) || target.owner().active() != line) {
                return failure(ticket, "edit_conflict");
            }
            return new Result(ticket.id(), DagLineView.compactReply(line, diagnostic, GraphState.PENDING), null, null);
        }
        LiveLineService.stop(target.data(), line);
        return new Result(ticket.id(), DagLineView.compactReply(line, "ok", GraphState.PENDING), null, null);
    }

    /** Feature-specific packets use the same guards, pause behavior and history as native canvas edits. */
    static Result applyExternal(ServerPlayer player, Ticket ticket, Mutation mutation) {
        return applyExternal(player, ticket, GraphWorkQueue.Compiler.DIRECT,
                (scope, current, profile, budget) -> mutation.build(scope, current, profile));
    }

    static Result applyExternal(ServerPlayer player, Ticket ticket, GraphWorkQueue.Compiler compiler, Preparation mutation) {
        return transact(player, ticket, tx -> tx.editReply(commit(tx, -1, compiler, mutation)));
    }

    interface Mutation {
        DagLineState build(ProbeScope scope, DagLineState current, ExecutionProfile profile);
    }

    interface Preparation {
        DagLineState build(ProbeScope scope, DagLineState current, ExecutionProfile profile, CompileBudget budget);
    }

    private record Transaction(Ticket ticket, ProbeScope scope, LiveLineData data, PlayerLines owner, Line line, Session session) {
        Result reply(String diagnostic, Step step, UUID clipboard) {
            return finish(DagLineView.compactReply(line, diagnostic, GraphState.PENDING), step, clipboard);
        }

        Result editReply(Step step) {
            return !ticket.expectedRevision().equals(line.graphRevision) ? project("ok", Readiness.READY, step)
                    : reply("ok", step, null);
        }

        private Result project(String diagnostic, Readiness readiness, Step step) {
            var view = DagLineView.compactReply(line, diagnostic, GraphState.PENDING);
            if (DagLineView.inlineReceipt(line)) {
                try {
                    view = DagLineView.reply(scope, owner, line, diagnostic, readiness, -1);
                } catch (RuntimeException projectionFailed) {
                    // A projection failure cannot change an already committed outcome.
                }
            }
            return finish(view, step, null);
        }

        private Result finish(DagNetwork.Reply view, Step step, UUID clipboard) {
            var unavailable = changedTarget(this);
            if (unavailable != null || !view.revision().equals(line.graphRevision)) {
                return failure(ticket, "ok".equals(view.diagnostic()) ? "edit_applied_refresh"
                        : unavailable == null ? "edit_conflict" : unavailable);
            }
            return new Result(ticket.id(), view, step, clipboard);
        }
    }

    private static Result transact(ServerPlayer player, Ticket ticket, Function<Transaction, Result> operation) {
        var target = ControllerAccess.activeGraph(player);
        var error = target.targetError(ticket.line());
        if (error != null) return failure(ticket, error);
        var line = target.line();
        if (!line.graphRevision.equals(ticket.expectedRevision())) {
            return new Result(ticket.id(), DagLineView.compactReply(line, "edit_conflict", GraphState.PENDING), null, null);
        }
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        session.observe(line, target.scope().level().dimension());
        var tx = new Transaction(ticket, target.scope(), target.data(), target.owner(), line, session);
        try {
            if (line.dag.dispatching) throw new Refused("edit_conflict");
            return operation.apply(tx);
        } catch (RuntimeException rejected) {
            String unavailable = changedTarget(tx);
            return unavailable == null ? tx.reply(editFailure(rejected), null, null) : failure(ticket, unavailable);
        }
    }

    private static Step edit(Transaction tx, Change change, GraphWorkQueue.Compiler compiler) {
        var session = tx.session();
        int checkpoint = change instanceof Restore restore ? session.neighbor(restore.checkpoint()) : -1;
        return commit(tx, checkpoint, compiler, (scope, current, profile, budget) -> switch (change) {
            case Apply apply -> DagGraphEditing.edit(scope, scope.player(), current, apply.operation(), profile, budget);
            case Move move -> CanvasGraphEdits.move(current, profile, move.node(), move.position(), budget);
            case AutoLayout ignored -> CanvasGraphEdits.autoLayout(current, profile, budget);
            case Paste paste -> CanvasGraphEdits.paste(scope, current, profile, paste.edge(), session.clipboard(paste.clipboard()), budget);
            case Restore ignored -> CanvasGraphEdits.restore(scope, current, profile, session.path.get(checkpoint).configuration(), budget);
            default -> throw new Refused("invalid");
        });
    }

    private static Step commit(Transaction tx, int checkpoint, GraphWorkQueue.Compiler compiler, Preparation mutation) {
        return compiler.prepare(tx.line().id, budget -> commit(tx, checkpoint, mutation, budget));
    }

    private static Step commit(Transaction tx, int checkpoint, Preparation mutation, CompileBudget budget) {
        var line = tx.line();
        var current = line.dag;
        if (current.invalidTransit != null) throw new Refused("held");
        if (!current.valid()) throw new Refused("invalid");
        var next = mutation.build(tx.scope(), current, line.profile, budget);
        requireCurrent(tx, current);
        if (next == current) return null;
        budget.reserve(GraphWorkQueue.geometry(current.graph) + GraphWorkQueue.publicationUnits(next.graph));
        if (checkpoint == -1 && next.valid() && next.invalidTransit == null && next.pendingCount() == 0
                && current.graph.equals(next.graph) && current.devices.equals(next.devices) && current.members.equals(next.members)) {
            return null;
        }
        validateRegisteredBindings(tx.data(), current, next);
        LiveLineService.editGraph(tx.data(), line, current, next, budget::checkpoint);
        var session = tx.session();
        session.revision = line.graphRevision;
        if (checkpoint != -1) {
            session.cursor = checkpoint;
            return null;
        }
        return session.remember(current, next);
    }

    private static void requireCurrent(Transaction tx, DagLineState expected) {
        // Material and capability checks can run callbacks. Reacquire authority and compare the base after them.
        var unavailable = changedTarget(tx);
        if (unavailable != null) throw new Refused(unavailable);
        if (tx.line().dag != expected || !tx.line().graphRevision.equals(tx.ticket().expectedRevision())) {
            throw new Refused("edit_conflict");
        }
    }

    private static String changedTarget(Transaction tx) {
        var target = ControllerAccess.activeGraph(tx.scope().player());
        if (!tx.scope().sameAuthority(target.scope())) return "denied";
        return target.data() != tx.data() || target.owner() != tx.owner() || target.line() != tx.line()
                ? "edit_conflict" : null;
    }

    // Only registrar operations can change registered slots or claim their world positions.
    static void validateRegisteredBindings(LiveLineData data, DagLineState current, DagLineState next) {
        if (!RegistrarGraphEdits.retainsRegisteredSlots(current, next)) throw new Refused("denied");
        RegistrarGraphEdits.forEach(next, (slot, binding) -> {
            if (binding.deviceId() != null
                    ? !binding.equals(current.device(slot.node(), slot.member()))
                        || !RegistrarGraphEdits.modes(current, slot.node()).equals(RegistrarGraphEdits.modes(next, slot.node()))
                    : data.registrar.at(binding.pos()) != null) {
                throw new Refused("denied");
            }
        });
    }

    private static String editFailure(RuntimeException failure) {
        if (failure instanceof Refused) return failure.getMessage();
        if (failure instanceof DagGraph.CompileLimitExceeded) return "compile_budget";
        if (failure instanceof DagGraphCodec.StorageLimitExceeded) return "limit";
        if (!(failure instanceof IllegalArgumentException)) return "unavailable";
        String reason = failure.getMessage();
        return reason != null && reason.startsWith("Cycle rejected") ? "cycle"
                : reason != null && reason.contains("exceeds limit") ? "limit" : "invalid";
    }

    static Result failure(Ticket ticket, String diagnostic) {
        return new Result(ticket.id(), DagLineView.emptyReply(diagnostic), null, null);
    }

    static void clear(ServerPlayer player) { SESSIONS.remove(player); }

    private record Checkpoint(UUID id, Configuration configuration) {
        Checkpoint(DagLineState dag) { this(UUID.randomUUID(), new Configuration(dag)); }
    }

    private static final class Session {
        private final ArrayList<Checkpoint> path = new ArrayList<>(HISTORY_LIMIT + 1);
        private Line line;
        private UUID revision, clipboardId;
        private ResourceKey<Level> dimension;
        private Edge clipboard;
        private int cursor;

        void observe(Line active, ResourceKey<Level> currentDimension) {
            if (line == active && active.graphRevision.equals(revision) && currentDimension.equals(dimension)) return;
            path.clear();
            clipboard = null;
            clipboardId = null;
            cursor = 0;
            line = active;
            revision = active.graphRevision;
            dimension = currentDimension;
        }

        Step remember(DagLineState before, DagLineState after) {
            if (path.isEmpty()) path.add(new Checkpoint(before));
            path.subList(cursor + 1, path.size()).clear();
            var previous = path.getLast();
            var next = new Checkpoint(after);
            if (path.size() > HISTORY_LIMIT) path.removeFirst();
            path.add(next);
            cursor = path.size() - 1;
            return new Step(previous.id(), next.id());
        }

        int neighbor(UUID id) {
            if (cursor > 0 && path.get(cursor - 1).id().equals(id)) return cursor - 1;
            if (cursor + 1 < path.size() && path.get(cursor + 1).id().equals(id)) return cursor + 1;
            throw new Refused("edit_conflict");
        }

        UUID copy(Edge edge) {
            clipboard = edge;
            return clipboardId = UUID.randomUUID();
        }

        Edge clipboard(UUID id) {
            if (!id.equals(clipboardId)) throw new Refused("clipboard_stale");
            return clipboard;
        }
    }
}
