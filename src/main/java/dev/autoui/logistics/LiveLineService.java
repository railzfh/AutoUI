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
    static final String NO_POWER = "no_power";
    private LiveLineService() {}

    static String renameLine(LiveLineData data, PlayerLines owned, String expectedLine, String name) {
        var line = owned.active();
        if (!line.id.equals(expectedLine)) return "line_changed";
        return renameLine(data, line, name);
    }

    static String renameLine(LiveLineData data, Line line, String name) {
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
        return manageLine(data, owned, owned.active(), action);
    }

    static String manageLine(LiveLineData data, PlayerLines owned, Line selected, Action action) {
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
                if (owned.size() <= 1) yield "line_last";
                if (selected.running) yield "line_running";
                if (selected.hasPendingItems()) yield "pending";
                if (!owned.delete(selected)) yield "line_changed";
                data.setDirty();
                yield "line_deleted";
            }
            default -> throw new IllegalArgumentException("Not a line management action: " + action);
        };
    }

    static String toggleAutoResume(ServerPlayer player, LiveLineData data, String expectedLine) {
        var graph = ControllerAccess.writableGraph(player);
        if (graph.scope() == null) return "controller_required";
        if (graph.data() != data || !graph.line().id.equals(expectedLine)) return "line_changed";
        return toggleAutoResume(graph);
    }

    static String toggleAutoResume(ControllerAccess.ActiveGraph graph) {
        if (graph.scope() == null || !graph.role().canWrite()) return "controller_required";
        var line = graph.line();
        var captured = new GraphWorkQueue.Target(graph);
        if (captured.error(ControllerAccess.writableGraph(graph.scope().player()), "stale") != null) {
            return "controller_required";
        }
        line.autoResume = !line.autoResume;
        if (!line.autoResume) line.desiredRunning = line.running || line.powerPaused;
        graph.data().setDirty();
        return null;
    }

    record Readiness(BlockingReason reason, int node, int edge) {
        static final Readiness READY = new Readiness(BlockingReason.NONE, -1, -1);
        static final Readiness NO_POWER = new Readiness(BlockingReason.NO_POWER);

        Readiness(BlockingReason reason) { this(reason, -1, -1); }
        boolean runnable() { return reason == BlockingReason.NONE; }

        String diagnostic() {
            return switch (reason) {
                case NONE -> "ok";
                case CONTROLLER_REQUIRED -> "controller_required";
                case UNAUTHORIZED, INACCESSIBLE -> "denied";
                case OUT_OF_RANGE -> "out_of_range";
                case UNLOADED, MISSING -> "unavailable";
                case NO_POWER -> LiveLineService.NO_POWER;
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
            if (first == null || result.reason() == BlockingReason.OUT_OF_RANGE) first = result;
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
        int outside = outsideNode(scope, dag, edge);
        if (outside >= 0) return blocked(Availability.OUT_OF_RANGE, outside, edge.id());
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
                if (status != Availability.AVAILABLE) return blocked(status, edge.relay(), edge.id());
            } catch (RuntimeException unusableRelay) {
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
            DagDeviceAccess.Port port;
            try {
                // Diagnostics may see different locks from the executor; do not publish this actor's observation.
                port = DagDeviceAccess.port(scope, dag, edge, output, member);
            } catch (RuntimeException unavailable) {
                if (first == null) first = Availability.MISSING;
                continue;
            }
            var status = port.status();
            if (status == Availability.AVAILABLE) {
                try {
                    if (edge.type() == MediaType.ENERGY && port.handler() instanceof IEnergyStorage energy
                            && !(output ? energy.canExtract() : energy.canReceive())
                            || needsBuffer && !BufferCapacity.present(edge.type(), port.handler())) {
                        status = Availability.MISSING;
                    }
                } catch (RuntimeException unusableCapability) {
                    status = Availability.MISSING;
                }
            }
            if (status == Availability.AVAILABLE) ports.add(port);
            else if (first == null || status == Availability.OUT_OF_RANGE) first = status;
        }
        return new ReadyPorts(ports, first);
    }

    private static boolean hasPair(ProbeScope scope, List<DagDeviceAccess.Port> sources,
                                   List<DagDeviceAccess.Port> targets, boolean array) {
        // Reuse authorized ports instead of opening capabilities again for each pair.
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
            case OUT_OF_RANGE -> BlockingReason.OUT_OF_RANGE;
            default -> BlockingReason.MISSING;
        };
        return new Readiness(reason, node, edge);
    }

    /** Cheap range-only evidence for a paged projection, without capability calls or loading chunks. */
    static int outsideNode(ProbeScope scope, DagLineState dag, Edge edge) {
        if (scope == null || !scope.anchored()) return -1;
        if (edge.relay() >= 0) {
            var relay = dag.devices.get(edge.relay());
            if (!relay.lost() && !scope.contains(relay.pos())) return edge.relay();
        }
        var transit = dag.transit.get(edge.id());
        if ((transit == null || transit.pending.isEmpty()) && allOutside(scope, dag, edge.from())) return edge.from();
        return allOutside(scope, dag, edge.to()) ? edge.to() : -1;
    }

    private static boolean allOutside(ProbeScope scope, DagLineState dag, int node) {
        boolean outside = false;
        for (int member : dag.memberIds(node)) {
            var device = dag.device(node, member);
            if (device.lost()) continue;
            if (!DagDeviceAccess.outOfRange(scope, device.pos())) return false;
            outside = true;
        }
        return outside;
    }

    /** Keep the controller header inexpensive; large canvases receive per-edge detail in their pages. */
    static Readiness compactRangeBlocker(ProbeScope scope, Line line) {
        var dag = line.dag;
        Readiness first = null;
        for (int at = dag.nextEnabled(0), seen = 0; at < dag.ordered.size(); at = dag.nextEnabled(at + 1)) {
            if (++seen > 4) return null;
            var edge = dag.ordered.get(at);
            if (DagDispatch.budget(line.profile, edge.type()) == 0) continue;
            int outside = outsideNode(scope, dag, edge);
            if (outside < 0) return null;
            if (first == null) first = blocked(Availability.OUT_OF_RANGE, outside, edge.id());
        }
        return first;
    }

    static Readiness start(ProbeScope scope, LiveLineData data, Line line) {
        return start(scope, data, line, () -> readiness(scope, line), false,
                scope == null ? 0 : scope.level().getServer().getTickCount());
    }

    static Readiness resume(ProbeScope scope, LiveLineData data, Line line, long tick) {
        return resume(scope, data, line, () -> readiness(scope, line), tick);
    }

    static Readiness resume(ProbeScope scope, LiveLineData data, Line line, Supplier<Readiness> probe, long tick) {
        return start(scope, data, line, probe, true, tick);
    }

    private static Readiness start(ProbeScope scope, LiveLineData data, Line line, Supplier<Readiness> probe,
                                   boolean resuming, long tick) {
        if (scope == null) return new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        var owner = data.findController(scope.hostId());
        if (owner == null || owner.byId(line.id) != line) {
            return new Readiness(BlockingReason.UNAUTHORIZED);
        }
        GraphWorkQueue.Target target = null;
        if (scope.player() != null) {
            var current = ControllerAccess.writableGraph(scope.player());
            if (!scope.sameAuthority(current.scope()) || current.owner() != owner || current.line() != line) {
                return new Readiness(BlockingReason.UNAUTHORIZED);
            }
            target = new GraphWorkQueue.Target(current);
        }
        var anchor = owner.controllerPos;
        var controller = anchor == null ? null : FactoryController.loaded(scope.level(), anchor);
        var graph = line.dag;
        var revision = line.graphRevision;
        var ready = probe.get();
        // canReceive/canExtract and permission checks can call back into the world.
        // Compare the original generation after the last external call, before publishing intent.
        boolean allowed = target == null ? scope.profileCurrent() && scope.anchorAvailable()
                : target.error(ControllerAccess.writableGraph(scope.player()), "stale") == null;
        if (!allowed || LiveLineData.existing(scope.level()) != data || data.findController(scope.hostId()) != owner
                || owner.byId(line.id) != line
                || !Objects.equals(anchor, owner.controllerPos)
                || anchor != null && FactoryController.loaded(scope.level(), anchor) != controller
                || line.dag != graph || !revision.equals(line.graphRevision) || resuming && !line.desiredRunning)
            return new Readiness(BlockingReason.UNAUTHORIZED);
        if (ready == null || !ready.runnable() || line.running) return ready;
        return publishStart(data, line, controller, tick);
    }

    static void publishStart(LiveLineData data, Line line) {
        publishStart(data, line, null, 0);
    }

    static Readiness publishStart(LiveLineData data, Line line, FactoryController.Entity controller, long tick) {
        if (line.powerPaused) return Readiness.NO_POWER;
        line.dag.resetBackoff();
        line.desiredRunning = true;
        line.powerPaused = controller != null && !controller.energy().canRun(tick);
        line.running = !line.powerPaused;
        if (line.powerPaused) line.nextTurn = tick;
        if (line.autoResume) data.setDirty();
        return line.powerPaused ? Readiness.NO_POWER : Readiness.READY;
    }

    static void pauseForPower(Line line) {
        if (!line.desiredRunning || line.powerPaused) return;
        line.running = false;
        line.powerPaused = true;
    }

    static boolean resumeFromPower(ProbeScope scope, Line line, FactoryController.Entity controller, long tick) {
        // This was already an authorized Start. Dispatch reacquires each endpoint before writing.
        if (!line.powerPaused || !line.desiredRunning || line.dismantle != null
                || !scope.anchorAvailable() || !scope.profileCurrent() || scope.profilePending()
                || !controller.energy().admitIdle(tick)) return false;
        line.powerPaused = false;
        line.running = true;
        return true;
    }

    static void stop(LiveLineData data, Line line) {
        line.start = null;
        if (line.autoResume && line.desiredRunning) data.setDirty();
        line.running = line.desiredRunning = false;
        line.powerPaused = false;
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
        var graph = ControllerAccess.writableGraph(player);
        if (graph.scope() == null || graph.data() != data || graph.line() != line || line.running || line.dag.dispatching) return false;
        var target = new GraphWorkQueue.Target(graph);
        var level = graph.scope().level();
        var pos = graph.hostRef().pos();
        var dag = line.dag;
        dag.dispatching = true;
        boolean recovered = false;
        try {
            for (var transit : dag.transit.values()) {
                if (transit.pending.isEmpty()) continue;
                if (line.dismantle != null || line.running || ControllerLifecycle.capturing(level)) break;
                var entity = new ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, transit.pending.copy());
                entity.setTarget(player.getUUID());
                if (target.error(ControllerAccess.writableGraph(player), "stale") != null
                        || line.dismantle != null || line.running || ControllerLifecycle.capturing(level)) break;
                if (level.addFreshEntity(entity)) {
                    transit.pending = ItemStack.EMPTY;
                    recovered = true;
                }
            }
        } finally {
            dag.dispatching = false;
            line.settleDismantle();
            graph.scope().settleProfile();
        }
        if (recovered) {
            stop(data, line);
            data.setDirty();
        }
        return recovered;
    }

}
