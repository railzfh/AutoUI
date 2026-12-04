package dev.autoui.logistics;

import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.ThresholdRule.Mode.*;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.*;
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
    void freshCapabilityWrappersDoNotRewindThePairScan() {
        var source = new SimpleContainer(16);
        var target = new SimpleContainer(16);
        source.setItem(15, new ItemStack(Items.IRON_INGOT, 8));
        for (int slot = 0; slot < 15; slot++) target.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();

        step(data, transit, new InvWrapper(source), new InvWrapper(target), 8);
        assertTrue(transit.partialScan);
        for (int turn = 0; turn < 8 && transit.moved == 0; turn++) {
            step(data, transit, new InvWrapper(source), new InvWrapper(target), 8);
        }

        assertTrue(source.getItem(15).isEmpty());
        assertTrue(ItemStack.matches(new ItemStack(Items.IRON_INGOT, 8), target.getItem(15)));
        assertTrue(transit.pending.isEmpty());
    }

    @Test
    void thousandSlotPortsReachTheTailAndBoundEveryIndexedCall() {
        var extracts = new AtomicInteger();
        var insertions = new AtomicInteger();
        var validations = new AtomicInteger();
        var source = new ItemStackHandler(4096) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                extracts.incrementAndGet();
                return super.extractItem(slot, amount, simulate);
            }
        };
        var target = new ItemStackHandler(4096) {
            @Override public boolean isItemValid(int slot, ItemStack stack) {
                validations.incrementAndGet();
                return slot == 4095;
            }
            @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                insertions.incrementAndGet();
                return super.insertItem(slot, stack, simulate);
            }
        };
        source.setStackInSlot(4095, new ItemStack(Items.COBBLESTONE, 8));
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        for (int turn = 0; turn < 1300 && transit.moved == 0; turn++) {
            extracts.set(0);
            insertions.set(0);
            validations.set(0);
            step(data, transit, source, target, 8);
            assertTrue(extracts.get() <= 16);
            assertTrue(insertions.get() <= 128);
            assertTrue(validations.get() <= 128);
            if (transit.moved == 0) assertEquals("waiting", transit.state, "unseen slots cannot prove refusal");
        }
        assertEquals(8, target.getStackInSlot(4095).getCount());
        assertTrue(source.getStackInSlot(4095).isEmpty());
        assertTrue(transit.pending.isEmpty());
    }

    @Test
    void unreadableTargetStopsTheAttemptWithoutTryingItsOtherSlots() {
        var attempts = new AtomicInteger();
        var source = new ItemStackHandler(2);
        source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
        source.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT, 8));
        var target = new ItemStackHandler(2) {
            @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (attempts.getAndIncrement() == 0) throw new IllegalStateException("Broken receiver");
                return super.insertItem(slot, stack, simulate);
            }
        };
        var result = transfer(source, target);
        assertEquals("unavailable", result.state);
        assertEquals(1, attempts.get());
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(8, source.getStackInSlot(1).getCount());
        assertTrue(target.getStackInSlot(0).isEmpty());
        assertNull(result.fault, "an unreadable simulation never spends real stock");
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
        DagItemExecution.transfer(data, transit, source, destination(transit, target, stack -> stack.is(Items.RAW_IRON)),
                stack -> true, 8, ThresholdRule.NONE, transit.target(0).pair(0));
        assertEquals(8, source.getStackInSlot(0).getCount());
        assertEquals(8, source.getStackInSlot(1).getCount());
        assertEquals(8, target.getStackInSlot(0).getCount());
    }

    @Test
    void anUnownedItemNeverOpensItsGatedDestination() {
        var transit = new DagLineState.Transit();
        var source = cobblestoneSource();
        var destination = new TestDestination() {
            @Override public IItemHandler open() { return fail("A sibling owns the offer"); }
            @Override public boolean accepts(ItemStack stack) { return fail("No destination should be open"); }
            @Override public TransferSlots.TargetCursor slots() { return fail("No destination should be open"); }
        };
        int spent = DagItemExecution.transfer(new LiveLineData(), transit, source, destination, s -> false, 8,
                new ThresholdRule(TARGET_BELOW, ABSOLUTE, 1), transit.target(0).pair(0));
        assertEquals(0, spent);
        assertEquals(8, source.getStackInSlot(0).getCount());
    }

    @Test
    void simulatedOfferThatVanishesOnExtractionIsNotEvidenceAgainstTheTarget() {
        var source = new ItemStackHandler(1) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                return simulate ? super.extractItem(slot, amount, true) : ItemStack.EMPTY;
            }
        };
        source.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 8));
        var target = new ItemStackHandler(1);
        var transit = new DagLineState.Transit();
        assertEquals(0, limitedStep(new LiveLineData(), transit, source, target, ThresholdRule.NONE));
        assertEquals(EdgeDiagnostic.State.STARVED, EdgeTelemetry.classify(transit.state, transit.moved, transit.fault != null));
        assertTrue(target.getStackInSlot(0).isEmpty());
        assertTrue(transit.pending.isEmpty());
        assertEquals(8, source.getStackInSlot(0).getCount());

        target.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
        assertEquals("blocked", transfer(source, target).state, "a real refusal still belongs to the target");
    }

    @Test
    void targetThresholdClipsHeldDeliveryWithoutConsumingOrLosingTheRemainder() {
        var transit = new DagLineState.Transit();
        transit.pending = new ItemStack(Items.COBBLESTONE, 6);
        var data = new LiveLineData();
        var source = cobblestoneSource();
        var target = new ItemStackHandler(1) {
            @Override public int getSlotLimit(int slot) { return 9; }
        };
        target.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 3));
        var rule = new ThresholdRule(TARGET_BELOW, PERCENT, 50);

        assertEquals(1, limitedStep(data, transit, source, target, rule));
        assertEquals(4, target.getStackInSlot(0).getCount());
        assertEquals(5, transit.pending.getCount());
        assertEquals(0, limitedStep(data, transit, source, target, rule));
        assertEquals("threshold_met", transit.state);
        assertNull(transit.fault);
        assertEquals(5, transit.pending.getCount());
        assertEquals(8, source.getStackInSlot(0).getCount());

        target.setStackInSlot(0, ItemStack.EMPTY);
        assertEquals(4, limitedStep(data, transit, source, target, rule));
        assertEquals(4, target.getStackInSlot(0).getCount());
        assertEquals(1, transit.pending.getCount());
    }

    @Test
    void sourceReserveCapsNewExtractionButDoesNotStrandAlreadyExtractedItems() {
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        var source = cobblestoneSource();
        var target = new ItemStackHandler(1);
        var rule = new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 6);
        assertEquals(2, limitedStep(data, transit, source, target, rule));
        assertEquals(6, source.getStackInSlot(0).getCount());
        assertEquals(2, target.getStackInSlot(0).getCount());

        transit.pending = new ItemStack(Items.COBBLESTONE, 3);
        assertEquals(3, limitedStep(data, transit, source, target, rule));
        assertEquals(5, target.getStackInSlot(0).getCount());
        assertTrue(transit.pending.isEmpty());
        assertEquals(0, limitedStep(data, transit, source, target, rule));
        assertEquals("threshold_met", transit.state);
        assertEquals(6, source.getStackInSlot(0).getCount());
    }

    @Test
    void itemTargetThresholdUsesAllVisibleSlotsWithoutScanningUnboundedHandlers() {
        var transit = new DagLineState.Transit();
        var data = new LiveLineData();
        var source = cobblestoneSource();
        var target = new ItemStackHandler(9);
        target.setStackInSlot(8, new ItemStack(Items.OAK_LOG, 7));
        var rule = new ThresholdRule(TARGET_BELOW, ABSOLUTE, 9);
        assertEquals(2, limitedStep(data, transit, source, target, rule));
        assertEquals(2, target.getStackInSlot(0).getCount());
        assertEquals(6, source.getStackInSlot(0).getCount());

        var unbounded = new ItemStackHandler(1000) {
            @Override public ItemStack getStackInSlot(int slot) { return fail("Cannot exactly sample this port"); }
        };
        assertEquals(0, limitedStep(data, transit, source, unbounded, rule));
        assertEquals("unavailable", transit.state);
        assertEquals(6, source.getStackInSlot(0).getCount());
    }

    private static DagLineState.Transit transfer(IItemHandler from, IItemHandler to) {
        var transit = new DagLineState.Transit();
        step(new LiveLineData(), transit, from, to, 4);
        return transit;
    }

    @Test
    void overreportedExtractionDoesNotMintARecoverableStack() {
        var from = new ItemStackHandler(1) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                var debited = super.extractItem(slot, amount, simulate);
                return simulate ? debited : debited.copyWithCount(debited.getCount() + 3);
            }
        };
        from.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 10));
        var to = new ItemStackHandler();
        var transit = transfer(from, to);
        assertEquals(6, from.getStackInSlot(0).getCount());
        assertTrue(to.getStackInSlot(0).isEmpty() && transit.pending.isEmpty());
        assertEquals("lost", transit.fault);
        assertEquals(4, transit.lost);
    }

    private static void step(LiveLineData data, DagLineState.Transit transit, IItemHandler from, IItemHandler to, int budget) {
        transfer(data, transit, from, to, budget, ThresholdRule.NONE);
    }

    private static int limitedStep(LiveLineData data, DagLineState.Transit transit, IItemHandler from, IItemHandler to,
                                   ThresholdRule rule) {
        return transfer(data, transit, from, to, 8, rule);
    }

    private static int transfer(LiveLineData data, DagLineState.Transit transit, IItemHandler from, IItemHandler to,
                                int budget, ThresholdRule rule) {
        var destination = destination(transit, to, stack -> true);
        return transit.pending.isEmpty()
                ? DagItemExecution.transfer(data, transit, from, destination, stack -> true, budget, rule, transit.target(0).pair(0))
                : DagItemExecution.deliverPending(data, transit, destination, budget, rule);
    }

    private interface TestDestination extends DagItemExecution.Destination {
        @Override default void accessing(boolean source) {}
        @Override default void failed() {}
    }

    private static DagItemExecution.Destination destination(DagLineState.Transit transit, IItemHandler handler,
                                                             Predicate<ItemStack> accept) {
        return new TestDestination() {
            @Override public IItemHandler open() { return handler; }
            @Override public boolean accepts(ItemStack stack) { return accept.test(stack); }
            @Override public TransferSlots.TargetCursor slots() { return transit.target(0); }
        };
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
