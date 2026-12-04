package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable.Bounds;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagLayoutTest {
    @Test
    void zoomAtCursorAndPanKeepPickingAndPortGeometryTogether() {
        var view = new DagViewport();
        var frame = DagLayout.frame(427, 240);
        view.resize(frame, reply(List.of(node(1), node(2)), List.of(edge(0, 1, 2))));
        var box = view.layout().node(1).box();
        int x = box.x() + box.width() / 2, y = box.y() + box.height() / 2;
        assertTrue(view.zoomAt(x, y, 1));
        assertEquals(1, view.layout().nodeAt(x, y, view.scroll(), DagLayer.ALL));
        assertTrue(view.layout().node(1).box().width() > box.width());
        view.move(11, 0);
        var port = view.layout().node(1).ports().getFirst();
        assertEquals(port, view.layout().portAt(port.center().x(), port.center().y() - view.scroll(), view.scroll(), DagLayer.ALL));
        assertEquals(1, view.layout().nodeAt(x + 11, y, view.scroll(), DagLayer.ALL));
    }

    @Test
    void largeSparseCanvasCullsCardsButKeepsAWireCrossingTheViewport() {
        var frame = DagLayout.frame(426, 240);
        var nodes = IntStream.range(0, 500).map(i -> 1_000_000 + 17 * i).mapToObj(DagLayoutTest::node).toList();
        var edges = new ArrayList<EdgeView>();
        edges.add(edge(900_000, nodes.getFirst().id(), nodes.get(38).id()));
        for (int offset : List.of(1, 40, 79)) {
            for (int i = 0; edges.size() < 1000 && i + offset < nodes.size(); i++) {
                if (i % 39 != 38) edges.add(edge(900_000 + edges.size(), nodes.get(i).id(), nodes.get(i + offset).id()));
            }
        }
        var layout = DagLayout.create(frame, reply(nodes, edges));
        assertEquals(1000, edges.size());
        assertEquals(39, layout.layers());
        var middle = layout.panToNode(nodes.get(19).id());
        var slice = middle.visible(0);
        assertTrue(slice.nodes().size() < 100 && slice.wires().size() < 300);
        assertTrue(slice.nodes().stream().noneMatch(n -> n.id() == nodes.getFirst().id() || n.id() == nodes.get(38).id()));
        assertTrue(slice.wires().stream().anyMatch(w -> w.id() == 900_000));
        var node = middle.node(nodes.get(19).id());
        var scroll = middle.centerNode(node.id(), 0);
        assertEquals(node.id(), middle.nodeAt(node.box().x() + 4, node.box().y() + 4 - scroll, scroll, DagLayer.ALL));
    }
    @Test
    void chineseDeviceDetailsLeaveInkClearOfTabsOtherRowsAndFirstAction() {
        var frame = DagLayout.frame(427, 240);
        var tabs = frame.nodeControls().tabs().getFirst();
        int bottom = tabs.bottom();
        for (var row : CanvasInspector.DeviceRow.values()) {
            int top = frame.inspector().y() + row.y(true);
            assertTrue(top - bottom >= 2, "Chinese glyphs need clear space above " + row);
            bottom = top + 10;
        }
        assertTrue(frame.inspectorControl(91).y() - bottom >= 2);
    }

    @Test
    void chromeFitsScaleThreeAndVanillaMinimumWidthsWithoutCollisions() {
        for (int width : new int[] {320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            assertTrue(frame.toolbar().bottom() < frame.board().y());
            assertTrue(frame.board().right() < frame.inspector().x());
            assertTrue(frame.inspector().bottom() < frame.footer().y());
            assertTrue(frame.footer().bottom() < 240);
            assertTrue(frame.layers().bottom() < frame.graph().y());
            assertTrue(frame.layers().right() < frame.layerAction().x());
            assertTrue(frame.layerAction().bottom() < frame.inspector().y());
            assertTrue(frame.inspectorRow(125).getFirst().bottom() < frame.inspector().bottom());
            var tabs = frame.layerControls();
            assertEquals(5, tabs.size(), "All plus the four media fit in the layer strip");
            assertEquals(frame.layers().right(), tabs.getLast().right());
            var parts = frame.toolbarControls();
            for (int i = 0; i < parts.size(); i++) {
                var button = parts.get(i);
                assertTrue(button.width() >= 20);
                assertTrue(frame.toolbar().contains(button.x(), button.y()));
                assertTrue(button.right() <= frame.toolbar().right());
                if (i > 0) assertTrue(button.x() > parts.get(i - 1).right());
            }
        }
    }

    @Test
    void narrowSearchAndEdgeControlsKeepSeparateClickTargetsWithXrayOpen() {
        var frame = DagLayout.frame(234, 240);
        var fitted = DagXray.fit(frame);
        var search = fitted.canvasControls();
        var pixels = List.of(search.query(), search.previous(), search.count(), search.next(), search.locate(), frame.layerAction());
        for (int i = 0; i < pixels.size(); i++) {
            var box = pixels.get(i);
            assertTrue(box.width() > 8 && box.bottom() < frame.board().y());
            if (i > 0) assertTrue(pixels.get(i - 1).right() < box.x());
        }
        assertEquals(frame.layers().right(), search.locate().right());
        assertTrue(search.tools().getFirst().x() >= DagXray.controls(frame).toggle().right());
        assertEquals(frame.toolbar().right(), search.tools().getLast().right());

        var edge = fitted.edgeHeader();
        assertTrue(edge.policy().right() < edge.previous().x() && edge.previous().right() < edge.next().x());
        assertTrue(edge.next().right() < frame.inspector().right());
    }

    @Test
    void layerFilteringKeepsAnchorsAndPathsButExcludesHiddenHits() {
        var from = new NodeView(3, "Pump", new BlockPos(3, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(3, MediaType.FLUID, 2), new Port(3, MediaType.ENERGY, 4),
                        new Port(3, MediaType.CHEMICAL, 2)));
        var to = new NodeView(7, "Tank", new BlockPos(7, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(7, MediaType.FLUID, 3), new Port(7, MediaType.ENERGY, 5),
                        new Port(7, MediaType.CHEMICAL, 3)));
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply(List.of(from, to, node(4)), List.of(
                new EdgeView(11, 3, 7, List.of(), true, -1, "paused", 0, MediaType.FLUID, 2, 3),
                new EdgeView(19, 3, 7, List.of(), true, -1, "paused", 0, MediaType.ENERGY, 4, 5),
                new EdgeView(20, 3, 7, List.of(), true, -1, "paused", 0, MediaType.CHEMICAL, 2, 3))));
        var fluid = layout.wires().getFirst();
        var energy = layout.wires().get(1);
        var chemical = layout.wires().getLast();
        var midpoint = fluid.path().get(fluid.path().size() / 2);
        assertEquals(11, layout.edgeAt(midpoint.x(), midpoint.y(), 0, DagLayer.ALL));
        assertEquals(11, layout.edgeAt(midpoint.x(), midpoint.y(), 0, DagLayer.FLUID));
        assertEquals(-1, layout.edgeAt(midpoint.x(), midpoint.y(), 0, DagLayer.ITEM));
        assertTrue(fluid.path().getFirst().y() < energy.path().getFirst().y());
        var chemicalMidpoint = chemical.path().get(chemical.path().size() / 2);
        assertEquals(20, layout.edgeAt(chemicalMidpoint.x(), chemicalMidpoint.y(), 0, DagLayer.CHEMICAL));
        assertEquals(20, layout.edgeAt(chemicalMidpoint.x(), chemicalMidpoint.y(), 0, DagLayer.ALL));
        assertEquals(-1, layout.edgeAt(chemicalMidpoint.x(), chemicalMidpoint.y(), 0, DagLayer.FLUID));

        var anchor = fluid.path().getFirst();
        var group = layout.portAt(anchor.x(), anchor.y(), 0, DagLayer.FLUID);
        assertEquals(3, group.node());
        assertEquals(List.of(2), group.faces());
        assertEquals(group.anchor(2), anchor);
        assertEquals(group, layout.portAt(anchor.x(), anchor.y(), 0, DagLayer.ALL));
        assertNull(layout.portAt(anchor.x(), anchor.y(), 0, DagLayer.ENERGY));
        var item = layout.nodes().stream().filter(n -> n.id() == 4).findFirst().orElseThrow().box();
        assertEquals(-1, layout.nodeAt(item.x() + 5, item.y() + 5, 0, DagLayer.FLUID));
    }

    @Test
    void sameTypeParallelEdgesHaveSeparatePickablePaths() {
        var from = new NodeView(3, "Pump", new BlockPos(3, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(3, MediaType.FLUID, 2), new Port(3, MediaType.FLUID, 5)));
        var to = new NodeView(7, "Tank", new BlockPos(7, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new Port(7, MediaType.FLUID, 3)));
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply(List.of(from, to), List.of(
                new EdgeView(19, 3, 7, List.of(), true, -1, "paused", 0, MediaType.FLUID, 5, 3),
                new EdgeView(11, 3, 7, List.of(), true, -1, "paused", 0, MediaType.FLUID, 2, 3))));
        for (var wire : layout.wires()) {
            var center = wire.path().get(wire.path().size() / 2);
            assertEquals(wire.id(), layout.edgeAt(center.x(), center.y(), 0, DagLayer.FLUID));
        }
    }

    @Test
    void eightColumnsLeaveEveryMediaGroupPickableWithAllSixFacesRecorded() {
        var frame = DagLayout.frame(427, 240);
        var nodes = IntStream.range(24, 32).mapToObj(i -> new NodeView(i, "Device", new BlockPos(i, 64, 0),
                ResourceLocation.withDefaultNamespace("chest"), Direction.UP, Direction.DOWN,
                java.util.Arrays.stream(MediaType.values())
                        .flatMap(type -> IntStream.range(0, 6).mapToObj(face -> new Port(i, type, face))).toList())).toList();
        var edges = IntStream.range(24, 31).mapToObj(i -> edge(i - 24, i, i + 1)).toList();
        var layout = DagLayout.create(frame, reply(nodes, edges));

        assertEquals(8, layout.layers());
        for (var node : layout.nodes()) {
            assertEquals(8, node.ports().size(), "four media groups on each side");
            for (var port : node.ports()) {
                assertEquals(List.of(0, 1, 2, 3, 4, 5), port.faces());
                for (int face : port.faces()) {
                    var anchor = port.anchor(face);
                    assertTrue(frame.graph().contains(anchor.x(), anchor.y()));
                    assertTrue(anchor.y() >= node.box().y() && anchor.y() < node.box().bottom());
                    assertEquals(port, layout.portAt(anchor.x(), anchor.y(), 0, DagLayer.ALL));
                }
            }
        }
    }

    @Test
    void sixLayersUseLongestPathIncludingAnEdgeThatSkipsLayers() {
        var nodes = IntStream.range(0, 6).mapToObj(DagLayoutTest::node).toList();
        var edges = new ArrayList<>(IntStream.range(0, 5).mapToObj(i -> edge(i, i, i + 1)).toList());
        edges.add(edge(23, 0, 5));
        var frame = DagLayout.frame(427, 240);
        var layout = DagLayout.create(frame, reply(nodes, edges));
        assertEquals(List.of(0, 1, 2, 3, 4, 5), layout.nodes().stream().map(DagLayout.Node::layer).toList());
        var bypass = layout.wires().getLast();
        assertEquals(23, bypass.id());
        assertTrue(bypass.path().getFirst().x() < bypass.path().getLast().x());
        for (var position : layout.nodes()) {
            var box = position.box();
            assertTrue(frame.graph().contains(box.x(), box.y()) && box.right() <= frame.graph().right());
            assertTrue(box.width() >= 20);
            for (var point : bypass.path()) assertTrue(!box.contains(point.x(), point.y()));
        }
        var arrow = bypass.arrow();
        assertTrue(arrow.get(1).x() > arrow.get(0).x(), "the arrow points into the downstream node");
    }

    @Test
    void feedbackRoundsAboveAndBelowTheNodeRowsAndItsArrowsAndPathsArePickable() {
        var frame = DagLayout.frame(427, 240);
        var layout = DagLayout.create(frame, reply(List.of(node(0), node(1), node(2)), List.of(
                edge(0, 0, 1), edge(1, 1, 2, EdgeRole.OVERFLOW), edge(2, 0, 2),
                edge(3, 2, 0, EdgeRole.FEEDBACK), edge(4, 2, 1, EdgeRole.FEEDBACK))));
        assertEquals(3, layout.layers());
        var upper = layout.wires().get(3);
        var lower = layout.wires().get(4);
        assertTrue(upper.arrow().get(1).y() < layout.wires().get(2).path().get(2).y(), "above the forward bypass");
        assertTrue(lower.arrow().get(1).y() > layout.nodes().getLast().box().bottom(), "below the device row");
        assertEquals(EdgeRole.OVERFLOW, layout.wires().get(1).role());
        assertTrue(layout.wires().get(1).dashed());
        for (var wire : List.of(upper, lower)) {
            var tip = wire.arrow().get(1);
            var wing = wire.arrow().getFirst();
            assertTrue(tip.x() < wing.x(), "arrow points upstream along the visible return run");
            assertEquals(wire.id(), layout.edgeAt(tip.x(), tip.y(), 0, DagLayer.ITEM));
            assertEquals(wire.id(), layout.edgeAt(wing.x(), wing.y(), 0, DagLayer.ITEM));
            assertEquals(-1, layout.edgeAt(tip.x(), tip.y(), 0, DagLayer.FLUID));
            assertTrue(wire.path().size() > 6, "corners are rounded");
            for (var node : layout.nodes()) {
                var box = node.box();
                assertTrue(!new Bounds(box.x(), box.y(), box.right(), box.bottom()).intersects(wire.path()),
                        "the return path stays out of device bodies");
            }
        }
    }

    @Test
    void sameLayerFeedbackHasAnExposedLaneWhenScrolled() {
        var frame = DagLayout.frame(427, 240);
        var nodes = IntStream.range(0, 6).mapToObj(DagLayoutTest::node).toList();
        var layout = DagLayout.create(frame, reply(nodes,
                List.of(edge(0, 5, 0, EdgeRole.FEEDBACK), edge(1, 0, 5, EdgeRole.FEEDBACK))));
        assertEquals(1, layout.layers());
        Point tip = layout.wires().getLast().arrow().get(1);
        assertEquals(-1, layout.edgeAt(tip.x(), tip.y(), 0, DagLayer.ITEM));
        assertEquals(1, layout.edgeAt(tip.x(), tip.y() - layout.maxScroll(), layout.maxScroll(), DagLayer.ITEM));
    }

    @Test
    void parallelShortReturnsSelectTheirOwnArrowsInAnEightColumnCanvas() {
        var nodes = IntStream.range(0, 8).mapToObj(id -> {
            var n = node(id);
            return new NodeView(id, n.name(), n.pos(), n.block(), n.input(), n.output(),
                    IntStream.range(0, 6).mapToObj(face -> new Port(id, MediaType.ITEM, face)).toList());
        }).toList();
        var edges = new ArrayList<EdgeView>();
        for (int i = 0; i < 7; i++) edges.add(edge(i, i, i + 1));
        for (int face = 0; face < 3; face++) edges.add(new EdgeView(7 + face, 3, 4, List.of(), true, -1,
                "paused", 0, MediaType.ITEM, 2, face, EdgeRole.FEEDBACK, 0, ThresholdRule.NONE));
        var layout = DagLayout.create(DagLayout.frame(320, 240), reply(nodes, edges));
        for (var wire : layout.wires().subList(7, 10)) {
            Point tip = wire.arrow().get(1);
            assertEquals(wire.id(), DagGraphView.hit(layout, DagLayer.ITEM, tip.x(), tip.y(), 0).edge());
        }
    }

    @Test
    void feedbackArrowInATightForwardGutterIsNotHiddenByTheInputPort() {
        var layout = DagLayout.create(DagLayout.frame(427, 240), reply(
                List.of(node(0), node(1), node(2), node(3)),
                List.of(edge(0, 0, 2), edge(1, 1, 3), edge(2, 0, 3, EdgeRole.FEEDBACK))));
        var arrow = layout.wires().getLast().arrow().get(1);
        assertEquals(2, DagGraphView.hit(layout, DagLayer.ITEM, arrow.x(), arrow.y(), 0).edge());
    }

    @Test
    void sameLayerNodesAreScrollableAndStillAddressableByStableIds() {
        var nodes = new ArrayList<>(IntStream.range(0, 16).mapToObj(DagLayoutTest::node).toList());
        Collections.reverse(nodes);
        var frame = DagLayout.frame(427, 240);
        var layout = DagLayout.create(frame, reply(nodes, List.of()));
        assertEquals(0, layout.nodes().getFirst().id());
        assertEquals(15, layout.nodes().getLast().id());
        assertTrue(layout.maxScroll() > 0);
        var box = layout.nodes().getLast().box();
        int mouseX = box.x() + box.width() / 2;
        int mouseY = box.y() + box.height() / 2 - layout.maxScroll();
        assertTrue(frame.graph().contains(mouseX, mouseY));
        assertEquals(15, layout.nodeAt(mouseX, mouseY, layout.maxScroll(), DagLayer.ALL));
        assertEquals(-1, layout.nodeAt(mouseX, box.y(), 0, DagLayer.ALL));
    }

    @Test
    void forkBranchesHitIndependentlyAndDoNotDependOnReplyListOrder() {
        var a = reply(List.of(node(7), node(4), node(1)), List.of(edge(21, 7, 4), edge(3, 7, 1)));
        var b = reply(List.of(node(1), node(4), node(7)), List.of(edge(3, 7, 1), edge(21, 7, 4)));
        var frame = DagLayout.frame(427, 240);
        var layout = DagLayout.create(frame, a);
        var reordered = DagLayout.create(frame, b);
        assertEquals(reordered.nodes(), layout.nodes());
        assertEquals(reordered.wires(), layout.wires());
        for (var wire : layout.wires()) {
            var tip = wire.arrow().get(1);
            assertEquals(wire.id(), layout.edgeAt(tip.x(), tip.y(), 0, DagLayer.ALL));
        }
    }

    private static NodeView node(int id) {
        return new NodeView(id, "minecraft:chest", new BlockPos(id, 64, 0),
                ResourceLocation.withDefaultNamespace("chest"), Direction.UP, Direction.DOWN,
                List.of(new Port(id, MediaType.ITEM, RelativeFace.UP.code())));
    }

    private static EdgeView edge(int id, int from, int to) {
        return edge(id, from, to, EdgeRole.NORMAL);
    }

    private static EdgeView edge(int id, int from, int to, EdgeRole role) {
        return new EdgeView(id, from, to, List.of(), true, -1, "paused", 0, MediaType.ITEM,
                RelativeFace.UP.code(), RelativeFace.UP.code(),
                role, 0, ThresholdRule.NONE);
    }

    private static Reply reply(List<NodeView> nodes, List<EdgeView> edges) {
        return new Reply("line-1", false, nodes, edges, "ok");
    }
}
