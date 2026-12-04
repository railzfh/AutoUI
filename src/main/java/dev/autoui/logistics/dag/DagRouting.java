package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.RouteOwners;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.DagGraph.DEFAULT_FACE;
import static dev.autoui.logistics.dag.DagGraph.FACE_COUNT;
import static dev.autoui.logistics.dag.DagGraph.MAX_PORTS_PER_NODE;

/** Material ownership is local to an output; enabled state and live admission never elect a different owner. */
final class DagRouting {
    private static final int ROUTES_PER_NODE = MAX_PORTS_PER_NODE + 1;

    private final Output[][] outputs;

    private DagRouting(Output[][] outputs) { this.outputs = outputs; }

    static DagRouting compile(int nodes, List<Edge> ordered, Map<Integer, Integer> nodeIndices, CompileBudget budget) {
        budget.reserve(nodes);
        var outputs = new Output[nodes][];
        var indexing = new ArrayList<Output>();
        budget.checkpoint();
        for (int i = 0; i < ordered.size(); i++) {
            budget.work(1);
            var edge = ordered.get(i);
            if (edge.type() == MediaType.ENERGY) continue;
            int node = nodeIndices.get(edge.from());
            if (outputs[node] == null) {
                budget.reserve(ROUTES_PER_NODE);
                outputs[node] = new Output[ROUTES_PER_NODE];
            }
            var routes = outputs[node];
            int port = port(edge.type(), edge.fromFace());
            if (routes[port] == null) routes[port] = new Output(edge.type());
            routes[port].add(edge, i, indexing, budget);
        }
        for (var output : indexing) output.finish(budget);
        budget.checkpoint();
        return new DagRouting(outputs);
    }

    private static int port(MediaType type, int face) {
        return face == DEFAULT_FACE ? MAX_PORTS_PER_NODE : type.ordinal() * FACE_COUNT + face;
    }

    private Output output(int nodeIndex, MediaType type, int face) {
        if (nodeIndex < 0 || outputs[nodeIndex] == null) return null;
        return outputs[nodeIndex][port(type, face)];
    }

    RouteOwners legacyOwners(int nodeIndex, MediaType type, int face, String id, String componentHash) {
        if (type == null || !(DagGraph.explicitFace(face) || type == MediaType.ITEM && face == DEFAULT_FACE)
                || id == null || id.isBlank()) return RouteOwners.NONE;
        var output = output(nodeIndex, type, face);
        if (output == null) return RouteOwners.NONE;
        var location = id.indexOf(':') >= 0 ? ResourceLocation.tryParse(id) : null;
        return output.owners(output.explicit(location, type == MediaType.FLUID ? componentHash : null));
    }

    RouteOwners owners(int nodeIndex, Edge edge, ItemStack sample) {
        if (edge.type() != MediaType.ITEM || sample.isEmpty()) return RouteOwners.NONE;
        var output = output(nodeIndex, MediaType.ITEM, edge.fromFace());
        if (output == null) return RouteOwners.NONE;
        var item = sample.getItem();
        var id = BuiltInRegistries.ITEM.getKey(item);
        var explicit = output.explicit(id, null);
        var candidates = output.advanced.candidates(id, item.builtInRegistryHolder(), explicit);
        DataComponentPatch patch = null;
        for (Rule candidate; (candidate = candidates.next()) != null; ) {
            var filter = candidate.filter();
            boolean selected = filter.selects(item);
            if (selected && filter.selection().isExact()) {
                if (filter.expectsEmptyPatch()) selected = sample.isComponentsPatchEmpty();
                else {
                    // Reuse the patch view when multiple exact rules inspect the same offer.
                    if (patch == null) patch = sample.getComponentsPatch();
                    selected = filter.matchesPatch(patch);
                }
            }
            if (filter.accept(selected)) return candidate.owners();
        }
        return output.owners(explicit);
    }

    boolean needsLegacyFluidHash(int nodeIndex, Edge edge, FluidStack sample) {
        if (edge.type() != MediaType.FLUID || sample.isEmpty()) return false;
        var output = output(nodeIndex, MediaType.FLUID, edge.fromFace());
        return output != null && output.byComponent.containsKey(BuiltInRegistries.FLUID.getKey(sample.getFluid()));
    }

    RouteOwners owners(int nodeIndex, Edge edge, FluidStack sample, String legacyHash) {
        if (edge.type() != MediaType.FLUID || sample.isEmpty()) return RouteOwners.NONE;
        var output = output(nodeIndex, MediaType.FLUID, edge.fromFace());
        if (output == null) return RouteOwners.NONE;
        var fluid = sample.getFluid();
        var id = BuiltInRegistries.FLUID.getKey(fluid);
        var explicit = output.explicit(id, legacyHash);
        var candidates = output.advanced.candidates(id, fluid.builtInRegistryHolder(), explicit);
        DataComponentPatch patch = null;
        for (Rule candidate; (candidate = candidates.next()) != null; ) {
            var filter = candidate.filter();
            boolean selected = filter.selects(fluid);
            if (selected && filter.selection().isExact()) {
                if (filter.expectsEmptyPatch()) selected = sample.isComponentsPatchEmpty();
                else {
                    if (patch == null) patch = sample.getComponentsPatch();
                    selected = filter.matchesPatch(patch);
                }
            }
            if (filter.accept(selected)) return candidate.owners();
        }
        return output.owners(explicit);
    }

    RouteOwners owners(int nodeIndex, Edge edge, ChemicalStack sample) {
        if (edge.type() != MediaType.CHEMICAL || sample.isEmpty()) return RouteOwners.NONE;
        var output = output(nodeIndex, MediaType.CHEMICAL, edge.fromFace());
        if (output == null) return RouteOwners.NONE;
        var explicit = output.explicit(sample.id(), null);
        var candidates = output.advanced.candidates(sample.id(), null, explicit);
        for (Rule candidate; (candidate = candidates.next()) != null; ) {
            if (candidate.filter().matches(sample)) return candidate.owners();
        }
        return output.owners(explicit);
    }

    record Rule(int index, EdgeFilter filter, RouteOwners owners) {
        boolean before(Rule other) { return other == null || index < other.index; }
    }

    private static final class Output {
        private final MediaType media;
        private final Map<ResourceLocation, Rule> byId = new HashMap<>();
        private final Map<ResourceLocation, Map<String, Rule>> byComponent = new HashMap<>();
        private List<Rule> advancedRules;
        private DagRoutingIndex advanced = DagRoutingIndex.EMPTY;
        private RouteOwners fallback = RouteOwners.NONE;

        Output(MediaType media) { this.media = media; }

        void add(Edge edge, int index, List<Output> indexing, CompileBudget budget) {
            if (!edge.filter().isEmpty()) {
                if (advancedRules == null) {
                    advancedRules = new ArrayList<>();
                    indexing.add(this);
                }
                advancedRules.add(new Rule(index, edge.filter(), new RouteOwners(edge.id(), -1)));
                return;
            }
            if (edge.allow().isEmpty()) {
                if (edge.role() == EdgeRole.OVERFLOW) {
                    if (fallback.overflow() < 0) fallback = new RouteOwners(fallback.primary(), edge.id());
                } else if (fallback.primary() < 0) fallback = new RouteOwners(edge.id(), fallback.overflow());
                return;
            }
            var rule = new Rule(index, edge.filter(), new RouteOwners(edge.id(), -1));
            for (var filter : edge.allow()) {
                budget.work(filter.length());
                int hash = filter.indexOf('#');
                if (hash == -1) byId.putIfAbsent(ResourceLocation.parse(filter), rule);
                else byComponent.computeIfAbsent(ResourceLocation.parse(filter.substring(0, hash)), ignored -> new HashMap<>())
                        .putIfAbsent(filter.substring(hash + 1), rule);
            }
        }

        void finish(CompileBudget budget) {
            advanced = DagRoutingIndex.compile(media, advancedRules, budget);
            advancedRules = null;
        }

        Rule explicit(ResourceLocation id, String componentHash) {
            var generic = byId.get(id);
            if (componentHash != null) {
                var components = byComponent.get(id);
                var exact = components == null ? null : components.get(componentHash);
                if (exact != null && exact.before(generic)) return exact;
            }
            return generic;
        }

        RouteOwners owners(Rule explicit) { return explicit == null ? fallback : explicit.owners(); }
    }
}
