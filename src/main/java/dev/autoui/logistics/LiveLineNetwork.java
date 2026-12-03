package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.adapter.DeviceTelemetry;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.media.MediaSnapshot;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineNetwork {
    private static final String PROTOCOL = "17";
    static final int MAX_LINE_ID_LENGTH = 24;
    private static final Pattern LINE_ID = Pattern.compile("line-[1-9][0-9]{0,18}");

    private LiveLineNetwork() {}

    static ResourceLocation channel(String name) {
        return ResourceLocation.fromNamespaceAndPath(AutoUi.ID, name + "_v" + PROTOCOL);
    }

    static boolean validLineId(String line) {
        return line != null && LINE_ID.matcher(line).matches();
    }

    public enum Action {
        SYNC, BIND_SOURCE, BIND_TARGET, BIND_MACHINE, CLEAR_MACHINE, START, STOP, RECOVER, DISARM_RELAY,
        LOWER_THRESHOLD, RAISE_THRESHOLD, ROUTE_DIRECT, ROUTE_FURNACE, ROUTE_DISCONNECT, TOGGLE_SOURCE_MEMBER,
        CONTROL_NONE, CONTROL_TARGET, CONTROL_SOURCE, CONTROL_AT_LEAST, CONTROL_AT_MOST,
        PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE,
        CYCLE_MACHINE_INPUT_SIDE, CYCLE_MACHINE_OUTPUT_SIDE,
        FILTER_TOGGLE_MODE, FILTER_ADD_HELD_ITEM, FILTER_ADD_HELD_MOD, FILTER_CLEAR,
        TOGGLE_TARGET_MEMBER, CYCLE_TARGET_DISTRIBUTION, TOGGLE_MACHINE_MEMBER, TOGGLE_AUTO_RESUME
    }
    public enum Status {
        UNAUTHORIZED, UNBOUND, PAUSED, WAITING, MOVED, EMPTY, BLOCKED, UNAVAILABLE, HELD, REJECTED, DISCONNECTED, SEARCHING,
        CONTROLLER_REQUIRED
    }
    public enum MediaAction { BIND_SOURCE, BIND_TARGET, CLEAR, START, STOP, SET_HELD_FILTER, CLEAR_FILTER }

    public record MediaRequest(MediaKind kind, MediaAction action, String expectedLine) implements CustomPacketPayload {
        public static final Type<MediaRequest> ID = new Type<>(channel("line_media"));
        static final StreamCodec<RegistryFriendlyByteBuf, MediaRequest> CODEC = StreamCodec.of(
                (buf, request) -> {
                    if (!request.valid()) throw new IllegalArgumentException("Invalid media request");
                    buf.writeEnum(request.kind()).writeEnum(request.action()).writeUtf(request.expectedLine(), MAX_LINE_ID_LENGTH);
                }, buf -> {
                    var request = new MediaRequest(MediaSnapshot.readEnum(buf, MediaKind.values()),
                            MediaSnapshot.readEnum(buf, MediaAction.values()), buf.readUtf(MAX_LINE_ID_LENGTH));
                    if (!request.valid()) throw new DecoderException("Invalid media request");
                    return request;
                });

        public boolean valid() {
            return kind != null && action != null && validLineId(expectedLine)
                    && (kind == MediaKind.FLUID || action != MediaAction.SET_HELD_FILTER && action != MediaAction.CLEAR_FILTER);
        }

        @Override
        public Type<MediaRequest> type() { return ID; }
    }

    public record MediaReply(MediaKind kind, MediaLinkService.Edit edit) implements CustomPacketPayload {
        private static final Type<MediaReply> ID = new Type<>(channel("line_media_reply"));
        static final StreamCodec<RegistryFriendlyByteBuf, MediaReply> CODEC = StreamCodec.of(
                (buf, reply) -> buf.writeEnum(reply.kind()).writeEnum(reply.edit()),
                buf -> new MediaReply(MediaSnapshot.readEnum(buf, MediaKind.values()),
                        MediaSnapshot.readEnum(buf, MediaLinkService.Edit.values())));

        public String feedbackKey() {
            var key = edit.name().toLowerCase(Locale.ROOT);
            return edit == MediaLinkService.Edit.CONTROLLER_RANGE || edit == MediaLinkService.Edit.CONTROLLER_REQUIRED ? key : "media." + key;
        }

        @Override
        public Type<MediaReply> type() { return ID; }
    }
    public enum Route { DIRECT, FURNACE, DISCONNECTED }
    public enum TargetDistribution { PRIORITY, ROUND_ROBIN }
    public enum RouteEdit { NONE, APPLIED, UNCHANGED, PENDING, NOT_READY }
    public enum ControlSource { NONE, TARGET, SOURCE }
    public enum ControlCompare { AT_LEAST, AT_MOST }
    public enum ControlEdit { NONE, APPLIED, DISCONNECTED, UNCHANGED, NOT_READY }
    public enum MachineState { UNKNOWN, IDLE, LIT }
    public enum MachineKind { FURNACE, ENRICHMENT_CHAMBER, UNKNOWN, GENERIC }
    public enum Availability {
        UNKNOWN, UNBOUND, AVAILABLE, UNLOADED, MISSING, INACCESSIBLE;

        public boolean fault() { return this == UNLOADED || this == MISSING || this == INACCESSIBLE; }
    }
    public record Endpoint(BlockPos pos, Direction side) {}
    public record Devices(Availability source, Availability machine, Availability target) {
        static final Devices UNKNOWN = new Devices(Availability.UNKNOWN, Availability.UNKNOWN, Availability.UNKNOWN);
    }
    public record Telemetry(DeviceTelemetry source, DeviceTelemetry machine, DeviceTelemetry target) {
        static final Telemetry UNKNOWN = new Telemetry(DeviceTelemetry.UNKNOWN, DeviceTelemetry.UNKNOWN, DeviceTelemetry.UNKNOWN);
    }
    public record LineSelection(String id, String name, int index, int count, boolean canDelete, boolean explicitGraph) {
        public static final int MAX_NAME_LENGTH = 32;
        private static final Pattern EDGE_SPACE = Pattern.compile("\\A\\s+|\\s+\\z", Pattern.UNICODE_CHARACTER_CLASS);
        public enum NameValidity { VALID, EMPTY, INVALID }

        public boolean canCreate() { return count < LiveLineData.MAX_LINES; }

        public static NameValidity validateDraft(String value) {
            if (value.length() > MAX_NAME_LENGTH || !value.codePoints().allMatch(LineSelection::nameCharacter)) {
                return NameValidity.INVALID;
            }
            return EDGE_SPACE.matcher(value).replaceAll("").isEmpty() ? NameValidity.EMPTY : NameValidity.VALID;
        }

        public static String cleanName(String value) {
            var text = new StringBuilder();
            value.codePoints().filter(LineSelection::nameCharacter).forEach(text::appendCodePoint);
            var name = EDGE_SPACE.matcher(text).replaceAll("");
            if (name.length() <= MAX_NAME_LENGTH) return name;
            int end = Character.isHighSurrogate(name.charAt(MAX_NAME_LENGTH - 1)) ? MAX_NAME_LENGTH - 1 : MAX_NAME_LENGTH;
            return EDGE_SPACE.matcher(name.substring(0, end)).replaceAll("");
        }

        private static boolean nameCharacter(int cp) {
            return !Character.isISOControl(cp) && cp != '\u00a7' && switch (Character.getType(cp)) {
                case Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
                default -> true;
            };
        }
    }
    public record LineOverview(String id, String name, boolean running, boolean hasFault, double outputPerMin,
                               LineTimingSnapshot timing) {}

    static final StreamCodec<FriendlyByteBuf, LineTimingSnapshot> TIMING_CODEC = StreamCodec.of(
            (buf, timing) -> {
                buf.writeVarLong(timing.samples());
                if (!timing.sampled()) return;
                buf.writeVarLong(timing.lastMicros());
                buf.writeDouble(timing.avgMicros());
                buf.writeVarLong(timing.p95Micros()).writeVarLong(timing.maxMicros());
                buf.writeDouble(timing.tickBudgetPercent());
            }, buf -> {
                long samples = buf.readVarLong();
                if (samples == 0) return LineTimingSnapshot.EMPTY;
                if (samples < 0) throw new DecoderException("Negative timing sample count");
                long last = buf.readVarLong();
                double avg = buf.readDouble();
                long p95 = buf.readVarLong(), max = buf.readVarLong();
                double percent = buf.readDouble();
                if (last < 0 || p95 < 0 || last > max || p95 > max || !Double.isFinite(avg) || avg < 0
                        || !Double.isFinite(percent) || percent < 0) {
                    throw new DecoderException("Invalid line timing");
                }
                return new LineTimingSnapshot(samples, last, avg, p95, max, percent);
            });

    public record MachineBinding(ResourceLocation blockId, Direction inputSide, Direction outputSide) {}
    public record Result(Status status, int moved) {}
    public record RelayReading(int occupied, int totalSlots, int threshold, boolean powered, ControlSource source,
                               ControlCompare compare, BlockPos relayPos) {
        public int maxThreshold() { return Math.max(LiveLineData.Line.LEGACY_RELAY_LIMIT, totalSlots); }
        public boolean hasReading() { return occupied >= 0; }
    }
    public enum GroupKind {
        SOURCE, MACHINE, TARGET;

        int maxMembers() {
            return switch (this) {
                case SOURCE -> LiveLineData.Line.MAX_SOURCES;
                case MACHINE -> LiveLineData.Line.MAX_MACHINES;
                case TARGET -> LiveLineData.Line.MAX_TARGETS;
            };
        }
    }
    public record GroupReading(int members, BlockPos lastFault, Availability fault) {
        private static final GroupReading EMPTY = new GroupReading(0, null, Availability.UNKNOWN);
    }
    public record GroupMember(Endpoint endpoint, Availability availability, boolean primary) {}
    public enum MemberEdit { NONE, REMOVED, NOT_MEMBER, PENDING, UNAUTHORIZED, STALE_LINE }

    public record MemberRequest(Endpoint removal, String lineId, GroupKind kind) implements CustomPacketPayload {
        public static final Type<MemberRequest> ID = new Type<>(channel("group_members_request"));
        static final StreamCodec<RegistryFriendlyByteBuf, MemberRequest> CODEC = StreamCodec.of(
                (buf, request) -> {
                    Snapshot.encodeEndpoint(buf, request.removal());
                    writeLineId(buf, request.lineId());
                    buf.writeEnum(request.kind());
                }, buf -> new MemberRequest(Snapshot.decodeEndpoint(buf), readLineId(buf), buf.readEnum(GroupKind.class)));

        @Override
        public Type<MemberRequest> type() { return ID; }
    }

    public record MemberDetails(List<GroupMember> members, boolean pending, MemberEdit edit, String lineId, GroupKind kind)
            implements CustomPacketPayload {
        public static final Type<MemberDetails> ID = new Type<>(channel("group_members"));
        static final StreamCodec<RegistryFriendlyByteBuf, MemberDetails> CODEC = StreamCodec.of(
                (buf, details) -> {
                    buf.writeEnum(details.kind()).writeVarInt(details.members().size())
                            .writeBoolean(details.pending()).writeEnum(details.edit());
                    writeLineId(buf, details.lineId());
                    for (var member : details.members()) {
                        buf.writeBlockPos(member.endpoint().pos()).writeEnum(member.endpoint().side())
                                .writeEnum(member.availability()).writeBoolean(member.primary());
                    }
                }, buf -> {
                    var kind = buf.readEnum(GroupKind.class);
                    int size = buf.readVarInt();
                    if (size < 0 || size > kind.maxMembers()) throw new IllegalArgumentException("Invalid group member count");
                    boolean pending = buf.readBoolean();
                    var edit = buf.readEnum(MemberEdit.class);
                    var lineId = readLineId(buf);
                    var members = new ArrayList<GroupMember>(size);
                    for (int i = 0; i < size; i++) {
                        members.add(new GroupMember(new Endpoint(buf.readBlockPos(), buf.readEnum(Direction.class)),
                                buf.readEnum(Availability.class), buf.readBoolean()));
                    }
                    return new MemberDetails(members, pending, edit, lineId, kind);
                });

        public MemberDetails { members = List.copyOf(members); }

        @Override
        public Type<MemberDetails> type() { return ID; }
    }

    public record Request(Action action, String lineId) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(channel("line_request"));
        static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC =
                StreamCodec.of((buf, req) -> {
                    buf.writeEnum(req.action());
                    writeLineId(buf, req.lineId());
                }, buf -> new Request(buf.readEnum(Action.class), readLineId(buf)));

        @Override
        public Type<Request> type() { return ID; }
    }

    public record RenameLineRequest(String lineId, String name) implements CustomPacketPayload {
        // Allow whitespace and control characters to be cleaned before enforcing the saved length.
        private static final int MAX_REQUEST_NAME_LENGTH = 128;
        public static final Type<RenameLineRequest> ID = new Type<>(channel("rename_line"));
        static final StreamCodec<RegistryFriendlyByteBuf, RenameLineRequest> CODEC = StreamCodec.of(
                (buf, req) -> {
                    writeLineId(buf, req.lineId());
                    buf.writeUtf(req.name(), MAX_REQUEST_NAME_LENGTH);
                }, buf -> new RenameLineRequest(readLineId(buf), buf.readUtf(MAX_REQUEST_NAME_LENGTH)));

        @Override
        public Type<RenameLineRequest> type() { return ID; }
    }

    public record SelectLineRequest(String lineId) implements CustomPacketPayload {
        public static final Type<SelectLineRequest> ID = new Type<>(channel("select_line"));
        static final StreamCodec<RegistryFriendlyByteBuf, SelectLineRequest> CODEC =
                StreamCodec.of((buf, req) -> writeLineId(buf, req.lineId()), buf -> new SelectLineRequest(readLineId(buf)));

        @Override
        public Type<SelectLineRequest> type() { return ID; }
    }

    public record OpenConsolePayload() implements CustomPacketPayload {
        public static final Type<OpenConsolePayload> ID = new Type<>(channel("open_console"));
        static final StreamCodec<RegistryFriendlyByteBuf, OpenConsolePayload> CODEC = StreamCodec.unit(new OpenConsolePayload());

        @Override
        public Type<OpenConsolePayload> type() { return ID; }
    }

    public record Snapshot(Endpoint source, Endpoint target, BlockPos machine, MachineState machineState,
                           boolean running, Result feed, Result output, int pending, RelayReading relay, Devices devices,
                           Route route, RouteEdit routeEdit, GroupReading group, GroupReading targetGroup, GroupReading machineGroup,
                           TargetDistribution distribution, MachineKind machineKind,
                           ControlEdit controlEdit, LineSelection selection, MachineBinding binding, Telemetry telemetry,
                           ItemFilter filter, RateSnapshot rates, ResourceLocation sourceBlockId, ResourceLocation targetBlockId,
                           List<LineOverview> overview, MediaSnapshot media,
                           BlockPos controllerPos, boolean controllerAvailable, boolean autoResume, LineTimingSnapshot timing)
            implements CustomPacketPayload {
        public static final Type<Snapshot> ID = new Type<>(channel("line_snapshot"));
        static final StreamCodec<RegistryFriendlyByteBuf, Snapshot> CODEC = StreamCodec.of(
                (buf, snap) -> {
                    encodeEndpoint(buf, snap.source());
                    encodeEndpoint(buf, snap.target());
                    buf.writeBoolean(snap.machine() != null);
                    if (snap.machine() != null) buf.writeBlockPos(snap.machine());
                    buf.writeEnum(snap.machineState()).writeBoolean(snap.running());
                    encodeResult(buf, snap.feed());
                    encodeResult(buf, snap.output());
                    buf.writeVarInt(snap.pending());
                    buf.writeBoolean(snap.relay() != null);
                    if (snap.relay() != null) {
                        buf.writeVarInt(snap.relay().occupied()).writeVarInt(snap.relay().totalSlots()).writeVarInt(snap.relay().threshold())
                                .writeBoolean(snap.relay().powered())
                                .writeEnum(snap.relay().source()).writeEnum(snap.relay().compare())
                                .writeBlockPos(snap.relay().relayPos());
                    }
                    buf.writeEnum(snap.devices().source()).writeEnum(snap.devices().machine()).writeEnum(snap.devices().target());
                    buf.writeEnum(snap.route()).writeEnum(snap.routeEdit());
                    encodeGroup(buf, snap.group());
                    encodeGroup(buf, snap.targetGroup());
                    encodeGroup(buf, snap.machineGroup());
                    buf.writeEnum(snap.distribution());
                    buf.writeEnum(snap.machineKind()).writeEnum(snap.controlEdit());
                    writeLineId(buf, snap.lineId());
                    if (snap.selection() != null) {
                        buf.writeUtf(snap.selection().name(), LineSelection.MAX_NAME_LENGTH)
                                .writeVarInt(snap.selection().index()).writeVarInt(snap.selection().count())
                                .writeBoolean(snap.selection().canDelete()).writeBoolean(snap.selection().explicitGraph());
                    }
                    buf.writeNullable(snap.binding().blockId(), FriendlyByteBuf::writeResourceLocation);
                    buf.writeEnum(snap.binding().inputSide()).writeEnum(snap.binding().outputSide());
                    encodeTelemetry(buf, snap.telemetry().source());
                    encodeTelemetry(buf, snap.telemetry().machine());
                    encodeTelemetry(buf, snap.telemetry().target());
                    ItemFilter.streamCodec().encode(buf, snap.filter());
                    buf.writeDouble(snap.rates().feedPerMin());
                    buf.writeDouble(snap.rates().outputPerMin());
                    buf.writeVarInt(snap.rates().idleTicks());
                    buf.writeNullable(snap.sourceBlockId(), FriendlyByteBuf::writeResourceLocation);
                    buf.writeNullable(snap.targetBlockId(), FriendlyByteBuf::writeResourceLocation);
                    buf.writeVarInt(snap.overview().size());
                    for (var line : snap.overview()) {
                        buf.writeUtf(line.id(), MAX_LINE_ID_LENGTH).writeUtf(line.name(), LineSelection.MAX_NAME_LENGTH)
                                .writeBoolean(line.running()).writeBoolean(line.hasFault()).writeDouble(line.outputPerMin());
                        TIMING_CODEC.encode(buf, line.timing());
                    }
                    snap.media().write(buf);
                    buf.writeNullable(snap.controllerPos(), (buffer, pos) -> buffer.writeBlockPos(pos));
                    buf.writeBoolean(snap.controllerAvailable()).writeBoolean(snap.autoResume());
                    TIMING_CODEC.encode(buf, snap.timing());
                },
                buf -> new Snapshot(decodeEndpoint(buf), decodeEndpoint(buf), buf.readBoolean() ? buf.readBlockPos() : null,
                        buf.readEnum(MachineState.class), buf.readBoolean(), decodeResult(buf), decodeResult(buf), buf.readVarInt(),
                        buf.readBoolean() ? new RelayReading(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readBoolean(),
                                buf.readEnum(ControlSource.class), buf.readEnum(ControlCompare.class), buf.readBlockPos()) : null,
                        new Devices(buf.readEnum(Availability.class), buf.readEnum(Availability.class),
                                buf.readEnum(Availability.class)), buf.readEnum(Route.class), buf.readEnum(RouteEdit.class),
                        decodeGroup(buf, GroupKind.SOURCE), decodeGroup(buf, GroupKind.TARGET), decodeGroup(buf, GroupKind.MACHINE),
                        buf.readEnum(TargetDistribution.class),
                        buf.readEnum(MachineKind.class), buf.readEnum(ControlEdit.class), decodeSelection(buf),
                        new MachineBinding(buf.readNullable(FriendlyByteBuf::readResourceLocation),
                                buf.readEnum(Direction.class), buf.readEnum(Direction.class)),
                        new Telemetry(decodeTelemetry(buf), decodeTelemetry(buf), decodeTelemetry(buf)),
                        ItemFilter.streamCodec().decode(buf), new RateSnapshot(buf.readDouble(), buf.readDouble(), buf.readVarInt()),
                        buf.readNullable(FriendlyByteBuf::readResourceLocation), buf.readNullable(FriendlyByteBuf::readResourceLocation),
                        decodeOverview(buf), MediaSnapshot.read(buf),
                        buf.readNullable(buffer -> buffer.readBlockPos()), buf.readBoolean(), buf.readBoolean(), TIMING_CODEC.decode(buf)));

        public Snapshot { overview = List.copyOf(overview); }

        static Snapshot empty(Status status) {
            return empty(status, null);
        }

        static Snapshot empty(Status status, BlockPos controllerPos) {
            var result = new Result(status, 0);
            return new Snapshot(null, null, null, MachineState.UNKNOWN, false, result, result, 0, null, Devices.UNKNOWN,
                    Route.DISCONNECTED, RouteEdit.NONE, GroupReading.EMPTY, GroupReading.EMPTY, GroupReading.EMPTY, TargetDistribution.PRIORITY,
                    MachineKind.UNKNOWN, ControlEdit.NONE, null, new MachineBinding(null, Direction.UP, Direction.DOWN),
                    Telemetry.UNKNOWN, ItemFilter.ALLOW_ALL, RateSnapshot.EMPTY, null, null, List.of(), MediaSnapshot.EMPTY,
                    controllerPos, false, false, LineTimingSnapshot.EMPTY);
        }

        public Status status() { return output.status(); }
        public int moved() { return output.moved(); }
        public boolean lit() { return machineState == MachineState.LIT; }
        public String lineId() { return selection == null ? null : selection.id(); }
        public GroupReading group(GroupKind kind) {
            return switch (kind) {
                case SOURCE -> group;
                case MACHINE -> machineGroup;
                case TARGET -> targetGroup;
            };
        }

        @Override
        public Type<Snapshot> type() { return ID; }

        private static void encodeEndpoint(RegistryFriendlyByteBuf buf, Endpoint endpoint) {
            buf.writeBoolean(endpoint != null);
            if (endpoint != null) buf.writeBlockPos(endpoint.pos()).writeEnum(endpoint.side());
        }

        private static Endpoint decodeEndpoint(RegistryFriendlyByteBuf buf) {
            return buf.readBoolean() ? new Endpoint(buf.readBlockPos(), buf.readEnum(Direction.class)) : null;
        }

        private static void encodeResult(RegistryFriendlyByteBuf buf, Result result) {
            buf.writeEnum(result.status()).writeVarInt(result.moved());
        }

        private static Result decodeResult(RegistryFriendlyByteBuf buf) {
            return new Result(buf.readEnum(Status.class), buf.readVarInt());
        }

        private static void encodeGroup(RegistryFriendlyByteBuf buf, GroupReading group) {
            buf.writeVarInt(group.members()).writeBoolean(group.lastFault() != null);
            if (group.lastFault() != null) buf.writeBlockPos(group.lastFault()).writeEnum(group.fault());
        }

        private static GroupReading decodeGroup(RegistryFriendlyByteBuf buf, GroupKind kind) {
            int members = buf.readVarInt();
            if (members < 0 || members > kind.maxMembers()) throw new IllegalArgumentException("Invalid group member count");
            return buf.readBoolean() ? new GroupReading(members, buf.readBlockPos(), buf.readEnum(Availability.class))
                    : new GroupReading(members, null, Availability.UNKNOWN);
        }

        private static LineSelection decodeSelection(RegistryFriendlyByteBuf buf) {
            var id = readLineId(buf);
            if (id == null) return null;
            var name = buf.readUtf(LineSelection.MAX_NAME_LENGTH);
            int index = buf.readVarInt(), count = buf.readVarInt();
            if (index < 0 || index >= count || count > LiveLineData.MAX_LINES) {
                throw new IllegalArgumentException("Invalid active line index or count");
            }
            return new LineSelection(id, name, index, count, buf.readBoolean(), buf.readBoolean());
        }

        private static List<LineOverview> decodeOverview(RegistryFriendlyByteBuf buf) {
            int size = buf.readVarInt();
            if (size < 0 || size > LiveLineData.MAX_LINES) throw new IllegalArgumentException("Invalid line overview count");
            var lines = new ArrayList<LineOverview>(size);
            for (int i = 0; i < size; i++) {
                lines.add(new LineOverview(buf.readUtf(MAX_LINE_ID_LENGTH), buf.readUtf(LineSelection.MAX_NAME_LENGTH),
                        buf.readBoolean(), buf.readBoolean(), buf.readDouble(), TIMING_CODEC.decode(buf)));
            }
            return lines;
        }

        private static void encodeTelemetry(RegistryFriendlyByteBuf buf, DeviceTelemetry telemetry) {
            buf.writeVarInt(telemetry.occupiedSlots()).writeVarInt(telemetry.totalSlots())
                    .writeVarLong(telemetry.energyStored()).writeVarLong(telemetry.energyCapacity())
                    .writeVarLong(telemetry.fluidAmount()).writeVarLong(telemetry.fluidCapacity());
        }

        private static DeviceTelemetry decodeTelemetry(RegistryFriendlyByteBuf buf) {
            return new DeviceTelemetry(buf.readVarInt(), buf.readVarInt(), buf.readVarLong(), buf.readVarLong(),
                    buf.readVarLong(), buf.readVarLong());
        }
    }

    static void writeLineId(FriendlyByteBuf buf, String id) {
        buf.writeBoolean(id != null);
        if (id != null) buf.writeUtf(id, MAX_LINE_ID_LENGTH);
    }

    static String readLineId(FriendlyByteBuf buf) {
        return buf.readBoolean() ? buf.readUtf(MAX_LINE_ID_LENGTH) : null;
    }

    private static Snapshot lastSnapshot;
    private static RouteEdit lastRouteEdit = RouteEdit.NONE;
    private static ControlEdit lastControlEdit = ControlEdit.NONE;
    private static MediaReply lastMediaReply;
    private static boolean openConsoleRequested;
    private static final EnumMap<GroupKind, MemberDetails> LAST_MEMBER_DETAILS = new EnumMap<>(GroupKind.class);

    public static Snapshot snapshot() { return lastSnapshot; }
    public static MemberDetails memberDetails(GroupKind kind) { return LAST_MEMBER_DETAILS.get(kind); }
    public static void clearSnapshot() {
        lastSnapshot = null;
        lastRouteEdit = RouteEdit.NONE;
        lastControlEdit = ControlEdit.NONE;
        lastMediaReply = null;
        openConsoleRequested = false;
        LAST_MEMBER_DETAILS.clear();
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

    public static MediaReply takeMediaReply() {
        var reply = lastMediaReply;
        lastMediaReply = null;
        return reply;
    }

    public static boolean takeOpenConsoleRequest() {
        boolean requested = openConsoleRequested;
        openConsoleRequested = false;
        return requested;
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(PROTOCOL).optional();
        DagNetwork.register(registrar);
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handle(player, req.action(), req.lineId());
        });
        registrar.playToClient(Snapshot.ID, Snapshot.CODEC, (snap, ctx) -> {
            if (lastSnapshot != null && !java.util.Objects.equals(lastSnapshot.lineId(), snap.lineId())) clearSnapshot();
            lastSnapshot = snap;
            if (snap.routeEdit() != RouteEdit.NONE) lastRouteEdit = snap.routeEdit();
            if (snap.controlEdit() != ControlEdit.NONE) lastControlEdit = snap.controlEdit();
        });
        registrar.playToClient(OpenConsolePayload.ID, OpenConsolePayload.CODEC, (payload, ctx) -> openConsoleRequested = true);
        registrar.playToServer(MemberRequest.ID, MemberRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleMembers(player, req.removal(), req.lineId(), req.kind());
        });
        registrar.playToClient(MemberDetails.ID, MemberDetails.CODEC, (details, ctx) -> LAST_MEMBER_DETAILS.put(details.kind(), details));
        registrar.playToServer(RenameLineRequest.ID, RenameLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleRename(player, req.lineId(), req.name());
        });
        registrar.playToServer(SelectLineRequest.ID, SelectLineRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handleSelect(player, req.lineId());
        });
        registrar.playToServer(MediaRequest.ID, MediaRequest.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player && LiveLineService.acceptRequest(player, false)) {
                var reply = new MediaReply(req.kind(), MediaLinkService.apply(player, req));
                var owned = LiveLineData.get(player.serverLevel()).editLines(player.getUUID());
                LiveLineService.sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
                LiveLineService.feedback(player, reply.feedbackKey());
                if (NetworkRegistry.hasChannel(player.connection, MediaReply.ID.id())) PacketDistributor.sendToPlayer(player, reply);
            }
        });
        registrar.playToClient(MediaReply.ID, MediaReply.CODEC, (reply, ctx) -> lastMediaReply = reply);
    }
}
