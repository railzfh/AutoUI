package dev.autoui.canvas.blueprint;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Computes bindings against candidate data without accessing or modifying the world. */
public final class BlueprintWorldMatcher {
    public static final int MAX_CANDIDATES = 256;

    private static final Pattern BLOCK_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    private static final Comparator<WorldDeviceCandidate> DEVICE_ORDER = Comparator
            .comparingLong(WorldDeviceCandidate::distanceSqr)
            .thenComparingInt(WorldDeviceCandidate::x)
            .thenComparingInt(WorldDeviceCandidate::y)
            .thenComparingInt(WorldDeviceCandidate::z)
            .thenComparing(WorldDeviceCandidate::blockId)
            .thenComparing(WorldDeviceCandidate::hasItem)
            .thenComparing(WorldDeviceCandidate::isMachine)
            .thenComparing(WorldDeviceCandidate::hasEnergy)
            .thenComparing(WorldDeviceCandidate::hasFluid)
            .thenComparing(WorldDeviceCandidate::defaultSide, Comparator.nullsLast(Comparator.naturalOrder()));

    private BlueprintWorldMatcher() {}

    public enum Role { SOURCE, MACHINE, TARGET, ENERGY_SOURCE, ENERGY_TARGET, FLUID_SOURCE, FLUID_TARGET }

    public enum Side { DOWN, UP, NORTH, SOUTH, WEST, EAST }

    /** One candidate in the anchor's dimension. A null default side means none was suggested. */
    public record WorldDeviceCandidate(
            int x, int y, int z, String blockId,
            boolean hasItem, boolean isMachine, boolean hasEnergy, boolean hasFluid,
            long distanceSqr, Side defaultSide
    ) {
        public WorldDeviceCandidate {
            if (!isBlockId(blockId)) throw new IllegalArgumentException("blockId must be a namespaced block ID");
            if (distanceSqr < 0) throw new IllegalArgumentException("distanceSqr must be non-negative");
        }

        public WorldDeviceCandidate(int x, int y, int z, String blockId, boolean hasItem, boolean isMachine,
                                    boolean hasEnergy, boolean hasFluid, long distanceSqr) {
            this(x, y, z, blockId, hasItem, isMachine, hasEnergy, hasFluid, distanceSqr, null);
        }
    }

    /** Requests {@code count} devices for one logical slot. The block ID hint is nullable. */
    public record SlotRequirement(String slotId, Role role, int count, String preferredBlockId) {
        public SlotRequirement {
            if (Objects.requireNonNull(slotId, "slotId").isBlank()) {
                throw new IllegalArgumentException("slotId must not be blank");
            }
            Objects.requireNonNull(role, "role");
            if (count < 1 || count > MAX_CANDIDATES) {
                throw new IllegalArgumentException("count must be between 1 and " + MAX_CANDIDATES);
            }
            if (preferredBlockId != null && !isBlockId(preferredBlockId)) {
                throw new IllegalArgumentException("preferredBlockId must be a namespaced block ID");
            }
        }
    }

    public enum MissingReason { NO_COMPATIBLE_DEVICE, COMPATIBLE_DEVICES_EXHAUSTED }

    public record SlotMatch(SlotRequirement requirement, List<WorldDeviceCandidate> devices) {
        public SlotMatch {
            devices = List.copyOf(devices);
        }
    }

    public record MissingSlot(SlotRequirement requirement, int missingCount, MissingReason reason) {}

    public record MatchPlan(List<SlotMatch> slots, List<MissingSlot> missing, boolean truncated) {
        public MatchPlan {
            slots = List.copyOf(slots);
            missing = List.copyOf(missing);
        }

        public boolean isComplete() {
            return missing.isEmpty();
        }
    }

    /** Extracts physical slots from a validated blueprint, retaining its logical node IDs. */
    public static List<SlotRequirement> requirementsFrom(WorkflowBlueprint blueprint) {
        var requirements = new ArrayList<SlotRequirement>();
        for (var node : blueprint.nodes()) {
            var role = switch (node.kind()) {
                case SOURCE -> Role.SOURCE;
                case MACHINE, FOUNDRY -> Role.MACHINE;
                case STORAGE -> Role.TARGET;
                case ENERGY_SOURCE -> Role.ENERGY_SOURCE;
                case ENERGY_TARGET -> Role.ENERGY_TARGET;
                case FLUID_SOURCE -> Role.FLUID_SOURCE;
                case FLUID_TARGET -> Role.FLUID_TARGET;
                case WATCH, RULE -> null;
            };
            if (role == null) continue;
            String hint = node.params().get("block_id");
            requirements.add(new SlotRequirement(node.id(), role, 1, isBlockId(hint) ? hint : null));
        }
        return List.copyOf(requirements);
    }

    /** Evaluates only the first {@link #MAX_CANDIDATES} candidates and preserves slot order. */
    public static MatchPlan match(List<SlotRequirement> requirements, List<WorldDeviceCandidate> candidates) {
        var slots = List.copyOf(requirements);
        int candidateCount = candidates.size();
        int limit = Math.min(candidateCount, MAX_CANDIDATES);
        var ordered = new ArrayList<LocatedCandidate>(limit);
        var input = candidates.iterator();
        for (int i = 0; i < limit; i++) ordered.add(new LocatedCandidate(input.next()));
        ordered.sort(Comparator.comparing(LocatedCandidate::device, DEVICE_ORDER));

        var claimed = new HashSet<Position>();
        var slotIds = new HashSet<String>();
        var assignments = new ArrayList<List<WorldDeviceCandidate>>(slots.size());
        // Reserve every slot's exact hits before any slot can claim a capability fallback.
        for (var slot : slots) {
            if (!slotIds.add(slot.slotId())) throw new IllegalArgumentException("Duplicate slot ID: " + slot.slotId());
            var devices = new ArrayList<WorldDeviceCandidate>();
            assignments.add(devices);
            if (slot.preferredBlockId() != null) assign(slot, ordered, claimed, devices, true);
        }

        var matches = new ArrayList<SlotMatch>(slots.size());
        var missing = new ArrayList<MissingSlot>();
        for (int i = 0; i < slots.size(); i++) {
            var slot = slots.get(i);
            var devices = assignments.get(i);
            boolean compatible = assign(slot, ordered, claimed, devices, false);
            matches.add(new SlotMatch(slot, devices));
            int deficit = slot.count() - devices.size();
            if (deficit > 0) {
                var reason = compatible ? MissingReason.COMPATIBLE_DEVICES_EXHAUSTED : MissingReason.NO_COMPATIBLE_DEVICE;
                missing.add(new MissingSlot(slot, deficit, reason));
            }
        }
        return new MatchPlan(matches, missing, candidateCount > limit);
    }

    private static boolean assign(SlotRequirement slot, List<LocatedCandidate> ordered, Set<Position> claimed,
                                  List<WorldDeviceCandidate> devices, boolean exactOnly) {
        if (devices.size() == slot.count()) return true;
        boolean compatible = false;
        for (var candidate : ordered) {
            var device = candidate.device();
            if (exactOnly && !device.blockId().equals(slot.preferredBlockId())) continue;
            if (!supports(slot.role(), device)) continue;
            compatible = true;
            if (claimed.add(candidate.position())) {
                devices.add(device);
                if (devices.size() == slot.count()) break;
            }
        }
        return compatible;
    }

    private static boolean supports(Role role, WorldDeviceCandidate device) {
        return switch (role) {
            case SOURCE, TARGET -> device.hasItem();
            case MACHINE -> device.isMachine();
            case ENERGY_SOURCE, ENERGY_TARGET -> device.hasEnergy();
            case FLUID_SOURCE, FLUID_TARGET -> device.hasFluid();
        };
    }

    private static boolean isBlockId(String id) {
        return id != null && BLOCK_ID.matcher(id).matches();
    }

    private record Position(int x, int y, int z) {}

    private record LocatedCandidate(WorldDeviceCandidate device, Position position) {
        private LocatedCandidate(WorldDeviceCandidate device) {
            this(device, new Position(device.x(), device.y(), device.z()));
        }
    }
}
