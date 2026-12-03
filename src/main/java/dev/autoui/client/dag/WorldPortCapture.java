package dev.autoui.client.dag;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.client.AutoUiClient;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.Map;

import static dev.autoui.client.dag.DagText.key;
import static dev.autoui.client.dag.DagText.status;

/** Records a typed graph port directly from the player's crosshair. */
public final class WorldPortCapture {
    private static final MediaType[] TYPES = MediaType.values();
    private final Map<MediaType, KeyMapping> keys = Map.of(
            MediaType.ITEM, binding(MediaType.ITEM, GLFW.GLFW_KEY_I),
            MediaType.FLUID, binding(MediaType.FLUID, GLFW.GLFW_KEY_K),
            MediaType.ENERGY, binding(MediaType.ENERGY, GLFW.GLFW_KEY_J));
    private String line;
    private int timeout;
    private boolean addingMember;

    private static KeyMapping binding(MediaType type, int defaultKey) {
        return new KeyMapping("key.autoui.record_" + key(type), InputConstants.Type.KEYSYM, defaultKey, "key.categories.autoui");
    }

    public void register(RegisterKeyMappingsEvent event) { keys.values().forEach(event::register); }

    public void reset() { line = null; }

    public boolean pending() { return line != null; }

    public Component keyName(MediaType type) { return keys.get(type).getTranslatedKeyMessage(); }

    public void tick(Minecraft client, String aimedLine, Request memberAim) {
        if (client.screen == null && client.player != null && pending()) receive(client);
        for (var type : TYPES) {
            if (keys.get(type).consumeClick() && client.screen == null && client.player != null
                    && AutoUiClient.hasDag() && (memberAim == null || type == MediaType.ITEM)) {
                if (pending()) hint(client, status("applying"));
                else capture(client, aimedLine, type, memberAim);
            }
        }
    }

    private void capture(Minecraft client, String aimedLine, MediaType type, Request memberAim) {
        var snapshot = LiveLineNetwork.snapshot();
        if (snapshot == null) {
            AutoUiClient.send(LiveLineNetwork.Action.SYNC);
            hint(client, status("connecting"));
        } else if (snapshot.lineId() == null) {
            hint(client, AutoUiClient.blockingText(snapshot.blockingReason()));
        } else if (aimedLine != null && !aimedLine.equals(snapshot.lineId())) {
            hint(client, status("stale"));
        } else if (memberAim == null && (!snapshot.profile().allowedMedia().contains(type) || snapshot.profile().maxNodes() == 0)) {
            hint(client, status("media_not_allowed"));
        } else {
            DagNetwork.takeReply();
            line = snapshot.lineId();
            timeout = 50;
            addingMember = memberAim != null;
            var request = addingMember ? memberAim : new Request(line, Op.ADD_NODE, -1, -1, type, -1, -1);
            PacketDistributor.sendToServer(request);
        }
    }

    private void receive(Minecraft client) {
        var reply = DagNetwork.takeReply();
        if (reply != null && reply.focusedNode() < 0 && (reply.lineId() == null || line.equals(reply.lineId()))) {
            var diagnostic = reply.diagnostic();
            hint(client, status(switch (diagnostic) {
                case "ok" -> addingMember ? "member_added" : "port_recorded";
                case "held" -> "pending";
                default -> diagnostic;
            }));
            reset();
        } else if (--timeout == 0) {
            hint(client, status("timeout"));
            reset();
        }
    }

    private static void hint(Minecraft client, Component message) { client.player.displayClientMessage(message, true); }
}
