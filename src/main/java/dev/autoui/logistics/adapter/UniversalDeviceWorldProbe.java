package dev.autoui.logistics.adapter;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.AmountPair;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.CookingRecipeKind;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.MachineHandle;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SingleSlotItemHandler;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SlotCounts;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.LockCode;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.SidedInvWrapper;

import java.util.Optional;

/**
 * Live Minecraft/NeoForge world probing implementation isolated from {@link UniversalDeviceAdapter}
 * so pure-Java helper methods on {@link UniversalDeviceAdapter} verify cleanly in standalone JUnit tests.
 */
final class UniversalDeviceWorldProbe {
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
            if (hasOtherItemFace(level, pos, side, null)) return new ProbeResult<>(Availability.INACCESSIBLE, null);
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

    static boolean canBindMachine(ProbeScope scope, BlockPos pos) {
        if (containerAccess(scope, pos) != Availability.AVAILABLE) return false;
        var level = scope.level();
        if (level.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity) return true;
        var unsided = scope.anchored() ? null : level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
        return unsided != null && unsided.getSlots() > 0 || hasOtherItemFace(level, pos, null, null);
    }

    private static boolean hasOtherItemFace(ServerLevel level, BlockPos pos, Direction checkedIn, Direction checkedOut) {
        for (var face : Direction.values()) {
            if (face == checkedIn || face == checkedOut) continue;
            var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, face);
            if (handler != null && handler.getSlots() > 0) return true;
        }
        return false;
    }

    static ProbeResult<MachineHandle> probeMachine(ProbeScope scope, BlockPos pos, Direction inputSide, Direction outputSide) {
        var access = containerAccess(scope, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access, null);
        }
        var level = scope.level();
        var state = level.getBlockState(pos);
        var blockEntity = level.getBlockEntity(pos);
        var effectiveIn = inputSide == null ? Direction.UP : inputSide;
        var effectiveOut = outputSide == null ? Direction.DOWN : outputSide;

        if (blockEntity instanceof AbstractFurnaceBlockEntity furnace) {
            int inputSlot = faceSlot(furnace, effectiveIn, 0);
            int outputSlot = faceSlot(furnace, effectiveOut, 2);
            if (inputSlot < 0 || outputSlot < 0) {
                return new ProbeResult<>(Availability.INACCESSIBLE, null);
            }
            var inputWrapper = new SingleSlotItemHandler(
                    new SidedInvWrapper(furnace, effectiveIn), inputSlot, true, false);
            // The selected face can also expose the fuel slot. Only expose the result.
            var outputWrapper = new SingleSlotItemHandler(
                    new SidedInvWrapper(furnace, effectiveOut), outputSlot, false, true);
            var machineState = state.hasProperty(AbstractFurnaceBlock.LIT)
                    ? (state.getValue(AbstractFurnaceBlock.LIT) ? MachineState.LIT : MachineState.IDLE)
                    : detectMachineState(state);
            var recipeKind = cookingRecipeFor(furnace).orElse(CookingRecipeKind.SMELTING);
            return new ProbeResult<>(Availability.AVAILABLE,
                    new MachineHandle(inputWrapper, outputWrapper, machineState, recipeKind));
        }

        var input = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, effectiveIn);
        var output = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, effectiveOut);
        if (input == null && output == null) {
            boolean hasItemCapability = hasOtherItemFace(level, pos, effectiveIn, effectiveOut)
                    || level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null) != null;
            return new ProbeResult<>(hasItemCapability ? Availability.INACCESSIBLE : Availability.MISSING, null);
        }
        if (input == null || output == null || input.getSlots() <= 0 || output.getSlots() <= 0) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return new ProbeResult<>(Availability.AVAILABLE,
                new MachineHandle(input, output, detectMachineState(state), null));
    }

    private static int faceSlot(AbstractFurnaceBlockEntity furnace, Direction side, int slot) {
        var slots = furnace.getSlotsForFace(side);
        for (int index = 0; index < slots.length; index++) if (slots[index] == slot) return index;
        return -1;
    }

    static DeviceTelemetry probeTelemetry(ProbeScope scope, BlockPos pos, Direction side) {
        if (containerAccess(scope, pos) != Availability.AVAILABLE) return DeviceTelemetry.UNKNOWN;
        var level = scope.level();
        return readings(queryCapability(level, Capabilities.ItemHandler.BLOCK, pos, false, side, null),
                queryCapability(level, Capabilities.EnergyStorage.BLOCK, pos, false, side, null),
                queryCapability(level, Capabilities.FluidHandler.BLOCK, pos, false, side, null));
    }

    static DeviceTelemetry probeMachineTelemetry(ProbeScope scope, BlockPos pos, Direction inputSide, Direction outputSide) {
        if (containerAccess(scope, pos) != Availability.AVAILABLE) return DeviceTelemetry.UNKNOWN;
        var level = scope.level();
        return readings(queryCapability(level, Capabilities.ItemHandler.BLOCK, pos, true, null, inputSide, outputSide),
                queryCapability(level, Capabilities.EnergyStorage.BLOCK, pos, true, null, inputSide, outputSide),
                queryCapability(level, Capabilities.FluidHandler.BLOCK, pos, true, null, inputSide, outputSide));
    }

    private static DeviceTelemetry readings(IItemHandler items, IEnergyStorage energy, IFluidHandler fluids) {
        var counts = countInventorySlots(items);
        var electricity = summarizeEnergy(energy);
        var liquid = summarizeFluid(fluids);
        return new DeviceTelemetry(counts.occupied(), counts.total(), electricity.current(), electricity.capacity(),
                liquid.current(), liquid.capacity());
    }

    static Optional<CookingRecipeKind> cookingRecipeFor(AbstractFurnaceBlockEntity furnace) {
        if (furnace instanceof BlastFurnaceBlockEntity) return Optional.of(CookingRecipeKind.BLASTING);
        if (furnace instanceof SmokerBlockEntity) return Optional.of(CookingRecipeKind.SMOKING);
        if (furnace instanceof FurnaceBlockEntity) return Optional.of(CookingRecipeKind.SMELTING);
        return furnace != null ? Optional.of(CookingRecipeKind.SMELTING) : Optional.empty();
    }

    static MachineState detectMachineState(BlockState state) {
        if (state == null) return MachineState.UNKNOWN;
        var definition = state.getBlock().getStateDefinition();
        for (String name : UniversalDeviceAdapter.ACTIVE_STATE_PROPERTIES) {
            var property = definition.getProperty(name);
            if (property instanceof BooleanProperty flag && state.hasProperty(flag)) {
                return state.getValue(flag) ? MachineState.LIT : MachineState.IDLE;
            }
        }
        return MachineState.UNKNOWN;
    }

    static SlotCounts countInventorySlots(IItemHandler handler) {
        if (handler == null) return new SlotCounts(DeviceTelemetry.UNKNOWN_SLOTS, DeviceTelemetry.UNKNOWN_SLOTS);
        return UniversalDeviceAdapter.countOccupiedSlots(handler.getSlots(), slot -> !handler.getStackInSlot(slot).isEmpty());
    }

    static AmountPair summarizeEnergy(IEnergyStorage storage) {
        if (storage == null) return new AmountPair(DeviceTelemetry.UNKNOWN_AMOUNT, DeviceTelemetry.UNKNOWN_AMOUNT);
        return UniversalDeviceAdapter.summarizeEnergyAmounts(storage.getEnergyStored(), storage.getMaxEnergyStored());
    }

    static AmountPair summarizeFluid(IFluidHandler handler) {
        if (handler == null) return new AmountPair(DeviceTelemetry.UNKNOWN_AMOUNT, DeviceTelemetry.UNKNOWN_AMOUNT);
        return UniversalDeviceAdapter.summarizeTanks(
                handler.getTanks(),
                tank -> handler.getFluidInTank(tank).getAmount(),
                handler::getTankCapacity
        );
    }

    private static <T> T queryCapability(ServerLevel level, BlockCapability<T, Direction> capability, BlockPos pos,
                                         boolean scanFaces, Direction... preferred) {
        int checked = 0;
        for (var side : preferred) {
            int flag = 1 << (side == null ? Direction.values().length : side.ordinal());
            if ((checked & flag) != 0) continue;
            checked |= flag;
            var value = level.getCapability(capability, pos, side);
            if (value != null) return value;
        }
        if (scanFaces) {
            for (var side : Direction.values()) {
                if ((checked & (1 << side.ordinal())) != 0) continue;
                var value = level.getCapability(capability, pos, side);
                if (value != null) return value;
            }
        }
        return null;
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
