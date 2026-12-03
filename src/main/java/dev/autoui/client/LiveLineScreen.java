package dev.autoui.client;

import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaReply;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService.Edit;
import dev.autoui.logistics.media.MediaSnapshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static dev.autoui.client.UiTheme.Color.*;

abstract class LiveLineScreen extends Screen {
    private static final int PANEL_HEIGHT = 240, MARGIN = 10, BUTTON_HEIGHT = 18;
    private final LineOverviewOverlay overview = new LineOverviewOverlay();
    private List<UiTheme> themes;
    protected UiTheme theme;
    private Snapshot state;
    private Button themeButton, previous, next, lineCounter, create, delete, rename;
    private Button dag, copy, scan, autoResume, locateController, run, recover, locateFault;
    private Button heldFilter, clearFilter;
    private List<MediaRow> mediaRows;
    private MediaReply mediaNotice;
    private Component note;
    private int left, top, panelWidth, ticks, mediaNoticeUntil, noteUntil;

    LiveLineScreen() { super(t("title")); }

    protected abstract void copyBlueprint(Snapshot graph);
    protected abstract void openPreview(LineSelection line);

    @Override
    protected void init() {
        themes = UiTheme.available(minecraft.getResourceManager());
        String id = UiTheme.preferred();
        theme = themes.stream().filter(option -> option.id().equals(id)).findFirst().orElse(themes.getFirst());
        panelWidth = Math.min(width - 16, 520);
        left = (width - panelWidth) / 2;
        top = Math.max(0, (height - PANEL_HEIGHT) / 2);
        int x = left + MARGIN, end = right();
        themeButton = button(theme.name(), end - 104, 5, 104, this::cycleTheme);
        previous = lineButton("<", "previous", x, Action.PREV_LINE);
        lineCounter = button(Component.empty(), x + 22, 24, 51, overview::open);
        next = lineButton(">", "next", x + 77, Action.NEXT_LINE);
        create = lineButton("+", "create", x + 99, Action.CREATE_LINE);
        delete = button(t("line.delete"), x + 121, 24, 47, () -> send(Action.DELETE_LINE));
        delete.setTooltip(Tooltip.create(t("line.safe_delete")));
        rename = button(t("rename.button"), x + 172, 24, 56, () -> {
            var line = selection();
            if (line != null) minecraft.setScreen(new RenameLineScreen(this, theme, line));
        });

        int actionWidth = (end - x - 12) / 4;
        dag = button(Component.translatable("autoui.dag.entry"), x, 46, actionWidth,
                () -> AutoUiClient.openDag(this, selection()));
        copy = button(Component.translatable("autoui.blueprint.export_short"), x + actionWidth + 4, 46,
                actionWidth, () -> {
                    if (state != null && state.selection() != null) copyBlueprint(state);
                });
        copy.setTooltip(Tooltip.create(Component.translatable("autoui.blueprint.copy")));
        scan = button(t("scan_short"), x + 2 * (actionWidth + 4), 46, actionWidth, () -> openPreview(selection()));
        scan.setTooltip(Tooltip.create(BlueprintPreviewScreen.entryLabel()));
        button(t("demo"), x + 3 * (actionWidth + 4), 46, actionWidth, AutoUiClient::openDemo);

        autoResume = button(ControllerUi.resume(null), end - 154, 75, 104, () -> ControllerUi.toggle(state));
        locateController = button(ControllerUi.text("locate"), end - 46, 75, 46, () -> ControllerUi.locate(state));

        int runWidth = (end - x - 8) / 3;
        run = button(t("start"), x, 141, runWidth, () -> {
            if (state != null && (state.canStop() || state.runnable())) send(state.canStop() ? Action.STOP : Action.START);
        });
        recover = button(t("recover"), x + runWidth + 4, 141, runWidth, () -> send(Action.RECOVER));
        locateFault = button(t("locate_fault"), x + 2 * (runWidth + 4), 141, runWidth, this::locateFault);

        mediaRows = List.of(mediaRow(MediaKind.ENERGY, 164), mediaRow(MediaKind.FLUID, 186));
        heldFilter = button(MediaUi.text("held_short"), end - 128, 209, 62,
                () -> sendMedia(MediaKind.FLUID, MediaAction.SET_HELD_FILTER));
        heldFilter.setTooltip(Tooltip.create(MediaUi.text("set_held_filter")));
        clearFilter = button(MediaUi.text("clear_short"), end - 62, 209, 62,
                () -> sendMedia(MediaKind.FLUID, MediaAction.CLEAR_FILTER));
        clearFilter.setTooltip(Tooltip.create(MediaUi.text("clear_filter")));
        AutoUiClient.send(Action.SYNC);
        updateButtons();
    }

    private int right() { return left + panelWidth - MARGIN; }

    private Button button(Component label, int x, int y, int width, Runnable action) {
        return addRenderableWidget(Button.builder(label, b -> action.run())
                .bounds(x, top + y, width, BUTTON_HEIGHT).build());
    }

    private Button lineButton(String label, String hint, int x, Action action) {
        var button = button(Component.literal(label), x, 24, 18, () -> send(action));
        button.setTooltip(Tooltip.create(t("line." + hint)));
        return button;
    }

    private record MediaRow(MediaKind kind, int y, Button source, Button target, Button run, Button clear) {}

    private MediaRow mediaRow(MediaKind kind, int y) {
        int wide = Math.clamp((panelWidth - 180) / 2, 40, 64), end = right();
        var clear = button(MediaUi.text("unbind"), end - wide, y + 1, wide, () -> sendMedia(kind, MediaAction.CLEAR));
        clear.setTooltip(Tooltip.create(MediaUi.text("unbind_hint")));
        var run = button(MediaUi.text("start"), end - 2 * wide - 4, y + 1, wide, () -> {
            sendMedia(kind, mediaLink(kind).running() ? MediaAction.STOP : MediaAction.START);
        });
        var target = button(Component.literal(">"), run.getX() - 23, y + 1, 19, () -> locateMedia(kind, false));
        var source = button(Component.literal("<"), target.getX() - 23, y + 1, 19, () -> locateMedia(kind, true));
        return new MediaRow(kind, y, source, target, run, clear);
    }

    private MediaSnapshot.Link mediaLink(MediaKind kind) {
        return (state == null ? MediaSnapshot.EMPTY : state.media()).link(kind);
    }

    private LineSelection selection() { return state == null ? null : state.selection(); }
    private List<LineOverview> lines() { return state == null ? List.of() : state.overview(); }

    private void sendMedia(MediaKind kind, MediaAction action) {
        if (state != null) AutoUiClient.sendMedia(kind, action, state.lineId());
    }

    private void send(Action action) {
        if (state != null) AutoUiClient.send(action, state.lineId());
    }

    private NodeView faultDevice() {
        if (state == null || state.lineId() == null) return null;
        int id = state.blockedNode();
        for (var node : state.nodes()) if (node.id() == id && node.pos() != null) return node;
        return null;
    }

    private void locateFault() {
        var node = faultDevice();
        if (node != null) AutoUiClient.locateGraphNode(state.lineId(), node, true);
        else if (state != null && state.blockedEdge() >= 0) AutoUiClient.openDag(this, selection(), state.blockedEdge());
    }

    private void locateMedia(MediaKind kind, boolean source) {
        var current = LiveLineNetwork.snapshot();
        if (state == null || state.lineId() == null || current == null || !state.lineId().equals(current.lineId())) return;
        var link = current.media().link(kind);
        var port = source ? link.source() : link.target();
        var endpoint = port.endpoint();
        if (endpoint != null) {
            var tone = port.availability().fault() ? HighlightTarget.Kind.FAULT
                    : source ? HighlightTarget.Kind.SOURCE : HighlightTarget.Kind.TARGET;
            AutoUiClient.locateBlock(new BlockPos(endpoint.x(), endpoint.y(), endpoint.z()), tone, MediaUi.blockName(port));
        }
    }

    private void cycleTheme() {
        theme = themes.get((themes.indexOf(theme) + 1) % themes.size());
        UiTheme.savePreference(theme.id());
        themeButton.setMessage(theme.name());
    }

    void hint(Component message) {
        note = message;
        noteUntil = ticks + 100;
    }

    @Override
    public void tick() {
        if (++ticks % 20 == 0) AutoUiClient.send(Action.SYNC);
        updateButtons();
        var reply = LiveLineNetwork.takeMediaReply();
        if (reply != null) {
            mediaNotice = reply.edit() == Edit.UPDATED ? null : reply;
            mediaNoticeUntil = ticks + 60;
        }
    }

    private void updateButtons() {
        var latest = LiveLineNetwork.snapshot();
        if (state != null && !Objects.equals(state.lineId(), latest == null ? null : latest.lineId())) {
            overview.close();
            note = null;
            mediaNotice = null;
        }
        state = latest;
        var line = selection();
        previous.active = next.active = line != null && line.count() > 1;
        create.active = line != null && line.canCreate();
        delete.active = line != null && line.canDelete();
        rename.active = line != null && AutoUiClient.canRenameLine();
        lineCounter.active = !lines().isEmpty();
        lineCounter.setMessage(Component.literal(line == null ? "#-/-" : "#" + (line.index() + 1) + "/" + line.count()));
        lineCounter.setTooltip(Tooltip.create(line == null ? t("overview.title")
                : t("line.current", line.name()).copy().append("\n").append(t("overview.title"))));
        dag.active = line != null && AutoUiClient.hasDag();
        copy.active = line != null && (!state.nodes().isEmpty()
                || mediaRows.stream().anyMatch(row -> mediaLink(row.kind()).configured()));
        scan.active = BlueprintPreviewScreen.canOpen(line);
        autoResume.active = ControllerUi.canToggle(state);
        autoResume.setMessage(ControllerUi.resume(state));
        autoResume.setTooltip(ControllerUi.needsController(state) ? Tooltip.create(ControllerUi.required()) : null);
        locateController.active = state != null && state.controllerPos() != null;
        boolean running = state != null && state.running();
        boolean canStop = state != null && state.canStop();
        run.active = line != null && (canStop || state.runnable());
        run.setMessage(t(canStop ? "stop" : "start"));
        run.setTooltip(!running && hasBlocker() ? Tooltip.create(blockingMessage()) : null);
        recover.active = line != null && state.pending() > 0 && !running;
        locateFault.active = faultDevice() != null || state != null && state.blockedEdge() >= 0 && AutoUiClient.hasDag();
        boolean mediaAvailable = line != null && AutoUiClient.hasMedia();
        heldFilter.active = mediaAvailable;
        clearFilter.active = mediaAvailable && mediaLink(MediaKind.FLUID).filter() != null;
        for (var row : mediaRows) {
            var link = mediaLink(row.kind());
            row.run().active = mediaAvailable && link.complete();
            row.run().setMessage(MediaUi.runLabel(link));
            row.run().setTooltip(Tooltip.create(MediaUi.status(link).copy().append("\n").append(AutoUiClient.mediaBindHint(row.kind()))));
            row.clear().active = mediaAvailable && link.configured();
            updatePort(row.source(), link.source(), true, row.kind());
            updatePort(row.target(), link.target(), false, row.kind());
        }
    }

    private static void updatePort(Button button, MediaSnapshot.Port port, boolean source, MediaKind kind) {
        button.active = port.endpoint() != null;
        var label = MediaUi.text(source ? "source" : "target");
        button.setTooltip(Tooltip.create(button.active
                ? label.copy().append(": ").append(MediaUi.blockName(port)).append("\n").append(MediaUi.location(port))
                    .append(port.hasStorage() ? "\n" + port.amount() + " / " + port.capacity() + " " + kind.unit() : "")
                : label.copy().append(": ").append(t("unbound"))));
    }

    private boolean hasBlocker() { return state != null && state.blockingReason() != BlockingReason.NONE; }

    private Component blockingMessage() {
        var message = AutoUiClient.blockingText(state.blockingReason()).copy();
        if (state.blockedNode() >= 0) message.append(" ").append(t("blocked_node", state.blockedNode()));
        if (state.blockedEdge() >= 0) message.append(" ").append(t("blocked_edge", state.blockedEdge()));
        return message;
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void removed() { overview.close(); }
    @Override public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {}

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (AutoUiClient.matchesKey(key, scanCode)) {
            onClose();
            return true;
        }
        if (overview.isOpen()) {
            if (key == GLFW.GLFW_KEY_ESCAPE) overview.close();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        return overview.click(lineCounter.getX(), top + 43, width, height, x, y, button, lines())
                || super.mouseClicked(x, y, button);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        return overview.scroll(top + 43, height, vertical, lines().size()) || super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(g, font);
        int x = left + MARGIN, room = right() - x;
        p.rect(0, 0, width, height, c(BACKGROUND));
        p.frame(left, top, panelWidth, PANEL_HEIGHT, 8, c(LINE), c(PANEL));
        p.textLine(getTitle(), x, top + 11, themeButton.getX() - x - 6, c(ACCENT), true);
        var line = selection();
        if (line != null) p.textLine(Component.literal(line.name()), rename.getX() + rename.getWidth() + 5, top + 29,
                right() - rename.getX() - rename.getWidth() - 5, c(TEXT), true);
        int controllerWidth = autoResume.getX() - x - 5;
        p.textLine(ControllerUi.status(state), x, top + 74, controllerWidth,
                c(state != null && state.controllerAvailable() ? ACCENT : MUTED), true);
        p.textLine(ControllerUi.position(state), x, top + 86, controllerWidth, c(TEXT), false);
        Component tip = drawGraphSummary(p, x, room, mouseX, mouseY);
        for (var row : mediaRows) {
            var rowTip = drawMediaRow(p, row, mouseX, mouseY);
            if (rowTip != null) tip = rowTip;
        }
        var filter = mediaLink(MediaKind.FLUID).filter();
        p.textLine(MediaUi.text("filter_status", filter == null ? MediaUi.text("filter_any") : filter.rule()),
                x, top + 213, heldFilter.getX() - x - 6, c(MUTED), false);
        if (note != null && ticks < noteUntil) p.textLine(note, x, top + 229, room, c(ACCENT), false);
        if (overview.isOpen()) {
            super.render(g, -1, -1, delta);
            overview.draw(g, p, theme, lineCounter.getX(), top + 43, width, height, mouseX, mouseY,
                    state == null ? null : state.lineId(), lines());
        } else {
            super.render(g, mouseX, mouseY, delta);
            if (tip != null) g.renderTooltip(font, font.split(tip, Math.min(250, width - 16)), mouseX, mouseY);
        }
    }

    private Component drawGraphSummary(UiPainter p, int x, int room, int mouseX, int mouseY) {
        p.rect(x, top + 96, room, 1, c(LINE));
        var status = state == null ? t("status.connecting")
                : state.running() ? t("status.running") : state.resumePending() ? t("status.resume_pending")
                : state.runnable() ? t("status.ready") : t("status.paused");
        p.textLine(status, x, top + 101, room / 2, c(state != null && state.running() ? ACCENT : MUTED), true);
        if (state != null) {
            Component count = state.pending() > 0 ? t("pending", state.pending())
                    : t("graph_counts", state.nodes().size(), state.edges().size());
            p.textLine(count, x + room / 2, top + 101, room - room / 2, c(state.pending() > 0 ? ALERT : TEXT), false);
        }
        var blocker = hasBlocker() ? blockingMessage() : null;
        if (blocker != null) p.textLine(blocker, x, top + 113, room, c(ALERT), false);
        if (selection() != null) {
            var timing = state.timing();
            p.textLine(t("overview.rate", String.format(Locale.ROOT, "%.1f", state.rates().outputPerMin())),
                    x, top + 126, room / 2 - 4, c(ITEM), false);
            p.textLine(LineTimingText.summary(timing), x + room / 2, top + 126, room - room / 2,
                    c(timing.sampled() ? TEXT : MUTED), false);
        }
        return blocker != null && mouseX >= x && mouseX < right() && mouseY >= top + 111 && mouseY < top + 124
                ? blocker : null;
    }

    private Component drawMediaRow(UiPainter p, MediaRow row, int mouseX, int mouseY) {
        var link = mediaLink(row.kind());
        int x = left + MARGIN, y = top + row.y(), room = row.source().getX() - x - 4;
        int accent = c(MediaUi.color(row.kind()));
        boolean editFailed = mediaNotice != null && mediaNotice.kind() == row.kind() && ticks < mediaNoticeUntil;
        p.frame(x, y, room, 20, 4, c(link.fault() || editFailed ? ALERT : LINE), c(SURFACE));
        var rate = MediaUi.rate(link);
        int rateWidth = Math.min(room / 2, p.width(rate, false));
        p.textLine(MediaUi.title(row.kind()), x + 5, y + 1, room - rateWidth - 10, accent, true);
        p.textLine(rate, x + room - rateWidth - 4, y + 1, rateWidth, link.flowing() ? accent : c(MUTED), false);
        var status = editFailed ? t("feedback." + mediaNotice.feedbackKey())
                : MediaUi.status(link);
        p.textLine(status, x + 5, y + 10, room - 10, c(link.fault() || editFailed ? ALERT : TEXT), false);
        if (mouseX < x || mouseX >= x + room || mouseY < y || mouseY >= y + 20) return null;
        return status.copy().append("\n").append(AutoUiClient.mediaBindHint(row.kind()));
    }

    private int c(UiTheme.Color color) { return theme.get(color); }
    private static Component t(String key, Object... args) { return Component.translatable("autoui.live." + key, args); }
}
