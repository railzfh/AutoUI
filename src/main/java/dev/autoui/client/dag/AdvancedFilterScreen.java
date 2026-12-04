package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.logistics.DagFilterNetwork;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.ComponentMode;
import dev.autoui.logistics.dag.EdgeFilter.Mode;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

final class AdvancedFilterScreen extends Screen {
    private static final int ROWS = 3, PAGE_TIMEOUT = 60;
    private final DagScreen parent;
    private final UiTheme theme;
    private final Reply snapshot;
    private final EdgeView edge;
    private final List<String> selectors = new ArrayList<>();
    private final Button[] rows = new Button[ROWS], remove = new Button[ROWS];
    private List<String> heldTags = List.of();
    private Mode mode;
    private ComponentMode components;
    private boolean capture, choosingTag, conflicted;
    private ClientLevel level;
    private int left, top, panelWidth, offset, timeout;
    private EditBox manual;
    private Button modeButton, componentButton, previous, next, add, heldId, tags, sample, apply, cancel;
    private UUID waiting;
    private String notice;

    AdvancedFilterScreen(DagScreen parent, UiTheme theme, Reply snapshot, EdgeView edge) {
        super(t("advanced_filter.title", edge.id()));
        this.parent = parent;
        this.theme = theme;
        this.snapshot = snapshot;
        this.edge = edge;
        var selection = edge.filter().selection();
        selectors.addAll(selection.selectors());
        mode = selection.mode();
        components = selection.components();
        for (var rule : edge.allow()) {
            int hash = rule.indexOf('#');
            if (edge.type() == MediaType.FLUID && hash > 0) {
                components = ComponentMode.EXACT_COMPONENTS;
                capture = true;
                rule = rule.substring(0, hash);
            }
            if (!selectors.contains(rule)) selectors.add(rule);
        }
    }

    @Override
    protected void init() {
        if (level == null) level = minecraft.level;
        panelWidth = Math.min(width - 16, 344);
        left = (width - panelWidth) / 2;
        top = Math.max(0, (height - 205) / 2);
        int body = panelWidth - 24, mid = body / 2;
        String input = manual == null ? "" : manual.getValue();
        modeButton = button(12, 24, chemical() ? body : mid - 3, 19, Component.empty(), () -> {
            mode = mode == Mode.ALLOWLIST ? Mode.DENYLIST : Mode.ALLOWLIST;
            refresh();
        });
        componentButton = button(12 + mid + 3, 24, body - mid - 3, 19, Component.empty(), () -> {
            components = components == ComponentMode.IGNORE_COMPONENTS ? ComponentMode.EXACT_COMPONENTS : ComponentMode.IGNORE_COMPONENTS;
            capture = components == ComponentMode.EXACT_COMPONENTS && !edge.filter().selection().isExact();
            refresh();
        });
        previous = icon(body - 27, 48, 16, 16, "<", "previous", () -> page(-ROWS));
        next = icon(body - 6, 48, 16, 16, ">", "next", () -> page(ROWS));
        for (int i = 0; i < ROWS; i++) {
            int row = i;
            rows[i] = button(12, 66 + i * 18, body - 22, 16, Component.empty(), () -> pick(row));
            remove[i] = icon(body - 4, 66 + i * 18, 16, 16, "-", "remove", () -> remove(row));
        }
        manual = addRenderableWidget(new EditBox(font, left + 12, top + 124,
                body - (chemical() ? 22 : 146), 19, label("selector")));
        manual.setMaxLength(EdgeFilter.MAX_SELECTOR_LENGTH);
        manual.setHint(Component.literal("namespace:id / #namespace:tag"));
        manual.setValue(input);
        manual.setResponder(value -> refresh());
        add = icon(body - (chemical() ? 6 : 132), 124, 18, 19, "+", "add", this::addManual);
        heldId = button(body - 111, 124, 54, 19, label("held_id"), this::addHeld);
        tags = button(body - 54, 124, 66, 19, label("held_tags"), this::toggleTags);
        sample = button(12, 149, body, 19, Component.empty(), () -> {
            capture = !capture;
            notice = null;
            refresh();
        });
        if (chemical()) sample.setTooltip(Tooltip.create(label("held_chemical_tip")));
        apply = button(body - 45, 177, 57, 19, label("apply"), this::submit);
        cancel = button(body - 105, 177, 56, 19, label("cancel"), this::onClose);
        refresh();
    }

    private Button button(int x, int y, int width, int height, Component text, Runnable action) {
        return addRenderableWidget(new FilterButton(left + x, top + y, width, height, text, action));
    }

    private Button icon(int x, int y, int width, int height, String mark, String name, Runnable action) {
        var label = label(name);
        var button = addRenderableWidget(new FilterButton(left + x, top + y, width, height, Component.literal(mark),
                action, ignored -> label.copy()));
        button.setTooltip(Tooltip.create(label));
        return button;
    }

    private void refresh() {
        if (cancel == null) return;
        boolean editable = waiting == null && !conflicted;
        boolean editingRules = editable && !(chemical() && capture);
        modeButton.active = componentButton.active = editingRules;
        componentButton.visible = !chemical();
        modeButton.setMessage(label(mode == Mode.ALLOWLIST ? "allow" : "deny"));
        componentButton.setMessage(label(components == ComponentMode.EXACT_COMPONENTS ? "exact" : "ignore"));
        var visible = choosingTag ? heldTags : selectors;
        for (int i = 0; i < ROWS; i++) {
            int index = offset + i;
            rows[i].visible = index < visible.size();
            remove[i].visible = rows[i].visible && !choosingTag;
            remove[i].active = editingRules;
            if (!rows[i].visible) continue;
            var name = Component.literal(visible.get(index));
            rows[i].setMessage(name);
            rows[i].setTooltip(Tooltip.create(name));
            rows[i].active = choosingTag && editingRules && !selectors.contains(visible.get(index)) && selectors.size() < DagGraph.MAX_ALLOW;
        }
        previous.active = offset > 0;
        next.active = offset + ROWS < visible.size();
        manual.active = editingRules && !choosingTag;
        manual.setEditable(manual.active);
        manual.setVisible(!choosingTag);
        if (!manual.active && getFocused() == manual) setFocused(null);
        add.active = manual.active && selectors.size() < DagGraph.MAX_ALLOW && validSelector(manual.getValue());
        add.visible = !choosingTag;
        heldId.visible = !chemical() && !choosingTag;
        heldId.active = heldId.visible && editable && selectors.size() < DagGraph.MAX_ALLOW;
        tags.active = tags.visible = !chemical();
        tags.active &= editable;
        tags.setMessage(label(choosingTag ? "back" : "held_tags"));
        sample.visible = chemical() || !choosingTag && components == ComponentMode.EXACT_COMPONENTS;
        sample.active = editable && (chemical() || edge.filter().selection().isExact());
        sample.setMessage(label(chemical() ? capture ? "cancel_sample" : "held_chemical" : capture ? "use_sample" : "keep_sample"));
        apply.active = editable && !choosingTag && current();
        cancel.active = waiting == null;
    }

    private boolean chemical() { return edge.type() == MediaType.CHEMICAL; }

    private boolean current() {
        var live = LiveLineNetwork.snapshot();
        return minecraft != null && minecraft.level != null && minecraft.level == level && minecraft.player != null
                && AutoUiClient.canEditFilters() && (live == null || snapshot.lineId().equals(live.lineId()));
    }

    private void page(int delta) {
        offset = Math.clamp(offset + delta, 0, lastPage(choosingTag ? heldTags.size() : selectors.size()));
        refresh();
    }

    private static int lastPage(int size) { return Math.max(0, size - 1) / ROWS * ROWS; }

    private boolean validSelector(String text) {
        if (text.isBlank() || selectors.contains(text)) return false;
        try {
            new Selection(Mode.ALLOWLIST, ComponentMode.IGNORE_COMPONENTS, List.of(text));
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void addSelector(String text) {
        if (selectors.size() < DagGraph.MAX_ALLOW && validSelector(text)) {
            selectors.add(text);
            choosingTag = false;
            offset = lastPage(selectors.size());
            notice = null;
        }
        refresh();
    }

    private void addManual() {
        addSelector(manual.getValue());
        manual.setValue("");
    }

    private void remove(int row) {
        selectors.remove(offset + row);
        offset = Math.min(offset, lastPage(selectors.size()));
        refresh();
    }

    private void pick(int row) {
        if (choosingTag) addSelector(heldTags.get(offset + row));
    }

    private void addHeld() {
        readHeld(false);
        refresh();
    }

    private void toggleTags() {
        if (choosingTag) {
            choosingTag = false;
            offset = 0;
        } else readHeld(true);
        refresh();
    }

    private void readHeld(boolean tagsOnly) {
        if (!current()) return;
        try {
            var mainHand = minecraft.player.getMainHandItem();
            if (edge.type() == MediaType.ITEM && !mainHand.isEmpty()) {
                if (tagsOnly) showTags(mainHand.getTags().map(tag -> "#" + tag.location()).sorted().toList());
                else addSelector(BuiltInRegistries.ITEM.getKey(mainHand.getItem()).toString());
            } else if (edge.type() == MediaType.FLUID) {
                var fluid = MediaCapabilityAdapter.heldFluid(mainHand);
                if (fluid.isEmpty()) notice = "hold_fluid";
                else if (tagsOnly) showTags(fluid.getTags().map(tag -> "#" + tag.location()).sorted().toList());
                else addSelector(BuiltInRegistries.FLUID.getKey(fluid.getFluid()).toString());
            } else notice = "hold_item";
        } catch (RuntimeException invalidHeldCapability) {
            notice = "filter_invalid";
        }
    }

    private void showTags(List<String> tags) {
        heldTags = tags.stream().filter(tag -> tag.length() <= EdgeFilter.MAX_SELECTOR_LENGTH).toList();
        if (heldTags.isEmpty()) notice = "filter_no_tags";
        else {
            choosingTag = true;
            offset = 0;
            notice = null;
        }
    }

    private void submit() {
        if (!apply.active || !current()) return;
        if (edge.allow().stream().anyMatch(rule -> rule.indexOf('#') > 0)) {
            minecraft.setScreen(new ConfirmScreen(replace -> {
                minecraft.setScreen(this);
                if (replace && current()) applyDraft();
            }, label("replace_legacy"), label("legacy_warning"), label("replace_legacy"), label("cancel")));
        } else applyDraft();
    }

    private void applyDraft() {
        boolean heldChemical = chemical() && capture;
        var selection = heldChemical || selectors.isEmpty() ? Selection.EMPTY : new Selection(mode, components, selectors);
        boolean sent = parent.submitExternal(ticket -> {
            if (!ticket.expectedRevision().equals(snapshot.revision())) return null;
            waiting = ticket.id();
            return new DagFilterNetwork.Request(ticket.id(), ticket.line(), edge.id(), edge.type(),
                    ticket.expectedRevision(), selection, heldChemical || capture && selection.isExact());
        });
        timeout = PAGE_TIMEOUT;
        conflicted = !sent;
        notice = sent ? "applying" : "edit_conflict";
        refresh();
    }

    @Override public void tick() {
        if (minecraft.level != level) {
            minecraft.setScreen(null);
            return;
        }
        var result = waiting == null ? null : CanvasEditNetwork.take(waiting);
        if (waiting != null && result != null && waiting.equals(result.id())) {
            waiting = null;
            parent.finishExternalEdit(result);
            notice = result.view().diagnostic();
            if ("ok".equals(notice)) {
                onClose();
                return;
            }
            conflicted = "edit_conflict".equals(notice) || "filter_conflict".equals(notice) || "stale".equals(notice);
        } else if (waiting != null && --timeout == 0) {
            parent.finishExternalEdit(null);
            CanvasEditNetwork.clear();
            waiting = null;
            conflicted = true;
            notice = "timeout";
        }
        refresh();
    }

    @Override public boolean keyPressed(int key, int scancode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE && choosingTag && waiting == null) {
            toggleTags();
            return true;
        }
        if ((key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) && manual.isFocused() && add.active) {
            addManual();
            return true;
        }
        return super.keyPressed(key, scancode, modifiers);
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float dt) {
        var painter = new UiPainter(graphics, font);
        painter.rect(0, 0, width, height, theme.get(BACKGROUND));
        painter.frame(left, top, panelWidth, 205, 6, theme.get(LINE), theme.get(PANEL));
        painter.textLine(getTitle(), left + 12, top + 9, panelWidth - 24, theme.get(ACCENT), true);
        var list = choosingTag ? label("held_tags") : label("count", selectors.size(), DagGraph.MAX_ALLOW);
        painter.textLine(list, left + 12, top + 53, panelWidth - 70, theme.get(MUTED), false);
        if (notice != null) {
            var label = status(notice);
            painter.textLine(label, left + 12, top + 182, panelWidth - 142, theme.get(statusColor(notice)), false);
            if (mouseX >= left + 12 && mouseX < left + panelWidth - 132 && mouseY >= top + 177 && mouseY < top + 196
                    && painter.width(label, false) > panelWidth - 142) graphics.renderTooltip(font, label, mouseX, mouseY);
        }
        super.render(graphics, mouseX, mouseY, dt);
    }

    private static Component label(String name, Object... args) { return t("advanced_filter." + name, args); }

    @Override protected void renderBlurredBackground(float dt) {}
    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float dt) {}
    @Override public boolean isPauseScreen() { return false; }
    @Override public boolean shouldCloseOnEsc() { return waiting == null; }
    @Override public void onClose() { if (waiting == null) minecraft.setScreen(minecraft.level == level ? parent : null); }

    private final class FilterButton extends Button {
        FilterButton(int x, int y, int width, int height, Component text, Runnable action) {
            this(x, y, width, height, text, action, DEFAULT_NARRATION);
        }

        FilterButton(int x, int y, int width, int height, Component text, Runnable action, CreateNarration narration) {
            super(x, y, width, height, text, ignored -> action.run(), narration);
        }

        @Override public void renderWidget(GuiGraphics graphics, int x, int y, float tick) {
            var painter = new UiPainter(graphics, font);
            int border = theme.get(active && isHoveredOrFocused() ? ACCENT : LINE);
            int fill = theme.get(active && isHoveredOrFocused() ? HOVER : SURFACE);
            painter.frame(getX(), getY(), getWidth(), getHeight(), 3, border, fill);
            var message = getMessage();
            int inset = Math.max(4, (getWidth() - painter.width(message, false)) / 2);
            painter.textLine(message, getX() + inset, getY() + (getHeight() - font.lineHeight) / 2,
                    getWidth() - inset - 4, theme.get(active ? TEXT : MUTED), false);
        }
    }
}
