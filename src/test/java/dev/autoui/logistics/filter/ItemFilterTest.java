package dev.autoui.logistics.filter;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ItemFilterTest {

    @Test
    void parsesAndFormatsAllThreeRuleKinds() {
        var item = FilterRule.parse("minecraft:iron_ore").orElseThrow();
        assertEquals(FilterRule.Kind.ITEM, item.kind());
        assertEquals("minecraft", item.namespace());
        assertEquals("iron_ore", item.path());
        assertEquals("minecraft:iron_ore", item.format());

        var nestedItem = FilterRule.parse("  mekanism:enriched/iron_dust  ").orElseThrow();
        assertEquals(FilterRule.Kind.ITEM, nestedItem.kind());
        assertEquals("mekanism:enriched/iron_dust", nestedItem.format());

        var tag = FilterRule.parse("#c:ores/iron").orElseThrow();
        assertEquals(FilterRule.Kind.TAG, tag.kind());
        assertEquals("c", tag.namespace());
        assertEquals("ores/iron", tag.path());
        assertEquals("#c:ores/iron", tag.format());

        var mod = FilterRule.parse("@create").orElseThrow();
        assertEquals(FilterRule.Kind.MOD, mod.kind());
        assertEquals("create", mod.namespace());
        assertEquals("", mod.path());
        assertEquals("@create", mod.format());
    }

    @Test
    void rejectsInvalidRuleFormatsWithoutThrowing() {
        assertEquals(Optional.empty(), FilterRule.parse(null));
        assertEquals(Optional.empty(), FilterRule.parse(""));
        assertEquals(Optional.empty(), FilterRule.parse("   "));
        assertEquals(Optional.empty(), FilterRule.parse("iron_ore"));
        assertEquals(Optional.empty(), FilterRule.parse(":iron_ore"));
        assertEquals(Optional.empty(), FilterRule.parse("minecraft:"));
        assertEquals(Optional.empty(), FilterRule.parse("Minecraft:iron_ore"));
        assertEquals(Optional.empty(), FilterRule.parse("minecraft:iron ore"));
        assertEquals(Optional.empty(), FilterRule.parse("minecraft:a:b"));
        assertEquals(Optional.empty(), FilterRule.parse("#"));
        assertEquals(Optional.empty(), FilterRule.parse("#ores"));
        assertEquals(Optional.empty(), FilterRule.parse("#c:"));
        assertEquals(Optional.empty(), FilterRule.parse("@"));
        assertEquals(Optional.empty(), FilterRule.parse("@mekanism:ore"));
        assertEquals(Optional.empty(), FilterRule.parse("@Mekanism"));
        assertEquals(Optional.empty(), FilterRule.parse("@mod/sub"));
        assertEquals(Optional.empty(), FilterRule.parse("minecraft:" + "a".repeat(300)));

        var missingColon = FilterRule.parseDetailed("stone");
        assertFalse(missingColon.isSuccess());
        assertEquals(FilterRule.ParseError.MISSING_COLON, missingColon.error());

        var modColon = FilterRule.parseDetailed("@mekanism:ingot");
        assertFalse(modColon.isSuccess());
        assertEquals(FilterRule.ParseError.UNEXPECTED_COLON, modColon.error());

        var tooLong = FilterRule.parseDetailed("a:" + "b".repeat(FilterRule.MAX_LENGTH));
        assertFalse(tooLong.isSuccess());
        assertEquals(FilterRule.ParseError.TOO_LONG, tooLong.error());
    }

    @Test
    void matchesItemTagAndModRulesInWhitelistAndBlacklistModes() {
        var ironOre = ItemDescriptor.of("minecraft:iron_ore", "#c:ores", "c:ores/iron");
        var oakPlanks = ItemDescriptor.of("minecraft:oak_planks", "minecraft:planks");
        var enrichedIron = ItemDescriptor.of("mekanism:enriched_iron", "mekanism:enriched");
        var brassIngot = ItemDescriptor.of("create:brass_ingot", "c:ingots/brass");

        // ALLOW_ALL matches any valid descriptor, rejects null
        assertTrue(ItemFilter.ALLOW_ALL.isAllowAll());
        assertTrue(ItemFilter.ALLOW_ALL.matchesDescriptor(ironOre));
        assertTrue(ItemFilter.ALLOW_ALL.matchesDescriptor(enrichedIron));
        assertFalse(ItemFilter.ALLOW_ALL.matchesDescriptor(null));

        // Empty whitelist denies all
        assertFalse(ItemFilter.DENY_ALL.isAllowAll());
        assertFalse(ItemFilter.DENY_ALL.matchesDescriptor(ironOre));

        // Whitelist with mixed rule types
        var whitelist = ItemFilter.whitelist(
                FilterRule.parse("minecraft:oak_planks").orElseThrow(),
                FilterRule.parse("#c:ores").orElseThrow(),
                FilterRule.parse("@mekanism").orElseThrow()
        );
        assertTrue(whitelist.matchesDescriptor(ironOre));
        assertTrue(whitelist.matchesDescriptor(oakPlanks));
        assertTrue(whitelist.matchesDescriptor(enrichedIron));
        assertFalse(whitelist.matchesDescriptor(brassIngot));

        // Same rules as blacklist invert matching
        var blacklist = whitelist.withMode(ItemFilter.Mode.BLACKLIST);
        assertFalse(blacklist.matchesDescriptor(ironOre));
        assertFalse(blacklist.matchesDescriptor(oakPlanks));
        assertFalse(blacklist.matchesDescriptor(enrichedIron));
        assertTrue(blacklist.matchesDescriptor(brassIngot));
    }

    @Test
    void enforcesMaxRulesAndDeduplicatesPreservingOrder() {
        var r1 = FilterRule.parse("minecraft:stone").orElseThrow();
        var r2 = FilterRule.parse("#c:ores").orElseThrow();
        var filter = new ItemFilter(ItemFilter.Mode.WHITELIST, List.of(r1, r2, r1));
        assertEquals(List.of(r1, r2), filter.rules());

        var thirtyTwo = new ArrayList<FilterRule>();
        for (int i = 0; i < ItemFilter.MAX_RULES; i++) {
            thirtyTwo.add(FilterRule.item("minecraft", "item_" + i));
        }
        var maxFilter = new ItemFilter(ItemFilter.Mode.WHITELIST, thirtyTwo);
        assertEquals(ItemFilter.MAX_RULES, maxFilter.rules().size());
        assertTrue(maxFilter.withAddedRule(FilterRule.item("minecraft", "item_32")).isEmpty());
        assertTrue(maxFilter.withAddedRule(thirtyTwo.getFirst()).isPresent());

        var thirtyThree = new ArrayList<>(thirtyTwo);
        thirtyThree.add(FilterRule.item("minecraft", "item_32"));
        assertThrows(IllegalArgumentException.class,
                () -> new ItemFilter(ItemFilter.Mode.WHITELIST, thirtyThree));

        var removed = maxFilter.withoutRule(thirtyTwo.getFirst());
        assertEquals(ItemFilter.MAX_RULES - 1, removed.rules().size());
    }

    @Test
    void parsesMultiRuleTextAndFormatsBack() {
        var filter = ItemFilter.parse(ItemFilter.Mode.WHITELIST,
                "minecraft:iron_ore, #c:ores\n@mekanism, #c:ores").orElseThrow();
        assertEquals(3, filter.rules().size());
        assertEquals("minecraft:iron_ore,#c:ores,@mekanism", filter.formatRules());

        assertTrue(ItemFilter.parse(ItemFilter.Mode.WHITELIST, "minecraft:iron_ore, bad_rule").isEmpty());
        assertTrue(ItemFilter.parse(null, "minecraft:iron_ore").isEmpty());
        assertEquals(ItemFilter.ALLOW_ALL, ItemFilter.parse(ItemFilter.Mode.BLACKLIST, "   ").orElseThrow());
    }

    @Test
    void lenientSerializationRoundTripsAndBoundsOversizedOrCorruptData() {
        var original = ItemFilter.whitelist(
                FilterRule.parse("minecraft:iron_ore").orElseThrow(),
                FilterRule.parse("#c:ores").orElseThrow(),
                FilterRule.parse("@create").orElseThrow()
        );
        var restored = ItemFilter.fromSerialized(original.mode().name(), original.toRuleStrings());
        assertEquals(original, restored);

        // Unknown/missing mode defaults to BLACKLIST ALLOW_ALL
        assertEquals(ItemFilter.ALLOW_ALL, ItemFilter.fromSerialized(null, null));
        assertEquals(ItemFilter.ALLOW_ALL, ItemFilter.fromSerialized("UNKNOWN", List.of()));

        // Malformed entries skipped and total rules capped at MAX_RULES
        var corrupt = new ArrayList<String>();
        corrupt.add("not_a_valid_rule");
        for (int i = 0; i < ItemFilter.MAX_RULES + 10; i++) {
            corrupt.add("mod:item_" + i);
        }
        var loaded = ItemFilter.fromSerialized("WHITELIST", corrupt);
        assertEquals(ItemFilter.Mode.WHITELIST, loaded.mode());
        assertEquals(ItemFilter.MAX_RULES, loaded.rules().size());
        assertEquals("mod:item_0", loaded.rules().getFirst().format());
    }

    @Test
    void strictWireDeserializationRoundTripsAndRejectsMalformedPayloads() {
        var original = ItemFilter.blacklist(
                FilterRule.parse("mekanism:enriched_iron").orElseThrow(),
                FilterRule.parse("#minecraft:planks").orElseThrow(),
                FilterRule.parse("@ae2").orElseThrow()
        );
        var decoded = ItemFilter.fromStrictSerialized(original.mode(), original.toRuleStrings());
        assertEquals(original, decoded);

        var oversized = new ArrayList<String>();
        for (int i = 0; i <= ItemFilter.MAX_RULES; i++) {
            oversized.add("mod:item_" + i);
        }
        assertThrows(IllegalArgumentException.class,
                () -> ItemFilter.fromStrictSerialized(ItemFilter.Mode.WHITELIST, oversized));
        assertThrows(IllegalArgumentException.class,
                () -> ItemFilter.fromStrictSerialized(ItemFilter.Mode.WHITELIST, List.of("invalid_rule")));
    }

    @Test
    void itemDescriptorNormalizesTagsWithOrWithoutHashPrefix() {
        var descriptor = new ItemDescriptor("minecraft:coal_ore", "minecraft", Set.of("#c:ores", "minecraft:coal_ores", " "));
        assertEquals(Set.of("c:ores", "minecraft:coal_ores"), descriptor.tags());
        assertTrue(FilterRule.parse("#c:ores").orElseThrow().matchesDescriptor(descriptor));
        assertTrue(FilterRule.parse("#minecraft:coal_ores").orElseThrow().matchesDescriptor(descriptor));
    }
}
