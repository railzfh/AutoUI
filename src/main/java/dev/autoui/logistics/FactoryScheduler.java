package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.profiling.LineProfiler;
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
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID)
public final class FactoryScheduler {
    private static final int INTERVAL = ExecutionProfile.DEFAULT.intervalTicks(), LINE_TURNS = 8;
    private static final Map<ServerLevel, Map<BlockPos, UUID>> CONTROLLERS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Rotation> ROTATIONS = new WeakHashMap<>();

    private FactoryScheduler() {}

    public static WorkBudgetGovernor workBudget(MinecraftServer server) {
        return ROTATIONS.computeIfAbsent(server, ignored -> new Rotation()).budget;
    }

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
            LiveLineData.forget(level);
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
        var candidates = online(players);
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
                        || owned.all().stream().noneMatch(line -> line.autoResume && (line.desiredRunning || line.running))) return;
                var scope = ControllerAccess.world(level, id, pos);
                if (scope.anchorAvailable()) candidates.add(new Candidate(new Key(level.dimension(), id), data, owned, scope));
            });
        }
        var rotation = ROTATIONS.computeIfAbsent(server, ignored -> new Rotation());
        rotation.tick += INTERVAL;
        rotation.intervalNanos = 0;
        runLines(candidates, rotation);
        rotation.intervalCosts.recordNanos(rotation.intervalNanos);
    }

    static double dispatchMicrosPerTick(MinecraftServer server) {
        var rotation = ROTATIONS.get(server);
        return rotation == null ? 0 : rotation.intervalCosts.snapshot().avgMicros() / INTERVAL;
    }

    static int resetTiming(MinecraftServer server) {
        var rotation = ROTATIONS.get(server);
        if (rotation == null) return 0;
        rotation.intervalCosts.clear();
        return rotation.timings.reset();
    }

    private static ArrayList<Candidate> online(List<ServerPlayer> players) {
        var candidates = new ArrayList<Candidate>(players.size());
        for (var player : players) {
            var level = player.serverLevel();
            var id = player.getUUID();
            var data = LiveLineData.get(level);
            var owned = data.findLines(id);
            if (owned == null) continue;
            var anchor = owned.controllerPos;
            if (ControllerAccess.denial(player, anchor) != null) {
                boolean awaitingChunk = ControllerAccess.canAct(player) && anchor != null && !level.hasChunkAt(anchor);
                LiveLineService.pause(data, owned, awaitingChunk);
                continue;
            }
            var graph = ControllerAccess.graph(player, level, data, anchor);
            if (graph != null) candidates.add(new Candidate(new Key(level.dimension(), id), data, owned, graph));
        }
        return candidates;
    }

    private static void runLines(List<Candidate> candidates, Rotation rotation) {
        var attempted = new HashSet<Line>(LINE_TURNS);
        rotation.next = rotate(candidates, rotation.next, LINE_TURNS, candidate -> {
            var scope = candidate.scope();
            var line = candidate.owned().nextLine(attempted, item -> rotation.tick >= item.nextTurn
                    && (!item.autoResume || scope.anchored()) && (item.running || item.autoResume && item.desiredRunning));
            if (line == null) return false;
            attempted.add(line);
            line.nextTurn = rotation.tick + line.profile.intervalTicks();
            // A missing chunk or device may return; do not erase saved run intent on a refused resume.
            if (line.running || LiveLineService.resume(scope, candidate.data(), line).runnable()) {
                rotation.timings.bind(line, candidate.key().dimension());
                dispatch(scope, candidate.data(), line, rotation);
            }
            return true;
        });
    }

    private static void dispatch(ProbeScope scope, LiveLineData data, Line line, Rotation rotation) {
        var profiler = line.timing == null ? null : line.timing.profiler();
        long start = System.nanoTime();
        try {
            DagDispatch.run(scope, data, line, rotation.tick);
        } finally {
            long elapsed = System.nanoTime() - start;
            rotation.intervalNanos += elapsed;
            if (profiler != null) profiler.recordNanos(elapsed);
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
    private record Candidate(Key key, LiveLineData data, PlayerLines owned, ProbeScope scope) {}

    private static final class Rotation {
        private final WorkBudgetGovernor budget = new WorkBudgetGovernor();
        private final LineTimingRegistry timings = new LineTimingRegistry();
        // Sum actual dispatch cost per base interval, including intervals with no dispatches.
        private final LineProfiler intervalCosts = new LineProfiler();
        private Key next;
        private long tick, intervalNanos;
    }
}
