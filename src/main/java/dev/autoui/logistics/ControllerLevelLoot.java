package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.functions.LootItemFunctionType;
import net.minecraft.world.level.storage.loot.parameters.LootContextParam;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.Set;

/** Kept out of BlockEntity.collectComponents, which is also used by creative pick-block. */
final class ControllerLevelLoot implements LootItemFunction {
    private static final DeferredRegister<LootItemFunctionType<?>> FUNCTIONS =
            DeferredRegister.create(Registries.LOOT_FUNCTION_TYPE, AutoUi.ID);
    private static final ControllerLevelLoot INSTANCE = new ControllerLevelLoot();
    private static final DeferredHolder<LootItemFunctionType<?>, LootItemFunctionType<ControllerLevelLoot>> TYPE =
            FUNCTIONS.register("copy_controller_levels", () -> new LootItemFunctionType<>(MapCodec.unit(INSTANCE)));

    private ControllerLevelLoot() {}

    static void register(IEventBus bus) { FUNCTIONS.register(bus); }

    @Override
    public LootItemFunctionType<ControllerLevelLoot> getType() { return TYPE.get(); }

    @Override
    public Set<LootContextParam<?>> getReferencedContextParams() { return Set.of(LootContextParams.BLOCK_ENTITY); }

    @Override
    public ItemStack apply(ItemStack stack, LootContext context) {
        if (isController(stack) && !ControllerLifecycle.capturing(context.getLevel())
                && context.getParamOrNull(LootContextParams.BLOCK_ENTITY) instanceof FactoryController.Entity controller) {
            applyLevels(stack, controller.lootLevels());
        }
        return stack;
    }

    static boolean isController(ItemStack stack) { return stack.is(FactoryController.BLOCK.get().asItem()); }

    static void applyLevels(ItemStack stack, ControllerUpgrades.Levels levels) {
        if (!levels.equals(ControllerUpgrades.Levels.ZERO)) stack.set(ControllerUpgrades.LEVELS.get(), levels);
    }
}
