package dev.autoui.logistics.productivity;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.CanvasPosition;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Version-checked canvas writes and correlated, server-authored receipts. */
public final class CanvasEditNetwork {
    public static final int HISTORY_LIMIT = 20;
    private static UUID waiting;
    private static Result latest;

    private CanvasEditNetwork() {}

    public sealed interface Change permits Apply, Move, AutoLayout, Copy, Paste, Restore, Run {}
    public record Apply(DagNetwork.Request operation) implements Change {
        public Apply {
            if (operation == null || !operation.valid() || operation.op() == DagNetwork.Op.READ
                    || operation.op() == DagNetwork.Op.TOGGLE_LINE) throw new IllegalArgumentException("Invalid canvas edit operation");
        }
    }
    public record Move(int node, CanvasPosition position) implements Change {
        public Move {
            index(node, DagNetwork.MAX_NODES);
            Objects.requireNonNull(position);
        }
    }
    public record AutoLayout() implements Change {}
    public record Copy(int edge) implements Change {
        public Copy { index(edge, DagNetwork.MAX_EDGES); }
    }
    public record Paste(int edge, UUID clipboard) implements Change {
        public Paste { index(edge, DagNetwork.MAX_EDGES); Objects.requireNonNull(clipboard); }
    }
    public record Restore(UUID checkpoint) implements Change {
        public Restore { Objects.requireNonNull(checkpoint); }
    }
    public record Run(boolean start) implements Change {}

    /** Shared request header for a canvas edit sent on a feature-specific channel. */
    public record Ticket(UUID id, String line, UUID expectedRevision) {
        public static final StreamCodec<FriendlyByteBuf, Ticket> CODEC = StreamCodec.of(
                (buf, ticket) -> buf.writeUUID(ticket.id()).writeUtf(ticket.line(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                        .writeUUID(ticket.expectedRevision()),
                buf -> new Ticket(buf.readUUID(), buf.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH), buf.readUUID()));

        public Ticket {
            if (id == null || expectedRevision == null || !LiveLineNetwork.validLineId(line)) {
                throw new IllegalArgumentException("Invalid canvas edit ticket");
            }
        }
    }

    public record Request(UUID id, String line, UUID expectedRevision, Change change) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("canvas_edit"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(Request::encode,
                buf -> DagNetwork.decodeBounded(buf, 256, "canvas edit", Request::decode));

        public Request {
            if (id == null || expectedRevision == null || !LiveLineNetwork.validLineId(line) || change == null
                    || change instanceof Apply apply && !line.equals(apply.operation().expectedLine())) {
                throw new IllegalArgumentException("Invalid canvas edit request");
            }
        }

        @Override public Type<Request> type() { return ID; }

        public Ticket ticket() { return new Ticket(id, line, expectedRevision); }

        private static void encode(FriendlyByteBuf buf, Request request) {
            Ticket.CODEC.encode(buf, request.ticket());
            switch (request.change()) {
                case Apply apply -> {
                    buf.writeByte(0);
                    DagNetwork.Request.CODEC.encode(buf, apply.operation());
                }
                case Move move -> buf.writeByte(1).writeByte(move.node()).writeShort(move.position().x()).writeShort(move.position().y());
                case AutoLayout ignored -> buf.writeByte(2);
                case Copy copy -> buf.writeByte(3).writeByte(copy.edge());
                case Paste paste -> buf.writeByte(4).writeByte(paste.edge()).writeUUID(paste.clipboard());
                case Restore restore -> buf.writeByte(5).writeUUID(restore.checkpoint());
                case Run run -> buf.writeByte(6).writeBoolean(run.start());
            }
        }

        private static Request decode(FriendlyByteBuf buf) {
            var ticket = Ticket.CODEC.decode(buf);
            Change change = switch (buf.readUnsignedByte()) {
                case 0 -> new Apply(DagNetwork.Request.CODEC.decode(buf));
                case 1 -> new Move(buf.readUnsignedByte(), new CanvasPosition(buf.readUnsignedShort(), buf.readUnsignedShort()));
                case 2 -> new AutoLayout();
                case 3 -> new Copy(buf.readUnsignedByte());
                case 4 -> new Paste(buf.readUnsignedByte(), buf.readUUID());
                case 5 -> new Restore(buf.readUUID());
                case 6 -> new Run(DagNetwork.readFlag(buf, "canvas run"));
                default -> throw new DecoderException("Invalid canvas edit operation");
            };
            return new Request(ticket.id(), ticket.line(), ticket.expectedRevision(), change);
        }
    }

    public record Step(UUID before, UUID after) {
        public Step {
            if (before == null || after == null || before.equals(after)) throw new IllegalArgumentException("Invalid canvas history step");
        }
    }

    public record Result(UUID id, DagNetwork.Reply view, Step step, UUID clipboard) implements CustomPacketPayload {
        public static final Type<Result> ID = new Type<>(LiveLineNetwork.channel("canvas_edit_result"));
        public static final StreamCodec<FriendlyByteBuf, Result> CODEC = StreamCodec.of(Result::encode,
                buf -> DagNetwork.decodeBounded(buf, DagNetwork.MAX_GRAPH_PACKET_BYTES + 50, "canvas edit result", Result::decode));

        public Result {
            if (id == null || view == null || view.focusedNode() != -1 || step != null && clipboard != null
                    || (step != null || clipboard != null) && (!"ok".equals(view.diagnostic()) || view.revision() == null)) {
                throw new IllegalArgumentException("Invalid canvas edit result");
            }
        }

        @Override public Type<Result> type() { return ID; }

        private static void encode(FriendlyByteBuf buf, Result result) {
            buf.writeUUID(result.id()).writeBoolean(result.step() != null);
            if (result.step() != null) buf.writeUUID(result.step().before()).writeUUID(result.step().after());
            buf.writeBoolean(result.clipboard() != null);
            if (result.clipboard() != null) buf.writeUUID(result.clipboard());
            DagNetwork.Reply.CODEC.encode(buf, result.view());
        }

        private static Result decode(FriendlyByteBuf buf) {
            var id = buf.readUUID();
            var step = DagNetwork.readFlag(buf, "canvas history step") ? new Step(buf.readUUID(), buf.readUUID()) : null;
            var clipboard = DagNetwork.readFlag(buf, "canvas clipboard") ? buf.readUUID() : null;
            return new Result(id, DagNetwork.Reply.CODEC.decode(buf), step, clipboard);
        }
    }

    private static void index(int index, int limit) {
        if (index < 0 || index >= limit) throw new IllegalArgumentException("Invalid canvas selection");
    }

    public static void send(Request request) {
        send(request.ticket(), request);
    }

    public static void send(Ticket ticket, CustomPacketPayload packet) {
        waiting = ticket.id();
        latest = null;
        PacketDistributor.sendToServer(packet);
    }

    public static Result take(UUID expected) {
        if (latest == null || !latest.id().equals(expected)) return null;
        var result = latest;
        clear();
        return result;
    }

    public static void clear() {
        waiting = null;
        latest = null;
    }

    public static void register(PayloadRegistrar registrar, BiFunction<ServerPlayer, Request, Result> edit,
                                Consumer<ServerPlayer> sync) {
        registrar.playToClient(Result.ID, Result.CODEC, (result, context) -> {
            if (result.id().equals(waiting)) latest = result;
        });
        registrar.playToServer(Request.ID, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && NetworkRegistry.hasChannel(player.connection, Result.ID.id())) {
                var result = edit.apply(player, request);
                PacketDistributor.sendToPlayer(player, result);
                if ("ok".equals(result.view().diagnostic()) && !(request.change() instanceof Copy)) sync.accept(player);
            }
        });
    }
}
