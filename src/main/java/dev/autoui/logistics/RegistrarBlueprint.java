package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.RegistrarService.BlueprintBinding;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.RegistrarService.require;

final class RegistrarBlueprint {
    private RegistrarBlueprint() {}

    static void validateEdit(LiveLineData data, DagLineState current, DagLineState next) {
        if (!RegistrarGraphEdits.retainsRegisteredSlots(current, next)) throw new DagGraphEditing.Refused("denied");
        RegistrarGraphEdits.forEach(next, (slot, binding) -> {
            if (binding.deviceId() != null
                    ? !binding.equals(current.device(slot.node(), slot.member()))
                        || !RegistrarGraphEdits.modes(current, slot.node()).equals(RegistrarGraphEdits.modes(next, slot.node()))
                    : data.registrar.at(binding.pos()) != null) {
                throw new DagGraphEditing.Refused("denied");
            }
        });
    }

    static BlueprintBinding candidate(ProbeScope scope, String expectedLine, BlockPos pos, ResourceLocation block) {
        if (scope == null || scope.player() == null || RegistrarService.access(scope, pos) != Availability.AVAILABLE
                || block == null || !block.equals(RegistrarService.block(scope.level(), pos))) return null;
        var data = LiveLineData.get(scope.level());
        var owner = data.findLines(scope.player().getUUID());
        if (owner == null || !owner.active().id.equals(expectedLine)) return null;
        var line = owner.active();
        var partner = UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos);
        if (partner != null && (data.registrar.at(partner) != null || data.nativeBound(partner, line))) return null;
        var at = data.registrar.at(pos);
        if (at == null) return data.nativeBound(pos, line) ? null : new BlueprintBinding(null, null, false, null);
        var device = at.device();
        return at.library() == owner.registrar && !device.lost() && device.block().equals(block)
                && RegistrarGraphEdits.usableIn(device, line)
                ? new BlueprintBinding(device.id(), device.front(), device.shared(), device.ports(expectedLine)) : null;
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

    static List<Device> validate(ProbeScope scope, LiveLineData data, Line line, DagLineState graph) {
        var ctx = scope == null || scope.player() == null ? null : RegistrarService.context(scope.player(), false);
        require(ctx != null && ctx.data() == data && ctx.owner().active() == line, "denied");
        require(graph.valid() && !line.hasPendingItems() && graph.pendingCount() == 0, "held");
        require(RegistrarGraphEdits.retainsRegisteredSlots(line.dag, graph), "occupied");
        graph.graph.validate(line.profile);
        var ids = new HashSet<UUID>();
        var additions = new ArrayList<Device>();
        RegistrarGraphEdits.forEach(graph, (slot, binding) -> {
            var resolved = candidate(ctx.access(), line.id, binding.pos(), binding.block());
            require(resolved != null && binding.deviceId() != null && !binding.lost() && ids.add(binding.deviceId()), "stale");
            var partner = UniversalDeviceAdapter.connectedChestPartner(ctx.access().level(), binding.pos());
            require(partner == null || !graph.bound(partner), "occupied");
            var modes = RegistrarGraphEdits.modes(graph, slot.node());
            if (resolved.id() != null) {
                require(resolved.id().equals(binding.deviceId()) && resolved.front() == binding.frontFace()
                        && resolved.shared() == binding.shared(), "stale");
                require(ctx.library().device(resolved.id()).ports(line.id).equals(modes), "invalid");
                return;
            }
            require(!binding.shared() && ctx.library().device(binding.deviceId()) == null, "occupied");
            var device = new Device(binding.deviceId(), line.id, binding.pos(), binding.frontFace(), binding.block(), false, Map.of())
                    .withPorts(line.id, modes);
            var rejection = ctx.library().rejection(device);
            require(rejection == null, rejection);
            additions.add(device);
        });
        require(ctx.library().devices().size() + additions.size() <= RegistrarRegistry.MAX_DEVICES, "limit");
        return additions;
    }

    static void apply(ProbeScope scope, LiveLineData data, Line line, DagLineState graph) {
        var additions = validate(scope, data, line, graph);
        var ctx = RegistrarService.context(scope.player(), false);
        LiveLineService.replaceGraph(data, line, graph);
        additions.forEach(ctx.library()::put);
        ctx.dirty();
    }
}
