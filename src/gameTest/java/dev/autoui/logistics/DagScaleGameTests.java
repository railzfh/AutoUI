package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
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
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.dag.MediaType.ITEM;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagScaleGameTests {
    private static final Map<BlockPos, GatedStorage> PORTS = new HashMap<>();
    static final int HELD_EDGE = Integer.MAX_VALUE;
    static final int SOURCE = 700_000_000, TARGET = 900_000_000, DECOY = 1_100_000_000;

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK,
                (level, pos, state, entity, side) -> side == Direction.NORTH ? PORTS.get(pos) : null,
                Blocks.EMERALD_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void sparse500NodeGraphDeliversOriginalEscrowAfterLowerEdgeRemovalAndReuse(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var stagedTarget = f.anchor.above(2);
            var storage = new GatedStorage();
            PORTS.put(stagedTarget, storage);
            f.level.setBlockAndUpdate(stagedTarget, Blocks.EMERALD_BLOCK.defaultBlockState());
            try {
                var stock = new ItemStack(Items.IRON_INGOT, 32);
                stock.set(DataComponents.CUSTOM_NAME, Component.literal("Original escrow"));
                var source = (ChestBlockEntity) f.level.getBlockEntity(f.source);
                var decoy = (ChestBlockEntity) f.level.getBlockEntity(f.target);
                source.setItem(0, stock.copy());
                installScaleGraph(f, stagedTarget);
                helper.assertValueEqual(line.dag.graph.nodes().size(), 500, "500 runtime node bindings");
                helper.assertValueEqual(line.dag.graph.edges().size(), 1000, "1000 compiled runtime edges");
                helper.assertValueEqual(line.dag.graph.depth(), 39, "39 topological levels");

                edit(f, TOGGLE_LINE, 0, "ok");
                turn(f);
                helper.assertTrue(ItemStack.matches(stock, line.dag.edge(HELD_EDGE).pending),
                        "real extraction holds the exact named stack after simulated insert succeeds");
                ScaleRoundTrip.verify(helper, f, HELD_EDGE, stock);
                assertStock(f, source, decoy, storage, 32);
                int formerIndex = line.dag.ordered.indexOf(line.dag.graph.edgeById(HELD_EDGE));
                helper.assertTrue(formerIndex > 64, "the live edge is beyond the first schedule word");

                var before = line.dag;
                var revision = line.graphRevision;
                edit(f, REMOVE_EDGE, HELD_EDGE, "held");
                edit(f, REMOVE_NODE, TARGET, "held");
                helper.assertTrue(line.dag == before && line.running, "refusal leaves the running graph unchanged");
                helper.assertValueEqual(line.graphRevision, revision, "refusal keeps the graph revision");
                edit(f, REMOVE_EDGE, 0, "ok");
                helper.assertValueEqual(line.dag.ordered.indexOf(line.dag.graph.edgeById(HELD_EDGE)), formerIndex - 1,
                        "the held edge actually shifts compact schedule index");
                helper.assertTrue(ItemStack.matches(stock, line.dag.edge(HELD_EDGE).pending),
                        "lower-ID removal keeps the held variant and amount on its route");

                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, line, TARGET, DECOY, ITEM,
                        Direction.NORTH, Direction.NORTH).diagnostic(), "ok", "reuse the free lower ID for a different route");
                helper.assertValueEqual(line.dag.graph.edgeById(0).from(), TARGET, "the recycled ID identifies the new edge");
                helper.assertTrue(line.dag.transit.get(0) == null, "no observations or escrow transfer to a reused ID");
                assertStock(f, source, decoy, storage, 32);

                storage.accept = true;
                edit(f, TOGGLE_LINE, 0, "ok");
                turn(f);
                helper.assertTrue(ItemStack.matches(stock, storage.getStackInSlot(0)),
                        "the original stack arrives intact at its original destination");
                helper.assertValueEqual(line.pendingCount(), 0, "the delivery drains escrow");
                helper.assertValueEqual(decoy.countItem(Items.IRON_INGOT), 0, "reused edge did not receive any of the stock");
                assertStock(f, source, decoy, storage, 32);
                helper.succeed();
            } finally {
                PORTS.remove(stagedTarget);
                f.level.removeBlock(stagedTarget, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void deferredScaleEditPublishesOnceAndRejectsTheSupersededTicket(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            installScaleGraph(f, f.anchor.above(2));
            var line = f.owned.active();
            var before = line.dag;
            var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, () -> 0);
            var context = GraphWorkQueue.context(f.level, f.owner.getUUID(), f.hostId, line.id);
            var queue = new GraphWorkQueue.Dispatcher(governor);
            var results = new ArrayList<CanvasEditNetwork.Result>();
            exhaustCompile(governor, context);
            var position = new CanvasPosition(11, 22);
            var first = enqueue(f, queue, context, position, results);
            var stale = enqueue(f, queue, context, new CanvasPosition(33, 44), results);
            helper.assertTrue(results.isEmpty() && line.dag == before, "budget denial did not start or publish either edit");

            queue.pump(2);
            helper.assertValueEqual(results.size(), 1, "one edit got the new tick's first admission");
            helper.assertValueEqual(results.getFirst().id(), first, "success is correlated to the original ticket");
            helper.assertTrue(results.getFirst().applied(), "production-scale graph edit succeeded");
            helper.assertValueEqual(line.dag.graph.position(SOURCE), position, "the selected layout was published");
            helper.assertValueEqual(line.dag.graph.depth(), 39, "the edit conserves the 39-layer topology");
            helper.assertTrue(governor.snapshot(context).current().compile().units() > 10_000, "real preparation and compiler work was charged");

            var installed = line.dag;
            var revision = line.graphRevision;
            queue.pump(3);
            helper.assertValueEqual(results.size(), 2, "superseded request got a terminal receipt");
            helper.assertValueEqual(results.getLast().id(), stale, "conflict uses the superseded ticket");
            helper.assertValueEqual(results.getLast().view().diagnostic(), "edit_conflict", "revision is checked on resumption");
            helper.assertTrue(line.dag == installed && line.graphRevision.equals(revision), "superseded edit performed no writes");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void deferredEditRechecksAuthorizationBeforePreparing(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var before = line.dag;
            var revision = line.graphRevision;
            var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, () -> 0);
            var context = GraphWorkQueue.context(f.level, f.owner.getUUID(), f.hostId, line.id);
            var queue = new GraphWorkQueue.Dispatcher(governor);
            var results = new ArrayList<CanvasEditNetwork.Result>();
            exhaustCompile(governor, context);
            var id = enqueue(f, queue, context, new CanvasPosition(11, 22), results);
            f.owner.spectator = true;
            queue.pump(2);
            helper.assertValueEqual(results.getFirst().id(), id, "refusal uses the queued ticket");
            helper.assertValueEqual(results.getFirst().view().diagnostic(), "denied", "permission is checked on resumption");
            helper.assertTrue(line.dag == before && line.graphRevision.equals(revision), "revoked edit performed no writes");
            helper.assertValueEqual(governor.snapshot(context).current().compile().units(), 0L, "revoked edit prepared no graph");
            helper.succeed();
        }
    }

    private static UUID enqueue(FactoryControllerGameTests.Fixture f, GraphWorkQueue.Dispatcher queue,
                                WorkBudgetGovernor.Context context, CanvasPosition position,
                                List<CanvasEditNetwork.Result> results) {
        var target = new GraphWorkQueue.Target(ControllerAccess.activeGraph(f.owner));
        var ticket = ticket(f, target.line());
        int node = target.line().dag.devices.containsKey(SOURCE) ? SOURCE : 0;
        var request = new CanvasEditNetwork.Request(ticket.host(), ticket.id(), ticket.line(), ticket.expectedRevision(),
                new CanvasEditNetwork.Move(node, position));
        queue.submit(context, f.owner, ticket.id(), GraphWorkQueue.estimate(target.line().dag.graph), 0, 1, () -> true,
                () -> target.error(ControllerAccess.activeGraph(f.owner), "edit_conflict"),
                compiler -> results.add(CanvasEditService.apply(f.owner, request, compiler)),
                diagnostic -> results.add(CanvasEditService.failure(ticket, diagnostic)));
        return ticket.id();
    }

    private static void exhaustCompile(WorkBudgetGovernor governor, WorkBudgetGovernor.Context context) {
        governor.beginTick(1);
        try (var work = governor.work(context)) {
            if (!work.compile(governor.limits().compile())) throw new IllegalStateException("Fresh test budget was exhausted");
        }
    }

    @GameTest(template = "line_test")
    public static void stagedCanvasEditsCannotOverwriteANewerRevision(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var newer = new CanvasPosition(30, 40);
            var outer = CanvasEditService.applyExternal(f.owner, ticket(f, line), (scope, current, profile) -> {
                var stale = CanvasGraphEdits.move(current, profile, 0, new CanvasPosition(80, 90));
                var inner = CanvasEditService.apply(f.owner, new CanvasEditNetwork.Request(
                        GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, line.graphRevision, new CanvasEditNetwork.Move(0, newer)));
                helper.assertValueEqual(inner.view().diagnostic(), "ok", "publish the revision observed by other edits");
                return stale;
            });
            helper.assertValueEqual(outer.view().diagnostic(), "edit_conflict", "recheck the revision before publishing");
            helper.assertValueEqual(line.dag.graph.position(0), newer, "discard only the stale candidate");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void losingAuthorityDuringAStagedEditDoesNotPublishOrRevealTheGraph(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var before = line.dag;
            var revision = line.graphRevision;
            var result = CanvasEditService.applyExternal(f.owner, ticket(f, line), (scope, current, profile) -> {
                var next = CanvasGraphEdits.move(current, profile, 0, new CanvasPosition(60, 70));
                f.owner.spectator = true;
                return next;
            });
            helper.assertValueEqual(result.view().diagnostic(), "denied", "authority is checked again at publication");
            helper.assertTrue(result.view().nodes().isEmpty() && result.view().edges().isEmpty(),
                    "loss of authority cannot produce a graph snapshot");
            helper.assertTrue(before == line.dag, "the staged candidate is discarded");
            helper.assertValueEqual(line.graphRevision, revision, "the live graph revision stays unchanged");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void exhaustedCompilationDoesNotPublishOrChangeRunIntent(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            edit(f, TOGGLE_LINE, 0, "ok");
            var before = line.dag;
            var revision = line.graphRevision;
            var result = CanvasEditService.applyExternal(f.owner, ticket(f, line), (scope, current, profile) -> {
                var graph = current.graph;
                return new DagLineState(DagGraph.compileCandidate(graph.nodes(), graph.edges(), graph.ports(),
                        graph.policies(), Map.of(0, new CanvasPosition(10, 20)), profile, 0, TimeUnit.SECONDS.toNanos(1)),
                        current.devices, current.members);
            });
            helper.assertValueEqual(result.view().diagnostic(), "compile_budget", "bounded refusal is diagnosable");
            helper.assertTrue(line.dag == before && line.running && line.desiredRunning, "no part of a failed generation is published");
            helper.assertValueEqual(line.graphRevision, revision, "failed compilation keeps the exact revision");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void opaqueInsertCannotPublishACopyOfItsNotYetAccountedEscrow(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var target = f.anchor.above(2);
            var storage = new GatedStorage();
            storage.accept = true;
            PORTS.put(target, storage);
            f.level.setBlockAndUpdate(target, Blocks.EMERALD_BLOCK.defaultBlockState());
            try {
                f.bindItems(line, f.source, target);
                edit(f, TOGGLE_LINE, 0, "ok");
                var before = line.dag;
                var diagnostics = new ArrayList<String>();
                storage.onInsert = () -> diagnostics.add(CanvasEditService.apply(f.owner, new CanvasEditNetwork.Request(
                        GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, line.graphRevision,
                        new CanvasEditNetwork.Move(0, new CanvasPosition(20, 30))))
                        .view().diagnostic());
                turn(f);
                helper.assertValueEqual(diagnostics, List.of("edit_conflict"), "a physical write owns its graph until accounted");
                helper.assertTrue(line.dag == before && line.running, "reentrant publication does not replace the running graph");
                helper.assertValueEqual(line.pendingCount(), 0, "the accounted stock is not also present in escrow");
                helper.assertValueEqual(storage.getStackInSlot(0).getCount(), 32, "only the original extraction was delivered");
                helper.succeed();
            } finally {
                PORTS.remove(target);
                f.level.removeBlock(target, false);
            }
        }
    }

    private static CanvasEditNetwork.Ticket ticket(FactoryControllerGameTests.Fixture f, LiveLineData.Line line) {
        return new CanvasEditNetwork.Ticket(GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, line.graphRevision);
    }

    static void installScaleGraph(FactoryControllerGameTests.Fixture f, BlockPos stagedTarget) {
        var nodes = new ArrayList<Integer>();
        var devices = new HashMap<Integer, DagLineState.Device>();
        for (int i = 0; i < 497; i++) {
            int id = syntheticId(i);
            nodes.add(id);
            var pos = f.anchor.offset(i % 20 - 10, 10 + i / 400, i / 20 % 20 - 10);
            devices.put(id, binding(pos, Blocks.BARREL));
        }
        nodes.addAll(List.of(SOURCE, TARGET, DECOY));
        devices.put(SOURCE, binding(f.source, Blocks.CHEST));
        devices.put(TARGET, binding(stagedTarget, Blocks.EMERALD_BLOCK));
        devices.put(DECOY, binding(f.target, Blocks.CHEST));
        var edges = new ArrayList<Edge>();
        for (int i = 0; i < 38; i++) {
            edges.add(new Edge(10_000 + 3001 * i, syntheticId(i), syntheticId(i + 1), List.of(), false,
                    DagGraph.NO_RELAY, ITEM, 0, 0));
        }
        for (int i = 39; i < 42 && edges.size() < 998; i++) {
            for (int j = 42; j < 497 && edges.size() < 998; j++) {
                edges.add(new Edge(10_000 + 3001 * edges.size(), syntheticId(i), syntheticId(j), List.of(),
                        false, DagGraph.NO_RELAY, ITEM, 0, 0));
            }
        }
        edges.add(new Edge(0, SOURCE, DECOY, List.of(), false, DagGraph.NO_RELAY, ITEM, 0, 0));
        edges.add(new Edge(HELD_EDGE, SOURCE, TARGET, List.of("minecraft:iron_ingot"), true, DagGraph.NO_RELAY, ITEM, 0, 0));
        // Input list order is deliberately unrelated to either the edge IDs or the compiled schedule.
        var graph = new DagGraph(nodes.reversed(), edges.reversed(),
                nodes.stream().map(node -> new Port(node, ITEM, 0)).toList());
        f.owned.active().installGraph(new DagLineState(graph, devices));
    }

    private static int syntheticId(int index) { return 100_000 + 104_729 * index; }

    private static DagLineState.Device binding(BlockPos pos, Block block) {
        return new DagLineState.Device(pos, BuiltInRegistries.BLOCK.getKey(block), Direction.NORTH, Direction.NORTH);
    }

    private static void turn(FactoryControllerGameTests.Fixture f) {
        var scope = ControllerAccess.writableGraph(f.owner).scope();
        DagDispatch.run(scope, f.data, f.owned.active());
    }

    private static void edit(FactoryControllerGameTests.Fixture f, DagNetwork.Op op, int edge, String expected) {
        var line = f.owned.active();
        f.helper.assertValueEqual(FactoryControllerGameTests.edit(f.owner, line, op, edge, 0).diagnostic(),
                expected, op.name());
    }

    private static void assertStock(FactoryControllerGameTests.Fixture f, ChestBlockEntity source, ChestBlockEntity decoy,
                                    GatedStorage target, int expected) {
        f.helper.assertValueEqual(source.countItem(Items.IRON_INGOT) + decoy.countItem(Items.IRON_INGOT)
                + target.getStackInSlot(0).getCount() + f.owned.active().pendingCount(), expected,
                "source, destinations and escrow conserve the original stock");
    }

    private static final class GatedStorage extends ItemStackHandler {
        boolean accept;
        Runnable onInsert = () -> {};

        GatedStorage() { super(1); }

        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!simulate) onInsert.run();
            return simulate || accept ? super.insertItem(slot, stack, simulate) : stack;
        }

        @Override public ItemStack extractItem(int slot, int amount, boolean simulate) { return ItemStack.EMPTY; }
    }
}
