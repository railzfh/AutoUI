package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.dag.ExecutionProfile;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

import static dev.autoui.logistics.ControllerUpgrades.Action.*;
import static dev.autoui.logistics.ControllerUpgrades.Result.APPLIED;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryExecutionProfileGameTests {
    @GameTest(template = "line_test", batch = "autoui_execution_profile")
    public static void realHostProgressAndConfigReloadReconcileEveryCanvasWithoutSharingProfiles(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var anchor = f.anchor.above(6);
            var secondHost = FactoryControllerGameTests.place(f.level, anchor, f.owner);
            try {
                var opened = ControllerAccess.activeGraph(f.owner);
                f.owner.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 3));
                f.owner.getInventory().setItem(1, new ItemStack(FactoryUpgrades.T1.get()));
                apply(f, UPGRADE_SPEED);
                apply(f, UPGRADE_THROUGHPUT);
                apply(f, UPGRADE_ARRAY);
                apply(f, INSTALL_T1);
                var current = ControllerAccess.activeGraph(f.owner);
                helper.assertTrue(current.line() == line && current.sessionId().equals(opened.sessionId()),
                        "paid changes keep the selected line and session");
                helper.assertValueEqual(line.profile, ExecutionProfile.controller(15, 2, 32, 32), "persisted tracks and card set effective limits");
                helper.assertTrue(f.owned.create(), "host creates another canvas");
                helper.assertValueEqual(f.owned.active().profile, line.profile, "new canvas inherits effective limits");
                helper.assertValueEqual(ControllerAccess.world(f.level, secondHost.controllerId(), anchor).controllerRadius(),
                        16, "the same owner's other host stays on its own base profile");

                var outside = f.anchor.east(17);
                helper.assertTrue(current.scope().contains(outside), "T1 initially reaches the endpoint");
                ModConfigSpec.IntValue t1Radius = FactoryServerConfig.SPEC.getValues().get(List.of("rangeRadius", "level1"));
                int original = t1Radius.getAsInt();
                try {
                    t1Radius.set(16);
                    FactoryServerConfig.refresh();
                    var contracted = ControllerAccess.world(f.level, f.hostId, f.anchor);
                    helper.assertValueEqual(contracted.controllerRadius(), 16, "scheduler sees reload without a transaction");
                    helper.assertFalse(current.scope().contains(outside), "older access does not keep the larger radius");
                    helper.assertTrue(f.owned.all().stream().allMatch(canvas -> canvas.profile.controllerRadius() == 16),
                            "all canvases see the config shrink");
                } finally {
                    t1Radius.set(original);
                    FactoryServerConfig.refresh();
                }
                helper.assertTrue(ControllerAccess.world(f.level, f.hostId, f.anchor).contains(outside),
                        "reloaded value expands the same physical host again");
                apply(f, REMOVE_CARD);
                helper.assertValueEqual(ControllerAccess.activeGraph(f.owner).scope().controllerRadius(), 16, "removal restores the baseline");
                helper.assertValueEqual(line.profile.maxItems(), 512, "removal does not reset other tracks");
                helper.succeed();
            } finally {
                f.level.removeBlock(anchor, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void paidTrackCannotWidenAnExplicitlyLimitedFixture(GameTestHelper helper) {
        var limit = ExecutionProfile.controller(60, 1, 2, 5);
        try (var fixed = new GameTestBudgets(helper, limit); var f = new FactoryControllerGameTests.Fixture(helper)) {
            f.owner.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get()));
            apply(f, UPGRADE_ARRAY);
            var scope = ControllerAccess.world(f.level, f.hostId, f.anchor);
            helper.assertValueEqual(scope.controllerRadius(), 5, "explicit fixture range wins over server defaults");
            helper.assertTrue(f.owned.active().profile == limit, "explicit fixture profile stays pinned");
            helper.succeed();
        }
    }

    private static void apply(FactoryControllerGameTests.Fixture f, ControllerUpgrades.Action action) {
        var graph = ControllerAccess.activeGraph(f.owner);
        var state = ControllerUpgrades.state(f.owner);
        f.helper.assertValueEqual(ControllerUpgrades.apply(f.owner, graph.hostId(), graph.sessionId(), state.revision(), action),
                APPLIED, "physical upgrade transaction: " + action);
    }
}
