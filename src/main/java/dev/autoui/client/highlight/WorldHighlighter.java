package dev.autoui.client.highlight;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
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
import java.util.List;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class WorldHighlighter {
    private static final double LEGACY_REACH_RADIUS = 2.5;
    private static final HighlightManager LEGACY = new HighlightManager(Util::getMillis);
    private static final DeviceHighlights DEVICES = new DeviceHighlights(Util::getMillis);

    private static ClientLevel lastLevel;
    private static WorldHighlightBatch batch;

    private WorldHighlighter() {}

    /** Replaces the complete authorized snapshot, including devices outside the inspection filter. */
    public static void showDevices(List<WorldDeviceMark> marks) {
        var snapshot = List.copyOf(marks);
        inCurrentWorld(() -> DEVICES.showDevices(snapshot));
    }

    /** Pins authorized device IDs for 15 seconds, resolving positions only from the current snapshot. */
    public static void locateDevices(List<WorldDeviceMark> marks) {
        var requested = List.copyOf(marks);
        inCurrentWorld(() -> DEVICES.locateDevices(requested));
    }

    /** Cancels timed locations without affecting the current inspection and registrar display. */
    public static void clearPins() {
        inCurrentWorld(() -> {
            DEVICES.clearPins();
            LEGACY.clearPins();
        });
    }

    public static void showRegistry(List<HighlightTarget> targets) {
        var snapshot = List.copyOf(targets);
        inCurrentWorld(() -> LEGACY.showRegistry(snapshot));
    }

    /** Legacy position-based location for blocks outside the registered-device snapshot. */
    public static void locate(ResourceLocation dimension, BlockPos pos, HighlightTarget.Kind kind, String label) {
        var target = new HighlightTarget(dimension.toString(), pos.getX(), pos.getY(), pos.getZ(), kind, label, 0);
        inCurrentWorld(() -> LEGACY.pin(target));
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
        DEVICES.pruneExpired();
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
        var registrar = DeviceRegistrar.ITEM.get();
        boolean holding = player != null && (player.getMainHandItem().is(registrar) || player.getOffhandItem().is(registrar));
        Predicate<BlockPos> visible = pos -> level.isLoaded(pos) && event.getFrustum().isVisible(new AABB(pos).inflate(0.15));
        var devices = DEVICES.visibleFor(dimension, holding, camera, distance, visible);
        var legacy = LEGACY.activeForDimension(dimension).stream().filter(target -> {
            var pos = new BlockPos(target.x(), target.y(), target.z());
            return DeviceHighlights.withinDistance(pos, camera, distance) && visible.test(pos);
        }).toList();
        if (devices.isEmpty() && legacy.isEmpty()) return;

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
            for (var target : legacy) HighlightGeometry.legacy(sink, target, camera, now);
            for (var display : devices) {
                if (display.mode() != DeviceHighlights.Mode.DOT) HighlightGeometry.device(sink, display, camera, now);
            }
        });
    }

    private static void updateLevel(ClientLevel level) {
        if (level == lastLevel) return;
        LEGACY.clear();
        DEVICES.clear();
        if (batch != null) {
            batch.close();
            batch = null;
        }
        lastLevel = level;
    }
}
