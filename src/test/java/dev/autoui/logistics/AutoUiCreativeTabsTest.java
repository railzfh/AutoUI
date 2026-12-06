package dev.autoui.logistics;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AutoUiCreativeTabsTest {
    @Test
    void registersOneCreativeTabWithAllSixEntriesInPlayerOrder() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var tabs = AutoUiCreativeTabs.TABS.getEntries();
        assertEquals(1, tabs.size());
        var tab = tabs.iterator().next().getKey();
        assertEquals(Registries.CREATIVE_MODE_TAB.location(), tab.registry());
        assertEquals("autoui:main", tab.location().toString());
        assertEquals(List.of("autoui:factory_controller", "autoui:device_registrar", "autoui:stock_relay",
                        "autoui:upgrade_chip", "autoui:range_card_t1", "autoui:range_card_t2"),
                AutoUiCreativeTabs.CONTENTS.stream().map(holder -> holder.unwrapKey().orElseThrow().location().toString()).toList());
    }
}
