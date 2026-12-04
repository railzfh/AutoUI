package dev.autoui.logistics.registry;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.LiveLineNetwork;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.UUID;
import java.util.function.BiConsumer;

public final class RegistrarNetwork {
    private static final int MAX_VALUE = 72, MAX_REQUEST_BYTES = 384;
    private static final int MAX_RESPONSE_BYTES = 1_000_000, MAX_NBT_HEAP = 8 * 1024 * 1024;
    public static final UUID NO_VIEW = new UUID(0, 0);
    private static Response latest;
    private static boolean pendingOpen;

    private RegistrarNetwork() {}

    public enum Op {
        SELECT_SCOPE, TAG_CREATE, TAG_DELETE, TAG_TOGGLE, ARRAY_SELECT, REBIND_SELECT, HIGHLIGHT, FILTER, CLEAR,
        DELETE_MODE, COLOR, ARRAY_CREATE, REFERENCE, REMOVE, PORT, SYNC;

        public boolean canvasEdit() { return this == REFERENCE || this == REMOVE || this == PORT; }
    }

    public record Request(Op op, String scope, String value, int number, UUID view) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("registrar_request"));
        private static final Op[] OPS = Op.values();
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, req) -> buf.writeByte(req.op.ordinal()).writeUtf(req.scope, LiveLineNetwork.MAX_LINE_ID_LENGTH)
                        .writeUtf(req.value, MAX_VALUE).writeVarInt(req.number).writeUUID(req.view),
                buf -> DagNetwork.decodeBounded(buf, MAX_REQUEST_BYTES, "registrar request", in -> {
                    int op = in.readUnsignedByte();
                    if (op >= OPS.length) throw new IllegalArgumentException("Invalid registrar operation");
                    return new Request(OPS[op], in.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH), in.readUtf(MAX_VALUE),
                            in.readVarInt(), in.readUUID());
                }));

        public Request {
            if (op == null || scope == null || !scope.isEmpty() && !RegistrarRegistry.validScope(scope)
                    || value == null || value.length() > MAX_VALUE || view == null) {
                throw new IllegalArgumentException("Invalid registrar request");
            }
            if (op == Op.PORT) {
                if (!LiveLineNetwork.validLineId(scope) || number < 0 || number >= RegistrarPorts.COUNT * RegistrarPorts.MODE_COUNT) {
                    throw new IllegalArgumentException("Invalid registrar port request");
                }
                RegistrarSnapshot.uuid(value);
            }
        }

        @Override public Type<Request> type() { return ID; }
    }

    public record Response(boolean open, UUID view, CompoundTag state) implements CustomPacketPayload {
        public static final Type<Response> ID = new Type<>(LiveLineNetwork.channel("registrar_snapshot"));
        static final StreamCodec<FriendlyByteBuf, Response> CODEC = StreamCodec.of((buf, reply) -> {
            var start = buf.writerIndex();
            buf.writeBoolean(reply.open).writeUUID(reply.view).writeNbt(RegistrarSnapshot.pack(reply.state));
            if (buf.writerIndex() - start > MAX_RESPONSE_BYTES) {
                buf.writerIndex(start);
                throw new IllegalArgumentException("Registrar snapshot exceeds size limit");
            }
        }, buf -> DagNetwork.decodeBounded(buf, MAX_RESPONSE_BYTES, "registrar snapshot", in -> {
            var open = DagNetwork.readFlag(in, "registrar open");
            var view = in.readUUID();
            if (!(in.readNbt(new NbtAccounter(MAX_NBT_HEAP, 16)) instanceof CompoundTag state)) {
                throw new IllegalArgumentException("Missing registrar snapshot");
            }
            return new Response(open, view, RegistrarSnapshot.unpack(state));
        }));

        public Response {
            if (view == null || state == null) throw new IllegalArgumentException("Missing registrar response");
            RegistrarSnapshot.validate(state);
            state = state.copy();
        }

        @Override public CompoundTag state() { return state.copy(); }
        @Override public Type<Response> type() { return ID; }
    }

    public static void send(String op, String scope, String value, int number) {
        if (!Op.SYNC.name().equals(op)) throw new IllegalArgumentException("Registrar edits require the displayed view");
        send(op, scope, value, number, NO_VIEW);
    }

    public static Response received() { return latest; }

    public static void send(String op, String scope, String value, int number, UUID view) {
        PacketDistributor.sendToServer(new Request(Op.valueOf(op), scope, value, number, view));
    }

    public static CompoundTag snapshot() { return latest == null ? RegistrarSnapshot.empty() : latest.state(); }

    public static boolean takeOpen() {
        boolean open = pendingOpen;
        pendingOpen = false;
        return open;
    }

    public static void clear() {
        latest = null;
        pendingOpen = false;
    }

    public static boolean supports(ServerPlayer player) {
        return player.connection != null && NetworkRegistry.hasChannel(player.connection, Response.ID.id());
    }

    public static void publish(ServerPlayer player, boolean open, UUID view, CompoundTag snapshot) {
        if (supports(player)) PacketDistributor.sendToPlayer(player, new Response(open, view, snapshot));
    }

    public static void register(PayloadRegistrar registrar, BiConsumer<ServerPlayer, Request> handler) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && supports(player)) handler.accept(player, request);
        });
        registrar.playToClient(Response.ID, Response.CODEC, (response, ctx) -> {
            latest = response;
            pendingOpen = response.open() || pendingOpen && !NO_VIEW.equals(response.view());
        });
    }
}
