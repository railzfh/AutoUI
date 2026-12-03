package dev.autoui.client.dag;

import dev.autoui.client.UiPainter;
import dev.autoui.client.dag.DagCanvasTools.Symbol;

final class DagCanvasIcons {
    private DagCanvasIcons() {}

    static void draw(UiPainter p, Symbol symbol, int x, int y, int color) {
        switch (symbol) {
            case UNDO, REDO, LEFT, RIGHT -> {
                int direction = symbol == Symbol.UNDO || symbol == Symbol.LEFT ? 1 : -1;
                boolean history = symbol == Symbol.UNDO || symbol == Symbol.REDO;
                int tip = x - direction * (history ? 4 : 2);
                p.rect(tip, y, 1, 1, color);
                for (int i = 1; i <= 3; i++) {
                    p.rect(tip + i * direction, y - i, 1, 1, color);
                    p.rect(tip + i * direction, y + i, 1, 1, color);
                }
                if (history) {
                    p.rect(x - 3, y, 7, 1, color);
                    p.rect(x + direction * 4, y + 1, 1, 3, color);
                }
            }
            case LAYOUT -> {
                box(p, x - 5, y - 2, 4, 5, color);
                box(p, x + 2, y - 4, 4, 4, color);
                box(p, x + 2, y + 1, 4, 4, color);
                p.rect(x - 1, y, 3, 1, color);
            }
            case FIND -> {
                p.frame(x - 5, y - 5, 8, 8, 3, color, 0);
                for (int i = 1; i < 5; i++) p.rect(x + i, y + i, 2, 1, color);
            }
            case COPY -> {
                p.rect(x - 4, y - 5, 6, 1, color);
                p.rect(x - 4, y - 5, 1, 8, color);
                box(p, x - 2, y - 3, 7, 9, color);
            }
            case PASTE -> {
                box(p, x - 4, y - 4, 9, 10, color);
                p.rect(x - 2, y - 5, 5, 3, color);
                p.rect(x - 2, y, 5, 1, color);
                p.rect(x - 2, y + 2, 4, 1, color);
            }
            case LOCATE -> {
                box(p, x - 3, y - 3, 7, 7, color);
                p.rect(x - 5, y, 3, 1, color);
                p.rect(x + 3, y, 3, 1, color);
                p.rect(x, y - 5, 1, 3, color);
                p.rect(x, y + 3, 1, 3, color);
            }
        }
    }

    private static void box(UiPainter p, int x, int y, int width, int height, int color) {
        p.rect(x, y, width, 1, color);
        p.rect(x, y + height - 1, width, 1, color);
        p.rect(x, y + 1, 1, height - 2, color);
        p.rect(x + width - 1, y + 1, 1, height - 2, color);
    }
}
