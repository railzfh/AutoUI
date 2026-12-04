package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

import static dev.autoui.logistics.DagLineView.reply;

/** The server-thread lifecycle for a line's graph and its run intent. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineService {
    private static final Map<ServerPlayer, Integer> WRITES = new WeakHashMap<>(), SYNCS = new WeakHashMap<>(),
            GRAPH_WRITES = new WeakHashMap<>(), GRAPH_READS = new WeakHashMap<>();

    private LiveLineService() {}

    public static boolean allowed(ServerPlayer player) {
        return ControllerAccess.denial(player, ControllerAccess.position(player)) == null;
    }

    static boolean acceptRequest(ServerPlayer player, boolean sync) {
        if (!supportsSnapshot(player) || !admit(player, sync ? SYNCS : WRITES, sync ? 10 : 2)) return false;
        var anchor = ControllerAccess.position(player);
        var denial = ControllerAccess.denial(player, anchor);
        if (denial == null) return true;
        if (!sync) feedback(player, denial);
        var reason = ControllerAccess.canAct(player) ? BlockingReason.CONTROLLER_REQUIRED : BlockingReason.UNAUTHORIZED;
        PacketDistributor.sendToPlayer(player, Snapshot.empty(reason, anchor));
        return false;
    }

    private static boolean supportsSnapshot(ServerPlayer player) {
        return player.connection != null && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id());
    }

    private static boolean admit(ServerPlayer player, Map<ServerPlayer, Integer> attempts, int interval) {
        int tick = player.serverLevel().getServer().getTickCount();
        var last = attempts.get(player);
        if (last != null && tick - last < interval) return false;
        attempts.put(player, tick);
        return true;
    }

    static void handle(ServerPlayer player, Action action, String expectedLine) {
        if (!acceptRequest(player, action == Action.SYNC)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        var line = owned.active();
        if (action != Action.SYNC && !line.id.equals(expectedLine)) {
            feedback(player, "line_changed");
            sendSnapshot(player, owned);
            return;
        }
        switch (action) {
            case SYNC -> { }
            case PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE -> feedback(player, manageLine(data, owned, action));
            case START -> {
                var ready = start(ControllerAccess.graph(player, owned.controllerPos), data, line);
                if (!ready.runnable()) player.displayClientMessage(Component.translatable("autoui.dag.status." + ready.diagnostic()), true);
            }
            case STOP -> stop(data, line);
            case TOGGLE_AUTO_RESUME -> feedback(player, toggleAutoResume(player, data, expectedLine));
            case RECOVER -> {
                if (!line.running && line.hasPendingItems()) {
                    recover(player, data, line);
                    feedback(player, line.hasPendingItems() ? "recovery_failed" : "recovered");
                }
            }
        }
        sendSnapshot(player, owned);
    }

    static void handleRename(ServerPlayer player, String expectedLine, String name) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        feedback(player, renameLine(data, owned, expectedLine, name));
        sendSnapshot(player, owned);
    }

    static String renameLine(LiveLineData data, PlayerLines owned, String expectedLine, String name) {
        var line = owned.active();
        if (!line.id.equals(expectedLine)) return "line_changed";
        var clean = LineSelection.cleanName(name);
        if (clean.isEmpty()) return "line_name_empty";
        if (!line.name.equals(clean)) {
            line.name = clean;
            data.setDirty();
        }
        return null;
    }

    static void handleSelect(ServerPlayer player, String lineId) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        feedback(player, selectLine(data, owned, lineId));
        sendSnapshot(player, owned);
    }

    static String selectLine(LiveLineData data, PlayerLines owned, String lineId) {
        if (owned.active().id.equals(lineId)) return null;
        if (!owned.select(lineId)) return "line_changed";
        owned.active().telemetry.reset();
        data.setDirty();
        return null;
    }

    static String manageLine(LiveLineData data, PlayerLines owned, Action action) {
        return switch (action) {
            case PREV_LINE, NEXT_LINE -> {
                if (owned.size() > 1) {
                    owned.selectRelative(action == Action.PREV_LINE ? -1 : 1);
                    owned.active().telemetry.reset();
                    data.setDirty();
                }
                yield null;
            }
            case CREATE_LINE -> {
                if (!owned.create()) yield "line_full";
                data.setDirty();
                yield "line_created";
            }
            case DELETE_LINE -> {
                var line = owned.active();
                if (owned.size() <= 1) yield "line_last";
                if (line.running) yield "line_running";
                if (line.hasPendingItems()) yield "pending";
                owned.deleteActive();
                owned.active().telemetry.reset();
                data.setDirty();
                yield "line_deleted";
            }
            default -> throw new IllegalArgumentException("Not a line management action: " + action);
        };
    }

    static String toggleAutoResume(ServerPlayer player, LiveLineData data, String expectedLine) {
        var owned = data.findLines(player.getUUID());
        if (owned == null || !owned.active().id.equals(expectedLine)) return "line_changed";
        var line = owned.active();
        if (!line.autoResume && !ControllerAccess.available(player.serverLevel(), player, owned.controllerPos)) {
            return "controller_required";
        }
        line.autoResume = !line.autoResume;
        if (!line.autoResume) line.desiredRunning = line.running;
        data.setDirty();
        return null;
    }

    record Readiness(BlockingReason reason, int node, int edge) {
        private static final Readiness READY = new Readiness(BlockingReason.NONE, -1, -1);

        Readiness(BlockingReason reason) { this(reason, -1, -1); }
        boolean runnable() { return reason == BlockingReason.NONE; }

        String diagnostic() {
            return switch (reason) {
                case NONE -> "ok";
                case CONTROLLER_REQUIRED -> "controller_required";
                case UNAUTHORIZED, INACCESSIBLE -> "denied";
                case UNLOADED, MISSING -> "unavailable";
                case EMPTY_GRAPH, INVALID_GRAPH, NO_ENABLED_EDGE, EDGE_FAULT -> "invalid";
            };
        }
    }

    static Readiness readiness(ProbeScope scope, Line line) {
        if (scope == null || line.autoResume && !scope.anchored() || scope.anchored() && !scope.anchorAvailable()) {
            return new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        }
        var dag = line.dag;
        if (!dag.valid()) return new Readiness(BlockingReason.INVALID_GRAPH);
        if (dag.ordered.isEmpty()) return new Readiness(BlockingReason.EMPTY_GRAPH);
        int lossEdge = dag.lossEdge();
        if (lossEdge >= 0) return new Readiness(BlockingReason.EDGE_FAULT, -1, lossEdge);
        if (line.profile.maxEdgeAttempts() == 0) {
            return new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id());
        }
        Readiness first = null;
        for (var edge : dag.ordered) {
            if (!edge.enabled() || DagDispatch.budget(line.profile, edge.type()) == 0) continue;
            var result = checkEdge(scope, dag, edge);
            if (result.runnable()) return result;
            if (first == null) first = result;
        }
        return first == null ? new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id()) : first;
    }

    static Readiness checkEdge(ProbeScope scope, DagLineState dag, Edge edge) {
        var transit = dag.transit.get(edge.id());
        if (transit != null && transit.fault != null) return new Readiness(BlockingReason.EDGE_FAULT, -1, edge.id());
        boolean escrow = transit != null && !transit.pending.isEmpty();
        boolean array = dag.members.containsKey(edge.from()) || dag.members.containsKey(edge.to());
        var sources = escrow ? null : readyPorts(scope, dag, edge, true, false);
        var targets = readyPorts(scope, dag, edge, false, (array || escrow) && edge.role() == EdgeRole.FEEDBACK);
        if (sources != null && sources.ports().isEmpty()) return blocked(sources.firstFailure(), edge.from(), edge.id());
        if (targets.ports().isEmpty()) return blocked(targets.firstFailure(), edge.to(), edge.id());
        if (!escrow && !hasPair(scope, sources.ports(), targets.ports(), array)) {
            return blocked(Availability.INACCESSIBLE, edge.to(), edge.id());
        }
        if (!escrow && !array && edge.role() == EdgeRole.FEEDBACK) {
            try {
                if (!BufferCapacity.feedbackEligible(scope, edge, sources.ports().getFirst(), targets.ports().getFirst())) {
                    return blocked(Availability.MISSING, edge.to(), edge.id());
                }
            } catch (RuntimeException unusableCapability) {
                return blocked(Availability.MISSING, edge.to(), edge.id());
            }
        }
        if (edge.relay() != DagGraph.NO_RELAY) {
            // Power level is a runtime gate, not a condition for starting the line.
            try {
                var status = DagDeviceAccess.relayAvailability(scope, dag.devices.get(edge.relay()));
                dag.observeMember(edge.relay(), 0, status);
                if (status != Availability.AVAILABLE) return blocked(status, edge.relay(), edge.id());
            } catch (RuntimeException unusableRelay) {
                dag.memberFault(edge.relay(), 0, edge.id(), true);
                return blocked(Availability.MISSING, edge.relay(), edge.id());
            }
        }
        return Readiness.READY;
    }

    private record ReadyPorts(List<DagDeviceAccess.Port> ports, Availability firstFailure) {}

    private static ReadyPorts readyPorts(ProbeScope scope, DagLineState dag, Edge edge, boolean output, boolean needsBuffer) {
        int node = output ? edge.from() : edge.to();
        var ports = new ArrayList<DagDeviceAccess.Port>();
        Availability first = null;
        for (int member : dag.memberIds(node)) {
            var port = DagDeviceAccess.probeMember(scope, dag, edge, output, member);
            var status = port.status();
            if (status == Availability.AVAILABLE) {
                try {
                    if (edge.type() == MediaType.ENERGY && port.handler() instanceof IEnergyStorage energy
                            && !(output ? energy.canExtract() : energy.canReceive())
                            || needsBuffer && !BufferCapacity.present(edge.type(), port.handler())) {
                        status = Availability.MISSING;
                        dag.observeMember(node, member, status);
                    }
                } catch (RuntimeException unusableCapability) {
                    status = Availability.MISSING;
                    dag.memberFault(node, member, edge.id(), true);
                }
            }
            if (status == Availability.AVAILABLE) ports.add(port);
            else if (first == null) first = status;
        }
        return new ReadyPorts(ports, first);
    }

    private static boolean hasPair(ProbeScope scope, List<DagDeviceAccess.Port> sources,
                                   List<DagDeviceAccess.Port> targets, boolean array) {
        // At most sixteen cached ports per side; pairing never probes the world again.
        for (var from : sources) {
            for (var to : targets) {
                if (DagDeviceAccess.canPair(scope, from, to, array)) return true;
            }
        }
        return false;
    }

    static Readiness checkEdge(ProbeScope scope, Map<Integer, Device> devices, Edge edge) {
        int node = edge.from();
        try {
            var from = DagDeviceAccess.port(scope, devices, edge, true);
            if (from.status() != Availability.AVAILABLE) return blocked(from.status(), node, edge.id());
            if (edge.type() == MediaType.ENERGY && !((IEnergyStorage) from.handler()).canExtract())
                return blocked(Availability.MISSING, node, edge.id());
            node = edge.to();
            var to = DagDeviceAccess.port(scope, devices, edge, false);
            if (to.status() != Availability.AVAILABLE) return blocked(to.status(), node, edge.id());
            if (edge.type() == MediaType.ENERGY && !((IEnergyStorage) to.handler()).canReceive())
                return blocked(Availability.MISSING, node, edge.id());
            if (!DagDeviceAccess.canPair(scope, from, to, false)) return blocked(Availability.INACCESSIBLE, node, edge.id());
            if (edge.role() == EdgeRole.FEEDBACK && !BufferCapacity.feedbackEligible(scope, edge, from, to))
                return blocked(Availability.MISSING, node, edge.id());
            if (edge.relay() != DagGraph.NO_RELAY) {
                // A relay may be unpowered when a line starts. Only inaccessible or missing relays block readiness.
                node = edge.relay();
                var status = DagDeviceAccess.relayAvailability(scope, devices.get(node));
                if (status != Availability.AVAILABLE) return blocked(status, node, edge.id());
            }
        } catch (RuntimeException unusableCapability) {
            return blocked(Availability.MISSING, node, edge.id());
        }
        return Readiness.READY;
    }

    private static Readiness blocked(Availability status, int node, int edge) {
        var reason = switch (status) {
            case UNLOADED -> BlockingReason.UNLOADED;
            case INACCESSIBLE -> BlockingReason.INACCESSIBLE;
            default -> BlockingReason.MISSING;
        };
        return new Readiness(reason, node, edge);
    }

    static Readiness start(ProbeScope scope, LiveLineData data, Line line) {
        var ready = readiness(scope, line);
        if (!ready.runnable() || line.running) return ready;
        resetMoves(line);
        line.running = line.desiredRunning = true;
        if (line.autoResume) data.setDirty();
        return ready;
    }

    static void stop(LiveLineData data, Line line) {
        if (line.autoResume && line.desiredRunning) data.setDirty();
        line.running = line.desiredRunning = false;
        resetMoves(line);
    }

    private static void resetMoves(Line line) {
        line.dag.resetBackoff();
        for (var transit : line.dag.transit.values()) {
            transit.state = "waiting";
            transit.moved = 0;
        }
    }

    static void pause(LiveLineData data, PlayerLines owned, boolean keepResume) {
        for (var line : owned.all()) {
            if (keepResume && line.autoResume) continue;
            stop(data, line);
            line.releaseTiming();
        }
    }

    static void replaceGraph(LiveLineData data, Line line, DagLineState candidate) {
        publishGraph(data, line, candidate);
    }

    private static void publishGraph(LiveLineData data, Line line, DagLineState candidate) {
        Objects.requireNonNull(candidate);
        if (!candidate.valid() || candidate.pendingCount() > 0 || line.hasPendingItems()) {
            throw new IllegalArgumentException("Graph replacement would discard invalid or held state");
        }
        candidate.graph.validate(line.profile);
        stop(data, line);
        line.installGraph(candidate);
        line.telemetry.reset();
        line.releaseTiming();
        data.setDirty();
    }

    static boolean recover(ServerPlayer player, LiveLineData data, Line line) {
        var owned = data.findLines(player.getUUID());
        if (line.running || owned == null || owned.active() != line || ControllerAccess.graph(player, owned.controllerPos) == null) {
            return false;
        }
        boolean recovered = false;
        for (var transit : line.dag.transit.values()) {
            if (transit.pending.isEmpty()) continue;
            var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), transit.pending.copy());
            entity.setTarget(player.getUUID());
            if (player.serverLevel().addFreshEntity(entity)) {
                transit.pending = ItemStack.EMPTY;
                recovered = true;
            }
        }
        if (recovered) {
            stop(data, line);
            data.setDirty();
        }
        return recovered;
    }

    static Reply handleGraph(ServerPlayer player, Request request) {
        if (request == null || request.op() != Op.READ || !request.valid()) return emptyReply("invalid");
        if (!admit(player, GRAPH_READS, 10)) return emptyReply("throttled");
        return applyGraph(player, request);
    }

    static Reply applyGraph(ServerPlayer player, Request request) {
        if (request == null || !request.valid()) return emptyReply("invalid");
        var data = LiveLineData.get(player.serverLevel());
        var owner = data.findLines(player.getUUID());
        var scope = ControllerAccess.graph(player, owner == null ? null : owner.controllerPos);
        if (scope == null) return emptyReply("denied");
        if (owner == null || !owner.active().id.equals(request.expectedLine())) return emptyReply("stale");
        var line = owner.active();
        if (request.op() == Op.READ) return reply(scope, owner, line, line.dag.valid() ? "ok" : "invalid", readiness(scope, line), -1);
        if (request.op() == Op.TOGGLE_LINE) {
            if (line.running || line.desiredRunning) stop(data, line);
            else {
                var ready = start(scope, data, line);
                return reply(scope, owner, line, ready.diagnostic(), ready, -1);
            }
            return editReply(scope, owner, line, "ok");
        }
        if (line.hasPendingItems()) return editReply(scope, owner, line, "held");
        if (!line.dag.valid()) return editReply(scope, owner, line, "invalid");
        DagLineState candidate;
        try {
            candidate = DagGraphEditing.edit(scope, player, line.dag, request, line.profile);
            if (candidate != line.dag) RegistrarService.validateGraphEdit(scope, line.dag, candidate);
        } catch (RuntimeException unusableDevice) {
            return editReply(scope, owner, line, editFailure(unusableDevice));
        }
        if (candidate != line.dag) publishGraph(data, line, candidate);
        return editReply(scope, owner, line, "ok");
    }

    static String editFailure(RuntimeException failure) {
        if (failure instanceof DagGraphEditing.Refused) return failure.getMessage();
        if (!(failure instanceof IllegalArgumentException)) return "unavailable";
        String reason = failure.getMessage();
        return reason != null && reason.startsWith("Cycle rejected") ? "cycle"
                : reason != null && reason.contains("exceeds limit") ? "limit" : "invalid";
    }

    static boolean admitGraphWrite(ServerPlayer player) { return admit(player, GRAPH_WRITES, 2); }

    static Reply handleJump(ServerPlayer player, JumpRequest request) {
        if (!admit(player, GRAPH_WRITES, 2)) return emptyReply("throttled");
        return applyJump(player, request);
    }

    static Reply applyJump(ServerPlayer player, JumpRequest request) {
        return DagHandoffView.jump(player, request);
    }

    static void sendSnapshot(ServerPlayer player, PlayerLines owned) {
        if (supportsSnapshot(player)) PacketDistributor.sendToPlayer(player, snapshot(player, owned));
    }

    static void syncGraph(ServerPlayer player) {
        var owned = LiveLineData.get(player.serverLevel()).findLines(player.getUUID());
        if (owned != null) sendSnapshot(player, owned);
    }

    static Snapshot snapshot(ServerPlayer player, PlayerLines owned) {
        var line = owned.active();
        var level = player.serverLevel();
        var anchor = owned.controllerPos;
        var scope = ControllerAccess.graph(player, anchor);
        var ready = readiness(scope, line);
        long now = level.getGameTime();
        return new Snapshot(owned.selection(), line.running, ready.runnable(), ready.reason(), ready.node(), ready.edge(),
                DagLineView.nodes(scope, owned, line), DagLineView.edges(line), line.pendingCount(),
                line.telemetry.snapshot(now), owned.overview(now), line.profile, anchor,
                ControllerAccess.available(level, player, anchor), line.autoResume,
                line.autoResume && line.desiredRunning && !line.running, line.graphRevision);
    }

    static Reply editReply(ProbeScope scope, PlayerLines owner, Line line, String diagnostic) {
        return DagLineView.reply(scope, owner, line, diagnostic, Readiness.READY, -1);
    }

    static Reply emptyReply(String diagnostic) { return new Reply(null, false, List.of(), List.of(), diagnostic); }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) ControllerLifecycle.leave(player.serverLevel(), player, true);
    }

    static void clearRequests(ServerPlayer player) {
        WRITES.remove(player);
        SYNCS.remove(player);
        GRAPH_WRITES.remove(player);
        GRAPH_READS.remove(player);
        CanvasEditService.clear(player);
    }

    static void feedback(ServerPlayer player, String key) {
        if (key != null) player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }

}
