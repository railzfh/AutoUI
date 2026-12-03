package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic.Cause;
import dev.autoui.logistics.EdgeDiagnostic.Handoff;
import dev.autoui.logistics.EdgeDiagnostic.State;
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

    private DagXrayCodec() {}

    static void write(FriendlyByteBuf buf, Map<Integer, EdgeDiagnostic> xray) {
        buf.writeByte(xray.size());
        xray.forEach((edge, sample) -> {
            buf.writeByte(edge).writeByte(encodeState(sample.state()));
            buf.writeVarLong(sample.windowUnits() + 1).writeBoolean(sample.cause() != null);
            var cause = sample.cause();
            if (cause == null) return;
            buf.writeByte(encodeState(cause.state())).writeByte(cause.edge()).writeByte(cause.node());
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
            var cause = DagNetwork.readFlag(buf, "X-ray cause") ? readCause(buf) : null;
            if (xray.put(edge, new EdgeDiagnostic(state, encoded - 1, cause)) != null) {
                throw new DecoderException("Duplicate DAG X-ray edge");
            }
        }
        return xray;
    }

    private static Cause readCause(FriendlyByteBuf buf) {
        State state = decodeState(buf);
        int edge = buf.readUnsignedByte(), node = buf.readUnsignedByte();
        var handoff = DagNetwork.readFlag(buf, "X-ray handoff")
                ? new Handoff(buf.readUnsignedByte(), LiveLineNetwork.readLineId(buf), buf.readUnsignedByte(), buf.readBlockPos())
                : null;
        return new Cause(state, edge, node, handoff);
    }

    static void validate(Reply reply) {
        if (reply.xray().size() > reply.edges().size()) throw new IllegalArgumentException("Too many DAG X-ray entries");
        reply.xray().forEach((id, sample) -> {
            var edge = reply.edges().stream().filter(view -> view.id() == id).findFirst().orElseThrow(
                    () -> new IllegalArgumentException("Missing DAG X-ray edge"));
            var state = sample.state();
            var cause = sample.cause();
            long units = sample.windowUnits();
            boolean needsCause = state != null && state != FLOWING;
            if (units < -1 || units > MAX_WINDOW_UNITS || state == null && units < 0
                    || state == FLOWING && units <= 0 || needsCause != (cause != null)) {
                throw new IllegalArgumentException("Invalid DAG X-ray sample");
            }
            if (cause == null) return;
            if (cause.state() == null || cause.state() == FLOWING || cause.edge() < 0 || cause.edge() >= DagNetwork.MAX_EDGES
                    || cause.node() < 0 || cause.node() >= DagNetwork.MAX_NODES) {
                throw new IllegalArgumentException("Invalid DAG X-ray root");
            }
            var handoff = cause.handoff();
            if (handoff == null) {
                var root = reply.xray().get(cause.edge());
                DagNetwork.validateLocation(reply.nodes(), reply.edges(), cause.node(), cause.edge());
                if (root == null || root.state() != cause.state()
                        || reply.edges().stream().noneMatch(view -> view.id() == cause.edge() && view.type() == edge.type())) {
                    throw new IllegalArgumentException("DAG X-ray root lacks local evidence");
                }
            } else {
                validateHandoff(reply, state, handoff);
            }
        });
    }

    private static void validateHandoff(Reply reply, State state, Handoff handoff) {
        String direction = state == STARVED ? "UPSTREAM" : state == BACKPRESSURED ? "DOWNSTREAM" : null;
        var pos = handoff.pos();
        if (direction == null || pos == null || !pos.equals(BlockPos.of(pos.asLong()))
                || !LiveLineNetwork.validLineId(handoff.lineId()) || handoff.lineId().equals(reply.lineId())
                || reply.nodes().stream().filter(node -> node.id() == handoff.viaNode() && node.handoff())
                .flatMap(node -> node.peers().stream()).noneMatch(peer -> handoff.lineId().equals(peer.lineId())
                        && handoff.peerNode() == peer.nodeId()
                        && (direction.equals(peer.direction()) || "BIDIRECTIONAL".equals(peer.direction())))) {
            throw new IllegalArgumentException("DAG X-ray root lacks a visible handoff");
        }
    }

    private static int encodeState(State state) { return state == null ? 0 : state.ordinal() + 1; }

    private static State decodeState(FriendlyByteBuf buf) {
        int code = buf.readUnsignedByte();
        if (code > STATES.length) throw new DecoderException("Unknown DAG X-ray state");
        return code == 0 ? null : STATES[code - 1];
    }
}
