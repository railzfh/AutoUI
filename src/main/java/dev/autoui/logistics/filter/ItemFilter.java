package dev.autoui.logistics.filter;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable item filter supporting whitelist and blacklist modes with up to {@value #MAX_RULES} rules.
 * <ul>
 *     <li>{@link Mode#WHITELIST}: matches an item iff at least one rule matches (empty matches nothing).</li>
 *     <li>{@link Mode#BLACKLIST}: matches an item iff no rule matches (empty matches all items).</li>
 * </ul>
 */
public record ItemFilter(Mode mode, List<FilterRule> rules) {
    public static final int MAX_RULES = 32;

    /** Permissive default filter that allows every non-empty item. */
    public static final ItemFilter ALLOW_ALL = new ItemFilter(Mode.BLACKLIST, List.of());

    /** Restrictive empty whitelist that rejects every item. */
    public static final ItemFilter DENY_ALL = new ItemFilter(Mode.WHITELIST, List.of());

    public enum Mode {
        WHITELIST,
        BLACKLIST
    }

    /**
     * Lazy holder for the NeoForge/Minecraft {@link StreamCodec} so {@link ItemFilter} remains
     * loadable in pure-Java unit test environments without Minecraft on the runtime classpath.
     */
    public static final class NetworkCodec {
        public static final StreamCodec<RegistryFriendlyByteBuf, ItemFilter> STREAM_CODEC = StreamCodec.of(
                (buf, filter) -> {
                    buf.writeEnum(filter.mode());
                    buf.writeVarInt(filter.rules().size());
                    for (var rule : filter.rules()) {
                        buf.writeUtf(rule.format(), FilterRule.MAX_LENGTH);
                    }
                },
                buf -> {
                    var mode = buf.readEnum(Mode.class);
                    int count = buf.readVarInt();
                    if (count < 0 || count > MAX_RULES) {
                        throw new IllegalArgumentException("Invalid filter rule count: " + count);
                    }
                    var rawRules = new ArrayList<String>(count);
                    for (int i = 0; i < count; i++) {
                        rawRules.add(buf.readUtf(FilterRule.MAX_LENGTH));
                    }
                    return fromStrictSerialized(mode, rawRules);
                }
        );

        private NetworkCodec() {}
    }

    public static StreamCodec<RegistryFriendlyByteBuf, ItemFilter> streamCodec() {
        return NetworkCodec.STREAM_CODEC;
    }

    public ItemFilter {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(rules, "rules");
        var deduped = new LinkedHashSet<FilterRule>(rules.size());
        for (var rule : rules) {
            if (rule == null) {
                throw new IllegalArgumentException("Filter rules must not contain null");
            }
            deduped.add(rule);
            if (deduped.size() > MAX_RULES) {
                throw new IllegalArgumentException("Filter rule count exceeds maximum " + MAX_RULES);
            }
        }
        rules = List.copyOf(deduped);
    }

    public static ItemFilter whitelist(FilterRule... rules) {
        return new ItemFilter(Mode.WHITELIST, rules == null ? List.of() : List.of(rules));
    }

    public static ItemFilter blacklist(FilterRule... rules) {
        return new ItemFilter(Mode.BLACKLIST, rules == null ? List.of() : List.of(rules));
    }

    public static ItemFilter of(Mode mode, Collection<FilterRule> rules) {
        return new ItemFilter(mode, rules == null ? List.of() : List.copyOf(rules));
    }

    /**
     * Parses a comma- or newline-separated rule list. Returns {@link Optional#empty()} if any
     * non-blank token is invalid or the deduplicated rule count exceeds {@value #MAX_RULES}.
     */
    public static Optional<ItemFilter> parse(Mode mode, String rawRules) {
        if (mode == null) return Optional.empty();
        if (rawRules == null || rawRules.isBlank()) {
            return Optional.of(new ItemFilter(mode, List.of()));
        }
        var parsed = new LinkedHashSet<FilterRule>();
        for (String token : rawRules.split("[,\\r\\n]+")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) continue;
            var rule = FilterRule.parse(trimmed);
            if (rule.isEmpty()) return Optional.empty();
            parsed.add(rule.get());
            if (parsed.size() > MAX_RULES) return Optional.empty();
        }
        return Optional.of(new ItemFilter(mode, List.copyOf(parsed)));
    }

    public boolean isAllowAll() {
        return mode == Mode.BLACKLIST && rules.isEmpty();
    }

    public ItemFilter withMode(Mode newMode) {
        return new ItemFilter(newMode, rules);
    }

    public Optional<ItemFilter> withAddedRule(FilterRule rule) {
        if (rule == null) return Optional.empty();
        if (rules.contains(rule)) return Optional.of(this);
        if (rules.size() >= MAX_RULES) return Optional.empty();
        var next = new ArrayList<FilterRule>(rules.size() + 1);
        next.addAll(rules);
        next.add(rule);
        return Optional.of(new ItemFilter(mode, next));
    }

    public ItemFilter withoutRule(FilterRule rule) {
        if (rule == null || !rules.contains(rule)) return this;
        var next = new ArrayList<FilterRule>(rules.size() - 1);
        for (var existing : rules) {
            if (!existing.equals(rule)) next.add(existing);
        }
        return new ItemFilter(mode, next);
    }

    public List<String> toRuleStrings() {
        var formatted = new ArrayList<String>(rules.size());
        for (var rule : rules) {
            formatted.add(rule.format());
        }
        return List.copyOf(formatted);
    }

    public String formatRules() {
        return String.join(",", toRuleStrings());
    }

    /**
     * Evaluates this filter against a pure-Java {@link ItemDescriptor}.
     */
    public boolean matches(ItemDescriptor descriptor) {
        return matchesDescriptor(descriptor);
    }

    /**
     * Evaluates this filter against a pure-Java {@link ItemDescriptor}.
     */
    public boolean matchesDescriptor(ItemDescriptor descriptor) {
        if (descriptor == null) return false;
        if (isAllowAll()) return true;
        boolean matchedAny = false;
        for (var rule : rules) {
            if (rule.matchesDescriptor(descriptor)) {
                matchedAny = true;
                break;
            }
        }
        return mode == Mode.WHITELIST ? matchedAny : !matchedAny;
    }

    /**
     * Evaluates this filter against a live Minecraft {@link ItemStack}.
     * Null or empty stacks always return {@code false}.
     */
    public boolean matches(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (isAllowAll()) return true;
        boolean matchedAny = false;
        for (var rule : rules) {
            if (rule.matches(stack)) {
                matchedAny = true;
                break;
            }
        }
        return mode == Mode.WHITELIST ? matchedAny : !matchedAny;
    }

    /**
     * Pure-Java lenient deserializer used by {@link #fromTag(CompoundTag)}.
     * Unknown modes default to {@link Mode#BLACKLIST}; malformed rules are skipped and rule count
     * is capped at {@value #MAX_RULES}.
     */
    public static ItemFilter fromSerialized(String modeName, Collection<String> rawRules) {
        Mode mode = "WHITELIST".equals(modeName) ? Mode.WHITELIST : Mode.BLACKLIST;
        if (rawRules == null || rawRules.isEmpty()) {
            return new ItemFilter(mode, List.of());
        }
        var parsed = new LinkedHashSet<FilterRule>();
        for (String raw : rawRules) {
            if (parsed.size() >= MAX_RULES) break;
            FilterRule.parse(raw).ifPresent(parsed::add);
        }
        return new ItemFilter(mode, List.copyOf(parsed));
    }

    /**
     * Pure-Java strict deserializer used by {@link NetworkCodec#STREAM_CODEC}.
     * Rejects malformed rules or counts exceeding {@value #MAX_RULES} with {@link IllegalArgumentException}.
     */
    public static ItemFilter fromStrictSerialized(Mode mode, Collection<String> rawRules) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(rawRules, "rawRules");
        if (rawRules.size() > MAX_RULES) {
            throw new IllegalArgumentException("Filter rule count exceeds maximum " + MAX_RULES);
        }
        var parsed = new ArrayList<FilterRule>(rawRules.size());
        for (String raw : rawRules) {
            var rule = FilterRule.parse(raw).orElseThrow(
                    () -> new IllegalArgumentException("Malformed filter rule: " + raw));
            parsed.add(rule);
        }
        return new ItemFilter(mode, parsed);
    }

    /**
     * Lazy Minecraft NBT bridge so {@link ItemFilter} verifies and loads cleanly in pure-Java
     * unit test runtimes without Minecraft classes on the classpath.
     */
    private static final class NbtBridge {
        static CompoundTag toTag(ItemFilter filter) {
            var tag = new CompoundTag();
            tag.putString("mode", filter.mode().name());
            var list = new ListTag();
            for (var rule : filter.rules()) {
                list.add(StringTag.valueOf(rule.format()));
            }
            tag.put("rules", list);
            return tag;
        }

        static ItemFilter fromTag(CompoundTag tag) {
            if (tag == null || tag.isEmpty()) return ALLOW_ALL;
            var list = tag.getList("rules", Tag.TAG_STRING);
            var rawRules = new ArrayList<String>(list.size());
            for (int i = 0; i < list.size(); i++) {
                rawRules.add(list.getString(i));
            }
            return fromSerialized(tag.getString("mode"), rawRules);
        }
    }

    /**
     * Serializes this filter to NBT.
     */
    public CompoundTag toTag() {
        return NbtBridge.toTag(this);
    }

    /**
     * Deserializes a filter from NBT. Unknown modes default to {@link Mode#BLACKLIST};
     * malformed rules are safely skipped and rule count is bounded by {@value #MAX_RULES}.
     */
    public static ItemFilter fromTag(CompoundTag tag) {
        return NbtBridge.fromTag(tag);
    }
}
