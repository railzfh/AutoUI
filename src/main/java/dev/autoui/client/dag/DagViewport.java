package dev.autoui.client.dag;

import dev.autoui.client.dag.DagLayout.Frame;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.dag.CanvasPosition;

/** Owns the geometry and coordinates shared by rendering, picking and drag previews. */
final class DagViewport {
    private DagLayout layout;
    private Reply source;
    private int scroll, previewNode = -1;

    DagLayout layout() { return layout; }
    int scroll() { return scroll; }

    void resize(Frame frame, Reply snapshot) { replace(frame, snapshot, 0, -1, null); }
    void reflow(Frame frame, Reply snapshot) { replace(frame, snapshot, layout.panOffset(), -1, null); }
    void rebuild(Reply snapshot) { reflow(layout.frame(), snapshot); }

    void update(Reply snapshot) {
        if (!sameGeometry(source, snapshot)) rebuild(snapshot);
        source = snapshot;
    }

    void preview(Reply snapshot, int node, CanvasPosition position) {
        replace(layout.frame(), snapshot, layout.panOffset(), node, position);
    }

    void clearPreview(Reply snapshot) {
        if (previewNode >= 0) rebuild(snapshot);
    }

    private void replace(Frame frame, Reply snapshot, int pan, int node, CanvasPosition position) {
        double zoom = layout == null ? 1 : layout.zoom();
        layout = DagLayout.create(frame, snapshot, node, position).withCamera(pan, zoom);
        scroll = Math.min(scroll, layout.maxScroll());
        source = snapshot;
        previewNode = node;
    }

    void resetPan() { layout = layout.pan(0); }

    void center(int node) {
        layout = layout.panToNode(node);
        scroll = layout.centerNode(node, scroll);
    }

    void revealEdge(int edge) { scroll = layout.revealEdge(edge, scroll); }

    boolean scrollAt(double x, double y, double vertical) {
        if (!layout.frame().graph().contains(x, y) || layout.maxScroll() == 0) return false;
        scroll = Math.clamp(scroll - (int) Math.round(vertical * 24), 0, layout.maxScroll());
        return true;
    }

    boolean zoomAt(double x, double y, double wheel) {
        var area = layout.frame().graph();
        if (wheel == 0 || !area.contains(x, y)) return false;
        double zoom = Math.clamp(layout.zoom() * Math.pow(1.2, Math.signum(wheel)), .75, 2.5);
        double ratio = zoom / layout.zoom();
        int pan = (int)Math.round(x - area.x() - (x - area.x() - layout.panOffset()) * ratio);
        layout = layout.withCamera(pan, zoom);
        scroll = Math.clamp(Math.round((scroll + y - area.y()) * ratio - (y - area.y())), 0, layout.maxScroll());
        return true;
    }

    void move(double dx, double dy) {
        layout = layout.pan(layout.panOffset() + (int)Math.round(dx));
        scroll = Math.clamp(Math.round(scroll - dy), 0, layout.maxScroll());
    }

    private static boolean sameGeometry(Reply old, Reply next) {
        if (old == next) return true;
        if (old == null || next == null || !old.nodes().equals(next.nodes()) || old.edges().size() != next.edges().size()) return false;
        for (int i = 0; i < old.edges().size(); i++) {
            var a = old.edges().get(i);
            var b = next.edges().get(i);
            // Edge paint uses the live view; only the route is cached here.
            if (a.id() != b.id() || a.from() != b.from() || a.to() != b.to() || a.type() != b.type()
                    || a.fromFace() != b.fromFace() || a.toFace() != b.toFace() || a.role() != b.role()) return false;
        }
        return true;
    }
}
