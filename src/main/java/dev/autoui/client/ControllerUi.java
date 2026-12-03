package dev.autoui.client;

import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.network.chat.Component;

import java.util.List;

final class ControllerUi {
    private ControllerUi() {}

    static Component text(String key) { return Component.translatable("autoui.controller." + key); }

    static Component status(Snapshot state) {
        return text(state == null || state.controllerPos() == null ? "none" : state.controllerAvailable() ? "active" : "unavailable");
    }

    static Component position(Snapshot state) {
        var pos = state == null ? null : state.controllerPos();
        return pos == null ? Component.empty()
                : Component.translatable("autoui.live.machine_position", pos.getX(), pos.getY(), pos.getZ());
    }

    static Component resume(Snapshot state) { return text(state != null && state.autoResume() ? "resume_on" : "resume_off"); }

    static boolean canToggle(Snapshot state) { return state != null && state.lineId() != null; }

    static boolean needsController(Snapshot state) {
        return state != null && !state.autoResume() && !state.controllerAvailable();
    }

    static Component required() { return Component.translatable("autoui.live.status.controller_required"); }

    static void toggle(Snapshot state) {
        if (canToggle(state)) AutoUiClient.send(Action.TOGGLE_AUTO_RESUME, state.lineId());
    }

    static void locate(Snapshot state) {
        if (state == null || state.controllerPos() == null) return;
        AutoUiClient.locateBlocks(List.of(new AutoUiClient.DeviceLocation(state.controllerPos(), HighlightTarget.Kind.CONTROLLER,
                Component.translatable("block.autoui.factory_controller"))));
    }
}
