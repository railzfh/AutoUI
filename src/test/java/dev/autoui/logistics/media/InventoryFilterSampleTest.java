package dev.autoui.logistics.media;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class InventoryFilterSampleTest {
    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void exactCaptureRejectsMovedOrChangedSampleButDoesNotDependOnStackCount() {
        var named = Items.PAPER.getDefaultInstance();
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Original"));
        var selection = InventoryFilterSample.samples(ITEM, named).getFirst();
        var reference = selection.reference(11, RegistryAccess.EMPTY);

        assertTrue(reference.resolve(ITEM, slot -> slot == 12 ? named : ItemStack.EMPTY, RegistryAccess.EMPTY).isEmpty());

        var changed = named.copy();
        changed.set(DataComponents.CUSTOM_NAME, Component.literal("Other"));
        assertTrue(reference.resolve(ITEM, slot -> changed, RegistryAccess.EMPTY).isEmpty());

        var differentItem = Items.STICK.getDefaultInstance();
        differentItem.set(DataComponents.CUSTOM_NAME, Component.literal("Original"));
        assertTrue(reference.resolve(ITEM, slot -> differentItem, RegistryAccess.EMPTY).isEmpty());

        var morePaper = named.copyWithCount(13);
        var patch = reference.resolve(ITEM, slot -> slot == 11 ? morePaper : ItemStack.EMPTY, RegistryAccess.EMPTY)
                .orElseThrow();
        assertEquals(Component.literal("Original"), patch.get(DataComponents.CUSTOM_NAME).orElseThrow());
        assertEquals(13, morePaper.getCount());
    }
}
