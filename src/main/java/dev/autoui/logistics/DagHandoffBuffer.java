package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagHandoffIndex.Endpoint;
import dev.autoui.logistics.DagHandoffIndex.PortUse;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.Direction;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.items.VanillaHopperItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Only a real, permission-checked storage face can be marked as a shared buffer. */
final class DagHandoffBuffer {
    private DagHandoffBuffer() {}

    record Storage(Object handler, Container inventory, Container partner, Set<Object> chemicalTanks) {
        boolean sharesBacking(Storage other) {
            if (handler == other.handler || inventory != null && inventory == other.inventory && partner == other.partner) return true;
            if (!other.chemicalTanks.isEmpty()) {
                for (var tank : chemicalTanks) {
                    if (other.chemicalTanks.contains(tank)) return true;
                }
            }
            return false;
        }

        static Storage of(Object handler, Container first, Container second) {
            if (handler instanceof ChemicalPort chemical) {
                var identities = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
                // A wider face can prove overlap within this window but is never scanned to exhaustion.
                int limit = Math.min(chemical.tanks(), ChemicalTransfer.TANKS_PER_STEP);
                for (int tank = 0; tank < limit; tank++) {
                    var identity = chemical.tankIdentity(tank);
                    if (identity != null) identities.add(identity);
                }
                return new Storage(chemical.backingIdentity(), null, null, identities);
            }
            // Subclasses can change the slot mapping; only unwrap implementations we know.
            var inventory = handler.getClass() == InvWrapper.class || handler.getClass() == VanillaHopperItemHandler.class
                    ? ((InvWrapper) handler).getInv() : null;
            if (first != null && second != null && inventory != null && inventory.getClass() == CompoundContainer.class) {
                var compound = (CompoundContainer) inventory;
                if (compound.contains(first) && compound.contains(second)) return new Storage(handler, first, second, Set.of());
            }
            return new Storage(handler, inventory, null, Set.of());
        }
    }

    static Map<PortUse, Storage> probe(ProbeScope scope, Endpoint endpoint) {
        var dag = endpoint.line().dag;
        var device = dag.devices.get(endpoint.node());
        // A locked or unloaded half must not reach capability lookup. Neither can prove a visible peer.
        if (physical(scope, dag, device) != BlockingReason.NONE) return Map.of();
        var level = scope.level();
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, device.pos());
        ChestBlockEntity first = null, second = null;
        if (partner != null) {
            if (!(level.getBlockEntity(device.pos()) instanceof ChestBlockEntity a)
                    || !(level.getBlockEntity(partner) instanceof ChestBlockEntity b) || b.isRemoved()
                    || !device.pos().equals(UniversalDeviceAdapter.connectedChestPartner(level, partner))) return Map.of();
            first = a;
            second = b;
        }
        var found = new HashMap<PortUse, Storage>();
        for (var use : endpoint.ports().keySet()) {
            var handler = storageHandler(scope, dag, device, use.type(), use.face(), use.output());
            if (handler == null) continue;
            try {
                found.put(use, Storage.of(handler, first, second));
            } catch (RuntimeException invalidCapability) {
                // This face cannot prove a connection; other faces remain available.
            }
        }
        return found;
    }

    /** Snapshot-only identity check; no simulations or writes are needed to compare sided handlers. */
    static Storage backing(ProbeScope scope, DagLineState dag, Edge edge, boolean output) {
        try {
            return backing(scope, DagDeviceAccess.port(scope, dag, edge, output));
        } catch (RuntimeException invalidCapability) {
            // Unknown backing cannot establish a causal connection.
            return null;
        }
    }

    static Storage backing(ProbeScope scope, DagLineState dag, Device device, MediaType type, Direction face) {
        try {
            return backing(scope, DagDeviceAccess.port(scope, device, type, face, true, dag));
        } catch (RuntimeException invalidCapability) {
            return null;
        }
    }

    private static Storage backing(ProbeScope scope, DagDeviceAccess.Port port) {
        if (port.status() != Availability.AVAILABLE || port.furnace() != null) return null;
        var level = scope.level();
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, port.pos());
        if (partner == null) return Storage.of(port.handler(), null, null);
        if (level.getBlockEntity(port.pos()) instanceof ChestBlockEntity first
                && level.getBlockEntity(partner) instanceof ChestBlockEntity second && !second.isRemoved()
                && port.pos().equals(UniversalDeviceAdapter.connectedChestPartner(level, partner))) {
            return Storage.of(port.handler(), first, second);
        }
        return null;
    }

    static BlockingReason eligibility(ProbeScope scope, DagLineState dag, int node) {
        var device = dag.devices.get(node);
        var availability = physical(scope, dag, device);
        if (availability != BlockingReason.NONE) return availability;
        for (var edge : dag.graph.edges()) {
            if (edge.from() != node && edge.to() != node) continue;
            boolean output = edge.from() == node;
            if (storageHandler(scope, dag, device, edge.type(), DagDeviceAccess.side(device, edge, output), output) != null) {
                return BlockingReason.NONE;
            }
        }
        for (var port : dag.ports.getOrDefault(node, List.of())) {
            var face = DagDeviceAccess.face(device, port.face());
            if (storageHandler(scope, dag, device, port.type(), face, false) != null
                    || storageHandler(scope, dag, device, port.type(), face, true) != null) {
                return BlockingReason.NONE;
            }
        }
        return BlockingReason.MISSING;
    }

    static BlockingReason edgeFace(ProbeScope scope, DagLineState dag, Device device, Edge edge, boolean output) {
        var availability = physical(scope, dag, device);
        if (availability != BlockingReason.NONE) return availability;
        return storageHandler(scope, dag, device, edge.type(), DagDeviceAccess.side(device, edge, output), output) != null
                ? BlockingReason.NONE : BlockingReason.MISSING;
    }

    private static BlockingReason physical(ProbeScope scope, DagLineState dag, Device device) {
        if (device == null || device.relay() || device.lost()) return BlockingReason.MISSING;
        try {
            var access = DagDeviceAccess.access(scope, device, dag);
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

    private static Object storageHandler(ProbeScope scope, DagLineState dag, Device device, MediaType type,
                                         Direction face, boolean output) {
        try {
            var port = DagDeviceAccess.port(scope, device, type, face, output, dag);
            if (port.status() != Availability.AVAILABLE) return null;
            boolean storage = type == MediaType.ENERGY && port.handler() instanceof IEnergyStorage energy
                    ? energy.getMaxEnergyStored() > 0 && (output ? energy.canExtract() : energy.canReceive())
                    : BufferCapacity.present(type, port.handler());
            return storage ? port.handler() : null;
        } catch (RuntimeException invalidCapability) {
            return null;
        }
    }
}
