package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MatchPlan;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.charset.CharacterCodingException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** One short-lived preview per connection; only immutable matcher inputs leave the server thread. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanService {
    private static final int SCAN_INTERVAL = 40, CONFIRM_INTERVAL = 4, PREVIEW_TTL = 20 * 120;
    private static final int WORK_TTL = 20 * 90, HEARTBEAT_INTERVAL = 20, MAX_ACTIVE = 8, MAX_PREVIEWS = 32;
    private static final int MAX_SPECIAL_BINDING_CHECKS = 1_024;
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();
    private static final Map<MinecraftServer, Dispatcher> DISPATCHERS = new WeakHashMap<>();
    private static final ThreadPoolExecutor MATCHER = matcher();
    private static final org.slf4j.Logger LOGGER = LogUtils.getLogger();
    private static long tagsRevision;

    private BlueprintScanService() {}

    private static ThreadPoolExecutor matcher() {
        var executor = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_ACTIVE), task -> {
            var worker = new Thread(task, "AutoUI Blueprint Matcher");
            worker.setDaemon(true);
            return worker;
        });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class Session {
        Integer lastScan, lastConfirm;
        Preview preview;
    }

    private record Preview(UUID token, int tick, Target target, DagGraph pausedGraph, List<Requirement> requirements,
                           List<Slot> slots, Map<BlockPos, Identity> identities) {}

    private record Target(HostToken host, GraphWorkQueue.Target authority, Line line, DagLineState oldDag,
                          UUID revision, Status denial) {
        static Target capture(ServerPlayer player, HostToken host, String expectedLine) {
            if (host == null) return denied(null, Status.INVALID_REQUIREMENTS);
            var graph = ControllerAccess.writableGraph(player);
            var reason = LiveLineNetwork.targetError(graph, host, expectedLine);
            if ("denied".equals(reason)) {
                var read = ControllerAccess.activeGraph(player);
                return denied(host, !ControllerAccess.canAct(player) || LiveLineNetwork.token(read) != null
                        ? Status.UNAUTHORIZED : Status.CONTROLLER_REQUIRED);
            }
            if ("stale".equals(reason)) {
                return denied(host, host.equals(LiveLineNetwork.token(graph)) ? Status.STALE_LINE : Status.STALE_PREVIEW);
            }
            var line = graph.line();
            return new Target(host, new GraphWorkQueue.Target(graph), line, line.dag, line.graphRevision, null);
        }

        private static Target denied(HostToken host, Status reason) {
            return new Target(host, null, null, null, null, reason);
        }

        ActiveGraph graph() { return authority.graph(); }
        ServerLevel level() { return graph().scope().level(); }
        LiveLineData data() { return graph().data(); }
        PlayerLines owner() { return graph().owner(); }
        BlockPos anchor() { return graph().hostRef().pos(); }
        ControllerAccess.ProbeScope replacementScope() {
            return ControllerAccess.replacing(level(), host.hostId(), anchor(), line);
        }

        Status error(ServerPlayer player, String expectedLine) {
            if (denial != null) return denial;
            var current = ControllerAccess.writableGraph(player);
            if (current == null || current.scope() == null) {
                return LiveLineNetwork.token(ControllerAccess.activeGraph(player)) != null || !ControllerAccess.canAct(player)
                        ? Status.UNAUTHORIZED : Status.CONTROLLER_REQUIRED;
            }
            if (!host.equals(LiveLineNetwork.token(current))) return Status.STALE_PREVIEW;
            if (!line.id.equals(expectedLine) || current.line() != line) return Status.STALE_LINE;
            if (authority.error(current, "stale") != null) return Status.STALE_PREVIEW;
            if (line.dag != oldDag || !line.graphRevision.equals(revision)) return Status.STALE_PREVIEW;
            return line.hasPendingItems() ? Status.PENDING_ITEMS : null;
        }
    }

    static void enqueueScan(ServerPlayer player, BlueprintUploads.Incoming upload) {
        var target = Target.capture(player, upload.host, upload.line);
        if (target.denial != null) {
            BlueprintScanNetwork.sendStatus(player, upload.host, upload.request, target.denial);
            return;
        }
        GraphWorkQueue.submit(target.graph(), upload.line, upload.request, 64 + upload.bytes.length, upload.bytes.length,
                () -> upload.authorized.getAsBoolean() ? null : "stale", compiler -> {
                    var json = compiler.prepare(upload.line, budget -> {
                        budget.reserve(1 + upload.bytes.length / 8);
                        try {
                            return upload.json();
                        } catch (CharacterCodingException malformed) {
                            return null;
                        }
                    });
                    if (json == null) {
                        BlueprintScanNetwork.sendStatus(player, upload.host, upload.request, Status.INVALID_REQUIREMENTS);
                        return;
                    }
                    var line = upload.line;
                    var request = upload.request;
                    dispatcher(player).scan(player, new ScanRequest(upload.host, request, line, json), target, playerCurrent(player),
                            (reply, revision) -> deliver(player, upload.host, line, reply, revision),
                            () -> BlueprintScanNetwork.sendProgress(player, upload.host, request), now(player));
                }, diagnostic -> BlueprintScanNetwork.sendStatus(player, upload.host, upload.request,
                        "throttled".equals(diagnostic) ? Status.THROTTLED : Status.STALE_PREVIEW));
    }

    static void enqueueConfirm(ServerPlayer player, ConfirmRequest request) {
        dispatcher(player).confirm(player, request, playerCurrent(player),
                (reply, revision) -> deliver(player, request.host(), request.expectedLine(), reply, revision),
                () -> BlueprintScanNetwork.sendProgress(player, request.host(), request.requestId()), now(player));
    }

    private static Dispatcher dispatcher(ServerPlayer player) {
        return DISPATCHERS.computeIfAbsent(player.serverLevel().getServer(), server -> new Dispatcher(FactoryScheduler.workBudget(server)));
    }

    private static BooleanSupplier playerCurrent(ServerPlayer player) {
        var connection = player.connection;
        var level = player.serverLevel();
        return () -> connection != null && player.connection == connection && player.serverLevel() == level
                && connection.getConnection().isConnected() && level.getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static int now(ServerPlayer player) { return player.serverLevel().getServer().getTickCount(); }

    private static void deliver(ServerPlayer player, HostToken host, String line, Reply reply, UUID revision) {
        if (reply.status() == Status.TRANSFER_LIMIT) BlueprintScanNetwork.sendStatus(player, host, reply.requestId(), reply.status());
        else BlueprintScanNetwork.sendPreview(player, host, line, revision, reply);
        if (reply.status() == Status.APPLIED && host.equals(LiveLineNetwork.token(ControllerAccess.activeGraph(player)))) {
            GraphWorkQueue.refreshAfterReceipt(player);
        }
    }

    /** Server-wide admission and one round-robin turn per owner/tick. No upload buffers enter this queue. */
    static final class Dispatcher {
        private final WorkBudgetGovernor governor;
        private final LinkedHashMap<UUID, Entry> active = new LinkedHashMap<>();
        private final LinkedHashMap<ServerPlayer, Session> previews = new LinkedHashMap<>();
        private Integer lastTick;

        Dispatcher(WorkBudgetGovernor governor) { this.governor = governor; }

        void scan(ServerPlayer player, ScanRequest request, BooleanSupplier current, BiConsumer<Reply, UUID> receipt,
                  Runnable progress, int tick) {
            scan(player, request, Target.capture(player, request.host(), request.expectedLine()), current, receipt, progress, tick);
        }

        private void scan(ServerPlayer player, ScanRequest request, Target target, BooleanSupplier current,
                          BiConsumer<Reply, UUID> receipt, Runnable progress, int tick) {
            if (target.denial != null) {
                receipt.accept(status(request.requestId(), target.denial), null);
                return;
            }
            if (!available(player, request.requestId(), receipt)) return;
            var session = session(player);
            if (tooSoon(session.lastScan, tick, SCAN_INTERVAL)) {
                receipt.accept(status(request.requestId(), Status.THROTTLED), null);
                return;
            }
            previews.remove(player);
            active.put(player.getUUID(), new Entry(newScan(player, request, target, session, tick, current), receipt, progress));
        }

        void confirm(ServerPlayer player, ConfirmRequest request, BooleanSupplier current, BiConsumer<Reply, UUID> receipt,
                     Runnable progress, int tick) {
            if (!available(player, request.requestId(), receipt)) return;
            var session = session(player);
            var denied = checkConfirm(player, session, request, tick);
            if (denied != null) receipt.accept(status(request.requestId(), denied), null);
            else {
                previews.remove(player);
                active.put(player.getUUID(), new Entry(newConfirm(player, request, session, tick, current), receipt, progress));
            }
        }

        private boolean available(ServerPlayer player, UUID request, BiConsumer<Reply, UUID> receipt) {
            var previous = active.get(player.getUUID());
            if (previous == null && active.size() < MAX_ACTIVE) return true;
            if (previous == null || !previous.job.id.equals(request) || previous.job.player != player) {
                receipt.accept(status(request, Status.THROTTLED), null);
            }
            return false;
        }

        void tick(int tick) {
            if (lastTick != null && lastTick == tick) return;
            lastTick = tick;
            governor.beginTick(tick);
            while (!previews.isEmpty()) {
                var session = previews.firstEntry().getValue();
                if (session.preview != null && !expired(session.preview.tick, tick)) break;
                previews.pollFirstEntry().getValue().preview = null;
            }
            var turns = List.copyOf(active.values());
            if (!turns.isEmpty()) {
                var first = turns.getFirst();
                active.putLast(first.job.player.getUUID(), first);
            }
            for (var entry : turns) {
                var job = entry.job;
                var owner = job.player.getUUID();
                if (active.get(owner) != entry) continue;
                if (!job.connected.getAsBoolean() || SESSIONS.get(job.player) != job.session) {
                    drop(job.player);
                    continue;
                }
                Reply result = null;
                var context = GraphWorkQueue.context(job.target.graph().scope(), job.line);
                try (var work = governor.work(context)) {
                    if (tick - job.started >= WORK_TTL) result = status(job.id, Status.THROTTLED);
                    else {
                        var budget = new BlueprintScanBudget(work);
                        if (budget.maintain()) result = job.advance(budget, new GraphWorkQueue.Compiler(governor, context), tick);
                        if (result == null && tick - entry.lastProgress >= HEARTBEAT_INTERVAL) {
                            entry.lastProgress = tick;
                            entry.progress.run();
                        }
                    }
                } catch (RuntimeException unavailable) {
                    LOGGER.warn("Unable to complete blueprint request {}", job.id, unavailable);
                    result = status(job.id, Status.DEVICE_CHANGED);
                }
                if (result != null && active.remove(owner, entry)) {
                    job.cancel();
                    if (job.connected.getAsBoolean()) {
                        if (result.status() == Status.READY) {
                            previews.putLast(job.player, job.session);
                            if (previews.size() > MAX_PREVIEWS) previews.pollFirstEntry().getValue().preview = null;
                        }
                        try {
                            entry.receipt.accept(result, job.target.revision);
                        } catch (RuntimeException unavailable) {
                            LOGGER.debug("Unable to send blueprint receipt {}", job.id, unavailable);
                        }
                    }
                }
            }
        }

        void drop(ServerPlayer player) {
            var session = previews.remove(player);
            if (session != null) session.preview = null;
            var entry = active.get(player.getUUID());
            if (entry != null && entry.job.player == player) {
                active.remove(player.getUUID());
                entry.job.cancel();
            }
        }

        void stop() {
            active.values().forEach(entry -> entry.job.cancel());
            active.clear();
            previews.values().forEach(session -> session.preview = null);
            previews.clear();
        }
    }

    private static final class Entry {
        final Job job;
        final BiConsumer<Reply, UUID> receipt;
        final Runnable progress;
        int lastProgress;

        Entry(Job job, BiConsumer<Reply, UUID> receipt, Runnable progress) {
            this.job = job;
            this.receipt = receipt;
            this.progress = progress;
            this.lastProgress = job.started - HEARTBEAT_INTERVAL;
        }
    }

    private static Session session(ServerPlayer player) { return SESSIONS.computeIfAbsent(player, ignored -> new Session()); }

    private static ScanJob newScan(ServerPlayer player, ScanRequest request, Target target, Session session, int now,
                                   BooleanSupplier connected) {
        session.lastScan = now;
        session.preview = null;
        return new ScanJob(player, session, target, request, now, connected);
    }

    private static Status checkConfirm(ServerPlayer player, Session session, ConfirmRequest request, int tick) {
        if (!request.valid()) return Status.INVALID_REQUIREMENTS;
        var target = Target.capture(player, request.host(), request.expectedLine());
        if (target.denial != null) return target.denial;
        if (tooSoon(session.lastConfirm, tick, CONFIRM_INTERVAL)) return Status.THROTTLED;
        var preview = session.preview;
        if (preview == null || !preview.target.host.equals(request.host()) || !preview.token.equals(request.token())) {
            return Status.STALE_PREVIEW;
        }
        if (expired(preview.tick, tick)) {
            session.preview = null;
            return Status.STALE_PREVIEW;
        }
        return preview.target.error(player, request.expectedLine());
    }

    private static ConfirmJob newConfirm(ServerPlayer player, ConfirmRequest request, Session session, int tick, BooleanSupplier connected) {
        session.lastConfirm = tick;
        var preview = session.preview;
        session.preview = null;
        return new ConfirmJob(player, session, request, preview, tick, connected);
    }

    // Synchronous reference entry points for existing GameTests. Player packets use Dispatcher exclusively.
    static Reply scan(ServerPlayer player, ScanRequest request) {
        var target = Target.capture(player, request.host(), request.expectedLine());
        if (target.denial != null) return status(request.requestId(), target.denial);
        int tick = now(player);
        var session = session(player);
        return tooSoon(session.lastScan, tick, SCAN_INTERVAL) ? status(request.requestId(), Status.THROTTLED)
                : direct(newScan(player, request, target, session, tick, () -> true), tick);
    }

    static Reply confirm(ServerPlayer player, ConfirmRequest request) {
        int tick = now(player);
        var session = session(player);
        var denied = checkConfirm(player, session, request, tick);
        return denied == null ? direct(newConfirm(player, request, session, tick, () -> true), tick) : status(request.requestId(), denied);
    }

    private static Reply direct(Job job, int tick) {
        return Objects.requireNonNull(job.advance(new BlueprintScanBudget(WorkBudgetGovernor.Work.UNLIMITED),
                GraphWorkQueue.Compiler.DIRECT, tick));
    }

    private abstract static class Job {
        final ServerPlayer player;
        final Session session;
        final Target target;
        final UUID id;
        final String line;
        final int started;
        final long libraryRevision;
        final long capturedTags = tagsRevision;
        final BooleanSupplier connected;
        Reply terminal;

        Job(ServerPlayer player, Session session, Target target, UUID id, String line, int started, BooleanSupplier connected) {
            this.player = player;
            this.session = session;
            this.target = target;
            this.id = id;
            this.line = line;
            this.started = started;
            this.connected = connected;
            this.libraryRevision = target.owner().registrar.revision();
        }

        private Status current() {
            if (!connected.getAsBoolean() || SESSIONS.get(player) != session || capturedTags != tagsRevision) {
                return Status.STALE_PREVIEW;
            }
            var error = target.error(player, line);
            return error != null ? error : target.owner().registrar.revision() == libraryRevision ? null : Status.DEVICE_CHANGED;
        }

        Reply authorize(boolean finalCheck) {
            var error = current();
            if (error == null && !player.mayInteract(target.level(), target.anchor())) error = Status.CONTROLLER_REQUIRED;
            if (error == null) error = current(); // Permission callbacks may have changed the graph or controller.
            return error == null ? null : status(id, finalCheck && error == Status.CONTROLLER_REQUIRED ? Status.DEVICE_CHANGED : error);
        }

        final Reply advance(BlueprintScanBudget budget, GraphWorkQueue.Compiler compiler, int tick) {
            if (!budget.probe(1)) return null;
            var denied = authorize(false);
            return denied != null ? denied : step(budget, compiler, tick);
        }

        abstract Reply step(BlueprintScanBudget budget, GraphWorkQueue.Compiler compiler, int tick);
        void cancel() {}

        boolean compile(GraphWorkQueue.Compiler compiler, long estimate, Runnable task) {
            if (compiler.governor() != null) return GraphWorkQueue.admit(compiler.governor(), compiler.context(),
                    (int) Math.min(Integer.MAX_VALUE, estimate), task);
            task.run();
            return true;
        }

        Reply tooLarge() { return new Reply(id, Status.INCOMPLETE, null, true, List.of()); }
    }

    private static final class ScanJob extends Job {
        private ScanRequest request;
        private WorkflowBlueprint blueprint;
        private DagGraph pausedGraph;
        private List<Requirement> requirements;
        private BlueprintDeviceScan.Discovery discovery;
        private BlueprintDeviceScan.Result collected;
        private FutureTask<MatchPlan> matcher;
        private List<Slot> slots;
        private Map<BlockPos, Identity> identities;
        private DagLineState candidate;
        private BlueprintBindingScan checks;
        private boolean truncated, complete;

        ScanJob(ServerPlayer player, Session session, Target target, ScanRequest request, int started, BooleanSupplier connected) {
            super(player, session, target, request.requestId(), request.expectedLine(), started, connected);
            this.request = request;
        }

        @Override Reply step(BlueprintScanBudget budget, GraphWorkQueue.Compiler compiler, int tick) {
            try {
                if (request != null) {
                    int length = request.blueprintJson() == null ? 0 : request.blueprintJson().length();
                    if (!compile(compiler, 64 + 2L * length, () -> decode(compiler))) return null;
                    request = null;
                    if (terminal != null) return terminal;
                }
                if (blueprint != null) {
                    if (!compile(compiler, GraphWorkQueue.estimate(blueprint.graph()), () -> initialize(compiler))) return null;
                    blueprint = null;
                    if (terminal != null) return terminal;
                }
                var scope = target.replacementScope();
                if (scope == null) return status(id, Status.STALE_PREVIEW);
                if (discovery != null) {
                    collected = discovery.advance(player, scope, target.data(), target.owner(), target.line, budget);
                    if (collected == null) return null;
                    discovery = null;
                }
                if (slots == null) {
                    if (matcher == null) {
                        var needed = requirements;
                        var candidates = collected.candidates();
                        var pending = new FutureTask<>(() -> BlueprintWorldMatcher.match(needed, candidates));
                        if (compiler.governor() == null) pending.run();
                        else {
                            try {
                                MATCHER.execute(pending);
                            } catch (RejectedExecutionException busy) {
                                return null;
                            }
                        }
                        matcher = pending;
                    }
                    if (!matcher.isDone()) return null;
                    if (!compile(compiler, 8L * requirements.size() + collected.candidates().size(),
                            () -> compiler.prepare(line, b -> {
                                var plan = matchResult(matcher);
                                b.reserve(8L * plan.slots().size());
                                accept(plan);
                                return null;
                            }))) return null;
                }
                if (checks == null && !compile(compiler, 8L * slots.size() + GraphWorkQueue.geometry(pausedGraph), () ->
                        compiler.prepare(line, b -> {
                            b.reserve(GraphWorkQueue.geometry(pausedGraph));
                            if (complete) candidate = prepare(pausedGraph, requirements, slots, identities, target.oldDag, b);
                            checks = new BlueprintBindingScan(slots, candidate, identities, false);
                            return null;
                        }))) return null;
                var verified = checks.advance(player, scope, budget);
                if (verified == BlueprintBindingScan.Result.PENDING || !budget.probe(1)) return null;
                var denied = authorize(true);
                if (denied != null) return denied;
                if (verified == BlueprintBindingScan.Result.INVALID) {
                    return status(id, Status.INVALID_REQUIREMENTS);
                }
                if (!compile(compiler, 16L * slots.size() + GraphWorkQueue.geometry(pausedGraph), () ->
                        terminal = compiler.prepare(line, b -> finish(scope, b, tick)))) return null;
                return terminal;
            } catch (DagGraph.CompileLimitExceeded | DagGraphCodec.StorageLimitExceeded limit) {
                return tooLarge();
            } catch (RegistrarRegistry.StorageLimitExceeded limit) {
                return status(id, Status.TRANSFER_LIMIT);
            } catch (IllegalArgumentException invalid) {
                return status(id, Status.INVALID_REQUIREMENTS);
            }
        }

        private void accept(MatchPlan plan) {
            matcher = null;
            slots = plan.slots();
            complete = plan.isComplete();
            truncated = collected.truncated() || plan.truncated();
            var selected = new HashMap<BlockPos, Identity>();
            for (var slot : slots) {
                if (slot.placement() != null) {
                    var pos = slot.placement().pos();
                    selected.put(pos, collected.identities().get(pos));
                }
            }
            identities = Map.copyOf(selected);
            collected = null;
        }

        private void decode(GraphWorkQueue.Compiler compiler) {
            compiler.prepare(line, budget -> {
                if (request.blueprintJson() != null) budget.reserve(1 + request.blueprintJson().length() / 8);
                var decoded = request.valid() ? WorkflowBlueprint.decode(request.blueprintJson(), target.level().registryAccess()) : null;
                if (decoded == null || !decoded.isSuccess()) {
                    terminal = status(id, decoded != null && decoded.errors().getFirst().code() == WorkflowBlueprint.ErrorCode.LEGACY_VERSION
                            ? Status.LEGACY_VERSION : Status.INVALID_REQUIREMENTS);
                    return null;
                }
                blueprint = decoded.blueprint();
                if (blueprint.bindingCount() > WorkflowBlueprint.MAX_SCAN_BINDINGS
                        || blueprint.nodes().stream().filter(WorkflowBlueprint.NodeSpec::handoff).count()
                        + blueprint.edges().stream().filter(edge -> edge.role() == EdgeRole.FEEDBACK).count() > MAX_SPECIAL_BINDING_CHECKS) {
                    terminal = tooLarge();
                }
                return null;
            });
        }

        private void initialize(GraphWorkQueue.Compiler compiler) {
            compiler.prepare(line, budget -> {
                pausedGraph = blueprint.pausedGraph(target.line.profile, budget);
                budget.reserve(GraphWorkQueue.publicationUnits(pausedGraph));
                DagGraphCodec.checkBudget(pausedGraph);
                requirements = BlueprintWorldMatcher.requirementsFrom(blueprint).stream()
                        .map(requirement -> RegistrarBlueprint.pin(requirement, target.oldDag)).toList();
                var nodesByDraft = new HashMap<RegistrarPorts, Set<Integer>>();
                for (var node : blueprint.nodes()) {
                    nodesByDraft.computeIfAbsent(RegistrarPorts.fromGraph(node.ports()), ignored -> new HashSet<>()).add(node.id());
                }
                nodesByDraft.replaceAll((draft, ids) -> Set.copyOf(ids));
                discovery = new BlueprintDeviceScan.Discovery(target.anchor(), target.line.profile.controllerRadius(),
                        requirements, nodesByDraft);
                return null;
            });
        }

        private Reply finish(ControllerAccess.ProbeScope scope, CompileBudget budget, int tick) {
            budget.reserve(8L * slots.size() + GraphWorkQueue.geometry(pausedGraph));
            var denied = authorize(true);
            if (denied != null) return denied;
            if (!complete) {
                var chunks = BlueprintDeviceScan.loadedChunks(scope.level());
                for (var slot : slots) {
                    var placement = slot.placement();
                    if (placement != null && (!checks.epochs().get(placement.pos()).current || !BlueprintDeviceScan.sameInstance(
                            placement.pos(), placement.block(), identities.get(placement.pos()), chunks))) return status(id, Status.DEVICE_CHANGED);
                }
                return new Reply(id, Status.INCOMPLETE, null, truncated, slots);
            }
            RegistrarBlueprint.validate(scope.level(), target.data(), target.owner(), target.line, candidate, identities, checks.epochs());
            var token = UUID.randomUUID();
            session.preview = new Preview(token, tick, target, pausedGraph, requirements, slots, identities);
            return new Reply(id, Status.READY, token, truncated, slots);
        }

        @Override void cancel() {
            if (matcher != null) {
                matcher.cancel(true);
                MATCHER.remove(matcher);
            }
        }
    }

    private static final class ConfirmJob extends Job {
        private final Preview preview;
        private DagLineState candidate;
        private BlueprintBindingScan checks;

        ConfirmJob(ServerPlayer player, Session session, ConfirmRequest request, Preview preview, int started, BooleanSupplier connected) {
            super(player, session, preview.target, request.requestId(), request.expectedLine(), started, connected);
            this.preview = preview;
        }

        @Override Reply step(BlueprintScanBudget budget, GraphWorkQueue.Compiler compiler, int tick) {
            if (expired(preview.tick, tick)) return status(id, Status.STALE_PREVIEW);
            try {
                if (checks == null && !compile(compiler, GraphWorkQueue.estimate(preview.pausedGraph), () -> initialize(compiler))) return null;
                var scope = target.replacementScope();
                if (scope == null) return status(id, Status.STALE_PREVIEW);
                var verified = checks.advance(player, scope, budget);
                if (verified == BlueprintBindingScan.Result.INVALID) return status(id, Status.DEVICE_CHANGED);
                if (verified == BlueprintBindingScan.Result.PENDING || !budget.probe(1)) return null;
                var denied = authorize(true);
                if (denied != null) return denied;
                if (!compile(compiler, 16L * preview.slots.size() + GraphWorkQueue.geometry(target.oldDag.graph)
                        + GraphWorkQueue.publicationUnits(candidate.graph), () -> compiler.prepare(line, b -> {
                            b.reserve(8L * preview.slots.size() + GraphWorkQueue.geometry(target.oldDag.graph)
                                    + GraphWorkQueue.publicationUnits(candidate.graph));
                            terminal = authorize(true);
                            if (terminal != null) return null;
                            var additions = RegistrarBlueprint.validate(scope.level(), target.data(), target.owner(), target.line,
                                    candidate, preview.identities, checks.epochs());
                            b.checkpoint();
                            RegistrarBlueprint.apply(target.data(), target.owner(), target.line, candidate, additions);
                            return null;
                        }))) return null;
                return terminal == null ? status(id, Status.APPLIED) : terminal;
            } catch (DagGraph.CompileLimitExceeded | DagGraphCodec.StorageLimitExceeded limit) {
                return tooLarge();
            } catch (RegistrarRegistry.StorageLimitExceeded limit) {
                return status(id, Status.TRANSFER_LIMIT);
            } catch (IllegalArgumentException | DagGraphEditing.Refused changed) {
                return status(id, Status.DEVICE_CHANGED);
            }
        }

        private void initialize(GraphWorkQueue.Compiler compiler) {
            candidate = compiler.prepare(line, budget -> {
                var proposed = preview.pausedGraph;
                var compiled = DagGraph.compileCandidate(proposed.nodes(), proposed.edges(), proposed.ports(), proposed.policies(),
                        proposed.layout(), target.line.profile, budget);
                return prepare(compiled, preview.requirements, preview.slots, preview.identities, target.oldDag, budget);
            });
            checks = new BlueprintBindingScan(preview.slots, candidate, preview.identities, true);
        }
    }

    private static MatchPlan matchResult(FutureTask<MatchPlan> match) {
        try {
            return match.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted blueprint match", interrupted);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("Blueprint matcher failed", failure.getCause());
        }
    }

    private static DagLineState prepare(DagGraph graph, List<Requirement> requirements, List<Slot> slots,
                                        Map<BlockPos, Identity> identities, DagLineState current, CompileBudget budget) {
        budget.reserve((long) requirements.size() + slots.size());
        if (slots.size() != requirements.stream().mapToInt(requirement -> 1 + requirement.members().size()).sum()) {
            throw new IllegalArgumentException("Incomplete device bindings");
        }
        var devices = new HashMap<Integer, DagLineState.Device>();
        var members = new HashMap<Integer, Map<Integer, DagLineState.Device>>();
        int index = 0;
        for (var requirement : requirements) {
            var primary = device(requirement, 0, slots.get(index++), identities, current.device(requirement.id(), 0));
            devices.put(requirement.id(), primary);
            for (var member : requirement.members()) {
                var binding = device(requirement, member.id(), slots.get(index++), identities,
                        current.device(requirement.id(), member.id()));
                if (!binding.block().equals(primary.block()) || !binding.pos().equals(primary.pos().offset(member.offset()))) {
                    throw new IllegalArgumentException("Member does not match the selected array");
                }
                members.computeIfAbsent(requirement.id(), ignored -> new HashMap<>()).put(member.id(), binding);
            }
        }
        return GraphWorkQueue.prepareState(budget, graph, devices, members);
    }

    private static DagLineState.Device device(Requirement requirement, int member, Slot slot, Map<BlockPos, Identity> identities,
                                              DagLineState.Device previous) {
        var placement = slot.placement();
        if (slot.id() != requirement.id() || slot.memberId() != member || slot.relay() != requirement.relay()
                || placement == null || !DagLineStore.validPosition(placement.pos()) || !placement.relativePorts().equals(requirement.ports())) {
            throw new IllegalArgumentException("Invalid device placement");
        }
        var identity = identities.get(placement.pos());
        if (identity == null) throw new IllegalArgumentException("Missing previewed device");
        if (previous != null && identity.deviceId().equals(previous.deviceId()) && previous.pos().equals(placement.pos())
                && previous.block().equals(placement.block()) && previous.frontFace() == placement.frontFace()
                && !previous.lost() && previous.shared() == identity.shared()) return previous;
        var roles = placement.faces();
        var in = roles.getOrDefault(Port.ITEM_INPUT, placement.frontFace());
        var out = roles.getOrDefault(Port.ITEM_OUTPUT, placement.frontFace());
        return new DagLineState.Device(placement.pos(), placement.block(), in, out,
                identity.deviceId(), placement.frontFace(), false, identity.shared());
    }

    private static boolean tooSoon(Integer previous, int now, int interval) { return previous != null && now - previous < interval; }
    static boolean expired(int created, int now) { return now - created >= PREVIEW_TTL; }
    private static Reply status(UUID request, Status status) { return new Reply(request, status, null, false, List.of()); }

    // Alternate first use of the shared lanes with normal-priority simulation and graph work.
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void freshTick(ServerTickEvent.Post event) {
        var server = event.getServer();
        if ((server.getTickCount() & 1) == 0) pump(server);
    }

    @SubscribeEvent(priority = EventPriority.LOW)
    public static void remainingTick(ServerTickEvent.Post event) {
        var server = event.getServer();
        if ((server.getTickCount() & 1) != 0) pump(server);
    }

    private static void pump(MinecraftServer server) {
        var dispatcher = DISPATCHERS.get(server);
        if (dispatcher != null) dispatcher.tick(server.getTickCount());
    }

    @SubscribeEvent
    public static void tagsUpdated(TagsUpdatedEvent event) {
        if (event.getUpdateCause() == TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) tagsRevision++;
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) {
        var dispatcher = DISPATCHERS.remove(event.getServer());
        if (dispatcher != null) dispatcher.stop();
        SESSIONS.keySet().removeIf(player -> player.serverLevel().getServer() == event.getServer());
    }

    static void drop(ServerPlayer player) {
        SESSIONS.remove(player);
        var dispatcher = DISPATCHERS.get(player.serverLevel().getServer());
        if (dispatcher != null) dispatcher.drop(player);
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) drop(player);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) drop(player);
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) drop(player);
    }
}
