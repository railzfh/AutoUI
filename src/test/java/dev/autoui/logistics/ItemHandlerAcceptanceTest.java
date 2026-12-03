package dev.autoui.logistics;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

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
        assertEquals("rejected", transfer(source, target).state);
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertTrue(target.getStackInSlot(0).isEmpty());
    }

    @Test
    void occupiedSidedSlotIsBlockedEvenIfTheOfferWouldNotProcess() {
        var source = cobblestoneSource();
        var target = recipePort(1);
        target.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
        assertEquals("blocked", transfer(source, target).state);
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(64, target.getStackInSlot(0).getCount());
    }

    @Test
    void aLaterReceptiveSlotTakesPartOfTheOffer() {
        var source = cobblestoneSource();
        var target = recipePort(2);
        var result = transfer(source, target);
        assertEquals("running", result.state);
        assertEquals(3, result.moved);
        assertTrue(target.getStackInSlot(0).isEmpty());
        assertEquals(3, target.getStackInSlot(1).getCount());
        assertEquals(5, source.getStackInSlot(0).getCount());
    }

    @Test
    void aZeroLimitSlotRemainsBlockedWithoutExtraction() {
        var source = cobblestoneSource();
        var disabled = new ItemStackHandler(1) {
            @Override public int getSlotLimit(int slot) { return 0; }
        };
        assertEquals("blocked", transfer(source, disabled).state);
        assertEquals(8, source.getStackInSlot(0).getCount());
    }

    @Test
    void aShortWriteIsDeliveredBeforeAnyNewExtractionAndConservesItems() {
        var source = new ItemStackHandler(1);
        source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 16));
        var target = new ItemStackHandler(1) {
            boolean shortWrite = true;

            @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (simulate || !shortWrite) return super.insertItem(slot, stack, simulate);
                shortWrite = false;
                super.insertItem(slot, stack.copyWithCount(2), false);
                return stack.copyWithCount(stack.getCount() - 2);
            }
        };
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        step(data, transit, source, target, 8);
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(2, target.getStackInSlot(0).getCount());
        assertEquals(6, transit.pending.getCount());
        assertTrue(data.isDirty());
        step(data, transit, source, target, 8);
        assertEquals(6, transit.moved);
        assertTrue(transit.pending.isEmpty());
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(8, target.getStackInSlot(0).getCount());
    }

    @Test
    void refillingAnEarlySlotDoesNotStarveLaterSlotsOnTheSameEdge() {
        var source = new ItemStackHandler(10);
        var target = new ItemStackHandler(2);
        source.setStackInSlot(8, new ItemStack(Items.GOLD_INGOT, 8));
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        for (int turn = 0; turn < 4; turn++) {
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            step(data, transit, source, target, 8);
            assertTrue(transit.moved <= 8);
        }
        assertTrue(source.getStackInSlot(8).isEmpty());
        assertEquals(8, target.getStackInSlot(1).getCount());
        assertTrue(target.getStackInSlot(1).is(Items.GOLD_INGOT));
    }

    @Test
    void ironThroughputDoesNotHideTheNinthTargetSlotFromGold() {
        var source = new ItemStackHandler(2);
        source.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT));
        var target = new ItemStackHandler(9) {
            @Override public boolean isItemValid(int slot, ItemStack stack) {
                return stack.is(slot == 8 ? Items.GOLD_INGOT : Items.IRON_INGOT);
            }
        };
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        for (int turn = 0; turn < 4; turn++) {
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            step(data, transit, source, target, 8);
            assertEquals(8, transit.moved, "the front still fills the turn budget while the target window rotates");
        }
        assertTrue(target.getStackInSlot(8).is(Items.GOLD_INGOT), "gold must reach its only compatible slot within four turns");
        assertTrue(source.getStackInSlot(1).isEmpty());
        assertEquals(31, IntStream.range(0, 8).map(slot -> target.getStackInSlot(slot).getCount()).sum());
        assertTrue(transit.pending.isEmpty());
    }

    @Test
    void oneItemFromTheLaterSlotLeavesSevenForTheRefilledFrontSlot() {
        var source = new ItemStackHandler(2);
        var target = new ItemStackHandler(2);
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        for (int turn = 0; turn < 2; turn++) {
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            source.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT));
            step(data, transit, source, target, 8);
            assertEquals(8, transit.moved, "a one-item success must not end a turn with seven items left");
        }
        assertTrue(target.getStackInSlot(0).is(Items.IRON_INGOT));
        assertEquals(15, target.getStackInSlot(0).getCount());
        assertTrue(target.getStackInSlot(1).is(Items.GOLD_INGOT));
        assertEquals(1, target.getStackInSlot(1).getCount());
        assertEquals(1, source.getStackInSlot(0).getCount());
        assertTrue(transit.pending.isEmpty());
    }

    @Test
    void independentWindowsReachLatePairsWithoutDroppingTheProductiveFront() {
        var sourceProbes = new HashSet<Integer>();
        var targetProbes = new HashSet<Integer>();
        var source = new ItemStackHandler(17) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                sourceProbes.add(slot);
                return super.extractItem(slot, amount, simulate);
            }
        };
        source.setStackInSlot(14, new ItemStack(Items.GOLD_INGOT, 8));
        var target = new ItemStackHandler(17) {
            @Override public boolean isItemValid(int slot, ItemStack stack) {
                targetProbes.add(slot);
                return slot == 0 && stack.is(Items.IRON_INGOT) || slot == 9 && stack.is(Items.GOLD_INGOT);
            }
        };
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        for (int turn = 0; turn < 9; turn++) {
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            target.setStackInSlot(0, ItemStack.EMPTY);
            sourceProbes.clear();
            targetProbes.clear();
            step(data, transit, source, target, 8);
            assertTrue(sourceProbes.size() <= 8, "one turn inspected more than eight distinct source slots");
            assertTrue(targetProbes.size() <= 8, "one turn inspected more than eight distinct target slots");
            assertEquals(8, transit.moved, "exploration keeps the productive front pair available");
        }
        assertEquals(8, target.getStackInSlot(9).getCount(), "late source and target windows must meet despite a productive front");
    }

    @Test
    void boundedSlotWindowsEventuallyReachLateSourceAndTargetSlots() {
        var source = new ItemStackHandler(32);
        source.setStackInSlot(23, new ItemStack(Items.IRON_INGOT, 16));
        var target = new ItemStackHandler(32) {
            @Override public boolean isItemValid(int slot, ItemStack stack) { return slot == 31; }
        };
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        step(data, transit, source, target, 8);
        assertEquals(0, transit.moved, "the first step may not scan all 32 source slots");
        for (int turn = 0; turn < 8 && transit.moved == 0; turn++) step(data, transit, source, target, 8);
        assertEquals(8, target.getStackInSlot(31).getCount());
        assertEquals(8, source.getStackInSlot(23).getCount());
    }

    @Test
    void anEmptySourceAndALaterValidOfferAreDistinguishedFromRejection() {
        var source = new ItemStackHandler(2);
        var target = new ItemStackHandler(1);
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        step(data, transit, source, target, 8);
        assertEquals("empty", transit.state);
        source.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 8));
        source.setStackInSlot(1, new ItemStack(Items.RAW_IRON, 16));
        DagItemExecution.transfer(data, transit, source, target, stack -> true, stack -> stack.is(Items.RAW_IRON), 8);
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(8, source.getStackInSlot(1).getCount());
        assertEquals(8, target.getStackInSlot(0).getCount());
    }

    private static DagLineState.Transit transfer(IItemHandler from, IItemHandler to) {
        var transit = new DagLineState.Transit();
        step(new LiveLineData(), transit, from, to, 4);
        return transit;
    }

    private static void step(LiveLineData data, DagLineState.Transit transit, IItemHandler from, IItemHandler to, int budget) {
        DagItemExecution.transfer(data, transit, from, to, stack -> true, stack -> true, budget);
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
