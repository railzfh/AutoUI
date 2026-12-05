package dev.autoui.client.highlight;

import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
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
        var locations = new ArrayList<NamedPosition>(members.size());
        for (var member : members) {
            var label = node.members().size() > 1 || memberId >= 0
                    ? nodeLabel.copy().append(" / ").append(member.id() == 0
                            ? Component.translatable("autoui.dag.array.primary") : Component.literal("#" + member.id()))
                    : nodeLabel;
            var pin = markFor(member, dimension.toString(), cached);
            var kind = member.deviceId() != null ? null : member.id() == 0 && !member.lost() ? primaryKind
                    : "healthy".equals(member.status()) ? HighlightTarget.Kind.MACHINE : HighlightTarget.Kind.FAULT;
            locations.add(new NamedPosition(member.pos(), label, pin, kind));
        }
        finish(client, Source.CONSOLE, locations);
    }

    public static void locateBlock(Minecraft client, BlockPos pos, HighlightTarget.Kind kind, Component label) {
        finish(client, Source.CONSOLE, List.of(new NamedPosition(pos, label, null, kind)));
    }

    public static void locateDevice(Minecraft client, Source source, WorldDeviceMark mark, Component label) {
        finish(client, source, List.of(new NamedPosition(mark.pos(), label, mark, null)));
    }

    /** A fresh peer diagnostic carries a server-authorized coordinate, but no UUID on v24. */
    public static void locatePeer(Minecraft client, String peerLine, int node, int member, BlockPos pos, Component label) {
        var marks = RegistrarClient.locateMarks(peerLine, node, member);
        var mark = marks.stream().filter(m -> m.pos().equals(pos)).findFirst().orElse(null);
        finish(client, Source.CONSOLE, List.of(new NamedPosition(pos, label, mark, marks.isEmpty() ? HighlightTarget.Kind.FAULT : null)));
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

    private static void finish(Minecraft client, Source source, List<NamedPosition> locations) {
        var player = client.player;
        var origin = player.position();
        var camera = client.gameRenderer.getMainCamera().getPosition();
        var dimension = client.level.dimension().location();
        double renderBlocks = client.gameRenderer.getRenderDistance();
        var pins = new ArrayList<WorldDeviceMark>();
        Component single = null;
        int remote = 0;
        for (var target : locations) {
            var pos = target.pos();
            boolean authorized = target.mark() != null || target.legacy() != null;
            var direction = locateOrGuide(origin, camera, pos, renderBlocks, authorized && client.level.isLoaded(pos), () -> {
                if (target.mark() != null) pins.add(target.mark());
                else WorldHighlighter.locate(dimension, pos, target.legacy(), target.label().getString());
            });
            var detail = feedback(pos, target.label(), direction);
            single = detail.actionBar();
            if (detail.chat() != null) {
                player.displayClientMessage(detail.chat(), false);
                remote++;
            }
        }
        if (!pins.isEmpty()) WorldHighlighter.locateDevices(source, pins);
        var summary = locations.size() == 1 ? single : remote == 0
                ? Component.translatable("autoui.locate.group", locations.size())
                : Component.translatable("autoui.locate.group_remote", locations.size(), remote);
        player.displayClientMessage(summary, true);
        client.setScreen(null);
    }

    record Feedback(Component actionBar, Component chat) {}

    static Feedback feedback(BlockPos pos, Component label, Bearing direction) {
        if (direction == null) {
            return new Feedback(Component.translatable("autoui.live.located", label, pos.getX(), pos.getY(), pos.getZ()), null);
        }
        var bearing = direction.text();
        return new Feedback(bearing, Component.translatable("autoui.locate.remote", label, bearing));
    }

    static Bearing locateOrGuide(Vec3 origin, Vec3 camera, BlockPos pos, double range, boolean eligible, Runnable pin) {
        var guide = bearing(origin, camera, pos, range, eligible);
        if (guide == null) pin.run();
        return guide;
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

    private record NamedPosition(BlockPos pos, Component label, WorldDeviceMark mark, HighlightTarget.Kind legacy) {}
}
