package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void newAndReloadedLinesHaveAnEmptyGraphAndArePaused() {
        var original = new LiveLineData();
        assertNotNull(original.editLines(OWNER).active().dag, "new lines must have a graph");
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        assertEquals(6, tag.getInt("version"));
        var reloaded = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = reloaded.find(OWNER);
        assertEquals("line-1", line.id);
        assertTrue(line.dag.graph.nodes().isEmpty());
        assertTrue(line.dag.graph.edges().isEmpty());
        assertFalse(line.running || line.desiredRunning);
    }

    @Test
    void unsupportedTablesResetInsteadOfImportingSavedOwnersOrResumeIntent() {
        for (int version : new int[] {0, 1, 2, 3, 4, 5, 7}) {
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
            assertNull(reset.findLines(OWNER));
            assertTrue(reset.isDirty(), "reset table must be rewritten on the next save");
            assertTrue(reset.save(new CompoundTag(), RegistryAccess.EMPTY).getList("players", Tag.TAG_COMPOUND).isEmpty());
        }
    }

    @Test
    void malformedTransitIsPreservedButNeverBecomesDroppableItems() {
        var original = new LiveLineData();
        original.editLines(OWNER);
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        savedLine(tag).putString("dag_transit", "invalid recovery data");
        var data = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = data.find(OWNER);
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
        for (var wrong : List.of(origin, origin.east(129), origin.east(128).south(), origin.east(100).above(100))) {
            assertThrows(IllegalArgumentException.class, () -> twoPorts(origin, wrong));
        }
        assertThrows(IllegalArgumentException.class, () -> twoPorts(new BlockPos(Integer.MIN_VALUE, 64, 0),
                new BlockPos(Integer.MAX_VALUE, 64, 0)));
    }

    @Test
    void mediaLossSurvivesEvenIfSavedIntentIsInconsistent() {
        var original = new LiveLineData();
        var line = original.editLines(OWNER).active();
        line.dag = twoPorts(BlockPos.ZERO, BlockPos.ZERO.east());
        line.autoResume = line.desiredRunning = true;
        line.dag.edge(7).fault = "lost";
        line.dag.edge(7).lost = 249;

        var reloaded = LiveLineData.load(original.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY).find(OWNER);
        assertTrue(reloaded.autoResume);
        assertFalse(reloaded.running || reloaded.desiredRunning);
        assertEquals(7, reloaded.dag.lossEdge());
        assertEquals(249, reloaded.dag.edge(7).lost);
    }

    @Test
    void reloadPreservesThePolicyOfAClosedLoop() {
        var original = new LiveLineData();
        var line = original.editLines(OWNER).active();
        line.dag = feedbackLoop();
        var saved = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        var loaded = LiveLineData.load(saved, RegistryAccess.EMPTY).find(OWNER);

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
        var line = original.editLines(OWNER).active();
        line.dag = arrayWithHandoff();
        line.autoResume = line.desiredRunning = true;

        var loaded = LiveLineData.load(original.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY).find(OWNER);
        assertEquals(new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(9, 3)), loaded.dag.graph.policy(0));
        assertTrue(loaded.dag.graph.policy(1).handoff());
        assertEquals(line.dag.devices, loaded.dag.devices);
        assertEquals(line.dag.members, loaded.dag.members);
        assertTrue(loaded.autoResume && loaded.desiredRunning && !loaded.running);
    }

    @Test
    void malformedArrayBindingsAreQuarantinedAndNeverResume() {
        var original = new LiveLineData();
        var line = original.editLines(OWNER).active();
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
            assertFalse(data.find(OWNER).dag.valid(), fault);
            assertFalse(data.find(OWNER).desiredRunning, fault);
            assertEquals(graph, savedLine(data.save(new CompoundTag(), RegistryAccess.EMPTY)).getCompound("dag"), fault);
        }
    }

    @Test
    void malformedV6PolicyCannotRestartALineAndIsQuarantined() {
        var original = new LiveLineData();
        var line = original.editLines(OWNER).active();
        line.dag = feedbackLoop();
        line.autoResume = line.desiredRunning = true;
        var saved = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        var graph = savedLine(saved).getCompound("dag");
        byte[] logical = graph.getByteArray("logical").clone();
        logical[logical.length - 8] = 4; // Invalid priority on the return edge, before the empty node-policy table.
        graph.putByteArray("logical", logical);

        var loaded = LiveLineData.load(saved, RegistryAccess.EMPTY);
        assertFalse(loaded.find(OWNER).dag.valid());
        assertFalse(loaded.find(OWNER).desiredRunning);
        var reencoded = savedLine(loaded.save(new CompoundTag(), RegistryAccess.EMPTY)).getCompound("dag");
        assertArrayEquals(logical, reencoded.getByteArray("logical"));
    }

    @Test
    void rejectingAPolicyThatClosesTheForwardGraphLeavesTheLiveLineUntouched() {
        var data = new LiveLineData();
        var line = data.editLines(OWNER).active();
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
    void policyAndFilterEditsDoNotEraseOtherEdgeFields() {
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

        var cleared = DagGraphEditing.edit(null, null, candidate,
                new DagNetwork.Request(line.id, DagNetwork.Op.CLEAR_FILTER, 7, -1), line.profile);
        assertEquals(new DagGraph.Edge(7, 0, 1, List.of(), false, 2, MediaType.ITEM,
                5, 4, EdgeRole.OVERFLOW, 2, threshold), cleared.graph.edges().getFirst());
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
        return root.getList("players", Tag.TAG_COMPOUND).getCompound(0).getList("lines", Tag.TAG_COMPOUND).getCompound(0);
    }
}
