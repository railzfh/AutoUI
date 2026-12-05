package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryServerConfigGameTests {
    @GameTest(template = "line_test", batch = "autoui_balance_config")
    public static void reloadPublishesAllValuesTogetherAndKeepsUnchangedSnapshot(GameTestHelper helper) {
        helper.assertTrue(FactoryServerConfig.SPEC.isLoaded(), "NeoForge loaded the SERVER config for the test world");
        var before = FactoryBalance.current();
        var capacity = FactoryServerConfig.CAPACITY_FE.getAsInt();
        var enabled = FactoryServerConfig.POWER_ENABLED.getAsBoolean();
        try {
            int changed = capacity == 12345 ? 12346 : 12345;
            FactoryServerConfig.CAPACITY_FE.set(changed);
            FactoryServerConfig.POWER_ENABLED.set(!enabled);
            helper.assertTrue(FactoryBalance.current() == before, "individual raw edits do not expose a half-applied config");
            FactoryServerConfig.refresh();
            var after = FactoryBalance.current();
            helper.assertValueEqual(after.capacityFe(), changed, "new capacity is visible");
            helper.assertValueEqual(after.powerEnabled(), !enabled, "new enabled setting is visible in the same snapshot");
            FactoryServerConfig.refresh();
            helper.assertTrue(FactoryBalance.current() == after, "an unchanged config does not invalidate host operations");
        } finally {
            FactoryServerConfig.CAPACITY_FE.set(capacity);
            FactoryServerConfig.POWER_ENABLED.set(enabled);
            FactoryServerConfig.refresh();
        }
        helper.assertValueEqual(FactoryBalance.current(), before, "restored the server's original rules");
        helper.succeed();
    }
}
