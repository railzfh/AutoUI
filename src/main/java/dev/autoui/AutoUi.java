package dev.autoui;

import dev.autoui.item.DeviceRegistrar;
import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.AutoUiCreativeTabs;
import dev.autoui.logistics.FactoryController;
import dev.autoui.logistics.FactoryServerConfig;
import dev.autoui.logistics.StockRelay;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.ModContainer;

@Mod(AutoUi.ID)
public final class AutoUi {
    public static final String ID = "autoui";

    public AutoUi(IEventBus modBus, ModContainer container) {
        FactoryServerConfig.register(container, modBus);
        StockRelay.register(modBus);
        FactoryController.register(modBus);
        DeviceRegistrar.register(modBus);
        FactoryUpgrades.register(modBus);
        AutoUiCreativeTabs.register(modBus);
    }
}
