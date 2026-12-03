package dev.autoui.client.dag;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import net.minecraft.resources.ResourceLocation;

final class DagEditor {
    private static final ResourceLocation STOCK_RELAY = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "stock_relay");
    enum Mode { SELECT, EDGE_TARGET, RELAY_TARGET }

    private final String expectedLine;
    private Reply snapshot;
    private String diagnostic = "connecting";
    private int selectedNode = -1, selectedEdge = -1;
    private Mode mode = Mode.SELECT;

    DagEditor(String expectedLine) { this.expectedLine = expectedLine; }

    void receive(Reply reply) {
        if (!expectedLine.equals(reply.lineId())) {
            if (reply.lineId() == null && "throttled".equals(reply.diagnostic())) diagnostic = "throttled";
            else invalidate(reply.lineId() == null ? reply.diagnostic() : "stale");
            return;
        }
        if ("stale".equals(reply.diagnostic())) {
            invalidate("stale");
            return;
        }
        snapshot = reply;
        diagnostic = reply.diagnostic();
        if (node() == null) {
            selectedNode = -1;
            if (mode == Mode.EDGE_TARGET) cancel();
        }
        if (edge() == null) {
            selectedEdge = -1;
            if (mode == Mode.RELAY_TARGET) cancel();
        }
    }

    void invalidate(String reason) {
        snapshot = null;
        diagnostic = reason;
        deselect();
    }

    String expectedLine() { return expectedLine; }
    Reply snapshot() { return snapshot; }
    String diagnostic() { return diagnostic; }
    Mode mode() { return mode; }
    boolean cancel() {
        boolean wasPicking = mode != Mode.SELECT;
        mode = Mode.SELECT;
        return wasPicking;
    }

    void deselect() {
        selectedNode = selectedEdge = -1;
        cancel();
    }

    NodeView node() { return node(selectedNode); }

    NodeView node(int id) {
        if (id < 0 || snapshot == null) return null;
        for (var node : snapshot.nodes()) if (node.id() == id) return node;
        return null;
    }

    EdgeView edge() { return edge(selectedEdge); }

    EdgeView edge(int id) {
        if (id < 0 || snapshot == null) return null;
        for (var edge : snapshot.edges()) if (edge.id() == id) return edge;
        return null;
    }

    boolean flowing(int id, boolean fresh) {
        var edge = edge(id);
        return fresh && edge != null && snapshot.running() && edge.enabled() && edge.moved() > 0
                && switch (edge.state()) {
                    case "running", "moved", "held" -> true;
                    default -> false;
                };
    }

    void selectEdge(int id) {
        if (edge(id) == null) return;
        selectedEdge = id;
        selectedNode = -1;
        cancel();
    }

    void cycleEdge(int step) {
        if (snapshot == null || snapshot.edges().isEmpty()) return;
        var ids = snapshot.edges().stream().map(EdgeView::id).sorted().toList();
        int at = ids.indexOf(selectedEdge);
        if (at < 0) selectEdge(step < 0 ? ids.getLast() : ids.getFirst());
        else selectEdge(ids.get(Math.floorMod(at + step, ids.size())));
    }

    boolean canBegin(Mode pick) {
        if (!editable()) return false;
        return switch (pick) {
            case SELECT -> false;
            case EDGE_TARGET -> selectedNode >= 0 && !isRelay(node())
                    && snapshot.nodes().stream().anyMatch(node -> node.id() != selectedNode && !isRelay(node))
                    && snapshot.edges().size() < DagNetwork.MAX_EDGES;
            case RELAY_TARGET -> selectedEdge >= 0 && snapshot.nodes().stream().anyMatch(DagEditor::isRelay);
        };
    }

    boolean begin(Mode pick) {
        if (!canBegin(pick)) return false;
        mode = pick;
        return true;
    }

    Request pickNode(int id) {
        if (node(id) == null) return null;
        var request = switch (mode) {
            case EDGE_TARGET -> id == selectedNode || isRelay(node(id)) || !canBegin(mode)
                    ? null : send(Op.ADD_EDGE, selectedNode, id);
            case RELAY_TARGET -> !isRelay(node(id)) || !canBegin(mode) ? null : send(Op.BIND_RELAY, selectedEdge, id);
            case SELECT -> {
                selectedNode = id;
                selectedEdge = -1;
                yield null;
            }
        };
        if (request != null) cancel();
        return request;
    }

    Request request(Op op) {
        if (op == Op.READ) return send(op, -1, -1);
        if (!editable()) return null;
        return switch (op) {
            case ADD_NODE -> send(op, -1, -1);
            case QUICK_CONNECT -> snapshot.nodes().size() == 3 && snapshot.edges().isEmpty()
                    && snapshot.nodes().stream().noneMatch(DagEditor::isRelay) ? send(op, -1, -1) : null;
            case REMOVE_NODE -> selectedNode >= 0 ? send(op, selectedNode, -1) : null;
            case TOGGLE_LINE -> snapshot.running() || snapshot.edges().stream().anyMatch(EdgeView::enabled)
                    ? send(op, -1, -1) : null;
            case REMOVE_EDGE, SET_HELD, TOGGLE_EDGE -> selectedEdge >= 0 ? send(op, selectedEdge, -1) : null;
            case CLEAR_FILTER -> selectedEdge >= 0 && !edge().allow().isEmpty() ? send(op, selectedEdge, -1) : null;
            case CLEAR_RELAY -> selectedEdge >= 0 && edge().relay() >= 0 ? send(op, selectedEdge, -1) : null;
            default -> null;
        };
    }

    private boolean editable() { return snapshot != null && !"throttled".equals(diagnostic); }

    static boolean isRelay(NodeView node) { return node != null && STOCK_RELAY.equals(node.block()); }

    private Request send(Op op, int a, int b) { return new Request(expectedLine, op, a, b); }
}
