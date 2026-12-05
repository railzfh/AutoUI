package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.common.IOUtilities;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class Wave25MigrationTest {
    // Fixtures emitted by the Wave 25 production JAR, source 659b0a9, release SHA-256:
    // 3FB99856D6196AF464CF6E200E0484CA21BD3712AEA1E579A7F702718A59EF22.
    private static final UUID HOST = new UUID(0, 100), OWNER = new UUID(0, 101), COLLABORATOR = new UUID(0, 102);
    private static final UUID PRIMARY = new UUID(0, 103), MEMBER = new UUID(0, 104), DRAFT = new UUID(0, 105);
    private static final BlockPos ANCHOR = new BlockPos(-20, 72, 30);
    private static final SavedData.Factory<LiveLineData> FACTORY = new SavedData.Factory<>(LiveLineData::new, LiveLineData::load);

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void releaseSaveMigratesOnSaveAndReopensWithItsProgramAndEscrowIntact(@TempDir Path world) throws IOException {
        var dataDir = Files.createDirectory(world.resolve("data"));
        var path = dataDir.resolve(LiveLineData.FILE_ID + ".dat");
        try (var fixture = fixture("wave25-saved-data.dat")) {
            Files.copy(fixture, path);
        }
        var original = readTable(path);
        assertEquals(12, original.getInt("version"));
        assertEquals(12, logical(activeLine(original))[0]);

        var storage = storage(dataDir);
        var migrated = storage.computeIfAbsent(FACTORY, LiveLineData.FILE_ID);
        assertReleaseState(migrated);
        assertTrue(migrated.isDirty(), "the next save upgrades even an otherwise idle world");
        storage.save();
        IOUtilities.waitUntilIOWorkerComplete();

        var saved = readTable(path);
        assertEquals(13, saved.getInt("version"));
        assertEquals(13, logical(activeLine(saved))[0]);
        var expectedGraph = logical(activeLine(original)).clone();
        expectedGraph[0] = 13;
        assertArrayEquals(expectedGraph, logical(activeLine(saved)), "migration only changes the binary graph version");
        assertEquals(activeLine(original).getList("dag_transit", Tag.TAG_COMPOUND),
                activeLine(saved).getList("dag_transit", Tag.TAG_COMPOUND));
        var oldRegistrar = hostRow(original).getCompound("registrar");
        var newRegistrar = hostRow(saved).getCompound("registrar");
        assertEquals(oldRegistrar.get("devices"), newRegistrar.get("devices"));
        assertEquals(oldRegistrar.get("config"), newRegistrar.get("config"));
        assertEquals(oldRegistrar.getCompound("scopes").get("line-2"), newRegistrar.getCompound("scopes").get("line-2"));
        assertEquals(3, hostRow(saved).getLong("next_id"));

        var reopened = storage(dataDir).computeIfAbsent(FACTORY, LiveLineData.FILE_ID);
        assertNotSame(migrated, reopened);
        assertFalse(reopened.isDirty(), "already upgraded worlds do not need another migration");
        assertReleaseState(reopened);
    }

    @Test
    void releaseBlueprintNormalizesToV13WithoutGainingPhysicalBindings() throws IOException {
        try (var fixture = fixture("wave25-blueprint.json")) {
            var decoded = WorkflowBlueprint.decode(new String(fixture.readAllBytes(), StandardCharsets.UTF_8));
            assertTrue(decoded.isSuccess(), () -> decoded.errors().toString());
            var blueprint = decoded.blueprint();
            assertEquals(13, blueprint.schemaVersion());
            var json = blueprint.toGsonObject();
            assertEquals(13, json.get("schemaVersion").getAsInt());
            assertEquals(blueprint, WorkflowBlueprint.fromGsonObject(json).blueprint());
            assertFalse(blueprint.toCompactJson().contains("W25-091"));
            assertFalse(blueprint.toCompactJson().contains(PRIMARY.toString()));
            assertEquals(new BlockPos(0, 0, 2), blueprint.nodes().getFirst().members().getFirst().offset());
            assertEquals(new CanvasPosition(700, 4000), blueprint.graph().position(77));
            assertEquals(List.of(EdgeRole.OVERFLOW, EdgeRole.FEEDBACK), blueprint.edges().stream().map(DagGraph.Edge::role).toList());
            assertTrue(blueprint.edges().getFirst().filter().selection().isExact());
            assertTrue(blueprint.edges().getFirst().enabled());
            assertTrue(blueprint.pausedGraph().edges().stream().noneMatch(DagGraph.Edge::enabled));
        }
    }

    @Test
    void incompatibleTablesStayInactiveAndTheOriginalWorldFileIsNotRewritten(@TempDir Path world) throws IOException {
        var dataDir = Files.createDirectory(world.resolve("data"));
        var path = dataDir.resolve(LiveLineData.FILE_ID + ".dat");
        for (var version : List.of(IntTag.valueOf(14), LongTag.valueOf(14))) {
            CompoundTag disk;
            try (var fixture = fixture("wave25-saved-data.dat")) {
                disk = NbtIo.readCompressed(fixture, NbtAccounter.unlimitedHeap());
            }
            var future = disk.getCompound("data");
            future.put("version", version);
            var extension = new CompoundTag();
            extension.putByteArray("opaque", new byte[] {8, 17, 6});
            future.put("future_state", extension);
            disk.putString("future_envelope_metadata", "must survive");
            NbtIo.writeCompressed(disk, path);
            var bytes = Files.readAllBytes(path);

            var storage = storage(dataDir);
            var quarantined = storage.computeIfAbsent(FACTORY, LiveLineData.FILE_ID);
            var registration = quarantined.registerController(HOST, OWNER, ANCHOR);
            quarantined.setDirty();
            storage.save();
            IOUtilities.waitUntilIOWorkerComplete();

            assertArrayEquals(bytes, Files.readAllBytes(path), "the original file must survive the real storage save path");
            assertNull(registration, "an unknown table must not accept a replacement host");
            assertTrue(quarantined.controllers().isEmpty());
            assertFalse(quarantined.isDirty());
            assertSame(quarantined, storage.computeIfAbsent(FACTORY, LiveLineData.FILE_ID));
            assertEquals(future, quarantined.save(new CompoundTag(), RegistryAccess.EMPTY));
        }
    }

    private static void assertReleaseState(LiveLineData data) {
        var host = data.findController(HOST);
        assertNotNull(host, "v12 controller data must not reset");
        assertSame(host, data.controllerAt(ANCHOR));
        assertEquals(OWNER, host.ownerId);
        assertEquals(ControllerRole.COLLABORATOR, host.permissions.explicitRoles().get(COLLABORATOR));
        assertEquals(ControllerRole.VIEWER, host.permissions.teamRole());
        assertEquals("Staging", host.byId("line-1").name);
        assertEquals(2, host.size());
        var line = host.active();
        assertEquals("line-2", line.id);
        assertEquals("Wave 25 Foundry", line.name);
        assertTrue(line.autoResume && line.desiredRunning);
        assertFalse(line.running, "the regular start path must first revalidate the world");
        assertTrue(line.dag.valid());
        var graph = line.dag.graph;
        assertEquals(List.of(42, 77), graph.nodes());
        assertEquals(List.of(91, 67), graph.edges().stream().map(DagGraph.Edge::id).toList());
        assertEquals(EdgeRole.OVERFLOW, graph.edgeById(91).role());
        assertEquals(EdgeRole.FEEDBACK, graph.edgeById(67).role());
        assertTrue(graph.edgeById(91).enabled());
        assertFalse(graph.edgeById(67).enabled());
        assertEquals(new CanvasPosition(3200, 100), graph.position(42));
        assertEquals(List.of(15), graph.policy(42).members());
        assertEquals(ParallelDispatchMode.PRIORITY_FILL, graph.policy(42).mode());
        assertEquals(PRIMARY, line.dag.device(42, 0).deviceId());
        var member = line.dag.device(42, 15);
        assertEquals(MEMBER, member.deviceId());
        assertEquals(ANCHOR.east().south(2), member.pos());
        assertEquals(Direction.EAST, member.frontFace());
        assertEquals("Feeders", host.registrar.scope(line.id).atNode(42).name());
        var draft = host.registrar.device(DRAFT);
        assertEquals(RegistrarRegistry.GLOBAL, draft.scope());
        assertEquals(RegistrarPorts.EMPTY.with(5, DagGraph.Port.OUTPUT), draft.ports("line-1"));
        assertEquals(RegistrarPorts.EMPTY.with(4, DagGraph.Port.INPUT), draft.ports("line-2"));
        var transit = line.dag.edge(91);
        assertEquals(7, line.pendingCount());
        assertEquals(Items.IRON_INGOT, transit.pending.getItem());
        assertEquals("Wave 25 escrow", transit.pending.getHoverName().getString());
        assertEquals("W25-091", transit.pending.get(DataComponents.CUSTOM_DATA).copyTag().getString("lot"));
        assertEquals("rejected", transit.fault);
        assertEquals(42, transit.telemetryFaultNode);
        assertEquals(15, transit.telemetryFaultMember);
    }

    private static InputStream fixture(String name) {
        return Objects.requireNonNull(Wave25MigrationTest.class.getResourceAsStream("wave25/" + name), name);
    }

    private static DimensionDataStorage storage(Path dataDir) {
        return new DimensionDataStorage(dataDir.toFile(), DataFixers.getDataFixer(), RegistryAccess.EMPTY);
    }

    private static CompoundTag readTable(Path path) throws IOException {
        return NbtIo.readCompressed(path, NbtAccounter.unlimitedHeap()).getCompound("data");
    }

    private static CompoundTag hostRow(CompoundTag table) {
        return table.getList("controllers", Tag.TAG_COMPOUND).getCompound(0);
    }

    private static CompoundTag activeLine(CompoundTag table) {
        var host = hostRow(table);
        return host.getList("lines", Tag.TAG_COMPOUND).getCompound(host.getInt("active_index"));
    }

    private static byte[] logical(CompoundTag line) {
        return line.getCompound("dag").getByteArray("logical");
    }
}
