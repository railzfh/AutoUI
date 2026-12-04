package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Apply;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Step;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagRefreshTest {
    private static final String LINE = "line-1";
    private static final Apply TOGGLE = new Apply(new Request(LINE, Op.TOGGLE_EDGE, 0, -1));
    private static final UUID BEFORE = new UUID(0, 1), AFTER = new UUID(0, 2);

    @Test
    void turningOffTheLastEnabledEdgeMustNotSuggestAnImpossibleRestart() {
        var refresh = freshCanvas();
        refresh.receive(reply("ok", true, true, BEFORE));
        var staleRunning = live(LINE, BEFORE, true, false);
        refresh.beginEdit(TOGGLE, staleRunning);
        var result = result("ok", false, false, true);
        refresh.receive(result.view());
        refresh.edited(TOGGLE, result);
        assertEquals("paused", refresh.phase(staleRunning));
        assertNull(DagRefresh.currentLive(result.view(), staleRunning));
        assertEquals(BlockingReason.NO_ENABLED_EDGE, DagRefresh.startBlocker(result.view(), null));
    }

    @Test
    void restartHintWaitsForTheConsoleSnapshotThatCanActuallyStartTheLine() {
        var refresh = freshCanvas();
        refresh.receive(reply("ok", true, true, BEFORE));
        refresh.beginEdit(TOGGLE, null);
        var result = result("ok", false, true, true);
        refresh.receive(result.view());
        refresh.edited(TOGGLE, result);
        assertEquals("paused", refresh.phase(live(LINE, BEFORE, true, false)));
        assertEquals("edge_restart_required", refresh.phase(live(LINE, AFTER, false, false)));
    }

    @Test
    void editingAnAlreadyPausedLineDoesNotClaimToHaveInterruptedIt() {
        var before = reply("ok", false, false, BEFORE);
        assertEquals("edge_updated", phaseAfterEdit(before, result("ok", false, true, true)));
    }

    @Test
    void rejectedAndUnchangedEditsDoNotClaimTheLineWasPaused() {
        var before = reply("ok", true, true, BEFORE);
        assertEquals("pending", phaseAfterEdit(before, result("held", true, true, false)));
        assertEquals("edit_conflict", phaseAfterEdit(before, result("edit_conflict", true, true, false)));
        assertEquals("paused", phaseAfterEdit(before, result("ok", false, true, false)));
        assertEquals("running", phaseAfterEdit(before, result("ok", true, false, true)));
    }

    @Test
    void onlyTheSameLineAndRevisionCanSupplyPendingResumeToEdgeToggleFeedback() {
        var paused = reply("ok", false, true, BEFORE);
        assertTrue(DagRefresh.lineWasActive(reply("ok", true, true, BEFORE), null));
        assertFalse(DagRefresh.lineWasActive(reply("ok", true, true, BEFORE), live(LINE, BEFORE, false, false)));
        assertTrue(DagRefresh.lineWasActive(paused, live(LINE, BEFORE, false, true)));
        assertFalse(DagRefresh.lineWasActive(paused, live("line-2", BEFORE, false, true)));
        assertFalse(DagRefresh.lineWasActive(paused, live(LINE, AFTER, true, false)));
    }

    @Test
    void throttledReadsDoNotConsumeFocusOrRefreshLocatingEvidence() {
        var editor = new DagEditor(LINE);
        var viewport = new DagViewport();
        viewport.resize(DagLayout.frame(320, 240), null);
        var refresh = new DagRefresh(editor, viewport, 0);
        refresh.reopen();
        assertTrue(refresh.readDue());
        refresh.waitForReply(true);
        assertFalse(refresh.readDue());

        var throttled = new Reply(null, false, List.of(), List.of(), "throttled");
        refresh.receive(throttled);
        assertFalse(refresh.ready());
        for (int i = 0; i < 11; i++) refresh.tick();
        assertFalse(refresh.readDue());
        refresh.tick();
        assertTrue(refresh.readDue());

        refresh.receive(reply("ok", false, true, BEFORE));
        assertTrue(refresh.ready());
        assertEquals(0, editor.edge().id(), "the requested edge still focuses on the first confirmed graph");
        for (int i = 0; i < 32; i++) refresh.tick();
        assertTrue(refresh.fresh());
        refresh.tick();
        refresh.receive(throttled);
        assertFalse(refresh.fresh());
        assertEquals(0, editor.edge().id());

        refresh.reopen();
        assertFalse(refresh.ready(), "returning from a child screen must wait for a new snapshot");
        assertFalse(refresh.fresh());
        assertTrue(refresh.readDue());
    }

    @Test
    void runtimeEdgeStateKeepsThePannedGeometryButAPortChangeRebuildsIt() {
        var viewport = new DagViewport();
        var before = reply("ok", true, true, BEFORE);
        viewport.resize(DagLayout.frame(320, 240), before);
        viewport.center(0);
        var panned = viewport.layout();
        assertNotEquals(0, panned.panOffset());

        viewport.update(reply("ok", false, false, AFTER));
        assertSame(panned, viewport.layout());

        var otherFace = new EdgeView(0, 0, 1, List.of(), false, -1, "paused", 0, ITEM,
                RelativeFace.DOWN.code(), RelativeFace.UP.code());
        viewport.update(new Reply(LINE, false, before.nodes(), List.of(otherFace), "ok"));
        assertEquals(panned.panOffset(), viewport.layout().panOffset());
        assertNotEquals(panned.wires().getFirst().path().getFirst(),
                viewport.layout().wires().getFirst().path().getFirst());
    }

    private static DagRefresh freshCanvas() {
        var viewport = new DagViewport();
        viewport.resize(DagLayout.frame(320, 240), null);
        return new DagRefresh(new DagEditor(LINE), viewport, -1);
    }

    private static String phaseAfterEdit(Reply before, Result result) {
        var refresh = freshCanvas();
        refresh.receive(before);
        refresh.beginEdit(TOGGLE, null);
        refresh.receive(result.view());
        refresh.edited(TOGGLE, result);
        return refresh.phase(null);
    }

    private static Result result(String diagnostic, boolean running, boolean edgeEnabled, boolean changed) {
        return new Result(new UUID(0, 3), reply(diagnostic, running, edgeEnabled, changed ? AFTER : BEFORE),
                changed ? new Step(new UUID(0, 4), new UUID(0, 5)) : null, null);
    }

    private static Reply reply(String diagnostic, boolean running, boolean edgeEnabled, UUID revision) {
        var edge = new EdgeView(0, 0, 1, List.of(), edgeEnabled, -1, running ? "running" : "paused", running ? 5 : 0,
                ITEM, RelativeFace.UP.code(), RelativeFace.UP.code());
        return new Reply(LINE, running, List.of(node(0), node(1)), List.of(edge), diagnostic, ExecutionProfile.DEFAULT,
                -1, -1, -1, revision);
    }

    private static NodeView node(int id) {
        return new NodeView(id, "Node " + id, new BlockPos(id, 64, 0), null, null, null,
                List.of(new Port(id, ITEM, RelativeFace.UP.code()), new Port(id, ITEM, RelativeFace.DOWN.code())));
    }

    private static Snapshot live(String id, UUID revision, boolean running, boolean pendingResume) {
        return new Snapshot(new LineSelection(id, "Intake", 0, 1, false), running, true, BlockingReason.NONE,
                -1, -1, List.of(), List.of(), 0, null, List.of(), ExecutionProfile.DEFAULT,
                null, true, pendingResume, pendingResume, revision);
    }
}
