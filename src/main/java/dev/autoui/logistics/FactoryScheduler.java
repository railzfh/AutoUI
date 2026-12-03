package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID)
public final class FactoryScheduler {
    private static final int INTERVAL = 20, ITEM_TURNS = 8, MEDIA_TURNS = 8;
    private static final MediaKind[] MEDIA = MediaKind.values();
    private static final Map<ServerLevel, Map<BlockPos, UUID>> CONTROLLERS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Rotation> ROTATIONS = new WeakHashMap<>();

    private FactoryScheduler() {}

    static void track(ServerLevel level, BlockPos pos, UUID owner) {
        CONTROLLERS.computeIfAbsent(level, ignored -> new LinkedHashMap<>()).put(pos.immutable(), owner);
    }

    static void untrack(ServerLevel level, BlockPos pos) {
        var controllers = CONTROLLERS.get(level);
        if (controllers != null) controllers.remove(pos);
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        if (server.getTickCount() % INTERVAL == 0) runInterval(server, server.getPlayerList().getPlayers());
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var rotation = ROTATIONS.get(level.getServer());
            if (rotation != null) rotation.timings.clear(level.dimension());
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        var rotation = ROTATIONS.remove(event.getServer());
        if (rotation != null) rotation.timings.clear(null);
    }

    static void runInterval(MinecraftServer server, List<ServerPlayer> players) {
        var candidates = online(players, false);
        var onlineLevels = new HashMap<UUID, ServerLevel>();
        for (var player : players) onlineLevels.put(player.getUUID(), player.serverLevel());
        for (var level : server.getAllLevels()) {
            var controllers = CONTROLLERS.get(level);
            if (controllers == null || controllers.isEmpty()) continue;
            var data = LiveLineData.get(level);
            // Only visit loaded controller registrations, not the world's historical player data.
            controllers.forEach((pos, id) -> {
                if (onlineLevels.get(id) == level) return;
                var owned = data.findLines(id);
                if (owned == null || !pos.equals(owned.controllerPos)
                        || owned.all().stream().noneMatch(line -> line.autoResume && (line.desiredRunning
                        || line.running || line.media.hasResumeIntent()))) return;
                var scope = ControllerAccess.world(level, id, pos);
                if (scope.anchorAvailable()) candidates.add(new Candidate(new Key(level.dimension(), id), data, owned, null, scope, scope));
            });
        }
        var rotation = ROTATIONS.computeIfAbsent(server, ignored -> new Rotation());
        prepareTimings(candidates, rotation.timings);
        rotation.nextItem = runItems(candidates, rotation.nextItem);
        rotation.nextMedia = runMedia(candidates, rotation.nextMedia);
    }

    static void runAdmittedItems(List<ServerPlayer> players) {
        if (players.isEmpty()) return;
        var rotation = ROTATIONS.computeIfAbsent(players.getFirst().serverLevel().getServer(), ignored -> new Rotation());
        var candidates = online(players, true);
        prepareTimings(candidates, rotation.timings);
        runItems(candidates, null);
    }

    public static void runOnlineMedia(MinecraftServer server, List<ServerPlayer> players) {
        var rotation = ROTATIONS.computeIfAbsent(server, ignored -> new Rotation());
        var candidates = online(players, false);
        prepareTimings(candidates, rotation.timings);
        rotation.nextMedia = runMedia(candidates, rotation.nextMedia);
    }

    // Admit bindings before dispatch so neither timed path allocates or looks up a sampler.
    private static void prepareTimings(List<Candidate> candidates, LineTimingRegistry timings) {
        for (int i = 0; i < candidates.size() && !timings.full(); i++) {
            var candidate = candidates.get(i);
            var lines = candidate.owned().all();
            for (int j = 0; j < lines.size() && !timings.full(); j++) {
                var line = lines.get(j);
                boolean items = candidate.itemScope(line) != null && (line.running || line.autoResume && line.desiredRunning);
                boolean media = candidate.scope(line) != null && (line.media.hasRunning() || line.autoResume && line.media.hasResumeIntent());
                if (line.timing == null && (items || media)) {
                    timings.bind(line, candidate.key().dimension());
                }
            }
        }
    }

    private static ArrayList<Candidate> online(List<ServerPlayer> players, boolean admitted) {
        var candidates = new ArrayList<Candidate>(players.size());
        for (var player : players) {
            var level = player.serverLevel();
            var id = player.getUUID();
            var data = LiveLineData.get(level);
            var owned = data.findLines(id);
            if (owned == null) continue;
            var anchor = owned.controllerPos;
            if (!admitted && ControllerAccess.denial(player, anchor) != null) {
                boolean awaitingChunk = ControllerAccess.canAct(player) && anchor != null && !level.hasChunkAt(anchor);
                ControllerLifecycle.pause(level, data, id, owned, awaitingChunk);
                continue;
            }
            var scope = ControllerAccess.anchored(level, player, anchor);
            var anchored = scope.anchorAvailable() ? scope : null;
            var graph = anchor != null ? anchored : ControllerAccess.graph(player, null);
            candidates.add(new Candidate(new Key(level.dimension(), id), data, owned, ControllerAccess.player(level, player),
                    anchored, graph));
        }
        return candidates;
    }

    private static Key runItems(List<Candidate> candidates, Key start) {
        var attempted = new HashSet<Line>(ITEM_TURNS);
        return rotate(candidates, start, ITEM_TURNS, candidate -> {
            var line = candidate.owned().nextItem(attempted, item -> candidate.itemScope(item) != null
                    && (item.running || item.autoResume && item.desiredRunning));
            if (line == null) return false;
            attempted.add(line);
            if (line.running || (line.dag == null ? LiveLineService.start(line) : DagLineService.start(line))) {
                dispatch(candidate, line, null);
            } else {
                line.stop();
                candidate.data().setDirty();
            }
            return true;
        });
    }

    private static Key runMedia(List<Candidate> candidates, Key start) {
        var attempted = new HashSet<MediaTurn>(MEDIA_TURNS);
        return rotate(candidates, start, MEDIA_TURNS, candidate -> {
            var turn = candidate.nextMedia(attempted);
            if (turn == null) return false;
            attempted.add(turn);
            dispatch(candidate, turn.line(), turn.kind());
            return true;
        });
    }

    private static void dispatch(Candidate candidate, Line line, MediaKind kind) {
        var scope = kind == null ? candidate.itemScope(line) : candidate.scope(line);
        var profiler = line.timing == null ? null : line.timing.profiler();
        long start = profiler == null ? 0 : System.nanoTime();
        try {
            if (kind == null && line.dag != null) DagItemExecution.run(scope, candidate.data(), line);
            else if (kind == null) LiveLineService.runCycle(scope, candidate.data(), line);
            else MediaLinkService.runCycle(scope, candidate.data(), line.media, kind);
        } finally {
            if (profiler != null) profiler.recordNanos(System.nanoTime() - start);
        }
    }

    private static Key rotate(List<Candidate> candidates, Key next, int budget, Predicate<Candidate> turn) {
        if (candidates.isEmpty()) return null;
        int cursor = 0;
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).key().equals(next)) {
                cursor = i;
                break;
            }
        }
        // Each owner in a dimension gets a turn before using spare budget on another of their lines.
        for (int idle = 0; budget > 0 && idle < candidates.size();) {
            var candidate = candidates.get(cursor);
            cursor = (cursor + 1) % candidates.size();
            if (turn.test(candidate)) {
                idle = 0;
                budget--;
                next = candidates.get(cursor).key();
            } else idle++;
        }
        return next;
    }

    private record Key(ResourceKey<Level> dimension, UUID id) {}
    private record MediaTurn(Line line, MediaKind kind) {}

    private record Candidate(Key key, LiveLineData data, PlayerLines owned, ProbeScope live, ProbeScope anchored, ProbeScope graph) {
        ProbeScope scope(Line line) { return line.autoResume ? anchored : live; }
        ProbeScope itemScope(Line line) { return line.dag == null ? scope(line) : line.autoResume ? anchored : graph; }

        MediaTurn nextMedia(Set<MediaTurn> attempted) {
            int size = owned.size() * MEDIA.length;
            int cursor = owned.mediaCursor % size;
            for (int i = 0; i < size; i++) {
                var line = owned.all().get(cursor / MEDIA.length);
                var kind = MEDIA[cursor % MEDIA.length];
                cursor = (cursor + 1) % size;
                if (scope(line) == null || !line.media.ready(kind, line.autoResume)) continue;
                var turn = new MediaTurn(line, kind);
                if (!attempted.contains(turn)) {
                    owned.mediaCursor = cursor;
                    return turn;
                }
            }
            return null;
        }
    }

    private static final class Rotation {
        private final LineTimingRegistry timings = new LineTimingRegistry();
        private Key nextItem, nextMedia;
    }
}
