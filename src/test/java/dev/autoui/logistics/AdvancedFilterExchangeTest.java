package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.InventoryFilterSample;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.LiveLineProtocolTest.HOST;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class AdvancedFilterExchangeTest {
    @BeforeAll
    static void bootstrap() { ItemHandlerAcceptanceTest.bootstrapItems(); }

    @Test
    void graphSnapshotAndPortableBlueprintPreserveExactRuleWhenPaused() {
        var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper"));
        var filter = EdgeFilter.create(ITEM, selection, DataComponentPatch.builder().set(DataComponents.DAMAGE, 2).build(),
                RegistryAccess.EMPTY);
        var nodes = List.of(node(0), node(1));
        var edge = new DagNetwork.EdgeView(0, 0, 1, List.of(), true, -1, "waiting", 0, ITEM, 2, 2,
                EdgeRole.NORMAL, 0, ThresholdRule.NONE, filter);
        var reply = new DagNetwork.Reply("line-1", false, nodes, List.of(edge), "ok");
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DagNetwork.Reply.CODEC.encode(buf, reply);
            assertEquals(reply, DagNetwork.Reply.CODEC.decode(buf));
        } finally {
            buf.release();
        }

        var specs = nodes.stream().map(node -> new WorkflowBlueprint.NodeSpec(node.id(), node.block(), node.ports())).toList();
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Filtered", specs, reply.graph().edges());
        var imported = WorkflowBlueprint.decode(blueprint.toCompactJson(), RegistryAccess.EMPTY);
        assertTrue(imported.isSuccess(), () -> imported.errors().toString());
        var paused = imported.blueprint().pausedGraph().edges().getFirst();
        assertFalse(paused.enabled());
        assertEquals(filter, paused.filter());
        var corrupted = blueprint.toCompactJson().replace(filter.encodedComponents(), "AA==");
        assertEquals(WorkflowBlueprint.ErrorCode.INVALID_EDGE, WorkflowBlueprint.decode(corrupted).errors().getFirst().code());
    }

    @Test
    void namespaceAndVetoSurviveEditSnapshotAndPortableBlueprint() {
        var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("@minecraft", "!@gtceu"));
        var patch = DataComponentPatch.builder().set(DataComponents.DAMAGE, 2).build();
        var filter = EdgeFilter.create(ITEM, selection, patch, RegistryAccess.EMPTY);
        var nodes = List.of(node(0), node(1));
        var edge = new DagNetwork.EdgeView(0, 0, 1, List.of(), true, -1, "waiting", 0, ITEM, 2, 2,
                EdgeRole.NORMAL, 0, ThresholdRule.NONE, filter);
        var reply = new DagNetwork.Reply("line-1", false, nodes, List.of(edge), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, UUID.randomUUID());
        var source = new InventoryFilterSample.Source(12, -1, ResourceLocation.withDefaultNamespace("paper"), "0".repeat(64));
        var edit = new DagFilterNetwork.Request(HOST, UUID.randomUUID(), reply.lineId(), 0, ITEM, reply.revision(),
                selection, false, source);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DagNetwork.Reply.CODEC.encode(buf, reply);
            assertEquals(reply, DagNetwork.Reply.CODEC.decode(buf));
            buf.clear();
            DagFilterNetwork.Request.CODEC.encode(buf, edit);
            assertEquals(edit, DagFilterNetwork.Request.CODEC.decode(buf));
            int selectionBytes = 3 + selection.selectors().stream().mapToInt(value -> Short.BYTES + value.length()).sum();
            buf.setByte(buf.writerIndex() - selectionBytes, DENYLIST.ordinal());
            buf.readerIndex(0);
            assertThrows(DecoderException.class, () -> DagFilterNetwork.Request.CODEC.decode(buf));
        } finally {
            buf.release();
        }

        var specs = nodes.stream().map(node -> new WorkflowBlueprint.NodeSpec(node.id(), node.block(), node.ports())).toList();
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Namespace", specs, reply.graph().edges());
        var json = blueprint.toCompactJson();
        var imported = WorkflowBlueprint.decode(json, RegistryAccess.EMPTY);
        assertTrue(imported.isSuccess(), () -> imported.errors().toString());
        var paused = imported.blueprint().pausedGraph().edges().getFirst();
        assertFalse(paused.enabled());
        assertEquals(filter, paused.filter());
        assertEquals(WorkflowBlueprint.ErrorCode.INVALID_EDGE,
                WorkflowBlueprint.decode(json.replace("\"@minecraft\",", "")).errors().getFirst().code());
    }

    @Test
    void editPacketHasNoPatchPayloadAndRejectsTrailingBytesAndFe() {
        var selection = new Selection(DENYLIST, IGNORE_COMPONENTS, List.of("minecraft:water"));
        var edit = new DagFilterNetwork.Request(HOST, UUID.randomUUID(), "line-2", 12, FLUID, UUID.randomUUID(), selection, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DagFilterNetwork.Request.CODEC.encode(buf, edit);
            assertEquals(edit, DagFilterNetwork.Request.CODEC.decode(buf));
            buf.clear();
            DagFilterNetwork.Request.CODEC.encode(buf, edit);
            buf.writeBoolean(true);
            assertThrows(DecoderException.class, () -> DagFilterNetwork.Request.CODEC.decode(buf));
            buf.clear();
            assertThrows(IllegalArgumentException.class, () -> DagFilterNetwork.Request.CODEC.encode(buf,
                    new DagFilterNetwork.Request(HOST, edit.id(), edit.line(), 12, ENERGY, edit.expected(), selection, false)));
        } finally {
            buf.release();
        }
    }

    @Test
    void inventorySampleRoundTripsOnlyForExactItemOrFluidRules() {
        var selection = new Selection(DENYLIST, EXACT_COMPONENTS, List.of("minecraft:water"));
        var source = new InventoryFilterSample.Source(34, 7, ResourceLocation.withDefaultNamespace("water"), "0".repeat(64));
        var edit = new DagFilterNetwork.Request(HOST, UUID.randomUUID(), "line-2", 12, FLUID, UUID.randomUUID(), selection, false, source);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DagFilterNetwork.Request.CODEC.encode(buf, edit);
            assertEquals(edit, DagFilterNetwork.Request.CODEC.decode(buf));
            buf.clear();
            assertThrows(IllegalArgumentException.class, () -> DagFilterNetwork.Request.CODEC.encode(buf,
                    new DagFilterNetwork.Request(HOST, edit.id(), edit.line(), 12, ITEM, edit.expected(), selection, false, source)));
            assertThrows(IllegalArgumentException.class, () -> DagFilterNetwork.Request.CODEC.encode(buf,
                    new DagFilterNetwork.Request(HOST, edit.id(), edit.line(), 12, FLUID, edit.expected(), Selection.EMPTY, false, source)));
            assertThrows(IllegalArgumentException.class, () -> DagFilterNetwork.Request.CODEC.encode(buf,
                    new DagFilterNetwork.Request(HOST, edit.id(), edit.line(), 12, FLUID, edit.expected(), selection, true, source)));
        } finally {
            buf.release();
        }
    }

    private static DagNetwork.NodeView node(int id) {
        return new DagNetwork.NodeView(id, "Chest", new BlockPos(id, 0, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.NORTH, Direction.NORTH, List.of(new DagGraph.Port(id, ITEM, 2)));
    }
}
