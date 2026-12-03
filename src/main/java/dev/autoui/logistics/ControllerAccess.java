package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import net.minecraft.core.BlockPos;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.UUID;

/** Separates live-player access from the stricter authority of a loaded world anchor. */
public final class ControllerAccess {
    private static final int RANGE_SQUARED = 64 * 64;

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

    private static boolean inRange(BlockPos anchor, BlockPos pos) {
        return pos != null && anchor.distSqr(pos) <= RANGE_SQUARED;
    }

    /** Applies the extra geometry check after the command has passed player admission. */
    public static String bindingIssue(ServerPlayer player, BlockPos pos) {
        var anchor = position(player);
        if (anchor == null || free(player)) return null;
        if (!available(player.serverLevel(), player, anchor)) return "controller_required";
        if (!inRange(anchor, pos)) return "controller_range";
        var partner = UniversalDeviceAdapter.connectedChestPartner(player.serverLevel(), pos);
        return partner != null && !inRange(anchor, partner) ? "controller_range" : null;
    }

    static boolean canStart(ServerPlayer player, LiveLineData.Line line) {
        return !line.autoResume || available(player.serverLevel(), player, position(player));
    }

    public static boolean canStartMedia(ServerPlayer player, String expectedLine) {
        var line = LiveLineData.get(player.serverLevel()).find(player.getUUID(), expectedLine);
        return line != null && canStart(player, line);
    }

    /** Device policy for an admitted foreground operation; legacy free-mode probes have no anchor. */
    public static ProbeScope player(ServerLevel level, ServerPlayer player) {
        var anchor = player == null || free(player) || player.serverLevel() != level ? null : position(player);
        return new ProbeScope(level, player, null, anchor, anchor != null);
    }

    static ProbeScope anchored(ServerLevel level, ServerPlayer player, BlockPos anchor) {
        return new ProbeScope(level, player, null, anchor, true);
    }

    static ProbeScope graph(ServerPlayer player, BlockPos anchor) {
        var level = player.serverLevel();
        if (anchor != null) return available(level, player, anchor) ? anchored(level, player, anchor) : null;
        return canAct(player) && free(player) ? new ProbeScope(level, player, null, null, false, true) : null;
    }

    public static ProbeScope world(ServerLevel level, UUID owner, BlockPos anchor) {
        return new ProbeScope(level, null, new GameProfile(owner, "AutoUI"), anchor, true);
    }

    public static final class ProbeScope {
        private final ServerLevel level;
        private final ServerPlayer player;
        private final GameProfile offline;
        private final BlockPos anchor;
        private final boolean anchored;
        private final boolean directGraph;

        private ProbeScope(ServerLevel level, ServerPlayer player, GameProfile offline, BlockPos anchor, boolean anchored) {
            this(level, player, offline, anchor, anchored, false);
        }

        private ProbeScope(ServerLevel level, ServerPlayer player, GameProfile offline, BlockPos anchor,
                           boolean anchored, boolean directGraph) {
            this.level = level;
            this.player = player;
            this.offline = offline;
            this.anchor = anchor;
            this.anchored = anchored;
            this.directGraph = directGraph;
        }

        public ServerLevel level() { return level; }
        public ServerPlayer player() { return player; }
        public boolean anchored() { return anchored; }

        public Availability check(BlockPos pos) {
            if (level == null || pos == null || player == null && offline == null) return Availability.UNBOUND;
            if (!level.isInWorldBounds(pos)) return Availability.MISSING;
            if (!level.hasChunkAt(pos)) return Availability.UNLOADED;
            if (player != null && player.serverLevel() != level) return Availability.INACCESSIBLE;
            if (anchored && (!anchorAvailable() || !inRange(anchor, pos))) return Availability.INACCESSIBLE;
            if (directGraph && (!canAct(player) || !free(player) || !LiveLineService.inRange(player.blockPosition(), pos))) {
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
