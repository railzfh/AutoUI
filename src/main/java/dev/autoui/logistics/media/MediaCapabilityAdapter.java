package dev.autoui.logistics.media;

import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction;

import java.util.function.Predicate;

/** Bridges live, sided NeoForge capabilities to the pure transfer engines. */
public final class MediaCapabilityAdapter {
    private static final FluidTransfer.StackOps<FluidStack> FLUID_STACKS = new FluidTransfer.StackOps<>() {
        @Override public int amount(FluidStack stack) { return stack.getAmount(); }
        @Override public FluidStack withAmount(FluidStack stack, int amount) { return stack.copyWithAmount(amount); }
        @Override public boolean sameFluid(FluidStack first, FluidStack second) {
            return FluidStack.isSameFluidSameComponents(first, second);
        }
    };

    private MediaCapabilityAdapter() {}

    public static ProbeResult<IEnergyStorage> probeEnergy(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        return probe(level, player, pos, side, Capabilities.EnergyStorage.BLOCK);
    }

    public static ProbeResult<IFluidHandler> probeFluid(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        return probe(level, player, pos, side, Capabilities.FluidHandler.BLOCK);
    }

    private static <T> ProbeResult<T> probe(ServerLevel level, ServerPlayer player, BlockPos pos, Direction side,
                                            BlockCapability<T, Direction> capability) {
        var access = UniversalDeviceAdapter.checkAccess(level, player, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access == Availability.UNBOUND ? Availability.MISSING : access, null);
        }
        if (player.serverLevel() != level) return new ProbeResult<>(Availability.INACCESSIBLE, null);
        if (side != null) {
            var value = level.getCapability(capability, pos, side);
            if (value != null) return new ProbeResult<>(Availability.AVAILABLE, value);
        }
        for (var face : Direction.values()) {
            if (face != side && level.getCapability(capability, pos, face) != null) {
                return new ProbeResult<>(Availability.INACCESSIBLE, null);
            }
        }
        // A null-side handler may expose internal storage even when all external faces are disabled.
        var unsided = level.getCapability(capability, pos, null);
        return new ProbeResult<>(unsided == null ? Availability.MISSING : Availability.INACCESSIBLE, null);
    }

    public static EnergyTransfer.Result transferEnergy(IEnergyStorage from, IEnergyStorage to, int budget) {
        if (from == null || to == null || from == to) {
            return new EnergyTransfer.Result(MediaTransferStatus.UNAVAILABLE, 0, 0, 0);
        }
        return EnergyTransfer.step(budget, budget > 0 && from.canExtract(), budget > 0 && to.canReceive(),
                from::extractEnergy, to::receiveEnergy,
                (amount, simulate) -> from.canReceive() ? from.receiveEnergy(amount, simulate) : 0);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, IFluidHandler to, int budgetMb,
                                                     Predicate<FluidStack> filter) {
        return transferFluid(from, to, budgetMb, filter, 0);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, IFluidHandler to, int budgetMb,
                                                     Predicate<FluidStack> filter, int sourceStart) {
        if (from == null || to == null || from == to) {
            return new FluidTransfer.Result(MediaTransferStatus.UNAVAILABLE, 0, 0, 0, sourceStart);
        }
        return FluidTransfer.step(new FluidPort(from), new FluidPort(to), FLUID_STACKS, budgetMb, filter, sourceStart);
    }

    private record FluidPort(IFluidHandler handler) implements FluidTransfer.Handler<FluidStack> {
        @Override public int tanks() { return handler.getTanks(); }
        @Override public FluidStack fluidInTank(int tank) { return handler.getFluidInTank(tank); }
        @Override public int tankCapacity(int tank) { return handler.getTankCapacity(tank); }
        @Override public FluidStack drain(FluidStack request, boolean simulate) {
            return handler.drain(request, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
        @Override public int fill(FluidStack stack, boolean simulate) {
            return handler.fill(stack, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
    }
}
