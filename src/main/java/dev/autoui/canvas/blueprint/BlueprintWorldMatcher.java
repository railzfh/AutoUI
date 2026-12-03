package dev.autoui.canvas.blueprint;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects distinct physical devices for capability requirements without accessing the world. */
public final class BlueprintWorldMatcher {
    public static final int MAX_CANDIDATES = 256;

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Comparator<Candidate> ORDER = Comparator.comparingLong(Candidate::distanceSqr)
            .thenComparingInt(d -> d.pos().getX()).thenComparingInt(d -> d.pos().getY())
            .thenComparingInt(d -> d.pos().getZ()).thenComparing(Candidate::block)
            .thenComparingLong(BlueprintWorldMatcher::faceMask);

    private BlueprintWorldMatcher() {}

    public enum Port {
        ITEM_INPUT, ITEM_OUTPUT, ENERGY_INPUT, ENERGY_OUTPUT, FLUID_INPUT, FLUID_OUTPUT;

        private static Port of(MediaType type, boolean output) {
            return switch (type) {
                case ITEM -> output ? ITEM_OUTPUT : ITEM_INPUT;
                case ENERGY -> output ? ENERGY_OUTPUT : ENERGY_INPUT;
                case FLUID -> output ? FLUID_OUTPUT : FLUID_INPUT;
            };
        }
    }

    public enum MissingReason { NO_COMPATIBLE_DEVICE, COMPATIBLE_DEVICES_EXHAUSTED }

    /** Roles are derived from edges; a declared but unconnected port only needs either role. */
    public record Need(MediaType type, Direction side, boolean input, boolean output, boolean buffer) {
        public Need(MediaType type, Direction side, boolean input, boolean output) {
            this(type, side, input, output, false);
        }

        public boolean supports(Need required) {
            return type == required.type && side == required.side && (input || output)
                    && (!required.input || input) && (!required.output || output) && (!required.buffer || buffer);
        }
    }

    public record Requirement(int id, ResourceLocation block, List<Need> ports) {
        public Requirement { ports = List.copyOf(ports); }
        public boolean relay() { return WorkflowBlueprint.RELAY_BLOCK.equals(block); }
    }

    public record Candidate(BlockPos pos, ResourceLocation block, long distanceSqr, List<Need> ports) {
        public Candidate {
            pos = pos.immutable();
            ports = List.copyOf(ports);
        }
    }

    public record Placement(BlockPos pos, ResourceLocation block, List<Need> ports) {
        public Placement {
            pos = pos.immutable();
            ports = List.copyOf(ports);
        }

        /** Compatibility view for callers showing one face per role; use ports() to show every face. */
        public Map<Port, Direction> faces() {
            var faces = new EnumMap<Port, Direction>(Port.class);
            for (var port : ports) {
                if (port.input()) faces.putIfAbsent(Port.of(port.type(), false), port.side());
                if (port.output()) faces.putIfAbsent(Port.of(port.type(), true), port.side());
            }
            return Map.copyOf(faces);
        }
    }

    public record Slot(int id, boolean relay, Placement placement, MissingReason missing) {}

    public record MatchPlan(List<Slot> slots, boolean truncated) {
        public MatchPlan { slots = List.copyOf(slots); }
        public boolean isComplete() { return slots.stream().allMatch(slot -> slot.placement() != null); }
    }

    public static List<Requirement> requirementsFrom(WorkflowBlueprint blueprint) {
        var incoming = new HashSet<DagGraph.Port>();
        var outgoing = new HashSet<DagGraph.Port>();
        var buffers = new HashSet<DagGraph.Port>();
        for (var edge : blueprint.edges()) {
            var port = new DagGraph.Port(edge.to(), edge.type(), edge.toFace());
            incoming.add(port);
            if (edge.role() == EdgeRole.FEEDBACK) buffers.add(port);
            outgoing.add(new DagGraph.Port(edge.from(), edge.type(), edge.fromFace()));
        }
        return blueprint.nodes().stream().map(node -> new Requirement(node.id(), node.block(), node.ports().stream()
                .map(port -> new Need(port.type(), DIRECTIONS[port.face()], incoming.contains(port), outgoing.contains(port),
                        buffers.contains(port)))
                .toList())).toList();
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
        required:
        for (var required : requirement.ports()) {
            for (var available : device.ports()) if (available.supports(required)) continue required;
            return null;
        }
        return new Placement(device.pos(), device.block(), requirement.ports());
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
        for (var port : candidate.ports()) {
            int bit = 3 * (port.type().ordinal() * DagGraph.FACE_COUNT + port.side().ordinal());
            if (port.input()) mask |= 1L << bit;
            if (port.output()) mask |= 1L << (bit + 1);
            if (port.buffer()) mask |= 1L << (bit + 2);
        }
        return mask;
    }
}
