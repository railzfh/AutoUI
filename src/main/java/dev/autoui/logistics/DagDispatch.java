package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.media.MediaTransferStatus;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.slf4j.Logger;

import java.util.function.Predicate;
import java.util.function.Supplier;

/** Arbitrates a bounded turn in policy order, with a topological window within each bucket. */
final class DagDispatch {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final MediaType[] MEDIA = MediaType.values();
    private static final EdgeStep WORLD = DagDispatch::worldStep;

    private DagDispatch() {}

    @FunctionalInterface
    interface EdgeStep {
        int step(ProbeScope scope, LiveLineData data, Line line, Edge edge, Transit observation, int budget);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line) {
        run(scope, data, line, WORLD);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line, EdgeStep transfer) {
        var dag = line.dag;
        int count = dag.ordered.size(), attempts = line.profile.maxEdgeAttempts();
        if (!line.running || count == 0) return;
        int[] visits = dag.turnVisits, remaining = dag.turnBudget;
        for (var type : MEDIA) {
            dag.feedbackReceipts[type.ordinal()] = 0;
            remaining[type.ordinal()] = budget(line.profile, type);
        }
        long eligible = 0;
        for (int i = 0; i < count; i++) {
            var edge = dag.ordered.get(i);
            var observation = dag.transit.get(edge.id());
            if (observation != null) observation.moved = 0;
            if (edge.enabled() && remaining[edge.type().ordinal()] > 0 && (observation == null || observation.fault == null)) {
                eligible |= 1L << i;
            }
        }
        if (eligible == 0 || attempts == 0) return;
        long awake = includeQuietProbe(dag, eligible, attempts);
        long untried = eligible, quiet = 0;
        for (int pass = 0; pass < 2 && attempts > 0 && line.running; pass++) {
            for (int bucket = 0; bucket < DagGraph.SCHEDULE_BUCKETS && attempts > 0 && line.running; bucket++) {
                int start = dag.graph.bucketStart(bucket), end = dag.graph.bucketStart(bucket + 1);
                long candidates = awake & (before(end) ^ before(start));
                int cursor = Math.max(start, dag.bucketCursors[bucket]);
                boolean firstWindow = true;
                while (candidates != 0 && attempts > 0 && line.running) {
                    for (var type : MEDIA) visits[type.ordinal()] = 0;
                    long admitted = 0;
                    int slots = attempts, next = -1;
                    long tailMask = ~before(cursor);
                    for (long rest = candidates; rest != 0; ) {
                        long tail = rest & tailMask;
                        long bit = Long.lowestOneBit(tail != 0 ? tail : rest);
                        rest ^= bit;
                        int index = Long.numberOfTrailingZeros(bit);
                        var edge = dag.ordered.get(index);
                        int media = edge.type().ordinal();
                        if (remaining[media] == 0 || feedbackBlocked(dag, edge)
                                || waitsForCompetitor(dag, index, media, untried)) continue;
                        if (slots == 0 || visits[media] >= remaining[media]) {
                            if (next < 0) next = index;
                            if (slots == 0) break;
                            continue;
                        }
                        admitted |= bit;
                        visits[media]++;
                        slots--;
                    }
                    if (admitted == 0) break;
                    if (firstWindow && next >= 0) dag.bucketCursors[bucket] = next;
                    firstWindow = false;
                    candidates &= ~admitted;
                    // Execute each admitted window in topological order, regardless of the admission cursor.
                    for (long run = admitted; run != 0 && line.running; run &= run - 1) {
                        int index = Long.numberOfTrailingZeros(run);
                        long bit = 1L << index;
                        var edge = dag.ordered.get(index);
                        int media = edge.type().ordinal();
                        int peers = visits[media]--;
                        if (remaining[media] <= 0 || feedbackBlocked(dag, edge)) continue;
                        var observation = dag.edge(edge.id());
                        observation.state = "waiting";
                        int spent = 0;
                        try {
                            spent = transfer.step(scope, data, line, edge, observation, Math.max(1, remaining[media] / peers));
                        } catch (RuntimeException unusableCapability) {
                            observation.state = "unavailable";
                        }
                        untried &= ~bit;
                        attempts--;
                        remaining[media] = Math.max(0, remaining[media] - spent);
                        if (spent == 0) quiet |= bit;
                        else dag.quietEdges &= ~bit;
                        if (edge.role() == EdgeRole.FEEDBACK && observation.moved > 0) {
                            dag.feedbackReceipts[media] |= 1 << edge.to();
                        }
                    }
                }
            }
            // If the fair pass left room, spend it checking deferred edges in policy order.
            if ((untried & ~awake) == 0) break;
            awake = untried;
        }
        if (attempts == 0 && quiet != 0) deferQuietEdges(dag, quiet, untried);
    }

    private static long before(int index) { return (1L << index) - 1; }

    private static boolean waitsForCompetitor(DagLineState dag, int index, int media, long untried) {
        // Last turn's quiet result says nothing about stock this turn.
        long competitors = dag.graph.higherCompetitors(index) & untried;
        if (dag.feedbackReceipts[media] == 0) return competitors != 0;
        for (; competitors != 0; competitors &= competitors - 1) {
            if (!feedbackBlocked(dag, dag.ordered.get(Long.numberOfTrailingZeros(competitors)))) return true;
        }
        return false;
    }

    private static boolean feedbackBlocked(DagLineState dag, Edge edge) {
        if ((dag.feedbackReceipts[edge.type().ordinal()] & 1 << edge.from()) == 0) return false;
        var observation = dag.transit.get(edge.id());
        if (observation == null) return true;
        if (!observation.pending.isEmpty()) return false; // This delivery does not extract from the source.
        observation.state = "waiting";
        return true;
    }

    private static long includeQuietProbe(DagLineState dag, long eligible, int attempts) {
        long quiet = eligible & dag.quietEdges;
        long awake = eligible & ~quiet;
        if (awake == 0) {
            dag.quietEdges = 0;
            return eligible;
        }
        // A previously unproductive edge cannot monopolize attempts. Re-probe in policy order
        // when there is room, or on alternating turns when every attempt is contended.
        if (quiet != 0 && (dag.retryQuiet || Long.bitCount(awake) < attempts)) {
            long tail = quiet & ~before(dag.nextQuietEdge);
            long probe = Long.lowestOneBit(tail != 0 ? tail : quiet);
            dag.nextQuietEdge = Long.numberOfTrailingZeros(probe) + 1;
            awake |= probe;
        }
        dag.retryQuiet = quiet != 0 && !dag.retryQuiet;
        return awake;
    }

    private static void deferQuietEdges(DagLineState dag, long quiet, long untried) {
        for (int bucket = DagGraph.SCHEDULE_BUCKETS - 1; bucket > 0; bucket--) {
            long higher = before(dag.graph.bucketStart(bucket));
            if ((quiet & higher) == 0) continue;
            long range = before(dag.graph.bucketStart(bucket + 1)) ^ higher;
            for (long bits = untried & range; bits != 0; bits &= bits - 1) {
                var edge = dag.ordered.get(Long.numberOfTrailingZeros(bits));
                if (dag.turnBudget[edge.type().ordinal()] > 0 && !feedbackBlocked(dag, edge)) {
                    dag.quietEdges |= quiet & higher;
                    return;
                }
            }
        }
    }

    static int budget(ExecutionProfile profile, MediaType type) {
        return switch (type) {
            case ITEM -> profile.maxItems();
            case FLUID -> profile.maxFluid();
            case ENERGY -> profile.maxEnergy();
        };
    }

    private static int worldStep(ProbeScope scope, LiveLineData data, Line line, Edge edge, Transit observation, int budget) {
        var dag = line.dag;
        int spent = dag.worldStep.transfer(scope, data, line, edge, observation, budget);
        if (edge.type() == MediaType.ITEM && observation.moved > 0) {
            long tick = scope.level().getGameTime();
            if (dag.itemOutput(edge.to())) line.telemetry.recordFeed(tick, observation.moved);
            else line.telemetry.recordOutput(tick, observation.moved);
        }
        return spent;
    }

    /** Reuses the port resolvers for each attempted edge, discarding world references after the attempt. */
    static final class WorldStep implements DagItemExecution.Destination {
        private final Predicate<ItemStack> itemRoute = this::routesItem;
        private final Predicate<FluidStack> fluidRoute = this::routesFluid;
        private final Supplier<IFluidHandler> fluidTarget = this::fluidTarget;
        private ProbeScope scope;
        private DagLineState dag;
        private Edge edge;
        private Transit observation;
        private DagDeviceAccess.Port source, target;

        private int transfer(ProbeScope scope, LiveLineData data, Line line, Edge edge, Transit observation, int budget) {
            this.scope = scope;
            this.dag = line.dag;
            this.edge = edge;
            this.observation = observation;
            try {
                if (edge.type() == MediaType.ENERGY && !relayOpen()) return 0;
                source = DagDeviceAccess.port(scope, dag, edge, true);
                if (source.status() != Availability.AVAILABLE) {
                    observation.state = DagDeviceAccess.diagnostic(source.status());
                    return 0;
                }
                return switch (edge.type()) {
                    case ITEM -> DagItemExecution.transfer(data, observation, (IItemHandler) source.handler(),
                            this, itemRoute, budget, edge.threshold());
                    case FLUID -> {
                        var result = MediaCapabilityAdapter.transferFluid((IFluidHandler) source.handler(), budget,
                                fluidRoute, observation.nextFluidTank, fluidTarget, edge.threshold());
                        observation.nextFluidTank = result.nextSourceTank();
                        yield observeMedia(data, line, edge, observation,
                                result.status(), result.moved(), result.returned(), result.lost());
                    }
                    case ENERGY -> {
                        var receiver = destination();
                        if (receiver == null) yield 0;
                        var result = MediaCapabilityAdapter.transferEnergy((IEnergyStorage) source.handler(),
                                (IEnergyStorage) receiver, budget, edge.threshold());
                        yield observeMedia(data, line, edge, observation,
                                result.status(), result.moved(), result.returned(), result.lost());
                    }
                };
            } finally {
                this.scope = null;
                this.dag = null;
                this.edge = null;
                this.observation = null;
                source = target = null;
            }
        }

        private boolean routesItem(ItemStack stack) {
            return dag.graph.routesTo(edge, BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), null);
        }

        private boolean routesFluid(FluidStack sample) {
            String hash = null;
            if (dag.needsFluidFingerprint(edge)) {
                try {
                    hash = FluidIdentity.componentHash(sample, scope.level().registryAccess());
                } catch (IllegalArgumentException unsavableComponent) {
                    // ID-wide filters can still handle variants with transient components.
                }
            }
            return dag.graph.routesTo(edge, FluidIdentity.id(sample), hash);
        }

        private IFluidHandler fluidTarget() { return (IFluidHandler) destination(); }
        @Override public IItemHandler open() { return (IItemHandler) destination(); }
        @Override public boolean accepts(ItemStack stack) { return target.accepts(scope, stack); }

        private boolean relayOpen() {
            if (edge.relay() == DagGraph.NO_RELAY) return true;
            var status = DagDeviceAccess.relayState(scope, dag.devices.get(edge.relay()));
            if ("ok".equals(status)) return true;
            observation.state = status;
            return false;
        }

        private Object destination() {
            if (edge.type() != MediaType.ENERGY && !relayOpen()) return null;
            target = DagDeviceAccess.port(scope, dag, edge, false);
            if (target.status() != Availability.AVAILABLE) {
                observation.state = DagDeviceAccess.diagnostic(target.status());
                return null;
            }
            var handler = target.handler();
            if (source.handler() != handler && (edge.role() != EdgeRole.FEEDBACK || BufferCapacity.present(edge.type(), handler))) {
                return handler;
            }
            observation.state = "unavailable";
            return null;
        }
    }

    private static int observeMedia(LiveLineData data, Line line, Edge edge, Transit observation,
                                    MediaTransferStatus status, int moved, int returned, int lost) {
        if ("waiting".equals(observation.state)) observation.state = switch (status) {
            case MOVED -> "running";
            case EMPTY -> "empty";
            case BLOCKED -> "blocked";
            case REJECTED -> "rejected";
            case UNAVAILABLE -> "unavailable";
            case THRESHOLD_MET -> "threshold_met";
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
