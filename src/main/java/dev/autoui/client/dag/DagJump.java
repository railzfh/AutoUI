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
        if (root == null || root.handoff() == null || root.member() < 0
                || !target.lineId().equals(root.handoff().lineId()) || target.nodeId() != root.handoff().peerNode()
                || !target.lineId().equals(reply.lineId()) || target.nodeId() != reply.focusedNode()
                || !"ok".equals(reply.diagnostic())) return -1;
        var edge = reply.xray().get(root.edge());
        var current = edge == null ? null : edge.cause();
        if (current == null || edge.state() != root.state() || current.handoff() != null || current.edge() != root.edge()
                || current.node() != root.node() || current.member() != root.member()) return -1;
        var member = DagXray.localMember(reply, root.node(), root.member());
        if (member == null || !root.handoff().pos().equals(member.pos())) return -1;
        return reply.edges().stream().anyMatch(e -> e.id() == root.edge()
                && (e.from() == root.node() || e.to() == root.node() || e.relay() == root.node())) ? root.edge() : -1;
    }

    int rootNode() { return root == null ? target.nodeId() : root.node(); }

    Reply receive(Reply reply, String activeLine, java.util.UUID activeRevision) {
        if (reply != null) {
            if (reply.lineId() == null) return reply;
            if (target.lineId().equals(reply.lineId()) && (!reply.hasTopology() || target.nodeId() == reply.focusedNode())
                    && "ok".equals(reply.diagnostic())) confirmed = reply;
        }
        // The reply authorizes the jump; the live snapshot confirms what the server will edit next.
        return confirmed != null && activeRevision != null && target.lineId().equals(activeLine)
                && activeRevision.equals(confirmed.revision()) ? confirmed : null;
    }
}
