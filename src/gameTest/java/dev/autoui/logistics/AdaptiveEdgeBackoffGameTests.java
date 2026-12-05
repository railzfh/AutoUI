package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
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
import static dev.autoui.logistics.FactoryControllerGameTests.open;
import static dev.autoui.logistics.FactoryControllerGameTests.place;
import static dev.autoui.logistics.FactoryControllerGameTests.startItems;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.NORTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class AdaptiveEdgeBackoffGameTests {
    private static final Map<BlockPos, ItemStackHandler> STORAGE = new HashMap<>();
    private static int lookups, stockProbes;

    @SubscribeEvent
    public static void registerCountedStorage(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, face) -> {
            var handler = STORAGE.get(pos);
            if (handler != null) lookups++;
            return handler;
        }, Blocks.GOLD_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void aPowerPulseOutsideTheControllerRadiusCannotWakeOrLeakThroughTheRelay(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var relay = f.anchor.above(16);
            var outside = relay.above();
            var oldRelay = f.level.getBlockState(relay);
            var oldOutside = f.level.getBlockState(outside);
            try {
                f.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
                var line = f.owned.active();
                f.bindItems(line, f.source, f.target);
                add(f, line, relay);
                edit(f, line, BIND_RELAY, 0, 2);
                f.start(line);
                warmToMax(f, line, 0);
                f.level.setBlockAndUpdate(outside, Blocks.REDSTONE_BLOCK.defaultBlockState());
                f.level.setBlockAndUpdate(outside, Blocks.AIR.defaultBlockState());
                turn(f);
                helper.assertValueEqual(line.dag.backoffMultiplier(0), 8, "hidden power changes leave the published tier unchanged");
                helper.assertValueEqual(count(f, f.target), 0, "hidden power never authorizes a transfer");
            } finally {
                f.level.setBlockAndUpdate(outside, oldOutside);
                f.level.setBlockAndUpdate(relay, oldRelay);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void sixtyFourLinesCutRealCapabilityLookupsWithoutSlowingBusyLines(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var anchors = new ArrayList<BlockPos>();
            var positions = new ArrayList<BlockPos>();
            var lines = new ArrayList<HostedLine>();
            var block = Blocks.GOLD_BLOCK.builtInRegistryHolder().key().location();
            var graph = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(47, 0, 1, List.of(), true, -1, ITEM,
                    0, 0)), List.of(new DagGraph.Port(0, ITEM, 0), new DagGraph.Port(1, ITEM, 0)));
            try {
                for (int row = 0; row < 8; row++) {
                    var actor = new Owner(f.level);
                    var anchor = f.anchor.south(2).above(row + 1);
                    var host = place(f.level, anchor, actor);
                    anchors.add(anchor);
                    helper.assertTrue(open(actor, anchor), "open each physical controller");
                    var owned = f.data.findController(host.controllerId());
                    var scope = ControllerAccess.world(f.level, host.controllerId(), anchor);
                    for (int slot = 0; slot < LiveLineData.MAX_LINES; slot++) {
                        if (slot > 0) helper.assertTrue(owned.create(), "create another line on this controller");
                        var line = owned.active();
                        helper.assertTrue(ControllerAccess.selectLine(actor, line.id), "select each hosted line before starting");
                        var from = f.anchor.offset(slot * 2 - 8, row + 2, 4);
                        var to = from.east();
                        for (var pos : List.of(from, to)) {
                            f.level.setBlockAndUpdate(pos, Blocks.GOLD_BLOCK.defaultBlockState());
                            positions.add(pos);
                        }
                        STORAGE.put(from, new ItemStackHandler(1) {
                            @Override public ItemStack extractItem(int index, int amount, boolean simulate) {
                                if (simulate) stockProbes++;
                                return super.extractItem(index, amount, simulate);
                            }
                        });
                        STORAGE.put(to, new ItemStackHandler(1));
                        line.installGraph(new DagLineState(graph, Map.of(0, new DagLineState.Device(from, block, NORTH, NORTH),
                                1, new DagLineState.Device(to, block, NORTH, NORTH))));
                        helper.assertTrue(startItems(actor, f.data, line), "two real in-range ports allow this line to start");
                        lines.add(new HostedLine(line, scope));
                    }
                }

                positions.forEach(f.level::invalidateCapabilities);
                lookups = 0;
                stockProbes = 0;
                runLoadRound(f, lines, 20);
                helper.assertValueEqual(lookups, 68, "all 64 source capabilities and four busy targets are queried initially");
                helper.assertValueEqual(stockProbes, 64, "every cold line actually probes its source inventory");
                for (int i = 2; i <= 8; i++) runLoadRound(f, lines, 20L * i);
                lookups = 0;
                stockProbes = 0;
                for (int i = 0; i < 64; i++) {
                    int before = stockProbes;
                    runLoadRound(f, lines, 20L * (i + 9));
                    helper.assertTrue(stockProbes - before <= 64, "no round exceeds the cold source-probe bound");
                }
                int baseline = 64 * 64;
                LogUtils.getLogger().info("AutoUI 64-line backoff: {} vs {} source inventory probes, {} warm capability lookups",
                        stockProbes, baseline, lookups);
                helper.assertTrue(stockProbes * 10 <= baseline * 3, "actual inventory probes fall by at least 70%");
                helper.assertValueEqual(stockProbes, 4 * 64 + 60 * 8, "busy lines probe every turn and idle lines once every eight");
                helper.assertValueEqual(lookups, 0, "warm bindings do not need new capability lookups");
                assertServerBudget(f, lines.stream().map(HostedLine::line).toList());
                helper.succeed();
            } finally {
                anchors.forEach(pos -> f.level.removeBlock(pos, false));
                for (var pos : positions) {
                    STORAGE.remove(pos);
                    f.level.removeBlock(pos, false);
                }
            }
        }
    }

    @GameTest(template = "line_test")
    public static void relayPowerAndPowerLossWakeTheGatedOrStarvedEdgeOnTheNextTurn(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var relay = f.anchor.above(2);
            var power = relay.relative(Direction.UP);
            f.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            try {
                add(f, line, relay);
                edit(f, line, BIND_RELAY, 0, 2);
                f.start(line);
                warmToMax(f, line, 0);
                helper.assertValueEqual(count(f, f.target), 0, "an idle gated edge did not move stock");
                f.level.setBlockAndUpdate(power, Blocks.REDSTONE_BLOCK.defaultBlockState());
                turn(f);
                helper.assertValueEqual(count(f, f.target), 32, "rising power reopens a resting gate on the next turn");
                helper.assertValueEqual(count(f, f.source), 0, "all initial stock reached the powered target");

                container(f, f.source).setItem(0, ItemStack.EMPTY);
                warmToMax(f, line, 0);
                f.level.removeBlock(power, false);
                container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 2));
                turn(f);
                helper.assertValueEqual(line.dag.edge(0).state, "gated", "falling power wakes the starved edge without delivering");
                helper.assertValueEqual(count(f, f.target), 32, "depowered edge never transfers the fresh stock");

                warmToMax(f, line, 0);
                f.level.setBlockAndUpdate(power, Blocks.REDSTONE_BLOCK.defaultBlockState());
                f.level.removeBlock(power, false);
                turn(f);
                helper.assertValueEqual(line.dag.backoffMultiplier(0), 1, "a power pulse between rounds is not missed");
                helper.assertValueEqual(count(f, f.target), 32, "a past pulse does not authorize a transfer while off");
                helper.assertValueEqual(count(f, f.source), 2, "the fresh stock remains available at the source");
                helper.succeed();
            } finally {
                f.level.removeBlock(power, false);
                f.level.removeBlock(relay, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void sameCanvasDeliveryWakesOnlyAfterTheCurrentBaselineRound(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var buffer = f.anchor.east();
            var relay = f.anchor.above(2);
            var power = relay.above();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            try {
                f.bindItems(line, f.source, buffer);
                add(f, line, f.target);
                add(f, line, relay);
                edit(f, line, ADD_EDGE, 1, 2);
                edit(f, line, BIND_RELAY, 0, 3);
                container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 2));
                f.start(line);
                warmToMax(f, line, 1);
                f.level.setBlockAndUpdate(power, Blocks.REDSTONE_BLOCK.defaultBlockState());
                turn(f);
                helper.assertValueEqual(List.of(count(f, buffer), count(f, f.target)), List.of(2, 0),
                        "the prior sleeping consumer does not run recursively in the triggering turn");
                turn(f);
                helper.assertValueEqual(List.of(count(f, buffer), count(f, f.target)), List.of(0, 2),
                        "writing to the shared endpoint wakes its consumer on the next turn");
                helper.succeed();
            } finally {
                for (var pos : List.of(buffer, power, relay)) f.level.removeBlock(pos, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void aRealHandoffWriteWakesTheOtherCanvasOnTheNextBaselineRound(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var buffer = f.anchor.east();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                var writer = f.owned.active();
                f.bindItems(writer, f.source, buffer);
                edit(f, writer, TOGGLE_HANDOFF, 1, -1);
                var reader = f.createLine();
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, reader, buffer, Direction.SOUTH), "ok", "other buffer face");
                add(f, reader, f.target);
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, reader, 0, 1, ITEM, Direction.SOUTH, NORTH)
                        .diagnostic(), "ok", "reader uses the same barrel through another face");
                edit(f, reader, TOGGLE_HANDOFF, 0, -1);
                f.start(reader);
                warmToMax(f, reader, 0);

                container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 2));
                f.start(writer);
                turn(f);
                helper.assertValueEqual(List.of(count(f, buffer), count(f, f.target)), List.of(2, 0),
                        "the awake writer does not force the sleeping reader to use a second turn");
                turn(f);
                helper.assertValueEqual(List.of(count(f, buffer), count(f, f.target)), List.of(0, 2),
                        "the real buffer receipt wakes the reader on its next normal turn");
                // A contended consumer can be quiet before it reaches the 2x adaptive tier.
                reader.dag.resetBackoff();
                reader.dag.quietSchedule.add(0);
                container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 1));
                var scope = ControllerAccess.world(f.level, f.hostId, f.anchor);
                DagDispatch.run(scope, f.data, writer, 10_000);
                helper.assertValueEqual(count(f, buffer), 1, "writer committed into the shared barrel");
                helper.assertTrue(reader.dag.backoff.begin(10_020).get(0), "a quiet 1x consumer receives the next-round wake");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void pausingRestartingAndEditingClearAnExistingBackoff(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            container(f, f.source).clearContent();
            f.start(line);
            warmToMax(f, line, 0);
            LiveLineService.stop(f.data, line);
            helper.assertValueEqual(line.dag.backoffMultiplier(0), 1, "stop cancels the current deadline");
            container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 2));
            f.start(line);
            turn(f);
            helper.assertValueEqual(count(f, f.target), 2, "restart works on the next turn");

            warmToMax(f, line, 0);
            edit(f, line, TOGGLE_EDGE, 0, -1);
            helper.assertValueEqual(line.dag.backoffMultiplier(0), 1, "installed graph cannot inherit a stale edge deadline");
            edit(f, line, TOGGLE_EDGE, 0, -1);
            container(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 2));
            f.start(line);
            turn(f);
            helper.assertValueEqual(count(f, f.target), 4, "re-enabled edge can move immediately");
            helper.succeed();
        }
    }

    private static void assertServerBudget(Fixture f, List<Line> running) {
        var server = f.level.getServer();
        for (var line : running) {
            line.dag.resetBackoff();
            line.dag.devices.values().forEach(device -> f.level.invalidateCapabilities(device.pos()));
        }
        lookups = 0;
        int peak = 0;
        for (int i = 1; i <= 8; i++) {
            int before = lookups;
            FactoryScheduler.runInterval(server);
            peak = Math.max(peak, lookups - before);
            long samples = running.stream().mapToLong(line -> line.timingSnapshot().samples()).sum();
            f.helper.assertValueEqual(samples, 8L * i, "the global scheduler admits only eight total line turns");
        }
        f.helper.assertTrue(peak <= 16, "at most two capability lookups per admitted single-edge line");
        f.helper.assertTrue(running.stream().allMatch(line -> line.timingSnapshot().sampled()), "all 64 lines reached by the rotation");
        LogUtils.getLogger().info("AutoUI 64-line global budget: peak {} capability lookups and 8 dispatched lines per round", peak);
        // Keep every port productive and exercise the actual eight-line global turn limit.
        var cost = new dev.autoui.logistics.profiling.LineProfiler();
        for (var line : running) line.dag.resetBackoff();
        for (int round = 0; round < 40; round++) {
            for (var line : running) {
                STORAGE.get(line.dag.devices.get(0).pos()).setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 16));
                STORAGE.get(line.dag.devices.get(1).pos()).setStackInSlot(0, ItemStack.EMPTY);
            }
            int before = lookups;
            int beforeProbes = stockProbes;
            long start = System.nanoTime();
            FactoryScheduler.runInterval(server);
            long elapsed = System.nanoTime() - start;
            f.helper.assertValueEqual(stockProbes - beforeProbes, 8, "eight busy lines probe exactly eight source inventories");
            int delivered = running.stream().mapToInt(line ->
                    STORAGE.get(line.dag.devices.get(1).pos()).getStackInSlot(0).getCount()).sum();
            f.helper.assertValueEqual(delivered, 8 * 16, "eight busy lines deliver their full seeded load");
            if (round >= 8) f.helper.assertValueEqual(lookups - before, 0, "warm busy lines reuse their source and receiver handles");
            else f.helper.assertTrue(lookups - before <= 16, "cold busy lines resolve at most one source and receiver each");
            if (round >= 8) cost.recordNanos(elapsed);
        }
        var measured = cost.snapshot();
        LogUtils.getLogger().info("AutoUI 64 busy lines / 32 measured rounds: avg {} us, p95 {} us, peak {} us per scheduler round",
                measured.avgMicros(), measured.p95Micros(), measured.maxMicros());
        f.helper.assertTrue(measured.p95Micros() < 50_000, "warm scheduler p95 fits one 50 ms tick: " + measured);
    }

    private record HostedLine(Line line, ControllerAccess.ProbeScope scope) {}

    private static void runLoadRound(Fixture f, List<HostedLine> lines, long tick) {
        for (int i = 0; i < lines.size(); i++) {
            var hosted = lines.get(i);
            var line = hosted.line();
            var from = STORAGE.get(line.dag.devices.get(0).pos());
            var to = STORAGE.get(line.dag.devices.get(1).pos());
            if (i < 4) {
                from.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 16));
                to.setStackInSlot(0, ItemStack.EMPTY);
            }
            DagDispatch.run(hosted.scope(), f.data, line, tick);
            if (i < 4) {
                f.helper.assertValueEqual(from.getStackInSlot(0).getCount(), 0, "busy source delivers its whole seeded stack");
                f.helper.assertValueEqual(to.getStackInSlot(0).getCount(), 16, "busy destination receives every turn");
            }
        }
    }

    private static void add(Fixture f, Line line, BlockPos pos) {
        f.helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, pos, NORTH), "ok", "bind node");
    }

    private static void edit(Fixture f, Line line, DagNetwork.Op op, int a, int b) {
        f.helper.assertValueEqual(FactoryControllerGameTests.edit(f.owner, line, op, a, b).diagnostic(), "ok", op.name());
    }

    private static void warmToMax(Fixture f, Line line, int edge) {
        for (int i = 0; i < 40 && line.dag.backoffMultiplier(edge) != 8; i++) turn(f);
        f.helper.assertValueEqual(line.dag.backoffMultiplier(edge), 8, "precondition: the edge really reached its longest sleep");
    }

    private static void turn(Fixture f) { FactoryScheduler.runInterval(f.level.getServer()); }

    private static BaseContainerBlockEntity container(Fixture f, BlockPos pos) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(pos);
    }

    private static int count(Fixture f, BlockPos pos) { return container(f, pos).countItem(Items.IRON_INGOT); }
}
