package dev.autoui.client.dag;

import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.media.InventoryFilterSample;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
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
}
