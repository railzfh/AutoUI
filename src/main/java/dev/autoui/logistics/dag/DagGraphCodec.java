package dev.autoui.logistics.dag;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;

/**
 * Versioned binary form for logical graphs; world bindings and legacy data are stored separately.
 * Version 1 stores a version byte, node count and IDs, then edge count and edges. Each edge stores
 * byte-sized ID/from/to/enabled/relay/allowlist count, followed by {@link DataOutputStream#writeUTF}
 * item IDs. Only the relay byte is signed.
 */
public final class DagGraphCodec {
    private static final int VERSION = 1;
    private static final int MAX_ITEM_BYTES = 3 * DagGraph.MAX_ITEM_ID_LENGTH;
    private static final int MAX_PAYLOAD_BYTES = 3 + DagGraph.MAX_NODES
            + DagGraph.MAX_EDGES * (6 + DagGraph.MAX_ALLOW * (Short.BYTES + MAX_ITEM_BYTES));

    private DagGraphCodec() {}

    public static byte[] encode(DagGraph graph) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeByte(VERSION);
            output.writeByte(graph.nodes().size());
            for (int id : graph.nodes()) output.writeByte(id);
            output.writeByte(graph.edges().size());
            for (var edge : graph.edges()) {
                output.writeByte(edge.id());
                output.writeByte(edge.from());
                output.writeByte(edge.to());
                output.writeBoolean(edge.enabled());
                output.writeByte(edge.relay());
                output.writeByte(edge.allow().size());
                for (var item : edge.allow()) output.writeUTF(item);
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }

    /** Rejects unknown, malformed or invalid graph data, without supplying a fallback graph. */
    public static DagGraph decode(byte[] bytes) {
        if (bytes == null) throw new IllegalArgumentException("Missing graph payload");
        if (bytes.length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Graph payload exceeds size limit");
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = input.readUnsignedByte();
            if (version != VERSION) throw new IllegalArgumentException("Unsupported graph version: " + version);
            int nodeCount = readCount(input, DagGraph.MAX_NODES, "Node");
            var nodes = new ArrayList<Integer>(nodeCount);
            for (int i = 0; i < nodeCount; i++) nodes.add(input.readUnsignedByte());

            int edgeCount = readCount(input, DagGraph.MAX_EDGES, "Edge");
            var edges = new ArrayList<DagGraph.Edge>(edgeCount);
            for (int i = 0; i < edgeCount; i++) edges.add(readEdge(input));
            if (input.read() != -1) throw new IllegalArgumentException("Trailing bytes in graph payload");
            return new DagGraph(nodes, edges);
        } catch (IOException error) {
            throw new IllegalArgumentException("Malformed graph payload", error);
        }
    }

    private static DagGraph.Edge readEdge(DataInputStream input) throws IOException {
        int id = input.readUnsignedByte();
        int from = input.readUnsignedByte();
        int to = input.readUnsignedByte();
        int enabled = input.readUnsignedByte();
        if (enabled > 1) throw new IllegalArgumentException("Invalid enabled flag on edge " + id);
        int relay = input.readByte();
        int count = readCount(input, DagGraph.MAX_ALLOW, "Allowlist");
        var allow = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            // Bound the modified UTF length prefix before readUTF allocates its buffer.
            input.mark(Short.BYTES);
            if (input.readUnsignedShort() > MAX_ITEM_BYTES) {
                throw new IllegalArgumentException("Encoded item ID exceeds size limit");
            }
            input.reset();
            allow.add(input.readUTF());
        }
        return new DagGraph.Edge(id, from, to, allow, enabled == 1, relay);
    }

    private static int readCount(DataInputStream input, int maximum, String name) throws IOException {
        int count = input.readUnsignedByte();
        if (count > maximum) throw new IllegalArgumentException(name + " count exceeds limit " + maximum);
        return count;
    }
}
