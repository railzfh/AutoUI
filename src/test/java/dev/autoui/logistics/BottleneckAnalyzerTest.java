package dev.autoui.logistics;

import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class BottleneckAnalyzerTest {
    @BeforeAll
    static void bootstrap() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void starvationTracesUpstreamAndSkipsBothDownstreamAndHealthySiblings() {
        var line = line(1, 5, edge(0, 0, 2), edge(1, 1, 2), edge(2, 2, 3), edge(3, 3, 4));
        sample(line, 0, THRESHOLD_IDLE, 0);
        sample(line, 1, FLOWING, -1);
        sample(line, 2, STARVED, 2);
        sample(line, 3, FAULTED, 4);
        var cause = analyze(line).get(2).cause();
        assertEquals(0, cause.edge());
        assertEquals(0, cause.node());
        assertEquals(THRESHOLD_IDLE, cause.state());
    }

    @Test
    void backpressureTracesDownstreamAndSkipsAnotherMedium() {
        var energy = new Edge(1, 1, 2, List.of(), true, -1, ENERGY, 0, 0);
        var line = line(1, 4, edge(0, 0, 1), energy, edge(2, 1, 3));
        sample(line, 0, BACKPRESSURED, 1);
        sample(line, 1, FAULTED, 2);
        sample(line, 2, BACKPRESSURED, 3);
        assertEquals(2, analyze(line).get(0).cause().edge());
        assertEquals(3, analyze(line).get(0).cause().node());
    }

    @Test
    void aDifferentFaceWithoutSharedBackingEvidenceStopsBothDirections() {
        var line = line(1, 3,
                new Edge(0, 0, 1, List.of(), true, -1, ITEM, 2, 2),
                new Edge(1, 1, 2, List.of(), true, -1, ITEM, 3, 2));
        assertBothDirectionsStayAtTheBuffer(line);
    }

    @Test
    void matchingFacesOnAnArrayDoNotProveThatBothEdgesUsedTheSameMember() {
        var line = line(1, 3, Map.of(1, new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(4))),
                edge(0, 0, 1), edge(1, 1, 2));
        assertBothDirectionsStayAtTheBuffer(line);
    }

    private static void assertBothDirectionsStayAtTheBuffer(Line line) {
        sample(line, 0, BACKPRESSURED, 1);
        sample(line, 1, BACKPRESSURED, 2);
        assertEquals(0, analyze(line).get(0).cause().edge(), "downstream continuity needs storage evidence");

        sample(line, 0, STARVED, 0);
        sample(line, 1, STARVED, 1);
        assertEquals(1, analyze(line).get(1).cause().edge(), "upstream continuity needs storage evidence");
    }

    @Test
    void feedbackCycleDoesNotInventAnEndpointAndDoesNotHideARealExit() {
        var feedback = new Edge(2, 2, 0, List.of(), true, -1, ITEM, -1, -1,
                EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
        var line = line(1, 4, edge(0, 0, 1), edge(1, 1, 2), feedback, edge(3, 2, 3));
        sample(line, 0, BACKPRESSURED, 1);
        sample(line, 1, BACKPRESSURED, 2);
        sample(line, 2, BACKPRESSURED, 0);
        assertEquals(0, analyze(line).get(0).cause().edge(), "a loop alone has no stronger root");
        sample(line, 3, FAULTED, 3);
        assertEquals(3, analyze(line).get(0).cause().edge());
    }

    @Test
    void crossesOnlyAdvertisedDirectionAndAuthorizedPeerEdges() {
        var main = line(1, 2, edge(0, 0, 1));
        var peer = line(2, 3, edge(0, 1, 0), edge(Integer.MAX_VALUE, 0, 2));
        sample(main, 0, BACKPRESSURED, 1);
        sample(peer, 0, FAULTED, 1);
        sample(peer, Integer.MAX_VALUE, BACKPRESSURED, 2);
        var endpoint = new DagHandoffIndex.Endpoint(peer, 0, peer.dag.devices.get(0),
                peer.dag.graph.edges(), Map.of(), 0, 0);
        var link = new DagHandoffIndex.Link(endpoint, DagNetwork.PeerDirection.DOWNSTREAM,
                Map.of(new DagHandoffIndex.PortUse(ITEM, Direction.NORTH, false),
                        List.of(peer.dag.graph.edgeById(Integer.MAX_VALUE))));
        var visible = BottleneckAnalyzer.analyze(main, 10, (line, node) -> node == 1 ? List.of(link) : List.of(),
                (line, edge) -> true).get(0).cause();
        assertEquals(Integer.MAX_VALUE, visible.edge());
        assertEquals(BACKPRESSURED, visible.state());
        assertEquals(new EdgeDiagnostic.Handoff(1, "line-2", 0, new BlockPos(2, 64, 0)), visible.handoff());
        var hidden = BottleneckAnalyzer.analyze(main, 10, (line, node) -> List.of(link),
                (line, edge) -> false).get(0).cause();
        assertEquals(0, hidden.edge());
        assertNull(hidden.handoff());
    }

    @Test
    void stopOverridesActivityWithoutErasingDeliveriesOrConcealingAPermanentFault() {
        var line = line(1, 3, edge(0, 0, 1), edge(1, 1, 2));
        assertTrue(analyze(line).isEmpty(), "unattempted running edges are unknown");
        line.dag.edgeTelemetry(0).record(10, FLOWING, 8, -1);
        line.dag.edge(1).fault = "lost";
        line.running = false;
        var snapshot = analyze(line);
        assertEquals(GATED_OFF, snapshot.get(0).state());
        assertEquals(8, snapshot.get(0).windowUnits());
        assertEquals(FAULTED, snapshot.get(1).state());
        assertEquals(-1, snapshot.get(1).windowUnits());
    }

    @Test
    void aDeferredEdgeKeepsItsLastIdleEvidenceButNeverCreditsExpiredDeliveries() {
        var line = line(1, 2, edge(0, 0, 1));
        line.dag.edgeTelemetry(0).record(10, FLOWING, 8, -1);
        line.dag.edgeTelemetry(0).record(20, STARVED, 0, 0);
        for (int i = 0; i < 8; i++) {
            DagDispatch.run(null, null, line, (scope, data, current, edge, observation, budget) -> {
                observation.state = "empty";
                return 0;
            });
        }

        var sample = BottleneckAnalyzer.analyze(line, 159, (other, node) -> List.of(), (other, edge) -> false).get(0);
        assertEquals(STARVED, sample.state());
        assertEquals(0, sample.windowUnits());
        assertEquals(0, sample.cause().node());
    }

    private static Map<Integer, EdgeDiagnostic> analyze(Line line) {
        return BottleneckAnalyzer.analyze(line, 10, (other, node) -> List.of(), (other, edge) -> false);
    }

    private static void sample(Line line, int edge, EdgeDiagnostic.State state, int node) {
        line.dag.edgeTelemetry(edge).record(10, state, state == FLOWING ? 1 : 0, node);
    }

    private static Edge edge(int id, int from, int to) {
        return new Edge(id, from, to, List.of(), true, -1);
    }

    private static Line line(int id, int size, Edge... edges) {
        return line(id, size, Map.of(), edges);
    }

    private static Line line(int id, int size, Map<Integer, NodePolicy> policies, Edge... edges) {
        var line = new Line(id, "");
        var nodes = IntStream.range(0, size).boxed().toList();
        var devices = new HashMap<Integer, Device>();
        for (int node : nodes) devices.put(node, new Device(new BlockPos(node, 64, 0),
                ResourceLocation.withDefaultNamespace("barrel"), Direction.NORTH, Direction.NORTH));
        var members = new HashMap<Integer, Map<Integer, Device>>();
        policies.forEach((node, policy) -> {
            var primary = devices.get(node);
            var extra = new HashMap<Integer, Device>();
            for (int member : policy.members()) {
                extra.put(member, new Device(primary.pos().above(member), primary.block(), primary.input(), primary.output()));
            }
            members.put(node, extra);
        });
        var ports = Stream.of(edges).filter(edge -> edge.fromFace() >= 0).flatMap(edge -> Stream.of(
                new DagGraph.Port(edge.from(), edge.type(), edge.fromFace()),
                new DagGraph.Port(edge.to(), edge.type(), edge.toFace()))).distinct().toList();
        line.installGraph(new DagLineState(new DagGraph(nodes, List.of(edges), ports, policies, line.profile), devices, members));
        line.running = true;
        return line;
    }
}
