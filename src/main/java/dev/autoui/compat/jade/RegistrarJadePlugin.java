package dev.autoui.compat.jade;

import dev.autoui.AutoUi;
import dev.autoui.client.registrar.RegistrarClient;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import snownee.jade.api.BlockAccessor;
import snownee.jade.api.IBlockComponentProvider;
import snownee.jade.api.ITooltip;
import snownee.jade.api.IWailaClientRegistration;
import snownee.jade.api.IWailaPlugin;
import snownee.jade.api.WailaPlugin;
import snownee.jade.api.config.IPluginConfig;

/** Discovered by Jade. Neither common setup nor AutoUI's client setup references this plugin. */
@WailaPlugin
public final class RegistrarJadePlugin implements IWailaPlugin {
    @Override
    public void registerClient(IWailaClientRegistration registration) {
        registration.registerBlockComponent(Ownership.INSTANCE, Block.class);
    }

    private enum Ownership implements IBlockComponentProvider {
        INSTANCE;

        private static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ownership");

        @Override
        public ResourceLocation getUid() { return ID; }

        @Override
        public void appendTooltip(ITooltip tooltip, BlockAccessor target, IPluginConfig config) {
            if (target.isFakeBlock()) return;
            var device = RegistrarClient.hudDevice(target.getLevel(), target.getPosition(),
                    BuiltInRegistries.BLOCK.getKey(target.getBlock()));
            if (device == null) return;
            var owner = device.global() ? Component.translatable("autoui.registrar.scope.global")
                    : Component.literal(device.ownerName());
            tooltip.add(Component.literal("● ").withColor(device.rgb()).append(owner.copy().withColor(0xFFFFFF)));
            if (device.arrayName() != null)
                tooltip.add(Component.translatable("autoui.registrar.hud.array", device.arrayName()));
            if (!device.tags().isEmpty())
                tooltip.add(Component.translatable("autoui.jade.tags", String.join(", ", device.tags())));
        }
    }
}
