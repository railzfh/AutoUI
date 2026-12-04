package dev.autoui.compat.mekanism;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.ItemCapability;
import org.slf4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.lang.invoke.MethodType.methodType;

/** Public Mekanism 10.7 chemical API linked once, only when the mod is loaded. */
final class MekanismChemicalBridge implements ChemicalCapabilities.Bridge {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ChemicalCapabilities.Bridge ABSENT = (level, pos, side) -> null;

    private final BlockCapability<?, Direction> block;
    private final ItemCapability<?, Void> item;
    private final DefaultedRegistry<?> registry;
    private final Object simulate, execute;
    private final MethodHandle tanks, contents, capacity, valid, insert, extract, amount, id, stack;
    private final Class<?> proxyType, sidedTanks, basicTank;
    private final MethodHandle internalHandler, sideFor, tankIdentity;

    static ChemicalCapabilities.Bridge resolve() {
        var mods = ModList.get();
        if (mods == null || !mods.isLoaded("mekanism")) {
            LOGGER.info("AutoUI chemical bridge disabled: Mekanism is not loaded");
            return ABSENT;
        }
        try {
            return new MekanismChemicalBridge();
        } catch (Throwable mismatch) {
            if (mismatch instanceof Error error && !(error instanceof LinkageError)) throw error;
            LOGGER.warn("AutoUI chemical bridge disabled: incompatible Mekanism public API ({})", mismatch.toString());
            return ABSENT;
        }
    }

    @SuppressWarnings("unchecked") // Public capability accessor signatures carry Direction and Void respectively.
    private MekanismChemicalBridge() throws Throwable {
        var lookup = MethodHandles.publicLookup();
        var multi = type("mekanism.common.capabilities.MultiTypeCapability");
        var capabilities = type("mekanism.common.capabilities.Capabilities");
        var handler = type("mekanism.api.chemical.IChemicalHandler");
        var sided = type("mekanism.api.chemical.ISidedChemicalHandler");
        var tank = type("mekanism.api.chemical.IChemicalTank");
        var chemicalStack = type("mekanism.api.chemical.ChemicalStack");
        var action = type("mekanism.api.Action");
        var api = type("mekanism.api.MekanismAPI");
        proxyType = type("mekanism.common.capabilities.proxy.ProxyChemicalHandler");
        sidedTanks = type("mekanism.api.chemical.IMekanismChemicalHandler");
        basicTank = type("mekanism.api.chemical.BasicChemicalTank");

        internalHandler = lookup.findVirtual(proxyType, "getInternalHandler", methodType(sided))
                .asType(methodType(Object.class, Object.class));
        sideFor = lookup.findVirtual(sided, "getSideFor", methodType(Direction.class))
                .asType(methodType(Direction.class, Object.class));
        tankIdentity = lookup.findVirtual(sidedTanks, "getChemicalTank", methodType(tank, int.class, Direction.class))
                .asType(methodType(Object.class, Object.class, int.class, Direction.class));

        Object chemical = lookup.findStaticGetter(capabilities, "CHEMICAL", multi).invoke();
        block = (BlockCapability<?, Direction>) lookup.findVirtual(multi, "block", methodType(BlockCapability.class)).invoke(chemical);
        item = (ItemCapability<?, Void>) lookup.findVirtual(multi, "item", methodType(ItemCapability.class)).invoke(chemical);
        if (block == null || item == null || block.typeClass() != handler || item.typeClass() != handler
                || block.contextClass() != Direction.class || item.contextClass() != Void.TYPE) {
            throw new IllegalStateException("Invalid chemical capability registration");
        }
        registry = (DefaultedRegistry<?>) lookup.findStaticGetter(api, "CHEMICAL_REGISTRY", DefaultedRegistry.class).invokeExact();
        simulate = lookup.findStaticGetter(action, "SIMULATE", action).invoke();
        execute = lookup.findStaticGetter(action, "EXECUTE", action).invoke();
        tanks = lookup.findVirtual(handler, "getChemicalTanks", methodType(int.class))
                .asType(methodType(int.class, Object.class));
        contents = lookup.findVirtual(handler, "getChemicalInTank", methodType(chemicalStack, int.class))
                .asType(methodType(Object.class, Object.class, int.class));
        capacity = lookup.findVirtual(handler, "getChemicalTankCapacity", methodType(long.class, int.class))
                .asType(methodType(long.class, Object.class, int.class));
        valid = lookup.findVirtual(handler, "isValid", methodType(boolean.class, int.class, chemicalStack))
                .asType(methodType(boolean.class, Object.class, int.class, Object.class));
        insert = lookup.findVirtual(handler, "insertChemical", methodType(chemicalStack, int.class, chemicalStack, action))
                .asType(methodType(Object.class, Object.class, int.class, Object.class, Object.class));
        extract = lookup.findVirtual(handler, "extractChemical", methodType(chemicalStack, int.class, long.class, action))
                .asType(methodType(Object.class, Object.class, int.class, long.class, Object.class));
        amount = lookup.findVirtual(chemicalStack, "getAmount", methodType(long.class))
                .asType(methodType(long.class, Object.class));
        id = lookup.findVirtual(chemicalStack, "getTypeRegistryName", methodType(ResourceLocation.class))
                .asType(methodType(ResourceLocation.class, Object.class));
        stack = lookup.findConstructor(chemicalStack, methodType(void.class, Holder.class, long.class))
                .asType(methodType(Object.class, Holder.class, long.class));
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, MekanismChemicalBridge.class.getClassLoader());
    }

    @Override public ChemicalPort block(Level level, BlockPos pos, Direction side) {
        return block(level, pos, side, null);
    }

    @Override public ChemicalPort block(Level level, BlockPos pos, Direction side,
                                        Function<BlockCapability<?, Direction>, Object> lookup) {
        return block(level, pos, side, lookup, null);
    }

    @Override public ChemicalPort block(Level level, BlockPos pos, Direction side,
                                        Function<BlockCapability<?, Direction>, Object> lookup, Function<Supplier<Object>, Object> probe) {
        try {
            return wrap(lookup == null ? level.getCapability(block, pos, side) : lookup.apply(block), side, probe);
        } catch (Throwable failure) {
            throw endpointFailure(failure);
        }
    }

    @Override public ChemicalPort item(ItemStack held) {
        try {
            return wrap(held.getCapability(item), null, null);
        } catch (Throwable failure) {
            throw endpointFailure(failure);
        }
    }

    private ChemicalPort wrap(Object handler, Direction side, Function<Supplier<Object>, Object> probe) {
        if (handler == null) return null;
        Object backing = null;
        if (side != null && (handler.getClass() == proxyType || sidedTanks.isInstance(handler))) {
            // The stock resolver constructs each proxy with the requested face. getTanksIfMekanism uses null.
            backing = probe == null ? backing(handler, side) : probe.apply(() -> backing(handler, side));
        }
        return new SidedPort(handler, sidedTanks.isInstance(backing) ? backing : null, side);
    }

    private Object backing(Object handler, Direction side) {
        try {
            if (handler.getClass() == proxyType) return internalHandler.invokeExact(handler);
            return (Direction) sideFor.invokeExact(handler) == side ? handler : null;
        } catch (Throwable failure) {
            throw endpointFailure(failure);
        }
    }

    private ChemicalStack sample(Object raw) throws Throwable {
        long quantity = (long) amount.invokeExact(raw);
        if (quantity == 0) return ChemicalStack.EMPTY;
        var chemicalId = (ResourceLocation) id.invokeExact(raw);
        if (registry.getDefaultKey().equals(chemicalId)) throw new IllegalStateException("Chemical has no registered identity");
        return sample(registry, chemicalId, quantity);
    }

    private static <T> ChemicalStack sample(Registry<T> registry, ResourceLocation id, long amount) {
        var holder = registry.getHolder(id).orElseThrow(() -> new IllegalStateException("Unknown chemical " + id));
        return new ChemicalStack(id, amount, tag -> holder.is(TagKey.create(registry.key(), tag)));
    }

    private Object nativeStack(ChemicalStack offer) throws Throwable {
        Holder<?> holder = registry.getHolder(offer.id()).orElseThrow(() -> new IllegalStateException("Unknown chemical " + offer.id()));
        return stack.invokeExact(holder, offer.amount());
    }

    private static RuntimeException endpointFailure(Throwable failure) {
        // An already-linked call can fail inside a provider, even after it wrote stock.
        if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
        return failure instanceof RuntimeException runtime ? runtime : new IllegalStateException("Mekanism chemical endpoint failed", failure);
    }

    private final class SidedPort implements ChemicalPort {
        private final Object handler, sided;
        private final Direction side;

        SidedPort(Object handler, Object sided, Direction side) {
            this.handler = handler;
            this.sided = sided;
            this.side = side;
        }

        @Override public Object backingIdentity() { return handler; }

        @Override public Object tankIdentity(int tank) {
            try {
                if (sided != null) return tankIdentity.invokeExact(sided, tank, side);
                // A plain BasicChemicalTank is its own one-tank capability. Other opaque views cannot prove disjointness.
                return tank == 0 && handler.getClass() == basicTank ? handler : null;
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public int tanks() {
            try {
                return (int) tanks.invokeExact(handler);
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public ChemicalStack contents(int tank) {
            try {
                return sample(contents.invokeExact(handler, tank));
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public long capacity(int tank) {
            try {
                return (long) capacity.invokeExact(handler, tank);
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public boolean accepts(int tank, ChemicalStack sample) {
            try {
                return (boolean) valid.invokeExact(handler, tank, nativeStack(sample));
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public ChemicalStack extract(int tank, long quantity, boolean probe) {
            try {
                return sample(extract.invokeExact(handler, tank, quantity, probe ? simulate : execute));
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }

        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean probe) {
            try {
                return sample(insert.invokeExact(handler, tank, nativeStack(offer), probe ? simulate : execute));
            } catch (Throwable failure) {
                throw endpointFailure(failure);
            }
        }
    }
}
