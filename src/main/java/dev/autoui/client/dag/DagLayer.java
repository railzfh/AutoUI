package dev.autoui.client.dag;

import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.dag.MediaType;

enum DagLayer {
    ALL(null), ITEM(MediaType.ITEM), FLUID(MediaType.FLUID), ENERGY(MediaType.ENERGY), CHEMICAL(MediaType.CHEMICAL);

    private final MediaType type;

    DagLayer(MediaType type) { this.type = type; }

    MediaType type() { return type; }

    static DagLayer of(MediaType type) {
        return switch (type) {
            case null -> ALL;
            case ITEM -> ITEM;
            case FLUID -> FLUID;
            case ENERGY -> ENERGY;
            case CHEMICAL -> CHEMICAL;
        };
    }

    boolean includes(MediaType media) { return type == null || type == media; }

    boolean includes(NodeView node) {
        return node != null && (this == ALL || DagEditor.isRelay(node)
                || node.ports().stream().anyMatch(port -> includes(port.type())));
    }
}
