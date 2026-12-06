package dev.autoui.client;

import dev.autoui.client.dag.DagText;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.logistics.ControllerRole;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static dev.autoui.client.UiTheme.Color.*;

abstract class LiveLineScreen extends ControllerScreen {
    private static final int PANEL_HEIGHT = 220, MARGIN = 10, BUTTON_HEIGHT = 18;
    private final LineOverviewOverlay overview = new LineOverviewOverlay();
    private final EnumMap<MediaType, Button> layerButtons = new EnumMap<>(MediaType.class);
    private List<UiTheme> themes;
    protected UiTheme theme;
    private Snapshot state;
    private Button themeButton, permissions, previous, next, lineCounter, create, delete, rename;
    private Button dag, copy, scan, upgrades, autoResume, locateController, run, recover, locateFault;
    private Component note;
    private int left, top, panelWidth, ticks, noteUntil;

    LiveLineScreen(ControllerScreenSession session) { super(t("title"), session); }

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
        int themeWidth = Math.min(104, (end - x) / 3);
        themeButton = button(theme.name(), end - themeWidth, 5, themeWidth, this::cycleTheme);
        permissions = button(ControllerPermissionsScreen.text("title"), themeButton.getX() - 86, 5, 82, () -> {
            if (currentRole().canManage()) showChild(new ControllerPermissionsScreen(this, theme));
        });
        previous = lineButton("<", "previous", x, Action.PREV_LINE);
        lineCounter = button(Component.empty(), x + 22, 24, 51, overview::open);
        next = lineButton(">", "next", x + 77, Action.NEXT_LINE);
        create = lineButton("+", "create", x + 99, Action.CREATE_LINE);
        delete = button(t("line.delete"), x + 121, 24, 47, () -> send(Action.DELETE_LINE));
        delete.setTooltip(Tooltip.create(t("line.safe_delete")));
        rename = button(t("rename.button"), x + 172, 24, 56, () -> {
            var line = selection();
            if (line != null && currentRole().canWrite()) showChild(new RenameLineScreen(this, theme, line));
        });

        int actionWidth = (end - x - 12) / 4;
        dag = button(graphEntry(currentRole()), x, 46, actionWidth,
                () -> AutoUiClient.openDag(this, selection()));
        copy = button(Component.translatable("autoui.blueprint.export_short"), x + actionWidth + 4, 46,
                actionWidth, () -> {
                    var live = liveSnapshot();
                    if (live != null && live.selection() != null && live.hasTopology()) copyBlueprint(live);
                });
        copy.setTooltip(Tooltip.create(Component.translatable("autoui.blueprint.copy")));
        scan = button(t("scan_short"), x + 2 * (actionWidth + 4), 46, actionWidth, () -> openPreview(selection()));
        scan.setTooltip(Tooltip.create(BlueprintPreviewScreen.entryLabel()));
        upgrades = button(ControllerUpgradesScreen.text("entry"), x + 3 * (actionWidth + 4), 46, actionWidth, () -> {
            if (AutoUiClient.hasUpgrades()) showChild(new ControllerUpgradesScreen(this, theme));
        });

        autoResume = button(ControllerUi.resume(null), end - 154, 75, 104, () -> send(Action.TOGGLE_AUTO_RESUME));
        locateController = button(ControllerUi.text("locate"), end - 46, 75, 46, this::locateController);

        int runWidth = (end - x - 8) / 3;
        run = button(t("start"), x, 141, runWidth, () -> {
            if (state != null && (state.canStop() || state.runnable())) send(state.canStop() ? Action.STOP : Action.START);
        });
        recover = button(t("recover"), x + runWidth + 4, 141, runWidth, () -> send(Action.RECOVER));
        locateFault = button(t("locate_fault"), x + 2 * (runWidth + 4), 141, runWidth, this::locateFault);

        var media = MediaType.values();
        int layerRoom = end - x - 4 * (media.length - 1);
        for (int i = 0; i < media.length; i++) {
            var type = media[i];
            int offset = layerRoom * i / media.length;
            int layerWidth = layerRoom * (i + 1) / media.length - offset;
            layerButtons.put(type, button(DagText.media(type), x + offset + 4 * i, 179, layerWidth,
                    () -> AutoUiClient.openDag(this, selection(), -1, type)));
        }
        syncHost();
        updateButtons();
    }

    private int right() { return left + panelWidth - MARGIN; }

    private Button button(Component label, int x, int y, int width, Runnable action) {
        return addRenderableWidget(new Button(x, top + y, width, BUTTON_HEIGHT, label, b -> action.run(),
                java.util.function.Supplier::get) {
            @Override
            protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
                boolean highlighted = active && isHoveredOrFocused();
                var p = new UiPainter(graphics, font);
                p.frame(getX(), getY(), getWidth(), getHeight(), 4, theme.get(highlighted ? ACCENT : LINE),
                        theme.get(active ? (highlighted ? HOVER : SURFACE) : PANEL));
                int inset = Math.max(3, (getWidth() - p.width(getMessage(), true)) / 2);
                p.textLine(getMessage(), getX() + inset, getY() + (getHeight() - font.lineHeight) / 2 + 1,
                        getWidth() - inset - 3, theme.get(active ? TEXT : MUTED), true);
            }
        });
    }

    private Button lineButton(String label, String hint, int x, Action action) {
        var button = button(Component.literal(label), x, 24, 18, () -> send(action));
        button.setTooltip(Tooltip.create(t("line." + hint)));
        return button;
    }

    private LineSelection selection() { return state == null ? null : state.selection(); }
    private List<LineOverview> lines() { return state == null ? List.of() : state.overview(); }

    private void send(Action action) {
        if (state != null) sendAction(action, state.lineId());
    }

    private void selectLine(String id) {
        if (currentRole().canRead()) AutoUiClient.selectLine(hostToken(), id);
    }

    private void locateController() {
        var host = hostView();
        if (host != null && canLocateInWorld()) {
            AutoUiClient.locateBlock(hostToken(), host.pos(), HighlightTarget.Kind.CONTROLLER, ControllerUi.name(host));
        }
    }

    private NodeView faultDevice() {
        if (state == null || state.lineId() == null) return null;
        int id = state.blockedNode();
        for (var node : state.nodes()) if (node.id() == id && node.pos() != null) return node;
        return null;
    }

    private void locateFault() {
        if (state != null && state.blockedEdge() >= 0 && AutoUiClient.hasDag()) {
            AutoUiClient.openDag(this, selection(), state.blockedEdge(), null);
            return;
        }
        var node = faultDevice();
        if (node != null && canLocateInWorld()) AutoUiClient.locateGraphNode(hostToken(), state.lineId(), node, true);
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
        super.tick();
        ticks++;
        updateButtons();
    }

    private void updateButtons() {
        var latest = liveSnapshot();
        if (state != null && !Objects.equals(state.lineId(), latest == null ? null : latest.lineId())) {
            overview.close();
            note = null;
        }
        state = latest;
        var role = currentRole();
        boolean writable = role.canWrite();
        permissions.visible = permissions.active = role.canManage();
        var line = selection();
        previous.active = next.active = line != null && line.count() > 1;
        create.active = writable && line != null && line.canCreate();
        delete.active = writable && line != null && line.canDelete();
        rename.active = writable && line != null && AutoUiClient.canRenameLine();
        lineCounter.active = !lines().isEmpty();
        lineCounter.setMessage(Component.literal(line == null ? "#-/-" : "#" + (line.index() + 1) + "/" + line.count()));
        lineCounter.setTooltip(Tooltip.create(line == null ? t("overview.title")
                : t("line.current", line.name()).copy().append("\n").append(t("overview.title"))));
        dag.active = line != null && AutoUiClient.hasDag();
        dag.setMessage(graphEntry(role));
        upgrades.active = role.canRead() && AutoUiClient.hasUpgrades();
        copy.active = line != null && state.hasTopology() && !state.nodes().isEmpty();
        var graphNotice = graphNotice();
        copy.setTooltip(Tooltip.create(graphNotice == null ? Component.translatable("autoui.blueprint.copy") : graphNotice));
        scan.active = writable && BlueprintPreviewScreen.canOpen(line);
        autoResume.active = writable && line != null;
        autoResume.setMessage(ControllerUi.resume(state));
        autoResume.setTooltip(ControllerUi.needsController(state) ? Tooltip.create(ControllerUi.required()) : null);
        var host = hostView();
        locateController.active = host != null && canLocateInWorld();
        locateController.setTooltip(host == null ? null : Tooltip.create(ControllerUi.coordinates(host)));
        boolean running = state != null && state.running();
        boolean canStop = state != null && state.canStop();
        run.active = writable && line != null && (canStop || state.runnable());
        run.setMessage(t(canStop ? "stop" : "start"));
        run.setTooltip(!running && hasBlocker() ? Tooltip.create(blockingMessage()) : null);
        recover.active = writable && line != null && state.pending() > 0 && !running;
        locateFault.active = faultDevice() != null && canLocateInWorld()
                || state != null && state.blockedEdge() >= 0 && AutoUiClient.hasDag();
        updateLayerButtons();
    }

    private void updateLayerButtons() {
        for (var entry : layerButtons.entrySet()) {
            var type = entry.getKey();
            var button = entry.getValue();
            button.active = dag.active;
            if (state == null || !state.hasTopology()) {
                button.setMessage(DagText.media(type));
                var notice = graphNotice();
                button.setTooltip(notice == null ? null : Tooltip.create(notice));
                continue;
            }
            int total = 0, enabled = 0;
            for (var edge : state.edges()) {
                if (edge.type() == type) {
                    total++;
                    if (edge.enabled()) enabled++;
                }
            }
            var label = t("media_edges", DagText.media(type), total);
            if (type == MediaType.CHEMICAL && UiPainter.width(font, label, true) > button.getWidth() - 6) {
                label = t("media_edges", DagText.t("layer.chemical.short"), total);
            }
            button.setMessage(label);
            button.setTooltip(button.active ? Tooltip.create(Component.empty().append(DagText.media(type))
                    .append(": ").append(t("media_enabled", enabled, total))) : null);
        }
    }

    private boolean hasBlocker() { return state != null && state.blockingReason() != BlockingReason.NONE; }

    private Component graphNotice() {
        return state == null || state.hasTopology() ? null : DagText.status(state.graphState().diagnostic());
    }

    private Component blockingMessage() {
        var message = AutoUiClient.blockingText(state.blockingReason()).copy();
        if (state.blockedNode() >= 0) message.append(" ").append(t("blocked_node", state.blockedNode()));
        if (state.blockedEdge() >= 0) message.append(" ").append(t("blocked_edge", state.blockedEdge()));
        return message;
    }

    @Override public void removed() {
        overview.close();
        super.removed();
    }
    @Override public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {}

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (overview.isOpen()) {
            if (key == GLFW.GLFW_KEY_ESCAPE) overview.close();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        return overview.click(lineCounter.getX(), top + 43, width, height, x, y, button, lines(), this::selectLine)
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
        p.textLine(getTitle(), x, top + 11, (permissions.visible ? permissions.getX() : themeButton.getX()) - x - 6, c(ACCENT), true);
        var line = selection();
        if (line != null) p.textLine(Component.literal(line.name()), rename.getX() + rename.getWidth() + 5, top + 29,
                right() - rename.getX() - rename.getWidth() - 5, c(TEXT), true);
        int controllerWidth = autoResume.getX() - x - 5;
        var host = hostView();
        p.textLine(ControllerUi.status(host), x, top + 74, controllerWidth, c(host == null ? MUTED : ACCENT), true);
        p.textLine(ControllerUi.position(host), x, top + 86, controllerWidth, c(TEXT), false);
        Component tip = drawGraphSummary(p, x, room, mouseX, mouseY);
        p.rect(x, top + 164, room, 1, c(LINE));
        var graphNotice = graphNotice();
        p.textLine(graphNotice == null ? t("graph_layers") : graphNotice, x, top + 168, room,
                c(graphNotice == null ? MUTED : ALERT), true);
        for (var entry : layerButtons.entrySet()) {
            var button = entry.getValue();
            p.rect(button.getX() + 2, top + 198, button.getWidth() - 4, 1,
                    c(button.active ? DagText.mediaColor(entry.getKey()) : LINE));
        }
        if (note != null && ticks < noteUntil) p.textLine(note, x, top + 204, room, c(ACCENT), false);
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
                    : state.hasTopology() ? t("graph_counts", state.nodes().size(), state.edges().size()) : Component.empty();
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

    private int c(UiTheme.Color color) { return theme.get(color); }
    static Component graphEntry(ControllerRole role) {
        return Component.translatable(role.canWrite() ? "autoui.dag.entry" : "autoui.dag.view_entry");
    }
    private static Component t(String key, Object... args) { return Component.translatable("autoui.live." + key, args); }
}
