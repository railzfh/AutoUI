package dev.autoui.logistics;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Fixed graph keys; a loss replaces one binding without copying other nodes or changing older views. */
final class BindingSnapshot<V> extends AbstractMap<Integer, V> {
    private final Map<Integer, V> base;
    private final Object[] changes;

    BindingSnapshot(Map<Integer, V> initial) { this(Map.copyOf(initial), null); }
    private BindingSnapshot(Map<Integer, V> base, Object[] changes) { this.base = base; this.changes = changes; }

    BindingSnapshot<V> with(int id, V value) {
        if (!base.containsKey(id)) throw new IllegalArgumentException("Missing binding " + id);
        return new BindingSnapshot<>(base, set(changes, id, 28, Objects.requireNonNull(value)));
    }

    // Eight nibbles cover every int key. Each update copies only this path; there is no delta chain.
    private static Object[] set(Object[] previous, int id, int shift, Object value) {
        var result = previous == null ? new Object[16] : previous.clone();
        int branch = id >>> shift & 15;
        result[branch] = shift == 0 ? value : set((Object[])result[branch], id, shift - 4, value);
        return result;
    }

    @Override @SuppressWarnings("unchecked")
    public V get(Object key) {
        if (changes == null || !(key instanceof Integer id)) return base.get(key);
        var branch = changes;
        for (int shift = 28; shift > 0; shift -= 4) {
            branch = (Object[])branch[id >>> shift & 15];
            if (branch == null) return base.get(id);
        }
        var value = branch[id & 15];
        return value == null ? base.get(id) : (V)value;
    }

    @Override public int size() { return base.size(); }
    @Override public boolean containsKey(Object key) { return base.containsKey(key); }
    @Override public Set<Integer> keySet() { return base.keySet(); }
    @Override public Set<Entry<Integer, V>> entrySet() {
        if (changes == null) return base.entrySet();
        return new AbstractSet<>() {
            @Override public int size() { return base.size(); }
            @Override public Iterator<Entry<Integer, V>> iterator() {
                var keys = base.keySet().iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return keys.hasNext(); }
                    @Override public Entry<Integer, V> next() {
                        var key = keys.next();
                        return Map.entry(key, get(key));
                    }
                };
            }
        };
    }
}
