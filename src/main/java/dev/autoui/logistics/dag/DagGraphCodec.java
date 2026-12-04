package dev.autoui.logistics.dag;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Versioned binary form for logical graphs; world bindings and transit are stored separately.
 * Version 9 stores the direction mask for every declared relative port.
 */
public final class DagGraphCodec {
    private static final int VERSION = 9;
    private static final MediaType[] MEDIA = MediaType.values();
    private static final EdgeRole[] ROLES = EdgeRole.values();
    private static final ThresholdRule.Mode[] MODES = ThresholdRule.Mode.values();
    private static final ThresholdRule.Unit[] UNITS = ThresholdRule.Unit.values();
    private static final ParallelDispatchMode[] DISPATCH_MODES = ParallelDispatchMode.values();
    private static final int MAX_EXTRA_MEMBERS = NodePolicy.MAX_MEMBER_ID;
    private static final int MAX_PORTS = DagGraph.MAX_NODES * DagGraph.MAX_PORTS_PER_NODE;
    private static final int EDGE_POLICY_BYTES = 4 + Integer.BYTES;
    private static final int MAX_FILTER_BYTES = 1 + Math.max(DagGraph.MAX_ALLOW * (Short.BYTES + DagGraph.MAX_FLUID_RULE_LENGTH),
            EdgeFilterCodec.MAX_SELECTION_BYTES + Short.BYTES + EdgeFilter.MAX_PATCH_BYTES);
    private static final int MAX_PAYLOAD_BYTES = 7 + DagGraph.MAX_NODES * (10 + MAX_EXTRA_MEMBERS) + 4 * MAX_PORTS
            + DagGraph.MAX_EDGES * (8 + EDGE_POLICY_BYTES + MAX_FILTER_BYTES);

    private DagGraphCodec() {}

    public static byte[] encode(DagGraph graph) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeByte(VERSION);
            output.writeByte(graph.nodes().size());
            for (int id : graph.nodes()) output.writeByte(id);
            output.writeShort(graph.ports().size());
            for (var port : graph.ports()) {
                output.writeByte(port.node());
                output.writeByte(port.type().ordinal());
                output.writeByte(port.face());
                output.writeByte(port.mode());
            }
            output.writeByte(graph.edges().size());
            for (var edge : graph.edges()) {
                if (edge.fromFace() == DagGraph.DEFAULT_FACE) {
                    throw new IllegalArgumentException("Persistent edges require explicit ports");
                }
                output.writeByte(edge.id());
                output.writeByte(edge.from());
                output.writeByte(edge.to());
                output.writeByte(edge.type().ordinal());
                output.writeByte(edge.fromFace());
                output.writeByte(edge.toFace());
                output.writeBoolean(edge.enabled());
                output.writeByte(edge.relay());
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
            var policyNodes = graph.nodes().stream().filter(id -> !graph.policy(id).equals(NodePolicy.DEFAULT)).toList();
            output.writeByte(policyNodes.size());
            for (int id : policyNodes) {
                var policy = graph.policy(id);
                output.writeByte(id);
                output.writeBoolean(policy.handoff());
                output.writeByte(policy.mode().ordinal());
                output.writeByte(policy.members().size());
                for (int member : policy.members()) output.writeByte(member);
            }
            output.writeByte(graph.layout().size());
            for (int id : graph.nodes()) {
                var position = graph.position(id);
                if (position == null) continue;
                output.writeByte(id);
                output.writeShort(position.x());
                output.writeShort(position.y());
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }

    /** Rejects unknown, malformed or invalid graph data, without supplying a fallback graph. */
    public static DagGraph decode(byte[] bytes) {
        return decode(bytes, RegistryAccess.EMPTY);
    }

    public static DagGraph decode(byte[] bytes, HolderLookup.Provider registries) {
        if (bytes == null) throw new IllegalArgumentException("Missing graph payload");
        if (bytes.length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Graph payload exceeds size limit");
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = input.readUnsignedByte();
            if (version != VERSION) throw new IllegalArgumentException("Unsupported graph version: " + version);
            int nodeCount = readCount(input, DagGraph.MAX_NODES, "Node");
            var nodes = new ArrayList<Integer>(nodeCount);
            for (int i = 0; i < nodeCount; i++) nodes.add(input.readUnsignedByte());

            int portCount = input.readUnsignedShort();
            if (portCount > nodeCount * DagGraph.MAX_PORTS_PER_NODE) {
                throw new IllegalArgumentException("Port count exceeds limit");
            }
            var ports = new ArrayList<DagGraph.Port>(portCount);
            for (int i = 0; i < portCount; i++) {
                ports.add(new DagGraph.Port(input.readUnsignedByte(), readMedia(input), readFace(input), input.readUnsignedByte()));
            }
            int edgeCount = readCount(input, DagGraph.MAX_EDGES, "Edge");
            var edges = new ArrayList<DagGraph.Edge>(edgeCount);
            for (int i = 0; i < edgeCount; i++) edges.add(readEdge(input, registries));
            int policyCount = readCount(input, nodeCount, "Node policy");
            var policies = new HashMap<Integer, NodePolicy>(policyCount);
            for (int i = 0; i < policyCount; i++) {
                int id = input.readUnsignedByte();
                if (!nodes.contains(id) || policies.containsKey(id)) {
                    throw new IllegalArgumentException("Unknown or duplicate node policy");
                }
                int handoff = input.readUnsignedByte();
                if (handoff > 1) throw new IllegalArgumentException("Invalid handoff flag");
                var mode = readEnum(input, DISPATCH_MODES, "dispatch mode");
                int count = readCount(input, MAX_EXTRA_MEMBERS, "Member");
                var members = new ArrayList<Integer>(count);
                for (int member = 0; member < count; member++) members.add(input.readUnsignedByte());
                policies.put(id, new NodePolicy(handoff == 1, mode, members));
            }
            int positioned = readCount(input, nodeCount, "Canvas position");
            var layout = new HashMap<Integer, CanvasPosition>(positioned);
            for (int i = 0; i < positioned; i++) {
                int id = input.readUnsignedByte();
                if (!nodes.contains(id) || layout.containsKey(id)) {
                    throw new IllegalArgumentException("Unknown or duplicate canvas position");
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
        int id = input.readUnsignedByte();
        int from = input.readUnsignedByte();
        int to = input.readUnsignedByte();
        var type = readMedia(input);
        int fromFace = readFace(input), toFace = readFace(input);
        int enabled = input.readUnsignedByte();
        if (enabled > 1) throw new IllegalArgumentException("Invalid enabled flag on edge " + id);
        int relay = input.readByte();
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
        int priority = readCount(input, DagGraph.MAX_PRIORITY, "Edge priority");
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

    private static int readCount(DataInputStream input, int maximum, String name) throws IOException {
        int count = input.readUnsignedByte();
        if (count > maximum) throw new IllegalArgumentException(name + " count exceeds limit " + maximum);
        return count;
    }
}
