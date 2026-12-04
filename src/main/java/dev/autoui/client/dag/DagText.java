package dev.autoui.client.dag;

import dev.autoui.client.UiTheme.Color;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule.Mode;
import dev.autoui.logistics.dag.ThresholdRule.Unit;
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
    private static final List<String> RELATIVE_FACES = List.of("front", "back", "left", "right", "up", "down");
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
            case CHEMICAL -> CHEMICAL;
        };
    }

    public static MutableComponent status(String state) {
        return t(I18n.exists("autoui.dag.status." + state) ? "status." + state : "status.unknown");
    }

    static Color statusColor(String state) {
        return switch (state) {
            case "running", "moved", "ok", "quick_connected", "port_recorded", "rules_copied", "rules_pasted" -> ACCENT;
            case "held", "gated" -> SIGNAL;
            case "paused", "connecting", "waiting", "empty", "threshold_met", "unknown" -> MUTED;
            case "edge_target", "edge_confirm", "edge_policy", "relay_target", "applying" -> NUMBER;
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

    static Component peerDirection(PeerView peer) { return t("handoff.direction." + peer.direction().toLowerCase(Locale.ROOT)); }

    static Component peerState(PeerView peer) { return t("handoff.state." + peer.state().toLowerCase(Locale.ROOT)); }

    static Component peerReason(PeerView peer) {
        return "NONE".equals(peer.reason()) ? null
                : Component.translatable("autoui.live.blocking." + peer.reason().toLowerCase(Locale.ROOT));
    }

    static Component memberTitle(MemberView member) {
        return member.id() == 0 ? t("array.primary") : Component.literal("#" + member.id());
    }

    static Component memberState(MemberView member) {
        String key = "array.member." + member.status();
        return I18n.exists("autoui.dag." + key) ? t(key) : t("status.unknown");
    }

    static MutableComponent edgeTitle(EdgeView edge) { return t("edge_title", edge.id(), edge.from(), edge.to()); }

    static Component policyRole(EdgeRole role) { return t("policy.role." + role.name().toLowerCase(Locale.ROOT)); }

    static Component policyMode(Mode mode) { return t("policy.mode." + mode.name().toLowerCase(Locale.ROOT)); }

    static Component policyModeTip(Mode mode) { return t("policy.mode_tip." + mode.name().toLowerCase(Locale.ROOT)); }

    static Component policyUnit(Unit unit, MediaType type) {
        return t(unit == Unit.PERCENT ? "policy.percent" : "unit." + key(type));
    }

    static MutableComponent policySummary(EdgeView edge) {
        return t("policy.summary", policyRole(edge.role()), edge.priority());
    }

    static Component thresholdSummary(EdgeView edge) {
        var rule = edge.threshold();
        return rule.mode() == Mode.NONE ? policyModeTip(rule.mode())
                : t("policy.threshold_summary", policyMode(rule.mode()), rule.value(), policyUnit(rule.unit(), edge.type()));
    }

    static Component side(Direction direction) {
        return Component.translatable("autoui.live.side." + direction.getName());
    }

    public static Component side(int face) {
        return face < 0 || face >= RELATIVE_FACES.size() ? t("default_face") : t("face." + RELATIVE_FACES.get(face));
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
        if (rule.startsWith("#")) return Component.literal(rule);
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
