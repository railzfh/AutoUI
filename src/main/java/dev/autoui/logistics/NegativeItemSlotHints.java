package dev.autoui.logistics;

import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.Arrays;

/** Small, per-route memo of verified rejects, never a source of extractable offers. */
final class NegativeItemSlotHints {
    private static final int MIN_SLOTS = 64, VARIANTS = 16, AUDIT_TICKS = 160;
    private static volatile Object tags = new Object();

    private Object capability, tagEpoch;
    private long lastTick, lastAudit;
    private Rejection[] rejects;

    static boolean eligible(IItemHandler source, int slots, boolean negativeFilter, Object capabilityGeneration) {
        // Subclasses/sided wrappers can extract a different variant than the visible stack.
        return negativeFilter && slots >= MIN_SLOTS && capabilityGeneration != null && plain(source);
    }

    static void invalidateTags() { tags = new Object(); }

    boolean skip(int slot, IItemHandler source, long tick, Object capabilityGeneration) {
        if (capabilityGeneration == null || !plain(source)) return false;
        var currentTags = tags;
        if (capability != capabilityGeneration || tagEpoch != currentTags || tick < lastTick
                || tick - lastAudit >= AUDIT_TICKS) {
            capability = capabilityGeneration;
            tagEpoch = currentTags;
            lastAudit = tick;
            if (rejects != null) Arrays.fill(rejects, null);
        }
        lastTick = tick;
        if (rejects == null) return false;
        var live = source.getStackInSlot(slot);
        if (live.isEmpty()) return false;
        var memo = rejects[index(live.getItem())];
        return memo != null && memo.item() == live.getItem() && memo.patch().equals(live.getComponentsPatch());
    }

    /** Called only for a nonempty simulated offer rejected by this exact graph route. */
    void rememberRejected(int slot, IItemHandler source, ItemStack offer) {
        if (capability == null || tagEpoch != tags || offer.isEmpty() || !plain(source)) return;
        var live = source.getStackInSlot(slot);
        if (live.isEmpty() || live.getItem() != offer.getItem()) return;
        var patch = offer.getComponentsPatch();
        if (!patch.equals(live.getComponentsPatch())) return;

        if (rejects == null) rejects = new Rejection[VARIANTS];
        var item = offer.getItem();
        int index = index(item);
        var memo = rejects[index];
        if (memo == null || memo.item() != item || !memo.patch().equals(patch)) rejects[index] = new Rejection(item, patch);
    }

    private static boolean plain(IItemHandler source) {
        var raw = DagEndpointWork.raw(source);
        return raw != null && raw.getClass() == ItemStackHandler.class;
    }

    private static int index(Item item) { return System.identityHashCode(item) & (VARIANTS - 1); }

    private record Rejection(Item item, DataComponentPatch patch) {}
}
