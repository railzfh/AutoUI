package dev.autoui.logistics;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ItemHandlerAcceptanceTest {
    @BeforeAll
    static void bootstrapItems() {
        // Vanilla registries are enough for a handler fixture; no mod discovery is needed.
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptySidedSlotRejectsAnUnprocessableItemWithoutExtractingIt() {
        var source = cobblestoneSource();
        var target = recipePort(1);
        assertEquals(ItemTransfer.Status.REJECTED, transfer(source, target).status());
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertTrue(target.getStackInSlot(0).isEmpty());
    }

    @Test
    void occupiedSidedSlotIsBlockedEvenIfTheOfferWouldNotProcess() {
        var source = cobblestoneSource();
        var target = recipePort(1);
        target.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
        assertEquals(ItemTransfer.Status.BLOCKED, transfer(source, target).status());
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(64, target.getStackInSlot(0).getCount());
    }

    @Test
    void aLaterReceptiveSlotTakesPartOfTheOffer() {
        var source = cobblestoneSource();
        var target = recipePort(2);
        var result = transfer(source, target);
        assertEquals(ItemTransfer.Status.MOVED, result.status());
        assertEquals(3, result.moved());
        assertTrue(target.getStackInSlot(0).isEmpty());
        assertEquals(3, target.getStackInSlot(1).getCount());
        assertEquals(5, source.getStackInSlot(0).getCount());
    }

    @Test
    void handlersWithoutUsableCapacityRemainBlocked() {
        var source = cobblestoneSource();
        var disabled = new ItemStackHandler(1) {
            @Override public int getSlotLimit(int slot) { return 0; }
        };
        assertEquals(ItemTransfer.Status.BLOCKED, transfer(source, disabled).status());
        assertEquals(ItemTransfer.Status.BLOCKED, transfer(source, new ItemStackHandler(0)).status());
        assertFalse(LiveLineService.accepts(disabled, ItemStack.EMPTY));
        assertEquals(8, source.getStackInSlot(0).getCount());
    }

    private static ItemTransfer.Result<ItemStack> transfer(IItemHandler from, IItemHandler to) {
        return ItemTransfer.step(from.getSlots(), from::extractItem,
                (stack, simulate) -> ItemHandlerHelper.insertItemStacked(to, stack.copy(), simulate),
                stack -> LiveLineService.accepts(to, stack), ItemStack::getCount, ItemStack.EMPTY, 4);
    }

    private static ItemStackHandler cobblestoneSource() {
        var from = new ItemStackHandler(1);
        from.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 8));
        return from;
    }

    private static ItemStackHandler recipePort(int slots) {
        return new ItemStackHandler(slots) {
            @Override public int getSlotLimit(int slot) { return slot == 1 ? 3 : super.getSlotLimit(slot); }

            // Like a sided machine proxy, isItemValid is permissive; the slot applies recipes.
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                return slot == 0 && stack.is(Items.COBBLESTONE) ? stack : super.insertItem(slot, stack, simulate);
            }
        };
    }
}
