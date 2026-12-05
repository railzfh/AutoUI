package dev.autoui.client.registrar;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagText;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.client.registrar.RegistrarLayout.Rect;
import dev.autoui.client.registrar.RegistrarView.Device;
import dev.autoui.client.registrar.RegistrarView.Reference;
import dev.autoui.client.registrar.RegistrarView.Scope;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import dev.autoui.logistics.registry.RegistrarPorts;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static dev.autoui.client.UiTheme.Color.*;
import static dev.autoui.client.registrar.RegistrarText.*;
import static dev.autoui.client.registrar.RegistrarView.GLOBAL;

/** The wand configuration and the canvas-specific library use the same compact paged list. */
public final class DeviceRegistrarScreen extends Screen {
    private enum Tab { SCOPE, TAGS, ARRAYS, REBIND, HIGHLIGHT, DELETE, LIBRARY, LOST, SETTINGS }
    private static final List<Tab> WAND_TABS = List.of(Tab.SCOPE, Tab.TAGS, Tab.ARRAYS, Tab.REBIND, Tab.HIGHLIGHT, Tab.DELETE);
    private static final List<Tab> CANVAS_TABS = List.of(Tab.LIBRARY, Tab.ARRAYS, Tab.LOST, Tab.SETTINGS);
    private static final List<Integer> PALETTE = List.of(0x39DBE5, 0x438FFF, 0xFF962B, 0xF3D663,
            0x75E49B, 0xD878D3, 0xFF6464, 0xFFFFFF);
    private static final int ACTION_W = 77;

    private record Extra(Component label, Component tip, Runnable action) {}
    private record Row(Component label, Component tip, Runnable action, boolean selected, int rgb, boolean fault, Extra extra) {
        Row(Component label, Runnable action, boolean selected) { this(label, label, action, selected, -1, false, null); }
    }

    private final Screen parent;
    private final String line;
    private final Source source;
    private final Object openingAuthority;
    private final List<MediaType> mediaOptions;
    private final List<Tab> tabs;
    private final List<PaintButton> tabButtons = new ArrayList<>(), mainRows = new ArrayList<>(), rowActions = new ArrayList<>();
    private final List<PaintButton> tools = new ArrayList<>();
    private final EnumMap<RelativeFace, DevicePortButton> faces = new EnumMap<>(RelativeFace.class);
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
    private RelativeFace choosingFace;
    private boolean ready;
    private String selectedId, visitorScope;
    private int page, targetArray;

    DeviceRegistrarScreen() { this(null, null, List.of(), null, null, -1); }

    public DeviceRegistrarScreen(Screen parent, String line, List<MediaType> mediaOptions, MediaType media,
                                 String selectedId, int targetArray) {
        super(t(line == null ? "title" : "canvas_title"));
        this.parent = parent;
        this.line = line;
        source = line == null ? Source.WAND : Source.CONSOLE;
        openingAuthority = RegistrarClient.authority(source);
        this.mediaOptions = List.copyOf(mediaOptions);
        this.media = media != null && mediaOptions.contains(media) ? media : mediaOptions.stream().findFirst().orElse(null);
        this.selectedId = selectedId;
        this.targetArray = targetArray;
        tab = line == null ? Tab.SCOPE : Tab.LIBRARY;
        tabs = line == null ? WAND_TABS : CANVAS_TABS;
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
        faces.clear();
        for (var box : layout.tabs(tabs.size())) tabButtons.add(addRenderableWidget(new PaintButton(box)));
        for (var box : layout.tools(4)) tools.add(addRenderableWidget(new PaintButton(box)));
        if (line != null) {
            var net = layout.faces();
            for (var face : RelativeFace.values()) {
                faces.put(face, addRenderableWidget(new DevicePortButton(net.get(face), face, font, theme)));
            }
        }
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
        if (level != minecraft.level || !Objects.equals(openingAuthority, RegistrarClient.authority(source))) {
            minecraft.setScreen(null);
        } else if (view != RegistrarClient.view(source) || ready != isReady()) {
            refresh();
        }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(level == minecraft.level ? parent : null); }
    @Override public void renderBackground(GuiGraphics graphics, int x, int y, float delta) {}

    Source source() { return source; }

    private boolean isReady() {
        return Objects.equals(openingAuthority, RegistrarClient.authority(source))
                && RegistrarClient.view(source) != null && (line == null || RegistrarClient.currentCanvas(line));
    }

    private boolean writable() { return ready && view.authority().writable(); }

    private Scope activeScope() {
        if (!ready) return null;
        if (line != null) return view.scope(line);
        var inspected = !writable() && visitorScope != null ? view.scope(visitorScope) : null;
        return inspected != null ? inspected : view.scope(view.scope());
    }

    private Device selected() {
        var device = ready && tab == Tab.LIBRARY && selectedId != null ? view.device(selectedId) : null;
        return device != null && device.inLibrary(line) ? device : null;
    }

    private void refresh() {
        view = RegistrarClient.view(source);
        ready = isReady();
        scope = activeScope();
        tools.forEach(PaintButton::hide);
        faces.values().forEach(DevicePortButton::hide);
        submit.hide();
        field.setVisible(false);
        validDraft = null;
        var device = selected();
        if (device != null) detail(device);
        else showTabs();
        rows = !ready || device != null ? List.of() : switch (tab) {
            case SCOPE -> scopes();
            case TAGS -> tags();
            case ARRAYS -> arrays();
            case REBIND, LOST -> lost();
            case HIGHLIGHT -> filters();
            case DELETE -> deletion();
            case LIBRARY -> library();
            case SETTINGS -> colors();
        };
        if (device != null) {
            previous.hide();
            next.hide();
        } else {
            page = Math.clamp(page, 0, layout.pageCount(rows.size()) - 1);
            previous.show(Component.literal("<"), DagText.t("page.previous"), page > 0 ? () -> turn(-1) : null, false, -1, false);
            next.show(Component.literal(">"), DagText.t("page.next"), page + 1 < layout.pageCount(rows.size())
                    ? () -> turn(1) : null, false, -1, false);
        }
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

    private void showTabs() {
        for (int i = 0; i < tabs.size(); i++) {
            var option = tabs.get(i);
            var label = t("tab." + option.name().toLowerCase(Locale.ROOT));
            tabButtons.get(i).show(label, label, () -> {
                selectedId = null;
                select(option);
            }, tab == option, -1, false);
        }
    }

    private void select(Tab selected) {
        if (tab == selected) return;
        tab = selected;
        choosingFace = null;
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
                () -> {
                    if (writable()) send(new RegistrarCommand("SELECT_SCOPE", option.id(), "", 0));
                    else {
                        visitorScope = option.id();
                        localInspection(inspection().enabled(), "ALL", "");
                    }
                }, option.equals(scope), option.color(), false, null)).toList();
    }

    private List<Row> tags() {
        if (scope == null) return List.of();
        form("tag_name", "create", name -> !name.isBlank() && !scope.tags().contains(name),
                value -> inScope("TAG_CREATE", value, 0));
        return scope.tags().stream().map(tag -> {
            var label = Component.literal(tag);
            return new Row(label, label, writable() ? () -> inScope("TAG_TOGGLE", tag, 0) : null,
                    view.selectedTags().contains(tag), -1, false, writable()
                    ? new Extra(Component.literal("X"), t("tag_remove", label), () -> inScope("TAG_DELETE", tag, 0)) : null);
        }).toList();
    }

    private List<Row> arrays() {
        if (scope == null) return List.of();
        if (line != null) {
            form("array_name", "create", name -> !name.isBlank() && scope.arrays().stream().noneMatch(a -> a.name().equals(name)),
                    value -> inScope("ARRAY_CREATE", value, 0));
        }
        var list = new ArrayList<Row>();
        list.add(new Row(t(line == null ? "none" : "array_new_node"), writable() ? () -> selectArray(-1) : null,
                (line == null ? view.array() : targetArray) < 0));
        for (var option : scope.arrays()) {
            var label = Component.literal(option.name());
            long members = view.devices().stream().filter(device -> device.refs().stream()
                    .anyMatch(ref -> ref.line().equals(scope.id()) && ref.array() == option.id())).count();
            list.add(new Row(label, label.copy().append(" / ").append(t("array_members", members)),
                    writable() ? () -> selectArray(option.id()) : null,
                    (line == null ? view.array() : targetArray) == option.id(), -1, false, null));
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
        if (line == null) {
            tool(0, 1, t("clear"), !writable() || view.rebind().isEmpty() ? null : () -> inScope("REBIND_SELECT", "", 0),
                    null, false, false);
        }
        var choices = line == null ? view.rebindChoices(scope.id()) : view.library(line).stream().filter(Device::lost).toList();
        return choices.stream().map(device -> lostRow(device, deviceRow(device,
                line == null ? writable() ? () -> inScope("REBIND_SELECT", device.id(), 0) : null : () -> choose(device),
                device.id().equals(view.rebind()), null), line == null ? null : referenceLabel(device.reference(line)))).toList();
    }

    private List<Row> filters() {
        var inspection = inspection();
        tool(0, 3, t("on"), inspection.enabled() ? null : () -> highlight(true), null, inspection.enabled(), false);
        tool(1, 3, t("off"), inspection.enabled() ? () -> highlight(false) : null, null, !inspection.enabled(), false);
        tool(2, 3, t("clear"), this::clearHighlights, null, false, false);
        var list = new ArrayList<Row>();
        var preferences = RegistrarClient.preferences();
        list.add(overlay("controller", preferences.controller(), () ->
                RegistrarClient.preferences(new WandVisualPreferences(!preferences.controller(), preferences.range()))));
        list.add(overlay("range", preferences.range(), () ->
                RegistrarClient.preferences(new WandVisualPreferences(preferences.controller(), !preferences.range()))));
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
        var inspection = inspection();
        return new Row(label, () -> {
            if (writable()) inScope("FILTER", value.isEmpty() ? kind : kind + ":" + value, 0);
            else localInspection(inspection.enabled(), kind, value);
        }, kind.equals(inspection.filter()) && value.equals(inspection.value()));
    }

    private Row overlay(String key, boolean enabled, Runnable toggle) {
        var label = t("visual." + key);
        var checked = label.copy().append(": ").append(t(enabled ? "on" : "off"));
        return new Row(checked, checked, () -> {
            if (!isReady()) return;
            toggle.run();
            refresh();
        }, enabled, -1, false, null);
    }

    private RegistrarView.Inspection inspection() {
        if (writable()) return new RegistrarView.Inspection(view.highlight(), view.scope(), view.filter(), view.filterValue());
        var local = RegistrarClient.visitorInspection();
        return local == null ? new RegistrarView.Inspection(false, view.scope(), "ALL", "") : local;
    }

    private void highlight(boolean enabled) {
        if (writable()) inScope("HIGHLIGHT", "", enabled ? 1 : 0);
        else localInspection(enabled, inspection().filter(), inspection().value());
    }

    private void clearHighlights() {
        if (writable()) inScope("CLEAR", "", 0);
        else {
            WorldHighlighter.clearPins(source);
            localInspection(false, "ALL", "");
        }
    }

    private void localInspection(boolean enabled, String filter, String value) {
        if (!isReady()) return;
        var id = visitorScope == null ? view.scope() : visitorScope;
        RegistrarClient.visitorInspection(new RegistrarView.Inspection(enabled, id, filter, value));
        refresh();
    }

    private List<Row> deletion() {
        var tip = t("delete_tooltip");
        tool(0, 2, t("on"), !writable() || view.delete() ? null : () -> inScope("DELETE_MODE", "", 1), tip, view.delete(), true);
        tool(1, 2, t("off"), writable() && view.delete() ? () -> inScope("DELETE_MODE", "", 0) : null, tip, !view.delete(), false);
        return List.of();
    }

    private List<Row> library() {
        var destination = destination();
        tool(0, 1, destination, writable() ? () -> select(Tab.ARRAYS) : null, null, true, false);
        return view.library(line).stream().map(device -> {
            var ref = device.reference(line);
            var status = t(ref == null ? "library_unbound" : "library_bound");
            var row = deviceRow(device, () -> choose(device), false, new Extra(status, referenceLabel(ref), null));
            return device.lost() ? lostRow(device, row, status) : row;
        }).toList();
    }

    private Row lostRow(Device device, Row row, Component status) {
        var locate = Component.translatable("autoui.live.locate");
        var title = status == null ? row.label() : t("bound_scope", status, row.label());
        return new Row(title, title, row.action(), row.selected(), row.rgb(), true,
                new Extra(locate, locate, () -> locateLost(device)));
    }

    private void choose(Device device) {
        selectedId = device.id();
        tab = Tab.LIBRARY;
        choosingFace = null;
        setFocused(null);
        refresh();
    }

    private void clearSelection() {
        selectedId = null;
        choosingFace = null;
        setFocused(null);
        refresh();
    }

    private Component destination() {
        var array = view.array(line, targetArray);
        if (array == null) targetArray = -1;
        return t("library_target", array == null ? t("array_new_node") : Component.literal(array.name()));
    }

    private Component referenceLabel(Reference ref) {
        if (ref == null) return t("library_unbound");
        var array = view.array(line, ref.array());
        if (array == null) return t("library_node", ref.node());
        return ref.member() == 0 ? t("library_primary", array.name()) : t("library_member", ref.member(), array.name());
    }

    private void detail(Device device) {
        var ref = device.reference(line);
        var back = DagText.t("back");
        var status = referenceLabel(ref);
        var target = ref == null ? destination() : t("library_bound");
        var tip = t("detach_tip");
        tabButtons.get(0).show(back, null, this::clearSelection, false, -1, false);
        var statusTip = ref != null && ref.array() >= 0 ? status.copy().append("\n").append(t("shared_ports")) : status;
        tabButtons.get(1).show(status, statusTip, null, false, -1, device.lost());
        tabButtons.get(2).show(target, target, writable() && ref == null && device.active() ? () -> select(Tab.ARRAYS) : null,
                false, -1, false);
        if (ref != null) {
            tabButtons.get(3).show(t("detach"), tip, writable() ? () -> confirmDetach(device, ref, tip) : null, false, -1, false);
        } else if (device.active()) {
            tabButtons.get(3).show(t("library_reference"), target,
                    writable() ? () -> send(RegistrarCommand.reference(line, device.id(), targetArray)) : null, false, -1, false);
        } else {
            var locate = Component.translatable("autoui.live.locate");
            tabButtons.get(3).show(locate, null, () -> locateLost(device), false, -1, true);
        }
        if (dev.autoui.canvas.blueprint.WorkflowBlueprint.RELAY_BLOCK.equals(device.block())) {
            var hint = t("feedback.relay_control");
            tool(0, 1, hint, null, hint, false, false);
            return;
        }
        showPortTools(device);
        if (media == null) return;
        for (var face : RelativeFace.values()) {
            var mode = device.mode(media, face);
            faces.get(face).show(mode, face == choosingFace,
                    writable() && device.active() ? () -> setPort(device, face, mode.next()) : null,
                    writable() && device.active() ? () -> {
                        choosingFace = face == choosingFace ? null : face;
                        refresh();
                    } : null);
        }
    }

    private void showPortTools(Device device) {
        if (writable() && choosingFace != null && device.active()) {
            var face = choosingFace;
            var current = device.mode(media, face);
            for (var option : PortMode.values()) {
                tool(option.ordinal(), RegistrarPorts.MODE_COUNT, option.label(),
                        current == option ? null : () -> setPort(device, face, option), null, current == option, false);
            }
            return;
        }
        for (int i = 0; i < mediaOptions.size(); i++) {
            var option = mediaOptions.get(i);
            tool(i, mediaOptions.size(), DagText.media(option), () -> {
                media = option;
                refresh();
            }, null, media == option, false);
        }
    }

    private void setPort(Device device, RelativeFace face, PortMode mode) {
        send(RegistrarCommand.port(line, device.id(), media, face, mode));
        if (choosingFace != null) {
            choosingFace = null;
            refresh();
        }
    }

    private void locateLost(Device device) {
        if (view == RegistrarClient.view(source) && isReady()) RegistrarClient.locateLost(source, device.id());
    }

    private void confirmDetach(Device device, Reference ref, Component tip) {
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed && isReady() && writable()) {
                var current = RegistrarClient.view(source).binding(line, ref.node(), ref.member());
                if (current != null && current.id().equals(device.id())) {
                    RegistrarClient.send(source, RegistrarCommand.detach(line, device.id()));
                }
            }
            minecraft.setScreen(level == minecraft.level ? this : null);
        }, t("detach"), tip));
    }

    private List<Row> colors() {
        form("hex", "apply", value -> value.matches("#?[0-9A-Fa-f]{6}"),
                value -> inScope("COLOR", "", Integer.parseInt(value.startsWith("#") ? value.substring(1) : value, 16)));
        return PALETTE.stream().map(color -> {
            var hex = Component.literal(String.format(Locale.ROOT, "#%06X", color));
            return new Row(hex, hex, writable() ? () -> inScope("COLOR", "", color) : null,
                    scope.color() == color, color, false, null);
        }).toList();
    }

    private Row deviceRow(Device device, Runnable action, boolean selected, Extra extra) {
        var owner = view.scope(device.scope());
        var title = deviceLocation(owner, device);
        return new Row(title, title, action, selected, owner == null ? -1 : owner.color(), device.lost(), extra);
    }

    private void tool(int index, int count, Component label, Runnable action, Component tip, boolean selected, boolean fault) {
        var button = tools.get(index);
        button.place(layout.tools(count).get(index));
        button.show(label, tip == null ? label : tip, action, selected, -1, fault);
    }

    private void form(String key, String action, Predicate<String> valid, Consumer<String> apply) {
        if (!writable()) return;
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
        if (view == RegistrarClient.view(source) && isReady() && writable()) RegistrarClient.send(source, command);
    }

    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE && selected() != null) {
            if (choosingFace == null) clearSelection();
            else {
                choosingFace = null;
                refresh();
            }
            return true;
        }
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
        var title = ready && !writable() ? getTitle().copy().append(" / ").append(t("read_only")) : getTitle();
        painter.textLine(title, left, 9, available, c(ACCENT), true);
        var device = selected();
        var owner = device == null ? scope : view.scope(device.scope());
        if (owner != null) painter.rect(left, 24, 9, 9, opaque(owner.color()));
        var header = device == null ? t("scope.current", scopeName(owner)) : deviceLocation(owner, device);
        painter.textLine(header, left + 15, 24, available - 15, c(device != null && device.lost() ? ALERT : TEXT), false);
        if (!ready || device == null && rows.isEmpty() && tab != Tab.DELETE) {
            painter.textLine(t(ready ? "empty" : "syncing"), left + 4, RegistrarLayout.ROW_Y + 5, available - 8, c(MUTED), false);
        }
        if (device == null) {
            var count = Component.literal((page + 1) + "/" + layout.pageCount(rows.size()));
            painter.textLine(count, left + 42 - painter.width(count, false) / 2, layout.footerY() + 5, 40, c(MUTED), false);
        }
        var feedback = RegistrarClient.feedback();
        if (feedback != null) painter.textLine(feedback, left + 91, layout.footerY() + 5, available - 159, c(TEXT), false);
        super.render(graphics, x, y, delta);
        if (feedback != null && x >= left + 91 && x < left + available - 68 && y >= layout.footerY()) {
            graphics.renderTooltip(font, feedback, x, y);
        }
    }

    private static Rect sideBox(Rect box) { return new Rect(box.right() - ACTION_W, box.y(), ACTION_W, box.height()); }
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
