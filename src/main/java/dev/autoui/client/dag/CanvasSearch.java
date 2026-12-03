package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.BiFunction;

final class CanvasSearch {
    private CanvasSearch() {}

    record Hit(int node, int edge, String label) {}

    static List<Hit> results(String query, Reply view, Function<NodeView, String> nodeLabel,
                             BiFunction<EdgeView, String, String> selectorLabel) {
        var term = fold(query);
        if (term.isEmpty() || view == null) return List.of();
        var hits = new ArrayList<Hit>();
        view.nodes().stream().sorted(Comparator.comparingInt(NodeView::id))
                .filter(n -> matches(term, n, nodeLabel)).forEach(n -> hits.add(new Hit(n.id(), -1, nodeLabel.apply(n))));
        view.edges().stream().sorted(Comparator.comparingInt(EdgeView::id)).forEach(edge -> {
            for (var rule : selectors(edge)) {
                var label = selectorLabel.apply(edge, rule);
                if (fold(rule).contains(term) || fold(label).contains(term)) {
                    hits.add(new Hit(edge.from(), edge.id(), label));
                    break;
                }
            }
        });
        return List.copyOf(hits);
    }

    private static List<String> selectors(EdgeView edge) {
        return edge.filter().isEmpty() ? edge.allow() : edge.filter().selection().selectors();
    }

    static List<Integer> matches(String query, List<NodeView> nodes, Function<NodeView, String> displayName) {
        var term = fold(query);
        if (term.isEmpty()) return List.of();
        return nodes.stream().filter(node -> matches(term, node, displayName)).map(NodeView::id).sorted().toList();
    }

    private static boolean matches(String term, NodeView node, Function<NodeView, String> displayName) {
        String id = Integer.toString(node.id());
        if (term.startsWith("#")) return term.substring(1).equals(id);
        return term.equals(id) || fold(node.name()).contains(term) || fold(displayName.apply(node)).contains(term)
                || node.block() != null && node.block().toString().contains(term);
    }

    private static String fold(String value) { return value == null ? "" : value.strip().toLowerCase(Locale.ROOT); }
}
