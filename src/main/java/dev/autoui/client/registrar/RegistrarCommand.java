package dev.autoui.client.registrar;

import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;

record RegistrarCommand(String operation, String scope, String value, int number) {
    static RegistrarCommand reference(String line, String device, int array) {
        return new RegistrarCommand("REFERENCE", line, device, array);
    }

    static RegistrarCommand detach(String line, String device) {
        return new RegistrarCommand("REMOVE", line, device, 0);
    }

    static RegistrarCommand port(String line, int node, String device, MediaType media, RelativeFace face) {
        return new RegistrarCommand("PORT", line, media.name() + ":" + face.name() + ":" + device, node);
    }
}
