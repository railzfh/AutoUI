package dev.autoui.logistics.filter;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;
import java.util.Optional;

/**
 * Single immutable logistics filter rule supporting exact item IDs, item tags, and mod namespaces.
 * <ul>
 *     <li>Exact item ID: {@code minecraft:iron_ore}, {@code mekanism:enriched_iron}</li>
 *     <li>Item tag: {@code #c:ores}, {@code #minecraft:planks}</li>
 *     <li>Mod namespace: {@code @mekanism}, {@code @create}</li>
 * </ul>
 */
public record FilterRule(Kind kind, String namespace, String path) {
    public static final int MAX_LENGTH = 256;

    public enum Kind {
        ITEM,
        TAG,
        MOD
    }

    public enum ParseError {
        EMPTY_INPUT,
        TOO_LONG,
        MISSING_COLON,
        INVALID_NAMESPACE,
        INVALID_PATH,
        UNEXPECTED_COLON
    }

    public record ParseResult(FilterRule rule, ParseError error, String detail) {
        public boolean isSuccess() { return rule != null && error == null; }
        public Optional<FilterRule> ruleOptional() { return Optional.ofNullable(rule); }

        static ParseResult ok(FilterRule rule) {
            return new ParseResult(Objects.requireNonNull(rule), null, null);
        }

        static ParseResult fail(ParseError error, String detail) {
            return new ParseResult(null, Objects.requireNonNull(error), detail);
        }
    }

    public FilterRule {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(path, "path");
        if (!isValidNamespace(namespace)) {
            throw new IllegalArgumentException("Invalid namespace: " + namespace);
        }
        if (kind == Kind.MOD) {
            if (!path.isEmpty()) {
                throw new IllegalArgumentException("MOD rule must have empty path: " + path);
            }
        } else if (!isValidPath(path)) {
            throw new IllegalArgumentException("Invalid path: " + path);
        }
        if (format(kind, namespace, path).length() > MAX_LENGTH) {
            throw new IllegalArgumentException("FilterRule exceeds max length " + MAX_LENGTH);
        }
    }

    public static FilterRule item(String namespace, String path) {
        return new FilterRule(Kind.ITEM, namespace, path);
    }

    public static FilterRule tag(String namespace, String path) {
        return new FilterRule(Kind.TAG, namespace, path);
    }

    public static FilterRule mod(String namespace) {
        return new FilterRule(Kind.MOD, namespace, "");
    }

    /**
     * Parses a rule string without throwing. Returns {@link Optional#empty()} on invalid syntax.
     */
    public static Optional<FilterRule> parse(String input) {
        return parseDetailed(input).ruleOptional();
    }

    /**
     * Parses a rule string and returns a structured error when invalid, without throwing.
     */
    public static ParseResult parseDetailed(String input) {
        if (input == null) {
            return ParseResult.fail(ParseError.EMPTY_INPUT, "Filter rule must not be null");
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return ParseResult.fail(ParseError.EMPTY_INPUT, "Filter rule must not be blank");
        }
        if (trimmed.length() > MAX_LENGTH) {
            return ParseResult.fail(ParseError.TOO_LONG, "Filter rule exceeds " + MAX_LENGTH + " characters");
        }
        if (trimmed.startsWith("@")) {
            String namespace = trimmed.substring(1);
            if (namespace.indexOf(':') >= 0) {
                return ParseResult.fail(ParseError.UNEXPECTED_COLON, "Mod rule must not contain ':'");
            }
            if (!isValidNamespace(namespace)) {
                return ParseResult.fail(ParseError.INVALID_NAMESPACE, "Invalid mod namespace: " + namespace);
            }
            return ParseResult.ok(new FilterRule(Kind.MOD, namespace, ""));
        }
        boolean isTag = trimmed.startsWith("#");
        String body = isTag ? trimmed.substring(1) : trimmed;
        int colon = body.indexOf(':');
        if (colon < 0) {
            return ParseResult.fail(ParseError.MISSING_COLON, "Expected namespace:path in '" + trimmed + "'");
        }
        if (body.indexOf(':', colon + 1) >= 0) {
            return ParseResult.fail(ParseError.INVALID_PATH, "Multiple ':' characters in '" + trimmed + "'");
        }
        String namespace = body.substring(0, colon);
        String path = body.substring(colon + 1);
        if (!isValidNamespace(namespace)) {
            return ParseResult.fail(ParseError.INVALID_NAMESPACE, "Invalid namespace: " + namespace);
        }
        if (!isValidPath(path)) {
            return ParseResult.fail(ParseError.INVALID_PATH, "Invalid path: " + path);
        }
        return ParseResult.ok(new FilterRule(isTag ? Kind.TAG : Kind.ITEM, namespace, path));
    }

    /**
     * Returns the canonical identifier without prefix (e.g. {@code minecraft:iron_ore},
     * {@code c:ores}, or {@code mekanism}).
     */
    public String target() {
        return kind == Kind.MOD ? namespace : namespace + ":" + path;
    }

    /**
     * Formats this rule into its canonical text syntax ({@code namespace:path},
     * {@code #namespace:path}, or {@code @namespace}).
     */
    public String format() {
        return format(kind, namespace, path);
    }

    private static String format(Kind kind, String namespace, String path) {
        return switch (kind) {
            case ITEM -> namespace + ":" + path;
            case TAG -> "#" + namespace + ":" + path;
            case MOD -> "@" + namespace;
        };
    }

    /**
     * Pure-Java match against a registry-free {@link ItemDescriptor}.
     */
    public boolean matches(ItemDescriptor descriptor) {
        return matchesDescriptor(descriptor);
    }

    /**
     * Pure-Java match against a registry-free {@link ItemDescriptor}.
     */
    public boolean matchesDescriptor(ItemDescriptor descriptor) {
        if (descriptor == null) return false;
        return switch (kind) {
            case ITEM -> descriptor.itemId().equals(target());
            case TAG -> descriptor.tags().contains(target());
            case MOD -> descriptor.namespace().equals(namespace);
        };
    }

    /**
     * Live match against a Minecraft {@link ItemStack}. Empty or null stacks never match.
     */
    public boolean matches(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return switch (kind) {
            case ITEM -> {
                var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
                yield key.getNamespace().equals(namespace) && key.getPath().equals(path);
            }
            case MOD -> BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals(namespace);
            case TAG -> {
                TagKey<Item> tagKey = TagKey.create(Registries.ITEM,
                        ResourceLocation.fromNamespaceAndPath(namespace, path));
                yield stack.is(tagKey);
            }
        };
    }

    public static boolean isValidNamespace(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    public static boolean isValidPath(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-' || c == '/')) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return format();
    }
}
