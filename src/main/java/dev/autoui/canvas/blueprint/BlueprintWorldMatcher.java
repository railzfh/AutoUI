package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaPort;
import dev.autoui.logistics.media.MediaKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects distinct physical devices for capability requirements without accessing the world. */
public final class BlueprintWorldMatcher {
    public static final int MAX_CANDIDATES = 256;

    private static final List<Direction> AUTO_FACES = List.of(Direction.NORTH, Direction.SOUTH, Direction.WEST,
            Direction.EAST, Direction.UP, Direction.DOWN);
    private static final Comparator<Candidate> ORDER = Comparator.comparingLong(Candidate::distanceSqr)
            .thenComparingInt(d -> d.pos().getX()).thenComparingInt(d -> d.pos().getY())
            .thenComparingInt(d -> d.pos().getZ()).thenComparing(Candidate::block)
            .thenComparingLong(BlueprintWorldMatcher::faceMask);

    private BlueprintWorldMatcher() {}

    public enum Port {
        ITEM_INPUT, ITEM_OUTPUT, ENERGY_INPUT, ENERGY_OUTPUT, FLUID_INPUT, FLUID_OUTPUT;

        public static Port media(MediaKind kind, boolean source) {
            return switch (kind) {
                case ENERGY -> source ? ENERGY_OUTPUT : ENERGY_INPUT;
                case FLUID -> source ? FLUID_OUTPUT : FLUID_INPUT;
            };
        }
    }

    public enum MissingReason { NO_COMPATIBLE_DEVICE, COMPATIBLE_DEVICES_EXHAUSTED }

    public record Need(Port port, Direction side) {}

    public record Requirement(int id, ResourceLocation block, List<Need> ports) {
        public Requirement { ports = List.copyOf(ports); }
        public boolean relay() { return WorkflowBlueprint.RELAY_BLOCK.equals(block); }
    }

    public record Candidate(BlockPos pos, ResourceLocation block, long distanceSqr, Map<Port, List<Direction>> faces) {
        public Candidate {
            pos = pos.immutable();
            var copy = new EnumMap<Port, List<Direction>>(Port.class);
            faces.forEach((port, sides) -> copy.put(port, List.copyOf(sides)));
            faces = Map.copyOf(copy);
        }
    }

    public record Placement(BlockPos pos, ResourceLocation block, Map<Port, Direction> faces) {
        public Placement {
            pos = pos.immutable();
            faces = Map.copyOf(faces);
        }
    }

    public record Slot(int id, boolean relay, Placement placement, MissingReason missing) {}

    public record MatchPlan(List<Slot> slots, boolean truncated) {
        public MatchPlan { slots = List.copyOf(slots); }
        public boolean isComplete() { return slots.stream().allMatch(slot -> slot.placement() != null); }
    }

    public static List<Requirement> requirementsFrom(WorkflowBlueprint blueprint) {
        var ports = new LinkedHashMap<Integer, List<Need>>();
        var blocks = new HashMap<Integer, ResourceLocation>();
        var incoming = new HashSet<Integer>();
        var outgoing = new HashSet<Integer>();
        for (var edge : blueprint.edges()) {
            incoming.add(edge.to());
            outgoing.add(edge.from());
        }
        for (var node : blueprint.nodes()) {
            var needs = new ArrayList<Need>();
            if (!node.relay()) {
                boolean input = incoming.contains(node.id()), output = outgoing.contains(node.id());
                // Isolated nodes still need both ports; disabled edges retain their port requirements.
                if (input || !output) needs.add(new Need(Port.ITEM_INPUT, node.input()));
                if (output || !input) needs.add(new Need(Port.ITEM_OUTPUT, node.output()));
            }
            ports.put(node.id(), needs);
            blocks.put(node.id(), node.block());
        }
        for (var link : blueprint.media()) {
            addPort(link.source(), Port.media(link.kind(), true), ports, blocks);
            addPort(link.target(), Port.media(link.kind(), false), ports, blocks);
        }
        return ports.entrySet().stream()
                .map(entry -> new Requirement(entry.getKey(), blocks.get(entry.getKey()), entry.getValue())).toList();
    }

    private static void addPort(MediaPort port, Port kind, Map<Integer, List<Need>> ports, Map<Integer, ResourceLocation> blocks) {
        if (port == null) return;
        ports.computeIfAbsent(port.device(), ignored -> new ArrayList<>()).add(new Need(kind, port.side()));
        if (port.block() != null) blocks.put(port.device(), port.block());
    }

    public static MatchPlan match(List<Requirement> requirements, List<Candidate> candidates) {
        int size = candidates.size(), limit = Math.min(size, MAX_CANDIDATES);
        var ordered = new ArrayList<Candidate>(limit);
        var input = candidates.iterator();
        for (int i = 0; i < limit; i++) ordered.add(input.next());
        ordered.sort(ORDER);

        var options = new ArrayList<List<Placement>>(requirements.size());
        for (var requirement : requirements) {
            var exact = new ArrayList<Placement>();
            var fallback = new ArrayList<Placement>();
            for (var device : ordered) {
                var match = placement(requirement, device);
                if (match != null) (device.block().equals(requirement.block()) ? exact : fallback).add(match);
            }
            exact.addAll(fallback);
            options.add(exact);
        }

        var selected = new Placement[requirements.size()];
        var owners = new HashMap<BlockPos, Integer>();
        // Reserve exact block hints for all devices before spending any of them on fallbacks.
        for (boolean exactOnly : new boolean[]{true, false}) {
            for (int i = 0; i < selected.length; i++) {
                if (selected[i] != null) continue;
                for (var placement : options.get(i)) {
                    if (exactOnly && !placement.block().equals(requirements.get(i).block())) break;
                    if (owners.putIfAbsent(placement.pos(), i) != null) continue;
                    selected[i] = placement;
                    break;
                }
            }
        }
        for (boolean keepExact : new boolean[]{true, false}) {
            for (int i = 0; i < selected.length; i++) {
                if (selected[i] == null && !options.get(i).isEmpty()) {
                    reassign(i, requirements, options, selected, owners, new HashSet<>(), keepExact);
                }
            }
        }

        var slots = new ArrayList<Slot>(selected.length);
        for (int i = 0; i < selected.length; i++) {
            var requirement = requirements.get(i);
            var missing = selected[i] != null ? null : options.get(i).isEmpty()
                    ? MissingReason.NO_COMPATIBLE_DEVICE : MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
            slots.add(new Slot(requirement.id(), requirement.relay(), selected[i], missing));
        }
        return new MatchPlan(slots, size > limit);
    }

    private static Placement placement(Requirement requirement, Candidate device) {
        if (requirement.relay() != WorkflowBlueprint.RELAY_BLOCK.equals(device.block())) return null;
        var faces = new EnumMap<Port, Direction>(Port.class);
        for (var need : requirement.ports()) {
            var available = device.faces().getOrDefault(need.port(), List.of());
            var side = need.side();
            if (side == null) {
                for (var candidate : AUTO_FACES) {
                    if (available.contains(candidate)) {
                        side = candidate;
                        break;
                    }
                }
                if (side == null) return null;
            } else if (!available.contains(side)) return null;
            faces.put(need.port(), side);
        }
        return new Placement(device.pos(), device.block(), faces);
    }

    /** Follow an alternating path to a free device; a failed search leaves all assignments intact. */
    private static boolean reassign(int index, List<Requirement> requirements, List<List<Placement>> options,
                                    Placement[] selected, Map<BlockPos, Integer> owners, Set<BlockPos> visited,
                                    boolean keepExact) {
        var previous = selected[index];
        var hint = requirements.get(index).block();
        boolean exactOnly = keepExact && previous != null && previous.block().equals(hint);
        for (var placement : options.get(index)) {
            if (exactOnly && !placement.block().equals(hint)) break;
            if (!visited.add(placement.pos())) continue;
            var owner = owners.get(placement.pos());
            if (owner != null && (owner == index
                    || !reassign(owner, requirements, options, selected, owners, visited, keepExact))) continue;
            owners.put(placement.pos(), index);
            selected[index] = placement;
            return true;
        }
        return false;
    }

    private static long faceMask(Candidate candidate) {
        long mask = 0;
        for (var port : Port.values()) {
            for (var side : candidate.faces().getOrDefault(port, List.of())) {
                mask |= 1L << (port.ordinal() * AUTO_FACES.size() + side.ordinal());
            }
        }
        return mask;
    }
}
