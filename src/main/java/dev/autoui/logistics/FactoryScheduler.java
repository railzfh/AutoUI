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
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

@EventBusSubscriber(modid = AutoUi.ID)
public final class FactoryScheduler {
    private static final int INTERVAL = ExecutionProfile.DEFAULT.intervalTicks(), LINE_TURNS = 8;
    private static final int OWNER_VISITS = 64, LINE_QUANTUM = 32;
    private static final Map<ServerLevel, Map<BlockPos, Host>> CONTROLLERS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Rotation> ROTATIONS = new WeakHashMap<>();

    private FactoryScheduler() {}

    public static WorkBudgetGovernor workBudget(MinecraftServer server) {
        return rotation(server).budget;
    }

    public static void track(ServerLevel level, BlockPos pos, UUID controllerId) {
        // onLoad may run before the chunk exposes its block entity. The lifecycle has already registered its data.
        var data = LiveLineData.existing(level);
        var owned = data == null ? null : data.findController(controllerId);
        if (owned == null || !owned.controllerPos.equals(pos)) return;
        var host = new Host(level.dimension(), owned.controllerPos, controllerId, owned.ownerId);
        var previous = CONTROLLERS.computeIfAbsent(level, ignored -> new LinkedHashMap<>()).put(host.pos, host);
        if (host.equals(previous)) return;
        var rotation = rotation(level.getServer());
        if (previous != null) rotation.remove(previous);
        rotation.owners.computeIfAbsent(host.owner, ignored -> new Owner()).add(host);
    }

    public static void untrack(ServerLevel level, BlockPos pos, UUID controllerId) {
        var controllers = CONTROLLERS.get(level);
        if (controllers == null) return;
        var host = controllers.get(pos);
        if (host == null || !host.id.equals(controllerId)) return;
        controllers.remove(pos);
        if (controllers.isEmpty()) CONTROLLERS.remove(level);
        var rotation = ROTATIONS.get(level.getServer());
        if (rotation != null) rotation.remove(host);
    }

    /** Server-thread iteration of lifecycle registrations, in insertion order. Resolve each position before use. */
    public static Iterable<BlockPos> loadedControllerPositions(ServerLevel level) {
        var controllers = CONTROLLERS.get(level);
        return controllers == null ? List.of() : Collections.unmodifiableSet(controllers.keySet());
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void reconcilePower(ServerTickEvent.Pre event) {
        // Claim this bounded share before post-tick maintenance (registrar and graph work).
        var server = event.getServer();
        var governor = workBudget(server);
        long tick = server.getTickCount();
        governor.beginTick(tick);
        FactoryEnergy.reconcileConfig(server, tick, governor);
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        var rotation = rotation(server);
        runTick(server, server.getTickCount(), rotation.budget);
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            FactoryEnergy.forget(level);
            LiveLineData.forget(level);
            var rotation = ROTATIONS.get(level.getServer());
            var controllers = CONTROLLERS.remove(level);
            if (rotation != null) {
                rotation.timings.clear(level.dimension());
                if (controllers != null) controllers.values().forEach(rotation::remove);
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        FactoryEnergy.forget(event.getServer());
        var rotation = ROTATIONS.remove(event.getServer());
        if (rotation != null) rotation.timings.clear(null);
        for (var level : event.getServer().getAllLevels()) CONTROLLERS.remove(level);
    }

    static void runTick(MinecraftServer server, long tick, WorkBudgetGovernor governor) {
        var rotation = rotation(server);
        governor.beginTick(tick);
        FactoryEnergy.reconcileConfig(server, tick, governor);
        rotation.tickCosts.recordNanos(run(server, rotation, governor, tick));
    }

    private static long run(MinecraftServer server, Rotation rotation, WorkBudgetGovernor governor, long tick) {
        boolean intervalFixture = governor == null;
        var attempted = new HashSet<Line>();
        long dispatchNanos = 0;
        int turnLimit = intervalFixture ? LINE_TURNS : OWNER_VISITS;
        int visitLimit = intervalFixture ? OWNER_VISITS : Math.min(OWNER_VISITS, governor.limits().maintenance());
        int width = Math.min(visitLimit, rotation.owners.size());
        var order = new ArrayList<UUID>(width);
        int largestHostCount = 0;
        for (var entry : rotation.owners.entrySet()) {
            if (order.size() == width) break;
            order.add(entry.getKey());
            largestHostCount = Math.max(largestHostCount, entry.getValue().first.size());
        }
        // An owner with several hosts may need a full rotation before an idle sweep is conclusive.
        int idleLimit = (int) Math.min(visitLimit, (long) width * largestHostCount);
        for (int visits = 0, idle = 0; visits < visitLimit && idle < idleLimit && attempted.size() < turnLimit; visits++) {
            var id = order.get(visits % width);
            var owner = rotation.owners.get(id);
            if (owner == null) {
                idle++;
                continue;
            }
            boolean first = !intervalFixture && attempted.isEmpty();
            var hosts = first ? owner.first : owner.spare;
            var host = hosts.getFirst();
            String dimension = host.dimension.location().toString();
            try (var selection = intervalFixture ? Work.UNLIMITED : governor.work(new Context(id, dimension, host.id, null))) {
                if (!selection.maintenance(1)) break;
                // Metered spare visits cannot move the next first-access grant.
                // Full intervals have no spare lane; the next interval follows the last visit.
                if (first || intervalFixture) rotation.owners.putLast(id, owner);
                hosts.addLast(host);
                var candidate = candidate(server, host);
                if (candidate == null) {
                    idle++;
                    continue;
                }
                var scope = candidate.scope();
                // A visited host pays idle even between transfers. Skipped or unloaded ticks do not accrue debt.
                boolean readyForPower = admitHostIdle(candidate, tick);
                var line = candidate.owned().nextLine(attempted, item -> {
                    if (!intervalFixture && item.start != null) return true;
                    if (item.powerPaused) return item.desiredRunning && readyForPower;
                    return (item.running || item.desiredRunning && item.autoResume && readyForPower)
                            && (tick >= item.nextTurn || item.dag.turn != null || !intervalFixture && item.dag.resume != null);
                }, first);
                if (line == null) {
                    idle++;
                    continue;
                }
                attempted.add(line);
                idle = 0;
                if (intervalFixture) {
                    if (line.powerPaused && !LiveLineService.resumeFromPower(scope, line, candidate.controller(), tick)) continue;
                    if (!turnDue(line, tick)) continue;
                    if (line.running || LiveLineService.resume(scope, candidate.data(), line, tick).runnable()) {
                        if (line.dag.turn == null) line.nextTurn = tick + line.profile.intervalTicks();
                        rotation.timings.bind(line, host.dimension);
                        dispatchNanos += timedDispatch(line, () -> DagDispatch.run(scope, candidate.data(), line, tick));
                    }
                    pauseIfStarved(candidate, line, tick);
                    continue;
                }
                try (var work = governor.work(new Context(id, dimension, host.id, line.id))) {
                    if (line.start != null) {
                        line.start.tick(scope, work, tick, LINE_QUANTUM);
                        continue;
                    }
                    if (line.powerPaused && !LiveLineService.resumeFromPower(scope, line, candidate.controller(), tick)) continue;
                    if (!line.running) {
                        resume(scope, candidate.data(), line, work, tick);
                        continue;
                    }
                    if (!turnDue(line, tick)) continue;
                    if (line.dag.turn == null) line.nextTurn = tick + line.profile.intervalTicks();
                    rotation.timings.bind(line, host.dimension);
                    dispatchNanos += timedDispatch(line,
                            () -> DagDispatch.scheduled(scope, candidate.data(), line, tick, work, LINE_QUANTUM));
                    pauseIfStarved(candidate, line, tick);
                }
            }
        }
        return dispatchNanos;
    }

    private static Candidate candidate(MinecraftServer server, Host host) {
        var level = server.getLevel(host.dimension);
        if (level == null) return null;
        var controller = FactoryController.loaded(level, host.pos);
        if (controller == null || !host.id.equals(controller.controllerId()) || !host.owner.equals(controller.ownerId())) return null;
        var data = LiveLineData.existing(level);
        var owned = data == null ? null : data.findController(host.id);
        if (owned == null || !owned.matches(host.id, host.owner, host.pos)) return null;
        var scope = ControllerAccess.world(level, host.id, host.pos);
        return scope.anchorAvailable() && !ControllerLifecycle.capturing(level)
                ? new Candidate(data, owned, scope, controller) : null;
    }

    private static boolean admitHostIdle(Candidate candidate, long tick) {
        if (!FactoryBalance.current().powerEnabled()) return true;
        var energy = candidate.controller().energy();
        for (var line : candidate.owned().all()) {
            if (!line.running || line.dag.dispatching) continue;
            if (energy.admitIdle(tick)) return true;
            for (var member : candidate.owned().all()) {
                if (member.running && !member.dag.dispatching) LiveLineService.pauseForPower(member);
            }
            return false;
        }
        return energy.canRun(tick);
    }

    private static void pauseIfStarved(Candidate candidate, Line line, long tick) {
        if (line.running && !line.dag.dispatching && !candidate.controller().energy().canRun(tick)
                && FactoryEnergy.controller(candidate.scope()) == candidate.controller()) LiveLineService.pauseForPower(line);
    }

    private static boolean turnDue(Line line, long tick) {
        return tick >= line.nextTurn || line.dag.turn != null;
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
        }, tick);
        if (ready != null) {
            dag.resume = null;
            if (!line.powerPaused) line.nextTurn = line.running ? tick : tick + line.profile.intervalTicks();
        }
    }

    /** Deterministic full turns for transport fixtures, using the same physical host selection. */
    static void runInterval(MinecraftServer server) {
        var rotation = rotation(server);
        rotation.intervalTick += INTERVAL;
        rotation.intervalCosts.recordNanos(run(server, rotation, null, rotation.intervalTick));
    }

    static void runInterval(MinecraftServer server, List<ServerPlayer> ignored) { runInterval(server); }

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

    private record Host(ResourceKey<Level> dimension, BlockPos pos, UUID id, UUID owner) {}
    private record Candidate(LiveLineData data, PlayerLines owned, ProbeScope scope, FactoryController.Entity controller) {}

    private static Rotation rotation(MinecraftServer server) {
        return ROTATIONS.computeIfAbsent(server, ignored -> new Rotation());
    }

    private static final class Owner {
        final LinkedHashSet<Host> first = new LinkedHashSet<>();
        final LinkedHashSet<Host> spare = new LinkedHashSet<>();

        void add(Host host) {
            first.add(host);
            spare.add(host);
        }
    }

    private static final class Rotation {
        private final WorkBudgetGovernor budget = new WorkBudgetGovernor();
        private final LineTimingRegistry timings = new LineTimingRegistry();
        private final LinkedHashMap<UUID, Owner> owners = new LinkedHashMap<>();
        private final LineProfiler tickCosts = new LineProfiler();
        // Sum actual dispatch cost per base interval, including intervals with no dispatches.
        private final LineProfiler intervalCosts = new LineProfiler();
        private long intervalTick;

        void remove(Host host) {
            var owner = owners.get(host.owner);
            if (owner == null) return;
            owner.first.remove(host);
            owner.spare.remove(host);
            if (owner.first.isEmpty()) owners.remove(host.owner);
        }
    }
}
