package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.WorkBudgetGovernor.Context;
import dev.autoui.logistics.WorkBudgetGovernor.Work;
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
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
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
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID)
public final class FactoryScheduler {
    private static final int INTERVAL = ExecutionProfile.DEFAULT.intervalTicks(), LINE_TURNS = 8;
    private static final int OWNER_VISITS = 64, LINE_QUANTUM = 32;
    private static final Map<ServerLevel, Map<BlockPos, UUID>> CONTROLLERS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Rotation> ROTATIONS = new WeakHashMap<>();

    private FactoryScheduler() {}

    public static WorkBudgetGovernor workBudget(MinecraftServer server) {
        return rotation(server).budget;
    }

    static void track(ServerLevel level, BlockPos pos, UUID owner) {
        var previous = CONTROLLERS.computeIfAbsent(level, ignored -> new HashMap<>()).put(pos.immutable(), owner);
        if (owner.equals(previous)) return;
        var rotation = rotation(level.getServer());
        if (previous != null) rotation.changeAnchor(previous, level.dimension(), -1);
        rotation.changeAnchor(owner, level.dimension(), 1);
    }

    static void untrack(ServerLevel level, BlockPos pos) {
        var controllers = CONTROLLERS.get(level);
        if (controllers == null) return;
        var owner = controllers.remove(pos);
        var rotation = ROTATIONS.get(level.getServer());
        if (owner != null && rotation != null) rotation.changeAnchor(owner, level.dimension(), -1);
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        var rotation = rotation(server);
        runBudgetTick(server, rotation, rotation.budget, server.getTickCount(), server.getPlayerList()::getPlayer);
    }

    @SubscribeEvent
    public static void login(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            rotation(player.serverLevel().getServer()).online(player);
        }
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var rotation = ROTATIONS.get(player.serverLevel().getServer());
            if (rotation != null) rotation.offline(player.getUUID());
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            LiveLineData.forget(level);
            var rotation = ROTATIONS.get(level.getServer());
            var controllers = CONTROLLERS.remove(level);
            if (rotation != null) {
                rotation.timings.clear(level.dimension());
                if (controllers != null) controllers.values().forEach(id -> rotation.changeAnchor(id, level.dimension(), -1));
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        var rotation = ROTATIONS.remove(event.getServer());
        if (rotation != null) rotation.timings.clear(null);
        for (var level : event.getServer().getAllLevels()) CONTROLLERS.remove(level);
    }

    /** Deterministic exact-tick seam; production looks up each selected player directly instead of rebuilding a table. */
    static void runTick(MinecraftServer server, List<? extends ServerPlayer> players, long tick) {
        runTick(server, players, tick, workBudget(server));
    }

    static void runTick(MinecraftServer server, List<? extends ServerPlayer> players, long tick, WorkBudgetGovernor governor) {
        var rotation = rotation(server);
        var online = new HashMap<UUID, ServerPlayer>();
        for (var player : players) {
            online.put(player.getUUID(), player);
            rotation.online(player);
        }
        runBudgetTick(server, rotation, governor, tick, online::get);
    }

    private static void runBudgetTick(MinecraftServer server, Rotation rotation, WorkBudgetGovernor governor, long tick,
                                      Function<UUID, ServerPlayer> online) {
        governor.beginTick(tick);
        var attempted = new HashSet<Line>();
        long dispatchNanos = 0;
        boolean findingFirstRunnable = true;
        int width = Math.min(OWNER_VISITS, Math.min(governor.limits().maintenance(), rotation.owners.size()));
        var order = new ArrayList<UUID>(width);
        for (var id : rotation.owners.keySet()) {
            if (order.size() == width) break;
            order.add(id);
        }
        for (int visits = 0, idle = 0; width > 0 && visits < OWNER_VISITS && idle < width; visits++) {
            var id = order.get(visits % width);
            var owner = rotation.owners.get(id);
            if (owner == null) {
                idle++;
                continue;
            }
            try (var selection = governor.work(new Context(id, null, null))) {
                if (!selection.maintenance(1)) break;
                // Pass idle owners as well as the first runnable owner. Otherwise a long idle prefix can
                // repeatedly give the same busy owner the entire commit lane on adjacent ticks.
                if (findingFirstRunnable && visits < width) rotation.owners.putLast(id, owner);
                var player = online.apply(id);
                owner.playerDimension(player == null ? null : player.serverLevel().dimension());
                if (owner.dimensions.isEmpty()) {
                    rotation.owners.remove(id);
                    continue;
                }
                var dimension = owner.nextDimension();
                var level = server.getLevel(dimension);
                var candidate = candidate(level, id, player);
                if (candidate == null) {
                    idle++;
                    continue;
                }
                var scope = candidate.scope();
                var line = candidate.owned().nextLine(attempted, item -> scope.player() != null && item.start != null
                        || (scope.player() != null || item.autoResume)
                        && (!item.autoResume || scope.anchored())
                        && (item.running || item.autoResume && item.desiredRunning)
                        && (item.dag.turn != null || item.dag.resume != null || tick >= item.nextTurn), findingFirstRunnable);
                if (line == null) {
                    idle++;
                    continue;
                }
                findingFirstRunnable = false;
                attempted.add(line);
                idle = 0;
                try (var work = governor.work(new Context(id, dimension.location().toString(), line.id))) {
                    if (line.start != null && scope.player() != null) {
                        line.start.tick(scope, work, tick, LINE_QUANTUM);
                        continue;
                    }
                    if (!line.running) {
                        resume(scope, candidate.data(), line, work, tick);
                        continue;
                    }
                    if (line.dag.turn == null) line.nextTurn = tick + line.profile.intervalTicks();
                    rotation.timings.bind(line, dimension);
                    dispatchNanos += timedDispatch(line,
                            () -> DagDispatch.scheduled(scope, candidate.data(), line, tick, work, LINE_QUANTUM));
                }
            }
        }
        rotation.tickCosts.recordNanos(dispatchNanos);
    }

    private static Candidate candidate(ServerLevel level, UUID id, ServerPlayer player) {
        if (level == null) return null;
        boolean online = player != null && player.serverLevel() == level;
        var controllers = CONTROLLERS.get(level);
        if (!online && (controllers == null || controllers.isEmpty())) return null;
        var data = LiveLineData.get(level);
        var owned = data.findLines(id);
        if (owned == null) return null;
        var anchor = owned.controllerPos;
        ProbeScope scope;
        if (online) {
            if (ControllerAccess.denial(player, anchor) != null) {
                boolean awaitingChunk = ControllerAccess.canAct(player) && anchor != null && !level.hasChunkAt(anchor);
                for (var line : owned.all()) DagStart.reject(line, "denied");
                if (owned.all().stream().anyMatch(line -> line.running || line.desiredRunning)) {
                    LiveLineService.pause(data, owned, awaitingChunk);
                }
                return null;
            }
            scope = ControllerAccess.graph(player, level, data, anchor);
        } else {
            if (anchor == null || !id.equals(controllers.get(anchor))
                    || owned.all().stream().noneMatch(line -> line.autoResume && (line.desiredRunning || line.running))) return null;
            scope = ControllerAccess.world(level, id, anchor);
            if (!scope.anchorAvailable()) return null;
        }
        if (scope == null && online) {
            for (var line : owned.all()) DagStart.reject(line, "denied");
        }
        return scope == null ? null : new Candidate(new Key(level.dimension(), id), data, owned, scope);
    }

    private static void resume(ProbeScope scope, LiveLineData data, Line line, Work work, long tick) {
        var dag = line.dag;
        if (dag.resume == null || !dag.resume.revision.equals(line.graphRevision)) dag.resume = new DagResume(line);
        var cursor = dag.resume;
        var revision = line.graphRevision;
        BooleanSupplier current = () -> line.dag == dag && revision.equals(line.graphRevision)
                && dag.resume == cursor && line.autoResume && line.desiredRunning;
        var ready = LiveLineService.resume(scope, data, line, () -> {
            var result = cursor.probe(scope, line, work, LINE_QUANTUM, current);
            return current.getAsBoolean() ? result
                    : new LiveLineService.Readiness(LiveLineNetwork.BlockingReason.UNAUTHORIZED);
        });
        if (ready != null) {
            dag.resume = null;
            line.nextTurn = line.running ? tick : tick + line.profile.intervalTicks();
        }
    }

    /** Legacy deterministic full intervals for existing unloaded-world and dispatch fixtures. */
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
        return rotation == null ? 0 : Math.max(rotation.tickCosts.snapshot().avgMicros(),
                rotation.intervalCosts.snapshot().avgMicros() / INTERVAL);
    }

    static int resetTiming(MinecraftServer server) {
        var rotation = ROTATIONS.get(server);
        if (rotation == null) return 0;
        rotation.intervalCosts.clear();
        rotation.tickCosts.clear();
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
        rotation.intervalNanos += timedDispatch(line, () -> DagDispatch.run(scope, data, line, rotation.tick));
    }

    private static long timedDispatch(Line line, Runnable dispatch) {
        var profiler = line.timing == null ? null : line.timing.profiler();
        long start = System.nanoTime();
        long elapsed;
        try {
            dispatch.run();
        } finally {
            elapsed = System.nanoTime() - start;
            if (profiler != null) profiler.recordNanos(elapsed);
        }
        return elapsed;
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

    private static Rotation rotation(MinecraftServer server) {
        return ROTATIONS.computeIfAbsent(server, ignored -> new Rotation());
    }

    private static final class Owner {
        final LinkedHashMap<ResourceKey<Level>, Integer> dimensions = new LinkedHashMap<>();
        ResourceKey<Level> online;

        void playerDimension(ResourceKey<Level> current) {
            if (online == current) return;
            if (online != null) dimensions.remove(online, 0);
            online = current;
            if (current != null) dimensions.putIfAbsent(current, 0);
        }

        ResourceKey<Level> nextDimension() {
            var entry = dimensions.firstEntry();
            dimensions.putLast(entry.getKey(), entry.getValue());
            return entry.getKey();
        }
    }

    private static final class Rotation {
        private final WorkBudgetGovernor budget = new WorkBudgetGovernor();
        private final LineTimingRegistry timings = new LineTimingRegistry();
        private final LinkedHashMap<UUID, Owner> owners = new LinkedHashMap<>();
        private final LineProfiler tickCosts = new LineProfiler();
        // Sum actual dispatch cost per base interval, including intervals with no dispatches.
        private final LineProfiler intervalCosts = new LineProfiler();
        private Key next;
        private long tick, intervalNanos;

        void online(ServerPlayer player) {
            owners.computeIfAbsent(player.getUUID(), ignored -> new Owner()).playerDimension(player.serverLevel().dimension());
        }

        void offline(UUID id) {
            var owner = owners.get(id);
            if (owner == null) return;
            owner.playerDimension(null);
            if (owner.dimensions.isEmpty()) owners.remove(id);
        }

        void changeAnchor(UUID id, ResourceKey<Level> dimension, int count) {
            var owner = count > 0 ? owners.computeIfAbsent(id, ignored -> new Owner()) : owners.get(id);
            if (owner == null) return;
            int anchors = owner.dimensions.getOrDefault(dimension, 0) + count;
            if (anchors > 0 || dimension.equals(owner.online)) owner.dimensions.put(dimension, Math.max(0, anchors));
            else owner.dimensions.remove(dimension);
            if (owner.dimensions.isEmpty()) owners.remove(id);
        }
    }
}
