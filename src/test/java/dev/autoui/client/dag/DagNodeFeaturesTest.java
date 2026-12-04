package dev.autoui.client.dag;

import dev.autoui.client.UiTheme.Color;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagNodeFeaturesTest {
    private static final PeerView UPSTREAM = new PeerView("line-2", "Ore supply", 7, "UPSTREAM", "PAUSED", "NONE");
    private static final PeerView DOWNSTREAM = new PeerView("line-3", "Smelting", 12, "DOWNSTREAM", "BLOCKED", "UNLOADED");
    private static final MemberView PRIMARY = new MemberView(0, new BlockPos(0, 64, 0), "healthy",
            UUID.fromString("cd487309-138f-4be1-a5bf-2cc3be562e26"), Direction.NORTH, true);
    private static final MemberView BROKEN = new MemberView(9, new BlockPos(9, 64, 0), "missing",
            UUID.fromString("a5774141-3692-44ef-a43f-5dacc2bca3df"), Direction.EAST, false);
    private static final NodeView BUFFER = node(5, MediaType.FLUID, true, List.of(PRIMARY, BROKEN), List.of(UPSTREAM, DOWNSTREAM));

    @Test
    void graphPolicyEditsCannotBypassRegistrarMembership() {
        var editor = new DagEditor("line-1");
        editor.receive(reply("line-1", BUFFER));
        editor.pickNode(5);
        assertEquals(new Request("line-1", Op.TOGGLE_HANDOFF, 5, -1), editor.request(Op.TOGGLE_HANDOFF));
        assertNull(editor.request(Op.ADD_MEMBER));
        assertNull(editor.nodeRequest(Op.REMOVE_MEMBER, 9));
        assertEquals(new Request("line-1", Op.SET_DISPATCH, 5, 1), editor.nodeRequest(Op.SET_DISPATCH, 1));
        assertNull(editor.nodeRequest(Op.SET_DISPATCH, 0), "the current mode is already applied");
        assertSame(BUFFER, editor.node());
        assertTrue(editor.node().handoff());
        assertEquals(ParallelDispatchMode.ROUND_ROBIN, editor.node().mode());
        assertEquals(List.of(PRIMARY, BROKEN), editor.node().members());
    }

    @Test
    void jumpWaitsForBothServerMessagesAndRevealsADeviceHiddenByThePreviousLayer() {
        var editor = new DagEditor("line-1");
        editor.layer(DagLayer.FLUID);
        editor.receive(reply("line-1", BUFFER));
        editor.pickNode(5);
        var jump = new DagJump(UPSTREAM);
        var target = node(7, MediaType.ITEM, false, List.of(PRIMARY), List.of());
        var generation = java.util.UUID.randomUUID();
        var confirm = new Reply("line-2", false, List.of(target), List.of(), "ok", ExecutionProfile.DEFAULT, -1, -1, 7, generation);

        assertNull(jump.receive(reply("line-2", target), "line-2", null), "an ordinary graph reply cannot acknowledge a jump");
        assertNull(jump.receive(confirm, "line-1", null), "the old live snapshot cannot invalidate the confirmed target");
        assertNull(jump.receive(null, "line-3", null), "an unrelated active line cannot complete the jump");
        assertEquals("line-1", editor.expectedLine());
        assertEquals(5, editor.node().id());

        assertNull(jump.receive(null, "line-2", java.util.UUID.randomUUID()), "same line but a different graph cannot authorize focus");
        assertTrue(editor.focus(jump.receive(null, "line-2", generation)));
        assertEquals("line-2", editor.expectedLine());
        assertEquals(DagLayer.ALL, editor.layer(), "the confirmed item-only device was hidden in the fluid layer");
        assertEquals(7, editor.node().id());
        assertEquals("line-2", editor.request(Op.READ).expectedLine());
    }

    @Test
    void compactJumpFollowsTheConfirmedLineWithoutExposingStaleNodeGeometry() {
        var editor = new DagEditor("line-1");
        editor.receive(reply("line-1", BUFFER));
        editor.pickNode(5);
        var jump = new DagJump(UPSTREAM);
        var revision = java.util.UUID.randomUUID();
        var compact = new Reply("line-2", false, List.of(), List.of(), "ok", ExecutionProfile.DEFAULT,
                -1, -1, -1, java.util.Map.of(), revision, dev.autoui.logistics.PagedWire.GraphState.LIMIT);
        assertNull(jump.receive(compact, "line-2", java.util.UUID.randomUUID()));
        assertTrue(editor.focus(jump.receive(null, "line-2", revision)));
        assertEquals("line-2", editor.expectedLine());
        assertNull(editor.node());
        assertFalse(editor.snapshot().hasTopology());
    }

    @Test
    void deniedAndWrongFocusRepliesCannotRetargetTheSource() {
        var editor = new DagEditor("line-1");
        editor.receive(reply("line-1", BUFFER));
        editor.pickNode(5);
        var jump = new DagJump(UPSTREAM);
        var wrong = node(6, MediaType.ITEM, false, List.of(PRIMARY), List.of());
        var wrongFocus = new Reply("line-2", false, List.of(wrong), List.of(), "ok", ExecutionProfile.DEFAULT, -1, -1, 6);
        assertNull(jump.receive(wrongFocus, "line-2", null));
        var denial = new Reply(null, false, List.of(), List.of(), "denied");
        assertEquals(denial, jump.receive(denial, "line-1", null));
        assertFalse(editor.focus(denial));
        assertEquals("line-1", editor.expectedLine());
        assertEquals(5, editor.node().id());
    }

    @Test
    void separateBadgesShowVisiblePeerDirectionAndTheWorstObservedState() {
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply("line-1", BUFFER));
        var badges = layout.nodes().getFirst().badges();
        assertEquals(List.of(DagBadge.Kind.HANDOFF, DagBadge.Kind.ARRAY), badges.stream().map(DagBadge::kind).toList());
        assertEquals("\u21942", badges.getFirst().label(), "one input and one output peer form a bidirectional handoff");
        assertEquals(Color.ALERT, badges.getFirst().tone(), "blocked takes precedence over paused");
        assertEquals("\u00d72", badges.getLast().label(), "the main device counts toward array size");
        assertEquals(Color.ENERGY, badges.getLast().tone(), "one missing member gives the partial array an amber warning");
        assertTrue(badges.getLast().warning());
        var offline = node(5, MediaType.FLUID, false,
                List.of(new MemberView(0, PRIMARY.pos(), "unloaded"), BROKEN), List.of());
        assertEquals(Color.ALERT, DagLayout.create(layout.frame(), reply("line-1", offline))
                .nodes().getFirst().badges().getFirst().tone(), "the red alert is reserved for total failure");

        var hiddenPeers = node(5, MediaType.FLUID, true, List.of(PRIMARY), List.of());
        var onlyPaused = node(5, MediaType.FLUID, true, List.of(PRIMARY), List.of(UPSTREAM));
        var frame = layout.frame();
        var visible = DagLayout.create(frame, reply("line-1", onlyPaused)).nodes().getFirst().badges().getFirst();
        assertEquals("\u21901", visible.label());
        assertEquals(Color.ITEM, visible.tone());
        assertEquals("0", DagLayout.create(frame, reply("line-1", hiddenPeers)).nodes().getFirst().badges().getFirst().label());
    }

    @Test
    void scrolledBadgeHitsMatchThePaintedNodeAndRespectMediaLayers() {
        var nodes = IntStream.range(0, 12)
                .mapToObj(id -> node(id, MediaType.FLUID, true, List.of(PRIMARY, BROKEN), List.of(UPSTREAM))).toList();
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply("line-1", nodes.toArray(NodeView[]::new)));
        var last = layout.nodes().getLast();
        var peer = last.badges().getFirst().box();
        var array = last.badges().getLast().box();
        int scroll = layout.centerNode(last.id(), 0);
        int x = peer.x() + peer.width() / 2;
        int y = peer.y() + 2 - scroll;
        assertTrue(scroll > 0);
        assertTrue(last.box().bottom() < peer.y() && peer.bottom() <= array.y());
        assertTrue(array.bottom() - scroll <= layout.frame().graph().bottom());
        assertEquals(last.id(), DagGraphView.hit(layout, DagLayer.FLUID, x, y, scroll).node());
        assertEquals(DagBadge.Kind.HANDOFF, DagGraphView.hit(layout, DagLayer.ALL, x, y, scroll).badge().kind());
        assertEquals(-1, DagGraphView.hit(layout, DagLayer.ITEM, x, y, scroll).node());
    }

    @Test
    void adjacentBadgesRemainIndividuallyClickableInEightColumns() {
        var nodes = IntStream.range(0, 8).mapToObj(id ->
                node(id, MediaType.ITEM, true, List.of(PRIMARY, BROKEN), List.of(UPSTREAM))).toList();
        var edges = IntStream.range(0, 7).mapToObj(i -> new dev.autoui.logistics.DagNetwork.EdgeView(
                i, i, i + 1, List.of(), true, -1, "paused", 0, MediaType.ITEM, 1, 1)).toList();
        var layout = DagLayout.create(DagLayout.frame(320, 240), new Reply("line-1", false, nodes, edges, "ok"));
        assertEquals(8, layout.layers());
        for (var node : layout.nodes()) for (var badge : node.badges()) {
            var box = badge.box();
            for (int x : List.of(box.x(), box.right() - 1)) {
                var hit = DagGraphView.hit(layout, DagLayer.ITEM, x, box.y() + box.height() / 2, 0);
                assertEquals(node.id(), hit.node());
                assertEquals(badge, hit.badge());
            }
        }
    }

    @Test
    void compactInspectorPagesCanReachAllMembersAndPeersWithoutIntersectingActions() {
        for (int width : new int[] {320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            var panel = frame.nodeControls();
            assertEquals(List.of(14, 15), panel.members().slice(IntStream.range(0, 16).boxed().toList(), 7));
            assertEquals(List.of(6, 7), panel.peers().slice(IntStream.range(0, 8).boxed().toList(), 3));
            assertTrue(panel.tabs().getFirst().bottom() < panel.dispatch().getFirst().y());
            assertTrue(panel.dispatch().getLast().bottom() < panel.members().pager().getFirst().y());
            for (var pages : List.of(panel.peers(), panel.members())) {
                int bottom = pages.pager().getFirst().bottom();
                for (var row : pages.rows()) {
                    assertTrue(row.text().y() > bottom);
                    var last = row.actions().getLast();
                    assertTrue(row.text().right() < row.actions().getFirst().x());
                    assertTrue(last.right() < frame.inspector().right());
                    bottom = row.text().bottom();
                }
                assertTrue(bottom < panel.action().y());
            }
            assertTrue(panel.action().bottom() < frame.inspector().bottom());
        }
    }

    private static Reply reply(String line, NodeView... nodes) {
        return new Reply(line, false, List.of(nodes), List.of(), "ok");
    }

    private static NodeView node(int id, MediaType media, boolean handoff, List<MemberView> members, List<PeerView> peers) {
        return new NodeView(id, "minecraft:chest", PRIMARY.pos(), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(id, media, 1)),
                handoff, ParallelDispatchMode.ROUND_ROBIN, members, peers);
    }
}
