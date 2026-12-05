package dev.autoui.item;

import dev.autoui.AutoUi;
import net.minecraft.world.item.Item;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class FactoryUpgrades {
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    public static final DeferredItem<Item> CHIP = ITEMS.registerSimpleItem("upgrade_chip");
    public static final DeferredItem<Item> T1 = ITEMS.registerSimpleItem("range_card_t1");
    public static final DeferredItem<Item> T2 = ITEMS.registerSimpleItem("range_card_t2");

    private FactoryUpgrades() {}

    public static void register(IEventBus bus) { ITEMS.register(bus); }
}
