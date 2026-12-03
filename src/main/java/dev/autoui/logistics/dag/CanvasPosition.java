package dev.autoui.logistics.dag;

/** Integer coordinates relative to the drawable canvas, not world coordinates. */
public record CanvasPosition(int x, int y) {
    public static final int MAX = 4096;

    public CanvasPosition {
        if (x < 0 || x > MAX || y < 0 || y > MAX) throw new IllegalArgumentException("Canvas position out of bounds");
    }
}
