package dev.autoui.logistics.dag;

import dev.autoui.logistics.dag.DagRouting.Rule;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Per-output postings proportional to declared selectors, independent of registry size.
 * Denylists and opaque tag alternatives cannot be ruled out by a missing key. They and
 * overlapping postings (e.g. the same ID with different exact patches or vetoes) may
 * still require linearly many full matches before ownership is decided.
 */
final class DagRoutingIndex {
    private static final int END = Integer.MAX_VALUE;
    private static final Comparator<Posting> BY_ORDER = Comparator.comparingInt(Posting::index);
    static final DagRoutingIndex EMPTY = new DagRoutingIndex(Map.of(), Map.of(), Map.of(), null, END, END);

    private final Map<ResourceLocation, Posting> ids;
    private final Map<String, Posting> namespaces;
    private final Map<ResourceLocation, Posting> tags;
    private final Posting unpruned;
    private final int first;
    private final int firstTag;

    private DagRoutingIndex(Map<ResourceLocation, Posting> ids, Map<String, Posting> namespaces,
                            Map<ResourceLocation, Posting> tags, Posting unpruned, int first, int firstTag) {
        this.ids = ids;
        this.namespaces = namespaces;
        this.tags = tags;
        this.unpruned = unpruned;
        this.first = first;
        this.firstTag = firstTag;
    }

    static DagRoutingIndex compile(MediaType media, List<Rule> ordered, CompileBudget budget) {
        if (ordered.isEmpty()) return EMPTY;
        Registry<?> registry = switch (media) {
            case ITEM -> BuiltInRegistries.ITEM;
            case FLUID -> BuiltInRegistries.FLUID;
            case CHEMICAL -> null;
            case ENERGY -> throw new IllegalArgumentException("FE cannot filter material");
        };
        var ids = new HashMap<ResourceLocation, Posting>();
        var namespaces = new HashMap<String, Posting>();
        var tags = new HashMap<ResourceLocation, Posting>();
        Posting unpruned = null;
        int firstTag = END;
        for (int i = ordered.size() - 1; i >= 0; i--) {
            var rule = ordered.get(i);
            var selection = rule.filter().selection();
            var selectors = selection.selectors();
            budget.work(1L + selectors.size());
            if (selection.mode() == EdgeFilter.Mode.DENYLIST || registry == null && hasTag(selectors)) {
                unpruned = new Posting(rule, unpruned);
                continue;
            }

            boolean unresolvedId = false;
            for (var selector : selectors) {
                budget.work(selector.length());
                switch (selector.charAt(0)) {
                    case '!' -> { /* Vetoes only restrict matches; they never supply a positive key. */ }
                    case '@' -> prepend(namespaces, selector.substring(1), rule);
                    case '#' -> {
                        prepend(tags, ResourceLocation.parse(selector.substring(1)), rule);
                        firstTag = rule.index();
                    }
                    default -> {
                        var id = ResourceLocation.parse(selector);
                        if (registry != null) id = canonicalId(registry, id);
                        if (id == null) unresolvedId = true;
                        else prepend(ids, id, rule);
                    }
                }
            }
            if (unresolvedId) unpruned = new Posting(rule, unpruned);
        }
        return new DagRoutingIndex(seal(ids), seal(namespaces), seal(tags), unpruned, ordered.getFirst().index(), firstTag);
    }

    private static boolean hasTag(List<String> selectors) {
        for (var selector : selectors) if (selector.charAt(0) == '#') return true;
        return false;
    }

    private static <T> ResourceLocation canonicalId(Registry<T> registry, ResourceLocation id) {
        // EdgeFilter stores the resolved registry value, which can have a different key from an alias.
        return registry.getOptional(id).map(registry::getKeyOrNull).orElse(null);
    }

    private static <K> void prepend(Map<K, Posting> map, K key, Rule rule) {
        var previous = map.get(key);
        if (previous == null || previous.rule() != rule) map.put(key, new Posting(rule, previous));
    }

    private static <K> Map<K, Posting> seal(Map<K, Posting> map) {
        return map.isEmpty() ? Map.of() : Collections.unmodifiableMap(map);
    }

    Cursor candidates(ResourceLocation id, Holder.Reference<?> holder, Rule explicit) {
        int before = explicit == null ? END : explicit.index();
        if (first >= before) return Cursor.EMPTY;
        var byId = ids.get(id);
        Posting byNamespace = null;
        if (!namespaces.isEmpty()) {
            if (holder == null) byNamespace = namespaces.get(id.getNamespace());
            else if (holder.isBound()) byNamespace = namespaces.get(holder.key().location().getNamespace());
        }
        PriorityQueue<Posting> byTag = null;
        if (holder != null && firstTag < before) {
            // One output has one medium. Its holder supplies live tag IDs without caching members at compile time.
            var liveTags = holder.tags().iterator();
            while (liveTags.hasNext()) {
                var head = tags.get(liveTags.next().location());
                if (rank(head) >= before) continue;
                if (byTag == null) byTag = new PriorityQueue<>(BY_ORDER);
                byTag.add(head);
            }
        }
        if (byTag == null && Math.min(rank(byId), Math.min(rank(byNamespace), rank(unpruned))) >= before) {
            return Cursor.EMPTY;
        }
        return new Cursor(byId, byNamespace, unpruned, byTag, before);
    }

    private record Posting(Rule rule, Posting tail) {
        int index() { return rule.index(); }
    }

    private static int rank(Posting posting) { return posting == null ? END : posting.index(); }

    static final class Cursor {
        private static final Cursor EMPTY = new Cursor(null, null, null, null, END);

        private Posting byId;
        private Posting byNamespace;
        private Posting unpruned;
        private final PriorityQueue<Posting> tags;
        private final int before;

        private Cursor(Posting byId, Posting byNamespace, Posting unpruned, PriorityQueue<Posting> tags, int before) {
            this.byId = byId;
            this.byNamespace = byNamespace;
            this.unpruned = unpruned;
            this.tags = tags;
            this.before = before;
        }

        Rule next() {
            var tag = tags == null ? null : tags.peek();
            int next = Math.min(Math.min(rank(byId), rank(byNamespace)), Math.min(rank(unpruned), rank(tag)));
            if (next >= before) return null;
            // Consume every posting for the same rule, but let the caller test it only once.
            Rule rule = null;
            if (rank(byId) == next) {
                rule = byId.rule();
                byId = byId.tail();
            }
            if (rank(byNamespace) == next) {
                rule = byNamespace.rule();
                byNamespace = byNamespace.tail();
            }
            if (rank(unpruned) == next) {
                rule = unpruned.rule();
                unpruned = unpruned.tail();
            }
            while (rank(tag) == next) {
                rule = tags.remove().rule();
                if (rank(tag.tail()) < before) tags.add(tag.tail());
                tag = tags.peek();
            }
            return rule;
        }
    }
}
