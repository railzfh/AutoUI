package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineService.Readiness;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import dev.autoui.logistics.model.Availability;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/** A stopped line's readiness scan; only indexes and negative observations cross ticks. */
final class DagResume {
    private enum Pair { READY, NEXT_SOURCE, NEXT_TARGET, SKIP_EDGE }

    final UUID revision;
    private int index, source, target, lossAt;
    private boolean retried, incomplete;
    private Readiness firstFailure;

    DagResume(Line line) { revision = line.graphRevision; }

    Readiness probe(ProbeScope scope, Line line, WorkBudgetGovernor.Work work, int quantum, BooleanSupplier current) {
        var dag = line.dag;
        var blocked = LiveLineService.structuralBlocker(scope, line);
        if (blocked != null) return blocked;
        boolean prepaid = true;
        // A non-item accounting fault stops the entire line, even if preceded by a usable edge.
        while (!dag.transit.isEmpty() && lossAt < dag.ordered.size()) {
            if (quantum-- == 0 || !prepaid && !work.maintenance(1)) return null;
            prepaid = false;
            var edge = dag.ordered.get(lossAt++);
            var observation = dag.transit.get(edge.id());
            if (edge.type() != MediaType.ITEM && observation != null && observation.lost > 0) {
                return new Readiness(BlockingReason.EDGE_FAULT, -1, edge.id());
            }
        }
        var endpoints = new DagEndpointWork();
        endpoints.begin(work, scope);
        try {
            while ((index = dag.nextEnabled(index)) < dag.ordered.size()) {
                if (quantum-- == 0 || !prepaid && !work.maintenance(1)) return null;
                prepaid = false;
                var edge = dag.ordered.get(index);
                var transit = dag.transit.get(edge.id());
                if (DagDispatch.budget(line.profile, edge.type()) == 0) {
                    nextEdge();
                    continue;
                }
                if (transit != null && transit.fault != null) {
                    fail(new Readiness(BlockingReason.EDGE_FAULT, -1, edge.id()));
                    nextEdge();
                    continue;
                }
                int outside = LiveLineService.outsideNode(scope, dag, edge);
                if (outside >= 0) {
                    fail(Pair.SKIP_EDGE, Availability.OUT_OF_RANGE, outside, edge);
                    nextEdge();
                    continue;
                }
                boolean escrow = transit != null && !transit.pending.isEmpty();
                var sources = dag.memberIds(edge.from());
                var targets = dag.memberIds(edge.to());
                Pair result;
                endpoints.probeSequence(true);
                try {
                    result = pair(scope, dag, edge, escrow ? -1 : sources[source], targets[target], endpoints, work, current);
                } catch (Deferred deferred) {
                    if (deferred != Deferred.BUDGET) throw deferred;
                    // Retry on a fresh slice once. A pair larger than the *hard* budget must not
                    // permanently hide a cheaper sibling, and is not evidence of a refusal.
                    if (retried) {
                        incomplete = true;
                        advance(Pair.NEXT_TARGET, escrow, sources.length, targets.length);
                    } else retried = true;
                    return null;
                } finally {
                    endpoints.probeSequence(false);
                }
                if (!current.getAsBoolean()) return new Readiness(BlockingReason.UNAUTHORIZED);
                if (result == Pair.READY) return Readiness.READY;
                advance(result, escrow, sources.length, targets.length);
            }
            if (!incomplete) return firstFailure != null ? firstFailure
                    : new Readiness(BlockingReason.NO_ENABLED_EDGE, -1, dag.ordered.getFirst().id());
            index = source = target = lossAt = 0;
            incomplete = retried = false;
            firstFailure = null;
            return null;
        } finally {
            endpoints.end();
        }
    }

    private void advance(Pair result, boolean escrow, int sources, int targets) {
        retried = false;
        if (result == Pair.SKIP_EDGE) nextEdge();
        else if (result == Pair.NEXT_SOURCE || ++target == targets) {
            target = 0;
            if (escrow || ++source == sources) nextEdge();
        }
    }

    private void nextEdge() {
        index++;
        source = target = 0;
    }

    private Pair pair(ProbeScope scope, DagLineState dag, Edge edge, int source, int target,
                      DagEndpointWork endpoints, WorkBudgetGovernor.Work work, BooleanSupplier current) {
        DagDeviceAccess.Port from = null;
        var sourceBinding = source < 0 ? null : dag.device(edge.from(), source);
        var targetBinding = dag.device(edge.to(), target);
        if (source >= 0) {
            try {
                from = DagDeviceAccess.probeMember(scope, dag, edge, true, source, endpoints);
                var status = status(from, edge.type(), true, false);
                if (status != Availability.AVAILABLE) return fail(Pair.NEXT_SOURCE, status, edge.from(), edge);
            } catch (Deferred deferred) {
                if (deferred == Deferred.COOLDOWN) return fail(Pair.NEXT_SOURCE, Availability.MISSING, edge.from(), edge);
                throw deferred;
            } catch (RuntimeException badSource) {
                return fail(Pair.NEXT_SOURCE, Availability.MISSING, edge.from(), edge);
            }
            if (!current.getAsBoolean()) return Pair.NEXT_SOURCE;
        }
        try {
            boolean array = dag.members.containsKey(edge.from()) || dag.members.containsKey(edge.to());
            boolean feedback = edge.role() == EdgeRole.FEEDBACK;
            var to = DagDeviceAccess.probeMember(scope, dag, edge, false, target, endpoints);
            var status = status(to, edge.type(), false, (array || from == null) && feedback);
            if (status != Availability.AVAILABLE) return fail(Pair.NEXT_TARGET, status, edge.to(), edge);
            if (from != null && !DagDeviceAccess.canPair(scope, from, to, array)) {
                return fail(Pair.NEXT_TARGET, Availability.INACCESSIBLE, edge.to(), edge);
            }
            if (from != null && !array && feedback && !BufferCapacity.feedbackEligible(scope, edge, from, to)) {
                return fail(Pair.NEXT_TARGET, Availability.MISSING, edge.to(), edge);
            }
            if (edge.relay() != DagGraph.NO_RELAY) {
                if (!work.endpointProbe()) throw Deferred.BUDGET;
                var relay = DagDeviceAccess.relayAvailability(scope, dag.devices.get(edge.relay()));
                dag.observeMember(edge.relay(), 0, relay);
                if (relay != Availability.AVAILABLE) return fail(Pair.SKIP_EDGE, relay, edge.relay(), edge);
            }
            // The last provider can replace the earlier face or change a lock. Fresh loaded-only
            // authority and generation checks do not call the provider again.
            if (from != null && !portCurrent(scope, dag, from, sourceBinding, edge.from(), source)) {
                return fail(Pair.NEXT_SOURCE, Availability.INACCESSIBLE, edge.from(), edge);
            }
            return portCurrent(scope, dag, to, targetBinding, edge.to(), target) && generationCurrent(from) ? Pair.READY
                    : fail(Pair.NEXT_TARGET, Availability.INACCESSIBLE, edge.to(), edge);
        } catch (Deferred deferred) {
            if (deferred == Deferred.COOLDOWN) return fail(Pair.NEXT_TARGET, Availability.MISSING, edge.to(), edge);
            throw deferred;
        } catch (RuntimeException badReceiver) {
            return fail(Pair.NEXT_TARGET, Availability.MISSING, edge.to(), edge);
        }
    }

    private static boolean portCurrent(ProbeScope scope, DagLineState dag, DagDeviceAccess.Port port,
                                       DagLineState.Device binding, int node, int member) {
        return dag.device(node, member) == binding && generationCurrent(port)
                && DagDeviceAccess.access(scope, binding, dag) == Availability.AVAILABLE
                && dag.device(node, member) == binding && generationCurrent(port);
    }

    private static boolean generationCurrent(DagDeviceAccess.Port port) {
        return port == null || port.capabilityGeneration() == null || DagDeviceAccess.generationCurrent(port);
    }

    private Pair fail(Pair disposition, Availability status, int node, Edge edge) {
        fail(LiveLineService.blocked(status, node, edge.id()));
        return disposition;
    }

    private void fail(Readiness failure) {
        if (firstFailure == null || failure.reason() == BlockingReason.OUT_OF_RANGE
                && firstFailure.reason() != BlockingReason.OUT_OF_RANGE && firstFailure.reason() != BlockingReason.EDGE_FAULT) {
            firstFailure = failure;
        }
    }

    private static Availability status(DagDeviceAccess.Port port, MediaType medium, boolean source, boolean buffer) {
        if (port.status() != Availability.AVAILABLE) return port.status();
        return (port.handler() instanceof IEnergyStorage energy && !(source ? energy.canExtract() : energy.canReceive()))
                || buffer && !BufferCapacity.present(medium, port.handler()) ? Availability.MISSING : Availability.AVAILABLE;
    }
}
