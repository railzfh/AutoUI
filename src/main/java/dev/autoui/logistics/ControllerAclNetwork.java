package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Owner panel. A change addresses both the physical console session and the displayed permission sheet. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class ControllerAclNetwork {
    private static final UUID NONE = new UUID(0, 0);
    private static View latest;

    private ControllerAclNetwork() {}

    enum Operation { READ, GRANT, TEAM }
    record Request(HostToken token, UUID revision, Operation op, String subject, ControllerRole role)
            implements CustomPacketPayload {
        static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("controller_acl_request"));
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((buf, req) -> {
            HostToken.CODEC.encode(buf, req.token());
            buf.writeUUID(req.revision()).writeEnum(req.op()).writeUtf(req.subject(), 36).writeEnum(req.role());
        }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 150, "ACL request", in ->
                new Request(HostToken.CODEC.decode(in), in.readUUID(), in.readEnum(Operation.class),
                        in.readUtf(36), in.readEnum(ControllerRole.class))));
        Request {
            Objects.requireNonNull(token);
            Objects.requireNonNull(revision);
            Objects.requireNonNull(role);
            if (subject.length() > 36 || role == ControllerRole.OWNER || switch (op) {
                case READ -> !subject.isEmpty() || role != ControllerRole.DENIED || !revision.equals(NONE);
                case TEAM -> !subject.isEmpty();
                case GRANT -> subject.isBlank();
            }) throw new IllegalArgumentException("Invalid controller permission request");
        }
        @Override public Type<Request> type() { return ID; }
    }

    public record Entry(UUID id, String name, ControllerRole role) {
        public Entry {
            if (id == null || name.isBlank() || name.length() > 36 || !role.assignable())
                throw new IllegalArgumentException("Invalid grant");
        }
    }

    public record View(HostToken token, UUID revision, List<Entry> entries, ControllerRole teamRole,
                       boolean teamAvailable, String status) implements CustomPacketPayload {
        static final Type<View> ID = new Type<>(LiveLineNetwork.channel("controller_acl_view"));
        static final StreamCodec<FriendlyByteBuf, View> CODEC = StreamCodec.of((buf, view) -> {
            HostToken.CODEC.encode(buf, view.token());
            buf.writeUUID(view.revision()).writeEnum(view.teamRole()).writeBoolean(view.teamAvailable())
                    .writeUtf(view.status(), 24);
            buf.writeCollection(view.entries(), (out, entry) -> out.writeUUID(entry.id())
                    .writeUtf(entry.name(), 36).writeEnum(entry.role()));
        }, buf -> DagNetwork.decodeBounded(buf, 12 * 1024, "controller ACL", in -> {
            var token = HostToken.CODEC.decode(in);
            var revision = in.readUUID();
            var role = in.readEnum(ControllerRole.class);
            boolean available = in.readBoolean();
            var status = in.readUtf(24);
            int count = in.readVarInt();
            if (count < 0 || count > ControllerAcl.MAX_GRANTS) throw new IllegalArgumentException("Invalid grant count");
            var rows = new java.util.ArrayList<Entry>(count);
            for (int i = 0; i < count; i++) rows.add(new Entry(in.readUUID(), in.readUtf(36), in.readEnum(ControllerRole.class)));
            return new View(token, revision, rows, role, available, status);
        }));
        public View {
            entries = List.copyOf(entries);
            if (entries.size() > ControllerAcl.MAX_GRANTS || teamRole == ControllerRole.OWNER)
                throw new IllegalArgumentException("Invalid controller ACL");
        }
        @Override public Type<View> type() { return ID; }
    }

    public static View view(HostToken token) {
        return latest != null && latest.token().equals(token) && isCurrentOwner(token) ? latest : null;
    }
    public static void request(HostToken token) {
        send(token, NONE, Operation.READ, "", ControllerRole.DENIED);
    }
    public static void change(HostToken token, UUID revision, String subject, ControllerRole role) {
        send(token, revision, Operation.GRANT, subject.strip(), role);
    }
    public static void team(HostToken token, UUID revision, ControllerRole role) {
        send(token, revision, Operation.TEAM, "", role);
    }
    private static void send(HostToken token, UUID revision, Operation op, String subject, ControllerRole role) {
        if (isCurrentOwner(token) && revision != null && role != ControllerRole.OWNER
                && subject.length() <= 36 && (op != Operation.GRANT || !subject.isBlank()))
            PacketDistributor.sendToServer(new Request(token, revision, op, subject, role));
    }
    private static boolean isCurrentOwner(HostToken token) {
        var host = LiveLineNetwork.host();
        return host != null && host.role().canManage() && host.token().equals(token);
    }

    /** A username identifies an online player only. Offline grants use the full UUID. */
    static UUID subject(String input, Function<String, UUID> online) {
        if (input.length() == 36) {
            try {
                var id = UUID.fromString(input);
                return id.toString().equalsIgnoreCase(input) ? id : null;
            } catch (IllegalArgumentException malformed) { return null; }
        }
        return input.matches("[A-Za-z0-9_]{1,16}") ? online.apply(input) : null;
    }

    private static boolean owner(ControllerAccess.ActiveGraph graph, HostToken token) {
        return graph.role().canManage() && token.hostId().equals(graph.hostId())
                && token.sessionId().equals(graph.sessionId())
                && token.dimension().equals(graph.scope().level().dimension().location());
    }
    static View handle(ServerPlayer player, Request req) {
        var graph = ControllerAccess.activeGraph(player);
        if (!owner(graph, req.token())) return empty(req, "denied");
        var acl = graph.owner().permissions;
        var status = "ok";
        if (req.op() != Operation.READ) {
            if (!acl.revision().equals(req.revision())) status = "stale";
            else if (req.op() == Operation.TEAM) {
                status = req.role().assignable() && !ControllerAccess.teamAvailable(player) ? "team_unavailable"
                        : ControllerAccess.setTeamRole(player, req.token().hostId(), req.role()).name().toLowerCase(Locale.ROOT);
            } else {
                var id = subject(req.subject(), name -> {
                    var online = player.serverLevel().getServer().getPlayerList().getPlayerByName(name);
                    return online == null ? null : online.getUUID();
                });
                status = id == null ? "not_found" : (req.role() == ControllerRole.DENIED
                        ? ControllerAccess.remove(player, req.token().hostId(), id)
                        : ControllerAccess.grant(player, req.token().hostId(), id, req.role())).name().toLowerCase(Locale.ROOT);
            }
        }
        boolean teamAvailable = ControllerAccess.teamAvailable(player);
        graph = ControllerAccess.activeGraph(player);
        if (!owner(graph, req.token())) return empty(req, "denied");
        acl = graph.owner().permissions;
        var entries = acl.explicitRoles().entrySet().stream().map(grant -> new Entry(grant.getKey(),
                        ControllerAccess.ownerName(player.serverLevel().getServer(), grant.getKey()), grant.getValue()))
                .sorted(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Entry::id)).toList();
        return new View(req.token(), acl.revision(), entries, acl.teamRole(), teamAvailable, status);
    }
    private static View empty(Request req, String status) {
        return new View(req.token(), NONE, List.of(), ControllerRole.DENIED, false, status);
    }
    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(LiveLineNetwork.PROTOCOL);
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (!(ctx.player() instanceof ServerPlayer player) || !LiveLineNetwork.supports(player, View.ID)) return;
            if (LineRequestLimits.admit(player, LineRequestLimits.Lane.ACL))
                PacketDistributor.sendToPlayer(player, handle(player, req));
        });
        registrar.playToClient(View.ID, View.CODEC, (view, ctx) -> {
            if (isCurrentOwner(view.token())) latest = view;
        });
    }
}
