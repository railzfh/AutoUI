package dev.autoui.logistics.productivity;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.PagedNetwork;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.dag.CanvasPosition;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Version-checked canvas writes and correlated, server-authored receipts. */
public final class CanvasEditNetwork {
    public static final int HISTORY_LIMIT = 20;
    private static Ticket waiting;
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
            id(node);
            Objects.requireNonNull(position);
        }
    }
    public record AutoLayout() implements Change {}
    public record Copy(int edge) implements Change {
        public Copy { id(edge); }
    }
    public record Paste(int edge, UUID clipboard) implements Change {
        public Paste { id(edge); Objects.requireNonNull(clipboard); }
    }
    public record Restore(UUID checkpoint) implements Change {
        public Restore { Objects.requireNonNull(checkpoint); }
    }
    public record Run(boolean start) implements Change {}

    /** Shared request header for a canvas edit sent on a feature-specific channel. */
    public record Ticket(HostToken host, UUID id, String line, UUID expectedRevision) {
        public Ticket(UUID id, String line, UUID expectedRevision) {
            this(LiveLineNetwork.hostToken(), id, line, expectedRevision);
        }

        public static final StreamCodec<FriendlyByteBuf, Ticket> CODEC = StreamCodec.of(
                (buf, ticket) -> {
                    HostToken.CODEC.encode(buf, ticket.host());
                    buf.writeUUID(ticket.id()).writeUtf(ticket.line(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                            .writeUUID(ticket.expectedRevision());
                }, buf -> new Ticket(HostToken.CODEC.decode(buf), buf.readUUID(),
                        buf.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH), buf.readUUID()));

        public Ticket {
            if (id == null || expectedRevision == null || !LiveLineNetwork.validLineId(line)) {
                throw new IllegalArgumentException("Invalid canvas edit ticket");
            }
        }
    }

    public record Request(HostToken host, UUID id, String line, UUID expectedRevision, Change change) implements CustomPacketPayload {
        public Request(UUID id, String line, UUID expectedRevision, Change change) {
            this(LiveLineNetwork.hostToken(), id, line, expectedRevision, change);
        }

        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("canvas_edit"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(Request::encode,
                buf -> DagNetwork.decodeBounded(buf, 256 + HostToken.MAX_WIRE_BYTES, "canvas edit", Request::decode));

        public Request {
            if (id == null || expectedRevision == null || !LiveLineNetwork.validLineId(line) || change == null
                    || change instanceof Apply apply && !line.equals(apply.operation().expectedLine())) {
                throw new IllegalArgumentException("Invalid canvas edit request");
            }
        }

        @Override public Type<Request> type() { return ID; }

        public Ticket ticket() { return new Ticket(host, id, line, expectedRevision); }

        private static void encode(FriendlyByteBuf buf, Request request) {
            Ticket.CODEC.encode(buf, request.ticket());
            switch (request.change()) {
                case Apply apply -> {
                    buf.writeByte(0);
                    DagNetwork.Request.CODEC.encode(buf, apply.operation());
                }
                case Move move -> buf.writeByte(1).writeVarInt(move.node()).writeShort(move.position().x()).writeShort(move.position().y());
                case AutoLayout ignored -> buf.writeByte(2);
                case Copy copy -> buf.writeByte(3).writeVarInt(copy.edge());
                case Paste paste -> buf.writeByte(4).writeVarInt(paste.edge()).writeUUID(paste.clipboard());
                case Restore restore -> buf.writeByte(5).writeUUID(restore.checkpoint());
                case Run run -> buf.writeByte(6).writeBoolean(run.start());
            }
        }

        private static Request decode(FriendlyByteBuf buf) {
            var ticket = Ticket.CODEC.decode(buf);
            Change change = switch (buf.readUnsignedByte()) {
                case 0 -> new Apply(DagNetwork.Request.CODEC.decode(buf));
                case 1 -> new Move(DagNetwork.readStableId(buf, "canvas node"), new CanvasPosition(buf.readUnsignedShort(), buf.readUnsignedShort()));
                case 2 -> new AutoLayout();
                case 3 -> new Copy(DagNetwork.readStableId(buf, "canvas edge"));
                case 4 -> new Paste(DagNetwork.readStableId(buf, "canvas edge"), buf.readUUID());
                case 5 -> new Restore(buf.readUUID());
                case 6 -> new Run(DagNetwork.readFlag(buf, "canvas run"));
                default -> throw new DecoderException("Invalid canvas edit operation");
            };
            return new Request(ticket.host(), ticket.id(), ticket.line(), ticket.expectedRevision(), change);
        }
    }

    public record Step(UUID before, UUID after) {
        public Step {
            if (before == null || after == null || before.equals(after)) throw new IllegalArgumentException("Invalid canvas history step");
        }
    }

    public record Result(UUID id, DagNetwork.Reply view, Step step, UUID clipboard) {
        public Result {
            if (id == null || view == null || view.focusedNode() != -1 || step != null && clipboard != null
                    || (step != null || clipboard != null) && (!"ok".equals(view.diagnostic()) || view.revision() == null)) {
                throw new IllegalArgumentException("Invalid canvas edit result");
            }
        }

        public boolean applied() { return "ok".equals(view.diagnostic()) || "edit_applied_refresh".equals(view.diagnostic()); }
    }

    private static void id(int id) {
        if (id < 0) throw new IllegalArgumentException("Invalid canvas selection");
    }

    public static void send(Request request) {
        send(request.ticket(), request);
    }

    public static void send(Ticket ticket, CustomPacketPayload packet) {
        clear();
        if (ticket.host() == null || !ticket.host().equals(LiveLineNetwork.hostToken())) return;
        waiting = ticket;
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
        PagedNetwork.cancel(PagedWire.Kind.EDIT);
    }

    public static boolean inProgress() { return PagedNetwork.inProgress(PagedWire.Kind.EDIT); }

    public static boolean expects(UUID id, String line) {
        return waiting != null && waiting.id().equals(id) && (line == null || waiting.line().equals(line));
    }

    public static void receive(Result result) {
        if (latest == null && expects(result.id(), result.view().lineId())) latest = result;
    }

    public static void register(PayloadRegistrar registrar, BiConsumer<ServerPlayer, Request> edit) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
                edit.accept(player, request);
            }
        });
    }
}
