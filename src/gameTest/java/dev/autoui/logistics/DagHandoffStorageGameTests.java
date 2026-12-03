package dev.autoui.logistics;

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
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagHandoffStorageGameTests {
    private static final Map<BlockPos, Map<Direction, Compartments>> STORAGE = new HashMap<>();

    private record Compartments(ItemStackHandler items, FluidTank fluid, EnergyStorage energy) {
        Compartments() { this(new ItemStackHandler(1), new FluidTank(4000), new EnergyStorage(16000)); }
    }

    @SubscribeEvent
    public static void registerStorage(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, face) -> {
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
    public static void independentCompartmentsDoNotExposePeersEvenWhenBothLinesRun(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = f.anchor.above(2);
            putStorage(f, buffer, new Compartments(), new Compartments());
            try {
                var upstream = f.owned.active();
                bind(f, upstream, f.source, NORTH, buffer, NORTH, MediaType.values());
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                helper.assertTrue(f.owned.create(), "downstream canvas created");
                var downstream = f.owned.active();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, MediaType.values());
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                f.start(upstream);
                f.start(downstream);
                assertHidden(f, f.owner, downstream, 0, upstream, 1);
                LiveLineService.selectLine(f.data, f.owned, upstream.id);
                assertHidden(f, f.owner, upstream, 1, downstream, 0);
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
                bind(f, upstream, f.source, NORTH, buffer, NORTH, MediaType.values());
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1);
                helper.assertTrue(f.owned.create(), "downstream canvas created");
                var downstream = f.owned.active();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, MediaType.values());
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "PAUSED", "verified paused peer is visible");
                assertJump(f, f.owner, downstream, 0, upstream, 1);

                STORAGE.put(buffer, Map.of(NORTH, shared, SOUTH, new Compartments()));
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
                helper.assertTrue(f.owned.create(), "downstream canvas created");
                var downstream = f.owned.active();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                f.start(upstream);
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "RUNNING", "the barrel is a real cross-face peer");
                assertJump(f, f.owner, downstream, 0, upstream, 1);
                f.start(downstream);
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                var target = (BaseContainerBlockEntity) f.level.getBlockEntity(f.target);
                helper.assertValueEqual(target.countItem(Items.IRON_INGOT), 8, "consumer reads items stored through the other face");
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
                helper.assertTrue(f.owned.create(), "downstream canvas created");
                var downstream = f.owned.active();
                bind(f, downstream, buffer, NORTH, f.target, NORTH, ITEM);
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                expect(f, downstream, Op.TOGGLE_EDGE, 0);
                f.start(downstream);
                LiveLineService.selectLine(f.data, f.owned, upstream.id);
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
                helper.assertTrue(f.owned.create(), "downstream canvas created");
                var downstream = f.owned.active();
                bind(f, downstream, buffer, SOUTH, f.target, NORTH, ITEM);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0);
                helper.assertValueEqual(peers(f, f.owner, 0).getFirst().state(), "PAUSED", "joined chest spans the two faces");

                var viewer = new RestrictedViewer(f, otherHalf);
                var scope = ControllerAccess.graph(viewer, f.anchor);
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
        var unloaded = buffer.east(32);
        level.getChunk(buffer);
        level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(stock, Blocks.BARREL.defaultBlockState());
        try {
            helper.assertFalse(level.hasChunkAt(unloaded), "neighbor chunk starts unloaded");
            var owner = new FactoryControllerGameTests.Owner(level);
            owner.permission = 2;
            owner.setPos(buffer.getX() + 0.5, buffer.getY() + 1, buffer.getZ() + 0.5);
            var data = LiveLineData.get(level);
            var owned = data.editLines(owner.getUUID());
            var upstream = owned.active();
            upstream.installGraph(savedItemEdge(stock, buffer, 1));
            helper.assertTrue(owned.create(), "downstream canvas created");
            var downstream = owned.active();
            downstream.installGraph(savedItemEdge(buffer, unloaded, 0));
            downstream.desiredRunning = true;
            LiveLineService.selectLine(data, owned, upstream.id);

            var visible = peers(owned, owner, 1).getFirst();
            helper.assertValueEqual(List.of(visible.state(), visible.reason()), List.of("BLOCKED", "UNLOADED"),
                    "an authorized peer can report an unloaded edge, not a denial");
            var jump = new JumpRequest(upstream.id, 1, downstream.id, 0);
            helper.assertValueEqual(LiveLineService.applyJump(owner, jump).lineId(), downstream.id,
                    "the shared barrel itself is verified");

            upstream.installGraph(savedItemEdge(stock, unloaded, 1));
            downstream.installGraph(savedItemEdge(unloaded, buffer, 0));
            LiveLineService.selectLine(data, owned, upstream.id);
            helper.assertTrue(peers(owned, owner, 1).isEmpty(), "unloaded storage cannot establish a visible match");
            helper.assertValueEqual(LiveLineService.applyJump(owner, jump).diagnostic(), "denied", "unverified jump is denied");
            helper.assertTrue(owned.active() == upstream, "unverified jump leaves selection unchanged");
            helper.assertFalse(level.hasChunkAt(unloaded), "summary and jump did not load the chunk");
            helper.succeed();
        } finally {
            level.removeBlock(buffer, false);
            level.removeBlock(stock, false);
        }
    }

    private static DagLineState savedItemEdge(BlockPos from, BlockPos to, int handoff) {
        var barrel = ResourceLocation.withDefaultNamespace("barrel");
        int face = NORTH.ordinal();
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
        return LiveLineService.snapshot(viewer, owned).nodes().stream().filter(view -> view.id() == node)
                .findFirst().orElseThrow().peers();
    }

    private static void assertHidden(FactoryControllerGameTests.Fixture f, ServerPlayer viewer, LiveLineData.Line from,
                                     int node, LiveLineData.Line to, int peerNode) {
        var summary = peers(f, viewer, node);
        var reply = LiveLineService.applyJump(viewer, new JumpRequest(from.id, node, to.id, peerNode));
        f.helper.assertValueEqual(List.of(summary.size(), reply.diagnostic()), List.of(0, "denied"), "peer count and jump stay private");
        f.helper.assertTrue(reply.lineId() == null && f.owned.active() == from, "denial does not disclose or select the target");
    }

    private static void assertJump(FactoryControllerGameTests.Fixture f, ServerPlayer viewer, LiveLineData.Line from,
                                   int node, LiveLineData.Line to, int peerNode) {
        var reply = LiveLineService.applyJump(viewer, new JumpRequest(from.id, node, to.id, peerNode));
        f.helper.assertTrue(to.id.equals(reply.lineId()) && f.owned.active() == to, "verified peer can be selected");
        f.helper.assertValueEqual(reply.focusedNode(), peerNode, "jump focuses the verified shared node");
    }

    private static void expect(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, Op op, int nodeOrEdge) {
        f.helper.assertValueEqual(LiveLineService.applyGraph(f.owner, new Request(line.id, op, nodeOrEdge, -1)).diagnostic(),
                "ok", op.name());
    }

    private static final class RestrictedViewer extends ServerPlayer {
        private final BlockPos denied;

        RestrictedViewer(FactoryControllerGameTests.Fixture f, BlockPos denied) {
            super(f.level.getServer(), f.level, f.owner.getGameProfile(), ClientInformation.createDefault());
            this.denied = denied;
        }

        @Override
        public boolean mayInteract(Level level, BlockPos pos) {
            return !pos.equals(denied) && super.mayInteract(level, pos);
        }
    }
}
