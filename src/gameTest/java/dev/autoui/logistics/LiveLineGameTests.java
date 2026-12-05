package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.FactoryControllerGameTests.add;
import static dev.autoui.logistics.FactoryControllerGameTests.edit;
import static dev.autoui.logistics.FactoryControllerGameTests.open;
import static dev.autoui.logistics.FactoryControllerGameTests.place;
import static dev.autoui.logistics.FactoryControllerGameTests.startItems;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class LiveLineGameTests {
    @GameTest(template = "line_test")
    public static void emptyDraftSelectionAndDeleteProtectRunningAndHeldGraphs(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var data = fixture.data;
            var owner = fixture.owned;
            var first = owner.active();
            var empty = DagLineView.snapshot(fixture.owner, owner);
            helper.assertTrue(empty.nodes().isEmpty() && empty.edges().isEmpty(), "an empty draft has no projected nodes");
            helper.assertValueEqual(empty.blockingReason(), BlockingReason.EMPTY_GRAPH, "an empty draft cannot start");
            helper.assertValueEqual(LiveLineService.manageLine(data, owner, Action.DELETE_LINE), "line_last", "keep the final line");

            fixture.bindItems(first, fixture.source, fixture.target);
            helper.assertTrue(startItems(fixture.owner, data, first), "the configured line starts");
            helper.assertValueEqual(LiveLineService.manageLine(data, owner, Action.CREATE_LINE), "line_created", "new line selected");
            var second = owner.active();
            helper.assertTrue(ControllerAccess.selectLine(fixture.owner, second.id), "actor selects the newly created draft");
            helper.assertTrue(second.dag.graph.nodes().isEmpty(), "new line starts with an independent empty graph");
            helper.assertValueEqual(LiveLineService.renameLine(data, owner, first.id, "Wrong"),
                    "line_changed", "stale rename does not rename the current line");
            LiveLineService.renameLine(data, owner, second.id, "  Workshop  ");
            helper.assertValueEqual(owner.overview(fixture.level.getGameTime()).getLast().name(), "Workshop", "rename is visible in overview");

            helper.assertTrue(ControllerAccess.selectLine(fixture.owner, first.id), "return to the running line");
            helper.assertFalse(DagLineView.snapshot(fixture.owner, owner).selection().canDelete(), "running line cannot be deleted");
            helper.assertValueEqual(LiveLineService.manageLine(data, owner, first, Action.DELETE_LINE),
                    "line_running", "server also guards deletion");
            LiveLineService.stop(data, first);
            first.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 1);
            helper.assertFalse(DagLineView.snapshot(fixture.owner, owner).selection().canDelete(), "held items disable deletion");
            helper.assertValueEqual(LiveLineService.manageLine(data, owner, first, Action.DELETE_LINE), "pending", "held items are preserved");
            first.dag.edge(0).pending = ItemStack.EMPTY;
            helper.assertValueEqual(LiveLineService.manageLine(data, owner, first, Action.DELETE_LINE),
                    "line_deleted", "paused empty line can be deleted");
            helper.assertValueEqual(ControllerAccess.activeGraph(fixture.owner).line().id, second.id,
                    "the other line stays selected by its stable ID");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blockedChestsDoNotConsumeStockAndRatesCreditOnlyDeliveredItems(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.owned.active();
            fixture.bindItems(line, fixture.source, fixture.target);
            var source = container(fixture, fixture.source);
            var target = container(fixture, fixture.target);
            for (int slot = 0; slot < target.getContainerSize(); slot++) target.setItem(slot, new ItemStack(Items.STONE, 64));
            helper.assertTrue(startItems(fixture.owner, fixture.data, line), "backpressure does not disqualify valid ports");
            for (int probe = 0; probe < 16 && !"blocked".equals(line.dag.edge(0).state); probe++) turn(fixture);
            var blocked = DagLineView.snapshot(fixture.owner, fixture.owned);
            helper.assertValueEqual(blocked.edges().getFirst().state(), "blocked", "the edge reports destination backpressure");
            helper.assertValueEqual(blocked.rates().outputPerMin(), 0.0, "simulation does not count as throughput");
            helper.assertValueEqual(source.countItem(Items.IRON_INGOT), 32, "full target did not extract stock");
            target.clearContent();
            turn(fixture);
            var flowing = DagLineView.snapshot(fixture.owner, fixture.owned);
            helper.assertValueEqual(flowing.edges().getFirst().moved(), 32, "the same edge delivers within one turn when unblocked");
            helper.assertValueEqual(target.countItem(Items.IRON_INGOT), 32, "real inventory contains the counted delivery");
            helper.assertValueEqual(source.countItem(Items.IRON_INGOT), 0, "conservation after backpressure");
            helper.assertValueEqual(flowing.rates().outputPerMin(), 32.0, "only actual output is reflected");
            helper.assertValueEqual(flowing.rates().idleTicks(), 0, "the last real delivery was this tick");
            var aged = line.telemetry.snapshot(fixture.level.getGameTime() + 1201);
            helper.assertValueEqual(aged.outputPerMin(), 0.0, "old deliveries age out of the rate window");
            helper.assertValueEqual(aged.idleTicks(), 1201, "idle age tracks the last delivery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void itemBudgetRotatesAcrossHostsBeforeReturningToTheirOtherLines(GameTestHelper helper) {
        try (var budgets = GameTestBudgets.limit(helper, ITEM, 8); var fixture = new Fixture(helper)) {
            var source = container(fixture, fixture.source);
            source.setItem(0, new ItemStack(Items.IRON_INGOT, 64));
            source.setItem(1, new ItemStack(Items.IRON_INGOT, 64));
            var anchors = new ArrayList<BlockPos>();
            var lines = new ArrayList<LiveLineData.Line>();
            try {
                lines.add(bindAndStart(helper, fixture, fixture.owner, fixture.owned.active()));
                for (int i = 0; i < 8; i++) {
                    var player = new Owner(fixture.level);
                    var anchor = fixture.anchor.south(2).above(i);
                    var host = place(fixture.level, anchor, player);
                    anchors.add(anchor);
                    helper.assertTrue(open(player, anchor), "open a distinct physical controller");
                    lines.add(bindAndStart(helper, fixture, player, fixture.data.findController(host.controllerId()).active()));
                }
                var extra = bindAndStart(helper, fixture, fixture.owner, fixture.createLine());
                FactoryScheduler.runInterval(fixture.level.getServer());
                helper.assertValueEqual(container(fixture, fixture.target).countItem(Items.IRON_INGOT), 64, "eight global item turns");
                helper.assertValueEqual(source.countItem(Items.IRON_INGOT), 64, "stock remains for deferred controllers");
                helper.assertValueEqual(lines.getLast().timingSnapshot().samples(), 0L, "ninth host waits for the next interval");
                helper.assertValueEqual(extra.timingSnapshot().samples(), 0L, "first host's extra line waits too");
                FactoryScheduler.runInterval(fixture.level.getServer());
                helper.assertValueEqual(lines.getLast().timingSnapshot().samples(), 1L, "deferred controller receives a turn");
                helper.assertValueEqual(extra.timingSnapshot().samples(), 1L, "controller resumes from its next line");
                helper.assertValueEqual(container(fixture, fixture.target).countItem(Items.IRON_INGOT), 128, "both intervals conserve stock");
                helper.assertValueEqual(source.countItem(Items.IRON_INGOT), 0, "the two intervals accounted for all items");
            } finally {
                anchors.forEach(pos -> fixture.level.removeBlock(pos, false));
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void ninthEdgeGetsANewWindowWithoutIncreasingTheLineBudget(GameTestHelper helper) {
        try (var budgets = GameTestBudgets.limit(helper, ITEM, 8); var fixture = new Fixture(helper)) {
            var line = fixture.owned.active();
            var sources = new ArrayList<BlockPos>();
            try {
                helper.assertValueEqual(add(fixture.owner, line, fixture.target, Direction.NORTH), "ok", "shared destination");
                for (int i = 1; i <= 9; i++) {
                    var pos = fixture.anchor.above(i + 1);
                    sources.add(pos);
                    fixture.level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
                    container(fixture, pos).setItem(0, new ItemStack(Items.IRON_INGOT, 16));
                    helper.assertValueEqual(add(fixture.owner, line, pos, Direction.NORTH), "ok", "bind candidate source");
                    helper.assertValueEqual(edit(fixture.owner, line, ADD_EDGE, i, 0).diagnostic(), "ok", "bind candidate edge");
                }
                helper.assertTrue(startItems(fixture.owner, fixture.data, line), "bounded graph is ready");
                turn(fixture);
                helper.assertValueEqual(container(fixture, fixture.target).countItem(Items.IRON_INGOT), 8, "first window spent eight items");
                helper.assertValueEqual(container(fixture, sources.getLast()).getItem(0).getCount(), 16, "ninth edge did not run early");
                helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "first window spends one timed line turn");
                turn(fixture);
                helper.assertValueEqual(container(fixture, fixture.target).countItem(Items.IRON_INGOT), 16, "second window spent eight");
                helper.assertValueEqual(container(fixture, sources.getLast()).getItem(0).getCount(), 15, "ninth edge was visited");
                helper.assertValueEqual(line.timingSnapshot().samples(), 2L, "second window spends one more timed line turn");
                helper.succeed();
            } finally {
                sources.forEach(pos -> fixture.level.removeBlock(pos, false));
            }
        }
    }

    @GameTest(template = "line_test")
    public static void replacementBlockAndDisabledEdgesReportDistinctBlockers(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.owned.active();
            fixture.bindItems(line, fixture.source, fixture.target);
            helper.assertValueEqual(edit(fixture.owner, line, TOGGLE_EDGE, 0, -1).diagnostic(), "ok", "disable the only edge");
            var disabled = DagLineView.snapshot(fixture.owner, fixture.owned);
            helper.assertValueEqual(disabled.blockingReason(), BlockingReason.NO_ENABLED_EDGE, "disabled graph cannot start");
            helper.assertValueEqual(disabled.blockedEdge(), 0, "show the disabled edge");
            helper.assertValueEqual(edit(fixture.owner, line, TOGGLE_EDGE, 0, -1).diagnostic(), "ok", "enable the edge");
            fixture.level.setBlockAndUpdate(fixture.target, Blocks.BARREL.defaultBlockState());
            var replaced = DagLineView.snapshot(fixture.owner, fixture.owned);
            helper.assertValueEqual(replaced.blockingReason(), BlockingReason.MISSING, "a different block is not the saved binding");
            helper.assertValueEqual(replaced.blockedNode(), 1, "the replaced node is identified");
            helper.assertFalse(startItems(fixture.owner, fixture.data, line), "replacement cannot silently start");
            turn(fixture);
            helper.assertValueEqual(container(fixture, fixture.source).countItem(Items.IRON_INGOT), 32, "no transfer into the wrong block");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blockedGraphResumeCanBeCancelledForAllMedia(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.configure();
            fixture.enableResume(original);
            fixture.start(original);
            fixture.level.removeBlock(fixture.target, false);

            var registries = fixture.level.registryAccess();
            var resumed = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            var storage = fixture.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, resumed);
            LiveLineData.get(fixture.level);
            try {
                var owned = resumed.findController(fixture.hostId);
                var line = owned.active();
                turn(fixture);
                var pending = DagLineView.snapshot(fixture.owner, owned);
                helper.assertTrue(pending.resumePending() && pending.canStop() && !pending.running() && !pending.runnable(),
                        "an attempted resume is still stoppable while the graph is blocked");
                helper.assertValueEqual(pending.blockingReason(), BlockingReason.MISSING, "target is still missing");
                helper.assertValueEqual(edit(fixture.owner, line, TOGGLE_LINE, -1, -1).diagnostic(), "ok",
                        "the DAG run command can cancel pending intent despite the missing target");
                var stopped = DagLineView.snapshot(fixture.owner, owned);
                helper.assertFalse(stopped.resumePending() || stopped.canStop(), "a manual pause is not pending resume");
                helper.assertTrue(stopped.autoResume() && !line.desiredRunning,
                        "manual stop clears the whole graph intent, not the opt-in setting");

                var afterRestart = LiveLineData.load(resumed.save(new CompoundTag(), registries), registries);
                storage.set(LiveLineData.FILE_ID, afterRestart);
                LiveLineData.get(fixture.level);
                fixture.level.setBlockAndUpdate(fixture.target, Blocks.CHEST.defaultBlockState());
                turn(fixture);
                var paused = afterRestart.find(fixture.hostId);
                helper.assertTrue(!paused.running && !paused.desiredRunning,
                        "an available device never resumes the explicitly paused graph");
                helper.assertValueEqual(container(fixture, fixture.source).countItem(Items.IRON_INGOT), 32,
                        "manual stop prevents item delivery after the target returns");
                helper.assertValueEqual(fixture.to.energy().getEnergyStored(), 0, "energy stays paused");
                helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 0, "fluid stays paused");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
                LiveLineData.get(fixture.level);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blastFurnaceUsesItsRecipeAndBothChestHalvesCannotBeBoundAsDifferentNodes(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.owned.active();
            var otherHalf = fixture.target.south();
            var machine = fixture.anchor.above(2);
            fixture.level.setBlockAndUpdate(machine, Blocks.BLAST_FURNACE.defaultBlockState());
            fixture.level.setBlockAndUpdate(fixture.target, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                    .setValue(ChestBlock.TYPE, ChestType.LEFT));
            fixture.level.setBlockAndUpdate(otherHalf, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                    .setValue(ChestBlock.TYPE, ChestType.RIGHT));
            try {
                var source = container(fixture, fixture.source);
                source.setItem(0, new ItemStack(Items.SAND, 8));
                source.setItem(1, new ItemStack(Items.RAW_IRON, 16));
                var furnace = (AbstractFurnaceBlockEntity) fixture.level.getBlockEntity(machine);
                furnace.setItem(1, new ItemStack(Items.COAL, 5));
                furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 8));
                helper.assertValueEqual(add(fixture.owner, line, fixture.source, Direction.NORTH), "ok", "input bound");
                helper.assertValueEqual(add(fixture.owner, line, machine, Direction.UP), "ok", "furnace bound");
                helper.assertValueEqual(add(fixture.owner, line, machine, Direction.DOWN), "ok", "result port bound");
                helper.assertValueEqual(add(fixture.owner, line, fixture.target, Direction.NORTH), "ok", "first chest half bound");
                helper.assertValueEqual(add(fixture.owner, line, otherHalf, Direction.NORTH), "denied", "second half aliases the first");
                helper.assertValueEqual(FactoryControllerGameTests.connect(fixture.owner, line, 0, 1, MediaType.ITEM, Direction.NORTH, Direction.UP)
                        .diagnostic(), "ok", "explicit feed");
                helper.assertValueEqual(FactoryControllerGameTests.connect(fixture.owner, line, 1, 2, MediaType.ITEM, Direction.DOWN, Direction.NORTH)
                        .diagnostic(), "ok", "explicit result");
                helper.assertTrue(startItems(fixture.owner, fixture.data, line), "valid face-bound graph starts");
                turn(fixture);
                helper.assertTrue(furnace.getItem(0).is(Items.RAW_IRON), "only the blasting recipe is fed");
                helper.assertValueEqual(furnace.getItem(0).getCount(), 16, "all seeded raw iron reached the recipe slot");
                helper.assertTrue(source.getItem(1).isEmpty(), "feed is conserved");
                helper.assertValueEqual(source.getItem(0).getCount(), 8, "sand is not extracted");
                helper.assertValueEqual(furnace.getItem(1).getCount(), 5, "fuel was not extracted");
                helper.assertValueEqual(container(fixture, fixture.target).countItem(Items.IRON_INGOT)
                        + container(fixture, otherHalf).countItem(Items.IRON_INGOT), 8, "output uses the bound joint inventory");
                helper.assertTrue(furnace.getItem(2).isEmpty(), "all result stock is accounted for");
                helper.succeed();
            } finally {
                fixture.level.removeBlock(machine, false);
                fixture.level.removeBlock(otherHalf, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void crossDimensionRespawnClosesTheSessionWithoutOrphaningInFlightItems(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.owned.active();
            fixture.bindItems(first, fixture.source, fixture.target);
            fixture.enableResume(first);
            helper.assertTrue(startItems(fixture.owner, fixture.data, first), "start the first graph");
            first.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 7);
            var second = fixture.createLine();
            fixture.bindItems(second, fixture.source, fixture.target);
            helper.assertTrue(startItems(fixture.owner, fixture.data, second), "start the second graph");

            var nether = fixture.level.getServer().getLevel(Level.NETHER);
            var replacement = new Owner(nether, fixture.owner.getGameProfile());
            NeoForge.EVENT_BUS.post(new PlayerEvent.Clone(replacement, fixture.owner, true));
            helper.assertTrue(ControllerAccess.activeGraph(fixture.owner).scope() == null
                    && ControllerAccess.activeGraph(replacement).scope() == null, "neither connection retains the old console");
            helper.assertTrue(first.running && first.desiredRunning && second.running && second.desiredRunning,
                    "the loaded controller keeps both graphs running without an actor");
            helper.assertValueEqual(first.pendingCount(), 7, "closing an actor's session does not discard the first graph's stock");
            helper.succeed();
        }
    }

    private static LiveLineData.Line bindAndStart(GameTestHelper helper, Fixture fixture, Owner player, LiveLineData.Line line) {
        helper.assertValueEqual(add(player, line, fixture.source, Direction.NORTH), "ok", "bind source");
        helper.assertValueEqual(add(player, line, fixture.target, Direction.NORTH), "ok", "bind destination");
        helper.assertValueEqual(edit(player, line, ADD_EDGE, 0, 1).diagnostic(), "ok", "link source and destination");
        helper.assertTrue(startItems(player, fixture.data, line), "start item route");
        return line;
    }

    private static BaseContainerBlockEntity container(Fixture fixture, BlockPos pos) {
        return (BaseContainerBlockEntity) fixture.level.getBlockEntity(pos);
    }

    private static void turn(Fixture fixture) {
        FactoryScheduler.runInterval(fixture.level.getServer());
    }
}
