package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static dev.autoui.logistics.RegistrarService.require;

final class RegistrarBlueprint {
    private RegistrarBlueprint() {}

    record BlueprintBinding(UUID id, Direction front, boolean shared, RegistrarPorts draft) {}

    static BlueprintBinding candidate(ProbeScope scope, String expectedLine, BlockPos pos, ResourceLocation block) {
        if (scope == null || scope.player() == null || RegistrarService.access(scope, pos) != Availability.AVAILABLE
                || block == null || !block.equals(UniversalDeviceAdapter.blockId(scope.level(), pos))) return null;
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
        return validate(context(scope, data, line), line, graph);
    }

    private static RegistrarService.Context context(ProbeScope scope, LiveLineData data, Line line) {
        var ctx = scope == null || scope.player() == null ? null : RegistrarService.context(scope.player(), false);
        require(ctx != null && scope.sameAuthority(ctx.access()) && ctx.data() == data && ctx.owner().active() == line, "denied");
        return ctx;
    }

    private static List<Device> validate(RegistrarService.Context ctx, Line line, DagLineState graph) {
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
            additions.add(device);
        });
        ctx.library().validateWrites(additions);
        return additions;
    }

    static void apply(ProbeScope scope, LiveLineData data, Line line, DagLineState graph,
                      FactoryController.Entity controller, UUID expectedRevision, Map<BlockPos, Identity> identities) {
        apply(scope, data, line, graph, controller, expectedRevision, identities, () -> {});
    }

    static void apply(ProbeScope scope, LiveLineData data, Line line, DagLineState graph,
                      FactoryController.Entity controller, UUID expectedRevision, Map<BlockPos, Identity> identities,
                      Runnable beforePublish) {
        var ctx = context(scope, data, line);
        require(ownsController(ctx, controller) && line.graphRevision.equals(expectedRevision), "stale");
        long libraryRevision = ctx.library().revision();
        var additions = validate(ctx, line, graph);
        // The placement checks may call modded access hooks. Verify live authority again before any write.
        var current = context(scope, data, line);
        require(current.owner() == ctx.owner() && ownsController(current, controller)
                && line.graphRevision.equals(expectedRevision) && current.library().revision() == libraryRevision, "stale");
        // Check every previewed instance after the last callback, without lazy BE lookups or capability probes.
        var level = current.access().level();
        RegistrarGraphEdits.forEach(graph, (slot, binding) ->
                require(sameInstance(level, binding, identities.get(binding.pos())), "stale"));
        beforePublish.run();
        LiveLineService.replaceGraph(data, line, graph);
        current.library().putAll(additions);
        current.dirty();
    }

    private static boolean sameInstance(ServerLevel level, DagLineState.Device binding, Identity identity) {
        if (identity == null) return false;
        var pos = binding.pos();
        var entity = identity.entity().get();
        var chunk = loadedChunk(level, pos);
        if (entity == null || chunk == null || chunk.getBlockEntities().get(pos) != entity
                || !binding.block().equals(BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(pos).getBlock()))) return false;
        var partner = identity.partner();
        if (!Objects.equals(partner, UniversalDeviceAdapter.connectedChestPartner(level, pos))) return false;
        if (partner == null) return true;
        var paired = identity.pairedEntity().get();
        var pairedChunk = loadedChunk(level, partner);
        return paired != null && pairedChunk != null && pairedChunk.getBlockEntities().get(partner) == paired
                && pos.equals(UniversalDeviceAdapter.connectedChestPartner(level, partner));
    }

    private static LevelChunk loadedChunk(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
    }

    private static boolean ownsController(RegistrarService.Context ctx, FactoryController.Entity controller) {
        return controller != null && controller == FactoryController.loaded(ctx.access().level(), ctx.owner().controllerPos)
                && controller.ownedBy(ctx.library().owner());
    }
}
