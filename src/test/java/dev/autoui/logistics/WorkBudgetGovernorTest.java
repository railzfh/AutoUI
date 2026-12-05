package dev.autoui.logistics;

import dev.autoui.logistics.WorkBudgetGovernor.Context;
import dev.autoui.logistics.WorkBudgetGovernor.Endpoint;
import dev.autoui.logistics.WorkBudgetGovernor.Limits;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class WorkBudgetGovernorTest {
    private static final Context FIRST = new Context(new UUID(1, 0), "overworld", "line-1");
    private static final Context SECOND = new Context(new UUID(2, 0), "overworld", "line-2");
    private static final Context THIRD = new Context(new UUID(3, 0), "nether", "line-1");

    @Test
    void ordinaryProbesCannotUseTheReserveAndSameTickDoesNotResetAllowance() {
        var governor = governor(new AtomicLong());
        governor.beginTick(9);
        try (var work = governor.work(FIRST)) {
            assertTrue(work.probe(3));
            assertFalse(work.probe(1));
        }
        governor.beginTick(9);
        try (var work = governor.work(SECOND)) {
            assertFalse(work.probe(1));
            assertTrue(work.recheck(1));
            assertFalse(work.recheck(1));
        }
        assertEquals(3, governor.snapshot().current().probe().units());
        assertEquals(1, governor.snapshot().current().recheck().units());
        assertEquals(3, governor.snapshot().current().deferred());

        governor.beginTick(10);
        try (var work = governor.work(SECOND)) {
            assertTrue(work.probe(1));
        }
        assertEquals(1, governor.snapshot().current().probe().units());
        assertEquals(4, governor.snapshot().total().probe().units());
        assertEquals(0, governor.snapshot(FIRST).current().probe().units());
    }

    @Test
    void settlesAfterSoftDeadlineAndOnlyChargesCallsActuallyStarted() {
        var clock = new AtomicLong();
        var governor = governor(clock);
        governor.beginTick(1);
        try (var work = governor.work(FIRST)) {
            assertTrue(work.probe(1));
            clock.addAndGet(10);
            assertFalse(work.reserveCommit(3, 3), "probe shortage must not reserve any write units");
            assertEquals(0, governor.snapshot().current().commit().units());
            assertTrue(work.reserveCommit(3, 2));
            clock.addAndGet(101);
            work.finishCommit(2, 1);
            assertFalse(work.reserveCommit(1), "only another transaction is refused");
            assertTrue(work.compile(1), "compile retains its independent clock");
            clock.addAndGet(101);
            assertFalse(work.compile(1));
            assertTrue(work.maintenance(2));
            assertFalse(work.maintenance(1));
        }
        var current = governor.snapshot().current();
        assertEquals(2, current.commit().units());
        assertEquals(101, current.commit().nanos());
        assertEquals(2, current.probe().units());
        assertEquals(10, current.probe().nanos());
        assertEquals(1, current.compile().units());
        assertEquals(2, current.maintenance().units());
    }

    @Test
    void endpointOverrunStillUsesDistinctHardReadAndWriteLanes() {
        var clock = new AtomicLong();
        var limits = new Limits(2, 1, 3, 0, 0, 100, 100, 100, 0, 0, 50, 2, 2, 2);
        var governor = new WorkBudgetGovernor(limits, clock::get);
        governor.beginTick(1);
        try (var work = governor.work(FIRST)) {
            work.rechecking(true);
            work.endpointSequence(true);
            assertTrue(work.endpointProbe(), "first recheck admits the candidate");
            clock.addAndGet(100);
            assertTrue(work.endpointProbe(), "ordinary probe fallback still precedes any exception");
            clock.addAndGet(100);
            assertFalse(work.reserveEndpointCommit(3, 2), "two settlement reads exceed the hard ceiling");
            assertFalse(work.reserveEndpointCommit(4, 1), "the write ceiling cannot overrun");
            assertTrue(work.reserveEndpointCommit(3, 1), "one settlement read fits the saved headroom");
            work.finishCommit(2, 1);
            work.endpointSequence(false);
        }
        var current = governor.snapshot().current();
        assertEquals(new WorkBudgetGovernor.Usage(2, 100, 0), current.probe());
        assertEquals(new WorkBudgetGovernor.Usage(1, 100, 1), current.recheck());
        assertEquals(new WorkBudgetGovernor.Usage(2, 0, 1), current.commit());
    }

    @Test
    void endpointOverrunIsFiniteAndDoesNotFollowWorkIntoAnotherCandidate() {
        var clock = new AtomicLong();
        var limits = new Limits(2048, 16, 3, 0, 0, 100, 100, 100, 0, 0, 50, 2, 2, 2);
        var governor = new WorkBudgetGovernor(limits, clock::get);
        governor.beginTick(1);
        try (var work = governor.work(FIRST)) {
            work.endpointSequence(true);
            assertTrue(work.endpointProbe());
            clock.addAndGet(100);
            for (int i = 0; i < 512; i++) assertTrue(work.endpointProbe());
            assertFalse(work.endpointProbe(), "the single overrun has a finite independent count");
            work.endpointSequence(true);
            assertFalse(work.endpointProbe(), "a new candidate cannot inherit the preceding sequence");
        }
        try (var work = governor.work(SECOND)) {
            work.rechecking(true);
            work.endpointSequence(true);
            assertTrue(work.endpointProbe(), "the still-open recheck lane remains usable");
            clock.addAndGet(100);
            assertFalse(work.endpointProbe(), "there is no second overrun on a different lane or owner");
        }
        assertEquals(513, governor.snapshot().current().probe().units());
        assertEquals(1, governor.snapshot().current().recheck().units());
        governor.beginTick(2);
        try (var work = governor.work(SECOND)) {
            work.endpointSequence(true);
            assertTrue(work.endpointProbe());
            clock.addAndGet(100);
            assertTrue(work.endpointProbe(), "the allowance is available to another owner on the next tick");
        }
        assertEquals(2, governor.ownerSnapshot(SECOND.owner()).current().probe().units());
    }

    @Test
    void oneSlowPhysicalFaceDoesNotCoolSiblingsAndCanBeRecheckedAtDeadline() {
        var clock = new AtomicLong();
        var governor = governor(clock);
        var slow = new Endpoint("overworld", 3, 1, "ITEM");
        var sibling = new Endpoint("overworld", 3, 2, "ITEM");
        governor.beginTick(8);
        try (var work = governor.work(FIRST)) {
            assertTrue(work.endpointReady(slow));
            long started = work.now();
            clock.addAndGet(100);
            work.recordEndpointCall(slow, started, true);
            assertFalse(work.endpointReady(slow));
            assertFalse(work.paused(), "cooldown is not global budget pressure");
        }
        try (var work = governor.work(SECOND)) {
            assertTrue(work.endpointReady(sibling));
            assertFalse(work.endpointReady(slow), "physical endpoint cooldown is independent of owner");
        }
        assertEquals(1, governor.snapshot(FIRST).total().slowCalls());
        assertEquals(1, governor.ownerSnapshot(SECOND.owner()).total().cooldownSkips());
        assertEquals(100, governor.snapshot().total().maxCallNanos());
        var row = governor.slowEndpoints().get(slow);
        assertTrue(row.commit());
        assertEquals(100, row.lastNanos());
        governor.beginTick(row.retryAtTick());
        try (var work = governor.work(FIRST)) {
            assertTrue(work.endpointReady(slow));
            work.recordEndpointCall(slow, work.now());
        }
        assertFalse(governor.slowEndpoints().containsKey(slow));
    }

    @Test
    void hostlessProfileRetentionDoesNotLimitSchedulingOrLoseServerTotals() {
        var governor = governor(new AtomicLong());
        for (var context : new Context[]{FIRST, SECOND, THIRD}) {
            governor.beginTick(context.owner().getMostSignificantBits());
            try (var work = governor.work(context)) {
                assertTrue(work.probe(1));
                work.progress(16);
            }
        }
        assertEquals(2, governor.profiles().size());
        assertEquals(0, governor.ownerSnapshot(FIRST.owner()).total().attempts());
        assertEquals(3, governor.snapshot().total().attempts());
        assertEquals(48, governor.snapshot().total().moved());
    }

    @Test
    void sameOwnerAndLineKeepSeparateControllerTotals() {
        var governor = governor(new AtomicLong());
        var firstHost = new Context(FIRST.owner(), FIRST.dimension(), new UUID(5, 1), FIRST.line());
        var secondHost = new Context(FIRST.owner(), FIRST.dimension(), new UUID(5, 2), FIRST.line());
        governor.beginTick(1);
        try (var work = governor.work(firstHost)) {
            assertTrue(work.probe(1));
            work.progress(11);
        }
        try (var work = governor.work(secondHost)) {
            assertTrue(work.probe(2));
            work.progress(17);
        }
        assertEquals(11, governor.snapshot(firstHost).total().moved());
        assertEquals(17, governor.snapshot(secondHost).total().moved());
        assertEquals(28, governor.ownerSnapshot(FIRST.owner()).total().moved());
        assertEquals(28, governor.snapshot().total().moved());
    }

    private static WorkBudgetGovernor governor(AtomicLong clock) {
        var limits = new Limits(3, 1, 3, 2, 2, 100, 100, 100, 100, 100, 50, 2, 2, 2);
        return new WorkBudgetGovernor(limits, clock::get);
    }
}
