package dev.autoui.canvas;

public final class Viewport {
    public record Point(double x, double y) {}
    private static final double MAX_ZOOM = 2.5;
    private double zoom = 1;
    private double x;
    private double y;

    public Point toScreen(double graphX, double graphY) {
        return new Point(graphX * zoom + x, graphY * zoom + y);
    }

    public Point toGraph(double screenX, double screenY) {
        return new Point((screenX - x) / zoom, (screenY - y) / zoom);
    }

    public void pan(double dx, double dy) {
        x += dx;
        y += dy;
    }

    public void zoomAt(double screenX, double screenY, double factor) {
        var anchor = toGraph(screenX, screenY);
        zoom = Math.max(0.10, Math.min(MAX_ZOOM, zoom * factor));
        x = screenX - anchor.x() * zoom;
        y = screenY - anchor.y() * zoom;
    }

    public void fit(double left, double top, double right, double bottom, double width, double height) {
        double usableWidth = Math.max(1, width - Math.min(56, width / 5));
        double usableHeight = Math.max(1, height - Math.min(100, height / 4));
        zoom = Math.min(1.2, Math.min(usableWidth / Math.max(1, right - left), usableHeight / Math.max(1, bottom - top)));
        x = width / 2 - (left + right) / 2 * zoom;
        y = height / 2 - (top + bottom) / 2 * zoom;
    }

    public double zoom() {
        return zoom;
    }
}
