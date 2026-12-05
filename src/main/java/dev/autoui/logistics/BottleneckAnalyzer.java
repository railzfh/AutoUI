package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagHandoffIndex.PortUse;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.EdgeTelemetry.Sample;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;

/** Finds plausible roots in recent same-medium evidence, only while producing a viewer's reply. */
final class BottleneckAnalyzer {
    static final int MAX_HOPS = 8;
    private static final int MAX_VISITS = 64;
    private final ProbeScope scope;
    private final long tick;
    private final BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers;
    private final BiPredicate<Line, Edge> canViewPeerEdge;
    private final Map<DagLineState, Sample[]> samples = new HashMap<>();
    private final Map<Visit, Boolean> visible = new HashMap<>();
    private final Map<Binding, Boolean> locatable = new HashMap<>();
    private final Map<BufferFace, DagHandoffBuffer.Storage> backing = new HashMap<>();

    private record Visit(Line line, int edge) {}
    private record Binding(Line line, int node, int member) {}
    private record BufferFace(Line line, int node, PortUse use) {}
    private record Gateway(int viaNode, int peerNode) {}
    private record Step(Line line, Edge edge, Sample sample, Gateway gateway, int hops) {}

    private BottleneckAnalyzer(ProbeScope scope, long tick, BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers,
                               BiPredicate<Line, Edge> canViewPeerEdge) {
        this.scope = scope;
        this.tick = tick;
        this.peers = peers;
        this.canViewPeerEdge = canViewPeerEdge;
    }

    static Map<Integer, EdgeDiagnostic> analyze(Line line, long tick, BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers,
                                                BiPredicate<Line, Edge> canViewPeerEdge) {
        return analyze(line, null, tick, peers, canViewPeerEdge);
    }

    static Map<Integer, EdgeDiagnostic> analyze(Line line, ProbeScope scope, long tick,
                                                BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers,
                                                BiPredicate<Line, Edge> canViewPeerEdge) {
        var analyzer = new BottleneckAnalyzer(scope, tick, peers, canViewPeerEdge);
        var result = new HashMap<Integer, EdgeDiagnostic>();
        for (var edge : line.dag.graph.edges()) {
            var sample = analyzer.sample(line, edge);
            int backoff = line.dag.backoffMultiplier(edge.id());
            if (sample.state() == null && sample.windowUnits() < 0 && backoff == 1) continue;
            var root = analyzer.root(new Step(line, edge, sample, null, 0));
            result.put(edge.id(), new EdgeDiagnostic(sample.state(), sample.windowUnits(), root, backoff));
        }
        return result;
    }

    private Sample sample(Line line, Edge edge) {
        var dag = line.dag;
        int index = dag.graph.edgeIndex(edge.id());
        if (index < 0 || dag.graph.edges().get(index) != edge) return new Sample(null, -1, -1);
        var cached = samples.computeIfAbsent(dag, state -> new Sample[state.ordered.size()]);
        if (cached[index] != null) return cached[index];
        var sample = dag.edgeTelemetry(edge.id()).sample(tick, dag.backoffMultiplier(edge.id()) > 1);
        var transit = dag.transit.get(edge.id());
        int outside = edge.enabled() ? LiveLineService.outsideNode(scope, dag, edge) : -1;
        if (transit != null && transit.fault != null) {
            sample = new Sample(FAULTED, sample.windowUnits(),
                    transit.telemetryFaultNode >= 0 ? transit.telemetryFaultNode : edge.to(), transit.telemetryFaultMember);
        } else if (outside >= 0) {
            sample = new Sample(OUT_OF_RANGE, sample.windowUnits(), outside, -1);
        } else if (!line.running || !edge.enabled() || line.profile.maxEdgeAttempts() == 0
                || DagDispatch.budget(line.profile, edge.type()) == 0) {
            sample = new Sample(GATED_OFF, sample.windowUnits(), edge.from());
        } else if (sample.state() != null && transit != null && "waiting".equals(dag.state(transit))) {
            // Starting the line resets its live observation, but not deliveries still in the window.
            sample = new Sample(null, sample.windowUnits(), -1);
        }
        return cached[index] = sample;
    }

    private Cause root(Step start) {
        State direction = start.sample().state();
        if (direction == null || direction == FLOWING) return null;
        if (direction != STARVED && direction != BACKPRESSURED) return cause(start);
        boolean upstream = direction == STARVED;
        var queue = new ArrayList<Step>();
        var seen = new HashSet<Visit>();
        queue.add(start);
        seen.add(new Visit(start.line(), start.edge().id()));
        Step best = null;
        for (int i = 0; i < queue.size(); i++) {
            var step = queue.get(i);
            boolean continued = false;
            if (step.sample().state() == direction && step.hops() < MAX_HOPS) {
                var line = step.line();
                int node = upstream ? step.edge().from() : step.edge().to();
                // Two array edges can use different physical machines even on the same face.
                if (!line.dag.members.containsKey(node) && visibleBuffer(line, node)) {
                    var device = line.dag.devices.get(node);
                    var port = new PortUse(step.edge().type(), DagDeviceAccess.side(device, step.edge(), upstream), upstream);
                    for (var edge : line.dag.incidentEdges(node)) {
                        if ((upstream ? edge.to() : edge.from()) != node || edge.type() != port.type()) continue;
                        var other = new PortUse(edge.type(), DagDeviceAccess.side(device, edge, !upstream), !upstream);
                        if (sharesBuffer(line, node, step.edge(), port, edge, other)) {
                            continued |= consider(step, line, edge, step.gateway(), direction, queue, seen);
                        }
                    }
                    // Only directly advertised peers and the matching port can supply remote evidence.
                    if (step.gateway() == null) {
                        for (var link : peers.apply(line, node)) {
                            var endpoint = link.endpoint();
                            if (endpoint.line().dag.members.containsKey(endpoint.node())) continue;
                            var gateway = new Gateway(node, endpoint.node());
                            for (var edge : link.matches(port)) {
                                continued |= consider(step, endpoint.line(), edge, gateway, direction, queue, seen);
                            }
                        }
                    }
                }
            }
            if (!continued && better(step, best)) best = step;
        }
        return cause(best == null ? start : best);
    }

    private boolean consider(Step previous, Line line, Edge edge, Gateway gateway, State direction,
                             List<Step> queue, HashSet<Visit> seen) {
        if (edge.type() != previous.edge().type()) return false;
        var visit = new Visit(line, edge.id());
        if (gateway != null && !visible.computeIfAbsent(visit, unused -> canViewPeerEdge.test(line, edge))) return false;
        var sample = sample(line, edge);
        var state = sample.state();
        if (state != direction && state != FAULTED && state != GATED_OFF && state != THRESHOLD_IDLE && state != OUT_OF_RANGE) return false;
        if (gateway != null && !mayLocate(line, rootNode(edge, sample), sample.member())) return false;
        if (queue.size() < MAX_VISITS && seen.add(visit)) {
            queue.add(new Step(line, edge, sample, gateway, previous.hops() + 1));
        }
        return true;
    }

    private boolean sharesBuffer(Line line, int node, Edge first, PortUse a, Edge second, PortUse b) {
        if (a.face() == b.face()) return true;
        if (scope == null) return false;
        var left = backing(line, node, first, a);
        var right = left == null ? null : backing(line, node, second, b);
        return right != null && left.sharesBacking(right);
    }

    private DagHandoffBuffer.Storage backing(Line line, int node, Edge edge, PortUse port) {
        var key = new BufferFace(line, node, port);
        if (!backing.containsKey(key)) backing.put(key, DagHandoffBuffer.backing(scope, line.dag, edge, port.output()));
        return backing.get(key);
    }

    private boolean visibleBuffer(Line line, int node) {
        if (!mayLocate(line, node, 0)) return false;
        var device = line.dag.devices.get(node);
        return scope == null || device.block().equals(BuiltInRegistries.BLOCK.getKey(
                scope.level().getBlockState(device.pos()).getBlock()));
    }

    private boolean mayLocate(Line line, int node, int member) {
        if (member < 0) return false;
        if (scope == null) return true;
        return locatable.computeIfAbsent(new Binding(line, node, member), unused -> {
            var device = line.dag.device(node, member);
            try {
                return device != null && DagDeviceAccess.access(scope, device.pos(), line.dag) == Availability.AVAILABLE;
            } catch (RuntimeException invalidDevice) {
                return false;
            }
        });
    }

    private static int rootNode(Edge edge, Sample sample) { return sample.node() >= 0 ? sample.node() : edge.to(); }

    private Cause cause(Step step) {
        int node = rootNode(step.edge(), step.sample());
        int member = step.sample().member();
        if (!mayLocate(step.line(), node, member)) member = -1;
        var gateway = step.gateway();
        var handoff = gateway == null ? null : new Handoff(gateway.viaNode(), step.line().id,
                gateway.peerNode(), step.line().dag.device(node, member).pos());
        return new Cause(step.sample().state(), step.edge().id(), node, handoff, member);
    }

    private static boolean better(Step candidate, Step best) {
        if (best == null) return true;
        int reason = importance(candidate.sample().state()), other = importance(best.sample().state());
        if (reason != other) return reason > other;
        if (candidate.hops() != best.hops()) return candidate.hops() > best.hops();
        int line = candidate.line().id.compareTo(best.line().id);
        return line != 0 ? line < 0 : candidate.edge().id() < best.edge().id();
    }

    private static int importance(State state) {
        return switch (state) {
            case FAULTED, OUT_OF_RANGE -> 2;
            case GATED_OFF, THRESHOLD_IDLE -> 1;
            default -> 0;
        };
    }
}
