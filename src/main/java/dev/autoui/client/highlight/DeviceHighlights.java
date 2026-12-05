package dev.autoui.client.highlight;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Keeps authorization in the latest snapshot and timing in a separate, ID-keyed set of pins. */
final class DeviceHighlights {
    private static final long PIN_DURATION_MS = 15_000;

    enum Mode { DOT, INSPECTION, PIN }

    record Display(WorldDeviceMark mark, Mode mode, long pinnedAt) {}

    private record Pin(long startedAt, long expiresAt) {}

    private final LongSupplier clock;
    private final Map<String, Pin> pins = new HashMap<>();
    private Map<String, WorldDeviceMark> devices = Map.of();
    private boolean inspecting;

    DeviceHighlights(LongSupplier clock) {
        this.clock = clock;
    }

    void showDevices(List<WorldDeviceMark> marks) {
        var next = new LinkedHashMap<String, WorldDeviceMark>();
        for (var mark : marks) next.put(mark.id(), mark);
        devices = next;
        inspecting = devices.values().stream().anyMatch(WorldDeviceMark::inspection);
        pins.keySet().retainAll(devices.keySet());
    }

    void locateDevices(List<WorldDeviceMark> marks) {
        if (marks.isEmpty()) return;
        long now = clock.getAsLong();
        long expiresAt = now > Long.MAX_VALUE - PIN_DURATION_MS ? Long.MAX_VALUE : now + PIN_DURATION_MS;
        var pin = new Pin(now, expiresAt);
        for (var mark : marks) {
            if (devices.containsKey(mark.id())) pins.put(mark.id(), pin);
        }
    }

    void clearPins() {
        pins.clear();
    }

    void clear() {
        devices = Map.of();
        inspecting = false;
        clearPins();
    }

    void pruneExpired() {
        if (pins.isEmpty()) return;
        long now = clock.getAsLong();
        pins.values().removeIf(pin -> pin.expiresAt() <= now);
    }

    List<Display> visibleFor(String dimension, boolean holdingRegistrar, Vec3 camera,
                             double renderDistance, Predicate<BlockPos> isVisible) {
        return visibleFor(dimension, holdingRegistrar, true, camera, renderDistance, isVisible);
    }

    List<Display> visibleFor(String dimension, boolean holdingRegistrar, boolean showInspection, Vec3 camera,
                             double renderDistance, Predicate<BlockPos> isVisible) {
        pruneExpired();
        if (devices.isEmpty() || !holdingRegistrar && !(showInspection && inspecting) && pins.isEmpty()) return List.of();

        var visible = new ArrayList<Display>();
        for (var mark : devices.values()) {
            if (!dimension.equals(mark.dimension())) continue;
            var pin = pins.get(mark.id());
            var mode = pin != null ? Mode.PIN : showInspection && mark.inspection() ? Mode.INSPECTION
                    : holdingRegistrar && !mark.lost() ? Mode.DOT : null;
            if (mode != null && withinDistance(mark.pos(), camera, renderDistance) && isVisible.test(mark.pos())) {
                visible.add(new Display(mark, mode, pin != null ? pin.startedAt() : 0));
            }
        }
        return visible;
    }

    static boolean withinDistance(BlockPos pos, Vec3 camera, double renderDistance) {
        return renderDistance > 0 && camera.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)
                <= renderDistance * renderDistance;
    }
}
