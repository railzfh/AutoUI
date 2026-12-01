package dev.autoui.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.autoui.AutoUi;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import org.lwjgl.glfw.GLFW;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class AutoUiClient {
    private static final KeyMapping OPEN = new KeyMapping("key.autoui.open", InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8, "key.categories.autoui");
    private static FactoryScreen screen;

    private AutoUiClient() {}

    @SubscribeEvent
    public static void registerKeys(RegisterKeyMappingsEvent event) {
        event.register(OPEN);
    }

    static boolean matchesKey(int key, int scanCode) {
        return OPEN.matches(key, scanCode);
    }

    @EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
    public static final class GameEvents {
        private GameEvents() {}

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            var client = Minecraft.getInstance();
            if (client.level == null) {
                screen = null;
                return;
            }
            if (OPEN.consumeClick() && client.screen == null) {
                if (screen == null) screen = new FactoryScreen();
                client.setScreen(screen);
            }
        }
    }
}
