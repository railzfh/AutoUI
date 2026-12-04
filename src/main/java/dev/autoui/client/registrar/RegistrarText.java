package dev.autoui.client.registrar;

import dev.autoui.client.registrar.RegistrarView.Device;
import dev.autoui.client.registrar.RegistrarView.Scope;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;

import static dev.autoui.client.registrar.RegistrarView.GLOBAL;

final class RegistrarText {
    private RegistrarText() {}

    static Component t(String key, Object... args) { return Component.translatable("autoui.registrar." + key, args); }

    static Component scopeName(Scope option) {
        return option == null ? t("scope.none") : GLOBAL.equals(option.id()) ? t("scope.global") : Component.literal(option.name());
    }

    static Component deviceName(Device device) {
        var name = BuiltInRegistries.BLOCK.getOptional(device.block())
                .<Component>map(block -> block.getName()).orElseGet(() -> Component.literal(device.block().toString()));
        return device.lost() ? t("device_lost", name) : name;
    }

    static Component deviceLocation(Scope owner, Device device) {
        var pos = device.pos();
        return ownedBy(owner, t("device_location", deviceName(device), pos.getX(), pos.getY(), pos.getZ()));
    }

    static Component ownedBy(Scope owner, Component title) {
        return t("bound_scope", scopeName(owner), title);
    }
}
