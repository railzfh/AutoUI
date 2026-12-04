package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagGraphCodecTest {
    @Test
    void refusesPriorGraphVersionsEvenWhenEmpty() {
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 1, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 2, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 3, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 4, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 5, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 6, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 7, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 8, 0, 0, 0, 0, 0, 0 }));
    }

    @Test
    void roundTripsTheTypedFormatAndRetainsListOrder() {
        byte[] encoded = { 10, 3, 5, 31, 8, 0, 2, 8, 1, 4, 1, 31, 1, 5, 2,
                1, 47, 31, 8, 1, 5, 4, 0, 5, 1, 0, 3, 'a', ':', 'x', 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        var graph = new DagGraph(List.of(5, 31, 8),
                List.of(new DagGraph.Edge(47, 31, 8, List.of("a:x"), false, 5, FLUID, 5, 4)),
                List.of(new DagGraph.Port(8, FLUID, 4, 1), new DagGraph.Port(31, FLUID, 5, 2)));

        assertEquals(graph, DagGraphCodec.decode(encoded));
        assertArrayEquals(encoded, DagGraphCodec.encode(graph));
    }

    @Test
    void roundTripsTheLargestValidGraphPayload() {
        var filters = Collections.nCopies(16, "m:" + "a".repeat(126) + "#" + "f".repeat(64));
        var nodes = IntStream.range(0, 32).boxed().toList().reversed();
        var ports = new ArrayList<DagGraph.Port>();
        for (int node : nodes) {
            for (var media : MediaType.values()) {
                for (int face = 0; face < 6; face++) ports.add(new DagGraph.Port(node, media, face));
            }
        }
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 6; from++) {
            for (int to = 24; to < 32; to++) {
                edges.add(new DagGraph.Edge(edges.size(), from, to, filters, true, -1, FLUID, 0, 5));
            }
        }
        var members = IntStream.range(1, 16).boxed().toList().reversed();
        var policies = new HashMap<Integer, NodePolicy>();
        var layout = new HashMap<Integer, CanvasPosition>();
        for (int node : nodes) {
            policies.put(node, new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, members));
            layout.put(node, new CanvasPosition(4096, node * 100));
        }
        var graph = new DagGraph(nodes, edges.reversed(), ports, policies, layout, ExecutionProfile.DEFAULT);

        byte[] encoded = DagGraphCodec.encode(graph);
        assertEquals(154_455, encoded.length);
        assertEquals(graph, DagGraphCodec.decode(encoded));
    }

    @Test
    void roundTripsHandoffAndSparseDispatchOrder() {
        byte[] encoded = {10, 2, 7, 5, 0, 2, 7, 0, 2, 3, 5, 0, 2, 3, 0, 2, 7, 1, 0, 0, 5, 0, 1, 2, 15, 3, 0};
        var handoff = new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of());
        var array = new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, List.of(15, 3));
        var graph = new DagGraph(List.of(7, 5), List.of(),
                List.of(new DagGraph.Port(7, MediaType.ITEM, 2), new DagGraph.Port(5, MediaType.ITEM, 2)),
                Map.of(7, handoff, 5, array), ExecutionProfile.DEFAULT);
        assertArrayEquals(encoded, DagGraphCodec.encode(graph));
        var decoded = DagGraphCodec.decode(encoded);
        assertEquals(handoff, decoded.policy(7));
        assertEquals(array, decoded.policy(5));
    }

    @Test
    void refusesMalformedNodePolicies() {
        byte[] lonePort = {10, 1, 5, 0, 1, 5, 0, 2, 3, 0};
        for (byte[] suffix : new byte[][]{
                {1, 4, 1, 0, 0}, {1, 5, 2, 0, 0}, {1, 5, 0, -1, 0},
                {1, 5, 0, 0, 16}, {1, 5, 0, 0, 1, 0}, {1, 5, 0, 0, 1, 16},
                {1, 5, 0, 0, 2, 3, 3}, {2, 5, 1, 0, 0, 5, 0, 1, 1, 3}}) {
            var bytes = Arrays.copyOf(lonePort, lonePort.length + suffix.length);
            System.arraycopy(suffix, 0, bytes, lonePort.length, suffix.length);
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(bytes));
        }
    }

    @Test
    void rejectsDuplicateForeignAndOutOfRangeCanvasCoordinates() {
        byte[] accepted = {10, 2, 1, 5, 0, 0, 0, 0, 2, 1, 16, 0, 0, 0, 5, 0, 0, 16, 0};
        assertEquals(Map.of(1, new CanvasPosition(4096, 0), 5, new CanvasPosition(0, 4096)),
                DagGraphCodec.decode(accepted).layout());
        for (var entry : new int[][] {{14, 1}, {14, 6}, {10, 17}}) {
            var corrupt = accepted.clone();
            corrupt[entry[0]] = (byte) entry[1];
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(corrupt));
        }
    }

    @Test
    void rejectsUnknownVersionsTruncationAndTrailingDataInsteadOfReturningAnEmptyGraph() {
        byte[] encoded = singleItemEdge();
        for (int length = 0; length < encoded.length; length++) {
            byte[] truncated = Arrays.copyOf(encoded, length);
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(truncated));
        }
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(Arrays.copyOf(encoded, encoded.length + 1)));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 11, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 9, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(null));
        assertEquals(new DagGraph(List.of(), List.of()), DagGraphCodec.decode(new byte[] { 10, 0, 0, 0, 0, 0, 0 }));
    }

    @Test
    void rejectsInvalidModesAndDirectionsInOtherwiseWellFormedPayloads() {
        for (int mode : new int[] {0, 1, 4, 255}) {
            var encoded = singleItemEdge();
            encoded[9] = (byte) mode;
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        }
        var encoded = singleItemEdge();
        encoded[13] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
    }

    @Test
    void rejectsCorruptRolePriorityAndThresholdFields() {
        for (int[] field : new int[][] {{0, 3}, {1, 4}, {2, 3}, {3, 2}, {3, 1}, {7, 1}}) {
            byte[] encoded = singleItemEdge();
            encoded[24 + field[0]] = (byte) field[1];
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        }
    }

    @Test
    void rejectsOversizedCountsBeforeTryingToReadTheirEntries() {
        assertLimitRejected(new byte[] { 10, 33 });
        assertLimitRejected(new byte[] { 10, 1, 0, 0, 25 });
        assertLimitRejected(new byte[] { 10, 0, 0, 0, 49 });
        assertLimitRejected(new byte[] { 10, 2, 0, 1, 0, 2, 0, 0, 2, 3, 1, 0, 3, 3, 1, 0, 0, 1, 0, 2, 3, 1, -1, 17 });
        assertLimitRejected(new byte[] { 10, 2, 0, 1, 0, 2, 0, 0, 2, 3, 1, 0, 3, 3, 1, 0, 0, 1, 0, 2, 3, 1, -1, 1, 0, (byte) 129 });
        assertLimitRejected(new byte[154_456]);
    }

    @Test
    void rejectsMalformedStringsOverlongIdsAndNonBooleanFlagBytes() throws IOException {
        byte[] allowOne = { 10, 2, 0, 1, 0, 2, 0, 0, 2, 3, 1, 0, 3, 3, 1, 0, 0, 1, 0, 2, 3, 1, -1, 1, 0, 1, (byte) 0xe0,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(allowOne));
        try (var buffer = new ByteArrayOutputStream(); var output = new DataOutputStream(buffer)) {
            output.write(allowOne, 0, 24);
            output.writeUTF("a".repeat(129));
            assertLimitRejected(buffer.toByteArray());
        }
        byte[] badFlag = singleItemEdge();
        badFlag[21] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(badFlag));
    }

    @Test
    void validatesTheDecodedGraphEvenWhenTheBytesAreWellFormed() {
        byte[] cycle = { 10, 2, 0, 1, 0, 2, 0, 0, 2, 3, 1, 0, 3, 3, 2,
                0, 0, 1, 0, 2, 3, 1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                1, 1, 0, 0, 3, 2, 0, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(cycle));
        assertTrue(error.getMessage().contains("Cycle"));

        byte[] unknownRelay = singleItemEdge();
        unknownRelay[22] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(unknownRelay));
    }

    @Test
    void implicitAndUndeclaredPortsCannotEnterThePersistentFormat() {
        var internal = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1)));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.encode(internal));
        byte[] implicit = { 10, 2, 0, 1, 0, 0, 1, 0, 0, 1, 0, -1, -1, 1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(implicit));
        byte[] wrongMedia = singleItemEdge();
        wrongMedia[18] = 1;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(wrongMedia));
    }

    private static void assertLimitRejected(byte[] encoded) {
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        assertTrue(error.getMessage().contains("limit"));
    }

    private static byte[] singleItemEdge() {
        return new byte[] { 10, 2, 0, 1, 0, 2, 0, 0, 2, 2, 1, 0, 3, 1, 1,
                0, 0, 1, 0, 2, 3, 1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    }
}
