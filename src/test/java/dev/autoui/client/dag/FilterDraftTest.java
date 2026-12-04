package dev.autoui.client.dag;

import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.media.InventoryFilterSample;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class FilterDraftTest {
    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void selectorChangesDoNotStandInForAnExactComponentSample() {
        var draft = new FilterDraft(ITEM, EdgeFilter.NONE, List.of());
        assertFalse(draft.add("paper"));
        assertTrue(draft.add("#minecraft:wool"));
        assertFalse(draft.add("#minecraft:wool"));
        draft.flipMode();
        draft.flipComponents();
        assertFalse(draft.ready());

        var paper = Items.PAPER.getDefaultInstance();
        paper.set(DataComponents.CUSTOM_NAME, Component.literal("Source"));
        var sample = InventoryFilterSample.samples(ITEM, paper).getFirst();
        var source = sample.reference(15, RegistryAccess.EMPTY);
        draft.capture(source, sample.components());
        assertTrue(draft.add("minecraft:paper"));
        assertTrue(draft.add("minecraft:stick"));
        assertTrue(draft.ready());
        assertEquals(source, draft.source());
        assertEquals(new EdgeFilter.Selection(DENYLIST, EXACT_COMPONENTS,
                List.of("#minecraft:wool", "minecraft:paper", "minecraft:stick")), draft.selection());

        draft.remove("#minecraft:wool");
        draft.remove("minecraft:paper");
        draft.remove("minecraft:stick");
        assertTrue(draft.ready());
        assertNull(draft.source());
        assertEquals(EdgeFilter.Selection.EMPTY, draft.selection());
    }

    @Test
    void vetoDraftCannotApplyWithoutAPositiveOrSwitchToDenySilently() {
        var draft = new FilterDraft(ITEM, EdgeFilter.NONE, List.of());
        assertFalse(draft.add("!@gtceu"));
        assertTrue(draft.add("#c:ores"));
        assertTrue(draft.add("!@gtceu"));
        draft.flipMode();
        assertEquals(ALLOWLIST, draft.mode());
        assertTrue(draft.ready());

        draft.remove("#c:ores");
        assertFalse(draft.ready());
        assertTrue(draft.add("@minecraft"));
        assertTrue(draft.ready());
        assertEquals(List.of("!@gtceu", "@minecraft"), draft.selection().selectors());
        draft.remove("!@gtceu");
        draft.flipMode();
        assertEquals(DENYLIST, draft.mode());
        assertFalse(draft.add("!@gtceu"));
    }

    @Test
    void inventoryNamespaceShortcutRetainsExactSampleAndDoesNotTouchTheStack() {
        var draft = new FilterDraft(ITEM, EdgeFilter.NONE, List.of());
        draft.flipMode();
        draft.flipComponents();
        var paper = new ItemStack(Items.PAPER, 13);
        paper.set(DataComponents.CUSTOM_NAME, Component.literal("Sample"));
        var sample = InventoryFilterSample.samples(ITEM, paper).getFirst();

        assertNull(draft.addSample(sample, 12, true, RegistryAccess.EMPTY));
        assertEquals(new EdgeFilter.Selection(DENYLIST, EXACT_COMPONENTS, List.of("@minecraft")), draft.selection());
        assertEquals(paper.getComponentsPatch(), draft.source().resolve(ITEM, slot -> paper, RegistryAccess.EMPTY).orElseThrow());
        assertEquals(13, paper.getCount());
    }

    @Test
    void namespaceShortcutUsesTheSelectedContentsInsteadOfTheContainer() {
        var patch = DataComponentPatch.builder().set(DataComponents.DAMAGE, 7).build();
        var fluid = new InventoryFilterSample.Sample(ResourceLocation.parse("gtceu:brine"), patch, 2, 80);
        var fluidDraft = new FilterDraft(FLUID, EdgeFilter.NONE, List.of());
        fluidDraft.flipComponents();
        assertNull(fluidDraft.addSample(fluid, 12, true, RegistryAccess.EMPTY));
        assertEquals(List.of("@gtceu"), fluidDraft.selection().selectors());
        assertEquals(2, fluidDraft.source().tank());
        assertEquals(patch, fluidDraft.preview());

        var gas = new InventoryFilterSample.Sample(ResourceLocation.parse("mekanism:hydrogen"), DataComponentPatch.EMPTY, 1, 10);
        var chemicalDraft = new FilterDraft(CHEMICAL, EdgeFilter.NONE, List.of());
        assertNull(chemicalDraft.addSample(gas, 12, true, RegistryAccess.EMPTY));
        assertEquals(List.of("@mekanism"), chemicalDraft.selection().selectors());
        assertNull(chemicalDraft.source());
    }

    @Test
    void namespaceChipCanPreviewAnAbsentOptionalModWithoutAMaterialLookup() {
        var preview = FilterMaterial.preview(null, CHEMICAL, "!@gtceu", DataComponentPatch.EMPTY, 1);
        assertEquals("!@gtceu", preview.selector());
        assertNull(preview.representative());
        assertTrue(preview.item().isEmpty());
        assertTrue(preview.fluid().isEmpty());
        assertNull(preview.chemical());
    }
}
