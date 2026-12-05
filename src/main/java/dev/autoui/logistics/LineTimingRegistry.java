package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.profiling.LineProfiler;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.IdentityHashMap;
import java.util.Map;

/** A bounded server-local registry; line instances already belong to exactly one controller and dimension. */
final class LineTimingRegistry {
    record Binding(LineTimingRegistry registry, LineProfiler profiler) {}

    private final Map<Line, ResourceKey<Level>> admitted = new IdentityHashMap<>();

    boolean full() { return admitted.size() >= LineProfiler.Registry.DEFAULT_MAX_LINES; }

    void bind(Line line, ResourceKey<Level> dimension) {
        if (line.timing != null || full()) return;
        line.timing = new Binding(this, new LineProfiler());
        admitted.put(line, dimension);
    }

    void release(Line line) {
        admitted.remove(line);
        line.timing = null;
    }

    int reset() {
        admitted.keySet().forEach(line -> line.timing.profiler().clear());
        return admitted.size();
    }

    void clear(ResourceKey<Level> dimension) {
        admitted.entrySet().removeIf(entry -> {
            if (dimension != null && !dimension.equals(entry.getValue())) return false;
            entry.getKey().timing = null;
            return true;
        });
    }
}
