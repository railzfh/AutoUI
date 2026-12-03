package dev.autoui.client;

final class UiShapes {
    @FunctionalInterface
    interface RectSink {
        void fill(int x, int y, int width, int height, int color);
    }

    private UiShapes() {}

    static int clampRadius(int width, int height, int radius) {
        return Math.clamp(radius, 0, Math.max(0, Math.min(width, height) / 2));
    }

    static void rasterRound(RectSink sink, int x, int y, int width, int height, int radius, int color) {
        if (width <= 0 || height <= 0) return;
        radius = clampRadius(width, height, radius);
        int middle = height - 2 * radius;
        if (middle > 0) sink.fill(x, y + radius, width, middle, color);
        for (int row = 0; row < radius; row++) {
            double edge = radius - row - 0.5;
            int inset = (int) Math.floor(radius - Math.sqrt((double) radius * radius - edge * edge));
            sink.fill(x + inset, y + row, width - 2 * inset, 1, color);
            sink.fill(x + inset, y + height - 1 - row, width - 2 * inset, 1, color);
        }
    }
}
