package dev.autoui.client.dag;

import dev.autoui.client.UiTheme.Color;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.ChatFormatting;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.List;
import java.util.Locale;

import static dev.autoui.client.UiTheme.Color.*;

public final class DagText {
    private DagText() {}

    public static MutableComponent t(String key, Object... args) {
        return Component.translatable("autoui.dag." + key, args);
    }

    public static String key(MediaType type) { return type.name().toLowerCase(Locale.ROOT); }

    public static Component media(MediaType type) { return t("layer." + key(type)); }

    public static Color mediaColor(MediaType type) {
        return switch (type) {
            case ITEM -> ITEM;
            case FLUID -> FLUID;
            case ENERGY -> ENERGY;
        };
    }

    public static MutableComponent status(String state) {
        return t(I18n.exists("autoui.dag.status." + state) ? "status." + state : "status.unknown");
    }

    static Color statusColor(String state) {
        return switch (state) {
            case "running", "moved", "ok", "quick_connected", "port_recorded" -> ACCENT;
            case "held", "gated" -> SIGNAL;
            case "paused", "connecting", "waiting", "empty", "unknown" -> MUTED;
            case "edge_target", "edge_confirm", "relay_target", "applying" -> NUMBER;
            default -> ALERT;
        };
    }

    static Component nodeName(NodeView node) {
        var id = node.block();
        if (id != null && id.toString().equals(node.name()) && BuiltInRegistries.BLOCK.containsKey(id)) {
            return Component.literal(ChatFormatting.stripFormatting(BuiltInRegistries.BLOCK.get(id).getName().getString()));
        }
        return Component.literal(node.name());
    }

    static MutableComponent edgeTitle(EdgeView edge) { return t("edge_title", edge.id(), edge.from(), edge.to()); }

    static Component side(Direction direction) {
        return Component.translatable("autoui.live.side." + direction.getName());
    }

    static Component side(int face) {
        return face < 0 ? t("default_face") : side(Direction.values()[face]);
    }

    static Component sides(List<Integer> faces) {
        var names = Component.empty();
        for (int i = 0; i < faces.size(); i++) {
            if (i > 0) names.append(", ");
            names.append(side(faces.get(i)));
        }
        return names;
    }

    static MutableComponent edgeFaces(EdgeView edge) { return t("edge_faces", side(edge.fromFace()), side(edge.toFace())); }

    static Component movement(EdgeView edge) {
        return t("transfer", media(edge.type()), edge.moved(), t("unit." + key(edge.type())));
    }

    static Component filterResource(MediaType type, String rule, boolean details) {
        int hash = rule.indexOf('#');
        var name = hash < 0 ? rule : rule.substring(0, hash);
        var id = ResourceLocation.tryParse(name);
        Component label = Component.literal(name);
        if (id != null) {
            if (type == MediaType.ITEM && BuiltInRegistries.ITEM.containsKey(id)) {
                label = BuiltInRegistries.ITEM.get(id).getDescription();
            } else if (type == MediaType.FLUID && BuiltInRegistries.FLUID.containsKey(id)) {
                label = new FluidStack(BuiltInRegistries.FLUID.get(id), 1).getHoverName();
            }
        }
        if (hash < 0) return label;
        var exact = t("filter_exact", label);
        if (details) exact.append(" #").append(rule.substring(hash + 1, Math.min(hash + 13, rule.length()))).append("...");
        return exact;
    }
}
