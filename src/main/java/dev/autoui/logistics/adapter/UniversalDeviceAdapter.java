package dev.autoui.logistics.adapter;

import dev.autoui.logistics.ControllerAccess;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;

/**
 * Universal capability-based adapter for probing arbitrary vanilla and modded containers,
 * processing machines, and read-only telemetry without hard third-party mod dependencies.
 */
public final class UniversalDeviceAdapter {
    /**
     * Common boolean blockstate property names indicating machine activity, checked in priority order.
     */
    public static final List<String> ACTIVE_STATE_PROPERTIES = List.of("active", "lit", "working", "powered");

    private UniversalDeviceAdapter() {}

    public record ProbeResult<T>(Availability status, T value) {
        public ProbeResult {
            Objects.requireNonNull(status, "status");
        }

        public boolean isAvailable() {
            return status == Availability.AVAILABLE && value != null;
        }
    }

    public record SlotCounts(int occupied, int total) {}

    public record AmountPair(long current, long capacity) {}

    /**
     * Pure-Java slot isolation policy used by {@link SingleSlotItemHandler} to restrict access
     * to a single backing slot and direction (e.g., isolating furnace result slot 2 from fuel slot 1).
     */
    public record SlotIsolation(int allowedSlot, boolean allowInsert, boolean allowExtract) {
        public static final SlotIsolation FURNACE_INPUT = new SlotIsolation(0, true, false);
        public static final SlotIsolation FURNACE_OUTPUT = new SlotIsolation(0, false, true);

        public SlotIsolation {
            if (allowedSlot < 0) {
                throw new IllegalArgumentException("allowedSlot must be non-negative: " + allowedSlot);
            }
        }

        public void validateBackingSlots(int backingSlotCount) {
            if (allowedSlot >= backingSlotCount) {
                throw new IllegalArgumentException(
                        "allowedSlot " + allowedSlot + " out of range for backing slots " + backingSlotCount);
            }
        }

        /** Maps exposed slot index 0 to the isolated backing slot, or {@code -1} if out of range. */
        public int mapSlot(int exposedSlot) {
            return exposedSlot == 0 ? allowedSlot : -1;
        }

        public boolean canInsert(int exposedSlot) {
            return allowInsert && exposedSlot == 0;
        }

        public boolean canExtract(int exposedSlot) {
            return allowExtract && exposedSlot == 0;
        }
    }

    public enum CookingRecipeKind {
        SMELTING,
        BLASTING,
        SMOKING;

        public RecipeType<? extends AbstractCookingRecipe> recipeType() {
            return switch (this) {
                case SMELTING -> RecipeType.SMELTING;
                case BLASTING -> RecipeType.BLASTING;
                case SMOKING -> RecipeType.SMOKING;
            };
        }
    }

    /**
     * Resolved processing machine ports, live running state, and optional vanilla cooking recipe type.
     */
    public record MachineHandle(
            IItemHandler input,
            IItemHandler output,
            MachineState state,
            CookingRecipeKind cookingRecipe
    ) {
        public MachineHandle {
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(output, "output");
            Objects.requireNonNull(state, "state");
        }

        /**
         * Checks whether an item is accepted as input. Vanilla furnaces verify against their
         * corresponding cooking recipe type ({@code SMELTING}/{@code BLASTING}/{@code SMOKING});
         * generic modded machines defer validation to their {@link IItemHandler}.
         */
        public boolean acceptsInput(ServerLevel level, ItemStack stack) {
            if (stack == null || stack.isEmpty()) return false;
            if (cookingRecipe == null) return true;
            if (level == null) return false;
            return level.getRecipeManager()
                    .getRecipeFor(cookingRecipe.recipeType(), new SingleRecipeInput(stack), level)
                    .isPresent();
        }
    }

    /**
     * Wraps an {@link IItemHandler} to expose exactly one backing slot index with explicit
     * insert/extract guards.
     */
    public static final class SingleSlotItemHandler implements IItemHandler {
        private final IItemHandler delegate;
        private final SlotIsolation isolation;

        public SingleSlotItemHandler(IItemHandler delegate, SlotIsolation isolation) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.isolation = Objects.requireNonNull(isolation, "isolation");
            this.isolation.validateBackingSlots(delegate.getSlots());
        }

        public SingleSlotItemHandler(IItemHandler delegate, int allowedSlot, boolean allowInsert, boolean allowExtract) {
            this(delegate, new SlotIsolation(allowedSlot, allowInsert, allowExtract));
        }

        public SlotIsolation isolation() { return isolation; }

        @Override
        public int getSlots() {
            return 1;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            int mapped = isolation.mapSlot(slot);
            return mapped >= 0 ? delegate.getStackInSlot(mapped) : ItemStack.EMPTY;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!isolation.canInsert(slot)) return stack;
            return delegate.insertItem(isolation.allowedSlot(), stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (!isolation.canExtract(slot)) return ItemStack.EMPTY;
            return delegate.extractItem(isolation.allowedSlot(), amount, simulate);
        }

        @Override
        public int getSlotLimit(int slot) {
            int mapped = isolation.mapSlot(slot);
            return mapped >= 0 ? delegate.getSlotLimit(mapped) : 0;
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return isolation.canInsert(slot) && delegate.isItemValid(isolation.allowedSlot(), stack);
        }
    }

    /**
     * Validates world bounds, chunk load state, and player interaction permission.
     */
    public static Availability checkAccess(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return ControllerAccess.player(level, player).check(pos);
    }

    /** Validate a physical endpoint and both halves of a joined chest before probing any capability. */
    public static Availability containerAccess(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceWorldProbe.containerAccess(scope, pos);
    }

    public static Availability containerAccessQuietly(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceWorldProbe.containerAccess(scope, pos, true);
    }

    /** Returns a paired chest position without fetching its chunk. */
    public static BlockPos connectedChestPartner(ServerLevel level, BlockPos pos) {
        return level.hasChunkAt(pos) ? UniversalDeviceWorldProbe.connectedChestPartner(level.getBlockState(pos), pos) : null;
    }

    /**
     * Probes any vanilla or modded item container via {@link net.neoforged.neoforge.capabilities.Capabilities.ItemHandler#BLOCK},
     * enforcing world bounds, chunk load state, player interaction permission, unopened loot-table
     * protection, and container lock checks.
     */
    public static ProbeResult<IItemHandler> probeContainer(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        return probeContainer(ControllerAccess.player(level, player), pos, side);
    }

    public static ProbeResult<IItemHandler> probeContainer(ProbeScope scope, BlockPos pos, Direction side) {
        return UniversalDeviceWorldProbe.probeContainer(scope, pos, side);
    }

    /** A machine can be bound before the player configures its working faces. */
    public static boolean canBindMachine(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return UniversalDeviceWorldProbe.canBindMachine(ControllerAccess.player(level, player), pos);
    }

    /**
     * Probes a processing machine using default {@link Direction#UP} input and {@link Direction#DOWN} output.
     */
    public static ProbeResult<MachineHandle> probeMachine(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return probeMachine(level, player, pos, Direction.UP, Direction.DOWN);
    }

    /**
     * Probes either a vanilla cooking furnace ({@link AbstractFurnaceBlockEntity} with strict fuel-slot
     * isolation and matching cooking recipe validation) or any modded machine exposing
     * {@link net.neoforged.neoforge.capabilities.Capabilities.ItemHandler#BLOCK} on the configured input/output sides
     * on those faces.
     */
    public static ProbeResult<MachineHandle> probeMachine(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction inputSide, Direction outputSide) {
        return probeMachine(ControllerAccess.player(level, player), pos, inputSide, outputSide);
    }

    public static ProbeResult<MachineHandle> probeMachine(ProbeScope scope, BlockPos pos, Direction inputSide, Direction outputSide) {
        return UniversalDeviceWorldProbe.probeMachine(scope, pos, inputSide, outputSide);
    }

    /**
     * Probes read-only inventory, energy, and fluid telemetry for a block without hard mod dependencies.
     */
    public static DeviceTelemetry probeTelemetry(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return probeTelemetry(level, player, pos, null);
    }

    /**
     * Probes read-only inventory, energy, and fluid telemetry for a block from an optional side.
     * Unsupported metrics are returned as {@code -1}.
     */
    public static DeviceTelemetry probeTelemetry(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction side) {
        return probeTelemetry(ControllerAccess.player(level, player), pos, side);
    }

    public static DeviceTelemetry probeTelemetry(ProbeScope scope, BlockPos pos, Direction side) {
        return UniversalDeviceWorldProbe.probeTelemetry(scope, pos, side);
    }

    /** Prefers the complete item view and detects media exposed on any machine face. */
    public static DeviceTelemetry probeMachineTelemetry(
            ServerLevel level, ServerPlayer player, BlockPos pos, Direction inputSide, Direction outputSide) {
        return probeMachineTelemetry(ControllerAccess.player(level, player), pos, inputSide, outputSide);
    }

    public static DeviceTelemetry probeMachineTelemetry(ProbeScope scope, BlockPos pos, Direction inputSide, Direction outputSide) {
        return UniversalDeviceWorldProbe.probeMachineTelemetry(scope, pos, inputSide, outputSide);
    }

    /**
     * Resolves the vanilla cooking recipe kind for a live furnace block entity.
     */
    public static Optional<CookingRecipeKind> cookingRecipeFor(AbstractFurnaceBlockEntity furnace) {
        return UniversalDeviceWorldProbe.cookingRecipeFor(furnace);
    }

    /**
     * Pure-Java helper resolving the vanilla cooking recipe kind from a canonical block ID.
     */
    public static Optional<CookingRecipeKind> cookingRecipeForBlockId(String blockId) {
        if (blockId == null) return Optional.empty();
        return switch (blockId.trim().toLowerCase(Locale.ROOT)) {
            case "minecraft:furnace" -> Optional.of(CookingRecipeKind.SMELTING);
            case "minecraft:blast_furnace" -> Optional.of(CookingRecipeKind.BLASTING);
            case "minecraft:smoker" -> Optional.of(CookingRecipeKind.SMOKING);
            default -> Optional.empty();
        };
    }

    /**
     * Detects machine running state from common boolean blockstate properties
     * ({@code active}, {@code lit}, {@code working}, {@code powered}).
     */
    public static MachineState detectMachineState(BlockState state) {
        return UniversalDeviceWorldProbe.detectMachineState(state);
    }

    /**
     * Pure-Java helper for detecting machine activity from a map of boolean state properties.
     */
    public static MachineState detectMachineStateFromProperties(Map<String, Boolean> booleanProperties) {
        if (booleanProperties == null || booleanProperties.isEmpty()) return MachineState.UNKNOWN;
        for (String name : ACTIVE_STATE_PROPERTIES) {
            Boolean exact = booleanProperties.get(name);
            if (exact != null) {
                return exact ? MachineState.LIT : MachineState.IDLE;
            }
            for (var entry : booleanProperties.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null
                        && entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue() ? MachineState.LIT : MachineState.IDLE;
                }
            }
        }
        return MachineState.UNKNOWN;
    }

    /**
     * Counts occupied and total slots on a live {@link IItemHandler}.
     */
    public static SlotCounts countInventorySlots(IItemHandler handler) {
        return UniversalDeviceWorldProbe.countInventorySlots(handler);
    }

    /**
     * Pure-Java slot counter decoupled from {@link ItemStack}.
     */
    public static SlotCounts countOccupiedSlots(int totalSlots, IntPredicate isSlotOccupied) {
        if (totalSlots < 0 || isSlotOccupied == null) {
            return new SlotCounts(DeviceTelemetry.UNKNOWN_SLOTS, DeviceTelemetry.UNKNOWN_SLOTS);
        }
        int occupied = 0;
        for (int slot = 0; slot < totalSlots; slot++) {
            if (isSlotOccupied.test(slot)) occupied++;
        }
        return new SlotCounts(occupied, totalSlots);
    }

    /**
     * Reads energy telemetry from an {@link IEnergyStorage}, returning {@code -1} pair if unsupported.
     */
    public static AmountPair summarizeEnergy(IEnergyStorage storage) {
        return UniversalDeviceWorldProbe.summarizeEnergy(storage);
    }

    /**
     * Pure-Java energy summary helper normalizing invalid negative capacities/readings to {@code -1}.
     */
    public static AmountPair summarizeEnergyAmounts(long stored, long capacity) {
        if (stored < 0L || capacity < 0L) {
            return new AmountPair(DeviceTelemetry.UNKNOWN_AMOUNT, DeviceTelemetry.UNKNOWN_AMOUNT);
        }
        return new AmountPair(stored, capacity);
    }

    /**
     * Sums fluid amount and capacity across all tanks of an {@link IFluidHandler} using {@code long}
     * arithmetic to avoid 32-bit overflow on large multi-tank devices.
     */
    public static AmountPair summarizeFluid(IFluidHandler handler) {
        return UniversalDeviceWorldProbe.summarizeFluid(handler);
    }

    /**
     * Pure-Java multi-tank fluid aggregator. Returns {@code (-1, -1)} when no valid tanks exist.
     */
    public static AmountPair summarizeTanks(
            int tankCount, IntToLongFunction amountFn, IntToLongFunction capacityFn) {
        if (tankCount <= 0 || amountFn == null || capacityFn == null) {
            return new AmountPair(DeviceTelemetry.UNKNOWN_AMOUNT, DeviceTelemetry.UNKNOWN_AMOUNT);
        }
        long totalAmount = 0L;
        long totalCapacity = 0L;
        for (int tank = 0; tank < tankCount; tank++) {
            long amount = amountFn.applyAsLong(tank);
            long capacity = capacityFn.applyAsLong(tank);
            if (amount < 0L || capacity < 0L) {
                return new AmountPair(DeviceTelemetry.UNKNOWN_AMOUNT, DeviceTelemetry.UNKNOWN_AMOUNT);
            }
            totalAmount = safeAdd(totalAmount, amount);
            totalCapacity = safeAdd(totalCapacity, capacity);
        }
        return new AmountPair(totalAmount, totalCapacity);
    }

    private static long safeAdd(long a, long b) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }
}
