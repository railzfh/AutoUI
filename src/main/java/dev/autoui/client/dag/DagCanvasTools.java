package dev.autoui.client.dag;

import dev.autoui.client.UiPainter;
import dev.autoui.client.dag.DagLayout.Frame;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.dag.DagScreen.Control;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

final class DagCanvasTools {
    private static final int ICON = 17, GAP = 3, TOOLS = 6;
    enum Symbol { UNDO, REDO, LAYOUT, FIND, COPY, PASTE, LEFT, RIGHT, LOCATE }
    private record Drag(int node, UUID revision, double x, double y, double grabX, double grabY) {}

    private final DagScreen screen;
    private final DagEditor editor;
    private final CanvasHistory history;
    private final Control undo, redo, layout, find, copy, paste, previous, next, locate, result;
    private final EditBox query;
    private final Rect count;
    private List<CanvasSearch.Hit> matches = List.of();
    private boolean searching, focusAfterClick;
    private int index;
    private Drag drag;
    private CanvasPosition preview;

    DagCanvasTools(DagScreen screen, DagEditor editor, CanvasHistory history, Frame frame, DagCanvasTools previousTools) {
        this.screen = screen;
        this.editor = editor;
        this.history = history;
        int x = titleLimit(frame) + 5, y = 4;
        undo = icon(new Rect(x, y, ICON, ICON), Symbol.UNDO, "undo", () -> screen.restore(false));
        redo = icon(new Rect(x += ICON + GAP, y, ICON, ICON), Symbol.REDO, "redo", () -> screen.restore(true));
        layout = icon(new Rect(x += ICON + GAP, y, ICON, ICON), Symbol.LAYOUT, "auto_layout", this::autoLayout);
        copy = icon(new Rect(x += ICON + GAP, y, ICON, ICON), Symbol.COPY, "copy_rules", this::copy);
        paste = icon(new Rect(x += ICON + GAP, y, ICON, ICON), Symbol.PASTE, "paste_rules", this::paste);
        find = icon(new Rect(x + ICON + GAP, y, ICON, ICON), Symbol.FIND, "search", () -> {
            showSearch(!searching);
            focusAfterClick = searching;
        });

        var row = frame.layers();
        result = screen.control(frame.recordType(), Component.empty(), this::focusMatch, "canvas.search");
        locate = icon(new Rect(row.right() - ICON, row.y(), ICON, ICON), Symbol.LOCATE, "search_locate", this::locate);
        next = icon(new Rect(locate.getX() - GAP - ICON, row.y(), ICON, ICON), Symbol.RIGHT, "search_next", () -> step(1));
        count = new Rect(next.getX() - GAP - 29, row.y(), 29, row.height());
        previous = icon(new Rect(count.x() - GAP - ICON, row.y(), ICON, ICON), Symbol.LEFT, "search_previous", () -> step(-1));
        query = screen.field(new Rect(row.x(), row.y(), previous.getX() - row.x() - GAP, row.height()), t("canvas.search"));
        query.setMaxLength(130);
        query.setHint(t("canvas.search"));
        if (previousTools != null) {
            searching = previousTools.searching;
            query.setValue(previousTools.query.getValue());
            matches = previousTools.matches;
            index = previousTools.index;
        }
        query.setResponder(ignored -> search(true));
    }

    static int titleLimit(Frame frame) { return frame.toolbar().right() - TOOLS * (ICON + GAP) - 2; }
    boolean searching() { return searching; }

    private Control icon(Rect box, Symbol symbol, String key, Runnable action) {
        var button = screen.control(box, t("canvas." + key), action, "canvas." + key);
        button.symbol = symbol;
        return button;
    }

    void update(boolean ready) {
        var edge = editor.edge();
        find.selected = searching;
        undo.active = ready && history.canUndo();
        redo.active = ready && history.canRedo();
        layout.active = ready && editor.snapshot().nodes().stream().anyMatch(node -> node.layout() != null);
        copy.active = ready && edge != null;
        paste.active = copy.active && history.clipboard() != null;
        query.setVisible(searching);
        query.setTextColor(screen.c(TEXT));
        previous.visible = next.visible = locate.visible = result.visible = searching;
        previous.active = next.active = matches.size() > 1;
        var hit = match();
        result.active = searching && hit != null;
        result.setMessage(hit == null ? Component.literal("—") : Component.literal(
                "#" + (hit.edge() < 0 ? hit.node() : hit.edge()) + " " + hit.label()));
        locate.active = result.active && screen.canLocate() && editor.node(hit.node()) != null && editor.node(hit.node()).pos() != null;
    }

    void draw(UiPainter painter) {
        if (!searching) return;
        var text = Component.literal(matches.isEmpty() ? "0/0" : (index + 1) + "/" + matches.size());
        int inset = Math.max(0, (count.width() - painter.width(text, false)) / 2);
        painter.textLine(text, count.x() + inset, count.y() + 5, count.width() - inset, screen.c(MUTED), false);
    }

    boolean keyPressed(int key, int modifiers) {
        boolean controlDown = Screen.hasControlDown() || (modifiers & GLFW.GLFW_MOD_CONTROL) != 0;
        boolean shiftDown = Screen.hasShiftDown() || (modifiers & GLFW.GLFW_MOD_SHIFT) != 0;
        if (key == GLFW.GLFW_KEY_ESCAPE && drag != null) {
            cancelDrag();
            return true;
        }
        if (key == GLFW.GLFW_KEY_ESCAPE && searching) {
            showSearch(false);
            return true;
        }
        if (controlDown && key == GLFW.GLFW_KEY_F) {
            showSearch(true);
            return true;
        }
        if (query.isFocused() && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            step(shiftDown ? -1 : 1);
            return true;
        }
        if (!controlDown || screen.getFocused() instanceof EditBox) return false;
        var control = switch (key) {
            case GLFW.GLFW_KEY_Z -> shiftDown ? redo : undo;
            case GLFW.GLFW_KEY_Y -> redo;
            case GLFW.GLFW_KEY_C -> copy;
            case GLFW.GLFW_KEY_V -> paste;
            default -> null;
        };
        if (control == null || !control.active) return false;
        control.onPress();
        return true;
    }

    private void showSearch(boolean visible) {
        searching = visible;
        if (visible) {
            screen.setFocused(query);
            search(false);
            focusMatch();
        } else {
            releaseFocus();
            screen.resetCanvasPan();
        }
        screen.updateControls();
    }

    void releaseFocus() { if (screen.getFocused() == query) screen.setFocused(null); }

    void afterClick() {
        if (focusAfterClick && searching) screen.setFocused(query);
        focusAfterClick = false;
    }

    void refreshSearch() {
        if (drag != null && !Objects.equals(drag.revision(), revision())) cancelDrag();
        if (searching) search(false);
    }

    void reset() {
        cancelDrag();
        searching = false;
        query.setValue("");
        matches = List.of();
        index = 0;
        screen.resetCanvasPan();
        releaseFocus();
    }

    private CanvasSearch.Hit match() { return matches.isEmpty() ? null : matches.get(index); }

    private void focusMatch() {
        var hit = match();
        if (hit == null) return;
        screen.focusCanvasNode(hit.node());
        if (hit.edge() >= 0) {
            if (editor.edge(hit.edge()) == null) editor.layer(DagLayer.ALL);
            editor.selectEdge(hit.edge());
            screen.updateControls();
        }
    }

    private void search(boolean newQuery) {
        var snapshot = editor.snapshot();
        var old = match();
        var found = CanvasSearch.results(query.getValue(), snapshot, node -> nodeName(node).getString(),
                (edge, rule) -> rule.startsWith("#") ? rule : filterResource(edge.type(), rule, false).getString());
        if (!newQuery && matches.equals(found)) return;
        matches = found;
        index = newQuery || old == null ? 0 : Math.max(0, matches.indexOf(old));
        if (!matches.isEmpty() && (newQuery || !Objects.equals(match(), old))) focusMatch();
        else screen.updateControls();
    }

    private void step(int step) {
        if (matches.isEmpty()) return;
        index = Math.floorMod(index + step, matches.size());
        focusMatch();
    }

    private void locate() {
        if (match() == null) return;
        screen.focusCanvasNode(match().node());
        screen.locateNode();
    }

    private void autoLayout() { screen.submit(new AutoLayout()); }
    private void copy() { if (editor.edge() != null) screen.submit(new Copy(editor.edge().id())); }
    private void paste() {
        if (editor.edge() != null && history.clipboard() != null) screen.submit(new Paste(editor.edge().id(), history.clipboard()));
    }

    void arm(int node, double x, double y) {
        var drawn = screen.graphLayout().node(node);
        if (drawn != null) {
            var box = drawn.box();
            drag = new Drag(node, revision(), x, y, x - box.x(), y + screen.graphScroll() - box.y());
        }
    }

    boolean drag(double x, double y) {
        if (drag == null) return false;
        if (!screen.ready() || !Objects.equals(drag.revision(), revision())) {
            cancelDrag();
        } else if (preview != null || Math.hypot(x - drag.x(), y - drag.y()) >= 3) {
            var position = screen.graphLayout().canvasPosition(drag.node(), x - drag.grabX(),
                    y + screen.graphScroll() - drag.grabY());
            if (position != null && !position.equals(preview)) {
                preview = position;
                screen.previewMove(drag.node(), position);
            }
        }
        return true;
    }

    boolean release(double x, double y) {
        if (drag == null) return false;
        drag(x, y);
        if (drag != null) {
            var move = preview == null ? null : new Move(drag.node(), preview);
            cancelDrag();
            if (move != null) screen.submit(move);
        }
        return true;
    }

    void cancelDrag() {
        drag = null;
        if (preview != null) {
            preview = null;
            screen.refreshLayout();
        }
    }

    private UUID revision() { return editor.snapshot() == null ? null : editor.snapshot().revision(); }
}
