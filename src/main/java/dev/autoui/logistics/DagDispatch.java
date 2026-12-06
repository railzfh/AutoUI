package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.WorkBudgetGovernor.Work;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.RouteOwners;
import dev.autoui.logistics.dag.DagContention.Admission;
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
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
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
        resume(scope, data, line, 0, 0, Work.UNLIMITED, Integer.MAX_VALUE, null);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line, long tick) {
        resume(scope, data, line, tick, Work.UNLIMITED, Integer.MAX_VALUE, null);
    }

    static void run(ProbeScope scope, LiveLineData data, Line line, EdgeStep transfer) {
        resume(scope, data, line, line.dag.backoff.nextTick(line.profile.intervalTicks()), Work.UNLIMITED, Integer.MAX_VALUE, transfer);
    }

    static boolean resume(ProbeScope scope, LiveLineData data, Line line, long tick, Work work, int quantum, EdgeStep transfer) {
        return resume(scope, data, line, tick, line.profile.maxBackoffMultiplier(), new Slice(work, quantum, false), transfer);
    }

    static boolean scheduled(ProbeScope scope, LiveLineData data, Line line, long tick, Work work, int quantum) {
        return resume(scope, data, line, tick, line.profile.maxBackoffMultiplier(), new Slice(work, quantum, true), null);
    }

    private static boolean resume(ProbeScope scope, LiveLineData data, Line line, long tick, int maxBackoff, Work work,
                                  int quantum, EdgeStep transfer) {
        return resume(scope, data, line, tick, maxBackoff, new Slice(work, quantum, false), transfer);
    }

    private static boolean resume(ProbeScope scope, LiveLineData data, Line line, long tick, int maxBackoff, Slice slice,
                                  EdgeStep transfer) {
        var dag = line.dag;
        var work = slice.work;
        if (dag.dispatching || line.powerPaused) return false;
        if (!line.running || dag.ordered.isEmpty() || line.profile.maxEdgeAttempts() == 0) {
            dag.turn = null;
            return true;
        }
        // An opaque commit may invoke another service before reporting its actual write.
        dag.dispatching = true;
        dag.dispatchWork = work;
        try {
            if (dag.turn == null) dag.turn = new Turn(line, tick, maxBackoff);
            var turn = dag.turn;
            boolean done = turn.run(scope, data, line, tick, slice, transfer);
            if (done && dag.turn == turn) dag.turn = null;
            return done;
        } finally {
            dag.dispatchWork = Work.UNLIMITED;
            work.rechecking(false);
            dag.dispatching = false;
            line.settleDismantle();
            if (scope != null) scope.settleProfile();
        }
    }

    private static final class Slice implements BooleanSupplier {
        final Work work;
        int left;
        boolean prepaid;
        DagSourceRound sources;

        Slice(Work work, int left, boolean prepaid) {
            this.work = work;
            this.left = left;
            this.prepaid = prepaid;
        }

        @Override public boolean getAsBoolean() {
            if (left == 0 || !prepaid && !work.maintenance(1)) return false;
            prepaid = false;
            left--;
            return true;
        }

        DagSourceRound sourceRound() {
            if (sources == null) sources = new DagSourceRound();
            return sources;
        }
    }

    /** Retains only graph-local scheduling state; all authorization and capability handles are slice-local. */
    static final class Turn {
        private final DagLineState dag;
        private final long startedTick;
        private final int maxBackoff, mediaMask;
        private final int[] remaining, visits = new int[MEDIA.length], admitted;
        private final Set<Integer> attempted = new HashSet<>(), exhausted = new HashSet<>(), feedback = new HashSet<>();
        private final Set<Integer> usedThisPass = new HashSet<>(), quiet = new HashSet<>();
        private int attempts, relay, awakeCount, searchAwake, searchQuiet, quietProbe = -1;
        private boolean prepared, searchingQuiet, wrappedQuiet, allQuiet, excludedQuiet;
        private int pass, bucket, start, end, cursor, scan, index = -1, next = -1, size, slot;
        private boolean bucketStarted, firstWindow, wrapped, windowReady;
        private int allowance, edgeSpent, edgeMoved, settleBucket = DagGraph.SCHEDULE_BUCKETS - 1, settleIndex;
        private boolean continuingEdge;

        Turn(Line line, long tick, int maxBackoff) {
            dag = line.dag;
            remaining = dag.turnBudget;
            startedTick = tick;
            this.maxBackoff = maxBackoff;
            attempts = line.profile.maxEdgeAttempts();
            admitted = new int[attempts];
            int mask = 0;
            for (var media : MEDIA) {
                int kind = media.ordinal();
                remaining[kind] = budget(line.profile, media);
                if (remaining[kind] > 0) mask |= 1 << kind;
            }
            mediaMask = mask;
            dag.clearMoved();
            dag.competition.startTurn();
            if (maxBackoff > 0) dag.backoff.advance(tick);
        }

        private boolean current(Line line, ProbeScope scope) {
            return line.dag == dag && dag.turn == this && (scope == null || !scope.profilePending());
        }

        boolean run(ProbeScope scope, LiveLineData data, Line line, long tick, Slice slice, EdgeStep transfer) {
            if (mediaMask == 0) return true;
            if (!prepared && !prepare(scope, slice)) return false;
            if (!current(line, scope)) return true;
            if (!line.running) return !line.powerPaused;
            while (attempts > 0) {
                if (bucket == DagGraph.SCHEDULE_BUCKETS) {
                    if (pass != 0 || !excludedQuiet) return true;
                    pass++;
                    bucket = 0;
                    usedThisPass.clear();
                }
                if (!bucketStarted) startBucket();
                if (!windowReady && !fillWindow(slice)) return false;
                if (size == 0) {
                    bucketStarted = false;
                    bucket++;
                    continue;
                }
                while (slot < size && attempts > 0) {
                    int at = admitted[slot];
                    if (!continuingEdge && (remaining[dag.ordered.get(at).type().ordinal()] == 0 || feedbackBlocked(at))) {
                        visits[dag.ordered.get(at).type().ordinal()]--;
                        usedThisPass.add(at);
                        slot++;
                        continue;
                    }
                    if (!slice.getAsBoolean()) return false;
                    if (!visit(scope, data, line, tick, at, slice, transfer)) return false;
                    slot++;
                    if (!current(line, scope)) return true;
                    if (!line.running) return !line.powerPaused;
                }
                startWindow();
            }
            return finishQuiet(slice);
        }

        private boolean prepare(ProbeScope scope, Slice slice) {
            if (maxBackoff > 0) {
                if (!dag.drainNeighborWakes(startedTick, slice)) return false;
                while (scope != null && relay < dag.relayCount()) {
                    if (!slice.getAsBoolean() || !slice.work.probe(1)) return false;
                    dag.checkRelay(scope, relay++);
                }
            }
            if (dag.quietSchedule.isEmpty()) return prepared = true;
            if (!searchingQuiet) {
                int count = dag.ordered.size();
                for (int at = dag.nextEnabled(searchAwake); at < count && awakeCount < attempts; at = dag.nextEnabled(searchAwake)) {
                    if (!slice.getAsBoolean()) return false;
                    if (eligible(at) && !dag.quietSchedule.contains(at)) awakeCount++;
                    searchAwake = at + 1;
                }
                searchingQuiet = true;
                searchQuiet = dag.nextQuietScheduleIndex;
            }
            for (;;) {
                var at = dag.quietSchedule.ceiling(searchQuiet);
                if (at == null && !wrappedQuiet) {
                    wrappedQuiet = true;
                    searchQuiet = 0;
                    continue;
                }
                if (at == null || wrappedQuiet && at >= dag.nextQuietScheduleIndex) {
                    dag.retryQuiet = false;
                    return prepared = true;
                }
                if (!slice.getAsBoolean()) return false;
                searchQuiet = at + 1;
                if (!eligible(at) || !dag.quietSchedule.contains(at)) continue;
                if (awakeCount == 0) {
                    dag.quietSchedule.clear();
                    allQuiet = true;
                } else {
                    if (dag.retryQuiet || awakeCount < attempts) {
                        quietProbe = at;
                        dag.nextQuietScheduleIndex = at + 1;
                    }
                    dag.retryQuiet = !dag.retryQuiet;
                }
                return prepared = true;
            }
        }

        private boolean eligible(int at) {
            var edge = dag.ordered.get(at);
            if ((mediaMask & 1 << edge.type().ordinal()) == 0) return false;
            var observation = dag.transit.get(edge.id());
            if (maxBackoff > 0) {
                dag.applyWakes(at, startedTick);
                if (dag.backoff.isDeferred(at) && (dag.edgeMemberFault(at)
                        || observation != null && (observation.fault != null || !observation.pending.isEmpty()))) {
                    dag.backoff.wake(at);
                    dag.quietSchedule.remove(at);
                }
                if (!dag.backoff.due(at)) return false;
            }
            return observation == null || observation.fault == null;
        }

        private boolean feedbackBlocked(int at) {
            var edge = dag.ordered.get(at);
            if (!feedback.contains(receipt(edge.from(), edge.type().ordinal()))) return false;
            var observation = dag.transit.get(edge.id());
            if (observation == null) return true;
            if (!observation.pending.isEmpty()) return false; // This delivery does not extract.
            observation.state = "waiting";
            return true;
        }

        private int receipt(int node, int media) { return dag.graph.nodeIndex(node) * MEDIA.length + media; }

        private boolean blocks(int at) {
            return !exhausted.contains(at) && (attempted.contains(at) || eligible(at)) && !feedbackBlocked(at);
        }

        private void startBucket() {
            start = dag.graph.bucketStart(bucket);
            end = dag.graph.bucketStart(bucket + 1);
            cursor = Math.max(start, dag.bucketCursors[bucket]);
            firstWindow = bucketStarted = true;
            startWindow();
        }

        private void startWindow() {
            Arrays.fill(visits, 0);
            size = slot = 0;
            scan = cursor;
            index = next = -1;
            wrapped = windowReady = false;
        }

        private boolean fillWindow(Slice slice) {
            for (;;) {
                if (index < 0) {
                    int at = dag.nextEnabled(scan), limit = wrapped ? cursor : end;
                    if (at >= limit) {
                        if (wrapped) break;
                        scan = start;
                        wrapped = true;
                        continue;
                    }
                    if (!slice.getAsBoolean()) return false;
                    scan = at + 1;
                    if (usedThisPass.contains(at) || attempted.contains(at) || !eligible(at)) continue;
                    if (pass == 0 && at != quietProbe && dag.quietSchedule.contains(at)) {
                        excludedQuiet = true;
                        continue;
                    }
                    index = at;
                }
                int media = dag.ordered.get(index).type().ordinal();
                if (remaining[media] > 0 && !feedbackBlocked(index)) {
                    var priority = dag.competition.higher(index, start, this::blocks, slice);
                    if (priority == Admission.PAUSED) return false;
                    if (priority == Admission.OPEN) {
                        if (size == attempts || visits[media] >= remaining[media]) {
                            if (next < 0) next = index;
                            if (size == attempts) break;
                        } else {
                            admitted[size++] = index;
                            visits[media]++;
                        }
                    }
                }
                index = -1;
            }
            if (size > 0 && firstWindow && next >= 0) dag.bucketCursors[bucket] = next;
            firstWindow = false;
            // Admission rotates; execution within the admitted window stays in topological order.
            Arrays.sort(admitted, 0, size);
            return windowReady = true;
        }

        private boolean visit(ProbeScope scope, LiveLineData data, Line line, long tick, int at, Slice slice, EdgeStep step) {
            var edge = dag.ordered.get(at);
            int media = edge.type().ordinal();
            if (!continuingEdge) {
                allowance = Math.max(1, remaining[media] / visits[media]--);
                edgeSpent = edgeMoved = 0;
                continuingEdge = true;
            }
            var observation = dag.edge(edge.id());
            boolean hadPending = !observation.pending.isEmpty();
            var before = observation.state;
            int faultNode = observation.telemetryFaultNode, faultMember = observation.telemetryFaultMember;
            boolean partial = observation.partialScan;
            observation.moved = 0;
            observation.state = "waiting";
            observation.partialScan = false;
            observation.faultLocation(-1, -1);
            slice.work.resume();
            slice.work.rechecking(at == quietProbe || allQuiet || maxBackoff > 0 && dag.backoff.isDeferred(at)
                    || pass != 0 && dag.quietSchedule.contains(at));
            int spent = 0;
            long started = slice.work.now();
            try {
                int available = allowance - edgeSpent;
                spent = step == null ? worldStep(scope, data, line, at, edge, observation, available,
                        dag.hasSharedSources() ? slice.sourceRound() : null, tick)
                        : step.step(scope, data, line, edge, observation, available);
            } catch (RuntimeException unusableCapability) {
                observation.state = "unavailable";
            } finally {
                slice.work.rechecking(false);
            }
            int moved = observation.moved;
            edgeSpent += spent;
            edgeMoved += moved;
            remaining[media] = Math.max(0, remaining[media] - spent);
            boolean paused = (line.powerPaused || line.running && slice.work.paused()) && edgeSpent < allowance
                    && current(line, scope) && observation.fault == null;
            if (paused && spent == 0 && moved == 0) {
                observation.moved = edgeMoved;
                observation.state = before;
                observation.partialScan = partial;
                observation.faultLocation(faultNode, faultMember);
                return false;
            }
            observation.lastAttemptNanos = slice.work.now() - started;
            var state = EdgeTelemetry.classify(observation.state, moved, observation.fault != null);
            if (scope != null) record(dag, edge, observation, state, scope.level().getGameTime());
            slice.work.progress(moved);
            if (maxBackoff > 0) {
                dag.wakeNeighbors(edge, !hadPending && (moved > 0 || !observation.pending.isEmpty()), moved > 0, tick);
                // Array members are not the shared primary buffer.
                if (moved > 0 && step == null && dag.worldStep.toMember == 0) {
                    if (slice.work == Work.UNLIMITED) line.handoffWritten(scope, edge, tick);
                    else line.handoffHint(edge, tick);
                }
            }
            observation.moved = edgeMoved;
            if (edgeMoved > 0) {
                dag.moved(observation);
                if (edge.role() == EdgeRole.FEEDBACK) feedback.add(receipt(edge.to(), media));
            }
            if (paused) return false;
            if (maxBackoff > 0) {
                boolean canIdle = edgeSpent == 0 && edgeMoved == 0 && observation.fault == null
                        && observation.pending.isEmpty() && !dag.edgeMemberFault(at);
                dag.backoff.observe(at, observation.state, canIdle, maxBackoff, line.profile.intervalTicks(), tick);
            }
            continuingEdge = false;
            attempts--;
            attempted.add(at);
            usedThisPass.add(at);
            if (edgeSpent == 0 && observation.partialScan) {
                dag.quietSchedule.remove(at);
            } else {
                exhausted.add(at);
                if (edgeSpent == 0) quiet.add(at);
                else dag.quietSchedule.remove(at);
            }
            return true;
        }

        private boolean finishQuiet(Slice slice) {
            if (quiet.isEmpty()) return true;
            int first = quiet.stream().mapToInt(Integer::intValue).min().orElseThrow();
            while (settleBucket > 0) {
                int from = dag.graph.bucketStart(settleBucket), to = dag.graph.bucketStart(settleBucket + 1);
                if (first >= from) return true;
                int at = dag.nextEnabled(Math.max(from, settleIndex));
                if (at >= to) {
                    settleBucket--;
                    settleIndex = 0;
                    continue;
                }
                if (!slice.getAsBoolean()) return false;
                settleIndex = at + 1;
                if (!attempted.contains(at) && eligible(at) && remaining[dag.ordered.get(at).type().ordinal()] > 0 && !feedbackBlocked(at)) {
                    for (int idle : quiet) if (idle < from) dag.quietSchedule.add(idle);
                    return true;
                }
            }
            return true;
        }
    }

    private static void record(DagLineState dag, Edge edge, Transit observation, EdgeDiagnostic.State state, long tick) {
        int node = state == null ? -1 : switch (state) {
            case FLOWING -> -1;
            case STARVED -> edge.from();
            case BACKPRESSURED -> edge.to();
            case THRESHOLD_IDLE -> edge.threshold().mode() == ThresholdRule.Mode.SOURCE_ABOVE ? edge.from() : edge.to();
            case GATED_OFF -> edge.relay();
            case FAULTED, OUT_OF_RANGE -> observation.telemetryFaultNode >= 0 ? observation.telemetryFaultNode : edge.to();
        };
        dag.edgeTelemetry(edge.id()).record(tick, state, observation.moved, node,
                state == EdgeDiagnostic.State.FAULTED || state == EdgeDiagnostic.State.OUT_OF_RANGE
                        ? observation.telemetryFaultMember : 0);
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
                                 int budget, DagSourceRound sources, long tick) {
        var dag = line.dag;
        int spent = dag.worldStep.transfer(scope, data, line, index, edge, observation, budget, sources,
                dag.dispatchWork, tick);
        if (edge.type() == MediaType.ITEM && observation.moved > 0) {
            long now = scope.level().getGameTime();
            if (dag.itemOutput(edge.to())) line.telemetry.recordFeed(now, observation.moved);
            else line.telemetry.recordOutput(now, observation.moved);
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
            @Override public void beginProbeSequence() { WorldStep.this.beginProbeSequence(); }
            @Override public void endProbeSequence() { WorldStep.this.endProbeSequence(); }
            @Override public boolean reserve(int writes, int probes) { return WorldStep.this.reserve(writes, probes); }
            @Override public void settle() { WorldStep.this.settle(); }
        };
        private final ParallelDispatch.Attempt pair = this::settlePairVisit;
        private ProbeScope scope;
        private LiveLineData data;
        private Line line;
        private DagLineState dag;
        private Turn turn;
        private UUID revision;
        private FactoryController.Entity controller;
        private long tick;
        private boolean operationStarted;
        private Edge edge;
        private Transit observation;
        private DagDeviceAccess.Port source, target;
        private DagLineState.Device sourceBinding, targetBinding;
        private DagSourceRound round;
        private DagSourceRound.Source sourceGroup;
        private Work work;
        private int index, fromMember, toMember, cachedFrom, cachedTo, budget, spent, accessed, faults;
        private boolean lastAccessSource, array, fluidHashPending, foundPartial, negativeFilter;
        private LegacyFluidFingerprints fluidHashes;
        private String gate, bestState;
        private int bestFaultNode, bestFaultMember;
        private ParallelDispatch.Outcome targetFailure;

        int transfer(ProbeScope scope, LiveLineData data, Line line, int index, Edge edge, Transit observation,
                     int budget, DagSourceRound sources, WorkBudgetGovernor.Work work) {
            return transfer(scope, data, line, index, edge, observation, budget, sources, work,
                    scope.level().getServer().getTickCount());
        }

        private int transfer(ProbeScope scope, LiveLineData data, Line line, int index, Edge edge, Transit observation,
                             int budget, DagSourceRound sources, WorkBudgetGovernor.Work work, long tick) {
            this.scope = scope;
            this.data = data;
            this.line = line;
            this.dag = line.dag;
            this.turn = dag.turn;
            this.revision = line.graphRevision;
            this.controller = FactoryEnergy.controller(scope);
            this.tick = tick;
            operationStarted = false;
            this.index = index;
            this.edge = edge;
            this.observation = observation;
            this.budget = budget;
            this.work = work;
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
                int outside = LiveLineService.outsideNode(scope, dag, edge);
                if (outside >= 0) {
                    observation.state = "out_of_range";
                    observation.faultLocation(outside, -1);
                    return 0;
                }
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
                this.turn = null;
                this.revision = null;
                this.controller = null;
                this.edge = null;
                this.observation = null;
                this.work = null;
                source = target = null;
                sourceBinding = targetBinding = null;
                round = null;
                sourceGroup = null;
            }
        }

        private ParallelDispatch.Outcome settlePairVisit(int from, int to) {
            var result = tryPair(from, to);
            if (result == DEFERRED || (spent > 0 && (line.powerPaused || work.paused()) && observation.fault == null)) {
                observation.committedDuringPause |= spent > 0;
                return DEFERRED;
            }
            if (!observation.committedDuringPause) return result;
            // The earlier packet already chose this pair. Finish the visit here even if its next probe finds no stock.
            observation.committedDuringPause = false;
            return result == REFUNDED ? REFUNDED : USED;
        }

        private ParallelDispatch.Outcome tryPair(int from, int to) {
            if (!line.running || line.dag != dag || dag.turn != turn) return STOP;
            fromMember = from;
            toMember = to;
            observation.state = "waiting";
            observation.partialScan = false;
            observation.faultLocation(-1, -1);
            accessed = faults = 0;
            targetFailure = null;
            lastAccessSource = from >= 0;
            long returned = 0;
            beginProbeSequence();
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
                                chemicalRoute, observation.chemicalPair(from, to), edge.threshold(), mediaAccess, mediaCommits);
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
                if (deferred == MediaCommitAccess.Deferred.NO_POWER) return DEFERRED;
                if (deferred == MediaCommitAccess.Deferred.CANCELLED) return STOP;
                observation.partialScan = deferred == MediaCommitAccess.Deferred.BUDGET;
                observation.state = observation.partialScan ? "waiting" : "unavailable";
                if (!observation.partialScan) pointToAccessedMember();
                return remember(observation.partialScan ? DEFERRED : lastAccessSource ? NEXT_SOURCE : NEXT_TARGET);
            } catch (RuntimeException unusableCapability) {
                failed();
                observation.state = "unavailable";
            } finally {
                endProbeSequence();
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
                case "gated" -> 9;
                case "out_of_range" -> 8;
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
        @Override public void beginProbeSequence() { endpointWork.probeSequence(true); }
        @Override public void endProbeSequence() { endpointWork.probeSequence(false); }

        @Override public boolean reserve(int writes, int probes) {
            if (scope.profilePending()) return false;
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

        @Override public void settle() {
            endpointWork.settle();
            operationStarted = false;
        }

        @Override public boolean portCurrent(boolean sourcePort) {
            var port = sourcePort ? source : target;
            var binding = sourcePort ? sourceBinding : targetBinding;
            int node = sourcePort ? edge.from() : edge.to();
            int member = sourcePort ? fromMember : toMember;
            // Providers can change a lock or replace a binding during another handler's callback.
            return (operationStarted || !scope.profilePending()) && line.dismantle == null && line.dag == dag
                    && port != null && port.status() == Availability.AVAILABLE
                    && current(port) && binding != null && dag.device(node, member) == binding
                    && DagDeviceAccess.access(scope, binding, dag) == Availability.AVAILABLE
                    && line.dismantle == null && line.dag == dag && current(port) && dag.device(node, member) == binding
                    && (operationStarted || !scope.profilePending());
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
            if (!operationStarted) {
                // A simulation may stop this line, reload its profile, or replace its controller.
                if (!endpointWork.writeReserved() || controller == null || !scope.anchorAvailable()
                        || scope.profilePending() || ControllerLifecycle.capturing(scope.level())
                        || !line.running || line.dismantle != null || line.dag != dag || dag.turn != turn
                        || !revision.equals(line.graphRevision) || FactoryEnergy.controller(scope) != controller
                        || !current(source) || !current(target)) throw MediaCommitAccess.Deferred.CANCELLED;
                if (!controller.energy().admitOperation(tick)) {
                    LiveLineService.pauseForPower(line);
                    throw MediaCommitAccess.Deferred.NO_POWER;
                }
                // The same reservation owns delivery/refund, even if its first provider stops the line.
                operationStarted = true;
            }
            accessing(sourcePort);
            if (round != null) round.attemptedWrite(sourcePort ? source : target);
        }

        @Override
        public void failed() {
            if (!operationStarted && scope.profilePending()) return;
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
