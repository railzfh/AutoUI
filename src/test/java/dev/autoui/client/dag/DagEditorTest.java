package dev.autoui.client.dag;

import dev.autoui.client.UiTheme.Color;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagEditorTest {
    @Test
    void wireFaceLabelsUseTheRelativeProtocolCodes() {
        var order = List.of("front", "back", "left", "right", "up", "down");
        for (int face = 0; face < order.size(); face++) {
            var contents = (TranslatableContents) DagText.side(face).getContents();
            assertEquals("autoui.dag.face." + order.get(face), contents.getKey());
        }
    }

    @Test
    void registeredDevicesCannotUseGraphRemovalAndFurnaceTopCannotStartAnOutputLink() {
        var editor = new DagEditor("line-2");
        var furnace = new NodeView(0, "Furnace", new BlockPos(0, 64, 0), ResourceLocation.withDefaultNamespace("furnace"),
                Direction.UP, Direction.DOWN, List.of(new Port(0, MediaType.ITEM, RelativeFace.UP.code())), false,
                ParallelDispatchMode.ROUND_ROBIN, List.of(new MemberView(0, new BlockPos(0, 64, 0), "healthy",
                UUID.fromString("6f423bf9-a83c-45bf-9e4e-6ee32ab98daa"), Direction.NORTH, false)), List.of());
        var relay = node(9, "autoui:stock_relay");
        editor.receive(new Reply("line-2", false, List.of(furnace, node(1, "minecraft:barrel"), relay), List.of(), "ok"));
        editor.layer(DagLayer.ITEM);
        editor.pickNode(0);
        assertNull(editor.request(Op.REMOVE_NODE));
        assertFalse(editor.begin(DagEditor.Mode.EDGE_TARGET));
        editor.layer(DagLayer.ALL);
        assertNull(editor.request(Op.REMOVE_NODE), "bound devices detach through registrar, not generic graph removal");
        editor.pickNode(relay.id());
        assertEquals(new Request("line-2", Op.REMOVE_NODE, 9, -1), editor.request(Op.REMOVE_NODE));
    }

    private static final List<NodeView> NODES = List.of(
            node(8, "minecraft:chest"), node(1, "minecraft:barrel"), node(3, "minecraft:chest"),
            node(4, "minecraft:chest"), node(9, "autoui:stock_relay"));
    private static final EdgeView EDGE = new EdgeView(23, 8, 1, List.of("minecraft:iron_ingot"), true, 9, "running", 2);

    @Test
    void quickConnectSendsOneScopedRequestAndWaitsForTheServerEdges() {
        var editor = new DagEditor("line-2");
        assertEquals(new Request("line-2", Op.READ, -1, -1), editor.request(Op.READ));
        assertNull(editor.request(Op.ADD_NODE), "no edits before the first matching snapshot");
        assertNull(editor.request(Op.QUICK_CONNECT));
        var devices = List.of(NODES.get(2), NODES.getFirst(), NODES.get(1));
        editor.receive(new Reply("line-2", false, devices, List.of(), "ok"));
        assertEquals(new Request("line-2", Op.QUICK_CONNECT, -1, -1), editor.request(Op.QUICK_CONNECT));
        assertTrue(editor.snapshot().edges().isEmpty(), "wait for both server edges, never show an optimistic link");
        editor.receive(new Reply("line-2", false, devices, List.of(EDGE), "ok"));
        assertNull(editor.request(Op.QUICK_CONNECT), "quick connect is only for unwired graphs");
    }

    @Test
    void quickConnectNeedsExactlyThreeNonRelayDevicesAndAMatchingReply() {
        var editor = new DagEditor("line-2");
        for (var nodes : List.of(NODES.subList(0, 2), NODES.subList(0, 4),
                List.of(NODES.getFirst(), NODES.get(1), NODES.getLast()))) {
            editor.receive(new Reply("line-2", false, nodes, List.of(), "ok"));
            assertNull(editor.request(Op.QUICK_CONNECT));
        }
        editor.receive(new Reply("line-3", false, NODES.subList(0, 3), List.of(), "ok"));
        assertNull(editor.request(Op.QUICK_CONNECT));
    }

    @Test
    void connectsUsingLogicalNodeIdsInsteadOfArrayIndices() {
        var editor = new DagEditor("line-2");
        editor.receive(reply(List.of(), "ok"));
        assertNull(editor.pickNode(8));
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        assertNull(editor.pickNode(8));
        assertNull(editor.pickNode(1), "a single face must still allow the role to be chosen before sending");
        assertEquals(DagEditor.Mode.EDGE_CONFIRM, editor.mode());
        assertEquals(new Request("line-2", Op.ADD_EDGE, 8, 1, MediaType.ITEM, 1, 1), editor.confirmEdge());
        assertTrue(editor.snapshot().edges().isEmpty(), "no optimistic edge is added");
    }

    @Test
    void multiFaceLinkRequiresExplicitConfirmationAndSendsBothChosenFaces() {
        var editor = new DagEditor("line-2");
        var from = fluidDevice(5, 0, 2);
        var to = fluidDevice(7, 1, 4);
        editor.receive(new Reply("line-2", false, List.of(from, to, NODES.getFirst()), List.of(), "ok"));
        editor.layer(DagLayer.FLUID);
        assertNull(editor.pickNode(8));
        assertNull(editor.node());
        editor.pickNode(5);
        editor.cycleFace(true, 1);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        assertNull(editor.pickNode(8), "an item-only device cannot be a fluid target");
        assertNull(editor.pickNode(7), "multiple destination faces require confirmation");
        assertEquals(DagEditor.Mode.EDGE_CONFIRM, editor.mode());
        editor.cycleFace(false, 1);
        assertEquals(new Request("line-2", Op.ADD_EDGE, 5, 7, MediaType.FLUID, 2, 4), editor.confirmEdge());
        assertTrue(editor.snapshot().edges().isEmpty(), "the server is authoritative");
    }

    @Test
    void closesALoopBySendingFeedbackInTheFirstAddRequest() {
        var editor = new DagEditor("line-2");
        editor.receive(reply(List.of(EDGE), "ok"));
        editor.pickNode(1);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        assertNull(editor.pickNode(8));
        editor.cyclePolicyRole();
        editor.policy().cyclePriority();
        editor.policy().cycleMode();
        editor.policy().adjust(-1);

        var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 49);
        assertEquals(new Request("line-2", Op.ADD_EDGE, 1, 8, MediaType.ITEM, 1, 1, EdgeRole.FEEDBACK, 1, threshold),
                editor.confirmEdge());
        assertEquals(List.of(EDGE), editor.snapshot().edges());
    }

    @Test
    void changesAnExistingPolicyInOneRequestAndKeepsTheDraftOnRejection() {
        var editor = new DagEditor("line-2");
        var rule = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 500);
        var edge = new EdgeView(5, 5, 7, List.of("minecraft:water"), false, -1, "paused", 0,
                MediaType.FLUID, 0, 2, EdgeRole.OVERFLOW, 2, rule);
        var nodes = List.of(fluidDevice(5, 0), fluidDevice(7, 2));
        editor.receive(new Reply("line-2", true, nodes, List.of(edge), "ok"));
        editor.selectEdge(5);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_POLICY));
        assertNull(editor.request(Op.SET_POLICY), "unchanged policies do not make an edit");
        editor.policy().cyclePriority();
        editor.policy().adjust(1);
        var expected = new Request("line-2", Op.SET_POLICY, 5, -1, MediaType.FLUID, -1, -1, EdgeRole.OVERFLOW, 3,
                new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 501));
        assertEquals(expected, editor.request(Op.SET_POLICY));

        editor.receive(new Reply("line-2", true, nodes, List.of(edge), "invalid"));
        assertEquals(DagEditor.Mode.EDGE_POLICY, editor.mode());
        assertEquals(expected, editor.request(Op.SET_POLICY));
        assertEquals(edge, editor.edge());
        assertTrue(editor.snapshot().running());
        editor.layer(DagLayer.ITEM);
        assertNull(editor.policy());
        assertNull(editor.request(Op.SET_POLICY));
    }

    @Test
    void profileWithoutFeedbackOnlyOffersForwardRoles() {
        var editor = new DagEditor("line-2");
        var profile = new ExecutionProfile(5, 8, 2, Set.of(MediaType.ITEM), false, false, 2, 1, 0, 0, 20, 64, 128);
        editor.receive(new Reply("line-2", false, NODES, List.of(EDGE), "ok", profile));
        editor.selectEdge(23);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_POLICY));
        editor.cyclePolicyRole();
        assertEquals(EdgeRole.OVERFLOW, editor.policy().role());
        editor.cyclePolicyRole();
        assertEquals(EdgeRole.NORMAL, editor.policy().role());
    }

    @Test
    void hiddenEdgesCannotBeCycledSelectedOrEditedAndEnergyCannotSampleAFilter() {
        var editor = new DagEditor("line-2");
        var from = new NodeView(5, "Source", new BlockPos(5, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(5, MediaType.ENERGY, 3)));
        var to = new NodeView(7, "Target", new BlockPos(7, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(7, MediaType.ENERGY, 5)));
        var energy = new EdgeView(2, 5, 7, List.of(), true, -1, "paused", 0, MediaType.ENERGY, 3, 5);
        editor.receive(new Reply("line-2", false, List.of(from, to, NODES.getFirst(), NODES.get(1), NODES.getLast()),
                List.of(energy, EDGE), "ok"));
        editor.selectEdge(23);
        editor.layer(DagLayer.ENERGY);
        assertNull(editor.edge());
        assertNull(editor.request(Op.REMOVE_EDGE));
        editor.cycleEdge(1);
        editor.selectEdge(23);
        editor.cycleEdge(1);
        assertEquals(energy, editor.edge());
        assertNull(editor.request(Op.SET_HELD));
        assertEquals(new Request("line-2", Op.TOGGLE_EDGE, 2, -1), editor.request(Op.TOGGLE_EDGE));
        assertTrue(editor.begin(DagEditor.Mode.RELAY_TARGET), "relays are shared across media");
        assertEquals(new Request("line-2", Op.BIND_RELAY, 2, 9), editor.pickNode(9));
    }

    @Test
    void changingLayersCancelsThePendingPortChoice() {
        var editor = new DagEditor("line-2");
        editor.receive(new Reply("line-2", false, List.of(fluidDevice(5, 0), fluidDevice(7, 2, 4)), List.of(), "ok"));
        editor.layer(DagLayer.FLUID);
        editor.pickNode(5);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        editor.pickNode(7);
        editor.layer(DagLayer.ALL);
        assertEquals(DagEditor.Mode.SELECT, editor.mode());
        assertNull(editor.confirmEdge());
        assertEquals(5, editor.node().id());
    }

    @Test
    void refreshedPortsCannotSilentlyReplaceTheChosenSourceFace() {
        var editor = new DagEditor("line-2");
        var target = fluidDevice(7, 2, 4);
        editor.receive(new Reply("line-2", false, List.of(fluidDevice(5, 0, 3), target), List.of(), "ok"));
        editor.layer(DagLayer.FLUID);
        editor.pickNode(5);
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        editor.pickNode(7);
        editor.receive(new Reply("line-2", false, List.of(fluidDevice(5, 3), target), List.of(), "ok"));

        assertEquals(DagEditor.Mode.SELECT, editor.mode());
        assertNull(editor.confirmEdge());
        assertEquals(5, editor.node().id(), "the device remains inspectable");
    }

    @Test
    void executionProfileRestrictsAvailableMediaAndLinkingButDoesNotSelectTheLayer() {
        var editor = new DagEditor("line-2");
        var profile = new ExecutionProfile(5, 8, 1, Set.of(MediaType.FLUID), false, false, 2, 0, 100, 0, 20, 64, 128);
        editor.receive(new Reply("line-2", false, List.of(fluidDevice(5, 0), fluidDevice(7, 2)), List.of(), "ok", profile));
        assertEquals(DagLayer.ALL, editor.layer());
        assertEquals(MediaType.FLUID, editor.activeMedia());
        assertEquals(List.of(MediaType.FLUID), editor.allowedMedia());
        editor.pickNode(5);
        assertFalse(editor.canBegin(DagEditor.Mode.EDGE_TARGET), "depth 1 cannot fit any connection");
        editor.layer(DagLayer.ITEM);
        assertNull(editor.request(Op.QUICK_CONNECT));
    }

    @Test
    void lostPrimaryCanBeLocatedAtItsSavedPositionButNotUsedForANewLink() {
        var pos = new BlockPos(5, 64, 0);
        var lost = new NodeView(5, "Source", pos, ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(5, MediaType.FLUID, RelativeFace.FRONT.code())), false,
                ParallelDispatchMode.ROUND_ROBIN,
                List.of(new MemberView(0, pos, "lost",
                        UUID.fromString("6f423bf9-a83c-45bf-9e4e-6ee32ab98daa"), Direction.NORTH, false)), List.of());
        var edge = new EdgeView(1, 5, 7, List.of(), true, -1, "waiting", 0, MediaType.FLUID, 0, 2);
        var editor = new DagEditor("line-2");
        editor.receive(new Reply("line-2", false, List.of(lost, fluidDevice(7, 2)), List.of(edge), "ok"));
        editor.layer(DagLayer.FLUID);
        editor.pickNode(5);
        assertEquals(lost, editor.node());
        assertEquals(List.of(edge), editor.snapshot().edges());
        assertTrue(editor.canLocate(true, false));
        assertFalse(editor.begin(DagEditor.Mode.EDGE_TARGET));
    }

    @Test
    void arrayCanBeLocatedWhenOnlyANonprimaryMemberHasASavedPosition() {
        var editor = new DagEditor("line-2");
        var primary = new MemberView(0, null, "missing");
        var member = new MemberView(7, new BlockPos(20, 64, 5), "unloaded");
        var array = new NodeView(5, "Array", null, ResourceLocation.withDefaultNamespace("chest"),
                Direction.NORTH, Direction.NORTH, List.of(), false,
                ParallelDispatchMode.ROUND_ROBIN, List.of(primary, member), List.of());
        editor.receive(new Reply("line-2", false, List.of(array), List.of(), "ok"));
        assertTrue(editor.canLocate(true, false, 5));
    }

    @Test
    void fluidSampleAndClearOperateOnTheSelectedLinkWithoutChangingRunIntent() {
        var editor = new DagEditor("line-2");
        var fluid = new EdgeView(5, 5, 7, List.of("minecraft:water#" + "0".repeat(64)), true, -1,
                "moved", 100, MediaType.FLUID, 0, 2);
        editor.receive(new Reply("line-2", true, List.of(fluidDevice(5, 0), fluidDevice(7, 2)), List.of(fluid), "ok"));
        editor.layer(DagLayer.FLUID);
        editor.selectEdge(5);
        assertEquals(new Request("line-2", Op.SET_HELD, 5, -1), editor.request(Op.SET_HELD));
        assertEquals(new Request("line-2", Op.CLEAR_FILTER, 5, -1), editor.request(Op.CLEAR_FILTER));
        editor.layer(DagLayer.ENERGY);
        assertNull(editor.request(Op.CLEAR_FILTER));
        assertEquals(new Request("line-2", Op.TOGGLE_LINE, -1, -1), editor.request(Op.TOGGLE_LINE));
    }

    @Test
    void filterRelayAndPauseOnlyAddressTheSelectedEdge() {
        var editor = new DagEditor("line-2");
        var sibling = new EdgeView(7, 8, 3, List.of(), true, -1, "paused", 0);
        editor.receive(reply(List.of(EDGE, sibling), "ok"));
        editor.selectEdge(23);
        for (var op : List.of(Op.SET_HELD, Op.CLEAR_FILTER, Op.CLEAR_RELAY, Op.TOGGLE_EDGE, Op.REMOVE_EDGE)) {
            assertEquals(new Request("line-2", op, 23, -1), editor.request(op));
        }
        assertTrue(editor.begin(DagEditor.Mode.RELAY_TARGET));
        assertNull(editor.pickNode(1), "a device cannot be used as a relay");
        assertEquals(new Request("line-2", Op.BIND_RELAY, 23, 9), editor.pickNode(9));
        assertEquals(sibling, editor.snapshot().edges().get(1));
        editor.cycleEdge(1);
        assertEquals(sibling, editor.edge());
        assertNull(editor.request(Op.CLEAR_FILTER));
        assertNull(editor.request(Op.CLEAR_RELAY));
    }

    @Test
    void preservesSelectionThroughReorderAndRejectionThenDropsRemovedEdge() {
        var editor = new DagEditor("line-2");
        var sibling = new EdgeView(7, 8, 3, List.of(), true, -1, "paused", 0);
        editor.receive(reply(List.of(EDGE, sibling), "ok"));
        editor.selectEdge(23);
        editor.receive(reply(List.of(sibling, EDGE), "cycle"));
        assertEquals(23, editor.edge().id());
        assertEquals("cycle", editor.diagnostic());
        editor.receive(reply(List.of(sibling), "ok"));
        assertNull(editor.edge());
        assertNull(editor.request(Op.REMOVE_EDGE));
    }

    @Test
    void staleAndUnscopedRepliesCannotRetargetAnOpenEditor() {
        var editor = new DagEditor("line-2");
        editor.receive(reply(List.of(EDGE), "ok"));
        editor.selectEdge(23);
        editor.receive(new Reply("line-3", true, NODES, List.of(EDGE), "ok"));
        assertEquals("stale", editor.diagnostic());
        assertNull(editor.edge());
        assertNull(editor.request(Op.TOGGLE_LINE));
        editor.receive(new Reply(null, false, List.of(), List.of(), "denied"));
        assertEquals("denied", editor.diagnostic());
        assertNull(editor.request(Op.ADD_NODE));
        assertEquals("line-2", editor.request(Op.READ).expectedLine());
    }

    @Test
    void transientThrottlingDoesNotDeleteTheSelectionOrChangeItsTarget() {
        var editor = new DagEditor("line-2");
        editor.receive(reply(List.of(EDGE), "ok"));
        editor.selectEdge(23);
        editor.receive(new Reply(null, false, List.of(), List.of(), "throttled"));
        assertEquals("throttled", editor.diagnostic());
        assertEquals(23, editor.edge().id());
        assertNull(editor.request(Op.TOGGLE_EDGE));
        editor.receive(reply(List.of(EDGE), "ok"));
        assertEquals(new Request("line-2", Op.TOGGLE_EDGE, 23, -1), editor.request(Op.TOGGLE_EDGE));
    }

    @Test
    void flowIndicatorUsesRecentMovementOnOnlyTheEnabledEdge() {
        var editor = new DagEditor("line-2");
        var fallback = new EdgeView(6, 8, 3, List.of(), true, -1, "waiting", 0);
        var gated = new EdgeView(7, 1, 3, List.of(), true, 9, "held", 0);
        var partial = new EdgeView(8, 1, 4, List.of(), true, -1, "held", 2);
        var disabled = new EdgeView(8, 1, 4, List.of(), false, -1, "paused", 2);
        editor.receive(new Reply("line-2", true, NODES, List.of(EDGE, fallback, gated, partial), "ok"));
        assertTrue(editor.flowing(23, true));
        assertFalse(editor.flowing(23, false));
        assertFalse(editor.flowing(6, true));
        assertFalse(editor.flowing(7, true));
        assertTrue(editor.flowing(8, true), "partial delivery still moved items");
        editor.receive(new Reply("line-2", true, NODES, List.of(EDGE, fallback, disabled), "ok"));
        assertFalse(editor.flowing(8, true));
        editor.receive(reply(List.of(EDGE), "ok"));
        assertFalse(editor.flowing(23, true));
    }

    @Test
    void meetingATransferThresholdIsStandbyEvenWithAnOldMovementSample() {
        var editor = new DagEditor("line-2");
        var standby = new EdgeView(7, 8, 3, List.of(), true, -1, "threshold_met", 5);
        editor.receive(new Reply("line-2", true, NODES, List.of(standby), "ok"));
        assertEquals(Color.MUTED, DagText.statusColor(standby.state()));
        assertFalse(editor.flowing(7, true));
        assertTrue(editor.snapshot().running());
        assertTrue(editor.edge(7).enabled());
    }

    private static Reply reply(List<EdgeView> edges, String diagnostic) {
        return new Reply("line-2", false, NODES, edges, diagnostic);
    }

    private static NodeView node(int id, String block) {
        return new NodeView(id, "Device " + id, new BlockPos(id, 64, 0), ResourceLocation.parse(block),
                Direction.UP, Direction.DOWN, block.equals("autoui:stock_relay")
                        ? List.of() : List.of(new Port(id, MediaType.ITEM, 1)));
    }

    private static NodeView fluidDevice(int id, int... faces) {
        return new NodeView(id, "Device " + id, new BlockPos(id, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, java.util.Arrays.stream(faces).mapToObj(f -> new Port(id, MediaType.FLUID, f)).toList());
    }
}
