package dev.autoui.client;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class DemoCommandTest {
    @Test
    void standaloneDemoRegistersOnlyItsClientCommand() {
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        var bus = BusBuilder.builder().build();
        bus.register(AutoUiClient.GameEvents.class);
        bus.post(new RegisterClientCommandsEvent(dispatcher, null));

        var demo = dispatcher.findNode(List.of("autoui", "demo"));
        assertNotNull(demo, "the demo is reached through /autoui demo");
        assertNotNull(demo.getCommand());
        assertNull(dispatcher.findNode(List.of("autoui")).getCommand(), "the root stays available to the server");
        assertNull(dispatcher.findNode(List.of("autoui", "controller")), "controller commands stay on the server");
    }
}
