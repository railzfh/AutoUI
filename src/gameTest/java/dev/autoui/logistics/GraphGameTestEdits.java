package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

final class GraphGameTestEdits {
    private GraphGameTestEdits() {}

    static HostToken token(ServerPlayer player) {
        return LiveLineNetwork.token(ControllerAccess.activeGraph(player));
    }

    static Reply apply(ServerPlayer player, Request request) {
        if (!request.valid()) return DagLineView.emptyReply("invalid");
        var graph = ControllerAccess.activeGraph(player);
        var host = LiveLineNetwork.token(graph);
        if (request.op() == Op.READ) return DagLineView.read(player, host, request.expectedLine());
        if (host == null) return DagLineView.emptyReply("denied");
        var active = graph.line();
        var change = request.op() == Op.TOGGLE_LINE
                ? new CanvasEditNetwork.Run(!(active.running || active.desiredRunning))
                : new CanvasEditNetwork.Apply(request);
        // Fixtures run several edits in the same tick and can seed native world nodes.
        // Only skip wire admission; the canvas transaction still authorizes and validates the edit.
        return CanvasEditService.apply(player, new CanvasEditNetwork.Request(host, UUID.randomUUID(),
                request.expectedLine(), active.graphRevision, change)).view();
    }
}
