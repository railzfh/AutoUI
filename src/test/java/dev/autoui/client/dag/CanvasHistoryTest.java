package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CanvasHistoryTest {
    private static final String LINE = "line-1";
    private static final HostToken HOST = new HostToken(id(700), id(701), ResourceLocation.parse("minecraft:overworld"));
    private final CanvasHistory history = new CanvasHistory(HOST);

    @Test
    void newEditsAndExternalFilterTicketsKeepTheScreenHost() {
        history.observe(LINE, id(1));

        assertEquals(HOST, history.begin(removeEdge()).host());
        history.abandon();
        assertEquals(HOST, history.beginExternal().host());
    }

    @Test
    void rejectionCannotMoveTheUndoOrRedoCursor() {
        history.observe(LINE, id(1));
        var step = commit(2);
        var undo = history.undo();
        assertEquals(new Restore(step.before()), undo.change());
        assertFalse(history.accept(result(id(99), LINE, 3, "ok", null)));
        assertTrue(history.accept(result(undo.id(), LINE, 2, "held", null)));
        assertTrue(history.canUndo());
        assertFalse(history.canRedo());

        undo = history.undo();
        assertTrue(history.accept(result(undo.id(), LINE, 3, "ok", null)));
        assertFalse(history.canUndo());
        assertEquals(new Restore(step.after()), history.redo().change());
    }

    @Test
    void staleOrSwitchedStateClearsHistoryAndIgnoresLateReplies() {
        history.observe(LINE, id(1));
        commit(2);
        var old = history.undo();
        history.observe("line-2", id(3));
        assertFalse(history.accept(result(old.id(), LINE, 4, "ok", null)));
        assertFalse(history.canUndo());
        assertFalse(history.canRedo());

        history.observe(LINE, id(5));
        commit(6);
        var undo = history.undo();
        assertTrue(history.accept(result(undo.id(), LINE, 7, "edit_conflict", null)));
        assertFalse(history.canUndo());
        assertEquals(id(7), history.begin(removeEdge()).expectedRevision());
    }

    @Test
    void keepsTwentyConfirmedTopologyEditsAndNoOpDoesNotEraseRedo() {
        history.observe(LINE, id(1));
        for (int i = 2; i <= 23; i++) commit(i);
        for (int i = 0; i < 20; i++) {
            var undo = history.undo();
            assertNotNull(undo);
            assertTrue(history.accept(result(undo.id(), LINE, 24 + i, "ok", null)));
        }
        assertFalse(history.canUndo());
        var noOp = history.begin(removeEdge());
        history.accept(result(noOp.id(), LINE, 43, "ok", null));
        assertTrue(history.canRedo());
        commit(44);
        assertFalse(history.canRedo());
    }

    @Test
    void aTimedOutEditIsNeverRecordedAndAnUnexpectedReadInvalidatesOlderHistory() {
        history.observe(LINE, id(1));
        commit(2);
        var edit = history.begin(removeEdge());
        history.abandon();
        assertFalse(history.accept(result(edit.id(), LINE, 3, "ok", new Step(id(101), id(102)))));
        assertTrue(history.canUndo());
        history.observe(LINE, id(3));
        assertFalse(history.canUndo());
    }

    @Test
    void featureChannelUsesTheSameAcknowledgementAndUndoHistory() {
        history.observe(LINE, id(1));
        var write = history.beginExternal();
        assertEquals(id(1), write.expectedRevision());
        assertNull(history.begin(removeEdge()));
        history.accept(result(write.id(), LINE, 1, "invalid", null));
        assertFalse(history.canUndo());

        var accepted = history.beginExternal();
        var step = new Step(id(101), id(102));
        history.accept(result(accepted.id(), LINE, 2, "ok", step));
        assertEquals(new Restore(step.before()), history.undo().change());
    }

    @Test
    void compactAppliedReceiptKeepsTheNewCompareRevisionAndOnlyAuthorizedUndoTokens() {
        history.observe(LINE, id(1));
        var edit = history.begin(removeEdge());
        var step = new Step(id(101), id(102));
        var compact = new DagNetwork.Reply(LINE, false, List.of(), List.of(), "ok", ExecutionProfile.DEFAULT,
                -1, -1, -1, Map.of(), id(2), GraphState.LIMIT);
        assertTrue(history.accept(new Result(edit.id(), compact, step, null)));
        var undo = history.undo();
        assertEquals(id(2), undo.expectedRevision());
        assertEquals(new Restore(step.before()), undo.change());
        var redacted = new Result(undo.id(), new DagNetwork.Reply(null, false, List.of(), List.of(), "edit_applied_refresh"), null, null);
        assertTrue(history.accept(redacted));
        assertTrue(redacted.applied());
        assertFalse(history.canRedo());
        assertNull(history.begin(removeEdge()), "refresh the current authority before making another edit");
    }

    private Step commit(int version) {
        var edit = history.begin(removeEdge());
        assertNotNull(edit);
        var step = new Step(id(100 + version), id(101 + version));
        assertTrue(history.accept(result(edit.id(), LINE, version, "ok", step)));
        return step;
    }

    private static Apply removeEdge() {
        return new Apply(new DagNetwork.Request(LINE, DagNetwork.Op.REMOVE_EDGE, 0, -1));
    }

    private static Result result(UUID request, String line, int version, String diagnostic, Step step) {
        return new Result(request, new DagNetwork.Reply(line, false, List.of(), List.of(),
                diagnostic, dev.autoui.logistics.dag.ExecutionProfile.DEFAULT, -1, -1, -1, id(version)), step, null);
    }

    private static UUID id(int value) { return new UUID(0, value); }
}
