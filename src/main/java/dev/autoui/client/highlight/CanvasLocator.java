package dev.autoui.client.highlight;

import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

public final class CanvasLocator {
    private static final String[] COMPASS = {"north", "northeast", "east", "southeast",
            "south", "southwest", "west", "northwest"};

    private CanvasLocator() {}

    public static void locateNode(Minecraft client, String line, NodeView node, int memberId,
                                  HighlightTarget.Kind primaryKind, Component nodeLabel) {
        var members = membersFor(node, memberId);
        if (members.isEmpty()) return;
        var dimension = client.level.dimension().location();
        var cached = members.stream().anyMatch(member -> member.deviceId() != null)
                ? RegistrarClient.locateMarks(line, node.id(), memberId) : List.<WorldDeviceMark>of();
        var pins = new ArrayList<WorldDeviceMark>(members.size());
        var locations = new ArrayList<NamedPosition>(members.size());
        for (var member : members) {
            var label = node.members().size() > 1 || memberId >= 0
                    ? nodeLabel.copy().append(" / ").append(member.id() == 0
                            ? Component.translatable("autoui.dag.array.primary") : Component.literal("#" + member.id()))
                    : nodeLabel;
            var pin = markFor(member, dimension.toString(), cached);
            if (pin != null) pins.add(pin);
            else if (member.deviceId() == null) {
                var kind = memberId == -1 && member.id() == 0 && !member.lost() ? primaryKind
                        : "healthy".equals(member.status()) ? HighlightTarget.Kind.MACHINE : HighlightTarget.Kind.FAULT;
                WorldHighlighter.locate(dimension, member.pos(), kind, label.getString());
            }
            locations.add(new NamedPosition(member.pos(), label, pin != null || member.deviceId() == null));
        }
        if (!pins.isEmpty()) WorldHighlighter.locateDevices(pins);
        finish(client, locations);
    }

    public static void locateBlock(Minecraft client, BlockPos pos, HighlightTarget.Kind kind, Component label) {
        WorldHighlighter.locate(client.level.dimension().location(), pos, kind, label.getString());
        finish(client, List.of(new NamedPosition(pos, label, true)));
    }

    static List<MemberView> membersFor(NodeView node, int memberId) {
        var members = node.members().isEmpty() && node.pos() != null
                ? List.of(new MemberView(0, node.pos(), "unknown")) : node.members();
        return members.stream().filter(member -> member.pos() != null && (memberId == -1 || member.id() == memberId)).toList();
    }

    static WorldDeviceMark markFor(MemberView member, String dimension, List<WorldDeviceMark> cached) {
        if (member.deviceId() == null) return null;
        var id = member.deviceId().toString();
        // The registry authorizes geometry; the confirmed DAG keeps its old or absent rows from becoming pins.
        return cached.stream().filter(mark -> id.equals(mark.id()) && dimension.equals(mark.dimension())
                        && member.pos().equals(mark.pos()) && member.frontFace() == mark.front() && member.lost() == mark.lost())
                .map(mark -> new WorldDeviceMark(mark.id(), mark.dimension(), mark.pos(), mark.front(), mark.rgb(), mark.lost(), false))
                .findFirst().orElse(null);
    }

    private static void finish(Minecraft client, List<NamedPosition> locations) {
        var player = client.player;
        var origin = player.position();
        var camera = client.gameRenderer.getMainCamera().getPosition();
        double renderBlocks = client.gameRenderer.getRenderDistance();
        Component single = null;
        int remote = 0;
        for (var target : locations) {
            var pos = target.pos();
            var direction = bearing(origin, camera, pos, renderBlocks, target.pinned() && client.level.isLoaded(pos));
            if (direction == null) {
                single = Component.translatable("autoui.live.located", target.label(), pos.getX(), pos.getY(), pos.getZ());
            } else {
                var bearing = direction.text();
                player.displayClientMessage(Component.translatable("autoui.locate.remote",
                        target.label(), bearing, pos.getX(), pos.getY(), pos.getZ()), false);
                single = bearing;
                remote++;
            }
        }
        var summary = locations.size() == 1 ? single : remote == 0
                ? Component.translatable("autoui.locate.group", locations.size())
                : Component.translatable("autoui.locate.group_remote", locations.size(), remote);
        player.displayClientMessage(summary, true);
        client.setScreen(null);
    }

    static Bearing bearing(Vec3 origin, Vec3 camera, BlockPos target, double renderBlocks, boolean loaded) {
        var center = Vec3.atCenterOf(target);
        if (loaded && renderBlocks > 0 && camera.distanceToSqr(center) <= renderBlocks * renderBlocks) return null;
        var delta = center.subtract(origin);
        String direction;
        if (Math.hypot(delta.x, delta.z) < 1.0) {
            direction = delta.y >= 1.0 ? "up" : delta.y <= -1.0 ? "down" : "here";
        } else {
            direction = COMPASS[Math.floorMod((int) Math.round(Math.atan2(delta.x, -delta.z) / (Math.PI / 4)), 8)];
        }
        return new Bearing(direction, Math.round(delta.length()));
    }

    record Bearing(String direction, long blocks) {
        Component text() {
            var key = "up".equals(direction) || "down".equals(direction) ? "gui." : "autoui.locate.direction.";
            return Component.translatable("autoui.locate.bearing", Component.translatable(key + direction), blocks);
        }
    }

    private record NamedPosition(BlockPos pos, Component label, boolean pinned) {}
}
