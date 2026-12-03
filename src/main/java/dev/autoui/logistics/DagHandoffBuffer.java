package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.List;

/** Only a real, permission-checked storage face can be marked as a shared buffer. */
final class DagHandoffBuffer {
    private DagHandoffBuffer() {}

    static BlockingReason eligibility(ProbeScope scope, DagLineState dag, int node) {
        var device = dag.devices.get(node);
        var availability = physical(scope, dag, device);
        if (availability != BlockingReason.NONE) return availability;
        for (var edge : dag.graph.edges()) {
            if (edge.from() != node && edge.to() != node) continue;
            boolean output = edge.from() == node;
            if (hasStorage(scope, dag, device, edge.type(), face(device, edge, output), output)) return BlockingReason.NONE;
        }
        for (var port : dag.ports.getOrDefault(node, List.of())) {
            var face = DagDeviceAccess.face(port.face());
            if (hasStorage(scope, dag, device, port.type(), face, false) || hasStorage(scope, dag, device, port.type(), face, true)) {
                return BlockingReason.NONE;
            }
        }
        return BlockingReason.MISSING;
    }

    static BlockingReason edgeFace(ProbeScope scope, DagLineState dag, Device device, Edge edge, boolean output) {
        var availability = physical(scope, dag, device);
        if (availability != BlockingReason.NONE) return availability;
        return hasStorage(scope, dag, device, edge.type(), face(device, edge, output), output)
                ? BlockingReason.NONE : BlockingReason.MISSING;
    }

    private static Direction face(Device device, Edge edge, boolean output) {
        int face = output ? edge.fromFace() : edge.toFace();
        return face < 0 ? (output ? device.output() : device.input()) : DagDeviceAccess.face(face);
    }

    private static BlockingReason physical(ProbeScope scope, DagLineState dag, Device device) {
        if (device == null || device.relay()) return BlockingReason.MISSING;
        try {
            var access = DagDeviceAccess.access(scope, device.pos(), dag);
            if (access == Availability.INACCESSIBLE) return BlockingReason.INACCESSIBLE;
            if (access == Availability.UNLOADED) return BlockingReason.UNLOADED;
            if (access != Availability.AVAILABLE) return BlockingReason.MISSING;
            var entity = scope.level().getBlockEntity(device.pos());
            return entity == null || entity.isRemoved() || entity instanceof AbstractFurnaceBlockEntity
                    ? BlockingReason.MISSING : BlockingReason.NONE;
        } catch (RuntimeException invalidDevice) {
            return BlockingReason.MISSING;
        }
    }

    private static boolean hasStorage(ProbeScope scope, DagLineState dag, Device device, MediaType type,
                                      Direction face, boolean output) {
        try {
            var port = DagDeviceAccess.port(scope, device, type, face, output, dag.devices);
            if (port.status() != Availability.AVAILABLE) return false;
            return type == MediaType.ENERGY && port.handler() instanceof IEnergyStorage energy
                    ? energy.getMaxEnergyStored() > 0 && (output ? energy.canExtract() : energy.canReceive())
                    : BufferCapacity.present(type, port.handler());
        } catch (RuntimeException invalidCapability) {
            return false;
        }
    }
}
