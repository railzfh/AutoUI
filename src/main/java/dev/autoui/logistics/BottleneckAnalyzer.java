package dev.autoui.logistics;

import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.EdgeTelemetry.Sample;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;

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
    private static final int MAX_HOPS = 8, MAX_VISITS = 64;
    private final long tick;
    private final BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers;
    private final BiPredicate<Line, Edge> canViewPeerEdge;
    private final Map<Line, Sample[]> samples = new HashMap<>();
    private final Map<Visit, Boolean> visible = new HashMap<>();

    private record Visit(Line line, int edge) {}
    private record Gateway(int viaNode, int peerNode) {}
    private record Step(Line line, Edge edge, Sample sample, Gateway gateway, int hops) {}

    private BottleneckAnalyzer(long tick, BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers,
                               BiPredicate<Line, Edge> canViewPeerEdge) {
        this.tick = tick;
        this.peers = peers;
        this.canViewPeerEdge = canViewPeerEdge;
    }

    static Map<Integer, EdgeDiagnostic> analyze(Line line, long tick, BiFunction<Line, Integer, List<DagHandoffIndex.Link>> peers,
                                                BiPredicate<Line, Edge> canViewPeerEdge) {
        var analyzer = new BottleneckAnalyzer(tick, peers, canViewPeerEdge);
        var result = new HashMap<Integer, EdgeDiagnostic>();
        for (var edge : line.dag.graph.edges()) {
            var sample = analyzer.sample(line, edge);
            if (sample.state() == null && sample.windowUnits() < 0) continue;
            var root = analyzer.root(new Step(line, edge, sample, null, 0));
            result.put(edge.id(), new EdgeDiagnostic(sample.state(), sample.windowUnits(), root));
        }
        return result;
    }

    private Sample sample(Line line, Edge edge) {
        var cached = samples.computeIfAbsent(line, unused -> new Sample[DagGraph.MAX_EDGES]);
        if (cached[edge.id()] != null) return cached[edge.id()];
        var sample = line.dag.edgeTelemetry(edge.id()).sample(tick);
        var transit = line.dag.transit.get(edge.id());
        if (transit != null && transit.fault != null) {
            sample = new Sample(FAULTED, sample.windowUnits(),
                    transit.telemetryFaultNode >= 0 ? transit.telemetryFaultNode : edge.to());
        } else if (!line.running || !edge.enabled() || line.profile.maxEdgeAttempts() == 0
                || DagDispatch.budget(line.profile, edge.type()) == 0) {
            sample = new Sample(GATED_OFF, sample.windowUnits(), edge.from());
        } else if (sample.state() != null && transit != null && "waiting".equals(transit.state)) {
            // Starting the line resets its live observation, but not deliveries still in the window.
            sample = new Sample(null, sample.windowUnits(), -1);
        }
        return cached[edge.id()] = sample;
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
            if (step.sample().state() == direction) {
                if (step.hops() == MAX_HOPS) continue;
                int node = upstream ? step.edge().from() : step.edge().to();
                for (var edge : step.line().dag.graph.edges()) {
                    if ((upstream ? edge.to() : edge.from()) != node) continue;
                    continued |= consider(step, step.line(), edge, step.gateway(), direction, queue, seen);
                }
                // Only directly advertised peers can supply remote evidence. An ambiguous local
                // face cannot prove that this particular edge uses the advertised storage.
                var links = step.gateway() == null ? peers.apply(step.line(), node) : List.<DagHandoffIndex.Link>of();
                if (!links.isEmpty() && singleHandoffFace(step, node, upstream)) {
                    for (var link : links) {
                        long mask = upstream ? link.upstream() : link.downstream();
                        if (mask == 0) continue;
                        var endpoint = link.endpoint();
                        var gateway = new Gateway(node, endpoint.node());
                        for (var edge : endpoint.edges()) {
                            if ((mask & (1L << edge.id())) != 0 && (upstream ? edge.to() : edge.from()) == endpoint.node()) {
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
        if (state != direction && state != FAULTED && state != GATED_OFF && state != THRESHOLD_IDLE) return false;
        if (queue.size() < MAX_VISITS && seen.add(visit)) {
            queue.add(new Step(line, edge, sample, gateway, previous.hops() + 1));
        }
        return true;
    }

    private static boolean singleHandoffFace(Step step, int node, boolean output) {
        var dag = step.line().dag;
        var device = dag.devices.get(node);
        var side = DagDeviceAccess.side(device, step.edge(), output);
        for (var edge : dag.graph.edges()) {
            if (edge.type() == step.edge().type() && (output ? edge.from() : edge.to()) == node
                    && DagDeviceAccess.side(device, edge, output) != side) return false;
        }
        return true;
    }

    private static Cause cause(Step step) {
        int node = step.sample().node() >= 0 ? step.sample().node() : step.edge().to();
        var gateway = step.gateway();
        var handoff = gateway == null ? null : new Handoff(gateway.viaNode(), step.line().id,
                gateway.peerNode(), step.line().dag.devices.get(node).pos());
        return new Cause(step.sample().state(), step.edge().id(), node, handoff);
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
            case FAULTED -> 2;
            case GATED_OFF, THRESHOLD_IDLE -> 1;
            default -> 0;
        };
    }
}
