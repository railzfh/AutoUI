package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionProfileTest {
    @Test
    void defaultProfileBatchesEachMediumWithoutSettingFixedGraphLimits() {
        assertTrue(ExecutionProfile.DEFAULT.allowCrossCanvasHandoff());
        var expected = new ExecutionProfile(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                Set.of(ITEM, FLUID, ENERGY, CHEMICAL), true, true,
                8, 256, 8000, 32768, 20, 16, 128, 16, 8, 8000, 8);
        assertEquals(expected, ExecutionProfile.DEFAULT);
        assertEquals(24, expected.maxPortsPerNode());
        var compatibilityConstructor = new ExecutionProfile(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                Set.of(ITEM, FLUID, ENERGY, CHEMICAL), true, true,
                8, 256, 8000, 32768, 20, 16, 128, 16, 8);
        assertEquals(expected, compatibilityConstructor);
    }

    @Test
    void chemicalBudgetAndBackoffHaveIndependentHardLimits() {
        assertEquals(0, chemistry(0, 1).chemicalBudgetPerTurn());
        assertEquals(1, chemistry(0, 1).maxBackoffMultiplier());
        assertThrows(IllegalArgumentException.class, () -> chemistry(-1, 8));
        assertThrows(IllegalArgumentException.class, () -> chemistry(128_001, 8));
        assertThrows(IllegalArgumentException.class, () -> chemistry(1000, 0));
        assertThrows(IllegalArgumentException.class, () -> chemistry(1000, 9));
    }

    @Test
    void upgradesChangeAllFourTurnBudgetsWithoutRaisingTheAttemptLimit() {
        var profile = ExecutionProfile.controller(4, 8, 64, 32);
        assertEquals(4, profile.intervalTicks());
        assertEquals(8, profile.maxEdgeAttempts());
        assertEquals(2_048, profile.maxItems());
        assertEquals(64_000, profile.maxFluid());
        assertEquals(262_144, profile.maxEnergy());
        assertEquals(64_000, profile.chemicalBudgetPerTurn());
        assertEquals(64, profile.maxParallelMembersPerNode());
        assertEquals(32, profile.controllerRadius());
    }

    @Test
    void aSingleMachineProfileDisallowsHandoffEvenWithRoomForPeers() {
        var profile = new ExecutionProfile(4, 3, 3, Set.of(ITEM), false, false,
                2, 4, 0, 0, 40, 32, 64, 1, 2);
        var nodes = List.of(0);
        var single = new DagGraph(nodes, List.of(), List.of(), Map.of(), profile);
        assertEquals(NodePolicy.DEFAULT, single.policy(0));
        var two = new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(1));
        assertEquals(two, new DagGraph(nodes, List.of(), List.of(), Map.of(0, two), profile).policy(0));
        var handoff = new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of());
        var buffer = new DagGraph(nodes, List.of(), List.of(), Map.of(0, handoff), ExecutionProfile.DEFAULT);
        assertThrows(IllegalArgumentException.class, () -> buffer.validate(profile));
    }

    @Test
    void graphHostCannotSetImpossibleArrayOrPeerLimits() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> arrayLimits(0, 0)),
                () -> assertThrows(IllegalArgumentException.class, () -> arrayLimits(65, 0)),
                () -> assertThrows(IllegalArgumentException.class, () -> arrayLimits(1, -1)),
                () -> assertThrows(IllegalArgumentException.class, () -> arrayLimits(16, 9)));
    }

    @Test
    void snapshotsAllowedMediaAndPreservesStableIdsUnderSmallerBudgets() {
        var allowed = EnumSet.of(ITEM);
        var profile = profile(2, 1, 2, allowed);
        allowed.add(FLUID);
        assertEquals(Set.of(ITEM), profile.allowedMedia());
        assertThrows(UnsupportedOperationException.class, () -> profile.allowedMedia().clear());

        var edge = itemEdge(47, 31, 30);
        var graph = new DagGraph(List.of(30, 31), List.of(edge), List.of(), profile);
        assertEquals(List.of(31, 30), graph.order());
        assertEquals(1, graph.orderedEdges().size());
    }

    @Test
    void rejectsEachGraphBudgetIndependentlyIncludingUnusedPorts() {
        var nodes = List.of(29, 30, 31);
        var chain = List.of(itemEdge(46, 31, 29), itemEdge(47, 29, 30));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, chain, List.of(), profile(2, 2, 3, Set.of(ITEM))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, chain, List.of(), profile(3, 1, 3, Set.of(ITEM))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, chain, List.of(), profile(3, 2, 2, Set.of(ITEM))));
        assertThrows(IllegalArgumentException.class,
                () -> new DagGraph(nodes, chain, List.of(), profile(3, 2, 3, Set.of(FLUID))));
        var graph = new DagGraph(nodes, List.of(), List.of(new DagGraph.Port(31, FLUID, 2)));
        assertThrows(IllegalArgumentException.class, () -> graph.validate(profile(3, 2, 3, Set.of(ITEM))));
    }

    @Test
    void aRestrictedProfileCannotExceedAnyHardLimit() {
        var media = Set.of(ITEM);
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> profile(-1, 48, 8, media)),
                () -> assertThrows(IllegalArgumentException.class, () -> profile(32, -1, 8, media)),
                () -> assertThrows(IllegalArgumentException.class, () -> profile(32, 48, -1, media)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 9, 8, 1000, 4096, 20, 64, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 4097, 1000, 4096, 20, 64, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 8, 128_001, 4096, 20, 64, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 8, 1000, 524_289, 20, 64, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 8, 1000, 4096, 1, 64, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 8, 1000, 4096, 20, 65, 128)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, 8, 8, 1000, 4096, 20, 64, 129)),
                () -> assertThrows(IllegalArgumentException.class, () -> runtime(false, false, -1, 8, 1000, 4096, 20, 64, 128)));
    }

    private static DagGraph.Edge itemEdge(int id, int from, int to) {
        return new DagGraph.Edge(id, from, to, List.of(), true, -1);
    }

    private static ExecutionProfile profile(int nodes, int edges, int depth, Set<MediaType> media) {
        return new ExecutionProfile(nodes, edges, depth, media, false, false, 2, 2, 100, 128, 40, 16, 32);
    }

    private static ExecutionProfile chemistry(int budget, int backoff) {
        return new ExecutionProfile(32, 48, 8, Set.of(CHEMICAL), false, false,
                8, 0, 0, 0, 20, 64, 128, 1, 0, budget, backoff);
    }

    private static ExecutionProfile arrayLimits(int members, int peers) {
        return new ExecutionProfile(32, 48, 8, Set.of(ITEM), true, true, 8, 8, 1000, 4096,
                20, 64, 128, members, peers);
    }

    private static ExecutionProfile runtime(boolean feedback, boolean handoff, int attempts, int items, int fluid,
                                            int energy, int interval, int controller, int direct) {
        return new ExecutionProfile(32, 48, 8, Set.of(ITEM), feedback, handoff, attempts, items, fluid, energy,
                interval, controller, direct);
    }
}
