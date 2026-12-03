package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;

final class DagJump {
    private final PeerView target;
    private Reply confirmed;

    DagJump(PeerView target) { this.target = target; }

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
