package dev.autoui.client.dag;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.resources.ResourceLocation;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

final class DagEditor {
    static final ResourceLocation STOCK_RELAY = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "stock_relay");
    enum Mode { SELECT, EDGE_TARGET, EDGE_CONFIRM, EDGE_POLICY, RELAY_TARGET }

    private String expectedLine;
    private Reply snapshot;
    private String diagnostic = "connecting";
    private int selectedNode = -1, selectedEdge = -1, targetNode = -1, sourceFace = -1, targetFace = -1;
    private Mode mode = Mode.SELECT;
    private DagLayer layer = DagLayer.ALL;
    private MediaType recordType = MediaType.ITEM;
    private DagPolicyDraft policy;

    DagEditor(String expectedLine) { this.expectedLine = expectedLine; }

    boolean focus(Reply reply) {
        if (reply.lineId() == null || reply.focusedNode() < 0 || !"ok".equals(reply.diagnostic())) return false;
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
        var previousMedia = activeMedia();
        snapshot = reply;
        diagnostic = reply.diagnostic();
        if (!allows(recordType)) {
            recordType = allowedMedia().stream().findFirst().orElse(MediaType.ITEM);
        }
        if (previousMedia != activeMedia()) {
            sourceFace = -1;
            cancel();
        }
        validateSelection();
    }

    void invalidate(String reason) {
        snapshot = null;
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
    MediaType activeMedia() { return layer == DagLayer.ALL ? recordType : layer.type(); }
    int sourceFace() { return sourceFace; }
    int targetFace() { return targetFace; }
    NodeView target() { return node(targetNode); }
    DagPolicyDraft policy() { return policy; }

    void layer(DagLayer next) {
        if (layer == next) return;
        layer = next;
        sourceFace = -1;
        cancel();
        validateSelection();
    }

    void cycleRecordType() {
        if (layer != DagLayer.ALL) return;
        var choices = allowedMedia();
        if (choices.isEmpty()) return;
        changeRecordType(choices.get((choices.indexOf(recordType) + 1) % choices.size()));
    }

    List<MediaType> allowedMedia() {
        return Arrays.stream(MediaType.values()).filter(this::allows).toList();
    }

    private boolean allows(MediaType type) { return snapshot == null || snapshot.profile().allowedMedia().contains(type); }

    private void changeRecordType(MediaType type) {
        if (layer != DagLayer.ALL || recordType == type || !allows(type)) return;
        recordType = type;
        sourceFace = preferredFace(node(), recordType, true);
        cancel();
    }

    private void validateSelection() {
        if (node() == null) selectedNode = -1;
        if (edge() == null) selectedEdge = -1;
        if (!faces(node(), activeMedia(), true).contains(sourceFace)) {
            if (mode == Mode.EDGE_TARGET || mode == Mode.EDGE_CONFIRM) cancel();
            sourceFace = preferredFace(node(), activeMedia(), true);
        }
        if ((mode == Mode.EDGE_TARGET || mode == Mode.EDGE_CONFIRM) && !canBegin(Mode.EDGE_TARGET)
                || mode == Mode.EDGE_CONFIRM && (!canTarget(target()) || !faces(target(), activeMedia(), false).contains(targetFace))
                || mode == Mode.RELAY_TARGET && !canBegin(Mode.RELAY_TARGET)
                || mode == Mode.EDGE_POLICY && edge() == null) cancel();
    }

    boolean cancel() {
        boolean wasPicking = mode != Mode.SELECT;
        mode = Mode.SELECT;
        targetNode = targetFace = -1;
        policy = null;
        return wasPicking;
    }

    void deselect() {
        selectedNode = selectedEdge = sourceFace = -1;
        cancel();
    }

    NodeView node() { return visibleNode(selectedNode); }

    NodeView visibleNode(int id) {
        var node = node(id);
        return layer.includes(node) ? node : null;
    }

    NodeView node(int id) {
        if (id < 0 || snapshot == null) return null;
        for (var node : snapshot.nodes()) if (node.id() == id) return node;
        return null;
    }

    EdgeView edge() { return edge(selectedEdge); }

    EdgeView edge(int id) {
        if (id < 0 || snapshot == null) return null;
        for (var edge : snapshot.edges()) if (edge.id() == id && layer.includes(edge.type())) return edge;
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
        if (edge(id) == null || mode == Mode.EDGE_POLICY && id == selectedEdge) return;
        selectedEdge = id;
        selectedNode = sourceFace = -1;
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
            case SELECT, EDGE_CONFIRM -> false;
            case EDGE_TARGET -> sourceFace >= 0 && !DagBadge.primaryLost(node()) && allows(activeMedia())
                    && !policyRoles().isEmpty()
                    && snapshot.edges().size() < snapshot.profile().maxEdges()
                    && snapshot.nodes().stream().anyMatch(this::canTarget);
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

    private List<EdgeRole> policyRoles() {
        var profile = snapshot.profile();
        if (profile.maxDepth() < 2) return profile.allowFeedbackEdges() ? List.of(EdgeRole.FEEDBACK) : List.of();
        return profile.allowFeedbackEdges() ? List.of(EdgeRole.NORMAL, EdgeRole.FEEDBACK, EdgeRole.OVERFLOW)
                : List.of(EdgeRole.NORMAL, EdgeRole.OVERFLOW);
    }

    boolean hasRoleChoice() { return policy != null && policyRoles().size() > 1; }

    void cyclePolicyRole() {
        if (policy != null) policy.cycleRole(policyRoles());
    }

    boolean canTarget(NodeView node) {
        return layer.includes(node) && node.id() != selectedNode && !DagBadge.primaryLost(node)
                && !faces(node, activeMedia(), false).isEmpty();
    }

    Request pickPort(DagLayout.PortGroup port) {
        if (!layer.includes(port.type())) return null;
        if (mode == Mode.SELECT || mode == Mode.EDGE_POLICY) changeRecordType(port.type());
        else if ((mode != Mode.EDGE_TARGET && mode != Mode.EDGE_CONFIRM) || port.output() || port.type() != activeMedia()) return null;
        return pickNode(port.node());
    }

    Request pickNode(int id) {
        var picked = visibleNode(id);
        if (picked == null) return null;
        return switch (mode) {
            case EDGE_TARGET, EDGE_CONFIRM -> {
                if (!canTarget(picked) || !canBegin(Mode.EDGE_TARGET)) yield null;
                targetNode = id;
                targetFace = preferredFace(picked, activeMedia(), false);
                if (policy == null) policy = new DagPolicyDraft(policyRoles().getFirst());
                mode = Mode.EDGE_CONFIRM;
                yield null;
            }
            case RELAY_TARGET -> {
                if (!isRelay(picked) || !canBegin(mode)) yield null;
                cancel();
                yield send(Op.BIND_RELAY, selectedEdge, id);
            }
            case SELECT, EDGE_POLICY -> {
                if (mode == Mode.EDGE_POLICY) cancel();
                if (selectedNode != id) sourceFace = preferredFace(picked, activeMedia(), true);
                selectedNode = id;
                selectedEdge = -1;
                yield null;
            }
        };
    }

    void cycleFace(boolean output, int step) {
        var choices = faces(output ? node() : target(), activeMedia(), output);
        if (choices.isEmpty()) return;
        int selected = output ? sourceFace : targetFace;
        int next = choices.get(Math.floorMod(choices.indexOf(selected) + step, choices.size()));
        if (output) sourceFace = next;
        else targetFace = next;
    }

    Request confirmEdge() {
        if (mode != Mode.EDGE_CONFIRM || !canBegin(Mode.EDGE_TARGET) || !canTarget(target()) || targetFace < 0) return null;
        var rule = draftRule();
        return rule == null ? null : new Request(expectedLine, Op.ADD_EDGE, selectedNode, targetNode,
                activeMedia(), sourceFace, targetFace, policy.role(), policy.priority(), rule);
    }

    private ThresholdRule draftRule() {
        return policy == null || !policyRoles().contains(policy.role()) ? null : policy.threshold();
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

    private static int preferredFace(NodeView node, MediaType type, boolean output) {
        var faces = faces(node, type, output);
        return faces.isEmpty() ? -1 : faces.getFirst();
    }

    static List<Integer> faces(NodeView node, MediaType type, boolean output) {
        var available = faces(node, type);
        if (available.isEmpty() || type != MediaType.ITEM || node.block() == null
                || !"minecraft".equals(node.block().getNamespace())) return available;
        return switch (node.block().getPath()) {
            // These vanilla devices only admit ingredients from the top and expose results below.
            case "furnace", "blast_furnace", "smoker" -> {
                int face = (output ? RelativeFace.DOWN : RelativeFace.UP).code();
                yield available.contains(face) ? List.of(face) : List.of();
            }
            default -> available;
        };
    }

    Request request(Op op) {
        if (op == Op.READ) return send(op, -1, -1);
        if (!editable()) return null;
        return switch (op) {
            case QUICK_CONNECT -> activeMedia() == MediaType.ITEM && allows(MediaType.ITEM)
                    && snapshot.profile().maxEdges() >= 2 && snapshot.profile().maxDepth() >= 3
                    && snapshot.nodes().size() == 3 && snapshot.edges().isEmpty()
                    && snapshot.nodes().stream().allMatch(node -> !DagBadge.primaryLost(node) && !faces(node, MediaType.ITEM).isEmpty())
                    ? send(op, -1, -1) : null;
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
        return editable() && allows(activeMedia()) && snapshot.nodes().size() < snapshot.profile().maxNodes()
                ? new Request(expectedLine, Op.ADD_NODE, -1, -1, activeMedia(), -1, -1) : null;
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

    private boolean editable() { return snapshot != null && !"throttled".equals(diagnostic); }

    static boolean isRelay(NodeView node) { return node != null && STOCK_RELAY.equals(node.block()); }
    static boolean registered(NodeView node) { return node != null && node.members().stream().anyMatch(m -> m.deviceId() != null); }

    private Request send(Op op, int a, int b) { return new Request(expectedLine, op, a, b); }
}
