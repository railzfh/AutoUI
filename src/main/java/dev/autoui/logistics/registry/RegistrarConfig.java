package dev.autoui.logistics.registry;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class RegistrarConfig {
    public enum Filter { ALL, CANVAS, GLOBAL, ARRAY, TAG }

    public record State(String scope, List<String> tags, int array, UUID rebind, boolean highlight,
                        Filter filter, String filterValue) {}

    private String scope = "", filterValue = "";
    private final Set<String> tags = new LinkedHashSet<>();
    private int array = -1;
    private UUID rebind;
    private boolean highlight;
    private Filter filter = Filter.ALL;
    private State beforeDelete;

    public State state() { return new State(scope, List.copyOf(tags), array, rebind, highlight, filter, filterValue); }
    public boolean deleting() { return beforeDelete != null; }

    public String scope(String currentLine) { return scope.isEmpty() ? currentLine : scope; }

    public void select(String target) {
        if (scope.equals(target)) return;
        scope = target;
        tags.clear();
        array = -1;
        rebind = null;
        if (filter == Filter.ARRAY || filter == Filter.TAG) filter(Filter.ALL, "");
    }

    public void toggleTag(String tag) {
        if (!tags.remove(tag)) tags.add(tag);
    }

    public void array(int id) { array = id; }
    public void rebind(UUID id) { rebind = id; }
    public void highlight(boolean enabled) { highlight = enabled; }

    public void filter(Filter mode, String value) {
        filter = mode;
        filterValue = value;
    }

    public void clear() {
        highlight(false);
        filter(Filter.ALL, "");
    }

    public void deleting(boolean enabled) {
        if (enabled && beforeDelete == null) beforeDelete = state();
        if (!enabled) opened();
    }

    public void opened() {
        if (beforeDelete == null) return;
        restore(beforeDelete);
        beforeDelete = null;
    }

    void forgetLine(String line) {
        if (scope.equals(line)) select("");
        if (beforeDelete != null && beforeDelete.scope().equals(line)) {
            var old = beforeDelete;
            var keep = old.filter() != Filter.ARRAY && old.filter() != Filter.TAG;
            beforeDelete = new State("", List.of(), -1, null, old.highlight(),
                    keep ? old.filter() : Filter.ALL, "");
        }
    }

    void forgetTag(String target, String tag) {
        if (target.equals(scope)) {
            tags.remove(tag);
            if (filter == Filter.TAG && filterValue.equals(tag)) filter(Filter.ALL, "");
        }
        if (beforeDelete != null && target.equals(beforeDelete.scope())) {
            var old = beforeDelete;
            var clearFilter = old.filter() == Filter.TAG && old.filterValue().equals(tag);
            beforeDelete = new State(old.scope(), old.tags().stream().filter(value -> !tag.equals(value)).toList(),
                    old.array(), old.rebind(), old.highlight(), clearFilter ? Filter.ALL : old.filter(),
                    clearFilter ? "" : old.filterValue());
        }
    }

    void forgetDevice(UUID id) {
        if (id.equals(rebind)) rebind = null;
        if (beforeDelete != null && id.equals(beforeDelete.rebind())) {
            var old = beforeDelete;
            beforeDelete = new State(old.scope(), old.tags(), old.array(), null, old.highlight(),
                    old.filter(), old.filterValue());
        }
    }

    CompoundTag save() {
        var tag = write(state());
        if (beforeDelete != null) tag.put("beforeDelete", write(beforeDelete));
        return tag;
    }

    void load(CompoundTag tag, Set<String> scopes) {
        restore(read(tag, scopes));
        beforeDelete = tag.contains("beforeDelete", Tag.TAG_COMPOUND) ? read(tag.getCompound("beforeDelete"), scopes) : null;
    }

    private void restore(State state) {
        scope = state.scope();
        tags.clear();
        tags.addAll(state.tags());
        array = state.array();
        rebind = state.rebind();
        highlight = state.highlight();
        filter = state.filter();
        filterValue = state.filterValue();
    }

    private static CompoundTag write(State state) {
        var tag = new CompoundTag();
        tag.putString("scope", state.scope());
        tag.put("selectedTags", RegistrarRegistry.writeNames(state.tags()));
        tag.putInt("array", state.array());
        if (state.rebind() != null) tag.putUUID("rebind", state.rebind());
        tag.putBoolean("highlight", state.highlight());
        tag.putString("filter", state.filter().name());
        tag.putString("filterValue", state.filterValue());
        return tag;
    }

    private static State read(CompoundTag tag, Set<String> scopes) {
        var scope = tag.getString("scope");
        if (!scopes.contains(scope)) scope = "";
        var value = tag.getString("filterValue");
        Filter filter;
        try {
            filter = Filter.valueOf(tag.getString("filter"));
        } catch (IllegalArgumentException invalid) {
            filter = Filter.ALL;
        }
        if ((filter == Filter.TAG || filter == Filter.ARRAY) && !RegistrarRegistry.validName(value)) filter = Filter.ALL;
        if (filter != Filter.TAG && filter != Filter.ARRAY) value = "";
        return new State(scope, RegistrarRegistry.readNames(tag, "selectedTags"),
                tag.contains("array", Tag.TAG_INT) ? Math.max(-1, tag.getInt("array")) : -1,
                tag.hasUUID("rebind") ? tag.getUUID("rebind") : null, tag.getBoolean("highlight"), filter, value);
    }
}
