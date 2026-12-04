package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static dev.autoui.logistics.dag.EdgeRole.*;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class DagDispatchTest {
    @BeforeAll
    static void bootstrapItems() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void mixedSixtyFourLineLoadRespectsProfileCapAndPreservesEveryBusyTurn() {
        var unrestricted = measureLoad(1);
        var adaptive = measureLoad(8);
        assertEquals(64 * 64, unrestricted[0], "the control profile must attempt every turn");
        assertTrue(adaptive[0] * 10 <= unrestricted[0] * 3, "at least 70% fewer attempted transfers");
        assertEquals(4 * 64, unrestricted[1]);
        assertEquals(unrestricted[1], adaptive[1], "no productive turn is deferred");
    }

    private static int[] measureLoad(int cap) {
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, false,
                8, 8, 1000, 4096, 20, 64, 128, 1, 0, 1000, cap);
        var totals = new int[2];
        for (int n = 0; n < 64; n++) {
            var line = line(profile, List.of(edge(0, 0, 1, ITEM, 0, 0, NORMAL, 0)));
            boolean busy = n < 4;
            DagDispatch.EdgeStep attempt = (scope, data, current, edge, observation, budget) -> {
                totals[0]++;
                observation.state = busy ? "moved" : "empty";
                observation.moved = busy ? 1 : 0;
                totals[1] += observation.moved;
                return observation.moved;
            };
            for (int i = 0; i < 64; i++) DagDispatch.run(null, null, line, attempt);
        }
        return totals;
    }

    @Test
    void rotatingWindowsNeverServeLowerPriorityBeforeAProductiveHigherBucket() {
        var line = line(1, 0, 0, 1, List.of(
                edge(9, 3, 2, ENERGY, 1, 0, FEEDBACK, 0),
                edge(4, 0, 2, ENERGY, 0, 0, NORMAL, 3),
                edge(1, 1, 2, ENERGY, 0, 0, OVERFLOW, 3)));
        tryEachTurn(line, 5, List.of(9), List.of(9), List.of(9), List.of(9), List.of(9));
    }

    @Test
    void lastRestockedFeedbackClaimsTheSharedTankBeforeFreshStockAtDefaultLimits() {
        var edges = new ArrayList<Edge>();
        var tanks = new FluidTank[10];
        for (int node = 0; node < tanks.length; node++) tanks[node] = new FluidTank(1000);
        for (int id = 0; id < 8; id++) edges.add(edge(id, id, 9, FLUID, 0, 1, FEEDBACK, 0));
        edges.add(edge(8, 8, 9, FLUID, 0, 2, NORMAL, 3));
        tanks[8].setFluid(new FluidStack(Fluids.WATER, 1000));
        var line = line(ExecutionProfile.DEFAULT, edges);
        var visited = new ArrayList<Integer>();
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            visited.add(edge.id());
            var result = MediaCapabilityAdapter.transferFluid(tanks[edge.from()], budget,
                    sample -> true, 0, () -> tanks[edge.to()]);
            observation.moved = result.moved();
            return result.moved();
        };
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), visited);
        assertEquals(0, tanks[9].getFluidAmount());
        visited.clear();
        tanks[7].setFluid(new FluidStack(Fluids.WATER, 1000));

        DagDispatch.run(null, null, line, step);

        assertEquals(1000, tanks[8].getFluidAmount(), "fresh stock must not fill the shared tank first");
        assertEquals(0, tanks[7].getFluidAmount());
        assertEquals(1000, tanks[9].getFluidAmount());
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), visited);
    }

    @Test
    void quietHigherPeersAndAnotherMediumAtTheSameTankAllGetTurns() {
        var line = line(2, 0, 1, 1, List.of(
                edge(9, 0, 5, ENERGY, 0, 0, FEEDBACK, 3),
                edge(8, 1, 5, ENERGY, 0, 0, FEEDBACK, 3),
                edge(7, 2, 5, ENERGY, 0, 0, FEEDBACK, 3),
                edge(6, 3, 5, ENERGY, 0, 0, FEEDBACK, 3),
                edge(0, 4, 5, FLUID, 0, 0, NORMAL, 0)));
        var visited = new ArrayList<Integer>();
        for (int turn = 0; turn < 7; turn++) {
            var thisTurn = new ArrayList<Integer>();
            DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                thisTurn.add(edge.id());
                if (edge.id() == 0) observation.moved = budget;
                return observation.moved;
            });
            assertTrue(thisTurn.size() <= 2);
            visited.addAll(thisTurn);
        }
        assertTrue(visited.containsAll(List.of(6, 7, 8, 9, 0)));
    }

    @Test
    void oneAttemptCanReachAnUnrelatedEdgeButNotFreshStockCompetingWithQuietFeedback() {
        var line = line(1, 0, 1, 0, List.of(
                edge(2, 0, 2, FLUID, 0, 1, FEEDBACK, 0),
                edge(0, 1, 2, FLUID, 0, 2, NORMAL, 0),
                edge(1, 3, 4, FLUID, 0, 0, NORMAL, 0)));
        var tried = new ArrayList<Integer>();
        boolean[] restocked = {false};
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            observation.moved = edge.id() != 2 || restocked[0] ? budget : 0;
            return observation.moved;
        };

        DagDispatch.run(null, null, line, step);
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(2, 1), tried);
        restocked[0] = true;
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(2, 1, 2), tried);
        assertEquals(1, line.dag.edge(2).moved);
    }

    @Test
    void aStableIdWakeReopensTheMatchingQuietSchedulePosition() {
        var line = line(1, 0, 1, 0, List.of(
                edge(6, 5, 20, FLUID, 0, 2, NORMAL, 0),
                edge(3, 1, 2, FLUID, 0, 0, NORMAL, 3),
                edge(47, 31, 20, FLUID, 0, 1, FEEDBACK, 0)));
        var tried = new ArrayList<Integer>();
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            observation.state = "empty";
            observation.moved = tried.size() == 1 ? 0 : budget;
            return observation.moved;
        };

        DagDispatch.run(null, null, line, step);
        assertEquals(1L << 47, line.dag.waitingEdgeIds(), "handoff sees the ID, not schedule position zero");
        line.dag.backoff.wakeNext(1L << 47, 20);
        DagDispatch.run(null, null, line, step);

        assertEquals(List.of(47, 47), tried);
        assertEquals(0L, line.dag.waitingEdgeIds());
    }

    @Test
    void overflowCannotTakeTheOnlyAttemptFromAQuietNormalEdgeOnAnotherSourceFace() {
        var line = line(1, 0, 0, 1, List.of(
                edge(2, 0, 1, ENERGY, 1, 0, NORMAL, 0),
                edge(0, 0, 2, ENERGY, 2, 0, OVERFLOW, 3)));
        var tried = new ArrayList<Integer>();
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            observation.moved = tried.size() == 1 ? 0 : budget;
            return observation.moved;
        };

        DagDispatch.run(null, null, line, step);
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(2, 2), tried);
        assertEquals(1, line.dag.edge(2).moved);
    }

    @Test
    void spareAttemptsCheckDeferredFeedbackBeforeFreshStockCanUseTheRemainingBudget() {
        var line = line(3, 0, 10, 0, List.of(
                edge(8, 0, 3, FLUID, 0, 0, FEEDBACK, 3),
                edge(9, 1, 3, FLUID, 0, 0, FEEDBACK, 3),
                edge(4, 3, 4, FLUID, 1, 0, NORMAL, 3),
                edge(0, 2, 3, FLUID, 0, 2, NORMAL, 0)));
        var tried = new ArrayList<Integer>();
        boolean[] restocked = {false};
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            observation.moved = edge.id() == 4 || (edge.id() == 8 && restocked[0]) ? 1
                    : edge.id() == 0 ? budget : 0;
            return observation.moved;
        };
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(8, 9, 4), tried);
        tried.clear();
        restocked[0] = true;

        DagDispatch.run(null, null, line, step);

        assertEquals(List.of(8, 9, 0), tried);
        assertEquals(9, line.dag.edge(0).moved);
    }

    @Test
    void aSingleUnitOfBudgetCanReachTheNextPeerWithoutLettingOverflowJumpIt() {
        var line = line(3, 0, 0, 1, List.of(
                edge(2, 0, 3, ENERGY, 0, 0, NORMAL, 3),
                edge(3, 1, 3, ENERGY, 0, 0, NORMAL, 3),
                edge(0, 2, 3, ENERGY, 0, 0, OVERFLOW, 3)));
        var tried = new ArrayList<Integer>();
        DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            return edge.id() == 2 ? 0 : budget;
        });
        assertEquals(List.of(2, 3), tried);
    }

    @Test
    void oneAttemptCannotCheckAQuietHigherPriorityEdgeAndServeItsCompetitor() {
        var line = line(1, 0, 0, 1, List.of(
                edge(2, 0, 2, ENERGY, 0, 1, NORMAL, 3), edge(0, 1, 2, ENERGY, 0, 2, NORMAL, 0)));
        var tried = new ArrayList<Integer>();
        boolean[] restocked = {false};
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            return edge.id() == 0 || restocked[0] ? budget : 0;
        };
        DagDispatch.run(null, null, line, step);
        DagDispatch.run(null, null, line, step);
        restocked[0] = true;
        DagDispatch.run(null, null, line, step);
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(2, 2, 2, 2), tried);
    }

    @Test
    void feedbackBarrierProvesAnUntriedCompetitorCannotExtractThisTurn() {
        var line = line(3, 0, 10, 0, List.of(
                edge(4, 2, 0, FLUID, 0, 0, FEEDBACK, 0),
                edge(2, 0, 3, FLUID, 1, 1, NORMAL, 3),
                edge(0, 1, 3, FLUID, 0, 2, NORMAL, 0)));
        var tried = new ArrayList<Integer>();

        DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            observation.moved = 1;
            return 1;
        });

        assertEquals(List.of(4, 0), tried);
    }

    @Test
    void feedbackDeliveryBlocksOtherFacesButNotOtherMediaAndResetsNextTurn() {
        var line = line(3, 8, 0, 8, List.of(
                edge(4, 1, 0, ITEM, 1, 1, FEEDBACK, 0), edge(1, 0, 1, ITEM, 2, 2, NORMAL, 0),
                edge(2, 0, 1, ENERGY, 2, 2, NORMAL, 0)));
        var tried = new ArrayList<Integer>();
        DagDispatch.EdgeStep step = (scope, data, current, edge, observation, budget) -> {
            tried.add(edge.id());
            // Only the first pass writes to the real feedback destination.
            if (tried.size() == 1) observation.moved = 1;
            return observation.moved;
        };
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(4, 2), tried);
        DagDispatch.run(null, null, line, step);
        assertEquals(List.of(4, 2, 4, 1, 2), tried);
    }

    @Test
    void ordinaryPeersRetainTopologicalChainingAndOneUnitRoundRobin() {
        var sameTurn = line(2, 8, 0, 0, List.of(
                edge(0, 1, 2, ITEM, 0, 0, NORMAL, 0), edge(47, 0, 1, ITEM, 0, 0, NORMAL, 0)));
        tryEachTurn(sameTurn, 1, List.of(47, 0));
        var oneUnit = line(2, 0, 0, 1, List.of(
                edge(1, 0, 1, ENERGY, 0, 0, NORMAL, 0), edge(4, 0, 2, ENERGY, 0, 0, NORMAL, 0)));
        tryEachTurn(oneUnit, 4, List.of(1), List.of(4), List.of(1), List.of(4));
    }

    @Test
    void inTransitItemsAreRetriedEvenBeforeThePriorIdleDeadline() {
        var line = line(1, 8, 0, 0, List.of(edge(47, 0, 1, ITEM, 0, 0, NORMAL, 0)));
        for (int turn = 0; turn < 8; turn++) {
            DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                observation.state = "empty";
                return 0;
            });
        }
        assertEquals(8, line.dag.backoffMultiplier(47));
        line.dag.edge(47).pending = new ItemStack(Items.IRON_INGOT, 2);
        for (int i = 0; i < 8; i++) {
            DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                observation.state = "held";
                return 0;
            });
            assertEquals(1, line.dag.backoffMultiplier(47));
            assertEquals(2, line.dag.edge(47).pending.getCount());
            assertEquals("held", line.dag.edge(47).state);
            line.dag.edge(47).state = "waiting";
        }
    }

    @Test
    void recoveryUsesSparseEdgeIdsAndQuarantinesAnOrphanedStack() {
        var low = edge(5, 1, 2, ITEM, 0, 0, NORMAL, 0);
        var high = edge(47, 31, 3, ITEM, 0, 0, NORMAL, 3);
        var line = line(1, 8, 0, 0, List.of(low, high));
        line.dag.edge(47).pending = new ItemStack(Items.IRON_INGOT, 3);
        line.dag.edge(5).fault = "rejected";
        line.dag.edge(5).faultLocation(2, 0);
        var saved = new CompoundTag();
        DagLineStore.write(saved, line.dag, RegistryAccess.EMPTY);
        var buffers = saved.getList("dag_transit", Tag.TAG_COMPOUND);
        assertEquals(5, buffers.getCompound(0).getInt("id"));
        assertEquals(47, buffers.getCompound(1).getInt("id"));

        var graph = line.dag.graph;
        var logical = saved.getCompound("dag");
        logical.putByteArray("logical", DagGraphCodec.encode(new DagGraph(graph.nodes(), List.of(high, low), graph.ports())));
        var restored = DagLineStore.read(saved, RegistryAccess.EMPTY);
        assertTrue(restored.valid());
        assertEquals(3, restored.edge(47).pending.getCount());
        assertEquals(2, restored.edge(5).telemetryFaultNode);
        assertTrue(restored.edge(5).pending.isEmpty());

        logical.putByteArray("logical", DagGraphCodec.encode(new DagGraph(graph.nodes(), List.of(low), graph.ports())));
        var quarantined = DagLineStore.read(saved, RegistryAccess.EMPTY);
        assertFalse(quarantined.valid());
        assertEquals(0, quarantined.pendingCount());
        assertEquals(buffers, quarantined.invalidTransit);
    }

    @Test
    void incompleteSearchesAndFaultsNeitherEnterNorInheritSleep() {
        var line = line(1, 8, 0, 0, List.of(edge(3, 0, 1, ITEM, 0, 0, NORMAL, 0)));
        var tried = new ArrayList<String>();
        for (var state : List.of("waiting", "unavailable")) {
            for (int i = 0; i < 8; i++) {
                DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                    tried.add(state);
                    observation.state = state;
                    return 0;
                });
                assertEquals(1, line.dag.backoffMultiplier(3));
            }
        }
        assertEquals(16, tried.size(), "each inconclusive or failed attempt is retried at base frequency");
    }

    @SafeVarargs
    private static void tryEachTurn(LiveLineData.Line line, int turns, List<Integer>... expected) {
        for (int turn = 0; turn < turns; turn++) {
            var visited = new ArrayList<Integer>();
            DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                visited.add(edge.id());
                observation.moved = budget;
                return budget;
            });
            assertEquals(expected[turn], visited);
        }
    }

    private static LiveLineData.Line line(int attempts, int items, int fluid, int energy, List<Edge> edges) {
        return line(new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, false,
                attempts, items, fluid, energy, 20, 64, 128), edges);
    }

    private static LiveLineData.Line line(ExecutionProfile profile, List<Edge> edges) {
        var nodes = edges.stream().flatMap(edge -> Stream.of(edge.from(), edge.to())).distinct().toList();
        var ports = edges.stream().flatMap(edge -> Stream.of(new DagGraph.Port(edge.from(), edge.type(), edge.fromFace()),
                new DagGraph.Port(edge.to(), edge.type(), edge.toFace()))).distinct().toList();
        var devices = nodes.stream().collect(Collectors.toMap(id -> id, id -> new DagLineState.Device(
                new BlockPos(id, 0, 0), ResourceLocation.withDefaultNamespace("barrel"), Direction.NORTH, Direction.SOUTH)));
        var line = new LiveLineData.Line(1, "", profile);
        line.dag = new DagLineState(new DagGraph(nodes, edges, ports, profile), devices);
        line.running = true;
        return line;
    }

    private static Edge edge(int id, int from, int to, MediaType type, int fromFace, int toFace, EdgeRole role, int priority) {
        return new Edge(id, from, to, List.of(), true, -1, type, fromFace, toFace, role, priority, ThresholdRule.NONE);
    }
}
