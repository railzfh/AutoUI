package dev.autoui.logistics.dag;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DagGraphCodecTest {
    @Test
    void roundTripsTheVersionOneFormatAndRetainsListOrder() {
        byte[] encoded = { 1, 3, 5, 1, 8, 1, 17, 1, 8, 0, 5, 1, 0, 3, 'a', ':', 'x' };
        var graph = new DagGraph(List.of(5, 1, 8),
                List.of(new DagGraph.Edge(17, 1, 8, List.of("a:x"), false, 5)));

        assertEquals(graph, DagGraphCodec.decode(encoded));
        assertArrayEquals(encoded, DagGraphCodec.encode(graph));
    }

    @Test
    void roundTripsTheLargestValidGraphPayload() {
        var filters = Collections.nCopies(16, "\u0800".repeat(128));
        var nodes = IntStream.range(0, 16).boxed().toList().reversed();
        var edges = new ArrayList<DagGraph.Edge>();
        for (int from = 0; from < 6; from++) {
            for (int to = 6; to < 10; to++) {
                edges.add(new DagGraph.Edge(edges.size(), from, to, filters, true, -1));
            }
        }
        var graph = new DagGraph(nodes, edges.reversed());

        assertEquals(graph, DagGraphCodec.decode(DagGraphCodec.encode(graph)));
    }

    @Test
    void rejectsUnknownVersionsTruncationAndTrailingDataInsteadOfReturningAnEmptyGraph() {
        byte[] encoded = { 1, 2, 0, 1, 1, 0, 0, 1, 1, -1, 0 };
        for (int length = 0; length < encoded.length; length++) {
            byte[] truncated = Arrays.copyOf(encoded, length);
            assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(truncated));
        }
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(Arrays.copyOf(encoded, encoded.length + 1)));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(new byte[] { 2, 0, 0 }));
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(null));
        assertEquals(new DagGraph(List.of(), List.of()), DagGraphCodec.decode(new byte[] { 1, 0, 0 }));
    }

    @Test
    void rejectsOversizedCountsBeforeTryingToReadTheirEntries() {
        assertLimitRejected(new byte[] { 1, 17 });
        assertLimitRejected(new byte[] { 1, 0, 25 });
        assertLimitRejected(new byte[] { 1, 2, 0, 1, 1, 0, 0, 1, 1, -1, 17 });
        assertLimitRejected(new byte[] { 1, 2, 0, 1, 1, 0, 0, 1, 1, -1, 1, 1, (byte) 129 });
        assertLimitRejected(new byte[150_000]);
    }

    @Test
    void rejectsMalformedStringsOverlongIdsAndNonBooleanFlagBytes() throws IOException {
        byte[] allowOne = { 1, 2, 0, 1, 1, 0, 0, 1, 1, -1, 1, 0, 1, (byte) 0xe0 };
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(allowOne));
        try (var buffer = new ByteArrayOutputStream(); var output = new DataOutputStream(buffer)) {
            output.write(allowOne, 0, 11);
            output.writeUTF("a".repeat(129));
            assertLimitRejected(buffer.toByteArray());
        }
        byte[] badFlag = { 1, 2, 0, 1, 1, 0, 0, 1, 2, -1, 0 };
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(badFlag));
    }

    @Test
    void validatesTheDecodedGraphEvenWhenTheBytesAreWellFormed() {
        byte[] cycle = { 1, 2, 0, 1, 2, 0, 0, 1, 1, -1, 0, 1, 1, 0, 0, -1, 0 };
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(cycle));
        assertTrue(error.getMessage().contains("Cycle"));

        byte[] unknownRelay = { 1, 2, 0, 1, 1, 0, 0, 1, 1, 2, 0 };
        assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(unknownRelay));
    }

    private static void assertLimitRejected(byte[] encoded) {
        var error = assertThrows(IllegalArgumentException.class, () -> DagGraphCodec.decode(encoded));
        assertTrue(error.getMessage().contains("limit"));
    }
}
