package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.HostRef;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/** Server-thread-only UI state. No entry or selection belongs to the factory's saved program. */
@EventBusSubscriber(modid = AutoUi.ID)
final class ControllerSessions {
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private ControllerSessions() {}

    static Session get(ServerPlayer player) { return SESSIONS.get(player); }

    static void open(ServerPlayer player, HostRef host, boolean remote, String selected) {
        SESSIONS.put(player, new Session(host, remote, selected));
    }

    static void invalidate(ServerPlayer player, Session expected) { SESSIONS.remove(player, expected); }
    static void close(ServerPlayer player) { SESSIONS.remove(player); }

    static void invalidateHost(ServerLevel level, UUID hostId) {
        SESSIONS.entrySet().removeIf(entry -> entry.getKey().serverLevel().getServer() == level.getServer()
                && entry.getValue().host.dimension().equals(level.dimension()) && entry.getValue().host.hostId().equals(hostId));
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) { SESSIONS.remove(event.getEntity()); }

    @SubscribeEvent
    public static void clonePlayer(PlayerEvent.Clone event) { SESSIONS.remove(event.getOriginal()); }

    @SubscribeEvent
    public static void changeDimension(PlayerEvent.PlayerChangedDimensionEvent event) { SESSIONS.remove(event.getEntity()); }

    @SubscribeEvent
    public static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            SESSIONS.entrySet().removeIf(entry -> entry.getKey().serverLevel().getServer() == level.getServer()
                    && entry.getValue().host.dimension().equals(level.dimension()));
        }
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        SESSIONS.keySet().removeIf(player -> player.serverLevel().getServer() == event.getServer());
    }

    static final class Session {
        final UUID id = UUID.randomUUID();
        final HostRef host;
        final boolean remote;
        String selected;
        UUID selectionId = UUID.randomUUID();

        Session(HostRef host, boolean remote, String selected) {
            this.host = host;
            this.remote = remote;
            this.selected = selected;
        }

        void select(String line) {
            if (!selected.equals(line)) {
                selected = line;
                selectionId = UUID.randomUUID();
            }
        }
    }
}
