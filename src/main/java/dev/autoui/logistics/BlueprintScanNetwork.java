package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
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
import java.util.regex.Pattern;

/** v16 blueprint packets carry logical requirements in and server-selected positions out. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanNetwork {
    private static final int MAX_SLOTS = WorkflowBlueprint.MAX_NODES;
    private static final int MAX_LINE_ID = 24, MAX_SLOT_ID = 32, MAX_BLOCK_ID = 256;
    private static final int MAX_HINT_ID = 192; // Keeps a full request below the serverbound packet budget.
    private static final Pattern LINE_ID = Pattern.compile("line-[1-9][0-9]{0,18}");
    private static final Pattern SLOT_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern BLOCK_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static Reply latest;

    private BlueprintScanNetwork() {}

    public enum Status {
        READY, INCOMPLETE, APPLIED, UNAUTHORIZED, CONTROLLER_REQUIRED, STALE_LINE, INVALID_REQUIREMENTS, NO_SLOTS,
        GROUP_LIMIT, MACHINE_GROUP, PENDING_ITEMS, STALE_PREVIEW, DEVICE_CHANGED, THROTTLED
    }

    public record Placement(BlockPos pos, String blockId, Direction side, Direction outputSide) {}
    public record Slot(String id, Role role, Placement placement, MissingReason missing) {}

    public record ScanRequest(UUID requestId, String expectedLine, List<SlotRequirement> slots) implements CustomPacketPayload {
        public static final Type<ScanRequest> ID = id("blueprint_scan_v16");
        static final StreamCodec<FriendlyByteBuf, ScanRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint scan");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID).writeVarInt(request.slots().size());
            for (var slot : request.slots()) {
                buf.writeUtf(slot.slotId(), MAX_SLOT_ID).writeEnum(slot.role());
                buf.writeNullable(slot.preferredBlockId(), (out, hint) -> out.writeUtf(hint, MAX_HINT_ID));
            }
        }, buf -> {
            var id = buf.readUUID();
            var line = buf.readUtf(MAX_LINE_ID);
            int count = readSlotCount(buf);
            var slots = new ArrayList<SlotRequirement>(count);
            for (int i = 0; i < count; i++) {
                var slot = buf.readUtf(MAX_SLOT_ID);
                var role = readEnum(buf, Role.values());
                var preferred = buf.readNullable(in -> in.readUtf(MAX_HINT_ID));
                if (!SLOT_ID.matcher(slot).matches() || preferred != null && !validBlockId(preferred)) {
                    throw new DecoderException("Invalid blueprint slot");
                }
                slots.add(new SlotRequirement(slot, role, 1, preferred));
            }
            var request = new ScanRequest(id, line, slots);
            if (!request.valid()) throw new DecoderException("Invalid blueprint scan");
            return request;
        });

        public ScanRequest { slots = List.copyOf(slots); }

        public static ScanRequest forBlueprint(UUID requestId, String line, WorkflowBlueprint blueprint) {
            var slots = BlueprintWorldMatcher.requirementsFrom(blueprint).stream().map(slot -> {
                var hint = slot.preferredBlockId();
                return hint == null || hint.length() <= MAX_HINT_ID ? slot
                        : new SlotRequirement(slot.slotId(), slot.role(), slot.count(), null);
            }).toList();
            return new ScanRequest(requestId, line, slots);
        }

        public boolean valid() {
            if (requestId == null || !validLine(expectedLine) || slots.size() > MAX_SLOTS) return false;
            var ids = new HashSet<String>();
            for (var slot : slots) {
                if (!SLOT_ID.matcher(slot.slotId()).matches() || !ids.add(slot.slotId()) || slot.count() != 1
                        || slot.preferredBlockId() != null && slot.preferredBlockId().length() > MAX_HINT_ID) return false;
            }
            return true;
        }

        @Override public Type<ScanRequest> type() { return ID; }
    }

    public record ConfirmRequest(UUID requestId, String expectedLine, UUID token) implements CustomPacketPayload {
        public static final Type<ConfirmRequest> ID = id("blueprint_confirm_v16");
        static final StreamCodec<FriendlyByteBuf, ConfirmRequest> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid blueprint confirmation");
            buf.writeUUID(request.requestId()).writeUtf(request.expectedLine(), MAX_LINE_ID).writeUUID(request.token());
        }, buf -> {
            var request = new ConfirmRequest(buf.readUUID(), buf.readUtf(MAX_LINE_ID), buf.readUUID());
            if (!request.valid()) throw new DecoderException("Invalid blueprint confirmation");
            return request;
        });

        public boolean valid() { return requestId != null && validLine(expectedLine) && token != null; }

        @Override public Type<ConfirmRequest> type() { return ID; }
    }

    public record Reply(UUID requestId, Status status, UUID token, boolean truncated, List<Slot> slots)
            implements CustomPacketPayload {
        public static final Type<Reply> ID = id("blueprint_preview_v16");
        static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of((buf, reply) -> {
            if (reply.slots().size() > MAX_SLOTS) throw new IllegalArgumentException("Too many blueprint slots");
            buf.writeUUID(reply.requestId()).writeEnum(reply.status()).writeBoolean(reply.truncated());
            if (reply.status() == Status.READY) buf.writeUUID(reply.token());
            buf.writeVarInt(reply.slots().size());
            for (var slot : reply.slots()) {
                buf.writeUtf(slot.id(), MAX_SLOT_ID).writeEnum(slot.role()).writeBoolean(slot.placement() != null);
                if (slot.placement() == null) {
                    buf.writeEnum(slot.missing());
                } else {
                    var placement = slot.placement();
                    buf.writeBlockPos(placement.pos()).writeUtf(placement.blockId(), MAX_BLOCK_ID).writeEnum(placement.side());
                    if (slot.role() == Role.MACHINE) buf.writeEnum(placement.outputSide());
                }
            }
        }, buf -> {
            var request = buf.readUUID();
            var status = readEnum(buf, Status.values());
            boolean truncated = buf.readBoolean();
            var token = status == Status.READY ? buf.readUUID() : null;
            int count = readSlotCount(buf);
            var slots = new ArrayList<Slot>(count);
            for (int i = 0; i < count; i++) {
                var slot = buf.readUtf(MAX_SLOT_ID);
                var role = readEnum(buf, Role.values());
                if (!SLOT_ID.matcher(slot).matches()) throw new DecoderException("Invalid blueprint slot");
                if (!buf.readBoolean()) {
                    if (status == Status.READY) throw new DecoderException("Incomplete ready preview");
                    slots.add(new Slot(slot, role, null, readEnum(buf, MissingReason.values())));
                } else {
                    var pos = buf.readBlockPos();
                    var block = buf.readUtf(MAX_BLOCK_ID);
                    if (!validBlockId(block)) throw new DecoderException("Invalid blueprint block ID");
                    var side = readEnum(buf, Direction.values());
                    var output = role == Role.MACHINE ? readEnum(buf, Direction.values()) : null;
                    slots.add(new Slot(slot, role, new Placement(pos, block, side, output), null));
                }
            }
            if (status == Status.READY && slots.isEmpty()) throw new DecoderException("Empty ready preview");
            return new Reply(request, status, token, truncated, slots);
        });

        public Reply { slots = List.copyOf(slots); }

        @Override public Type<Reply> type() { return ID; }
    }

    private static <T extends CustomPacketPayload> Type<T> id(String path) {
        return new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, path));
    }

    static boolean validBlockId(String value) {
        return value.length() <= MAX_BLOCK_ID && BLOCK_ID.matcher(value).matches();
    }

    private static boolean validLine(String line) { return line != null && LINE_ID.matcher(line).matches(); }

    private static int readSlotCount(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 0 || count > MAX_SLOTS) throw new DecoderException("Invalid blueprint slot count");
        return count;
    }

    private static <E extends Enum<E>> E readEnum(FriendlyByteBuf buf, E[] values) {
        int ordinal = buf.readVarInt();
        if (ordinal < 0 || ordinal >= values.length) throw new DecoderException("Invalid blueprint enum");
        return values[ordinal];
    }

    public static Reply takeReply(UUID requestId) {
        if (latest == null || !latest.requestId().equals(requestId)) return null;
        var reply = latest;
        latest = null;
        return reply;
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("16").optional();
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
                    LiveLineService.sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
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
