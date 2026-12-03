package dev.autoui.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.AutoUi;
import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.LiveLineNetwork.Request;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.model.Endpoint;
import dev.autoui.logistics.model.Status;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.lwjgl.glfw.GLFW;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class AutoUiClient {
    private static final KeyMapping OPEN = new KeyMapping("key.autoui.open", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8, "key.categories.autoui");
    private static final KeyMapping BIND_SOURCE = new KeyMapping("key.autoui.bind_source", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F6, "key.categories.autoui");
    private static final KeyMapping BIND_TARGET = new KeyMapping("key.autoui.bind_target", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F7, "key.categories.autoui");
    private static final KeyMapping BIND_MACHINE = new KeyMapping("key.autoui.bind_machine", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F9, "key.categories.autoui");
    private static final KeyMapping TOGGLE_SOURCE_MEMBER = new KeyMapping("key.autoui.toggle_source_member",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F10, "key.categories.autoui");
    private static final KeyMapping BIND_ENERGY = new KeyMapping("key.autoui.bind_energy",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_J, "key.categories.autoui");
    private static final KeyMapping BIND_FLUID = new KeyMapping("key.autoui.bind_fluid",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, "key.categories.autoui");
    private static FactoryScreen screen;
    private static FactoryScreen liveCanvas;
    private static DagScreen aimingDag;
    private static ClientLevel lastLevel;
    private static boolean requestedMediaLine;

    private AutoUiClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(OPEN);
        event.register(BIND_SOURCE);
        event.register(BIND_TARGET);
        event.register(BIND_MACHINE);
        event.register(TOGGLE_SOURCE_MEMBER);
        event.register(BIND_ENERGY);
        event.register(BIND_FLUID);
    }

    static boolean matchesKey(int key, int scanCode) {
        return OPEN.matches(key, scanCode);
    }

    static Component groupKey(GroupKind kind) {
        if (kind == GroupKind.SOURCE) return TOGGLE_SOURCE_MEMBER.getTranslatedKeyMessage();
        return Component.empty().append(Minecraft.getInstance().options.keyShift.getTranslatedKeyMessage())
                .append(" + ").append((kind == GroupKind.MACHINE ? BIND_MACHINE : BIND_TARGET).getTranslatedKeyMessage());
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
            var message = snapshot.status() == Status.CONTROLLER_REQUIRED
                    ? ControllerUi.required() : Component.translatable("autoui.live.status.unauthorized");
            Minecraft.getInstance().player.displayClientMessage(message, true);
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

    static void send(Action action) {
        var snapshot = LiveLineNetwork.snapshot();
        send(action, snapshot == null ? null : snapshot.lineId());
    }

    static void send(Action action, String expectedLine) {
        if (hasServer()) PacketDistributor.sendToServer(new Request(action, action == Action.SYNC ? null : expectedLine));
    }

    static boolean hasMemberInspector() { return hasChannel(LiveLineNetwork.MemberRequest.ID); }

    static void requestMembers(Endpoint removal, String expectedLine, GroupKind kind) {
        if (hasMemberInspector()) PacketDistributor.sendToServer(new LiveLineNetwork.MemberRequest(removal, expectedLine, kind));
    }

    record DeviceLocation(BlockPos pos, HighlightTarget.Kind kind, Component label) {}

    static void locateBlocks(List<DeviceLocation> targets) {
        var client = Minecraft.getInstance();
        var level = client.level;
        if (targets.isEmpty() || level == null || level != lastLevel || client.player == null) return;
        var dimension = level.dimension().location();
        for (var target : targets) {
            WorldHighlighter.locate(dimension, target.pos(), target.kind(), target.label().getString());
        }
        var first = targets.getFirst();
        var pos = first.pos();
        var message = targets.size() == 1
                ? Component.translatable("autoui.live.located", first.label(), pos.getX(), pos.getY(), pos.getZ())
                : Component.translatable("autoui.live.located_multiple", targets.size(), pos.getX(), pos.getY(), pos.getZ());
        client.player.displayClientMessage(message, true);
        client.setScreen(null);
    }

    static void openDemo() {
        if (screen == null) screen = new FactoryScreen();
        Minecraft.getInstance().setScreen(screen);
    }

    static void openLive() {
        Minecraft.getInstance().setScreen(new LiveLineScreen(BIND_SOURCE.getTranslatedKeyMessage(),
                BIND_TARGET.getTranslatedKeyMessage(), BIND_MACHINE.getTranslatedKeyMessage()));
    }

    static void openLiveCanvas() {
        var client = Minecraft.getInstance();
        if (liveCanvas == null) liveCanvas = FactoryScreen.live(layoutFile(client));
        client.setScreen(liveCanvas);
    }

    static void openDag(LiveLineScreen parent, LiveLineNetwork.LineSelection line) {
        if (line == null || !hasDag()) return;
        Minecraft.getInstance().setScreen(new DagScreen(parent, line, OPEN, AutoUiClient::aimDag));
    }

    private static void aimDag(DagScreen screen) {
        var client = Minecraft.getInstance();
        if (client.screen != screen || client.player == null) return;
        aimingDag = screen;
        client.setScreen(null);
        client.player.displayClientMessage(Component.translatable("autoui.dag.aiming"), true);
    }

    private static Path layoutFile(Minecraft client) {
        var localServer = client.getSingleplayerServer();
        var remote = client.getCurrentServer();
        if (client.level == null || client.player == null || (localServer == null && remote == null)) return null;
        String world = localServer != null ? "local:" + localServer.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()
                : "remote:" + remote.ip.strip().toLowerCase(java.util.Locale.ROOT);
        var key = world + '\n' + client.level.dimension().location() + '\n' + client.player.getUUID();
        var id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        return client.gameDirectory.toPath().resolve("config").resolve("autoui-layouts").resolve(id + ".properties");
    }

    @EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
    public static final class GameEvents {
        private GameEvents() {}

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            var client = Minecraft.getInstance();
            if (client.level != lastLevel) {
                lastLevel = client.level;
                liveCanvas = null;
                aimingDag = null;
                BlueprintPreviewScreen.forgetExport();
                LiveLineNetwork.clearSnapshot();
                DagNetwork.takeReply();
                requestedMediaLine = false;
            }
            if (client.level == null) {
                screen = null;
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
            if (BIND_SOURCE.consumeClick() && client.screen == null) send(sneak ? Action.TOGGLE_SOURCE_MEMBER : Action.BIND_SOURCE);
            if (BIND_TARGET.consumeClick() && client.screen == null) send(sneak ? Action.TOGGLE_TARGET_MEMBER : Action.BIND_TARGET);
            if (BIND_MACHINE.consumeClick() && client.screen == null) send(sneak ? Action.TOGGLE_MACHINE_MEMBER : Action.BIND_MACHINE);
            if (TOGGLE_SOURCE_MEMBER.consumeClick() && client.screen == null) send(Action.TOGGLE_SOURCE_MEMBER);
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
