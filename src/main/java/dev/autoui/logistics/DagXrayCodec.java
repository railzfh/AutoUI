package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.EdgeDiagnostic.State;
import dev.autoui.logistics.dag.NodePolicy;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;

import java.util.HashMap;
import java.util.Map;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;

/** Reply-only extension; neither editable topology nor saved blueprints carry these fields. */
final class DagXrayCodec {
    private static final State[] STATES = State.values();
    private static final long MAX_WINDOW_UNITS = (long) EdgeDiagnostic.WINDOW_TICKS * Integer.MAX_VALUE;
    private static final int NODE_MASK = DagNetwork.MAX_NODES - 1, NO_LOCATION = 0x40, EXTRA_MEMBER = 0x80;

    private DagXrayCodec() {}

    static void write(FriendlyByteBuf buf, Map<Integer, EdgeDiagnostic> xray) {
        buf.writeByte(xray.size());
        xray.forEach((edge, sample) -> {
            buf.writeByte(edge).writeByte(encodeState(sample.state()));
            buf.writeVarLong(sample.windowUnits() + 1).writeByte(sample.backoffMultiplier()).writeBoolean(sample.cause() != null);
            var cause = sample.cause();
            if (cause == null) return;
            int location = cause.member() < 0 ? NO_LOCATION : cause.member() > 0 ? EXTRA_MEMBER : 0;
            buf.writeByte(encodeState(cause.state())).writeByte(cause.edge()).writeByte(cause.node() | location);
            if (location == EXTRA_MEMBER) buf.writeByte(cause.member());
            var handoff = cause.handoff();
            buf.writeBoolean(handoff != null);
            if (handoff != null) {
                buf.writeByte(handoff.viaNode());
                LiveLineNetwork.writeLineId(buf, handoff.lineId());
                buf.writeByte(handoff.peerNode());
                buf.writeBlockPos(handoff.pos());
            }
        });
    }

    static Map<Integer, EdgeDiagnostic> read(FriendlyByteBuf buf, int edgeCount) {
        int count = buf.readUnsignedByte();
        if (count > edgeCount) throw new DecoderException("Too many DAG X-ray entries");
        var xray = new HashMap<Integer, EdgeDiagnostic>(count);
        for (int i = 0; i < count; i++) {
            int edge = buf.readUnsignedByte();
            State state = decodeState(buf);
            long encoded = buf.readVarLong();
            if (encoded < 0 || encoded > MAX_WINDOW_UNITS + 1) throw new DecoderException("Invalid DAG X-ray volume");
            int backoff = buf.readUnsignedByte();
            if (!validBackoff(backoff)) throw new DecoderException("Invalid DAG X-ray backoff");
            var cause = DagNetwork.readFlag(buf, "X-ray cause") ? readCause(buf) : null;
            if (xray.put(edge, new EdgeDiagnostic(state, encoded - 1, cause, backoff)) != null) {
                throw new DecoderException("Duplicate DAG X-ray edge");
            }
        }
        return xray;
    }

    private static Cause readCause(FriendlyByteBuf buf) {
        State state = decodeState(buf);
        int edge = buf.readUnsignedByte(), location = buf.readUnsignedByte();
        // Primary-member roots retain their original encoding.
        int member = switch (location & ~NODE_MASK) {
            case 0 -> 0;
            case NO_LOCATION -> -1;
            case EXTRA_MEMBER -> {
                int id = buf.readUnsignedByte();
                if (id < 1 || id > NodePolicy.MAX_MEMBER_ID) throw new DecoderException("Invalid DAG X-ray member");
                yield id;
            }
            default -> throw new DecoderException("Invalid DAG X-ray location");
        };
        var handoff = DagNetwork.readFlag(buf, "X-ray handoff")
                ? new Handoff(buf.readUnsignedByte(), LiveLineNetwork.readLineId(buf), buf.readUnsignedByte(), buf.readBlockPos())
                : null;
        return new Cause(state, edge, location & NODE_MASK, handoff, member);
    }

    static void validate(Reply reply) {
        if (reply.xray().size() > reply.edges().size()) throw new IllegalArgumentException("Too many DAG X-ray entries");
        reply.xray().forEach((id, sample) -> {
            var edge = reply.edges().stream().filter(view -> view.id() == id).findFirst().orElseThrow(
                    () -> new IllegalArgumentException("Missing DAG X-ray edge"));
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
            if (cause.state() == null || cause.state() == FLOWING || cause.edge() < 0 || cause.edge() >= DagNetwork.MAX_EDGES
                    || cause.node() < 0 || cause.node() >= DagNetwork.MAX_NODES
                    || cause.member() < -1 || cause.member() > NodePolicy.MAX_MEMBER_ID
                    || !compatibleRoot(state, cause.state())) {
                throw new IllegalArgumentException("Invalid DAG X-ray root");
            }
            var handoff = cause.handoff();
            if (handoff == null) {
                var root = reply.xray().get(cause.edge());
                DagNetwork.validateLocation(reply.nodes(), reply.edges(), cause.node(), cause.edge());
                if (cause.member() >= 0 && reply.nodes().stream().noneMatch(node -> node.id() == cause.node()
                        && node.members().stream().anyMatch(member -> member.id() == cause.member()))) {
                    throw new IllegalArgumentException("Missing DAG X-ray root member");
                }
                if (root == null || root.state() != cause.state()
                        || cause.edge() != id && !reachable(reply, edge, state, cause.edge(), -1)) {
                    throw new IllegalArgumentException("DAG X-ray root lacks local evidence");
                }
            } else {
                if (cause.member() < 0) throw new IllegalArgumentException("Missing DAG X-ray peer location");
                validateHandoff(reply, edge, state, handoff);
            }
        });
    }

    private static boolean validBackoff(int multiplier) {
        return multiplier == 1 || multiplier == 2 || multiplier == 4 || multiplier == 8;
    }

    private static boolean compatibleRoot(State direction, State root) {
        return root == direction || (direction == STARVED || direction == BACKPRESSURED)
                && (root == FAULTED || root == THRESHOLD_IDLE || root == GATED_OFF);
    }

    private static void validateHandoff(Reply reply, EdgeView source, State state, Handoff handoff) {
        String direction = state == STARVED ? "UPSTREAM" : state == BACKPRESSURED ? "DOWNSTREAM" : null;
        var pos = handoff.pos();
        if (direction == null || pos == null || !pos.equals(BlockPos.of(pos.asLong()))
                || !LiveLineNetwork.validLineId(handoff.lineId()) || handoff.lineId().equals(reply.lineId())
                || !reachable(reply, source, state, -1, handoff.viaNode())
                || reply.nodes().stream().filter(node -> node.id() == handoff.viaNode() && node.handoff())
                .flatMap(node -> node.peers().stream()).noneMatch(peer -> handoff.lineId().equals(peer.lineId())
                        && handoff.peerNode() == peer.nodeId()
                        && (direction.equals(peer.direction()) || "BIDIRECTIONAL".equals(peer.direction())))) {
            throw new IllegalArgumentException("DAG X-ray root lacks a visible handoff");
        }
    }

    /** The reply can prove direction and medium locally; only the server can prove shared backing. */
    private static boolean reachable(Reply reply, EdgeView source, State state, int rootEdge, int gateway) {
        if (state != STARVED && state != BACKPRESSURED) return false;
        boolean upstream = state == STARVED;
        long frontier = nodeBit(upstream ? source.from() : source.to()), seen = 0;
        for (int hop = 0; frontier != 0 && hop < BottleneckAnalyzer.MAX_HOPS; hop++) {
            // A gateway must still leave one hop for the corresponding edge in the peer.
            if ((frontier & nodeBit(gateway)) != 0) return true;
            long next = 0;
            for (var edge : reply.edges()) {
                if (edge.type() != source.type() || (frontier & nodeBit(upstream ? edge.to() : edge.from())) == 0) continue;
                if (edge.id() == rootEdge) return true;
                next |= nodeBit(upstream ? edge.from() : edge.to());
            }
            seen |= frontier;
            frontier = next & ~seen;
        }
        return false;
    }

    private static long nodeBit(int node) { return node >= 0 && node < DagNetwork.MAX_NODES ? 1L << node : 0; }

    private static int encodeState(State state) { return state == null ? 0 : state.ordinal() + 1; }

    private static State decodeState(FriendlyByteBuf buf) {
        int code = buf.readUnsignedByte();
        if (code > STATES.length) throw new DecoderException("Unknown DAG X-ray state");
        return code == 0 ? null : STATES[code - 1];
    }
}
