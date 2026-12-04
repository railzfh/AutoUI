package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.RouteOwners;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.media.MediaCommitAccess;
import dev.autoui.logistics.media.MediaTransferStatus;
import dev.autoui.logistics.model.Availability;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.BitSet;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.autoui.logistics.ParallelDispatch.Outcome.*;

/** Arbitrates a bounded turn in policy order, with a topological window within each bucket. */
final class DagDispatch {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final MediaType[] MEDIA = MediaType.values();

    private DagDispatch() {}

    @FunctionalInterface
    interface EdgeStep {
        int step(ProbeScope scope, LiveLineData data, Line line, Edge edge, Transit observation, int budget);
    }

    /** A caller requesting an immediate turn does not advance the periodic scheduler. */
    static void run(ProbeScope scope, LiveLineData data, Line line) {
        run(scope, data, line, 0, 0, null);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line, long tick) {
        run(scope, data, line, tick, line.profile.maxBackoffMultiplier(), null);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line, EdgeStep transfer) {
        run(scope, data, line, line.dag.backoff.nextTick(line.profile.intervalTicks()), line.profile.maxBackoffMultiplier(), transfer);
    }

    private static void run(ProbeScope scope, LiveLineData data, Line line, long tick, int maxBackoff, EdgeStep transfer) {
        var dag = line.dag;
        if (dag.dispatching || !line.running || dag.ordered.isEmpty()) return;
        // An opaque commit may invoke another service before reporting its actual write.
        dag.dispatching = true;
        try {
            runTurn(scope, data, line, dag, tick, maxBackoff, transfer);
        } finally {
            dag.dispatching = false;
        }
    }

    private static void runTurn(ProbeScope scope, LiveLineData data, Line line, DagLineState dag, long tick, int maxBackoff,
                                EdgeStep transfer) {
        int count = dag.ordered.size(), attempts = line.profile.maxEdgeAttempts();
        boolean paced = maxBackoff > 0;
        if (paced) {
            var woken = dag.backoff.begin(tick);
            if (scope != null) dag.relayChanges(scope, woken);
            dag.quietSchedule.andNot(woken);
        }
        int[] visits = dag.turnVisits, remaining = dag.turnBudget;
        for (var type : MEDIA) {
            dag.feedbackReceipts[type.ordinal()].clear();
            remaining[type.ordinal()] = budget(line.profile, type);
        }
        // Per-turn sets use compact positions in ordered; escrow always uses stable edge IDs.
        var eligible = new BitSet(count);
        boolean sharedEligible = false;
        for (int i = 0; i < count; i++) {
            var edge = dag.ordered.get(i);
            var observation = dag.transit.get(edge.id());
            if (observation != null) observation.moved = 0;
            if (paced && dag.backoff.isDeferred(i) && (dag.edgeMemberFault(i)
                    || observation != null && (observation.fault != null || !observation.pending.isEmpty()))) {
                dag.backoff.wake(i);
                dag.quietSchedule.clear(i);
            }
            if (edge.enabled() && remaining[edge.type().ordinal()] > 0
                    && (observation == null || observation.fault == null) && (!paced || dag.backoff.due(i))) {
                eligible.set(i);
                sharedEligible |= dag.sharedSource(i);
            }
        }
        if (eligible.isEmpty() || attempts == 0) return;
        long worldTick = scope == null ? 0 : scope.level().getGameTime();
        boolean liveTransfer = transfer == null;
        var sources = liveTransfer && sharedEligible ? new DagSourceRound() : null;
        var awake = includeQuietProbe(dag, eligible, attempts);
        var untried = (BitSet) eligible.clone();
        var blocking = (BitSet) eligible.clone();
        var quiet = new BitSet(count);
        var admitted = new int[Math.min(attempts, count)];
        boolean competitionDirty = true;
        for (int pass = 0; pass < 2 && attempts > 0 && line.running; pass++) {
            var candidates = (BitSet) awake.clone();
            for (int bucket = 0; bucket < DagGraph.SCHEDULE_BUCKETS && attempts > 0 && line.running; bucket++) {
                int start = dag.graph.bucketStart(bucket), end = dag.graph.bucketStart(bucket + 1);
                int cursor = Math.max(start, dag.bucketCursors[bucket]);
                boolean firstWindow = true;
                while (attempts > 0 && line.running) {
                    if (competitionDirty) {
                        dag.competition.refresh(blocking, index -> feedbackBlocked(dag, dag.ordered.get(index)));
                        competitionDirty = false;
                    }
                    Arrays.fill(visits, 0);
                    int size = 0, next = -1;
                    admission:
                    for (int sweep = 0; sweep < 2; sweep++) {
                        int from = sweep == 0 ? cursor : start, endOfSweep = sweep == 0 ? end : cursor;
                        for (int index = candidates.nextSetBit(from); index >= 0 && index < endOfSweep;
                             index = candidates.nextSetBit(index + 1)) {
                            var edge = dag.ordered.get(index);
                            int media = edge.type().ordinal();
                            if (remaining[media] == 0 || feedbackBlocked(dag, edge)
                                    || dag.competition.hasHigher(index, start)) continue;
                            if (size == attempts || visits[media] >= remaining[media]) {
                                if (next < 0) next = index;
                                if (size == attempts) break admission;
                                continue;
                            }
                            admitted[size++] = index;
                            visits[media]++;
                        }
                    }
                    if (size == 0) break;
                    if (firstWindow && next >= 0) dag.bucketCursors[bucket] = next;
                    firstWindow = false;
                    // Execute each admitted window in topological order, regardless of the admission cursor.
                    Arrays.sort(admitted, 0, size);
                    for (int slot = 0; slot < size && line.running; slot++) {
                        int index = admitted[slot];
                        candidates.clear(index);
                        var edge = dag.ordered.get(index);
                        int media = edge.type().ordinal();
                        int peers = visits[media]--;
                        if (remaining[media] <= 0 || feedbackBlocked(dag, edge)) continue;
                        var observation = dag.edge(edge.id());
                        boolean hadPending = !observation.pending.isEmpty();
                        observation.state = "waiting";
                        observation.partialScan = false;
                        observation.faultLocation(-1, -1);
                        int spent = 0;
                        long started = System.nanoTime();
                        try {
                            int allowance = Math.max(1, remaining[media] / peers);
                            spent = liveTransfer ? worldStep(scope, data, line, index, edge, observation, allowance, sources)
                                    : transfer.step(scope, data, line, edge, observation, allowance);
                        } catch (RuntimeException unusableCapability) {
                            observation.state = "unavailable";
                        } finally {
                            observation.lastAttemptNanos = System.nanoTime() - started;
                        }
                        var state = EdgeTelemetry.classify(observation.state, observation.moved, observation.fault != null);
                        if (scope != null) record(dag, edge, observation, state, worldTick);
                        if (paced) {
                            boolean canIdle = spent == 0 && observation.moved == 0 && observation.fault == null
                                    && observation.pending.isEmpty() && !dag.edgeMemberFault(index);
                            dag.backoff.observe(index, observation.state, canIdle, maxBackoff, line.profile.intervalTicks());
                            boolean delivered = observation.moved > 0;
                            dag.wakeNeighbors(edge, !hadPending && (delivered || !observation.pending.isEmpty()), delivered, tick);
                            // ParallelDispatch stops at the committing pair; an array member is not the shared primary buffer.
                            if (delivered && liveTransfer && dag.worldStep.toMember == 0) line.handoffWritten(scope, edge, tick);
                        }
                        untried.clear(index);
                        attempts--;
                        remaining[media] = Math.max(0, remaining[media] - spent);
                        if (spent == 0 && observation.partialScan) {
                            // Protect competing routes for this turn without re-admitting the scanned edge.
                            dag.quietSchedule.clear(index);
                        } else {
                            blocking.clear(index);
                            competitionDirty = true;
                            if (spent == 0) quiet.set(index);
                            else dag.quietSchedule.clear(index);
                        }
                        if (edge.role() == EdgeRole.FEEDBACK && observation.moved > 0) {
                            dag.feedbackReceipts[media].set(dag.graph.nodeIndex(edge.to()));
                            competitionDirty = true;
                        }
                    }
                }
            }
            // If the fair pass left room, spend it checking deferred edges in policy order.
            if (pass != 0) break;
            var deferred = (BitSet) untried.clone();
            deferred.andNot(awake);
            if (deferred.isEmpty()) break;
            awake = untried;
        }
        if (attempts == 0 && !quiet.isEmpty()) deferQuietEdges(dag, quiet, untried);
    }

    private static void record(DagLineState dag, Edge edge, Transit observation, EdgeDiagnostic.State state, long tick) {
        int node = state == null ? -1 : switch (state) {
            case FLOWING -> -1;
            case STARVED -> edge.from();
            case BACKPRESSURED -> edge.to();
            case THRESHOLD_IDLE -> edge.threshold().mode() == ThresholdRule.Mode.SOURCE_ABOVE ? edge.from() : edge.to();
            case GATED_OFF -> edge.relay();
            case FAULTED -> observation.telemetryFaultNode >= 0 ? observation.telemetryFaultNode : edge.to();
        };
        dag.edgeTelemetry(edge.id()).record(tick, state, observation.moved, node,
                state == EdgeDiagnostic.State.FAULTED ? observation.telemetryFaultMember : 0);
    }

    private static boolean feedbackBlocked(DagLineState dag, Edge edge) {
        if (!dag.feedbackReceipts[edge.type().ordinal()].get(dag.graph.nodeIndex(edge.from()))) return false;
        var observation = dag.transit.get(edge.id());
        if (observation == null) return true;
        if (!observation.pending.isEmpty()) return false; // This delivery does not extract from the source.
        observation.state = "waiting";
        return true;
    }

    private static BitSet includeQuietProbe(DagLineState dag, BitSet eligible, int attempts) {
        var awake = (BitSet) eligible.clone();
        awake.andNot(dag.quietSchedule);
        if (awake.isEmpty()) {
            dag.quietSchedule.clear();
            return eligible;
        }
        // A previously unproductive edge cannot monopolize attempts. Re-probe in policy order
        // when there is room, or on alternating turns when every attempt is contended.
        var quiet = (BitSet) eligible.clone();
        quiet.and(dag.quietSchedule);
        if (!quiet.isEmpty() && (dag.retryQuiet || awake.cardinality() < attempts)) {
            int probe = quiet.nextSetBit(dag.nextQuietScheduleIndex);
            if (probe < 0) probe = quiet.nextSetBit(0);
            dag.nextQuietScheduleIndex = probe + 1;
            awake.set(probe);
        }
        dag.retryQuiet = !quiet.isEmpty() && !dag.retryQuiet;
        return awake;
    }

    private static void deferQuietEdges(DagLineState dag, BitSet quiet, BitSet untried) {
        int first = quiet.nextSetBit(0);
        for (int bucket = DagGraph.SCHEDULE_BUCKETS - 1; bucket > 0; bucket--) {
            int start = dag.graph.bucketStart(bucket), end = dag.graph.bucketStart(bucket + 1);
            if (first >= start) break;
            for (int index = untried.nextSetBit(start); index >= 0 && index < end; index = untried.nextSetBit(index + 1)) {
                var edge = dag.ordered.get(index);
                if (dag.turnBudget[edge.type().ordinal()] > 0 && !feedbackBlocked(dag, edge)) {
                    if (quiet.length() > start) quiet.clear(start, quiet.length());
                    dag.quietSchedule.or(quiet);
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
            case CHEMICAL -> profile.chemicalBudgetPerTurn();
        };
    }

    private static int worldStep(ProbeScope scope, LiveLineData data, Line line, int index, Edge edge, Transit observation,
                                 int budget, DagSourceRound sources) {
        var dag = line.dag;
        int spent = dag.worldStep.transfer(scope, data, line, index, edge, observation, budget, sources);
        if (edge.type() == MediaType.ITEM && observation.moved > 0) {
            long tick = scope.level().getGameTime();
            if (dag.itemOutput(edge.to())) line.telemetry.recordFeed(tick, observation.moved);
            else line.telemetry.recordOutput(tick, observation.moved);
        }
        return spent;
    }

    /** Reuses the port resolvers for each attempted edge, discarding world references after the attempt. */
    static final class WorldStep implements DagItemExecution.Destination {
        private static final int[] ESCROW = {-1};
        private static final int SOURCE = 1, TARGET = 2;
        private final Predicate<ItemStack> itemRoute = this::routesItem;
        private final Predicate<FluidStack> fluidRoute = this::routesFluid;
        private final Predicate<ChemicalStack> chemicalRoute = this::routesChemical;
        private final Supplier<IFluidHandler> fluidTarget = this::fluidTarget;
        private final Supplier<ChemicalPort> chemicalTarget = this::chemicalTarget;
        private final Consumer<Boolean> mediaAccess = this::accessing;
        private final DagEndpointWork endpointWork = new DagEndpointWork();
        private final MediaCommitAccess mediaCommits = new MediaCommitAccess() {
            @Override public boolean portCurrent(boolean sourcePort) {
                accessing(sourcePort);
                if (WorldStep.this.portCurrent(sourcePort)) return true;
                pointToAccessedMember();
                return false;
            }
            @Override public void attemptedWrite(boolean sourcePort) { WorldStep.this.attemptedWrite(sourcePort); }
            @Override public boolean budgeted() { return WorldStep.this.budgeted(); }
            @Override public boolean reserve(int writes, int probes) { return WorldStep.this.reserve(writes, probes); }
            @Override public void settle() { WorldStep.this.settle(); }
        };
        private final ParallelDispatch.Attempt pair = this::tryPair;
        private ProbeScope scope;
        private LiveLineData data;
        private Line line;
        private DagLineState dag;
        private Edge edge;
        private Transit observation;
        private DagDeviceAccess.Port source, target;
        private DagLineState.Device sourceBinding, targetBinding;
        private DagSourceRound round;
        private DagSourceRound.Source sourceGroup;
        private int index, fromMember, toMember, cachedFrom, cachedTo, budget, spent, accessed, faults;
        private boolean lastAccessSource, array, fluidHashPending, foundPartial, negativeFilter;
        private LegacyFluidFingerprints fluidHashes;
        private String gate, bestState;
        private int bestFaultNode, bestFaultMember;
        private ParallelDispatch.Outcome targetFailure;

        private int transfer(ProbeScope scope, LiveLineData data, Line line, int index, Edge edge, Transit observation,
                             int budget, DagSourceRound sources) {
            return transfer(scope, data, line, index, edge, observation, budget, sources, line.dag.dispatchWork);
        }

        int transfer(ProbeScope scope, LiveLineData data, Line line, int index, Edge edge, Transit observation,
                     int budget, DagSourceRound sources, WorkBudgetGovernor.Work work) {
            this.scope = scope;
            this.data = data;
            this.line = line;
            this.dag = line.dag;
            this.index = index;
            this.edge = edge;
            this.observation = observation;
            this.budget = budget;
            round = sources;
            spent = 0;
            foundPartial = false;
            bestState = gate = null;
            bestFaultNode = bestFaultMember = -1;
            cachedFrom = cachedTo = -1;
            array = dag.members.containsKey(edge.from()) || dag.members.containsKey(edge.to());
            var selection = edge.filter().selection();
            negativeFilter = edge.type() == MediaType.ITEM && !selection.isEmpty()
                    && (selection.mode() == EdgeFilter.Mode.DENYLIST
                    || selection.selectors().stream().anyMatch(selector -> selector.startsWith("!@")));
            endpointWork.begin(work, scope);
            try {
                if ((edge.type() == MediaType.ENERGY || edge.type() == MediaType.CHEMICAL) && !relayOpen()) return 0;
                var inputs = observation.pending.isEmpty() ? dag.memberIds(edge.from()) : ESCROW;
                observation.dispatch.run(inputs, dag.graph.policy(edge.from()).mode(),
                        dag.memberIds(edge.to()), dag.graph.policy(edge.to()).mode(), pair);
                if (spent == 0 && bestState != null) {
                    observation.partialScan = foundPartial && !"gated".equals(bestState);
                    observation.state = observation.partialScan ? "waiting" : bestState;
                    if (observation.partialScan) observation.faultLocation(-1, -1);
                    else observation.faultLocation(bestFaultNode, bestFaultMember);
                }
                return spent;
            } finally {
                endpointWork.end();
                this.scope = null;
                this.data = null;
                this.line = null;
                this.dag = null;
                this.edge = null;
                this.observation = null;
                source = target = null;
                sourceBinding = targetBinding = null;
                round = null;
                sourceGroup = null;
            }
        }

        private ParallelDispatch.Outcome tryPair(int from, int to) {
            fromMember = from;
            toMember = to;
            observation.state = "waiting";
            observation.partialScan = false;
            observation.faultLocation(-1, -1);
            accessed = faults = 0;
            targetFailure = null;
            lastAccessSource = from >= 0;
            long returned = 0;
            try {
                if (from >= 0) {
                    if (cachedFrom != from || !current(source)) {
                        sourceBinding = dag.device(edge.from(), from);
                        sourceGroup = round != null && dag.sharedSource(index)
                                ? round.open(scope, dag, edge, from, endpointWork) : null;
                        source = sourceGroup == null ? DagDeviceAccess.probeMember(scope, dag, edge, true, from, endpointWork)
                                : sourceGroup.port;
                        cachedFrom = from;
                    }
                    if (source.status() != Availability.AVAILABLE) {
                        observation.state = DagDeviceAccess.diagnostic(source.status());
                        observation.faultLocation(edge.from(), fromMember);
                        return remember(NEXT_SOURCE);
                    }
                    source.ready();
                }
                var reuse = sharedSource();
                spent = switch (edge.type()) {
                    case ITEM -> from < 0 ? DagItemExecution.deliverPending(data, observation, this, budget, edge.threshold())
                            : DagItemExecution.transfer(data, observation, (IItemHandler) source.handler(), this,
                                    itemRoute, budget, edge.threshold(), observation.target(to).pair(from), reuse, hintScope());
                    case FLUID -> {
                        fluidHashPending = false;
                        var cursor = observation.target(to).pair(from).fluid();
                        var handler = reuse == null ? (IFluidHandler) source.handler() : reuse.fluid();
                        var result = MediaCapabilityAdapter.transferFluid(handler, budget,
                                fluidRoute, cursor.nextSourceTank(), fluidTarget, edge.threshold(), mediaAccess, cursor, mediaCommits);
                        if (cursor.searching() || fluidHashPending && result.status() == MediaTransferStatus.EMPTY) {
                            observation.partialScan = true;
                            yield 0;
                        }
                        if (result.lost() > 0) failed();
                        returned = result.returned();
                        yield observeMedia(result.status(), result.moved(), returned, result.lost());
                    }
                    case ENERGY -> {
                        var receiver = destination();
                        if (receiver == null) yield 0;
                        var handler = reuse == null ? (IEnergyStorage) source.handler() : reuse.energy();
                        var result = MediaCapabilityAdapter.transferEnergy(handler,
                                (IEnergyStorage) receiver, budget, edge.threshold(), mediaAccess, mediaCommits);
                        if (result.lost() > 0) failed();
                        returned = result.returned();
                        yield observeMedia(result.status(), result.moved(), returned, result.lost());
                    }
                    case CHEMICAL -> {
                        var handler = reuse == null ? (ChemicalPort) source.handler() : reuse.chemical();
                        var result = ChemicalTransfer.step(handler, chemicalTarget, budget,
                                chemicalRoute, observation.chemicalPair(from, to, array), edge.threshold(), mediaAccess, mediaCommits);
                        if (result.unobserved()) {
                            observation.partialScan = true;
                            yield 0;
                        }
                        if (result.lost() > 0) failed();
                        returned = result.returned();
                        yield observeMedia(result.status(), result.moved(), returned, result.lost());
                    }
                };
            } catch (MediaCommitAccess.Deferred deferred) {
                observation.partialScan = deferred == MediaCommitAccess.Deferred.BUDGET;
                observation.state = observation.partialScan ? "waiting" : "unavailable";
                if (!observation.partialScan) pointToAccessedMember();
                return remember(observation.partialScan ? STOP : lastAccessSource ? NEXT_SOURCE : NEXT_TARGET);
            } catch (RuntimeException unusableCapability) {
                failed();
                observation.state = "unavailable";
            }
            if ((accessed & SOURCE & ~faults) != 0) dag.memberFault(edge.from(), from, edge.id(), false);
            if ((accessed & TARGET & ~faults) != 0) dag.memberFault(edge.to(), to, edge.id(), false);
            // A full refund still spends the allowance but delivers nothing and loses nothing.
            if (spent > 0) return spent == returned ? REFUNDED : USED;
            if (observation.fault != null) return remember(STOP);
            if (endpointWork.wrote()) {
                // Even a definite zero result may have changed the provider. Do not repeat a write in this visit.
                observation.partialScan = false;
                if ("waiting".equals(observation.state)) observation.state = "empty";
                return remember(STOP);
            }
            if (targetFailure != null) return remember(targetFailure);
            if ((faults & SOURCE) != 0) return remember(NEXT_SOURCE);
            if ((faults & TARGET) != 0) return remember(NEXT_TARGET);
            if (observation.partialScan) return remember((accessed & TARGET) == 0 ? NEXT_SOURCE : INCOMPATIBLE);
            return remember(switch (observation.state) {
                case "threshold_met" -> from >= 0 && edge.threshold().mode() == ThresholdRule.Mode.SOURCE_ABOVE
                        ? NEXT_SOURCE : NEXT_TARGET;
                case "blocked" -> (accessed & TARGET) == 0 ? NEXT_SOURCE
                        : edge.type() == MediaType.ENERGY ? NEXT_TARGET : INCOMPATIBLE;
                case "held" -> INCOMPATIBLE;
                case "rejected" -> (accessed & TARGET) != 0 ? INCOMPATIBLE : NEXT_SOURCE;
                default -> lastAccessSource ? NEXT_SOURCE : NEXT_TARGET;
            });
        }

        private ParallelDispatch.Outcome remember(ParallelDispatch.Outcome outcome) {
            foundPartial |= observation.partialScan;
            if (bestState == null || stateRank(observation.state) > stateRank(bestState)) {
                bestState = observation.state;
                bestFaultNode = observation.telemetryFaultNode;
                bestFaultMember = observation.telemetryFaultMember;
            }
            return outcome;
        }

        private static int stateRank(String state) {
            return switch (state) {
                case "gated" -> 8;
                case "held" -> 7;
                case "threshold_met" -> 6;
                case "blocked" -> 5;
                case "rejected" -> 4;
                case "empty" -> 3;
                case "waiting" -> 2;
                case "denied" -> 1;
                default -> 0;
            };
        }

        private DagSourceRound.Source sharedSource() {
            // Whole-endpoint threshold probes and their route classification must both be live.
            return edge.threshold().mode() == ThresholdRule.Mode.NONE ? sourceGroup : null;
        }

        private boolean routesItem(ItemStack stack) {
            var shared = sharedSource();
            return shared == null ? dag.graph.routesTo(edge, stack)
                    : shared.routes(stack, () -> dag.graph.routeOwners(edge, stack)).contains(edge.id());
        }

        private boolean routesFluid(FluidStack sample) {
            var shared = sharedSource();
            var routes = shared == null ? fluidRoutes(sample) : shared.routes(sample, () -> fluidRoutes(sample));
            if (routes == null) {
                fluidHashPending = true;
                return false;
            }
            return routes.contains(edge.id());
        }

        private RouteOwners fluidRoutes(FluidStack sample) {
            String hash = null;
            if (dag.graph.needsLegacyFluidHash(edge, sample)) {
                if (fluidHashes == null) fluidHashes = new LegacyFluidFingerprints();
                hash = fluidHashes.resolve(sample.getComponentsPatch(), scope.level().registryAccess(), scope.level().getGameTime());
                if (hash == null) return null;
            }
            return dag.graph.routeOwners(edge, sample, hash);
        }

        private IFluidHandler fluidTarget() { return (IFluidHandler) destination(); }
        private ChemicalPort chemicalTarget() { return (ChemicalPort) destination(); }
        private boolean routesChemical(ChemicalStack sample) {
            var shared = sharedSource();
            return shared == null ? dag.graph.routesTo(edge, sample)
                    : shared.routes(sample, () -> dag.graph.routeOwners(edge, sample)).contains(edge.id());
        }

        @Override public IItemHandler open() { return (IItemHandler) destination(); }
        @Override public boolean accepts(ItemStack stack) { return target.accepts(scope, stack); }
        @Override public TransferSlots.TargetCursor slots() { return observation.target(toMember); }
        @Override public boolean budgeted() { return endpointWork.budgeted(); }

        @Override public boolean reserve(int writes, int probes) {
            if (budgeted()) {
                if (writes > 1) {
                    accessing(true);
                    source.ready();
                }
                accessing(false);
                target.ready();
            }
            return endpointWork.reserve(writes, probes);
        }

        @Override public void settle() { endpointWork.settle(); }

        @Override public boolean portCurrent(boolean sourcePort) {
            var port = sourcePort ? source : target;
            var binding = sourcePort ? sourceBinding : targetBinding;
            int node = sourcePort ? edge.from() : edge.to();
            int member = sourcePort ? fromMember : toMember;
            // Providers can change a lock or replace a binding during another handler's callback.
            return line.dag == dag && port != null && port.status() == Availability.AVAILABLE
                    && current(port) && binding != null && dag.device(node, member) == binding
                    && DagDeviceAccess.access(scope, binding, dag) == Availability.AVAILABLE
                    && line.dag == dag && current(port) && dag.device(node, member) == binding;
        }

        private TransferSlots.HintScope hintScope() {
            return negativeFilter && DagDeviceAccess.generationCurrent(source)
                    ? new TransferSlots.HintScope(scope.level().getGameTime(), source.capabilityGeneration()) : null;
        }

        private static boolean current(DagDeviceAccess.Port port) {
            return port == null || port.capabilityGeneration() == null || DagDeviceAccess.generationCurrent(port);
        }

        @Override
        public void accessing(boolean source) {
            lastAccessSource = source;
            accessed |= source ? SOURCE : TARGET;
        }

        @Override
        public void attemptedWrite(boolean sourcePort) {
            accessing(sourcePort);
            if (round != null) round.attemptedWrite(sourcePort ? source : target);
        }

        @Override
        public void failed() {
            faults |= lastAccessSource ? SOURCE : TARGET;
            pointToAccessedMember();
            if (lastAccessSource) {
                dag.memberFault(edge.from(), fromMember, edge.id(), true);
                if (round != null) round.invalidate(edge.from(), fromMember);
            } else {
                dag.memberFault(edge.to(), toMember, edge.id(), true);
                if (round != null) round.invalidate(edge.to(), toMember);
            }
        }

        private void pointToAccessedMember() {
            if (lastAccessSource) observation.faultLocation(edge.from(), fromMember);
            else observation.faultLocation(edge.to(), toMember);
        }

        private boolean relayOpen() {
            if (edge.relay() == DagGraph.NO_RELAY) return true;
            if (gate == null) gate = DagDeviceAccess.relayState(scope, dag.devices.get(edge.relay()));
            if ("ok".equals(gate)) return true;
            observation.state = gate;
            observation.faultLocation(edge.relay(), 0);
            return false;
        }

        private Object destination() {
            accessing(false);
            if (!relayOpen()) {
                targetFailure = STOP;
                return null;
            }
            if (cachedTo != toMember || !current(target)) {
                targetBinding = dag.device(edge.to(), toMember);
                target = DagDeviceAccess.probeMember(scope, dag, edge, false, toMember, endpointWork);
                cachedTo = toMember;
            }
            if (target.status() != Availability.AVAILABLE) {
                observation.state = DagDeviceAccess.diagnostic(target.status());
                observation.faultLocation(edge.to(), toMember);
                targetFailure = NEXT_TARGET;
                return null;
            }
            target.ready();
            var handler = target.handler();
            if (source != null && !DagDeviceAccess.canPair(scope, source, target, array, mediaAccess)) {
                targetFailure = INCOMPATIBLE;
            } else if (edge.role() == EdgeRole.FEEDBACK && edge.type() != MediaType.CHEMICAL
                    && !BufferCapacity.present(edge.type(), handler)) {
                targetFailure = NEXT_TARGET;
            } else {
                // The chemical simulation itself proves positive capacity on the selected tank.
                return handler;
            }
            observation.state = "unavailable";
            return null;
        }

        private int observeMedia(MediaTransferStatus status, long moved, long returned, long lost) {
            if ("waiting".equals(observation.state)) observation.state = switch (status) {
                case MOVED -> "running";
                case EMPTY -> "empty";
                case BLOCKED -> "blocked";
                case REJECTED -> "rejected";
                case UNAVAILABLE -> "unavailable";
                case THRESHOLD_MET -> "threshold_met";
            };
            if (status == MediaTransferStatus.UNAVAILABLE && observation.telemetryFaultNode < 0) pointToAccessedMember();
            observation.moved = (int) moved;
            if (lost > 0) {
                observation.fault = "lost";
                observation.lost = (int) Math.min(Integer.MAX_VALUE, lost);
                line.running = line.desiredRunning = false;
                data.setDirty();
                LOGGER.warn("Stopped AutoUI {}: edge {} lost or could not account for {} {} units",
                        line.id, edge.id(), lost, edge.type());
            }
            return (int) Math.min(Integer.MAX_VALUE, moved + returned + lost);
        }
    }
}
