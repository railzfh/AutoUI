package dev.autoui.client.dag;

import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;

import java.util.Objects;

/** Read cadence, confirmed snapshot focus and notices for one open canvas. */
final class DagRefresh {
    private static final int READ_INTERVAL = 12, RESPONSE_TICKS = 50, NOTICE_TICKS = 90;
    private static final String RESTART_REQUIRED = "edge_restart_required", EDGE_UPDATED = "edge_updated";
    private final DagEditor editor;
    private final DagViewport viewport;
    private int requestedEdge, restoreNode = -1;
    private int ticks, nextRead, responseAt, lastSnapshotTick, noticeUntil;
    private boolean awaitingSnapshot = true, reading, editWasActive;
    private String notice;

    DagRefresh(DagEditor editor, DagViewport viewport, int requestedEdge) {
        this.editor = editor;
        this.viewport = viewport;
        this.requestedEdge = requestedEdge;
    }

    void reopen() {
        awaitingSnapshot = true;
        nextRead = ticks;
        abandon();
    }

    void tick() { ticks++; }
    boolean syncDue() { return ticks % 20 == 0; }
    boolean readDue() { return !reading && ticks >= nextRead; }
    boolean reading() { return reading; }
    boolean expired() { return ticks >= responseAt; }
    void postponeRead() { nextRead = ticks + READ_INTERVAL; }

    void waitForReply(boolean read) {
        reading = read;
        responseAt = ticks + RESPONSE_TICKS;
    }

    void beginEdit(Change change, Snapshot live) {
        waitForReply(false);
        editWasActive = change instanceof Apply apply && apply.operation().op() == Op.TOGGLE_EDGE
                && lineWasActive(editor.snapshot(), live);
    }

    void abandon() {
        reading = false;
        editWasActive = false;
    }

    boolean ready() {
        var snapshot = editor.snapshot();
        return !awaitingSnapshot && snapshot != null && snapshot.revision() != null;
    }

    boolean fresh() { return !awaitingSnapshot && ticks - lastSnapshotTick <= 2 * READ_INTERVAL + 8; }

    void rememberNode(int id) { restoreNode = id; }

    void receive(Reply reply) {
        reading = false;
        editor.receive(reply);
        viewport.update(editor.snapshot());
        if (editor.snapshot() != null && editor.expectedLine().equals(reply.lineId())) {
            confirmSnapshot();
            if (requestedEdge >= 0) {
                selectEdge(requestedEdge);
                requestedEdge = -1;
            }
            if (restoreNode >= 0) {
                editor.focusNode(restoreNode);
                restoreNode = -1;
            }
        }
        postponeRead();
    }

    void selectEdge(int id) {
        editor.selectEdge(id);
        if (editor.edge() != null) viewport.revealEdge(editor.edge().id());
    }

    void jumped() {
        requestedEdge = -1;
        confirmSnapshot();
        notice = null;
    }

    private void confirmSnapshot() {
        awaitingSnapshot = false;
        lastSnapshotTick = ticks;
    }

    void edited(Change change, Result result) {
        showNotice(editNotice(change, result, editWasActive));
        editWasActive = false;
    }

    void showNotice(String key) {
        notice = key;
        noticeUntil = ticks + NOTICE_TICKS;
    }

    String phase(Snapshot live) {
        if (ticks < noticeUntil && notice != null && !"ok".equals(notice)
                && (editor.mode() == Mode.SELECT || "timeout".equals(notice) || edgeToggleNotice(notice))) return notice;
        if (!"ok".equals(editor.diagnostic())) return editor.diagnostic();
        var snapshot = editor.snapshot();
        if (awaitingSnapshot || snapshot == null) return "connecting";
        return switch (editor.mode()) {
            case EDGE_POLICY -> "edge_policy";
            case RELAY_TARGET -> "relay_target";
            case SELECT -> live != null && live.resumePending() ? "resume_pending" : snapshot.running() ? "running" : "paused";
        };
    }

    static boolean edgeToggleNotice(String key) { return RESTART_REQUIRED.equals(key) || EDGE_UPDATED.equals(key); }
    static boolean restartNotice(String key) { return RESTART_REQUIRED.equals(key); }

    static boolean lineWasActive(Reply graph, Snapshot live) {
        // The live snapshot can lag the confirmed edit and still show the previous run state.
        return graph != null && (graph.running() || live != null && live.canStop()
                && Objects.equals(graph.lineId(), live.lineId()) && Objects.equals(graph.revision(), live.graphRevision()));
    }

    private static String editNotice(Change change, Result result, boolean wasActive) {
        var diagnostic = result.view().diagnostic();
        if (!"ok".equals(diagnostic)) return "held".equals(diagnostic) ? "pending" : diagnostic;
        return switch (change) {
            case Apply apply when apply.operation().op() == Op.ADD_NODE -> "relay_added";
            case Apply apply when apply.operation().op() == Op.TOGGLE_EDGE && result.step() != null
                    && !result.view().running() && apply.operation().expectedLine().equals(result.view().lineId()) ->
                    wasActive ? RESTART_REQUIRED : EDGE_UPDATED;
            case Copy ignored -> "rules_copied";
            case Paste ignored -> "rules_pasted";
            case null, default -> "ok";
        };
    }
}
