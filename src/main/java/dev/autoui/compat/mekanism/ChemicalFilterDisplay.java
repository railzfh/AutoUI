package dev.autoui.compat.mekanism;

import com.mojang.logging.LogUtils;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.TooltipFlag;
import net.neoforged.fml.ModList;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static java.lang.invoke.MethodType.methodType;

/** Public chemical display and identity API, linked separately from transport and independent of JEI. */
public final class ChemicalFilterDisplay {
    private ChemicalFilterDisplay() {}

    public record Info(ResourceLocation id, ResourceLocation icon, int tint, List<Component> tooltip, int members) {}

    private static final class OptionalApi {
        private static final Api INSTANCE = load();
    }

    public static ResourceLocation ingredientId(Object value) {
        var api = OptionalApi.INSTANCE;
        if (api == null || !api.stackType.isInstance(value)) return null;
        try {
            if ((boolean) api.empty.invokeExact(value)) return null;
            var id = (ResourceLocation) api.id.invokeExact(value);
            return api.registry.getDefaultKey().equals(id) ? null : id;
        } catch (Throwable failure) {
            return unavailable(failure);
        }
    }

    public static Info describe(ResourceLocation id, boolean tag, long amount, Item.TooltipContext context, TooltipFlag flag) {
        var api = OptionalApi.INSTANCE;
        if (api == null) return null;
        try {
            var set = tag ? tag(api.registry, id) : null;
            if (set != null && set.size() == 0) return new Info(null, null, 0, List.of(), 0);
            var representative = tag ? set == null ? null : set.get(0) : api.registry.getHolder(id).orElse(null);
            if (representative == null) return null;
            var representativeId = representative.unwrapKey().orElseThrow().location();
            if (api.registry.getDefaultKey().equals(representativeId)) return null;
            Object chemical = representative.value();
            var texture = (ResourceLocation) api.icon.invokeExact(chemical);
            int tint = (int) api.tint.invokeExact(chemical);
            var tooltip = new ArrayList<Component>();
            tooltip.add((Component) api.name.invokeExact(chemical));
            Object stack = api.stack.invokeExact((Holder<?>) representative, Math.max(1L, amount));
            api.tooltip.invokeExact(stack, context, (List<Component>) tooltip, flag);
            return new Info(representativeId, texture, tint, List.copyOf(tooltip), set == null ? -1 : set.size());
        } catch (Throwable failure) {
            return unavailable(failure);
        }
    }

    public static List<ResourceLocation> tags(ResourceLocation id) {
        var api = OptionalApi.INSTANCE;
        if (api == null) return List.of();
        return api.registry.getHolder(id).stream().flatMap(Holder::tags).map(TagKey::location).sorted().toList();
    }

    private static <T> HolderSet.Named<T> tag(Registry<T> registry, ResourceLocation id) {
        return registry.getTag(TagKey.create(registry.key(), id)).orElse(null);
    }

    private static Api load() {
        var mods = ModList.get();
        if (mods == null || !mods.isLoaded("mekanism")) return null;
        try {
            return new Api();
        } catch (Throwable failure) {
            unavailable(failure);
            LogUtils.getLogger().warn("AutoUI chemical filter display disabled: incompatible Mekanism public API ({})", failure.toString());
            return null;
        }
    }

    private static <T> T unavailable(Throwable failure) {
        if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
        return null;
    }

    private static final class Api {
        private final Class<?> stackType;
        private final DefaultedRegistry<?> registry;
        private final MethodHandle id, empty, stack, name, icon, tint, tooltip;

        Api() throws Throwable {
            var lookup = MethodHandles.publicLookup();
            var api = type("mekanism.api.MekanismAPI");
            var chemical = type("mekanism.api.chemical.Chemical");
            stackType = type("mekanism.api.chemical.ChemicalStack");
            registry = Objects.requireNonNull((DefaultedRegistry<?>) lookup.findStaticGetter(api, "CHEMICAL_REGISTRY",
                    DefaultedRegistry.class).invokeExact());
            id = lookup.findVirtual(stackType, "getTypeRegistryName", methodType(ResourceLocation.class))
                    .asType(methodType(ResourceLocation.class, Object.class));
            empty = lookup.findVirtual(stackType, "isEmpty", methodType(boolean.class))
                    .asType(methodType(boolean.class, Object.class));
            stack = lookup.findConstructor(stackType, methodType(void.class, Holder.class, long.class))
                    .asType(methodType(Object.class, Holder.class, long.class));
            name = lookup.findVirtual(chemical, "getTextComponent", methodType(Component.class))
                    .asType(methodType(Component.class, Object.class));
            icon = lookup.findVirtual(chemical, "getIcon", methodType(ResourceLocation.class))
                    .asType(methodType(ResourceLocation.class, Object.class));
            tint = lookup.findVirtual(chemical, "getTint", methodType(int.class)).asType(methodType(int.class, Object.class));
            tooltip = lookup.findVirtual(stackType, "appendHoverText", methodType(void.class, Item.TooltipContext.class,
                    List.class, TooltipFlag.class)).asType(methodType(void.class, Object.class,
                    Item.TooltipContext.class, List.class, TooltipFlag.class));
        }

        private static Class<?> type(String name) throws ClassNotFoundException {
            return Class.forName(name, false, ChemicalFilterDisplay.class.getClassLoader());
        }
    }
}
