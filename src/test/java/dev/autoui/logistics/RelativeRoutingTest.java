package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RelativeRoutingTest {
    @ParameterizedTest
    @CsvSource({
            "NORTH, 0, NORTH", "NORTH, 1, SOUTH", "NORTH, 2, EAST", "NORTH, 3, WEST", "NORTH, 4, UP", "NORTH, 5, DOWN",
            "EAST, 0, EAST", "EAST, 1, WEST", "EAST, 2, SOUTH", "EAST, 3, NORTH", "EAST, 4, UP", "EAST, 5, DOWN",
            "SOUTH, 0, SOUTH", "SOUTH, 1, NORTH", "SOUTH, 2, WEST", "SOUTH, 3, EAST", "SOUTH, 4, UP", "SOUTH, 5, DOWN",
            "WEST, 0, WEST", "WEST, 1, EAST", "WEST, 2, NORTH", "WEST, 3, SOUTH", "WEST, 4, UP", "WEST, 5, DOWN"
    })
    void bothEdgeEndpointsResolveUsingTheirOwnFront(Direction front, int code, Direction physical) {
        var device = new Device(BlockPos.ZERO, ResourceLocation.withDefaultNamespace("barrel"), new UUID(0, 1), front, false, false);
        var edge = new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, MediaType.ITEM, code, code);
        assertEquals(physical, DagDeviceAccess.side(device, edge, true));
        assertEquals(physical, DagDeviceAccess.side(device, edge, false));
        assertEquals(code, RelativeFace.fromPhysical(front, physical).code());
    }
}
