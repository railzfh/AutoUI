package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingSlot;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Side;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.WorldDeviceCandidate;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import org.junit.jupiter.api.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.NO_COMPATIBLE_DEVICE;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.match;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlueprintWorldMatcherTest {
    @Test
    void extractsPhysicalSlotsInBlueprintOrderWithLogicalIdsAndOptionalBlockHints() {
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Factory", List.of(
                new NodeSpec("in", Kind.SOURCE, 9, 12, Map.of("block_id", "minecraft:barrel")),
                new NodeSpec("watch", Kind.WATCH, 5, 2),
                new NodeSpec("furnace", Kind.MACHINE, 180, 5, Map.of("block_id", "invalid id")),
                new NodeSpec("rule", Kind.RULE, 250, 0),
                new NodeSpec("foundry", Kind.FOUNDRY, 270, 0),
                new NodeSpec("out", Kind.STORAGE, 300, 0),
                new NodeSpec("power", Kind.ENERGY_SOURCE, 1, 2),
                new NodeSpec("cell", Kind.ENERGY_TARGET, 2, 3),
                new NodeSpec("water", Kind.FLUID_SOURCE, 3, 4),
                new NodeSpec("tank", Kind.FLUID_TARGET, 4, 5)
        ), List.of());

        assertEquals(List.of(
                new SlotRequirement("in", Role.SOURCE, 1, "minecraft:barrel"),
                slot("furnace", Role.MACHINE, 1),
                slot("foundry", Role.MACHINE, 1),
                slot("out", Role.TARGET, 1),
                slot("power", Role.ENERGY_SOURCE, 1),
                slot("cell", Role.ENERGY_TARGET, 1),
                slot("water", Role.FLUID_SOURCE, 1),
                slot("tank", Role.FLUID_TARGET, 1)
        ), BlueprintWorldMatcher.requirementsFrom(blueprint));
    }

    @Test
    void reservesExactMatchesBeforeEarlierSlotsCanClaimThemAsFallbacks() {
        var generic = slot("out", Role.TARGET, 3);
        var preferred = new SlotRequirement("in", Role.SOURCE, 1, "minecraft:barrel");
        var near = item(1, 0, 0, "minecraft:chest", 1, null);
        var far = item(5, 0, 0, "minecraft:barrel", 25, null);
        var other = item(2, 0, 0, "minecraft:hopper", 4, null);

        var plan = match(List.of(generic, preferred), List.of(far, near, other));

        assertEquals(List.of(near, other), plan.slots().get(0).devices());
        assertEquals(List.of(far), plan.slots().get(1).devices());
    }

    @Test
    void fallsBackToCapabilitiesButNeverToAnIncompatibleExactId() {
        var requirement = new SlotRequirement("in", Role.ENERGY_SOURCE, 1, "example:cell");
        var incompatible = new WorldDeviceCandidate(1, 0, 0, "example:cell", true, false, false, true, 1);
        var compatible = new WorldDeviceCandidate(3, 0, 0, "example:battery", false, false, true, false, 9);

        var plan = match(List.of(requirement), List.of(incompatible, compatible));

        assertTrue(plan.isComplete());
        assertEquals(List.of(compatible), plan.slots().getFirst().devices());
    }

    @Test
    void doesNotReuseOnePhysicalCoordinateEvenWithDifferentMetadataAndSides() {
        var near = item(1, 0, 0, "minecraft:barrel", 1, Side.NORTH);
        var duplicate = new WorldDeviceCandidate(1, 0, 0, "example:battery", true, false, true, false, 1, Side.WEST);
        var far = new WorldDeviceCandidate(2, 0, 0, "example:battery", false, false, true, false, 4);

        var plan = match(List.of(new SlotRequirement("in", Role.SOURCE, 1, "minecraft:barrel"),
                slot("out", Role.ENERGY_TARGET, 1)), List.of(duplicate, far, near));

        assertTrue(plan.isComplete());
        assertEquals(List.of(near), plan.slots().get(0).devices());
        assertEquals(List.of(far), plan.slots().get(1).devices());
    }

    @Test
    void picksByDistanceThenEveryCoordinateRegardlessOfInputOrder() {
        var near = item(0, 0, 1, "minecraft:chest", 1, null);
        var first = item(-2, 0, -1, "minecraft:chest", 5, Side.NORTH);
        var duplicate = item(-2, 0, -1, "minecraft:chest", 5, Side.SOUTH);
        var second = item(-2, 0, 1, "minecraft:chest", 5, null);
        var third = item(-2, 1, 0, "minecraft:chest", 5, null);
        var fourth = item(2, 0, -1, "minecraft:chest", 5, null);
        var candidates = List.of(fourth, duplicate, third, second, first, near);
        var requirements = List.of(slot("out", Role.TARGET, 5));

        var plan = match(requirements, candidates);

        assertEquals(List.of(near, first, second, third, fourth), plan.slots().getFirst().devices());
        assertEquals(plan, match(requirements, candidates.reversed()));
    }

    @Test
    void fillsAMachineArrayWithExactMatchesThenNearestCompatibleMachines() {
        var required = new SlotRequirement("machines", Role.MACHINE, 3, "minecraft:furnace");
        var exact = machine(6, "minecraft:furnace");
        var closest = machine(2, "minecraft:smoker");
        var next = machine(3, "minecraft:blast_furnace");
        var extra = machine(4, "minecraft:smoker");
        var container = item(0, 0, 0, "minecraft:barrel", 0, null);

        var plan = match(List.of(required), List.of(extra, container, closest, exact, next));

        assertTrue(plan.isComplete());
        assertEquals(List.of(exact, closest, next), plan.slots().getFirst().devices());
    }

    @Test
    void reportsMissingCountsAndDistinguishesAbsentCapabilitiesFromExhaustedDevices() {
        var targets = slot("out", Role.TARGET, 2);
        var fluid = slot("sink", Role.FLUID_TARGET, 1);
        var container = item(1, 0, 0, "minecraft:barrel", 1, null);

        var plan = match(List.of(targets, fluid), List.of(container));

        assertFalse(plan.isComplete());
        assertFalse(plan.truncated());
        assertEquals(List.of(container), plan.slots().getFirst().devices());
        assertEquals(List.of(
                new MissingSlot(targets, 1, COMPATIBLE_DEVICES_EXHAUSTED),
                new MissingSlot(fluid, 1, NO_COMPATIBLE_DEVICE)
        ), plan.missing());
    }

    @Test
    void considersTheLastInBudgetCandidateWithoutReadingTheTail() {
        var lastInBudget = new WorldDeviceCandidate(255, 0, 0, "example:tank", false, false, false, true, 65_025);
        var incompatible = item(0, 0, 0, "minecraft:barrel", 0, null);
        var candidates = new AbstractList<WorldDeviceCandidate>() {
            @Override
            public WorldDeviceCandidate get(int index) {
                assertTrue(index < 256, "Read a candidate beyond the scan budget");
                return index == 255 ? lastInBudget : incompatible;
            }

            @Override
            public int size() {
                return 257;
            }
        };
        var requirements = List.of(slot("tank", Role.FLUID_SOURCE, 1));

        var plan = match(requirements, candidates);

        assertTrue(plan.truncated());
        assertTrue(plan.isComplete());
        assertEquals(List.of(lastInBudget), plan.slots().getFirst().devices());
        assertFalse(match(requirements, candidates.subList(0, 256)).truncated());
    }

    @Test
    void returnedPlanAndItsDeviceListsAreImmutable() {
        var device = item(1, 0, 0, "minecraft:barrel", 1, null);
        var candidates = new ArrayList<>(List.of(device));
        var plan = match(List.of(slot("in", Role.SOURCE, 2)), candidates);
        candidates.clear();

        assertEquals(List.of(device), plan.slots().getFirst().devices());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().getFirst().devices().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.missing().clear());
    }

    private static SlotRequirement slot(String id, Role role, int count) {
        return new SlotRequirement(id, role, count, null);
    }

    private static WorldDeviceCandidate item(int x, int y, int z, String id, long distanceSqr, Side side) {
        return new WorldDeviceCandidate(x, y, z, id, true, false, false, false, distanceSqr, side);
    }

    private static WorldDeviceCandidate machine(int x, String id) {
        return new WorldDeviceCandidate(x, 0, 0, id, true, true, false, false, (long) x * x);
    }
}
