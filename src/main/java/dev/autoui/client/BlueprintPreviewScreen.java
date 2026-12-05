package dev.autoui.client;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.RelativeNeed;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.client.dag.DagText;
import dev.autoui.logistics.BlueprintScanNetwork;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import static dev.autoui.client.UiTheme.Color.*;

/** Live canvas review screen. The scan and the binding are always separate actions. */
final class BlueprintPreviewScreen extends ControllerScreen {
    private static final int TOP = 8, FIRST_ROW = TOP + 68, ROW_HEIGHT = 28, BUTTON_HEIGHT = 20;
    private static final int POLICY_WIDTH = 100;
    private final FactoryScreen parent;
    private final UiTheme theme;
    private final LineSelection line;
    private Layout layout;
    private static WorkflowBlueprint lastExport;
    private Button scan, confirm, previous, next, useExport, policies;
    private boolean clipboardInvalid;
    private boolean opened, confirming, showPolicies;
    private int ticks, requestedAt, page;
    private UUID requestId;
    private Reply preview;
    private Component feedback;
    private boolean warning;
    private WorkflowBlueprint blueprint;

    private BlueprintPreviewScreen(FactoryScreen parent, UiTheme theme, LineSelection line) {
        super(t("title"), parent);
        this.parent = parent;
        this.theme = theme;
        this.line = line;
    }

    static Component entryLabel() { return t("scan"); }

    static void export(WorkflowBlueprint validated, String json) {
        lastExport = validated;
        Minecraft.getInstance().keyboardHandler.setClipboard(json);
    }

    static void forgetExport() { lastExport = null; }

    static boolean canOpen(LineSelection line) {
        var connection = Minecraft.getInstance().getConnection();
        return line != null && connection != null
                && NetworkRegistry.hasChannel(connection, ScanPage.ID.id())
                && NetworkRegistry.hasChannel(connection, ConfirmRequest.ID.id())
                && NetworkRegistry.hasChannel(connection, PagedWire.Page.ID.id());
    }

    static void open(FactoryScreen parent, UiTheme theme, LineSelection line) {
        var live = parent.liveSnapshot();
        if (parent.currentRole().canWrite() && canOpen(line) && live != null && line.id().equals(live.lineId())) {
            parent.showChild(new BlueprintPreviewScreen(parent, theme, line));
        }
    }

    @Override
    protected void init() {
        layout = layout(width, height);
        int right = layout.left() + layout.panelWidth();
        previous = button(Component.literal("<"), b -> turnPage(-1), right - 91, TOP + 6, 20);
        next = button(Component.literal(">"), b -> turnPage(1), right - 28, TOP + 6, 20);
        policies = button(t("show_edges"), b -> {
            showPolicies = !showPolicies;
            page = 0;
            updateActions();
        }, layout.policyX(), TOP + 26, POLICY_WIDTH, 16);
        scan = button(t("rescan"), b -> scanClipboard(), layout.left() + 8, layout.footerY(), 80);
        useExport = button(t("use_export"), b -> {
            if (clipboardInvalid && lastExport != null && currentLine() && requestId == null) {
                scanBlueprint(lastExport);
            }
        }, layout.left() + 8, FIRST_ROW, 178);
        confirm = button(t("confirm"), b -> confirm(), layout.confirmX(), layout.footerY(), layout.confirmWidth());
        button(Component.translatable("autoui.dag.back"), b -> onClose(), layout.backX(), layout.footerY(), 60);
        if (!opened) {
            opened = true;
            scanClipboard();
        }
        updateActions();
    }

    @Override public void removed() {
        if (hasBoundToken()) BlueprintScanNetwork.clear();
        super.removed();
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        // The preview has its own opaque background.
    }

    @Override
    public void tick() {
        super.tick();
        ticks++;
        if (!currentLine()) {
            if (requestId != null && hasBoundToken()) BlueprintScanNetwork.clear();
            requestId = null;
            blueprint = null;
            preview = null;
            feedback = null;
        } else if (requestId != null) {
            var reply = BlueprintScanNetwork.takeReply(requestId);
            if (reply != null) {
                if (!confirming) preview = reply;
                var status = reply.status();
                feedback = status(status);
                warning = status != Status.READY && status != Status.APPLIED;
                if (status == Status.APPLIED) parent.hint(feedback);
                requestId = null;
            } else if (BlueprintScanNetwork.inProgress()) {
                requestedAt = ticks;
            } else if (ticks - requestedAt >= 100) {
                feedback = t("no_response");
                warning = true;
                requestId = null;
                BlueprintScanNetwork.clear();
            }
        }
        updateActions();
    }

    private boolean currentLine() {
        var snapshot = liveSnapshot();
        return currentRole().canWrite() && canOpen(line) && snapshot != null && line.id().equals(snapshot.lineId());
    }

    private void scanClipboard() {
        if (requestId != null || !currentLine()) return;
        preview = null;
        confirming = warning = false;
        page = 0;
        blueprint = null;
        showPolicies = false;
        var decoded = WorkflowBlueprint.decode(minecraft.keyboardHandler.getClipboard(), minecraft.level.registryAccess());
        if (!decoded.isSuccess()) {
            feedback = clipboardError(decoded);
            clipboardInvalid = true;
            warning = true;
            return;
        }
        scanBlueprint(decoded.blueprint());
    }

    private void scanBlueprint(WorkflowBlueprint blueprint) {
        if (!currentLine() || requestId != null) return;
        clipboardInvalid = false;
        warning = false;
        var request = ScanRequest.forBlueprint(hostToken(), UUID.randomUUID(), line.id(), blueprint);
        if (!request.valid()) {
            feedback = status(Status.INVALID_REQUIREMENTS);
            warning = true;
            return;
        }
        this.blueprint = blueprint;
        begin(request.requestId(), "scanning");
        BlueprintScanNetwork.send(request);
    }

    private void confirm() {
        updateActions();
        if (!confirm.active) return;
        confirming = true;
        var request = new ConfirmRequest(hostToken(), UUID.randomUUID(), line.id(), preview.token());
        begin(request.requestId(), "confirming");
        BlueprintScanNetwork.send(request);
    }

    private void begin(UUID id, String message) {
        requestId = id;
        requestedAt = ticks;
        feedback = t(message);
        warning = false;
        updateActions();
    }

    private List<Slot> slots() { return preview == null ? List.of() : preview.slots(); }

    private List<DagGraph.Edge> edges() { return blueprint == null ? List.of() : blueprint.edges(); }

    private int rowCount() { return showPolicies ? edges().size() : slots().size(); }

    private int pageCount() { return Math.max(1, (rowCount() + layout.rows() - 1) / layout.rows()); }

    private void turnPage(int by) {
        page = Math.clamp(page + by, 0, pageCount() - 1);
        updateActions();
    }

    private void updateActions() {
        page = Math.min(page, pageCount() - 1);
        scan.active = requestId == null && currentLine();
        useExport.visible = useExport.active = clipboardInvalid && lastExport != null && scan.active;
        confirm.active = scan.active && !confirming && preview != null && preview.token() != null;
        policies.visible = policies.active = !edges().isEmpty();
        policies.setMessage(t(showPolicies ? "show_devices" : "show_edges"));
        previous.active = page > 0;
        next.active = page + 1 < pageCount();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(graphics, font);
        int left = layout.left(), panelWidth = layout.panelWidth(), x = left + 8, body = layout.bodyWidth();
        p.rect(0, 0, width, height, theme.get(BACKGROUND));
        p.frame(left, TOP, panelWidth, layout.footerY() + BUTTON_HEIGHT - TOP + 6, 6, theme.get(LINE), theme.get(PANEL));
        p.textLine(getTitle(), x, TOP + 10, body - 90, theme.get(TEXT), true);
        var counter = Component.literal((page + 1) + " / " + pageCount());
        p.text(counter, left + panelWidth - 49 - p.width(counter, false) / 2, TOP + 12, theme.get(MUTED), false);
        var subtitle = blueprint == null ? Component.translatable("autoui.live.line.current", line.name())
                : t("subtitle", line.name(), blueprint.name());
        p.textLine(subtitle, x, TOP + 29, layout.subtitleWidth(policies.visible), theme.get(TEXT), false);
        var message = currentLine() ? feedback : status(Status.STALE_LINE);
        if (message != null) p.textLine(message, x, TOP + 44, body, theme.get(warning || !currentLine() ? ALERT : ACCENT), true);
        if (preview != null && preview.truncated()) p.textLine(t("truncated"), x, TOP + 56, body, theme.get(MUTED), false);

        List<Component> tooltip = List.of();
        for (int i = 0; i < layout.rows(); i++) {
            int index = page * layout.rows() + i;
            if (index >= rowCount()) break;
            int y = layout.rowY(i);
            var details = showPolicies ? drawPolicy(p, edges().get(index), x, y, body)
                    : drawSlot(p, slots().get(index), x, y, body);
            if (mouseX >= x && mouseX < x + body && mouseY >= y && mouseY < y + 25) tooltip = details;
        }
        super.render(graphics, mouseX, mouseY, delta);
        if (!tooltip.isEmpty()) graphics.renderComponentTooltip(font, tooltip, mouseX, mouseY);
    }

    private List<Component> drawPolicy(UiPainter p, DagGraph.Edge edge, int x, int y, int width) {
        var labels = policyLabels(edge);
        int split = width / 3;
        p.frame(x, y, width, 25, 4, theme.get(LINE), theme.get(SURFACE));
        p.textLine(labels.get(0), x + 6, y + 3, split - 12, theme.get(TEXT), true);
        p.textLine(labels.get(1), x + 6, y + 14, split - 12, theme.get(MUTED), false);
        p.textLine(labels.get(2), x + split, y + 3, width - split - 6, theme.get(TEXT), true);
        p.textLine(labels.get(3), x + split, y + 14, width - split - 6, theme.get(MUTED), false);
        return labels;
    }

    static List<Component> policyLabels(DagGraph.Edge edge) {
        var endpoint = Component.literal("#" + edge.id() + ": #" + edge.from() + " > #" + edge.to());
        var role = Component.translatable("autoui.dag.policy.role." + edge.role().name().toLowerCase(Locale.ROOT));
        var policy = Component.translatable("autoui.dag.policy.summary", role, edge.priority());
        var rule = edge.threshold();
        var mode = Component.translatable("autoui.dag.policy.mode." + rule.mode().name().toLowerCase(Locale.ROOT));
        var unit = Component.translatable(rule.unit() == ThresholdRule.Unit.PERCENT ? "autoui.dag.policy.percent"
                : "autoui.dag.unit." + edge.type().name().toLowerCase(Locale.ROOT));
        var threshold = rule.mode() == ThresholdRule.Mode.NONE ? Component.translatable("autoui.dag.policy.mode_tip.none")
                : Component.translatable("autoui.dag.policy.threshold_summary", mode, rule.value(), unit);
        return List.of(endpoint, DagText.media(edge.type()), policy, threshold,
                portLabel(DagText.media(edge.type()), DagText.side(edge.fromFace()), false, true, false),
                portLabel(DagText.media(edge.type()), DagText.side(edge.toFace()), true, false, edge.role() == EdgeRole.FEEDBACK));
    }

    private List<Component> drawSlot(UiPainter p, Slot slot, int x, int y, int width) {
        var placement = slot.placement();
        int split = width / 3;
        var id = Component.literal("#" + slot.id() + (slot.memberId() == 0 ? "" : ":" + slot.memberId()));
        var kind = t(slot.relay() ? "relay_device" : "graph_device");
        p.frame(x, y, width, 25, 4, theme.get(LINE), theme.get(SURFACE));
        p.textLine(id, x + 6, y + 3, split - 12, theme.get(TEXT), true);
        p.textLine(kind, x + 6, y + 14, split - 12, theme.get(MUTED), false);
        if (placement == null) {
            var missing = t("missing." + slot.missing().name().toLowerCase(Locale.ROOT));
            p.textLine(missing, x + split, y + 8, width - split - 6, theme.get(ALERT), false);
            return List.of(id, kind, missing);
        }
        var pos = placement.pos();
        var coords = t("coordinates", pos.getX(), pos.getY(), pos.getZ());
        var sides = placement.relativePorts().stream().map(BlueprintPreviewScreen::portLabel).toList();
        p.textLine(coords, x + split, y + 3, width - split - 6, theme.get(TEXT), false);
        if (!sides.isEmpty()) p.textLine(sides.getFirst(), x + split, y + 14, width - split - 6, theme.get(MUTED), false);
        var details = new ArrayList<>(List.of(id, kind, Component.literal(placement.block().toString()), coords));
        details.addAll(sides);
        return details;
    }

    static Component portLabel(RelativeNeed port) {
        return portLabel(DagText.media(port.type()), DagText.side(port.face().code()),
                port.input(), port.output(), port.buffer());
    }

    private static Component portLabel(Component medium, Component face, boolean input, boolean output, boolean buffer) {
        var role = input ? output ? "port_both" : "port_input" : output ? "port_output" : "port_unused";
        var label = t(role, medium, face).copy();
        if (buffer) label.append(" · ").append(Component.translatable("autoui.dag.policy.role.feedback"));
        return label;
    }

    private Button button(Component label, Button.OnPress action, int x, int y, int width) {
        return button(label, action, x, y, width, BUTTON_HEIGHT);
    }

    private Button button(Component label, Button.OnPress action, int x, int y, int width, int height) {
        return addRenderableWidget(new Button(x, y, width, height, label, action, Supplier::get) {
            @Override
            protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
                var p = new UiPainter(graphics, font);
                boolean highlighted = active && isHoveredOrFocused();
                var color = active ? this == confirm || highlighted ? ACCENT : TEXT : MUTED;
                int leading = Math.max(4, (getWidth() - p.width(getMessage(), true)) / 2);
                p.frame(getX(), getY(), getWidth(), getHeight(), 4, theme.get(highlighted ? ACCENT : LINE),
                        theme.get(highlighted ? HOVER : SURFACE));
                p.textLine(getMessage(), getX() + leading, getY() + (getHeight() - 10) / 2,
                        getWidth() - leading - 4, theme.get(color), true);
            }
        });
    }

    static Layout layout(int width, int height) {
        int panelWidth = Math.min(width - 16, 520);
        int footerY = height - 36;
        int rows = Math.clamp((footerY - FIRST_ROW - 8) / ROW_HEIGHT, 1, 10);
        return new Layout((width - panelWidth) / 2, panelWidth, rows, footerY);
    }

    record Layout(int left, int panelWidth, int rows, int footerY) {
        int bodyWidth() { return panelWidth - 16; }
        int subtitleWidth(boolean hasPolicies) { return hasPolicies ? bodyWidth() - POLICY_WIDTH - 6 : bodyWidth(); }
        int policyX() { return left + panelWidth - 8 - POLICY_WIDTH; }
        int rowY(int index) { return FIRST_ROW + index * ROW_HEIGHT; }
        int confirmX() { return left + 94; }
        int confirmWidth() { return 104; }
        int backX() { return left + panelWidth - 68; }
    }

    static Component clipboardError(WorkflowBlueprint.DecodeResult decoded) {
        return decoded.errors().getFirst().code() == WorkflowBlueprint.ErrorCode.LEGACY_VERSION
                ? status(Status.LEGACY_VERSION) : t("invalid_clipboard");
    }

    private static Component status(Status status) {
        return status == Status.LEGACY_VERSION ? Component.translatable("autoui.blueprint.legacy_version")
                : t("status." + status.name().toLowerCase(Locale.ROOT));
    }

    private static Component t(String key, Object... args) { return Component.translatable("autoui.blueprint.scan." + key, args); }
}
