package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.FluidIdentity;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class AdvancedEdgeFilterTest {
    @BeforeAll
    static void bootstrap() { ItemHandlerAcceptanceTest.bootstrapItems(); }

    @Test
    void pausedExactItemEdgeReservesTheActualPatchAndNotAHashCollision() {
        var first = namedPaper("Aa");
        var second = namedPaper("BB");
        assertNotEquals(first.getComponentsPatch(), second.getComponentsPatch());
        assertEquals(first.getComponentsPatch().hashCode(), second.getComponentsPatch().hashCode());
        var exact = filter(ITEM, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper")),
                first.getComponentsPatch());
        var reserved = edge(0, 1, ITEM, exact, false);
        var fallback = edge(1, 2, ITEM, EdgeFilter.NONE, true);
        var graph = graph(ITEM, reserved, fallback);

        first.setCount(12);
        assertTrue(graph.routesTo(reserved, first));
        assertFalse(graph.routesTo(fallback, first));
        assertFalse(graph.routesTo(reserved, second));
        assertTrue(graph.routesTo(fallback, second));
        first.remove(DataComponents.CUSTOM_DATA);
        assertFalse(graph.routesTo(reserved, first), "the stored patch does not change when the sample does");
    }

    @Test
    void exactMatchComparesARealRemovalEvenWhenItsEffectiveValueIsAlreadyAbsent() {
        var redundantRemoval = DataComponentPatch.builder().remove(DataComponents.CUSTOM_DATA).build();
        var marked = new ItemStack(Items.PAPER);
        ((PatchedDataComponentMap) marked.getComponents()).restorePatch(redundantRemoval);
        var plain = new ItemStack(Items.PAPER);
        assertNull(marked.get(DataComponents.CUSTOM_DATA));
        assertNull(plain.get(DataComponents.CUSTOM_DATA));

        var exact = filter(ITEM, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper")), redundantRemoval);
        assertTrue(exact.matches(marked));
        assertFalse(exact.matches(plain), "equal effective values are not an equal patch");
    }

    @Test
    void aRemovedDefaultComponentSurvivesPersistence() {
        var plain = new ItemStack(Items.PAPER);
        assertTrue(plain.has(DataComponents.MAX_STACK_SIZE));
        var withoutSize = plain.copy();
        withoutSize.remove(DataComponents.MAX_STACK_SIZE);
        var filter = filter(ITEM, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper")),
                withoutSize.getComponentsPatch());
        var reserved = edge(0, 1, ITEM, filter, true);
        var fallback = edge(1, 2, ITEM, EdgeFilter.NONE, true);
        var reloaded = DagGraphCodec.decode(DagGraphCodec.encode(graph(ITEM, reserved, fallback)));
        assertTrue(reloaded.routesTo(reserved, withoutSize));
        assertTrue(reloaded.routesTo(fallback, plain));
    }

    @Test
    void fluidDenylistIgnoresPatchDifferencesAndSurvivesBinaryRoundTrip() {
        var draft = new ArrayList<>(List.of("minecraft:water"));
        var deny = filter(FLUID, new Selection(DENYLIST, IGNORE_COMPONENTS, draft), DataComponentPatch.EMPTY);
        draft.set(0, "minecraft:lava");
        var preferred = edge(0, 1, FLUID, deny, true);
        var fallback = edge(1, 2, FLUID, EdgeFilter.NONE, true);
        var original = graph(FLUID, preferred, fallback);
        var graph = DagGraphCodec.decode(DagGraphCodec.encode(original), RegistryAccess.EMPTY);
        assertEquals(original, graph);
        var water = new FluidStack(Fluids.WATER, 80);
        water.set(DataComponents.CUSTOM_DATA, namedPaper("custom").get(DataComponents.CUSTOM_DATA));
        assertFalse(graph.routesTo(preferred, water, null));
        assertTrue(graph.routesTo(fallback, water, null));
        assertTrue(graph.routesTo(preferred, new FluidStack(Fluids.LAVA, 10), null));
    }

    @Test
    void emptyFluidPatchKeepsTheExistingV6Digest() {
        assertEquals("0e80ce166062695c598ba895934d64324477022676e6e8c30e03d2d2d17c604a",
                FluidIdentity.componentHash(new FluidStack(Fluids.WATER, 25), RegistryAccess.EMPTY));
    }

    @Test
    void exactFluidPatchRoundTripsAndExtraComponentsDoNotMatch() {
        var selected = new FluidStack(Fluids.WATER, 15);
        selected.set(DataComponents.CUSTOM_DATA, namedPaper("selected").get(DataComponents.CUSTOM_DATA));
        var exact = filter(FLUID, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:water")),
                selected.getComponentsPatch());
        var preferred = edge(0, 1, FLUID, exact, true);
        var fallback = edge(1, 2, FLUID, EdgeFilter.NONE, true);
        var graph = DagGraphCodec.decode(DagGraphCodec.encode(graph(FLUID, preferred, fallback)), RegistryAccess.EMPTY);
        assertTrue(graph.routesTo(preferred, selected.copyWithAmount(250), null));
        assertFalse(graph.routesTo(preferred, new FluidStack(Fluids.WATER, 15), null));
        selected.set(DataComponents.DAMAGE, 3);
        assertTrue(graph.routesTo(fallback, selected, null));
    }

    @Test
    void rejectsUnknownSelectorsEnergyAndOversizedExactPatch() {
        for (String selector : List.of("#autoui:missing", "autoui:missing")) {
            assertThrows(IllegalArgumentException.class, () -> filter(ITEM,
                    new Selection(ALLOWLIST, IGNORE_COMPONENTS, List.of(selector)), DataComponentPatch.EMPTY));
        }
        var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper"));
        var patch = namedPaper("valid").getComponentsPatch();
        assertThrows(IllegalArgumentException.class, () -> filter(ENERGY, selection, patch));
        assertThrows(IllegalArgumentException.class, () -> filter(ITEM, selection,
                namedPaper("x".repeat(4096)).getComponentsPatch()));
        assertThrows(IllegalArgumentException.class, () -> EdgeFilter.decode(ITEM, selection, "AQ==", RegistryAccess.EMPTY));
        var valid = filter(ITEM, selection, patch);
        assertThrows(IllegalArgumentException.class, () -> edge(0, 1, ENERGY, valid, true));
    }

    @Test
    void exactPatchRejectsExcessDepthEvenBelowTheByteLimit() throws IOException {
        var root = new CompoundTag();
        var nested = new CompoundTag();
        root.put("minecraft:custom_data", nested);
        for (int i = 0; i < 20; i++) {
            var leaf = new CompoundTag();
            nested.put("n", leaf);
            nested = leaf;
        }
        var bytes = new ByteArrayOutputStream();
        NbtIo.write(root, new DataOutputStream(bytes));
        assertTrue(bytes.size() < EdgeFilter.MAX_PATCH_BYTES);
        var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper"));
        var encoded = Base64.getEncoder().encodeToString(bytes.toByteArray());
        assertThrows(IllegalArgumentException.class, () -> EdgeFilter.decode(ITEM, selection, encoded, RegistryAccess.EMPTY));
    }

    private static ItemStack namedPaper(String value) {
        var data = new CompoundTag();
        data.putString("name", value);
        var stack = new ItemStack(Items.PAPER);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
        return stack;
    }

    private static EdgeFilter filter(MediaType media, Selection selection, DataComponentPatch patch) {
        return EdgeFilter.create(media, selection, patch, RegistryAccess.EMPTY);
    }

    private static DagGraph.Edge edge(int id, int to, MediaType media, EdgeFilter filter, boolean enabled) {
        return new DagGraph.Edge(id, 0, to, List.of(), enabled, -1, media, 2, 3,
                EdgeRole.NORMAL, 0, ThresholdRule.NONE, filter);
    }

    private static DagGraph graph(MediaType media, DagGraph.Edge left, DagGraph.Edge right) {
        return new DagGraph(List.of(0, 1, 2), List.of(left, right), List.of(new DagGraph.Port(0, media, 2),
                new DagGraph.Port(1, media, 3), new DagGraph.Port(2, media, 3)));
    }
}
