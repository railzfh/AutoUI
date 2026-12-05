package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class WorkBudgetSchedulerGameTests {
    @GameTest(template = "line_test")
    public static void eightReadyLinesRotateFirstAccessWhenRemainingVisitsCannotSettle(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = f.anchor.above(6);
            for (int i = 0; i < 8; i++) {
                var line = i == 0 ? f.owned.active() : f.createLine();
                var src = from.east(i * 2);
                f.level.setBlockAndUpdate(src, Blocks.BARREL.defaultBlockState());
                f.level.setBlockAndUpdate(src.south(), Blocks.BARREL.defaultBlockState());
                var input = (BarrelBlockEntity) f.level.getBlockEntity(src);
                for (int slot = 0; slot < 16; slot++) input.setItem(slot, new ItemStack(Items.GOLD_INGOT, 64));
                f.bindItems(line, src, src.south());
                f.start(line);
            }
            try {
                var governor = new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                        2048, 16, 2, 8, 1024, 100, 100, 100, 100, 100, 10, 32, 32, 32), () -> 0);
                for (int tick = 1; tick <= 8; tick++)
                    FactoryScheduler.runTick(f.level.getServer(), tick, governor);
                for (int i = 0; i < 8; i++) {
                    var target = (BarrelBlockEntity) f.level.getBlockEntity(from.east(i * 2).south());
                    helper.assertValueEqual(target.countItem(Items.GOLD_INGOT), 64, "one fresh settlement for canvas " + i);
                }
            } finally {
                for (int i = 0; i < 8; i++) {
                    f.level.removeBlock(from.east(i * 2), false);
                    f.level.removeBlock(from.east(i * 2).south(), false);
                }
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void onePlannerUnitStillRotatesBetweenRunningAndResumingHosts(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            f.bindItems(f.owned.active(), f.source, f.target);
            f.enableResume(f.owned.active());
            f.owned.active().desiredRunning = true;
            var other = new Owner(f.level);
            var anchor = f.anchor.above(3);
            var from = f.anchor.above(2);
            var to = from.east();
            try {
                var host = FactoryControllerGameTests.place(f.level, anchor, other);
                helper.assertTrue(FactoryControllerGameTests.open(other, anchor), "owner opens the second host");
                f.level.setBlockAndUpdate(from, Blocks.BARREL.defaultBlockState());
                f.level.setBlockAndUpdate(to, Blocks.BARREL.defaultBlockState());
                var source = (BarrelBlockEntity) f.level.getBlockEntity(from);
                var target = (BarrelBlockEntity) f.level.getBlockEntity(to);
                source.setItem(0, new ItemStack(Items.GOLD_INGOT, 64));
                var line = f.data.findController(host.controllerId()).active();
                helper.assertValueEqual(FactoryControllerGameTests.add(other, line, from, Direction.NORTH), "ok", "second host's source");
                helper.assertValueEqual(FactoryControllerGameTests.add(other, line, to, Direction.NORTH), "ok", "second host's receiver");
                helper.assertValueEqual(FactoryControllerGameTests.edit(other, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(),
                        "ok", "second host's edge");
                helper.assertTrue(FactoryControllerGameTests.startItems(other, f.data, line), "second host is ready to run");
                var governor = smallBudget(1);
                var server = f.level.getServer();
                for (int tick = 1; tick <= 240; tick++) {
                    FactoryScheduler.runTick(server, tick, governor);
                    helper.assertTrue(governor.snapshot().current().maintenance().units() <= 1, "count cap is real");
                }
                f.assertDelivery(0, 0);
                helper.assertValueEqual(source.countItem(Items.GOLD_INGOT), 0, "second host extracted");
                helper.assertValueEqual(target.countItem(Items.GOLD_INGOT), 64, "second host conserved the complete stack");
                helper.assertTrue(f.owned.active().running && line.running, "both physical hosts made progress");
                helper.succeed();
            } finally {
                f.level.removeBlock(anchor, false);
                f.level.removeBlock(from, false);
                f.level.removeBlock(to, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void pausedDispatchWaitsForHostReloadRegardlessOfOwnerState(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.enableResume(line);
            f.start(line);
            var governor = smallBudget(1);
            var server = f.level.getServer();
            long tick = 1;
            while (line.dag.turn == null && tick < 96) FactoryScheduler.runTick(server, tick++, governor);
            helper.assertTrue(line.dag.turn != null, "tick created a continuation before any write");
            var continuation = line.dag.turn;
            f.assertDelivery(32, 0);

            var saved = f.level.getBlockEntity(f.anchor).saveWithFullMetadata(f.level.registryAccess());
            f.level.removeBlockEntity(f.anchor);
            for (int i = 0; i < 32; i++) FactoryScheduler.runTick(server, tick++, governor);
            f.assertDelivery(32, 0);
            helper.assertTrue(line.dag.turn == continuation, "unloaded host was never dispatched");
            var restored = BlockEntity.loadStatic(f.anchor, f.level.getBlockState(f.anchor), saved, f.level.registryAccess());
            f.level.setBlockEntity(restored);
            restored.onLoad();
            f.owner.spectator = true;
            for (int i = 0; i < 48; i++) FactoryScheduler.runTick(server, tick++, governor);
            helper.assertTrue(line.running && line.desiredRunning, "an actor's spectator state does not revoke world execution");
            f.assertDelivery(0, 0);
            helper.succeed();
        }
    }

    private static WorkBudgetGovernor smallBudget(int maintenance) {
        return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                64, 16, 8, 4, maintenance, 100, 100, 100, 100, 100, 10, 16, 16, 16), () -> 0);
    }
}
