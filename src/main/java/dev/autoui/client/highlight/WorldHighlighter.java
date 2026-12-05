package dev.autoui.client.highlight;

import dev.autoui.AutoUi;
import dev.autoui.client.registrar.RegistrarClient;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.ControllerAccess.HostRef;
import dev.autoui.logistics.FactoryController;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;

import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class WorldHighlighter {
    private static final double LEGACY_REACH_RADIUS = 2.5;
    private static final HighlightManager LEGACY = new HighlightManager(Util::getMillis);
    private static final Map<Source, DeviceHighlights> DEVICES = Map.of(
            Source.CONSOLE, new DeviceHighlights(Util::getMillis), Source.WAND, new DeviceHighlights(Util::getMillis));

    private static ClientLevel lastLevel;
    private static WorldHighlightBatch batch;
    private static ControllerMark controllerMark;
    private static HostToken legacyHost;

    private record ControllerMark(HostRef ref, FactoryController.Entity entity, int radius, boolean outline, boolean range) {}

    private WorldHighlighter() {}

    /** Replaces the complete authorized snapshot, including devices outside the inspection filter. */
    public static void showDevices(Source source, List<WorldDeviceMark> marks) {
        var snapshot = List.copyOf(marks);
        inCurrentWorld(() -> DEVICES.get(source).showDevices(snapshot));
    }

    /** Pins authorized device IDs for 15 seconds, resolving positions only from the current snapshot. */
    public static void locateDevices(Source source, List<WorldDeviceMark> marks) {
        var requested = List.copyOf(marks);
        inCurrentWorld(() -> DEVICES.get(source).locateDevices(requested));
    }

    /** Cancels timed locations without affecting the current inspection and registrar display. */
    public static void clearPins() {
        inCurrentWorld(() -> {
            DEVICES.values().forEach(DeviceHighlights::clearPins);
            LEGACY.clear();
        });
    }

    public static void clearPins(Source source) {
        inCurrentWorld(() -> {
            DEVICES.get(source).clearPins();
            if (source == Source.CONSOLE) LEGACY.clear();
        });
    }

    public static void showController(HostRef ref, int radius, boolean outline, boolean range) {
        inCurrentWorld(() -> {
            controllerMark = ref != null && (outline || range) && ref.dimension().equals(lastLevel.dimension())
                    && lastLevel.hasChunkAt(ref.pos()) && lastLevel.getBlockEntity(ref.pos()) instanceof FactoryController.Entity entity
                    && ref.hostId().equals(entity.controllerId())
                    ? new ControllerMark(ref, entity, radius, outline, range) : null;
        });
    }

    /** Legacy position-based location for blocks outside the registered-device snapshot. */
    public static void locate(ResourceLocation dimension, BlockPos pos, HighlightTarget.Kind kind, String label) {
        var target = new HighlightTarget(dimension.toString(), pos.getX(), pos.getY(), pos.getZ(), kind, label, 0);
        var host = LiveLineNetwork.hostToken();
        inCurrentWorld(() -> {
            if (host == null || !host.dimension().equals(dimension) || !host.equals(LiveLineNetwork.hostToken())) return;
            if (!host.equals(legacyHost)) LEGACY.clear();
            legacyHost = host;
            LEGACY.pin(target);
        });
    }

    private static void inCurrentWorld(Runnable action) {
        var client = Minecraft.getInstance();
        var level = client.level;
        Runnable update = () -> {
            if (client.level != level) return;
            updateLevel(level);
            if (level != null) action.run();
        };
        if (client.isSameThread()) update.run();
        else client.execute(update);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        var client = Minecraft.getInstance();
        updateLevel(client.level);
        DEVICES.values().forEach(DeviceHighlights::pruneExpired);
        if (!Objects.equals(legacyHost, LiveLineNetwork.hostToken())) LEGACY.clear();
        if (LEGACY.isEmpty()) return;

        LEGACY.pruneExpired();
        var player = client.player;
        if (lastLevel != null && player != null) {
            LEGACY.pruneReached(lastLevel.dimension().location().toString(),
                    player.getX(), player.getY(), player.getZ(), LEGACY_REACH_RADIUS);
        }
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL) return;
        var client = Minecraft.getInstance();
        var level = client.level;
        if (level == null || level != lastLevel) return;

        var dimension = level.dimension().location().toString();
        var camera = event.getCamera().getPosition();
        double distance = client.gameRenderer.getRenderDistance();
        var player = client.player;
        Predicate<BlockPos> visible = pos -> level.isLoaded(pos) && event.getFrustum().isVisible(new AABB(pos).inflate(0.15));
        var devices = new ArrayList<DeviceHighlights.Display>();
        for (var source : Source.values()) {
            if (!RegistrarClient.worldViewCurrent(source)) continue;
            devices.addAll(DEVICES.get(source).visibleFor(dimension, source == Source.WAND,
                    RegistrarClient.showInspection(source), camera, distance, visible));
        }
        var legacy = (!Objects.equals(legacyHost, LiveLineNetwork.hostToken()) ? List.<HighlightTarget>of()
                : LEGACY.activeForDimension(dimension)).stream().filter(target -> {
            var pos = new BlockPos(target.x(), target.y(), target.z());
            return DeviceHighlights.withinDistance(pos, camera, distance) && visible.test(pos);
        }).toList();
        var mark = controllerMark;
        boolean bound = mark != null && player != null && RegistrarClient.worldViewCurrent(Source.WAND)
                && mark.ref().equals(DeviceRegistrar.binding(DeviceRegistrar.held(player)))
                && level.hasChunkAt(mark.ref().pos()) && level.getBlockEntity(mark.ref().pos()) == mark.entity()
                && mark.ref().hostId().equals(mark.entity().controllerId());
        boolean outline = bound && mark.outline() && visible.test(mark.ref().pos())
                && DeviceHighlights.withinDistance(mark.ref().pos(), camera, distance);
        boolean range = bound && mark.range() && event.getFrustum().isVisible(new AABB(mark.ref().pos()).inflate(mark.radius()))
                && DeviceHighlights.withinDistance(mark.ref().pos(), camera, distance + Math.sqrt(3) * mark.radius());
        if (devices.isEmpty() && legacy.isEmpty() && !outline && !range) return;

        if (devices.size() > 1) {
            devices.sort(Comparator.comparingDouble((DeviceHighlights.Display display) ->
                    display.mark().pos().distToCenterSqr(camera)).reversed());
        }

        if (batch == null) batch = new WorldHighlightBatch();
        // AFTER_LEVEL is dispatched after vanilla pops the world model-view; the event still has both matrices.
        var worldToClip = new Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix());
        long now = Util.getMillis();
        batch.draw(worldToClip, sink -> {
            for (var display : devices) {
                if (display.mode() == DeviceHighlights.Mode.DOT) HighlightGeometry.device(sink, display, camera, now);
            }
        }, sink -> {
            if (range) HighlightGeometry.controlRange(sink, mark.ref().pos(), camera, mark.radius());
            if (outline) HighlightGeometry.controller(sink, mark.ref().pos(), camera);
            for (var target : legacy) HighlightGeometry.legacy(sink, target, camera, now);
            for (var display : devices) {
                if (display.mode() != DeviceHighlights.Mode.DOT) HighlightGeometry.device(sink, display, camera, now);
            }
        });
    }

    private static void updateLevel(ClientLevel level) {
        if (level == lastLevel) return;
        LEGACY.clear();
        legacyHost = null;
        controllerMark = null;
        DEVICES.values().forEach(DeviceHighlights::clear);
        if (batch != null) {
            batch.close();
            batch = null;
        }
        lastLevel = level;
    }
}
