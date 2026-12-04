package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarRegistry.Ref;
import dev.autoui.logistics.registry.RegistrarScope;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/** References are projected from the actual graph slots, including after promotion of a primary. */
final class RegistrarGraphEdits {
    private RegistrarGraphEdits() {}

    record Slot(int node, int member) {}

    static void forEach(DagLineState dag, BiConsumer<Slot, DagLineState.Device> visitor) {
        for (int node : dag.graph.nodes()) {
            for (int member : dag.memberIds(node)) visitor.accept(new Slot(node, member), dag.device(node, member));
        }
    }

    static boolean matches(Device registered, DagLineState.Device binding) {
        return registered != null && binding != null && registered.id().equals(binding.deviceId())
                && registered.pos().equals(binding.pos()) && registered.front() == binding.frontFace()
                && registered.block().equals(binding.block()) && registered.lost() == binding.lost()
                && registered.shared() == binding.shared();
    }

    static boolean usableIn(Device device, Line line) { return device.shared() || device.scope().equals(line.id); }

    static Map<UUID, List<Ref>> refs(PlayerLines owner) {
        var refs = new HashMap<UUID, List<Ref>>();
        for (var line : owner.all()) {
            var scope = owner.registrar.scope(line.id);
            forEach(line.dag, (slot, binding) -> {
                var device = owner.registrar.device(binding.deviceId());
                if (!matches(device, binding) || !usableIn(device, line)) return;
                var array = scope.atNode(slot.node());
                refs.computeIfAbsent(device.id(), id -> new ArrayList<>()).add(
                        new Ref(line.id, slot.node(), slot.member(), array == null ? -1 : array.id()));
            });
        }
        return refs;
    }

    static boolean savedBindingsValid(LiveLineData data, PlayerLines owner, Line line) {
        var valid = new boolean[] {true};
        var ids = new HashSet<UUID>();
        forEach(line.dag, (slot, binding) -> {
            if (binding.deviceId() == null) {
                if (data.registrar.at(binding.pos()) != null) valid[0] = false;
                return;
            }
            var registered = owner.registrar.device(binding.deviceId());
            if (!ids.add(binding.deviceId()) || !matches(registered, binding) || !usableIn(registered, line)) valid[0] = false;
        });
        return valid[0];
    }

    static Slot find(DagLineState dag, UUID id) {
        for (int node : dag.graph.nodes()) {
            for (int member : dag.memberIds(node)) {
                if (id.equals(dag.device(node, member).deviceId())) return new Slot(node, member);
            }
        }
        return null;
    }

    static void projectLoss(PlayerLines owner, Device before) {
        for (var line : owner.all()) {
            var slot = find(line.dag, before.id());
            if (slot == null || !matches(before, line.dag.device(slot.node(), slot.member()))) continue;
            line.dag.markLost(slot.node(), slot.member());
            line.graphRevision = UUID.randomUUID();
        }
    }

    static boolean retainsRegisteredSlots(DagLineState current, DagLineState next) {
        for (int node : current.graph.nodes()) {
            for (int member : current.memberIds(node)) {
                var binding = current.device(node, member);
                if (binding.deviceId() != null && !binding.equals(next.device(node, member))) return false;
            }
        }
        return true;
    }

    static final class Rejected extends IllegalArgumentException {
        Rejected(String key) { super(key); }
    }

    static final class Batch {
        private final PlayerLines owner;
        private final Map<Line, Line> prepared = new LinkedHashMap<>();
        private final Map<ArrayKey, ArrayMove> arrays = new LinkedHashMap<>();

        private record ArrayKey(RegistrarScope scope, int id) {}
        private record ArrayMove(int node, ResourceLocation block) {}

        Batch(PlayerLines owner) { this.owner = owner; }

        void update(Device before, Device after) {
            if (before.pos().equals(after.pos()) && before.front() == after.front() && before.lost() == after.lost()) return;
            for (var line : owner.all()) {
                var slot = find(line.dag, before.id());
                if (slot == null) continue;
                requireMatch(line, slot, before);
                sync(stage(line), slot, after);
            }
        }

        void attach(Line line, int arrayId, Device device, boolean moveExisting) {
            if (!usableIn(device, line)) throw new Rejected("denied");
            var scope = owner.registrar.scope(line.id);
            var array = arrayId == -1 ? null : scope.array(arrayId);
            if (arrayId != -1 && array == null) throw new Rejected("stale");
            if (array != null && array.block() != null && !array.block().equals(device.block())) {
                throw new Rejected("type_mismatch");
            }
            var work = stage(line);
            var current = find(work.dag, device.id());
            if (current != null) {
                requireMatch(work, current, device);
                if (arrayId == -1 || current.node() == array.node()) return;
                if (!moveExisting) throw new Rejected("occupied");
                if (current.member() == 0 && work.dag.memberIds(current.node()).length == 1) {
                    if (array.node() == -1) {
                        var prior = scope.atNode(current.node());
                        if (prior != null) arrays.put(new ArrayKey(scope, prior.id()), new ArrayMove(-1, prior.block()));
                        arrays.put(new ArrayKey(scope, array.id()), new ArrayMove(current.node(), device.block()));
                        return;
                    }
                    int previous = current.node();
                    if (!work.dag.ports.getOrDefault(previous, List.of()).isEmpty()
                            || work.dag.graph.position(previous) != null || work.dag.graph.policy(previous).handoff()
                            || work.dag.graph.edges().stream().anyMatch(edge ->
                            edge.from() == previous || edge.to() == previous || edge.relay() == previous)) {
                        throw new Rejected("occupied");
                    }
                }
                detach(line, device);
            }
            final int node, member;
            if (array == null || array.node() == -1) {
                node = newNode(work);
                member = 0;
                if (array != null) arrays.put(new ArrayKey(scope, array.id()), new ArrayMove(node, device.block()));
            } else {
                node = array.node();
                var primary = work.dag.devices.get(node);
                if (primary == null || primary.deviceId() == null) throw new Rejected("stale");
                if (!primary.block().equals(device.block())) throw new Rejected("type_mismatch");
                member = newMember(work, node);
            }
            sync(work, new Slot(node, member), device);
        }

        void detach(Line line, Device device) {
            var work = stage(line);
            var slot = find(work.dag, device.id());
            if (slot == null) throw new Rejected("stale");
            requireMatch(work, slot, device);
            RegistrarGraph.remove(work, slot.node(), slot.member());
            if (work.dag.devices.get(slot.node()) == null) {
                var scope = owner.registrar.scope(line.id);
                var array = scope.atNode(slot.node());
                if (array != null) arrays.put(new ArrayKey(scope, array.id()), new ArrayMove(-1, array.block()));
            }
        }

        void unregister(Device device) {
            for (var line : owner.all()) {
                if (find(line.dag, device.id()) != null) detach(line, device);
            }
        }

        void port(Line line, int node, MediaType media, int face) {
            RegistrarGraph.port(stage(line), node, media, face);
        }

        boolean commit() {
            boolean changed = !arrays.isEmpty();
            for (var entry : prepared.entrySet()) {
                var line = entry.getKey();
                var next = entry.getValue().dag;
                if (line.dag != next) {
                    line.installGraph(next);
                    changed = true;
                }
            }
            arrays.forEach((key, move) -> key.scope().bindArray(key.id(), move.node(), move.block()));
            return changed;
        }

        private Line stage(Line line) {
            if (line == null || !line.dag.valid()) throw new Rejected("invalid");
            return prepared.computeIfAbsent(line, Line::detached);
        }

        private static void requireMatch(Line line, Slot slot, Device device) {
            if (!usableIn(device, line) || !matches(device, line.dag.device(slot.node(), slot.member()))) {
                throw new Rejected("stale");
            }
        }

        private static void sync(Line line, Slot slot, Device device) {
            RegistrarGraph.sync(line, slot.node(), slot.member(), device.id(), device.pos(), device.block(),
                    device.front(), device.lost(), device.shared());
        }

        private static int newNode(Line line) {
            if (line.dag.devices.size() < line.profile.maxNodes()) {
                for (int i = 0; i < DagGraph.MAX_NODES; i++) {
                    if (!line.dag.devices.containsKey(i)) return i;
                }
            }
            throw new Rejected("limit");
        }

        private static int newMember(Line line, int node) {
            if (line.dag.memberIds(node).length < line.profile.maxParallelMembersPerNode()) {
                for (int i = 1; i <= NodePolicy.MAX_MEMBER_ID; i++) {
                    if (line.dag.device(node, i) == null) return i;
                }
            }
            throw new Rejected("limit");
        }
    }
}
