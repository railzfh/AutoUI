package dev.autoui.client;

import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.MachineKind;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaReply;
import net.minecraft.core.registries.BuiltInRegistries;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.Status;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService.Edit;
import dev.autoui.logistics.media.MediaSnapshot;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;

import java.util.List;
import java.util.Locale;

import static dev.autoui.client.UiTheme.Color.*;

final class LiveLineScreen extends Screen {
    private static final int PANEL_HEIGHT = 240, CARDS_Y = 70, ACTIONS_Y = 172, MEDIA_Y = 192, MEDIA_ROW = 23;
    private final Component sourceKey;
    private final Component targetKey;
    private final Component machineKey;
    private UiTheme theme;
    private Button run;
    private Button recover;
    private Button clear;
    private Button disarm;
    private Button lower;
    private Button raise;
    private Button autoResume, locateController;
    private Button previousLine, nextLine, createLine, deleteLine, lineCounter;
    private Button dag;
    private List<MediaRow> mediaRows = List.of();
    private LiveLineNetwork.Snapshot state;
    private MediaReply mediaNotice;
    private int mediaNoticeUntil;
    private int left, top, panelWidth, ticks;

    LiveLineScreen(Component sourceKey, Component targetKey, Component machineKey) {
        super(t("title"));
        this.sourceKey = sourceKey;
        this.targetKey = targetKey;
        this.machineKey = machineKey;
    }

    @Override
    protected void init() {
        var options = UiTheme.available(minecraft.getResourceManager());
        String id = UiTheme.preferred();
        theme = options.stream().filter(option -> option.id().equals(id)).findFirst().orElse(options.getFirst());
        panelWidth = Math.min(width - 24, 500);
        left = (width - panelWidth) / 2;
        top = Math.max(0, (height - PANEL_HEIGHT) / 2);
        int buttonWidth = Math.min(100, (panelWidth - 42) / 3);
        run = addRenderableWidget(Button.builder(t("start"), b -> {
            if (state != null) send(state.running() ? Action.STOP : Action.START);
        }).bounds(left + 12, top + ACTIONS_Y, buttonWidth, 18).build());
        recover = addRenderableWidget(Button.builder(t("recover"), b -> send(Action.RECOVER))
                .bounds(left + 18 + buttonWidth, top + ACTIONS_Y, buttonWidth, 18).build());
        clear = addRenderableWidget(Button.builder(t("clear_machine"), b -> send(Action.CLEAR_MACHINE))
                .bounds(left + 18 + buttonWidth, top + ACTIONS_Y, buttonWidth, 18).build());
        addRenderableWidget(Button.builder(t("demo"), b -> AutoUiClient.openDemo())
                .bounds(left + panelWidth - buttonWidth - 12, top + ACTIONS_Y, buttonWidth, 18).build());
        addRenderableWidget(Button.builder(t("canvas"), b -> AutoUiClient.openLiveCanvas())
                .bounds(left + (panelWidth - buttonWidth) / 2 - 4, top + 6, buttonWidth, 18).build());
        disarm = addRenderableWidget(Button.builder(t("disarm_relay"), b -> send(Action.DISARM_RELAY))
                .bounds(left + panelWidth - 108, top + 6, 96, 18).build());
        lower = addRenderableWidget(Button.builder(Component.literal("-"), b -> send(Action.LOWER_THRESHOLD))
                .bounds(left + 12, top + 148, 18, 14).tooltip(Tooltip.create(t("lower_threshold"))).build());
        raise = addRenderableWidget(Button.builder(Component.literal("+"), b -> send(Action.RAISE_THRESHOLD))
                .bounds(left + panelWidth - 30, top + 148, 18, 14).tooltip(Tooltip.create(t("raise_threshold"))).build());
        previousLine = lineButton(Component.literal("<"), "line.previous", Action.PREV_LINE, 12, 20);
        lineCounter = addRenderableWidget(Button.builder(Component.empty(), b -> {})
                .bounds(left + 36, top + 27, 50, 18).build());
        lineCounter.active = false;
        nextLine = lineButton(Component.literal(">"), "line.next", Action.NEXT_LINE, 90, 20);
        createLine = lineButton(Component.literal("+"), "line.create", Action.CREATE_LINE, 114, 20);
        deleteLine = lineButton(t("line.delete"), "line.safe_delete", Action.DELETE_LINE, 138, 48);
        dag = AutoUiClient.hasDag() ? addRenderableWidget(Button.builder(Component.translatable("autoui.dag.entry"),
                b -> AutoUiClient.openDag(this, state == null ? null : state.selection()))
                .bounds(left + 192, top + 27, 54, 18).build()) : null;
        int end = left + panelWidth - 12;
        autoResume = addRenderableWidget(Button.builder(ControllerUi.resume(null), b -> ControllerUi.toggle(state))
                .bounds(end - 152, top + 49, 104, 18).build());
        locateController = addRenderableWidget(Button.builder(ControllerUi.text("locate"), b -> ControllerUi.locate(state))
                .bounds(end - 44, top + 49, 44, 18).build());
        mediaRows = List.of(mediaRow(MediaKind.ENERGY, MEDIA_Y), mediaRow(MediaKind.FLUID, MEDIA_Y + MEDIA_ROW));
        AutoUiClient.send(Action.SYNC);
        updateButtons();
    }

    private record MediaRow(MediaKind kind, int y, Button run, Button clear) {}

    private MediaRow mediaRow(MediaKind kind, int y) {
        int buttonWidth = Math.clamp((panelWidth - 142) / 3, 40, 66);
        int end = left + panelWidth - 12;
        var run = addRenderableWidget(Button.builder(MediaUi.text("start"), b -> {
            var link = mediaLink(kind);
            sendMedia(kind, link.running() ? MediaAction.STOP : MediaAction.START);
        }).bounds(end - 2 * buttonWidth - 4, top + y + 1, buttonWidth, 17).build());
        var clear = addRenderableWidget(Button.builder(MediaUi.text("unbind"), b -> sendMedia(kind, MediaAction.CLEAR))
                .bounds(end - buttonWidth, top + y + 1, buttonWidth, 17).build());
        return new MediaRow(kind, y, run, clear);
    }

    private MediaSnapshot.Link mediaLink(MediaKind kind) {
        return (state == null ? MediaSnapshot.EMPTY : state.media()).link(kind);
    }

    private void sendMedia(MediaKind kind, MediaAction action) {
        AutoUiClient.sendMedia(kind, action, state == null ? null : state.lineId());
    }

    private Button lineButton(Component label, String tooltip, Action action, int x, int width) {
        return addRenderableWidget(Button.builder(label, b -> send(action))
                .bounds(left + x, top + 27, width, 18).tooltip(Tooltip.create(t(tooltip))).build());
    }

    private void send(Action action) {
        AutoUiClient.send(action, state == null ? null : state.lineId());
    }

    @Override
    public void tick() {
        if (++ticks % 20 == 0) AutoUiClient.send(Action.SYNC);
        var reply = LiveLineNetwork.takeMediaReply();
        if (reply != null) {
            mediaNotice = reply.edit() == Edit.UPDATED ? null : reply;
            mediaNoticeUntil = ticks + 60;
        }
        updateButtons();
    }

    private void updateButtons() {
        state = LiveLineNetwork.snapshot();
        var selection = state == null ? null : state.selection();
        previousLine.active = nextLine.active = selection != null && selection.count() > 1;
        createLine.active = selection != null && selection.canCreate();
        deleteLine.active = selection != null && selection.canDelete();
        if (dag != null) dag.active = selection != null;
        autoResume.active = ControllerUi.canToggle(state);
        autoResume.setMessage(ControllerUi.resume(state));
        autoResume.setTooltip(ControllerUi.needsController(state) ? Tooltip.create(ControllerUi.required()) : null);
        locateController.active = state != null && state.controllerPos() != null;
        lineCounter.setMessage(lineCounter(selection));
        boolean disconnected = state != null && state.route() == Route.DISCONNECTED
                && state.source() != null && state.target() != null;
        run.active = selection != null && (selection.explicitGraph() ? state.running() || state.status() == Status.PAUSED
                : state.source() != null && state.target() != null && !disconnected);
        run.setMessage(t(state != null && state.running() ? "stop" : "start"));
        run.setTooltip(disconnected ? Tooltip.create(t("reconnect_to_start")) : null);
        recover.visible = state != null && state.pending() > 0;
        recover.active = recover.visible && !state.running();
        clear.visible = state != null && state.machine() != null && !recover.visible;
        clear.active = clear.visible && !state.running();
        clear.setMessage(t(state != null && state.machineGroup().members() > 1 ? "clear_machine_group" : enrichment(state) ? "clear_enrichment"
                : state != null && state.machineKind() != MachineKind.FURNACE ? "clear_device" : "clear_machine"));
        disarm.visible = state != null && state.relay() != null;
        disarm.active = disarm.visible;
        lower.visible = raise.visible = disarm.visible;
        lower.active = lower.visible && state.relay().threshold() > 1;
        raise.active = raise.visible && state.relay().threshold() < state.relay().maxThreshold();
        for (var row : mediaRows) {
            var link = mediaLink(row.kind());
            boolean active = selection != null && AutoUiClient.hasMedia();
            row.run().active = active && link.complete();
            row.run().setMessage(MediaUi.runLabel(link));
            row.run().setTooltip(Tooltip.create(MediaUi.status(link).copy().append("\n").append(AutoUiClient.mediaBindHint(row.kind()))));
            row.clear().active = active && link.configured();
            row.clear().setTooltip(Tooltip.create(MediaUi.text("unbind_hint")));
        }
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
        // The console paints its own opaque background before rendering the widgets.
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (!AutoUiClient.matchesKey(key, scanCode)) return super.keyPressed(key, scanCode, modifiers);
        onClose();
        return true;
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(g, font);
        p.rect(0, 0, width, height, c(BACKGROUND));
        p.frame(left, top, panelWidth, PANEL_HEIGHT, 8, c(LINE), c(PANEL));
        p.textLine(t("title"), left + 12, top + 12, Math.max(0, (panelWidth - 100) / 2 - 18), c(ACCENT), true);
        int lineNameX = dag == null ? 193 : 252;
        if (state != null && state.selection() != null && panelWidth > lineNameX + 13) {
            g.enableScissor(left + lineNameX, top + 27, left + panelWidth - 8, top + 45);
            try {
                p.text(Component.literal(state.selection().name()), left + lineNameX, top + 31, c(TEXT), true);
            } finally {
                g.disableScissor();
            }
        }
        int controllerWidth = autoResume.getX() - left - 18;
        p.textLine(ControllerUi.status(state), left + 12, top + 48, controllerWidth,
                c(state != null && state.controllerAvailable() ? ACCENT : MUTED), true);
        p.textLine(ControllerUi.position(state), left + 12, top + 59, controllerWidth, c(TEXT), false);
        Component cardTip = null;
        if (state != null && state.selection() != null && state.selection().explicitGraph()) {
            p.frame(left + 12, top + CARDS_Y, panelWidth - 24, 74, 4, c(LINE), c(SURFACE));
            drawResult(p, Component.translatable("autoui.dag.title"), top + CARDS_Y + 10, c(ACCENT), 18);
            String status = state.running() ? "running" : state.status() == Status.PAUSED ? "paused" : "unavailable";
            drawResult(p, Component.translatable("autoui.dag.status." + status), top + CARDS_Y + 30, c(TEXT), 18);
            drawResult(p, t("dag_inspect"), top + CARDS_Y + 52, c(MUTED), 18);
        } else cardTip = drawLegacyItems(g, p, mouseX, mouseY);
        if (state != null && state.pending() > 0) {
            drawResult(p, t("pending", state.pending()), top + 162, c(MUTED), 12);
        }
        if (state != null && state.relay() != null) {
            var relay = state.relay();
            drawResult(p, t("relay_reading", controlSourceName(relay.source()), relaySlots(relay),
                    compareSymbol(relay.compare()), relay.threshold(), relay.powered() ? 15 : 0), top + 151,
                    relay.powered() ? c(SIGNAL) : c(MUTED), 34);
        }
        Component mediaTooltip = null;
        for (var row : mediaRows) {
            var tip = drawMediaRow(p, row, mouseX, mouseY);
            if (tip != null) mediaTooltip = tip;
        }
        super.render(g, mouseX, mouseY, delta);
        if (mediaTooltip != null) g.renderTooltip(font, mediaTooltip, mouseX, mouseY);
        else if (cardTip != null) g.renderTooltip(font, font.split(cardTip, Math.min(195, width - 24)), mouseX, mouseY);
    }

    private Component drawLegacyItems(GuiGraphics g, UiPainter p, int mouseX, int mouseY) {
        int center = left + panelWidth / 2;
        boolean hasMachine = state != null && state.machine() != null;
        int gap = hasMachine ? 18 : 48;
        int cardWidth = hasMachine ? (panelWidth - 24 - 2 * gap) / 3 : (panelWidth - 24 - gap) / 2;
        int first = left + 12, last = left + panelWidth - cardWidth - 12;
        var sourceState = state == null ? Availability.UNKNOWN : state.devices().source();
        var targetState = state == null ? Availability.UNKNOWN : state.devices().target();
        var inputTitle = state != null && state.group().members() > 1 ? t("input_group", state.group().members()) : t("input");
        var outputTitle = state != null && state.targetGroup().members() > 1 ? t("output_group", state.targetGroup().members()) : t("output");
        drawCard(g, p, first, cardWidth, blockIcon(state == null ? null : state.sourceBlockId(), Items.CHEST),
                inputTitle, 1, coords(state == null ? null : state.source()), null, sourceState);
        drawCard(g, p, last, cardWidth, blockIcon(state == null ? null : state.targetBlockId(), Items.CHEST),
                outputTitle, 1, coords(state == null ? null : state.target()), null, targetState);
        int outputColor = state == null ? c(MUTED) : statusColor(state.status());
        if (hasMachine) {
            int mid = center - cardWidth / 2;
            var array = state.machineGroup();
            var pos = array.lastFault() == null ? state.machine() : array.lastFault();
            drawCard(g, p, mid, cardWidth, blockIcon(state.binding().blockId(), Items.FURNACE),
                    enrichment(state) ? t("enrichment_short") : machineName(state), array.members(),
                    t("machine_position", pos.getX(), pos.getY(), pos.getZ()), machineState(state),
                    array.lastFault() == null ? state.devices().machine() : array.fault());
            if (state.route() == Route.FURNACE) {
                drawWire(p, first + cardWidth + 2, mid - 2, statusColor(state.feed().status()));
                drawWire(p, mid + cardWidth + 2, last - 2, outputColor);
                drawResult(p, t("feed_status", describe(state.feed())), top + 127, statusColor(state.feed().status()), 12);
                drawResult(p, t("output_status", state.output().status() == Status.EMPTY ? t("no_product") : describe(state.output())),
                        top + 138, outputColor, 12);
            } else if (state.route() == Route.DIRECT) {
                drawResult(p, t("route.direct"), top + 127, c(ITEM), 12);
                drawResult(p, describe(state.output()), top + 138, outputColor, 12);
            } else {
                drawResult(p, describe(state.output()), top + 131, outputColor, 12);
            }
        } else {
            if (state != null && state.route() == Route.DIRECT && state.source() != null && state.target() != null) {
                drawWire(p, first + cardWidth + 3, last - 4, outputColor);
            }
            drawResult(p, state == null ? t("status.connecting") : describe(state.output()), top + 131, outputColor, 12);
        }
        if (mouseY >= top + CARDS_Y && mouseY < top + CARDS_Y + 54) {
            if (mouseX >= first && mouseX < first + cardWidth || mouseX >= last && mouseX < last + cardWidth) {
                return t("hint", sourceKey, targetKey);
            } else if (hasMachine && mouseX >= center - cardWidth / 2 && mouseX < center - cardWidth / 2 + cardWidth) {
                return t("machine_hint", machineKey, AutoUiClient.groupKey(GroupKind.MACHINE));
            }
        }
        return null;
    }

    private Component drawMediaRow(UiPainter p, MediaRow row, int mouseX, int mouseY) {
        var link = mediaLink(row.kind());
        int x = left + 12, y = top + row.y(), w = row.run().getX() - x - 4;
        int accent = c(MediaUi.color(row.kind()));
        p.frame(x, y, w, MEDIA_ROW - 1, 4, link.fault() ? c(ALERT) : c(LINE), c(SURFACE));
        p.rect(x + 2, y + 3, 2, 13, accent);
        var rate = MediaUi.rate(link);
        int rateX = x + w - p.width(rate, false) - 5;
        var title = MediaUi.title(row.kind());
        int baseline = y + 7, statusX = x + 16 + p.width(title, true);
        p.textLine(title, x + 8, baseline, rateX - x - 12, accent, true);
        p.text(rate, rateX, baseline, c(link.flowing() ? MediaUi.color(row.kind()) : MUTED), false);
        boolean editFailed = mediaNotice != null && mediaNotice.kind() == row.kind() && ticks < mediaNoticeUntil;
        var status = editFailed ? t("feedback." + mediaNotice.feedbackKey())
                : state == null ? t("status.connecting") : state.lineId() == null ? describe(state.output())
                : !link.configured() ? AutoUiClient.mediaBindHint(row.kind()) : MediaUi.status(link);
        p.textLine(status, statusX, baseline, rateX - statusX - 6, c(link.fault() || editFailed ? ALERT : TEXT), false);
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + MEDIA_ROW - 1 ? status : null;
    }

    static String compareSymbol(ControlCompare compare) {
        return compare == ControlCompare.AT_MOST ? "<=" : ">=";
    }

    static Component controlSourceName(ControlSource source) {
        return t("control_source." + (source == null ? ControlSource.NONE : source).name().toLowerCase(Locale.ROOT));
    }

    static boolean enrichment(LiveLineNetwork.Snapshot state) {
        return state != null && state.machineKind() == MachineKind.ENRICHMENT_CHAMBER;
    }

    private static Item blockIcon(ResourceLocation blockId, Item fallback) {
        return blockId == null ? fallback : BuiltInRegistries.BLOCK.getOptional(blockId)
                .map(Block::asItem).filter(item -> item != Items.AIR).orElse(fallback);
    }

    static Component machineName(LiveLineNetwork.Snapshot state) {
        if (state == null || state.binding().blockId() == null) return t("machine");
        var id = state.binding().blockId();
        return BuiltInRegistries.BLOCK.getOptional(id).map(Block::getName)
                .orElseGet(() -> Component.literal(id.toString()));
    }

    static Component machineState(LiveLineNetwork.Snapshot state) {
        String key = state.machineState().name().toLowerCase(Locale.ROOT);
        return t((state.machineKind() == MachineKind.FURNACE ? "machine_state." : "enrichment_state.") + key);
    }

    static Component lineCounter(LiveLineNetwork.LineSelection selection) {
        return selection == null ? Component.literal("#–/–")
                : Component.literal("#" + (selection.index() + 1) + "/" + selection.count());
    }

    static String relaySlots(LiveLineNetwork.RelayReading relay) {
        return relay.hasReading() ? relay.occupied() + "/" + relay.totalSlots() : "--";
    }

    static void drawCountedTitle(UiPainter p, Component title, int count, int x, int y, int width, int color) {
        if (count <= 1) {
            p.textLine(title, x, y, width, color, true);
            return;
        }
        var suffix = Component.literal(" (" + count + ")");
        int titleWidth = width - p.width(suffix, true);
        if (titleWidth >= 12) p.textLine(title, x, y, titleWidth, color, true);
        int suffixX = Math.clamp(titleWidth, 0, p.width(title, true));
        p.textLine(suffix, x + suffixX, y, width - suffixX, color, true);
    }

    private void drawCard(GuiGraphics g, UiPainter p, int x, int width, Item icon, Component title, int count,
                          Component location, Component extra, Availability availability) {
        int y = top + CARDS_Y;
        p.frame(x, y, width, 54, 5, availability.fault() ? c(ALERT) : c(LINE), c(SURFACE));
        g.enableScissor(x + 3, y + 2, x + width - 3, y + 52);
        try {
            g.renderItem(icon.getDefaultInstance(), x + 5, y + 6);
            drawCountedTitle(p, title, count, x + 23, y + 9, width - 27, c(TEXT));
            p.text(location, x + 6, y + 28, c(MUTED), false);
            if (availability.fault()) {
                p.text(t("device.short." + availability.name().toLowerCase(Locale.ROOT)), x + 6, y + 42, c(ALERT), false);
            } else if (extra != null) p.text(extra, x + 6, y + 42, c(ACCENT), false);
        } finally {
            g.disableScissor();
        }
    }

    private void drawWire(UiPainter p, int x, int end, int color) {
        int y = top + CARDS_Y + 24;
        p.path(List.of(new Point(x, y), new Point(end, y)), 1.4, color, false);
        p.path(List.of(new Point(end - 3, y - 3), new Point(end, y), new Point(end - 3, y + 3)), 1.4, color, false);
    }

    private void drawResult(UiPainter p, Component text, int y, int color, int margin) {
        int available = panelWidth - 2 * margin;
        int textX = left + margin + Math.max(0, (available - p.width(text, true)) / 2);
        p.textLine(text, textX, y, available, color, true);
    }

    private static Component coords(Endpoint endpoint) {
        return endpoint == null ? t("unbound") : t("position", endpoint.pos().getX(),
                endpoint.pos().getY(), endpoint.pos().getZ(), t("side." + endpoint.side().getName()));
    }

    private static Component describe(Result result) {
        return t("status." + result.status().name().toLowerCase(Locale.ROOT), result.moved());
    }

    private int statusColor(Status status) {
        return switch (status) {
            case MOVED -> c(ACCENT);
            case EMPTY, HELD -> c(ITEM);
            case BLOCKED, REJECTED, UNAVAILABLE, UNAUTHORIZED, CONTROLLER_REQUIRED -> c(ALERT);
            default -> c(MUTED);
        };
    }

    private int c(UiTheme.Color color) { return theme.get(color); }
    private static Component t(String key, Object... args) { return Component.translatable("autoui.live." + key, args); }
}
