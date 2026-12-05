package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.dag.NodePolicy;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;

import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;

/** Reply-only extension; neither editable topology nor saved blueprints carry these fields. */
final class DagXrayCodec {
    private static final State[] STATES = State.values();
    private static final long MAX_WINDOW_UNITS = (long) EdgeDiagnostic.WINDOW_TICKS * Integer.MAX_VALUE;
    private DagXrayCodec() {}

    static void write(FriendlyByteBuf buf, Map<Integer, EdgeDiagnostic> xray) {
        buf.writeVarInt(xray.size());
        xray.forEach((edge, sample) -> writeEntry(buf, edge, sample));
    }

    static void writeEntry(FriendlyByteBuf buf, int edge, EdgeDiagnostic sample) {
        buf.writeVarInt(edge).writeByte(encodeState(sample.state()));
        buf.writeVarLong(sample.windowUnits() + 1).writeByte(sample.backoffMultiplier()).writeBoolean(sample.cause() != null);
        var cause = sample.cause();
        if (cause == null) return;
        buf.writeByte(encodeState(cause.state())).writeVarInt(cause.edge()).writeVarInt(cause.node())
                .writeByte(cause.member() + 1);
        var handoff = cause.handoff();
        buf.writeBoolean(handoff != null);
        if (handoff != null) {
            buf.writeVarInt(handoff.viaNode());
            LiveLineNetwork.writeLineId(buf, handoff.lineId());
            buf.writeVarInt(handoff.peerNode());
            buf.writeBlockPos(handoff.pos());
        }
    }

    static Map<Integer, EdgeDiagnostic> read(FriendlyByteBuf buf, int edgeCount) {
        int count = DagNetwork.readRange(buf, 0, Math.min(edgeCount, buf.readableBytes()), "DAG X-ray entry count");
        var xray = new HashMap<Integer, EdgeDiagnostic>(count);
        for (int i = 0; i < count; i++) readEntry(buf, xray);
        return xray;
    }

    static void readEntry(FriendlyByteBuf buf, Map<Integer, EdgeDiagnostic> xray) {
        int edge = DagNetwork.readStableId(buf, "DAG X-ray edge");
        State state = decodeState(buf);
        long encoded = buf.readVarLong();
        if (encoded < 0 || encoded > MAX_WINDOW_UNITS + 1) throw new DecoderException("Invalid DAG X-ray volume");
        int backoff = buf.readUnsignedByte();
        if (!validBackoff(backoff)) throw new DecoderException("Invalid DAG X-ray backoff");
        var cause = DagNetwork.readFlag(buf, "X-ray cause") ? readCause(buf) : null;
        if (xray.putIfAbsent(edge, new EdgeDiagnostic(state, encoded - 1, cause, backoff)) != null) {
            throw new DecoderException("Duplicate DAG X-ray edge");
        }
    }

    private static Cause readCause(FriendlyByteBuf buf) {
        State state = decodeState(buf);
        int edge = DagNetwork.readStableId(buf, "DAG X-ray root edge");
        int node = DagNetwork.readStableId(buf, "DAG X-ray root node");
        int member = buf.readUnsignedByte() - 1;
        if (member > NodePolicy.MAX_MEMBER_ID) throw new DecoderException("Invalid DAG X-ray member");
        var handoff = DagNetwork.readFlag(buf, "X-ray handoff")
                ? new Handoff(DagNetwork.readStableId(buf, "DAG X-ray gateway"), LiveLineNetwork.readLineId(buf),
                        DagNetwork.readStableId(buf, "DAG X-ray peer node"), buf.readBlockPos())
                : null;
        return new Cause(state, edge, node, handoff, member);
    }

    static void validate(Reply reply) {
        if (reply.xray().isEmpty()) return;
        if (reply.xray().size() > reply.edges().size()) throw new IllegalArgumentException("Too many DAG X-ray entries");
        var topology = new Evidence(reply);
        reply.xray().forEach((id, sample) -> {
            var edge = topology.edges.get(id);
            if (edge == null) throw new IllegalArgumentException("Missing DAG X-ray edge");
            var state = sample.state();
            var cause = sample.cause();
            long units = sample.windowUnits();
            int backoff = sample.backoffMultiplier();
            if (!validBackoff(backoff) || backoff > reply.profile().maxBackoffMultiplier()) {
                throw new IllegalArgumentException("Invalid DAG X-ray backoff");
            }
            boolean needsCause = state != null && state != FLOWING;
            if (units < -1 || units > MAX_WINDOW_UNITS || state == null && units < 0 && backoff == 1
                    || state == FLOWING && units <= 0 || needsCause != (cause != null)) {
                throw new IllegalArgumentException("Invalid DAG X-ray sample");
            }
            if (cause == null) return;
            if (cause.state() == null || cause.state() == FLOWING || cause.edge() < 0 || cause.node() < 0
                    || cause.member() < -1 || cause.member() > NodePolicy.MAX_MEMBER_ID
                    || !compatibleRoot(state, cause.state())) {
                throw new IllegalArgumentException("Invalid DAG X-ray root");
            }
            var handoff = cause.handoff();
            if (handoff == null) {
                var root = reply.xray().get(cause.edge());
                var rootEdge = topology.edges.get(cause.edge());
                var node = topology.nodes.get(cause.node());
                if (node == null || rootEdge == null || rootEdge.from() != cause.node()
                        && rootEdge.to() != cause.node() && rootEdge.relay() != cause.node()) {
                    throw new IllegalArgumentException("Invalid DAG X-ray root location");
                }
                if (cause.member() >= 0 && node.members().stream().noneMatch(member -> member.id() == cause.member())) {
                    throw new IllegalArgumentException("Missing DAG X-ray root member");
                }
                if (root == null || root.state() != cause.state()
                        || cause.edge() != id && !topology.reachable(edge, state, cause.edge(), -1)) {
                    throw new IllegalArgumentException("DAG X-ray root lacks local evidence");
                }
            } else {
                if (cause.member() < 0) throw new IllegalArgumentException("Missing DAG X-ray peer location");
                validateHandoff(reply.lineId(), topology, edge, state, handoff);
            }
        });
    }

    private static boolean validBackoff(int multiplier) {
        return multiplier == 1 || multiplier == 2 || multiplier == 4 || multiplier == 8;
    }

    private static boolean compatibleRoot(State direction, State root) {
        return root == direction || (direction == STARVED || direction == BACKPRESSURED)
                && (root == FAULTED || root == THRESHOLD_IDLE || root == GATED_OFF || root == OUT_OF_RANGE);
    }

    private static void validateHandoff(String ownLine, Evidence topology, EdgeView source, State state, Handoff handoff) {
        String direction = state == STARVED ? "UPSTREAM" : state == BACKPRESSURED ? "DOWNSTREAM" : null;
        var pos = handoff.pos();
        var gateway = topology.nodes.get(handoff.viaNode());
        if (direction == null || pos == null || !pos.equals(BlockPos.of(pos.asLong()))
                || !LiveLineNetwork.validLineId(handoff.lineId()) || handoff.lineId().equals(ownLine)
                || gateway == null || !gateway.handoff() || !topology.reachable(source, state, -1, handoff.viaNode())
                || gateway.peers().stream().noneMatch(peer -> handoff.lineId().equals(peer.lineId())
                        && handoff.peerNode() == peer.nodeId()
                        && (direction.equals(peer.direction()) || "BIDIRECTIONAL".equals(peer.direction())))) {
            throw new IllegalArgumentException("DAG X-ray root lacks a visible handoff");
        }
    }

    private static final class Evidence {
        final Map<Integer, NodeView> nodes = new HashMap<>();
        final Map<Integer, EdgeView> edges = new HashMap<>();
        final Map<Integer, List<EdgeView>> incoming = new HashMap<>(), outgoing = new HashMap<>();

        Evidence(Reply reply) {
            for (var node : reply.nodes()) nodes.put(node.id(), node);
            for (var edge : reply.edges()) {
                edges.put(edge.id(), edge);
                incoming.computeIfAbsent(edge.to(), ignored -> new ArrayList<>()).add(edge);
                outgoing.computeIfAbsent(edge.from(), ignored -> new ArrayList<>()).add(edge);
            }
        }

        // Prove direction and medium locally, leaving one hop for the peer edge through a gateway.
        boolean reachable(EdgeView source, State state, int rootEdge, int gateway) {
            if (state != STARVED && state != BACKPRESSURED) return false;
            boolean upstream = state == STARVED;
            var adjacent = upstream ? incoming : outgoing;
            var seen = new HashSet<Integer>();
            int start = upstream ? source.from() : source.to();
            seen.add(start);
            List<Integer> frontier = List.of(start);
            for (int hop = 0; !frontier.isEmpty() && hop < BottleneckAnalyzer.MAX_HOPS; hop++) {
                var next = new ArrayList<Integer>();
                for (int node : frontier) {
                    if (node == gateway) return true;
                    for (var edge : adjacent.getOrDefault(node, List.of())) {
                        if (edge.type() != source.type()) continue;
                        if (edge.id() == rootEdge) return true;
                        int target = upstream ? edge.from() : edge.to();
                        if (seen.add(target)) next.add(target);
                    }
                }
                frontier = next;
            }
            return false;
        }
    }

    private static int encodeState(State state) { return state == null ? 0 : state.ordinal() + 1; }

    private static State decodeState(FriendlyByteBuf buf) {
        int code = buf.readUnsignedByte();
        if (code > STATES.length) throw new DecoderException("Unknown DAG X-ray state");
        return code == 0 ? null : STATES[code - 1];
    }
}
