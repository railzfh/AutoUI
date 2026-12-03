package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.WorldDeviceCandidate;
import dev.autoui.logistics.BlueprintScanNetwork.Placement;
import dev.autoui.logistics.BlueprintScanNetwork.Slot;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Adds live-port eligibility and the line's representation limits to the data-only matcher. */
final class BlueprintScanPlanner {
    record Faces(Direction side, Direction output) {}
    record Candidate(WorldDeviceCandidate world, Map<Role, Faces> ports) {
        Placement place(Role role) {
            var faces = ports.get(role);
            return new Placement(new BlockPos(world.x(), world.y(), world.z()), world.blockId(), faces.side(), faces.output());
        }
    }

    private BlueprintScanPlanner() {}

    static Status requirementsIssue(List<SlotRequirement> requirements) {
        if (requirements.isEmpty()) return Status.NO_SLOTS;
        var totals = new EnumMap<Role, Integer>(Role.class);
        for (var slot : requirements) {
            int total = totals.merge(slot.role(), slot.count(), Integer::sum);
            if (total > switch (slot.role()) {
                case SOURCE -> GroupKind.SOURCE.maxMembers();
                case TARGET -> GroupKind.TARGET.maxMembers();
                case MACHINE -> GroupKind.MACHINE.maxMembers();
                default -> 1;
            }) return Status.GROUP_LIMIT;
        }
        return null;
    }

    static List<Slot> match(List<SlotRequirement> requirements, List<Candidate> candidates) {
        var byRole = new EnumMap<Role, List<WorldDeviceCandidate>>(Role.class);
        var byDevice = new HashMap<WorldDeviceCandidate, Candidate>();
        for (var candidate : candidates) {
            byDevice.put(candidate.world(), candidate);
            for (var role : candidate.ports().keySet()) {
                byRole.computeIfAbsent(role, ignored -> new ArrayList<>()).add(candidate.world());
            }
        }
        var slots = new Slot[requirements.size()];
        var claimed = new HashSet<WorldDeviceCandidate>();
        // Keep exact-ID reservations ahead of fallback even when the available port directions differ by role.
        assign(requirements, byRole, byDevice, claimed, slots, true);
        assign(requirements, byRole, byDevice, claimed, slots, false);
        return List.of(slots);
    }

    private static void assign(List<SlotRequirement> requirements, Map<Role, List<WorldDeviceCandidate>> byRole,
                               Map<WorldDeviceCandidate, Candidate> byDevice, Set<WorldDeviceCandidate> claimed,
                               Slot[] slots, boolean exact) {
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null) continue;
            var slot = requirements.get(i);
            if (exact && slot.preferredBlockId() == null) continue;
            var compatible = byRole.getOrDefault(slot.role(), List.of());
            var available = compatible.stream().filter(device -> !claimed.contains(device)
                    && (!exact || device.blockId().equals(slot.preferredBlockId()))).toList();
            if (available.isEmpty()) {
                if (!exact) slots[i] = new Slot(slot.slotId(), slot.role(), null, compatible.isEmpty()
                        ? MissingReason.NO_COMPATIBLE_DEVICE : MissingReason.COMPATIBLE_DEVICES_EXHAUSTED);
                continue;
            }
            var device = BlueprintWorldMatcher.match(List.of(slot), available).slots().getFirst().devices().getFirst();
            claimed.add(device);
            slots[i] = new Slot(slot.slotId(), slot.role(), byDevice.get(device).place(slot.role()), null);
        }
    }

    static Status layoutIssue(List<Slot> slots) {
        Placement firstMachine = null;
        for (var slot : slots) {
            if (slot.placement() == null) return Status.INCOMPLETE;
            if (slot.role() != Role.MACHINE) continue;
            var machine = slot.placement();
            if (firstMachine == null) firstMachine = machine;
            else if (!firstMachine.blockId().equals(machine.blockId()) || firstMachine.side() != machine.side()
                    || firstMachine.outputSide() != machine.outputSide()) return Status.MACHINE_GROUP;
        }
        return null;
    }
}
