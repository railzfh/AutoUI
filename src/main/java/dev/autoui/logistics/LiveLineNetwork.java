package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

import java.util.ArrayList;
import java.util.List;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineNetwork {
    private LiveLineNetwork() {}

    public enum Action {
        SYNC, BIND_SOURCE, BIND_TARGET, BIND_MACHINE, CLEAR_MACHINE, START, STOP, RECOVER, DISARM_RELAY,
        LOWER_THRESHOLD, RAISE_THRESHOLD, ROUTE_DIRECT, ROUTE_FURNACE, ROUTE_DISCONNECT, TOGGLE_SOURCE_MEMBER,
        CONTROL_NONE, CONTROL_TARGET, CONTROL_SOURCE, CONTROL_AT_LEAST, CONTROL_AT_MOST
    }
    public enum Status {
        UNAUTHORIZED, UNBOUND, PAUSED, WAITING, MOVED, EMPTY, BLOCKED, UNAVAILABLE, HELD, REJECTED, DISCONNECTED, SEARCHING
    }
    public enum Route { DIRECT, FURNACE, DISCONNECTED }
    public enum RouteEdit { NONE, APPLIED, UNCHANGED, PENDING, NOT_READY }
    public enum ControlSource { NONE, TARGET, SOURCE }
    public enum ControlCompare { AT_LEAST, AT_MOST }
    public enum ControlEdit { NONE, APPLIED, DISCONNECTED, UNCHANGED, NOT_READY }
    public enum MachineState { UNKNOWN, IDLE, LIT }
    public enum MachineKind { FURNACE, ENRICHMENT_CHAMBER, UNKNOWN }
    public enum Availability {
        UNKNOWN, UNBOUND, AVAILABLE, UNLOADED, MISSING, INACCESSIBLE;

        public boolean fault() { return this == UNLOADED || this == MISSING || this == INACCESSIBLE; }
    }
    public record Endpoint(BlockPos pos, Direction side) {}
    public record Devices(Availability source, Availability machine, Availability target) {
        static final Devices UNKNOWN = new Devices(Availability.UNKNOWN, Availability.UNKNOWN, Availability.UNKNOWN);
    }
    public record Result(Status status, int moved) {}
    public record RelayReading(int occupied, int threshold, boolean powered, ControlSource source, ControlCompare compare) {
        public boolean hasReading() { return occupied >= 0; }
    }
    public record SourceGroupReading(int members, BlockPos lastFault, Availability fault) {}
    public record SourceMember(Endpoint endpoint, Availability availability, boolean primary) {}
    public enum MemberEdit { NONE, REMOVED, NOT_MEMBER, PENDING, UNAUTHORIZED }

    public record MemberRequest(Endpoint removal) implements CustomPacketPayload {
        public static final Type<MemberRequest> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "source_members_request"));
        private static final StreamCodec<RegistryFriendlyByteBuf, MemberRequest> CODEC = StreamCodec.of(
                (buf, request) -> Snapshot.encode(buf, request.removal()), buf -> new MemberRequest(Snapshot.decode(buf)));

        @Override
        public Type<MemberRequest> type() { return ID; }
    }

    public record MemberDetails(List<SourceMember> members, boolean pending, MemberEdit edit) implements CustomPacketPayload {
        public static final Type<MemberDetails> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "source_members"));
        private static final StreamCodec<RegistryFriendlyByteBuf, MemberDetails> CODEC = StreamCodec.of(
                (buf, details) -> {
                    buf.writeVarInt(details.members().size()).writeBoolean(details.pending()).writeEnum(details.edit());
                    for (var member : details.members()) {
                        buf.writeBlockPos(member.endpoint().pos()).writeEnum(member.endpoint().side())
                                .writeEnum(member.availability()).writeBoolean(member.primary());
                    }
                }, buf -> {
                    int size = buf.readVarInt();
                    if (size < 0 || size > LiveLineData.Line.MAX_SOURCES) throw new IllegalArgumentException("Invalid source member count");
                    boolean pending = buf.readBoolean();
                    var edit = buf.readEnum(MemberEdit.class);
                    var members = new ArrayList<SourceMember>(size);
                    for (int i = 0; i < size; i++) {
                        members.add(new SourceMember(new Endpoint(buf.readBlockPos(), buf.readEnum(Direction.class)),
                                buf.readEnum(Availability.class), buf.readBoolean()));
                    }
                    return new MemberDetails(members, pending, edit);
                });

        public MemberDetails { members = List.copyOf(members); }

        @Override
        public Type<MemberDetails> type() { return ID; }
    }

    public record Request(Action action) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "line_request_v9"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC =
                StreamCodec.of((buf, req) -> buf.writeEnum(req.action()), buf -> new Request(buf.readEnum(Action.class)));

        @Override
        public Type<Request> type() { return ID; }
    }

    public record Snapshot(Endpoint source, Endpoint target, BlockPos machine, MachineState machineState,
                           boolean running, Result feed, Result output, int pending, RelayReading relay, Devices devices,
                           Route route, RouteEdit routeEdit, SourceGroupReading group, MachineKind machineKind,
                           ControlEdit controlEdit)
            implements CustomPacketPayload {
        public static final Type<Snapshot> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "line_snapshot_v9"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Snapshot> CODEC = StreamCodec.of(
                (buf, snap) -> {
                    encode(buf, snap.source());
                    encode(buf, snap.target());
                    buf.writeBoolean(snap.machine() != null);
                    if (snap.machine() != null) buf.writeBlockPos(snap.machine());
                    buf.writeEnum(snap.machineState()).writeBoolean(snap.running());
                    encodeResult(buf, snap.feed());
                    encodeResult(buf, snap.output());
                    buf.writeVarInt(snap.pending());
                    buf.writeBoolean(snap.relay() != null);
                    if (snap.relay() != null) {
                        buf.writeVarInt(snap.relay().occupied()).writeVarInt(snap.relay().threshold())
                                .writeBoolean(snap.relay().powered())
                                .writeEnum(snap.relay().source()).writeEnum(snap.relay().compare());
                    }
                    buf.writeEnum(snap.devices().source()).writeEnum(snap.devices().machine()).writeEnum(snap.devices().target());
                    buf.writeEnum(snap.route()).writeEnum(snap.routeEdit());
                    buf.writeVarInt(snap.group().members()).writeBoolean(snap.group().lastFault() != null);
                    if (snap.group().lastFault() != null) {
                        buf.writeBlockPos(snap.group().lastFault()).writeEnum(snap.group().fault());
                    }
                    buf.writeEnum(snap.machineKind()).writeEnum(snap.controlEdit());
                },
                buf -> new Snapshot(decode(buf), decode(buf), buf.readBoolean() ? buf.readBlockPos() : null,
                        buf.readEnum(MachineState.class), buf.readBoolean(), decodeResult(buf), decodeResult(buf), buf.readVarInt(),
                        buf.readBoolean() ? new RelayReading(buf.readVarInt(), buf.readVarInt(), buf.readBoolean(),
                                buf.readEnum(ControlSource.class), buf.readEnum(ControlCompare.class)) : null,
                        new Devices(buf.readEnum(Availability.class), buf.readEnum(Availability.class),
                                buf.readEnum(Availability.class)), buf.readEnum(Route.class), buf.readEnum(RouteEdit.class),
                        decodeGroup(buf), buf.readEnum(MachineKind.class), buf.readEnum(ControlEdit.class)));

        static Snapshot empty(Status status) {
            var result = new Result(status, 0);
            return new Snapshot(null, null, null, MachineState.UNKNOWN, false, result, result, 0, null, Devices.UNKNOWN,
                    Route.DISCONNECTED, RouteEdit.NONE, new SourceGroupReading(0, null, Availability.UNKNOWN),
                    MachineKind.UNKNOWN, ControlEdit.NONE);
        }

        public Status status() { return output.status(); }
        public int moved() { return output.moved(); }
        public boolean lit() { return machineState == MachineState.LIT; }

        @Override
        public Type<Snapshot> type() { return ID; }

        private static void encode(RegistryFriendlyByteBuf buf, Endpoint endpoint) {
            buf.writeBoolean(endpoint != null);
            if (endpoint != null) buf.writeBlockPos(endpoint.pos()).writeEnum(endpoint.side());
        }

        private static Endpoint decode(RegistryFriendlyByteBuf buf) {
            return buf.readBoolean() ? new Endpoint(buf.readBlockPos(), buf.readEnum(Direction.class)) : null;
        }

        private static void encodeResult(RegistryFriendlyByteBuf buf, Result result) {
            buf.writeEnum(result.status()).writeVarInt(result.moved());
        }

        private static Result decodeResult(RegistryFriendlyByteBuf buf) {
            return new Result(buf.readEnum(Status.class), buf.readVarInt());
        }

        private static SourceGroupReading decodeGroup(RegistryFriendlyByteBuf buf) {
            int members = buf.readVarInt();
            return buf.readBoolean() ? new SourceGroupReading(members, buf.readBlockPos(), buf.readEnum(Availability.class))
                    : new SourceGroupReading(members, null, Availability.UNKNOWN);
        }
    }

    private static Snapshot lastSnapshot;
    private static RouteEdit lastRouteEdit = RouteEdit.NONE;
    private static ControlEdit lastControlEdit = ControlEdit.NONE;
    private static MemberDetails lastMemberDetails;

    public static Snapshot snapshot() { return lastSnapshot; }
    public static MemberDetails memberDetails() { return lastMemberDetails; }
    public static void clearSnapshot() {
        lastSnapshot = null;
        lastRouteEdit = RouteEdit.NONE;
        lastControlEdit = ControlEdit.NONE;
        lastMemberDetails = null;
    }

    public static RouteEdit takeRouteEdit() {
        var edit = lastRouteEdit;
        lastRouteEdit = RouteEdit.NONE;
        return edit;
    }

    public static ControlEdit takeControlEdit() {
        var edit = lastControlEdit;
        lastControlEdit = ControlEdit.NONE;
        return edit;
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("9").optional();
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handle(player, req.action());
        });
        registrar.playToClient(Snapshot.ID, Snapshot.CODEC, (snap, ctx) -> {
            lastSnapshot = snap;
            if (snap.routeEdit() != RouteEdit.NONE) lastRouteEdit = snap.routeEdit();
            if (snap.controlEdit() != ControlEdit.NONE) lastControlEdit = snap.controlEdit();
        });
        registrar.playToServer(MemberRequest.ID, MemberRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleMembers(player, req.removal());
        });
        registrar.playToClient(MemberDetails.ID, MemberDetails.CODEC, (details, ctx) -> lastMemberDetails = details);
    }
}
