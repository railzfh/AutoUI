package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import io.netty.handler.codec.DecoderException;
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
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** The v18 channel validates portable JSON server-side; physical bindings only travel to clients. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanNetwork {
    private static final int MAX_LINE_ID = 24;
    private static volatile Reply latest;

    private BlueprintScanNetwork() {}

    public enum Status {
        READY, INCOMPLETE, APPLIED, UNAUTHORIZED, CONTROLLER_REQUIRED, STALE_LINE, INVALID_REQUIREMENTS, LEGACY_VERSION,
        PENDING_ITEMS, STALE_PREVIEW, DEVICE_CHANGED, THROTTLED
    }

    public record ScanRequest(UUID requestId, String expectedLine, String blueprintJson) implements CustomPacketPayload {
        public static final Type<ScanRequest> ID = id("blueprint_scan_v18");
        static final StreamCodec<FriendlyByteBuf, ScanRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint scan envelope");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID);
            buf.writeUtf(request.blueprintJson(), WorkflowBlueprint.MAX_JSON_LENGTH);
        }, buf -> {
            var request = new ScanRequest(buf.readUUID(), buf.readUtf(MAX_LINE_ID), buf.readUtf(WorkflowBlueprint.MAX_JSON_LENGTH));
            if (!request.valid()) throw new DecoderException("Invalid blueprint scan envelope");
            return request;
        });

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
        public static final Type<ConfirmRequest> ID = id("blueprint_confirm_v18");
        static final StreamCodec<FriendlyByteBuf, ConfirmRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint confirmation");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID).writeUUID(request.token());
        }, buf -> {
            var request = new ConfirmRequest(buf.readUUID(), buf.readUtf(MAX_LINE_ID), buf.readUUID());
            if (!request.valid()) throw new DecoderException("Invalid blueprint confirmation");
            return request;
        });

        public boolean valid() { return requestId != null && LiveLineNetwork.validLineId(expectedLine) && token != null; }

        @Override public Type<ConfirmRequest> type() { return ID; }
    }

    public record Reply(UUID requestId, Status status, UUID token, boolean truncated, List<Slot> slots)
            implements CustomPacketPayload {
        public static final Type<Reply> ID = id("blueprint_preview_v18");
        static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, reply) -> {
            if (reply.slots().size() > WorkflowBlueprint.MAX_BINDINGS) throw new IllegalArgumentException("Too many blueprint bindings");
            buf.writeUUID(reply.requestId()).writeEnum(reply.status()).writeBoolean(reply.truncated());
            if (reply.status() == Status.READY) buf.writeUUID(reply.token());
            buf.writeVarInt(reply.slots().size());
            for (var slot : reply.slots()) {
                buf.writeVarInt(slot.id()).writeBoolean(slot.relay()).writeBoolean(slot.placement() != null);
                if (slot.placement() == null) buf.writeEnum(slot.missing());
                else writePlacement(buf, slot.placement());
            }
        }, buf -> {
            var request = buf.readUUID();
            var status = readEnum(buf, Status.values());
            boolean truncated = buf.readBoolean();
            var token = status == Status.READY ? buf.readUUID() : null;
            int count = buf.readVarInt();
            if (count < 0 || count > WorkflowBlueprint.MAX_BINDINGS) throw new DecoderException("Invalid blueprint binding count");
            var slots = new ArrayList<Slot>(count);
            var ids = new HashSet<Integer>();
            for (int i = 0; i < count; i++) {
                int device = buf.readVarInt();
                boolean relay = buf.readBoolean();
                if (device < 0 || device >= WorkflowBlueprint.MAX_BINDINGS || !ids.add(device)
                        || relay && device >= WorkflowBlueprint.MAX_NODES) {
                    throw new DecoderException("Invalid blueprint device ID");
                }
                if (!buf.readBoolean()) {
                    if (status == Status.READY) throw new DecoderException("Incomplete ready preview");
                    slots.add(new Slot(device, relay, null, readEnum(buf, MissingReason.values())));
                } else {
                    slots.add(new Slot(device, relay, readPlacement(buf, device, relay), null));
                }
            }
            return new Reply(request, status, token, truncated, slots);
        });

        public Reply { slots = List.copyOf(slots); }

        @Override public Type<Reply> type() { return ID; }
    }

    private static void writePlacement(FriendlyByteBuf buf, Placement placement) {
        buf.writeBlockPos(placement.pos()).writeUtf(placement.block().toString(), WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        int mask = 0;
        for (var port : placement.faces().keySet()) mask |= 1 << port.ordinal();
        buf.writeByte(mask);
        for (var port : Port.values()) {
            if ((mask & 1 << port.ordinal()) != 0) buf.writeEnum(placement.faces().get(port));
        }
    }

    private static Placement readPlacement(FriendlyByteBuf buf, int device, boolean relay) {
        var pos = buf.readBlockPos();
        var rawBlock = buf.readUtf(WorkflowBlueprint.MAX_BLOCK_ID_LENGTH);
        var block = ResourceLocation.tryParse(rawBlock);
        if (block == null || !rawBlock.equals(block.toString()) || !WorkflowBlueprint.validBlockId(block)
                || relay != WorkflowBlueprint.RELAY_BLOCK.equals(block)) {
            throw new DecoderException("Invalid blueprint preview block");
        }
        int mask = buf.readUnsignedByte();
        var ports = Port.values();
        int itemMask = (1 << Port.ITEM_INPUT.ordinal()) | (1 << Port.ITEM_OUTPUT.ordinal());
        int expectedItemMask = device < WorkflowBlueprint.MAX_NODES && !relay ? itemMask : 0;
        if (mask >>> ports.length != 0 || (mask & itemMask) != expectedItemMask || (mask == 0) != relay) {
            throw new DecoderException("Invalid blueprint preview faces");
        }
        var faces = new EnumMap<Port, Direction>(Port.class);
        for (var port : ports) {
            if ((mask & 1 << port.ordinal()) != 0) faces.put(port, readEnum(buf, Direction.values()));
        }
        return new Placement(pos, block, faces);
    }

    private static <T extends CustomPacketPayload> Type<T> id(String path) {
        return new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, path));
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
        var registrar = event.registrar("18").optional();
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
