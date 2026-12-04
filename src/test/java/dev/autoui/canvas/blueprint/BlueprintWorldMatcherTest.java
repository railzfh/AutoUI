package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Candidate;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.RelativeNeed;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason.NO_COMPATIBLE_DEVICE;
import static dev.autoui.canvas.blueprint.BlueprintWorldMatcher.match;
import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintWorldMatcherTest {
    @Test
    void aPortableArrayMatchesSidedCapabilitiesInEachMembersOwnOrientation() {
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Rotated pair", List.of(new NodeSpec(0, id("test:press"),
                List.of(new DagGraph.Port(0, ITEM, 0), new DagGraph.Port(0, FLUID, 2)), false,
                ParallelDispatchMode.ROUND_ROBIN, List.of(new MemberSpec(7, new BlockPos(1, 0, 0))))), List.of());
        var primary = candidate(1, "test:press", in(ITEM, NORTH), in(FLUID, EAST));
        var rotated = candidate(2, "test:press", in(ITEM, WEST), in(FLUID, NORTH));
        var wrong = candidate(2, "test:press", in(ITEM, WEST), in(FLUID, SOUTH));
        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);

        var plan = match(requirements, List.of(primary, rotated));
        assertTrue(plan.isComplete());
        assertEquals(NORTH, plan.slots().getFirst().placement().ports().getFirst().side());
        assertEquals(WEST, plan.slots().getLast().placement().ports().getFirst().side());
        assertEquals(NORTH, plan.slots().getLast().placement().ports().getLast().side());
        assertFalse(match(requirements, List.of(primary, wrong)).isComplete());
    }

    @Test
    void anUnconnectedOutputOnlyPortDoesNotMatchAnInputOnlyDevice() {
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Output", List.of(
                new NodeSpec(0, id("test:cell"), List.of(new DagGraph.Port(0, ENERGY, 4, 2)))), List.of());
        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);
        var input = candidate(1, "test:cell", in(ENERGY, UP));
        var output = candidate(2, "test:cell", out(ENERGY, UP));
        assertFalse(match(requirements, List.of(input)).isComplete());
        assertEquals(output.pos(), match(requirements, List.of(input, output)).slots().getFirst().placement().pos());
    }

    @Test
    void sameNodeNeedsAllDeclaredPortsEvenIfAnEdgeIsDisabledOrAPortIsUnused() {
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Mixed", List.of(
                new NodeSpec(2, id("test:processor"), List.of(port(2, ITEM, DOWN), port(2, FLUID, WEST),
                        port(2, FLUID, EAST), port(2, ENERGY, NORTH))),
                new NodeSpec(7, null, List.of(port(7, ITEM, UP), port(7, FLUID, UP))),
                new NodeSpec(9, WorkflowBlueprint.RELAY_BLOCK, List.of())),
                List.of(new DagGraph.Edge(3, 2, 7, List.of(), true, 9, ITEM, face(DOWN), face(UP)),
                        new DagGraph.Edge(4, 2, 7, List.of(), false, DagGraph.NO_RELAY, FLUID, face(WEST), face(UP))));
        var all = List.of(out(ITEM, DOWN), out(FLUID, WEST), new Need(FLUID, EAST, false, false), new Need(ENERGY, NORTH, false, false));
        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);
        assertEquals(List.of(requirement(2, id("test:processor"), all),
                requirement(7, null, List.of(in(ITEM, UP), in(FLUID, UP))),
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
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Duplex", List.of(
                new NodeSpec(0, null, List.of(port(0, ENERGY, NORTH))),
                new NodeSpec(1, null, List.of(port(1, ENERGY, NORTH))),
                new NodeSpec(2, null, List.of(port(2, ENERGY, NORTH)))),
                List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, ENERGY, face(NORTH), face(NORTH)),
                        new DagGraph.Edge(1, 1, 2, List.of(), true, DagGraph.NO_RELAY, ENERGY, face(NORTH), face(NORTH))));
        var middle = BlueprintWorldMatcher.requirementsFrom(blueprint).get(1);
        var oneWay = candidate(1, "test:cell", out(ENERGY, NORTH), in(ENERGY, EAST));
        var duplex = candidate(2, "test:cell", new Need(ENERGY, NORTH, true, true));
        var plan = match(List.of(middle), List.of(oneWay, duplex));
        assertEquals(duplex.pos(), plan.slots().getFirst().placement().pos());
    }

    @Test
    void aDisabledFeedbackEdgeStillRequiresCapacityOnItsDestinationFace() {
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Return", List.of(
                new NodeSpec(0, id("test:exact_hint"), List.of(port(0, FLUID, UP), port(0, FLUID, NORTH))),
                new NodeSpec(1, null, List.of(port(1, FLUID, WEST)))),
                List.of(new DagGraph.Edge(7, 1, 0, List.of(), false, DagGraph.NO_RELAY, FLUID,
                        face(WEST), face(UP), EdgeRole.FEEDBACK, 3, ThresholdRule.NONE)));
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
        var plan = match(List.of(item(1, "test:battery"), requirement(16, null, List.of(out(ENERGY, EAST)))),
                List.of(shared, chest));

        assertTrue(plan.isComplete());
        assertEquals(chest.pos(), plan.slots().getFirst().placement().pos());
        assertEquals(shared.pos(), plan.slots().getLast().placement().pos());
    }

    @Test
    void exactHintCannotBypassTheRequiredSidedCapability() {
        var receiver = candidate(1, "test:cell", in(ENERGY, EAST));
        var cellOnWrongFace = new Candidate(new BlockPos(2, 0, 0), id("test:cell"), 4, List.of(out(ENERGY, NORTH)), NORTH);
        var generator = candidate(3, "test:generator", out(ENERGY, EAST));
        var plan = match(List.of(requirement(16, id("test:cell"), List.of(out(ENERGY, EAST)))),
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
                requirement(16, null, List.of(out(FLUID, EAST))));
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
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Parallel", List.of(new NodeSpec(4, id("test:press"),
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
        var array = requirement(3, id("test:press"), List.of(in(ITEM, NORTH)),
                List.of(new MemberSpec(7, new BlockPos(2, 0, 0))));
        var singleton = item(9, "test:press");
        var base = candidate(1, "test:press", in(ITEM, NORTH));
        var member = candidate(3, "test:press", in(ITEM, NORTH));
        var plan = match(List.of(singleton, array), List.of(base, member));

        assertFalse(plan.isComplete());
        assertFalse(plan.truncated());
        assertEquals(COMPATIBLE_DEVICES_EXHAUSTED, plan.slots().getFirst().missing());
        assertEquals(List.of(base.pos(), member.pos()), plan.slots().subList(1, 3).stream().map(s -> s.placement().pos()).toList());
    }

    @Test
    void repairsTwoArraysWhenTheNearestPairBlocksBothOuterPairs() {
        var candidates = IntStream.range(0, 4).mapToObj(x -> new Candidate(new BlockPos(x, 0, 0), id("test:press"),
                (long) (x - 1) * (x - 1), List.of(in(ITEM, NORTH)))).toList();
        var first = adjacentPair(0);
        var second = adjacentPair(1);

        var greedy = match(List.of(first), candidates);
        assertEquals(List.of(new BlockPos(1, 0, 0), new BlockPos(2, 0, 0)), positions(greedy.slots()));
        var repaired = match(List.of(first, second), candidates);
        assertTrue(repaired.isComplete());
        assertFalse(repaired.truncated());
        assertEquals(List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(2, 0, 0), new BlockPos(3, 0, 0)),
                positions(repaired.slots()));
        assertEquals(List.of(0, 1, 0, 1), repaired.slots().stream().map(Slot::memberId).toList());
        assertEquals(repaired, match(List.of(first, second), candidates.reversed()));
    }

    @Test
    void movesAnArrayOffTheOnlyDeviceThatCanServeASingleton() {
        var near = candidate(0, "test:press", in(ITEM, NORTH));
        var shared = candidate(1, "test:press", in(ITEM, NORTH), in(ENERGY, EAST));
        var far = candidate(3, "test:press", in(ITEM, NORTH));
        var member = candidate(4, "test:press", in(ITEM, NORTH));
        var singleton = requirement(1, null, List.of(in(ENERGY, EAST)));

        var plan = match(List.of(adjacentPair(0), singleton), List.of(near, shared, far, member));
        assertTrue(plan.isComplete());
        assertEquals(List.of(far.pos(), member.pos(), shared.pos()), positions(plan.slots()));
    }

    @Test
    void preservesGreedyArrayOrderWhenBothArraysAlreadyFit() {
        var energyPair = requirement(1, id("test:press"), List.of(in(ENERGY, EAST)),
                List.of(new MemberSpec(1, new BlockPos(1, 0, 0))));
        var candidates = List.of(
                candidate(0, "test:press", in(ITEM, NORTH), in(ENERGY, EAST)),
                candidate(1, "test:press", in(ITEM, NORTH), in(ENERGY, EAST)),
                candidate(3, "test:press", in(ITEM, NORTH), in(ENERGY, EAST)),
                candidate(4, "test:press", in(ITEM, NORTH), in(ENERGY, EAST)),
                candidate(6, "test:press", in(ITEM, NORTH)),
                candidate(7, "test:press", in(ITEM, NORTH)));

        var plan = match(List.of(adjacentPair(0), energyPair), candidates);
        assertTrue(plan.isComplete());
        assertEquals(List.of(BlockPos.ZERO, new BlockPos(1, 0, 0), new BlockPos(3, 0, 0), new BlockPos(4, 0, 0)),
                positions(plan.slots()));
    }

    @Test
    void reportsAnInconclusiveMatchWhenCompetingFormationsExhaustTheSearchBudget() {
        var requirements = IntStream.range(0, 13).mapToObj(BlueprintWorldMatcherTest::adjacentPair).toList();
        // Twelve interchangeable pairs and two isolated devices: enough positions, but not enough pairs.
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < 12; i++) {
            candidates.add(candidate(4 * i, "test:press", in(ITEM, NORTH)));
            candidates.add(candidate(4 * i + 1, "test:press", in(ITEM, NORTH)));
        }
        candidates.add(candidate(48, "test:press", in(ITEM, NORTH)));
        candidates.add(candidate(50, "test:press", in(ITEM, NORTH)));

        var plan = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> match(requirements, candidates));
        assertFalse(plan.isComplete());
        assertTrue(plan.truncated(), "a bounded search did not prove that the blueprint cannot be bound");
        assertEquals(COMPATIBLE_DEVICES_EXHAUSTED, plan.slots().getLast().missing());
        assertEquals(plan, match(requirements, candidates.reversed()));
    }

    @Test
    void largeConflictingFormationsReturnAUsefulPartialPlanWithinTheWorkBudget() {
        var requirements = IntStream.range(0, 400)
                .mapToObj(i -> adjacentPair(1_000_000_002 + i * 37)).toList();
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < 399; i++) {
            candidates.add(candidate(4 * i, "test:press", in(ITEM, NORTH)));
            candidates.add(candidate(4 * i + 1, "test:press", in(ITEM, NORTH)));
        }
        candidates.add(candidate(1600, "test:press", in(ITEM, NORTH)));
        candidates.add(candidate(1602, "test:press", in(ITEM, NORTH)));
        var plan = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> match(requirements, candidates));
        assertFalse(plan.isComplete());
        assertTrue(plan.truncated());
        assertEquals(800, plan.slots().size());
        assertEquals(798, plan.slots().stream().filter(slot -> slot.placement() != null).count());
    }

    @Test
    void draftEligibilityUsesTheFullStableId() {
        int first = 1_000_000_002, second = first + 32;
        var near = new Candidate(BlockPos.ZERO, id("minecraft:barrel"), 0, List.of(in(ITEM, NORTH)), NORTH, Set.of(second));
        var far = new Candidate(BlockPos.ZERO.east(), id("minecraft:barrel"), 1, List.of(in(ITEM, NORTH)), NORTH, Set.of(first));
        var plan = match(List.of(item(first, "minecraft:barrel"), item(second, "minecraft:barrel")), List.of(near, far));
        assertTrue(plan.isComplete());
        assertEquals(List.of(far.pos(), near.pos()), positions(plan.slots()));
    }

    @Test
    void respectsTheCandidateCapAndDoesNotReturnMutablePlans() {
        var tank = candidate(1023, "test:tank", out(FLUID, EAST));
        var chest = candidate(0, "minecraft:chest", in(ITEM, NORTH));
        var candidates = new AbstractList<Candidate>() {
            @Override public Candidate get(int index) {
                assertTrue(index < 1024, "Read beyond the candidate budget");
                return index == 1023 ? tank : chest;
            }

            @Override public int size() { return 1025; }
        };
        var requirements = new ArrayList<>(List.of(requirement(16, null, List.of(out(FLUID, EAST)))));
        var plan = match(requirements, candidates);
        assertTrue(plan.truncated());
        assertTrue(plan.isComplete());
        assertEquals(tank.pos(), plan.slots().getFirst().placement().pos());
        assertFalse(match(requirements, candidates.subList(0, 1024)).truncated());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().clear());
        assertThrows(UnsupportedOperationException.class, () -> plan.slots().getFirst().placement().ports().clear());
    }

    private static Requirement adjacentPair(int node) {
        return requirement(node, id("test:press"), List.of(in(ITEM, NORTH)),
                List.of(new MemberSpec(1, new BlockPos(1, 0, 0))));
    }

    private static List<BlockPos> positions(List<Slot> slots) {
        return slots.stream().map(slot -> slot.placement().pos()).toList();
    }

    private static ResourceLocation id(String value) { return ResourceLocation.parse(value); }

    private static DagGraph.Port port(int node, MediaType type, Direction side) {
        return new DagGraph.Port(node, type, face(side));
    }

    private static Requirement item(int device, String block) {
        return requirement(device, block == null ? null : id(block), List.of(in(ITEM, NORTH)));
    }

    private static int face(Direction side) { return RelativeFace.fromPhysical(NORTH, side).code(); }

    private static Requirement requirement(int id, ResourceLocation block, List<Need> ports) {
        return requirement(id, block, ports, List.of());
    }

    private static Requirement requirement(int id, ResourceLocation block, List<Need> ports, List<MemberSpec> members) {
        return new Requirement(id, block, ports.stream().map(port -> new RelativeNeed(port.type(),
                RelativeFace.fromPhysical(NORTH, port.side()), port.input(), port.output(), port.buffer())).toList(), members);
    }

    private static Candidate candidate(int x, String block, Need... ports) {
        return new Candidate(new BlockPos(x, 0, 0), id(block), (long) x * x, List.of(ports));
    }

    private static Need in(MediaType type, Direction side) { return new Need(type, side, true, false); }
    private static Need out(MediaType type, Direction side) { return new Need(type, side, false, true); }
}
