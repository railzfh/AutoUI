package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

import java.lang.ref.WeakReference;
import java.nio.charset.CharacterCodingException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/** Owns one short-lived, single-use preview per server connection. All operations run on the server thread. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanService {
    private static final int SCAN_INTERVAL = 40, CONFIRM_INTERVAL = 4, PREVIEW_TTL = 20 * 120;
    private static final int MAX_SPECIAL_BINDING_CHECKS = 1_024;
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private BlueprintScanService() {}

    private static final class Session {
        Integer lastScan, lastConfirm;
        Preview preview;
    }

    private record Preview(UUID token, int tick, ResourceKey<Level> dimension, BlockPos anchor,
                           WeakReference<FactoryController.Entity> controller, WeakReference<Line> line,
                           DagLineState oldDag, UUID revision, DagGraph pausedGraph, List<Requirement> requirements,
                           List<Slot> slots, Map<BlockPos, Identity> identities) {}

    static void enqueueScan(ServerPlayer player, BlueprintUploads.Incoming upload) {
        GraphWorkQueue.submit(player, upload.line, upload.request, 64 + 2 * upload.bytes.length, upload.bytes.length,
                () -> upload.authorized.getAsBoolean() ? null : "stale", compiler -> {
                    var json = compiler.prepare(upload.line, budget -> {
                        budget.reserve(1 + upload.bytes.length / 8);
                        try {
                            return upload.json();
                        } catch (CharacterCodingException malformed) {
                            return null;
                        }
                    });
                    var reply = json == null ? status(upload.request, Status.INVALID_REQUIREMENTS)
                            : scan(player, new ScanRequest(upload.request, upload.line, json), compiler);
                    deliver(player, upload.line, reply);
                }, diagnostic -> BlueprintScanNetwork.sendStatus(player, upload.request,
                        "throttled".equals(diagnostic) ? Status.THROTTLED : Status.STALE_PREVIEW));
    }

    static void enqueueConfirm(ServerPlayer player, ConfirmRequest request) {
        if (!request.valid()) {
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.INVALID_REQUIREMENTS);
            return;
        }
        var session = SESSIONS.get(player);
        var preview = session == null ? null : session.preview;
        if (preview == null || !preview.token().equals(request.token())) {
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.STALE_PREVIEW);
            return;
        }
        if (expired(preview.tick(), player.serverLevel().getServer().getTickCount())) {
            session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.STALE_PREVIEW);
            return;
        }
        if (!ControllerAccess.canAct(player)) {
            session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.UNAUTHORIZED);
            return;
        }
        var graph = ControllerAccess.activeGraph(player);
        if (graph.scope() == null || !graph.scope().anchored()) {
            session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.CONTROLLER_REQUIRED);
            return;
        }
        if (graph.targetError(request.expectedLine()) != null || graph.line() != preview.line().get()) {
            session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.STALE_LINE);
            return;
        }
        if (!currentRevision(graph.line(), preview)) {
            session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), Status.STALE_PREVIEW);
            return;
        }
        var target = new GraphWorkQueue.Target(graph);
        int estimate = (int) Math.min(Integer.MAX_VALUE, (long) GraphWorkQueue.estimate(preview.pausedGraph())
                + GraphWorkQueue.geometry(preview.oldDag().graph) + 16L * preview.slots().size());
        GraphWorkQueue.submit(player, request.expectedLine(), request.requestId(), estimate, 0, () -> {
            var diagnostic = target.error(ControllerAccess.activeGraph(player), "stale");
            if (diagnostic != null) return diagnostic;
            return SESSIONS.get(player) != session || session.preview != preview ? "stale" : null;
        }, compiler -> deliver(player, request.expectedLine(), confirm(player, request, compiler)), diagnostic -> {
            if (!"throttled".equals(diagnostic) && session.preview == preview) session.preview = null;
            BlueprintScanNetwork.sendStatus(player, request.requestId(), switch (diagnostic) {
                    case "throttled" -> Status.THROTTLED;
                    case "denied" -> ControllerAccess.canAct(player) ? Status.CONTROLLER_REQUIRED : Status.UNAUTHORIZED;
                    default -> Status.STALE_PREVIEW;
            });
        });
    }

    private static void deliver(ServerPlayer player, String line, Reply reply) {
        if (reply.status() == Status.TRANSFER_LIMIT) BlueprintScanNetwork.sendStatus(player, reply.requestId(), reply.status());
        else BlueprintScanNetwork.sendPreview(player, line, reply);
        if (reply.status() == Status.APPLIED) GraphWorkQueue.refreshAfterReceipt(player);
    }

    static Reply scan(ServerPlayer player, ScanRequest request) {
        return scan(player, request, GraphWorkQueue.Compiler.DIRECT);
    }

    private static Reply scan(ServerPlayer player, ScanRequest request, GraphWorkQueue.Compiler compiler) {
        var id = request.requestId();
        int now = player.serverLevel().getServer().getTickCount();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.lastScan != null && now - session.lastScan < SCAN_INTERVAL) return status(id, Status.THROTTLED);
        session.lastScan = now;
        session.preview = null;
        if (!ControllerAccess.canAct(player)) return status(id, Status.UNAUTHORIZED);
        var level = player.serverLevel();
        var decoded = compiler.prepare(request.expectedLine(), budget -> {
            if (request.blueprintJson() != null) budget.reserve(1 + request.blueprintJson().length() / 8);
            return request.valid() ? WorkflowBlueprint.decode(request.blueprintJson(), level.registryAccess()) : null;
        });
        if (decoded == null) return status(id, Status.INVALID_REQUIREMENTS);
        if (!decoded.isSuccess()) {
            return status(id, decoded.errors().getFirst().code() == WorkflowBlueprint.ErrorCode.LEGACY_VERSION
                    ? Status.LEGACY_VERSION : Status.INVALID_REQUIREMENTS);
        }
        var data = LiveLineData.get(level);
        var owned = data.findLines(player.getUUID());
        var anchor = owned == null ? null : owned.controllerPos;
        if (!BlueprintDeviceScan.loaded(level, anchor) || !ControllerAccess.available(level, player, anchor)) {
            return status(id, Status.CONTROLLER_REQUIRED);
        }
        if (!current(owned, request.expectedLine())) return status(id, Status.STALE_LINE);
        var line = owned.active();
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);
        var blueprint = decoded.blueprint();
        if (blueprint.bindingCount() > WorkflowBlueprint.MAX_SCAN_BINDINGS
                || blueprint.nodes().stream().filter(WorkflowBlueprint.NodeSpec::handoff).count()
                + blueprint.edges().stream().filter(edge -> edge.role() == EdgeRole.FEEDBACK).count() > MAX_SPECIAL_BINDING_CHECKS) {
            return new Reply(id, Status.INCOMPLETE, null, true, List.of());
        }
        var oldDag = line.dag;
        var revision = line.graphRevision;
        DagGraph pausedGraph;
        try {
            pausedGraph = compiler.prepare(line.id, budget -> {
                var graph = blueprint.pausedGraph(line.profile, budget);
                budget.reserve(GraphWorkQueue.publicationUnits(graph));
                DagGraphCodec.checkBudget(graph);
                return graph;
            });
        } catch (DagGraph.CompileLimitExceeded | DagGraphCodec.StorageLimitExceeded limit) {
            return new Reply(id, Status.INCOMPLETE, null, true, List.of());
        } catch (IllegalArgumentException error) {
            return status(id, Status.INVALID_REQUIREMENTS);
        }
        List<Requirement> requirements;
        try {
            requirements = BlueprintWorldMatcher.requirementsFrom(blueprint).stream()
                    .map(requirement -> RegistrarBlueprint.pin(requirement, oldDag)).toList();
        } catch (IllegalArgumentException incompatible) {
            return status(id, Status.INVALID_REQUIREMENTS);
        }
        // Match the exact draft used by confirm(), including unused ports. Physical capability alone is insufficient.
        var nodesByDraft = new HashMap<RegistrarPorts, Set<Integer>>();
        for (var node : blueprint.nodes()) {
            nodesByDraft.computeIfAbsent(RegistrarPorts.fromGraph(node.ports()), ignored -> new HashSet<>()).add(node.id());
        }
        nodesByDraft.replaceAll((draft, ids) -> Set.copyOf(ids));
        var candidates = BlueprintDeviceScan.collect(player, anchor, line.profile.controllerRadius(), line.id, requirements, nodesByDraft);
        var plan = BlueprintWorldMatcher.match(requirements, candidates.candidates());
        boolean truncated = candidates.truncated() || plan.truncated();
        if (!plan.isComplete()) return new Reply(id, Status.INCOMPLETE, null, truncated, plan.slots());

        DagLineState pausedDag;
        try {
            pausedDag = compiler.prepare(line.id, budget -> {
                var candidate = prepare(pausedGraph, requirements, plan.slots(), candidates.identities(), oldDag, budget);
                budget.reserve(slotsWork(candidate, plan.slots()));
                RegistrarBlueprint.validate(ControllerAccess.graph(player, anchor), data, line, candidate);
                return candidate;
            });
        } catch (RegistrarRegistry.StorageLimitExceeded limit) {
            return status(id, Status.TRANSFER_LIMIT);
        } catch (IllegalArgumentException error) {
            return new Reply(id, Status.INVALID_REQUIREMENTS, null, truncated, plan.slots());
        }
        if (!bindingsReady(ControllerAccess.replacing(level, player.getUUID(), anchor, line), pausedDag)) {
            return new Reply(id, Status.INVALID_REQUIREMENTS, null, truncated, plan.slots());
        }
        if (owned.active() != line || line.dag != oldDag || !line.graphRevision.equals(revision)) {
            return status(id, Status.STALE_PREVIEW);
        }
        var token = UUID.randomUUID();
        var identities = new HashMap<BlockPos, Identity>();
        for (var slot : plan.slots()) {
            var pos = slot.placement().pos();
            identities.put(pos, candidates.identities().get(pos));
        }
        session.preview = new Preview(token, now, level.dimension(), anchor,
                new WeakReference<>(FactoryController.loaded(level, anchor)), new WeakReference<>(line),
                oldDag, revision, pausedGraph, requirements, plan.slots(), Map.copyOf(identities));
        return new Reply(id, Status.READY, token, truncated, plan.slots());
    }

    static Reply confirm(ServerPlayer player, ConfirmRequest request) {
        return confirm(player, request, GraphWorkQueue.Compiler.DIRECT);
    }

    private static Reply confirm(ServerPlayer player, ConfirmRequest request, GraphWorkQueue.Compiler compiler) {
        var id = request.requestId();
        int now = player.serverLevel().getServer().getTickCount();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.lastConfirm != null && now - session.lastConfirm < CONFIRM_INTERVAL) return status(id, Status.THROTTLED);
        session.lastConfirm = now;
        if (!request.valid()) return status(id, Status.INVALID_REQUIREMENTS);
        var preview = session.preview;
        if (preview == null || !preview.token().equals(request.token())) return status(id, Status.STALE_PREVIEW);
        session.preview = null;
        if (expired(preview.tick(), now)) return status(id, Status.STALE_PREVIEW);
        if (!ControllerAccess.canAct(player)) return status(id, Status.UNAUTHORIZED);
        var level = player.serverLevel();
        if (!level.dimension().equals(preview.dimension())) return status(id, Status.STALE_PREVIEW);
        var data = LiveLineData.get(level);
        var owned = data.findLines(player.getUUID());
        var anchor = owned == null ? null : owned.controllerPos;
        if (!BlueprintDeviceScan.loaded(level, anchor) || !ControllerAccess.available(level, player, anchor)) {
            return status(id, Status.CONTROLLER_REQUIRED);
        }
        if (!current(owned, request.expectedLine()) || owned.active() != preview.line().get()) return status(id, Status.STALE_LINE);
        var controller = preview.controller().get();
        if (controller == null || !preview.anchor().equals(anchor) || FactoryController.loaded(level, anchor) != controller) {
            return status(id, Status.STALE_PREVIEW);
        }
        var line = owned.active();
        if (!currentRevision(line, preview)) return status(id, Status.STALE_PREVIEW);
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);
        var scope = ControllerAccess.replacing(level, player.getUUID(), anchor, line);
        for (var slot : preview.slots()) {
            if (!BlueprintDeviceScan.stillMatches(player, scope, slot, preview.identities().get(slot.placement().pos()))) {
                return status(id, Status.DEVICE_CHANGED);
            }
        }
        DagLineState candidate;
        try {
            candidate = compiler.prepare(line.id, budget -> {
                var proposed = preview.pausedGraph();
                var compiled = DagGraph.compileCandidate(proposed.nodes(), proposed.edges(), proposed.ports(), proposed.policies(),
                        proposed.layout(), line.profile, budget);
                return prepare(compiled, preview.requirements(), preview.slots(), preview.identities(), line.dag, budget);
            });
        } catch (DagGraph.CompileLimitExceeded limit) {
            return new Reply(id, Status.INCOMPLETE, null, true, List.of());
        } catch (IllegalArgumentException invalid) {
            return status(id, Status.DEVICE_CHANGED);
        }
        if (!bindingsReady(scope, candidate)) return status(id, Status.DEVICE_CHANGED);
        if (owned.active() != line || !currentRevision(line, preview)) return status(id, Status.STALE_PREVIEW);
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);

        try {
            // Revalidate registry identities and publish the bindings and paused graph together.
            compiler.prepare(line.id, budget -> {
                budget.reserve(slotsWork(candidate, preview.slots()) + GraphWorkQueue.publicationUnits(candidate.graph)
                        + GraphWorkQueue.geometry(line.dag.graph));
                RegistrarBlueprint.apply(ControllerAccess.graph(player, anchor), data, line, candidate, controller,
                        preview.revision(), preview.identities(), budget::checkpoint);
                return null;
            });
        } catch (DagGraphCodec.StorageLimitExceeded | DagGraph.CompileLimitExceeded limit) {
            return new Reply(id, Status.INCOMPLETE, null, true, List.of());
        } catch (RegistrarRegistry.StorageLimitExceeded limit) {
            return status(id, Status.TRANSFER_LIMIT);
        } catch (IllegalArgumentException | DagGraphEditing.Refused changed) {
            return status(id, Status.DEVICE_CHANGED);
        }
        return status(id, Status.APPLIED);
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

    private static long slotsWork(DagLineState candidate, List<Slot> slots) {
        return GraphWorkQueue.geometry(candidate.graph) + 2L * slots.size();
    }

    private static DagLineState.Device device(Requirement requirement, int member, Slot slot, Map<BlockPos, Identity> identities,
                                              DagLineState.Device previous) {
        var placement = slot.placement();
        if (slot.id() != requirement.id() || slot.memberId() != member || slot.relay() != requirement.relay()
                || placement == null || !DagLineStore.validPosition(placement.pos()) || !placement.relativePorts().equals(requirement.ports())) {
            throw new IllegalArgumentException("Invalid device placement");
        }
        var identity = identities.get(placement.pos());
        var entity = identity == null ? null : identity.entity().get();
        if (entity == null || entity.isRemoved()) throw new IllegalArgumentException("Missing previewed device");
        if (previous != null && identity.deviceId().equals(previous.deviceId()) && previous.pos().equals(placement.pos())
                && previous.block().equals(placement.block()) && previous.frontFace() == placement.frontFace()
                && !previous.lost() && previous.shared() == identity.shared()) return previous;
        var roles = placement.faces();
        var in = roles.getOrDefault(Port.ITEM_INPUT, placement.frontFace());
        var out = roles.getOrDefault(Port.ITEM_OUTPUT, placement.frontFace());
        return new DagLineState.Device(placement.pos(), placement.block(), in, out,
                identity.deviceId(), placement.frontFace(), false, identity.shared());
    }

    private static boolean bindingsReady(ControllerAccess.ProbeScope scope, DagLineState dag) {
        for (int node : dag.graph.nodes()) {
            if (dag.graph.policy(node).handoff() && DagHandoffBuffer.eligibility(scope, dag, node) != BlockingReason.NONE) return false;
        }
        for (var edge : dag.graph.edges()) {
            if (edge.role() == EdgeRole.FEEDBACK && !LiveLineService.checkEdge(scope, dag, edge).runnable()) return false;
        }
        return true;
    }

    static boolean expired(int created, int now) { return now - created >= PREVIEW_TTL; }

    private static boolean currentRevision(Line line, Preview preview) {
        return line.dag == preview.oldDag() && line.graphRevision.equals(preview.revision());
    }

    private static boolean current(PlayerLines owned, String id) { return owned != null && owned.active().id.equals(id); }

    private static Reply status(UUID request, Status status) { return new Reply(request, status, null, false, List.of()); }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var session = SESSIONS.get(player);
            if (session != null) session.preview = null;
        }
    }
}
