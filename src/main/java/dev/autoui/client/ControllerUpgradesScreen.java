package dev.autoui.client;

import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.ControllerUpgradeNetwork;
import dev.autoui.logistics.ControllerUpgradeNetwork.Range;
import dev.autoui.logistics.ControllerUpgradeNetwork.Request;
import dev.autoui.logistics.ControllerUpgradeNetwork.Summary;
import dev.autoui.logistics.ControllerUpgradeNetwork.Track;
import dev.autoui.logistics.ControllerUpgradeNetwork.View;
import dev.autoui.logistics.ControllerUpgrades.Action;
import dev.autoui.logistics.ControllerUpgrades.Result;
import dev.autoui.logistics.HostToken;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import java.util.EnumMap;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.logistics.ControllerUpgrades.Action.*;

final class ControllerUpgradesScreen extends ControllerScreen {
    private static final int PAD = 10, BUTTON_H = 18, POLL_TICKS = 20, TIMEOUT = 100;
    private final UiTheme theme;
    private final EnumMap<Action, Control> actions = new EnumMap<>(Action.class);
    private Layout layout;
    private ItemStack chip, t1, t2;
    private View view;
    private UUID pending;
    private boolean waitingForWrite;
    private int ticks, nextPoll, deadline, feedbackUntil;
    private Component feedback;

    ControllerUpgradesScreen(ControllerScreen parent, UiTheme theme) {
        super(text("title"), parent);
        this.theme = theme;
    }

    @Override protected void init() {
        layout = layout(width, height);
        chip = new ItemStack(FactoryUpgrades.CHIP.get());
        t1 = new ItemStack(FactoryUpgrades.T1.get());
        t2 = new ItemStack(FactoryUpgrades.T2.get());
        actions.clear();
        button(Component.translatable("autoui.dag.back"), layout.end() - 54, layout.top() + 4, 54, ItemStack.EMPTY, this::onClose);
        for (var row : Row.values()) {
            action(row.action, Component.empty(), layout.trackActionX(), layout.trackY(row.ordinal()) + 8,
                    layout.end() - layout.trackActionX(), chip);
        }
        action(INSTALL_T1, text("range_tier", 1), layout.installX(1), layout.rangeY() + 17, layout.rangeButtonWidth(), t1);
        action(INSTALL_T2, text("range_tier", 2), layout.installX(2), layout.rangeY() + 17, layout.rangeButtonWidth(), t2);
        action(REMOVE_CARD, text("return"), layout.returnX(), layout.rangeY() + 17, layout.rangeButtonWidth(), ItemStack.EMPTY);
        if (view == null && pending == null) poll();
        updateControls();
    }

    @Override public void tick() {
        // The panel only needs scalar state, never a fresh copy of the production graph.
        ticks++;
        if (isSessionScreen()) {
            var incoming = ControllerUpgradeNetwork.view(hostToken());
            if (incoming != null && incoming.requestId().equals(pending)) {
                view = incoming;
                pending = null;
                waitingForWrite = false;
                nextPoll = ticks + POLL_TICKS;
                if (view.result() != null) hint(resultText(view));
            } else if (pending != null && ticks >= deadline) {
                view = null;
                pending = null;
                waitingForWrite = false;
                nextPoll = ticks + POLL_TICKS;
                hint(text("status.timeout"));
            }
            if (pending == null && ticks >= nextPoll) poll();
        }
        updateControls();
    }

    private void poll() {
        if (isSessionScreen() && AutoUiClient.hasUpgrades()) send(Request.read(hostToken(), UUID.randomUUID()));
    }

    private void send(Request request) {
        pending = request.requestId();
        waitingForWrite = request.action() != null;
        deadline = ticks + TIMEOUT;
        ControllerUpgradeNetwork.send(request);
    }

    private void change(Action action) {
        if (isSessionScreen() && !waitingForWrite && AutoUiClient.hasUpgrades()
                && submit(view, ControllerUpgradeNetwork.view(hostToken()), hostToken(), UUID.randomUUID(), action, this::send)) {
            updateControls();
        }
    }

    static boolean submit(View displayed, View latest, HostToken token, UUID id, Action action, Consumer<Request> send) {
        if (!editable(displayed, latest, token) || !available(displayed.summary(), action)) return false;
        send.accept(new Request(token, id, displayed.summary().revision(), displayed.summary().quoteRevision(), action));
        return true;
    }

    private static boolean editable(View displayed, View latest, HostToken token) {
        return displayed != null && displayed == latest && displayed.role().canWrite() && displayed.token().equals(token);
    }

    private static boolean available(Summary summary, Action action) {
        return switch (action) {
            case UPGRADE_SPEED -> affordable(summary.speed(), summary.chips());
            case UPGRADE_THROUGHPUT -> affordable(summary.throughput(), summary.chips());
            case UPGRADE_ARRAY -> affordable(summary.array(), summary.chips());
            case INSTALL_T1 -> summary.range().tier() != 1 && summary.range().hasT1();
            case INSTALL_T2 -> summary.range().tier() != 2 && summary.range().hasT2();
            case REMOVE_CARD -> summary.range().tier() != 0;
        };
    }

    private static boolean affordable(Track track, int chips) { return track.hasNext() && track.shortfall(chips) == 0; }

    private void updateControls() {
        var summary = visibleSummary();
        boolean edit = summary != null && !waitingForWrite && editable(view, ControllerUpgradeNetwork.view(hostToken()), hostToken());
        actions.forEach((action, button) -> button.active = edit && available(summary, action));
        for (var row : Row.values()) {
            var control = actions.get(row.action);
            var track = summary == null ? null : row.track(summary);
            control.icon = track != null && track.hasNext() ? chip : ItemStack.EMPTY;
            control.setMessage(track == null ? Component.empty() : track.hasNext()
                    ? Component.literal(Integer.toString(track.cost())) : text("max"));
            control.setTooltip(track == null ? null : Tooltip.create(trackTip(row, track, summary.chips())));
        }
        var range = summary == null ? null : summary.range();
        actions.get(INSTALL_T1).setTooltip(range == null ? null : Tooltip.create(installTip(range, 1)));
        actions.get(INSTALL_T2).setTooltip(range == null ? null : Tooltip.create(installTip(range, 2)));
        actions.get(REMOVE_CARD).setTooltip(range == null || range.tier() == 0 ? null : Tooltip.create(
                text("return_card").copy().append("\n").append(text("radius_axis", range.base()))));
    }

    private static Component trackTip(Row row, Track track, int chips) {
        var tooltip = row.label().copy().append("\n").append(current(row, track));
        if (track.hasNext()) {
            tooltip.append("\n").append(next(row, track)).append("\n").append(text("cost", track.cost()));
            int shortfall = track.shortfall(chips);
            if (shortfall > 0) tooltip.append("\n").append(text("shortfall", shortfall));
        } else tooltip.append("\n").append(text("max"));
        return tooltip;
    }

    private static Component installTip(Range range, int tier) {
        var tip = text("install", tier).copy().append("\n").append(text("radius_axis", range.radius(tier)));
        if (range.tier() == tier) tip.append("\n").append(text("installed"));
        else if (!range.hasCard(tier)) tip.append("\n").append(text("status.missing_card"));
        return tip;
    }

    private Summary visibleSummary() {
        return isSessionScreen() && view != null ? view.summary() : null;
    }

    private void hint(Component message) {
        feedback = message;
        feedbackUntil = ticks + TIMEOUT;
    }

    private static Component resultText(View view) {
        if (view.result() == Result.STALE && view.summary() == null) return text("status.session_expired");
        return text("status." + view.result().name().toLowerCase(Locale.ROOT));
    }

    private Component status() {
        if (!isSessionScreen()) return text("status.session_expired");
        if (waitingForWrite) return text("status.pending");
        if (feedback != null && ticks < feedbackUntil) return feedback;
        if (view == null) return text("status.loading");
        if (view.summary() == null) return resultText(view);
        return view.role().canWrite() ? Component.empty() : text("status.read_only");
    }

    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float delta) {}

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(graphics, font);
        int x = layout.start(), top = layout.top(), end = layout.end();
        p.rect(0, 0, width, height, color(BACKGROUND));
        p.frame(layout.left(), top, layout.right() - layout.left(), layout.height(), 8, color(LINE), color(PANEL));
        p.textLine(getTitle(), x, top + 9, end - x - 60, color(ACCENT), true);
        var summary = visibleSummary();
        if (summary != null) {
            int powerX = x + Math.max(94, (end - x) / 3);
            graphics.renderItem(chip, x, top + 26);
            p.textLine(text("chips", summary.chips()), x + 20, top + 30, powerX - x - 24, color(TEXT), true);
            var power = summary.power();
            p.textLine(power.enabled() ? text("power", power.storedFe(), power.capacityFe()) : text("power_off"),
                    powerX, top + 30, end - powerX, color(power.enabled() && power.storedFe() == 0 ? ALERT : MUTED), false);
        }
        for (var row : Row.values()) drawTrack(p, row, summary);
        drawRange(graphics, p, summary);
        p.textLine(status(), x, top + 184, end - x, color(waitingForWrite ? ACCENT : TEXT), false);
        super.render(graphics, mouseX, mouseY, delta);
    }

    private void drawTrack(UiPainter p, Row row, Summary summary) {
        int x = layout.start(), y = layout.trackY(row.ordinal()), nextX = layout.nextX();
        p.rect(x, y - 3, layout.end() - x, 1, color(LINE));
        p.textLine(row.label(), x, y + 1, nextX - x - 4, color(TEXT), true);
        if (summary == null) return;
        var track = row.track(summary);
        int shortfall = track.shortfall(summary.chips());
        if (shortfall > 0) {
            p.textLine(text("shortfall", shortfall), nextX, y + 1, layout.trackTextEnd() - nextX, color(ALERT), false);
        }
        p.textLine(current(row, track), x, y + 14, nextX - x - 4, color(TEXT), false);
        if (track.hasNext()) {
            p.textLine(next(row, track), nextX, y + 14, layout.trackTextEnd() - nextX, color(MUTED), false);
        }
    }

    private void drawRange(GuiGraphics graphics, UiPainter p, Summary summary) {
        int x = layout.start(), y = layout.rangeY();
        p.rect(x, y - 3, layout.end() - x, 1, color(LINE));
        p.textLine(text("range_slot"), x, y + 1, layout.end() - x, color(TEXT), true);
        p.frame(x, y + 16, 20, 20, 3, color(LINE), color(SURFACE));
        if (summary == null) return;
        var range = summary.range();
        int room = layout.installX(1) - x - 29;
        if (range.tier() != 0) graphics.renderItem(range.tier() == 1 ? t1 : t2, x + 2, y + 18);
        p.textLine(range.tier() == 0 ? text("range_empty") : text("range_tier", range.tier()),
                x + 24, y + 16, room, color(TEXT), false);
        p.textLine(text("radius", range.radius(range.tier())), x + 24, y + 27, room, color(MUTED), false);
    }

    private static Component current(Row row, Track track) {
        return text("current", track.level(), text(row.unit, track.effective()));
    }

    private static Component next(Row row, Track track) {
        return text("next", track.level() + 1, text(row.unit, track.next()));
    }

    private enum Row {
        SPEED(UPGRADE_SPEED, "ticks"), THROUGHPUT(UPGRADE_THROUGHPUT, "multiplier"), ARRAY(UPGRADE_ARRAY, "members");

        final Action action;
        final String unit;
        Row(Action action, String unit) { this.action = action; this.unit = unit; }

        Component label() { return text(name().toLowerCase(Locale.ROOT)); }
        Track track(Summary summary) {
            return switch (this) {
                case SPEED -> summary.speed();
                case THROUGHPUT -> summary.throughput();
                case ARRAY -> summary.array();
            };
        }
    }

    static Layout layout(int width, int height) {
        int panel = Math.min(width - 16, 460);
        int left = (width - panel) / 2;
        return new Layout(left, left + panel, Math.max(0, (height - 204) / 2));
    }

    record Layout(int left, int right, int top) {
        int height() { return 204; }
        int start() { return left + PAD; }
        int end() { return right - PAD; }
        int trackY(int row) { return top + 48 + 30 * row; }
        int trackActionX() { return end() - 68; }
        int trackTextEnd() { return trackActionX() - 5; }
        int nextX() { return start() + (trackTextEnd() - start()) / 2; }
        int rangeY() { return top + 142; }
        int rangeButtonWidth() { return Math.min(58, (end() - start() - 90) / 3); }
        int returnX() { return end() - rangeButtonWidth(); }
        int installX(int tier) { return returnX() - (3 - tier) * (rangeButtonWidth() + 4); }
    }

    private void action(Action action, Component label, int x, int y, int width, ItemStack icon) {
        actions.put(action, button(label, x, y, width, icon, () -> change(action)));
    }

    private Control button(Component label, int x, int y, int width, ItemStack icon, Runnable action) {
        return addRenderableWidget(new Control(label, x, y, width, icon, action));
    }

    private final class Control extends Button {
        private ItemStack icon;

        Control(Component label, int x, int y, int width, ItemStack icon, Runnable action) {
            super(x, y, width, BUTTON_H, label, ignored -> action.run(), Supplier::get);
            this.icon = icon;
        }

        @Override protected void renderWidget(GuiGraphics graphics, int x, int y, float delta) {
            boolean hover = active && isHoveredOrFocused();
            var p = new UiPainter(graphics, font);
            p.frame(getX(), getY(), getWidth(), getHeight(), 4, color(hover ? ACCENT : LINE),
                    color(hover ? HOVER : active ? SURFACE : PANEL));
            int inset = icon.isEmpty() ? 0 : 18;
            int left = Math.max(3, (getWidth() - p.width(getMessage(), true) - inset) / 2);
            if (!icon.isEmpty()) graphics.renderItem(icon, getX() + left, getY() + 1);
            p.textLine(getMessage(), getX() + left + inset, getY() + 5, getWidth() - left - inset - 3,
                    color(active ? TEXT : MUTED), true);
        }
    }

    private int color(UiTheme.Color color) { return theme.get(color); }
    static Component text(String key, Object... args) { return Component.translatable("autoui.controller.upgrades." + key, args); }
}
