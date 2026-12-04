package dev.autoui.logistics.registry;

import dev.autoui.logistics.dag.MediaType;
import net.minecraft.resources.ResourceLocation;

public final class RegistrarPorts {
    private RegistrarPorts() {}

    /** Vanilla cooking adapters expose the ingredient inlet and result outlet; fuel inventory is isolated. */
    public static boolean canDeclare(ResourceLocation block, MediaType media, RelativeFace face) {
        if (block == null) return false;
        if (media != MediaType.ITEM || !"minecraft".equals(block.getNamespace())) return true;
        return switch (block.getPath()) {
            case "furnace", "blast_furnace", "smoker" -> face == RelativeFace.UP || face == RelativeFace.DOWN;
            default -> true;
        };
    }
}
