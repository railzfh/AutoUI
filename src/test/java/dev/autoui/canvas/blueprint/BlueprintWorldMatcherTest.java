package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;

import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.NO_COMPATIBLE_DEVICE;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.match;
import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintWorldMatcherTest {
    @Test
    void sameNodeNeedsAllDeclaredPortsEvenIfAnEdgeIsDisabledOrAPortIsUnused() {
        var blueprint = new WorkflowBlueprint(5, "Mixed", List.of(
                new NodeSpec(2, id("test:processor"), List.of(port(2, ITEM, DOWN), port(2, FLUID, WEST),
                        port(2, FLUID, EAST), port(2, ENERGY, NORTH))),
                new NodeSpec(7, null, List.of(port(7, ITEM, UP), port(7, FLUID, UP))),
                new NodeSpec(9, WorkflowBlueprint.RELAY_BLOCK, List.of())),
                List.of(new DagGraph.Edge(3, 2, 7, List.of(), true, 9, ITEM, DOWN.ordinal(), UP.ordinal()),
                        new DagGraph.Edge(4, 2, 7, List.of(), false, DagGraph.NO_RELAY, FLUID, WEST.ordinal(), UP.ordinal())));
        var all = List.of(out(ITEM, DOWN), out(FLUID, WEST), new Need(FLUID, EAST, false, false), new Need(ENERGY, NORTH, false, false));
        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);
        assertEquals(List.of(new Requirement(2, id("test:processor"), all),
                new Requirement(7, null, List.of(in(ITEM, UP), in(FLUID, UP))),
                new Requirement(9, WorkflowBlueprint.RELAY_BLOCK, List.of())), requirements);

        var decoy = candidate(1, "test:processor", out(ITEM, DOWN), out(FLUID, WEST), in(ENERGY, NORTH));
        var partial = candidate(2, "test:processor", in(FLUID, EAST));
        var relay = candidate(3, "autoui:stock_relay");
        var receiver = candidate(4, "test:receiver", in(ITEM, UP), in(FLUID, UP));
        var complete = candidate(5, "test:processor", out(ITEM, DOWN), out(FLUID, WEST), in(FLUID, EAST), in(ENERGY, NORTH));
        var withoutComplete = match(requirements, List.of(decoy, partial, receiver, relay));
        assertEquals(NO_COMPATIBLE_DEVICE, withoutComplete.slots().getFirst().missing());
        var plan = match(requirements, List.of(decoy, partial, receiver, relay, complete));
        assertTrue(plan.isComplete());
        assertEquals(complete.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(all, plan.slots().getFirst().placement().ports());
        assertEquals(relay.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void duplexPortRequiresBothDirectionsOnTheSameFace() {
        var blueprint = new WorkflowBlueprint(5, "Duplex", List.of(
                new NodeSpec(0, null, List.of(port(0, ENERGY, NORTH))),
                new NodeSpec(1, null, List.of(port(1, ENERGY, NORTH))),
                new NodeSpec(2, null, List.of(port(2, ENERGY, NORTH)))),
                List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, ENERGY, 2, 2),
                        new DagGraph.Edge(1, 1, 2, List.of(), true, DagGraph.NO_RELAY, ENERGY, 2, 2)));
        var middle = BlueprintWorldMatcher.requirementsFrom(blueprint).get(1);
        var oneWay = candidate(1, "test:cell", out(ENERGY, NORTH), in(ENERGY, EAST));
        var duplex = candidate(2, "test:cell", new Need(ENERGY, NORTH, true, true));
        var plan = match(List.of(middle), List.of(oneWay, duplex));
        assertEquals(duplex.pos(), plan.slots().getFirst().placement().pos());
    }

    @Test
    void aDisabledFeedbackEdgeStillRequiresCapacityOnItsDestinationFace() {
        var blueprint = new WorkflowBlueprint(5, "Return", List.of(
                new NodeSpec(0, id("test:exact_hint"), List.of(port(0, FLUID, UP), port(0, FLUID, NORTH))),
                new NodeSpec(1, null, List.of(port(1, FLUID, WEST)))),
                List.of(new DagGraph.Edge(7, 1, 0, List.of(), false, DagGraph.NO_RELAY, FLUID,
                        WEST.ordinal(), UP.ordinal(), EdgeRole.FEEDBACK, 3, ThresholdRule.NONE)));
        var target = BlueprintWorldMatcher.requirementsFrom(blueprint).getFirst();
        var exactWithoutBuffer = candidate(1, "test:exact_hint", in(FLUID, UP),
                new Need(FLUID, NORTH, true, false, true));
        var buffered = candidate(2, "test:buffer", new Need(FLUID, UP, true, false, true), in(FLUID, NORTH));
        var incomplete = match(List.of(target), List.of(exactWithoutBuffer));
        assertEquals(NO_COMPATIBLE_DEVICE, incomplete.slots().getFirst().missing());
        var slot = match(List.of(target), List.of(exactWithoutBuffer, buffered)).slots().getFirst();
        assertEquals(buffered.pos(), slot.placement().pos());
        assertEquals(List.of(new Need(FLUID, UP, true, false, true), new Need(FLUID, NORTH, false, false)),
                slot.placement().ports());
    }

    @Test
    void reservesExactCompatibleMatchesBeforeEarlierSlotsCanClaimFallbacks() {
        var exact = candidate(4, "minecraft:barrel", in(ITEM, NORTH), out(ITEM, NORTH));
        var alternate = candidate(5, "minecraft:chest", in(ITEM, NORTH), out(ITEM, NORTH));
        var plan = match(List.of(item(1, null), item(2, "minecraft:barrel")), List.of(alternate, exact));

        assertTrue(plan.isComplete());
        assertEquals(List.of(1, 2), plan.slots().stream().map(Slot::id).toList());
        assertEquals(alternate.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(exact.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void fallbackRepairsConflictsEvenIfOnlyTheExactMatchCanServeAnotherPort() {
        var shared = candidate(1, "test:battery", in(ITEM, NORTH), out(ENERGY, EAST));
        var chest = candidate(2, "minecraft:chest", in(ITEM, NORTH));
        var plan = match(List.of(item(1, "test:battery"), new Requirement(16, null, List.of(out(ENERGY, EAST)))),
                List.of(shared, chest));

        assertTrue(plan.isComplete());
        assertEquals(chest.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(shared.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void exactHintCannotBypassTheRequiredSidedCapability() {
        var receiver = candidate(1, "test:cell", in(ENERGY, EAST));
        var cellOnWrongFace = candidate(2, "test:cell", out(ENERGY, NORTH));
        var generator = candidate(3, "test:generator", out(ENERGY, EAST));
        var plan = match(List.of(new Requirement(16, id("test:cell"), List.of(out(ENERGY, EAST)))),
                List.of(receiver, cellOnWrongFace, generator));
        assertEquals(generator.pos(), plan.slots().getFirst().placement().pos());
    }

    @Test
    void deterministicAmbiguityNeverAssignsTheSameCoordinateTwice() {
        var near = candidate(1, "minecraft:chest", in(ITEM, NORTH), in(FLUID, EAST));
        var duplicate = candidate(1, "minecraft:chest", in(ITEM, NORTH));
        var west = candidate(-2, "minecraft:chest", in(ITEM, NORTH));
        var east = candidate(2, "minecraft:barrel", in(ITEM, NORTH));
        var candidates = List.of(east, duplicate, west, near);
        var requirements = List.of(item(0, null), item(1, null), item(2, null), item(3, null),
                new Requirement(16, null, List.of(out(FLUID, EAST))));
        var plan = match(requirements, candidates);

        assertEquals(List.of(near.pos(), west.pos(), east.pos()),
                plan.slots().subList(0, 3).stream().map(s -> s.placement().pos()).toList());
        assertEquals(COMPATIBLE_DEVICES_EXHAUSTED, plan.slots().get(3).missing());
        assertEquals(NO_COMPATIBLE_DEVICE, plan.slots().get(4).missing());
        assertEquals(plan, match(requirements, candidates.reversed()));
    }

    @Test
    void arrayMatchesTheFullRelativeFormationWithTheSameBlockAndEveryFace() {
        var members = List.of(new MemberSpec(9, new BlockPos(2, 0, 0)), new MemberSpec(3, new BlockPos(0, -1, 0)));
        var blueprint = new WorkflowBlueprint(5, "Parallel", List.of(new NodeSpec(4, id("test:press"),
                List.of(port(4, ITEM, NORTH), port(4, FLUID, WEST)), false, ParallelDispatchMode.PRIORITY_FILL, members)), List.of());
        var ports = new Need[]{in(ITEM, NORTH), in(FLUID, WEST)};
        var near = candidate(1, "test:press", ports);
        var wrongBlock = candidate(3, "test:other", ports);
        var wrongFace = new Candidate(new BlockPos(1, -1, 0), near.block(), 2, List.of(in(ITEM, NORTH), in(FLUID, EAST)));
        var main = candidate(8, "test:press", ports);
        var right = candidate(10, "test:press", ports);
        var below = new Candidate(new BlockPos(8, -1, 0), main.block(), 65, List.of(ports));
        var plan = match(BlueprintWorldMatcher.requirementsFrom(blueprint), List.of(near, wrongBlock, wrongFace, below, right, main));

        assertTrue(plan.isComplete());
        assertEquals(List.of(0, 9, 3), plan.slots().stream().map(Slot::memberId).toList());
        assertEquals(List.of(main.pos(), right.pos(), below.pos()), plan.slots().stream().map(s -> s.placement().pos()).toList());
        for (var bad : List.of(wrongBlock, wrongFace)) {
            var first = bad == wrongBlock ? bad : candidate(3, "test:press", ports);
            var second = bad == wrongFace ? bad : new Candidate(wrongFace.pos(), near.block(), 2, List.of(ports));
            assertFalse(match(BlueprintWorldMatcher.requirementsFrom(blueprint), List.of(near, first, second)).isComplete());
        }
    }

    @Test
    void aPositionReservedForAnArrayMemberCannotBindAnotherNode() {
        var array = new Requirement(3, id("test:press"), List.of(in(ITEM, NORTH)),
                List.of(new MemberSpec(7, new BlockPos(2, 0, 0))));
        var singleton = item(9, "test:press");
        var base = candidate(1, "test:press", in(ITEM, NORTH));
        var member = candidate(3, "test:press", in(ITEM, NORTH));
        var plan = match(List.of(singleton, array), List.of(base, member));

        assertFalse(plan.isComplete());
        assertEquals(COMPATIBLE_DEVICES_EXHAUSTED, plan.slots().getFirst().missing());
        assertEquals(List.of(base.pos(), member.pos()), plan.slots().subList(1, 3).stream().map(s -> s.placement().pos()).toList());
    }

    @Test
    void respectsTheProbeBudgetAndDoesNotReturnMutablePlans() {
        var tank = candidate(255, "test:tank", out(FLUID, EAST));
        var chest = candidate(0, "minecraft:chest", in(ITEM, NORTH));
        var candidates = new AbstractList<Candidate>() {
            @Override public Candidate get(int index) {
                assertTrue(index < 256, "Read beyond the candidate budget");
                return index == 255 ? tank : chest;
            }

            @Override public int size() { return 257; }
        };
        var requirements = new ArrayList<>(List.of(new Requirement(16, null, List.of(out(FLUID, EAST)))));
        var plan = match(requirements, candidates);
        assertTrue(plan.truncated());
        assertTrue(plan.isComplete());
        assertEquals(tank.pos(), plan.slots().getFirst().placement().pos());
        assertFalse(match(requirements, candidates.subList(0, 256)).truncated());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().getFirst().placement().ports().clear());
    }

    private static ResourceLocation id(String value) { return ResourceLocation.parse(value); }

    private static DagGraph.Port port(int node, MediaType type, Direction side) {
        return new DagGraph.Port(node, type, side.ordinal());
    }

    private static Requirement item(int device, String block) {
        return new Requirement(device, block == null ? null : id(block), List.of(in(ITEM, NORTH)));
    }

    private static Candidate candidate(int x, String block, Need... ports) {
        return new Candidate(new BlockPos(x, 0, 0), id(block), (long) x * x, List.of(ports));
    }

    private static Need in(MediaType type, Direction side) { return new Need(type, side, true, false); }
    private static Need out(MediaType type, Direction side) { return new Need(type, side, false, true); }
}
