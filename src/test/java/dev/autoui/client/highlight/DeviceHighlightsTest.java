package dev.autoui.client.highlight;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static dev.autoui.client.highlight.DeviceHighlights.Mode.DOT;
import static dev.autoui.client.highlight.DeviceHighlights.Mode.INSPECTION;
import static dev.autoui.client.highlight.DeviceHighlights.Mode.PIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceHighlightsTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final Vec3 CAMERA = new Vec3(0.5, 64.5, 0.5);
    private final AtomicLong clock = new AtomicLong(1_000);
    private final DeviceHighlights highlights = new DeviceHighlights(clock::get);

    @Test
    void holdingRegistrarShowsAllActiveDevicesWithoutChangingInspection() {
        var plain = mark("plain", 0, false, false);
        var inspected = mark("inspected", 1, false, true);
        var lost = mark("lost", 2, true, false);
        var inspectedLost = mark("inspected-lost", 3, true, true);
        highlights.showDevices(List.of(plain, inspected, lost, inspectedLost));

        assertEquals(List.of(new DeviceHighlights.Display(inspected, INSPECTION, 0),
                new DeviceHighlights.Display(inspectedLost, INSPECTION, 0)), visible(false));
        assertEquals(List.of(new DeviceHighlights.Display(plain, DOT, 0),
                new DeviceHighlights.Display(inspected, INSPECTION, 0),
                new DeviceHighlights.Display(inspectedLost, INSPECTION, 0)), visible(true));
    }

    @Test
    void pinsFollowLostAndReboundMarksThenAreRemovedOnUnregistration() {
        var active = mark("stable", 0, false, false);
        highlights.showDevices(List.of(active));
        highlights.locateDevices(List.of(active));
        assertEquals(List.of(new DeviceHighlights.Display(active, PIN, 1_000)), visible(false));

        clock.set(3_000);
        var lost = mark("stable", 0, true, false);
        highlights.showDevices(List.of(lost));
        assertEquals(List.of(new DeviceHighlights.Display(lost, PIN, 1_000)), visible(false));

        var rebound = new WorldDeviceMark("stable", OVERWORLD, new BlockPos(17, 65, 4),
                Direction.EAST, 0xFFFFFF, false, true);
        highlights.showDevices(List.of(rebound));
        assertEquals(List.of(new DeviceHighlights.Display(rebound, PIN, 1_000)), visible(false));

        highlights.showDevices(List.of());
        assertTrue(visible(false).isEmpty());
        highlights.showDevices(List.of(active));
        assertTrue(visible(false).isEmpty(), "a removed authorization must not resurrect its old pin");
    }

    @Test
    void pinUsesAuthorizedSnapshotNotStaleOrUnknownLocateArguments() {
        var latest = mark("stable", 5, false, false);
        var stale = mark("stable", 0, true, true);
        var unknown = mark("unknown", 8, false, true);
        highlights.showDevices(List.of(latest));
        highlights.locateDevices(List.of(stale, unknown));

        assertEquals(List.of(new DeviceHighlights.Display(latest, PIN, 1_000)), visible(false));
        highlights.showDevices(List.of(latest, unknown));
        assertEquals(List.of(new DeviceHighlights.Display(latest, PIN, 1_000),
                new DeviceHighlights.Display(unknown, INSPECTION, 0)), visible(false));
    }

    @Test
    void nearbyArrayPinsDoNotStopEarlyOrTruncateAndAllExpireAtFifteenSeconds() {
        var devices = IntStream.range(0, 24).mapToObj(x -> mark("array-" + x, x, false, false)).toList();
        highlights.showDevices(devices);
        highlights.locateDevices(devices);

        clock.set(15_999);
        assertEquals(devices, visible(false).stream().map(DeviceHighlights.Display::mark).toList());
        clock.set(16_000);
        assertTrue(visible(false).isEmpty());
    }

    @Test
    void cancellationAndExpiryRevealSteadyInspectionWithoutRemovingSnapshot() {
        var inspected = mark("inspected", 0, false, true);
        var plain = mark("plain", 1, false, false);
        highlights.showDevices(List.of(inspected, plain));
        highlights.locateDevices(List.of(inspected, plain));

        highlights.clearPins();
        assertEquals(List.of(new DeviceHighlights.Display(inspected, INSPECTION, 0),
                new DeviceHighlights.Display(plain, DOT, 0)), visible(true));

        highlights.locateDevices(List.of(inspected, plain));
        clock.set(16_000);
        assertEquals(List.of(new DeviceHighlights.Display(inspected, INSPECTION, 0)), visible(false));
    }

    @Test
    void onlyQueriesLoadedStateForMarksInDimensionAndWithinRenderDistance() {
        var edge = mark("edge", 16, false, true);
        var outside = mark("far", 17, false, true);
        var unloaded = mark("unloaded", 2, false, true);
        var remote = new WorldDeviceMark("remote", NETHER, edge.pos(), Direction.SOUTH, 0xFFFFFF, false, true);
        var queried = new ArrayList<BlockPos>();
        highlights.showDevices(List.of(edge, outside, unloaded, remote));
        highlights.locateDevices(List.of(outside, unloaded, remote));

        var displayed = highlights.visibleFor(OVERWORLD, false, CAMERA, 16, pos -> {
            queried.add(pos);
            return !unloaded.pos().equals(pos);
        });
        assertEquals(List.of(edge.pos(), unloaded.pos()), queried);
        assertEquals(List.of(new DeviceHighlights.Display(edge, INSPECTION, 0)), displayed);
    }

    @Test
    void replacingWorldClearsAuthorizedMarksAndPins() {
        var device = mark("stable", 0, false, false);
        highlights.showDevices(List.of(device));
        highlights.locateDevices(List.of(device));
        assertEquals(List.of(new DeviceHighlights.Display(device, PIN, 1_000)), visible(false));
        highlights.clear();
        assertTrue(visible(true).isEmpty());

        highlights.showDevices(List.of(device));
        assertTrue(visible(false).isEmpty());
        assertEquals(List.of(new DeviceHighlights.Display(device, DOT, 0)), visible(true));
    }

    @Test
    void snapshotDetachesFromMutableBlockPositions() {
        var pos = new BlockPos.MutableBlockPos(2, 64, 1);
        var device = new WorldDeviceMark("stable", OVERWORLD, pos, Direction.NORTH, 0xFFFFFF, false, true);
        highlights.showDevices(List.of(device));
        pos.set(99, 64, 1);

        assertEquals(List.of(new BlockPos(2, 64, 1)), visible(false).stream().map(display -> display.mark().pos()).toList());
    }

    private List<DeviceHighlights.Display> visible(boolean holdingRegistrar) {
        return highlights.visibleFor(OVERWORLD, holdingRegistrar, CAMERA, 128, pos -> true);
    }

    private static WorldDeviceMark mark(String id, int x, boolean lost, boolean inspection) {
        return new WorldDeviceMark(id, OVERWORLD, new BlockPos(x, 64, 0), Direction.NORTH,
                0x2ACC8D, lost, inspection);
    }
}
