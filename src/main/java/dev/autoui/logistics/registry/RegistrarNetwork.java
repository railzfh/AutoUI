package dev.autoui.logistics.registry;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.PagedNetwork;
import dev.autoui.logistics.PagedWire;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

public final class RegistrarNetwork {
    private static final int MAX_VALUE = 72, MAX_REQUEST_BYTES = 384;
    private static final int MAX_RESPONSE_BYTES = 1_000_000, MAX_NBT_HEAP = 8 * 1024 * 1024;
    private static final int MAX_ROW_HEAP = 64 * 1024, HEADER = 0, SCOPE = 1, DEVICE = 2;
    public static final UUID NO_VIEW = new UUID(0, 0);
    private static Response latest;
    private static boolean pendingOpen;
    private static UUID seenOpenIntent;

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

    public record Response(boolean open, UUID view, CompoundTag state, UUID openIntent) {
        public Response(boolean open, UUID view, CompoundTag state) { this(open, view, state, null); }

        static final StreamCodec<FriendlyByteBuf, Response> CODEC = StreamCodec.of((buf, reply) -> {
            var start = buf.writerIndex();
            buf.writeBoolean(reply.open).writeUUID(reply.view);
            writeIntent(buf, reply.openIntent);
            buf.writeNbt(RegistrarSnapshot.pack(reply.state));
            if (buf.writerIndex() - start > MAX_RESPONSE_BYTES) {
                buf.writerIndex(start);
                throw new IllegalArgumentException("Registrar snapshot exceeds size limit");
            }
        }, buf -> DagNetwork.decodeBounded(buf, MAX_RESPONSE_BYTES, "registrar snapshot", in -> {
            var open = DagNetwork.readFlag(in, "registrar open");
            var view = in.readUUID();
            var intent = readIntent(in);
            if (!(in.readNbt(new NbtAccounter(MAX_NBT_HEAP, 16)) instanceof CompoundTag state)) {
                throw new IllegalArgumentException("Missing registrar snapshot");
            }
            return new Response(open, view, RegistrarSnapshot.unpack(state), intent);
        }));

        public Response {
            if (view == null || state == null || NO_VIEW.equals(view) && openIntent != null)
                throw new IllegalArgumentException("Missing registrar response");
            RegistrarSnapshot.validate(state);
            state = state.copy();
        }

        @Override public CompoundTag state() { return state.copy(); }
    }

    public static void send(String op, String scope, String value, int number) {
        if (!Op.SYNC.name().equals(op)) throw new IllegalArgumentException("Registrar edits require the displayed view");
        send(op, scope, value, number, NO_VIEW);
    }

    private static void writeIntent(FriendlyByteBuf buf, UUID intent) {
        buf.writeBoolean(intent != null);
        if (intent != null) buf.writeUUID(intent);
    }

    private static UUID readIntent(FriendlyByteBuf buf) {
        return DagNetwork.readFlag(buf, "open intent") ? buf.readUUID() : null;
    }

    public static Response received() { return latest; }

    public static boolean isFeedback(Component message) {
        return message.getContents() instanceof TranslatableContents text && text.getKey().startsWith("autoui.registrar.feedback.");
    }

    public static PagedWire.Batch pages(Response response) {
        var header = RegistrarSnapshot.pack(response.state);
        var scopes = header.getList("scopes", CompoundTag.TAG_COMPOUND);
        var devices = header.getList("devices", CompoundTag.TAG_COMPOUND);
        header.remove("scopes");
        header.remove("devices");
        try (var pages = new PagedWire.Builder()) {
            pages.add(buf -> {
                buf.writeByte(HEADER).writeBoolean(response.open).writeUUID(response.view);
                writeIntent(buf, response.openIntent);
                buf.writeNbt(header);
            });
            for (var scope : scopes) pages.add(buf -> { buf.writeByte(SCOPE); buf.writeNbt(scope); });
            for (var device : devices) pages.add(buf -> { buf.writeByte(DEVICE); buf.writeNbt(device); });
            return pages.finish();
        }
    }

    public static void receive(List<PagedWire.Page> pages, RegistryAccess registries) {
        var response = decodePages(pages, registries);
        latest = response;
        boolean newIntent = response.openIntent != null && !response.openIntent.equals(seenOpenIntent);
        pendingOpen = !NO_VIEW.equals(response.view()) && (pendingOpen || newIntent || response.openIntent == null && response.open());
        seenOpenIntent = response.openIntent;
    }

    static Response decodePages(List<PagedWire.Page> pages, RegistryAccess registries) {
        var reader = new Rows();
        PagedWire.readRecords(pages, registries, reader::read);
        if (reader.header == null) throw new DecoderException("Missing registrar header");
        var line = pages.getFirst().line();
        if (!Objects.equals(line == null ? "" : line, reader.header.getString("line"))
                || (line == null) != NO_VIEW.equals(reader.view) || line == null && reader.open) {
            throw new DecoderException("Conflicting registrar identity");
        }
        reader.header.put("scopes", reader.scopes);
        reader.header.put("devices", reader.devices);
        return new Response(reader.open, reader.view, RegistrarSnapshot.unpack(reader.header), reader.intent);
    }

    private static final class Rows {
        final ListTag scopes = new ListTag(), devices = new ListTag();
        CompoundTag header;
        UUID view;
        UUID intent;
        boolean open;
        int lastTag = HEADER;

        void read(FriendlyByteBuf buf) {
            int tag = buf.readUnsignedByte();
            if (tag < lastTag || (tag == HEADER) != (header == null) || tag > DEVICE) {
                throw new DecoderException("Misordered registrar records");
            }
            lastTag = tag;
            switch (tag) {
                case HEADER -> {
                    open = DagNetwork.readFlag(buf, "registrar open");
                    view = buf.readUUID();
                    intent = readIntent(buf);
                    header = row(buf);
                    if (header.contains("scopes") || header.contains("devices")) throw new DecoderException("Embedded registrar rows");
                }
                case SCOPE -> {
                    if (scopes.size() >= RegistrarRegistry.MAX_SCOPES) throw new DecoderException("Too many registrar scopes");
                    scopes.add(row(buf));
                }
                case DEVICE -> {
                    if (devices.size() >= RegistrarRegistry.MAX_DEVICES) throw new DecoderException("Too many registrar devices");
                    devices.add(row(buf));
                }
                default -> throw new DecoderException("Unknown registrar record");
            }
        }

        private static CompoundTag row(FriendlyByteBuf buf) {
            if (!(buf.readNbt(new NbtAccounter(MAX_ROW_HEAP, 16)) instanceof CompoundTag row)) {
                throw new DecoderException("Invalid registrar row");
            }
            return row;
        }
    }

    public static void send(String op, String scope, String value, int number, UUID view) {
        PacketDistributor.sendToServer(new Request(Op.valueOf(op), scope, value, number, view));
    }

    public static boolean takeOpen() {
        boolean open = pendingOpen;
        pendingOpen = false;
        return open;
    }

    public static void clear() {
        latest = null;
        pendingOpen = false;
        PagedNetwork.cancel(PagedWire.Kind.REGISTRAR);
        seenOpenIntent = null;
    }

    public static void register(PayloadRegistrar registrar, BiConsumer<ServerPlayer, Request> handler) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
                handler.accept(player, request);
            }
        });
    }
}
