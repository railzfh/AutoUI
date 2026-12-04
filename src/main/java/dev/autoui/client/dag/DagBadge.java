package dev.autoui.client.dag;

import dev.autoui.client.UiTheme.Color;
import dev.autoui.client.dag.DagLayout.Rect;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.PeerView;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.client.UiTheme.Color.*;

record DagBadge(Kind kind, Rect box, String label, Color tone) {
    static final int STEP = 13;

    enum Kind { HANDOFF, ARRAY }

    static int rows(NodeView node) {
        return (node.handoff() ? 1 : 0) + (node.members().size() > 1 ? 1 : 0);
    }

    static List<DagBadge> layout(NodeView node, Rect body, int columnWidth) {
        if (rows(node) == 0) return List.of();
        var badges = new ArrayList<DagBadge>(2);
        int width = Math.clamp(columnWidth - 3, 1, 27);
        int left = body.x() + Math.floorDiv(body.width() - width, 2);
        int top = body.bottom() + 1;
        if (node.handoff()) {
            var peers = node.peers();
            boolean up = peers.stream().anyMatch(peer -> !"DOWNSTREAM".equals(peer.direction()));
            boolean down = peers.stream().anyMatch(peer -> !"UPSTREAM".equals(peer.direction()));
            String direction = up && down ? "BIDIRECTIONAL" : up ? "UPSTREAM" : down ? "DOWNSTREAM" : "";
            var tone = peers.stream().anyMatch(peer -> peerTone(peer) == ALERT) ? ALERT
                    : peers.stream().anyMatch(peer -> peerTone(peer) == ITEM) ? ITEM
                    : peers.isEmpty() ? MUTED : ACCENT;
            badges.add(new DagBadge(Kind.HANDOFF, new Rect(left, top, width, STEP - 1), arrow(direction) + peers.size(), tone));
            top += STEP;
        }
        if (node.members().size() > 1) {
            long healthy = node.members().stream().filter(DagBadge::healthy).count();
            badges.add(new DagBadge(Kind.ARRAY, new Rect(left, top, width, STEP - 1), "\u00d7" + node.members().size(),
                    healthy == node.members().size() ? NUMBER : healthy == 0 ? ALERT : ENERGY));
        }
        return List.copyOf(badges);
    }

    static String arrow(String direction) {
        return switch (direction) {
            case "UPSTREAM" -> "\u2190";
            case "DOWNSTREAM" -> "\u2192";
            case "BIDIRECTIONAL" -> "\u2194";
            default -> "";
        };
    }

    static Color peerTone(PeerView peer) {
        return switch (peer.state()) {
            case "RUNNING" -> ACCENT;
            case "PAUSED" -> ITEM;
            default -> ALERT;
        };
    }

    static boolean healthy(MemberView member) {
        return "healthy".equalsIgnoreCase(member.status()) || "active".equalsIgnoreCase(member.status());
    }

    static boolean lost(MemberView member) { return "lost".equalsIgnoreCase(member.status()); }

    static boolean primaryLost(NodeView node) {
        return node != null && node.members().stream().anyMatch(member -> member.id() == 0 && lost(member));
    }

    boolean warning() { return tone == ALERT || tone == ITEM || tone == ENERGY; }
}
