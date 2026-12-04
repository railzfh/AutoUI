package dev.autoui.client.dag;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class DagEditor {
    static final ResourceLocation STOCK_RELAY = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "stock_relay");
    enum Mode { SELECT, EDGE_POLICY, RELAY_TARGET }

    private String expectedLine;
    private Reply snapshot;
    private final Map<Integer, NodeView> nodesById = new HashMap<>();
    private final Map<Integer, EdgeView> edgesById = new HashMap<>();
    private String diagnostic = "connecting";
    private int selectedNode = -1, selectedEdge = -1;
    private Mode mode = Mode.SELECT;
    private DagLayer layer = DagLayer.ALL;
    private DagPolicyDraft policy;

    DagEditor(String expectedLine) { this.expectedLine = expectedLine; }

    boolean focus(Reply reply) {
        if (reply.lineId() == null || !"ok".equals(reply.diagnostic())) return false;
        if (!reply.hasTopology()) {
            // The jump selected this line; an omitted graph doesn't authorize picking any node.
            deselect();
            expectedLine = reply.lineId();
            receive(reply);
            return true;
        }
        if (reply.focusedNode() < 0) return false;
        var target = reply.nodes().stream().filter(node -> node.id() == reply.focusedNode()).findFirst().orElse(null);
        if (target == null) return false;
        deselect();
        expectedLine = reply.lineId();
        if (!layer.includes(target)) layer = DagLayer.ALL;
        receive(reply);
        pickNode(target.id());
        return true;
    }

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
        nodesById.clear();
        edgesById.clear();
        for (var node : reply.nodes()) nodesById.put(node.id(), node);
        for (var edge : reply.edges()) edgesById.put(edge.id(), edge);
        diagnostic = reply.diagnostic();
        validateSelection();
    }

    void invalidate(String reason) {
        snapshot = null;
        nodesById.clear();
        edgesById.clear();
        diagnostic = reason;
        deselect();
    }

    boolean focusNode(int id) {
        var match = node(id);
        if (match == null) return false;
        if (!layer.includes(match)) layer(DagLayer.ALL);
        cancel();
        pickNode(id);
        return true;
    }

    boolean canLocate(boolean currentLine, boolean switching) {
        return canLocate(currentLine, switching, selectedNode);
    }

    boolean canLocate(boolean currentLine, boolean switching, int id) {
        var target = node(id);
        return currentLine && !switching && target != null && (target.members().isEmpty() ? target.pos() != null
                : target.members().stream().anyMatch(member -> member.pos() != null));
    }

    String expectedLine() { return expectedLine; }
    Reply snapshot() { return snapshot; }
    boolean revisionChanged(Reply next) { return snapshot != null && !Objects.equals(snapshot.revision(), next.revision()); }
    String diagnostic() { return diagnostic; }
    Mode mode() { return mode; }
    DagLayer layer() { return layer; }
    MediaType activeMedia() { return layer == DagLayer.ALL ? allowedMedia().getFirst() : layer.type(); }
    DagPolicyDraft policy() { return policy; }

    void layer(DagLayer next) {
        if (layer == next) return;
        layer = next;
        cancel();
        validateSelection();
    }

    List<MediaType> allowedMedia() {
        return Arrays.stream(MediaType.values()).filter(this::allows).toList();
    }

    private boolean allows(MediaType type) { return snapshot == null || snapshot.profile().allowedMedia().contains(type); }

    private void validateSelection() {
        if (node() == null) selectedNode = -1;
        if (edge() == null) selectedEdge = -1;
        if (mode == Mode.RELAY_TARGET && !canBegin(Mode.RELAY_TARGET)
                || mode == Mode.EDGE_POLICY && edge() == null) cancel();
    }

    boolean cancel() {
        boolean wasPicking = mode != Mode.SELECT;
        mode = Mode.SELECT;
        policy = null;
        return wasPicking;
    }

    void deselect() {
        selectedNode = selectedEdge = -1;
        cancel();
    }

    NodeView node() { return visibleNode(selectedNode); }

    NodeView visibleNode(int id) {
        var node = node(id);
        return layer.includes(node) ? node : null;
    }

    NodeView node(int id) {
        return nodesById.get(id);
    }

    EdgeView edge() { return edge(selectedEdge); }

    EdgeView edge(int id) {
        var edge = edgesById.get(id);
        return edge != null && layer.includes(edge.type()) ? edge : null;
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
        if (edge(id) == null || mode == Mode.EDGE_POLICY && id == selectedEdge) return;
        selectedEdge = id;
        selectedNode = -1;
        cancel();
    }

    boolean hasVisibleEdges() {
        return snapshot != null && snapshot.edges().stream().anyMatch(edge -> layer.includes(edge.type()));
    }

    void cycleEdge(int step) {
        if (!hasVisibleEdges()) return;
        var ids = snapshot.edges().stream().filter(edge -> layer.includes(edge.type())).map(EdgeView::id).sorted().toList();
        int at = ids.indexOf(selectedEdge);
        if (at < 0) selectEdge(step < 0 ? ids.getLast() : ids.getFirst());
        else selectEdge(ids.get(Math.floorMod(at + step, ids.size())));
    }

    boolean canBegin(Mode pick) {
        if (!editable()) return false;
        return switch (pick) {
            case SELECT -> false;
            case EDGE_POLICY -> edge() != null;
            case RELAY_TARGET -> selectedEdge >= 0 && snapshot.nodes().stream().anyMatch(DagEditor::isRelay);
        };
    }

    boolean begin(Mode pick) {
        if (!canBegin(pick)) return false;
        mode = pick;
        policy = pick == Mode.EDGE_POLICY ? new DagPolicyDraft(edge()) : null;
        return true;
    }

    List<EdgeRole> wireRoles() {
        if (snapshot == null) return List.of();
        var profile = snapshot.profile();
        if (profile.maxDepth() < 2) return profile.allowFeedbackEdges() ? List.of(EdgeRole.FEEDBACK) : List.of();
        return profile.allowFeedbackEdges() ? List.of(EdgeRole.NORMAL, EdgeRole.FEEDBACK, EdgeRole.OVERFLOW)
                : List.of(EdgeRole.NORMAL, EdgeRole.OVERFLOW);
    }

    boolean hasRoleChoice() { return policy != null && wireRoles().size() > 1; }

    void cyclePolicyRole() {
        if (policy != null) policy.cycleRole(wireRoles());
    }

    boolean canWire(int node, MediaType media, EdgeRole role) {
        return editable() && mode == Mode.SELECT && allows(media) && layer.includes(media) && wireRoles().contains(role)
                && snapshot.edges().size() < snapshot.profile().maxEdges() && socketNode(node);
    }

    boolean socketNode(int id) {
        var node = visibleNode(id);
        return node != null && node.pos() != null && !DagBadge.primaryLost(node);
    }

    Map<Integer, List<Integer>> wireTargets(int from, MediaType media, int sourceFace, EdgeRole role) {
        if (!canWire(from, media, role) || !faces(node(from), media, true).contains(sourceFace)) return Map.of();
        var graph = snapshot.graph();
        var outgoing = new HashMap<Integer, List<Integer>>();
        var occupied = new HashMap<Integer, Integer>();
        for (var edge : graph.edges()) {
            if (edge.from() == from && edge.type() == media) {
                if (edge.fromFace() == DagGraph.DEFAULT_FACE) return Map.of();
                if (edge.fromFace() == sourceFace) occupied.merge(edge.to(), 1 << edge.toFace(), (a, b) -> a | b);
            }
            if (edge.role() != EdgeRole.FEEDBACK) outgoing.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge.to());
        }
        // One reverse topological pass finds both ancestors of the dragged output and
        // the longest remaining path from each input. No candidate graph per socket.
        var ancestors = new java.util.HashSet<Integer>();
        var tail = new HashMap<Integer, Integer>();
        int prefix = 0;
        if (role != EdgeRole.FEEDBACK) {
            ancestors.add(from);
            var layers = graph.layers();
            for (int i = layers.size() - 1; i >= 0; i--) for (int node : layers.get(i)) {
                if (node == from) prefix = i + 1;
                int height = 1;
                for (int next : outgoing.getOrDefault(node, List.of())) {
                    if (ancestors.contains(next)) ancestors.add(node);
                    height = Math.max(height, 1 + tail.get(next));
                }
                tail.put(node, height);
            }
        }
        var targets = new HashMap<Integer, List<Integer>>();
        for (var target : snapshot.nodes()) {
            int to = target.id();
            if (to == from || !socketNode(to)) continue;
            if (role != EdgeRole.FEEDBACK && (ancestors.contains(to) || (long) prefix + tail.get(to) > snapshot.profile().maxDepth())) continue;
            int reserved = occupied.getOrDefault(to, 0);
            var inputs = faces(target, media, false).stream().filter(face -> (reserved & (1 << face)) == 0).toList();
            if (!inputs.isEmpty()) targets.put(to, inputs);
        }
        return Map.copyOf(targets);
    }

    Request pickNode(int id) {
        var picked = visibleNode(id);
        if (picked == null) return null;
        return switch (mode) {
            case RELAY_TARGET -> {
                if (!isRelay(picked) || !canBegin(mode)) yield null;
                cancel();
                yield send(Op.BIND_RELAY, selectedEdge, id);
            }
            case SELECT, EDGE_POLICY -> {
                if (mode == Mode.EDGE_POLICY) cancel();
                selectedNode = id;
                selectedEdge = -1;
                yield null;
            }
        };
    }

    private ThresholdRule draftRule() {
        return policy == null || !wireRoles().contains(policy.role()) ? null : policy.threshold();
    }

    private Request updatePolicy() {
        var edge = edge();
        var rule = draftRule();
        if (mode != Mode.EDGE_POLICY || edge == null || rule == null
                || policy.role() == edge.role() && policy.priority() == edge.priority() && rule.equals(edge.threshold())) return null;
        return new Request(expectedLine, Op.SET_POLICY, edge.id(), -1, edge.type(), -1, -1,
                policy.role(), policy.priority(), rule);
    }

    static List<Integer> faces(NodeView node, MediaType type) {
        return node == null || isRelay(node) ? List.of()
                : node.ports().stream().filter(port -> port.type() == type).map(Port::face).sorted().toList();
    }

    static List<Integer> faces(NodeView node, MediaType type, boolean output) {
        if (node == null || isRelay(node)) return List.of();
        return node.ports().stream().filter(port -> port.type() == type && port.allows(output))
                .map(Port::face).sorted().toList();
    }

    Request request(Op op) {
        if (op == Op.READ) return send(op, -1, -1);
        if (!editable()) return null;
        return switch (op) {
            case REMOVE_NODE -> node() != null && !registered(node()) && layer == DagLayer.ALL ? send(op, selectedNode, -1) : null;
            case TOGGLE_HANDOFF -> nodeRequest(op, -1);
            case TOGGLE_LINE -> snapshot.running() || snapshot.edges().stream().anyMatch(EdgeView::enabled)
                    ? send(op, -1, -1) : null;
            case REMOVE_EDGE, TOGGLE_EDGE -> selectedEdge >= 0 ? send(op, selectedEdge, -1) : null;
            case SET_POLICY -> updatePolicy();
            case SET_HELD -> selectedEdge >= 0 && edge().type() != MediaType.ENERGY ? send(op, selectedEdge, -1) : null;
            case CLEAR_FILTER -> selectedEdge >= 0 && (!edge().allow().isEmpty() || !edge().filter().isEmpty())
                    ? send(op, selectedEdge, -1) : null;
            case CLEAR_RELAY -> selectedEdge >= 0 && edge().relay() >= 0 ? send(op, selectedEdge, -1) : null;
            default -> null;
        };
    }

    Request addRelay() {
        return editable() && snapshot.nodes().size() < snapshot.profile().maxNodes()
                ? new Request(expectedLine, Op.ADD_NODE, -1, -1, allowedMedia().getFirst(), -1, -1) : null;
    }

    Request nodeRequest(Op op, int argument) {
        var node = node();
        if (!editable() || mode != Mode.SELECT || node == null || node.pos() == null || isRelay(node)) return null;
        var profile = snapshot.profile();
        boolean allowed = switch (op) {
            case TOGGLE_HANDOFF -> profile.allowCrossCanvasHandoff();
            case REMOVE_MEMBER -> !registered(node) && argument > 0 && node.members().stream().anyMatch(m -> m.id() == argument);
            case SET_DISPATCH -> profile.maxParallelMembersPerNode() > 1 && argument >= 0
                    && argument < ParallelDispatchMode.values().length && argument != node.mode().ordinal();
            default -> false;
        };
        return allowed ? send(op, node.id(), argument) : null;
    }

    private boolean editable() { return snapshot != null && snapshot.hasTopology() && !"throttled".equals(diagnostic); }

    static boolean isRelay(NodeView node) { return node != null && STOCK_RELAY.equals(node.block()); }
    static boolean registered(NodeView node) { return node != null && node.members().stream().anyMatch(m -> m.deviceId() != null); }

    private Request send(Op op, int a, int b) { return new Request(expectedLine, op, a, b); }
}
