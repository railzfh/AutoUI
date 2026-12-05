package dev.autoui.logistics.dag;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Versioned binary form for logical graphs; world bindings and transit are stored separately.
 * Stable IDs are independent of execution indices and of the multiplayer wire format.
 */
public final class DagGraphCodec {
    private static final int WAVE_25_VERSION = 12, VERSION = 13;
    private static final int WAVE_25_MAX_MEMBER_ID = 15;
    private static final MediaType[] MEDIA = MediaType.values();
    private static final EdgeRole[] ROLES = EdgeRole.values();
    private static final ThresholdRule.Mode[] MODES = ThresholdRule.Mode.values();
    private static final ThresholdRule.Unit[] UNITS = ThresholdRule.Unit.values();
    private static final ParallelDispatchMode[] DISPATCH_MODES = ParallelDispatchMode.values();
    private static final int HEADER_BYTES = 1 + 5 * Integer.BYTES;
    private static final int PORT_BYTES = Integer.BYTES + 3;
    private static final int MIN_EDGE_BYTES = 5 * Integer.BYTES + 9;
    private static final int MIN_POLICY_BYTES = Integer.BYTES + 3;
    private static final int POSITION_BYTES = Integer.BYTES + 2 * Short.BYTES;
    public static final int MAX_PAYLOAD_BYTES = 8 * 1024 * 1024;
    public static final int MAX_EDGE_RECORDS = MAX_PAYLOAD_BYTES / MIN_EDGE_BYTES;

    private DagGraphCodec() {}

    public static final class StorageLimitExceeded extends IllegalArgumentException {
        private StorageLimitExceeded() { super("Graph payload exceeds the 8 MiB storage byte limit"); }
    }

    public static byte[] encode(DagGraph graph) {
        var bytes = new ByteArrayOutputStream();
        writeGraph(graph, bytes);
        return bytes.toByteArray();
    }

    /** Preflight live graph publication without allocating a saved payload. */
    public static void checkBudget(DagGraph graph) {
        writeGraph(graph, OutputStream.nullOutputStream());
    }

    private static void writeGraph(DagGraph graph, OutputStream sink) {
        long minimumSize = (long) HEADER_BYTES + (long) graph.nodes().size() * Integer.BYTES
                + (long) graph.ports().size() * PORT_BYTES + (long) graph.edges().size() * MIN_EDGE_BYTES
                + (long) graph.policies().size() * MIN_POLICY_BYTES + (long) graph.layout().size() * POSITION_BYTES;
        checkSize(minimumSize);
        try (var output = new DataOutputStream(sink)) {
            output.writeByte(VERSION);
            output.writeInt(graph.nodes().size());
            for (int id : graph.nodes()) output.writeInt(id);
            output.writeInt(graph.ports().size());
            for (var port : graph.ports()) {
                output.writeInt(port.node());
                output.writeByte(port.type().ordinal());
                output.writeByte(port.face());
                output.writeByte(port.mode());
            }
            output.writeInt(graph.edges().size());
            for (var edge : graph.edges()) {
                writeEdge(output, edge);
                checkSize(output.size());
            }
            output.writeInt(graph.policies().size());
            for (int id : graph.nodes()) {
                var policy = graph.policies().get(id);
                if (policy == null) continue;
                output.writeInt(id);
                output.writeBoolean(policy.handoff());
                output.writeByte(policy.mode().ordinal());
                output.writeByte(policy.members().size());
                for (int member : policy.members()) output.writeByte(member);
                checkSize(output.size());
            }
            output.writeInt(graph.layout().size());
            for (int id : graph.nodes()) {
                var position = graph.position(id);
                if (position == null) continue;
                output.writeInt(id);
                output.writeShort(position.x());
                output.writeShort(position.y());
                checkSize(output.size());
            }
            checkSize(output.size());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void checkSize(long bytes) {
        if (bytes > MAX_PAYLOAD_BYTES) throw new StorageLimitExceeded();
    }

    private static void writeEdge(DataOutputStream output, DagGraph.Edge edge) throws IOException {
        if (edge.fromFace() == DagGraph.DEFAULT_FACE) {
            throw new IllegalArgumentException("Persistent edges require explicit ports");
        }
        output.writeInt(edge.id());
        output.writeInt(edge.from());
        output.writeInt(edge.to());
        output.writeByte(edge.type().ordinal());
        output.writeByte(edge.fromFace());
        output.writeByte(edge.toFace());
        output.writeBoolean(edge.enabled());
        output.writeInt(edge.relay());
        if (edge.filter().isEmpty()) {
            output.writeByte(edge.allow().size());
            for (var filter : edge.allow()) {
                output.writeShort(filter.length());
                output.writeBytes(filter);
            }
        } else {
            output.writeByte(EdgeFilterCodec.MARKER);
            EdgeFilterCodec.write(output, edge.filter());
        }
        output.writeByte(edge.role().ordinal());
        output.writeByte(edge.priority());
        output.writeByte(edge.threshold().mode().ordinal());
        output.writeByte(edge.threshold().unit().ordinal());
        output.writeInt(edge.threshold().value());
    }

    /** Rejects unknown, malformed or invalid graph data, without supplying a fallback graph. */
    public static DagGraph decode(byte[] bytes) {
        return decode(bytes, RegistryAccess.EMPTY);
    }

    public static DagGraph decode(byte[] bytes, HolderLookup.Provider registries) {
        if (bytes == null) throw new IllegalArgumentException("Missing graph payload");
        checkSize(bytes.length);
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = input.readUnsignedByte();
            if (version != WAVE_25_VERSION && version != VERSION) {
                throw new IllegalArgumentException("Unsupported graph version: " + version);
            }
            int maxMemberId = version == WAVE_25_VERSION ? WAVE_25_MAX_MEMBER_ID : NodePolicy.MAX_MEMBER_ID;
            int nodeCount = readCount(input, Integer.MAX_VALUE, Integer.BYTES, "Node");
            var nodes = new ArrayList<Integer>(nodeCount);
            for (int i = 0; i < nodeCount; i++) nodes.add(input.readInt());

            int portCount = readCount(input, (long) nodeCount * DagGraph.MAX_PORTS_PER_NODE, PORT_BYTES, "Port");
            var ports = new ArrayList<DagGraph.Port>(portCount);
            for (int i = 0; i < portCount; i++) {
                ports.add(new DagGraph.Port(input.readInt(), readMedia(input), readFace(input), input.readUnsignedByte()));
            }
            int edgeCount = readCount(input, MAX_EDGE_RECORDS, MIN_EDGE_BYTES, "Edge");
            var edges = new ArrayList<DagGraph.Edge>(edgeCount);
            for (int i = 0; i < edgeCount; i++) edges.add(readEdge(input, registries));
            int policyCount = readCount(input, nodeCount, MIN_POLICY_BYTES, "Node policy");
            var policies = new HashMap<Integer, NodePolicy>(policyCount);
            for (int i = 0; i < policyCount; i++) {
                int id = input.readInt();
                if (policies.containsKey(id)) {
                    throw new IllegalArgumentException("Duplicate node policy");
                }
                int handoff = input.readUnsignedByte();
                if (handoff > 1) throw new IllegalArgumentException("Invalid handoff flag");
                var mode = readEnum(input, DISPATCH_MODES, "dispatch mode");
                int count = readSmallCount(input, maxMemberId, "Member count");
                var members = new ArrayList<Integer>(count);
                for (int member = 0; member < count; member++) members.add(readSmallCount(input, maxMemberId, "Member ID"));
                policies.put(id, new NodePolicy(handoff == 1, mode, members));
            }
            int positioned = readCount(input, nodeCount, POSITION_BYTES, "Canvas position");
            var layout = new HashMap<Integer, CanvasPosition>(positioned);
            for (int i = 0; i < positioned; i++) {
                int id = input.readInt();
                if (layout.containsKey(id)) {
                    throw new IllegalArgumentException("Duplicate canvas position");
                }
                layout.put(id, new CanvasPosition(input.readUnsignedShort(), input.readUnsignedShort()));
            }
            if (input.read() != -1) throw new IllegalArgumentException("Trailing bytes in graph payload");
            return new DagGraph(nodes, edges, ports, policies, layout, ExecutionProfile.DEFAULT);
        } catch (IOException error) {
            throw new IllegalArgumentException("Malformed graph payload", error);
        }
    }

    private static DagGraph.Edge readEdge(DataInputStream input, HolderLookup.Provider registries) throws IOException {
        int id = input.readInt();
        int from = input.readInt();
        int to = input.readInt();
        var type = readMedia(input);
        int fromFace = readFace(input), toFace = readFace(input);
        int enabled = input.readUnsignedByte();
        if (enabled > 1) throw new IllegalArgumentException("Invalid enabled flag on edge " + id);
        int relay = input.readInt();
        int count = input.readUnsignedByte();
        var allow = new ArrayList<String>();
        var filter = EdgeFilter.NONE;
        if (count == EdgeFilterCodec.MARKER) filter = EdgeFilterCodec.read(input, type, registries);
        else {
            if (count > (type == MediaType.ENERGY ? 0 : DagGraph.MAX_ALLOW)) throw new IllegalArgumentException("Allowlist exceeds limit");
            for (int i = 0; i < count; i++) {
                int length = input.readUnsignedShort();
                if (length > DagGraph.maxFilterLength(type)) throw new IllegalArgumentException("Filter exceeds size limit");
                byte[] ascii = new byte[length];
                input.readFully(ascii);
                allow.add(new String(ascii, StandardCharsets.US_ASCII));
            }
        }
        var role = readEnum(input, ROLES, "edge role");
        int priority = readSmallCount(input, DagGraph.MAX_PRIORITY, "Edge priority");
        var mode = readEnum(input, MODES, "threshold mode");
        var unit = readEnum(input, UNITS, "threshold unit");
        return new DagGraph.Edge(id, from, to, allow, enabled == 1, relay, type, fromFace, toFace,
                role, priority, new ThresholdRule(mode, unit, input.readInt()), filter);
    }

    private static MediaType readMedia(DataInputStream input) throws IOException {
        return readEnum(input, MEDIA, "media type");
    }

    private static <E extends Enum<E>> E readEnum(DataInputStream input, E[] values, String field) throws IOException {
        int ordinal = input.readUnsignedByte();
        if (ordinal >= values.length) throw new IllegalArgumentException("Invalid " + field);
        return values[ordinal];
    }

    private static int readFace(DataInputStream input) throws IOException {
        int face = input.readUnsignedByte();
        if (!DagGraph.explicitFace(face)) throw new IllegalArgumentException("Invalid port face");
        return face;
    }

    private static int readCount(DataInputStream input, long maximum, int minimumWidth, String name) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > maximum || count > input.available() / minimumWidth) {
            throw new IllegalArgumentException(name + " count exceeds limit for graph payload");
        }
        return count;
    }

    private static int readSmallCount(DataInputStream input, int maximum, String name) throws IOException {
        int count = input.readUnsignedByte();
        if (count > maximum) throw new IllegalArgumentException(name + " count exceeds limit " + maximum);
        return count;
    }
}
