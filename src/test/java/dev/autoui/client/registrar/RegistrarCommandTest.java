package dev.autoui.client.registrar;

import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RegistrarCommandTest {
    @Test
    void referencingAGlobalDeviceAddressesTheCanvasNotTheDeviceOwner() {
        String id = "4d7399a0-8c9a-49f2-91ce-45be52ee3589";
        assertEquals(new RegistrarCommand("REFERENCE", "line-8", id, -1), RegistrarCommand.reference("line-8", id, -1));
        assertEquals(new RegistrarCommand("REFERENCE", "line-8", id, 21), RegistrarCommand.reference("line-8", id, 21));
        assertEquals(new RegistrarCommand("REMOVE", "line-8", id, 0), RegistrarCommand.detach("line-8", id));
    }

    @Test
    void furnacePortPickerOnlyOffersUsableDirectionsAndOff() {
        var furnace = net.minecraft.resources.ResourceLocation.withDefaultNamespace("furnace");
        assertEquals(PortMode.OUTPUT, PortMode.OFF.next(furnace, MediaType.ITEM, RelativeFace.DOWN));
        assertEquals(PortMode.OFF, PortMode.OUTPUT.next(furnace, MediaType.ITEM, RelativeFace.DOWN));
        assertEquals(PortMode.INPUT, PortMode.OFF.next(furnace, MediaType.ITEM, RelativeFace.UP));
        assertEquals(PortMode.OFF, PortMode.INPUT.next(furnace, MediaType.ITEM, RelativeFace.UP));
        assertEquals(PortMode.OFF, PortMode.OFF.next(furnace, MediaType.ITEM, RelativeFace.LEFT));
    }

    @Test
    void cyclingAPortSendsTheDesiredModeForTheDeviceIdentityAndRelativeFace() {
        String id = "4d7399a0-8c9a-49f2-91ce-45be52ee3589";
        var mode = PortMode.OFF;
        for (int expected : new int[] {33, 34, 35, 32}) {
            mode = mode.next();
            assertEquals(new RegistrarCommand("PORT", "line-8", id, expected),
                    RegistrarCommand.port("line-8", id, MediaType.FLUID, RelativeFace.LEFT, mode));
        }
    }
}
