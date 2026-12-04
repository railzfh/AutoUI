package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class CanvasProductivityTest {
    @Test
    void draggingClampsToTheDrawableBoardAndReopeningUsesTheSameHitGeometry() {
        var frame = DagLayout.frame(427, 240);
        var auto = DagLayout.create(frame, reply(List.of(node(0, null))));
        var position = auto.canvasPosition(0, Double.MAX_VALUE, Double.MAX_VALUE);
        assertEquals(new CanvasPosition(4096, 4096), position);

        var reopened = DagLayout.create(frame, reply(List.of(node(0, position))));
        var box = reopened.nodes().getFirst().box();
        assertTrue(box.right() < frame.graph().right());
        assertTrue(box.bottom() <= frame.graph().bottom() + reopened.maxScroll());
        int center = reopened.centerNode(0, 0);
        assertEquals(0, reopened.nodeAt(box.x() + 2, box.y() + 2 - center, center, DagLayer.ALL));
        assertEquals(position, reopened.canvasPosition(0, box.x(), box.y()));
        assertNotEquals(auto.nodes().getFirst().box(), box);
    }

    @Test
    void searchMatchesLocalizedNamesRegistryIdsAndExactNodeNumbers() {
        var nodes = List.of(node(10, null), node(1, null), node(5, null));
        assertEquals(List.of(1, 5, 10), CanvasSearch.matches("MINECRAFT:BAR", nodes, n -> "木桶"));
        assertEquals(List.of(5), CanvasSearch.matches("目标", nodes, n -> n.id() == 5 ? "目标木桶" : "木桶"));
        assertEquals(List.of(1), CanvasSearch.matches("#1", nodes, n -> "木桶"));
        assertEquals(List.of(), CanvasSearch.matches(" ", nodes, NodeView::name));
    }

    @Test
    void filtersCanBeFoundByTagIdAndLocalizedNameWithoutInventingNodeMatches() {
        var branch = new dev.autoui.logistics.DagNetwork.EdgeView(7, 5, 1,
                List.of("#minecraft:planks", "minecraft:oak_planks"), true, -1, "empty", 0);
        var fluid = new dev.autoui.logistics.DagNetwork.EdgeView(8, 1, 5,
                List.of("minecraft:water"), true, -1, "empty", 0, dev.autoui.logistics.dag.MediaType.FLUID, 0, 0);
        var nodes = List.of(node(1, null), node(5, null));
        var view = new Reply("line-1", true, nodes, List.of(branch, fluid), "ok");
        for (var term : List.of("#minecraft:planks", "oak_planks", "木板")) {
            var hits = CanvasSearch.results(term, view, NodeView::name, (e, rule) -> rule.contains("planks") ? "木板" : "水");
            assertEquals(1, hits.size());
            assertEquals(7, hits.getFirst().edge());
            assertEquals(5, hits.getFirst().node());
        }
        assertEquals(8, CanvasSearch.results("水", view, NodeView::name, (e, rule) -> e.id() == 8 ? "水" : "木板")
                .getFirst().edge());
    }

    @Test
    void anEdgeSearchCanLocateItsSourceEvenWhenNoNodeIsSelected() {
        var editor = new DagEditor("line-1");
        var edge = new dev.autoui.logistics.DagNetwork.EdgeView(7, 0, 1, List.of("minecraft:iron_ore"), true, -1, "empty", 0);
        editor.receive(new Reply("line-1", true, List.of(node(0, null), node(1, null)), List.of(edge), "ok"));
        editor.selectEdge(7);
        assertNull(editor.node());
        assertTrue(editor.canLocate(true, false, 0));
        assertFalse(editor.canLocate(false, false, 0));
        assertFalse(editor.canLocate(true, true, 0));
    }

    @Test
    void searchFocusShowsHiddenNodesAndCentersEvenAnAlreadyVisibleMatch() {
        var editor = new DagEditor("line-1");
        var view = reply(IntStream.range(0, 16).mapToObj(id -> node(id, null)).toList());
        editor.receive(view);
        editor.layer(DagLayer.FLUID);
        assertTrue(editor.focusNode(7));
        assertEquals(DagLayer.ALL, editor.layer());
        assertEquals(7, editor.node().id());

        var layout = DagLayout.create(DagLayout.frame(427, 240), editor.snapshot());
        int at = layout.centerNode(7, 0);
        var match = layout.nodes().get(7).box();
        assertEquals(layout.frame().graph().y() + layout.frame().graph().height() / 2, match.y() + match.height() / 2 - at);
        assertEquals(at, layout.centerNode(7, at - 5), "in view is not the same as centered");
    }

    @Test
    void searchCentersHorizontallyWithoutChangingStoredCoordinates() {
        var position = new CanvasPosition(0, 1800);
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply(List.of(node(0, position))));
        var centered = layout.panToNode(0);
        var board = centered.frame().graph();
        var box = centered.nodes().getFirst().box();
        assertEquals(board.x() + board.width() / 2, box.x() + box.width() / 2);
        var original = layout.nodes().getFirst().box();
        assertEquals(layout.canvasPosition(0, original.x(), original.y()), centered.canvasPosition(0, box.x(), box.y()));
        assertEquals(position, centered.nodes().getFirst().view().layout());
        assertEquals(0, centered.nodeAt(box.x() + 2, box.y() + 2, 0, DagLayer.ALL));
        var reset = centered.pan(0);
        assertEquals(layout.nodes(), reset.nodes());
        assertEquals(layout.wires(), reset.wires());
    }

    @Test
    void memberLocateUsesTheConfirmedGraphWhileTheLiveViewIsBeingRefreshed() {
        var editor = new DagEditor("line-1");
        assertFalse(editor.canLocate(true, false));
        editor.receive(reply(List.of(node(0, null))));
        editor.focusNode(0);
        assertTrue(editor.canLocate(true, false));
        assertFalse(editor.canLocate(false, false), "cannot locate a stale line or dimension");
        assertFalse(editor.canLocate(true, true), "cannot locate the old canvas during a peer jump");

        for (int width : new int[] {320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            for (var row : frame.nodeControls().members().rows()) {
                var hit = row.actions().getFirst();
                assertTrue(hit.contains(hit.x() + hit.width() / 2, hit.y() + hit.height() / 2));
                assertFalse(row.text().contains(hit.x() + hit.width() / 2, hit.y() + hit.height() / 2));
                assertFalse(row.actions().getLast().contains(hit.x() + hit.width() / 2, hit.y() + hit.height() / 2));
            }
        }
    }

    private static Reply reply(List<NodeView> nodes) { return new Reply("line-1", false, nodes, List.of(), "ok"); }

    private static NodeView node(int id, CanvasPosition position) {
        var pos = new BlockPos(id, 64, 0);
        return new NodeView(id, "minecraft:barrel", pos, ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.NORTH, List.of(new Port(id, ITEM, 2)), false, ParallelDispatchMode.ROUND_ROBIN,
                List.of(new MemberView(0, pos, "healthy")), List.of(), position);
    }
}
