package dev.autoui.logistics;

import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class NamespaceEdgeFilterTest {
    @BeforeAll
    static void bootstrap() { ItemHandlerAcceptanceTest.bootstrapItems(); }

    @Test
    void itemNamespaceUsesTheRegisteredNamespaceAndKeepsExactPatchEquality() {
        var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("@minecraft", "!@gtceu"));
        var marked = new ItemStack(Items.IRON_INGOT);
        marked.set(DataComponents.DAMAGE, 7);
        var rule = EdgeFilter.create(ITEM, selection, marked.getComponentsPatch(), RegistryAccess.EMPTY);
        var anotherItem = new ItemStack(Items.GOLD_INGOT, 16);
        anotherItem.set(DataComponents.DAMAGE, 7);
        assertTrue(rule.matches(anotherItem));
        assertFalse(rule.matches(new ItemStack(Items.IRON_INGOT)));
        assertFalse(simple(ITEM, ALLOWLIST, "@mine").matches(marked));
        assertFalse(simple(ITEM, ALLOWLIST, "minecraft:iron_ingot", "!@minecraft").matches(marked));

        var untouched = EdgeFilter.decode(ITEM, selection, rule.encodedComponents(), RegistryAccess.EMPTY);
        assertEquals(rule, untouched);
        assertEquals(rule.hashCode(), untouched.hashCode());
        assertNotEquals(rule, rule.reselect(ITEM, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("@minecraft"))));
    }

    @Test
    void fluidDenyNegatesTheExactNamespaceMatchBeforeFallback() {
        var marked = new FluidStack(Fluids.WATER, 100);
        marked.set(DataComponents.DAMAGE, 7);
        var selection = new Selection(DENYLIST, EXACT_COMPONENTS, List.of("@minecraft"));
        var deny = EdgeFilter.create(FLUID, selection, marked.getComponentsPatch(), RegistryAccess.EMPTY);
        var preferred = edge(0, FLUID, deny, true, 0);
        var fallback = edge(1, FLUID, EdgeFilter.NONE, true, 0);
        var original = graph(FLUID, preferred, fallback);
        var decoded = DagGraphCodec.decode(DagGraphCodec.encode(original), RegistryAccess.EMPTY);

        assertEquals(original, decoded);
        assertTrue(decoded.routesTo(fallback, marked.copyWithAmount(900), null));
        assertFalse(decoded.routesTo(preferred, marked, null));
        var plain = new FluidStack(Fluids.WATER, 10);
        assertTrue(decoded.routesTo(preferred, plain, null));
        assertFalse(decoded.routesTo(fallback, plain, null));
        assertTrue(simple(FLUID, ALLOWLIST, "@minecraft").matches(new FluidStack(Fluids.LAVA, 1)));
        assertFalse(simple(FLUID, ALLOWLIST, "@gtceu").matches(marked));
        assertFalse(simple(FLUID, ALLOWLIST, "minecraft:water", "!@minecraft").matches(plain));
    }

    @Test
    void chemicalVetoExcludesGtceuOreButNotGtOreOrOtherPositiveMembers() {
        var filter = simple(CHEMICAL, ALLOWLIST, "#c:ores", "mekanism:hydrogen", "@addon", "!@gtceu");
        var ores = ResourceLocation.parse("c:ores");
        assertFalse(filter.matches(new ChemicalStack(ResourceLocation.parse("gtceu:iron_ore"), 10, ores::equals)));
        assertTrue(filter.matches(new ChemicalStack(ResourceLocation.parse("gt:iron_ore"), 10, ores::equals)));
        assertTrue(filter.matches(chemical("mekanism:hydrogen")));
        assertTrue(filter.matches(chemical("addon:gas")));
        assertFalse(filter.matches(chemical("gt:non_ore")));
        assertFalse(filter.matches(ChemicalStack.EMPTY));
    }

    @Test
    void higherPriorityPausedChemicalNamespaceKeepsOwnershipBeforeDenyAndFallback() {
        var high = edge(1, CHEMICAL, simple(CHEMICAL, ALLOWLIST, "@gtceu"), false, 2);
        var deny = edge(0, CHEMICAL, simple(CHEMICAL, DENYLIST, "@gt", "@other"), true, 0);
        var fallback = edge(2, CHEMICAL, EdgeFilter.NONE, true, 0);
        var graph = graph(CHEMICAL, deny, high, fallback);

        var gtceu = chemical("gtceu:gas");
        assertTrue(graph.routesTo(high, gtceu));
        assertFalse(graph.routesTo(deny, gtceu));
        assertFalse(graph.routesTo(fallback, gtceu));
        var gt = chemical("gt:gas");
        assertFalse(graph.routesTo(high, gt));
        assertFalse(graph.routesTo(deny, gt));
        assertTrue(graph.routesTo(fallback, gt));
        var common = chemical("mekanism:gas");
        assertTrue(graph.routesTo(deny, common));
        assertFalse(graph.routesTo(fallback, common));
    }

    @Test
    void validationRequiresLiteralNamespacesAndAnAllowlistPositiveForVetoes() {
        for (var invalid : List.of("@", "!@", "@gtceu:*", "gtceu:*", "@gtceu:ingot", "!@gt/ore", "@Gt", " @gt",
                "@gt ", "@gt+test", "@\u94c1", "!#c:ores", ":ore", "gtceu:", "@" + "x".repeat(129))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Selection(ALLOWLIST, IGNORE_COMPONENTS, List.of("minecraft:iron_ingot", invalid)), invalid);
        }
        assertThrows(IllegalArgumentException.class, () -> simple(CHEMICAL, ALLOWLIST, "!@gtceu"));
        assertThrows(IllegalArgumentException.class, () -> simple(CHEMICAL, DENYLIST, "#c:ores", "!@gtceu"));
        assertThrows(IllegalArgumentException.class, () -> simple(CHEMICAL, ALLOWLIST, "@gtceu", "@gtceu"));
        assertDoesNotThrow(() -> simple(CHEMICAL, ALLOWLIST, "@gt", "!@gt-ce_u.2", "!@" + "x".repeat(128)));
    }

    private static ChemicalStack chemical(String id) { return new ChemicalStack(ResourceLocation.parse(id), 25); }

    private static EdgeFilter simple(MediaType media, EdgeFilter.Mode mode, String... selectors) {
        return EdgeFilter.create(media, new Selection(mode, IGNORE_COMPONENTS, List.of(selectors)),
                DataComponentPatch.EMPTY, RegistryAccess.EMPTY);
    }

    private static DagGraph.Edge edge(int id, MediaType media, EdgeFilter rule, boolean enabled, int priority) {
        return new DagGraph.Edge(id, 0, id + 1, List.of(), enabled, -1, media, 2, 3,
                EdgeRole.NORMAL, priority, ThresholdRule.NONE, rule);
    }

    private static DagGraph graph(MediaType media, DagGraph.Edge... edges) {
        var nodes = new ArrayList<>(List.of(0));
        var ports = new ArrayList<>(List.of(new DagGraph.Port(0, media, 2)));
        for (var edge : edges) {
            nodes.add(edge.to());
            ports.add(new DagGraph.Port(edge.to(), media, 3));
        }
        return new DagGraph(nodes, List.of(edges), ports);
    }
}
