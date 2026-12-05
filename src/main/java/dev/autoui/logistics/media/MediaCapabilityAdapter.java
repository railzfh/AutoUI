package dev.autoui.logistics.media;

import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidUtil;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction;

import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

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

    public static FluidStack heldFluid(ItemStack held) {
        if (held.isEmpty()) return FluidStack.EMPTY;
        try {
            var handler = FluidUtil.getFluidHandler(held.copyWithCount(1)).orElse(null);
            if (handler == null) return FluidStack.EMPTY;
            // Read the raw sample; a container's drain can transform the offered components.
            for (int tank = 0, limit = Math.min(handler.getTanks(), FluidTransfer.TANKS_PER_STEP); tank < limit; tank++) {
                var sample = handler.getFluidInTank(tank);
                if (sample != null && !sample.isEmpty()) return sample.copy();
            }
        } catch (RuntimeException unusableCapability) {
            return FluidStack.EMPTY;
        }
        return FluidStack.EMPTY;
    }

    public static ProbeResult<IEnergyStorage> probeEnergy(ProbeScope scope, BlockPos pos, Direction side) {
        return probeEnergy(scope, pos, side, null);
    }

    public static ProbeResult<IFluidHandler> probeFluid(ProbeScope scope, BlockPos pos, Direction side) {
        return probeFluid(scope, pos, side, null);
    }

    public static ProbeResult<IEnergyStorage> probeEnergy(ProbeScope scope, BlockPos pos, Direction side,
                                                         Supplier<IEnergyStorage> selected) {
        return probe(scope, pos, side, Capabilities.EnergyStorage.BLOCK, selected);
    }

    public static ProbeResult<IFluidHandler> probeFluid(ProbeScope scope, BlockPos pos, Direction side,
                                                        Supplier<IFluidHandler> selected) {
        return probe(scope, pos, side, Capabilities.FluidHandler.BLOCK, selected);
    }

    private static <T> ProbeResult<T> probe(ProbeScope scope, BlockPos pos, Direction side,
                                            BlockCapability<T, Direction> capability, Supplier<T> selected) {
        var access = UniversalDeviceAdapter.containerAccessQuietly(scope, pos);
        if (access != Availability.AVAILABLE) {
            return new ProbeResult<>(access == Availability.UNBOUND ? Availability.MISSING : access, null);
        }
        var level = scope.level();
        if (side != null) {
            var value = selected == null ? level.getCapability(capability, pos, side) : selected.get();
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
        return transferEnergy(from, to, budget, ThresholdRule.NONE);
    }

    public static EnergyTransfer.Result transferEnergy(IEnergyStorage from, IEnergyStorage to, int budget, ThresholdRule rule) {
        return transferEnergy(from, to, budget, rule, null);
    }

    public static EnergyTransfer.Result transferEnergy(IEnergyStorage from, IEnergyStorage to, int budget, ThresholdRule rule,
                                                        Consumer<Boolean> accessingSource) {
        return transferEnergy(from, to, budget, rule, accessingSource, MediaCommitAccess.UNGUARDED);
    }

    public static EnergyTransfer.Result transferEnergy(IEnergyStorage from, IEnergyStorage to, int budget, ThresholdRule rule,
                                                        Consumer<Boolean> accessingSource, MediaCommitAccess commits) {
        if (from == null || to == null || from == to) {
            return new EnergyTransfer.Result(MediaTransferStatus.UNAVAILABLE, 0, 0, 0);
        }
        boolean reserve = rule.mode() == ThresholdRule.Mode.SOURCE_ABOVE;
        boolean percent = rule.unit() == ThresholdRule.Unit.PERCENT;
        IntUnaryOperator limit = rule.mode() == ThresholdRule.Mode.NONE ? null : amount -> {
            var buffer = accessing(reserve ? from : to, accessingSource, reserve);
            return rule.clip(amount, buffer.getEnergyStored(), percent ? buffer.getMaxEnergyStored() : 0);
        };
        if (budget > 0 && limit != null) {
            budget = limit.applyAsInt(budget);
            if (budget <= 0) {
                return new EnergyTransfer.Result(budget == 0 ? MediaTransferStatus.THRESHOLD_MET
                        : MediaTransferStatus.UNAVAILABLE, 0, 0, 0);
            }
        }
        var source = new EnergyPort(from, accessingSource, true);
        var target = new EnergyPort(to, accessingSource, false);
        boolean extract = budget > 0 && source.access().canExtract();
        boolean receive = extract && target.canReceive();
        IntUnaryOperator live = commits.budgeted() ? limit : null;
        return EnergyTransfer.step(budget, extract, receive, source, target, source, commits, live,
                reserve ? null : live, live != null && !reserve ? percent ? 2 : 1 : 0);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, int budgetMb, Predicate<FluidStack> filter,
                                                     int sourceStart, Supplier<IFluidHandler> destination) {
        return transferFluid(from, budgetMb, filter, sourceStart, destination, ThresholdRule.NONE);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, int budgetMb, Predicate<FluidStack> filter,
                                                     int sourceStart, Supplier<IFluidHandler> destination, ThresholdRule rule) {
        return transferFluid(from, budgetMb, filter, sourceStart, destination, rule, null);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, int budgetMb, Predicate<FluidStack> filter,
                                                     int sourceStart, Supplier<IFluidHandler> destination, ThresholdRule rule,
                                                     Consumer<Boolean> accessingSource) {
        return transferFluid(from, budgetMb, filter, sourceStart, destination, rule, accessingSource,
                new FluidTransfer.TargetCursor<>());
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, int budgetMb, Predicate<FluidStack> filter,
                                                     int sourceStart, Supplier<IFluidHandler> destination, ThresholdRule rule,
                                                     Consumer<Boolean> accessingSource, FluidTransfer.TargetCursor<FluidStack> cursor) {
        return transferFluid(from, budgetMb, filter, sourceStart, destination, rule, accessingSource, cursor,
                MediaCommitAccess.UNGUARDED);
    }

    public static FluidTransfer.Result transferFluid(IFluidHandler from, int budgetMb, Predicate<FluidStack> filter,
                                                     int sourceStart, Supplier<IFluidHandler> destination, ThresholdRule rule,
                                                     Consumer<Boolean> accessingSource, FluidTransfer.TargetCursor<FluidStack> cursor,
                                                     MediaCommitAccess commits) {
        var source = from == null ? null : new FluidPort(from, accessingSource, true);
        return FluidTransfer.step(source, FLUID_STACKS, budgetMb, filter, sourceStart, () -> {
            if (accessingSource != null) accessingSource.accept(false);
            var to = destination.get();
            return to == null || to == from ? null : new FluidPort(to, accessingSource, false);
        }, rule, cursor, commits);
    }

    private static <T> T accessing(T handler, Consumer<Boolean> accessingSource, boolean source) {
        if (accessingSource != null) accessingSource.accept(source);
        return handler;
    }

    private record EnergyPort(IEnergyStorage handler, Consumer<Boolean> accessingSource, boolean source)
            implements EnergyTransfer.Extract, EnergyTransfer.Receive {
        private IEnergyStorage access() { return accessing(handler, accessingSource, source); }
        @Override public int extract(int amount, boolean simulate) { return access().extractEnergy(amount, simulate); }
        @Override public int receive(int amount, boolean simulate) { return access().receiveEnergy(amount, simulate); }
        @Override public boolean canReceive() { return access().canReceive(); }
    }

    private record FluidPort(IFluidHandler handler, Consumer<Boolean> accessingSource, boolean source)
            implements FluidTransfer.Handler<FluidStack> {
        private IFluidHandler access() { return accessing(handler, accessingSource, source); }
        @Override public int tanks() { return access().getTanks(); }
        @Override public FluidStack fluidInTank(int tank) { return access().getFluidInTank(tank); }
        @Override public int tankCapacity(int tank) { return access().getTankCapacity(tank); }
        @Override public boolean indexed() { return handler instanceof IndexedFluidHandler; }
        @Override public FluidStack drainTank(int tank, FluidStack request, boolean simulate) {
            return ((IndexedFluidHandler) access()).drainTank(tank, request, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
        @Override public int fillTank(int tank, FluidStack stack, boolean simulate) {
            return ((IndexedFluidHandler) access()).fillTank(tank, stack, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
        // Aggregate methods have no tank selector. Only faces fitting in one scan window may use them.
        @Override public FluidStack drain(FluidStack request, boolean simulate) {
            return access().drain(request, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
        @Override public int fill(FluidStack stack, boolean simulate) {
            return access().fill(stack, simulate ? FluidAction.SIMULATE : FluidAction.EXECUTE);
        }
    }
}
