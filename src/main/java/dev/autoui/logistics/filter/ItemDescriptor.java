package dev.autoui.logistics.filter;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Pure-Java item metadata snapshot decoupled from Minecraft registries for deterministic
 * filter evaluation and unit testing.
 */
public record ItemDescriptor(String itemId, String namespace, Set<String> tags) {
    public ItemDescriptor {
        Objects.requireNonNull(itemId, "itemId");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(tags, "tags");
        var normalized = new LinkedHashSet<String>(tags.size());
        for (var tag : tags) {
            if (tag != null && !tag.isBlank()) {
                var trimmed = tag.trim();
                normalized.add(trimmed.startsWith("#") ? trimmed.substring(1) : trimmed);
            }
        }
        tags = Set.copyOf(normalized);
    }

    /**
     * Builds a descriptor from a canonical {@code namespace:path} item ID and optional tag IDs
     * (with or without leading {@code #}).
     */
    public static ItemDescriptor of(String itemId, String... tags) {
        return of(itemId, tags == null ? Set.of() : java.util.List.of(tags));
    }

    /**
     * Builds a descriptor from a canonical {@code namespace:path} item ID and tag collection.
     */
    public static ItemDescriptor of(String itemId, Collection<String> tags) {
        Objects.requireNonNull(itemId, "itemId");
        int colon = itemId.indexOf(':');
        if (colon <= 0 || colon == itemId.length() - 1) {
            throw new IllegalArgumentException("Invalid itemId (expected namespace:path): " + itemId);
        }
        String namespace = itemId.substring(0, colon);
        return new ItemDescriptor(itemId, namespace, tags == null ? Set.of() : Set.copyOf(tags));
    }

    /**
     * Extracts a descriptor from a live {@link ItemStack}. Returns {@code null} if the stack is
     * {@code null} or empty.
     */
    public static ItemDescriptor fromStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        var tags = stack.getTags()
                .map(tag -> tag.location().toString())
                .collect(Collectors.toUnmodifiableSet());
        return new ItemDescriptor(key.toString(), key.getNamespace(), tags);
    }
}
