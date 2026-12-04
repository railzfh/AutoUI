package dev.autoui.client.registrar;

import dev.autoui.logistics.registry.RelativeFace;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static dev.autoui.logistics.registry.RelativeFace.*;

record RegistrarLayout(int left, int width, int footerY, int rows) {
    static final int TAB_Y = 39;
    static final int TOOL_Y = 62;
    static final int ROW_Y = 85;
    private static final int STEP = 20;
    private static final int GAP = 4;

    record Rect(int x, int y, int width, int height) {
        int right() { return x + width; }
        int bottom() { return y + height; }
    }

    static RegistrarLayout create(int width, int height) {
        int usable = Math.max(0, Math.min(400, width - 16)), footer = height - 27;
        return new RegistrarLayout((width - usable) / 2, usable, footer, Math.max(0, (footer - ROW_Y - 3) / STEP));
    }

    List<Rect> tabs(int count) { return split(TAB_Y, 18, count); }
    List<Rect> tools(int count) { return split(TOOL_Y, 18, count); }

    Map<RelativeFace, Rect> faces() {
        var middle = split(ROW_Y + STEP, 19, 4);
        var front = middle.get(1);
        return Map.of(UP, new Rect(front.x(), ROW_Y, front.width(), front.height()),
                LEFT, middle.getFirst(), FRONT, front, RIGHT, middle.get(2), BACK, middle.getLast(),
                DOWN, new Rect(front.x(), ROW_Y + 2 * STEP, front.width(), front.height()));
    }

    private List<Rect> split(int y, int height, int count) {
        int free = width - GAP * (count - 1);
        return IntStream.range(0, count).mapToObj(i -> new Rect(left + i * GAP + free * i / count, y,
                free * (i + 1) / count - free * i / count, height)).toList();
    }

    Rect row(int index) { return new Rect(left, ROW_Y + STEP * index, width, 17); }
    int pageCount(int size) { return rows == 0 ? 1 : Math.max(1, Math.ceilDiv(size, rows)); }

    <T> List<T> slice(List<T> entries, int page) {
        int first = Math.clamp(page, 0, pageCount(entries.size()) - 1) * rows;
        return entries.subList(first, Math.min(entries.size(), first + rows));
    }
}
