package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagNetwork.PeerState;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;

import java.util.List;

final class DagHandoffView {
    private DagHandoffView() {}

    static List<DagHandoffIndex.Link> links(ProbeScope scope, PlayerLines owned, Line line, int node) {
        if (scope == null || scope.player() == null || LiveLineData.get(scope.level()).findController(scope.hostId()) != owned) {
            return List.of();
        }
        return owned.handoffs.peers(line, node, endpoint -> DagHandoffBuffer.probe(scope, endpoint));
    }

    static PeerView peer(ProbeScope scope, DagHandoffIndex.Link link) {
        var endpoint = link.endpoint();
        var line = endpoint.line();
        var reason = blockingReason(scope, link);
        var state = reason != BlockingReason.NONE ? PeerState.BLOCKED : line.running ? PeerState.RUNNING : PeerState.PAUSED;
        return new PeerView(line.id, line.name, endpoint.node(), link.direction().name(), state.name(), reason.name());
    }

    private static BlockingReason blockingReason(ProbeScope scope, DagHandoffIndex.Link link) {
        var endpoint = link.endpoint();
        var line = endpoint.line();
        var dag = line.dag;
        if (dag.lossEdge() >= 0) return BlockingReason.EDGE_FAULT;
        if (!line.running && !line.desiredRunning) return BlockingReason.NONE;
        if (FactoryEnergy.starved(scope)) return BlockingReason.NO_POWER;
        var reason = BlockingReason.NO_ENABLED_EDGE;
        if (line.profile.maxEdgeAttempts() == 0) return reason;
        for (var edge : endpoint.edges()) {
            if (!link.uses(edge) || !edge.enabled() || DagDispatch.budget(line.profile, edge.type()) == 0) continue;
            var observation = dag.transit.get(edge.id());
            if (observation != null && observation.fault != null) {
                if (reason == BlockingReason.NO_ENABLED_EDGE) reason = BlockingReason.EDGE_FAULT;
                continue;
            }
            var failed = LiveLineService.checkEdge(scope, dag, edge).reason();
            if (failed == BlockingReason.NONE) return failed;
            if (reason == BlockingReason.NO_ENABLED_EDGE) reason = failed;
        }
        return reason;
    }
}
