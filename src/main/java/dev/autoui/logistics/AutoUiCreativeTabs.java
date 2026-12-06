package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.item.FactoryUpgrades;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.level.ItemLike;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.List;

public final class AutoUiCreativeTabs {
    static final DeferredRegister<CreativeModeTab> TABS = DeferredRegister.create(Registries.CREATIVE_MODE_TAB, AutoUi.ID);
    static final List<Holder<? extends ItemLike>> CONTENTS = List.of(FactoryController.BLOCK, DeviceRegistrar.ITEM,
            StockRelay.BLOCK, FactoryUpgrades.CHIP, FactoryUpgrades.T1, FactoryUpgrades.T2);

    static {
        TABS.register("main", () -> CreativeModeTab.builder()
                .title(Component.translatable("itemGroup.autoui.main"))
                .icon(FactoryController.BLOCK::toStack)
                .displayItems(CONTENTS)
                .build());
    }

    private AutoUiCreativeTabs() {}

    public static void register(IEventBus bus) { TABS.register(bus); }
}
