package dev.autoui.logistics.registry;

import dev.autoui.logistics.DagNetwork;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.PagedNetwork;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarRegistry.Library;
import dev.autoui.logistics.registry.RegistrarRegistry.Ref;
import io.netty.handler.codec.DecoderException;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntLists;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongLists;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.List;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

public final class RegistrarNetwork {
    private static final int MAX_VALUE = 72, MAX_REQUEST_BYTES = 384;
    private static final int MAX_RESPONSE_BYTES = 1_000_000, MAX_NBT_HEAP = 8 * 1024 * 1024;
    private static final int MAX_ROW_HEAP = 64 * 1024, HEADER = 0, SCOPE = 1, DEVICE = 2;
    private static final int MAX_PROJECTED_HEAP = 32 * 1024 * 1024;
    private static final int ALPHA_ONE_ROWS = 512;
    public static final UUID NO_VIEW = new UUID(0, 0);
    private static final Map<Source, ClientView> CLIENT = new EnumMap<>(Source.class);

    private RegistrarNetwork() {}

    public enum Source {
        CONSOLE(PagedWire.Kind.REGISTRAR), WAND(PagedWire.Kind.WAND);

        private final PagedWire.Kind kind;
        Source(PagedWire.Kind kind) { this.kind = kind; }
        public PagedWire.Kind kind() { return kind; }
    }

    private static final class ClientView {
        Response latest;
        UUID consumedOpenIntent;
        boolean pendingOpen;
    }

    public enum Op {
        SELECT_SCOPE, TAG_CREATE, TAG_DELETE, TAG_TOGGLE, ARRAY_SELECT, REBIND_SELECT, HIGHLIGHT, FILTER, CLEAR,
        DELETE_MODE, COLOR, ARRAY_CREATE, REFERENCE, REMOVE, PORT, SYNC;

        public boolean canvasEdit() { return this == REFERENCE || this == REMOVE || this == PORT; }
    }

    public record Request(Op op, String scope, String value, int number, UUID view, Source source, UUID host,
                          UUID consoleSession) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("registrar_request"));
        private static final Op[] OPS = Op.values();
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
                (buf, req) -> buf.writeByte(req.op.ordinal()).writeUtf(req.scope, LiveLineNetwork.MAX_LINE_ID_LENGTH)
                        .writeUtf(req.value, MAX_VALUE).writeVarInt(req.number).writeUUID(req.view)
                        .writeByte(req.source.ordinal()).writeUUID(req.host)
                        .writeUUID(req.consoleSession == null ? NO_VIEW : req.consoleSession),
                buf -> DagNetwork.decodeBounded(buf, MAX_REQUEST_BYTES, "registrar request", in -> {
                    int op = in.readUnsignedByte();
                    if (op >= OPS.length) throw new IllegalArgumentException("Invalid registrar operation");
                    var scope = in.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH);
                    var value = in.readUtf(MAX_VALUE);
                    int number = in.readVarInt();
                    var view = in.readUUID();
                    int source = in.readUnsignedByte();
                    if (source >= Source.values().length) throw new IllegalArgumentException("Invalid registrar source");
                    var host = in.readUUID();
                    var session = in.readUUID();
                    return new Request(OPS[op], scope, value, number, view, Source.values()[source], host,
                            NO_VIEW.equals(session) ? null : session);
                }));

        public Request {
            if (op == null || scope == null || !scope.isEmpty() && !RegistrarRegistry.validScope(scope)
                    || value == null || value.length() > MAX_VALUE || view == null || source == null
                    || host == null || NO_VIEW.equals(host) || NO_VIEW.equals(consoleSession)
                    || (source == Source.CONSOLE) != (consoleSession != null)) {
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

    /** Opt-in for libraries that exceed the compact client row limit. */
    public record ExpandedRequest(Request request) implements CustomPacketPayload {
        public static final Type<ExpandedRequest> ID = new Type<>(LiveLineNetwork.channel("registrar_expanded_request"));
        static final StreamCodec<FriendlyByteBuf, ExpandedRequest> CODEC = Request.CODEC.map(ExpandedRequest::new, ExpandedRequest::request);

        @Override public Type<ExpandedRequest> type() { return ID; }
    }

    public static boolean supportsLibrary(int devices, boolean expanded) {
        return expanded || devices <= ALPHA_ONE_ROWS;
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

    private static void writeIntent(FriendlyByteBuf buf, UUID intent) {
        buf.writeBoolean(intent != null);
        if (intent != null) buf.writeUUID(intent);
    }

    private static UUID readIntent(FriendlyByteBuf buf) {
        return DagNetwork.readFlag(buf, "open intent") ? buf.readUUID() : null;
    }

    public static Response received(Source source) {
        var view = CLIENT.get(source);
        return view == null ? null : view.latest;
    }

    /** Whether the client should let an offhand tool intercept a normal main-hand block interaction. */
    public static boolean writableWand(dev.autoui.logistics.ControllerAccess.HostRef ref) {
        var response = received(Source.WAND);
        if (response == null || NO_VIEW.equals(response.view)) return false;
        var authority = RegistrarSnapshot.authority(response.state);
        return authority != null && authority.writable() && authority.host().equals(ref.hostId())
                && authority.anchor().equals(ref.pos()) && ref.dimension().location().toString().equals(response.state.getString("dimension"));
    }

    public static boolean isFeedback(Component message) {
        return message.getContents() instanceof TranslatableContents text && text.getKey().startsWith("autoui.registrar.feedback.");
    }

    public static PagedWire.Batch pages(Response response) {
        var header = RegistrarSnapshot.pack(response.state);
        var presets = RegistrarSnapshot.presets(header);
        var devices = header.getList("devices", CompoundTag.TAG_COMPOUND);
        try (var pages = new PageWriter(header, presets)) {
            pages.start(response.open, response.view, response.openIntent);
            for (var device : devices) pages.append(DEVICE, (CompoundTag) device);
            return pages.finish();
        }
    }

    public record ProjectedPages(PagedWire.Batch batch, LongList positions, IntList pageEnds) {
        public int through(int page) {
            return page < 0 ? 0 : page < pageEnds.size() ? pageEnds.getInt(page) : positions.size();
        }
    }

    public static final class PageWriter implements AutoCloseable {
        private final PagedWire.Builder pages = new PagedWire.Builder();
        private final LongArrayList positions = new LongArrayList();
        private final IntArrayList pageEnds = new IntArrayList();
        private final CompoundTag header;
        private final Map<String, List<String>> presets;
        private final String line, dimension;
        private int heap;

        private PageWriter(CompoundTag header, Map<String, List<String>> presets) {
            this.header = header;
            this.presets = presets;
            line = header.getString("line");
            dimension = header.getString("dimension");
        }

        public static PageWriter start(boolean open, UUID view, UUID intent, Library library, Map<String, String> lines,
                                       String active, ResourceLocation dimension, Function<Device, List<Ref>> references,
                                       RegistrarSnapshot.Authority authority) {
            var header = RegistrarSnapshot.header(library, lines, active, dimension, references, authority);
            var writer = new PageWriter(header, RegistrarSnapshot.presets(header));
            try {
                writer.start(open, view, intent);
                return writer;
            } catch (RuntimeException failure) {
                writer.close();
                throw failure;
            }
        }

        private void start(boolean open, UUID view, UUID intent) {
            var scopes = header.getList("scopes", CompoundTag.TAG_COMPOUND);
            header.remove("scopes");
            header.remove("devices");
            var row = header;
            account(row);
            pages.add(buf -> {
                buf.writeByte(HEADER).writeBoolean(open).writeUUID(view);
                writeIntent(buf, intent);
                buf.writeNbt(row);
            });
            for (var scope : scopes) append(SCOPE, (CompoundTag) scope);
        }

        public void device(Device device, List<Ref> refs) {
            var row = RegistrarSnapshot.writeDevice(device, dimension, line, refs);
            int page = append(DEVICE, RegistrarSnapshot.packDevice(row, presets));
            if (!device.lost()) {
                while (pageEnds.size() <= page) pageEnds.add(positions.size());
                positions.add(device.pos().asLong());
                pageEnds.set(page, positions.size());
            }
        }

        private int append(int kind, CompoundTag row) {
            account(row);
            return pages.addIndexed(buf -> buf.writeByte(kind).writeNbt(row));
        }

        private void account(CompoundTag row) {
            int cost = row.sizeInBytes();
            if (cost > MAX_ROW_HEAP / 2 || cost > MAX_PROJECTED_HEAP - heap) {
                throw new IllegalArgumentException("Registrar snapshot exceeds encoded NBT heap budget");
            }
            heap += cost;
        }

        public PagedWire.Batch finish() { return pages.finish(); }

        public ProjectedPages finishProjection() {
            return new ProjectedPages(finish(), LongLists.unmodifiable(positions), IntLists.unmodifiable(pageEnds));
        }

        @Override public void close() { pages.close(); }
    }

    public static void receive(List<PagedWire.Page> pages, RegistryAccess registries) {
        var response = decodePages(pages, registries);
        var first = pages.getFirst();
        var source = first.kind() == PagedWire.Kind.WAND ? Source.WAND : Source.CONSOLE;
        var client = CLIENT.computeIfAbsent(source, ignored -> new ClientView());
        if (NO_VIEW.equals(response.view) && client.latest != null && !NO_VIEW.equals(client.latest.view)) {
            var retained = RegistrarSnapshot.authority(client.latest.state);
            if (!first.host().hostId().equals(retained.host())
                    || source == Source.CONSOLE && !first.host().sessionId().equals(retained.consoleSession())) return;
        }
        client.latest = response;
        client.pendingOpen = source == Source.WAND && !NO_VIEW.equals(response.view())
                && (response.openIntent == null ? response.open() : !response.openIntent.equals(client.consumedOpenIntent));
    }

    public static Response decodePages(List<PagedWire.Page> pages, RegistryAccess registries) {
        var reader = new Rows();
        PagedWire.requireComplete(pages);
        PagedWire.readRecords(pages, registries, reader::read);
        if (reader.header == null) throw new DecoderException("Missing registrar header");
        var first = pages.getFirst();
        var line = first.line();
        var authority = RegistrarSnapshot.authority(reader.header);
        boolean wand = first.kind() == PagedWire.Kind.WAND;
        if (first.kind() != PagedWire.Kind.REGISTRAR && first.kind() != PagedWire.Kind.WAND
                || !Objects.equals(line == null ? "" : line, reader.header.getString("line"))
                || line != null && !first.dimension().equals(reader.header.getString("dimension"))
                || (line == null) != NO_VIEW.equals(reader.view) || line == null && (reader.open || authority != null)
                || line != null && (authority == null || !first.host().hostId().equals(authority.host())
                        || wand && (authority.consoleSession() != null || !first.host().sessionId().equals(reader.view))
                        || !wand && (reader.open || reader.intent != null || !first.host().sessionId().equals(authority.consoleSession())))) {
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
        int lastTag = HEADER, heap;
        long decodedHeap;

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
                case DEVICE -> devices.add(row(buf));
                default -> throw new DecoderException("Unknown registrar record");
            }
        }

        private CompoundTag row(FriendlyByteBuf buf) {
            var budget = new NbtAccounter(Math.min(MAX_ROW_HEAP, 2L * MAX_PROJECTED_HEAP - decodedHeap), 16);
            if (!(buf.readNbt(budget) instanceof CompoundTag row)) {
                throw new DecoderException("Invalid registrar row");
            }
            decodedHeap += budget.getUsage();
            int cost = row.sizeInBytes();
            if (cost > MAX_ROW_HEAP / 2 || cost > MAX_PROJECTED_HEAP - heap) {
                throw new DecoderException("Registrar snapshot exceeds NBT heap budget");
            }
            heap += cost;
            return row;
        }
    }

    public static void send(Request request, boolean expanded) {
        PacketDistributor.sendToServer(expanded ? new ExpandedRequest(request) : request);
    }

    public static boolean takeOpen() {
        var client = CLIENT.get(Source.WAND);
        if (client == null || !client.pendingOpen) return false;
        client.pendingOpen = false;
        if (client.latest.openIntent != null) client.consumedOpenIntent = client.latest.openIntent;
        return true;
    }

    public static void clear() {
        CLIENT.clear();
        for (var source : Source.values()) PagedNetwork.cancel(source.kind());
    }

    public static void register(PayloadRegistrar registrar, BiConsumer<ServerPlayer, Request> handler) {
        BiConsumer<Request, IPayloadContext> dispatch = (request, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) handler.accept(player, request);
        };
        registrar.playToServer(Request.ID, Request.CODEC, dispatch::accept);
        registrar.optional().playToServer(ExpandedRequest.ID, ExpandedRequest.CODEC, (request, ctx) -> dispatch.accept(request.request(), ctx));
    }
}
