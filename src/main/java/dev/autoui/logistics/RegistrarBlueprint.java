package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.logistics.BlueprintDeviceScan.Epoch;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.RegistrarService.require;

final class RegistrarBlueprint {
    private RegistrarBlueprint() {}

    record BlueprintBinding(UUID id, Direction front, boolean shared, RegistrarPorts draft) {}

    /** Registry eligibility only; the caller must separately authorize the live placement and its partner. */
    static BlueprintBinding candidate(LiveLineData data, PlayerLines owner, Line line, BlockPos pos,
                                      ResourceLocation block, BlockPos partner) {
        if (partner != null && (owner.registrar.at(partner) != null || owner.nativeBound(partner, line))) return null;
        var at = owner.registrar.at(pos);
        if (at == null) return owner.nativeBound(pos, line) ? null : new BlueprintBinding(null, null, false, null);
        var device = at.device();
        return !device.lost() && device.block().equals(block) && RegistrarGraphEdits.usableIn(device, line)
                ? new BlueprintBinding(device.id(), device.front(), device.shared(), device.ports(line.id)) : null;
    }

    static Requirement pin(Requirement requirement, DagLineState current) {
        var primary = current.device(requirement.id(), 0);
        BlockPos pos = primary != null && primary.deviceId() != null ? primary.pos() : null;
        for (var member : requirement.members()) {
            var bound = current.device(requirement.id(), member.id());
            if (bound == null || bound.deviceId() == null) continue;
            var needed = bound.pos().subtract(member.offset());
            require(pos == null || pos.equals(needed), "occupied");
            pos = needed;
        }
        return pos == null ? requirement : new Requirement(requirement.id(), requirement.block(),
                requirement.ports(), requirement.members(), pos);
    }

    /** Callback-free last pass over validated placements. The server thread must not yield before publication. */
    static List<Device> validate(ServerLevel level, LiveLineData data, PlayerLines owner, Line line, DagLineState graph,
                                 Map<BlockPos, Identity> identities, Map<BlockPos, Epoch> epochs) {
        require(graph.valid() && !line.hasPendingItems() && graph.pendingCount() == 0, "held");
        require(RegistrarGraphEdits.retainsRegisteredSlots(line.dag, graph), "occupied");
        graph.graph.validate(line.profile);
        var ids = new HashSet<UUID>();
        var additions = new ArrayList<Device>();
        var chunks = BlueprintDeviceScan.loadedChunks(level);
        RegistrarGraphEdits.forEach(graph, (slot, binding) -> {
            if (graph.memberIds(slot.node()).length > line.profile.maxParallelMembersPerNode()) {
                require(binding.equals(line.dag.device(slot.node(), slot.member())), "limit");
            }
            var pos = binding.pos();
            var identity = identities.get(pos);
            var epoch = epochs.get(pos);
            require(epoch != null && epoch.current && BlueprintDeviceScan.sameInstance(pos, binding.block(), identity, chunks), "stale");
            var partner = identity.partner();
            var border = level.getWorldBorder();
            require(border.isWithinBounds(pos) && (partner == null || border.isWithinBounds(partner)), "denied");
            var resolved = candidate(data, owner, line, pos, binding.block(), partner);
            require(resolved != null && binding.deviceId() != null && !binding.lost() && ids.add(binding.deviceId()), "stale");
            require(partner == null || !graph.bound(partner), "occupied");
            var modes = RegistrarGraphEdits.modes(graph, slot.node());
            if (resolved.id() != null) {
                require(resolved.id().equals(binding.deviceId()) && resolved.front() == binding.frontFace()
                        && resolved.shared() == binding.shared(), "stale");
                require(resolved.draft().equals(modes), "invalid");
                return;
            }
            require(!binding.shared() && !data.registrar.hasDevice(binding.deviceId()), "occupied");
            var device = new Device(binding.deviceId(), line.id, binding.pos(), binding.frontFace(), binding.block(), false, Map.of())
                    .withPorts(line.id, modes);
            additions.add(device);
        });
        owner.registrar.validateWrites(additions);
        return additions;
    }

    static void apply(LiveLineData data, PlayerLines owner, Line line, DagLineState graph, List<Device> additions) {
        LiveLineService.replaceGraph(data, line, graph);
        owner.registrar.putAll(additions);
        data.setDirty();
    }
}
