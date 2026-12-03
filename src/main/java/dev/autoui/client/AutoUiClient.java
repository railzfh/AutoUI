package dev.autoui.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.AutoUi;
import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.LiveLineNetwork.Request;
import dev.autoui.logistics.media.MediaKind;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class AutoUiClient {
    private static final KeyMapping OPEN = new KeyMapping("key.autoui.open", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8, "key.categories.autoui");
    private static final KeyMapping BIND_ENERGY = new KeyMapping("key.autoui.bind_energy",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, "key.categories.autoui");
    private static final KeyMapping BIND_FLUID = new KeyMapping("key.autoui.bind_fluid",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, "key.categories.autoui");
    private static DemoCanvasScreen demo;
    private static DagScreen aimingDag;
    private static ClientLevel lastLevel;
    private static boolean requestedMediaLine;

    private AutoUiClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(OPEN);
        event.register(BIND_ENERGY);
        event.register(BIND_FLUID);
    }

    static boolean matchesKey(int key, int scanCode) {
        return OPEN.matches(key, scanCode);
    }

    private static boolean hasChannel(CustomPacketPayload.Type<?> type) {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && NetworkRegistry.hasChannel(connection, type.id());
    }

    static boolean hasServer() { return hasChannel(Request.ID); }
    static boolean canRenameLine() { return hasChannel(LiveLineNetwork.RenameLineRequest.ID); }
    static boolean hasMedia() { return hasChannel(MediaRequest.ID); }
    public static boolean hasDag() { return hasChannel(DagNetwork.Request.ID) && hasChannel(DagNetwork.Reply.ID); }

    static Component mediaKey(MediaKind kind) {
        return (kind == MediaKind.ENERGY ? BIND_ENERGY : BIND_FLUID).getTranslatedKeyMessage();
    }

    static Component mediaBindHint(MediaKind kind) {
        return MediaUi.text("bind_hint", mediaKey(kind), Minecraft.getInstance().options.keyShift.getTranslatedKeyMessage());
    }

    static void sendMedia(MediaKind kind, MediaAction action, String expectedLine) {
        if (expectedLine != null && hasMedia()) PacketDistributor.sendToServer(new MediaRequest(kind, action, expectedLine));
    }

    private static void bindMedia(MediaKind kind, boolean target) {
        if (!hasMedia()) return;
        var snapshot = LiveLineNetwork.snapshot();
        if (snapshot == null) {
            send(Action.SYNC);
            Minecraft.getInstance().player.displayClientMessage(MediaUi.text("waiting_for_line"), true);
        } else if (snapshot.lineId() == null) {
            Minecraft.getInstance().player.displayClientMessage(blockingText(snapshot.blockingReason()), true);
        } else {
            sendMedia(kind, target ? MediaAction.BIND_TARGET : MediaAction.BIND_SOURCE, snapshot.lineId());
        }
    }

    static void renameLine(String lineId, String name) {
        if (canRenameLine()) PacketDistributor.sendToServer(new LiveLineNetwork.RenameLineRequest(lineId, name));
    }

    static void selectLine(String lineId) {
        if (hasChannel(LiveLineNetwork.SelectLineRequest.ID)) {
            PacketDistributor.sendToServer(new LiveLineNetwork.SelectLineRequest(lineId));
        }
    }

    public static void send(Action action) {
        var snapshot = LiveLineNetwork.snapshot();
        send(action, snapshot == null ? null : snapshot.lineId());
    }

    static void send(Action action, String expectedLine) {
        if (hasServer() && (action == Action.SYNC || expectedLine != null)) {
            PacketDistributor.sendToServer(new Request(action, action == Action.SYNC ? null : expectedLine));
        }
    }

    public static Component blockingText(BlockingReason reason) {
        return Component.translatable("autoui.live.blocking." + reason.name().toLowerCase(Locale.ROOT));
    }

    public static void locateGraphNode(String lineId, NodeView node, boolean fault) {
        var current = LiveLineNetwork.snapshot();
        if (current == null || !lineId.equals(current.lineId()) || node.pos() == null) return;
        var kind = fault ? HighlightTarget.Kind.FAULT
                : ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "stock_relay").equals(node.block())
                    ? HighlightTarget.Kind.RELAY : HighlightTarget.Kind.MACHINE;
        var label = node.block() != null && node.block().toString().equals(node.name())
                ? BuiltInRegistries.BLOCK.getOptional(node.block()).map(block -> block.getName())
                    .orElseGet(() -> Component.literal(node.name()))
                : Component.literal(node.name());
        locateBlock(node.pos(), kind, label);
    }

    static void locateBlock(BlockPos pos, HighlightTarget.Kind kind, Component label) {
        var client = Minecraft.getInstance();
        var level = client.level;
        if (level == null || level != lastLevel || client.player == null) return;
        WorldHighlighter.locate(level.dimension().location(), pos, kind, label.getString());
        client.player.displayClientMessage(Component.translatable("autoui.live.located",
                label, pos.getX(), pos.getY(), pos.getZ()), true);
        client.setScreen(null);
    }

    static void openDemo() {
        if (demo == null) demo = new DemoCanvasScreen();
        Minecraft.getInstance().setScreen(demo);
    }

    static void openLive() {
        Minecraft.getInstance().setScreen(new FactoryScreen());
    }

    static void openDag(Screen parent, LiveLineNetwork.LineSelection line) {
        openDag(parent, line, -1);
    }

    static void openDag(Screen parent, LiveLineNetwork.LineSelection line, int edge) {
        if (line == null || !hasDag()) return;
        Minecraft.getInstance().setScreen(new DagScreen(parent, line, OPEN, AutoUiClient::aimDag, edge));
    }

    private static void aimDag(DagScreen screen) {
        var client = Minecraft.getInstance();
        if (client.screen != screen || client.player == null) return;
        aimingDag = screen;
        client.setScreen(null);
        client.player.displayClientMessage(Component.translatable("autoui.dag.aiming"), true);
    }

    @EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
    public static final class GameEvents {
        private GameEvents() {}

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            var client = Minecraft.getInstance();
            if (client.level != lastLevel) {
                lastLevel = client.level;
                aimingDag = null;
                BlueprintPreviewScreen.forgetExport();
                LiveLineNetwork.clearSnapshot();
                DagNetwork.takeReply();
                requestedMediaLine = false;
            }
            if (client.level == null) {
                demo = null;
                return;
            }
            if (client.player != null && LiveLineNetwork.takeOpenConsoleRequest() && hasServer()) {
                aimingDag = null;
                openLive();
            }
            if (client.player != null && !requestedMediaLine && hasMedia()) {
                requestedMediaLine = true;
                send(Action.SYNC);
            }
            boolean sneak = client.options.keyShift.isDown();
            if (BIND_ENERGY.consumeClick() && client.screen == null && client.player != null) bindMedia(MediaKind.ENERGY, sneak);
            if (BIND_FLUID.consumeClick() && client.screen == null && client.player != null) bindMedia(MediaKind.FLUID, sneak);
            if (OPEN.consumeClick() && client.screen == null) {
                var returning = aimingDag;
                aimingDag = null;
                if (returning != null && hasDag()) client.setScreen(returning);
                else if (hasServer()) openLive();
                else openDemo();
            }
            if (client.screen == null) LiveLineNetwork.takeMediaReply();
        }
    }
}
