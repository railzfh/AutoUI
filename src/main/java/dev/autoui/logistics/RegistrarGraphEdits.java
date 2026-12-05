package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarRegistry.Ref;
import dev.autoui.logistics.registry.RegistrarScope;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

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

    static List<Ref> refs(PlayerLines owner, Device device) {
        var refs = new ArrayList<Ref>();
        for (var line : owner.all()) {
            var slot = find(line.dag, device.id());
            if (slot == null || !matches(device, line.dag.device(slot.node(), slot.member())) || !usableIn(device, line)) continue;
            var array = owner.registrar.scope(line.id).atNode(slot.node());
            refs.add(new Ref(line.id, slot.node(), slot.member(), array == null ? -1 : array.id()));
        }
        return refs;
    }

    static boolean savedBindingsValid(PlayerLines owner, Line line) {
        var valid = new boolean[] {true};
        var ids = new HashSet<UUID>();
        forEach(line.dag, (slot, binding) -> {
            if (binding.deviceId() == null) {
                if (owner.registrar.at(binding.pos()) != null) valid[0] = false;
                return;
            }
            var registered = owner.registrar.device(binding.deviceId());
            if (!ids.add(binding.deviceId()) || !matches(registered, binding) || !usableIn(registered, line)
                    || !registered.ports(line.id).equals(modes(line.dag, slot.node()))) valid[0] = false;
        });
        return valid[0];
    }

    static Slot find(DagLineState dag, UUID id) {
        return dag.registeredSlot(id);
    }

    static boolean projectLoss(PlayerLines owner, Device before) {
        boolean referenced = false;
        for (var line : owner.all()) {
            var slot = find(line.dag, before.id());
            if (slot == null || !matches(before, line.dag.device(slot.node(), slot.member()))) continue;
            line.markLost(slot.node(), slot.member());
            referenced = true;
        }
        return referenced;
    }

    static void dropUnreferencedLosses(PlayerLines owner) {
        var references = refs(owner);
        for (var device : List.copyOf(owner.registrar.devices())) {
            if (device.lost() && !references.containsKey(device.id())) owner.registrar.remove(device.id());
        }
    }

    static RegistrarPorts modes(DagLineState dag, int node) {
        return RegistrarPorts.fromGraph(dag.ports.getOrDefault(node, List.of()));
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
        private final GraphWorkQueue.Compiler compiler;
        private final CompileBudget graphBudget = CompileBudget.candidate();
        private final Line selection;
        private final long registryRevision;
        private final Map<Line, Base> base = new LinkedHashMap<>();
        private final Map<Line, Line> prepared = new LinkedHashMap<>();
        private final Map<ArrayKey, ArrayMove> arrays = new LinkedHashMap<>();
        private final Map<UUID, Device> devices = new LinkedHashMap<>();

        private record Base(DagLineState dag, UUID revision) {}
        private record ArrayKey(RegistrarScope scope, int id) {}
        private record ArrayMove(RegistrarScope.Array original, int node, ResourceLocation block) {}

        Batch(PlayerLines owner) {
            this(owner, GraphWorkQueue.Compiler.DIRECT);
        }

        Batch(PlayerLines owner, GraphWorkQueue.Compiler compiler) {
            this.owner = owner;
            this.compiler = compiler;
            selection = owner.active();
            registryRevision = owner.registrar.revision();
            for (var line : owner.all()) base.put(line, new Base(line.dag, line.graphRevision));
        }

        void update(Device before, Device after) {
            put(after);
            boolean rehome = !before.scope().equals(after.scope());
            if (!rehome && before.pos().equals(after.pos()) && before.front() == after.front() && before.lost() == after.lost()) return;
            for (var line : owner.all()) {
                var slot = find(line.dag, before.id());
                if (slot == null) continue;
                requireMatch(line, slot, before);
                if (!rehome) sync(stage(line), slot, after);
                else if (usableIn(after, line)) reassign(stage(line), slot, after);
                else {
                    var tags = before.tags().getOrDefault(line.id, List.of());
                    var tombstone = new Device(UUID.randomUUID(), line.id, before.pos(), before.front(), before.block(), true,
                            tags.isEmpty() ? Map.of() : Map.of(line.id, tags)).withPorts(line.id, modes(line.dag, slot.node()));
                    put(tombstone);
                    reassign(stage(line), slot, tombstone);
                }
            }
        }

        void put(Device next) {
            devices.put(next.id(), next);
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
                        if (prior != null) moveArray(scope, prior, -1, prior.block());
                        moveArray(scope, array, current.node(), device.block());
                        return;
                    }
                    int previous = current.node();
                    if (!work.dag.ports.getOrDefault(previous, List.of()).isEmpty()
                            || work.dag.graph.position(previous) != null || work.dag.graph.policy(previous).handoff()
                            || !work.dag.incidentEdges(previous).isEmpty()
                            || work.dag.graph.edges().stream().anyMatch(edge -> edge.relay() == previous)) {
                        throw new Rejected("occupied");
                    }
                }
                detach(line, device);
            }
            final int node, member;
            // The built-in redstone gate has no transport sockets. Discard stale pre-release drafts on attach.
            var draft = StockRelay.BLOCK.getId().equals(device.block()) ? RegistrarPorts.EMPTY : device.ports(line.id);
            if (array == null || array.node() == -1) {
                node = newNode(work);
                member = 0;
                if (array != null) moveArray(scope, array, node, device.block());
            } else {
                node = array.node();
                var primary = work.dag.devices.get(node);
                if (primary == null || primary.deviceId() == null) throw new Rejected("stale");
                if (!primary.block().equals(device.block())) throw new Rejected("type_mismatch");
                member = newMember(work, node);
                var common = modes(work.dag, node);
                if (!draft.equals(RegistrarPorts.EMPTY) && !draft.equals(common)) throw new Rejected("port_conflict");
                draft = common;
            }
            sync(work, new Slot(node, member), device);
            if (member == 0) ports(work, node, draft);
            put(device.withPorts(line.id, draft));
        }

        void detach(Line line, Device device) {
            var work = stage(line);
            var slot = find(work.dag, device.id());
            if (slot == null) throw new Rejected("stale");
            requireMatch(work, slot, device);
            prepare(work, budget -> RegistrarGraph.remove(work, slot.node(), slot.member(), budget));
            if (work.dag.devices.get(slot.node()) == null) {
                var scope = owner.registrar.scope(line.id);
                var array = scope.atNode(slot.node());
                if (array != null) moveArray(scope, array, -1, array.block());
            }
        }

        void unregister(Device device) {
            for (var line : owner.all()) {
                if (find(line.dag, device.id()) != null) detach(line, device);
            }
        }

        void port(Line line, Device device, int index, int mode) {
            if (StockRelay.BLOCK.getId().equals(device.block()) && mode != 0) throw new Rejected("relay_control");
            var slot = find(line.dag, device.id());
            if (slot == null) {
                put(device.withPorts(line.id, device.ports(line.id).with(index, mode)));
                return;
            }
            requireMatch(line, slot, device);
            var work = stage(line);
            var draft = modes(work.dag, slot.node()).with(index, mode);
            ports(work, slot.node(), draft);
            for (int member : work.dag.memberIds(slot.node())) {
                var binding = work.dag.device(slot.node(), member);
                var entry = owner.registrar.device(binding.deviceId());
                requireMatch(work, new Slot(slot.node(), member), entry);
                put(entry.withPorts(line.id, draft));
            }
        }

        void validatePlacement(ProbeScope scope, UUID id) {
            requireCurrent();
            try {
                for (var work : prepared.values()) {
                    var slot = find(work.dag, id);
                    if (slot != null) DagNodeEditing.requireRegisteredPlacement(scope, work.dag, work.profile, slot);
                }
            } catch (DagGraphEditing.Refused rejected) {
                throw new Rejected(rejected.getMessage());
            }
        }

        boolean commit() { return commit(null); }

        boolean commit(ProbeScope scope) {
            if (scope != null) {
                if (!scope.canWrite()) throw new Rejected("denied");
                var data = LiveLineData.existing(scope.level());
                if (data == null || data.findController(scope.hostId()) != owner) throw new Rejected("denied");
            }
            requireCurrent();
            validateRegistryWrites();
            for (var entry : prepared.entrySet()) {
                var line = entry.getKey();
                var next = entry.getValue().dag;
                // A world probe may have permitted a dispatch without changing the graph revision.
                if (line.dag != next) prepare(line, budget -> {
                    budget.reserve(line.dag.transit.size());
                    RegistrarGraph.refreshTransit(line.dag, next);
                    budget.checkpoint();
                });
            }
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
            for (var next : devices.values()) {
                changed |= !next.equals(owner.registrar.device(next.id()));
            }
            owner.registrar.putAll(devices.values());
            return changed;
        }

        private Line stage(Line line) {
            if (line == null || !line.dag.valid()) throw new Rejected("invalid");
            if (line.dag.dispatching || !base.containsKey(line)) throw new Rejected("stale");
            return prepared.computeIfAbsent(line, Line::detached);
        }

        private void requireCurrent() {
            if (owner.active() != selection || owner.registrar.revision() != registryRevision
                    || owner.all().size() != base.size()) throw new Rejected("stale");
            for (var entry : base.entrySet()) {
                var line = entry.getKey();
                var before = entry.getValue();
                if (owner.byId(line.id) != line || line.dag != before.dag() || !line.graphRevision.equals(before.revision())
                        || prepared.containsKey(line) && line.dag.dispatching) throw new Rejected("stale");
            }
        }

        private void moveArray(RegistrarScope scope, RegistrarScope.Array array, int node, ResourceLocation block) {
            arrays.put(new ArrayKey(scope, array.id()), new ArrayMove(array, node, block));
        }

        private void validateRegistryWrites() {
            var arrayNodes = new HashMap<RegistrarScope, Map<Integer, Integer>>();
            for (var entry : arrays.entrySet()) {
                var key = entry.getKey();
                var move = entry.getValue();
                var current = key.scope().array(key.id());
                if (!Objects.equals(current, move.original())
                        || current.block() != null && !current.block().equals(move.block())) throw new Rejected("stale");
                var nodes = arrayNodes.computeIfAbsent(key.scope(), scope -> {
                    var index = new HashMap<Integer, Integer>();
                    for (var array : scope.arrays()) if (array.node() >= 0) index.put(array.node(), array.id());
                    return index;
                });
                nodes.remove(current.node());
                if (move.node() >= 0 && nodes.putIfAbsent(move.node(), key.id()) != null) throw new Rejected("occupied");
            }
            try {
                owner.registrar.validateWrites(devices.values());
            } catch (IllegalArgumentException rejected) {
                throw new Rejected(rejected.getMessage());
            }
        }

        private static void requireMatch(Line line, Slot slot, Device device) {
            if (!matches(device, line.dag.device(slot.node(), slot.member())) || !usableIn(device, line)) {
                throw new Rejected("stale");
            }
        }

        private void sync(Line line, Slot slot, Device device) {
            prepare(line, budget -> RegistrarGraph.sync(line, slot.node(), slot.member(), device.id(), device.pos(), device.block(),
                    device.front(), device.lost(), device.shared(), budget));
        }

        private void reassign(Line line, Slot slot, Device device) {
            prepare(line, budget -> RegistrarGraph.reassign(line, slot.node(), slot.member(), device, budget));
        }

        private void ports(Line line, int node, RegistrarPorts draft) {
            prepare(line, budget -> RegistrarGraph.ports(line, node, draft, budget));
        }

        private void prepare(Line line, Consumer<CompileBudget> operation) {
            compiler.prepare(line.id, graphBudget, budget -> {
                operation.accept(budget);
                return null;
            });
        }

        private static int newNode(Line line) {
            int size = line.dag.devices.size();
            if (size >= line.profile.maxNodes()) throw new Rejected("limit");
            return DagGraphEditing.freeId(0, size, line.dag.devices::containsKey);
        }

        private static int newMember(Line line, int node) {
            int size = line.dag.memberIds(node).length;
            if (size >= line.profile.maxParallelMembersPerNode()) throw new Rejected("limit");
            return DagGraphEditing.freeId(1, size - 1, id -> line.dag.device(node, id) != null);
        }
    }
}
