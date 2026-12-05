package dev.autoui.client.dag;

import dev.autoui.client.AutoUiClient;
import dev.autoui.client.ControllerScreen;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.logistics.DagFilterNetwork;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.Mode;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.InventoryFilterSample;
import dev.autoui.logistics.media.InventoryFilterSample.Sample;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.dag.DagText.*;

/** The optional JEI plugin can see this screen and its ghost target, not its widgets or inventory. */
public final class AdvancedFilterScreen extends ControllerScreen {
    private static final int PAGE_TIMEOUT = 60;
    private enum SampleAction { MATERIAL, TAG, NAMESPACE }

    private final DagScreen parent;
    private final UiTheme theme;
    private final Reply snapshot;
    private final EdgeView edge;
    private final FilterDraft draft;
    private FilterLayout layout;
    private ClientLevel level;
    private boolean drawerOpen, conflicted;
    private int offset, timeout, pickSlot, dragSlot = -1;
    private SampleAction tankAction;
    private ItemStack dragStack = ItemStack.EMPTY;
    private List<Sample> tanks = List.of();
    private List<String> tags = List.of();
    private List<FilterMaterial.Preview> tiles = List.of();
    private FilterMaterial.Preview exactPreview;
    private EditBox manual;
    private Button drawer, mode, components, add, tag, namespace, previous, next, apply, cancel;
    private UUID waiting;
    private String notice;

    AdvancedFilterScreen(DagScreen parent, UiTheme theme, Reply snapshot, EdgeView edge) {
        super(t("advanced_filter.title", edge.id()), parent);
        this.parent = parent;
        this.theme = theme;
        this.snapshot = snapshot;
        this.edge = edge;
        this.draft = new FilterDraft(edge.type(), edge.filter(), edge.allow());
    }

    @Override
    protected void init() {
        if (level == null) level = minecraft.level;
        var mods = ModList.get();
        layout = FilterLayout.calculate(width, height, drawerOpen, mods != null && mods.isLoaded("jei"));
        int right = layout.panel().width() - FilterLayout.PAD;
        int body = right - FilterLayout.PAD, mid = body / 2;
        String input = manual == null ? "" : manual.getValue();
        drawer = icon(right - 18, 4, 18, 16, drawerOpen ? "^" : "v", "drawer_tip", this::toggleDrawer);
        boolean chemical = edge.type() == MediaType.CHEMICAL;
        mode = button(FilterLayout.PAD, 21, chemical ? body : mid - 2, 17, Component.empty(), () -> {
            if (!editable()) return;
            draft.flipMode();
            changed();
        });
        components = button(FilterLayout.PAD + mid + 2, 21, body - mid - 2, 17, Component.empty(), () -> {
            if (!editable()) return;
            draft.flipComponents();
            changed();
        });
        components.visible = !chemical;
        components.setTooltip(Tooltip.create(label("components_tip")));

        var inputBounds = layout.selectorInput();
        manual = addRenderableWidget(new EditBox(font, inputBounds.left(), inputBounds.top(),
                inputBounds.width(), inputBounds.height(), label("selector")));
        manual.setMaxLength(EdgeFilter.MAX_SELECTOR_LENGTH);
        manual.setHint(Component.literal("id / #tag / @mod / !@mod"));
        manual.setTooltip(Tooltip.create(label("selector_syntax")));
        manual.setValue(input);
        manual.setResponder(value -> refreshControls());
        add = selectorIcon(0, "+", "add", this::addManual);
        tag = selectorIcon(1, "#", "held_tags", this::toggleTags);
        namespace = selectorIcon(2, "@", "held_namespace", () -> takeHeld(SampleAction.NAMESPACE));

        previous = icon(right - 40, 61, 18, 14, "<", "previous", () -> page(-1));
        next = icon(right - 18, 61, 18, 14, ">", "next", () -> page(1));
        apply = button(right - 48, 118, 48, 17, label("apply"), this::submit);
        cancel = button(right - 100, 118, 48, 17, label("cancel"), this::onClose);
        refreshTiles();
        refreshControls();
    }

    private Button button(int x, int y, int w, int h, Component text, Runnable action) {
        return addRenderableWidget(new FilterButton(x, y, w, h, text, action));
    }

    private Button icon(int x, int y, int w, int h, String glyph, String key, Runnable action) {
        var tooltip = label(key);
        var icon = addRenderableWidget(new FilterButton(x, y, w, h, Component.literal(glyph), action, ignored -> tooltip.copy()));
        icon.setTooltip(Tooltip.create(tooltip));
        return icon;
    }

    private Button selectorIcon(int index, String glyph, String key, Runnable action) {
        var bounds = layout.selectorButton(index);
        return icon(bounds.left() - layout.panel().left(), bounds.top() - layout.panel().top(),
                bounds.width(), bounds.height(), glyph, key, action);
    }

    private void refreshControls() {
        boolean editable = editable();
        boolean editing = editable && !picking();
        boolean modeLocked = !draft.canFlipMode();
        drawer.active = current() && waiting == null;
        mode.active = editing && !modeLocked;
        if (modeLocked && mode.getTooltip() == null) mode.setTooltip(Tooltip.create(label("veto_mode_tip")));
        else if (!modeLocked && mode.getTooltip() != null) mode.setTooltip(null);
        components.active = editing;
        mode.setMessage(label(draft.mode() == Mode.ALLOWLIST ? "allow" : "deny"));
        components.setMessage(label(draft.exact() ? "exact" : "ignore"));
        manual.active = editing;
        manual.setEditable(editing);
        if (!editing && getFocused() == manual) clearFocus();
        add.active = editing && draft.canAdd(manual.getValue());
        tag.active = editable;
        namespace.active = editing;
        String glyph = picking() ? "x" : "#";
        if (!glyph.equals(tag.getMessage().getString())) {
            tag.setMessage(Component.literal(glyph));
            tag.setTooltip(Tooltip.create(label(picking() ? "back" : "held_tags")));
        }
        previous.visible = next.visible = size() > FilterLayout.PAGE_SIZE;
        previous.active = current() && waiting == null && offset > 0;
        next.active = current() && waiting == null && offset + FilterLayout.PAGE_SIZE < size();
        apply.active = editing && draft.ready();
        cancel.active = waiting == null;
    }

    private void refreshTiles() {
        offset = Math.clamp(offset, 0, (Math.max(0, size() - 1) / FilterLayout.PAGE_SIZE) * FilterLayout.PAGE_SIZE);
        var visible = new ArrayList<FilterMaterial.Preview>();
        var selectors = picking() ? tags : draft.selectors();
        for (int i = offset, end = Math.min(size(), offset + FilterLayout.PAGE_SIZE); i < end; i++) {
            if (!tanks.isEmpty()) {
                var sample = tanks.get(i);
                visible.add(FilterMaterial.preview(minecraft, edge.type(), sample.id().toString(), sample.components(), sample.amount()));
            } else {
                visible.add(FilterMaterial.preview(minecraft, edge.type(), selectors.get(i), draft.preview(), 1000));
            }
        }
        tiles = List.copyOf(visible);
        var source = draft.source();
        exactPreview = source == null ? null
                : FilterMaterial.preview(minecraft, edge.type(), source.id().toString(), draft.preview(), 1000);
    }

    private int size() { return tanks.isEmpty() ? tags.isEmpty() ? draft.selectors().size() : tags.size() : tanks.size(); }
    private boolean picking() { return !tags.isEmpty() || !tanks.isEmpty(); }

    private void page(int direction) {
        offset += direction * FilterLayout.PAGE_SIZE;
        refreshTiles();
        refreshControls();
    }

    private void changed() {
        notice = null;
        refreshTiles();
        refreshControls();
    }

    private boolean current() {
        var live = liveSnapshot();
        return live != null && snapshot.lineId().equals(live.lineId());
    }

    private boolean editable() {
        return waiting == null && !conflicted && currentRole().canWrite() && AutoUiClient.canEditFilters() && current();
    }

    Snapshot submissionView(DagScreen sender) { return sender == parent && editable() ? liveSnapshot() : null; }

    /** Null means that JEI should not attach a sidebar to this screen. */
    public ScreenRectangle jeiBounds() {
        if (layout == null || layout.drawer() == null) return null;
        var panel = layout.panel();
        return new ScreenRectangle(panel.left(), panel.top(), panel.width(), layout.drawer().bottom() - panel.top());
    }

    public ScreenRectangle ghostTarget(MediaType media, String selector) {
        return jeiBounds() != null && minecraft.screen == this && media == edge.type() && editable() && !picking()
                && draft.canAdd(selector) ? layout.ghost() : null;
    }

    public void acceptGhost(MediaType media, String selector) {
        if (ghostTarget(media, selector) != null && draft.add(selector)) changed();
    }

    private void addManual() {
        if (editable() && draft.add(manual.getValue())) {
            manual.setValue("");
            changed();
        }
    }

    private void toggleDrawer() {
        if (waiting != null) return;
        drawerOpen = !drawerOpen;
        setDragging(false);
        stopDrag();
        if (!drawerOpen) closePicker();
        rebuildWidgets();
    }

    private void toggleTags() {
        if (picking()) closePicker();
        else takeHeld(SampleAction.TAG);
    }

    private void takeHeld(SampleAction action) {
        if (editable() && !picking()) takeInventory(minecraft.player.getInventory().selected, action);
    }

    private void closePicker() {
        tags = List.of();
        tanks = List.of();
        offset = 0;
        refreshTiles();
        refreshControls();
    }

    private ItemStack stack(int slot) { return minecraft.player.getInventory().getItem(slot); }

    private void takeInventory(int slot, SampleAction action) {
        var samples = InventoryFilterSample.samples(edge.type(), stack(slot));
        if (samples.isEmpty()) {
            notice = action == SampleAction.TAG ? "filter_no_tags" : "filter_no_content";
        } else if (samples.size() == 1) {
            takeSample(samples.getFirst(), slot, action);
        } else {
            pickSlot = slot;
            tankAction = action;
            tanks = samples;
            offset = 0;
            changed();
        }
    }

    private void takeSample(Sample sample, int slot, SampleAction action) {
        if (action == SampleAction.TAG) {
            var options = FilterMaterial.tags(edge.type(), sample.id()).stream()
                    .filter(value -> value.length() <= EdgeFilter.MAX_SELECTOR_LENGTH).toList();
            if (options.isEmpty()) notice = "filter_no_tags";
            else {
                tags = options;
                offset = 0;
                changed();
            }
            return;
        }
        notice = draft.addSample(sample, slot, action == SampleAction.NAMESPACE, level.registryAccess());
        if (notice == null) changed();
    }

    private void addSampleNamespace(ResourceLocation id) {
        notice = draft.addNamespace(id);
        if (notice == null) changed();
    }

    private void pickTile(int index) {
        int selected = offset + index;
        if (!tanks.isEmpty()) {
            var sample = tanks.get(selected);
            closePicker();
            takeSample(sample, pickSlot, tankAction);
        } else if (!tags.isEmpty()) {
            var selector = tags.get(selected);
            if (draft.add(selector)) {
                closePicker();
                changed();
            }
        } else {
            draft.remove(tiles.get(index).selector());
            changed();
        }
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        if (button == 0 && drawer.active && drawer.isMouseOver(x, y)) {
            drawer.playDownSound(minecraft.getSoundManager());
            toggleDrawer();
            return true;
        }
        if (editable()) {
            if (button == 0 || button == 2 && !picking()) {
                for (int i = 0; i < tiles.size(); i++) {
                    if (FilterLayout.contains(layout.selector(i), x, y)) {
                        var tile = tiles.get(i);
                        if (button == 0) pickTile(i);
                        else if (tile.isLiteralMaterial()) addSampleNamespace(ResourceLocation.parse(tile.selector()));
                        return true;
                    }
                }
            }
            if (!picking()) {
                if (exactPreview != null && FilterLayout.contains(layout.ghost(), x, y)) {
                    if (button == 1) {
                        draft.resetSample();
                        changed();
                        return true;
                    }
                    if (button == 2) {
                        addSampleNamespace(draft.source().id());
                        return true;
                    }
                }
                int slot = layout.inventorySlotAt(x, y);
                if (slot >= 0) {
                    if (button == 2) takeInventory(slot, SampleAction.NAMESPACE);
                    else if (button == 1) takeInventory(slot, SampleAction.TAG);
                    else if (button == 0 && hasShiftDown()) takeInventory(slot, SampleAction.MATERIAL);
                    else if (button == 0 && !stack(slot).isEmpty()) {
                        dragSlot = slot;
                        dragStack = stack(slot).copy();
                    }
                    return true;
                }
            }
        }
        return super.mouseClicked(x, y, button);
    }

    @Override
    public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        return button == 0 && dragSlot >= 0 || super.mouseDragged(x, y, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double x, double y, int button) {
        if (button == 0 && dragSlot >= 0) {
            if (editable() && FilterLayout.contains(layout.ghost(), x, y)) {
                if (ItemStack.isSameItemSameComponents(dragStack, stack(dragSlot))) takeInventory(dragSlot, SampleAction.MATERIAL);
                else notice = "filter_sample_changed";
            }
            stopDrag();
            return true;
        }
        return super.mouseReleased(x, y, button);
    }

    private void stopDrag() {
        dragSlot = -1;
        dragStack = ItemStack.EMPTY;
    }

    private void submit() {
        if (!apply.active || !editable()) return;
        if (draft.needsLegacyConfirmation()) {
            confirmLegacy();
        } else applyDraft();
    }

    private void confirmLegacy() {
        class Prompt {
            ConfirmScreen screen;
            boolean returning;

            void finish(boolean replace) {
                if (minecraft.screen != screen || !hasBoundToken()) return;
                returning = true;
                try {
                    minecraft.setScreen(AdvancedFilterScreen.this);
                } finally {
                    returning = false;
                }
                if (replace && editable()) applyDraft();
            }
        }
        var prompt = new Prompt();
        prompt.screen = new ConfirmScreen(prompt::finish, label("replace_legacy"), label("legacy_warning"),
                label("replace_legacy"), label("cancel")) {
            @Override public boolean isPauseScreen() { return false; }
            @Override public void removed() { if (!prompt.returning) closeSession(); }
        };
        showChild(prompt.screen);
    }

    private void applyDraft() {
        if (!editable()) return;
        var selection = draft.selection();
        var source = draft.source();
        boolean sent = parent.submitExternal(this, ticket -> {
            if (!ticket.expectedRevision().equals(snapshot.revision())) return null;
            var request = new DagFilterNetwork.Request(ticket.host(), ticket.id(), ticket.line(), edge.id(), edge.type(),
                    ticket.expectedRevision(), selection, false, source);
            waiting = ticket.id();
            return request;
        });
        timeout = PAGE_TIMEOUT;
        conflicted = !sent;
        notice = sent ? "applying" : "edit_conflict";
        refreshControls();
    }

    @Override
    public void tick() {
        super.tick();
        if (!isSessionScreen()) {
            abandon();
            super.onClose();
            return;
        }
        if (!current()) {
            abandon();
            notice = "stale";
        }
        if (waiting != null) {
            var result = CanvasEditNetwork.take(waiting);
            if (result != null) {
                waiting = null;
                parent.finishExternalEdit(result);
                notice = result.view().diagnostic();
                if (result.applied()) {
                    onClose();
                    return;
                }
                conflicted = "edit_conflict".equals(notice) || "filter_conflict".equals(notice) || "stale".equals(notice);
            } else if (--timeout <= 0 && !CanvasEditNetwork.inProgress()) {
                abandon();
                conflicted = true;
                notice = "edit_reply_unknown";
            }
        }
        refreshControls();
    }

    private void abandon() {
        if (waiting != null) {
            parent.finishExternalEdit(null);
            if (hasBoundToken()) CanvasEditNetwork.clear();
            waiting = null;
        }
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (key == GLFW.GLFW_KEY_TAB && waiting == null) {
            toggleDrawer();
            return true;
        }
        if (key == GLFW.GLFW_KEY_ESCAPE && picking() && waiting == null) {
            closePicker();
            return true;
        }
        if ((key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) && manual.isFocused() && add.active) {
            addManual();
            return true;
        }
        return super.keyPressed(key, scan, mods);
    }

    @Override
    public void render(GuiGraphics graphics, int x, int y, float dt) {
        var painter = new UiPainter(graphics, font);
        var panel = layout.panel();
        painter.rect(0, 0, width, height, theme.get(BACKGROUND));
        frame(painter, panel, 5, LINE, PANEL);
        painter.textLine(getTitle(), panel.left() + FilterLayout.PAD, panel.top() + 8, panel.width() - 42, theme.get(ACCENT), true);
        var caption = !tanks.isEmpty() ? label(tankAction == SampleAction.NAMESPACE ? "namespace_contents" : "contents")
                : !tags.isEmpty() ? label("held_tags")
                : label("count", draft.selectors().size(), DagGraph.MAX_ALLOW);
        painter.textLine(caption, panel.left() + FilterLayout.PAD, panel.top() + 65, panel.width() - 56, theme.get(MUTED), false);

        int hover = -1;
        for (int i = 0; i < FilterLayout.PAGE_SIZE; i++) {
            var bounds = layout.selector(i);
            boolean highlighted = i < tiles.size() && FilterLayout.contains(bounds, x, y);
            frame(painter, bounds, 2, highlighted ? ACCENT : LINE, highlighted ? HOVER : SURFACE);
            if (i < tiles.size()) tiles.get(i).render(minecraft, graphics, theme, bounds.left() + 1, bounds.top() + 1);
            if (highlighted) hover = i;
        }

        var ghost = layout.ghost();
        boolean ghostHover = !picking() && FilterLayout.contains(ghost, x, y);
        frame(painter, ghost, 3, ghostHover || dragSlot >= 0 ? ACCENT : LINE, ghostHover ? HOVER : SURFACE);
        int center = ghost.left() + ghost.width() / 2;
        if (!picking() && exactPreview != null) exactPreview.render(minecraft, graphics, theme, center - 8, ghost.top() + 4);
        else graphics.drawCenteredString(font, "+", center, ghost.top() + 7, theme.get(picking() ? MUTED : ACCENT));
        var ghostText = label(!picking() && exactPreview != null ? "sample" : "ghost");
        painter.textLine(ghostText, Math.max(ghost.left() + 3, center - painter.width(ghostText, false) / 2),
                ghost.top() + 23, ghost.width() - 6, theme.get(MUTED), false);

        var diagnostic = notice != null ? notice : draft.needsPositiveSelector() ? "filter_namespace_positive"
                : !draft.ready() ? "filter_sample_required" : null;
        if (diagnostic != null) {
            painter.textLine(status(diagnostic), panel.left() + FilterLayout.PAD, panel.top() + 123,
                    panel.width() - 121, theme.get(statusColor(diagnostic)), false);
        }

        int slot = renderDrawer(graphics, painter, x, y);
        super.render(graphics, x, y, dt);
        if (dragSlot >= 0) {
            graphics.renderFakeItem(dragStack, x + 5, y + 5);
        } else if (hover >= 0) {
            var sample = tanks.isEmpty() ? null : tanks.get(offset + hover);
            var tile = tiles.get(hover);
            var action = !editable() ? null : label(picking() ? "choose_material"
                    : tile.isLiteralMaterial() ? "remove_or_namespace" : "remove");
            tile.tooltip(minecraft, graphics, x, y, action, draft.exact() || sample != null,
                    sample == null ? 0 : sample.amount(), sample == null ? -1 : sample.tank());
        } else if (ghostHover) {
            if (exactPreview == null) {
                graphics.renderTooltip(font, label(draft.exact() && draft.hasSample() ? "ghost_keep_tip" : "ghost_tip"), x, y);
            } else exactPreview.tooltip(minecraft, graphics, x, y, label("reset_sample_tip"), true, 0, -1);
        } else if (slot >= 0 && !stack(slot).isEmpty()) {
            var item = stack(slot);
            var lines = new ArrayList<>(Screen.getTooltipFromItem(minecraft, item));
            if (editable() && !picking()) {
                lines.add(label("inventory_tip"));
                lines.add(label("inventory_namespace_tip"));
            }
            graphics.renderTooltip(font, lines, item.getTooltipImage(), item, x, y);
        } else if (diagnostic != null && x >= panel.left() + FilterLayout.PAD && x < panel.right() - 109
                && y >= panel.top() + 118 && y < panel.top() + 136) {
            graphics.renderTooltip(font, status(diagnostic), x, y);
        }
    }

    private int renderDrawer(GuiGraphics graphics, UiPainter painter, int x, int y) {
        var drawer = layout.drawer();
        if (drawer == null || minecraft.player == null) return -1;
        frame(painter, drawer, 4, LINE, PANEL);
        painter.textLine(minecraft.player.getInventory().getName(), drawer.left() + FilterLayout.PAD, drawer.top() + 5,
                drawer.width() - 2 * FilterLayout.PAD, theme.get(MUTED), false);
        int hover = layout.inventorySlotAt(x, y);
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            var bounds = layout.inventory(slot);
            frame(painter, bounds, 2, slot == hover ? ACCENT : LINE, slot == hover ? HOVER : SURFACE);
            var item = stack(slot);
            if (!item.isEmpty()) {
                graphics.renderItem(item, bounds.left() + 1, bounds.top() + 1);
                graphics.renderItemDecorations(font, item, bounds.left() + 1, bounds.top() + 1);
            }
        }
        return hover;
    }

    private void frame(UiPainter painter, ScreenRectangle bounds, int radius, UiTheme.Color border, UiTheme.Color fill) {
        painter.frame(bounds.left(), bounds.top(), bounds.width(), bounds.height(), radius, theme.get(border), theme.get(fill));
    }

    private static Component label(String name, Object... args) { return t("advanced_filter." + name, args); }

    @Override protected void renderBlurredBackground(float dt) {}
    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float dt) {}
    @Override public boolean shouldCloseOnEsc() { return waiting == null; }
    @Override public void onClose() { if (waiting == null) super.onClose(); }
    @Override public void removed() {
        stopDrag();
        abandon();
        super.removed();
    }

    private final class FilterButton extends Button {
        FilterButton(int x, int y, int w, int h, Component text, Runnable action) {
            this(x, y, w, h, text, action, DEFAULT_NARRATION);
        }

        FilterButton(int x, int y, int w, int h, Component text, Runnable action, CreateNarration narration) {
            super(layout.panel().left() + x, layout.panel().top() + y, w, h, text, ignored -> action.run(), narration);
        }

        @Override public void renderWidget(GuiGraphics graphics, int x, int y, float tick) {
            var painter = new UiPainter(graphics, font);
            boolean highlighted = active && isHoveredOrFocused();
            frame(painter, getRectangle(), 3, highlighted ? ACCENT : LINE, highlighted ? HOVER : SURFACE);
            int inset = Math.max(3, (getWidth() - painter.width(getMessage(), false)) / 2);
            painter.textLine(getMessage(), getX() + inset, getY() + (getHeight() - font.lineHeight) / 2,
                    getWidth() - inset - 3, theme.get(active ? TEXT : MUTED), false);
        }
    }
}
