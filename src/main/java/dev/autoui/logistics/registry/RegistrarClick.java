package dev.autoui.logistics.registry;

import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

public final class RegistrarClick {
    private RegistrarClick() {}

    public enum Kind { REGISTER, REGISTER_SNEAK, RETAG, UPDATE, REBIND, DELETE_HINT, UNREGISTER }

    public static Kind choose(boolean deleting, boolean rebinding, boolean registered, boolean sneak) {
        if (deleting) return sneak ? Kind.UNREGISTER : Kind.DELETE_HINT;
        if (rebinding) return Kind.REBIND;
        if (registered) return sneak ? Kind.UPDATE : Kind.RETAG;
        return sneak ? Kind.REGISTER_SNEAK : Kind.REGISTER;
    }

    public static String rejection(Kind kind, Direction side, ResourceLocation actual, ResourceLocation expected) {
        return switch (kind) {
            case RETAG, DELETE_HINT, UNREGISTER -> null;
            default -> side == null || !side.getAxis().isHorizontal() ? "horizontal_only"
                    : expected != null && !expected.equals(actual) ? "type_mismatch" : null;
        };
    }
}
