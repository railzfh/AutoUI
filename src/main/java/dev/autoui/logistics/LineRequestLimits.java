package dev.autoui.logistics;

import net.minecraft.server.level.ServerPlayer;

import java.util.EnumMap;
import java.util.Map;
import java.util.WeakHashMap;

/** Independent per-connection admission windows for the console and graph requests. */
final class LineRequestLimits {
    private static final Map<ServerPlayer, EnumMap<Lane, Integer>> ATTEMPTS = new WeakHashMap<>();

    private LineRequestLimits() {}

    enum Lane {
        CONSOLE_SYNC(10), CONSOLE_SELECT(2), CONSOLE_WRITE(2),
        DAG_READ(10), DAG_JUMP(2), GRAPH_WRITE(2), RUN_STOP(1), BLUEPRINT_UPLOAD(40), ACL(2),
        UPGRADE_READ(10), UPGRADE_WRITE(2);

        private final int interval;

        Lane(int interval) { this.interval = interval; }
    }

    static boolean admit(ServerPlayer player, Lane lane) {
        int tick = player.serverLevel().getServer().getTickCount();
        var attempts = ATTEMPTS.computeIfAbsent(player, ignored -> new EnumMap<>(Lane.class));
        var last = attempts.get(lane);
        if (last != null && tick - last < lane.interval) return false;
        attempts.put(lane, tick);
        return true;
    }

    static void clear(ServerPlayer player) { ATTEMPTS.remove(player); }
}
