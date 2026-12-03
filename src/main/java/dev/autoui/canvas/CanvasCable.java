package dev.autoui.canvas;

import dev.autoui.canvas.Viewport.Point;

import java.util.ArrayList;
import java.util.List;

/** Geometry shared by cable drawing, hit testing and flow pulses. */
public final class CanvasCable {
    private static final double CARD_CLEARANCE = 7, TURN_GAP = 12, PORT_LEAD = 42;

    public record Bounds(double left, double top, double right, double bottom) {
        private Bounds expand(double margin) {
            return new Bounds(left - margin, top - margin, right + margin, bottom + margin);
        }

        public boolean contains(Point p) {
            return p.x() >= left && p.x() <= right && p.y() >= top && p.y() <= bottom;
        }

        public boolean intersects(List<Point> path) {
            for (int i = 1; i < path.size(); i++) {
                if (intersects(path.get(i - 1), path.get(i))) return true;
            }
            return false;
        }

        private boolean intersects(Point a, Point b) {
            if (Math.max(a.x(), b.x()) < left || Math.min(a.x(), b.x()) > right
                    || Math.max(a.y(), b.y()) < top || Math.min(a.y(), b.y()) > bottom) return false;
            double dx = b.x() - a.x();
            if (dx == 0) return true;
            double t1 = (left - a.x()) / dx, t2 = (right - a.x()) / dx;
            double dy = b.y() - a.y();
            double y1 = a.y() + dy * Math.max(0, Math.min(t1, t2));
            double y2 = a.y() + dy * Math.min(1, Math.max(t1, t2));
            return Math.max(y1, y2) >= top && Math.min(y1, y2) <= bottom;
        }
    }

    private CanvasCable() {}

    public static List<Point> avoiding(Point from, Point to, List<Bounds> cards) {
        Bounds fromCard = null, toCard = null;
        var others = new ArrayList<Bounds>(cards.size());
        for (var card : cards) {
            if (fromCard == null && card.contains(from)) fromCard = card;
            else if (toCard == null && card.contains(to)) toCard = card;
            else others.add(card);
        }
        return avoiding(from, to, fromCard, toCard, others);
    }

    public static List<Point> avoiding(Point from, Point to, Bounds fromCard, Bounds toCard, List<Bounds> cards) {
        double corridor = to.x() <= from.x() ? corridorY(fromCard, toCard) : Double.NaN;
        var ordinary = Double.isNaN(corridor) ? curve(from, to, 1) : wrap(from, to, corridor, 1);
        var obstacles = new ArrayList<Bounds>(cards.size() + 2);
        for (var card : cards) {
            var obstacle = card.expand(CARD_CLEARANCE);
            // In tight layouts a port may touch the margin without being covered by the card.
            if (obstacle.contains(from) || obstacle.contains(to)) obstacle = card;
            obstacles.add(obstacle);
        }
        double verticalMargin = verticalMargin(fromCard, toCard);
        var fromObstacle = endpointObstacle(fromCard, from, true, to, verticalMargin);
        if (fromObstacle != null) obstacles.add(fromObstacle);
        var toObstacle = endpointObstacle(toCard, to, false, from, verticalMargin);
        if (toObstacle != null) obstacles.add(toObstacle);

        double top = Double.POSITIVE_INFINITY, bottom = Double.NEGATIVE_INFINITY;
        for (var obstacle : obstacles) {
            if (!obstacle.intersects(ordinary)) continue;
            top = Math.min(top, obstacle.top());
            bottom = Math.max(bottom, obstacle.bottom());
        }
        if (top == Double.POSITIVE_INFINITY) return ordinary;
        var above = detour(from, to, obstacles, top - TURN_GAP, -1);
        var below = detour(from, to, obstacles, bottom + TURN_GAP, 1);
        if (above == null) return below == null ? ordinary : below;
        return below == null || length(above) <= length(below) ? above : below;
    }

    private static double corridorY(Bounds fromCard, Bounds toCard) {
        if (fromCard == null || toCard == null) return Double.NaN;
        if (fromCard.bottom() + 10 <= toCard.top()) return (fromCard.bottom() + toCard.top()) / 2.0;
        if (toCard.bottom() + 10 <= fromCard.top()) return (toCard.bottom() + fromCard.top()) / 2.0;
        return Double.NaN;
    }

    private static double verticalMargin(Bounds fromCard, Bounds toCard) {
        if (fromCard == null || toCard == null) return CARD_CLEARANCE;
        double gap = Math.max(toCard.top() - fromCard.bottom(), fromCard.top() - toCard.bottom());
        if (gap >= 10 && gap < 2 * CARD_CLEARANCE + 2) return Math.min(CARD_CLEARANCE, (gap - 2) / 2.0);
        return CARD_CLEARANCE;
    }

    private static Bounds endpointObstacle(Bounds card, Point port, boolean output, Point otherPort, double verticalMargin) {
        if (card == null) return null;
        double left = output ? card.left() : Math.max(card.left(), port.x() + 1);
        double right = output ? Math.min(card.right(), port.x() - 1) : card.right();
        if (right <= left) return null;
        var expanded = new Bounds(output ? left - CARD_CLEARANCE : left, card.top() - verticalMargin,
                output ? right : right + CARD_CLEARANCE, card.bottom() + verticalMargin);
        if (!expanded.contains(otherPort)) return expanded;
        var tight = new Bounds(left, card.top(), right, card.bottom());
        return tight.contains(otherPort) ? null : tight;
    }

    private static List<Point> detour(Point from, Point to, List<Bounds> obstacles, double lane, int side) {
        while (true) {
            double startX = turnX(from, lane, 1, obstacles), endX = turnX(to, lane, -1, obstacles);
            if (Double.isNaN(startX) || Double.isNaN(endX)) return null;
            var start = new Point(startX, lane);
            var end = new Point(endX, lane);
            double nextLane = lane;
            for (var box : obstacles) {
                if (box.intersects(start, end)) {
                    nextLane = side < 0 ? Math.min(nextLane, box.top() - TURN_GAP)
                            : Math.max(nextLane, box.bottom() + TURN_GAP);
                }
            }
            if (nextLane != lane) {
                lane = nextLane;
                continue;
            }
            var knots = List.of(from, new Point(startX, from.y()), start, end, new Point(endX, to.y()), to);
            var rounded = roundTurns(knots, TURN_GAP, 1);
            if (obstacles.stream().noneMatch(box -> box.intersects(rounded))) return rounded;
            var tight = roundTurns(knots, 3, 1);
            return obstacles.stream().noneMatch(box -> box.intersects(tight)) ? tight : null;
        }
    }

    private static double turnX(Point port, double lane, int direction, List<Bounds> obstacles) {
        // Both approaches start going out of the port: right from an output, left from an input.
        double origin = direction * port.x(), limit = Double.POSITIVE_INFINITY;
        for (var box : obstacles) {
            double near = direction > 0 ? box.left() : -box.right();
            double far = direction > 0 ? box.right() : -box.left();
            if (port.y() < box.top() || port.y() > box.bottom() || far < origin) continue;
            if (near <= origin) return Double.NaN;
            limit = Math.min(limit, near - Math.min(TURN_GAP, (near - origin) / 2));
        }
        double turn = clearColumn(Math.min(origin + PORT_LEAD, limit), limit, port.y(), lane, direction, obstacles);
        if (Double.isNaN(turn)) {
            turn = clearColumn(Math.min(origin + 2, limit), limit, port.y(), lane, direction, obstacles);
        }
        return turn * direction;
    }

    private static double clearColumn(double turn, double limit, double startY, double lane,
                                      int direction, List<Bounds> obstacles) {
        double top = Math.min(startY, lane), bottom = Math.max(startY, lane);
        while (turn <= limit) {
            double next = turn;
            for (var box : obstacles) {
                double near = direction > 0 ? box.left() : -box.right();
                double far = direction > 0 ? box.right() : -box.left();
                if (turn >= near && turn <= far && top <= box.bottom() && bottom >= box.top()) {
                    next = Math.max(next, far + TURN_GAP);
                }
            }
            if (turn == next) return turn;
            turn = next;
        }
        return Double.NaN;
    }

    public static List<Point> curve(Point a, Point b, double scale) {
        double reach = Math.min(92 * scale, Math.max(20 * scale, Math.abs(a.x() - b.x()) * 0.5));
        if (b.x() <= a.x() && Math.abs(a.y() - b.y()) >= 48 * scale) {
            return wrap(a, b, b.y() + (a.y() - b.y()) * .49, scale);
        }
        var points = new ArrayList<Point>(33);
        for (int i = 0; i <= 32; i++) {
            double t = i / 32.0, u = 1 - t;
            points.add(new Point(a.x() * u * u * u + 3 * (a.x() + reach) * u * u * t
                    + 3 * (b.x() - reach) * u * t * t + b.x() * t * t * t,
                    a.y() * (u * u * u + 3 * u * u * t) + b.y() * (3 * u * t * t + t * t * t)));
        }
        return points;
    }

    public static List<Point> roundedPath(List<Point> knots, double radius) {
        return List.copyOf(roundTurns(knots, radius, 1));
    }

    private static List<Point> wrap(Point a, Point b, double y, double scale) {
        double bend = 24 * scale;
        return roundTurns(List.of(a, new Point(a.x() + bend, a.y()), new Point(a.x() + bend, y),
                new Point(b.x() - bend, y), new Point(b.x() - bend, b.y()), b), 10 * scale, scale);
    }

    public static Point pointAt(List<Point> path, double progress) {
        double remaining = length(path) * progress;
        for (int i = 1; i < path.size(); i++) {
            var a = path.get(i - 1);
            var b = path.get(i);
            double length = distance(a, b);
            if (length > 0 && remaining <= length) return between(a, b, remaining / length);
            remaining -= length;
        }
        return path.getLast();
    }

    private static double length(List<Point> path) {
        double length = 0;
        for (int i = 1; i < path.size(); i++) length += distance(path.get(i - 1), path.get(i));
        return length;
    }

    private static double distance(Point a, Point b) {
        return Math.hypot(b.x() - a.x(), b.y() - a.y());
    }

    private static List<Point> roundTurns(List<Point> knots, double radius, double scale) {
        var points = new ArrayList<Point>();
        points.add(knots.getFirst());
        for (int i = 1; i < knots.size() - 1; i++) {
            var corner = knots.get(i);
            var before = toward(corner, knots.get(i - 1), radius);
            var after = toward(corner, knots.get(i + 1), radius);
            subdivide(points, before, scale);
            for (int j = 1; j <= 5; j++) {
                double t = j / 5.0, u = 1 - t;
                points.add(new Point(u * u * before.x() + 2 * t * u * corner.x() + t * t * after.x(),
                        u * u * before.y() + 2 * t * u * corner.y() + t * t * after.y()));
            }
        }
        subdivide(points, knots.getLast(), scale);
        return points;
    }

    private static Point toward(Point a, Point b, double distance) {
        double length = distance(a, b);
        return between(a, b, length == 0 ? 0 : Math.min(.49, distance / length));
    }

    private static Point between(Point a, Point b, double t) {
        return new Point(a.x() + (b.x() - a.x()) * t, a.y() + (b.y() - a.y()) * t);
    }

    private static void subdivide(List<Point> points, Point end, double scale) {
        var start = points.getLast();
        int count = Math.clamp((int) Math.ceil(distance(start, end) / (4 * scale)), 1, 64);
        for (int i = 1; i <= count; i++) points.add(between(start, end, (double) i / count));
    }
}
