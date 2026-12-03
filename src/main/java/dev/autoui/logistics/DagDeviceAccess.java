package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.MachineHandle;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.Map;

final class DagDeviceAccess {
    record Port(Availability status, IItemHandler handler, MachineHandle furnace) {
        boolean accepts(ProbeScope scope, ItemStack stack) {
            return furnace == null || furnace.acceptsInput(scope.level(), stack);
        }
    }

    private DagDeviceAccess() {}

    static BlockHitResult pick(ServerPlayer player) {
        double reach = Math.min(5, player.blockInteractionRange());
        var start = player.getEyePosition();
        var end = start.add(player.getViewVector(1).scale(reach));
        double margin = 0.000001; // Vanilla's traversal extends slightly past both endpoints.
        var min = BlockPos.containing(Math.min(start.x, end.x) - margin, Math.min(start.y, end.y) - margin,
                Math.min(start.z, end.z) - margin);
        var max = BlockPos.containing(Math.max(start.x, end.x) + margin, Math.max(start.y, end.y) + margin,
                Math.max(start.z, end.z) + margin);
        if (!player.serverLevel().hasChunksAt(min, max)) return null;
        return player.pick(reach, 1, false) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }

    static String diagnostic(Availability status) {
        return switch (status) {
            case AVAILABLE -> "ok";
            case INACCESSIBLE -> "denied";
            default -> "unavailable";
        };
    }

    static Availability access(ProbeScope scope, BlockPos pos, Map<Integer, Device> devices) {
        var status = UniversalDeviceAdapter.containerAccessQuietly(scope, pos);
        if (status != Availability.AVAILABLE) return status;
        var partner = UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos);
        return partner != null && devices.values().stream().anyMatch(device -> partner.equals(device.pos()))
                ? Availability.INACCESSIBLE : Availability.AVAILABLE;
    }

    static Port port(ProbeScope scope, Device device, boolean output, Map<Integer, Device> devices) {
        var status = access(scope, device.pos(), devices);
        if (status != Availability.AVAILABLE) return new Port(status, null, null);
        var level = scope.level();
        var pos = device.pos();
        if (device.relay() || !device.block().equals(BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()))) {
            return new Port(Availability.MISSING, null, null);
        }
        if (level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity) {
            // The opposite side is not part of this edge; use the adapter's canonical face there.
            var handle = UniversalDeviceAdapter.probeMachine(scope, pos,
                    output ? null : device.input(), output ? device.output() : null);
            if (!handle.isAvailable()) return new Port(handle.status(), null, null);
            return new Port(Availability.AVAILABLE, output ? handle.value().output() : handle.value().input(), handle.value());
        }
        // Never substitute null or another side for an explicitly chosen capability face.
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, output ? device.output() : device.input());
        return handler == null || handler.getSlots() <= 0 ? new Port(Availability.MISSING, null, null)
                : new Port(Availability.AVAILABLE, handler, null);
    }

    static Availability relayAvailability(ProbeScope scope, Device device) {
        var status = scope.check(device.pos());
        if (status != Availability.AVAILABLE) return status;
        return device.relay() && scope.level().getBlockEntity(device.pos()) instanceof StockRelay.Entity relay && !relay.isRemoved()
                ? Availability.AVAILABLE : Availability.MISSING;
    }

    static String relayState(ProbeScope scope, Device device) {
        var status = relayAvailability(scope, device);
        if (status != Availability.AVAILABLE) return diagnostic(status);
        var view = new ScopedBlocks(scope);
        for (var direction : Direction.values()) {
            var neighbor = device.pos().relative(direction);
            var state = view.getBlockState(neighbor);
            if (state.getSignal(view, neighbor, direction) > 0) return "ok";
            if (!state.isRedstoneConductor(view, neighbor)) continue;
            // Match vanilla's one-block conduction without fetching inaccessible or unloaded neighbors.
            for (var face : Direction.values()) {
                var emitter = neighbor.relative(face);
                if (!device.pos().equals(emitter) && view.getBlockState(emitter).getDirectSignal(view, emitter, face) > 0) return "ok";
            }
        }
        return "gated";
    }

    /** Redstone wire can ask for more neighboring states while supplying its own signal. */
    private record ScopedBlocks(ProbeScope scope) implements BlockGetter {
        @Override public int getHeight() { return scope.level().getHeight(); }
        @Override public int getMinBuildHeight() { return scope.level().getMinBuildHeight(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) {
            return scope.check(pos) == Availability.AVAILABLE ? scope.level().getBlockEntity(pos) : null;
        }
        @Override public BlockState getBlockState(BlockPos pos) {
            return scope.check(pos) == Availability.AVAILABLE ? scope.level().getBlockState(pos) : Blocks.AIR.defaultBlockState();
        }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    }
}
