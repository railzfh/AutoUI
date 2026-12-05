package dev.autoui.compat.jade;

import dev.autoui.AutoUi;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.ControllerAccess;
import dev.autoui.logistics.FactoryController;
import dev.autoui.logistics.RegistrarSessions;
import dev.autoui.logistics.RegistrarSessions.DeviceRead;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import snownee.jade.api.BlockAccessor;
import snownee.jade.api.IBlockComponentProvider;
import snownee.jade.api.IServerDataProvider;
import snownee.jade.api.ITooltip;
import snownee.jade.api.IWailaClientRegistration;
import snownee.jade.api.IWailaCommonRegistration;
import snownee.jade.api.IWailaPlugin;
import snownee.jade.api.WailaPlugin;
import snownee.jade.api.config.IPluginConfig;

/** Discovered by Jade. Neither common setup nor AutoUI's client setup references this plugin. */
@WailaPlugin
public final class RegistrarJadePlugin implements IWailaPlugin {
    @Override
    public void register(IWailaCommonRegistration registration) {
        registration.registerBlockDataProvider(Ownership.INSTANCE, Block.class);
    }

    @Override
    public void registerClient(IWailaClientRegistration registration) {
        registration.registerBlockComponent(Ownership.INSTANCE, Block.class);
    }

    private enum Ownership implements IBlockComponentProvider, IServerDataProvider<BlockAccessor> {
        INSTANCE;

        private static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "ownership");
        private static final String DATA = "autoui_registrar";

        @Override
        public ResourceLocation getUid() { return ID; }

        @Override
        public boolean shouldRequestData(BlockAccessor target) {
            return !target.isFakeBlock() && (target.getBlock() instanceof FactoryController
                    || !target.getLevel().isClientSide() || RegistrarClient.hudContextReady());
        }

        @Override
        public void appendServerData(CompoundTag tag, BlockAccessor target) {
            if (target.isFakeBlock() || !(target.getPlayer() instanceof ServerPlayer actor)) return;
            var level = actor.serverLevel();
            var pos = target.getPosition();
            if (target.getLevel() != level || !level.hasChunkAt(pos) || !actor.canInteractWithBlock(pos, 1.0)) return;
            var row = new CompoundTag();
            if (target.getBlock() instanceof FactoryController) {
                var ref = ControllerAccess.hostAt(level, pos);
                var graph = ref == null ? null : ControllerAccess.boundReadGraph(actor, ref);
                if (graph == null || graph.scope() == null) return;
                row.putUUID("host", ref.hostId());
                row.putInt("radius", graph.scope().controllerRadius());
            } else {
                var read = RegistrarSessions.deviceRead(actor, pos);
                if (read == null) return;
                row.putUUID("host", read.host());
                row.putUUID("device", read.device());
                row.putString("line", read.line());
                if (read.consoleSession() != null) row.putUUID("session", read.consoleSession());
            }
            row.putUUID("actor", actor.getUUID());
            row.putString("dimension", level.dimension().location().toString());
            row.putLong("pos", pos.asLong());
            tag.put(DATA, row);
        }

        @Override
        public void appendTooltip(ITooltip tooltip, BlockAccessor target, IPluginConfig config) {
            var data = target.getServerData();
            if (target.isFakeBlock() || data == null || !data.contains(DATA, Tag.TAG_COMPOUND)) return;
            var row = data.getCompound(DATA);
            if (!row.hasUUID("host") || !row.hasUUID("actor") || !row.getUUID("actor").equals(target.getPlayer().getUUID())
                    || !target.getLevel().dimension().location().toString().equals(row.getString("dimension"))
                    || !row.contains("pos", Tag.TAG_LONG) || row.getLong("pos") != target.getPosition().asLong()) return;
            if (target.getBlock() instanceof FactoryController) {
                if (target.getBlockEntity() instanceof FactoryController.Entity entity && row.getUUID("host").equals(entity.controllerId())
                        && row.getInt("radius") > 0) {
                    tooltip.add(Component.translatable("autoui.jade.controller_range", row.getInt("radius")));
                }
                return;
            }
            if (!row.hasUUID("device")) return;
            var proof = new DeviceRead(row.getUUID("host"), row.hasUUID("session") ? row.getUUID("session") : null,
                    row.getString("line"), row.getUUID("device"));
            var device = RegistrarClient.hudDevice(target.getLevel(), target.getPosition(),
                    BuiltInRegistries.BLOCK.getKey(target.getBlock()), proof);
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
