package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineService.Readiness;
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
        var target = ControllerAccess.activeGraph(player);
        var error = target.targetError(expectedLine);
        if (error != null) return emptyReply(error);
        var line = target.line();
        return reply(target.scope(), target.owner(), line, line.dag.valid() ? "ok" : "invalid",
                LiveLineService.readiness(target.scope(), line), -1);
    }

    static Snapshot snapshot(ServerPlayer player, PlayerLines owner) {
        var line = owner.active();
        var level = player.serverLevel();
        var anchor = owner.controllerPos;
        if (!fitsTransport(line)) return Snapshot.empty(LiveLineNetwork.BlockingReason.INVALID_GRAPH, anchor);
        var scope = ControllerAccess.graph(player, anchor);
        var ready = LiveLineService.readiness(scope, line);
        long now = level.getGameTime();
        return new Snapshot(owner.selection(), line.running, ready.runnable(), ready.reason(), ready.node(), ready.edge(),
                nodes(scope, owner, line), edges(line), line.pendingCount(),
                line.telemetry.snapshot(now), owner.overview(now), line.profile, anchor,
                ControllerAccess.available(level, player, anchor), line.autoResume,
                line.autoResume && line.desiredRunning && !line.running, line.graphRevision);
    }

    static Reply editReply(ProbeScope scope, PlayerLines owner, Line line, String diagnostic) {
        return reply(scope, owner, line, diagnostic, Readiness.READY, -1);
    }

    static Reply emptyReply(String diagnostic) { return new Reply(null, false, List.of(), List.of(), diagnostic); }

    static Reply reply(ProbeScope scope, PlayerLines owner, Line line, String diagnostic, Readiness readiness, int focusedNode) {
        if (!fitsTransport(line)) return emptyReply("limit");
        var links = new HashMap<Integer, List<DagHandoffIndex.Link>>();
        var nodes = nodes(scope, line, node -> links.computeIfAbsent(node, id -> DagHandoffView.links(scope, owner, line, id)));
        var xray = scope == null ? Map.<Integer, EdgeDiagnostic>of()
                : BottleneckAnalyzer.analyze(line, scope, scope.level().getGameTime(),
                        (canvas, node) -> links.getOrDefault(node, List.of()),
                        (canvas, edge) -> visiblePeerEdge(scope, canvas.dag, edge));
        return new Reply(line.id, line.running, nodes, edges(line), diagnostic,
                line.profile, readiness.node(), readiness.edge(), focusedNode, xray, line.graphRevision);
    }

    private static boolean fitsTransport(Line line) {
        return 1L + line.dag.graph.nodes().size() + line.dag.graph.edges().size()
                <= PagedWire.MAX_PAGE_ENTRIES * PagedWire.MAX_PAGES;
    }

    static List<NodeView> nodes(ProbeScope scope, PlayerLines owner, Line line) {
        return nodes(scope, line, node -> DagHandoffView.links(scope, owner, line, node));
    }

    private static List<NodeView> nodes(ProbeScope scope, Line line, IntFunction<List<DagHandoffIndex.Link>> links) {
        var dag = line.dag;
        return dag.graph.nodes().stream().map(id -> {
            var device = dag.devices.get(id);
            var policy = dag.graph.policy(id);
            var members = new ArrayList<MemberView>(1 + policy.members().size());
            for (int member : dag.memberIds(id)) {
                var binding = dag.device(id, member);
                members.add(new MemberView(member, binding.pos(), dag.memberStatus(id, member),
                        binding.deviceId(), binding.frontFace(), binding.shared()));
            }
            var peers = policy.handoff()
                    ? links.apply(id).stream().map(link -> DagHandoffView.peer(scope, link)).toList()
                    : List.<DagNetwork.PeerView>of();
            return new NodeView(id, device.block().toString(), device.pos(), device.block(), device.input(), device.output(),
                    dag.ports.getOrDefault(id, List.of()), policy.handoff(), policy.mode(), members, peers, dag.graph.position(id));
        }).toList();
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
        return line.dag.graph.edges().stream().map(edge -> {
            var transit = line.dag.transit.get(edge.id());
            String state = transit != null && transit.fault != null ? transit.fault
                    : line.running && edge.enabled() && transit != null && "threshold_met".equals(transit.state) ? transit.state
                    : transit != null && !transit.pending.isEmpty() ? "held"
                    : !line.running || !edge.enabled() ? "paused" : transit == null ? "waiting" : transit.state;
            int moved = line.running && transit != null ? transit.moved : 0;
            return new EdgeView(edge.id(), edge.from(), edge.to(), edge.allow(), edge.enabled(), edge.relay(), state, moved,
                    edge.type(), edge.fromFace(), edge.toFace(), edge.role(), edge.priority(), edge.threshold(), edge.filter());
        }).toList();
    }
}
