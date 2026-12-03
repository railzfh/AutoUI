package dev.autoui.client;

import dev.autoui.canvas.Viewport.Point;

import java.util.ArrayList;
import java.util.List;

/** Tessellates a GUI-space polyline without accessing the renderer. */
final class SmoothRibbon {
    private static final double EPSILON = 1e-6;
    private static final double DASH = 7, GAP = 5;
    private static final double MITER_COS = Math.sqrt(0.5) - EPSILON;

    record Vertex(double x, double y, double coverage) {}

    @FunctionalInterface
    interface QuadSink {
        void quad(Vertex a, Vertex b, Vertex c, Vertex d);
    }

    private record Section(Vertex leftEdge, Vertex leftCore, Vertex rightCore, Vertex rightEdge) {}

    private record Segment(Point end, double dx, double dy, double length) {
        static Segment between(Point from, Point to) {
            double x = to.x() - from.x(), y = to.y() - from.y();
            double length = Math.hypot(x, y);
            return new Segment(to, x / length, y / length, length);
        }
    }

    private SmoothRibbon() {}

    static void tessellate(List<Point> points, double width, double pixel, boolean dashed, QuadSink sink) {
        if (points.size() < 2 || !(width > 0 && Double.isFinite(width))
                || !(pixel > 0 && Double.isFinite(pixel))) return;
        var path = new ArrayList<Point>(points.size());
        for (var point : points) {
            if (!Double.isFinite(point.x()) || !Double.isFinite(point.y())) return;
            addDistinct(path, point);
        }
        var stroke = new Stroke(width, pixel, sink);
        if (dashed) stroke.dashes(path);
        else stroke.strip(path);
    }

    private static void addDistinct(List<Point> path, Point point) {
        if (!path.isEmpty()) {
            double dx = point.x() - path.getLast().x(), dy = point.y() - path.getLast().y();
            if (dx * dx + dy * dy <= EPSILON * EPSILON) return;
        }
        path.add(point);
    }

    private static Point at(Point start, Point end, double fraction) {
        if (fraction == 0) return start;
        if (fraction == 1) return end;
        return new Point(start.x() + (end.x() - start.x()) * fraction,
                start.y() + (end.y() - start.y()) * fraction);
    }

    private static List<Point> straightSpan(List<Point> points) {
        if (points.size() < 3) return points;
        var start = points.getFirst();
        var axis = Segment.between(start, points.get(1));
        var first = start;
        var last = axis.end();
        double min = 0, max = axis.length();
        for (int i = 2; i < points.size(); i++) {
            var point = points.get(i);
            double dx = point.x() - start.x(), dy = point.y() - start.y();
            if (Math.abs(dx * axis.dy() - dy * axis.dx()) > EPSILON) return points;
            double along = dx * axis.dx() + dy * axis.dy();
            if (along < min) {
                min = along;
                first = point;
            } else if (along > max) {
                max = along;
                last = point;
            }
        }
        return List.of(first, last);
    }

    private static final class Stroke {
        private final double halfPixel, inner, outer, opacity;
        private final QuadSink sink;

        Stroke(double width, double pixel, QuadSink sink) {
            this.halfPixel = pixel * 0.5;
            this.inner = Math.abs(width - pixel) * 0.5;
            this.outer = width * 0.5 + halfPixel;
            this.opacity = Math.min(1, width / pixel);
            this.sink = sink;
        }

        void dashes(List<Point> points) {
            var dash = new ArrayList<Point>();
            double remaining = DASH;
            boolean on = true;
            for (int i = 1; i < points.size(); i++) {
                var start = points.get(i - 1);
                var end = points.get(i);
                double length = Math.hypot(end.x() - start.x(), end.y() - start.y());
                if (!Double.isFinite(length)) return;
                for (double offset = 0; offset < length; ) {
                    double available = length - offset;
                    boolean boundary = remaining <= available;
                    double next = remaining < available ? offset + remaining : length;
                    if (next == offset) return;
                    if (on) {
                        if (dash.isEmpty()) dash.add(at(start, end, offset / length));
                        addDistinct(dash, at(start, end, next / length));
                    }
                    if (boundary) {
                        if (on) {
                            strip(dash);
                            dash.clear();
                        }
                        on = !on;
                        remaining = on ? DASH : GAP;
                    } else {
                        remaining -= available;
                    }
                    offset = next;
                }
            }
            if (on) strip(dash);
        }

        void strip(List<Point> points) {
            if (points.size() < 2) return;
            // A collinear run covers one span even if it doubles back. Dashes were already clipped.
            points = straightSpan(points);
            var start = points.getFirst();
            var leg = Segment.between(start, points.get(1));
            double coverage = opacity;
            double cap = Math.min(halfPixel, leg.length() * 0.45);
            if (points.size() == 2) {
                // The two cap ramps share one lower peak if the dash is shorter than a pixel.
                coverage *= Math.min(1, leg.length() / (halfPixel * 2));
                cap = Math.min(halfPixel, leg.length() - halfPixel);
            }
            var previous = endpoint(start, leg, cap, coverage);
            connect(endpoint(start, leg, -halfPixel, 0), previous);
            for (int i = 2; i < points.size(); i++) {
                var next = Segment.between(leg.end(), points.get(i));
                previous = join(previous, leg, next, coverage);
                leg = next;
            }
            double endCap = points.size() == 2 ? cap : Math.min(halfPixel, leg.length() * 0.45);
            var last = endpoint(leg.end(), leg, -endCap, coverage);
            connect(previous, last);
            connect(last, endpoint(leg.end(), leg, halfPixel, 0));
        }

        private Section join(Section previous, Segment incoming, Segment outgoing, double coverage) {
            var point = incoming.end();
            double nx = -incoming.dy() - outgoing.dy(), ny = incoming.dx() + outgoing.dx();
            double normalLength = Math.hypot(nx, ny);
            double cos = normalLength * 0.5;
            double sin = Math.sqrt(Math.max(0, 1 - cos * cos));
            double reach = cos > EPSILON ? outer * sin / cos : Double.POSITIVE_INFINITY;
            // Each end of a leg may use less than half of it; the bands cannot fold back down the leg.
            double room = Math.min(incoming.length(), outgoing.length()) * 0.45;
            if (cos >= MITER_COS && reach <= room) {
                var section = section(point.x(), point.y(), nx / (normalLength * cos),
                        ny / (normalLength * cos), coverage);
                connect(previous, section);
                return section;
            }

            double cross = incoming.dx() * outgoing.dy() - incoming.dy() * outgoing.dx();
            double dot = incoming.dx() * outgoing.dx() + incoming.dy() * outgoing.dy();
            double turn = Math.atan2(cross, dot);
            boolean leftInside = turn >= 0;
            double side = leftInside ? 1 : -1;
            double ix = normalLength > EPSILON ? side * nx / normalLength : -incoming.dx();
            double iy = normalLength > EPSILON ? side * ny / normalLength : -incoming.dy();
            double coreReach = inner == 0 ? 0 : Math.min(inner / cos, room / sin);
            // At a pinched corner both inner rails meet, keeping the strip from crossing itself there.
            double edgeReach = reach <= room ? outer / cos : coreReach;
            var core = vertex(point.x(), point.y(), ix, iy, coreReach, coverage);
            var edge = vertex(point.x(), point.y(), ix, iy, edgeReach, 0);

            var section = roundSection(point, -incoming.dy(), incoming.dx(), leftInside, core, edge, coverage);
            connect(previous, section);
            int steps = Math.max(1, (int) Math.ceil(Math.abs(turn) / (Math.PI / 4)));
            for (int i = 1; i <= steps; i++) {
                double rx = -outgoing.dy(), ry = outgoing.dx();
                if (i < steps) {
                    double angle = turn * i / steps;
                    rx = -incoming.dy() * Math.cos(angle) - incoming.dx() * Math.sin(angle);
                    ry = -incoming.dy() * Math.sin(angle) + incoming.dx() * Math.cos(angle);
                }
                var next = roundSection(point, rx, ry, leftInside, core, edge, coverage);
                connect(section, next);
                section = next;
            }
            return section;
        }

        private Section roundSection(Point point, double nx, double ny, boolean leftInside,
                                     Vertex insideCore, Vertex insideEdge, double coverage) {
            double side = leftInside ? -1 : 1;
            var outsideCore = vertex(point.x(), point.y(), nx, ny, side * inner, coverage);
            var outsideEdge = vertex(point.x(), point.y(), nx, ny, side * outer, 0);
            return leftInside ? new Section(insideEdge, insideCore, outsideCore, outsideEdge)
                    : new Section(outsideEdge, outsideCore, insideCore, insideEdge);
        }

        private Section endpoint(Point point, Segment leg, double offset, double coverage) {
            return section(point.x() + leg.dx() * offset, point.y() + leg.dy() * offset,
                    -leg.dy(), leg.dx(), coverage);
        }

        private Section section(double x, double y, double nx, double ny, double coverage) {
            return new Section(vertex(x, y, nx, ny, outer, 0), vertex(x, y, nx, ny, inner, coverage),
                    vertex(x, y, nx, ny, -inner, coverage), vertex(x, y, nx, ny, -outer, 0));
        }

        private void connect(Section a, Section b) {
            if (a.leftEdge() != b.leftEdge() || a.leftCore() != b.leftCore()) {
                emit(a.leftEdge(), b.leftEdge(), b.leftCore(), a.leftCore());
            }
            emit(a.leftCore(), b.leftCore(), b.rightCore(), a.rightCore());
            if (a.rightCore() != b.rightCore() || a.rightEdge() != b.rightEdge()) {
                emit(a.rightCore(), b.rightCore(), b.rightEdge(), a.rightEdge());
            }
        }

        private void emit(Vertex a, Vertex b, Vertex c, Vertex d) {
            // GUI front faces have negative area. A concave quad needs the other diagonal.
            if (area(a, b, c) > 0 || area(c, d, a) > 0) sink.quad(b, c, d, a);
            else sink.quad(a, b, c, d);
        }
    }

    private static double area(Vertex a, Vertex b, Vertex c) {
        return (b.x() - a.x()) * (c.y() - a.y()) - (b.y() - a.y()) * (c.x() - a.x());
    }

    private static Vertex vertex(double x, double y, double dx, double dy, double radius, double coverage) {
        return new Vertex(x + dx * radius, y + dy * radius, coverage);
    }
}
