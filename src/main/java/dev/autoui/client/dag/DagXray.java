package dev.autoui.client.dag;

import dev.autoui.canvas.CanvasCable;
import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme.Color;
import dev.autoui.client.dag.DagLayout.Frame;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.EdgeDiagnostic;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.network.chat.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntConsumer;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;
import static dev.autoui.logistics.EdgeDiagnostic.State.*;

/** Read-only canvas overlay backed by the exact same evidence as the tooltip and locator. */
final class DagXray {
    private static final int STRIP_HEIGHT = 19, TOGGLE_WIDTH = 44, GAP = 2;
    private static final int LIMIT_FILTER_LABELS = 2;
    private static final State[] STATES = State.values();
    private final DagEditor editor;
    private DagButton toggle, filterButton, previous, row, next, locate;
    private boolean enabled, available, fresh, canLocate;
    private State filter;
    private Reply last;
    private DagLayer lastLayer;
    private List<Integer> entries = List.of();
    private int rowEdge = -1;
    private LocateRequest requestedLocation;
    private LocateRequest inFlightLocation;

    DagXray(DagEditor editor) { this.editor = editor; }

    record Controls(Rect toggle, Rect filter, Rect previous, Rect row, Rect next, Rect locate) {}

    static int titleLimit(Frame frame) { return frame.canvasTitleLimit() - TOGGLE_WIDTH - GAP; }

    static Controls controls(Frame frame) {
        var board = frame.board();
        int y = board.y() + GAP;
        int filterWidth = Math.clamp(board.width() / 4, 32, 52);
        int strip = stripHeight(frame);
        var filter = new Rect(board.x(), y + strip - STRIP_HEIGHT, filterWidth, 16);
        if (strip > STRIP_HEIGHT) {
            var locate = new Rect(board.right() - 16, y, 16, 16);
            return new Controls(new Rect(titleLimit(frame) + GAP, 5, TOGGLE_WIDTH, 16), filter,
                    new Rect(board.right() - 30, filter.y(), 14, 16),
                    new Rect(board.x(), y, locate.x() - GAP - board.x(), 16),
                    new Rect(board.right() - 14, filter.y(), 14, 16), locate);
        }
        var previous = new Rect(filter.right() + GAP, y, 14, 16);
        var locate = new Rect(board.right() - 16, y, 16, 16);
        var next = new Rect(locate.x() - GAP - 14, y, 14, 16);
        var row = new Rect(previous.right() + GAP, y, Math.max(1, next.x() - previous.right() - 2 * GAP), 16);
        return new Controls(new Rect(titleLimit(frame) + GAP, 5, TOGGLE_WIDTH, 16), filter, previous, row, next, locate);
    }

    private static int stripHeight(Frame frame) { return frame.board().width() < 160 ? 2 * STRIP_HEIGHT : STRIP_HEIGHT; }

    private static boolean fits(Frame frame) {
        return frame.board().width() >= 92 && frame.graph().height() - stripHeight(frame) >= 29;
    }

    static Frame fit(Frame frame) {
        if (!fits(frame)) return frame;
        var board = frame.board();
        var graph = frame.graph();
        int strip = stripHeight(frame);
        return new Frame(frame.toolbar(), frame.layers(), frame.layerAction(),
                new Rect(board.x(), board.y() + strip, board.width(), board.height() - strip),
                new Rect(graph.x(), graph.y() + strip, graph.width(), graph.height() - strip),
                frame.inspector(), frame.footer());
    }

    Frame frame(Frame original) { return enabled ? fit(original) : original; }
    boolean active() { return enabled && available; }

    void init(DagScreen screen, Frame original, Runnable reflow, IntConsumer center) {
        available = fits(original);
        var boxes = controls(original);
        toggle = screen.control(boxes.toggle(), x("toggle"), () -> {
            enabled = !enabled;
            reflow.run();
        }, "xray.title");
        toggle.active = available;
        filterButton = screen.control(boxes.filter(), Component.empty(), this::cycleFilter, null);
        previous = screen.control(boxes.previous(), Component.literal("<"), () -> page(-1), "previous_edge");
        row = screen.control(boxes.row(), Component.empty(), () -> {
            if (!row.active) return;
            var evidence = sample(rowEdge, fresh);
            if (evidence == null) return;
            var cause = evidence.cause();
            if (cause != null && cause.handoff() != null) {
                var handoff = cause.handoff();
                var node = editor.node(handoff.viaNode());
                if (node != null) node.peers().stream().filter(peer -> peer.nodeId() == handoff.peerNode()
                        && peer.lineId().equals(handoff.lineId())).findFirst()
                        .ifPresent(peer -> screen.jumpFrom(node, peer, cause));
                return;
            }
            focusLocal(editor, rowEdge, cause);
            center.accept(cause == null ? editor.edge().from() : cause.node());
        }, null);
        next = screen.control(boxes.next(), Component.literal(">"), () -> page(1), "next_edge");
        locate = screen.control(boxes.locate(), x("locate"), () -> locate(screen), "xray.locate");
        locate.crosshair = true;
    }

    void update(boolean fresh, boolean canLocate) {
        this.fresh = fresh;
        this.canLocate = canLocate;
        toggle.selected = active();
        filterButton.visible = previous.visible = row.visible = next.visible = locate.visible = active();
        if (!active()) return;
        var snapshot = editor.snapshot();
        if (last != snapshot || lastLayer != editor.layer()) {
            last = snapshot;
            lastLayer = editor.layer();
            entries = rows(snapshot, lastLayer, filter);
            if (!entries.contains(rowEdge)) rowEdge = entries.isEmpty() ? -1 : entries.getFirst();
        }
        filterButton.setMessage(filter == null ? x("all") : shortState(filter));
        filterButton.tooltip(x("filter_state", filter == null ? x("all") : stateName(filter)));
        filterButton.selected = filter != null;
        previous.active = next.active = fresh && entries.size() > 1;
        var edge = fresh ? editor.edge(rowEdge) : null;
        var sample = edge == null ? null : sample(edge.id(), true);
        row.setMessage(sample != null ? x("entry", sample.cause() == null ? edge.id() : sample.cause().edge(),
                shortState(sample.cause() == null ? sample.state() : sample.cause().state()))
                : x(!fresh || snapshot == null || snapshot.xray().isEmpty() ? "no_data" : "no_matches"));
        row.tooltip(sample == null ? null : tooltip(edge, true));
        row.active = sample != null && editor.mode() == DagEditor.Mode.SELECT;
        row.selected = row.active && editor.edge() != null && (sample.cause() == null ? editor.edge().id() == rowEdge
                : sample.cause().handoff() == null && editor.edge().id() == sample.cause().edge());
        locate.active = row.active && canLocate && sample.cause() != null && sample.cause().member() >= 0;
    }

    private void cycleFilter() {
        filter = filter == null ? STATES[0] : filter.ordinal() + 1 == STATES.length ? null : STATES[filter.ordinal() + 1];
        last = null;
        rowEdge = -1;
        update(fresh, canLocate);
    }

    private void page(int step) {
        if (entries.isEmpty()) return;
        rowEdge = entries.get(Math.floorMod(entries.indexOf(rowEdge) + step, entries.size()));
        update(fresh, canLocate);
    }

    static List<Integer> rows(Reply snapshot, DagLayer layer, State filter) {
        if (snapshot == null) return List.of();
        return snapshot.edges().stream().filter(edge -> layer.includes(edge.type())).filter(edge -> {
            State state = state(snapshot.xray().get(edge.id()));
            return filter != null ? filter == state : state != null && state != FLOWING;
        }).sorted(Comparator.<EdgeView>comparingInt(edge -> order(state(snapshot.xray().get(edge.id()))))
                .thenComparingInt(EdgeView::id)).map(EdgeView::id).toList();
    }

    EdgeDiagnostic sample(int edge, boolean fresh) {
        return fresh && editor.snapshot() != null ? editor.snapshot().xray().get(edge) : null;
    }

    boolean matches(EdgeDiagnostic sample) { return filter == null || filter == state(sample); }

    static Color color(EdgeDiagnostic sample) {
        var state = state(sample);
        return state == null ? TRACK : switch (state) {
            case FLOWING -> ACCENT;
            case STARVED -> NUMBER;
            case BACKPRESSURED -> ALERT;
            case THRESHOLD_IDLE -> SIGNAL;
            case GATED_OFF -> MUTED;
            case FAULTED -> ALERT;
            case OUT_OF_RANGE -> SIGNAL;
        };
    }

    static void focusLocal(DagEditor editor, int observedEdge, Cause cause) {
        editor.selectEdge(cause == null ? observedEdge : cause.edge());
    }

    double thickness(EdgeView edge, EdgeDiagnostic sample) {
        if (sample == null || sample.windowUnits() <= 0) return 1.5;
        var profile = editor.snapshot().profile();
        int budget = switch (edge.type()) {
            case ITEM -> profile.maxItems();
            case FLUID -> profile.maxFluid();
            case ENERGY -> profile.maxEnergy();
            case CHEMICAL -> profile.chemicalBudgetPerTurn();
        };
        double expected = Math.max(1, budget * (double) EdgeDiagnostic.WINDOW_TICKS / profile.intervalTicks());
        return 1.5 + 1.7 * Math.sqrt(Math.min(1, sample.windowUnits() / expected));
    }

    static void mark(UiPainter painter, DagLayout.Wire wire, int color) {
        var point = CanvasCable.pointAt(wire.path(), .56);
        int x = (int) Math.round(point.x()), y = (int) Math.round(point.y()) - 7;
        for (int half = 0; half < 4; half++) {
            painter.rect(x - half, y + half, 1, 1, color);
            if (half > 0) painter.rect(x + half, y + half, 1, 1, color);
        }
        painter.rect(x - 3, y + 4, 7, 1, color);
    }

    Component tooltip(EdgeView edge, boolean fresh) {
        var sample = sample(edge.id(), fresh);
        var tip = edgeTitle(edge).append("\n").append(stateName(state(sample)))
                .append("\n").append(sample == null || sample.windowUnits() < 0 ? x("rate.unobserved")
                        : x("rate." + DagText.key(edge.type()), rateNumber(edge.type(), sample.windowUnits())));
        if (sample != null && sample.cause() != null) tip.append("\n").append(rootText(sample.cause()));
        if (sample != null && sample.backoffMultiplier() > 1) {
            tip.append("\n").append(x("backoff", sample.backoffMultiplier()));
        }
        return tip.append("\n").append(edgeFaces(edge)).append("\n").append(filterSummary(edge))
                .append("\n").append(thresholdSummary(edge));
    }

    static String rateNumber(MediaType type, long units) {
        double perTick = (double) units / EdgeDiagnostic.WINDOW_TICKS;
        return String.format(Locale.ROOT, "%.2f", type == MediaType.ITEM ? 20 * perTick : perTick);
    }

    static Component filterSummary(EdgeView edge) {
        if (edge.type() == MediaType.ENERGY) return x("filter.none");
        var advanced = edge.filter().selection();
        var rules = advanced.isEmpty() ? edge.allow() : advanced.selectors();
        if (rules.isEmpty()) return x("filter.fallback");
        var labels = rules.stream().limit(LIMIT_FILTER_LABELS).<Component>map(rule -> rule.startsWith("#")
                ? Component.literal(rule) : filterResource(edge.type(), rule, false)).toList();
        boolean exact = advanced.isEmpty() ? rules.stream().anyMatch(rule -> rule.indexOf('#') > 0) : advanced.isExact();
        return formatFilter(x(advanced.mode() == dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST
                ? "filter.denylist" : "filter.allowlist"), x(exact ? "filter.exact" : "filter.ignore"), labels, rules.size());
    }

    static Component formatFilter(Component mode, Component components, List<Component> labels, int total) {
        var list = Component.empty();
        int shown = Math.min(labels.size(), LIMIT_FILTER_LABELS);
        for (int i = 0; i < shown; i++) {
            if (i != 0) list.append(", ");
            list.append(labels.get(i));
        }
        if (total > shown) list.append(x("filter.more", total - shown));
        return x("filter.summary", mode, components, list);
    }

    private Component rootText(Cause cause) {
        if (cause.handoff() == null) return x("root_local", stateName(cause.state()), cause.edge(), cause.node());
        var handoff = cause.handoff();
        var gateway = editor.node(handoff.viaNode());
        String name = gateway == null ? handoff.lineId() : gateway.peers().stream()
                .filter(peer -> peer.lineId().equals(handoff.lineId()) && peer.nodeId() == handoff.peerNode())
                .map(PeerView::name).findFirst().orElse(handoff.lineId());
        return x("root_peer", stateName(cause.state()), name, cause.edge(), cause.node());
    }

    private void locate(DagScreen screen) {
        if (!locate.active) return;
        var sample = sample(rowEdge, fresh);
        var cause = sample == null ? null : sample.cause();
        var member = worldMember(editor.snapshot(), cause);
        if (member != null && member.pos() != null && screen.ready()) {
            requestedLocation = new LocateRequest(editor.expectedLine(), rowEdge, cause, member);
        }
    }

    void beginRead() { inFlightLocation = requestedLocation; }

    void confirmRead(HostToken token, Reply reply) {
        if (inFlightLocation != null && inFlightLocation == requestedLocation) confirmLocate(token, reply);
        inFlightLocation = null;
    }

    void cancelLocate() { requestedLocation = inFlightLocation = null; }

    private void confirmLocate(HostToken token, Reply reply) {
        var pending = requestedLocation;
        cancelLocate();
        if (pending == null) return;
        var member = pending.confirm(reply);
        if (member == null) return;
        var cause = pending.cause();
        if (cause.handoff() == null) {
            reply.nodes().stream().filter(node -> node.id() == cause.node()).findFirst().ifPresent(node ->
                    AutoUiClient.locateCanvasNode(token, pending.lineId(), node, member.id(), cause.state() == FAULTED, rootText(cause)));
        } else {
            AutoUiClient.locatePeerMember(token, pending.lineId(), cause.handoff().lineId(), cause.node(), member, rootText(cause));
        }
    }

    record LocateRequest(String lineId, int edge, Cause cause, MemberView selected) {
        MemberView confirm(Reply reply) {
            if (!lineId.equals(reply.lineId()) || !"ok".equals(reply.diagnostic())) return null;
            var evidence = reply.xray().get(edge);
            if (evidence == null || !cause.equals(evidence.cause())) return null;
            var target = worldMember(reply, cause);
            return target != null && selected.pos().equals(target.pos())
                    && Objects.equals(selected.deviceId(), target.deviceId()) ? target : null;
        }
    }

    private static MemberView worldMember(Reply reply, Cause cause) {
        if (cause == null || cause.member() < 0) return null;
        return cause.handoff() == null ? localMember(reply, cause.node(), cause.member())
                : new MemberView(cause.member(), cause.handoff().pos(), "fault");
    }

    static MemberView localMember(Reply reply, int nodeId, int memberId) {
        return reply.nodes().stream().filter(node -> node.id() == nodeId).flatMap(node -> node.members().stream())
                .filter(member -> member.id() == memberId).findFirst().orElse(null);
    }

    private static int order(State state) {
        return switch (state) {
            case FAULTED, OUT_OF_RANGE -> 0;
            case BACKPRESSURED -> 1;
            case STARVED -> 2;
            case THRESHOLD_IDLE -> 3;
            case GATED_OFF -> 4;
            case FLOWING -> 5;
        };
    }

    private static State state(EdgeDiagnostic sample) { return sample == null ? null : sample.state(); }
    private static String key(State state) { return state.name().toLowerCase(Locale.ROOT); }
    private static Component shortState(State state) { return x("short." + key(state)); }
    private static Component stateName(State state) { return x("state." + (state == null ? "unknown" : key(state))); }
    private static Component x(String key, Object... args) { return t("xray." + key, args); }
}
