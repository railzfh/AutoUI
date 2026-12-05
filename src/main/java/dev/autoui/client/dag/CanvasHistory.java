package dev.autoui.client.dag;

import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.UUID;

import static dev.autoui.logistics.productivity.CanvasEditNetwork.HISTORY_LIMIT;

final class CanvasHistory {
    private enum Intent { CHANGE, UNDO, REDO }
    record Pending(Ticket ticket, Change change, Intent intent) {
        UUID id() { return ticket.id(); }
    }

    private final ArrayDeque<Step> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
    private final HostToken host;
    private String line;
    private UUID revision, clipboard;
    private Pending pending;

    CanvasHistory(HostToken host) { this.host = host; }

    void observe(String nextLine, UUID nextRevision) {
        if (!Objects.equals(line, nextLine) || !Objects.equals(revision, nextRevision)) {
            undo.clear();
            redo.clear();
            clipboard = null;
            abandon();
        }
        line = nextLine;
        revision = nextRevision;
    }

    boolean canUndo() { return pending == null && !undo.isEmpty(); }
    boolean canRedo() { return pending == null && !redo.isEmpty(); }
    UUID clipboard() { return clipboard; }
    Pending pending() { return pending; }

    Request begin(Change change) { return begin(change, Intent.CHANGE); }
    Ticket beginExternal() { return prepare(null, Intent.CHANGE); }
    Request undo() { return canUndo() ? begin(new Restore(undo.getLast().before()), Intent.UNDO) : null; }
    Request redo() { return canRedo() ? begin(new Restore(redo.getLast().after()), Intent.REDO) : null; }

    private Request begin(Change change, Intent intent) {
        var ticket = prepare(change, intent);
        return ticket == null ? null : new Request(ticket.host(), ticket.id(), ticket.line(), ticket.expectedRevision(), change);
    }

    private Ticket prepare(Change change, Intent intent) {
        if (revision == null || pending != null) return null;
        var ticket = new Ticket(host, UUID.randomUUID(), line, revision);
        pending = new Pending(ticket, change, intent);
        return ticket;
    }

    boolean accept(Result result) {
        if (pending == null || !pending.id().equals(result.id())) return false;
        var view = result.view();
        var completed = pending.intent();
        abandon();
        if (!"ok".equals(view.diagnostic())) {
            if ("stale".equals(view.diagnostic()) || "edit_conflict".equals(view.diagnostic())
                    || "edit_applied_refresh".equals(view.diagnostic())
                    || "denied".equals(view.diagnostic()) && view.lineId() == null) observe(null, null);
            if (view.revision() != null) observe(view.lineId(), view.revision());
            if ("clipboard_stale".equals(view.diagnostic())) clipboard = null;
            return true;
        }
        if (!line.equals(view.lineId()) || view.revision() == null) {
            observe(null, null);
            return true;
        }
        revision = view.revision();
        switch (completed) {
            case UNDO -> redo.addLast(undo.removeLast());
            case REDO -> undo.addLast(redo.removeLast());
            case CHANGE -> {
                if (result.step() != null) {
                    undo.addLast(result.step());
                    if (undo.size() > HISTORY_LIMIT) undo.removeFirst();
                    redo.clear();
                }
                if (result.clipboard() != null) clipboard = result.clipboard();
            }
        }
        return true;
    }

    void abandon() {
        pending = null;
    }
}
