package dev.autoui.client;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintScanNetwork;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

import static dev.autoui.client.UiTheme.Color.*;

/** Live canvas review screen. The scan and the binding are always separate actions. */
final class BlueprintPreviewScreen extends Screen {
    private static final int TOP = 8, FIRST_ROW = TOP + 68, ROW_HEIGHT = 28, BUTTON_HEIGHT = 20;
    private final FactoryScreen parent;
    private final UiTheme theme;
    private final LineSelection line;
    private Layout layout;
    private static WorkflowBlueprint lastExport;
    private Button scan, confirm, previous, next, useExport;
    private boolean clipboardInvalid;
    private boolean opened, confirming;
    private int ticks, requestedAt, page;
    private UUID requestId;
    private Reply preview;
    private Component feedback;
    private boolean warning;
    private String blueprintName;

    private BlueprintPreviewScreen(FactoryScreen parent, UiTheme theme, LineSelection line) {
        super(t("title"));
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
                && NetworkRegistry.hasChannel(connection, ScanRequest.ID.id())
                && NetworkRegistry.hasChannel(connection, ConfirmRequest.ID.id())
                && NetworkRegistry.hasChannel(connection, Reply.ID.id());
    }

    static void open(FactoryScreen parent, UiTheme theme, LineSelection line) {
        if (canOpen(line)) Minecraft.getInstance().setScreen(new BlueprintPreviewScreen(parent, theme, line));
    }

    @Override
    protected void init() {
        layout = layout(width, height);
        int right = layout.left() + layout.panelWidth();
        previous = button(Component.literal("<"), b -> turnPage(-1), right - 91, TOP + 6, 20);
        next = button(Component.literal(">"), b -> turnPage(1), right - 28, TOP + 6, 20);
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

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() { minecraft.setScreen(parent); }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        // The preview has its own opaque background.
    }

    @Override
    public void tick() {
        ticks++;
        if (requestId != null) {
            var reply = BlueprintScanNetwork.takeReply(requestId);
            if (reply != null) {
                if (!confirming) preview = reply;
                var status = reply.status();
                feedback = status(status);
                warning = status != Status.READY && status != Status.APPLIED;
                if (status == Status.APPLIED) parent.hint(feedback);
                requestId = null;
            } else if (ticks - requestedAt >= 100) {
                feedback = t("no_response");
                warning = true;
                requestId = null;
            }
        }
        updateActions();
    }

    private boolean currentLine() {
        var snapshot = LiveLineNetwork.snapshot();
        return canOpen(line) && snapshot != null && line.id().equals(snapshot.lineId());
    }

    private void scanClipboard() {
        if (requestId != null || !currentLine()) return;
        preview = null;
        confirming = warning = false;
        page = 0;
        blueprintName = null;
        var decoded = WorkflowBlueprint.decode(minecraft.keyboardHandler.getClipboard());
        if (!decoded.isSuccess()) {
            feedback = clipboardError(decoded);
            clipboardInvalid = true;
            warning = true;
            return;
        }
        scanBlueprint(decoded.blueprint());
    }

    private void scanBlueprint(WorkflowBlueprint blueprint) {
        clipboardInvalid = false;
        warning = false;
        var request = ScanRequest.forBlueprint(UUID.randomUUID(), line.id(), blueprint);
        if (!request.valid()) {
            feedback = status(Status.INVALID_REQUIREMENTS);
            warning = true;
            return;
        }
        blueprintName = blueprint.name();
        begin(request.requestId(), "scanning");
        PacketDistributor.sendToServer(request);
    }

    private void confirm() {
        updateActions();
        if (!confirm.active) return;
        confirming = true;
        var request = new ConfirmRequest(UUID.randomUUID(), line.id(), preview.token());
        begin(request.requestId(), "confirming");
        PacketDistributor.sendToServer(request);
    }

    private void begin(UUID id, String message) {
        requestId = id;
        requestedAt = ticks;
        feedback = t(message);
        warning = false;
        updateActions();
    }

    private List<Slot> slots() { return preview == null ? List.of() : preview.slots(); }

    private int pageCount() { return Math.max(1, (slots().size() + layout.rows() - 1) / layout.rows()); }

    private void turnPage(int by) {
        page = Math.clamp(page + by, 0, pageCount() - 1);
        updateActions();
    }

    private void updateActions() {
        page = Math.min(page, pageCount() - 1);
        scan.active = requestId == null && currentLine();
        useExport.visible = useExport.active = clipboardInvalid && lastExport != null && scan.active;
        confirm.active = scan.active && !confirming && preview != null && preview.token() != null;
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
        var subtitle = blueprintName == null ? Component.translatable("autoui.live.line.current", line.name())
                : t("subtitle", line.name(), blueprintName);
        p.textLine(subtitle, x, TOP + 29, body, theme.get(TEXT), false);
        var message = currentLine() ? feedback : status(Status.STALE_LINE);
        if (message != null) p.textLine(message, x, TOP + 44, body, theme.get(warning || !currentLine() ? ALERT : ACCENT), true);
        if (preview != null && preview.truncated()) p.textLine(t("truncated"), x, TOP + 56, body, theme.get(MUTED), false);

        List<Component> tooltip = List.of();
        for (int i = 0; i < layout.rows(); i++) {
            int index = page * layout.rows() + i;
            if (index >= slots().size()) break;
            var slot = slots().get(index);
            int y = layout.rowY(i);
            List<Component> details = drawSlot(p, slot, x, y, body);
            if (mouseX >= x && mouseX < x + body && mouseY >= y && mouseY < y + 25) tooltip = details;
        }
        super.render(graphics, mouseX, mouseY, delta);
        if (!tooltip.isEmpty()) graphics.renderComponentTooltip(font, tooltip, mouseX, mouseY);
    }

    private List<Component> drawSlot(UiPainter p, Slot slot, int x, int y, int width) {
        var placement = slot.placement();
        int split = width / 3;
        var id = Component.literal("#" + slot.id());
        var kind = t(slot.relay() ? "relay_device" : slot.id() < WorkflowBlueprint.MAX_NODES ? "graph_device" : "media_device");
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
        var faces = placement.faces();
        var sides = new ArrayList<Component>();
        var itemFaceLabel = itemFaceLabel(faces.get(Port.ITEM_INPUT), faces.get(Port.ITEM_OUTPUT));
        if (itemFaceLabel != null) sides.add(itemFaceLabel);
        for (var port : Port.values()) {
            if (port == Port.ITEM_INPUT || port == Port.ITEM_OUTPUT || !faces.containsKey(port)) continue;
            sides.add(t("media_face", Component.translatable("autoui.kind." + switch (port) {
                case ENERGY_INPUT -> "energy_target";
                case ENERGY_OUTPUT -> "energy_source";
                case FLUID_INPUT -> "fluid_target";
                case FLUID_OUTPUT -> "fluid_source";
                default -> throw new IllegalStateException("Not a media port");
            }), side(faces.get(port))));
        }
        p.textLine(coords, x + split, y + 3, width - split - 6, theme.get(TEXT), false);
        if (!sides.isEmpty()) p.textLine(sides.getFirst(), x + split, y + 14, width - split - 6, theme.get(MUTED), false);
        var details = new ArrayList<>(List.of(id, kind, Component.literal(placement.block().toString()), coords));
        details.addAll(sides);
        return details;
    }

    static Component itemFaceLabel(Direction input, Direction output) {
        if (input != null && output != null) return t("machine_faces", side(input), side(output));
        if (input != null) return t("item_input_face", side(input));
        return output == null ? null : t("item_output_face", side(output));
    }

    private Button button(Component label, Button.OnPress action, int x, int y, int width) {
        return addRenderableWidget(new Button(x, y, width, BUTTON_HEIGHT, label, action, Supplier::get) {
            @Override
            protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
                var p = new UiPainter(graphics, font);
                boolean highlighted = active && isHoveredOrFocused();
                var color = active ? this == confirm || highlighted ? ACCENT : TEXT : MUTED;
                int leading = Math.max(4, (getWidth() - p.width(getMessage(), true)) / 2);
                p.frame(getX(), getY(), getWidth(), getHeight(), 4, theme.get(highlighted ? ACCENT : LINE),
                        theme.get(highlighted ? HOVER : SURFACE));
                p.textLine(getMessage(), getX() + leading, getY() + 5, getWidth() - leading - 4, theme.get(color), true);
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

    private static Component side(Direction side) { return Component.translatable("autoui.live.side." + side.getName()); }

    private static Component t(String key, Object... args) { return Component.translatable("autoui.blueprint.scan." + key, args); }
}
