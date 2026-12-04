package dev.autoui.logistics.adapter;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.CookingRecipeKind;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.VanillaCookingFace;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.SidedInvWrapper;

/**
 * Live Minecraft/NeoForge world probing implementation isolated from {@link UniversalDeviceAdapter}
 * so pure-Java helper methods on {@link UniversalDeviceAdapter} verify cleanly in standalone JUnit tests.
 */
final class UniversalDeviceWorldProbe {
    private static final int VANILLA_INGREDIENT = 0, VANILLA_RESULT = 2;

    private UniversalDeviceWorldProbe() {}

    static ProbeResult<IItemHandler> probeContainer(ProbeScope scope, BlockPos pos, Direction side) {
        var access = containerAccess(scope, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access, null);
        }
        var level = scope.level();
        var handler = scope.anchored() && side == null ? null : level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        if (handler == null && (side != null || scope.anchored())) {
            // An unsided query cannot override an explicitly sided interface.
            if (hasOtherItemFace(level, pos, side)) return new ProbeResult<>(Availability.INACCESSIBLE, null);
            handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
            if (handler != null && scope.anchored()) return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        if (handler == null) {
            return new ProbeResult<>(Availability.MISSING, null);
        }
        if (handler.getSlots() <= 0) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return new ProbeResult<>(Availability.AVAILABLE, handler);
    }

    private static boolean hasOtherItemFace(ServerLevel level, BlockPos pos, Direction checked) {
        for (var face : Direction.values()) {
            if (face == checked) continue;
            var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, face);
            if (handler != null && handler.getSlots() > 0) return true;
        }
        return false;
    }

    static VanillaCookingFace vanillaCookingFace(BlockEntity entity, IItemHandler handler, Direction side) {
        if (handler.getClass() != SidedInvWrapper.class || !(entity instanceof AbstractFurnaceBlockEntity furnace)) return null;
        var kind = switch (furnace) {
            case FurnaceBlockEntity value when value.getClass() == FurnaceBlockEntity.class -> CookingRecipeKind.SMELTING;
            case BlastFurnaceBlockEntity value when value.getClass() == BlastFurnaceBlockEntity.class -> CookingRecipeKind.BLASTING;
            case SmokerBlockEntity value when value.getClass() == SmokerBlockEntity.class -> CookingRecipeKind.SMOKING;
            default -> null;
        };
        // Stock wrapper equality verifies both backing inventory and side. Never transfer through the comparison wrapper.
        if (kind == null || !handler.equals(new SidedInvWrapper(furnace, side))) return null;
        int ingredient = -1, result = -1;
        var slots = furnace.getSlotsForFace(side);
        for (int index = 0; index < slots.length; index++) {
            if (slots[index] == VANILLA_INGREDIENT) ingredient = index;
            if (slots[index] == VANILLA_RESULT) result = index;
        }
        return new VanillaCookingFace(kind, ingredient, result);
    }

    static BlockPos connectedChestPartner(BlockState state, BlockPos pos) {
        return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                ? pos.relative(ChestBlock.getConnectedDirection(state)) : null;
    }

    static Availability containerAccess(ProbeScope scope, BlockPos pos) {
        return containerAccess(scope, pos, false);
    }

    static Availability containerAccess(ProbeScope scope, BlockPos pos, boolean quietLocks) {
        var access = scope.check(pos);
        if (access != Availability.AVAILABLE) return access;
        var level = scope.level();
        if (!isBlockEntityAccessible(level.getBlockEntity(pos), scope, quietLocks)) {
            return Availability.INACCESSIBLE;
        }
        var partnerPos = connectedChestPartner(level.getBlockState(pos), pos);
        if (partnerPos != null) {
            var partnerAccess = scope.check(partnerPos);
            if (partnerAccess != Availability.AVAILABLE) return partnerAccess;
            if (!isBlockEntityAccessible(level.getBlockEntity(partnerPos), scope, quietLocks)) {
                return Availability.INACCESSIBLE;
            }
        }
        return Availability.AVAILABLE;
    }

    private static boolean isBlockEntityAccessible(BlockEntity blockEntity, ProbeScope scope, boolean quietLocks) {
        if (blockEntity instanceof RandomizableContainerBlockEntity lootable && lootable.getLootTable() != null) {
            return false;
        }
        if (!(blockEntity instanceof BaseContainerBlockEntity lockable)) return true;
        var player = scope.player();
        if (player == null) return LockCode.NO_LOCK.equals(lockable.lockKey);
        // canOpen can send chat and play a sound for a bad key, even during a background probe.
        return (!quietLocks || lockable.lockKey.unlocksWith(player.getMainHandItem())) && lockable.canOpen(player);
    }
}
