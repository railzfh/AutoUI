package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** The server-thread lifecycle for a line's graph and its run intent. */
final class LiveLineService {
    private LiveLineService() {}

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
        static final Readiness READY = new Readiness(BlockingReason.NONE, -1, -1);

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
        var blocker = structuralBlocker(scope, line);
        if (blocker != null && blocker.reason() != BlockingReason.NO_ENABLED_EDGE) return blocker;
        var dag = line.dag;
        int lossEdge = dag.lossEdge();
        if (lossEdge >= 0) return new Readiness(BlockingReason.EDGE_FAULT, -1, lossEdge);
        if (blocker != null) return blocker;
        Readiness first = null;
        for (var edge : dag.ordered) {
            if (!edge.enabled() || DagDispatch.budget(line.profile, edge.type()) == 0) continue;
            var result = checkEdge(scope, dag, edge);
            if (result.runnable()) return result;
            if (first == null) first = result;
        }
        return first == null ? new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id()) : first;
    }

    static Readiness structuralBlocker(ProbeScope scope, Line line) {
        if (scope == null || line.autoResume && !scope.anchored() || scope.anchored() && !scope.anchorAvailable()) {
            return new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        }
        var dag = line.dag;
        if (!dag.valid()) return new Readiness(BlockingReason.INVALID_GRAPH);
        if (dag.ordered.isEmpty()) return new Readiness(BlockingReason.EMPTY_GRAPH);
        if (line.profile.maxEdgeAttempts() == 0 || dag.nextEnabled(0) == dag.ordered.size()) {
            return new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id());
        }
        return null;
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

    static Readiness blocked(Availability status, int node, int edge) {
        var reason = switch (status) {
            case UNLOADED -> BlockingReason.UNLOADED;
            case INACCESSIBLE -> BlockingReason.INACCESSIBLE;
            default -> BlockingReason.MISSING;
        };
        return new Readiness(reason, node, edge);
    }

    static Readiness start(ProbeScope scope, LiveLineData data, Line line) {
        return start(scope, data, line, true);
    }

    static Readiness resume(ProbeScope scope, LiveLineData data, Line line) {
        return start(scope, data, line, false);
    }

    static Readiness resume(ProbeScope scope, LiveLineData data, Line line, Supplier<Readiness> probe) {
        return start(scope, data, line, false, probe);
    }

    private static Readiness start(ProbeScope scope, LiveLineData data, Line line, boolean selected) {
        return start(scope, data, line, selected, () -> readiness(scope, line));
    }

    private static Readiness start(ProbeScope scope, LiveLineData data, Line line, boolean selected, Supplier<Readiness> probe) {
        if (scope == null) return new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        var owner = data.findLines(scope.owner());
        if (owner == null || (selected ? owner.active() : data.find(scope.owner(), line.id)) != line)
            return new Readiness(BlockingReason.UNAUTHORIZED);
        var anchor = owner.controllerPos;
        var controller = anchor == null ? null : FactoryController.loaded(scope.level(), anchor);
        var graph = line.dag;
        var revision = line.graphRevision;
        var ready = probe.get();
        // canReceive/canExtract and permission checks can call back into the world.
        // Compare the original generation after the last external call, before publishing intent.
        boolean allowed = scope.player() == null ? scope.anchorAvailable()
                : scope.sameAuthority(ControllerAccess.graph(scope.player(), owner.controllerPos));
        if (!allowed || LiveLineData.existing(scope.level()) != data || data.findLines(scope.owner()) != owner
                || (selected ? owner.active() : data.find(scope.owner(), line.id)) != line
                || !Objects.equals(anchor, owner.controllerPos)
                || anchor != null && FactoryController.loaded(scope.level(), anchor) != controller
                || line.dag != graph || !revision.equals(line.graphRevision)) return new Readiness(BlockingReason.UNAUTHORIZED);
        if (ready == null || !ready.runnable() || line.running) return ready;
        publishStart(data, line);
        return ready;
    }

    static void publishStart(LiveLineData data, Line line) {
        line.dag.resetBackoff();
        line.running = line.desiredRunning = true;
        if (line.autoResume) data.setDirty();
    }

    static void stop(LiveLineData data, Line line) {
        line.start = null;
        if (line.autoResume && line.desiredRunning) data.setDirty();
        line.running = line.desiredRunning = false;
        line.dag.resetBackoff();
    }

    static void pause(LiveLineData data, PlayerLines owned, boolean keepResume) {
        for (var line : owned.all()) {
            line.start = null;
            if (keepResume && line.autoResume) continue;
            stop(data, line);
            line.releaseTiming();
        }
    }

    static void replaceGraph(LiveLineData data, Line line, DagLineState candidate) {
        Objects.requireNonNull(candidate);
        if (!candidate.valid() || candidate.invalidTransit != null || candidate.pendingCount() > 0
                || line.hasPendingItems() || line.dag.dispatching) {
            throw new IllegalArgumentException("Graph replacement would discard invalid or held state");
        }
        validateCandidate(line, candidate);
        installEditedGraph(data, line, candidate);
    }

    static void editGraph(LiveLineData data, Line line, DagLineState expected, DagLineState candidate, Runnable beforePublish) {
        if (line.dag != expected || expected.dispatching) throw new DagGraphEditing.Refused("edit_conflict");
        if (!candidate.valid()) throw new DagGraphEditing.Refused("invalid");
        if (expected.invalidTransit != null || candidate.invalidTransit != null || candidate.pendingCount() > 0) {
            throw new DagGraphEditing.Refused("held");
        }
        validateCandidate(line, candidate);
        CanvasGraphEdits.retainEscrow(expected, candidate);
        beforePublish.run();
        installEditedGraph(data, line, candidate);
    }

    private static void validateCandidate(Line line, DagLineState candidate) {
        candidate.graph.validate(line.profile);
        DagGraphCodec.checkBudget(candidate.graph);
    }

    private static void installEditedGraph(LiveLineData data, Line line, DagLineState candidate) {
        stop(data, line);
        line.installGraph(candidate);
        line.telemetry.reset();
        line.releaseTiming();
        data.setDirty();
    }

    static boolean recover(ServerPlayer player, LiveLineData data, Line line) {
        var owned = data.findLines(player.getUUID());
        if (line.running || line.dag.dispatching || owned == null || owned.active() != line
                || ControllerAccess.graph(player, owned.controllerPos) == null) {
            return false;
        }
        var dag = line.dag;
        dag.dispatching = true;
        boolean recovered = false;
        try {
            for (var transit : dag.transit.values()) {
                if (transit.pending.isEmpty()) continue;
                var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), transit.pending.copy());
                entity.setTarget(player.getUUID());
                if (player.serverLevel().addFreshEntity(entity)) {
                    transit.pending = ItemStack.EMPTY;
                    recovered = true;
                }
                if (line.dismantle != null) break;
            }
        } finally {
            dag.dispatching = false;
            line.settleDismantle();
        }
        if (recovered) {
            stop(data, line);
            data.setDirty();
        }
        return recovered;
    }

}
