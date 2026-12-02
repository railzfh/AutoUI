package dev.autoui.logistics.adapter;

import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.AmountPair;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.CookingRecipeKind;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.MachineHandle;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SingleSlotItemHandler;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SlotCounts;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.SlotIsolation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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

    static Availability checkAccess(ServerLevel level, ServerPlayer player, BlockPos pos) {
        if (level == null || player == null || pos == null) return Availability.UNBOUND;
        if (!level.isInWorldBounds(pos)) return Availability.MISSING;
        if (!level.hasChunkAt(pos)) return Availability.UNLOADED;
        return player.mayInteract(level, pos) ? Availability.AVAILABLE : Availability.INACCESSIBLE;
    }

    static ProbeResult<IItemHandler> probeContainer(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        var access = checkAccess(level, player, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access, null);
        }
        var state = level.getBlockState(pos);
        if (!isContainerAccessible(level, pos, state, player)) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        if (handler == null) {
            return new ProbeResult<>(Availability.MISSING, null);
        }
        if (handler.getSlots() <= 0) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return new ProbeResult<>(Availability.AVAILABLE, handler);
    }

    static ProbeResult<MachineHandle> probeMachine(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction inputSide, Direction outputSide) {
        var access = checkAccess(level, player, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access, null);
        }
        var state = level.getBlockState(pos);
        var blockEntity = level.getBlockEntity(pos);
        if (!isBlockEntityAccessible(blockEntity, player)) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }

        if (blockEntity instanceof AbstractFurnaceBlockEntity furnace) {
            if (SidedInvWrapper.getSlot(furnace, 0, Direction.UP) != 0
                    || SidedInvWrapper.getSlot(furnace, 0, Direction.DOWN) != 2) {
                return new ProbeResult<>(Availability.INACCESSIBLE, null);
            }
            var inputWrapper = new SingleSlotItemHandler(
                    new SidedInvWrapper(furnace, Direction.UP), SlotIsolation.FURNACE_INPUT);
            // Down face exposes both result slot (index 0 -> slot 2) and fuel bucket slot (index 1 -> slot 1);
            // wrapping index 0 isolates the result slot and prevents ever touching the fuel slot.
            var outputWrapper = new SingleSlotItemHandler(
                    new SidedInvWrapper(furnace, Direction.DOWN), SlotIsolation.FURNACE_OUTPUT);
            var machineState = state.hasProperty(AbstractFurnaceBlock.LIT)
                    ? (state.getValue(AbstractFurnaceBlock.LIT) ? MachineState.LIT : MachineState.IDLE)
                    : detectMachineState(state);
            var recipeKind = cookingRecipeFor(furnace).orElse(CookingRecipeKind.SMELTING);
            return new ProbeResult<>(Availability.AVAILABLE,
                    new MachineHandle(inputWrapper, outputWrapper, machineState, recipeKind));
        }

        var effectiveIn = inputSide == null ? Direction.UP : inputSide;
        var effectiveOut = outputSide == null ? Direction.DOWN : outputSide;
        var input = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, effectiveIn);
        var output = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, effectiveOut);
        if (input == null && output == null) {
            return new ProbeResult<>(Availability.MISSING, null);
        }
        if (input == null || output == null || input.getSlots() <= 0 || output.getSlots() <= 0) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return new ProbeResult<>(Availability.AVAILABLE,
                new MachineHandle(input, output, detectMachineState(state), null));
    }

    static DeviceTelemetry probeTelemetry(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        if (checkAccess(level, player, pos) != Availability.AVAILABLE) {
            return DeviceTelemetry.UNKNOWN;
        }
        var state = level.getBlockState(pos);
        int occupiedSlots = DeviceTelemetry.UNKNOWN_SLOTS;
        int totalSlots = DeviceTelemetry.UNKNOWN_SLOTS;
        if (isContainerAccessible(level, pos, state, player)) {
            var itemHandler = queryCapabilityWithFallback(level, Capabilities.ItemHandler.BLOCK, pos, side);
            if (itemHandler != null) {
                var counts = countInventorySlots(itemHandler);
                occupiedSlots = counts.occupied();
                totalSlots = counts.total();
            }
        }

        long energyStored = DeviceTelemetry.UNKNOWN_AMOUNT;
        long energyCapacity = DeviceTelemetry.UNKNOWN_AMOUNT;
        var energyStorage = queryCapabilityWithFallback(level, Capabilities.EnergyStorage.BLOCK, pos, side);
        if (energyStorage != null) {
            var summary = summarizeEnergy(energyStorage);
            energyStored = summary.current();
            energyCapacity = summary.capacity();
        }

        long fluidAmount = DeviceTelemetry.UNKNOWN_AMOUNT;
        long fluidCapacity = DeviceTelemetry.UNKNOWN_AMOUNT;
        var fluidHandler = queryCapabilityWithFallback(level, Capabilities.FluidHandler.BLOCK, pos, side);
        if (fluidHandler != null) {
            var summary = summarizeFluid(fluidHandler);
            fluidAmount = summary.current();
            fluidCapacity = summary.capacity();
        }

        return new DeviceTelemetry(
                occupiedSlots, totalSlots,
                energyStored, energyCapacity,
                fluidAmount, fluidCapacity
        );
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

    private static <T> T queryCapabilityWithFallback(
            ServerLevel level,
            BlockCapability<T, Direction> capability,
            BlockPos pos,
            Direction side) {
        var value = level.getCapability(capability, pos, side);
        if (value == null && side != null) {
            value = level.getCapability(capability, pos, null);
        }
        return value;
    }

    private static boolean isContainerAccessible(
            ServerLevel level, BlockPos pos, BlockState state, ServerPlayer player) {
        if (!isBlockEntityAccessible(level.getBlockEntity(pos), player)) {
            return false;
        }
        if (state.getBlock() instanceof ChestBlock
                && state.hasProperty(ChestBlock.TYPE)
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            var partnerPos = pos.relative(ChestBlock.getConnectedDirection(state));
            if (level.hasChunkAt(partnerPos)) {
                if (!player.mayInteract(level, partnerPos)
                        || !isBlockEntityAccessible(level.getBlockEntity(partnerPos), player)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isBlockEntityAccessible(BlockEntity blockEntity, ServerPlayer player) {
        if (blockEntity instanceof RandomizableContainerBlockEntity lootable && lootable.getLootTable() != null) {
            return false;
        }
        if (blockEntity instanceof BaseContainerBlockEntity lockable && !lockable.canOpen(player)) {
            return false;
        }
        return true;
    }
}
