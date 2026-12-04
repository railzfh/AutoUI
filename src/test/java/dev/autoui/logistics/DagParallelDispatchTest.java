package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static dev.autoui.logistics.ParallelDispatch.Outcome.*;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.dag.ParallelDispatchMode.*;
import static org.junit.jupiter.api.Assertions.*;

class DagParallelDispatchTest {
    @BeforeAll
    static void bootstrapItems() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void roundRobinRotatesBothEndsIndependentlyInDeclaredOrder() {
        var dispatch = new ParallelDispatch();
        var pairs = new ArrayList<String>();
        for (int turn = 0; turn < 6; turn++) {
            dispatch.run(new int[]{0, 5, 2}, ROUND_ROBIN, new int[]{0, 9}, ROUND_ROBIN, (from, to) -> {
                pairs.add(from + ":" + to);
                return USED;
            });
        }
        assertEquals(List.of("0:0", "5:9", "2:0", "0:9", "5:0", "2:9"), pairs);
    }

    @Test
    void roundRobinDoesNotStarveAReceiverThatOnlyOneSourceCanUse() {
        var dispatch = new ParallelDispatch();
        int[] sources = {0, 7}, targets = {0, 9, 3};
        int[] delivered = new int[targets.length];
        for (int turn = 0; turn < 12; turn++) {
            dispatch.run(sources, ROUND_ROBIN, targets, ROUND_ROBIN, (from, to) -> {
                if ((from == 7) != (to == 3)) return INCOMPATIBLE;
                delivered[to == 0 ? 0 : to == 9 ? 1 : 2]++;
                return USED;
            });
        }
        assertEquals(6, delivered[2], "source 7 served its only receiver on half the turns");
        assertEquals(6, delivered[0] + delivered[1], "source 0 served the other half");
        assertTrue(delivered[0] > 0 && delivered[1] > 0, "both receivers compatible with source 0 must be served");
    }

    @Test
    void priorityKeepsTheEarlierMembersUntilOneSideCannotTransfer() {
        var dispatch = new ParallelDispatch();
        var pairs = new ArrayList<String>();
        int[] source = {0, 7, 1}, target = {0, 9, 3};
        for (int turn = 0; turn < 2; turn++) {
            dispatch.run(source, PRIORITY_FILL, target, PRIORITY_FILL, (from, to) -> {
                pairs.add(from + ":" + to);
                return USED;
            });
        }
        dispatch.run(source, PRIORITY_FILL, target, PRIORITY_FILL, (from, to) -> {
            pairs.add(from + ":" + to);
            return from == 0 ? NEXT_SOURCE : to != 3 ? NEXT_TARGET : USED;
        });
        assertEquals(List.of("0:0", "0:0", "0:0", "7:0", "7:9", "7:3"), pairs);
    }

    @Test
    void oneVisitReachesTheOnlyHealthyPairWithoutExpandingTheMemberProduct() {
        var dispatch = new ParallelDispatch();
        int[] members = IntStream.range(0, 16).toArray();
        int[] attempts = {0}, deliveries = {0};
        dispatch.run(members, ROUND_ROBIN, members, ROUND_ROBIN, (from, to) -> {
            attempts[0]++;
            if (from != 15) return NEXT_SOURCE;
            if (to != 15) return NEXT_TARGET;
            deliveries[0]++;
            return USED;
        });
        assertEquals(1, deliveries[0]);
        assertEquals(31, attempts[0], "each miss consumes a candidate on just one side");
    }

    @Test
    void suspendedPrioritySweepReachesLateMembersWithoutRecheckingThePrefix() {
        var dispatch = new ParallelDispatch();
        int[] members = {0, 3, 7, 12};
        var missed = new ArrayList<String>();
        int[] delivered = {0};
        for (int slice = 0; slice < 5 && delivered[0] == 0; slice++) {
            int[] remaining = {2};
            dispatch.run(members, PRIORITY_FILL, members, PRIORITY_FILL, (from, to) -> {
                if (remaining[0]-- == 0) return DEFERRED;
                if (from == 12 && to == 12) {
                    delivered[0]++;
                    return USED;
                }
                missed.add(from + ":" + to);
                return from == 12 ? NEXT_TARGET : NEXT_SOURCE;
            });
        }
        assertEquals(1, delivered[0], "one logical visit makes progress across small slices");
        assertEquals(List.of("0:0", "3:0", "7:0", "12:0", "12:3", "12:7"), missed);
    }

    @Test
    void suspendedPairSpecificRetryDoesNotRestartThePreferredReceivers() {
        var dispatch = new ParallelDispatch();
        int[] members = {0, 7};
        var attempted = new ArrayList<String>();
        for (int slice = 0; slice < 2; slice++) {
            int[] remaining = {2};
            dispatch.run(members, PRIORITY_FILL, members, PRIORITY_FILL, (from, to) -> {
                if (remaining[0]-- == 0) return DEFERRED;
                attempted.add(from + ":" + to);
                return from == 7 ? USED : INCOMPATIBLE;
            });
        }
        assertEquals(List.of("0:0", "0:7", "7:0"), attempted);
    }

    @Test
    void suspendedMatrixDoesNotResetItsLinearVisitLimit() {
        var dispatch = new ParallelDispatch();
        int[] sources = {0, 7}, targets = {0, 9, 10};
        dispatch.run(sources, ROUND_ROBIN, targets, ROUND_ROBIN, (from, to) -> INCOMPATIBLE);

        var attempted = new ArrayList<String>();
        int[] paused = {0};
        for (int slice = 0; slice < 4; slice++) {
            int[] remaining = {1};
            dispatch.run(sources, ROUND_ROBIN, targets, ROUND_ROBIN, (from, to) -> {
                if (remaining[0]-- == 0) {
                    paused[0]++;
                    return DEFERRED;
                }
                attempted.add(from + ":" + to);
                return NEXT_TARGET;
            });
        }
        assertEquals(List.of("0:0", "0:9", "0:10", "7:0"), attempted);
        assertEquals(3, paused[0], "the fourth pair completes the original logical visit");
    }

    @Test
    void sparseRoundRobinMatrixResumesUnderTheLinearVisitLimit() {
        var dispatch = new ParallelDispatch();
        int[] members = IntStream.range(0, 16).toArray();
        int[] attempts = {0}, deliveries = {0};
        for (int turn = 0; turn < 16 && deliveries[0] == 0; turn++) {
            attempts[0] = 0;
            dispatch.run(members, ROUND_ROBIN, members, ROUND_ROBIN, (from, to) -> {
                attempts[0]++;
                if (from != 15 || to != 15) return INCOMPATIBLE;
                deliveries[0]++;
                return USED;
            });
            assertTrue(attempts[0] <= 31, "one visit must not enumerate the member matrix");
        }
        assertEquals(1, deliveries[0], "a search across visits reaches the only compatible pair");
    }

    @Test
    void materialRejectionAtEveryTargetDoesNotPermanentlyStarveAnotherSource() {
        var dispatch = new ParallelDispatch();
        var delivered = new ArrayList<Integer>();
        for (int turn = 0; turn < 3 && delivered.isEmpty(); turn++) {
            dispatch.run(new int[]{0, 1, 2}, PRIORITY_FILL, new int[]{0, 1, 2}, PRIORITY_FILL, (from, to) -> {
                if (from == 2 && to == 1) {
                    delivered.add(from);
                    return USED;
                }
                return INCOMPATIBLE;
            });
        }
        assertEquals(List.of(2), delivered);
    }

    @Test
    void aRestockedPrioritySourceCanUseItsSecondReceiverBeforeAnOlderRetry() {
        var dispatch = new ParallelDispatch();
        int[] members = {0, 1};
        dispatch.run(members, PRIORITY_FILL, members, PRIORITY_FILL, (from, to) -> INCOMPATIBLE);

        var delivered = new ArrayList<String>();
        dispatch.run(members, PRIORITY_FILL, members, PRIORITY_FILL, (from, to) -> {
            if (from == to) return INCOMPATIBLE;
            delivered.add(from + ":" + to);
            return USED;
        });
        assertEquals(List.of("0:1"), delivered);
    }

    @Test
    void worldBindingsRejectMissingMembersDuplicatePositionsAndDifferentBlockTypes() {
        var graph = arrayGraph();
        var primary = Map.of(0, device(0, "barrel"), 1, device(5, "barrel"));
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> new DagLineState(graph, primary)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new DagLineState(graph, primary, Map.of(0, Map.of(4, primary.get(1))))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new DagLineState(graph, primary, Map.of(0, Map.of(4, device(1, "chest"))))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new DagLineState(graph, primary, Map.of(0, Map.of(4, device(129, "barrel"))))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new DagLineState(graph, primary, Map.of(0, Map.of(1, device(1, "barrel"))))));
    }

    @Test
    void takingASnapshotOfBindingsDoesNotAllowMembersToBeReplacedFromOutside() {
        var additions = new HashMap<>(Map.of(4, device(1, "barrel")));
        var line = new DagLineState(arrayGraph(), Map.of(0, device(0, "barrel"), 1, device(5, "barrel")),
                Map.of(0, additions));
        additions.clear();

        assertEquals(device(1, "barrel"), line.members.get(0).get(4));
        assertEquals("healthy", line.memberStatus(0, 4));
        assertEquals("missing", line.memberStatus(0, 1));
        assertThrows(UnsupportedOperationException.class, () -> line.members.get(0).clear());
    }

    @Test
    void aCapabilityFaultStaysOnItsMemberUntilThatMemberIsProbedSuccessfully() {
        var graph = new DagGraph(List.of(0, 1), List.of(
                new DagGraph.Edge(1, 0, 1, List.of(), true, -1, ITEM, 0, 0),
                new DagGraph.Edge(65, 0, 1, List.of(), true, -1, ITEM, 1, 1)),
                List.of(new DagGraph.Port(0, ITEM, 0), new DagGraph.Port(1, ITEM, 0),
                        new DagGraph.Port(0, ITEM, 1), new DagGraph.Port(1, ITEM, 1)),
                arrayGraph().policies(), ExecutionProfile.DEFAULT);
        var line = new DagLineState(graph, Map.of(0, device(0, "barrel"), 1, device(5, "barrel")),
                Map.of(0, Map.of(4, device(1, "barrel"))));
        line.memberFault(0, 4, 65, true);
        line.observeMember(0, 4, Availability.AVAILABLE); // A readable handle does not prove the operation succeeded.
        line.memberFault(0, 4, 1, false);
        assertEquals("fault", line.memberStatus(0, 4));
        assertFalse(line.edgeMemberFault(graph.scheduleIndex(1)));
        assertTrue(line.edgeMemberFault(graph.scheduleIndex(65)));
        assertEquals("healthy", line.memberStatus(0, 0));
        assertEquals("healthy", line.memberStatus(1, 0));
        line.memberFault(0, 4, 65, false);
        assertEquals("healthy", line.memberStatus(0, 4));
    }

    private static DagGraph arrayGraph() {
        return new DagGraph(List.of(0, 1), List.of(), List.of(),
                Map.of(0, new NodePolicy(false, ROUND_ROBIN, List.of(4))), ExecutionProfile.DEFAULT);
    }

    private static DagLineState.Device device(int x, String block) {
        return new DagLineState.Device(new BlockPos(x, 0, 0), ResourceLocation.withDefaultNamespace(block),
                Direction.NORTH, Direction.NORTH);
    }
}
