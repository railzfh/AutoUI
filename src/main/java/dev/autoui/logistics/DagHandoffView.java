package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.PeerState;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

final class DagHandoffView {
    private DagHandoffView() {}

    static Reply jump(ServerPlayer player, JumpRequest request) {
        if (request == null || !request.valid()) return LiveLineService.emptyReply("invalid");
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.findLines(player.getUUID());
        var scope = ControllerAccess.graph(player, owned == null ? null : owned.controllerPos);
        if (scope == null) return LiveLineService.emptyReply("denied");
        if (owned == null || !owned.active().id.equals(request.expectedLine())) return LiveLineService.emptyReply("stale");
        var target = owned.byId(request.peerLine());
        if (target == null || links(scope, owned, owned.active(), request.node()).stream().noneMatch(link ->
                link.endpoint().line() == target && link.endpoint().node() == request.peerNode())) {
            return LiveLineService.emptyReply("denied");
        }
        LiveLineService.selectLine(data, owned, target.id);
        return DagLineView.reply(scope, owned, target, "ok", LiveLineService.readiness(scope, target), request.peerNode());
    }

    static List<DagHandoffIndex.Link> links(ProbeScope scope, PlayerLines owned, Line line, int node) {
        if (scope == null || scope.player() == null || LiveLineData.get(scope.level()).findLines(scope.player().getUUID()) != owned) {
            return List.of();
        }
        return owned.handoffs.peers(line, node, endpoint -> {
            var player = scope.player();
            var profile = endpoint.line().profile;
            var pos = endpoint.device().pos();
            var center = scope.anchored() ? owned.controllerPos : player.blockPosition();
            int radius = scope.anchored() ? profile.controllerRadius() : profile.directRadius();
            // Chunk availability is a status, not a substitute for range or controller authorization.
            return center != null && ControllerAccess.canAct(player) && player.serverLevel() == scope.level()
                    && (!scope.anchored() || scope.anchorAvailable()) && scope.level().isInWorldBounds(pos)
                    && ControllerAccess.inRange(center, pos, radius) && player.mayInteract(scope.level(), pos);
        });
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
        var reason = BlockingReason.NO_ENABLED_EDGE;
        if (line.profile.maxEdgeAttempts() == 0) return reason;
        for (var edge : endpoint.edges()) {
            if (!link.uses(edge) || !edge.enabled() || DagDispatch.budget(line.profile, edge.type()) == 0) continue;
            var observation = dag.transit.get(edge.id());
            if (observation != null && observation.fault != null) {
                if (reason == BlockingReason.NO_ENABLED_EDGE) reason = BlockingReason.EDGE_FAULT;
                continue;
            }
            var failed = DagHandoffBuffer.edgeFace(scope, dag, endpoint.device(), edge, edge.from() == endpoint.node());
            if (failed == BlockingReason.NONE) failed = LiveLineService.checkEdge(scope, dag, edge).reason();
            if (failed == BlockingReason.NONE) return failed;
            if (reason == BlockingReason.NO_ENABLED_EDGE) reason = failed;
        }
        return reason;
    }
}
