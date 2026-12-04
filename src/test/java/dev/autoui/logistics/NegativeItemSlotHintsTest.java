package dev.autoui.logistics;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NegativeItemSlotHintsTest {
    @BeforeAll
    static void bootstrap() {
        ItemHandlerAcceptanceTest.bootstrapItems();
    }

    @Test
    void onlyLargeNegativelyFilteredKnownCapabilitiesCanUseHints() {
        var generation = new Object();
        var large = new ItemStackHandler(144);
        var wrapped = new ItemStackHandler(144) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                return new ItemStack(Items.PAPER);
            }
        };
        assertTrue(NegativeItemSlotHints.eligible(large, 144, true, generation));
        assertFalse(NegativeItemSlotHints.eligible(new ItemStackHandler(27), 27, true, generation));
        assertFalse(NegativeItemSlotHints.eligible(large, 144, false, generation));
        assertFalse(NegativeItemSlotHints.eligible(large, 144, true, null));
        assertFalse(NegativeItemSlotHints.eligible(wrapped, 144, true, generation),
                "an empty or similar visible stack proves nothing for a wrapper");
    }

    @Test
    void onlyAnObservedRejectionWithExactLiveComponentsIsSkipped() {
        var generation = new Object();
        var hints = new NegativeItemSlotHints();
        var otherEdge = new NegativeItemSlotHints();
        var source = new ItemStackHandler(144);
        source.setStackInSlot(0, namedPaper("Aa"));
        assertFalse(hints.skip(0, source, 10, generation));
        hints.rememberRejected(0, source, source.extractItem(0, 1, true));
        assertTrue(hints.skip(0, source, 11, generation));
        assertFalse(otherEdge.skip(0, source, 11, generation), "a competing branch has not rejected this item");

        source.getStackInSlot(0).setCount(2);
        assertTrue(hints.skip(0, source, 12, generation), "stock count is not item identity");
        source.getStackInSlot(0).set(DataComponents.CUSTOM_NAME, Component.literal("BB"));
        assertFalse(hints.skip(0, source, 13, generation), "equal-hash names still differ exactly");
        source.setStackInSlot(0, ItemStack.EMPTY);
        assertFalse(hints.skip(0, source, 14, generation), "empty observations are never sticky");
    }

    @Test
    void simulatedRejectCannotPoisonTheLiveVariant() {
        var source = new ItemStackHandler(144);
        source.setStackInSlot(0, namedPaper("accepted"));
        var generation = new Object();
        var hints = new NegativeItemSlotHints();
        assertFalse(hints.skip(0, source, 10, generation));
        hints.rememberRejected(0, source, namedPaper("rejected"));
        assertFalse(hints.skip(0, source, 11, generation));
    }

    @Test
    void tagReloadRebindAndPeriodicAuditRestoreLiveSimulation() {
        var source = new ItemStackHandler(144);
        source.setStackInSlot(0, namedPaper("negative"));
        var generation = new Object();
        var hints = new NegativeItemSlotHints();
        assertFalse(hints.skip(0, source, 10, generation));
        hints.rememberRejected(0, source, source.extractItem(0, 1, true));
        assertTrue(hints.skip(0, source, 11, generation));
        NegativeItemSlotHints.invalidateTags();
        assertFalse(hints.skip(0, source, 12, generation), "the same sample can route differently after tag reload");

        hints.rememberRejected(0, source, source.extractItem(0, 1, true));
        generation = new Object();
        assertFalse(hints.skip(0, source, 13, generation), "a different generation has no rejected evidence");
        hints.rememberRejected(0, source, source.extractItem(0, 1, true));
        assertTrue(hints.skip(0, source, 14, generation));
        assertFalse(hints.skip(0, source, 200, generation), "bounded time reopens the slot for actual simulation");
    }

    private static ItemStack namedPaper(String name) {
        var stack = new ItemStack(Items.PAPER);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }
}
