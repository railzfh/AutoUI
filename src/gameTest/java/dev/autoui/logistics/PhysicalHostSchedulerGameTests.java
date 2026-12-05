package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.registry.RelativeFace.FRONT;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class PhysicalHostSchedulerGameTests {
    @GameTest(template = "line_test")
    public static void overlappingHostsShareTheWorldButRotateFirstAccessByOwnerThenHost(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(new BlockPos(1, 2, 1));
        var anchors = List.of(origin, origin.east(2), origin.east(4));
        var from = origin.south();
        var targets = List.of(origin.south(2), origin.east(2).south(2), origin.east(4).south(2));
        var firstOwner = owner(level);
        var secondOwner = owner(level);
        try {
            var input = barrel(level, from);
            for (int slot = 0; slot < 4; slot++) input.setItem(slot, new ItemStack(Items.IRON_INGOT, 64));
            var first = place(level, anchors.get(0), firstOwner);
            var sibling = place(level, anchors.get(1), firstOwner);
            var other = place(level, anchors.get(2), secondOwner);
            for (var target : targets) barrel(level, target);
            install(level, first, from, targets.get(0), 11);
            install(level, sibling, from, targets.get(1), 22);
            install(level, other, from, targets.get(2), 33);

            var governor = oneSettlement();
            for (int tick = 1; tick <= 3; tick++) {
                FactoryScheduler.runTick(level.getServer(), tick, governor);
                helper.assertValueEqual(governor.snapshot().current().commit().units(), 2L, "one settlement per tick");
                helper.assertValueEqual(stack(level, targets.get(tick == 1 ? 0 : tick == 2 ? 2 : 1)), 64,
                        "physical owner gets access before its second host, with no owner online");
            }
            helper.assertValueEqual(stack(level, from), 64, "three hosts settle once each against the same physical stock");
            var dimension = level.dimension().location().toString();
            var firstContext = new WorkBudgetGovernor.Context(firstOwner.getUUID(), dimension, first, "line-1");
            var siblingContext = new WorkBudgetGovernor.Context(firstOwner.getUUID(), dimension, sibling, "line-1");
            helper.assertValueEqual(governor.snapshot(firstContext).total().moved(), 64L, "first host has its own budget row");
            helper.assertValueEqual(governor.snapshot(siblingContext).total().moved(), 64L, "second host has its own budget row");
            helper.assertValueEqual(governor.ownerSnapshot(firstOwner.getUUID()).total().moved(), 128L, "same owner still aggregates");
            helper.assertValueEqual(governor.snapshot().total().moved(), 192L, "server totals still aggregate");
            helper.succeed();
        } finally {
            anchors.forEach(pos -> level.removeBlock(pos, false));
            targets.forEach(pos -> level.removeBlock(pos, false));
            level.removeBlock(from, false);
        }
    }

    @GameTest(template = "line_test")
    public static void aDetachedTurnWaitsForTheSameControllerToReload(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 2, 1));
        var from = anchor.south();
        var to = from.east();
        var player = owner(level);
        try {
            var id = place(level, anchor, player);
            var source = barrel(level, from);
            source.setItem(0, new ItemStack(Items.IRON_INGOT, 64));
            barrel(level, to);
            install(level, id, from, to, 7);
            var saved = level.getBlockEntity(anchor).saveWithFullMetadata(level.registryAccess());
            var governor = oneSettlement();
            level.removeBlockEntity(anchor);
            FactoryScheduler.runTick(level.getServer(), 1, governor);
            helper.assertValueEqual(stack(level, to), 0, "the missing host cannot run");
            var restored = BlockEntity.loadStatic(anchor, level.getBlockState(anchor), saved, level.registryAccess());
            level.setBlockEntity(restored);
            restored.onLoad();
            helper.assertValueEqual(FactoryController.loaded(level, anchor).controllerId(), id, "the host UUID survived the unload");
            FactoryScheduler.untrack(level, anchor, UUID.randomUUID());
            FactoryScheduler.runTick(level.getServer(), 2, governor);
            helper.assertValueEqual(stack(level, to), 64, "the same physical host runs again with no visiting player");
            helper.assertValueEqual(stack(level, from), 0, "reload neither duplicates nor loses stock");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
            level.removeBlock(from, false);
            level.removeBlock(to, false);
        }
    }

    @GameTest(template = "line_test")
    public static void profileResolvesTheHostWhenOwnerDimensionAndLineIdOverlap(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = helper.absolutePos(new BlockPos(1, 2, 1));
        var second = anchor.east(2);
        var from = anchor.south();
        var to = from.east();
        var player = owner(level);
        try {
            var firstId = place(level, anchor, player);
            var secondId = place(level, second, player);
            barrel(level, from);
            barrel(level, to);
            install(level, firstId, from, to, 11);
            install(level, secondId, from, to, 22);
            var server = level.getServer();
            var views = FactoryProfiles.lines(server).stream()
                    .filter(view -> view.anchor().equals(anchor) || view.anchor().equals(second)).toList();
            helper.assertValueEqual(views.size(), 2, "a profile row for each controller");
            helper.assertValueEqual(views.stream().map(FactoryProfiles.LineView::qualifiedId).distinct().count(), 2L,
                    "the two line-1 rows have distinct full IDs");
            var first = views.stream().filter(view -> view.anchor().equals(anchor)).findFirst().orElseThrow();
            var sibling = views.stream().filter(view -> view.anchor().equals(second)).findFirst().orElseThrow();
            helper.assertValueEqual(first.owner(), sibling.owner(), "both rows show the actual common owner");
            helper.assertValueEqual(FactoryProfiles.edges(server, first, 1, false).rows().getFirst().id(), 11, "first graph edge");
            helper.assertValueEqual(FactoryProfiles.edges(server, sibling, 1, false).rows().getFirst().id(), 22, "second graph edge");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
            level.removeBlock(second, false);
            level.removeBlock(from, false);
            level.removeBlock(to, false);
        }
    }

    @GameTest(template = "line_test")
    public static void fullIntervalPicksUpAtTheFirstDeferredOwner(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(new BlockPos(1, 2, 1));
        var from = origin.above();
        var to = from.east();
        var anchors = new ArrayList<BlockPos>();
        var lines = new ArrayList<LiveLineData.Line>();
        var data = LiveLineData.get(level);
        try {
            barrel(level, from);
            barrel(level, to);
            for (int i = 0; i < 9; i++) {
                var anchor = origin.offset(i % 3 * 2, 0, i / 3 * 2);
                anchors.add(anchor);
                var id = place(level, anchor, owner(level));
                install(level, id, from, to, i);
                lines.add(data.findController(id).active());
            }

            var firstHost = data.controllerAt(anchors.getFirst());
            helper.assertTrue(firstHost.create(), "the first host has another running line");
            install(level, firstHost.controllerId, from, to, 20);
            var extra = firstHost.active();

            FactoryScheduler.runInterval(level.getServer());
            helper.assertTrue(lines.subList(0, 8).stream().allMatch(line -> line.timingSnapshot().samples() == 1),
                    "one turn for each of the first eight physical owners");
            helper.assertFalse(lines.getLast().timingSnapshot().sampled() || extra.timingSnapshot().sampled(),
                    "the turn limit defers the ninth owner and the first owner's next line");
            FactoryScheduler.runInterval(level.getServer());
            helper.assertTrue(lines.getLast().timingSnapshot().sampled(), "the ninth owner runs next");
            helper.assertTrue(extra.timingSnapshot().sampled(), "then the first owner's second line gets a turn");
            helper.succeed();
        } finally {
            anchors.forEach(pos -> level.removeBlock(pos, false));
            level.removeBlock(from, false);
            level.removeBlock(to, false);
        }
    }

    private static ServerPlayer owner(ServerLevel level) {
        return new ServerPlayer(level.getServer(), level, new GameProfile(UUID.randomUUID(), "physical-host"),
                ClientInformation.createDefault());
    }

    private static UUID place(ServerLevel level, BlockPos pos, ServerPlayer owner) {
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, owner, new ItemStack(block));
        return FactoryController.loaded(level, pos).controllerId();
    }

    private static BarrelBlockEntity barrel(ServerLevel level, BlockPos pos) {
        level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
        return (BarrelBlockEntity) level.getBlockEntity(pos);
    }

    private static int stack(ServerLevel level, BlockPos pos) {
        return ((BarrelBlockEntity) level.getBlockEntity(pos)).countItem(Items.IRON_INGOT);
    }

    private static void install(ServerLevel level, UUID host, BlockPos from, BlockPos to, int edge) {
        var data = LiveLineData.get(level);
        var line = data.findController(host).active();
        int front = FRONT.code();
        var graph = new DagGraph(List.of(0, 1),
                List.of(new DagGraph.Edge(edge, 0, 1, List.of(), true, DagGraph.NO_RELAY, ITEM, front, front)),
                List.of(new DagGraph.Port(0, ITEM, front), new DagGraph.Port(1, ITEM, front)));
        var barrel = BuiltInRegistries.BLOCK.getKey(Blocks.BARREL);
        LiveLineService.replaceGraph(data, line, new DagLineState(graph, Map.of(
                0, new DagLineState.Device(from, barrel, Direction.NORTH, Direction.NORTH),
                1, new DagLineState.Device(to, barrel, Direction.NORTH, Direction.NORTH))));
        LiveLineService.publishStart(data, line);
    }

    private static WorkBudgetGovernor oneSettlement() {
        return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(
                512, 32, 2, 4, 64, 100, 100, 100, 100, 100, 10, 16, 32, 16), () -> 0);
    }
}
