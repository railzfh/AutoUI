package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.LockCode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.dag.MediaType.ITEM;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagExecutionGraphGameTests {
    private record TestPorts(ItemStackHandler north, ItemStackHandler south) {}
    private static final Map<BlockPos, TestPorts> PORTS = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            return ports == null ? null : side == Direction.NORTH || side == null ? ports.north()
                    : side == Direction.SOUTH ? ports.south() : null;
        }, Blocks.DIAMOND_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void twoRealChestsNeverBounceReturnedStockThroughAnotherFaceInOneTurn(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            f.container(f.base.source).clearContent();
            f.container(f.base.target).setItem(0, new ItemStack(Items.IRON_INGOT, 4));
            f.add(f.base.source, Direction.NORTH);
            f.add(f.base.source, Direction.SOUTH);
            f.add(f.base.target, Direction.NORTH);
            f.connect(0, 1, Direction.NORTH, Direction.NORTH);
            var feedback = new Request(f.line.id, ADD_EDGE, 1, 0, ITEM, 0, 1, EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.base.owner, feedback).diagnostic(), "ok", "close explicit loop");
            f.edit(TOGGLE_LINE, 0, 0);
            var scope = ControllerAccess.world(f.base.level, f.base.hostId, f.base.anchor);
            long tick = f.base.level.getGameTime();
            DagDispatch.run(scope, f.base.data, f.line, tick);
            helper.assertValueEqual(f.count(f.base.source, Items.IRON_INGOT), 4, "returned stock stays in the buffer");
            helper.assertValueEqual(f.count(f.base.target, Items.IRON_INGOT), 0, "nothing bounced back this turn");
            DagDispatch.run(scope, f.base.data, f.line, tick + f.line.profile.intervalTicks());
            helper.assertValueEqual(f.count(f.base.target, Items.IRON_INGOT), 4, "buffer is consumable next turn");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void thresholdWaitIsVisibleWithEscrowStillRecoverable(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var box = new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? super.insertItem(slot, stack, true) : stack;
                }
            };
            var target = f.port(f.base.anchor.above(2), box);
            f.add(f.base.source, Direction.NORTH);
            f.add(target, Direction.NORTH);
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 4);
            var request = new Request(f.line.id, ADD_EDGE, 0, 1, ITEM, 0, 0, EdgeRole.NORMAL, 0, rule);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.base.owner, request).diagnostic(), "ok", "add limited edge");
            f.edit(TOGGLE_LINE, 0, 0);
            f.turn();
            helper.assertValueEqual(f.line.pendingCount(), 4, "failed commit retains the exact offer");
            box.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 4));
            f.turn();
            helper.assertValueEqual(f.view().edges().getFirst().state(), "threshold_met", "snapshot reports why delivery waits");
            helper.assertValueEqual(f.line.pendingCount(), 4, "waiting does not discard held items");
            f.edit(TOGGLE_LINE, 0, 0);
            helper.assertValueEqual(f.view().edges().getFirst().state(), "held", "paused escrow remains visible for recovery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void catalystTopUpKeepsSixteenAndNeverSpillsIntoFallback(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var fallback = f.put(f.base.anchor.above(2), Blocks.BARREL);
            f.container(f.base.target).setItem(0, new ItemStack(Items.IRON_INGOT, 15));
            f.add(f.base.source, Direction.NORTH);
            f.add(f.base.target, Direction.NORTH);
            f.add(fallback, Direction.NORTH);
            f.connect(0, 2, Direction.NORTH, Direction.NORTH);
            var rule = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 16);
            var request = new Request(f.line.id, ADD_EDGE, 0, 1, ITEM, 0, 0, EdgeRole.NORMAL, 0, rule);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.base.owner, request).diagnostic(), "ok", "add catalyst rule");
            f.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            f.edit(SET_HELD, 1, 0);
            f.edit(TOGGLE_LINE, 0, 0);
            f.turn();
            f.turn();
            helper.assertValueEqual(f.count(f.base.target, Items.IRON_INGOT), 16, "top-up delivers exactly one");
            helper.assertValueEqual(f.count(f.base.source, Items.IRON_INGOT), 31, "idle branch retains its stock");
            helper.assertValueEqual(f.count(fallback, Items.IRON_INGOT), 0, "a threshold never weakens the filter");
            helper.assertValueEqual(f.view().edges().get(1).state(), "threshold_met", "full catalyst quota is idle");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void topologicalDispatchUsesRealFurnacePortsAndOneProfileSample(GameTestHelper helper) {
        try (var budgets = GameTestBudgets.limit(helper, ITEM, 8); var fixture = new Fixture(helper)) {
            var furnacePos = fixture.put(fixture.base.anchor.above(2), Blocks.FURNACE);
            var last = fixture.put(fixture.base.anchor.above(4), Blocks.BARREL);
            var furnace = (AbstractFurnaceBlockEntity) fixture.base.level.getBlockEntity(furnacePos);
            furnace.setItem(1, new ItemStack(Items.COAL, 11));
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 5));
            fixture.container(fixture.base.source).setItem(0, new ItemStack(Items.RAW_IRON, 32));

            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(furnacePos, Direction.UP);
            fixture.add(furnacePos, Direction.DOWN);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(last, Direction.NORTH);
            fixture.edit(ADD_EDGE, 2, 3); // Edge IDs are deliberately not in topological order.
            fixture.connect(1, 2, Direction.DOWN, Direction.NORTH);
            fixture.connect(0, 1, Direction.NORTH, Direction.UP);
            helper.assertFalse(fixture.line.autoResume || fixture.line.desiredRunning, "graph edits never opt in or start");
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();

            helper.assertValueEqual(furnace.getItem(0).getCount(), 2, "only input reaches the recipe slot");
            helper.assertValueEqual(furnace.getItem(1).getCount(), 11, "fuel is not routed out");
            helper.assertValueEqual(furnace.getItem(2).getCount(), 2, "result was extracted through its own face");
            helper.assertValueEqual(fixture.container(last).getItem(0).getCount(), 3, "later edge sees actual upstream inventory");
            helper.assertValueEqual(fixture.view().edges().stream().mapToInt(EdgeView::moved).sum(), 8, "shared item budget");
            helper.assertValueEqual(fixture.line.timingSnapshot().samples(), 1L, "one graph turn is one sampled dispatch");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void exactRouteNeverSpillsToFallbackWhenFullOrDisabled(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var fallback = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            var exact = fixture.container(fixture.base.target);
            for (int slot = 0; slot < exact.getContainerSize(); slot++) exact.setItem(slot, new ItemStack(Items.STONE, 64));
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 7));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(fallback, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 1, 0);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 7, "fallback receives only unmatched stock");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.GOLD_INGOT), 0, "all unmatched stock is accounted for");
            for (int turn = 0; turn < 16 && !"blocked".equals(fixture.line.dag.edge(1).state); turn++) fixture.turn();
            helper.assertValueEqual(fixture.view().edges().get(1).state(), "blocked", "the complete scan proves backpressure");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "iron stays at the source");

            fixture.edit(TOGGLE_EDGE, 1, 0);
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning, "accepted edits clear run intent");
            exact.clearContent();
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.count(fallback, Items.IRON_INGOT), 0, "disabled exact route still wins the match");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 0, "disabled port is untouched");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void twoRelaysGateTheirOwnEdgesAndMissingRelayFailsClosed(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            helper.assertFalse(new ItemStack(StockRelay.BLOCK.get()).isEmpty(), "stock relay keeps its registered block item");
            var fallback = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            var relay = fixture.put(fixture.base.anchor.above(4), StockRelay.BLOCK.get());
            var power = fixture.put(relay.above(), Blocks.AIR);
            var otherRelay = fixture.put(fixture.base.anchor.above(7), StockRelay.BLOCK.get());
            var otherPower = fixture.put(otherRelay.above(), Blocks.REDSTONE_BLOCK);
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 24));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(fallback, Direction.NORTH);
            fixture.add(relay, Direction.NORTH);
            fixture.add(otherRelay, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 0, 0);
            fixture.edit(BIND_RELAY, 0, 3);
            fixture.edit(BIND_RELAY, 1, 4);
            fixture.edit(TOGGLE_LINE, 0, 0);

            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 0, "unpowered edge is held");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 24, "powered sibling still moves");
            helper.assertValueEqual(fixture.line.timingSnapshot().samples(), 1L, "gating still costs one timed line turn");
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 24));
            fixture.base.level.setBlockAndUpdate(power, Blocks.REDSTONE_BLOCK.defaultBlockState());
            fixture.base.level.removeBlock(otherPower, false);
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 32, "power opens only the bound edge");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 24, "the other relay is now unpowered despite fresh stock");
            helper.assertValueEqual(fixture.line.timingSnapshot().samples(), 2L, "one more timed turn after switching relays");
            fixture.container(fixture.base.source).setItem(0, new ItemStack(Items.IRON_INGOT, 32));
            fixture.base.level.removeBlock(relay, false);
            fixture.base.level.setBlockAndUpdate(otherPower, Blocks.REDSTONE_BLOCK.defaultBlockState());
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 32, "missing relay fails closed");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "missing relay leaves the new batch untouched");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 48, "sibling keeps transferring");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.GOLD_INGOT), 0, "both gold batches are accounted for");
            helper.assertValueEqual(fixture.line.timingSnapshot().samples(), 3L, "missing relay still costs one timed line turn");
            helper.assertTrue(fixture.view().running(), "a missing relay does not stop the whole line");
            helper.assertValueEqual(fixture.reload().find(fixture.base.hostId).dag.graph, fixture.line.dag.graph,
                    "v4 retains both relay bindings and the edge filter");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void rejectedCycleDepthAndStaleWritesLeaveRunningGraphUnchanged(GameTestHelper helper) {
        try (var limit = GameTestBudgets.depth(helper, 8); var fixture = new Fixture(helper)) {
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            for (int i = 0; i < 7; i++) fixture.add(fixture.put(fixture.base.anchor.above(i + 2), Blocks.BARREL), Direction.NORTH);
            for (int i = 0; i < 7; i++) fixture.edit(ADD_EDGE, i, i + 1);
            var initial = fixture.edit(TOGGLE_LINE, 0, 0);
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 7, 0).diagnostic(), "cycle", "cycle rejected atomically");
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 7, 8).diagnostic(), "limit", "ninth level rejected");
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 0, 1).diagnostic(), "invalid", "duplicate link rejected");
            helper.assertValueEqual(GraphGameTestEdits.apply(fixture.base.owner, new Request("line-999", REMOVE_NODE, 0, 0))
                    .diagnostic(), "stale", "write must address the selected line");
            helper.assertValueEqual(fixture.view().edges(), initial.edges(), "refused edits did not publish");
            helper.assertTrue(fixture.line.running && fixture.line.desiredRunning, "refused edits did not pause");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void deviceAdmissionChecksOwnershipRangeLocksChunksAndFaces(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var guest = new FactoryControllerGameTests.Owner(fixture.base.level);
            helper.assertFalse(FactoryControllerGameTests.open(guest, fixture.base.anchor), "guest cannot open the owner's host");
            helper.assertValueEqual(GraphGameTestEdits.apply(guest, new Request(fixture.line.id, READ, 0, 0)).diagnostic(),
                    "denied", "another owner's line ID cannot authorize reads");
            var outside = fixture.put(fixture.base.anchor.above(17), Blocks.BARREL);
            var boundary = fixture.put(fixture.base.anchor.above(16), Blocks.BARREL);
            fixture.aim(outside, Direction.NORTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "denied", "17 is outside the controller radius");
            var locked = fixture.container(fixture.base.target);
            locked.lockKey = new LockCode("DAG Test Key");
            fixture.aim(fixture.base.target, Direction.NORTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "denied", "cannot bind a locked container");
            var sided = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1));
            fixture.aim(sided, Direction.SOUTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "unavailable", "unsided handler cannot override disabled face");
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(boundary, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.container(boundary).lockKey = new LockCode("DAG Test Key");
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "lock is rechecked on dispatch");
            fixture.container(boundary).lockKey = LockCode.NO_LOCK;
            fixture.turn();
            helper.assertValueEqual(fixture.count(boundary, Items.IRON_INGOT), 32, "exactly 16 blocks is authorized");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 0, "the unlocked delivery conserved stock");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void deviceAdmissionDoesNotLoadAnUnloadedChunkInsideTheControllerCube(GameTestHelper helper) {
        var level = helper.getLevel();
        var anchor = new BlockPos(24_000_007, 100, 24_000_007);
        var unloaded = anchor.east(9);
        level.getChunk(anchor);
        var owner = new FactoryControllerGameTests.Owner(level);
        var host = FactoryControllerGameTests.place(level, anchor, owner);
        try {
            helper.assertTrue(FactoryControllerGameTests.open(owner, anchor), "open a real controller near the chunk boundary");
            helper.assertFalse(level.hasChunkAt(unloaded), "next chunk starts unloaded");
            var line = LiveLineData.get(level).findController(host.controllerId()).active();
            helper.assertValueEqual(FactoryControllerGameTests.add(owner, line, unloaded, Direction.NORTH), "unavailable",
                    "unloaded in-range binding rejected");
            helper.assertFalse(level.hasChunkAt(unloaded), "edit did not generate a chunk");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void anOperatorNeedsAControllerAndUsesItsRange(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var operator = new FactoryControllerGameTests.Owner(fixture.base.level);
            operator.permission = 2;
            helper.assertTrue(ControllerAccess.writableGraph(operator).scope() == null, "OP alone cannot write any factory");
            var origin = fixture.base.anchor.south(2);
            var host = FactoryControllerGameTests.place(fixture.base.level, origin, operator);
            try {
                helper.assertTrue(FactoryControllerGameTests.open(operator, origin), "OP can open their physical controller");
                var line = fixture.base.data.findController(host.controllerId()).active();
                var boundary = fixture.put(origin.above(16), Blocks.BARREL);
                var outside = fixture.put(origin.above(17), Blocks.BARREL);
                helper.assertValueEqual(FactoryControllerGameTests.add(operator, line, outside, Direction.NORTH), "denied",
                        "17 blocks is outside the real controller's range even for an operator");
                helper.assertValueEqual(FactoryControllerGameTests.add(operator, line, boundary, Direction.NORTH), "ok",
                        "16 blocks is included");
                helper.succeed();
            } finally {
                fixture.base.level.removeBlock(origin, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void bufferedItemsSurviveReloadAndRecoverWithoutDuplication(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var target = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? super.insertItem(slot, stack, true) : stack;
                }
            });
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.line.pendingCount(), 32, "commit remainder is buffered");
            helper.assertValueEqual(fixture.apply(REMOVE_EDGE, 0, 0).diagnostic(), "held", "cannot orphan buffered stock");

            var reloaded = fixture.reload();
            var line = reloaded.find(fixture.base.hostId);
            helper.assertFalse(line.running || line.desiredRunning, "non-resuming saved graph is paused");
            helper.assertValueEqual(line.pendingCount(), 32, "buffer survives saved-data reload");
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            LiveLineData.get(fixture.base.level);
            try {
                helper.assertTrue(LiveLineService.recover(fixture.base.owner, reloaded, line), "paused owner can recover");
                helper.assertFalse(LiveLineService.recover(fixture.base.owner, reloaded, line), "recovery is single-use");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
                LiveLineData.get(fixture.base.level);
            }
            var box = new AABB(fixture.base.anchor).inflate(2);
            var drops = fixture.base.level.getEntitiesOfClass(ItemEntity.class, box);
            helper.assertValueEqual(drops.stream().filter(drop -> drop.getItem().is(Items.IRON_INGOT))
                    .mapToInt(drop -> drop.getItem().getCount()).sum(), 32, "all held items recovered once");
            drops.forEach(ItemEntity::discard);
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 0, "source paid only for held items");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void unaccountedCommitQuarantinesOnlyItsEdgeAndPersistsAcrossResume(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var dishonest = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? ItemStack.EMPTY : new ItemStack(Items.STONE, stack.getCount());
                }
            });
            fixture.base.seedItems(128);
            var source = fixture.container(fixture.base.source);
            for (int slot = 2; slot < 7; slot++) source.setItem(slot, new ItemStack(Items.GOLD_INGOT, 64));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(dishonest, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 0, 0);
            fixture.base.enableResume(fixture.line);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.view().edges().getFirst().state(), "lost", "ambiguous commit quarantines the damaged edge");
            helper.assertValueEqual(fixture.line.pendingCount(), 0, "impossible remainder does not mint recovery items");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 64, "the fault stopped after one legal stack");
            helper.assertValueEqual(fixture.line.dag.edge(0).lost, 64, "only the uncertain packet was charged");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 192, "sibling receives the rest of the item budget");
            helper.assertValueEqual(source.countItem(Items.GOLD_INGOT), 128, "healthy delivery conserves the sibling's stock");

            var reloaded = fixture.reload();
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            LiveLineData.get(fixture.base.level);
            try {
                FactoryScheduler.runInterval(fixture.base.level.getServer(), List.of());
                helper.assertValueEqual(fixture.view().edges().getFirst().state(), "lost", "fault survives world-owned auto-resume");
                helper.assertValueEqual(reloaded.find(fixture.base.hostId).dag.edge(0).lost, 64, "saved loss is not charged twice");
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 64, "damaged edge never retries");
                helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 320, "healthy sibling resumes and delivers the rest");
                helper.assertValueEqual(source.countItem(Items.GOLD_INGOT), 0, "all healthy stock remains accounted for");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
                LiveLineData.get(fixture.base.level);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void failedProbeAfterAPartialMoveStillChargesThatMoveToTheLine(GameTestHelper helper) {
        try (var budgets = GameTestBudgets.limit(helper, ITEM, 8); var fixture = new Fixture(helper)) {
            var faulty = new ItemStackHandler(2) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (slot == 1) throw new IllegalStateException("unavailable source slot");
                    return super.extractItem(slot, amount, simulate);
                }
            };
            faulty.setStackInSlot(0, new ItemStack(Items.GOLD_INGOT));
            var source = fixture.port(fixture.base.anchor.above(2), faulty);
            var target = fixture.put(fixture.base.anchor.above(4), Blocks.BARREL);
            fixture.add(source, Direction.NORTH);
            fixture.add(target, Direction.NORTH);
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 2, 3);
            fixture.edit(TOGGLE_LINE, 0, 0);

            fixture.turn();
            var edges = fixture.view().edges();
            helper.assertValueEqual(edges.getFirst().state(), "unavailable", "later probe failure is isolated to this edge");
            helper.assertValueEqual(edges.getFirst().moved(), 1, "prior delivery is still reported");
            helper.assertValueEqual(fixture.count(target, Items.GOLD_INGOT), 1, "prior delivery is conserved");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 7, "sibling gets only the unused budget");
            helper.assertValueEqual(edges.stream().mapToInt(EdgeView::moved).sum(), 8, "line still spends exactly one item budget");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void reaimingDeviceKeepsItsIdAndOriginalInputFace(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var input = new ItemStackHandler(1);
            var output = new ItemStackHandler(1);
            output.setStackInSlot(0, new ItemStack(Items.GOLD_INGOT, 9));
            var device = fixture.port(fixture.base.anchor.above(2), input, output);
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(device, Direction.NORTH);
            fixture.add(device, Direction.SOUTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            var nodes = fixture.view().nodes();
            helper.assertValueEqual(nodes.size(), 3, "re-aim updates instead of duplicating the device");
            var binding = nodes.stream().filter(node -> node.id() == 1).findFirst().orElseThrow();
            helper.assertValueEqual(binding.input(), Direction.NORTH, "original default input is preserved");
            helper.assertValueEqual(binding.output(), Direction.SOUTH, "new item port updates the default output");
            helper.assertValueEqual(binding.ports().size(), 2, "both explicit faces remain bound");
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.connect(1, 2, Direction.SOUTH, Direction.NORTH);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertTrue(input.getStackInSlot(0).is(Items.IRON_INGOT), "inbound edge actually uses the north port");
            helper.assertValueEqual(input.getStackInSlot(0).getCount(), 32, "input counted once");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 0, "all input stock is accounted for");
            helper.assertTrue(output.getStackInSlot(0).isEmpty(), "outbound edge actually uses the south port");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 9, "output reaches destination");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void requestThrottleDoesNotSpendAnotherEditOrInterfereWithReads(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var player = fixture.base.owner;
            var read = new Request(fixture.line.id, READ, 0, 0);
            var add = new Request(fixture.line.id, ADD_NODE, 0, 0);
            fixture.aim(fixture.base.source, Direction.NORTH);
            fixture.edit(ADD_NODE, 0, 0);
            helper.assertValueEqual(DagNetwork.handleRead(player, read).diagnostic(), "ok", "first read admitted");
            helper.assertValueEqual(DagNetwork.handleRead(player, add).diagnostic(), "invalid", "read channel cannot bypass versioned editing");
            var accepted = new CanvasPosition(100, 100);
            var host = GraphGameTestEdits.token(player);
            var admitted = new CanvasEditNetwork.Request(host, java.util.UUID.randomUUID(), fixture.line.id, fixture.line.graphRevision,
                    new CanvasEditNetwork.Move(0, accepted));
            helper.assertValueEqual(CanvasEditService.handle(player, admitted).view().diagnostic(), "ok", "first edit independently admitted");
            var repeated = new CanvasEditNetwork.Request(host, java.util.UUID.randomUUID(), fixture.line.id, fixture.line.graphRevision,
                    new CanvasEditNetwork.Move(0, new CanvasPosition(200, 200)));
            helper.assertValueEqual(CanvasEditService.handle(player, repeated).view().diagnostic(), "throttled", "same-tick second edit refused");
            helper.assertValueEqual(DagNetwork.handleRead(player, read).diagnostic(), "throttled", "same-tick second read refused");
            helper.assertValueEqual(fixture.view().nodes().size(), 1, "rate-limited request did not add a device");
            helper.assertValueEqual(fixture.line.dag.graph.position(0), accepted, "only the first edit changed the graph");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void corruptV12GraphStaysNonNullAndQuarantinesRecoverableTransit(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.base.configure();
            fixture.base.enableResume(fixture.line);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.container(fixture.base.source).getItem(0).shrink(3);
            fixture.line.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 3);
            var registries = fixture.base.level.registryAccess();
            var saved = fixture.base.data.save(new CompoundTag(), registries);
            lineTag(saved, fixture).putString("dag", "malformed explicit graph");
            var data = LiveLineData.load(saved, registries);
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, data);
            LiveLineData.get(fixture.base.level);
            try {
                fixture.turn();
                var owner = data.findController(fixture.base.hostId);
                var snap = DagLineView.snapshot(fixture.base.owner, owner);
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 29, "a corrupt graph cannot transfer");
                helper.assertTrue(owner.active().dag.graph.edges().isEmpty(), "broken bindings use a non-null empty graph");
                helper.assertValueEqual(snap.blockingReason(), BlockingReason.INVALID_GRAPH, "snapshot identifies the quarantined graph");
                helper.assertValueEqual(snap.pending(), 3, "parseable stock is still recoverable");
                helper.assertValueEqual(fixture.apply(TOGGLE_LINE, 0, 0).diagnostic(), "invalid", "corrupt graph cannot start");
                helper.assertValueEqual(lineTag(data.save(new CompoundTag(), registries), fixture).getString("dag"),
                        "malformed explicit graph", "preserve marker and invalid data on subsequent saves");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
                LiveLineData.get(fixture.base.level);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void manualConnectionsRejectALockedTargetWithoutChangingOtherWires(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var middle = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(middle, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.connect(0, 1, Direction.NORTH, Direction.NORTH);
            var original = fixture.line.dag;
            var target = fixture.container(fixture.base.target);
            target.lockKey = new LockCode("Unavailable last port");
            helper.assertValueEqual(FactoryControllerGameTests.connect(fixture.base.owner, fixture.line, 1, 2, ITEM,
                    Direction.NORTH, Direction.NORTH).diagnostic(), "denied", "last destination must be authorized");
            helper.assertTrue(fixture.line.dag == original, "the selected port rejection did not affect the first connection");
            target.lockKey = LockCode.NO_LOCK;
            fixture.connect(1, 2, Direction.NORTH, Direction.NORTH);
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning, "manual draft stays paused");
            helper.assertValueEqual(fixture.reload().find(fixture.base.hostId).dag.graph, fixture.line.dag.graph,
                    "both explicit routes survive save and reload");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void reusingASparseEdgeIdDoesNotReuseItsObservation(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var middle = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(middle, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.connect(0, 1, Direction.NORTH, Direction.NORTH);
            fixture.connect(1, 2, Direction.NORTH, Direction.NORTH);
            var original = fixture.line.dag;
            var peer = original.graph.edges().getLast();
            var high = new DagGraph.Edge(47, peer.from(), peer.to(), List.of(), true, DagGraph.NO_RELAY, ITEM,
                    peer.fromFace(), peer.toFace(), EdgeRole.NORMAL, 3, ThresholdRule.NONE);
            var sparse = new DagGraph(List.of(2, 0, 1), List.of(original.graph.edges().getFirst(), high), original.graph.ports());
            fixture.line.installGraph(new DagLineState(sparse, original.devices));
            fixture.line.dag.edge(0).fault = "rejected";
            fixture.line.dag.edge(47).fault = "rejected";

            fixture.edit(REMOVE_EDGE, 0, 0);
            fixture.connect(0, 2, Direction.NORTH, Direction.NORTH);

            var edges = fixture.line.dag.graph.orderedEdges();
            helper.assertValueEqual(edges.stream().map(DagGraph.Edge::id).toList(), List.of(47, 0),
                    "the surviving high-priority edge comes before the reused ID");
            helper.assertValueEqual(edges.getLast().to(), 2, "the reused ID names only the new route");
            helper.assertTrue(fixture.line.dag.transit.get(0) == null, "new route has no old fault or scan state");
            helper.assertValueEqual(fixture.line.dag.edge(47).fault, "rejected", "the surviving route keeps its own fault");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void validatedReplacementClearsTicksAndStopsAllChannelsWithoutDiscardingHeldItems(GameTestHelper helper) {
        try (var fixture = Fixture.productionLoad(helper)) {
            fixture.base.configure();
            fixture.base.enableResume(fixture.line);
            fixture.base.start(fixture.line);
            fixture.turn();
            var transit = fixture.line.dag.edge(0);
            transit.pending = new ItemStack(Items.GOLD_INGOT, 1);
            try {
                LiveLineService.replaceGraph(fixture.base.data, fixture.line, DagLineState.empty());
                helper.fail("replacement accepted with held items");
            } catch (IllegalArgumentException expected) {
                helper.assertTrue(fixture.line.running && fixture.line.pendingCount() == 1, "refused replacement is atomic");
            }
            transit.pending = ItemStack.EMPTY;
            fixture.base.data.setDirty(false);
            LiveLineService.replaceGraph(fixture.base.data, fixture.line, DagLineState.empty());
            var snap = DagLineView.snapshot(fixture.base.owner, fixture.base.owned);
            helper.assertFalse(snap.running() || fixture.line.desiredRunning, "replacement clears runtime and saved intent");
            helper.assertValueEqual(snap.blockingReason(), BlockingReason.EMPTY_GRAPH, "empty graph is visible and not runnable");
            helper.assertValueEqual(snap.rates(), RateSnapshot.EMPTY, "replacement clears item stats");
            helper.assertValueEqual(snap.timing().samples(), 0L, "replacement releases the profiler");
            helper.assertTrue(fixture.base.data.isDirty(), "replacement is persisted");
            fixture.turn();
            fixture.base.assertDelivery(64, 32_768);
            helper.assertValueEqual(fixture.base.to.fluid().getFluidAmount(), 8000, "replacement did not transfer the remaining fluid");
            helper.assertValueEqual(fixture.base.from.fluid().getFluidAmount(), 2000, "fluid conservation after replacement");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void manualStartSnapshotAndSchedulerAgreeAboutWorldBlockedEdges(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.base.bindItems(fixture.line, fixture.base.source, fixture.base.target);
            var target = fixture.container(fixture.base.target);
            target.lockKey = new LockCode("Start must check the target");
            var blocked = DagLineView.snapshot(fixture.base.owner, fixture.base.owned);
            helper.assertFalse(blocked.runnable() || blocked.running(), "world lock blocks a paused graph");
            helper.assertValueEqual(blocked.blockingReason(), BlockingReason.INACCESSIBLE, "the reason is structured");
            helper.assertValueEqual(blocked.blockedNode(), 1, "the target node is located");
            helper.assertValueEqual(blocked.blockedEdge(), 0, "the edge is located");
            helper.assertValueEqual(fixture.apply(TOGGLE_LINE, 0, 0).diagnostic(), "denied", "manual start applies the same readiness");
            target.lockKey = LockCode.NO_LOCK;
            fixture.base.enableResume(fixture.line);
            fixture.edit(TOGGLE_LINE, 0, 0);

            var data = fixture.reload();
            var owner = data.findController(fixture.base.hostId);
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, data);
            LiveLineData.get(fixture.base.level);
            try {
                target.lockKey = new LockCode("Temporarily unavailable after reload");
                fixture.turn();
                helper.assertFalse(owner.active().running, "scheduler cannot start while the target is inaccessible");
                helper.assertTrue(owner.active().desiredRunning, "a transient block preserves intent");
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "blocked resume spent no items");
                target.lockKey = LockCode.NO_LOCK;
                fixture.turn();
                var ready = DagLineView.snapshot(fixture.base.owner, owner);
                helper.assertTrue(ready.runnable() && ready.running(), "scheduler resumed when the same check succeeded");
                helper.assertValueEqual(ready.blockedNode(), -1, "no residual blocked node");
                helper.assertValueEqual(ready.blockedEdge(), -1, "no residual blocked edge");
                helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 32, "healthy resume delivered the seeded stock");
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 0, "resuming conserved the delivery");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
                LiveLineData.get(fixture.base.level);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void unifiedGraphKeepsSeparateConservativeEnergyAndFluidBudgets(GameTestHelper helper) {
        try (var fixture = Fixture.productionLoad(helper)) {
            fixture.base.configure();
            helper.assertValueEqual(fixture.view().nodes().size(), 2, "a chest is one node across all three media");
            helper.assertTrue(fixture.view().nodes().stream().allMatch(node -> node.ports().size() == 3),
                    "three media on each chest's north face remain separate ports");
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            fixture.base.assertDelivery(64, 32_768);
            helper.assertValueEqual(fixture.base.to.fluid().getFluidAmount(), 8000, "fluid uses its own full allowance");
            helper.assertValueEqual(fixture.base.from.fluid().getFluidAmount(), 2000, "fluid source lost only delivered amount");
            helper.assertValueEqual(fixture.line.timingSnapshot().samples(), 1L, "the mixed graph has one sampled turn");
            helper.succeed();
        }
    }

    private static CompoundTag lineTag(CompoundTag saved, Fixture fixture) {
        for (var raw : saved.getList("controllers", Tag.TAG_COMPOUND)) {
            var owner = (CompoundTag) raw;
            if (owner.getUUID("controller_id").equals(fixture.base.hostId)) {
                return owner.getList("lines", Tag.TAG_COMPOUND).getCompound(0);
            }
        }
        throw new IllegalStateException("fixture host not saved");
    }

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        final List<BlockPos> extra = new ArrayList<>();

        Fixture(GameTestHelper helper) {
            this(new FactoryControllerGameTests.Fixture(helper));
        }

        private Fixture(FactoryControllerGameTests.Fixture base) {
            this.base = base;
            line = base.owned.active();
            base.owner.setPos(base.anchor.getX() + 0.5, base.anchor.getY() + 1, base.anchor.getZ() + 0.5);
        }

        static Fixture productionLoad(GameTestHelper helper) {
            var base = new FactoryControllerGameTests.Fixture(helper, 40_000, 10_000);
            base.seedItems(320);
            return new Fixture(base);
        }

        BlockPos put(BlockPos pos, Block block) {
            base.level.setBlockAndUpdate(pos, block.defaultBlockState());
            extra.add(pos);
            return pos;
        }

        BlockPos port(BlockPos pos, ItemStackHandler handler) {
            return port(pos, handler, null);
        }

        BlockPos port(BlockPos pos, ItemStackHandler input, ItemStackHandler output) {
            PORTS.put(pos, new TestPorts(input, output));
            return put(pos, Blocks.DIAMOND_BLOCK);
        }

        BaseContainerBlockEntity container(BlockPos pos) { return (BaseContainerBlockEntity) base.level.getBlockEntity(pos); }
        int count(BlockPos pos, Item item) { return container(pos).countItem(item); }

        void aim(BlockPos pos, Direction face) { base.owner.aimed = new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false); }

        void add(BlockPos pos, Direction face) {
            aim(pos, face);
            edit(ADD_NODE, 0, 0);
        }

        DagLineState.Device device(BlockPos pos) {
            return new DagLineState.Device(pos, BuiltInRegistries.BLOCK.getKey(base.level.getBlockState(pos).getBlock()),
                    Direction.NORTH, Direction.SOUTH);
        }

        Reply apply(Op op, int a, int b) { return FactoryControllerGameTests.edit(base.owner, line, op, a, b); }
        Reply view() { return apply(READ, 0, 0); }

        void connect(int from, int to, Direction output, Direction input) {
            base.helper.assertValueEqual(FactoryControllerGameTests.connect(base.owner, line, from, to, ITEM, output, input)
                    .diagnostic(), "ok", "connect explicit item faces");
        }

        Reply edit(Op op, int a, int b) {
            var reply = apply(op, a, b);
            base.helper.assertValueEqual(reply.diagnostic(), "ok", op.name());
            return reply;
        }

        void turn() { FactoryScheduler.runInterval(base.level.getServer(), List.of(base.owner)); }
        LiveLineData reload() {
            var registries = base.level.registryAccess();
            return LiveLineData.load(base.data.save(new CompoundTag(), registries), registries);
        }

        @Override public void close() {
            for (var pos : extra.reversed()) {
                PORTS.remove(pos);
                base.level.removeBlock(pos, false);
            }
            base.close();
        }
    }
}
