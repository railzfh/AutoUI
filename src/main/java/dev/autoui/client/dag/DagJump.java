package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic.Cause;

final class DagJump {
    private final PeerView target;
    private final Cause root;
    private Reply confirmed;

    DagJump(PeerView target) { this(target, null); }

    DagJump(PeerView target, Cause root) {
        this.target = target;
        this.root = root;
    }

    int rootEdge(Reply reply) {
        if (root == null || root.handoff() == null || !target.lineId().equals(reply.lineId())
                || target.nodeId() != reply.focusedNode()) return -1;
        var edge = reply.xray().get(root.edge());
        if (edge == null || edge.state() != root.state() || reply.nodes().stream().noneMatch(
                node -> node.id() == root.node() && root.handoff().pos().equals(node.pos()))) return -1;
        return reply.edges().stream().anyMatch(e -> e.id() == root.edge()
                && (e.from() == root.node() || e.to() == root.node() || e.relay() == root.node())) ? root.edge() : -1;
    }

    Reply receive(Reply reply, String activeLine) {
        if (reply != null) {
            if (reply.lineId() == null) return reply;
            if (target.lineId().equals(reply.lineId()) && target.nodeId() == reply.focusedNode()
                    && "ok".equals(reply.diagnostic())) confirmed = reply;
        }
        // The reply authorizes the jump; the live snapshot confirms what the server will edit next.
        return target.lineId().equals(activeLine) ? confirmed : null;
    }
}
