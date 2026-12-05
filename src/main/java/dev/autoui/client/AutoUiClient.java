package dev.autoui.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.AutoUi;
import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.highlight.CanvasLocator;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.BlueprintScanNetwork;
import dev.autoui.logistics.ControllerUpgradeNetwork;
import dev.autoui.logistics.DagFilterNetwork;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.Request;
import dev.autoui.logistics.PagedNetwork;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class AutoUiClient {
    private static final KeyMapping CLEAR_PINS = new KeyMapping("key.autoui.clear_pins", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F9, "key.categories.autoui");
    private static DemoCanvasScreen demo;
    private static boolean demoRequested;
    private static ClientLevel lastLevel;
    private static ControllerScreenSession consoleSession;

    private AutoUiClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(CLEAR_PINS);
    }

    private static boolean hasChannel(CustomPacketPayload.Type<?> type) {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && NetworkRegistry.hasChannel(connection, type.id());
    }

    private static boolean hasServer() { return hasChannel(Request.ID) && hasChannel(PagedWire.Page.ID); }
    static boolean canRenameLine() { return hasChannel(LiveLineNetwork.RenameLineRequest.ID); }
    static boolean hasUpgrades() { return hasChannel(ControllerUpgradeNetwork.Request.ID) && hasChannel(ControllerUpgradeNetwork.View.ID); }
    public static boolean hasDag() {
        return hasChannel(DagNetwork.ReadRequest.ID) && hasChannel(PagedWire.Page.ID)
                && hasChannel(CanvasEditNetwork.Request.ID);
    }
    public static boolean canEditFilters() { return hasChannel(DagFilterNetwork.Request.ID) && hasChannel(PagedWire.Page.ID); }
    public static boolean canJump() { return hasChannel(DagNetwork.JumpRequest.ID) && hasChannel(PagedWire.Page.ID); }
    static void renameLine(HostToken token, String lineId, String name) {
        if (canRenameLine()) PacketDistributor.sendToServer(new LiveLineNetwork.RenameLineRequest(token, lineId, name));
    }

    static void selectLine(HostToken token, String lineId) {
        if (hasChannel(LiveLineNetwork.SelectLineRequest.ID)) {
            PacketDistributor.sendToServer(new LiveLineNetwork.SelectLineRequest(token, lineId));
        }
    }

    static void send(HostToken token, Action action, String expectedLine) {
        if (hasServer() && (action == Action.SYNC || expectedLine != null)) {
            PacketDistributor.sendToServer(new Request(token, action, action == Action.SYNC ? null : expectedLine));
        }
    }

    public static Component blockingText(BlockingReason reason) {
        return Component.translatable("autoui.live.blocking." + reason.name().toLowerCase(Locale.ROOT));
    }

    static void locateGraphNode(HostToken token, String lineId, NodeView node, boolean fault) {
        var label = node.block() != null && node.block().toString().equals(node.name())
                ? BuiltInRegistries.BLOCK.getOptional(node.block()).map(block -> block.getName())
                    .orElseGet(() -> Component.literal(node.name()))
                : Component.literal(node.name());
        locateCanvasNode(token, lineId, node, 0, fault, label);
    }

    public static void locatePeerMember(HostToken token, String lineId, String peerLine, int node, MemberView member, Component label) {
        var client = Minecraft.getInstance();
        if (currentLine(token, lineId) && inHostWorld(token) && member.pos() != null) {
            CanvasLocator.locatePeer(client, peerLine, node, member.id(), member.pos(), label);
        }
    }

    public static void locateCanvasNode(HostToken token, String lineId, NodeView node, int member, boolean fault, Component label) {
        var client = Minecraft.getInstance();
        if (currentLine(token, lineId) && inHostWorld(token)) {
            CanvasLocator.locateNode(client, lineId, node, member, graphNodeKind(node, fault), label);
        }
    }

    static void locateBlock(HostToken token, BlockPos pos, HighlightTarget.Kind kind, Component label) {
        var client = Minecraft.getInstance();
        if (inHostWorld(token)) CanvasLocator.locateBlock(client, pos, kind, label);
    }

    private static boolean currentLine(HostToken token, String lineId) {
        var current = LiveLineNetwork.snapshot();
        return current != null && current.host() != null && token.equals(current.host().token())
                && lineId.equals(current.lineId());
    }

    static boolean inHostWorld(HostToken token) {
        var client = Minecraft.getInstance();
        return inLocateWorld(client) && token.equals(LiveLineNetwork.hostToken())
                && token.dimension().equals(client.level.dimension().location());
    }

    static boolean inLocateWorld(Minecraft client) {
        return client.level != null && client.level == lastLevel && client.player != null;
    }

    private static HighlightTarget.Kind graphNodeKind(NodeView node, boolean fault) {
        return fault ? HighlightTarget.Kind.FAULT
                : ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "stock_relay").equals(node.block())
                    ? HighlightTarget.Kind.RELAY : HighlightTarget.Kind.MACHINE;
    }

    private static void openDemo() {
        if (demo == null) demo = new DemoCanvasScreen();
        Minecraft.getInstance().setScreen(demo);
    }

    private static void openLive() {
        var host = LiveLineNetwork.host();
        if (host == null || !host.role().canRead() || !host.token().equals(LiveLineNetwork.hostToken())) return;
        closeConsoleSession();
        consoleSession = new ControllerScreenSession(host.token());
        Minecraft.getInstance().setScreen(new FactoryScreen(consoleSession));
    }

    private static void closeConsoleSession() {
        if (consoleSession != null) consoleSession.close();
        consoleSession = null;
    }

    static void openDag(ControllerScreen parent, LiveLineNetwork.LineSelection line) {
        openDag(parent, line, -1, null);
    }

    static void openDag(ControllerScreen parent, LiveLineNetwork.LineSelection line, int edge, MediaType layer) {
        var live = parent.liveSnapshot();
        if (line == null || live == null || !line.id().equals(live.lineId()) || !hasDag()) return;
        parent.showChild(new DagScreen(parent, line, edge, layer));
    }

    @EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
    public static final class GameEvents {
        private GameEvents() {}

        @SubscribeEvent
        public static void registerCommands(RegisterClientCommandsEvent event) {
            event.getDispatcher().register(Commands.literal("autoui").then(Commands.literal("demo").executes(context -> {
                demoRequested = true;
                return 1;
            })));
        }

        @SubscribeEvent
        public static void onLogin(ClientPlayerNetworkEvent.LoggingIn event) {
            PagedNetwork.clientConnection(event.getConnection());
        }

        @SubscribeEvent
        public static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
            closeConsoleSession();
            demoRequested = false;
            PagedNetwork.clientConnection(null);
        }

        @SubscribeEvent
        public static void onSystemChat(ClientChatReceivedEvent.System event) {
            if (event.isOverlay()) RegistrarClient.feedback(event.getMessage());
        }

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            var client = Minecraft.getInstance();
            if (client.level != lastLevel) {
                closeConsoleSession();
                lastLevel = client.level;
                BlueprintPreviewScreen.forgetExport();
                BlueprintScanNetwork.clear();
                PagedNetwork.clearClient();
                LiveLineNetwork.clearSnapshot();
                DagNetwork.clearJump();
                DagNetwork.clearRead();
                CanvasEditNetwork.clear();
            }
            if (consoleSession != null && (client.screen == null || !consoleSession.active(LiveLineNetwork.hostToken()))) {
                closeConsoleSession();
            }
            PagedNetwork.clientTick();
            boolean connected = hasServer();
            if (client.level == null) {
                demo = null;
                demoRequested = false;
                RegistrarClient.tick(client);
                return;
            }
            if (connected && client.player != null) BlueprintScanNetwork.clientTick();
            if (client.player != null && LiveLineNetwork.takeOpenConsoleRequest() && connected) {
                demoRequested = false;
                openLive();
            }
            RegistrarClient.tick(client);
            if (CLEAR_PINS.consumeClick() && client.screen == null && client.player != null) {
                WorldHighlighter.clearPins();
                client.player.displayClientMessage(Component.translatable("autoui.locate.cleared"), true);
            }
            if (demoRequested && client.player != null) {
                demoRequested = false;
                openDemo();
            }
        }
    }
}
