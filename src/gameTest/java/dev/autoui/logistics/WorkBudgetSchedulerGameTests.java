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

import java.util.List;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class WorkBudgetSchedulerGameTests {
    @GameTest(template = "line_test")
    public static void eightReadyLinesRotateFirstAccessWhenRemainingVisitsCannotSettle(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var from = f.anchor.above(6);
            for (int i = 0; i < 8; i++) {
                if (i > 0) helper.assertTrue(f.owned.create(), "canvas created");
                var src = from.east(i * 2);
                f.level.setBlockAndUpdate(src, Blocks.BARREL.defaultBlockState());
                f.level.setBlockAndUpdate(src.south(), Blocks.BARREL.defaultBlockState());
                var input = (BarrelBlockEntity) f.level.getBlockEntity(src);
                for (int slot = 0; slot < 16; slot++) input.setItem(slot, new ItemStack(Items.GOLD_INGOT, 64));
                var line = f.owned.active();
                f.bindItems(line, src, src.south());
                f.start(line);
            }
            try {
                var governor = new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                        2048, 16, 2, 8, 1024, 100, 100, 100, 100, 100, 10, 32, 32, 32), () -> 0);
                for (int tick = 1; tick <= 8; tick++)
                    FactoryScheduler.runTick(f.level.getServer(), List.of(f.owner), tick, governor);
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
    public static void eachOwnerGetsFirstAccessWhenOneSettlementConsumesTheWriteLane(GameTestHelper helper) {
        var idle = new Owner(helper.getLevel());
        var governor = new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                256, 16, 2, 4, 64, 100, 100, 100, 100, 100, 10, 32, 32, 32), () -> 0);
        FactoryScheduler.runTick(helper.getLevel().getServer(), List.of(idle), 0, governor);
        try (var f = new Fixture(helper)) {
            f.seedItems(1024);
            f.bindItems(f.owned.active(), f.source, f.target);
            f.start(f.owned.active());
            var other = new Owner(f.level);
            other.permission = 2;
            var from = f.anchor.above(2);
            var to = from.east();
            other.setPos(from.getX(), from.getY(), from.getZ());
            f.level.setBlockAndUpdate(from, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(to, Blocks.BARREL.defaultBlockState());
            var source = (BarrelBlockEntity) f.level.getBlockEntity(from);
            var target = (BarrelBlockEntity) f.level.getBlockEntity(to);
            for (int slot = 0; slot < 16; slot++) source.setItem(slot, new ItemStack(Items.GOLD_INGOT, 64));
            var line = f.data.editLines(other.getUUID()).active();
            helper.assertValueEqual(FactoryControllerGameTests.add(other, line, from, Direction.NORTH), "ok", "direct source");
            helper.assertValueEqual(FactoryControllerGameTests.add(other, line, to, Direction.NORTH), "ok", "direct receiver");
            helper.assertValueEqual(FactoryControllerGameTests.edit(other, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(),
                    "ok", "direct edge");
            helper.assertTrue(FactoryControllerGameTests.startItems(other, f.data, line), "direct owner may start");
            try {
                var first = new WorkBudgetGovernor.Context(f.owner.getUUID(), f.level.dimension().location().toString(), f.owned.active().id);
                var second = new WorkBudgetGovernor.Context(other.getUUID(), f.level.dimension().location().toString(), line.id);
                var server = f.level.getServer();
                for (int tick = 1; tick <= 2; tick++) {
                    FactoryScheduler.runTick(server, List.of(idle, f.owner, other), tick, governor);
                    helper.assertValueEqual(governor.snapshot().current().commit().units(), 2L, "one indivisible item settlement per tick");
                }
                helper.assertTrue(governor.snapshot(first).total().moved() > 0, "anchored owner got a settlement");
                helper.assertTrue(governor.snapshot(second).total().moved() > 0, "direct owner got a settlement on the next tick");
                helper.assertValueEqual(source.countItem(Items.GOLD_INGOT) + target.countItem(Items.GOLD_INGOT), 1024, "direct owner's stock is conserved");
                helper.succeed();
            } finally {
                LiveLineService.stop(f.data, line);
                f.level.removeBlock(from, false);
                f.level.removeBlock(to, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void onePlannerUnitStillRotatesBetweenDirectAndOfflineOwners(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            f.bindItems(f.owned.active(), f.source, f.target);
            f.enableResume(f.owned.active());
            f.owned.active().desiredRunning = true;
            var other = new Owner(f.level);
            other.permission = 2;
            var from = f.anchor.above(2);
            var to = from.east();
            other.setPos(from.getX(), from.getY(), from.getZ());
            f.level.setBlockAndUpdate(from, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(to, Blocks.BARREL.defaultBlockState());
            var source = (BarrelBlockEntity) f.level.getBlockEntity(from);
            var target = (BarrelBlockEntity) f.level.getBlockEntity(to);
            source.setItem(0, new ItemStack(Items.GOLD_INGOT, 64));
            var line = f.data.editLines(other.getUUID()).active();
            helper.assertValueEqual(FactoryControllerGameTests.add(other, line, from, Direction.NORTH), "ok", "direct source");
            helper.assertValueEqual(FactoryControllerGameTests.add(other, line, to, Direction.NORTH), "ok", "direct receiver");
            helper.assertValueEqual(FactoryControllerGameTests.edit(other, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(),
                    "ok", "direct edge");
            helper.assertTrue(FactoryControllerGameTests.startItems(other, f.data, line), "direct owner may start");
            try {
                var governor = smallBudget(1);
                var server = f.level.getServer();
                for (int tick = 1; tick <= 240; tick++) {
                    FactoryScheduler.runTick(server, List.of(other), tick, governor);
                    helper.assertTrue(governor.snapshot().current().maintenance().units() <= 1, "count cap is real");
                }
                f.assertDelivery(0, 0);
                helper.assertValueEqual(source.countItem(Items.GOLD_INGOT), 0, "direct owner extracted");
                helper.assertValueEqual(target.countItem(Items.GOLD_INGOT), 64, "direct owner conserved the complete stack");
                helper.assertTrue(f.owned.active().running && line.running, "both owners made progress");
                helper.succeed();
            } finally {
                LiveLineService.stop(f.data, line);
                f.level.removeBlock(from, false);
                f.level.removeBlock(to, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void pausedDispatchDoesNotWriteAfterAnchorUnloadOrPlayerRevocation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.enableResume(line);
            f.start(line);
            var governor = smallBudget(1);
            var server = f.level.getServer();
            long tick = 1;
            while (line.dag.turn == null && tick < 96) FactoryScheduler.runTick(server, List.of(f.owner), tick++, governor);
            helper.assertTrue(line.dag.turn != null, "tick created a continuation before any write");
            f.assertDelivery(32, 0);

            var saved = f.level.getBlockEntity(f.anchor).saveWithFullMetadata(f.level.registryAccess());
            f.level.removeBlockEntity(f.anchor);
            for (int i = 0; i < 32; i++) FactoryScheduler.runTick(server, List.of(), tick++, governor);
            f.assertDelivery(32, 0);
            var restored = BlockEntity.loadStatic(f.anchor, f.level.getBlockState(f.anchor), saved, f.level.registryAccess());
            f.level.setBlockEntity(restored);
            restored.onLoad();
            f.owner.spectator = true;
            for (int i = 0; i < 32; i++) FactoryScheduler.runTick(server, List.of(f.owner), tick++, governor);
            helper.assertFalse(line.running || line.desiredRunning, "the present player's revoked scope also revokes resume");
            helper.assertTrue(line.dag.turn == null, "revocation discards only scheduling state");
            f.assertDelivery(32, 0);
            helper.succeed();
        }
    }

    private static WorkBudgetGovernor smallBudget(int maintenance) {
        return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                64, 16, 8, 4, maintenance, 100, 100, 100, 100, 100, 10, 16, 16, 16), () -> 0);
    }
}
