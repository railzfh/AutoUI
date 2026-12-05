package dev.autoui.logistics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GraphWorkBacklogTest {
    private static final UUID FIRST = new UUID(1, 0), SECOND = new UUID(2, 0), THIRD = new UUID(3, 0);
    private final GraphWorkBacklog backlog = new GraphWorkBacklog();
    private final AtomicInteger credits = new AtomicInteger();
    private final AtomicInteger admissions = new AtomicInteger();
    private final List<String> outcomes = new ArrayList<>();

    @Test
    void overloadedHeadCarriesOverAndCannotBeStarvedBySmallerNewWork() {
        credits.set(4);
        submit(FIRST, 1, 0, 8, 1);
        submit(SECOND, 2, 0, 2, 1);
        backlog.pump(1);
        assertEquals(1, admissions.get(), "do not retry an immediate budget refusal in the same tick");
        assertEquals(List.of(), outcomes);

        credits.set(8);
        backlog.pump(2);
        assertEquals(List.of("apply:1"), outcomes);
        credits.set(8);
        backlog.pump(3);
        backlog.pump(4);
        assertEquals(List.of("apply:1", "apply:2"), outcomes);
    }

    @Test
    void noPreparationOrWritesAfterRevisionOrPermissionChanges() {
        var revision = new AtomicReference<>(new UUID(0, 1));
        var expected = revision.get();
        var permission = new AtomicReference<String>();
        submit(FIRST, 1, 0, 1, 1, () -> expected.equals(revision.get()) ? null : "edit_conflict");
        submit(SECOND, 2, 0, 1, 1, permission::get);

        revision.set(new UUID(0, 2));
        permission.set("denied");
        credits.set(8);
        backlog.pump(2);
        assertEquals(List.of("edit_conflict:1", "denied:2"), outcomes);
    }

    @Test
    void ownersRotateAndDuplicatePendingTicketDoesNotExecuteTwice() {
        submit(FIRST, 1, 0, 1, 1);
        submit(FIRST, 1, 0, 1, 1);
        submit(FIRST, 2, 0, 1, 1);
        submit(SECOND, 3, 0, 1, 1);
        credits.set(8);
        backlog.pump(2);
        assertEquals(List.of("apply:1", "apply:3"), outcomes);
        backlog.pump(3);
        assertEquals(List.of("apply:1", "apply:3", "apply:2"), outcomes);
    }

    @Test
    void ownerAndSharedByteLimitsYieldCorrelatedRefusalsAndExpiredWorkCannotWrite() {
        submit(FIRST, 1, 0, 1, 1);
        submit(FIRST, 2, 0, 1, 1);
        submit(FIRST, 3, 0, 1, 1);
        submit(FIRST, 4, 0, 1, 1);
        submit(FIRST, 5, 0, 1, 1);
        submit(SECOND, 6, 8 * 1024 * 1024 - 1, 1, 1);
        submit(THIRD, 7, 2, 1, 1);
        assertEquals(List.of("throttled:5", "throttled:7"), outcomes);

        credits.set(8);
        backlog.pump(100);
        assertEquals(List.of("throttled:5", "throttled:7", "throttled:1", "throttled:6"), outcomes);
        backlog.pump(101);
        assertEquals(0, outcomes.stream().filter(value -> value.startsWith("apply:")).count());
    }

    @Test
    void boundedServerBacklogRejectsNewOwnersWithTheirOwnTicket() {
        for (int i = 1; i <= 65; i++) submit(new UUID(i, 1), i, 0, 1, 1);
        assertEquals(List.of("throttled:65"), outcomes);
        credits.set(64);
        backlog.pump(2);
        assertEquals(17, outcomes.size(), "one bounded visit per owner and at most sixteen per tick");
        assertEquals("apply:1", outcomes.get(1));
        assertEquals("apply:16", outcomes.getLast());
    }

    @Test
    void workThatThrowsAfterWritingIsNotRetried() {
        var writes = new AtomicInteger();
        backlog.submit(new GraphWorkBacklog.Job(FIRST, new UUID(0, 1), FIRST, 0, () -> null,
                action -> {
                    if (credits.get() == 0) return false;
                    action.run();
                    return true;
                }, () -> {
                    writes.incrementAndGet();
                    throw new IllegalStateException("reply failed after publication");
                }, ignored -> {}), 1);
        credits.incrementAndGet();
        assertThrows(IllegalStateException.class, () -> backlog.pump(2));
        backlog.pump(3);
        assertEquals(1, writes.get());
    }

    private void submit(UUID owner, int ticket, int bytes, int cost, int now) {
        submit(owner, ticket, bytes, cost, now, () -> null);
    }

    private void submit(UUID owner, int ticket, int bytes, int cost, int now,
                        Supplier<String> currentError) {
        backlog.submit(new GraphWorkBacklog.Job(owner, new UUID(0, ticket), owner, bytes, currentError, action -> {
            admissions.incrementAndGet();
            if (credits.get() < cost) return false;
            credits.addAndGet(-cost);
            action.run();
            return true;
        }, () -> outcomes.add("apply:" + ticket), cause -> outcomes.add(cause + ":" + ticket)), now);
    }
}
