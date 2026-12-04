package dev.autoui.client.registrar;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.dag.DagText;
import dev.autoui.client.registrar.RegistrarLayout.Rect;
import dev.autoui.client.registrar.RegistrarView.Device;
import dev.autoui.client.registrar.RegistrarView.Reference;
import dev.autoui.client.registrar.RegistrarView.Scope;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import dev.autoui.logistics.registry.RegistrarPorts;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.registrar.RegistrarView.GLOBAL;

/** The wand configuration and the canvas-specific library use the same compact paged list. */
public final class DeviceRegistrarScreen extends Screen {
    public enum Tab { SCOPE, TAGS, ARRAYS, REBIND, HIGHLIGHT, DELETE, LIBRARY, BINDINGS, PORTS, COLOR }
    private static final List<Tab> WAND_TABS = List.of(Tab.SCOPE, Tab.TAGS, Tab.ARRAYS, Tab.REBIND, Tab.HIGHLIGHT, Tab.DELETE);
    private static final List<Tab> CANVAS_TABS = List.of(Tab.ARRAYS, Tab.LIBRARY, Tab.BINDINGS, Tab.PORTS, Tab.COLOR);
    private static final List<Integer> PALETTE = List.of(0x39DBE5, 0x438FFF, 0xFF962B, 0xF3D663,
            0x75E49B, 0xD878D3, 0xFF6464, 0xFFFFFF);
    private static final int ACTION_W = 77;

    private record Extra(Component label, Component tip, Runnable action) {}
    private record Row(Component label, Component tip, Runnable action, boolean selected, int rgb, boolean fault, Extra extra) {
        Row(Component label, Runnable action, boolean selected) { this(label, label, action, selected, -1, false, null); }
    }

    private final Screen parent;
    private final String line;
    private final NodeView node;
    private final List<MediaType> mediaOptions;
    private final List<Tab> tabs;
    private final String expectedDevice;
    private final List<PaintButton> tabButtons = new ArrayList<>(), mainRows = new ArrayList<>(), rowActions = new ArrayList<>();
    private final List<PaintButton> tools = new ArrayList<>();
    private ClientLevel level;
    private RegistrarLayout layout;
    private UiTheme theme;
    private EditBox field;
    private PaintButton previous, next, submit;
    private Predicate<String> validDraft;
    private RegistrarView view;
    private Scope scope;
    private List<Row> rows = List.of();
    private Tab tab;
    private MediaType media;
    private boolean ready;
    private int page, targetArray = -1;

    DeviceRegistrarScreen() { this(null, null, null, List.of(), null, Tab.SCOPE); }

    public DeviceRegistrarScreen(Screen parent, String line, NodeView node, List<MediaType> mediaOptions, MediaType media, Tab tab) {
        super(t(line == null ? "title" : "canvas_title"));
        this.parent = parent;
        this.line = line;
        this.node = node;
        this.mediaOptions = List.copyOf(mediaOptions);
        this.media = media != null && mediaOptions.contains(media) ? media : mediaOptions.stream().findFirst().orElse(null);
        this.tab = tab;
        tabs = line == null ? WAND_TABS : CANVAS_TABS;
        expectedDevice = node == null || node.deviceId() == null ? null : node.deviceId().toString();
    }

    @Override protected void init() {
        if (level == null) level = minecraft.level;
        layout = RegistrarLayout.create(width, height);
        var themes = UiTheme.available(minecraft.getResourceManager());
        String preferred = UiTheme.preferred();
        theme = themes.stream().filter(option -> option.id().equals(preferred)).findFirst().orElse(themes.getFirst());
        tabButtons.clear();
        mainRows.clear();
        rowActions.clear();
        tools.clear();
        for (var box : layout.tabs(tabs.size())) tabButtons.add(addRenderableWidget(new PaintButton(box)));
        for (var box : layout.tools(3)) tools.add(addRenderableWidget(new PaintButton(box)));
        for (int i = 0; i < layout.rows(); i++) {
            var row = layout.row(i);
            mainRows.add(addRenderableWidget(new PaintButton(row)));
            rowActions.add(addRenderableWidget(new PaintButton(row)));
        }
        var full = layout.tools(1).getFirst();
        var oldDraft = field == null ? "" : field.getValue();
        field = addRenderableWidget(new EditBox(font, full.x(), full.y(), full.width() - ACTION_W - 4,
                full.height(), Component.empty()));
        field.setMaxLength(32);
        field.setValue(oldDraft);
        field.setResponder(ignored -> updateForm());
        submit = addRenderableWidget(new PaintButton(sideBox(full)));
        int footer = layout.footerY(), left = layout.left(), right = left + layout.width();
        previous = addRenderableWidget(new PaintButton(new Rect(left, footer, 22, 18)));
        next = addRenderableWidget(new PaintButton(new Rect(left + 63, footer, 22, 18)));
        var done = addRenderableWidget(new PaintButton(new Rect(right - 64, footer, 64, 18)));
        done.show(Component.translatable("gui.done"), null, this::onClose, false, -1, false);
        if (line != null) RegistrarClient.sync();
        refresh();
    }

    @Override public void tick() {
        if (level != minecraft.level) {
            minecraft.setScreen(null);
        } else if (view != RegistrarClient.view() || ready != isReady()) {
            refresh();
        }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(level == minecraft.level ? parent : null); }
    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float delta) {}

    private boolean isReady() {
        return RegistrarClient.view() != null && (line == null || RegistrarClient.currentCanvas(line));
    }

    private Scope activeScope() { return !ready ? null : view.scope(line == null ? view.scope() : line); }

    private void refresh() {
        view = RegistrarClient.view();
        ready = isReady();
        scope = activeScope();
        for (int i = 0; i < tabs.size(); i++) {
            var option = tabs.get(i);
            var label = t("tab." + option.name().toLowerCase(Locale.ROOT));
            tabButtons.get(i).show(label, label, () -> select(option), tab == option, -1, false);
        }
        tools.forEach(PaintButton::hide);
        submit.hide();
        field.setVisible(false);
        validDraft = null;
        rows = ready ? switch (tab) {
            case SCOPE -> scopes();
            case TAGS -> tags();
            case ARRAYS -> arrays();
            case REBIND -> lost();
            case HIGHLIGHT -> filters();
            case DELETE -> deletion();
            case LIBRARY -> library();
            case BINDINGS -> bindings();
            case PORTS -> ports();
            case COLOR -> colors();
        } : List.of();
        page = Math.clamp(page, 0, layout.pageCount(rows.size()) - 1);
        previous.show(Component.literal("<"), DagText.t("page.previous"), page > 0 ? () -> turn(-1) : null, false, -1, false);
        next.show(Component.literal(">"), DagText.t("page.next"), page + 1 < layout.pageCount(rows.size())
                ? () -> turn(1) : null, false, -1, false);
        var visible = layout.slice(rows, page);
        for (int i = 0; i < mainRows.size(); i++) {
            var main = mainRows.get(i);
            var extra = rowActions.get(i);
            if (i >= visible.size()) {
                main.hide();
                extra.hide();
                continue;
            }
            var row = visible.get(i);
            var box = layout.row(i);
            main.place(row.extra() == null ? box : new Rect(box.x(), box.y(), box.width() - ACTION_W - 4, box.height()));
            main.show(row.label(), row.tip(), row.action(), row.selected(), row.rgb(), row.fault());
            if (row.extra() == null) extra.hide();
            else {
                extra.place(sideBox(box));
                extra.show(row.extra().label(), row.extra().tip(), row.extra().action(), false, -1, row.fault());
            }
        }
    }

    private void select(Tab selected) {
        if (tab == selected) return;
        tab = selected;
        page = 0;
        setFocused(null);
        field.setValue("");
        refresh();
    }

    private void turn(int offset) {
        page = Math.clamp(page + offset, 0, layout.pageCount(rows.size()) - 1);
        refresh();
    }

    private List<Row> scopes() {
        return view.scopes().stream().map(option -> new Row(scopeName(option), scopeName(option),
                () -> send(new RegistrarCommand("SELECT_SCOPE", option.id(), "", 0)),
                option.id().equals(view.scope()), option.color(), false, null)).toList();
    }

    private List<Row> tags() {
        if (scope == null) return List.of();
        form("tag_name", "create", name -> !name.isBlank() && !scope.tags().contains(name),
                value -> inScope("TAG_CREATE", value, 0));
        return scope.tags().stream().map(tag -> {
            var label = Component.literal(tag);
            return new Row(label, label, () -> inScope("TAG_TOGGLE", tag, 0), view.selectedTags().contains(tag), -1, false,
                    new Extra(Component.literal("X"), t("tag_remove", label), () -> inScope("TAG_DELETE", tag, 0)));
        }).toList();
    }

    private List<Row> arrays() {
        if (scope == null) return List.of();
        if (line != null) {
            form("array_name", "create", name -> !name.isBlank() && scope.arrays().stream().noneMatch(a -> a.name().equals(name)),
                    value -> inScope("ARRAY_CREATE", value, 0));
        }
        var list = new ArrayList<Row>();
        list.add(new Row(t(line == null ? "none" : "array_new_node"), () -> selectArray(-1),
                (line == null ? view.array() : targetArray) < 0));
        for (var option : scope.arrays()) {
            var label = Component.literal(option.name());
            long members = view.devices().stream().filter(device -> device.refs().stream()
                    .anyMatch(ref -> ref.line().equals(scope.id()) && ref.array() == option.id())).count();
            list.add(new Row(label, label.copy().append(" / ").append(t("array_members", members)),
                    () -> selectArray(option.id()), (line == null ? view.array() : targetArray) == option.id(), -1, false, null));
        }
        return list;
    }

    private void selectArray(int array) {
        if (line == null) inScope("ARRAY_SELECT", "", array);
        else {
            targetArray = array;
            select(Tab.LIBRARY);
        }
    }

    private List<Row> lost() {
        if (scope == null) return List.of();
        tool(0, 1, t("clear"), view.rebind().isEmpty() ? null : () -> inScope("REBIND_SELECT", "", 0), null, false, false);
        return view.rebindChoices(scope.id()).stream().map(device -> deviceRow(device,
                () -> inScope("REBIND_SELECT", device.id(), 0), device.id().equals(view.rebind()), null)).toList();
    }

    private List<Row> filters() {
        tool(0, 3, t("on"), view.highlight() ? null : () -> inScope("HIGHLIGHT", "", 1), null, view.highlight(), false);
        tool(1, 3, t("off"), view.highlight() ? () -> inScope("HIGHLIGHT", "", 0) : null, null, !view.highlight(), false);
        tool(2, 3, t("clear"), () -> inScope("CLEAR", "", 0), null, false, false);
        var list = new ArrayList<Row>();
        list.add(filter("ALL", "", t("filter.all")));
        list.add(filter("CANVAS", "", t("filter.canvas")));
        list.add(filter("GLOBAL", "", t("filter.global")));
        if (scope != null) {
            for (var array : scope.arrays()) list.add(filter("ARRAY", Integer.toString(array.id()), t("filter.array", array.name())));
            for (var tag : scope.tags()) list.add(filter("TAG", tag, t("filter.tag", tag)));
        }
        return list;
    }

    private Row filter(String kind, String value, Component label) {
        return new Row(label, () -> inScope("FILTER", value.isEmpty() ? kind : kind + ":" + value, 0),
                kind.equals(view.filter()) && (value.isEmpty() || value.equals(view.filterValue())));
    }

    private List<Row> deletion() {
        var tip = t("delete_tooltip");
        tool(0, 2, t("on"), view.delete() ? null : () -> inScope("DELETE_MODE", "", 1), tip, view.delete(), true);
        tool(1, 2, t("off"), view.delete() ? () -> inScope("DELETE_MODE", "", 0) : null, tip, !view.delete(), false);
        return List.of();
    }

    private List<Row> library() {
        var target = scope.arrays().stream().filter(option -> option.id() == targetArray).findFirst().orElse(null);
        if (target == null) targetArray = -1;
        tool(0, 1, t("library_target", target == null ? t("array_new_node") : Component.literal(target.name())),
                () -> select(Tab.ARRAYS), null, true, false);
        return view.devices().stream().filter(Device::global).map(device -> {
            boolean bound = device.referencedBy(line);
            var tip = bound ? t("library_bound") : t("library_reference");
            Runnable reference = device.active() && !bound
                    ? () -> send(RegistrarCommand.reference(line, device.id(), targetArray)) : null;
            return deviceRow(device, reference, bound, new Extra(t("library_reference"), tip, reference));
        }).toList();
    }

    private List<Row> bindings() {
        var list = new ArrayList<Row>();
        for (var device : view.devices()) {
            for (var ref : device.refs()) {
                if (!line.equals(ref.line()) || node != null && node.id() != ref.node()) continue;
                var tip = t("detach_tip");
                var row = deviceRow(device, null, false, new Extra(t("detach"), tip, () -> confirmDetach(device, ref, tip)));
                var id = ref.node() + (ref.member() == 0 ? "" : ":" + ref.member());
                list.add(new Row(t("binding", id, row.label()), row.tip(), null, false, row.rgb(), row.fault(), row.extra()));
            }
        }
        return list;
    }

    private void confirmDetach(Device device, Reference ref, Component tip) {
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed && RegistrarClient.currentCanvas(line)) {
                var current = RegistrarClient.view().binding(line, ref.node(), ref.member());
                if (current != null && current.id().equals(device.id())) RegistrarClient.send(RegistrarCommand.detach(line, device.id()));
            }
            minecraft.setScreen(level == minecraft.level ? this : null);
        }, t("detach"), tip));
    }

    private List<Row> ports() {
        if (node == null || media == null) return List.of();
        var binding = view.binding(line, node.id(), 0);
        boolean current = expectedDevice != null && binding != null && expectedDevice.equals(binding.id()) && binding.active();
        tool(0, 1, DagText.t("record_type", DagText.media(media)), mediaOptions.size() < 2 ? null : () -> {
            media = mediaOptions.get((mediaOptions.indexOf(media) + 1) % mediaOptions.size());
            refresh();
        }, null, false, false);
        return java.util.Arrays.stream(RelativeFace.values()).filter(face ->
                RegistrarPorts.canDeclare(node.block(), media, face)).map(face -> {
            var label = DagText.side(face.code());
            boolean exists = node.ports().stream().anyMatch(port -> port.type() == media && port.face() == face.code());
            Runnable add = exists || !current ? null : () -> {
                send(RegistrarCommand.port(line, node.id(), expectedDevice, media, face));
                if (parent instanceof DagScreen canvas) canvas.selectPortMedium(media);
                onClose();
            };
            return new Row(label, label, add, exists, -1, false,
                    new Extra(t(exists ? "port_exists" : "port_add"), label, add));
        }).toList();
    }

    private List<Row> colors() {
        form("hex", "apply", value -> value.matches("#?[0-9A-Fa-f]{6}"),
                value -> inScope("COLOR", "", Integer.parseInt(value.startsWith("#") ? value.substring(1) : value, 16)));
        return PALETTE.stream().map(color -> {
            var hex = Component.literal(String.format(Locale.ROOT, "#%06X", color));
            return new Row(hex, hex, () -> inScope("COLOR", "", color), scope.color() == color, color, false, null);
        }).toList();
    }

    private Row deviceRow(Device device, Runnable action, boolean selected, Extra extra) {
        var id = ResourceLocation.tryParse(device.block());
        Component label = id == null ? Component.literal(device.block()) : BuiltInRegistries.BLOCK.getOptional(id)
                .<Component>map(block -> block.getName()).orElseGet(() -> Component.literal(device.block()));
        if (device.lost()) label = t("device_lost", label);
        var pos = device.pos();
        var location = pos == null ? label : t("device_location", label, pos.getX(), pos.getY(), pos.getZ());
        var owner = view.scope(device.scope());
        var tip = t("bound_scope", location, scopeName(owner));
        return new Row(location, tip, action, selected, owner == null ? -1 : owner.color(), device.lost(), extra);
    }

    private void tool(int index, int count, Component label, Runnable action, Component tip, boolean selected, boolean fault) {
        var button = tools.get(index);
        button.place(layout.tools(count).get(index));
        button.show(label, tip == null ? label : tip, action, selected, -1, fault);
    }

    private void form(String key, String action, Predicate<String> valid, Consumer<String> apply) {
        field.setVisible(true);
        field.setHint(t(key));
        field.setMessage(t(key));
        validDraft = valid;
        submit.show(t(action), null, () -> {
            var value = field.getValue().strip();
            if (!valid.test(value)) return;
            apply.accept(value);
            field.setValue("");
        }, false, -1, false);
        updateForm();
    }

    private void updateForm() {
        if (validDraft != null) submit.active = validDraft.test(field.getValue().strip());
    }

    private void inScope(String op, String value, int number) {
        var id = scope == null ? GLOBAL : scope.id();
        send(new RegistrarCommand(op, id, value, number));
    }

    private void send(RegistrarCommand command) {
        if (view == RegistrarClient.view() && isReady()) RegistrarClient.send(command);
    }

    private static Component scopeName(Scope option) {
        return option == null ? t("scope.none") : GLOBAL.equals(option.id()) ? t("scope.global") : Component.literal(option.name());
    }

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (field.isFocused() && submit.visible && submit.active && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            submit.onPress();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (x >= layout.left() && x < layout.left() + layout.width() && y >= RegistrarLayout.ROW_Y
                && y < layout.footerY() && layout.pageCount(rows.size()) > 1 && vertical != 0) {
            turn(vertical < 0 ? 1 : -1);
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override public void render(GuiGraphics graphics, int x, int y, float delta) {
        var painter = new UiPainter(graphics, font);
        int left = layout.left(), available = layout.width();
        painter.rect(0, 0, width, height, c(BACKGROUND));
        painter.textLine(getTitle(), left, 9, available, c(ACCENT), true);
        if (scope != null) painter.rect(left, 24, 9, 9, opaque(scope.color()));
        painter.textLine(t("scope.current", scopeName(scope)), left + 15, 24, available - 15, c(TEXT), false);
        if (!ready || rows.isEmpty() && tab != Tab.DELETE) {
            painter.textLine(t(ready ? "empty" : "syncing"), left + 4, RegistrarLayout.ROW_Y + 5, available - 8, c(MUTED), false);
        }
        var count = Component.literal((page + 1) + "/" + layout.pageCount(rows.size()));
        painter.textLine(count, left + 42 - painter.width(count, false) / 2, layout.footerY() + 5, 40, c(MUTED), false);
        var feedback = RegistrarClient.feedback();
        if (feedback != null) painter.textLine(feedback, left + 91, layout.footerY() + 5, available - 159, c(TEXT), false);
        super.render(graphics, x, y, delta);
        if (feedback != null && x >= left + 91 && x < left + available - 68 && y >= layout.footerY()) {
            graphics.renderTooltip(font, feedback, x, y);
        }
    }

    private static Rect sideBox(Rect box) { return new Rect(box.right() - ACTION_W, box.y(), ACTION_W, box.height()); }
    private static Component t(String key, Object... args) { return Component.translatable("autoui.registrar." + key, args); }
    private static int opaque(int rgb) { return 0xFF000000 | rgb; }
    private int c(UiTheme.Color role) { return theme.get(role); }

    private final class PaintButton extends Button {
        private Runnable action;
        private boolean selected, fault;
        private int rgb;

        PaintButton(Rect box) {
            super(box.x(), box.y(), box.width(), box.height(), Component.empty(),
                    button -> ((PaintButton) button).action.run(), DEFAULT_NARRATION);
        }

        void place(Rect box) { setRectangle(box.width(), box.height(), box.x(), box.y()); }
        void hide() { visible = active = false; }

        void show(Component label, Component tip, Runnable press, boolean selected, int rgb, boolean fault) {
            setMessage(label);
            setTooltip(tip == null ? null : Tooltip.create(tip));
            action = press;
            visible = true;
            active = press != null;
            this.selected = selected;
            this.fault = fault;
            this.rgb = rgb;
        }

        @Override protected void renderWidget(GuiGraphics graphics, int x, int y, float delta) {
            var p = new UiPainter(graphics, font);
            int left = getX(), top = getY(), width = getWidth(), height = getHeight();
            boolean hover = active && isHoveredOrFocused();
            var tone = fault ? ALERT : selected ? ACCENT : active ? TEXT : MUTED;
            p.frame(left, top, width, height, 3, c(selected || hover ? tone : LINE), c(selected || hover ? HOVER : SURFACE));
            if (rgb >= 0) p.rect(left + 5, top + (height - 8) / 2, 8, 8, opaque(rgb));
            int min = rgb >= 0 ? 17 : 4;
            int inset = Math.max(min, (width - p.width(getMessage(), selected)) / 2);
            p.textLine(getMessage(), left + inset, top + (height - font.lineHeight) / 2 + 1, width - inset - 4, c(tone), selected);
        }
    }
}
