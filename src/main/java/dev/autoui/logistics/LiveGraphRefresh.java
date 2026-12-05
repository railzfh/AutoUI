package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.PagedWire.GraphState;
import dev.autoui.logistics.WorkBudgetGovernor.Work;

import java.util.List;

/** Builds exportable LIVE geometry one record at a time, without opening device capabilities. */
final class LiveGraphRefresh implements AutoCloseable {
    private final Snapshot control;
    private final DagLineState dag;
    private final ProbeScope scope;
    private final PagedWire.Builder pages = new PagedWire.Builder();
    private int node, edge;
    private boolean header;

    LiveGraphRefresh(Snapshot control, Line line, ProbeScope scope) {
        this.control = control;
        this.dag = line.dag;
        this.scope = scope;
    }

    DagGraphPages.LiveDelivery advance(Work work, int quantum) {
        try {
            if (!header) {
                if (!work.maintenance(1)) return null;
                DagGraphPages.addLiveHeader(pages, control);
                header = true;
            }
            var nodes = dag.graph.nodes();
            var edges = dag.graph.edges();
            while (node < nodes.size()) {
                if (quantum-- == 0 || !work.maintenance(1)) return null;
                // Handoff navigation and x-ray are requested on the separate canvas READ channel.
                DagGraphPages.addNode(pages, DagLineView.node(scope, dag, nodes.get(node++), List.of()));
            }
            while (edge < edges.size()) {
                if (quantum-- == 0 || !work.maintenance(1)) return null;
                DagGraphPages.addEdge(pages, DagLineView.edge(scope, dag, control.running(), edges.get(edge++)));
            }
            return new DagGraphPages.LiveDelivery(control, pages.finish());
        } catch (PagedWire.LimitExceeded tooLarge) {
            return compact(GraphState.LIMIT);
        } catch (IllegalArgumentException unavailable) {
            return compact(GraphState.UNAVAILABLE);
        }
    }

    private DagGraphPages.LiveDelivery compact(GraphState state) {
        return new DagGraphPages.LiveDelivery(control.withoutTopology(state), null);
    }

    @Override public void close() { pages.close(); }
}
