package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineService.Readiness;
import dev.autoui.logistics.WorkBudgetGovernor.Work;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import dev.autoui.logistics.model.Availability;
import net.neoforged.neoforge.energy.IEnergyStorage;

/** Cursor for a saved, stopped line. An authorized pair is proved live before publishing run intent. */
final class DagResume {
    private enum Pair { READY, NEXT_SOURCE, NEXT_TARGET, SKIP_EDGE }

    private int index, source, target, lossAt;

    Readiness probe(ProbeScope scope, Line line, Work work, int quantum) {
        var dag = line.dag;
        if (!dag.valid()) return new Readiness(BlockingReason.INVALID_GRAPH);
        if (dag.ordered.isEmpty()) return new Readiness(BlockingReason.EMPTY_GRAPH);
        if (line.profile.maxEdgeAttempts() == 0) return new Readiness(BlockingReason.NO_ENABLED_EDGE);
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
                if (DagDispatch.budget(line.profile, edge.type()) == 0 || transit != null && transit.fault != null) {
                    nextEdge();
                    continue;
                }
                boolean escrow = transit != null && !transit.pending.isEmpty();
                var sources = dag.memberIds(edge.from());
                var targets = dag.memberIds(edge.to());
                Pair result = pair(scope, dag, edge, escrow ? -1 : sources[source], targets[target], endpoints, work);
                if (result == Pair.READY) return Readiness.READY;
                if (result == Pair.SKIP_EDGE) nextEdge();
                else if (result == Pair.NEXT_SOURCE || ++target == targets.length) {
                    target = 0;
                    if (escrow || ++source == sources.length) nextEdge();
                }
                if (line.dag != dag || !line.desiredRunning || !line.autoResume) {
                    return new Readiness(BlockingReason.UNAUTHORIZED);
                }
            }
            return new Readiness(BlockingReason.MISSING);
        } catch (Deferred deferred) {
            if (deferred == Deferred.BUDGET) return null;
            throw deferred;
        } finally {
            endpoints.end();
        }
    }

    private void nextEdge() {
        index++;
        source = target = 0;
    }

    private static Pair pair(ProbeScope scope, DagLineState dag, Edge edge, int source, int target,
                             DagEndpointWork endpoints, Work work) {
        DagDeviceAccess.Port from = null;
        if (source >= 0) {
            try {
                from = DagDeviceAccess.probeMember(scope, dag, edge, true, source, endpoints);
                if (!ready(from, edge.type(), true, false)) return Pair.NEXT_SOURCE;
            } catch (Deferred deferred) {
                if (deferred == Deferred.COOLDOWN) return Pair.NEXT_SOURCE;
                throw deferred;
            } catch (RuntimeException badSource) {
                return Pair.NEXT_SOURCE;
            }
        }
        try {
            boolean array = dag.members.containsKey(edge.from()) || dag.members.containsKey(edge.to());
            boolean feedback = edge.role() == EdgeRole.FEEDBACK;
            var to = DagDeviceAccess.probeMember(scope, dag, edge, false, target, endpoints);
            if (!ready(to, edge.type(), false, (array || from == null) && feedback)
                    || from != null && !DagDeviceAccess.canPair(scope, from, to, array)
                    || from != null && !array && feedback && !BufferCapacity.feedbackEligible(scope, edge, from, to)) {
                return Pair.NEXT_TARGET;
            }
            if (edge.relay() == DagGraph.NO_RELAY) return Pair.READY;
            if (!work.probe(1)) throw Deferred.BUDGET;
            var relay = DagDeviceAccess.relayAvailability(scope, dag.devices.get(edge.relay()));
            dag.observeMember(edge.relay(), 0, relay);
            return relay == Availability.AVAILABLE ? Pair.READY : Pair.SKIP_EDGE;
        } catch (Deferred deferred) {
            if (deferred == Deferred.COOLDOWN) return Pair.NEXT_TARGET;
            throw deferred;
        } catch (RuntimeException badReceiver) {
            return Pair.NEXT_TARGET;
        }
    }

    private static boolean ready(DagDeviceAccess.Port port, MediaType medium, boolean source, boolean buffer) {
        return port.status() == Availability.AVAILABLE
                && (!(port.handler() instanceof IEnergyStorage energy) || (source ? energy.canExtract() : energy.canReceive()))
                && (!buffer || BufferCapacity.present(medium, port.handler()));
    }
}
