package dev.autoui.client;

import dev.autoui.logistics.LiveLineNetwork.HostView;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;

final class ControllerUi {
    private ControllerUi() {}

    static Component text(String key) { return Component.translatable("autoui.controller." + key); }

    static Component status(HostView host) {
        return host == null ? text("unavailable") : ControllerPermissionsScreen.roleLabel(host.role());
    }

    static Component position(HostView host) {
        var pos = host == null ? null : host.pos();
        return pos == null ? Component.empty()
                : Component.translatable("autoui.live.machine_position", pos.getX(), pos.getY(), pos.getZ());
    }

    static Component coordinates(HostView host) {
        var pos = host.pos();
        return Component.translatable("autoui.live.position", pos.getX(), pos.getY(), pos.getZ(), host.dimension().toString());
    }

    static Component resume(Snapshot state) { return text(state != null && state.autoResume() ? "resume_on" : "resume_off"); }

    static boolean needsController(Snapshot state) {
        return state != null && !state.autoResume() && !state.controllerAvailable();
    }

    static Component required() { return AutoUiClient.blockingText(BlockingReason.CONTROLLER_REQUIRED); }

    static Component name(HostView host) {
        return I18n.exists(host.name()) ? Component.translatable(host.name()) : Component.literal(host.name());
    }
}
