package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

final class GraphGameTestEdits {
    private static final UUID NO_REVISION = new UUID(0, 0);

    private GraphGameTestEdits() {}

    static Reply apply(ServerPlayer player, Request request) {
        if (!request.valid()) return DagLineView.emptyReply("invalid");
        if (request.op() == Op.READ) return DagLineView.read(player, request.expectedLine());
        var owner = LiveLineData.get(player.serverLevel()).findLines(player.getUUID());
        var active = owner == null ? null : owner.active();
        var revision = active == null ? NO_REVISION : active.graphRevision;
        var change = request.op() == Op.TOGGLE_LINE
                ? new CanvasEditNetwork.Run(active == null || !(active.running || active.desiredRunning))
                : new CanvasEditNetwork.Apply(request);
        // Fixtures run several edits in the same tick and can seed native world nodes.
        // Only skip wire admission; the canvas transaction still authorizes and validates the edit.
        return CanvasEditService.apply(player, new CanvasEditNetwork.Request(UUID.randomUUID(),
                request.expectedLine(), revision, change)).view();
    }
}
