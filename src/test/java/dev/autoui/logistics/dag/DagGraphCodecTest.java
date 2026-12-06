package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DagGraphCodecTest {
    private static final int EDGE_START = 35, ALLOW_COUNT = EDGE_START + 20, EDGE_POLICY = ALLOW_COUNT + 1;

    @Test
    void refusesPreV12GraphVersionsEvenWhenEmpty() {
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 1, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 2, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 3, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 4, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 5, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 6, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 7, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 8, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 9, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 10, 0, 0, 0, 0, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(hex("0b 00000000 00000000 00000000 00000000 00000000")));
    }

    @Test
    void roundTripsTheTypedFormatAndRetainsListOrder() {
        byte[] previous = hex("""
                0c 00000003 00000005 0000001f 00000008
                00000002 00000008 01 04 01 0000001f 01 05 02
                00000001 0000002f 0000001f 00000008 01 05 04 00 00000005 01 0003 613a78 00000000 00000000
                00000000 00000000
                """);
        var graph = new DagGraph(List.of(5, 31, 8),
                List.of(new DagGraph.Edge(47, 31, 8, List.of("a:x"), false, 5, FLUID, 5, 4)),
                List.of(new DagGraph.Port(8, FLUID, 4, 1), new DagGraph.Port(31, FLUID, 5, 2)));

        var current = previous.clone();
        current[0] = 13;
        assertEquals(graph, DagGraphCodec.decode(previous));
        assertEquals(graph, DagGraphCodec.decode(current));
        assertArrayEquals(current, DagGraphCodec.encode(graph));
    }

    @Test
    void roundTripsManyPortsAndMaximumWidthFilters() {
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
        assertTrue(encoded.length > 150_000);
        assertEquals(graph, DagGraphCodec.decode(encoded));
    }

    @Test
    void storagePreflightAndEncodingRejectTheSameOversizedGraph() {
        var filters = Collections.nCopies(16, "m:" + "a".repeat(126) + "#" + "f".repeat(64));
        var nodes = IntStream.range(0, 112).boxed().toList();
        var ports = nodes.stream().map(id -> new DagGraph.Port(id, FLUID, 0)).toList();
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 64; from++) {
            for (int to = 64; to < 112; to++) {
                edges.add(new DagGraph.Edge(edges.size(), from, to, filters, true, -1, FLUID, 0, 0));
            }
        }
        var graph = new DagGraph(nodes, edges, ports);
        assertThrows(DagGraphCodec.StorageLimitExceeded.class, () -> DagGraphCodec.checkBudget(graph));
        assertThrows(DagGraphCodec.StorageLimitExceeded.class, () -> DagGraphCodec.encode(graph));
    }

    @Test
    void roundTripsHandoffAndSparseDispatchOrder() {
        byte[] encoded = hex("""
                0d 00000002 00000007 00000005
                00000002 00000007 00 02 03 00000005 00 02 03
                00000000
                00000002 00000007 01 00 00 00000005 00 01 02 0f03
                00000000
                """);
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
    void upgradeFromShippingV12PreservesOrderAndCanStoreSixtyFourMembersUnderTheBaseProfile() {
        byte[] shipping = hex("""
                0c 00000001 00000005 00000000 00000000
                00000001 00000005 00 01 0f 0f0102030405060708090a0b0c0d0e
                00000000
                """);
        var original = DagGraphCodec.decode(shipping);
        assertEquals(List.of(15, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14), original.policy(5).members());
        var upgraded = new ArrayList<>(original.policy(5).members());
        IntStream.rangeClosed(16, 63).forEach(upgraded::add);
        var policy = new NodePolicy(false, ParallelDispatchMode.PRIORITY_FILL, upgraded);
        var wide = new DagGraph(original.nodes(), original.edges(), original.ports(), Map.of(5, policy),
                ExecutionProfile.DEFAULT);

        assertEquals(policy, DagGraphCodec.decode(DagGraphCodec.encode(wide)).policy(5));
        assertThrows(IllegalArgumentException.class,
                () -> new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of(63, 63)));
    }

    @Test
    void refusesMalformedNodePolicies() {
        var lonePort = "0c 00000001 00000005 00000001 00000005 00 02 03 00000000 ";
        for (String suffix : List.of(
                "00000001 00000004 01 00 00", "00000001 00000005 02 00 00", "00000001 00000005 00 ff 00",
                "00000001 00000005 00 00 40", "00000001 00000005 00 00 01 00", "00000001 00000005 00 00 01 40",
                "00000001 00000005 00 00 02 0303", "00000002 00000005 01 00 00 00000005 00 01 01 03")) {
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(hex(lonePort + suffix + " 00000000")));
        }
    }

    @Test
    void rejectsDuplicateForeignAndOutOfRangeCanvasCoordinates() {
        byte[] accepted = hex("0c 00000002 00000001 00000005 00000000 00000000 00000000 00000002 00000001 1000 0000 00000005 0000 1000");
        assertEquals(Map.of(1, new CanvasPosition(4096, 0), 5, new CanvasPosition(0, 4096)),
                DagGraphCodec.decode(accepted).layout());
        for (var entry : new int[][] {{40, 1}, {40, 6}, {33, 17}}) {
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
        byte[] future = encoded.clone();
        future[0] = 14;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(future));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(null));
        assertEquals(new DagGraph(List.of(), List.of()), DagGraphCodec.decode(hex("0c 00000000 00000000 00000000 00000000 00000000")));
        assertEquals(new DagGraph(List.of(), List.of()), DagGraphCodec.decode(hex("0d 00000000 00000000 00000000 00000000 00000000")));
    }

    @Test
    void rejectsInvalidModesAndDirectionsInOtherwiseWellFormedPayloads() {
        for (int mode : new int[] {0, 1, 4, 255}) {
            var encoded = singleItemEdge();
            encoded[23] = (byte) mode;
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        }
        var encoded = singleItemEdge();
        encoded[30] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
    }

    @Test
    void rejectsCorruptRolePriorityAndThresholdFields() {
        for (int[] field : new int[][] {{0, 3}, {1, 4}, {2, 3}, {3, 2}, {3, 1}, {7, 1}}) {
            byte[] encoded = singleItemEdge();
            encoded[EDGE_POLICY + field[0]] = (byte) field[1];
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        }
    }

    @Test
    void rejectsOversizedCountsBeforeTryingToReadTheirEntries() {
        assertLimitRejected(hex("0c 7fffffff"));
        assertLimitRejected(hex("0c ffffffff"));
        assertLimitRejected(hex("0c 00000001 00000000 00000019"));
        assertLimitRejected(hex("0c 00000000 00000000 7fffffff"));
        var allowList = singleItemEdge();
        allowList[ALLOW_COUNT] = 17;
        assertLimitRejected(allowList);
        assertLimitRejected(new byte[8 * 1024 * 1024 + 1]);
    }

    @Test
    void rejectsMalformedStringsOverlongIdsAndNonBooleanFlagBytes() throws IOException {
        byte[] allowOne = hex("""
                0c 00000002 00000000 00000001 00000002 00000000 00 02 02 00000001 00 03 01
                00000001 00000000 00000000 00000001 00 02 03 01 ffffffff 01 0001 e0
                00000000 00000000 00000000 00000000
                """);
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(allowOne));
        try (var buffer = new ByteArrayOutputStream(); var output = new DataOutputStream(buffer)) {
            output.write(allowOne, 0, ALLOW_COUNT + 1);
            output.writeUTF("a".repeat(129));
            assertLimitRejected(buffer.toByteArray());
        }
        byte[] badFlag = singleItemEdge();
        badFlag[EDGE_START + 15] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(badFlag));
    }

    @Test
    void validatesTheDecodedGraphEvenWhenTheBytesAreWellFormed() {
        byte[] cycle = hex("""
                0c 00000002 00000000 00000001 00000002 00000000 00 02 03 00000001 00 03 03
                00000002
                00000000 00000000 00000001 00 02 03 01 ffffffff 00 00000000 00000000
                00000001 00000001 00000000 00 03 02 00 ffffffff 00 00000000 00000000
                00000000 00000000
                """);
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(cycle));
        assertTrue(error.getMessage().contains("Cycle"));

        byte[] unknownRelay = singleItemEdge();
        Arrays.fill(unknownRelay, EDGE_START + 16, EDGE_START + 20, (byte) 0);
        unknownRelay[EDGE_START + 19] = 2;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(unknownRelay));
    }

    @Test
    void implicitAndUndeclaredPortsCannotEnterThePersistentFormat() {
        var internal = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1)));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.encode(internal));
        byte[] implicit = singleItemEdge();
        implicit[EDGE_START + 13] = -1;
        implicit[EDGE_START + 14] = -1;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(implicit));
        byte[] wrongMedia = singleItemEdge();
        wrongMedia[EDGE_START + 12] = 1;
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(wrongMedia));
    }

    private static void assertLimitRejected(byte[] encoded) {
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        assertTrue(error.getMessage().contains("limit"));
    }

    private static byte[] singleItemEdge() {
        return hex("""
                0c 00000002 00000000 00000001 00000002 00000000 00 02 02 00000001 00 03 01
                00000001 00000000 00000000 00000001 00 02 03 01 ffffffff 00 00000000 00000000
                00000000 00000000
                """);
    }

    private static byte[] hex(String data) { return HexFormat.of().parseHex(data.replaceAll("\\s+", "")); }
}
