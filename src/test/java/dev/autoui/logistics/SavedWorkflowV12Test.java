package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.common.IOUtilities;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class SavedWorkflowV12Test {
    private static final UUID OWNER = new UUID(0, 182);
    private static final UUID PRIMARY = new UUID(0, 183), MEMBER = new UUID(0, 184);
    private static final UUID HOST = new UUID(0, 185);
    private static final BlockPos ANCHOR = new BlockPos(0, 64, 0);
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");
    private static final int START = 1_000_000_003, HELD = 1_200_000_009;
    private static final CanvasPosition POSITION = new CanvasPosition(4096, 257);

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void legacyStorageAndBlueprintCannotEnterTheCurrentFormat() {
        var data = new LiveLineData();
        data.registerController(HOST, OWNER, ANCHOR);
        var tag = data.save(new CompoundTag(), RegistryAccess.EMPTY);
        for (byte version : new byte[] {10, 11}) {
            tag.putInt("version", version);
            var reset = LiveLineData.load(tag, RegistryAccess.EMPTY);
            assertNull(reset.findController(HOST));
            assertTrue(reset.isDirty());
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] {version, 0, 0, 0, 0, 0, 0}));
        }
        var oldBlueprint = WorkflowBlueprint.decode("""
                {"schemaVersion":10,"nodes":[{"worldPos":[1,2,3]}],"edges":[]}
                """);
        assertEquals(WorkflowBlueprint.ErrorCode.LEGACY_VERSION, oldBlueprint.firstError().orElseThrow().code());
    }

    @Test
    void expandedRegistrarRoundTripsV12WithExactIdentitiesAndWorldIndexes(@TempDir Path dir) throws IOException {
        var data = new LiveLineData();
        var owner = data.registerController(HOST, OWNER, ANCHOR);
        var line = owner.active();
        owner.registrar.scope(line.id).createTag("stock");
        var draft = RegistrarPorts.EMPTY.with(4, DagGraph.Port.INPUT);
        for (int i = 1; i <= 1103; i++) {
            var pos = ANCHOR.offset((i - 1) % 33 - 16, 1 + (i - 1) / (33 * 33), (i - 1) / 33 % 33 - 16);
            var device = new RegistrarRegistry.Device(new UUID(1, i), i == 513 ? line.id : RegistrarRegistry.GLOBAL,
                    pos, Direction.WEST, BARREL, i == 1103, Map.of(line.id, List.of("stock")));
            owner.registrar.put(device.withPorts(line.id, draft));
        }
        var last = owner.registrar.device(new UUID(1, 1103));
        var binding = new DagLineState.Device(last.pos(), last.block(), last.id(), last.front(), true, true);
        line.installGraph(new DagLineState(new DagGraph(List.of(START), List.of(),
                List.of(new DagGraph.Port(START, MediaType.ITEM, 4, DagGraph.Port.INPUT))), Map.of(START, binding)));
        var path = dir.resolve("autoui_item_lines.dat");
        data.setDirty();
        data.save(path.toFile(), RegistryAccess.EMPTY);
        IOUtilities.waitUntilIOWorkerComplete();

        var saved = NbtIo.readCompressed(path, NbtAccounter.create(16L * 1024 * 1024)).getCompound("data");
        assertEquals(12, saved.getInt("version"));
        var restored = LiveLineData.load(saved, RegistryAccess.EMPTY);
        var host = restored.findController(HOST);
        assertEquals(OWNER, host.ownerId);
        assertSame(host, restored.controllerAt(ANCHOR));
        assertNull(restored.findController(OWNER));
        var registry = host.registrar;
        assertEquals(List.copyOf(owner.registrar.devices()), List.copyOf(registry.devices()));
        assertEquals(binding, host.active().dag.device(START, 0));
        assertTrue(host.active().dag.valid());
        assertEquals(1102, restored.registrar.activeCount());
        var live = registry.device(new UUID(1, 513));
        assertSame(live, registry.at(live.pos()).device());
        assertEquals(List.of(registry.at(live.pos())), restored.registrar.registrationsAt(live.pos()));
        assertNull(registry.at(last.pos()));
        assertTrue(restored.registrar.registrationsAt(last.pos()).isEmpty());
        assertTrue(restored.registrar.hasDevice(last.id()));
        assertEquals(saved, restored.save(new CompoundTag(), RegistryAccess.EMPTY));
        var other = restored.registerController(new UUID(0, 186), OWNER, ANCHOR.south()).registrar;
        assertEquals("occupied", other.rejection(last), "a different host cannot reuse the device ID");
    }

    @Test
    void diskReloadAndPortableExportKeepSparseIdsWhileEscrowFollowsTheOriginalEdge(@TempDir Path dir) throws IOException {
        var data = new LiveLineData();
        var owned = data.registerController(HOST, OWNER, ANCHOR);
        var line = owned.active();
        var nodes = IntStream.range(0, 500).mapToObj(i -> START + 11 * i).toList();
        var ports = nodes.stream().flatMap(id -> List.of(
                new DagGraph.Port(id, MediaType.ITEM, 4, DagGraph.Port.INPUT),
                new DagGraph.Port(id, MediaType.ITEM, 5, DagGraph.Port.OUTPUT)).stream()).toList();
        var edges = new ArrayList<DagGraph.Edge>();
        for (int i = 0; i < 38; i++) addEdge(edges, nodes.get(i), nodes.get(i + 1));
        for (int from = 39; from < 76; from++) {
            for (int to = 76; to < 102; to++) addEdge(edges, nodes.get(from), nodes.get(to));
        }
        var policies = Map.of(START, new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(13)));
        var layout = Map.of(START, POSITION);
        var originalGraph = new DagGraph(nodes, edges, ports, policies, layout, ExecutionProfile.DEFAULT);
        var devices = new HashMap<Integer, DagLineState.Device>();
        for (int i = 0; i < nodes.size(); i++) {
            var pos = ANCHOR.offset(i % 25 - 12, -4, i / 25 - 10);
            devices.put(nodes.get(i), new DagLineState.Device(pos, BARREL, i == 0 ? PRIMARY : null,
                    Direction.NORTH, false, false));
        }
        var member = new DagLineState.Device(new BlockPos(0, 61, 0), BARREL, MEMBER, Direction.EAST, false, false);
        var members = Map.of(START, Map.of(13, member));
        var draft = RegistrarPorts.fromGraph(ports.subList(0, 2));
        for (var binding : List.of(devices.get(START), member)) {
            owned.registrar.put(new RegistrarRegistry.Device(binding.deviceId(), line.id, binding.pos(), binding.frontFace(),
                    BARREL, false, Map.of()).withPorts(line.id, draft));
        }
        var scope = owned.registrar.scope(line.id);
        int array = scope.createArray("Registered array").id();
        scope.bindArray(array, START, BARREL);
        line.installGraph(new DagLineState(originalGraph, devices, members));
        line.dag.edge(HELD).pending = new ItemStack(Items.IRON_INGOT, 17);
        line.dag.edge(HELD).fault = "rejected";
        line.dag.edge(HELD).faultLocation(START, 13);
        var path = dir.resolve("autoui_item_lines.dat");
        data.setDirty();
        data.save(path.toFile(), RegistryAccess.EMPTY);
        IOUtilities.waitUntilIOWorkerComplete();
        var saved = NbtIo.readCompressed(path, NbtAccounter.create(16L * 1024 * 1024)).getCompound("data");
        assertEquals(12, saved.getInt("version"));
        var restored = LiveLineData.load(saved, RegistryAccess.EMPTY);
        var host = restored.findController(HOST);
        assertEquals(originalGraph, host.active().dag.graph);
        assertEquals(START, host.registrar.scope(line.id).array(array).node());
        assertEquals(MEMBER, host.active().dag.device(START, 13).deviceId());

        // Only the logical storage order changes. Escrow IDs in the saved data do not.
        var reversedPorts = IntStream.range(0, nodes.size())
                .mapToObj(i -> 2 * (nodes.size() - 1 - i)).flatMap(i -> ports.subList(i, i + 2).stream()).toList();
        var reversed = new DagGraph(nodes.reversed(), edges.reversed(), reversedPorts, policies, layout, ExecutionProfile.DEFAULT);
        var savedLine = saved.getList("controllers", Tag.TAG_COMPOUND).getCompound(0)
                .getList("lines", Tag.TAG_COMPOUND).getCompound(0);
        savedLine.getCompound("dag").putByteArray("logical", DagGraphCodec.encode(reversed));
        restored = LiveLineData.load(saved, RegistryAccess.EMPTY);
        var loaded = restored.findController(HOST).active();
        assertEquals(reversed, loaded.dag.graph);
        assertEquals(39, loaded.dag.graph.depth());
        assertEquals(500, loaded.dag.graph.nodes().size());
        assertEquals(1000, loaded.dag.graph.edges().size());
        assertEquals(499, loaded.dag.graph.nodeIndex(START));
        assertEquals(999, loaded.dag.graph.edgeIndex(HELD));
        assertEquals(17, loaded.pendingCount());
        assertEquals(START, loaded.dag.graph.edgeById(HELD).from());
        assertEquals(Items.IRON_INGOT, loaded.dag.edge(HELD).pending.getItem());
        assertEquals(13, loaded.dag.edge(HELD).telemetryFaultMember);
        assertTrue(loaded.dag.edge(loaded.dag.graph.edges().getFirst().id()).pending.isEmpty());
        assertFalse(loaded.running);

        var portable = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Sparse factory", loaded.dag.graph.nodes().stream().map(id ->
                new WorkflowBlueprint.NodeSpec(id, BARREL, loaded.dag.ports.get(id), false,
                        loaded.dag.graph.policy(id).mode(), id == START
                        ? List.of(new WorkflowBlueprint.MemberSpec(13, new BlockPos(0, 1, 0))) : List.of(),
                        loaded.dag.graph.position(id))).toList(), loaded.dag.graph.edges());
        var json = portable.toCompactJson();
        assertFalse(json.contains(PRIMARY.toString()));
        assertFalse(json.contains("iron_ingot"));
        var imported = WorkflowBlueprint.decode(json);
        assertTrue(imported.isSuccess(), () -> imported.errors().toString());
        assertEquals(reversed, imported.blueprint().graph());
        assertEquals(POSITION, imported.blueprint().pausedGraph().position(START));
        assertTrue(imported.blueprint().pausedGraph().edges().stream().noneMatch(DagGraph.Edge::enabled));
    }

    private static void addEdge(List<DagGraph.Edge> edges, int from, int to) {
        edges.add(new DagGraph.Edge(HELD + 7 * edges.size(), from, to, List.of(), true, DagGraph.NO_RELAY, MediaType.ITEM, 5, 4));
    }
}
