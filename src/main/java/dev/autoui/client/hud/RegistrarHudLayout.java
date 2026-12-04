package dev.autoui.client.hud;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

final class RegistrarHudLayout {
    private static final int MARGIN = 4, RIGHT_OF_CROSSHAIR = 14, JADE_OFFSET = 18;
    private static final int MAX_WIDTH = 188, MAX_TAG_LINES = 2;

    record Box(int x, int y, int width, int height) {}
    record Tags(List<String> lines, int hidden) {}

    private RegistrarHudLayout() {}

    static int widthLimit(int screenWidth) {
        return Math.clamp(screenWidth - screenWidth / 2 - RIGHT_OF_CROSSHAIR - MARGIN, 0, MAX_WIDTH);
    }

    static Box place(int screenWidth, int screenHeight, int desiredWidth, int desiredHeight, boolean jade) {
        int width = Math.min(desiredWidth, widthLimit(screenWidth));
        int height = Math.min(desiredHeight, Math.max(0, screenHeight - 2 * MARGIN));
        int preferredY = screenHeight / 2 + (jade ? JADE_OFFSET : -JADE_OFFSET);
        int y = Math.clamp(preferredY, MARGIN, Math.max(MARGIN, screenHeight - height - MARGIN));
        return new Box(screenWidth / 2 + RIGHT_OF_CROSSHAIR, y, width, height);
    }

    static Tags tags(List<String> tags, int maxWidth, ToIntFunction<String> measure) {
        if (tags.isEmpty()) return new Tags(List.of(), 0);
        var lines = new ArrayList<String>(MAX_TAG_LINES);
        var line = tags.getFirst();
        for (int i = 1; i < tags.size(); i++) {
            var joined = line + ", " + tags.get(i);
            if (measure.applyAsInt(joined) <= maxWidth) {
                line = joined;
            } else {
                lines.add(line);
                if (lines.size() == MAX_TAG_LINES) return new Tags(List.copyOf(lines), tags.size() - i);
                line = tags.get(i);
            }
        }
        lines.add(line);
        return new Tags(List.copyOf(lines), 0);
    }
}
