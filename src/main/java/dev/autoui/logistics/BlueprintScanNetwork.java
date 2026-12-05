package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.registry.RelativeFace;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.HandlerThread;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Validates portable JSON server-side; physical bindings only travel to clients as previews. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanNetwork {
    private static final int MAX_LINE_ID = LiveLineNetwork.MAX_LINE_ID_LENGTH;
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int MAX_CONFIRM_BYTES = HostToken.MAX_WIRE_BYTES + 2 * UUID_BYTES + 1 + MAX_LINE_ID;
    private static final int MAX_PREVIEW_SLOTS = WorkflowBlueprint.MAX_SCAN_BINDINGS;
    private static final int MAX_SLOT_BYTES = 8 + Long.BYTES + 2 + WorkflowBlueprint.MAX_BLOCK_ID_LENGTH
            + 2 + 3 * DagGraph.MAX_PORTS_PER_NODE;
    private static final int MAX_PREVIEW_BYTES = 2 * UUID_BYTES + 8 + MAX_PREVIEW_SLOTS * MAX_SLOT_BYTES;
    private static final int MAX_QUEUED_CONFIRMS = 64;
    private static final HashSet<Channel> queuedConfirms = new HashSet<>();
    private static UUID waiting;
    private static String waitingLine;
    private static boolean serverProgress;
    private static volatile Reply latest;

    private BlueprintScanNetwork() {}

    public enum Status {
        READY, INCOMPLETE, APPLIED, UNAUTHORIZED, CONTROLLER_REQUIRED, STALE_LINE, INVALID_REQUIREMENTS, LEGACY_VERSION,
        PENDING_ITEMS, STALE_PREVIEW, DEVICE_CHANGED, THROTTLED, TRANSFER_BUSY, TRANSFER_LIMIT
    }

    public record ScanRequest(HostToken host, UUID requestId, String expectedLine, String blueprintJson) {
        public ScanRequest(UUID requestId, String expectedLine, String blueprintJson) {
            this(LiveLineNetwork.hostToken(), requestId, expectedLine, blueprintJson);
        }

        public static ScanRequest forBlueprint(UUID requestId, String line, WorkflowBlueprint blueprint) {
            return forBlueprint(LiveLineNetwork.hostToken(), requestId, line, blueprint);
        }

        public static ScanRequest forBlueprint(HostToken host, UUID requestId, String line, WorkflowBlueprint blueprint) {
            return new ScanRequest(host, requestId, line, blueprint.toCompactJson());
        }

        public boolean valid() {
            return host != null && requestId != null && LiveLineNetwork.validLineId(expectedLine)
                    && blueprintJson != null && !blueprintJson.isEmpty() && blueprintJson.length() <= BlueprintUploads.MAX_BYTES
                    && ByteBufUtil.utf8Bytes(blueprintJson) <= BlueprintUploads.MAX_BYTES;
        }
    }

    public record ScanPage(HostToken host, UUID request, String line, int length, int index,
                           byte[] fragment) implements CustomPacketPayload {
        public static final Type<ScanPage> ID = id("blueprint_scan");
        static final StreamCodec<FriendlyByteBuf, ScanPage> CODEC = StreamCodec.of((buf, page) -> {
            HostToken.CODEC.encode(buf, page.host);
            buf.writeUUID(page.request).writeUtf(page.line, MAX_LINE_ID).writeVarInt(page.length).writeVarInt(page.index)
                    .writeBytes(page.fragment);
        }, buf -> DagNetwork.decodeBounded(buf, BlueprintUploads.PAGE_BYTES,
                "blueprint upload page", ScanPage::read));

        public ScanPage {
            if (host == null || !BlueprintUploads.valid(request, line, length, index)
                    || fragment == null || fragment.length != BlueprintUploads.fragmentBytes(length, index)) {
                throw new IllegalArgumentException("Invalid blueprint upload page");
            }
        }

        private static ScanPage read(FriendlyByteBuf buf) {
            var host = HostToken.CODEC.decode(buf);
            var request = buf.readUUID();
            var line = buf.readUtf(MAX_LINE_ID);
            int length = DagNetwork.readCanonicalVarInt(buf), index = DagNetwork.readCanonicalVarInt(buf);
            if (!BlueprintUploads.valid(request, line, length, index)
                    || buf.readableBytes() != BlueprintUploads.fragmentBytes(length, index)) {
                throw new DecoderException("Invalid blueprint upload page geometry");
            }
            var fragment = new byte[buf.readableBytes()];
            buf.readBytes(fragment);
            return new ScanPage(host, request, line, length, index, fragment);
        }

        @Override public Type<ScanPage> type() { return ID; }
    }

    public record ConfirmRequest(HostToken host, UUID requestId, String expectedLine, UUID token) implements CustomPacketPayload {
        public ConfirmRequest(UUID requestId, String expectedLine, UUID token) {
            this(LiveLineNetwork.hostToken(), requestId, expectedLine, token);
        }

        public static final Type<ConfirmRequest> ID = id("blueprint_confirm");
        static final StreamCodec<FriendlyByteBuf, ConfirmRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint confirmation");
            HostToken.CODEC.encode(buf, request.host());
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID).writeUUID(request.token());
        }, buf -> DagNetwork.decodeBounded(buf, MAX_CONFIRM_BYTES, "blueprint confirmation", input -> {
            var request = new ConfirmRequest(HostToken.CODEC.decode(input), input.readUUID(),
                    input.readUtf(MAX_LINE_ID), input.readUUID());
            if (!request.valid()) throw new DecoderException("Invalid blueprint confirmation");
            return request;
        }));

        public boolean valid() {
            return host != null && requestId != null && LiveLineNetwork.validLineId(expectedLine) && token != null;
        }

        @Override public Type<ConfirmRequest> type() { return ID; }
    }

    record Progress(HostToken host, UUID request) implements CustomPacketPayload {
        static final Type<Progress> ID = id("blueprint_progress");
        static final StreamCodec<FriendlyByteBuf, Progress> CODEC = StreamCodec.of(
                (buf, progress) -> { HostToken.CODEC.encode(buf, progress.host); buf.writeUUID(progress.request); },
                buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + UUID_BYTES, "blueprint progress",
                        input -> new Progress(HostToken.CODEC.decode(input), input.readUUID())));

        @Override public Type<Progress> type() { return ID; }
    }

    public record Reply(UUID requestId, Status status, UUID token, boolean truncated, List<Slot> slots) {
        static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, reply) -> {
            buf.writeUUID(reply.requestId());
            writeHeader(buf, reply);
            buf.writeVarInt(reply.slots().size());
            for (var slot : reply.slots()) writeSlot(buf, slot);
        }, buf -> DagNetwork.decodeBounded(buf, MAX_PREVIEW_BYTES, "blueprint preview", Reply::read));

        private static Reply read(FriendlyByteBuf buf) {
            var request = buf.readUUID();
            var status = readEnum(buf, Status.values());
            boolean truncated = DagNetwork.readFlag(buf, "blueprint truncated");
            var token = status == Status.READY ? buf.readUUID() : null;
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_PREVIEW_SLOTS || count > buf.readableBytes()) {
                throw new DecoderException("Invalid blueprint binding count");
            }
            var slots = new ArrayList<Slot>(count);
            for (int i = 0; i < count; i++) slots.add(readSlot(buf));
            return new Reply(request, status, token, truncated, slots);
        }

        public Reply {
            slots = List.copyOf(slots);
            if (requestId == null || status == null || slots.size() > MAX_PREVIEW_SLOTS
                    || (token != null) != (status == Status.READY)) throw new IllegalArgumentException("Invalid preview envelope");
            var ids = new HashSet<SlotKey>();
            var primaries = new HashMap<Integer, Slot>();
            var positions = new HashSet<BlockPos>();
            for (var slot : slots) {
                if (slot.id() < 0 || slot.memberId() < 0 || slot.memberId() > NodePolicy.MAX_MEMBER_ID
                        || !ids.add(new SlotKey(slot.id(), slot.memberId())) || slot.memberId() != 0 && slot.relay()
                        || (slot.placement() == null) != (slot.missing() != null)
                        || slot.placement() == null && status == Status.READY) throw new IllegalArgumentException("Invalid preview slot");
                if (slot.memberId() == 0) primaries.put(slot.id(), slot);
                if (slot.placement() != null) {
                    validatePlacement(slot.placement(), slot.relay());
                    if (!positions.add(slot.placement().pos())) throw new IllegalArgumentException("Duplicate preview position");
                }
            }
            for (var slot : slots) {
                if (slot.memberId() == 0) continue;
                var primary = primaries.get(slot.id());
                var placement = slot.placement();
                if (primary == null || primary.relay() || placement != null && (primary.placement() == null
                        || !placement.block().equals(primary.placement().block())
                        || !placement.relativePorts().equals(primary.placement().relativePorts()))) {
                    throw new IllegalArgumentException("Preview member does not match the primary");
                }
            }
        }

    }

    private record SlotKey(int id, int member) {}

    private static void writeHeader(FriendlyByteBuf buf, Reply reply) {
        buf.writeEnum(reply.status()).writeBoolean(reply.truncated());
        if (reply.status() == Status.READY) buf.writeUUID(reply.token());
    }

    private static void writeSlot(FriendlyByteBuf buf, Slot slot) {
        buf.writeVarInt(slot.id()).writeVarInt(slot.memberId()).writeBoolean(slot.relay()).writeBoolean(slot.placement() != null);
        if (slot.placement() == null) buf.writeEnum(slot.missing());
        else writePlacement(buf, slot.placement());
    }

    private static Slot readSlot(FriendlyByteBuf buf) {
        int device = DagNetwork.readStableId(buf, "blueprint slot");
        int member = DagNetwork.readRange(buf, 0, NodePolicy.MAX_MEMBER_ID, "blueprint member");
        boolean relay = DagNetwork.readFlag(buf, "blueprint relay");
        return DagNetwork.readFlag(buf, "blueprint placement") ? new Slot(device, member, relay, readPlacement(buf, relay), null)
                : new Slot(device, member, relay, null, readEnum(buf, MissingReason.values()));
    }

    static PagedWire.Batch pages(Reply reply) {
        try (var pages = new PagedWire.Builder()) {
            pages.add(buf -> { buf.writeByte(0); writeHeader(buf, reply); });
            for (var slot : reply.slots()) pages.add(buf -> { buf.writeByte(1); writeSlot(buf, slot); });
            return pages.finish();
        }
    }

    static Reply decodePages(List<PagedWire.Page> pages, RegistryAccess registries) {
        PagedWire.requireComplete(pages);
        var reader = new PreviewReader();
        PagedWire.readRecords(pages, registries, reader::read);
        var first = pages.getFirst();
        if (reader.status == null || (first.line() == null) != (reader.slots.isEmpty() && reader.status != Status.READY)) {
            throw new DecoderException("Invalid preview identity");
        }
        return new Reply(first.request(), reader.status, reader.token, reader.truncated, reader.slots);
    }

    private static final class PreviewReader {
        final List<Slot> slots = new ArrayList<>();
        Status status;
        UUID token;
        boolean truncated;

        void read(FriendlyByteBuf buf) {
            int tag = buf.readUnsignedByte();
            if (tag == 0 && status == null) {
                status = readEnum(buf, Status.values());
                truncated = DagNetwork.readFlag(buf, "blueprint truncated");
                token = status == Status.READY ? buf.readUUID() : null;
            } else if (tag == 1 && status != null && slots.size() < MAX_PREVIEW_SLOTS) {
                slots.add(readSlot(buf));
            } else {
                throw new DecoderException("Invalid preview record");
            }
        }
    }

    private static void validatePlacement(Placement p, boolean relay) {
        if (!DagLineStore.validPosition(p.pos()) || !WorkflowBlueprint.validBlockId(p.block())
                || relay != WorkflowBlueprint.RELAY_BLOCK.equals(p.block())
                || relay && !p.ports().isEmpty() || p.ports().size() > DagGraph.MAX_PORTS_PER_NODE) {
            throw new IllegalArgumentException("Invalid preview placement");
        }
        int seen = 0;
        for (var port : p.ports()) {
            int bit = 1 << (port.type().ordinal() * DagGraph.FACE_COUNT + RelativeFace.fromPhysical(p.frontFace(), port.side()).code());
            if ((seen & bit) != 0 || port.buffer() && !port.input()) throw new IllegalArgumentException("Invalid preview port");
            seen |= bit;
        }
    }

    private static void writePlacement(FriendlyByteBuf buf, Placement placement) {
        buf.writeBlockPos(placement.pos()).writeUtf(placement.block().toString(), WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        buf.writeEnum(placement.frontFace());
        var ports = placement.ports();
        buf.writeVarInt(ports.size());
        for (var port : ports) {
            buf.writeEnum(port.type()).writeVarInt(RelativeFace.fromPhysical(placement.frontFace(), port.side()).code());
            buf.writeByte((port.input() ? 1 : 0) | (port.output() ? 2 : 0) | (port.buffer() ? 4 : 0));
        }
    }

    private static Placement readPlacement(FriendlyByteBuf buf, boolean relay) {
        var pos = buf.readBlockPos();
        var rawBlock = buf.readUtf(WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        var block = ResourceLocation.tryParse(rawBlock);
        if (block == null || !rawBlock.equals(block.toString()) || !WorkflowBlueprint.validBlockId(block)
                || relay != WorkflowBlueprint.RELAY_BLOCK.equals(block)) {
            throw new DecoderException("Invalid blueprint preview block");
        }
        var front = readEnum(buf, Direction.values());
        if (!front.getAxis().isHorizontal()) throw new DecoderException("Invalid blueprint placement front");
        int count = buf.readVarInt();
        if (count < 0 || count > DagGraph.MAX_PORTS_PER_NODE || relay && count != 0) {
            throw new DecoderException("Invalid blueprint preview port count");
        }
        var ports = new ArrayList<Need>(count);
        for (int i = 0; i < count; i++) {
            var type = readEnum(buf, MediaType.values());
            var side = RelativeFace.fromCode(buf.readVarInt()).resolve(front);
            int flags = buf.readUnsignedByte();
            if ((flags & ~7) != 0) {
                throw new DecoderException("Invalid blueprint preview port");
            }
            ports.add(new Need(type, side, (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0));
        }
        return new Placement(pos, block, ports, front);
    }

    private static <T extends CustomPacketPayload> Type<T> id(String path) {
        return new Type<>(LiveLineNetwork.channel(path));
    }

    private static <E extends Enum<E>> E readEnum(FriendlyByteBuf buf, E[] values) {
        int ordinal = buf.readVarInt();
        if (ordinal < 0 || ordinal >= values.length) throw new DecoderException("Invalid blueprint enum");
        return values[ordinal];
    }

    public static Reply takeReply(UUID requestId) {
        var reply = latest;
        if (reply == null || !reply.requestId().equals(requestId)) return null;
        latest = null;
        return reply;
    }

    public static void send(ScanRequest request) {
        if (request.host() == null || !request.host().equals(LiveLineNetwork.hostToken())) return;
        if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint upload");
        begin(request.requestId(), request.expectedLine());
        BlueprintUploads.send(request);
    }

    public static void send(ConfirmRequest request) {
        if (request.host() == null || !request.host().equals(LiveLineNetwork.hostToken())) return;
        begin(request.requestId(), request.expectedLine());
        PacketDistributor.sendToServer(request);
    }

    private static void begin(UUID request, String line) {
        clear();
        waiting = request;
        waitingLine = line;
    }

    public static void clear() {
        waiting = null;
        waitingLine = null;
        serverProgress = false;
        latest = null;
        BlueprintUploads.clearClient();
        PagedNetwork.cancel(PagedWire.Kind.BLUEPRINT);
    }

    public static boolean inProgress() {
        boolean heartbeat = serverProgress;
        serverProgress = false;
        return heartbeat || BlueprintUploads.sending() || PagedNetwork.inProgress(PagedWire.Kind.BLUEPRINT);
    }
    public static void clientTick() { BlueprintUploads.clientTick(); }

    static boolean expects(UUID request, String line) {
        return request.equals(waiting) && (line == null || line.equals(waitingLine));
    }

    static void receive(Reply reply) {
        waiting = null;
        waitingLine = null;
        serverProgress = false;
        BlueprintUploads.clearClient();
        latest = reply;
    }

    static void sendStatus(ServerPlayer player, HostToken host, UUID request, Status status) {
        sendPreview(player, host, null, null, new Reply(request, status, null, false, List.of()));
    }

    static void sendProgress(ServerPlayer player, HostToken host, UUID request) {
        if (LiveLineNetwork.supports(player, Progress.ID) && player.connection.getConnection().channel().isWritable()) {
            PacketDistributor.sendToPlayer(player, new Progress(host, request));
        }
    }

    static void sendPreview(ServerPlayer player, HostToken host, String line, UUID revision, Reply reply) {
        if (reply.slots().isEmpty() && reply.status() != Status.READY) {
            PagedNetwork.sendCompact(player, PagedWire.Kind.BLUEPRINT, host, reply.requestId(), pages(reply));
            return;
        }
        var graph = ControllerAccess.writableGraph(player);
        var error = LiveLineNetwork.targetError(graph, host, line);
        if (error != null || !graph.line().graphRevision.equals(revision)) {
            sendStatus(player, host, reply.requestId(), "denied".equals(error) ? Status.UNAUTHORIZED : Status.STALE_LINE);
            return;
        }
        var allowed = PagedNetwork.graphGuard(player, host, line, revision, true);
        try {
            if (!PagedNetwork.send(player, PagedWire.Kind.BLUEPRINT, host, line, revision, reply.requestId(), allowed, pages(reply),
                    failure -> sendStatus(player, host, reply.requestId(), failure == PagedNetwork.Failure.BUSY
                            ? Status.TRANSFER_BUSY : Status.STALE_LINE))) {
                sendStatus(player, host, reply.requestId(), allowed.getAsBoolean() ? Status.TRANSFER_BUSY : Status.STALE_LINE);
            }
        } catch (PagedWire.LimitExceeded exceeded) {
            sendStatus(player, host, reply.requestId(), allowed.getAsBoolean() ? Status.TRANSFER_LIMIT : Status.STALE_LINE);
        }
    }

    private static void enqueueUpload(ScanPage page, IPayloadContext ctx) {
        var listener = ctx.listener();
        if (!listener.hasChannel(PagedWire.Page.ID.id())
                || !(listener.getMainThreadEventLoop() instanceof MinecraftServer server)) return;
        var channel = ctx.connection().channel();
        var queue = BlueprintUploads.queuedFragments(server, channel);
        if (queue == null) return;
        var host = page.host();
        queue.enqueue(channel, page, ctx::enqueueWork, fragment -> {
            var player = uploadPlayer(ctx);
            if (player != null) BlueprintUploads.receive(player, fragment);
        }, request -> {
            var player = uploadPlayer(ctx);
            if (player != null) BlueprintUploads.refuse(player, host, request);
        });
    }

    private static ServerPlayer uploadPlayer(IPayloadContext ctx) {
        return ctx.player() instanceof ServerPlayer player && player.connection == ctx.listener()
                && LiveLineNetwork.supports(player, PagedWire.Page.ID) ? player : null;
    }

    private static void enqueueConfirm(ConfirmRequest request, IPayloadContext ctx) {
        var channel = ctx.connection().channel();
        if (channel == null || !channel.isOpen() || !ctx.listener().hasChannel(PagedWire.Page.ID.id())) return;
        synchronized (queuedConfirms) {
            if (queuedConfirms.size() >= MAX_QUEUED_CONFIRMS || !queuedConfirms.add(channel)) return;
        }
        try {
            ctx.enqueueWork(() -> {
                var player = uploadPlayer(ctx);
                if (player != null) {
                    if (LiveLineNetwork.targetError(ControllerAccess.writableGraph(player), request.host(),
                            request.expectedLine()) == null) BlueprintUploads.drop(player);
                    BlueprintScanService.enqueueConfirm(player, request);
                }
            }).whenComplete((unused, failure) -> releaseConfirm(channel));
        } catch (RuntimeException | Error failure) {
            releaseConfirm(channel);
            throw failure;
        }
    }

    private static void releaseConfirm(Channel channel) {
        synchronized (queuedConfirms) {
            queuedConfirms.remove(channel);
        }
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(LiveLineNetwork.PROTOCOL);
        registrar.executesOn(HandlerThread.NETWORK).playToServer(ScanPage.ID, ScanPage.CODEC, BlueprintScanNetwork::enqueueUpload);
        registrar.playToClient(Progress.ID, Progress.CODEC, (progress, ctx) -> {
            if (progress.host.equals(LiveLineNetwork.hostToken()) && expects(progress.request, null)) serverProgress = true;
        });
        registrar.executesOn(HandlerThread.NETWORK).playToServer(ConfirmRequest.ID, ConfirmRequest.CODEC, BlueprintScanNetwork::enqueueConfirm);
    }

}
