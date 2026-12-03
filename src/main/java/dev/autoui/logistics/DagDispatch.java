package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.media.MediaTransferStatus;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.registries.BuiltInRegistries;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.slf4j.Logger;

/** Selects a bounded topological window and accounts for one turn across all media. */
final class DagDispatch {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final MediaType[] MEDIA = MediaType.values();

    private DagDispatch() {}

    static void run(ProbeScope scope, LiveLineData data, Line line) {
        var dag = line.dag;
        int count = dag.ordered.size();
        if (!line.running || count == 0) return;
        dag.transit.values().forEach(transit -> transit.moved = 0);
        int start = dag.nextEdge, window = Math.min(count, line.profile.maxEdgeAttempts());
        int[] visits = dag.turnVisits, remaining = dag.turnBudget;
        for (var type : MEDIA) {
            visits[type.ordinal()] = 0;
            remaining[type.ordinal()] = budget(line.profile, type);
        }
        long admitted = 0;
        boolean contended = false;
        for (int i = 0; i < window; i++) {
            int index = (start + i) % count;
            var edge = dag.ordered.get(index);
            int media = edge.type().ordinal();
            if (remaining[media] == 0 || !eligible(dag, edge)) continue;
            if (visits[media] >= remaining[media]) {
                contended = true;
                continue;
            }
            admitted |= 1L << index;
            visits[media]++;
        }
        dag.nextEdge = (start + (contended ? 1 : window)) % count;
        // The window rotates, but a downstream edge sees upstream delivery in the same turn.
        for (int i = 0; i < count && line.running; i++) {
            if ((admitted & 1L << i) == 0) continue;
            var edge = dag.ordered.get(i);
            int media = edge.type().ordinal();
            if (remaining[media] <= 0 || !eligible(dag, edge)) continue;
            int allowance = Math.max(1, remaining[media] / visits[media]--);
            var observation = dag.edge(edge.id());
            try {
                remaining[media] -= step(scope, data, line, edge, observation, allowance);
            } catch (RuntimeException unusableCapability) {
                observation.state = "unavailable";
            }
            if (edge.type() == MediaType.ITEM && observation.moved > 0) {
                long tick = scope.level().getGameTime();
                if (dag.itemOutput(edge.to())) line.telemetry.recordFeed(tick, observation.moved);
                else line.telemetry.recordOutput(tick, observation.moved);
            }
        }
    }

    private static boolean eligible(DagLineState dag, Edge edge) {
        var observation = dag.transit.get(edge.id());
        return edge.enabled() && (observation == null || observation.fault == null);
    }

    static int budget(ExecutionProfile profile, MediaType type) {
        return switch (type) {
            case ITEM -> profile.maxItems();
            case FLUID -> profile.maxFluid();
            case ENERGY -> profile.maxEnergy();
        };
    }

    private static int step(ProbeScope scope, LiveLineData data, Line line, Edge edge, Transit observation, int budget) {
        var dag = line.dag;
        observation.state = "waiting";
        if (edge.type() != MediaType.FLUID && !open(scope, dag, edge, observation)) return 0;
        var from = DagDeviceAccess.port(scope, dag, edge, true);
        if (from.status() != Availability.AVAILABLE) {
            observation.state = DagDeviceAccess.diagnostic(from.status());
            return 0;
        }
        if (edge.type() == MediaType.FLUID) {
            boolean fingerprint = dag.needsFluidFingerprint(edge);
            var result = MediaCapabilityAdapter.transferFluid((IFluidHandler) from.handler(), budget, sample -> {
                String hash = null;
                if (fingerprint) {
                    try {
                        hash = FluidIdentity.componentHash(sample, scope.level().registryAccess());
                    } catch (IllegalArgumentException unsavableComponent) {
                        // ID-wide filters can still handle variants with transient components.
                    }
                }
                return dag.graph.route(edge.from(), edge.type(), edge.fromFace(), FluidIdentity.id(sample), hash) == edge.id();
            }, observation.nextFluidTank, () -> {
                if (!open(scope, dag, edge, observation)) return null;
                var to = destination(scope, dag, edge, from, observation);
                return to == null ? null : (IFluidHandler) to.handler();
            });
            observation.nextFluidTank = result.nextSourceTank();
            return observeMedia(data, line, edge, observation, result.status(), result.moved(), result.returned(), result.lost());
        }
        var to = destination(scope, dag, edge, from, observation);
        if (to == null) return 0;
        if (edge.type() == MediaType.ENERGY) {
            var result = MediaCapabilityAdapter.transferEnergy((IEnergyStorage) from.handler(), (IEnergyStorage) to.handler(), budget);
            return observeMedia(data, line, edge, observation, result.status(), result.moved(), result.returned(), result.lost());
        }
        return DagItemExecution.transfer(data, observation, (IItemHandler) from.handler(), (IItemHandler) to.handler(),
                stack -> dag.graph.route(edge.from(), edge.type(), edge.fromFace(),
                        BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), null) == edge.id(),
                stack -> to.accepts(scope, stack), budget);
    }

    private static boolean open(ProbeScope scope, DagLineState dag, Edge edge, Transit observation) {
        if (edge.relay() == DagGraph.NO_RELAY) return true;
        var status = DagDeviceAccess.relayState(scope, dag.devices.get(edge.relay()));
        if ("ok".equals(status)) return true;
        observation.state = status;
        return false;
    }

    private static DagDeviceAccess.Port destination(ProbeScope scope, DagLineState dag, Edge edge,
                                                     DagDeviceAccess.Port from, Transit observation) {
        var to = DagDeviceAccess.port(scope, dag, edge, false);
        if (to.status() == Availability.AVAILABLE && from.handler() != to.handler()) return to;
        observation.state = to.status() == Availability.AVAILABLE ? "unavailable" : DagDeviceAccess.diagnostic(to.status());
        return null;
    }

    private static int observeMedia(LiveLineData data, Line line, Edge edge, Transit observation,
                                    MediaTransferStatus status, int moved, int returned, int lost) {
        if ("waiting".equals(observation.state)) observation.state = switch (status) {
            case MOVED -> "running";
            case EMPTY -> "empty";
            case BLOCKED -> "blocked";
            case REJECTED -> "rejected";
            case UNAVAILABLE -> "unavailable";
        };
        observation.moved = moved;
        if (lost > 0) {
            observation.fault = "lost";
            observation.lost = lost;
            line.running = line.desiredRunning = false;
            data.setDirty();
            LOGGER.warn("Stopped AutoUI {}: edge {} lost or could not account for {} {} units",
                    line.id, edge.id(), lost, edge.type());
        }
        return moved + returned + lost;
    }
}
