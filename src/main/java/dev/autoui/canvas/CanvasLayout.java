package dev.autoui.canvas;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.CanvasModel.Type;

import java.util.List;

public final class CanvasLayout {
    private CanvasLayout() {}

    public static void arrange(CanvasModel graph, int nodeWidth, int nodeHeight) {
        int columnPitch = nodeWidth + 67, rowPitch = nodeHeight + 44;
        int[] rows = new int[3];
        for (var node : graph.nodes()) {
            int column = switch (node.kind()) {
                case SOURCE -> 0;
                case FOUNDRY, MACHINE -> 1;
                case STORAGE -> 2;
                default -> -1;
            };
            if (column >= 0) node.move(column * columnPitch, rows[column]++ * rowPitch);
        }
        int controlRow = Math.max(1, Math.max(rows[0], Math.max(rows[1], rows[2])));
        int mediaRow = controlRow;
        for (var type : List.of(Type.ENERGY, Type.FLUID)) {
            int sources = 0, targets = 0;
            for (var node : graph.nodes()) {
                var port = node.kind().ports().getFirst();
                if (port.type() != type) continue;
                if (port.output()) node.move(0, (mediaRow + sources++) * rowPitch);
                else node.move(columnPitch, (mediaRow + targets++) * rowPitch);
            }
            mediaRow += Math.max(sources, targets);
        }
        int watchRow = mediaRow, ruleRow = controlRow;
        for (var node : graph.nodes()) {
            if (node.kind() == Kind.WATCH) node.move(0, watchRow++ * rowPitch);
            if (node.kind() == Kind.RULE) node.move(2 * columnPitch, ruleRow++ * rowPitch);
        }
    }
}
