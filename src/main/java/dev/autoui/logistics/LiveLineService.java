package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.IntPredicate;

/** The server-thread lifecycle for an item's graph and its run intent. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineService {
    private static final int MAX_RANGE_SQUARED = 128 * 128;
    private static final Map<ServerPlayer, Integer> WRITES = new WeakHashMap<>(), SYNCS = new WeakHashMap<>(),
            GRAPH_WRITES = new WeakHashMap<>(), GRAPH_READS = new WeakHashMap<>();

    private LiveLineService() {}

    static boolean inRange(BlockPos a, BlockPos b) { return a.distSqr(b) <= MAX_RANGE_SQUARED; }

    public static boolean allowed(ServerPlayer player) {
        return ControllerAccess.denial(player, ControllerAccess.position(player)) == null;
    }

    static boolean acceptRequest(ServerPlayer player, boolean sync) {
        if (!supportsSnapshot(player) || !admit(player, sync ? SYNCS : WRITES, sync ? 10 : 2)) return false;
        var anchor = ControllerAccess.position(player);
        var denial = ControllerAccess.denial(player, anchor);
        if (denial == null) return true;
        if (!sync) feedback(player, denial);
        var reason = ControllerAccess.canAct(player) ? BlockingReason.CONTROLLER_REQUIRED : BlockingReason.UNAUTHORIZED;
        PacketDistributor.sendToPlayer(player, Snapshot.empty(reason, anchor));
        return false;
    }

    private static boolean supportsSnapshot(ServerPlayer player) {
        return player.connection != null && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id());
    }

    private static boolean admit(ServerPlayer player, Map<ServerPlayer, Integer> attempts, int interval) {
        int tick = player.serverLevel().getServer().getTickCount();
        var last = attempts.get(player);
        if (last != null && tick - last < interval) return false;
        attempts.put(player, tick);
        return true;
    }

    static void handle(ServerPlayer player, Action action, String expectedLine) {
        if (!acceptRequest(player, action == Action.SYNC)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        var line = owned.active();
        if (action != Action.SYNC && !line.id.equals(expectedLine)) {
            feedback(player, "line_changed");
            sendSnapshot(player, owned);
            return;
        }
        switch (action) {
            case SYNC -> { }
            case PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE -> feedback(player, manageLine(data, owned, action));
            case START -> {
                var ready = start(ControllerAccess.graph(player, owned.controllerPos), data, line);
                if (!ready.runnable()) player.displayClientMessage(Component.translatable("autoui.dag.status." + ready.diagnostic()), true);
            }
            case STOP -> stop(data, line);
            case TOGGLE_AUTO_RESUME -> feedback(player, toggleAutoResume(player, data, expectedLine));
            case RECOVER -> {
                if (!line.running && line.hasPendingItems()) {
                    recover(player, data, line);
                    feedback(player, line.hasPendingItems() ? "recovery_failed" : "recovered");
                }
            }
        }
        sendSnapshot(player, owned);
    }

    static void handleRename(ServerPlayer player, String expectedLine, String name) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        feedback(player, renameLine(data, owned, expectedLine, name));
        sendSnapshot(player, owned);
    }

    static String renameLine(LiveLineData data, PlayerLines owned, String expectedLine, String name) {
        var line = owned.active();
        if (!line.id.equals(expectedLine)) return "line_changed";
        var clean = LineSelection.cleanName(name);
        if (clean.isEmpty()) return "line_name_empty";
        if (!line.name.equals(clean)) {
            line.name = clean;
            data.setDirty();
        }
        return null;
    }

    static void handleSelect(ServerPlayer player, String lineId) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        feedback(player, selectLine(data, owned, lineId));
        sendSnapshot(player, owned);
    }

    static String selectLine(LiveLineData data, PlayerLines owned, String lineId) {
        if (owned.active().id.equals(lineId)) return null;
        if (!owned.select(lineId)) return "line_changed";
        owned.active().telemetry.reset();
        data.setDirty();
        return null;
    }

    static String manageLine(LiveLineData data, PlayerLines owned, Action action) {
        return switch (action) {
            case PREV_LINE, NEXT_LINE -> {
                if (owned.size() > 1) {
                    owned.selectRelative(action == Action.PREV_LINE ? -1 : 1);
                    owned.active().telemetry.reset();
                    data.setDirty();
                }
                yield null;
            }
            case CREATE_LINE -> {
                if (!owned.create()) yield "line_full";
                data.setDirty();
                yield "line_created";
            }
            case DELETE_LINE -> {
                var line = owned.active();
                if (owned.size() <= 1) yield "line_last";
                if (line.running || line.media.hasRunning()) yield "line_running";
                if (line.hasPendingItems()) yield "pending";
                owned.deleteActive();
                owned.active().telemetry.reset();
                data.setDirty();
                yield "line_deleted";
            }
            default -> throw new IllegalArgumentException("Not a line management action: " + action);
        };
    }

    static String toggleAutoResume(ServerPlayer player, LiveLineData data, String expectedLine) {
        var owned = data.findLines(player.getUUID());
        if (owned == null || !owned.active().id.equals(expectedLine)) return "line_changed";
        var line = owned.active();
        if (!line.autoResume && !ControllerAccess.available(player.serverLevel(), player, owned.controllerPos)) {
            return "controller_required";
        }
        line.autoResume = !line.autoResume;
        if (!line.autoResume) {
            line.desiredRunning = line.running;
            line.media.keepOnlyActiveIntent();
        }
        data.setDirty();
        return null;
    }

    record Readiness(BlockingReason reason, int node, int edge) {
        private static final Readiness READY = new Readiness(BlockingReason.NONE, -1, -1);

        Readiness(BlockingReason reason) { this(reason, -1, -1); }
        boolean runnable() { return reason == BlockingReason.NONE; }

        String diagnostic() {
            return switch (reason) {
                case NONE -> "ok";
                case CONTROLLER_REQUIRED -> "controller_required";
                case UNAUTHORIZED, INACCESSIBLE -> "denied";
                case UNLOADED, MISSING -> "unavailable";
                case EMPTY_GRAPH, INVALID_GRAPH, NO_ENABLED_EDGE, EDGE_FAULT -> "invalid";
            };
        }
    }

    static Readiness readiness(ProbeScope scope, Line line) {
        if (scope == null || line.autoResume && !scope.anchored() || scope.anchored() && !scope.anchorAvailable()) {
            return new Readiness(BlockingReason.CONTROLLER_REQUIRED);
        }
        var dag = line.dag;
        if (!dag.valid()) return new Readiness(BlockingReason.INVALID_GRAPH);
        if (dag.ordered.isEmpty()) return new Readiness(BlockingReason.EMPTY_GRAPH);
        Readiness first = null;
        for (var edge : dag.ordered) {
            if (!edge.enabled()) continue;
            var transit = dag.transit.get(edge.id());
            var result = transit != null && transit.fault != null ? new Readiness(BlockingReason.EDGE_FAULT, -1, edge.id())
                    : checkEdge(scope, dag.devices, edge);
            if (result.runnable()) return result;
            if (first == null) first = result;
        }
        return first == null ? new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id()) : first;
    }

    private static Readiness checkEdge(ProbeScope scope, Map<Integer, Device> devices, Edge edge) {
        int node = edge.from();
        try {
            var from = DagDeviceAccess.port(scope, devices.get(node), true, devices);
            if (from.status() != Availability.AVAILABLE) return blocked(from.status(), node, edge.id());
            node = edge.to();
            var to = DagDeviceAccess.port(scope, devices.get(node), false, devices);
            if (to.status() != Availability.AVAILABLE) return blocked(to.status(), node, edge.id());
            if (from.handler() == to.handler()) return blocked(Availability.INACCESSIBLE, node, edge.id());
            if (edge.relay() != DagGraph.NO_RELAY) {
                // A relay may be unpowered when a line starts. Only inaccessible or missing relays block readiness.
                node = edge.relay();
                var status = DagDeviceAccess.relayAvailability(scope, devices.get(node));
                if (status != Availability.AVAILABLE) return blocked(status, node, edge.id());
            }
        } catch (RuntimeException unusableCapability) {
            return blocked(Availability.MISSING, node, edge.id());
        }
        return Readiness.READY;
    }

    private static Readiness blocked(Availability status, int node, int edge) {
        var reason = switch (status) {
            case UNLOADED -> BlockingReason.UNLOADED;
            case INACCESSIBLE -> BlockingReason.INACCESSIBLE;
            default -> BlockingReason.MISSING;
        };
        return new Readiness(reason, node, edge);
    }

    static Readiness start(ProbeScope scope, LiveLineData data, Line line) {
        var ready = readiness(scope, line);
        if (!ready.runnable() || line.running) return ready;
        resetMoves(line);
        line.running = line.desiredRunning = true;
        if (line.autoResume) data.setDirty();
        return ready;
    }

    static void stop(LiveLineData data, Line line) {
        if (line.autoResume && line.desiredRunning) data.setDirty();
        line.running = line.desiredRunning = false;
        resetMoves(line);
    }

    private static void resetMoves(Line line) {
        for (var transit : line.dag.transit.values()) {
            transit.state = "waiting";
            transit.moved = 0;
        }
    }

    static void pause(LiveLineData data, PlayerLines owned, boolean keepResume) {
        for (var line : owned.all()) {
            if (keepResume && line.autoResume) continue;
            stop(data, line);
            if (line.autoResume && line.media.hasResumeIntent()) data.setDirty();
            line.media.pauseAll();
            line.releaseTiming();
        }
    }

    static void replaceGraph(LiveLineData data, Line line, DagLineState candidate) {
        publishGraph(data, line, candidate);
        line.media.pauseAll();
    }

    private static void publishGraph(LiveLineData data, Line line, DagLineState candidate) {
        Objects.requireNonNull(candidate);
        if (!candidate.valid() || candidate.pendingCount() > 0 || line.hasPendingItems()) {
            throw new IllegalArgumentException("Graph replacement would discard invalid or held state");
        }
        stop(data, line);
        line.dag = candidate;
        line.telemetry.reset();
        line.releaseTiming();
        data.setDirty();
    }

    static boolean recover(ServerPlayer player, LiveLineData data, Line line) {
        var owned = data.findLines(player.getUUID());
        if (line.running || owned == null || owned.active() != line || ControllerAccess.graph(player, owned.controllerPos) == null) {
            return false;
        }
        boolean recovered = false;
        for (var transit : line.dag.transit.values()) {
            if (transit.pending.isEmpty()) continue;
            var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), transit.pending.copy());
            entity.setTarget(player.getUUID());
            if (player.serverLevel().addFreshEntity(entity)) {
                transit.pending = ItemStack.EMPTY;
                recovered = true;
            }
        }
        if (recovered) {
            stop(data, line);
            data.setDirty();
        }
        return recovered;
    }

    static Reply handleGraph(ServerPlayer player, Request request) {
        if (request == null || !request.valid()) return emptyReply("invalid");
        boolean read = request.op() == Op.READ;
        if (!admit(player, read ? GRAPH_READS : GRAPH_WRITES, read ? 10 : 2)) return emptyReply("throttled");
        return applyGraph(player, request);
    }

    static Reply applyGraph(ServerPlayer player, Request request) {
        if (request == null || !request.valid()) return emptyReply("invalid");
        var data = LiveLineData.get(player.serverLevel());
        var owner = data.findLines(player.getUUID());
        var scope = ControllerAccess.graph(player, owner == null ? null : owner.controllerPos);
        if (scope == null) return emptyReply("denied");
        if (owner == null || !owner.active().id.equals(request.expectedLine())) return emptyReply("stale");
        var line = owner.active();
        if (request.op() == Op.READ) return reply(line, line.dag.valid() ? "ok" : "invalid");
        if (request.op() == Op.TOGGLE_LINE) {
            if (line.running || line.desiredRunning) stop(data, line);
            else return reply(line, start(scope, data, line).diagnostic());
            return reply(line, "ok");
        }
        if (line.hasPendingItems()) return reply(line, "held");
        if (!line.dag.valid()) return reply(line, "invalid");
        DagLineState candidate;
        try {
            candidate = editGraph(scope, player, line.dag, request);
        } catch (Refused refusal) {
            return reply(line, refusal.getMessage());
        } catch (IllegalArgumentException invalid) {
            String reason = invalid.getMessage();
            return reply(line, reason != null && reason.startsWith("Cycle rejected") ? "cycle"
                    : reason != null && reason.contains("exceeds limit") ? "limit" : "invalid");
        } catch (RuntimeException unusableDevice) {
            return reply(line, "unavailable");
        }
        if (candidate != line.dag) publishGraph(data, line, candidate);
        return reply(line, "ok");
    }

    private static DagLineState editGraph(ProbeScope scope, ServerPlayer player, DagLineState current, Request request) {
        var nodes = new ArrayList<>(current.graph.nodes());
        var edges = new ArrayList<>(current.graph.edges());
        var devices = new HashMap<>(current.devices);
        int a = request.a(), b = request.b(), acknowledge = -1;
        switch (request.op()) {
            case ADD_NODE -> {
                if (!addDevice(scope, player, nodes, devices)) return current;
            }
            case REMOVE_NODE -> {
                if (devices.remove(a) == null) throw new Refused("invalid");
                nodes.remove(Integer.valueOf(a));
                edges.removeIf(edge -> edge.from() == a || edge.to() == a);
                // Never make an enabled edge ungated by deleting a relay.
                edges.replaceAll(edge -> edge.relay() == a ? new Edge(edge.id(), edge.from(), edge.to(), edge.allow(),
                        false, DagGraph.NO_RELAY) : edge);
            }
            case ADD_EDGE -> {
                if (a == b && devices.containsKey(a)) throw new Refused("cycle");
                int id = freeId(DagGraph.MAX_EDGES, next -> edges.stream().anyMatch(edge -> edge.id() == next));
                edges.add(checkedEdge(scope, devices, id, a, b));
            }
            case QUICK_CONNECT -> {
                if (nodes.size() != 3 || !edges.isEmpty()) throw new Refused("invalid");
                var ids = nodes.stream().sorted().toList();
                edges.add(checkedEdge(scope, devices, 0, ids.get(0), ids.get(1)));
                edges.add(checkedEdge(scope, devices, 1, ids.get(1), ids.get(2)));
            }
            default -> {
                var edge = edges.stream().filter(value -> value.id() == a).findFirst().orElseThrow(() -> new Refused("invalid"));
                if (request.op() == Op.REMOVE_EDGE) edges.remove(edge);
                else {
                    var after = editEdge(scope, player, devices, edge, request.op(), b);
                    if (after.equals(edge)) return current;
                    if (request.op() == Op.TOGGLE_EDGE && after.enabled()) acknowledge = a;
                    edges.set(edges.indexOf(edge), after);
                }
            }
        }
        var next = new DagLineState(new DagGraph(nodes, edges), devices);
        for (var edge : edges) {
            var before = current.transit.get(edge.id());
            if (before == null || before.fault == null || edge.id() == acknowledge) continue;
            var retained = next.edge(edge.id());
            retained.fault = before.fault;
            retained.lost = before.lost;
        }
        return next;
    }

    private static Edge checkedEdge(ProbeScope scope, Map<Integer, Device> devices, int id, int a, int b) {
        var from = devices.get(a);
        var to = devices.get(b);
        if (from == null || to == null || from.relay() || to.relay() || !inRange(from.pos(), to.pos())) {
            throw new Refused("invalid");
        }
        var edge = new Edge(id, a, b, List.of(), true, DagGraph.NO_RELAY);
        var ready = checkEdge(scope, devices, edge);
        if (!ready.runnable()) throw new Refused(ready.diagnostic());
        return edge;
    }

    private static boolean addDevice(ProbeScope scope, ServerPlayer player, List<Integer> nodes, Map<Integer, Device> devices) {
        var hit = DagDeviceAccess.pick(player);
        if (hit == null) throw new Refused("unavailable");
        var pos = hit.getBlockPos();
        requireAvailable(DagDeviceAccess.access(scope, pos, devices));
        var block = BuiltInRegistries.BLOCK.getKey(scope.level().getBlockState(pos).getBlock());
        var face = hit.getDirection();
        var existing = devices.entrySet().stream().filter(entry -> entry.getValue().pos().equals(pos)).findFirst().orElse(null);
        var entity = scope.level().getBlockEntity(pos);
        Device device;
        if (entity instanceof AbstractFurnaceBlockEntity) {
            if (face != Direction.UP && face != Direction.DOWN) throw new Refused("unavailable");
            device = new Device(pos, block, Direction.UP, Direction.DOWN);
        } else if (existing != null) {
            if (!existing.getValue().block().equals(block)) throw new Refused("unavailable");
            // Re-aiming configures the output face without duplicating a node.
            device = new Device(pos, block, existing.getValue().input(), face);
        } else {
            device = new Device(pos, block, face, face);
        }
        if (device.relay()) requireAvailable(DagDeviceAccess.relayAvailability(scope, device));
        else requireAvailable(DagDeviceAccess.port(scope, device, true, devices).status());
        if (existing != null) {
            if (existing.getValue().equals(device)) return false;
            devices.put(existing.getKey(), device);
        } else {
            int id = freeId(DagGraph.MAX_NODES, devices::containsKey);
            devices.put(id, device);
            nodes.add(id);
        }
        return true;
    }

    private static Edge editEdge(ProbeScope scope, ServerPlayer player, Map<Integer, Device> devices, Edge edge, Op op, int value) {
        var allow = edge.allow();
        boolean enabled = edge.enabled();
        int relay = edge.relay();
        switch (op) {
            case SET_HELD -> {
                var held = player.getMainHandItem();
                if (held.isEmpty()) throw new Refused("hold_item");
                String item = BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
                if (!allow.contains(item)) {
                    allow = new ArrayList<>(allow);
                    allow.add(item);
                }
            }
            case CLEAR_FILTER -> allow = List.of();
            case TOGGLE_EDGE -> enabled = !enabled;
            case BIND_RELAY -> {
                var device = devices.get(value);
                if (device == null || !device.relay()) throw new Refused("invalid");
                requireAvailable(DagDeviceAccess.relayAvailability(scope, device));
                relay = value;
            }
            case CLEAR_RELAY -> relay = DagGraph.NO_RELAY;
            default -> throw new Refused("invalid");
        }
        return new Edge(edge.id(), edge.from(), edge.to(), allow, enabled, relay);
    }

    private static int freeId(int max, IntPredicate used) {
        for (int id = 0; id < max; id++) if (!used.test(id)) return id;
        throw new Refused("limit");
    }

    private static void requireAvailable(Availability status) {
        if (status != Availability.AVAILABLE) throw new Refused(DagDeviceAccess.diagnostic(status));
    }

    static void sendSnapshot(ServerPlayer player, PlayerLines owned) {
        if (supportsSnapshot(player)) PacketDistributor.sendToPlayer(player, snapshot(player, owned));
    }

    static Snapshot snapshot(ServerPlayer player, PlayerLines owned) {
        var line = owned.active();
        var level = player.serverLevel();
        var anchor = owned.controllerPos;
        var scope = ControllerAccess.graph(player, anchor);
        var ready = readiness(scope, line);
        long now = level.getGameTime();
        if (ControllerAccess.denial(player, anchor) == null) {
            var mediaScope = line.autoResume ? ControllerAccess.anchored(level, player, anchor) : ControllerAccess.player(level, player);
            MediaLinkService.inspectPaused(mediaScope, line.media);
        }
        return new Snapshot(owned.selection(), line.running, ready.runnable(), ready.reason(), ready.node(), ready.edge(),
                nodes(line), edges(line), line.pendingCount(), line.telemetry.snapshot(now), owned.overview(now),
                line.media.snapshot(now), anchor, ControllerAccess.available(level, player, anchor), line.autoResume,
                line.autoResume && line.desiredRunning && !line.running);
    }

    private static Reply emptyReply(String diagnostic) { return new Reply(null, false, List.of(), List.of(), diagnostic); }

    private static Reply reply(Line line, String diagnostic) {
        return new Reply(line.id, line.running, nodes(line), edges(line), diagnostic);
    }

    private static List<NodeView> nodes(Line line) {
        return line.dag.graph.nodes().stream().map(id -> {
            var device = line.dag.devices.get(id);
            return new NodeView(id, device.block().toString(), device.pos(), device.block(), device.input(), device.output());
        }).toList();
    }

    private static List<EdgeView> edges(Line line) {
        return line.dag.graph.edges().stream().map(edge -> {
            var transit = line.dag.transit.get(edge.id());
            String state = transit != null && transit.fault != null ? transit.fault
                    : transit != null && !transit.pending.isEmpty() ? "held"
                    : !line.running || !edge.enabled() ? "paused" : transit == null ? "waiting" : transit.state;
            int moved = line.running && transit != null ? transit.moved : 0;
            return new EdgeView(edge.id(), edge.from(), edge.to(), edge.allow(), edge.enabled(), edge.relay(), state, moved);
        }).toList();
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) ControllerLifecycle.leave(player.serverLevel(), player, true);
    }

    static void clearRequests(ServerPlayer player) {
        WRITES.remove(player);
        SYNCS.remove(player);
        GRAPH_WRITES.remove(player);
        GRAPH_READS.remove(player);
    }

    static void feedback(ServerPlayer player, String key) {
        if (key != null) player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }

    private static final class Refused extends RuntimeException {
        Refused(String diagnostic) { super(diagnostic); }
    }
}
