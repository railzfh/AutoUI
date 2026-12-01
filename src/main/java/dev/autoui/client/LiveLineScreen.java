package dev.autoui.client;

import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Items;

import java.util.List;
import java.util.Locale;

import static dev.autoui.client.UiTheme.Color.*;

final class LiveLineScreen extends Screen {
    private final Component sourceKey;
    private final Component targetKey;
    private UiTheme theme;
    private Button run;
    private Button recover;
    private int left, top, panelWidth, ticks;

    LiveLineScreen(Component sourceKey, Component targetKey) {
        super(t("title"));
        this.sourceKey = sourceKey;
        this.targetKey = targetKey;
    }

    @Override
    protected void init() {
        var options = UiTheme.available(minecraft.getResourceManager());
        String id = UiTheme.preferred();
        theme = options.stream().filter(option -> option.id().equals(id)).findFirst().orElse(options.getFirst());
        panelWidth = Math.min(width - 24, 500);
        left = (width - panelWidth) / 2;
        top = Math.max(6, (height - 182) / 2);
        int buttonWidth = Math.min(100, (panelWidth - 42) / 3);
        run = addRenderableWidget(Button.builder(t("start"), b -> {
            var state = LiveLineNetwork.snapshot();
            if (state != null) AutoUiClient.send(state.running() ? Action.STOP : Action.START);
        }).bounds(left + 12, top + 142, buttonWidth, 20).build());
        recover = addRenderableWidget(Button.builder(t("recover"), b -> AutoUiClient.send(Action.RECOVER))
                .bounds(left + 18 + buttonWidth, top + 142, buttonWidth, 20).build());
        addRenderableWidget(Button.builder(t("demo"), b -> AutoUiClient.openDemo())
                .bounds(left + panelWidth - buttonWidth - 12, top + 142, buttonWidth, 20).build());
        AutoUiClient.send(Action.SYNC);
        updateButtons();
    }

    @Override
    public void tick() {
        if (++ticks % 20 == 0) AutoUiClient.send(Action.SYNC);
        updateButtons();
    }

    private void updateButtons() {
        var state = LiveLineNetwork.snapshot();
        run.active = state != null && state.status() != Status.UNAUTHORIZED
                && state.source() != null && state.target() != null;
        run.setMessage(t(state != null && state.running() ? "stop" : "start"));
        recover.visible = state != null && state.pending() > 0;
        recover.active = recover.visible && !state.running();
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
        var state = LiveLineNetwork.snapshot();
        int center = left + panelWidth / 2;
        int color = state == null ? c(MUTED) : switch (state.status()) {
            case MOVED -> c(ACCENT);
            case EMPTY -> c(ITEM);
            case BLOCKED, UNAVAILABLE, UNAUTHORIZED -> c(ALERT);
            default -> c(MUTED);
        };
        int cardWidth = (panelWidth - 72) / 2;
        p.rect(0, 0, width, height, c(BACKGROUND));
        p.frame(left, top, panelWidth, 179, 8, c(LINE), c(PANEL));
        p.text(t("title"), left + 12, top + 12, c(ACCENT), true);
        p.text(t("hint", sourceKey, targetKey), left + 12, top + 28, c(MUTED), false);
        drawEndpoint(g, p, left + 12, cardWidth, t("input"), state == null ? null : state.source());
        drawEndpoint(g, p, left + panelWidth - cardWidth - 12, cardWidth, t("output"),
                state == null ? null : state.target());
        int wireY = top + 74;
        p.path(List.of(new Point(center - 23, wireY), new Point(center + 20, wireY)), 1.5, color, false);
        p.path(List.of(new Point(center + 16, wireY - 4), new Point(center + 21, wireY),
                new Point(center + 16, wireY + 4)), 1.5, color, false);
        g.flush();
        var status = state == null ? t("status.connecting") : t("status." + state.status().name().toLowerCase(Locale.ROOT),
                state.moved());
        p.text(status, center - p.width(status, true) / 2, top + 112, color, true);
        if (state != null && state.pending() > 0) {
            var buffered = t("pending", state.pending());
            p.text(buffered, center - p.width(buffered, false) / 2, top + 126, c(MUTED), false);
        }
        super.render(g, mouseX, mouseY, delta);
    }

    private void drawEndpoint(GuiGraphics g, UiPainter p, int x, int cardWidth, Component title, Endpoint endpoint) {
        int y = top + 49;
        p.frame(x, y, cardWidth, 50, 5, c(LINE), c(SURFACE));
        g.renderItem(Items.CHEST.getDefaultInstance(), x + 8, y + 9);
        p.text(title, x + 29, y + 10, c(TEXT), true);
        var coords = endpoint == null ? t("unbound") : t("position", endpoint.pos().getX(),
                endpoint.pos().getY(), endpoint.pos().getZ(), t("side." + endpoint.side().getName()));
        p.text(coords, x + 9, y + 31, c(MUTED), false);
    }

    private int c(UiTheme.Color color) { return theme.get(color); }
    private static Component t(String key, Object... args) { return Component.translatable("autoui.live." + key, args); }
}
