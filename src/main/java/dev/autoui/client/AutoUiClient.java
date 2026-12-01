package dev.autoui.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Request;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.lwjgl.glfw.GLFW;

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
    private static FactoryScreen screen;
    private static FactoryScreen liveCanvas;
    private static ClientLevel lastLevel;

    private AutoUiClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(OPEN);
        event.register(BIND_SOURCE);
        event.register(BIND_TARGET);
        event.register(BIND_MACHINE);
    }

    static boolean matchesKey(int key, int scanCode) {
        return OPEN.matches(key, scanCode);
    }

    static boolean hasServer() {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && NetworkRegistry.hasChannel(connection, Request.ID.id());
    }

    static void send(Action action) {
        if (hasServer()) PacketDistributor.sendToServer(new Request(action));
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
        if (liveCanvas == null) liveCanvas = new FactoryScreen(true);
        Minecraft.getInstance().setScreen(liveCanvas);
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
                LiveLineNetwork.clearSnapshot();
            }
            if (client.level == null) {
                screen = null;
                return;
            }
            if (BIND_SOURCE.consumeClick() && client.screen == null) send(Action.BIND_SOURCE);
            if (BIND_TARGET.consumeClick() && client.screen == null) send(Action.BIND_TARGET);
            if (BIND_MACHINE.consumeClick() && client.screen == null) send(Action.BIND_MACHINE);
            if (OPEN.consumeClick() && client.screen == null) {
                if (hasServer()) openLive();
                else openDemo();
            }
        }
    }
}
