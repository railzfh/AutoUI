package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagEditorTest {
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
    void connectsAndRemovesUsingLogicalNodeIdsInsteadOfArrayIndices() {
        var editor = new DagEditor("line-2");
        editor.receive(reply(List.of(), "ok"));
        assertEquals(new Request("line-2", Op.ADD_NODE, -1, -1), editor.request(Op.ADD_NODE));
        assertNull(editor.pickNode(8));
        assertEquals(new Request("line-2", Op.REMOVE_NODE, 8, -1), editor.request(Op.REMOVE_NODE));
        assertTrue(editor.begin(DagEditor.Mode.EDGE_TARGET));
        assertNull(editor.pickNode(8));
        assertEquals(new Request("line-2", Op.ADD_EDGE, 8, 1), editor.pickNode(1));
        assertTrue(editor.snapshot().edges().isEmpty(), "no optimistic edge is added");
        assertEquals(DagEditor.Mode.SELECT, editor.mode());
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

    private static Reply reply(List<EdgeView> edges, String diagnostic) {
        return new Reply("line-2", false, NODES, edges, diagnostic);
    }

    private static NodeView node(int id, String block) {
        return new NodeView(id, "Device " + id, new BlockPos(id, 64, 0), ResourceLocation.parse(block),
                Direction.UP, Direction.DOWN);
    }
}
