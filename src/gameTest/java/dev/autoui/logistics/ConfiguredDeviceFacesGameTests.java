package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.*;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ConfiguredDeviceFacesGameTests {
    private static final Map<BlockPos, Map<Direction, IItemHandler>> PORTS = new HashMap<>();

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var faces = PORTS.get(pos);
            return faces == null ? null : faces.get(side);
        }, Blocks.FURNACE, Blocks.BEACON);
    }

    @GameTest(template = "line_test")
    public static void registeredCookingDeviceUsesOtherProvidersOnTheDeclaredFaces(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var machine = f.anchor.above(2);
            var state = Blocks.FURNACE.defaultBlockState();
            f.level.setBlockAndUpdate(machine, state);
            // Exercise a mod's cooking subclass as well as an additional capability on a vanilla block.
            var furnace = new FurnaceBlockEntity(machine, state) {};
            f.level.setBlockEntity(furnace);
            var in = new ItemStackHandler(2) {
                @Override public boolean isItemValid(int slot, ItemStack stack) { return slot == 1 && stack.is(Items.PAPER); }
            };
            var out = new ItemStackHandler(2);
            out.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT, 3));
            furnace.setItem(1, new ItemStack(Items.COAL, 11));
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 5));
            container(f, f.source).setItem(0, new ItemStack(Items.PAPER, 4));
            expose(f, machine, EAST, in);
            expose(f, machine, WEST, out);
            try {
                helper.assertTrue(f.level.getCapability(Capabilities.ItemHandler.BLOCK, machine, EAST) == in
                        && f.level.getCapability(Capabilities.ItemHandler.BLOCK, machine, WEST) == out,
                        "NeoForge must return the fixture's actual side providers");
                helper.assertTrue(f.level.getCapability(Capabilities.ItemHandler.BLOCK, machine, DOWN)
                        .getStackInSlot(0).is(Items.IRON_INGOT), "NeoForge still exposes the vanilla result underneath");
                register(f, line, f.source, NORTH, new Port(0, ITEM, 0, Port.OUTPUT));
                var inFace = RelativeFace.fromPhysical(SOUTH, EAST).code();
                var outFace = RelativeFace.fromPhysical(SOUTH, WEST).code();
                register(f, line, machine, SOUTH, new Port(1, ITEM, inFace, Port.INPUT),
                        new Port(1, ITEM, outFace, Port.OUTPUT));
                register(f, line, f.target, NORTH, new Port(2, ITEM, 0, Port.INPUT));

                var scope = ControllerAccess.graph(f.owner, f.anchor);
                var binding = line.dag.device(1, 0);
                helper.assertTrue(DagDeviceAccess.port(scope, binding, ITEM, EAST, false, line.dag).handler() == in
                        && DagDeviceAccess.port(scope, binding, ITEM, WEST, true, line.dag).handler() == out,
                        "the selected handlers must win even on a cooking block entity");
                helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, edge(line, 0, 1, 0, inFace)).diagnostic(),
                        "ok", "horizontal input can be wired");
                helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, edge(line, 1, 2, outFace, 0)).diagnostic(),
                        "ok", "horizontal output can be wired");

                f.start(line);
                DagDispatch.run(scope, f.data, line);
                helper.assertValueEqual(in.getStackInSlot(1).getCount(), 4, "non-recipe paper enters the provider's second slot");
                helper.assertTrue(in.getStackInSlot(1).is(Items.PAPER) && container(f, f.source).getItem(0).isEmpty(),
                        "the paper was transferred, not copied");
                helper.assertTrue(out.getStackInSlot(1).isEmpty() && container(f, f.target).countItem(Items.GOLD_INGOT) == 3,
                        "output is drawn from the provider and conserved");
                helper.assertTrue(furnace.getItem(0).isEmpty() && furnace.getItem(1).getCount() == 11
                        && furnace.getItem(2).getCount() == 5 && line.pendingCount() == 0,
                        "the stock ingredient, fuel and result slots remain untouched");
                helper.succeed();
            } finally {
                clear(f, machine);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void explicitVanillaSideTakesFuelWithoutSubstitutingTheBottomResult(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var machine = f.anchor.above(2);
            f.level.setBlockAndUpdate(machine, Blocks.FURNACE.defaultBlockState());
            try {
                var furnace = container(f, machine);
                furnace.setItem(1, new ItemStack(Items.COAL, 3));
                furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 5));
                int west = RelativeFace.fromPhysical(NORTH, WEST).code();
                register(f, line, machine, NORTH, new Port(0, ITEM, west, Port.OUTPUT));
                register(f, line, f.target, NORTH, new Port(1, ITEM, 0, Port.INPUT));
                helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, edge(line, 0, 1, west, 0)).diagnostic(), "ok",
                        "the unmodified furnace can be wired to extract through its fuel face");

                f.start(line);
                DagDispatch.run(ControllerAccess.graph(f.owner, f.anchor), f.data, line);
                var target = container(f, f.target);
                helper.assertTrue(furnace.getItem(1).isEmpty() && target.countItem(Items.COAL) == 3,
                        "the side capability transferred exactly the selected fuel");
                helper.assertTrue(furnace.getItem(2).getCount() == 5 && target.countItem(Items.IRON_INGOT) == 0,
                        "the vanilla bottom result is not a fallback");
                helper.succeed();
            } finally {
                clear(f, machine);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void explicitWireAndHistorySurviveATemporarilyMissingFace(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var machine = f.anchor.above(2);
            f.level.setBlockAndUpdate(machine, Blocks.BEACON.defaultBlockState());
            var alternate = new ItemStackHandler(1);
            var unsided = new ItemStackHandler(1);
            expose(f, machine, WEST, alternate);
            expose(f, machine, null, unsided);
            try {
                register(f, line, f.source, NORTH, new Port(0, ITEM, 0, Port.OUTPUT));
                register(f, line, machine, NORTH, new Port(1, ITEM, 0, Port.INPUT));
                var request = edge(line, 0, 1, 0, 0);
                var source = container(f, f.source);
                source.lockKey = new LockCode("configured edge fixture lock");
                helper.assertValueEqual(canvas(f, line, new CanvasEditNetwork.Apply(request)).view().diagnostic(), "denied",
                        "a declared wire does not override a container lock");
                helper.assertTrue(line.dag.graph.edges().isEmpty(), "a denied edit did not publish");
                source.lockKey = LockCode.NO_LOCK;
                var wired = canvas(f, line, new CanvasEditNetwork.Apply(request));
                helper.assertValueEqual(wired.view().diagnostic(), "ok", "saving intent does not require a live capability");
                helper.assertValueEqual(canvas(f, line, new CanvasEditNetwork.Restore(wired.step().before()))
                        .view().diagnostic(), "ok", "undo removes the declared wire");
                helper.assertTrue(line.dag.graph.edges().isEmpty(), "undo removed the edge");
                helper.assertValueEqual(canvas(f, line, new CanvasEditNetwork.Restore(wired.step().after()))
                        .view().diagnostic(), "ok", "redo saves the same unavailable face");

                var paused = DagLineView.snapshot(f.owner, f.owned);
                helper.assertTrue(line.dag.graph.edges().size() == 1 && !paused.running() && !paused.runnable(),
                        "the wire is saved while starting still requires the real face");
                helper.assertValueEqual(paused.blockingReason(), BlockingReason.MISSING, "readiness reports the absent face");
                helper.assertTrue(alternate.getStackInSlot(0).isEmpty() && unsided.getStackInSlot(0).isEmpty()
                        && container(f, f.source).countItem(Items.IRON_INGOT) == 32, "neither fallback touches stock");

                var selected = new ItemStackHandler(1);
                expose(f, machine, NORTH, selected);
                f.start(line);
                DagDispatch.run(ControllerAccess.graph(f.owner, f.anchor), f.data, line);
                helper.assertValueEqual(selected.getStackInSlot(0).getCount(), 32, "the original wire works when the face opens");
                helper.assertValueEqual(container(f, f.source).countItem(Items.IRON_INGOT), 0, "only delivered stock was extracted");
                helper.assertTrue(alternate.getStackInSlot(0).isEmpty() && unsided.getStackInSlot(0).isEmpty(),
                        "only the selected face received");
                helper.succeed();
            } finally {
                clear(f, machine);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintMatchesAndRechecksTheCapabilityOnTheRegisteredFront(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var machine = f.anchor.above(2);
            f.level.setBlockAndUpdate(machine, Blocks.FURNACE.defaultBlockState());
            expose(f, machine, EAST, new ItemStackHandler(1));
            try {
                var source = register(f, line, machine, EAST, new Port(0, ITEM, 0, Port.OUTPUT));
                var target = register(f, line, f.target, NORTH, new Port(1, ITEM, 0, Port.INPUT));
                var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Cooking output on the front",
                        List.of(new WorkflowBlueprint.NodeSpec(0, source.block(), source.ports(line.id).project(0)),
                                new WorkflowBlueprint.NodeSpec(1, target.block(), target.ports(line.id).project(1))),
                        List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, ITEM, 0, 0)));
                var token = GraphGameTestEdits.token(f.owner);
                var preview = BlueprintScanService.scan(f.owner, ScanRequest.forBlueprint(token, UUID.randomUUID(), line.id, blueprint));
                helper.assertValueEqual(preview.status(), Status.READY, "the actual empty horizontal interface matches");
                helper.assertValueEqual(preview.slots().getFirst().placement().ports(), List.of(new Need(ITEM, EAST, false, true)),
                        "the registered front resolves to the selected world face");

                expose(f, machine, EAST, new ItemStackHandler(0));
                var changed = BlueprintScanService.confirm(f.owner, new ConfirmRequest(token, UUID.randomUUID(), line.id, preview.token()));
                helper.assertValueEqual(changed.status(), Status.DEVICE_CHANGED, "confirmation rechecks that exact face");
                helper.assertTrue(line.dag.graph.edges().isEmpty(), "the still-available vanilla sides cannot substitute");
                helper.succeed();
            } finally {
                clear(f, machine);
            }
        }
    }

    private static Device register(Fixture f, Line line, BlockPos pos, Direction front, Port... ports) {
        var id = BuiltInRegistries.BLOCK.getKey(f.level.getBlockState(pos).getBlock());
        var device = new Device(UUID.randomUUID(), line.id, pos, front, id, false, Map.of())
                .withPorts(line.id, RegistrarPorts.fromGraph(List.of(ports)));
        var batch = new RegistrarGraphEdits.Batch(f.owned);
        batch.attach(line, -1, device, false);
        batch.commit();
        return device;
    }

    private static DagNetwork.Request edge(Line line, int from, int to, int fromFace, int toFace) {
        return new DagNetwork.Request(line.id, DagNetwork.Op.ADD_EDGE, from, to, ITEM, fromFace, toFace);
    }

    private static CanvasEditNetwork.Result canvas(Fixture f, Line line, CanvasEditNetwork.Change change) {
        return CanvasEditService.apply(f.owner, new CanvasEditNetwork.Request(GraphGameTestEdits.token(f.owner),
                UUID.randomUUID(), line.id, line.graphRevision, change));
    }

    private static BaseContainerBlockEntity container(Fixture f, BlockPos pos) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(pos);
    }

    private static void expose(Fixture f, BlockPos pos, Direction face, IItemHandler handler) {
        PORTS.computeIfAbsent(pos, ignored -> new HashMap<>()).put(face, handler);
        f.level.invalidateCapabilities(pos);
    }

    private static void clear(Fixture f, BlockPos machine) {
        f.owned.active().installGraph(DagLineState.empty());
        for (var device : List.copyOf(f.owned.registrar.devices())) f.owned.registrar.remove(device.id());
        PORTS.remove(machine);
        f.level.removeBlock(machine, false);
    }
}
