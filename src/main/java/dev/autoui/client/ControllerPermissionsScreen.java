package dev.autoui.client;

import dev.autoui.logistics.ControllerAclNetwork;
import dev.autoui.logistics.ControllerAclNetwork.Entry;
import dev.autoui.logistics.ControllerAclNetwork.View;
import dev.autoui.logistics.ControllerRole;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.logistics.ControllerRole.*;

final class ControllerPermissionsScreen extends ControllerScreen {
    private static final int TOP = 8, LIST_Y = TOP + 58, ROW_H = 19, BUTTON_H = 18, PAD = 10;
    private static final int TIMEOUT = 100;
    private static final Pattern PLAYER = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private final UiTheme theme;
    private final ArrayList<PanelButton> rows = new ArrayList<>();
    private final EnumMap<ControllerRole, PanelButton> grantButtons = new EnumMap<>(ControllerRole.class);
    private final EnumMap<ControllerRole, PanelButton> teamButtons = new EnumMap<>(ControllerRole.class);
    private Layout layout;
    private EditBox input;
    private PanelButton previous, next, apply, remove, refresh;
    private View view, seen;
    private UUID selected;
    private ControllerRole draft = VIEWER;
    private boolean opened, timedOut;
    private int page, waiting;

    ControllerPermissionsScreen(ControllerScreen parent, UiTheme theme) {
        super(text("title"), parent);
        this.theme = theme;
    }

    @Override protected void init() {
        layout = layout(width, height);
        int x = layout.left() + PAD, end = layout.right() - PAD, room = end - x;
        previous = button(Component.literal("<"), end - 86, TOP + 34, 18, () -> turn(-1));
        next = button(Component.literal(">"), end - 18, TOP + 34, 18, () -> turn(1));
        previous.setTooltip(Tooltip.create(Component.translatable("autoui.dag.page.previous")));
        next.setTooltip(Tooltip.create(Component.translatable("autoui.dag.page.next")));
        rows.clear();
        for (int i = 0; i < layout.rows(); i++) {
            int row = i;
            rows.add(button(Component.empty(), x, layout.rowY(i), room, () -> select(row)));
        }

        var typed = input == null ? "" : input.getValue();
        input = addRenderableWidget(new EditBox(font, x, layout.formY(), room, BUTTON_H, text("subject")));
        input.setMaxLength(48);
        input.setHint(text("subject"));
        input.setValue(typed);
        int collaborator = Math.max(88, (room - 12) / 4);
        int viewer = (room - collaborator - 12) / 3;
        int actionX = x + viewer + collaborator + 8;
        grantButtons.put(VIEWER, button(roleLabel(VIEWER), x, layout.formY() + 22, viewer, () -> pickRole(VIEWER)));
        grantButtons.put(COLLABORATOR, button(roleLabel(COLLABORATOR), x + viewer + 4, layout.formY() + 22, collaborator,
                () -> pickRole(COLLABORATOR)));
        apply = button(text("apply"), actionX, layout.formY() + 22, viewer, () -> change(false));
        remove = button(text("remove"), actionX + viewer + 4, layout.formY() + 22, end - actionX - viewer - 4, () -> change(true));
        teamButtons.put(DENIED, button(text("team_off"), end - 184, layout.teamY(), 36, () -> setTeam(DENIED)));
        teamButtons.put(VIEWER, button(roleLabel(VIEWER), end - 144, layout.teamY(), 52, () -> setTeam(VIEWER)));
        teamButtons.put(COLLABORATOR, button(roleLabel(COLLABORATOR), end - 88, layout.teamY(), 88, () -> setTeam(COLLABORATOR)));
        refresh = button(text("refresh"), end - 110, layout.footerY(), 56, this::refresh);
        button(Component.translatable("autoui.dag.back"), end - 50, layout.footerY(), 50, this::onClose);
        input.setResponder(value -> {
            if (selected != null && !selected.toString().equals(subject(value))) selected = null;
            updateControls();
        });
        if (!opened) {
            opened = true;
            refresh();
        }
        updateControls();
    }

    @Override public void tick() {
        super.tick();
        if (currentRole().canManage()) {
            var incoming = ControllerAclNetwork.view(hostToken());
            if (incoming != null && incoming != seen) {
                view = seen = incoming;
                waiting = 0;
                timedOut = false;
                if (selected != null && selectedEntry() == null) {
                    selected = null;
                    input.setValue("");
                }
            } else if (waiting > 0 && --waiting == 0) {
                timedOut = true;
            }
        }
        updateControls();
    }

    private void refresh() {
        if (!currentRole().canManage() || waiting != 0) return;
        beginRequest();
        ControllerAclNetwork.request(hostToken());
    }

    private void beginRequest() {
        seen = ControllerAclNetwork.view(hostToken());
        timedOut = false;
        waiting = TIMEOUT;
        updateControls();
    }

    private boolean editable() {
        return currentRole().canManage() && waiting == 0 && !timedOut && view != null && view.revision() != null
                && !"denied".equals(view.status()) && view == ControllerAclNetwork.view(hostToken());
    }

    private void change(boolean removing) {
        if (!editable()) return;
        var entry = selectedEntry();
        String subject = subject(input.getValue());
        if (subject == null || !removing && entry != null && entry.role() == draft) return;
        beginRequest();
        ControllerAclNetwork.change(hostToken(), view.revision(), subject, removing ? DENIED : draft);
    }

    private void setTeam(ControllerRole role) {
        if (!editable() || !canSetTeam(role, view.teamRole(), view.teamAvailable())) return;
        beginRequest();
        ControllerAclNetwork.team(hostToken(), view.revision(), role);
    }

    private void pickRole(ControllerRole role) {
        if (!editable()) return;
        draft = role;
        updateControls();
    }

    private void select(int row) {
        var entry = entryAt(row);
        if (!editable() || entry == null) return;
        selected = entry.id();
        draft = entry.role();
        input.setValue(entry.id().toString());
        updateControls();
    }

    private Entry selectedEntry() {
        if (selected == null || view == null) return null;
        for (var entry : view.entries()) if (selected.equals(entry.id())) return entry;
        return null;
    }

    private Entry entryAt(int row) {
        int index = page * layout.rows() + row;
        return view == null || index >= view.entries().size() ? null : view.entries().get(index);
    }

    private int pageCount() {
        return view == null ? 1 : Math.max(1, (view.entries().size() + layout.rows() - 1) / layout.rows());
    }

    private void turn(int by) {
        page = Math.clamp(page + by, 0, pageCount() - 1);
        updateControls();
    }

    private void updateControls() {
        boolean managing = currentRole().canManage(), edit = editable();
        refresh.active = managing && waiting == 0;
        page = Math.min(page, pageCount() - 1);
        previous.active = managing && page > 0;
        next.active = managing && page + 1 < pageCount();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var entry = managing ? entryAt(i) : null;
            row.visible = entry != null;
            row.active = edit && row.visible;
            if (entry != null) {
                var name = Component.literal(entry.name() == null || entry.name().isBlank() ? entry.id().toString() : entry.name());
                row.selected = entry.id().equals(selected);
                row.setMessage(name);
                row.trailing = roleLabel(entry.role());
                row.setTooltip(Tooltip.create(text("grant", name, row.trailing).copy().append("\n").append(entry.id().toString())));
            }
        }
        input.active = edit;
        input.setEditable(edit);
        var entry = selectedEntry();
        remove.active = edit && subject(input.getValue()) != null;
        apply.active = remove.active && (entry == null || entry.role() != draft);
        grantButtons.forEach((role, button) -> {
            button.selected = role == draft && managing;
            button.active = edit;
        });
        teamButtons.forEach((role, button) -> {
            button.selected = view != null && managing && role == view.teamRole();
            button.active = edit && canSetTeam(role, view.teamRole(), view.teamAvailable());
        });
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (currentRole().canManage() && pageCount() > 1 && y >= LIST_Y && y < layout.formY()
                && x >= layout.left() && x < layout.right() && vertical != 0) {
            turn(vertical > 0 ? -1 : 1);
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float delta) {}

    @Override public void render(GuiGraphics graphics, int x, int y, float delta) {
        var p = new UiPainter(graphics, font);
        int start = layout.left() + PAD, end = layout.right() - PAD;
        p.rect(0, 0, width, height, theme.get(BACKGROUND));
        p.frame(layout.left(), TOP, layout.right() - layout.left(), layout.footerY() + BUTTON_H + PAD - TOP,
                8, theme.get(LINE), theme.get(PANEL));
        p.text(getTitle(), start, TOP + 8, theme.get(TEXT), true);
        var host = hostView();
        if (host != null) {
            p.textLine(text("host", ControllerUi.name(host), ControllerUi.coordinates(host)), start, TOP + 21, end - start,
                    theme.get(MUTED), false);
        }
        boolean managing = currentRole().canManage();
        p.text(text("players"), start, TOP + 39, theme.get(TEXT), true);
        if (managing) {
            var counter = Component.literal((page + 1) + "/" + pageCount());
            p.text(counter, end - 43 - p.width(counter, false) / 2, TOP + 39, theme.get(MUTED), false);
            if (view != null && view.entries().isEmpty()) p.text(text("empty"), start, LIST_Y + 4, theme.get(MUTED), false);
        }
        boolean teamMissing = managing && view != null && !view.teamAvailable();
        p.textLine(text(teamMissing ? "team_missing" : "team"), start, layout.teamY() + 5, end - 190 - start,
                theme.get(teamMissing ? MUTED : TEXT), true);
        var status = !managing ? "denied" : waiting != 0 ? "loading" : timedOut ? "timeout"
                : editable() && !input.getValue().isBlank() && subject(input.getValue()) == null ? "identifier"
                : view == null ? "loading" : view.status();
        Component feedback = text("status." + status);
        p.textLine(feedback, start, layout.footerY() - 9, end - start,
                theme.get("applied".equals(status) ? ACCENT : MUTED), false);
        super.render(graphics, x, y, delta);
        if (teamMissing && y >= layout.teamY() && y < layout.teamY() + BUTTON_H && x >= start && x < end - 184) {
            graphics.renderTooltip(font, text("status.team_unavailable"), x, y);
        }
    }

    static String subject(String draft) {
        var value = draft.strip();
        if (PLAYER.matcher(value).matches()) return value;
        return UUID_TEXT.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    static boolean canSetTeam(ControllerRole proposed, ControllerRole current, boolean available) {
        return proposed != current && proposed != OWNER && (available || proposed == DENIED);
    }

    static Component roleLabel(ControllerRole role) { return text("role." + role.name().toLowerCase(Locale.ROOT)); }
    static Component text(String key, Object... values) { return Component.translatable("autoui.controller.acl." + key, values); }

    static Layout layout(int width, int height) {
        int panelWidth = Math.min(width - 16, 460);
        int left = (width - panelWidth) / 2;
        int rows = Math.clamp((height - LIST_Y - 114) / ROW_H, 1, 8);
        return new Layout(left, left + panelWidth, rows);
    }

    record Layout(int left, int right, int rows) {
        int rowY(int row) { return LIST_Y + row * ROW_H; }
        int formY() { return rowY(rows) + 4; }
        int teamY() { return formY() + 47; }
        int footerY() { return formY() + 82; }
    }

    private PanelButton button(Component label, int x, int y, int width, Runnable action) {
        return addRenderableWidget(new PanelButton(label, x, y, width, action));
    }

    private final class PanelButton extends Button {
        private boolean selected;
        private Component trailing;

        PanelButton(Component label, int x, int y, int width, Runnable action) {
            super(x, y, width, BUTTON_H, label, ignored -> action.run(), Supplier::get);
        }

        @Override protected void renderWidget(GuiGraphics graphics, int x, int y, float delta) {
            boolean hover = active && isHoveredOrFocused();
            var p = new UiPainter(graphics, font);
            p.frame(getX(), getY(), getWidth(), getHeight(), 4, theme.get(selected || hover ? ACCENT : LINE),
                    theme.get(hover ? HOVER : active || selected ? SURFACE : PANEL));
            int ink = theme.get(active || selected ? TEXT : MUTED), yText = getY() + 5;
            int inset = trailing == null ? Math.max(4, (getWidth() - p.width(getMessage(), true)) / 2) : 6;
            p.textLine(getMessage(), getX() + inset, yText, getWidth() - inset - (trailing == null ? 4 : 85), ink, true);
            if (trailing != null) p.textLine(trailing, getX() + getWidth() - 80, yText, 74, ink, false);
        }
    }
}
