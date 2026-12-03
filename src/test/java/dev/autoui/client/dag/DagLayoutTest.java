package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagLayoutTest {
    @Test
    void chromeFitsScaleThreeAndVanillaMinimumWidthsWithoutCollisions() {
        for (int width : new int[] {320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            assertTrue(frame.toolbar().bottom() < frame.board().y());
            assertTrue(frame.board().right() < frame.inspector().x());
            assertTrue(frame.inspector().bottom() < frame.footer().y());
            assertTrue(frame.footer().bottom() < 240);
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
        assertEquals(15, layout.nodeAt(mouseX, mouseY, layout.maxScroll()));
        assertEquals(-1, layout.nodeAt(mouseX, box.y(), 0));
    }

    @Test
    void forkBranchesHitIndependentlyAndDoNotDependOnReplyListOrder() {
        var a = reply(List.of(node(7), node(4), node(1)), List.of(edge(21, 7, 4), edge(3, 7, 1)));
        var b = reply(List.of(node(1), node(4), node(7)), List.of(edge(3, 7, 1), edge(21, 7, 4)));
        var frame = DagLayout.frame(427, 240);
        var layout = DagLayout.create(frame, a);
        assertEquals(DagLayout.create(frame, b), layout);
        for (var wire : layout.wires()) {
            var tip = wire.arrow().get(1);
            assertEquals(wire.id(), layout.edgeAt(tip.x(), tip.y(), 0));
        }
    }

    private static NodeView node(int id) {
        return new NodeView(id, "minecraft:chest", new BlockPos(id, 64, 0),
                ResourceLocation.withDefaultNamespace("chest"), Direction.UP, Direction.DOWN);
    }

    private static EdgeView edge(int id, int from, int to) {
        return new EdgeView(id, from, to, List.of(), true, -1, "paused", 0);
    }

    private static Reply reply(List<NodeView> nodes, List<EdgeView> edges) {
        return new Reply("line-1", false, nodes, edges, "ok");
    }
}
