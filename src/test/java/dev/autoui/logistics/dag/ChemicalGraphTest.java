package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static org.junit.jupiter.api.Assertions.*;

class ChemicalGraphTest {
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");
    private static final ResourceLocation HYDROGEN = ResourceLocation.parse("mekanism:hydrogen");
    private static final ResourceLocation OXIDIZER = ResourceLocation.parse("c:oxidizers");
    private static final ChemicalStack TAGGED = new ChemicalStack(OXYGEN, 500L, OXIDIZER::equals);
    private static final ChemicalStack UNTAGGED = new ChemicalStack(HYDROGEN, 500L);

    @Test
    void aDisabledExplicitTagOwnerStillReservesTheMaterialFromBothFallbacks() {
        var tag = new DagGraph.Edge(0, 0, 1, List.of(), false, 4, CHEMICAL, 2, 2, EdgeRole.NORMAL, 0,
                ThresholdRule.NONE, filter(ALLOWLIST, "#c:oxidizers"));
        var normal = new DagGraph.Edge(1, 0, 2, List.of(), true, -1, CHEMICAL, 2, 2);
        var overflow = new DagGraph.Edge(2, 0, 3, List.of(), true, -1, CHEMICAL, 2, 2, EdgeRole.OVERFLOW, 0,
                ThresholdRule.NONE);
        var dag = new DagGraph(List.of(0, 1, 2, 3, 4), List.of(tag, normal, overflow),
                List.of(port(0), port(1), port(2), port(3)));

        assertTrue(dag.routesTo(tag, TAGGED));
        assertFalse(dag.routesTo(normal, TAGGED));
        assertFalse(dag.routesTo(overflow, TAGGED));
        assertTrue(dag.routesTo(normal, UNTAGGED));
        assertTrue(dag.routesTo(overflow, UNTAGGED));
        assertFalse(dag.routesTo(tag, UNTAGGED));
    }

    @Test
    void chemicalIdAndDenyTagUseActualSampleIdentity() {
        assertTrue(filter(ALLOWLIST, "mekanism:oxygen").matches(TAGGED));
        assertFalse(filter(ALLOWLIST, "#c:oxidizers").matches(new ChemicalStack(OXYGEN, 1)));
        assertFalse(filter(DENYLIST, "#c:oxidizers").matches(TAGGED));
        assertTrue(filter(DENYLIST, "#c:oxidizers").matches(UNTAGGED));
        assertFalse(filter(DENYLIST, "#c:oxidizers").matches(ChemicalStack.EMPTY));
        assertThrows(IllegalArgumentException.class, () -> EdgeFilter.create(CHEMICAL,
                new EdgeFilter.Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("mekanism:oxygen")),
                DataComponentPatch.EMPTY, null));
    }

    @Test
    void aNodeCanDeclareAllSixFacesOfAllFourMedia() {
        var ports = new ArrayList<DagGraph.Port>();
        for (var type : MediaType.values()) {
            for (int face = 0; face < 6; face++) ports.add(new DagGraph.Port(0, type, face));
        }
        var edge = new DagGraph.Edge(0, 0, 1, List.of("mekanism:oxygen"), true, -1, CHEMICAL, 5, 2);
        ports.add(port(1));
        var dag = new DagGraph(List.of(0, 1), List.of(edge), ports);
        assertEquals(24L, dag.ports().stream().filter(p -> p.node() == 0).count());
        assertTrue(dag.routesTo(edge, TAGGED));
        assertFalse(dag.routesTo(edge, UNTAGGED));
    }

    private static EdgeFilter filter(EdgeFilter.Mode mode, String selector) {
        return EdgeFilter.create(CHEMICAL, new EdgeFilter.Selection(mode, IGNORE_COMPONENTS, List.of(selector)),
                DataComponentPatch.EMPTY, null);
    }

    private static DagGraph.Port port(int node) { return new DagGraph.Port(node, CHEMICAL, 2); }
}
