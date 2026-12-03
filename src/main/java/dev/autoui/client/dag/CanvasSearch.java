package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.NodeView;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

final class CanvasSearch {
    private CanvasSearch() {}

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
