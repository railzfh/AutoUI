package dev.autoui.client;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Node;
import dev.autoui.canvas.CanvasModel.Status;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.GroupReading;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaSnapshot.Link;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.client.FactoryScreen.HEADER;
import static dev.autoui.client.FactoryScreen.alpha;
import static dev.autoui.client.FactoryScreen.group;
import static dev.autoui.client.FactoryScreen.id;
import static dev.autoui.client.FactoryScreen.inside;
import static dev.autoui.client.FactoryScreen.tr;
import static dev.autoui.client.UiTheme.Color.*;

final class CanvasInspector {
    private static final int LOCATE_WIDTH = 82, CONTROL_HEIGHT = 22;
    private final FactoryScreen screen;

    record Panel(int edge, int screenWidth, int bottom) {
        int x() { return edge + 14; }
        int width() { return screenWidth - edge - 28; }
    }

    private record Control(int x, int y, int width, Component label, Runnable action, boolean active, UiTheme.Color color) {
        Control(int x, int y, int width, Component label, Runnable action, boolean active) {
            this(x, y, width, label, action, active, ACCENT);
        }
    }

    CanvasInspector(FactoryScreen screen) { this.screen = screen; }

    int drawController(UiPainter p, int x, int y, int width, Snapshot snapshot, double mx, double my) {
        p.textLine(ControllerUi.status(snapshot), x + 3, y, width - 6,
                c(snapshot != null && snapshot.controllerAvailable() ? ACCENT : MUTED), true);
        p.textLine(ControllerUi.position(snapshot), x + 3, y + 13, width - 6, c(TEXT), false);
        screen.button(p, x, y + 28, width, CONTROL_HEIGHT, ControllerUi.resume(snapshot),
                c(ControllerUi.canToggle(snapshot) ? ACCENT : MUTED), mx, my);
        if (snapshot != null && snapshot.controllerPos() != null) {
            screen.button(p, x, y + 54, width, CONTROL_HEIGHT, ControllerUi.text("locate"), c(ACCENT), mx, my);
        }
        return y + 84;
    }

    boolean clickController(int x, int y, int width, Snapshot snapshot, double mx, double my) {
        if (inside(mx, my, x, y + 28, width, CONTROL_HEIGHT)) {
            ControllerUi.toggle(snapshot);
            if (ControllerUi.needsController(snapshot)) screen.hint(ControllerUi.required());
            return true;
        }
        if (snapshot == null || snapshot.controllerPos() == null || !inside(mx, my, x, y + 54, width, CONTROL_HEIGHT)) return false;
        ControllerUi.locate(snapshot);
        return true;
    }

    void draw(UiPainter p, Panel panel, Node node, boolean live, Snapshot snapshot, double mx, double my) {
        int x = panel.x(), width = panel.width();
        p.rect(panel.edge(), HEADER, panel.screenWidth() - panel.edge(), panel.bottom() - HEADER, c(PANEL));
        p.rect(panel.edge(), HEADER, 1, panel.bottom() - HEADER, c(LINE));
        p.text(tr("inspector.title"), x, HEADER + 15, c(TEXT), true);
        if (live) {
            var timing = snapshot == null ? null : snapshot.timing();
            p.textLine(LineTimingText.summary(timing), x, HEADER + 31, width,
                    c(timing != null && timing.sampled() ? TEXT : MUTED), false);
        }
        if (node == null) {
            p.paragraph(tr("inspector.empty"), x, HEADER + (live ? 47 : 41), width, c(MUTED));
            return;
        }
        if (live) {
            var link = MediaUi.link(snapshot, node.kind());
            if (link != null) drawMedia(p, panel, node, link);
            else drawItem(p, panel, node, snapshot);
            for (var control : controls(panel, node, snapshot)) {
                screen.button(p, x + control.x(), control.y(), control.width(), CONTROL_HEIGHT, control.label(),
                        c(control.active() ? control.color() : MUTED), mx, my);
            }
        } else {
            drawDemo(p, panel, node);
            screen.button(p, x, panel.bottom() - 31, width, CONTROL_HEIGHT, tr("inspector.remove"), c(MUTED), mx, my);
        }
    }

    boolean click(Panel panel, Node node, boolean live, Snapshot snapshot, double x, double y) {
        if (node == null) return false;
        if (!live) {
            if (!inside(x, y, panel.x(), panel.bottom() - 31, panel.width(), CONTROL_HEIGHT)) return false;
            screen.deleteSelection();
            return true;
        }
        for (var control : controls(panel, node, snapshot)) {
            if (inside(x, y, panel.x() + control.x(), control.y(), control.width(), CONTROL_HEIGHT)) {
                if (control.active()) control.action().run();
                else if (node.kind() == Kind.FOUNDRY) screen.hint(tr("live.side_edit_pending"));
                return true;
            }
        }
        return false;
    }

    private void drawMedia(UiPainter p, Panel panel, Node node, Link link) {
        int x = panel.x(), width = panel.width();
        var port = MediaUi.port(link, node.kind());
        var tone = MediaUi.color(link.kind());
        p.textLine(screen.nodeName(node), x, HEADER + 43, width, c(tone), true);
        p.textLine(MediaUi.blockName(port), x, HEADER + 59, width, c(TEXT), false);
        p.textLine(MediaUi.location(port), x, HEADER + 75, width, c(MUTED), false);
        p.rect(x, HEADER + 91, width, 1, c(LINE));
        p.text(tr("inspector.diagnostic"), x, HEADER + 104, c(link.fault() ? ALERT : tone), true);
        int y = p.paragraph(MediaUi.status(link), x, HEADER + 120, width, c(TEXT));
        if (!link.running() && port.availability().fault() && link.lost() == 0) {
            y = p.paragraph(MediaUi.availability(port), x, y, width, c(ALERT));
        }
        p.textLine(MediaUi.rate(link), x, y + 4, width, c(tone), true);
        y += 24;
        if (port.hasStorage()) {
            y = screen.meter(p, x, y, width, Component.literal(link.kind().unit()), port.amount(), port.capacity(), tone, false);
        } else {
            p.textLine(MediaUi.text("storage_unknown"), x, y, width, c(MUTED), false);
            y += 20;
        }
        if (link.kind() == MediaKind.FLUID) {
            p.textLine(MediaUi.text("filter"), x, y + 6, width, c(TEXT), true);
            p.textLine(link.filter() == null ? MediaUi.text("filter_any") : Component.literal(link.filter().rule()),
                    x, y + 21, width, c(MUTED), false);
        }
    }

    private void drawItem(UiPainter p, Panel panel, Node node, Snapshot snapshot) {
        int x = panel.x(), width = panel.width(), bottom = panel.bottom();
        var kind = FactoryScreen.groupKind(node);
        if (kind == GroupKind.MACHINE) screen.drawMachineTitle(p, x, HEADER + 43, width);
        else p.textLine(screen.nodeName(node), x, HEADER + 43, width, c(TEXT), true);
        var pos = screen.livePosition(node);
        p.paragraph(pos == null ? tr("live.unbound") : tr("live.machine_position", pos.getX(), pos.getY(), pos.getZ()),
                x, HEADER + 63, width, c(MUTED));
        p.rect(x, HEADER + 84, width, 1, c(LINE));
        p.text(tr("inspector.diagnostic"), x, HEADER + 99, screen.nodeColor(node), true);
        int end = p.paragraph(itemDiagnostic(node, snapshot), x, HEADER + 119, width, c(TEXT));
        var reading = screen.groupReading(node);
        if (kind == GroupKind.MACHINE && reading != null && reading.lastFault() != null) {
            end = p.paragraph(groupFaultMessage(reading), x, end + 5, width, c(ALERT));
        }
        end = screen.drawRates(p, node.kind(), x, end + 6, width);
        end = screen.drawTelemetry(p, node, x, end + 6, width, false);
        if (reading != null && reading.members() > 0) {
            int limit = bottom - switch (kind) {
                case SOURCE -> 144;
                case MACHINE -> 94;
                case TARGET -> 65;
            };
            if (kind != GroupKind.MACHINE && reading.lastFault() != null && end + 20 < limit) {
                var warning = groupFaultMessage(reading);
                if (end + 39 < limit) end = p.paragraph(warning, x, end + 9, width, c(ALERT));
                else {
                    p.textLine(warning, x, end + 6, width, c(ALERT), false);
                    end += 16;
                }
            }
            if (end + 45 < limit) {
                String hint = switch (kind) {
                    case SOURCE -> "live.group_hint";
                    case MACHINE -> "live.machine_group_hint";
                    case TARGET -> "live.target_group_hint";
                };
                p.paragraph(tr(hint, AutoUiClient.groupKey(kind)), x, end + 8, width, c(MUTED));
            }
        }
        if (snapshot != null && node.kind() == Kind.SOURCE) {
            var filter = snapshot.filter();
            p.text(tr("live.filter.summary", tr("live.filter." + id(filter.mode())), filter.rules().size()),
                    x, bottom - 144, c(TEXT), true);
            var shown = filter.toRuleStrings().stream().limit(2).toList();
            p.textLine(shown.isEmpty() ? tr("live.filter.no_rules")
                            : Component.literal(String.join(", ", shown) + (filter.rules().size() > 2 ? " \u2026" : "")),
                    x, bottom - 130, width, c(MUTED), false);
        }
        if (node.kind() == Kind.RULE && snapshot != null && snapshot.relay() != null && end + 54 < bottom - 95) {
            p.paragraph(tr("live.relay_hint"), x, end + 12, width, c(MUTED));
        }
    }

    private void drawDemo(UiPainter p, Panel panel, Node node) {
        int x = panel.x(), width = panel.width();
        int state = screen.nodeColor(node), accent = screen.kindColor(node.kind()), cardY = HEADER + 36;
        p.frame(x, cardY, width, 70, 7, c(LINE), c(SURFACE));
        p.round(x + 10, cardY + 12, 28, 28, 6, alpha(accent, 40));
        screen.icon(p, node.kind(), x + 16, cardY + 18, accent);
        p.textLine(screen.nodeName(node), x + 46, cardY + 16, width - 54, c(TEXT), true);
        p.text(tr("group." + group(node.kind())), x + 46, cardY + 33, c(MUTED), false);
        p.dot(x + 15, cardY + 54, 3, state);
        p.text(tr("state." + id(node.status())), x + 24, cardY + 49, state, true);

        int y = cardY + 86;
        p.text(tr("inspector.readings"), x, y, c(MUTED), true);
        if (node.sample() && node.kind() != Kind.RULE) {
            p.text(tr("metric." + id(node.kind())), x, y + 19, c(TEXT), false);
            var value = Component.literal(node.level() + "%");
            p.text(value, x + width - p.width(value, true), y + 19, state, true);
            p.round(x, y + 37, width, 5, 2, c(TRACK));
            p.round(x, y + 37, node.level() * width / 100, 5, 2, state);
        } else p.text(tr(node.sample() ? "demo.rule.reading" : "inspector.no_data"), x, y + 19, c(TEXT), false);

        int diagnostic = y + 53;
        p.frame(x, diagnostic, width, 72, 7, node.status() == Status.BLOCKED ? state : c(LINE), c(CANVAS));
        p.text(tr("inspector.diagnostic"), x + 10, diagnostic + 10, state, true);
        p.paragraph(tr(node.sample() ? "demo." + id(node.kind()) + ".detail" : "inspector.unbound"),
                x + 10, diagnostic + 29, width - 20, c(MUTED));
        y = diagnostic + 88;
        p.text(tr("inspector.ports"), x, y, c(MUTED), true);
        for (var port : node.kind().ports()) {
            y += 19;
            if (y > panel.bottom() - 36) break;
            p.rect(x, y + 14, width, 1, c(LINE));
            p.dot(x + 3, y + 4, 2, screen.typeColor(port.type()));
            p.text(tr("port." + port.id()), x + 13, y, c(TEXT), false);
            var direction = tr(port.output() ? "inspector.output" : "inspector.input");
            p.text(direction, x + width - p.width(direction, false), y, c(MUTED), false);
        }
    }

    private List<Control> controls(Panel panel, Node node, Snapshot snapshot) {
        if (snapshot == null || snapshot.selection() == null) return List.of();
        int width = panel.width(), bottom = panel.bottom(), half = (width - 6) / 2;
        var controls = new ArrayList<Control>();
        if (screen.livePosition(node) != null) {
            controls.add(new Control(width - LOCATE_WIDTH, HEADER + 8, LOCATE_WIDTH, tr("live.locate"),
                    () -> screen.locateNode(node), true));
        }
        var link = MediaUi.link(snapshot, node.kind());
        if (link != null) {
            boolean fluid = link.kind() == MediaKind.FLUID, active = AutoUiClient.hasMedia();
            int y = bottom - (fluid ? 91 : 35);
            controls.add(new Control(0, y, half, MediaUi.runLabel(link),
                    () -> mediaEdit(snapshot, link, link.running() ? MediaAction.STOP : MediaAction.START),
                    active && link.complete(), MediaUi.color(link.kind())));
            controls.add(new Control(width - half, y, half, MediaUi.text("unbind"),
                    () -> mediaEdit(snapshot, link, MediaAction.CLEAR), active && link.configured(), ALERT));
            if (fluid) {
                controls.add(new Control(0, bottom - 63, width, MediaUi.text("set_held_filter"),
                        () -> mediaEdit(snapshot, link, MediaAction.SET_HELD_FILTER), active));
                controls.add(new Control(0, bottom - 35, width, MediaUi.text("clear_filter"),
                        () -> mediaEdit(snapshot, link, MediaAction.CLEAR_FILTER), active && link.filter() != null));
            }
            return controls;
        }
        if (node.kind() == Kind.FOUNDRY) {
            var binding = snapshot.binding();
            boolean editable = snapshot.pending() == 0;
            controls.add(new Control(0, bottom - 91, width,
                    tr("live.machine_input_face", tr("live.side." + binding.inputSide().getName())),
                    () -> screen.send(Action.CYCLE_MACHINE_INPUT_SIDE), editable));
            controls.add(new Control(0, bottom - 63, width,
                    tr("live.machine_output_face", tr("live.side." + binding.outputSide().getName())),
                    () -> screen.send(Action.CYCLE_MACHINE_OUTPUT_SIDE), editable));
        } else if (node.kind() == Kind.SOURCE) {
            controls.add(new Control(0, bottom - 114, width, tr("live.filter.toggle"), () -> screen.send(Action.FILTER_TOGGLE_MODE), true));
            controls.add(new Control(0, bottom - 88, half, tr("live.filter.held_item"), () -> screen.send(Action.FILTER_ADD_HELD_ITEM), true));
            controls.add(new Control(width - half, bottom - 88, half, tr("live.filter.held_mod"),
                    () -> screen.send(Action.FILTER_ADD_HELD_MOD), true));
            controls.add(new Control(0, bottom - 62, width, tr("live.filter.clear"), () -> screen.send(Action.FILTER_CLEAR), true));
        } else if (node.kind() == Kind.STORAGE && snapshot.target() != null) {
            controls.add(new Control(0, bottom - 63, width, tr("live.distribution.mode", tr("live.distribution." + id(snapshot.distribution()))),
                    () -> screen.send(Action.CYCLE_TARGET_DISTRIBUTION), true));
        }
        var kind = FactoryScreen.groupKind(node);
        if (kind != null) {
            int faultWidth = Math.min(72, width / 2), membersWidth = width - faultWidth - 6;
            var fault = screen.groupFaultLocation(kind);
            boolean members = snapshot.group(kind).members() > 0 && AutoUiClient.hasMemberInspector();
            if (members) {
                controls.add(new Control(0, bottom - 35, fault == null ? width : membersWidth,
                        GroupMembersScreen.title(kind), () -> screen.openMembers(kind), true));
            }
            if (fault != null) {
                controls.add(new Control(members ? width - faultWidth : 0, bottom - 35, members ? faultWidth : width,
                        tr("live.locate_fault"), () -> screen.locate(fault), true));
            }
        }
        if (node.kind() == Kind.RULE && snapshot.relay() != null) {
            var relay = snapshot.relay();
            boolean atMost = relay.compare() == ControlCompare.AT_MOST;
            controls.add(new Control(0, bottom - 95, width, tr(atMost ? "live.relay_compare.at_most" : "live.relay_compare.at_least", relay.threshold()),
                    () -> screen.send(atMost ? Action.CONTROL_AT_LEAST : Action.CONTROL_AT_MOST), true, NUMBER));
            controls.add(new Control(0, bottom - 65, half, Component.literal("\u2212"),
                    () -> screen.send(Action.LOWER_THRESHOLD), relay.threshold() > 1, SIGNAL));
            controls.add(new Control(width - half, bottom - 65, half, Component.literal("+"),
                    () -> screen.send(Action.RAISE_THRESHOLD), relay.threshold() < relay.maxThreshold(), SIGNAL));
            controls.add(new Control(0, bottom - 35, width, tr("live.disarm_relay"), () -> screen.send(Action.DISARM_RELAY), true, ALERT));
        }
        return controls;
    }

    private static void mediaEdit(Snapshot snapshot, Link link, MediaAction action) {
        AutoUiClient.sendMedia(link.kind(), action, snapshot.lineId());
    }

    private static Component groupFaultMessage(GroupReading group) {
        var pos = group.lastFault();
        return tr("live.group_fault", pos.getX(), pos.getY(), pos.getZ(), tr("live.device.short." + id(group.fault())));
    }

    private Component itemDiagnostic(Node node, Snapshot snapshot) {
        if (snapshot == null) return tr("live.status.connecting");
        var availability = screen.availability(node);
        if (availability.fault()) return tr("live.device.detail." + id(availability));
        if (node.kind() == Kind.RULE && snapshot.relay() != null) {
            var relay = snapshot.relay();
            String op = LiveLineScreen.compareSymbol(relay.compare());
            if (relay.source() == ControlSource.NONE) return tr("live.relay_detail.unwired", op, relay.threshold());
            var label = LiveLineScreen.controlSourceName(relay.source());
            if (!relay.hasReading()) return tr("live.relay_detail.unknown", label, op, relay.threshold());
            return tr("live.relay_detail.active", label, LiveLineScreen.relaySlots(relay), op, relay.threshold(), relay.powered() ? 15 : 0);
        }
        var result = screen.liveResult(node);
        if (node.kind() == Kind.FOUNDRY && snapshot.route() != Route.FURNACE) return tr("live.furnace_bypassed");
        if (node.kind() == Kind.STORAGE && snapshot.route() == Route.FURNACE
                && result.status() == dev.autoui.logistics.LiveLineNetwork.Status.EMPTY) return tr("live.no_product");
        return tr("live.status." + id(result.status()), result.moved());
    }

    private int c(UiTheme.Color color) { return screen.c(color); }
}
