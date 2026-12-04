package dev.autoui.canvas.blueprint;

import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Selects distinct physical devices for capability requirements without accessing the world. */
public final class BlueprintWorldMatcher {
    private static final int MAX_REPAIR_CHECKS = 65_536;
    private static final int MAX_REPAIR_NODES = 64;
    private static final int MAX_REPAIR_PAIRS = 32_768;
    private static final int MAX_MATCH_CHECKS = 2_500_000;
    public static final int MAX_CANDIDATES = 1_024;
    private static final int FACES_PER_MASK = Long.SIZE / 3;
    private static final Direction[] FRONTS = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
    private static final Comparator<Candidate> ORDER = Comparator.comparingLong(Candidate::distanceSqr)
            .thenComparingInt(d -> d.pos().getX()).thenComparingInt(d -> d.pos().getY())
            .thenComparingInt(d -> d.pos().getZ()).thenComparing(Candidate::block)
            .thenComparing(Candidate::frontFace, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingLong(candidate -> faceMask(candidate, true))
            .thenComparingLong(candidate -> faceMask(candidate, false));

    private BlueprintWorldMatcher() {}

    public enum Port {
        ITEM_INPUT, ITEM_OUTPUT, ENERGY_INPUT, ENERGY_OUTPUT, FLUID_INPUT, FLUID_OUTPUT, CHEMICAL_INPUT, CHEMICAL_OUTPUT;

        private static Port of(MediaType type, boolean output) {
            return switch (type) {
                case ITEM -> output ? ITEM_OUTPUT : ITEM_INPUT;
                case ENERGY -> output ? ENERGY_OUTPUT : ENERGY_INPUT;
                case FLUID -> output ? FLUID_OUTPUT : FLUID_INPUT;
                case CHEMICAL -> output ? CHEMICAL_OUTPUT : CHEMICAL_INPUT;
            };
        }
    }

    public enum MissingReason { NO_COMPATIBLE_DEVICE, COMPATIBLE_DEVICES_EXHAUSTED }

    /** A bidirectional declaration needs the roles used by its edges, or either role if unused. */
    public record Need(MediaType type, Direction side, boolean input, boolean output, boolean buffer) {
        public Need(MediaType type, Direction side, boolean input, boolean output) {
            this(type, side, input, output, false);
        }

        public boolean supports(Need required) {
            return supports(required.type, required.side, required.input, required.output, required.buffer);
        }

        private boolean supports(MediaType type, Direction side, boolean input, boolean output, boolean buffer) {
            return this.type == type && this.side == side && (this.input || this.output)
                    && (!input || this.input) && (!output || this.output) && (!buffer || this.buffer);
        }
    }

    public record RelativeNeed(MediaType type, RelativeFace face, boolean input, boolean output, boolean buffer) {
        Need resolve(Direction front) { return new Need(type, face.resolve(front), input, output, buffer); }
    }

    public record Requirement(int id, ResourceLocation block, List<RelativeNeed> ports, List<MemberSpec> members,
                              BlockPos pinnedPrimary) {
        public Requirement(int id, ResourceLocation block, List<RelativeNeed> ports, List<MemberSpec> members) {
            this(id, block, ports, members, null);
        }
        public Requirement(int id, ResourceLocation block, List<RelativeNeed> ports) {
            this(id, block, ports, List.of());
        }

        public Requirement {
            ports = List.copyOf(ports);
            members = List.copyOf(members);
            if (pinnedPrimary != null) pinnedPrimary = pinnedPrimary.immutable();
        }

        public boolean relay() { return WorkflowBlueprint.RELAY_BLOCK.equals(block); }
    }

    /** A null eligibility set means an unregistered device can serve any otherwise compatible node. */
    public record Candidate(BlockPos pos, ResourceLocation block, long distanceSqr, List<Need> ports, Direction frontFace,
                            Set<Integer> eligibleNodes) {
        public Candidate(BlockPos pos, ResourceLocation block, long distanceSqr, List<Need> ports, Direction frontFace) {
            this(pos, block, distanceSqr, ports, frontFace, null);
        }
        public Candidate(BlockPos pos, ResourceLocation block, long distanceSqr, List<Need> ports) {
            this(pos, block, distanceSqr, ports, null);
        }

        public Candidate {
            if (frontFace != null && !frontFace.getAxis().isHorizontal()) throw new IllegalArgumentException("Invalid front");
            pos = pos.immutable();
            ports = List.copyOf(ports);
            if (eligibleNodes != null) eligibleNodes = Set.copyOf(eligibleNodes);
        }
    }

    public record Placement(BlockPos pos, ResourceLocation block, List<Need> ports, Direction frontFace) {
        public Placement(BlockPos pos, ResourceLocation block, List<Need> ports) {
            this(pos, block, ports, Direction.NORTH);
        }

        public Placement {
            if (frontFace == null || !frontFace.getAxis().isHorizontal()) throw new IllegalArgumentException("Invalid front");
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

        public List<RelativeNeed> relativePorts() {
            return ports.stream().map(port -> new RelativeNeed(port.type(), RelativeFace.fromPhysical(frontFace, port.side()),
                    port.input(), port.output(), port.buffer())).toList();
        }
    }

    public record Slot(int id, int memberId, boolean relay, Placement placement, MissingReason missing) {
        public Slot(int id, boolean relay, Placement placement, MissingReason missing) {
            this(id, 0, relay, placement, missing);
        }
    }

    /** Truncation means the candidate or repair budget prevented a full search. */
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
                .map(port -> {
                    var key = new DagGraph.Port(port.node(), port.type(), port.face());
                    return new RelativeNeed(port.type(), RelativeFace.fromCode(port.face()),
                            port.mode() == DagGraph.Port.INPUT || incoming.contains(key),
                            port.mode() == DagGraph.Port.OUTPUT || outgoing.contains(key), buffers.contains(key));
                })
                .toList(), node.members())).toList();
    }

    public static MatchPlan match(List<Requirement> requirements, List<Candidate> candidates) {
        long requested = requirements.size();
        if (requested > WorkflowBlueprint.MAX_SCAN_BINDINGS) throw new IllegalArgumentException("Blueprint exceeds scan binding budget");
        for (var requirement : requirements) requested += requirement.members().size();
        if (requested > WorkflowBlueprint.MAX_SCAN_BINDINGS) throw new IllegalArgumentException("Blueprint exceeds scan binding budget");
        int size = candidates.size(), limit = Math.min(size, MAX_CANDIDATES);
        var ordered = new ArrayList<Candidate>(limit);
        var input = candidates.iterator();
        for (int i = 0; i < limit; i++) ordered.add(input.next());
        ordered.sort(ORDER);

        var arrays = new HashMap<Integer, List<Slot>>();
        var occupied = new HashSet<BlockPos>();
        var singles = new ArrayList<Requirement>();
        var budget = new MatchBudget(MAX_MATCH_CHECKS);
        var byPosition = new HashMap<BlockPos, List<Candidate>>();
        if (requirements.stream().anyMatch(requirement -> !requirement.members().isEmpty())) {
            for (var device : ordered) byPosition.computeIfAbsent(device.pos(), ignored -> new ArrayList<>()).add(device);
        }
        // An array needs an entire footprint. Reserve these first and never spend one of their blocks on a singleton.
        for (var requirement : requirements) {
            if (requirement.members().isEmpty()) singles.add(requirement);
            else arrays.put(requirement.id(), matchArray(requirement, ordered, byPosition, occupied, budget));
        }

        boolean repairable = requirements.size() <= MAX_REPAIR_NODES
                && (long) requirements.size() * ordered.size() <= MAX_REPAIR_PAIRS;
        var singleSlots = (repairable ? matchSingles(singles, ordered, occupied, budget)
                : matchLargeSingles(singles, ordered, occupied, budget)).iterator();
        var slots = new ArrayList<Slot>();
        for (var requirement : requirements) {
            if (requirement.members().isEmpty()) slots.add(singleSlots.next());
            else slots.addAll(arrays.get(requirement.id()));
        }
        var greedy = new MatchPlan(slots, size > limit || budget.truncated);
        if (budget.truncated || greedy.isComplete()) return greedy;
        if (!repairable) {
            boolean ambiguous = slots.stream().anyMatch(slot -> slot.missing() == MissingReason.COMPATIBLE_DEVICES_EXHAUSTED);
            return new MatchPlan(slots, greedy.truncated() || ambiguous);
        }
        if (arrays.isEmpty() || slots.size() > byPosition.size()
                || slots.stream().anyMatch(slot -> slot.missing() == MissingReason.NO_COMPATIBLE_DEVICE)) {
            return greedy;
        }
        return repair(requirements, ordered, byPosition, greedy, budget);
    }

    private static List<Slot> matchArray(Requirement requirement, List<Candidate> ordered,
                                         Map<BlockPos, List<Candidate>> byPosition, Set<BlockPos> occupied, MatchBudget budget) {
        var missing = MissingReason.NO_COMPATIBLE_DEVICE;
        search:
        for (boolean exact : new boolean[]{true, false}) {
            for (var candidate : ordered) {
                if (budget.truncated) break search;
                if (candidate.block().equals(requirement.block()) != exact) continue;
                if (missing == MissingReason.COMPATIBLE_DEVICES_EXHAUSTED && occupied.contains(candidate.pos())) continue;
                var group = formation(requirement, candidate, byPosition, budget);
                if (group.isEmpty()) continue;
                if (group.stream().anyMatch(placement -> occupied.contains(placement.pos()))) {
                    missing = MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
                    continue;
                }
                for (var placement : group) occupied.add(placement.pos());
                return slotsFor(requirement, group, null);
            }
        }
        return slotsFor(requirement, List.of(), missing);
    }

    private static List<Slot> slotsFor(Requirement requirement, List<Placement> group, MissingReason missing) {
        var slots = new ArrayList<Slot>(1 + requirement.members().size());
        slots.add(new Slot(requirement.id(), requirement.relay(), group.isEmpty() ? null : group.getFirst(), missing));
        for (int i = 0; i < requirement.members().size(); i++) {
            slots.add(new Slot(requirement.id(), requirement.members().get(i).id(), false,
                    group.isEmpty() ? null : group.get(i + 1), missing));
        }
        return slots;
    }

    private record Choice(List<Placement> group, BitSet footprint) {}
    private record NodeChoices(int index, List<Choice> options) {}

    private static MatchPlan repair(List<Requirement> requirements, List<Candidate> ordered,
                                    Map<BlockPos, List<Candidate>> byPosition, MatchPlan greedy, MatchBudget budget) {
        var indices = new HashMap<BlockPos, Integer>();
        for (var candidate : ordered) indices.computeIfAbsent(candidate.pos(), ignored -> indices.size());
        var choices = new ArrayList<NodeChoices>(requirements.size());
        for (int i = 0; i < requirements.size(); i++) {
            var options = repairChoices(requirements.get(i), ordered, byPosition, indices, budget);
            if (budget.truncated) return new MatchPlan(greedy.slots(), true);
            choices.add(new NodeChoices(i, options));
        }
        // Try the most constrained nodes first; ties preserve blueprint order.
        choices.sort(Comparator.comparingInt(choice -> choice.options().size()));
        var search = new RepairSearch(choices);
        if (!search.find(0)) return search.budget.truncated ? new MatchPlan(greedy.slots(), true) : greedy;

        var slots = new ArrayList<Slot>(greedy.slots().size());
        for (int i = 0; i < requirements.size(); i++) {
            slots.addAll(slotsFor(requirements.get(i), search.selected[i].group(), null));
        }
        return new MatchPlan(slots, greedy.truncated());
    }

    private static List<Choice> repairChoices(Requirement requirement, List<Candidate> ordered,
                                              Map<BlockPos, List<Candidate>> byPosition, Map<BlockPos, Integer> indices,
                                              MatchBudget budget) {
        var choices = new ArrayList<Choice>();
        // Any compatible group based at the same primary occupies the same footprint.
        var primaries = new BitSet(indices.size());
        for (boolean exact : new boolean[]{true, false}) {
            for (var candidate : ordered) {
                if (budget.truncated) return choices;
                int primary = indices.get(candidate.pos());
                if (primaries.get(primary) || candidate.block().equals(requirement.block()) != exact) continue;
                List<Placement> group;
                if (requirement.members().isEmpty()) {
                    var single = placement(requirement, candidate, budget);
                    if (single == null) continue;
                    group = List.of(single);
                } else {
                    group = formation(requirement, candidate, byPosition, budget);
                    if (group.isEmpty()) continue;
                }
                primaries.set(primary);
                var footprint = new BitSet();
                for (var device : group) footprint.set(indices.get(device.pos()));
                choices.add(new Choice(group, footprint));
            }
        }
        return choices;
    }

    private static final class RepairSearch {
        private final List<NodeChoices> choices;
        private final Choice[] selected;
        private final BitSet occupied = new BitSet();
        private final MatchBudget budget = new MatchBudget(MAX_REPAIR_CHECKS);

        private RepairSearch(List<NodeChoices> choices) {
            this.choices = choices;
            selected = new Choice[choices.size()];
        }

        private boolean find(int depth) {
            if (depth == choices.size()) return true;
            var next = choices.get(depth);
            for (var option : next.options()) {
                // Count conflicts too, not just branches that can be explored.
                if (!budget.check()) return false;
                var footprint = option.footprint();
                if (footprint.intersects(occupied)) continue;
                selected[next.index()] = option;
                occupied.or(footprint);
                if (find(depth + 1)) return true;
                occupied.andNot(footprint);
                selected[next.index()] = null;
                if (budget.truncated) return false;
            }
            return false;
        }
    }

    private static final class MatchBudget {
        private int remaining;
        private boolean truncated;

        private MatchBudget(int limit) { remaining = limit; }

        private boolean check() {
            if (remaining == 0 || (remaining & 255) == 0 && Thread.currentThread().isInterrupted()) {
                remaining = 0;
                truncated = true;
                return false;
            }
            remaining--;
            return true;
        }
    }

    private static List<Placement> formation(Requirement requirement, Candidate primary, Map<BlockPos, List<Candidate>> byPosition,
                                             MatchBudget budget) {
        var first = placement(requirement, primary, budget);
        if (first == null) return List.of();
        var group = new ArrayList<Placement>(1 + requirement.members().size());
        group.add(first);
        for (var member : requirement.members()) {
            var candidates = byPosition.get(primary.pos().offset(member.offset()));
            if (candidates == null) return List.of();
            Placement found = null;
            for (var candidate : candidates) {
                if (budget.truncated) return List.of();
                if (!candidate.block().equals(primary.block())) continue;
                var front = compatibleFront(requirement, candidate, budget);
                if (front != null) {
                    found = placement(requirement, candidate, front);
                    break;
                }
            }
            if (found == null) return List.of();
            group.add(found);
        }
        return group;
    }

    /** Large scans retain only successful placements. Small scans can afford a complete option table and repair. */
    private static List<Slot> matchLargeSingles(List<Requirement> requirements, List<Candidate> ordered,
                                                Set<BlockPos> occupied, MatchBudget budget) {
        var selected = new Placement[requirements.size()];
        var compatible = new boolean[selected.length];
        for (boolean exact : new boolean[]{true, false}) {
            for (int i = 0; i < selected.length && !budget.truncated; i++) {
                if (selected[i] != null) continue;
                var requirement = requirements.get(i);
                for (var device : ordered) {
                    if (budget.truncated) break;
                    if (device.block().equals(requirement.block()) != exact
                            || compatible[i] && occupied.contains(device.pos())) continue;
                    var front = matchFront(requirement, device, budget);
                    if (front == null) continue;
                    compatible[i] = true;
                    if (occupied.add(device.pos())) {
                        selected[i] = placement(requirement, device, front);
                        break;
                    }
                }
            }
        }
        var slots = new ArrayList<Slot>(selected.length);
        for (int i = 0; i < selected.length; i++) {
            var requirement = requirements.get(i);
            var missing = selected[i] != null ? null
                    : compatible[i] ? MissingReason.COMPATIBLE_DEVICES_EXHAUSTED : MissingReason.NO_COMPATIBLE_DEVICE;
            slots.add(new Slot(requirement.id(), requirement.relay(), selected[i], missing));
        }
        return slots;
    }

    private static List<Slot> matchSingles(List<Requirement> requirements, List<Candidate> ordered, Set<BlockPos> occupied,
                                          MatchBudget budget) {
        var options = new ArrayList<List<Placement>>(requirements.size());
        var occupiedMatches = new HashSet<Integer>();
        for (var requirement : requirements) {
            var exact = new ArrayList<Placement>();
            var fallback = new ArrayList<Placement>();
            boolean compatible = false;
            for (var device : ordered) {
                if (budget.truncated) break;
                var match = placement(requirement, device, budget);
                if (match == null) continue;
                compatible = true;
                if (!occupied.contains(match.pos())) (device.block().equals(requirement.block()) ? exact : fallback).add(match);
            }
            exact.addAll(fallback);
            options.add(exact);
            // The array already owns these positions, but they still count as compatible for the missing reason.
            if (compatible && exact.isEmpty()) occupiedMatches.add(requirement.id());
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
                    reassign(i, requirements, options, selected, owners, new HashSet<>(), keepExact, budget);
                }
            }
        }

        var slots = new ArrayList<Slot>(selected.length);
        for (int i = 0; i < selected.length; i++) {
            var requirement = requirements.get(i);
            var missing = selected[i] != null ? null : options.get(i).isEmpty() && !occupiedMatches.contains(requirement.id())
                    ? MissingReason.NO_COMPATIBLE_DEVICE : MissingReason.COMPATIBLE_DEVICES_EXHAUSTED;
            slots.add(new Slot(requirement.id(), requirement.relay(), selected[i], missing));
        }
        return slots;
    }

    private static Placement placement(Requirement requirement, Candidate device, MatchBudget budget) {
        var front = matchFront(requirement, device, budget);
        return front == null ? null : placement(requirement, device, front);
    }

    private static Direction matchFront(Requirement requirement, Candidate device, MatchBudget budget) {
        if (requirement.pinnedPrimary() != null && !requirement.pinnedPrimary().equals(device.pos())) return null;
        return compatibleFront(requirement, device, budget);
    }

    private static Direction compatibleFront(Requirement requirement, Candidate device, MatchBudget budget) {
        if (!budget.check() || device.eligibleNodes() != null && !device.eligibleNodes().contains(requirement.id())) return null;
        if (requirement.relay() != WorkflowBlueprint.RELAY_BLOCK.equals(device.block())) return null;
        if (requirement.ports().isEmpty() && !Objects.equals(requirement.block(), device.block())) return null;
        if (device.frontFace() != null) {
            return supports(requirement, device, device.frontFace(), budget) ? device.frontFace() : null;
        }
        for (var front : FRONTS) {
            if (supports(requirement, device, front, budget)) return front;
            if (budget.truncated) break;
        }
        return null;
    }

    private static boolean supports(Requirement requirement, Candidate device, Direction front, MatchBudget budget) {
        required:
        for (var required : requirement.ports()) {
            var side = required.face().resolve(front);
            for (var available : device.ports()) {
                if (!budget.check()) return false;
                if (available.supports(required.type(), side, required.input(), required.output(), required.buffer())) continue required;
            }
            return false;
        }
        return true;
    }

    private static Placement placement(Requirement requirement, Candidate device, Direction front) {
        return new Placement(device.pos(), device.block(), requirement.ports().stream().map(port -> port.resolve(front)).toList(), front);
    }

    /** Follow an alternating path to a free device; a failed search leaves all assignments intact. */
    private static boolean reassign(int index, List<Requirement> requirements, List<List<Placement>> options,
                                    Placement[] selected, Map<BlockPos, Integer> owners, Set<BlockPos> visited,
                                    boolean keepExact, MatchBudget budget) {
        var previous = selected[index];
        var hint = requirements.get(index).block();
        boolean exactOnly = keepExact && previous != null && previous.block().equals(hint);
        for (var placement : options.get(index)) {
            if (!budget.check()) return false;
            if (exactOnly && !placement.block().equals(hint)) break;
            if (!visited.add(placement.pos())) continue;
            var owner = owners.get(placement.pos());
            if (owner != null && (owner == index
                    || !reassign(owner, requirements, options, selected, owners, visited, keepExact, budget))) continue;
            owners.put(placement.pos(), index);
            selected[index] = placement;
            return true;
        }
        return false;
    }

    private static long faceMask(Candidate candidate, boolean upper) {
        long mask = 0;
        for (var port : candidate.ports()) {
            int face = port.type().ordinal() * DagGraph.FACE_COUNT + port.side().ordinal();
            if ((face >= FACES_PER_MASK) != upper) continue;
            int bit = 3 * (face % FACES_PER_MASK);
            if (port.input()) mask |= 1L << bit;
            if (port.output()) mask |= 1L << (bit + 1);
            if (port.buffer()) mask |= 1L << (bit + 2);
        }
        return mask;
    }
}
