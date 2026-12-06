package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineService.Readiness;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.model.Availability;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

final class DagLineView {
    private DagLineView() {}

    static Reply read(ServerPlayer player, String expectedLine) {
        return read(player, ControllerAccess.activeGraph(player), expectedLine, null, false);
    }

    static Reply read(ServerPlayer player, HostToken host, String expectedLine) {
        return read(player, ControllerAccess.activeGraph(player), expectedLine, host, true);
    }

    private static Reply read(ServerPlayer player, ActiveGraph target, String expectedLine, HostToken host, boolean onWire) {
        var error = LiveLineNetwork.targetError(target, onWire ? host : LiveLineNetwork.token(target), expectedLine);
        if (error != null) return emptyReply(error);
        var line = target.line();
        var captured = new GraphWorkQueue.Target(target);
        Reply reply;
        try {
            var ready = line.desiredRunning && FactoryEnergy.starved(target.scope())
                    ? Readiness.NO_POWER : LiveLineService.readiness(target.scope(), line);
            reply = reply(target.scope(), target.owner(), line, line.dag.valid() ? "ok" : "invalid",
                    ready, -1);
        } catch (RuntimeException unavailable) {
            reply = compactReply(line, "unavailable", GraphState.BUSY);
        }
        return captured.error(ControllerAccess.activeGraph(player), "stale") == null ? reply : emptyReply("stale");
    }

    static Snapshot snapshot(ServerPlayer player, PlayerLines owner) {
        return snapshot(player, owner, GraphState.COMPLETE);
    }

    static Snapshot snapshot(ServerPlayer player, PlayerLines owner, GraphState state) {
        var graph = ControllerAccess.activeGraph(player);
        var scope = graph.scope();
        if (scope == null || graph.owner() != owner) return Snapshot.empty(BlockingReason.CONTROLLER_REQUIRED, null);
        var line = graph.line();
        var level = scope.level();
        var anchor = owner.controllerPos;
        if (!fitsTransport(line)) state = GraphState.LIMIT;
        boolean full = state == GraphState.COMPLETE;
        boolean starved = FactoryEnergy.starved(scope);
        boolean running = line.running && !starved;
        var ready = starved && line.desiredRunning ? Readiness.NO_POWER : LiveLineService.readiness(scope, line);
        long now = level.getGameTime();
        return new Snapshot(selection(graph), running, ready.runnable(), ready.reason(), full ? ready.node() : -1,
                full ? ready.edge() : -1, full ? nodes(scope, owner, line) : List.of(),
                full ? edges(scope, line, running) : List.of(), line.pendingCount(),
                line.telemetry.snapshot(now), owner.overview(now, starved), line.profile, anchor,
                scope.anchorAvailable(), line.autoResume,
                resumePending(line, running, starved), line.graphRevision, state);
    }

    static Reply emptyReply(String diagnostic) { return new Reply(null, false, List.of(), List.of(), diagnostic); }

    static Reply compactReply(Line line, String diagnostic, GraphState state) {
        return new Reply(line.id, line.running, List.of(), List.of(), diagnostic, line.profile, -1, -1, -1, Map.of(),
                line.graphRevision, state);
    }

    static boolean inlineReceipt(Line line) {
        var graph = line.dag.graph;
        return GraphWorkQueue.geometry(graph) <= 32 && line.dag.members.isEmpty()
                && graph.policies().values().stream().noneMatch(policy -> policy.handoff());
    }

    static Snapshot control(ActiveGraph graph, GraphState state, boolean allowWait) {
        var line = graph.line();
        var owner = graph.owner();
        var scope = graph.scope();
        var anchor = owner.controllerPos;
        boolean starved = FactoryEnergy.starved(scope);
        boolean running = line.running && !starved;
        boolean waiting = !running && allowWait && line.start != null && scope != null;
        var ready = LiveLineService.structuralBlocker(scope, line);
        if (ready == null) ready = LiveLineService.compactRangeBlocker(scope, line);
        if (ready == null) ready = starved && line.desiredRunning ? Readiness.NO_POWER : Readiness.READY;
        if (scope == null) {
            state = GraphState.DENIED;
            ready = new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        } else if (!fitsTransport(line)) state = GraphState.LIMIT;
        long now = scope.level().getGameTime();
        return new Snapshot(selection(graph), running, ready.runnable(), ready.reason(), ready.node(), ready.edge(), List.of(), List.of(),
                line.pendingCount(), line.telemetry.snapshot(now), owner.overview(now, starved), line.profile, anchor,
                scope != null && anchor != null, line.autoResume,
                waiting && ready.runnable() || resumePending(line, running, starved), line.graphRevision, state);
    }

    private static boolean resumePending(Line line, boolean running, boolean starved) {
        return !running && line.desiredRunning && (line.autoResume || line.powerPaused || starved);
    }

    private static LineSelection selection(ActiveGraph graph) {
        var line = graph.line();
        var owner = graph.owner();
        return new LineSelection(line.id, line.name, owner.all().indexOf(line), owner.size(),
                graph.role().canWrite() && owner.size() > 1 && !line.running && !line.hasPendingItems());
    }

    static Reply reply(ProbeScope scope, PlayerLines owner, Line line, String diagnostic, Readiness readiness, int focusedNode) {
        if (!fitsTransport(line)) return compactReply(line, diagnostic, GraphState.LIMIT);
        var links = new HashMap<Integer, List<DagHandoffIndex.Link>>();
        var nodes = nodes(scope, line, node -> links.computeIfAbsent(node, id -> DagHandoffView.links(scope, owner, line, id)));
        var xray = scope == null ? Map.<Integer, EdgeDiagnostic>of()
                : BottleneckAnalyzer.analyze(line, scope, scope.level().getGameTime(),
                        (canvas, node) -> links.getOrDefault(node, List.of()),
                        (canvas, edge) -> visiblePeerEdge(scope, canvas.dag, edge));
        boolean running = line.running && readiness.reason() != BlockingReason.NO_POWER;
        return new Reply(line.id, running, nodes, edges(scope, line, running), diagnostic,
                line.profile, readiness.node(), readiness.edge(), focusedNode, xray, line.graphRevision);
    }

    static boolean fitsTransport(Line line) {
        return 1L + line.dag.graph.nodes().size() + line.dag.graph.edges().size()
                <= PagedWire.MAX_PAGE_ENTRIES * PagedWire.MAX_PAGES;
    }

    static List<NodeView> nodes(ProbeScope scope, PlayerLines owner, Line line) {
        return nodes(scope, line, node -> DagHandoffView.links(scope, owner, line, node));
    }

    private static List<NodeView> nodes(ProbeScope scope, Line line, IntFunction<List<DagHandoffIndex.Link>> links) {
        return line.dag.graph.nodes().stream().map(id -> node(scope, line.dag, id, line.dag.graph.policy(id).handoff()
                ? links.apply(id).stream().map(link -> DagHandoffView.peer(scope, link)).toList() : List.of())).toList();
    }

    static NodeView node(ProbeScope scope, DagLineState dag, int id, List<DagNetwork.PeerView> peers) {
        var device = dag.devices.get(id);
        var policy = dag.graph.policy(id);
        var members = new ArrayList<MemberView>(1 + policy.members().size());
        for (int member : dag.memberIds(id)) {
            var binding = dag.device(id, member);
            String state = !binding.lost() && DagDeviceAccess.outOfRange(scope, binding.pos()) ? "out_of_range" : dag.memberStatus(id, member);
            members.add(new MemberView(member, binding.pos(), state,
                    binding.deviceId(), binding.frontFace(), binding.shared()));
        }
        return new NodeView(id, device.block().toString(), device.pos(), device.block(), device.input(), device.output(),
                dag.ports.getOrDefault(id, List.of()), policy.handoff(), policy.mode(), members, peers, dag.graph.position(id));
    }

    private static boolean visiblePeerEdge(ProbeScope scope, DagLineState dag, Edge edge) {
        try {
            return visibleMembers(scope, dag, edge.from()) && visibleMembers(scope, dag, edge.to())
                    && (edge.relay() < 0 || scope.check(dag.devices.get(edge.relay()).pos()) == Availability.AVAILABLE);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static boolean visibleMembers(ProbeScope scope, DagLineState dag, int node) {
        for (int member : dag.memberIds(node)) {
            if (DagDeviceAccess.access(scope, dag.device(node, member).pos(), dag) != Availability.AVAILABLE) return false;
        }
        return true;
    }

    static List<EdgeView> edges(Line line) {
        return edges(null, line, line.running);
    }

    private static List<EdgeView> edges(ProbeScope scope, Line line, boolean running) {
        return line.dag.graph.edges().stream().map(edge -> edge(scope, line.dag, running, edge)).toList();
    }

    static EdgeView edge(ProbeScope scope, DagLineState dag, boolean running, Edge edge) {
        var transit = dag.transit.get(edge.id());
        var observed = dag.state(transit);
        boolean outside = edge.enabled() && (LiveLineService.outsideNode(scope, dag, edge) >= 0
                || running && "out_of_range".equals(observed));
        String state = transit != null && transit.fault != null ? transit.fault
                : outside ? "out_of_range"
                : running && edge.enabled() && "threshold_met".equals(observed) ? observed
                : transit != null && !transit.pending.isEmpty() ? "held"
                : !running || !edge.enabled() ? "paused" : observed;
        int moved = running && !outside && transit != null ? transit.moved : 0;
        return new EdgeView(edge.id(), edge.from(), edge.to(), edge.allow(), edge.enabled(), edge.relay(), state, moved,
                edge.type(), edge.fromFace(), edge.toFace(), edge.role(), edge.priority(), edge.threshold(), edge.filter());
    }
}
