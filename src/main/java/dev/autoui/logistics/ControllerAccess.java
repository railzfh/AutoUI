package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.Objects;
import java.util.UUID;

/** Resolves server-owned host identity, actor grants and the only world scope used by a factory. */
public final class ControllerAccess {
    private static final ActiveGraph DENIED = new ActiveGraph(null, null, null, null, null, null);

    private ControllerAccess() {}

    public record HostRef(ResourceKey<Level> dimension, BlockPos pos, UUID hostId) {
        public HostRef {
            Objects.requireNonNull(dimension);
            pos = Objects.requireNonNull(pos).immutable();
            Objects.requireNonNull(hostId);
        }
    }

    public record HostInfo(HostRef host, Component name, UUID ownerId, String ownerName) {}

    static boolean canAct(ServerPlayer player) { return player != null && player.isAlive() && !player.isSpectator(); }

    public static boolean openLocal(ServerPlayer player, ServerLevel level, BlockPos pos) {
        return open(player, level, pos, false) != null;
    }

    public static HostInfo openRemote(ServerPlayer player, ServerLevel level, BlockPos pos) {
        var host = open(player, level, pos, true);
        return host == null ? null : host.info();
    }

    private static LoadedHost open(ServerPlayer player, ServerLevel level, BlockPos pos, boolean remote) {
        if (!canAct(player) || level == null || remote && !player.hasPermissions(2)
                || !remote && player.serverLevel() != level
                || level.getServer() != player.serverLevel().getServer()) return null;
        var host = resolve(level, pos, null);
        if (host == null) return null;
        var permissions = host.lines.permissions;
        if (!host.role(player, remote, permissions).canRead() || permissions != host.lines.permissions || !host.current())
            return null;
        ControllerSessions.open(player, host.ref, remote, host.lines.active().id);
        return host;
    }

    public static void invalidateHost(ServerLevel level, UUID hostId) {
        ControllerSessions.invalidateHost(level, hostId);
    }

    public static void close(ServerPlayer player) { ControllerSessions.close(player); }

    public static HostInfo hostInfo(ServerLevel level, BlockPos pos) {
        var host = resolve(level, pos, null);
        return host == null ? null : host.info();
    }

    public static HostRef hostAt(ServerLevel level, BlockPos pos) {
        var host = resolve(level, pos, null);
        return host == null ? null : host.ref;
    }

    public static String ownerName(MinecraftServer server, UUID owner) {
        var online = server.getPlayerList().getPlayer(owner);
        if (online != null) return online.getGameProfile().getName();
        var cache = server.getProfileCache();
        return cache == null ? owner.toString() : cache.get(owner).map(GameProfile::getName).orElseGet(owner::toString);
    }

    public static ActiveGraph activeGraph(ServerPlayer player) {
        var session = ControllerSessions.get(player);
        if (session == null) return DENIED;
        var level = player.serverLevel().getServer().getLevel(session.host.dimension());
        var host = resolve(level, session.host.pos(), session.host.hostId());
        var result = actorGraph(player, host, session);
        if (result.scope == null) ControllerSessions.invalidate(player, session);
        return result;
    }

    public static ActiveGraph writableGraph(ServerPlayer player) {
        var graph = activeGraph(player);
        return graph.role().canWrite() ? graph : DENIED;
    }

    public static ActiveGraph boundReadGraph(ServerPlayer player, HostRef binding) {
        if (!canAct(player) || binding == null || !player.serverLevel().dimension().equals(binding.dimension())) return DENIED;
        return actorGraph(player, resolve(player.serverLevel(), binding.pos(), binding.hostId()), null);
    }

    public static ActiveGraph boundGraph(ServerPlayer player, HostRef binding) {
        var graph = boundReadGraph(player, binding);
        return graph.role().canWrite() ? graph : DENIED;
    }

    private static ActiveGraph actorGraph(ServerPlayer player, LoadedHost host, ControllerSessions.Session session) {
        if (host == null) return DENIED;
        boolean remote = session != null && session.remote;
        var permissions = host.lines.permissions;
        var role = host.role(player, remote, permissions);
        if (!role.canRead() || permissions != host.lines.permissions || !host.current()
                || session != null && ControllerSessions.get(player) != session) return DENIED;
        var line = session == null ? host.lines.active() : host.lines.byId(session.selected);
        if (line == null) {
            line = host.lines.active();
            session.select(line.id);
        }
        var scope = new ProbeScope(host.level, host.ref, host, player, role, session, line.profile, null);
        return new ActiveGraph(host.data, host.lines, scope, line, session == null ? null : session.id, scope.selectionId);
    }

    public static boolean selectLine(ServerPlayer player, String id) {
        var graph = activeGraph(player);
        if (graph.scope == null || id == null || graph.owner.byId(id) == null) return false;
        graph.scope.session.select(id);
        return true;
    }

    public record ActiveGraph(LiveLineData data, LiveLineData.PlayerLines owner, ProbeScope scope, LiveLineData.Line line,
                              UUID sessionId, UUID selectionId) {
        public ControllerRole role() { return scope == null ? ControllerRole.DENIED : scope.role; }
        public HostRef hostRef() { return scope == null ? null : scope.ref; }
        public UUID hostId() { return scope == null ? null : scope.hostId(); }
        public UUID ownerId() { return scope == null ? null : scope.owner(); }

        String targetError(String expectedLine) {
            if (scope == null) return "denied";
            return !line.id.equals(expectedLine) ? "stale" : null;
        }
    }

    public enum AclResult { APPLIED, DENIED, STALE, INVALID, LIMIT }

    public static ControllerAcl acl(ServerPlayer player) {
        var graph = activeGraph(player);
        return graph.role().canManage() ? graph.owner.permissions : null;
    }

    public static boolean teamAvailable(ServerPlayer player) {
        var graph = activeGraph(player);
        return graph.role().canManage() && FtbTeamsAccess.available(graph.scope.level.getServer());
    }

    public static AclResult grant(ServerPlayer player, UUID expectedHost, UUID subject, ControllerRole role) {
        var graph = activeGraph(player);
        var refused = manageError(graph, expectedHost);
        if (refused != null) return refused;
        if (subject == null || subject.equals(graph.ownerId()) || role == null || !role.assignable()) return AclResult.INVALID;
        return apply(graph, graph.owner.permissions.withExplicit(subject, role));
    }

    public static AclResult remove(ServerPlayer player, UUID expectedHost, UUID subject) {
        var graph = activeGraph(player);
        var refused = manageError(graph, expectedHost);
        if (refused != null) return refused;
        if (subject == null || subject.equals(graph.ownerId())) return AclResult.INVALID;
        return apply(graph, graph.owner.permissions.withoutExplicit(subject));
    }

    public static AclResult setTeamRole(ServerPlayer player, UUID expectedHost, ControllerRole role) {
        var graph = activeGraph(player);
        var refused = manageError(graph, expectedHost);
        if (refused != null) return refused;
        if (role == null || role == ControllerRole.OWNER) return AclResult.INVALID;
        return apply(graph, graph.owner.permissions.withTeamRole(role));
    }

    private static AclResult manageError(ActiveGraph graph, UUID expectedHost) {
        if (!graph.role().canManage()) return AclResult.DENIED;
        return graph.hostId().equals(expectedHost) ? null : AclResult.STALE;
    }

    private static AclResult apply(ActiveGraph graph, ControllerAcl next) {
        if (next == null) return AclResult.LIMIT;
        if (next != graph.owner.permissions) {
            graph.owner.permissions = next;
            graph.data.setDirty();
        }
        return AclResult.APPLIED;
    }

    static BlockPos position(ServerPlayer player) {
        var host = activeGraph(player).hostRef();
        return host == null ? null : host.pos();
    }

    static String denial(ServerPlayer player, BlockPos anchor) {
        return !canAct(player) ? "unauthorized" : graph(player, anchor) == null ? "controller_required" : null;
    }

    static boolean available(ServerLevel level, ServerPlayer player, BlockPos anchor) {
        var scope = graph(player, anchor);
        return scope != null && scope.level == level;
    }

    static ProbeScope graph(ServerPlayer player, BlockPos anchor) {
        var scope = writableGraph(player).scope;
        return scope != null && scope.ref.pos().equals(anchor) ? scope : null;
    }

    static ProbeScope graph(ServerPlayer player, ServerLevel level, LiveLineData data, BlockPos anchor) {
        var graph = writableGraph(player);
        var scope = graph.scope;
        return scope != null && scope.level == level && graph.data == data && scope.ref.pos().equals(anchor) ? scope : null;
    }

    static boolean inRange(BlockPos anchor, BlockPos pos, int radius) {
        return anchor != null && pos != null
                && Math.abs((long) anchor.getX() - pos.getX()) <= radius
                && Math.abs((long) anchor.getY() - pos.getY()) <= radius
                && Math.abs((long) anchor.getZ() - pos.getZ()) <= radius;
    }

    public static ProbeScope world(ServerLevel level, UUID hostId, BlockPos anchor) {
        var ref = level == null || hostId == null || anchor == null ? null : new HostRef(level.dimension(), anchor, hostId);
        var host = ref == null ? null : resolve(level, anchor, hostId);
        var profile = host == null ? ExecutionProfile.DEFAULT : host.lines.profile();
        return new ProbeScope(level, ref, host, null, host == null ? ControllerRole.DENIED : ControllerRole.OWNER,
                null, profile, null);
    }

    static ProbeScope replacing(ServerLevel level, UUID hostId, BlockPos anchor, LiveLineData.Line oldLine) {
        return replacing(world(level, hostId, anchor), oldLine);
    }

    static ProbeScope replacing(ProbeScope scope, LiveLineData.Line oldLine) {
        return new ProbeScope(scope, oldLine);
    }

    /** Reconcile after registration or a committed upgrade; do not publish packets from here. */
    static void refreshProfile(ServerLevel level, FactoryController.Entity entity) {
        if (entity != null && entity.getLevel() == level && FactoryController.loaded(level, entity.getBlockPos()) == entity) {
            resolve(level, entity.getBlockPos(), entity.controllerId());
        }
    }

    private static LoadedHost resolve(ServerLevel level, BlockPos pos, UUID expected) {
        var entity = FactoryController.loaded(level, pos);
        if (entity == null || entity.ownerId() == null || expected != null && !entity.controllerId().equals(expected)) return null;
        var data = LiveLineData.existing(level);
        var lines = data == null ? null : data.findController(entity.controllerId());
        if (lines == null || !lines.matches(entity.controllerId(), entity.ownerId(), pos)) return null;
        if (data.balanceManaged) lines.refreshProfile(FactoryBalance.current(), entity.upgrades());
        return new LoadedHost(level, new HostRef(level.dimension(), pos, entity.controllerId()), entity.ownerId(), data, lines);
    }

    private record LoadedHost(ServerLevel level, HostRef ref, UUID ownerId, LiveLineData data, LiveLineData.PlayerLines lines) {
        boolean current() {
            var entity = FactoryController.loaded(level, ref.pos());
            return entity != null && ref.hostId().equals(entity.controllerId()) && ownerId.equals(entity.ownerId())
                    && level.getServer().getLevel(ref.dimension()) == level
                    && LiveLineData.existing(level) == data && data.findController(ref.hostId()) == lines;
        }

        ControllerRole role(ServerPlayer player, boolean remote, ControllerAcl permissions) {
            if (!canAct(player) || (remote ? !player.hasPermissions(2) : player.serverLevel() != level)
                    || !player.mayInteract(level, ref.pos())) return ControllerRole.DENIED;
            return permissions.role(ownerId, player.getUUID(), remote,
                    () -> FtbTeamsAccess.sameParty(level.getServer(), ownerId, player.getUUID()));
        }

        HostInfo info() {
            return new HostInfo(ref, FactoryController.BLOCK.get().getName(), ownerId, ownerName(level.getServer(), ownerId));
        }
    }

    public static final class ProbeScope {
        private final ServerLevel level;
        private final HostRef ref;
        private final LoadedHost host;
        private final ServerPlayer player;
        private final ControllerRole role;
        private final ControllerSessions.Session session;
        private final UUID selectionId;
        private final ExecutionProfile profile;
        private final ControllerAcl permissions;
        final LiveLineData.Line replacedLine;

        private ProbeScope(ServerLevel level, HostRef ref, LoadedHost host, ServerPlayer player, ControllerRole role,
                           ControllerSessions.Session session, ExecutionProfile profile, LiveLineData.Line replacedLine) {
            this.level = level;
            this.ref = ref;
            this.host = host;
            this.player = player;
            this.role = role;
            this.session = session;
            this.selectionId = session == null ? null : session.selectionId;
            this.profile = profile;
            this.permissions = host == null || player == null ? null : host.lines.permissions;
            this.replacedLine = replacedLine;
        }

        private ProbeScope(ProbeScope scope, LiveLineData.Line replacedLine) {
            level = scope.level;
            ref = scope.ref;
            host = scope.host;
            player = scope.player;
            role = scope.role;
            session = scope.session;
            selectionId = scope.selectionId;
            profile = scope.profile;
            permissions = scope.permissions;
            this.replacedLine = replacedLine;
        }

        public ServerLevel level() { return level; }
        public ServerPlayer player() { return player; }
        public boolean anchored() { return ref != null; }
        public UUID hostId() { return ref == null ? null : ref.hostId(); }
        public UUID owner() { return host == null ? null : host.ownerId; }
        public ControllerRole role() { return role; }
        public int controllerRadius() { return (host == null ? profile : host.lines.profile()).controllerRadius(); }
        public boolean contains(BlockPos pos) { return contains(pos, 0); }
        boolean contains(BlockPos pos, int inset) {
            return ref != null && inRange(ref.pos(), pos, controllerRadius() - inset);
        }

        void settleProfile() { if (host != null) host.lines.settleProfile(); }
        boolean profilePending() { return host != null && host.lines.profilePending(); }
        public boolean canWrite() { return role.canWrite() && anchorAvailable(); }
        int linkRadius() { return 2 * controllerRadius(); }

        public boolean sameAuthority(ProbeScope other) {
            return other != null && level == other.level && player == other.player && role == other.role
                    && Objects.equals(ref, other.ref) && session == other.session && Objects.equals(selectionId, other.selectionId)
                    && permissions == other.permissions && profile == other.profile
                    && profileCurrent() && host != null && other.host != null && host.lines == other.host.lines;
        }

        boolean profileCurrent() { return host != null && profile == host.lines.profile(); }

        public Availability check(BlockPos pos) {
            if (level == null || pos == null) return Availability.UNBOUND;
            if (!contains(pos)) return ref == null ? Availability.INACCESSIBLE : Availability.OUT_OF_RANGE;
            if (!level.isInWorldBounds(pos)) return Availability.MISSING;
            if (!anchorAvailable()) return Availability.INACCESSIBLE;
            if (FactoryController.loadedChunk(level, pos) == null) return Availability.UNLOADED;
            if (!mayInteract(pos) || player != null && !actorCurrent()) return Availability.INACCESSIBLE;
            return player != null && FactoryController.loadedChunk(level, pos) == null ? Availability.UNLOADED : Availability.AVAILABLE;
        }

        public boolean anchorAvailable() {
            if (host == null || !host.current()) return false;
            if (player == null) return mayInteract(ref.pos());
            return actorCurrent() && role == host.role(player, session != null && session.remote, permissions)
                    && actorCurrent() && host.current();
        }

        private boolean actorCurrent() {
            return permissions == host.lines.permissions
                    && (session == null || ControllerSessions.get(player) == session && selectionId.equals(session.selectionId));
        }

        private boolean mayInteract(BlockPos pos) {
            if (player != null) return player.mayInteract(level, pos);
            if (!level.getWorldBorder().isWithinBounds(pos)) return false;
            if (!Level.OVERWORLD.equals(level.dimension()) || !(level.getServer() instanceof DedicatedServer server)
                    || server.getSpawnProtectionRadius() <= 0 || server.getPlayerList().getOps().isEmpty()) return true;
            var spawn = level.getSharedSpawnPos();
            long distance = Math.max(Math.abs((long) spawn.getX() - pos.getX()), Math.abs((long) spawn.getZ() - pos.getZ()));
            return distance > server.getSpawnProtectionRadius()
                    || server.getPlayerList().isOp(new GameProfile(host.ownerId, "AutoUI"));
        }
    }
}
