package dev.autoui.logistics.adapter;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.media.FluidTransfer;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.Objects;
import java.util.function.IntToLongFunction;

/**
 * Universal capability-based adapter for probing arbitrary vanilla and modded containers,
 * processing machines, and read-only telemetry without hard third-party mod dependencies.
 */
public final class UniversalDeviceAdapter {
    private UniversalDeviceAdapter() {}

    public record ProbeResult<T>(Availability status, T value) {
        public ProbeResult {
            Objects.requireNonNull(status, "status");
        }

        public boolean isAvailable() {
            return status == Availability.AVAILABLE && value != null;
        }
    }

    public record AmountPair(long current, long capacity) {}

    /**
     * Pure-Java slot isolation policy used by {@link SingleSlotItemHandler} to restrict access
     * to a single backing slot and direction (e.g., isolating furnace result slot 2 from fuel slot 1).
     */
    public record SlotIsolation(int allowedSlot, boolean allowInsert, boolean allowExtract) {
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

        private RecipeType<? extends AbstractCookingRecipe> recipeType() {
            return switch (this) {
                case SMELTING -> RecipeType.SMELTING;
                case BLASTING -> RecipeType.BLASTING;
                case SMOKING -> RecipeType.SMOKING;
            };
        }
    }

    /** Optional safeguards for the original vanilla inventory, not a replacement for the observed capability. */
    public record VanillaCookingFace(CookingRecipeKind recipe, int ingredientSlot, int resultSlot) {
        public boolean acceptsInput(ServerLevel level, ItemStack stack) {
            if (stack == null || stack.isEmpty()) return false;
            return ingredientSlot < 0 || level.getRecipeManager()
                    .getRecipeFor(recipe.recipeType(), new SingleRecipeInput(stack), level)
                    .isPresent();
        }

        public IItemHandler legacyPort(IItemHandler handler, boolean output) {
            int slot = output ? resultSlot : ingredientSlot;
            return slot < 0 ? null : new SingleSlotItemHandler(handler, slot, !output, output);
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

    /** Validate a physical endpoint and both halves of a joined chest before probing any capability. */
    public static Availability containerAccess(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceWorldProbe.containerAccess(scope, pos);
    }

    public static Availability containerAccessQuietly(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceWorldProbe.containerAccess(scope, pos, true);
    }

    /** Looks up a block at a previously checked, loaded location; air has no device ID. */
    public static ResourceLocation blockId(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.isAir() ? null : BuiltInRegistries.BLOCK.getKey(state.getBlock());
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
    public static ProbeResult<IItemHandler> probeContainer(ProbeScope scope, BlockPos pos, Direction side) {
        return UniversalDeviceWorldProbe.probeContainer(scope, pos, side);
    }

    /** Recognizes the stock cooking inventory only when the selected capability actually wraps it. */
    public static VanillaCookingFace vanillaCookingFace(BlockEntity entity, IItemHandler handler, Direction face) {
        return UniversalDeviceWorldProbe.vanillaCookingFace(entity, handler, face);
    }

    /**
     * Pure-Java energy summary helper normalizing invalid negative capacities/readings to {@code -1}.
     */
    public static AmountPair summarizeEnergyAmounts(long stored, long capacity) {
        if (stored < 0L || capacity < 0L) {
            return new AmountPair(-1, -1);
        }
        return new AmountPair(stored, capacity);
    }

    /**
     * Reads a complete, bounded tank inventory. An unavailable or partial total is {@code (-1, -1)}.
     */
    public static AmountPair summarizeTanks(
            int tankCount, IntToLongFunction amountFn, IntToLongFunction capacityFn) {
        if (tankCount <= 0 || tankCount > FluidTransfer.TANKS_PER_STEP || amountFn == null || capacityFn == null) {
            return new AmountPair(-1, -1);
        }
        long totalAmount = 0L;
        long totalCapacity = 0L;
        for (int tank = 0; tank < tankCount; tank++) {
            long amount = amountFn.applyAsLong(tank);
            long capacity = capacityFn.applyAsLong(tank);
            if (amount < 0L || capacity < 0L) {
                return new AmountPair(-1, -1);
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
