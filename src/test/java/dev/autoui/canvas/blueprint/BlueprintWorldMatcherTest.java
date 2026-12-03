package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaPort;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.media.MediaKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.NO_COMPATIBLE_DEVICE;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.match;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintWorldMatcherTest {
    @Test
    void sharedNodeAggregatesIndependentItemAndMediaFaces() {
        var blueprint = new WorkflowBlueprint(2, "Mixed", List.of(
                new NodeSpec(2, id("test:processor"), Direction.UP, Direction.DOWN),
                new NodeSpec(7, null, null, null),
                new NodeSpec(9, WorkflowBlueprint.RELAY_BLOCK, null, null)),
                List.of(new DagGraph.Edge(3, 2, 7, List.of(), true, 9)),
                List.of(new MediaSpec(MediaKind.ENERGY, new MediaPort(16, id("test:cell"), null),
                        new MediaPort(2, null, Direction.NORTH), 256, null)));

        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);
        assertEquals(List.of(
                new Requirement(2, id("test:processor"), List.of(new Need(Port.ITEM_OUTPUT, Direction.DOWN),
                        new Need(Port.ENERGY_INPUT, Direction.NORTH))),
                need(7, Port.ITEM_INPUT),
                new Requirement(9, WorkflowBlueprint.RELAY_BLOCK, List.of()),
                new Requirement(16, id("test:cell"), List.of(new Need(Port.ENERGY_OUTPUT, null)))), requirements);
        var plan = match(requirements, List.of(
                candidate(1, 0, 0, "test:processor", 1, itemFaces(Direction.NORTH)),
                candidate(2, 0, 0, "test:processor", 4, Map.of(Port.ITEM_OUTPUT, List.of(Direction.DOWN),
                        Port.ENERGY_INPUT, List.of(Direction.NORTH))),
                candidate(3, 0, 0, "autoui:stock_relay", 9, Map.of()),
                candidate(4, 0, 0, "test:cell", 16, Map.of(Port.ENERGY_OUTPUT, List.of(Direction.EAST)))));

        assertTrue(plan.isComplete());
        assertEquals(new BlockPos(2, 0, 0), plan.slots().getFirst().placement().pos());
        assertEquals(Direction.DOWN, plan.slots().getFirst().placement().faces().get(Port.ITEM_OUTPUT));
        assertEquals(Direction.NORTH, plan.slots().getFirst().placement().faces().get(Port.ENERGY_INPUT));
        assertEquals(new BlockPos(3, 0, 0), plan.slots().get(2).placement().pos());
    }

    @Test
    void disabledEdgesStillDefineRolesAndIsolatedItemsRequireBothFaces() {
        var blueprint = new WorkflowBlueprint(2, "Roles", List.of(
                new NodeSpec(0, null, Direction.WEST, null),
                new NodeSpec(1, null, null, null),
                new NodeSpec(2, null, null, Direction.EAST),
                new NodeSpec(3, null, Direction.NORTH, Direction.SOUTH)),
                List.of(new DagGraph.Edge(0, 0, 1, List.of(), false, DagGraph.NO_RELAY),
                        new DagGraph.Edge(1, 1, 2, List.of(), true, DagGraph.NO_RELAY)), List.of());

        assertEquals(List.of(need(0, Port.ITEM_OUTPUT), item(1, null), need(2, Port.ITEM_INPUT),
                        new Requirement(3, null, List.of(new Need(Port.ITEM_INPUT, Direction.NORTH),
                                new Need(Port.ITEM_OUTPUT, Direction.SOUTH)))),
                BlueprintWorldMatcher.requirementsFrom(blueprint));
    }

    @Test
    void reservesExactCompatibleMatchesBeforeEarlierSlotsCanClaimFallbacks() {
        var exact = candidate(4, 0, 0, "minecraft:barrel", 16, itemFaces(Direction.EAST));
        var alternate = candidate(5, 0, 0, "minecraft:chest", 25, itemFaces(Direction.WEST));
        var plan = match(List.of(item(1, null), item(2, "minecraft:barrel")), List.of(alternate, exact));

        assertTrue(plan.isComplete());
        assertEquals(List.of(1, 2), plan.slots().stream().map(Slot::id).toList());
        assertEquals(alternate.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(exact.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void fallbackRepairsConflictsEvenIfOnlyTheExactMatchCanServeAnotherPort() {
        var shared = candidate(1, 0, 0, "test:battery", 1, Map.of(Port.ITEM_INPUT, List.of(Direction.NORTH),
                Port.ITEM_OUTPUT, List.of(Direction.NORTH), Port.ENERGY_OUTPUT, List.of(Direction.EAST)));
        var chest = candidate(2, 0, 0, "minecraft:chest", 4, itemFaces(Direction.NORTH));
        var plan = match(List.of(item(1, "test:battery"), need(16, Port.ENERGY_OUTPUT)), List.of(shared, chest));

        assertTrue(plan.isComplete());
        assertEquals(chest.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(shared.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void exactHintCannotBypassTheRequiredSidedCapability() {
        var receiver = candidate(1, 0, 0, "test:cell", 1, Map.of(Port.ENERGY_INPUT, List.of(Direction.WEST)));
        var cellOnWrongFace = candidate(2, 0, 0, "test:cell", 4, Map.of(Port.ENERGY_OUTPUT, List.of(Direction.NORTH)));
        var generator = candidate(3, 0, 0, "test:generator", 9, Map.of(Port.ENERGY_OUTPUT, List.of(Direction.EAST)));
        var plan = match(List.of(new Requirement(16, id("test:cell"), List.of(new Need(Port.ENERGY_OUTPUT, Direction.EAST)))),
                List.of(receiver, cellOnWrongFace, generator));
        assertEquals(generator.pos(), plan.slots().getFirst().placement().pos());
    }

    @Test
    void deterministicAmbiguityNeverAssignsTheSameCoordinateTwice() {
        var near = candidate(0, 0, 1, "minecraft:chest", 1, itemFaces(Direction.NORTH));
        var duplicate = candidate(0, 0, 1, "minecraft:chest", 1, itemFaces(Direction.SOUTH));
        var west = candidate(-2, 0, 1, "minecraft:chest", 5, itemFaces(Direction.NORTH));
        var east = candidate(2, 0, 1, "minecraft:barrel", 5, itemFaces(Direction.NORTH));
        var candidates = List.of(east, duplicate, west, near);
        var requirements = List.of(item(0, null), item(1, null), item(2, null), item(3, null), need(16, Port.FLUID_OUTPUT));
        var plan = match(requirements, candidates);

        assertEquals(List.of(near.pos(), west.pos(), east.pos()),
                plan.slots().subList(0, 3).stream().map(s -> s.placement().pos()).toList());
        assertEquals(COMPATIBLE_DEVICES_EXHAUSTED, plan.slots().get(3).missing());
        assertEquals(NO_COMPATIBLE_DEVICE, plan.slots().get(4).missing());
        assertEquals(plan, match(requirements, candidates.reversed()));
    }

    @Test
    void respectsTheProbeBudgetAndDoesNotReturnMutablePlans() {
        var tank = candidate(255, 0, 0, "test:tank", 65_025, Map.of(Port.FLUID_OUTPUT, List.of(Direction.EAST)));
        var chest = candidate(0, 0, 0, "minecraft:chest", 0, itemFaces(Direction.NORTH));
        var candidates = new AbstractList<Candidate>() {
            @Override public Candidate get(int index) {
                assertTrue(index < 256, "Read beyond the candidate budget");
                return index == 255 ? tank : chest;
            }

            @Override public int size() { return 257; }
        };
        var requirements = new ArrayList<>(List.of(need(16, Port.FLUID_OUTPUT)));
        var plan = match(requirements, candidates);
        assertTrue(plan.truncated());
        assertTrue(plan.isComplete());
        assertEquals(tank.pos(), plan.slots().getFirst().placement().pos());
        assertFalse(match(requirements, candidates.subList(0, 256)).truncated());
        requirements.clear();
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().getFirst().placement().faces().clear());
    }

    private static ResourceLocation id(String value) { return ResourceLocation.parse(value); }

    private static Requirement item(int device, String block) {
        return new Requirement(device, block == null ? null : id(block),
                List.of(new Need(Port.ITEM_INPUT, null), new Need(Port.ITEM_OUTPUT, null)));
    }

    private static Requirement need(int id, Port port) { return new Requirement(id, null, List.of(new Need(port, null))); }

    private static Candidate candidate(int x, int y, int z, String block, long distance, Map<Port, List<Direction>> faces) {
        return new Candidate(new BlockPos(x, y, z), id(block), distance, faces);
    }

    private static Map<Port, List<Direction>> itemFaces(Direction side) {
        return Map.of(Port.ITEM_INPUT, List.of(side), Port.ITEM_OUTPUT, List.of(side));
    }
}
