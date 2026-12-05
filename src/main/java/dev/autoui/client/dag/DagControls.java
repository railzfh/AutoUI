package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.client.dag.DagLayout.Frame;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.network.chat.Component;

import java.util.EnumMap;

import static dev.autoui.client.dag.DagText.*;

/** The canvas's fixed controls; their state is derived from the current editor selection. */
final class DagControls {
    private final DagScreen screen;
    private final DagEditor editor;
    private final DagViewport viewport;
    private final EnumMap<DagLayer, DagButton> layers = new EnumMap<>(DagLayer.class);
    private final DagButton devices, run, theme, wireRole;
    private final DagButton previousEdge, nextEdge, policyToggle, advancedFilter, clearFilter;
    private final DagButton bindRelay, clearRelay, toggleEdge, removeEdge, addRelay, locate, removeNode, deviceSettings;
    final DagNodeInspector nodes;
    final DagPolicyWidgets policy;
    private EdgeRole connectionRole;

    DagControls(DagScreen screen, DagEditor editor, DagViewport viewport, Frame frame, DagControls previous) {
        this.screen = screen;
        this.editor = editor;
        this.viewport = viewport;
        connectionRole = previous == null ? EdgeRole.NORMAL : previous.connectionRole;

        var toolbar = frame.toolbarControls();
        devices = screen.control(toolbar.get(0), t("devices"), () -> screen.openDevices(null, -1), null);
        run = screen.control(toolbar.get(1), t("start"), screen::toggleLine, null);
        theme = screen.control(toolbar.get(2), screen.themeName(), () -> {
            screen.cycleTheme();
            updateTheme();
        }, null);
        updateTheme();
        screen.control(toolbar.get(3), t("back"), screen::onClose, null);

        var tabs = frame.layerControls();
        for (var layer : DagLayer.values()) {
            var label = layer == DagLayer.CHEMICAL ? t("layer.chemical.short")
                    : layer == DagLayer.ALL ? t("layer.all") : media(layer.type());
            var tab = screen.control(tabs.get(layer.ordinal()), label, () -> {
                editor.layer(layer);
                screen.updateControls();
            }, layer == DagLayer.CHEMICAL ? "layer.chemical" : null);
            tab.layerTab = layer;
            layers.put(layer, tab);
        }
        wireRole = screen.control(frame.layerAction(), Component.empty(), () -> {
            if (!screen.writable()) return;
            var roles = editor.wireRoles();
            if (roles.size() > 1) connectionRole = roles.get((roles.indexOf(connectionRole) + 1) % roles.size());
            screen.updateControls();
        }, "wire_role_tip");

        var header = frame.edgeHeader();
        previousEdge = screen.control(header.previous(), Component.literal("<"), () -> cycleEdge(-1), "previous_edge");
        nextEdge = screen.control(header.next(), Component.literal(">"), () -> cycleEdge(1), "next_edge");
        policyToggle = screen.control(header.policy(), t("policy.open"), () -> pick(Mode.EDGE_POLICY), null);
        var filters = frame.inspectorRow(91);
        advancedFilter = screen.control(filters.getFirst(), t("advanced_filter.open"), screen::openFilter, "advanced_filter.tip");
        clearFilter = edit(filters.getLast(), "clear_filter", Op.CLEAR_FILTER, "clear_filter_tooltip");
        var relays = frame.inspectorRow(108);
        bindRelay = screen.control(relays.getFirst(), t("bind_relay"), () -> pick(Mode.RELAY_TARGET), "bind_relay_tooltip");
        clearRelay = edit(relays.getLast(), "clear_relay", Op.CLEAR_RELAY, "clear_relay_tooltip");
        var edges = frame.inspectorRow(125);
        toggleEdge = edit(edges.getFirst(), "pause_edge", Op.TOGGLE_EDGE, null);
        removeEdge = edit(edges.getLast(), "remove", Op.REMOVE_EDGE, null);
        addRelay = screen.control(frame.inspectorControl(91), t("relay_add"), () -> screen.send(editor.addRelay()), "relay_add_tip");
        addRelay.crosshair = true;
        locate = screen.control(frame.inspectorControl(108), Component.translatable("autoui.live.locate"), screen::locateNode, null);
        var nodeAction = frame.inspectorControl(125);
        removeNode = edit(nodeAction, "remove_node", Op.REMOVE_NODE, null);
        deviceSettings = screen.control(nodeAction, Component.translatable("autoui.registrar.configure"),
                () -> screen.openDevice(editor.node().deviceId()), null);
        policy = new DagPolicyWidgets(screen, editor, frame.policyControls());
        nodes = new DagNodeInspector(screen, editor, frame.nodeControls(), previous == null ? null : previous.nodes);
    }

    EdgeRole connectionRole() { return connectionRole; }
    void resetRole() { connectionRole = EdgeRole.NORMAL; }

    void update(boolean ready, boolean writable, boolean canRequest, boolean locating, Snapshot live, boolean searching) {
        var edge = editor.edge();
        var node = editor.node();
        var graph = editor.snapshot();
        boolean policyOpen = editor.mode() == Mode.EDGE_POLICY, edgeDetails = edge != null && !policyOpen;
        boolean registrar = RegistrarClient.available();
        nodes.update(ready, writable, locating);
        boolean nodeDetails = node != null && nodes.details();

        boolean running = live != null && live.running();
        boolean canStop = live != null && live.canStop();
        run.setMessage(t(canStop ? "stop" : "start"));
        run.active = screen.canToggleLine(live);
        var blocker = DagRefresh.startBlocker(graph, live);
        run.tooltip(!running && blocker != BlockingReason.NONE ? AutoUiClient.blockingText(blocker) : null);
        devices.active = canRequest && registrar;

        var roles = editor.wireRoles();
        if (!roles.isEmpty() && !roles.contains(connectionRole)) connectionRole = roles.getFirst();
        wireRole.setMessage(t("wire_role", policyRole(connectionRole)));
        wireRole.show(!searching, writable && roles.size() > 1);
        layers.forEach((layer, tab) -> {
            tab.visible = !searching;
            tab.selected = layer == editor.layer();
        });

        boolean filters = edgeDetails && edge.type() != MediaType.ENERGY;
        advancedFilter.show(filters, ready && filters && AutoUiClient.canEditFilters());
        editState(clearFilter, Op.CLEAR_FILTER, filters && (!edge.allow().isEmpty() || !edge.filter().isEmpty()), writable);
        bindRelay.show(edgeDetails, writable && editor.canBegin(Mode.RELAY_TARGET));
        bindRelay.selected = editor.mode() == Mode.RELAY_TARGET;
        editState(clearRelay, Op.CLEAR_RELAY, edgeDetails, writable);
        editState(toggleEdge, Op.TOGGLE_EDGE, edgeDetails, writable);
        editState(removeEdge, Op.REMOVE_EDGE, edgeDetails, writable);
        toggleEdge.setMessage(t(edge != null && edge.enabled() ? "pause_edge" : "enable_edge"));
        toggleEdge.tooltip(toggleEdge.active && DagRefresh.lineWasActive(graph, live) ? t("edge_toggle_restart_tip") : null);
        previousEdge.active = nextEdge.active = editor.hasVisibleEdges();
        policyToggle.show(edge != null, policyOpen || ready && editor.canBegin(Mode.EDGE_POLICY));
        policyToggle.setMessage(t(policyOpen ? "policy.details" : "policy.open"));
        policyToggle.tooltip(edgeDetails ? policySummary(edge).append("\n").append(thresholdSummary(edge)) : null);

        boolean aimed = node == null && edge == null && screen.aimedRelay();
        addRelay.show(aimed, aimed && writable && editor.addRelay() != null);
        locate.show(nodeDetails, locating);
        if (nodeDetails) locate.setMessage(node.members().size() > 1 ? t("array.locate_all")
                : Component.translatable("autoui.live.locate"));
        editState(removeNode, Op.REMOVE_NODE, nodeDetails && !DagEditor.registered(node) && editor.layer() == DagLayer.ALL, writable);
        deviceSettings.show(nodeDetails && node.deviceId() != null, writable && registrar);
        policy.update(writable);
    }

    private void updateTheme() {
        var name = screen.themeName();
        theme.setMessage(name);
        theme.tooltip(Component.translatable("autoui.theme.button", name));
    }

    private DagButton edit(Rect box, String label, Op op, String tip) {
        return screen.control(box, t(label), () -> screen.send(editor.request(op)), tip);
    }

    private void editState(DagButton button, Op op, boolean visible, boolean ready) {
        button.show(visible, visible && ready && editor.request(op) != null);
    }

    private void pick(Mode mode) {
        if (editor.mode() == mode) editor.cancel();
        else if (mode == Mode.EDGE_POLICY ? screen.ready() : screen.writable()) editor.begin(mode);
        screen.updateControls();
    }

    private void cycleEdge(int step) {
        editor.cycleEdge(step);
        if (editor.edge() != null) viewport.revealEdge(editor.edge().id());
        screen.updateControls();
    }
}
