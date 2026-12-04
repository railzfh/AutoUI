package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static org.junit.jupiter.api.Assertions.*;

class DagSocketDragTest {
    @Test
    void oneOutputAndOneInputConnectDirectlyWithoutOpeningAFacePicker() {
        var editor = new DagEditor("line-2");
        var from = endpoints(5, List.of(new Port(5, CHEMICAL, 3, Port.OUTPUT)));
        var to = endpoints(7, List.of(new Port(7, CHEMICAL, 4, Port.INPUT)));
        editor.receive(new Reply("line-2", false, List.of(from, to), List.of(), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, UUID.randomUUID()));
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        var output = layout.port(5, CHEMICAL, true).center();
        var input = layout.port(7, CHEMICAL, false).center();

        assertTrue(drag.press(layout, 0, output.x(), output.y(), true, EdgeRole.NORMAL));
        assertTrue(drag.captured());
        drag.update(layout, 0, input.x(), input.y(), true);
        assertNull(drag.picker());
        assertEquals(new Request("line-2", Op.ADD_EDGE, 5, 7, CHEMICAL, 3, 4),
                drag.release(layout, 0, input.x(), input.y(), true));
    }

    @Test
    void exposesSixExactSocketsPerGroupAndDropsOnTheChosenInputInANarrowCanvas() {
        var editor = editor(List.of(), UUID.randomUUID());
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        start(drag, layout);
        var input = layout.port(7, CHEMICAL, false).center();
        drag.update(layout, 0, input.x(), input.y(), true);

        assertTrue(drag.compatible(layout.port(7, CHEMICAL, false)));
        assertFalse(drag.compatible(layout.port(7, MediaType.ITEM, false)));
        assertFalse(drag.compatible(layout.port(5, CHEMICAL, false)));
        assertEquals(6, drag.picker().cells().size());
        var preview = drag.path(layout, 0, input.x(), input.y());
        assertEquals(layout.port(5, CHEMICAL, true).anchor(2), preview.getFirst());
        assertEquals(input, preview.getLast());
        assertTrue(preview.size() > 2);

        var down = cell(drag, 5);
        var actual = drag.release(layout, 0, down.x() + 1, down.bottom() - 1, true);
        assertEquals(new Request("line-2", Op.ADD_EDGE, 5, 7, CHEMICAL, 2, 5), actual);
        assertFalse(drag.captured());
        assertTrue(editor.snapshot().edges().isEmpty(), "only the server applies the new edge");
    }

    @Test
    void releasingOnTheCollapsedGroupDoesNotGuessAFace() {
        var editor = editor(List.of(), UUID.randomUUID());
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        start(drag, layout);
        var input = layout.port(7, CHEMICAL, false).center();
        assertNull(drag.release(layout, 0, input.x(), input.y(), true));
        assertFalse(drag.captured());
    }

    @Test
    void aRevisionChangeCancelsTheWireEvenWhenTheSameSocketsAreStillVisible() {
        var editor = editor(List.of(), UUID.randomUUID());
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        start(drag, layout);
        var input = layout.port(7, CHEMICAL, false).center();
        drag.update(layout, 0, input.x(), input.y(), true);
        var down = cell(drag, 5);

        editor.receive(reply(List.of(), UUID.randomUUID()));
        assertNull(drag.release(layout, 0, down.x() + 1, down.y() + 1, true));
        assertFalse(drag.captured());
    }

    @Test
    void cancelKeepsThePointerCapturedUntilReleaseWithoutSubmitting() {
        var editor = editor(List.of(), UUID.randomUUID());
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        start(drag, layout);
        var input = layout.port(7, CHEMICAL, false).center();
        drag.update(layout, 0, input.x(), input.y(), true);
        var down = cell(drag, 5);

        drag.cancel();
        assertTrue(drag.captured(), "the canvas must not treat the rest of this gesture as a card drag");
        assertNull(drag.release(layout, 0, down.x() + 1, down.y() + 1, true));
        assertFalse(drag.captured());
    }

    @Test
    void scrollingTheInputSocketOffscreenInvalidatesItsOpenFacePicker() {
        var editor = new DagEditor("line-2");
        var nodes = IntStream.rangeClosed(5, 10).filter(i -> i != 6).mapToObj(DagSocketDragTest::node).toList();
        editor.receive(new Reply("line-2", false, nodes, List.of(), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, UUID.randomUUID()));
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        start(drag, layout);
        var input = layout.port(7, CHEMICAL, false).center();
        drag.update(layout, 0, input.x(), input.y(), true);
        var down = cell(drag, 5);

        assertTrue(input.y() - layout.maxScroll() < layout.frame().graph().y());
        assertNull(drag.release(layout, layout.maxScroll(), down.x() + 1, down.y() + 1, true));
    }

    @Test
    void duplicateFacesAndForwardCyclesAreNotOfferedAsValidInputs() {
        var duplicate = new EdgeView(0, 5, 7, List.of(), true, -1, "paused", 0, CHEMICAL, 2, 5);
        var editor = editor(List.of(duplicate), UUID.randomUUID());
        assertEquals(List.of(0, 1, 2, 3, 4), editor.wireTargets(5, CHEMICAL, 2, EdgeRole.NORMAL).get(7));
        assertTrue(editor.wireTargets(7, CHEMICAL, 0, EdgeRole.NORMAL).isEmpty());
        assertEquals(List.of(0, 1, 2, 3, 4, 5), editor.wireTargets(7, CHEMICAL, 0, EdgeRole.FEEDBACK).get(5));
    }

    @Test
    void aCardBodyPressNeverUsesItsAdjacentOutputHitBox() {
        var editor = editor(List.of(), UUID.randomUUID());
        var layout = layout(editor);
        var drag = new DagSocketDrag(editor);
        var socket = layout.port(5, CHEMICAL, true).center();
        double x = layout.node(5).box().right() - .5;

        assertEquals(5, layout.nodeAt(x, socket.y(), 0, DagLayer.ALL));
        assertFalse(drag.press(layout, 0, x, socket.y(), true, EdgeRole.NORMAL));
        assertFalse(drag.captured());
    }

    private static DagLayout.Rect cell(DagSocketDrag drag, int face) {
        return drag.picker().cells().stream().filter(cell -> cell.face() == face).findFirst().orElseThrow().box();
    }

    private static void start(DagSocketDrag drag, DagLayout layout) {
        var origin = layout.port(5, CHEMICAL, true).center();
        drag.update(layout, 0, origin.x(), origin.y(), true);
        assertEquals(6, drag.picker().cells().size());
        for (var cell : drag.picker().cells()) {
            var box = cell.box();
            assertTrue(layout.frame().graph().contains(box.x(), box.y()));
            assertTrue(layout.frame().graph().contains(box.right() - 1, box.bottom() - 1));
        }
        var left = cell(drag, 2);
        assertTrue(drag.press(layout, 0, left.x() + 1, left.y() + 1, true, EdgeRole.NORMAL));
        assertTrue(drag.captured());
    }

    private static DagLayout layout(DagEditor editor) {
        return DagLayout.create(DagLayout.frame(320, 180), editor.snapshot());
    }

    private static DagEditor editor(List<EdgeView> edges, UUID revision) {
        var editor = new DagEditor("line-2");
        editor.receive(reply(edges, revision));
        return editor;
    }

    private static Reply reply(List<EdgeView> edges, UUID revision) {
        return new Reply("line-2", false, List.of(node(5), node(7)), edges, "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, revision);
    }

    private static NodeView node(int id) {
        return endpoints(id, Arrays.stream(MediaType.values())
                .flatMap(type -> IntStream.range(0, 6).mapToObj(face -> new Port(id, type, face))).toList());
    }

    private static NodeView endpoints(int id, List<Port> ports) {
        return new NodeView(id, "Device", new BlockPos(id, 64, 0), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, ports);
    }
}
