package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagLegacyAdapter;
import dev.autoui.logistics.filter.FilterRule;
import dev.autoui.logistics.filter.ItemFilter;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.IntPredicate;

/** Server-thread commands for the versioned DAG protocol. */
final class DagLineService {
    private static final Map<ServerPlayer, Integer> READS = new WeakHashMap<>(), WRITES = new WeakHashMap<>();

    private DagLineService() {}

    static boolean allowsLegacy(Action action) {
        return switch (action) {
            case SYNC, PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE, START, STOP, TOGGLE_AUTO_RESUME, RECOVER -> true;
            default -> false;
        };
    }

    static Reply handle(ServerPlayer player, Request request) {
        if (request == null || request.op() == null) return empty("invalid");
        boolean read = request.op() == Op.READ;
        int now = player.serverLevel().getServer().getTickCount();
        var attempts = read ? READS : WRITES;
        var previous = attempts.get(player);
        if (previous != null && now - previous < (read ? 10 : 2)) return empty("throttled");
        attempts.put(player, now);
        return apply(player, request);
    }

    static void clearRequests(ServerPlayer player) {
        READS.remove(player);
        WRITES.remove(player);
    }

    static Reply apply(ServerPlayer player, Request request) {
        var data = LiveLineData.get(player.serverLevel());
        var owner = data.findLines(player.getUUID());
        var scope = ControllerAccess.graph(player, owner == null ? null : owner.controllerPos);
        if (scope == null) return empty("denied");
        if (owner == null) return empty("stale");
        var line = owner.active();
        if (!line.id.equals(request.expectedLine())) return empty("stale");
        if (request.op() == Op.READ) return snapshot(line, "ok");
        if (request.op() == Op.TOGGLE_LINE) {
            if (line.running || line.desiredRunning) line.stop();
            else if (!ControllerAccess.canStart(player, line)
                    || !(line.dag == null ? LiveLineService.start(line) : start(line))) return snapshot(line, "invalid");
            data.setDirty();
            return snapshot(line, "ok");
        }
        if (line.hasPendingItems()) return snapshot(line, "held");
        if (line.dag == null && (request.op() != Op.ADD_NODE || line.source != null || line.target != null
                || line.machine != null || line.relay != null || !line.filter.isAllowAll())
                || line.dag != null && line.dag.graph == null) return snapshot(line, "invalid");
        DagLineState candidate;
        try {
            candidate = edit(scope, player, line.dag, request);
        } catch (Refused refusal) {
            return snapshot(line, refusal.getMessage());
        } catch (IllegalArgumentException invalid) {
            String reason = invalid.getMessage();
            return snapshot(line, reason != null && reason.startsWith("Cycle rejected") ? "cycle"
                    : reason != null && reason.contains("exceeds limit") ? "limit" : "invalid");
        } catch (RuntimeException unusableDevice) {
            return snapshot(line, "unavailable");
        }
        if (candidate != line.dag) {
            line.stop();
            line.resetTransferHistory();
            line.dag = candidate;
            data.setDirty();
        }
        return snapshot(line, "ok");
    }

    static boolean start(Line line) {
        if (!line.dag.runnable()) return false;
        for (var transit : line.dag.transit.values()) {
            transit.state = "waiting";
            transit.moved = 0;
        }
        line.running = line.desiredRunning = true;
        return true;
    }

    private static DagLineState edit(ProbeScope scope, ServerPlayer player, DagLineState current, Request request) {
        var nodes = current == null ? new ArrayList<Integer>() : new ArrayList<>(current.graph.nodes());
        var edges = current == null ? new ArrayList<Edge>() : new ArrayList<>(current.graph.edges());
        var devices = current == null ? new HashMap<Integer, Device>() : new HashMap<>(current.devices);
        int a = request.a(), b = request.b(), acknowledge = -1;
        switch (request.op()) {
            case ADD_NODE -> {
                if (!addDevice(scope, player, nodes, devices)) return current;
            }
            case REMOVE_NODE -> {
                if (devices.remove(a) == null) throw new Refused("invalid");
                nodes.remove(Integer.valueOf(a));
                edges.removeIf(edge -> edge.from() == a || edge.to() == a);
                // Removing the relay node must not silently turn a gated edge into an open edge.
                edges.replaceAll(edge -> edge.relay() == a ? new Edge(edge.id(), edge.from(), edge.to(), edge.allow(),
                        false, DagGraph.NO_RELAY) : edge);
            }
            case ADD_EDGE -> {
                if (a == b && devices.containsKey(a)) throw new Refused("cycle");
                var from = devices.get(a);
                var to = devices.get(b);
                if (from == null || to == null || from.relay() || to.relay()) throw new Refused("invalid");
                requireAvailable(DagDeviceAccess.port(scope, from, true, devices).status());
                requireAvailable(DagDeviceAccess.port(scope, to, false, devices).status());
                int id = freeId(DagGraph.MAX_EDGES, next -> edges.stream().anyMatch(edge -> edge.id() == next));
                edges.add(new Edge(id, a, b, List.of(), true, DagGraph.NO_RELAY));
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
        if (current != null) {
            for (var edge : edges) {
                var before = current.transit.get(edge.id());
                if (before == null || before.fault == null || edge.id() == acknowledge) continue;
                var retained = next.edge(edge.id());
                retained.fault = before.fault;
                retained.lost = before.lost;
            }
        }
        return next;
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
            // Re-aiming at a bound device configures an independent output face without adding another node.
            if (!existing.getValue().block().equals(block)) throw new Refused("unavailable");
            device = new Device(pos, block, existing.getValue().input(), face);
        } else {
            device = new Device(pos, block, face, face);
        }
        if (device.relay()) {
            if (!DagDeviceAccess.isRelay(scope, device)) throw new Refused("unavailable");
            if (existing != null) return false;
        } else {
            requireAvailable(DagDeviceAccess.port(scope, device, true, devices).status());
        }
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

    private static Edge editEdge(ProbeScope scope, ServerPlayer player, Map<Integer, Device> devices,
                                 Edge edge, Op op, int value) {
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
                requireAvailable(scope.check(device.pos()));
                if (!DagDeviceAccess.isRelay(scope, device)) throw new Refused("unavailable");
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

    private static Reply empty(String diagnostic) { return new Reply(null, false, false, List.of(), List.of(), diagnostic); }

    private static Reply snapshot(Line line, String diagnostic) {
        if (line.dag == null) return legacySnapshot(line, diagnostic);
        var dag = line.dag;
        if (dag.graph == null) return new Reply(line.id, true, false, List.of(), List.of(), "invalid");
        var nodes = dag.graph.nodes().stream().map(id -> new NodeView(id, dag.devices.get(id).block().toString())).toList();
        var edges = dag.graph.edges().stream().map(edge -> {
            var transit = dag.transit.get(edge.id());
            String state = transit != null && transit.fault != null ? transit.fault
                    : transit != null && !transit.pending.isEmpty() ? "held"
                    : !line.running || !edge.enabled() ? "paused" : transit == null ? "waiting" : transit.state;
            int moved = line.running && transit != null ? transit.moved : 0;
            return new EdgeView(edge.id(), edge.from(), edge.to(), edge.allow(), edge.enabled(), edge.relay(), state, moved);
        }).toList();
        return new Reply(line.id, true, line.running, nodes, edges, diagnostic);
    }

    private static Reply legacySnapshot(Line line, String diagnostic) {
        var graph = DagLegacyAdapter.project(line.source != null, line.machine != null, line.target != null, switch (line.route) {
            case DIRECT -> DagLegacyAdapter.Route.DIRECT;
            case FURNACE -> DagLegacyAdapter.Route.VIA_MACHINE;
            case DISCONNECTED -> DagLegacyAdapter.Route.DISCONNECTED;
        });
        var nodes = graph.nodes().stream().map(id -> new NodeView(id, switch (id) {
            case DagLegacyAdapter.SOURCE_NODE -> "source";
            case DagLegacyAdapter.MACHINE_NODE -> "machine";
            default -> "target";
        })).toList();
        var filter = line.filter;
        var exact = filter.mode() == ItemFilter.Mode.WHITELIST
                && filter.rules().size() <= DagGraph.MAX_ALLOW
                && filter.rules().stream().allMatch(rule -> rule.kind() == FilterRule.Kind.ITEM
                && rule.target().length() <= DagGraph.MAX_ITEM_ID_LENGTH) ? filter.toRuleStrings() : List.<String>of();
        var edges = graph.edges().stream().map(edge -> {
            boolean feed = edge.to() == DagLegacyAdapter.MACHINE_NODE;
            Result result = feed ? line.feed.result : line.output.result;
            var state = !line.running ? "paused" : switch (result.status()) {
                case MOVED -> "running";
                case EMPTY -> "empty";
                case BLOCKED -> "blocked";
                case REJECTED -> "rejected";
                case HELD -> "held";
                case UNAVAILABLE -> "unavailable";
                default -> "waiting";
            };
            return new EdgeView(edge.id(), edge.from(), edge.to(), edge.from() == DagLegacyAdapter.SOURCE_NODE ? exact : List.of(),
                    true, edge.relay(), state, line.running ? result.moved() : 0);
        }).toList();
        return new Reply(line.id, false, line.running, nodes, edges, diagnostic);
    }

    static boolean recover(ServerPlayer player, LiveLineData data, Line line) {
        if (line.running || line.dag == null || data.find(player.getUUID()) != line || !LiveLineService.allowed(player)) return false;
        boolean recovered = false;
        for (var transit : line.dag.transit.values()) {
            if (drop(player, transit.pending)) {
                transit.pending = ItemStack.EMPTY;
                recovered = true;
            }
        }
        if (recovered) data.setDirty();
        return recovered;
    }

    static boolean drop(ServerPlayer player, ItemStack pending) {
        if (pending.isEmpty()) return false;
        var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), pending.copy());
        entity.setTarget(player.getUUID());
        return player.serverLevel().addFreshEntity(entity);
    }

    private static final class Refused extends RuntimeException {
        Refused(String diagnostic) { super(diagnostic); }
    }
}
