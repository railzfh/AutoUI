package dev.autoui.client.registrar;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import dev.autoui.logistics.registry.RegistrarPorts;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.Locale;

enum PortMode {
    OFF, INPUT, OUTPUT, BOTH;

    private static final PortMode[] MODES = values();

    PortMode next() { return MODES[(ordinal() + 1) % RegistrarPorts.MODE_COUNT]; }

    PortMode next(ResourceLocation block, MediaType media, RelativeFace face) {
        var candidate = next();
        while (!candidate.allowed(block, media, face)) candidate = candidate.next();
        return candidate;
    }

    boolean allowed(ResourceLocation block, MediaType media, RelativeFace face) {
        return (ordinal() & ~RegistrarPorts.allowedModes(block, media, face)) == 0;
    }

    Component label() {
        return Component.translatable("autoui.registrar.port." + name().toLowerCase(Locale.ROOT));
    }

    static int slot(MediaType media, RelativeFace face) {
        return media.ordinal() * DagGraph.FACE_COUNT + face.code();
    }

    static PortMode at(RegistrarPorts ports, MediaType media, RelativeFace face) {
        int input = ports.allows(media, face.code(), false) ? Port.INPUT : 0;
        int output = ports.allows(media, face.code(), true) ? Port.OUTPUT : 0;
        return MODES[input | output];
    }
}
