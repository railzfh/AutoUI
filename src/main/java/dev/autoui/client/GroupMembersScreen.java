package dev.autoui.client;

import dev.autoui.client.AutoUiClient.DeviceLocation;
import dev.autoui.client.highlight.HighlightTarget;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.GroupMember;
import dev.autoui.logistics.LiveLineNetwork.MemberDetails;
import dev.autoui.logistics.LiveLineNetwork.MemberEdit;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

import static dev.autoui.client.UiTheme.Color.*;

final class GroupMembersScreen extends Screen {
    private static final int ROW_HEIGHT = 24, LOCATE_WIDTH = 58;
    private final Screen parent;
    private final UiTheme theme;
    private final GroupKind kind;
    private MemberDetails lastSeen;
    private record MemberRow(Button select, Button locate) {}
    private final List<MemberRow> rows = new ArrayList<>();
    private MemberDetails details;
    private List<GroupMember> filtered = List.of();
    private Endpoint selected;
    private boolean faultsOnly;
    private boolean confirming;
    private int ticks, requestTick = -1, page, left, top, panelWidth, rowCount, footer;
    private Button filter, previous, next, remove;
    private Component feedback;

    GroupMembersScreen(Screen parent, UiTheme theme, GroupKind kind) {
        super(title(kind));
        this.parent = parent;
        this.theme = theme;
        this.kind = kind;
        lastSeen = LiveLineNetwork.memberDetails(kind);
    }

    static Component title(GroupKind kind) {
        return t(switch (kind) {
            case SOURCE -> "title";
            case MACHINE -> "machine_title";
            case TARGET -> "target_title";
        });
    }

    static Component memberLabel(GroupKind kind) {
        return t(switch (kind) {
            case SOURCE -> "member";
            case MACHINE -> "machine_member";
            case TARGET -> "target_member";
        });
    }

    @Override
    protected void init() {
        panelWidth = Math.min(width - 16, 556);
        left = (width - panelWidth) / 2;
        top = 8;
        rowCount = Math.max(1, Math.min(10, (height - 118) / ROW_HEIGHT));
        footer = top + 56 + rowCount * ROW_HEIGHT;
        filter = control(t("faults_only"), b -> {
            faultsOnly = !faultsOnly;
            page = 0;
            confirming = false;
            updateRows();
        }, left + 8, top + 29, 106);
        previous = control(Component.literal("<"), b -> turnPage(-1), left + panelWidth - 58, top + 29, 22);
        next = control(Component.literal(">"), b -> turnPage(1), left + panelWidth - 30, top + 29, 22);
        rows.clear();
        for (int i = 0; i < rowCount; i++) {
            int row = i;
            var select = control(Component.empty(), b -> {
                var member = at(row);
                if (member == null) return;
                selected = member.endpoint();
                confirming = false;
                feedback = null;
                updateRows();
            }, left + 8, rowY(i), coordinateWidth());
            var locate = control(t("locate"), b -> locateMember(row),
                    left + panelWidth - LOCATE_WIDTH - 8, rowY(i), LOCATE_WIDTH);
            rows.add(new MemberRow(select, locate));
        }
        remove = control(t("remove"), b -> removeSelected(), left + 8, footer + 5, 118);
        control(t("back"), b -> onClose(), left + panelWidth - 92, footer + 5, 84);
        updateRows();
        AutoUiClient.requestMembers(null, null, kind);
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void onClose() { minecraft.setScreen(parent); }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        // This screen draws its own opaque background.
    }

    @Override
    public void tick() {
        if (++ticks % 20 == 0) AutoUiClient.requestMembers(null, null, kind);
        var latest = LiveLineNetwork.memberDetails(kind);
        if (latest != lastSeen) {
            lastSeen = latest;
            if (latest == null || details != null && !Objects.equals(details.lineId(), latest.lineId())) {
                selected = null;
                confirming = false;
                page = 0;
                requestTick = -1;
                feedback = null;
            }
            details = latest;
            if (details != null && details.edit() != MemberEdit.NONE) {
                requestTick = -1;
                feedback = t("edit." + details.edit().name().toLowerCase(Locale.ROOT));
            }
            if (details == null || details.members().stream().noneMatch(m -> m.endpoint().equals(selected))) {
                selected = null;
                confirming = false;
            }
            updateRows();
        }
        if (requestTick >= 0 && ticks - requestTick >= 60) {
            requestTick = -1;
            feedback = t("no_response");
            updateRows();
        }
    }

    private void turnPage(int delta) {
        page += delta;
        confirming = false;
        updateRows();
    }

    private int rowY(int row) { return top + 55 + row * ROW_HEIGHT; }
    private int coordinateWidth() { return (panelWidth - LOCATE_WIDTH - 22) / 2; }

    private GroupMember at(int row) {
        int index = page * rowCount + row;
        return index < filtered.size() ? filtered.get(index) : null;
    }

    private int pageCount() { return Math.max(1, (filtered.size() + rowCount - 1) / rowCount); }

    private void updateRows() {
        filtered = details == null ? List.of() : details.members().stream()
                .filter(m -> !faultsOnly || m.availability().fault()).toList();
        page = Math.clamp(page, 0, pageCount() - 1);
        filter.setMessage(t(faultsOnly ? "show_all" : "faults_only"));
        previous.active = page > 0;
        next.active = page + 1 < pageCount();
        boolean canRemove = false;
        for (int i = 0; i < rowCount; i++) {
            var row = rows.get(i);
            var member = at(i);
            row.select().visible = row.locate().visible = member != null;
            if (member != null) {
                var endpoint = member.endpoint();
                var pos = endpoint.pos();
                boolean active = endpoint.equals(selected);
                row.select().setMessage(Component.literal((active ? "> " : "") + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()));
                if (active && !member.primary()) canRemove = true;
            }
        }
        if (!canRemove) confirming = false;
        remove.setMessage(t(confirming ? "confirm_remove" : "remove"));
        remove.active = canRemove && currentDetails() && !details.pending() && requestTick < 0;
    }

    private boolean currentDetails() {
        var current = LiveLineNetwork.snapshot();
        return details != null && current != null && current.lineId() != null && current.lineId().equals(details.lineId());
    }

    private void locateMember(int row) {
        var member = at(row);
        if (member == null || !currentDetails()) return;
        var highlight = member.availability().fault() ? HighlightTarget.Kind.FAULT : switch (kind) {
            case SOURCE -> HighlightTarget.Kind.SOURCE;
            case MACHINE -> HighlightTarget.Kind.MACHINE;
            case TARGET -> HighlightTarget.Kind.TARGET;
        };
        AutoUiClient.locateBlocks(List.of(new DeviceLocation(member.endpoint().pos(), highlight, memberLabel(kind))));
    }

    private void removeSelected() {
        if (!currentDetails()) {
            confirming = false;
            updateRows();
            return;
        }
        if (!confirming) {
            confirming = true;
        } else {
            confirming = false;
            requestTick = ticks;
            feedback = null;
            AutoUiClient.requestMembers(selected, details.lineId(), kind);
        }
        updateRows();
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(graphics, font);
        p.rect(0, 0, width, height, theme.get(BACKGROUND));
        p.frame(left, top, panelWidth, footer - top + 53, 6, theme.get(LINE), theme.get(PANEL));
        p.text(getTitle(), left + 8, top + 8, theme.get(TEXT), true);
        var counter = Component.literal((page + 1) + " / " + pageCount());
        p.text(counter, left + panelWidth - 68 - p.width(counter, false), top + 35, theme.get(MUTED), false);
        if (details == null || filtered.isEmpty()) {
            String empty = switch (kind) {
                case SOURCE -> "empty";
                case MACHINE -> "machine_empty";
                case TARGET -> "target_empty";
            };
            p.text(t(details == null ? "loading" : faultsOnly ? "no_faults" : empty), left + 8, rowY(0) + 5, theme.get(MUTED), false);
        }
        int statusX = left + coordinateWidth() + 16, statusWidth = panelWidth - LOCATE_WIDTH - 16 - (statusX - left);
        var snapshot = LiveLineNetwork.snapshot();
        String primaryLabel = switch (kind) {
            case SOURCE -> "primary";
            case MACHINE -> "machine_primary";
            case TARGET -> "target_primary";
        };
        for (int i = 0; i < rowCount; i++) {
            var member = at(i);
            if (member == null) break;
            var side = Component.translatable("autoui.live.side." + member.endpoint().side().getName());
            Component faces = side;
            if (kind == GroupKind.MACHINE && snapshot != null && Objects.equals(details.lineId(), snapshot.lineId())
                    && snapshot.binding().inputSide() == member.endpoint().side()) {
                faces = t("machine_faces", side, Component.translatable("autoui.live.side." + snapshot.binding().outputSide().getName()));
            }
            var state = t("state." + member.availability().name().toLowerCase(Locale.ROOT));
            p.textLine(state, statusX, rowY(i) + 1, statusWidth, theme.get(member.availability().fault() ? ALERT : TEXT), true);
            p.textLine(member.primary() ? t(primaryLabel, faces) : faces,
                    statusX, rowY(i) + 11, statusWidth, theme.get(MUTED), false);
        }
        var message = requestTick >= 0 ? t("loading") : feedback != null ? feedback
                : details != null && details.pending() ? t("edit.pending") : null;
        if (message != null) p.paragraph(message, left + 8, footer + 30, panelWidth - 16, theme.get(MUTED));
        super.render(graphics, mouseX, mouseY, delta);
    }

    private static Component t(String key, Object... args) {
        return Component.translatable("autoui.live.members." + key, args);
    }

    private Button control(Component label, Button.OnPress action, int x, int y, int width) {
        return addRenderableWidget(new Button(x, y, width, 20, label, action, Supplier::get) {
            @Override
            protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
                var p = new UiPainter(graphics, font);
                boolean highlighted = active && isHoveredOrFocused();
                var color = active ? highlighted ? ACCENT : TEXT : MUTED;
                int x = getX(), y = getY(), width = getWidth();
                p.frame(x, y, width, getHeight(), 4, theme.get(highlighted ? ACCENT : LINE),
                        theme.get(highlighted ? HOVER : SURFACE));
                int leading = Math.max(4, (width - p.width(getMessage(), true)) / 2);
                p.textLine(getMessage(), x + leading, y + 5, width - leading - 4, theme.get(color), true);
            }
        });
    }
}
