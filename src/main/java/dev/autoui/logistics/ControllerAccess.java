package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.Objects;
import java.util.UUID;

/** Separates live-player access from the stricter authority of a loaded world anchor. */
public final class ControllerAccess {
    private ControllerAccess() {}

    static boolean canAct(ServerPlayer player) { return player.isAlive() && !player.isSpectator(); }

    private static boolean free(ServerPlayer player) {
        return player.hasPermissions(2) || player.serverLevel().getServer().isSingleplayerOwner(player.getGameProfile());
    }

    static String denial(ServerPlayer player, BlockPos anchor) {
        if (!canAct(player)) return "unauthorized";
        return free(player) || available(player.serverLevel(), player, anchor) ? null : "controller_required";
    }

    static BlockPos position(ServerPlayer player) {
        var lines = LiveLineData.get(player.serverLevel()).findLines(player.getUUID());
        return lines == null ? null : lines.controllerPos;
    }

    static boolean available(ServerLevel level, ServerPlayer player, BlockPos anchor) {
        return canAct(player) && owns(level, player.getUUID(), anchor) && player.mayInteract(level, anchor);
    }

    private static boolean owns(ServerLevel level, UUID owner, BlockPos anchor) {
        var controller = FactoryController.loaded(level, anchor);
        return controller != null && controller.ownedBy(owner);
    }

    static boolean inRange(BlockPos anchor, BlockPos pos, int radius) {
        return pos != null && anchor.distSqr(pos) <= (double) radius * radius;
    }

    static ProbeScope graph(ServerPlayer player, BlockPos anchor) {
        var level = player.serverLevel();
        return graph(player, level, LiveLineData.get(level), anchor);
    }

    static ProbeScope graph(ServerPlayer player, ServerLevel level, LiveLineData data, BlockPos anchor) {
        var profile = data.profile;
        if (anchor != null) return available(level, player, anchor) ? new ProbeScope(level, player, null, anchor, profile) : null;
        return canAct(player) && free(player) ? new ProbeScope(level, player, null, null, profile) : null;
    }

    static ActiveGraph activeGraph(ServerPlayer player) {
        var level = player.serverLevel();
        var data = LiveLineData.get(level);
        var owner = data.findLines(player.getUUID());
        return new ActiveGraph(data, owner, graph(player, level, data, owner == null ? null : owner.controllerPos));
    }

    record ActiveGraph(LiveLineData data, LiveLineData.PlayerLines owner, ProbeScope scope) {
        LiveLineData.Line line() { return owner.active(); }

        String targetError(String expectedLine) {
            // Do not reveal existence or selection to a requester without graph scope.
            if (scope == null) return "denied";
            return owner == null || !line().id.equals(expectedLine) ? "stale" : null;
        }
    }

    public static ProbeScope world(ServerLevel level, UUID owner, BlockPos anchor) {
        return new ProbeScope(level, null, new GameProfile(owner, "AutoUI"), anchor, LiveLineData.get(level).profile);
    }

    static ProbeScope replacing(ServerLevel level, UUID owner, BlockPos anchor, LiveLineData.Line oldLine) {
        return new ProbeScope(level, null, new GameProfile(owner, "AutoUI"), anchor, LiveLineData.get(level).profile, oldLine);
    }

    public static final class ProbeScope {
        private final ServerLevel level;
        private final ServerPlayer player;
        private final GameProfile offline;
        private final BlockPos anchor;
        private final ExecutionProfile profile;
        final LiveLineData.Line replacedLine;

        private ProbeScope(ServerLevel level, ServerPlayer player, GameProfile offline, BlockPos anchor,
                           ExecutionProfile profile) {
            this(level, player, offline, anchor, profile, null);
        }

        private ProbeScope(ServerLevel level, ServerPlayer player, GameProfile offline, BlockPos anchor,
                           ExecutionProfile profile, LiveLineData.Line replacedLine) {
            this.level = level;
            this.player = player;
            this.offline = offline;
            this.anchor = anchor;
            this.profile = profile;
            this.replacedLine = replacedLine;
        }

        public ServerLevel level() { return level; }
        public ServerPlayer player() { return player; }
        public boolean anchored() { return anchor != null || offline != null; }
        UUID owner() { return player != null ? player.getUUID() : offline.getId(); }
        int linkRadius() { return anchored() ? 2 * profile.controllerRadius() : profile.directRadius(); }

        boolean sameAuthority(ProbeScope other) {
            return other != null && level == other.level && player == other.player && Objects.equals(anchor, other.anchor);
        }

        public Availability check(BlockPos pos) {
            if (level == null || pos == null || player == null && offline == null) return Availability.UNBOUND;
            if (!level.isInWorldBounds(pos)) return Availability.MISSING;
            if (!level.hasChunkAt(pos)) return Availability.UNLOADED;
            if (player != null && player.serverLevel() != level) return Availability.INACCESSIBLE;
            if (anchored() && (!anchorAvailable() || !inRange(anchor, pos, profile.controllerRadius()))) {
                return Availability.INACCESSIBLE;
            }
            if (!anchored() && (!canAct(player) || !free(player) || !inRange(player.blockPosition(), pos, profile.directRadius()))) {
                return Availability.INACCESSIBLE;
            }
            return mayInteract(pos) ? Availability.AVAILABLE : Availability.INACCESSIBLE;
        }

        boolean anchorAvailable() {
            if (player != null) return available(level, player, anchor);
            return owns(level, offline.getId(), anchor) && mayInteract(anchor);
        }

        private boolean mayInteract(BlockPos pos) {
            if (player != null) return player.mayInteract(level, pos);
            if (!level.getWorldBorder().isWithinBounds(pos)) return false;
            // Dedicated-server spawn protection without creating a fake player or carrying a key.
            if (level.dimension() != Level.OVERWORLD || !(level.getServer() instanceof DedicatedServer server)
                    || server.getSpawnProtectionRadius() <= 0 || server.getPlayerList().getOps().isEmpty()
                    || server.getPlayerList().isOp(offline)) return true;
            var spawn = level.getSharedSpawnPos();
            return Math.max(Math.abs(spawn.getX() - pos.getX()), Math.abs(spawn.getZ() - pos.getZ()))
                    > server.getSpawnProtectionRadius();
        }
    }
}
