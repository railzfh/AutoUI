package dev.autoui.compat.mekanism;

import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.capabilities.BlockCapability;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/** Optional chemical capability entry points shared by world probes and held samples. */
public final class ChemicalCapabilities {
    private static final ThreadLocal<Bridge> OVERRIDE = new ThreadLocal<>();

    private ChemicalCapabilities() {}

    public interface Bridge {
        ChemicalPort block(Level level, BlockPos pos, Direction side);
        default ChemicalPort block(Level level, BlockPos pos, Direction side,
                                   Function<BlockCapability<?, Direction>, Object> lookup) {
            return block(level, pos, side);
        }
        default ChemicalPort block(Level level, BlockPos pos, Direction side,
                                   Function<BlockCapability<?, Direction>, Object> lookup, Function<Supplier<Object>, Object> probe) {
            return block(level, pos, side, lookup);
        }
        default ChemicalPort item(ItemStack stack) { return null; }
    }

    private static final class Default {
        private static final Bridge BRIDGE = MekanismChemicalBridge.resolve();
    }

    private static Bridge bridge() {
        var current = OVERRIDE.get();
        return current == null ? Default.BRIDGE : current;
    }

    public static ChemicalPort block(Level level, BlockPos pos, Direction side) {
        return block(level, pos, side, null);
    }

    public static ChemicalPort block(Level level, BlockPos pos, Direction side,
                                     Function<BlockCapability<?, Direction>, Object> lookup) {
        return side == null || !level.hasChunkAt(pos) ? null : bridge().block(level, pos, side, lookup);
    }

    public static ChemicalPort block(Level level, BlockPos pos, Direction side,
                                     Function<BlockCapability<?, Direction>, Object> lookup,
                                     Function<Supplier<Object>, Object> probe) {
        return side == null || !level.hasChunkAt(pos) ? null : bridge().block(level, pos, side, lookup, probe);
    }

    /** Returns the first visible nonempty chemical ID, or null. Does not drain or retain the held item. */
    public static ResourceLocation heldSampleId(ItemStack held) {
        if (held.isEmpty()) return null;
        var port = bridge().item(held.copyWithCount(1));
        if (port == null) return null;
        for (int tank = 0, limit = Math.min(port.tanks(), ChemicalTransfer.TANKS_PER_STEP); tank < limit; tank++) {
            var sample = port.contents(tank);
            if (!sample.isEmpty()) return sample.id();
        }
        return null;
    }

    public record TankSample(int tank, ChemicalStack stack) {}

    public static List<TankSample> itemSamples(ItemStack held) {
        if (held.isEmpty()) return List.of();
        try {
            var port = bridge().item(held.copyWithCount(1));
            if (port == null) return List.of();
            var samples = new ArrayList<TankSample>();
            for (int tank = 0, limit = Math.min(port.tanks(), ChemicalTransfer.TANKS_PER_STEP); tank < limit; tank++) {
                var stack = port.contents(tank);
                if (stack != null && !stack.isEmpty()) samples.add(new TankSample(tank, stack));
            }
            return List.copyOf(samples);
        } catch (RuntimeException incompatibleCapability) {
            return List.of();
        }
    }

    /** Scopes an injected adapter to the caller's synchronous world operation. */
    public static void withBridge(Bridge bridge, Runnable operation) {
        var before = OVERRIDE.get();
        OVERRIDE.set(Objects.requireNonNull(bridge));
        try {
            operation.run();
        } finally {
            if (before == null) OVERRIDE.remove();
            else OVERRIDE.set(before);
        }
    }
}
