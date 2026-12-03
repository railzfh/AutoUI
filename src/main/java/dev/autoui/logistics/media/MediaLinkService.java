package dev.autoui.logistics.media;

import dev.autoui.logistics.ControllerAccess;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.LiveLineService;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.AmountPair;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.media.MediaLineSection.Link;
import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import dev.autoui.logistics.media.MediaLinkSpec.Side;
import dev.autoui.logistics.media.MediaLinkSpec.Validation;
import dev.autoui.logistics.media.MediaSnapshot.Port;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidUtil;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

import java.util.function.Function;
import java.util.function.Predicate;

/** Server-thread edits, observation and transfer for FE and fluid. */
public final class MediaLinkService {
    private static final int TELEMETRY_TANK_LIMIT = FluidTransfer.TANKS_PER_STEP / 2;

    private MediaLinkService() {}

    public enum Edit {
        UPDATED, STALE_LINE, UNAUTHORIZED, INVALID, INCOMPLETE, CHOOSE_BLOCK, SAME_BLOCK, OUT_OF_RANGE,
        ENDPOINT_UNLOADED, ENDPOINT_MISSING, ENDPOINT_INACCESSIBLE, HOLD_FLUID, CONTROLLER_REQUIRED, CONTROLLER_RANGE
    }

    public static Edit apply(ServerPlayer player, MediaRequest request) {
        if (!LiveLineService.allowed(player)) return Edit.UNAUTHORIZED;
        if (!request.valid()) return Edit.INVALID;
        var data = LiveLineData.get(player.serverLevel());
        var section = data.activeMedia(player.getUUID(), request.expectedLine());
        if (section == null) return Edit.STALE_LINE;
        var link = section.link(request.kind());
        var spec = link.spec;
        switch (request.action()) {
            case START -> {
                if (spec.validate() != Validation.VALID) return Edit.INCOMPLETE;
                if (!ControllerAccess.canStartMedia(player, request.expectedLine())) return Edit.CONTROLLER_REQUIRED;
                link.start();
            }
            case STOP -> link.pause();
            case CLEAR -> link.configure(null, null, spec.kind().defaultBudget(), null);
            case BIND_SOURCE, BIND_TARGET -> {
                var edit = bind(player, link, request.action() == MediaAction.BIND_SOURCE);
                if (edit != Edit.UPDATED) return edit;
            }
            case SET_HELD_FILTER, CLEAR_FILTER -> {
                FluidFilter filter = null;
                if (request.action() == MediaAction.SET_HELD_FILTER) {
                    var held = FluidUtil.getFluidContained(player.getMainHandItem());
                    if (held.isEmpty()) return Edit.HOLD_FLUID;
                    try {
                        filter = new FluidFilter(fluidId(held.get()));
                    } catch (IllegalArgumentException e) {
                        return Edit.INVALID;
                    }
                }
                link.configure(spec.source(), spec.target(), spec.budget(), filter);
            }
        }
        data.setDirty();
        return Edit.UPDATED;
    }

    private static Edit bind(ServerPlayer player, Link link, boolean source) {
        if (!(player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit)
                || hit.getType() != HitResult.Type.BLOCK) return Edit.CHOOSE_BLOCK;
        var pos = hit.getBlockPos();
        var issue = ControllerAccess.bindingIssue(player, pos);
        if (issue != null) return "controller_range".equals(issue) ? Edit.CONTROLLER_RANGE : Edit.CONTROLLER_REQUIRED;
        var bound = new Endpoint(pos.getX(), pos.getY(), pos.getZ(), Side.valueOf(hit.getDirection().name()));
        var spec = link.spec;
        var from = source ? bound : spec.source();
        var to = source ? spec.target() : bound;
        if (from != null && to != null) {
            var validation = new MediaLinkSpec(spec.id(), spec.kind(), from, to, false, spec.budget(), spec.fluidFilter()).validate();
            if (validation == Validation.SAME_BLOCK) return Edit.SAME_BLOCK;
            if (validation == Validation.OUT_OF_RANGE) return Edit.OUT_OF_RANGE;
            if (validation != Validation.VALID) return Edit.INVALID;
        }
        var scope = ControllerAccess.player(player.serverLevel(), player);
        var availability = switch (spec.kind()) {
            case ENERGY -> MediaCapabilityAdapter.probeEnergy(scope, pos, hit.getDirection()).status();
            case FLUID -> MediaCapabilityAdapter.probeFluid(scope, pos, hit.getDirection()).status();
        };
        if (availability != Availability.AVAILABLE) return switch (availability) {
            case UNLOADED -> Edit.ENDPOINT_UNLOADED;
            case INACCESSIBLE -> Edit.ENDPOINT_INACCESSIBLE;
            default -> Edit.ENDPOINT_MISSING;
        };
        link.configure(from, to, spec.budget(), spec.fluidFilter());
        return Edit.UPDATED;
    }

    public static void runCycle(ProbeScope scope, LiveLineData data, MediaLineSection section, MediaKind kind) {
        var link = section.link(kind);
        link.start();
        inspect(scope, link, true);
        if (!link.spec.enabled()) data.setDirty(); // A loss may have cancelled persisted resume intent.
    }

    /** Refresh paused endpoint readings for the selected line without taking a transfer turn. */
    public static void inspectPaused(ProbeScope scope, MediaLineSection section) {
        for (var kind : MediaKind.values()) {
            var link = section.link(kind);
            if (!link.spec.enabled() && (link.spec.source() != null || link.spec.target() != null)) inspect(scope, link, false);
        }
    }

    private static void inspect(ProbeScope scope, Link link, boolean transfer) {
        var spec = link.spec;
        long tick = scope.level().getGameTime();
        if (transfer && spec.validate() != Validation.VALID) {
            link.record(tick, MediaTransferStatus.UNAVAILABLE, 0, 0);
            return;
        }
        switch (spec.kind()) {
            case ENERGY -> {
                var from = probe(scope, spec.source(), MediaCapabilityAdapter::probeEnergy);
                var to = probe(scope, spec.target(), MediaCapabilityAdapter::probeEnergy);
                if (transfer && from.handle() != null && to.handle() != null) {
                    var result = MediaCapabilityAdapter.transferEnergy(from.handle(), to.handle(), spec.budget());
                    link.record(tick, result.status(), result.moved(), result.lost());
                } else if (transfer) link.record(tick, MediaTransferStatus.UNAVAILABLE, 0, 0);
                link.source = from.reading(MediaLinkService::energyStorage);
                link.target = to.reading(MediaLinkService::energyStorage);
            }
            case FLUID -> {
                var from = probe(scope, spec.source(), MediaCapabilityAdapter::probeFluid);
                var to = probe(scope, spec.target(), MediaCapabilityAdapter::probeFluid);
                if (transfer && from.handle() != null && to.handle() != null) {
                    Predicate<FluidStack> filter = spec.fluidFilter() == null ? null : stack -> spec.fluidFilter().matches(fluidId(stack));
                    var result = MediaCapabilityAdapter.transferFluid(from.handle(), to.handle(), spec.budget(), filter, link.nextSourceTank);
                    link.nextSourceTank = result.nextSourceTank();
                    link.record(tick, result.status(), result.moved(), result.lost());
                } else if (transfer) link.record(tick, MediaTransferStatus.UNAVAILABLE, 0, 0);
                link.source = from.reading(MediaLinkService::fluidStorage);
                link.target = to.reading(MediaLinkService::fluidStorage);
            }
        }
    }

    private static String fluidId(FluidStack stack) { return BuiltInRegistries.FLUID.getKey(stack.getFluid()).toString(); }

    private interface Probe<T> {
        ProbeResult<T> at(ProbeScope scope, BlockPos pos, Direction side);
    }

    private record Observation<T>(Endpoint endpoint, Availability availability, ResourceLocation blockId, T handle) {
        Port reading(Function<T, AmountPair> storage) {
            AmountPair totals = null;
            if (handle != null) {
                try {
                    totals = storage.apply(handle);
                } catch (RuntimeException unreadable) {
                    // A mod may expose a valid port but be unable to provide telemetry this tick.
                }
            }
            return new Port(endpoint, blockId, availability, totals == null ? -1 : totals.current(), totals == null ? -1 : totals.capacity());
        }
    }

    private static <T> Observation<T> probe(ProbeScope scope, Endpoint endpoint, Probe<T> probe) {
        if (endpoint == null) return new Observation<>(null, Availability.UNBOUND, null, null);
        var level = scope.level();
        var pos = new BlockPos(endpoint.x(), endpoint.y(), endpoint.z());
        ProbeResult<T> result;
        try {
            result = probe.at(scope, pos, Direction.valueOf(endpoint.side().name()));
        } catch (RuntimeException unavailableCapability) {
            return new Observation<>(endpoint, Availability.UNKNOWN, null, null);
        }
        boolean readable = result.isAvailable() || result.status() != Availability.UNLOADED
                && scope.check(pos) == Availability.AVAILABLE;
        var block = readable && level.hasChunkAt(pos) ? BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()) : null;
        return new Observation<>(endpoint, result.status(), block, result.isAvailable() ? result.value() : null);
    }

    private static AmountPair energyStorage(IEnergyStorage storage) {
        return UniversalDeviceAdapter.summarizeEnergyAmounts(storage.getEnergyStored(), storage.getMaxEnergyStored());
    }

    private static AmountPair fluidStorage(IFluidHandler storage) {
        int tanks = storage.getTanks();
        // Only read totals when transfer plus telemetry can stay within one window per endpoint.
        if (tanks > TELEMETRY_TANK_LIMIT) return null;
        return UniversalDeviceAdapter.summarizeTanks(tanks, tank -> {
            var stack = storage.getFluidInTank(tank);
            return stack == null ? 0 : stack.getAmount();
        }, storage::getTankCapacity);
    }
}
