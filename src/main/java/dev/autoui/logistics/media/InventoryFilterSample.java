package dev.autoui.logistics.media;

import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/** Read-only samples from a single inventory stack. Contents are read from a one-item copy, never drained. */
public final class InventoryFilterSample {
    public static final int NO_TANK = -1;
    public static final int HASH_LENGTH = 64;

    private InventoryFilterSample() {}

    public record Sample(ResourceLocation id, DataComponentPatch components, int tank, long amount) {
        public Source reference(int slot, HolderLookup.Provider registries) {
            return new Source(slot, tank, id, FluidIdentity.componentHash(components, registries));
        }
    }

    /** A claim about a player-owned slot, not a patch or a request to extract any stock. */
    public record Source(int slot, int tank, ResourceLocation id, String hash) {
        public boolean validFor(MediaType media) {
            return slot >= 0 && slot < Inventory.INVENTORY_SIZE
                    && (media == MediaType.ITEM && tank == NO_TANK
                        || media == MediaType.FLUID && tank >= 0 && tank < FluidTransfer.TANKS_PER_STEP)
                    && id != null && !id.getNamespace().isEmpty() && !id.getPath().isEmpty()
                    && id.toString().length() <= DagGraph.MAX_ITEM_ID_LENGTH
                    && hash != null && hash.length() == HASH_LENGTH
                    && hash.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
        }

        public Optional<DataComponentPatch> resolve(MediaType media, IntFunction<ItemStack> inventory,
                                                    HolderLookup.Provider registries) {
            if (!validFor(media)) return Optional.empty();
            var held = inventory.apply(slot);
            if (held.isEmpty()) return Optional.empty();
            var sample = media == MediaType.ITEM ? item(held)
                    : fluids(held, tank, tank + 1).stream().findFirst().orElse(null);
            if (sample == null || !id.equals(sample.id())
                    || !hash.equals(FluidIdentity.componentHash(sample.components(), registries))) return Optional.empty();
            return Optional.of(sample.components());
        }
    }

    public static List<Sample> samples(MediaType media, ItemStack held) {
        if (held.isEmpty()) return List.of();
        return switch (media) {
            case ITEM -> List.of(item(held));
            case FLUID -> fluids(held, 0, FluidTransfer.TANKS_PER_STEP);
            case CHEMICAL -> ChemicalCapabilities.itemSamples(held).stream().map(entry ->
                    new Sample(entry.stack().id(), DataComponentPatch.EMPTY, entry.tank(), entry.stack().amount())).toList();
            case ENERGY -> List.of();
        };
    }

    private static Sample item(ItemStack held) {
        return new Sample(BuiltInRegistries.ITEM.getKey(held.getItem()), held.getComponentsPatch(), NO_TANK, held.getCount());
    }

    private static List<Sample> fluids(ItemStack held, int first, int end) {
        try {
            var handler = FluidUtil.getFluidHandler(held.copyWithCount(1)).orElse(null);
            if (handler == null) return List.of();
            var samples = new ArrayList<Sample>();
            for (int tank = first, limit = Math.min(handler.getTanks(), end); tank < limit; tank++) {
                var sample = handler.getFluidInTank(tank);
                if (sample != null && !sample.isEmpty()) {
                    samples.add(new Sample(BuiltInRegistries.FLUID.getKey(sample.getFluid()), sample.getComponentsPatch(),
                            tank, sample.getAmount()));
                }
            }
            return List.copyOf(samples);
        } catch (RuntimeException incompatibleCapability) {
            return List.of();
        }
    }
}
