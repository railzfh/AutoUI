package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveLineDataTest {
    private static final UUID OWNER = new UUID(0, 1);
    private static final UUID CONTROLLER = new UUID(0, 10);

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void newAndReloadedLinesHaveAnEmptyGraphAndArePaused() {
        var original = new LiveLineData();
        assertNotNull(host(original).active().dag, "new lines must have a graph");
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        assertEquals(13, tag.getInt("version"));
        var reloaded = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = reloaded.find(CONTROLLER);
        assertEquals("line-1", line.id);
        assertTrue(line.dag.graph.nodes().isEmpty());
        assertTrue(line.dag.graph.edges().isEmpty());
        assertFalse(line.running || line.desiredRunning);
    }

    @Test
    void twoControllersWithTheSameOwnerReloadIndependentCanvasesAndGlobalPools() {
        var first = new UUID(0, 20);
        var second = new UUID(0, 21);
        var firstPos = BlockPos.ZERO;
        var secondPos = BlockPos.ZERO.east(2);
        var root = new CompoundTag();
        root.putInt("version", 12);
        var controllers = new ListTag();
        controllers.add(savedController(first, firstPos, "North"));
        controllers.add(savedController(second, secondPos, "South"));
        root.put("controllers", controllers);

        var restored = LiveLineData.load(root, RegistryAccess.EMPTY);
        var one = restored.findController(first);
        var two = restored.findController(second);
        assertNotNull(one, "the first physical controller must not disappear on load");
        assertNotNull(two, "sharing an owner must not collapse two controllers");
        assertEquals(firstPos, one.controllerPos);
        assertEquals(secondPos, two.controllerPos);
        assertEquals(OWNER, one.ownerId);
        assertEquals(OWNER, two.ownerId);
        assertSame(two, restored.controllerAt(secondPos));
        assertEquals("North", one.active().name);
        assertEquals("South", two.active().name);
        assertEquals(List.of("North"), List.copyOf(one.registrar.scope("GLOBAL").tags()));
        assertEquals(List.of("South"), List.copyOf(two.registrar.scope("GLOBAL").tags()));
        assertNull(restored.findController(OWNER), "the owner's player UUID never resolves a host");
        var next = LiveLineData.load(restored.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY);
        assertEquals("North", next.find(first).name);
        assertEquals("South", next.find(second).name);
    }

    private static CompoundTag savedController(UUID controller, BlockPos pos, String name) {
        var row = new CompoundTag();
        row.putUUID("controller_id", controller);
        row.putUUID("owner", OWNER);
        row.putLong("controller_pos", pos.asLong());
        var lines = new ListTag();
        var line = new CompoundTag();
        line.putString("id", "line-1");
        line.putString("name", name);
        DagLineStore.write(line, DagLineState.empty(), RegistryAccess.EMPTY);
        lines.add(line);
        row.put("lines", lines);
        var library = new RegistrarRegistry().library(controller);
        library.scope("GLOBAL").createTag(name);
        row.put("registrar", library.save());
        return row;
    }

    @Test
    void permissionSheetsRoundTripPerControllerEvenWhenAPersonHasDifferentRoles() {
        var original = new LiveLineData();
        var north = original.registerController(new UUID(0, 20), OWNER, BlockPos.ZERO);
        var south = original.registerController(new UUID(0, 21), new UUID(0, 2), BlockPos.ZERO.south());
        var operator = new UUID(0, 11);
        north.permissions = north.permissions.withExplicit(operator, ControllerRole.COLLABORATOR);
        south.permissions = south.permissions.withExplicit(operator, ControllerRole.VIEWER);
        var restored = LiveLineData.load(original.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY);

        var one = restored.findController(north.controllerId);
        var two = restored.findController(south.controllerId);
        assertEquals(ControllerRole.COLLABORATOR, one.permissions.explicitRoles().get(operator));
        assertEquals(ControllerRole.VIEWER, two.permissions.explicitRoles().get(operator));
        assertEquals(OWNER, one.ownerId);
        assertEquals(new UUID(0, 2), two.ownerId);
        assertFalse(one.registrar == two.registrar);
    }

    @Test
    void legacyTablesResetInsteadOfImportingSavedOwnersOrResumeIntent() {
        for (int version : new int[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}) {
            var root = new CompoundTag();
            if (version != 0) root.putInt("version", version);
            var player = new CompoundTag();
            player.putUUID("owner", OWNER);
            player.putLong("controller_pos", 1L);
            var line = new CompoundTag();
            line.putString("id", "line-6");
            line.putBoolean("auto_resume", true);
            line.putBoolean("desired_running", true);
            var lines = new ListTag();
            lines.add(line);
            player.put("lines", lines);
            var players = new ListTag();
            players.add(player);
            root.put("players", players);

            var reset = LiveLineData.load(root, RegistryAccess.EMPTY);
            assertTrue(reset.controllers().isEmpty());
            assertTrue(reset.isDirty(), "reset table must be rewritten on the next save");
            var rewritten = reset.save(new CompoundTag(), RegistryAccess.EMPTY);
            assertEquals(13, rewritten.getInt("version"));
            assertTrue(rewritten.getList("controllers", Tag.TAG_COMPOUND).isEmpty());
        }
    }

    @Test
    void fourMediaGraphPreservesChemicalSelectorsAndLayoutAcrossSaveWireAndBlueprint() {
        var data = new LiveLineData();
        var owned = host(data);
        var line = owned.active();
        var ports = new ArrayList<DagGraph.Port>();
        var edges = new ArrayList<DagGraph.Edge>();
        var types = List.of(MediaType.ITEM, MediaType.FLUID, MediaType.ENERGY, MediaType.CHEMICAL);
        var selectors = List.of("test:feedstock", "#test:byproducts");
        var chemical = EdgeFilter.decode(MediaType.CHEMICAL, new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST,
                EdgeFilter.ComponentMode.IGNORE_COMPONENTS, selectors), "", RegistryAccess.EMPTY);
        var threshold = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.PERCENT, 75);
        for (int node = 0; node < 2; node++) {
            for (var type : types) {
                for (int face = 0; face < 6; face++) ports.add(new DagGraph.Port(node, type, face, node == 0 ? 2 : 1));
            }
        }
        for (var type : types) {
            boolean isChemical = type == MediaType.CHEMICAL;
            edges.add(new DagGraph.Edge(edges.size(), 0, 1, List.of(), true, -1, type, 2, 3,
                    isChemical ? EdgeRole.OVERFLOW : EdgeRole.NORMAL, 0, isChemical ? threshold : ThresholdRule.NONE,
                    isChemical ? chemical : EdgeFilter.NONE));
        }
        var graph = new DagGraph(List.of(0, 1), edges, ports, Map.of(),
                Map.of(1, new CanvasPosition(2048, 800)), line.profile);
        var barrel = ResourceLocation.withDefaultNamespace("barrel");
        line.installGraph(new DagLineState(graph, Map.of(
                0, new DagLineState.Device(BlockPos.ZERO, barrel, Direction.NORTH, Direction.NORTH),
                1, new DagLineState.Device(BlockPos.ZERO.east(), barrel, Direction.SOUTH, Direction.SOUTH))));
        var tag = data.save(new CompoundTag(), RegistryAccess.EMPTY);
        assertEquals(13, savedLine(tag).getCompound("dag").getByteArray("logical")[0]);
        var restored = LiveLineData.load(tag, RegistryAccess.EMPTY).find(CONTROLLER);
        assertEquals(graph, restored.dag.graph);
        assertFalse(restored.running);

        var snapshot = new Snapshot(owned.selection(), false, true, BlockingReason.NONE, -1, -1,
                DagLineView.nodes(null, owned, line), DagLineView.edges(line), 0, RateSnapshot.EMPTY,
                owned.overview(0), line.profile, null, false, false, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Snapshot.CODEC.encode(buf, snapshot);
            var decoded = Snapshot.CODEC.decode(buf);
            assertEquals(snapshot, decoded);
            assertEquals(24, decoded.nodes().getFirst().ports().size());
            assertEquals(types, decoded.edges().stream().map(DagNetwork.EdgeView::type).toList());
            var exported = WorkflowBlueprint.fromSnapshot("Four media", decoded);
            var imported = WorkflowBlueprint.decode(exported.toCompactJson());
            assertTrue(imported.isSuccess(), () -> imported.errors().toString());
            assertEquals(graph, imported.blueprint().graph());
            var paused = imported.blueprint().pausedGraph().edges().getLast();
            assertFalse(paused.enabled());
            assertEquals(selectors, paused.filter().selection().selectors());
            assertEquals(threshold, paused.threshold());
        } finally {
            buf.release();
        }
    }

    @Test
    void malformedTransitIsPreservedButNeverBecomesDroppableItems() {
        var original = new LiveLineData();
        host(original);
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        savedLine(tag).putString("dag_transit", "invalid recovery data");
        var data = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = data.find(CONTROLLER);
        assertTrue(line.dag.graph.nodes().isEmpty());
        assertFalse(line.dag.valid(), "malformed recovery data quarantines the graph");
        assertEquals(0, line.pendingCount());
        assertTrue(line.hasPendingItems(), "unparseable data still blocks destructive edits");
        assertEquals("invalid recovery data", savedLine(data.save(new CompoundTag(), RegistryAccess.EMPTY)).getString("dag_transit"));
    }

    @Test
    void oversizedHeldStocksCannotWrapTheCountAndAllowDeletion() {
        var line = new LiveLineData.Line(1, "");
        line.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, Integer.MAX_VALUE);
        line.dag.edge(1).pending = new ItemStack(Items.GOLD_INGOT, 1);
        assertEquals(Integer.MAX_VALUE, line.pendingCount());
        assertTrue(line.hasPendingItems());
    }

    @Test
    void worldBindingRejectsDuplicatePositionsAndOverlongThreeDimensionalLinks() {
        var origin = new BlockPos(0, 64, 0);
        assertEquals(origin.east(128), twoPorts(origin, origin.east(128)).devices.get(1).pos());
        assertEquals(origin.east(128).south(), twoPorts(origin, origin.east(128).south()).devices.get(1).pos());
        assertEquals(origin.east(100).above(100), twoPorts(origin, origin.east(100).above(100)).devices.get(1).pos());
        for (var wrong : List.of(origin, origin.east(129), origin.above(129), origin.north(129))) {
            assertThrows(IllegalArgumentException.class, () -> twoPorts(origin, wrong));
        }
        assertThrows(IllegalArgumentException.class, () -> twoPorts(new BlockPos(Integer.MIN_VALUE, 64, 0),
                new BlockPos(Integer.MAX_VALUE, 64, 0)));
    }

    @Test
    void mediaLossSurvivesEvenIfSavedIntentIsInconsistent() {
        var original = new LiveLineData();
        var line = host(original).active();
        line.dag = twoPorts(BlockPos.ZERO, BlockPos.ZERO.east());
        line.autoResume = line.desiredRunning = true;
        line.dag.edge(7).fault = "lost";
        line.dag.edge(7).lost = 249;

        var reloaded = LiveLineData.load(original.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY).find(CONTROLLER);
        assertTrue(reloaded.autoResume);
        assertFalse(reloaded.running || reloaded.desiredRunning);
        assertEquals(7, reloaded.dag.lossEdge());
        assertEquals(249, reloaded.dag.edge(7).lost);
    }

    @Test
    void reloadPreservesThePolicyOfAClosedLoop() {
        var original = new LiveLineData();
        var line = host(original).active();
        line.dag = feedbackLoop();
        var saved = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        var loaded = LiveLineData.load(saved, RegistryAccess.EMPTY).find(CONTROLLER);

        assertEquals(line.dag.graph, loaded.dag.graph);
        assertEquals(EdgeRole.FEEDBACK, loaded.dag.graph.edges().getLast().role());
        assertEquals(3, loaded.dag.graph.edges().getLast().priority());
        assertEquals(new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.PERCENT, 70),
                loaded.dag.graph.edges().getLast().threshold());
        assertFalse(loaded.running || loaded.desiredRunning);
    }

    @Test
    void reloadPreservesHandoffAndEveryPhysicalMemberWithStableIds() {
        var original = new LiveLineData();
        var line = host(original).active();
        line.dag = arrayWithHandoff();
        line.autoResume = line.desiredRunning = true;

        var loaded = LiveLineData.load(original.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY).find(CONTROLLER);
        assertEquals(new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(9, 3)), loaded.dag.graph.policy(0));
        assertTrue(loaded.dag.graph.policy(1).handoff());
        assertEquals(line.dag.devices, loaded.dag.devices);
        assertEquals(line.dag.members, loaded.dag.members);
        assertTrue(loaded.autoResume && loaded.desiredRunning && !loaded.running);
    }

    @Test
    void malformedArrayBindingsAreQuarantinedAndNeverResume() {
        var original = new LiveLineData();
        var line = host(original).active();
        line.dag = arrayWithHandoff();
        line.autoResume = line.desiredRunning = true;
        var saved = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        for (String fault : List.of("missing", "duplicateId", "duplicatePos", "outOfWorld", "differentBlock", "invalidFace")) {
            var tampered = saved.copy();
            var graph = savedLine(tampered).getCompound("dag");
            var devices = graph.getList("devices", Tag.TAG_COMPOUND);
            var primary = devices.getCompound(0);
            var member = devices.getCompound(1);
            switch (fault) {
                case "missing" -> devices.remove(1);
                case "duplicateId" -> member.putInt("member", 0);
                case "duplicatePos" -> member.putLong("pos", primary.getLong("pos"));
                case "outOfWorld" -> member.putLong("pos", new BlockPos(30_000_000, 70, 0).asLong());
                case "differentBlock" -> member.putString("block", "minecraft:chest");
                case "invalidFace" -> member.putString("in", "inside");
                default -> throw new AssertionError(fault);
            }
            var data = LiveLineData.load(tampered, RegistryAccess.EMPTY);
            assertFalse(data.find(CONTROLLER).dag.valid(), fault);
            assertFalse(data.find(CONTROLLER).desiredRunning, fault);
            assertEquals(graph, savedLine(data.save(new CompoundTag(), RegistryAccess.EMPTY)).getCompound("dag"), fault);
        }
    }

    @Test
    void malformedSavedPolicyCannotRestartALineAndIsQuarantined() {
        var original = new LiveLineData();
        var line = host(original).active();
        line.dag = feedbackLoop();
        line.autoResume = line.desiredRunning = true;
        var saved = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        var graph = savedLine(saved).getCompound("dag");
        byte[] logical = graph.getByteArray("logical").clone();
        logical[logical.length - 15] = 4; // Invalid priority on the return edge, before the two empty tables.
        graph.putByteArray("logical", logical);

        var loaded = LiveLineData.load(saved, RegistryAccess.EMPTY);
        assertFalse(loaded.find(CONTROLLER).dag.valid());
        assertFalse(loaded.find(CONTROLLER).desiredRunning);
        var reencoded = savedLine(loaded.save(new CompoundTag(), RegistryAccess.EMPTY)).getCompound("dag");
        assertArrayEquals(logical, reencoded.getByteArray("logical"));
    }

    @Test
    void rejectingAPolicyThatClosesTheForwardGraphLeavesTheLiveLineUntouched() {
        var data = new LiveLineData();
        var line = host(data).active();
        var before = line.dag = feedbackLoop();
        line.running = line.desiredRunning = true;
        var request = new DagNetwork.Request(line.id, DagNetwork.Op.SET_POLICY, 8, -1, MediaType.ENERGY,
                -1, -1, EdgeRole.OVERFLOW, 2, ThresholdRule.NONE);

        var failure = assertThrows(IllegalArgumentException.class,
                () -> DagGraphEditing.edit(null, null, before, request, line.profile));
        assertTrue(failure.getMessage().startsWith("Cycle rejected"));
        assertTrue(line.running && line.desiredRunning);
        assertSame(before, line.dag);
        assertEquals(EdgeRole.FEEDBACK, line.dag.graph.edges().getLast().role());
    }

    @Test
    void policyEditsDoNotEraseOtherEdgeFields() {
        var filter = List.of("minecraft:iron_ingot");
        var graph = new DagGraph(List.of(0, 1, 2),
                List.of(new DagGraph.Edge(7, 0, 1, filter, false, 2, MediaType.ITEM, 5, 4)),
                List.of(new DagGraph.Port(0, MediaType.ITEM, 5), new DagGraph.Port(1, MediaType.ITEM, 4)));
        var chest = ResourceLocation.withDefaultNamespace("chest");
        var before = new DagLineState(graph, Map.of(
                0, new DagLineState.Device(BlockPos.ZERO, chest, Direction.EAST, Direction.EAST),
                1, new DagLineState.Device(BlockPos.ZERO.east(), chest, Direction.WEST, Direction.WEST),
                2, new DagLineState.Device(BlockPos.ZERO.north(), StockRelay.BLOCK.getId(), Direction.NORTH, Direction.NORTH)));
        before.edge(7).fault = "rejected";
        var threshold = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 200);
        var line = new LiveLineData.Line(1, "");
        line.dag = before;
        var edit = new DagNetwork.Request(line.id, DagNetwork.Op.SET_POLICY, 7, -1, MediaType.ENERGY,
                -1, -1, EdgeRole.OVERFLOW, 2, threshold);
        var candidate = DagGraphEditing.edit(null, null, before, edit, line.profile);

        assertEquals(new DagGraph.Edge(7, 0, 1, filter, false, 2, MediaType.ITEM,
                5, 4, EdgeRole.OVERFLOW, 2, threshold), candidate.graph.edges().getFirst());
        assertEquals(before.devices, candidate.devices);
        assertEquals("rejected", candidate.edge(7).fault);
        assertEquals(EdgeRole.NORMAL, before.graph.edges().getFirst().role());
    }

    private static DagLineState feedbackLoop() {
        var state = twoPorts(BlockPos.ZERO, BlockPos.ZERO.east());
        var returnEdge = new DagGraph.Edge(8, 1, 0, List.of(), true, DagGraph.NO_RELAY, MediaType.ENERGY,
                Direction.WEST.ordinal(), Direction.EAST.ordinal(), EdgeRole.FEEDBACK, 3,
                new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.PERCENT, 70));
        return new DagLineState(new DagGraph(state.graph.nodes(), List.of(state.graph.edges().getFirst(), returnEdge),
                state.graph.ports()), state.devices);
    }

    private static DagLineState arrayWithHandoff() {
        var state = twoPorts(new BlockPos(0, 70, 0), new BlockPos(4, 70, 0));
        var graph = new DagGraph(state.graph.nodes(), state.graph.edges(), state.graph.ports(), Map.of(
                0, new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(9, 3)),
                1, new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of())), ExecutionProfile.DEFAULT);
        var primary = state.devices.get(0);
        return new DagLineState(graph, state.devices, Map.of(0, Map.of(
                9, new DagLineState.Device(primary.pos().north(2), primary.block(), primary.input(), primary.output()),
                3, new DagLineState.Device(primary.pos().above(), primary.block(), primary.input(), primary.output()))));
    }

    private static DagLineState twoPorts(BlockPos from, BlockPos to) {
        var type = MediaType.ENERGY;
        var graph = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(7, 0, 1, List.of(), true, DagGraph.NO_RELAY,
                type, Direction.EAST.ordinal(), Direction.WEST.ordinal())),
                List.of(new DagGraph.Port(0, type, Direction.EAST.ordinal()), new DagGraph.Port(1, type, Direction.WEST.ordinal())));
        var block = ResourceLocation.withDefaultNamespace("iron_block");
        return new DagLineState(graph, Map.of(0, new DagLineState.Device(from, block, Direction.EAST, Direction.EAST),
                1, new DagLineState.Device(to, block, Direction.WEST, Direction.WEST)));
    }

    private static CompoundTag savedLine(CompoundTag root) {
        return root.getList("controllers", Tag.TAG_COMPOUND).getCompound(0).getList("lines", Tag.TAG_COMPOUND).getCompound(0);
    }

    private static LiveLineData.PlayerLines host(LiveLineData data) {
        return data.registerController(CONTROLLER, OWNER, new BlockPos(0, 64, 0));
    }
}
