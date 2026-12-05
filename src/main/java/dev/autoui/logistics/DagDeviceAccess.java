package dev.autoui.logistics;

import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.VanillaCookingFace;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

final class DagDeviceAccess {
    record Port(Availability status, Object handler, VanillaCookingFace cooking, BlockPos pos, Object singleChemicalTank,
                Object capabilityGeneration, DagEndpointWork.Meter meter) {
        Port(Availability status, Object handler, VanillaCookingFace cooking, BlockPos pos) {
            this(status, handler, cooking, pos, null);
        }

        Port(Availability status, Object handler, VanillaCookingFace cooking, BlockPos pos, Object singleChemicalTank) {
            this(status, handler, cooking, pos, singleChemicalTank, null);
        }

        Port(Availability status, Object handler, VanillaCookingFace cooking, BlockPos pos, Object singleChemicalTank,
             Object capabilityGeneration) {
            this(status, handler, cooking, pos, singleChemicalTank, capabilityGeneration, null);
        }

        void ready() { if (meter != null) meter.ready(); }

        boolean accepts(ProbeScope scope, ItemStack stack) {
            if (cooking == null) return true;
            if (cooking.ingredientSlot() < 0) return stack != null && !stack.isEmpty();
            return meter == null ? cooking.acceptsInput(scope.level(), stack)
                    : meter.probe(() -> cooking.acceptsInput(scope.level(), stack));
        }
    }

    private DagDeviceAccess() {}

    /** Only confirms native handle lifetime. Permissions and partner reservations still need a live access check. */
    static boolean generationCurrent(Port port) {
        return port != null && port.status() == Availability.AVAILABLE
                && port.capabilityGeneration() instanceof DagCapabilityCache.Generation generation && generation.current;
    }

    static boolean canPair(ProbeScope scope, Port from, Port to, boolean array) {
        return canPair(scope, from, to, array, null);
    }

    static boolean canPair(ProbeScope scope, Port from, Port to, boolean array, Consumer<Boolean> accessing) {
        if (DagEndpointWork.raw(from.handler()) == DagEndpointWork.raw(to.handler())
                || from.singleChemicalTank() != null && from.singleChemicalTank() == to.singleChemicalTank()
                || array && !ControllerAccess.inRange(from.pos(), to.pos(), scope.linkRadius())) return false;
        if (from.handler() instanceof ChemicalPort a && to.handler() instanceof ChemicalPort b) {
            if (accessing != null) accessing.accept(true);
            var source = a.backingIdentity();
            if (accessing != null) accessing.accept(false);
            return source != b.backingIdentity();
        }
        return true;
    }

    static BlockHitResult pick(ServerPlayer player) {
        double reach = Math.min(5, player.blockInteractionRange());
        var start = player.getEyePosition();
        var end = start.add(player.getViewVector(1).scale(reach));
        double margin = 0.000001; // Vanilla's traversal extends slightly past both endpoints.
        var min = BlockPos.containing(Math.min(start.x, end.x) - margin, Math.min(start.y, end.y) - margin,
                Math.min(start.z, end.z) - margin);
        var max = BlockPos.containing(Math.max(start.x, end.x) + margin, Math.max(start.y, end.y) + margin,
                Math.max(start.z, end.z) + margin);
        if (!player.serverLevel().hasChunksAt(min, max)) return null;
        return player.pick(reach, 1, false) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? hit : null;
    }

    static String diagnostic(Availability status) {
        return switch (status) {
            case AVAILABLE -> "ok";
            case INACCESSIBLE -> "denied";
            case OUT_OF_RANGE -> "out_of_range";
            default -> "unavailable";
        };
    }

    /** Pure scope/loaded-block check used even before a line has an observed transfer. */
    static boolean outOfRange(ProbeScope scope, BlockPos pos) {
        return scope != null && scope.anchored() && (!scope.contains(pos) || hasOutsidePartner(scope, pos));
    }

    private static boolean hasOutsidePartner(ProbeScope scope, BlockPos pos) {
        if (scope.contains(pos, 1) || FactoryController.loadedChunk(scope.level(), pos) == null) return false;
        var partner = UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos);
        return partner != null && !scope.contains(partner);
    }

    static Availability access(ProbeScope scope, BlockPos pos, Map<Integer, Device> devices) {
        return access(scope, pos, partner -> activelyBound(devices, partner));
    }

    private static boolean activelyBound(Map<Integer, Device> devices, BlockPos pos) {
        return devices.values().stream().anyMatch(device -> !device.lost() && pos.equals(device.pos()));
    }

    static Availability access(ProbeScope scope, BlockPos pos, DagLineState dag) {
        return access(scope, pos, dag::bound);
    }

    static Availability access(ProbeScope scope, Device device, DagLineState dag) {
        return access(scope, device, dag::bound);
    }

    private static Availability access(ProbeScope scope, Device device, Predicate<BlockPos> bound) {
        if (device.lost()) return Availability.MISSING;
        if (device.deviceId() != null) {
            var status = scope.check(device.pos());
            if (status != Availability.AVAILABLE) return status;
            if (hasOutsidePartner(scope, device.pos())) return Availability.OUT_OF_RANGE;
            // Observe the loaded binding even if the replacement would fail a lock or chest-partner check.
            if (!matchesWorld(scope, device)) return Availability.MISSING;
        }
        var status = access(scope, device.pos(), bound);
        return status == Availability.AVAILABLE && device.deviceId() == null && !matchesWorld(scope, device)
                ? Availability.MISSING : status;
    }

    private static boolean matchesWorld(ProbeScope scope, Device device) {
        var level = scope.level();
        var id = device.deviceId();
        if (id == null) return device.block().equals(UniversalDeviceAdapter.blockId(level, device.pos()));
        var data = LiveLineData.existing(level);
        var host = data == null ? null : data.findController(scope.hostId());
        if (host == null) return false;
        var at = host.registrar.at(device.pos());
        if (RegistrarWorldEvents.pendingLoss(level, at)) {
            if (scope.canWrite()) RegistrarWorldEvents.recordLoss(level, data, at);
            return false;
        }
        if (at != null && !RegistrarGraphEdits.matches(at.device(), device)) return false;
        // Only the blueprint preflight can inspect an unpublished UUID.
        if (at == null && (scope.replacedLine == null || data.registrar.hasDevice(id))) return false;
        if (device.block().equals(UniversalDeviceAdapter.blockId(level, device.pos()))) return true;
        if (at != null && scope.canWrite()) RegistrarWorldEvents.recordLoss(level, data, at);
        return false;
    }

    private static Availability access(ProbeScope scope, BlockPos pos, Predicate<BlockPos> bound) {
        var status = UniversalDeviceAdapter.containerAccessQuietly(scope, pos);
        if (status != Availability.AVAILABLE) return status;
        var partner = UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos);
        if (partner == null) return Availability.AVAILABLE;
        var data = LiveLineData.existing(scope.level());
        var host = data == null ? null : data.findController(scope.hostId());
        // NeoForge exposes both halves through this port; prevent duplicate access within this host.
        return bound.test(partner) || host != null && (host.registrar.at(partner) != null || host.nativeBound(partner, scope.replacedLine))
                ? Availability.INACCESSIBLE : Availability.AVAILABLE;
    }

    static Direction face(Device device, int code) { return RelativeFace.fromCode(code).resolve(device.frontFace()); }

    static Port port(ProbeScope scope, DagLineState dag, Edge edge, boolean output) {
        return port(scope, dag, edge, output, 0);
    }

    static Port port(ProbeScope scope, DagLineState dag, Edge edge, boolean output, int member) {
        return port(scope, dag, edge, output, member, null);
    }

    private static Port port(ProbeScope scope, DagLineState dag, Edge edge, boolean output, int member, DagEndpointWork work) {
        int node = output ? edge.from() : edge.to();
        var device = dag.device(node, member);
        return port(scope, device, edge.type(), side(device, edge, output), output,
                edge.fromFace() == DagGraph.DEFAULT_FACE, access(scope, device, dag), dag, work);
    }

    static Port probeMember(ProbeScope scope, DagLineState dag, Edge edge, boolean output, int member) {
        return probeMember(scope, dag, edge, output, member, null);
    }

    static Port probeMember(ProbeScope scope, DagLineState dag, Edge edge, boolean output, int member, DagEndpointWork work) {
        int node = output ? edge.from() : edge.to();
        try {
            var port = port(scope, dag, edge, output, member, work);
            dag.observeMember(node, member, port.status());
            return port;
        } catch (Deferred deferred) {
            throw deferred;
        } catch (RuntimeException unusableCapability) {
            dag.observeMember(node, member, Availability.AVAILABLE);
            dag.memberFault(node, member, edge.id(), true);
            return new Port(Availability.MISSING, null, null, null);
        }
    }

    static Port port(ProbeScope scope, Map<Integer, Device> devices, Edge edge, boolean output) {
        var device = devices.get(output ? edge.from() : edge.to());
        return port(scope, device, edge.type(), side(device, edge, output), output,
                edge.fromFace() == DagGraph.DEFAULT_FACE, access(scope, device, partner -> activelyBound(devices, partner)), null);
    }

    static Direction side(Device device, Edge edge, boolean output) {
        int face = output ? edge.fromFace() : edge.toFace();
        return face < 0 ? (output ? device.output() : device.input()) : face(device, face);
    }

    static Port port(ProbeScope scope, Device device, MediaType type, Direction face, boolean output, Map<Integer, Device> devices) {
        return port(scope, device, type, face, output, false,
                access(scope, device, partner -> activelyBound(devices, partner)), null);
    }

    static Port port(ProbeScope scope, Device device, MediaType type, Direction face, boolean output, DagLineState dag) {
        return port(scope, device, type, face, output, false, access(scope, device, dag), dag);
    }

    static Port inspectPlacement(ProbeScope scope, DagLineState dag, Device device, Edge edge, boolean output) {
        return port(scope, device, edge.type(), side(device, edge, output), output, false, access(scope, device.pos(), dag), null);
    }

    private static Port port(ProbeScope scope, Device device, MediaType type, Direction face, boolean output,
                             boolean legacy, Availability status, DagLineState dag) {
        return port(scope, device, type, face, output, legacy, status, dag, null);
    }

    private static Port port(ProbeScope scope, Device device, MediaType type, Direction face, boolean output,
                             boolean legacy, Availability status, DagLineState dag, DagEndpointWork work) {
        if (status != Availability.AVAILABLE) return new Port(status, null, null, null);
        var level = scope.level();
        var pos = device.pos();
        if (face == null || device.relay()) return new Port(Availability.MISSING, null, null, null);
        var meter = work == null ? null : work.meter(pos, face, type);
        if (meter != null) meter.ready();
        var lookup = new DagCapabilityCache.Probe(scope, dag, device, face);
        if (type == MediaType.FLUID) {
            if (work != null && work.budgeted()) {
                var value = lookup.get(Capabilities.FluidHandler.BLOCK, meter);
                return value == null ? new Port(Availability.MISSING, null, null, null)
                        : new Port(Availability.AVAILABLE, meter.fluids(value), null, pos, null, lookup.generation(), meter);
            }
            var probe = MediaCapabilityAdapter.probeFluid(scope, pos, face, () -> lookup.get(Capabilities.FluidHandler.BLOCK, meter));
            var value = probe.value();
            return new Port(probe.status(), meter == null || value == null ? value : meter.fluids(value),
                    null, pos, null, lookup.generation(), meter);
        }
        if (type == MediaType.ENERGY) {
            if (work != null && work.budgeted()) {
                var value = lookup.get(Capabilities.EnergyStorage.BLOCK, meter);
                return value == null ? new Port(Availability.MISSING, null, null, null)
                        : new Port(Availability.AVAILABLE, meter.energy(value), null, pos, null, lookup.generation(), meter);
            }
            var probe = MediaCapabilityAdapter.probeEnergy(scope, pos, face, () -> lookup.get(Capabilities.EnergyStorage.BLOCK, meter));
            var value = probe.value();
            return new Port(probe.status(), meter == null || value == null ? value : meter.energy(value),
                    null, pos, null, lookup.generation(), meter);
        }
        if (type == MediaType.CHEMICAL) {
            var handler = meter == null ? ChemicalCapabilities.block(level, pos, face, lookup::get)
                    : ChemicalCapabilities.block(level, pos, face, capability -> lookup.get(capability, meter), meter::probe);
            if (handler != null && meter != null) handler = meter.chemicals(handler);
            int tanks = handler == null ? 0 : handler.tanks();
            return tanks <= 0 ? new Port(Availability.MISSING, null, null, null)
                    : new Port(Availability.AVAILABLE, handler, null, pos, tanks == 1 ? handler.tankIdentity(0) : null,
                            lookup.generation(), meter);
        }
        IItemHandler raw = lookup.get(Capabilities.ItemHandler.BLOCK, meter);
        if (raw == null) return new Port(Availability.MISSING, null, null, null);
        var handler = meter == null ? raw : meter.items(raw);
        if (handler.getSlots() <= 0) return new Port(Availability.MISSING, null, null, null);
        var cooking = UniversalDeviceAdapter.vanillaCookingFace(level.getBlockEntity(pos), raw, face);
        if (legacy && cooking != null) {
            handler = cooking.legacyPort(handler, output);
            if (handler == null) return new Port(Availability.INACCESSIBLE, null, null, null);
        }
        return new Port(Availability.AVAILABLE, handler, cooking, pos, null, lookup.generation(), meter);
    }

    static Availability relayAvailability(ProbeScope scope, Device device) {
        if (device.lost()) return Availability.MISSING;
        var status = scope.check(device.pos());
        if (status != Availability.AVAILABLE) return status;
        return device.relay() && matchesWorld(scope, device)
                && scope.level().getBlockEntity(device.pos()) instanceof StockRelay.Entity relay && !relay.isRemoved()
                ? Availability.AVAILABLE : Availability.MISSING;
    }

    static String relayState(ProbeScope scope, Device device) {
        var status = relayAvailability(scope, device);
        if (status != Availability.AVAILABLE) return diagnostic(status);
        var view = new ScopedBlocks(scope);
        for (var direction : Direction.values()) {
            var neighbor = device.pos().relative(direction);
            var state = view.getBlockState(neighbor);
            if (state.getSignal(view, neighbor, direction) > 0) return "ok";
            if (!state.isRedstoneConductor(view, neighbor)) continue;
            // Match vanilla's one-block conduction without fetching inaccessible or unloaded neighbors.
            for (var face : Direction.values()) {
                var emitter = neighbor.relative(face);
                if (!device.pos().equals(emitter) && view.getBlockState(emitter).getDirectSignal(view, emitter, face) > 0) return "ok";
            }
        }
        return "gated";
    }

    /** Redstone wire can ask for more neighboring states while supplying its own signal. */
    private record ScopedBlocks(ProbeScope scope) implements BlockGetter {
        @Override public int getHeight() { return scope.level().getHeight(); }
        @Override public int getMinBuildHeight() { return scope.level().getMinBuildHeight(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) {
            return scope.check(pos) == Availability.AVAILABLE ? scope.level().getBlockEntity(pos) : null;
        }
        @Override public BlockState getBlockState(BlockPos pos) {
            return scope.check(pos) == Availability.AVAILABLE ? scope.level().getBlockState(pos) : Blocks.AIR.defaultBlockState();
        }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    }
}
