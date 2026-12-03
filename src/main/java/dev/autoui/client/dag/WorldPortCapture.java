package dev.autoui.client.dag;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.client.AutoUiClient;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

import java.util.Map;
import java.util.UUID;

import static dev.autoui.client.dag.DagText.key;
import static dev.autoui.client.dag.DagText.status;

/** Records a typed graph port directly from the player's crosshair. */
public final class WorldPortCapture {
    private static final MediaType[] TYPES = MediaType.values();
    private final Map<MediaType, KeyMapping> keys = Map.of(
            MediaType.ITEM, binding(MediaType.ITEM, GLFW.GLFW_KEY_I),
            MediaType.FLUID, binding(MediaType.FLUID, GLFW.GLFW_KEY_K),
            MediaType.ENERGY, binding(MediaType.ENERGY, GLFW.GLFW_KEY_J),
            MediaType.CHEMICAL, binding(MediaType.CHEMICAL, GLFW.GLFW_KEY_O));
    private UUID requestId;
    private DagScreen canvas;
    private int timeout;
    private boolean addingMember;

    private static KeyMapping binding(MediaType type, int defaultKey) {
        return new KeyMapping("key.autoui.record_" + key(type), InputConstants.Type.KEYSYM, defaultKey, "key.categories.autoui");
    }

    public void register(RegisterKeyMappingsEvent event) { keys.values().forEach(event::register); }

    public void reset() {
        if (canvas != null) canvas.finishCapture(null);
        canvas = null;
        requestId = null;
    }

    public boolean pending() { return requestId != null; }

    public Component keyName(MediaType type) { return keys.get(type).getTranslatedKeyMessage(); }

    public void tick(Minecraft client, DagScreen aimedCanvas) {
        if (client.screen == null && client.player != null && pending()) receive(client);
        boolean member = aimedCanvas != null && aimedCanvas.memberAim() != null;
        for (var type : TYPES) {
            if (keys.get(type).consumeClick() && client.screen == null && client.player != null
                    && AutoUiClient.hasDag() && (!member || type == MediaType.ITEM)) {
                if (pending()) hint(client, status("applying"));
                else capture(client, aimedCanvas, type, member);
            }
        }
    }

    private void capture(Minecraft client, DagScreen aimedCanvas, MediaType type, boolean member) {
        var snapshot = LiveLineNetwork.snapshot();
        if (snapshot == null || snapshot.lineId() != null && snapshot.graphRevision() == null) {
            AutoUiClient.send(LiveLineNetwork.Action.SYNC);
            hint(client, status("connecting"));
        } else if (snapshot.lineId() == null) {
            hint(client, AutoUiClient.blockingText(snapshot.blockingReason()));
        } else if (aimedCanvas != null && !aimedCanvas.lineId().equals(snapshot.lineId())) {
            hint(client, status("stale"));
        } else if (!member && (!snapshot.profile().allowedMedia().contains(type) || snapshot.profile().maxNodes() == 0)) {
            hint(client, status("media_not_allowed"));
        } else {
            var request = aimedCanvas != null ? aimedCanvas.beginCapture(type)
                    : new CanvasEditNetwork.Request(UUID.randomUUID(), snapshot.lineId(), snapshot.graphRevision(),
                            new CanvasEditNetwork.Apply(new DagNetwork.Request(snapshot.lineId(), Op.ADD_NODE, -1, -1, type, -1, -1)));
            if (request == null) {
                hint(client, status("stale"));
                return;
            }
            canvas = aimedCanvas;
            requestId = request.id();
            timeout = 50;
            addingMember = member;
            CanvasEditNetwork.send(request);
        }
    }

    private void receive(Minecraft client) {
        var result = CanvasEditNetwork.take(requestId);
        if (result != null) {
            if (canvas != null) canvas.finishCapture(result);
            canvas = null;
            var diagnostic = result.view().diagnostic();
            hint(client, status(switch (diagnostic) {
                case "ok" -> addingMember ? "member_added" : "port_recorded";
                case "held" -> "pending";
                default -> diagnostic;
            }));
            reset();
        } else if (--timeout == 0) {
            hint(client, status("timeout"));
            CanvasEditNetwork.clear();
            reset();
        }
    }

    private static void hint(Minecraft client, Component message) { client.player.displayClientMessage(message, true); }
}
