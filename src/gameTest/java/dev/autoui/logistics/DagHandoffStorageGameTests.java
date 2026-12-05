package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.FactoryControllerGameTests.open;
import static dev.autoui.logistics.GraphGameTestEdits.token;
import static dev.autoui.logistics.EdgeDiagnostic.State.BACKPRESSURED;
import static dev.autoui.logistics.EdgeDiagnostic.State.STARVED;
import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagHandoffStorageGameTests {
    private static final Map<BlockPos, Map<Direction, Compartments>> STORAGE = new HashMap<>();
    private static final Map<BlockPos, Integer> SOUTH_LOOKUPS = new HashMap<>();

    private record Compartments(ItemStackHandler items, FluidTank fluid, EnergyStorage energy) {
        Compartments() { this(new ItemStackHandler(1), new FluidTank(4000), new EnergyStorage(16000)); }
    }

    @SubscribeEvent
    public static void registerStorage(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, face) -> {
            if (face == SOUTH) SOUTH_LOOKUPS.computeIfPresent(pos, (ignored, count) -> count + 1);
            var storage = compartments(pos, face);
            return storage == null ? null : storage.items();
        }, Blocks.CONDUIT);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, face) -> {
            var storage = compartments(pos, face);
            return storage == null ? null : storage.fluid();
        }, Blocks.CONDUIT);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, face) -> {
            var storage = compartments(pos, face);
            return storage == null ? null : storage.energy();
        }, Blocks.CONDUIT);
    }

    @GameTest(template = "line_test")
    public static void scheduledHandoffWakesWithoutCallingTheOtherFaceDuringSettlement(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var shared = new Compartments();
            putStorage(f, buffer, shared, shared);
            try {
                var writer = f.owned.active();
                bind(f, writer, f.source, NORTH, buffer, NORTH, ITEM);
                expect(f, writer, Op.TOGGLE_HANDOFF, 1);
                var reader = f.createLine();
                bind(f, reader, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, reader, Op.TOGGLE_HANDOFF, 0);
                f.start(writer);
                f.start(reader);
                var edge = reader.dag.ordered.getFirst();
                int at = reader.dag.graph.scheduleIndex(edge.id());
                for (int tick : new int[]{20, 40}) {
                    reader.dag.backoff.advance(tick);
                    reader.dag.backoff.observe(at, "empty", true, 8, 20);
                }
                reader.dag.edge(edge.id());
                f.seedItems(2);
                f.level.invalidateCapabilities(buffer);
                SOUTH_LOOKUPS.put(buffer, 0);
                var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, () -> 0);
                var scope = ControllerAccess.world(f.level, f.hostId, f.anchor);
                governor.beginTick(40);
                try (var work = governor.work(GraphWorkQueue.context(scope, writer.id))) {
                    helper.assertTrue(DagDispatch.resume(scope, f.data, writer, 40, work, 64, null), "writer settled");
                }
                helper.assertValueEqual(shared.items().getStackInSlot(0).getCount(), 2, "writer delivered to the actual north store");
                helper.assertValueEqual(SOUTH_LOOKUPS.get(buffer), 0, "no unmetered cross-face call in the writer's work");
                try (var work = governor.work(GraphWorkQueue.context(scope, reader.id))) {
                    DagDispatch.resume(scope, f.data, reader, 40, work, 64, null);
                }
                f.assertStock(0, 0);
                helper.assertValueEqual(shared.items().getStackInSlot(0).getCount(), 2, "same-tick reader does not consume the hint");
                governor.beginTick(41);
                try (var work = governor.work(GraphWorkQueue.context(scope, reader.id))) {
                    DagDispatch.resume(scope, f.data, reader, 41, work, 64, null);
                }
                f.assertDelivery(0, 0);
                helper.assertTrue(shared.items().getStackInSlot(0).isEmpty(), "an authorized reader woke before its usual deadline");
                helper.assertTrue(SOUTH_LOOKUPS.get(buffer) > 0, "the reader performs its own authorized probes");
                helper.succeed();
            } finally {
                SOUTH_LOOKUPS.remove(buffer);
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void independentCompartmentsDoNotExposePeersEvenWhenBothLinesRun(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            putStorage(f, buffer, new Compartments(), new Compartments());
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, ITEM, FLUID, ENERGY);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                var downstream = f.createLine();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM, FLUID, ENERGY);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                f.start(upstream);
                f.start(downstream);
                assertHidden(f, f.owner, downstream, 0, upstream, 1);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, upstream.id), "select upstream");
                assertHidden(f, f.owner, upstream, 1, downstream, 0);
                helper.succeed();
            } finally {
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void xrayStopsAtSeparateTanksAndFollowsAProvenSharedTankInBothDirections(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var north = new Compartments();
            var south = new Compartments();
            putStorage(f, buffer, north, south);
            try {
                var line = f.owned.active();
                bind(f, line, f.source, NORTH, buffer, NORTH, FLUID);
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, buffer, SOUTH, FLUID), "ok", "output face");
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, f.target, NORTH, FLUID), "ok", "receiver");
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, line, 1, 2, FLUID, SOUTH, NORTH)
                        .diagnostic(), "ok", "second edge");
                f.start(line);
                for (boolean shared : List.of(false, true)) {
                    if (shared) {
                        STORAGE.put(buffer, Map.of(NORTH, north, SOUTH, north));
                        f.level.invalidateCapabilities(buffer);
                    }
                    for (var tank : List.of(f.from.fluid(), north.fluid(), south.fluid(), f.to.fluid())) {
                        tank.setFluid(new FluidStack(Fluids.WATER, tank.getCapacity()));
                    }
                    var loaded = xrayTurn(f, line);
                    helper.assertValueEqual(loaded.get(0).state(), BACKPRESSURED, "the buffer's input is full");
                    helper.assertValueEqual(loaded.get(1).state(), BACKPRESSURED, "the receiver is also full");
                    helper.assertValueEqual(loaded.get(0).cause().edge(), shared ? 1 : 0, "downstream uses the exact tank");
                    for (var tank : List.of(f.from.fluid(), north.fluid(), south.fluid(), f.to.fluid())) {
                        tank.setFluid(FluidStack.EMPTY);
                    }
                    var empty = xrayTurn(f, line);
                    helper.assertValueEqual(empty.get(0).state(), STARVED, "the producer has no water");
                    helper.assertValueEqual(empty.get(1).state(), STARVED, "the buffer's output has no water");
                    helper.assertValueEqual(empty.get(1).cause().edge(), shared ? 0 : 1, "upstream uses the exact tank");
                }
                helper.succeed();
            } finally {
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void xrayKeepsTheExactHandoffFaceEvenWhenTheCanvasUsesTwoCompartments(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var north = new Compartments();
            var south = new Compartments();
            putStorage(f, buffer, north, south);
            try {
                var first = f.owned.active();
                bind(f, first, f.source, NORTH, buffer, NORTH, FLUID);
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, first, buffer, SOUTH, FLUID), "ok", "other tank");
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, first, 0, 1, FLUID, NORTH, SOUTH)
                        .diagnostic(), "ok", "separate input edge");
                expect(f, first, Op.TOGGLE_HANDOFF, 1);
                var second = f.createLine();
                bind(f, second, buffer, NORTH, f.target, NORTH, FLUID);
                expect(f, second, Op.TOGGLE_HANDOFF, 0);
                f.start(first);
                f.start(second);
                for (var tank : List.of(north.fluid(), south.fluid(), f.to.fluid())) {
                    tank.setFluid(new FluidStack(Fluids.WATER, tank.getCapacity()));
                }
                xrayTurn(f, second);
                var loaded = xrayTurn(f, first);
                helper.assertTrue(loaded.get(0).cause().handoff() != null, "the north tank has a verified downstream peer");
                helper.assertTrue(loaded.get(1).cause().handoff() == null, "the south tank does not share that peer");
                for (var tank : List.of(f.from.fluid(), north.fluid(), south.fluid(), f.to.fluid())) {
                    tank.setFluid(FluidStack.EMPTY);
                }
                xrayTurn(f, first);
                var empty = xrayTurn(f, second).get(0).cause();
                helper.assertTrue(empty.handoff() != null && first.id.equals(empty.handoff().lineId()), "the peer can trace up");
                helper.assertValueEqual(empty.edge(), 0, "only the north tank's upstream edge matches");
                helper.succeed();
            } finally {
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void sameSidedHandlerAcrossFacesIsRecheckedBeforeJump(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var shared = new Compartments();
            putStorage(f, buffer, shared, shared);
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, ITEM, FLUID, ENERGY);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                var downstream = f.createLine();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM, FLUID, ENERGY);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "PAUSED", "verified paused peer is visible");
                assertJump(f, f.owner, downstream, 0, upstream, 1);

                STORAGE.put(buffer, Map.of(NORTH, shared, SOUTH, new Compartments()));
                f.level.invalidateCapabilities(buffer);
                assertHidden(f, f.owner, upstream, 1, downstream, 0);
                helper.succeed();
            } finally {
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void vanillaBarrelSharesStorageAcrossFreshSidedWrappers(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, ITEM);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                var downstream = f.createLine();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                f.start(upstream);
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "RUNNING", "the barrel is a real cross-face peer");
                assertJump(f, f.owner, downstream, 0, upstream, 1);
                f.start(downstream);
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                var target = (BaseContainerBlockEntity) f.level.getBlockEntity(f.target);
                helper.assertValueEqual(target.countItem(Items.IRON_INGOT), 32, "consumer reads items stored through the other face");
                var shared = (BaseContainerBlockEntity) f.level.getBlockEntity(buffer);
                helper.assertValueEqual(shared.countItem(Items.IRON_INGOT), 0, "the whole delivery came out of the barrel");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void anEnabledUnsharedFaceCannotMakeThePeerAppearRunning(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            putStorage(f, buffer, new Compartments(), new Compartments());
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, ITEM);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                var downstream = f.createLine();
                bind(f, downstream, buffer, NORTH, f.target, NORTH, ITEM);
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                expect(f, downstream, Op.TOGGLE_EDGE, 0);
                f.start(downstream);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, upstream.id), "select upstream");
                var peer = peers(f, f.owner, 1).getFirst();
                helper.assertValueEqual(List.of(peer.state(), peer.reason()), List.of("BLOCKED", "NO_ENABLED_EDGE"),
                        "the consumer runs only on a different compartment");
                helper.succeed();
            } finally {
                removeStorage(f, buffer);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void permissionOnBothChestHalvesIsRequiredBeforeShowingOrJumpingToAPausedPeer(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var otherHalf = buffer.south();
            var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST);
            f.level.setBlockAndUpdate(buffer, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
            f.level.setBlockAndUpdate(otherHalf, chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, ITEM);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                var downstream = f.createLine();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "PAUSED", "joined chest spans the two faces");

                var viewer = new RestrictedViewer(f, otherHalf);
                helper.assertValueEqual(ControllerAccess.grant(f.owner, f.hostId, viewer.getUUID(), ControllerRole.VIEWER),
                        ControllerAccess.AclResult.APPLIED, "grant the restricted connection a real viewer role");
                helper.assertTrue(open(viewer, f.anchor), "restricted viewer opens the real controller");
                var scope = ControllerAccess.activeGraph(viewer).scope();
                helper.assertValueEqual(scope.check(buffer), Availability.AVAILABLE, "bound half remains allowed");
                helper.assertValueEqual(scope.check(otherHalf), Availability.INACCESSIBLE, "partner half crosses the permission point");
                assertHidden(f, viewer, downstream, 0, upstream, 1);

                var locked = (BaseContainerBlockEntity) f.level.getBlockEntity(otherHalf);
                locked.lockKey = new LockCode("independent partner lock");
                assertHidden(f, f.owner, downstream, 0, upstream, 1);
                locked.lockKey = LockCode.NO_LOCK;
                assertJump(f, f.owner, downstream, 0, upstream, 1);
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
                f.level.removeBlock(otherHalf, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void unloadedEdgeBlocksAVerifiedPeerButUnloadedBufferCannotProveAPeer(GameTestHelper helper) {
        var level = helper.getLevel();
        var buffer = new BlockPos(2_400_007, 100, 2_400_007);
        var stock = buffer.west();
        var anchor = buffer.north();
        var unloaded = buffer.east(9);
        level.getChunk(buffer);
        level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(stock, Blocks.BARREL.defaultBlockState());
        var owner = new FactoryControllerGameTests.Owner(level);
        var host = FactoryControllerGameTests.place(level, anchor, owner);
        try {
            helper.assertFalse(level.hasChunkAt(unloaded), "neighbor chunk starts unloaded");
            helper.assertTrue(open(owner, anchor), "survival owner opens the real host");
            var data = LiveLineData.get(level);
            var owned = data.findController(host.controllerId());
            var upstream = owned.active();
            upstream.installGraph(savedItemEdge(stock, buffer, 1));
            helper.assertTrue(owned.create(), "downstream canvas created");
            var downstream = owned.active();
            downstream.installGraph(savedItemEdge(buffer, unloaded, 0));
            downstream.desiredRunning = true;
            helper.assertTrue(ControllerAccess.selectLine(owner, upstream.id), "select the upstream graph");

            var visible = peers(owned, owner, 1).getFirst();
            helper.assertValueEqual(List.of(visible.state(), visible.reason()), List.of("BLOCKED", "UNLOADED"),
                    "an authorized peer can report an unloaded edge, not a denial");
            var jump = new JumpRequest(token(owner), UUID.randomUUID(), upstream.id, 1, downstream.id, 0);
            helper.assertValueEqual(CanvasEditService.jump(owner, jump).lineId(), downstream.id,
                    "the shared barrel itself is verified");

            upstream.installGraph(savedItemEdge(stock, unloaded, 1));
            downstream.installGraph(savedItemEdge(unloaded, buffer, 0));
            helper.assertTrue(ControllerAccess.selectLine(owner, upstream.id), "reselect upstream after the successful jump");
            helper.assertTrue(peers(owned, owner, 1).isEmpty(), "unloaded storage cannot establish a visible match");
            helper.assertValueEqual(CanvasEditService.jump(owner, jump).diagnostic(), "denied", "unverified jump is denied");
            helper.assertTrue(ControllerAccess.activeGraph(owner).line() == upstream, "unverified jump leaves selection unchanged");
            helper.assertFalse(level.hasChunkAt(unloaded), "summary and jump did not load the chunk");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
            level.removeBlock(buffer, false);
            level.removeBlock(stock, false);
        }
    }

    private static DagLineState savedItemEdge(BlockPos from, BlockPos to, int handoff) {
        var barrel = ResourceLocation.withDefaultNamespace("barrel");
        int face = 0;
        var graph = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1, ITEM, face, face)),
                List.of(new DagGraph.Port(0, ITEM, face), new DagGraph.Port(1, ITEM, face)),
                Map.of(handoff, new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of())), ExecutionProfile.DEFAULT);
        return new DagLineState(graph, Map.of(0, new DagLineState.Device(from, barrel, NORTH, NORTH),
                1, new DagLineState.Device(to, barrel, NORTH, NORTH)));
    }

    private static Compartments compartments(BlockPos pos, Direction face) {
        var faces = STORAGE.get(pos);
        return faces == null || face == null ? null : faces.get(face);
    }

    private static Map<Integer, EdgeDiagnostic> xrayTurn(FactoryControllerGameTests.Fixture f, LiveLineData.Line line) {
        f.helper.assertTrue(ControllerAccess.selectLine(f.owner, line.id), "select the graph before projecting xray");
        DagDispatch.run(ControllerAccess.graph(f.owner, f.anchor), f.data, line);
        return GraphGameTestEdits.apply(f.owner, new Request(line.id, Op.READ, -1, -1)).xray();
    }

    private static void putStorage(FactoryControllerGameTests.Fixture f, BlockPos pos, Compartments north, Compartments south) {
        STORAGE.put(pos, Map.of(NORTH, north, SOUTH, south));
        f.level.setBlockAndUpdate(pos, Blocks.CONDUIT.defaultBlockState());
    }

    private static void removeStorage(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        STORAGE.remove(pos);
        f.level.removeBlock(pos, false);
    }

    private static void bind(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, BlockPos from, Direction output,
                             BlockPos to, Direction input, MediaType... media) {
        for (var type : media) {
            f.helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, from, output, type), "ok", "bind source " + type);
            f.helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, to, input, type), "ok", "bind target " + type);
            f.helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, line, 0, 1, type, output, input).diagnostic(),
                    "ok", "connect explicit " + type + " faces");
        }
    }

    private static List<PeerView> peers(FactoryControllerGameTests.Fixture f, ServerPlayer viewer, int node) {
        return peers(f.owned, viewer, node);
    }

    private static List<PeerView> peers(LiveLineData.PlayerLines owned, ServerPlayer viewer, int node) {
        return DagLineView.snapshot(viewer, owned).nodes().stream().filter(view -> view.id() == node)
                .findFirst().orElseThrow().peers();
    }

    private static void assertHidden(FactoryControllerGameTests.Fixture f, ServerPlayer viewer, LiveLineData.Line from,
                                     int node, LiveLineData.Line to, int peerNode) {
        var summary = peers(f, viewer, node);
        var reply = CanvasEditService.jump(viewer, new JumpRequest(token(viewer), UUID.randomUUID(), from.id, node, to.id, peerNode));
        f.helper.assertValueEqual(List.of(summary.size(), reply.diagnostic()), List.of(0, "denied"), "peer count and jump stay private");
        f.helper.assertTrue(reply.lineId() == null && ControllerAccess.activeGraph(viewer).line() == from,
                "denial does not disclose or select the target");
    }

    private static void assertJump(FactoryControllerGameTests.Fixture f, ServerPlayer viewer, LiveLineData.Line from,
                                   int node, LiveLineData.Line to, int peerNode) {
        var reply = CanvasEditService.jump(viewer, new JumpRequest(token(viewer), UUID.randomUUID(), from.id, node, to.id, peerNode));
        f.helper.assertTrue(to.id.equals(reply.lineId()) && ControllerAccess.activeGraph(viewer).line() == to,
                "verified peer can be selected");
        f.helper.assertValueEqual(reply.focusedNode(), peerNode, "jump focuses the verified shared node");
    }

    private static void expect(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, Op op, int nodeOrEdge) {
        f.helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, new Request(line.id, op, nodeOrEdge, -1)).diagnostic(),
                "ok", op.name());
    }

    private static final class RestrictedViewer extends ServerPlayer {
        private final BlockPos denied;

        RestrictedViewer(FactoryControllerGameTests.Fixture f, BlockPos denied) {
            super(f.level.getServer(), f.level, new GameProfile(UUID.randomUUID(), "restricted-viewer"), ClientInformation.createDefault());
            this.denied = denied;
        }

        @Override
        public boolean mayInteract(Level level, BlockPos pos) {
            return !pos.equals(denied) && super.mayInteract(level, pos);
        }
    }
}
