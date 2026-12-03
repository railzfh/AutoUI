package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineService.Readiness;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class DagLineView {
    private DagLineView() {}

    static Reply reply(ProbeScope scope, PlayerLines owner, Line line, String diagnostic, Readiness readiness, int focusedNode) {
        return new Reply(line.id, line.running, nodes(scope, owner, line), edges(line), diagnostic,
                line.profile, readiness.node(), readiness.edge(), focusedNode);
    }

    static List<NodeView> nodes(ProbeScope scope, PlayerLines owner, Line line) {
        var dag = line.dag;
        return dag.graph.nodes().stream().map(id -> {
            var device = dag.devices.get(id);
            var policy = dag.graph.policy(id);
            var members = new ArrayList<MemberView>(1 + policy.members().size());
            members.add(new MemberView(0, device.pos(), dag.memberStatus(id, 0)));
            var bindings = dag.members.getOrDefault(id, Map.of());
            for (int member : policy.members()) {
                members.add(new MemberView(member, bindings.get(member).pos(), dag.memberStatus(id, member)));
            }
            var peers = policy.handoff()
                    ? DagHandoffView.links(scope, owner, line, id).stream().map(link -> DagHandoffView.peer(scope, link)).toList()
                    : List.<DagNetwork.PeerView>of();
            return new NodeView(id, device.block().toString(), device.pos(), device.block(), device.input(), device.output(),
                    dag.ports.getOrDefault(id, List.of()), policy.handoff(), policy.mode(), members, peers);
        }).toList();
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
                    edge.type(), edge.fromFace(), edge.toFace(), edge.role(), edge.priority(), edge.threshold());
        }).toList();
    }
}
