package dev.autoui.client;

import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaSnapshot.Link;
import dev.autoui.logistics.media.MediaSnapshot.Port;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;

import java.util.Locale;

final class MediaUi {
    private MediaUi() {}

    static UiTheme.Color color(MediaKind kind) {
        return kind == MediaKind.ENERGY ? UiTheme.Color.ENERGY : UiTheme.Color.FLUID;
    }

    static Component text(String key, Object... args) { return Component.translatable("autoui.media." + key, args); }
    static Component title(MediaKind kind) { return text("title." + id(kind)); }
    static Component runLabel(Link link) { return text(link.running() ? "pause" : "start"); }
    static Component rate(Link link) {
        return Component.literal(String.format(Locale.ROOT, "%.1f %s", link.rate(), link.kind().rateUnit()));
    }

    static Component blockName(Port port) {
        if (port.blockId() == null) return text("unknown_device");
        // Mod-provided rarity colours can disappear against a light theme.
        return BuiltInRegistries.BLOCK.getOptional(port.blockId()).map(Block::getName)
                .map(name -> Component.literal(ChatFormatting.stripFormatting(name.getString())))
                .orElseGet(() -> Component.literal(port.blockId().toString()));
    }

    static Component location(Port port) {
        var endpoint = port.endpoint();
        if (endpoint == null) return Component.translatable("autoui.live.unbound");
        return Component.translatable("autoui.live.position", endpoint.x(), endpoint.y(), endpoint.z(),
                Component.translatable("autoui.live.side." + id(endpoint.side())));
    }

    static Component status(Link link) {
        if (link.lost() > 0) return text("status.lost", link.lost(), link.kind().unit());
        if (!link.source().bound()) return text(link.target().bound() ? "status.need_source" : "status.unbound");
        if (!link.target().bound()) return text("status.need_target");
        if (!link.running()) return text("status.paused");
        if (link.source().availability().fault()) return text("status.source_fault", availability(link.source()));
        if (link.target().availability().fault()) return text("status.target_fault", availability(link.target()));
        return text(link.status() == null ? "status.waiting" : "status." + id(link.status()));
    }

    private static Component availability(Port port) {
        return Component.translatable("autoui.live.device.short." + id(port.availability()));
    }

    private static String id(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}
