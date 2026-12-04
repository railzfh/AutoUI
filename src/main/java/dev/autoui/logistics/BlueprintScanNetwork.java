package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Validates portable JSON server-side; physical bindings only travel to clients as previews. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanNetwork {
    private static final int MAX_LINE_ID = LiveLineNetwork.MAX_LINE_ID_LENGTH;
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int MAX_SCAN_BYTES = UUID_BYTES + 1 + MAX_LINE_ID + 3 + 3 * WorkflowBlueprint.MAX_JSON_LENGTH;
    private static final int MAX_CONFIRM_BYTES = 2 * UUID_BYTES + 1 + MAX_LINE_ID;
    private static final int MAX_SLOT_BYTES = 4 + Long.BYTES + 2 + WorkflowBlueprint.MAX_BLOCK_ID_LENGTH
            + 2 + 3 * DagGraph.MAX_PORTS_PER_NODE;
    private static final int MAX_PREVIEW_BYTES = 2 * UUID_BYTES + 8 + WorkflowBlueprint.MAX_BINDINGS * MAX_SLOT_BYTES;
    private static volatile Reply latest;

    private BlueprintScanNetwork() {}

    public enum Status {
        READY, INCOMPLETE, APPLIED, UNAUTHORIZED, CONTROLLER_REQUIRED, STALE_LINE, INVALID_REQUIREMENTS, LEGACY_VERSION,
        PENDING_ITEMS, STALE_PREVIEW, DEVICE_CHANGED, THROTTLED
    }

    public record ScanRequest(UUID requestId, String expectedLine, String blueprintJson) implements CustomPacketPayload {
        public static final Type<ScanRequest> ID = id("blueprint_scan");
        static final StreamCodec<FriendlyByteBuf, ScanRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint scan envelope");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID);
            buf.writeUtf(request.blueprintJson(), WorkflowBlueprint.MAX_JSON_LENGTH);
        }, buf -> DagNetwork.decodeBounded(buf, MAX_SCAN_BYTES, "blueprint scan", input -> {
            var request = new ScanRequest(input.readUUID(), input.readUtf(MAX_LINE_ID), input.readUtf(WorkflowBlueprint.MAX_JSON_LENGTH));
            if (!request.valid()) throw new DecoderException("Invalid blueprint scan envelope");
            return request;
        }));

        public static ScanRequest forBlueprint(UUID requestId, String line, WorkflowBlueprint blueprint) {
            return new ScanRequest(requestId, line, blueprint.toCompactJson());
        }

        public boolean valid() {
            return requestId != null && LiveLineNetwork.validLineId(expectedLine)
                    && blueprintJson != null && !blueprintJson.isEmpty() && blueprintJson.length() <= WorkflowBlueprint.MAX_JSON_LENGTH;
        }

        @Override public Type<ScanRequest> type() { return ID; }
    }

    public record ConfirmRequest(UUID requestId, String expectedLine, UUID token) implements CustomPacketPayload {
        public static final Type<ConfirmRequest> ID = id("blueprint_confirm");
        static final StreamCodec<FriendlyByteBuf, ConfirmRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint confirmation");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID).writeUUID(request.token());
        }, buf -> DagNetwork.decodeBounded(buf, MAX_CONFIRM_BYTES, "blueprint confirmation", input -> {
            var request = new ConfirmRequest(input.readUUID(), input.readUtf(MAX_LINE_ID), input.readUUID());
            if (!request.valid()) throw new DecoderException("Invalid blueprint confirmation");
            return request;
        }));

        public boolean valid() { return requestId != null && LiveLineNetwork.validLineId(expectedLine) && token != null; }

        @Override public Type<ConfirmRequest> type() { return ID; }
    }

    public record Reply(UUID requestId, Status status, UUID token, boolean truncated, List<Slot> slots)
            implements CustomPacketPayload {
        public static final Type<Reply> ID = id("blueprint_preview");
        static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, reply) -> {
            buf.writeUUID(reply.requestId()).writeEnum(reply.status()).writeBoolean(reply.truncated());
            if (reply.status() == Status.READY) buf.writeUUID(reply.token());
            buf.writeVarInt(reply.slots().size());
            for (var slot : reply.slots()) {
                buf.writeVarInt(slot.id()).writeVarInt(slot.memberId()).writeBoolean(slot.relay()).writeBoolean(slot.placement() != null);
                if (slot.placement() == null) buf.writeEnum(slot.missing());
                else writePlacement(buf, slot.placement());
            }
        }, buf -> DagNetwork.decodeBounded(buf, MAX_PREVIEW_BYTES, "blueprint preview", Reply::read));

        private static Reply read(FriendlyByteBuf buf) {
            var request = buf.readUUID();
            var status = readEnum(buf, Status.values());
            boolean truncated = DagNetwork.readFlag(buf, "blueprint truncated");
            var token = status == Status.READY ? buf.readUUID() : null;
            int count = buf.readVarInt();
            if (count < 0 || count > WorkflowBlueprint.MAX_BINDINGS) throw new DecoderException("Invalid blueprint binding count");
            var slots = new ArrayList<Slot>(count);
            for (int i = 0; i < count; i++) {
                int device = buf.readVarInt();
                int member = buf.readVarInt();
                boolean relay = DagNetwork.readFlag(buf, "blueprint relay");
                if (!DagNetwork.readFlag(buf, "blueprint placement")) {
                    slots.add(new Slot(device, member, relay, null, readEnum(buf, MissingReason.values())));
                } else {
                    slots.add(new Slot(device, member, relay, readPlacement(buf, relay), null));
                }
            }
            return new Reply(request, status, token, truncated, slots);
        }

        public Reply {
            slots = List.copyOf(slots);
            if (requestId == null || status == null || slots.size() > WorkflowBlueprint.MAX_BINDINGS
                    || (token != null) != (status == Status.READY)) throw new IllegalArgumentException("Invalid preview envelope");
            var ids = new int[WorkflowBlueprint.MAX_NODES];
            var primaries = new Slot[ids.length];
            var positions = new HashSet<BlockPos>();
            for (var slot : slots) {
                if (slot.id() < 0 || slot.id() >= ids.length
                        || slot.memberId() < 0 || slot.memberId() >= WorkflowBlueprint.MAX_MEMBERS_PER_NODE
                        || (ids[slot.id()] & (1 << slot.memberId())) != 0 || slot.memberId() != 0 && slot.relay()
                        || (slot.placement() == null) != (slot.missing() != null)
                        || slot.placement() == null && status == Status.READY) throw new IllegalArgumentException("Invalid preview slot");
                ids[slot.id()] |= 1 << slot.memberId();
                if (slot.memberId() == 0) primaries[slot.id()] = slot;
                if (slot.placement() != null) {
                    validatePlacement(slot.placement(), slot.relay());
                    if (!positions.add(slot.placement().pos())) throw new IllegalArgumentException("Duplicate preview position");
                }
            }
            for (var slot : slots) {
                if (slot.memberId() == 0) continue;
                var primary = primaries[slot.id()];
                var placement = slot.placement();
                if (primary == null || primary.relay() || placement != null && (primary.placement() == null
                        || !placement.block().equals(primary.placement().block())
                        || !placement.relativePorts().equals(primary.placement().relativePorts()))) {
                    throw new IllegalArgumentException("Preview member does not match the primary");
                }
            }
        }

        @Override public Type<Reply> type() { return ID; }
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

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(LiveLineNetwork.PROTOCOL).optional();
        registrar.playToServer(ScanRequest.ID, ScanRequest.CODEC, (request, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && hasReplyChannel(player)) {
                PacketDistributor.sendToPlayer(player, BlueprintScanService.scan(player, request));
            }
        });
        registrar.playToServer(ConfirmRequest.ID, ConfirmRequest.CODEC, (request, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && hasReplyChannel(player)) {
                var reply = BlueprintScanService.confirm(player, request);
                if (reply.status() == Status.APPLIED && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
                    var owned = LiveLineData.get(player.serverLevel()).findLines(player.getUUID());
                    LiveLineService.sendSnapshot(player, owned);
                }
                PacketDistributor.sendToPlayer(player, reply);
            }
        });
        registrar.playToClient(Reply.ID, Reply.CODEC, (reply, ctx) -> latest = reply);
    }

    private static boolean hasReplyChannel(ServerPlayer player) {
        return NetworkRegistry.hasChannel(player.connection, Reply.ID.id());
    }
}
