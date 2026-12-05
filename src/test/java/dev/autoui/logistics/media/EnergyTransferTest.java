package dev.autoui.logistics.media;

import dev.autoui.logistics.dag.ThresholdRule;
import net.neoforged.neoforge.energy.EnergyStorage;
import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.dag.ThresholdRule.Mode.*;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.*;
import static dev.autoui.logistics.media.MediaTransferStatus.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class EnergyTransferTest {
    @Test
    void sendsOnlyTheBudgetToAReadyTarget() {
        var source = new Battery(7000, 7000);
        var target = new Battery(7, 5000);

        assertEquals(new EnergyTransfer.Result(MOVED, 4096, 0, 0), transfer(source, target, 4096));
        assertEquals(2904, source.stored);
        assertEquals(4103, target.stored);
    }

    @Test
    void extractsOnlyTheCapacityTheTargetSimulated() {
        var source = new Battery(900, 900);
        var target = new Battery(90, 100);

        assertEquals(new EnergyTransfer.Result(MOVED, 10, 0, 0), transfer(source, target, 500));
        assertEquals(890, source.stored);
        assertEquals(100, target.stored);
    }

    @Test
    void percentTargetIsResampledAndNeverOverfillsItsFloor() {
        var source = new EnergyStorage(100, 100, 100, 61);
        var target = new EnergyStorage(99, 99, 99, 45);
        var rule = new ThresholdRule(TARGET_BELOW, PERCENT, 50);

        assertEquals(new EnergyTransfer.Result(MOVED, 4, 0, 0), MediaCapabilityAdapter.transferEnergy(source, target, 20, rule));
        assertEquals(49, target.getEnergyStored());
        assertEquals(new EnergyTransfer.Result(THRESHOLD_MET, 0, 0, 0),
                MediaCapabilityAdapter.transferEnergy(source, target, 20, rule));
        assertEquals(57, source.getEnergyStored());
        target.extractEnergy(2, false);
        assertEquals(new EnergyTransfer.Result(MOVED, 2, 0, 0), MediaCapabilityAdapter.transferEnergy(source, target, 20, rule));
        assertEquals(49, target.getEnergyStored());
        assertEquals(55, source.getEnergyStored());
    }

    @Test
    void anAbsoluteReserveDoesNotReadOrGuessUnknownEnergyCapacity() {
        var source = new EnergyStorage(100, 100, 100, 60) {
            @Override public int getMaxEnergyStored() { return fail("Absolute stock is independent of capacity"); }
        };
        var target = new EnergyStorage(100);
        var rule = new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 57);
        assertEquals(new EnergyTransfer.Result(MOVED, 3, 0, 0), MediaCapabilityAdapter.transferEnergy(source, target, 20, rule));
        assertEquals(57, source.getEnergyStored());
        assertEquals(3, target.getEnergyStored());
    }

    @Test
    void emptySourceDoesNotProbeTheTarget() {
        var source = new Battery(0, 100);

        assertEquals(new EnergyTransfer.Result(EMPTY, 0, 0, 0), EnergyTransfer.step(
                100, true, true, source::extract, (amount, simulate) -> fail("Target was probed"), source::receive));
    }

    @Test
    void fullTargetDoesNotTriggerExtraction() {
        var source = new Battery(80, 100);
        var target = new Battery(100, 100);

        assertEquals(new EnergyTransfer.Result(BLOCKED, 0, 0, 0), transfer(source, target, 100));
        assertEquals(80, source.stored);
    }

    @Test
    void zeroOrNegativeBudgetDoesNotCallStorage() {
        for (int budget : new int[]{0, -1}) {
            assertStopped(EMPTY, budget, true, true);
        }
    }

    @Test
    void nonExtractingSourceIsUnavailable() {
        assertStopped(UNAVAILABLE, 100, false, true);
    }

    @Test
    void nonReceivingTargetIsBlockedOnlyWhenThereIsASourceOffer() {
        for (int offered : new int[] {0, 40}) {
            var status = offered == 0 ? EMPTY : BLOCKED;
            assertEquals(new EnergyTransfer.Result(status, 0, 0, 0), EnergyTransfer.step(
                    100, true, false, (amount, simulate) -> simulate ? offered : fail("No actual extraction is safe"),
                    (amount, simulate) -> fail("Nonreceiving target was written"),
                    (amount, simulate) -> fail("There is nothing to refund")));
        }
    }

    @Test
    void emptyActualExtractionDoesNotWriteToTarget() {
        var target = new Battery(0, 100);

        assertEquals(new EnergyTransfer.Result(EMPTY, 0, 0, 0), EnergyTransfer.step(
                100, true, true, (amount, simulate) -> simulate ? amount : 0, target::receive,
                (amount, simulate) -> fail("Nothing was extracted")));
        assertEquals(0, target.stored);
    }

    @Test
    void refundsTheDifferenceWhenActualAcceptanceIsShort() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);
        target.actualReceiveLimit = 40;

        assertEquals(new EnergyTransfer.Result(MOVED, 40, 60, 0), transfer(source, target, 100));
        assertEquals(60, source.stored);
        assertEquals(40, target.stored);
    }

    @Test
    void reservesTheEntireSettlementBeforeExtraction() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);
        var access = new Reservation(false);

        assertThrows(MediaCommitAccess.Deferred.class, () -> EnergyTransfer.step(
                100, true, true, source::extract, target::receive, source::receive, access));
        assertEquals(100, source.stored, "a denied reservation must not extract");
        assertEquals(0, target.stored, "a denied reservation must not deliver");
        assertEquals(3, access.writes);
        assertEquals(1, access.probes);
        assertEquals(0, access.settled);
    }

    @Test
    void uncertainDeliveryClosesTheReservationWithoutRefunding() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);
        var access = new Reservation(true);

        assertEquals(new EnergyTransfer.Result(UNAVAILABLE, 0, 0, 100), EnergyTransfer.step(
                100, true, true, source::extract, (amount, simulate) -> {
                    if (simulate) return amount;
                    target.receive(30, false);
                    throw new IllegalStateException("Target wrote before throwing");
                }, (amount, simulate) -> fail("An opaque write must not be refunded"), access));
        assertEquals(1, access.settled);
        assertEquals(0, source.stored);
        assertEquals(30, target.stored);
    }

    @Test
    void separatesRefundedAndUnrecoverableEnergy() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);
        target.actualReceiveLimit = 30;
        source.actualReceiveLimit = 20;

        assertEquals(new EnergyTransfer.Result(MOVED, 30, 20, 50), transfer(source, target, 100));
        assertEquals(20, source.stored);
        assertEquals(30, target.stored);
    }

    @Test
    void failedCommitDoesNotRepeatOrRefundAnUncertainDelivery() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);

        assertEquals(new EnergyTransfer.Result(UNAVAILABLE, 0, 0, 100), EnergyTransfer.step(
                100, true, true, source::extract, (amount, simulate) -> {
                    if (simulate) return target.receive(amount, true);
                    target.receive(30, false);
                    throw new IllegalStateException("Target changed before reporting acceptance");
                }, (amount, simulate) -> fail("An ambiguous write cannot safely be refunded")));
        assertEquals(0, source.stored);
        assertEquals(30, target.stored);
    }

    @Test
    void impossibleCommitCountDoesNotTriggerARefund() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);

        assertEquals(new EnergyTransfer.Result(UNAVAILABLE, 0, 0, 100), EnergyTransfer.step(
                100, true, true, source::extract, (amount, simulate) -> {
                    if (simulate) return target.receive(amount, true);
                    target.receive(30, false);
                    return -1;
                }, (amount, simulate) -> fail("An ambiguous write cannot safely be refunded")));
        assertEquals(0, source.stored);
        assertEquals(30, target.stored);
    }

    @Test
    void zeroActualAcceptanceRefundsEverythingAndReportsBlocked() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);
        target.actualReceiveLimit = 0;

        assertEquals(new EnergyTransfer.Result(BLOCKED, 0, 100, 0), transfer(source, target, 100));
        assertEquals(100, source.stored);
        assertEquals(0, target.stored);
    }

    @Test
    void anOverreportedExtractionCannotCreateEnergyAtEitherEnd() {
        var source = new Battery(100, 100);
        var target = new Battery(0, 100);

        assertEquals(new EnergyTransfer.Result(UNAVAILABLE, 0, 0, 20), EnergyTransfer.step(
                20, true, true, (amount, simulate) -> source.extract(amount, simulate) + (simulate ? 0 : 80),
                target::receive, source::receive));
        assertEquals(80, source.stored);
        assertEquals(0, target.stored);
    }

    @Test
    void maximumIntTransferCanRefundWithoutOverflow() {
        var source = new Battery(Integer.MAX_VALUE, Integer.MAX_VALUE);
        var target = new Battery(0, Integer.MAX_VALUE);
        target.actualReceiveLimit = 1;

        assertEquals(new EnergyTransfer.Result(MOVED, 1, 2_147_483_646, 0),
                transfer(source, target, Integer.MAX_VALUE));
        assertEquals(2_147_483_646, source.stored);
        assertEquals(1, target.stored);
    }

    private static void assertStopped(MediaTransferStatus status, int budget, boolean canExtract, boolean canReceive) {
        assertEquals(new EnergyTransfer.Result(status, 0, 0, 0), EnergyTransfer.step(
                budget, canExtract, canReceive, (amount, simulate) -> fail("Source was called"),
                (amount, simulate) -> fail("Target was called"), (amount, simulate) -> fail("Unexpected refund")));
    }

    private static EnergyTransfer.Result transfer(Battery source, Battery target, int budget) {
        return EnergyTransfer.step(budget, true, true, source::extract, target::receive, source::receive);
    }

    private static final class Reservation implements MediaCommitAccess {
        private final boolean allow;
        private int writes, probes, settled;

        Reservation(boolean allow) { this.allow = allow; }

        @Override public boolean portCurrent(boolean source) { return true; }
        @Override public void attemptedWrite(boolean source) {}

        @Override public boolean reserve(int writes, int probes) {
            this.writes = writes;
            this.probes = probes;
            return allow;
        }

        @Override public void settle() { settled++; }
    }

    private static final class Battery {
        private final int capacity;
        private int stored;
        private int actualReceiveLimit = Integer.MAX_VALUE;

        private Battery(int stored, int capacity) {
            this.stored = stored;
            this.capacity = capacity;
        }

        private int extract(int max, boolean simulate) {
            int extracted = Math.min(max, stored);
            if (!simulate) stored -= extracted;
            return extracted;
        }

        private int receive(int max, boolean simulate) {
            int received = Math.min(max, capacity - stored);
            if (!simulate) {
                received = Math.min(received, actualReceiveLimit);
                stored += received;
            }
            return received;
        }
    }
}
