package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.DagGraph.RouteOwners;
import dev.autoui.logistics.media.FluidIdentity;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.fluids.FluidStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.EdgeRole.FEEDBACK;
import static dev.autoui.logistics.dag.EdgeRole.NORMAL;
import static dev.autoui.logistics.dag.EdgeRole.OVERFLOW;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagRoutingIndexTest {
    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void disjointPositiveRulesDoNotReachTheMatcherEvenAtHighFanOut() {
        assertAll(
                () -> assertFanOut(ITEM, "minecraft:paper", Items.PAPER.builtInRegistryHolder(), "minecraft:stick"),
                () -> assertFanOut(FLUID, "minecraft:water", Fluids.WATER.builtInRegistryHolder(), "minecraft:lava"),
                () -> assertFanOut(CHEMICAL, "test:oxygen", null, "test:hydrogen"));
    }

    private static void assertFanOut(MediaType media, String offered, Holder.Reference<?> holder, String otherId) {
        int misses = 4096;
        var rules = new ArrayList<DagRouting.Rule>();
        var other = allow(media, otherId);
        for (int i = 0; i < misses; i++) {
            var filter = i % 2 == 0 ? other : allow(media, "@other-" + i);
            rules.add(rule(i, filter));
        }
        var id = ResourceLocation.parse(offered);
        var index = DagRoutingIndex.compile(media, rules, CompileBudget.UNMETERED);
        var candidates = index.candidates(id, holder, null);
        int visits = 0;
        while (candidates.next() != null) visits++;
        assertEquals(0, visits, media + " candidates from " + misses + " nonmatching branches");

        var overlap = allow(media, offered, "@" + id.getNamespace());
        var hit = rule(misses, overlap);
        var explicit = rule(misses + 1, EdgeFilter.NONE);
        rules.add(hit);
        rules.add(rule(misses + 2, overlap));
        candidates = DagRoutingIndex.compile(media, rules, CompileBudget.UNMETERED).candidates(id, holder, explicit);
        assertEquals(hit, candidates.next(), "the first overlapping rule is visited");
        assertNull(candidates.next(), "the overlap is not repeated and the legacy explicit owner cuts off the search");
        assertNull(index.candidates(id, holder, null).next(), "compiled postings do not retain the editable list");
    }

    @Test
    void itemOwnersMatchLinearOrderAcrossVetoesLegacyAndExactPatchVariants() {
        var marked = new ItemStack(Items.PAPER, 12);
        marked.set(DataComponents.DAMAGE, 7);
        var vetoed = branch(96, ITEM, FEEDBACK, 0, true, allow(ITEM, "minecraft:paper", "@minecraft", "!@minecraft"));
        var paused = branch(91, ITEM, NORMAL, 3, false, exact(ITEM, ALLOWLIST, marked.getComponentsPatch(), "minecraft:paper"));
        var legacy = legacy(61, ITEM, 2, "minecraft:paper");
        var deny = branch(31, ITEM, NORMAL, 1, true, exact(ITEM, DENYLIST, DataComponentPatch.EMPTY, "@minecraft"));
        var iron = branch(11, ITEM, NORMAL, 0, true, allow(ITEM, "minecraft:iron_ingot"));
        var primary = fallback(1, ITEM, NORMAL);
        var overflow = fallback(2, ITEM, OVERFLOW);
        var graph = graph(ITEM, iron, primary, deny, legacy, paused, overflow, vetoed);

        var otherPatch = marked.copy();
        otherPatch.set(DataComponents.DAMAGE, 8);
        var markedGold = new ItemStack(Items.GOLD_INGOT);
        markedGold.set(DataComponents.DAMAGE, 8);
        for (var offer : List.of(marked, otherPatch, new ItemStack(Items.PAPER), new ItemStack(Items.IRON_INGOT),
                markedGold, new ItemStack(Items.GOLD_INGOT))) {
            var id = BuiltInRegistries.ITEM.getKey(offer.getItem()).toString();
            assertEquals(linearOwners(graph, id, null, filter -> filter.matches(offer)), graph.routeOwners(primary, offer));
        }
        assertEquals(new RouteOwners(91, -1), graph.routeOwners(overflow, marked), "paused owner does not fall through");
        assertEquals(new RouteOwners(61, -1), graph.routeOwners(primary, otherPatch));
        assertEquals(new RouteOwners(1, 2), graph.routeOwners(overflow, new ItemStack(Items.GOLD_INGOT)));
    }

    @Test
    void fluidOwnersKeepLegacyDigestPrecedenceAndLivePatchMatching() {
        var marked = new FluidStack(Fluids.WATER, 25);
        marked.set(DataComponents.DAMAGE, 7);
        var digest = legacy(82, FLUID, 3, "minecraft:water#" + FluidIdentity.componentHash(marked, RegistryAccess.EMPTY));
        var chosen = branch(62, FLUID, NORMAL, 2, false,
                exact(FLUID, ALLOWLIST, marked.getComponentsPatch(), "minecraft:water", "@minecraft"));
        var byId = legacy(42, FLUID, 1, "minecraft:water");
        var primary = fallback(1, FLUID, NORMAL);
        var overflow = fallback(2, FLUID, OVERFLOW);
        var graph = graph(FLUID, overflow, byId, chosen, primary, digest);
        var markedLava = new FluidStack(Fluids.LAVA, 450);
        markedLava.set(DataComponents.DAMAGE, 7);

        for (var offer : List.of(marked, new FluidStack(Fluids.WATER, 30), markedLava, new FluidStack(Fluids.LAVA, 10))) {
            var id = BuiltInRegistries.FLUID.getKey(offer.getFluid()).toString();
            var hash = FluidIdentity.componentHash(offer, RegistryAccess.EMPTY);
            assertEquals(id.equals("minecraft:water"), graph.needsLegacyFluidHash(primary, offer));
            assertEquals(linearOwners(graph, id, hash, filter -> filter.matches(offer)), graph.routeOwners(primary, offer, hash));
        }
        assertEquals(new RouteOwners(82, -1), graph.routeOwners(primary, marked, FluidIdentity.componentHash(marked, RegistryAccess.EMPTY)));
        assertEquals(new RouteOwners(62, -1), graph.routeOwners(overflow, markedLava.copyWithAmount(1), null));
        assertEquals(new RouteOwners(1, 2), graph.routeOwners(overflow, new FluidStack(Fluids.LAVA, 10), null));
    }

    @Test
    void chemicalOpaquePredicatesAndVetoesStayInOrderForEachSample() {
        var reactive = ResourceLocation.parse("c:reactive");
        var tagged = branch(89, CHEMICAL, FEEDBACK, 0, false, allow(CHEMICAL, "other:gas", "#c:reactive", "!@vetoed"));
        var byId = branch(49, CHEMICAL, NORMAL, 3, true, allow(CHEMICAL, "test:gas"));
        var byNamespace = branch(29, CHEMICAL, NORMAL, 2, true, allow(CHEMICAL, "@addon"));
        var deny = branch(19, CHEMICAL, NORMAL, 1, true, filter(CHEMICAL, DENYLIST, "@vetoed", "@blocked"));
        var primary = fallback(1, CHEMICAL, NORMAL);
        var overflow = fallback(2, CHEMICAL, OVERFLOW);
        var graph = graph(CHEMICAL, deny, byNamespace, overflow, primary, byId, tagged);

        var id = ResourceLocation.parse("test:gas");
        var withTag = new ChemicalStack(id, 20, reactive::equals);
        var withoutTag = new ChemicalStack(id, 20);
        var vetoed = new ChemicalStack(ResourceLocation.parse("vetoed:gas"), 20, reactive::equals);
        for (var offer : List.of(withTag, withoutTag, vetoed, chemical("other:gas"), chemical("addon:gas"), chemical("free:gas"))) {
            assertEquals(linearOwners(graph, offer.id().toString(), null, filter -> filter.matches(offer)),
                    graph.routeOwners(primary, offer));
        }
        assertEquals(new RouteOwners(89, -1), graph.routeOwners(overflow, withTag));
        assertEquals(new RouteOwners(49, -1), graph.routeOwners(overflow, withoutTag));
        assertEquals(new RouteOwners(1, 2), graph.routeOwners(overflow, vetoed));
    }

    @Test
    void existingGraphFollowsTagRebindingOnItemAndFluidHolders() {
        var item = new ItemStack(Items.PAPER);
        var fluid = new FluidStack(Fluids.WATER, 100);
        assertTagReload(BuiltInRegistries.ITEM, Items.PAPER.builtInRegistryHolder(), ITEM,
                (graph, edge) -> graph.routeOwners(edge, item));
        assertTagReload(BuiltInRegistries.FLUID, Fluids.WATER.builtInRegistryHolder(), FLUID,
                (graph, edge) -> graph.routeOwners(edge, fluid, null));
    }

    private static <T> void assertTagReload(Registry<T> registry, Holder<T> member, MediaType media,
                                            BiFunction<DagGraph, Edge, RouteOwners> owners) {
        var first = TagKey.create(registry.key(), ResourceLocation.parse("autoui:routing_first"));
        var second = TagKey.create(registry.key(), ResourceLocation.parse("autoui:routing_second"));
        var original = new HashMap<TagKey<T>, List<Holder<T>>>();
        registry.getTags().forEach(tag -> original.put(tag.getFirst(), tag.getSecond().stream().toList()));
        original.putIfAbsent(first, List.of());
        original.putIfAbsent(second, List.of());
        var tags = new HashMap<>(original);
        try {
            registry.bindTags(tags);
            var firstSelector = "#" + first.location();
            var secondSelector = "#" + second.location();
            var veto = branch(90, media, FEEDBACK, 0, true, allow(media, firstSelector, secondSelector, "!@minecraft"));
            var later = branch(25, media, NORMAL, 1, true, allow(media, firstSelector));
            var earlier = branch(51, media, NORMAL, 2, false, allow(media, secondSelector));
            var primary = fallback(1, media, NORMAL);
            var graph = graph(media, later, earlier, veto, primary);
            assertEquals(new RouteOwners(1, -1), owners.apply(graph, primary));

            tags.put(first, List.of(member));
            registry.bindTags(tags);
            assertEquals(new RouteOwners(25, -1), owners.apply(graph, primary));

            tags.put(second, List.of(member));
            registry.bindTags(tags);
            assertEquals(new RouteOwners(51, -1), owners.apply(graph, primary));

            tags.put(first, List.of());
            tags.put(second, List.of());
            registry.bindTags(tags);
            assertEquals(new RouteOwners(1, -1), owners.apply(graph, primary));
        } finally {
            registry.bindTags(original);
        }
    }

    @Test
    void aRegistryAliasIsIndexedUnderTheOfferedItemsCanonicalId() {
        var alias = ResourceLocation.parse("autoui:routing_paper_alias");
        BuiltInRegistries.ITEM.addAlias(alias, ResourceLocation.parse("minecraft:paper"));
        var chosen = branch(15, ITEM, NORMAL, 1, false, allow(ITEM, alias.toString()));
        var primary = fallback(1, ITEM, NORMAL);
        var graph = graph(ITEM, primary, chosen);
        assertEquals(new RouteOwners(15, -1), graph.routeOwners(primary, new ItemStack(Items.PAPER)));
    }

    private static RouteOwners linearOwners(DagGraph graph, String id, String hash, Predicate<EdgeFilter> matches) {
        int primary = -1, overflow = -1;
        for (var edge : graph.orderedEdges()) {
            if (!edge.filter().isEmpty()) {
                if (matches.test(edge.filter())) return new RouteOwners(edge.id(), -1);
            } else if (!edge.allow().isEmpty()) {
                if (edge.allow().contains(id) || hash != null && edge.allow().contains(id + "#" + hash)) {
                    return new RouteOwners(edge.id(), -1);
                }
            } else if (edge.role() == OVERFLOW) {
                if (overflow < 0) overflow = edge.id();
            } else if (primary < 0) primary = edge.id();
        }
        return new RouteOwners(primary, overflow);
    }

    private static DagRouting.Rule rule(int index, EdgeFilter filter) {
        return new DagRouting.Rule(index, filter, new RouteOwners(index, -1));
    }

    private static ChemicalStack chemical(String id) { return new ChemicalStack(ResourceLocation.parse(id), 20); }

    private static EdgeFilter allow(MediaType media, String... selectors) { return filter(media, ALLOWLIST, selectors); }

    private static EdgeFilter filter(MediaType media, EdgeFilter.Mode mode, String... selectors) {
        return EdgeFilter.create(media, new EdgeFilter.Selection(mode, IGNORE_COMPONENTS, List.of(selectors)),
                DataComponentPatch.EMPTY, RegistryAccess.EMPTY);
    }

    private static EdgeFilter exact(MediaType media, EdgeFilter.Mode mode, DataComponentPatch patch, String... selectors) {
        return EdgeFilter.create(media, new EdgeFilter.Selection(mode, EXACT_COMPONENTS, List.of(selectors)),
                patch, RegistryAccess.EMPTY);
    }

    private static Edge legacy(int id, MediaType type, int priority, String selector) {
        return new Edge(id, 0, id + 1, List.of(selector), true, -1, type, 2, 3, NORMAL, priority, ThresholdRule.NONE);
    }

    private static Edge branch(int id, MediaType type, EdgeRole role, int priority, boolean enabled, EdgeFilter filter) {
        return new Edge(id, 0, id + 1, List.of(), enabled, -1, type, 2, 3, role, priority, ThresholdRule.NONE, filter);
    }

    private static Edge fallback(int id, MediaType type, EdgeRole role) {
        return branch(id, type, role, 0, true, EdgeFilter.NONE);
    }

    private static DagGraph graph(MediaType media, Edge... edges) {
        var nodes = new ArrayList<>(List.of(0));
        var ports = new ArrayList<>(List.of(new Port(0, media, 2, Port.OUTPUT)));
        for (var edge : edges) {
            nodes.add(edge.to());
            ports.add(new Port(edge.to(), media, 3, Port.INPUT));
        }
        return new DagGraph(nodes, List.of(edges), ports);
    }
}
