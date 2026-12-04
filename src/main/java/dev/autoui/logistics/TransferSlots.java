package dev.autoui.logistics;

import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.media.FluidTransfer;
import dev.autoui.logistics.media.MediaCommitAccess.Deferred;
import dev.autoui.logistics.model.Status;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.items.IItemHandler;

/** A bounded range of slot indices with room for one productive slot outside it. */
record TransferSlots(int start, int width, int extra) {
    static final int PER_STEP = 8;

    record HintScope(long tick, Object generation) {}

    static TransferSlots contiguous(int slots, int start) {
        return new TransferSlots(start, Math.min(PER_STEP, slots - start), -1);
    }

    private static int scanWidth(int slots, int start) {
        return Math.min(slots > PER_STEP ? PER_STEP - 1 : PER_STEP, slots - start);
    }

    private static TransferSlots scanning(int slots, int start, int productive) {
        int width = scanWidth(slots, start);
        int end = start + width;
        int extra = productive >= 0 && (productive < start || productive >= end) ? productive : end < slots ? end : -1;
        return new TransferSlots(start, width, extra);
    }

    int size() { return width + (extra < 0 ? 0 : 1); }

    int sourceSlot(int attempt, int offset) {
        return attempt < width ? start + (offset + attempt) % width : extra;
    }

    int targetSlot(int attempt) {
        if (extra >= 0 && extra < start) return attempt == 0 ? extra : start + attempt - 1;
        return attempt < width ? start + attempt : extra;
    }

    static final class ProbeCursor {
        int next;
        boolean valid;
        private ItemStack variant = ItemStack.EMPTY;

        void begin(ItemStack stack) {
            if (ItemStack.isSameItemSameComponents(variant, stack)) return;
            reset();
            variant = stack.copyWithCount(1);
        }

        void reset() {
            next = 0;
            valid = false;
            variant = ItemStack.EMPTY;
        }
    }

    static final class TargetCursor {
        private int deliverySlots = -1;
        private Cursor primary;
        private Cursor[] members;
        int deliveryStart;
        final ProbeCursor deliveryProbe = new ProbeCursor();

        Cursor pair(int sourceMember) {
            if (sourceMember == 0) {
                if (primary == null) primary = new Cursor();
                return primary;
            }
            if (members == null) members = new Cursor[ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE];
            if (members[sourceMember] == null) members[sourceMember] = new Cursor();
            return members[sourceMember];
        }

        void prepareDelivery(int count) {
            if (deliverySlots == count) return;
            deliverySlots = count;
            deliveryStart = 0;
            deliveryProbe.reset();
        }
    }

    /** Scan progress for one bound pair, reset by shape changes rather than wrapper identity. */
    static final class Cursor {
        private int sourceSlots = -1;
        private int sourceStart, sourceOffset, productiveSource = -1;
        private int targetSlots = -1, targetStart, productiveTarget = -1;
        private int probeSource = -1;
        private ProbeCursor receiver;
        private boolean retry, restartSource;
        private Status outcome = Status.EMPTY, rangeOutcome = Status.EMPTY;
        private FluidTransfer.TargetCursor<FluidStack> fluid;
        private NegativeItemSlotHints negativeHints;

        FluidTransfer.TargetCursor<FluidStack> fluid() {
            if (fluid == null) fluid = new FluidTransfer.TargetCursor<>();
            return fluid;
        }

        void prepareSource(int sources) {
            if (sources == sourceSlots) return;
            sourceSlots = sources;
            negativeHints = null;
            productiveSource = -1;
            resetSearch();
        }

        void prepareHints(IItemHandler source, int slots, HintScope hint) {
            if (hint == null || !NegativeItemSlotHints.eligible(source, slots, true, hint.generation())) {
                negativeHints = null;
            } else if (negativeHints == null) {
                negativeHints = new NegativeItemSlotHints();
            }
        }

        boolean skipRejected(int slot, IItemHandler source, HintScope hint) {
            if (negativeHints == null) return false;
            try {
                return negativeHints.skip(slot, source, hint.tick(), hint.generation());
            } catch (Deferred deferred) {
                throw deferred;
            } catch (RuntimeException unusableHint) {
                negativeHints = null;
                return false;
            }
        }

        void rememberRejected(int slot, IItemHandler source, ItemStack offer) {
            if (negativeHints == null) return;
            try {
                negativeHints.rememberRejected(slot, source, offer);
            } catch (Deferred deferred) {
                throw deferred;
            } catch (RuntimeException unusableHint) {
                negativeHints = null;
            }
        }

        void prepareTarget(int targets) {
            if (targetSlots == targets) return;
            restartSource = targetSlots >= 0;
            targetSlots = targets;
            productiveTarget = -1;
            targetStart = 0;
            retry = false;
            clearProbe();
        }

        ProbeCursor receiver(int source) {
            if (receiver == null) receiver = new ProbeCursor();
            if (probeSource != source) receiver.reset();
            probeSource = source;
            return receiver;
        }

        void clearProbe() {
            probeSource = -1;
            if (receiver != null) receiver.reset();
        }

        TransferSlots sources() { return scanning(sourceSlots, sourceStart, productiveSource); }
        TransferSlots targets() { return scanning(targetSlots, targetStart, productiveTarget); }
        int sourceOffset() { return sourceOffset; }
        int productiveSource() { return productiveSource; }

        void remember(int source, int target) {
            productiveSource = source;
            productiveTarget = target;
        }

        Status advance(int inspected, boolean probedTarget, boolean retryTarget, Status status) {
            if (restartSource) {
                // Earlier source ranges were observed against a different receiver shape.
                resetSearch();
                return searching(status);
            }
            if (status == Status.MOVED || status == Status.UNAVAILABLE) outcome = rangeOutcome = Status.EMPTY;

            // The next turn starts at the first unprobed source in this range. Older or pinned
            // slots may spend leftovers, but cannot prevent this prefix from advancing.
            int width = scanWidth(sourceSlots, sourceStart);
            if (targetStart != 0 && sourceOffset == 0 && !probedTarget) rangeOutcome = Status.EMPTY;
            rangeOutcome = merge(rangeOutcome, status);
            retry |= retryTarget;
            sourceOffset += inspected;
            if (sourceOffset < width) return searching(status);

            clearProbe();
            sourceOffset = 0;
            int nextTarget = retry ? targetStart + scanWidth(targetSlots, targetStart) : targetSlots;
            retry = false;
            if (nextTarget < targetSlots) {
                targetStart = nextTarget;
                return searching(status);
            }
            targetStart = 0;
            outcome = merge(outcome, rangeOutcome);
            rangeOutcome = Status.EMPTY;
            sourceStart += width;
            if (sourceStart < sourceSlots) return searching(status);
            sourceStart = 0;
            var completed = outcome;
            outcome = Status.EMPTY;
            return status == Status.MOVED || status == Status.UNAVAILABLE ? status : completed;
        }

        private void resetSearch() {
            sourceStart = sourceOffset = targetStart = 0;
            outcome = rangeOutcome = Status.EMPTY;
            retry = restartSource = false;
            clearProbe();
        }

        private static Status merge(Status observed, Status candidate) {
            return candidate == Status.BLOCKED || candidate == Status.REJECTED && observed != Status.BLOCKED
                    ? candidate : observed;
        }

        private static Status searching(Status status) {
            return status == Status.MOVED || status == Status.UNAVAILABLE ? status : Status.SEARCHING;
        }
    }
}
