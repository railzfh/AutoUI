package dev.autoui.canvas;

import dev.autoui.canvas.CanvasModel.Kind;
import dev.autoui.canvas.Viewport.Point;
import dev.autoui.logistics.media.MediaKind;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.Properties;

public final class CanvasLayout {
    private static final int MAX_COORDINATE = 50_000;
    private final EnumMap<Kind, Point> nodes = new EnumMap<>(Kind.class);
    private Point center;
    private double zoom;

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
        for (var kind : MediaKind.values()) {
            int sources = 0, targets = 0;
            for (var node : graph.nodes()) {
                if (node.kind().mediaKind() != kind) continue;
                if (node.kind().mediaSource()) node.move(0, (mediaRow + sources++) * rowPitch);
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

    public Point position(Kind kind, double defaultX, double defaultY) {
        return nodes.getOrDefault(kind, new Point(defaultX, defaultY));
    }

    public boolean hasPosition(Kind kind) { return nodes.containsKey(kind); }

    public void move(Kind kind, double x, double y) {
        if (validCoordinate(x) && validCoordinate(y)) nodes.put(kind, new Point(x, y));
    }

    public void capture(Viewport view, int width, int height) {
        var point = view.toGraph(width / 2.0, height / 2.0);
        if (validCoordinate(point.x()) && validCoordinate(point.y())) {
            center = point;
            zoom = view.zoom();
        }
    }

    public boolean restore(Viewport view, int width, int height) {
        if (center == null) return false;
        view.zoomAt(0, 0, zoom / view.zoom());
        var current = view.toScreen(center.x(), center.y());
        view.pan(width / 2.0 - current.x(), height / 2.0 - current.y());
        return true;
    }

    public static Path fileForLine(Path legacy, String lineId) {
        if (legacy == null || lineId == null || !lineId.matches("line-[1-9][0-9]{0,18}")) return null;
        if (lineId.equals("line-1")) return legacy;
        var fileName = legacy.getFileName().toString();
        var base = fileName.endsWith(".properties") ? fileName.substring(0, fileName.length() - ".properties".length()) : fileName;
        return legacy.resolveSibling(base + "-" + lineId + ".properties");
    }

    public static CanvasLayout read(Path file) throws IOException {
        var layout = new CanvasLayout();
        if (!Files.isRegularFile(file) || Files.size(file) > 4096) return layout;
        var props = new Properties();
        try (var reader = Files.newBufferedReader(file)) { props.load(reader); }
        catch (IllegalArgumentException malformed) { return layout; }
        if (!"1".equals(props.getProperty("version"))) return layout;
        for (var kind : Kind.values()) {
            var xy = parse(props.getProperty(kind.name()), 2);
            if (xy != null) layout.move(kind, xy[0], xy[1]);
        }
        var view = parse(props.getProperty("view"), 3);
        if (view != null && validCoordinate(view[0]) && validCoordinate(view[1]) && view[2] >= .1 && view[2] <= 2.5) {
            layout.center = new Point(view[0], view[1]);
            layout.zoom = view[2];
        }
        return layout;
    }

    public void write(Path file) throws IOException {
        var props = new Properties();
        props.setProperty("version", "1");
        nodes.forEach((kind, point) -> props.setProperty(kind.name(), point.x() + "," + point.y()));
        if (center != null) props.setProperty("view", center.x() + "," + center.y() + "," + zoom);
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), "layout-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temp)) { props.store(writer, null); }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean validCoordinate(double n) { return Double.isFinite(n) && Math.abs(n) <= MAX_COORDINATE; }

    private static double[] parse(String input, int count) {
        if (input == null) return null;
        var values = input.split(",", -1);
        if (values.length != count) return null;
        var result = new double[count];
        try {
            for (int i = 0; i < count; i++) result[i] = Double.parseDouble(values[i]);
            return result;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
