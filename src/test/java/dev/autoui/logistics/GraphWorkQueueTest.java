package dev.autoui.logistics;

import dev.autoui.logistics.WorkBudgetGovernor.Context;
import dev.autoui.logistics.dag.DagGraph;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class GraphWorkQueueTest {
    @Test
    void anOversizedEstimateWaitsForFreshTickAndOnlyActualWorkStaysCharged() {
        var nanos = new AtomicLong();
        var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, nanos::get);
        var active = new Context(new UUID(1, 0), "overworld", "line-1");
        var otherOwner = new Context(new UUID(2, 0), "overworld", "line-1");
        var affected = new Context(otherOwner.owner(), "overworld", "line-2");
        var compiled = new ArrayList<Context>();
        var small = new GraphWorkQueue.Compiler(governor, active);
        var batch = new GraphWorkQueue.Compiler(governor, otherOwner);

        governor.beginTick(1);
        assertTrue(GraphWorkQueue.admit(governor, active, 100, () -> small.prepare(active.line(), budget -> {
            budget.reserve(11);
            compiled.add(active);
            return null;
        })));
        assertEquals(11, governor.snapshot().current().compile().units());
        assertFalse(GraphWorkQueue.admit(governor, otherOwner, 150_000, () -> fail("needs the whole lane")));

        governor.beginTick(2);
        assertTrue(GraphWorkQueue.admit(governor, otherOwner, 150_000, () -> batch.prepare(affected.line(), budget -> {
            budget.reserve(110_000);
            nanos.set(3_000_000);
            compiled.add(affected);
            return null;
        })));
        assertEquals(List.of(active, affected), compiled);
        assertEquals(110_000, governor.snapshot().current().compile().units());
        assertEquals(0, governor.snapshot(otherOwner).current().compile().units());
        assertEquals(new WorkBudgetGovernor.Usage(110_000, 3_000_000, 0), governor.snapshot(affected).current().compile());
        assertFalse(GraphWorkQueue.admit(governor, active, 1, () -> fail("overrun consumed the tick")));

        governor.beginTick(3);
        assertTrue(GraphWorkQueue.admit(governor, active, 1, () -> compiled.add(active)));
        assertEquals(List.of(active, affected, active), compiled);
    }

    @Test
    void admissionEstimateAccountsForTheExistingSelectorsWithoutRewalkingTheGraph() {
        var nodes = IntStream.rangeClosed(0, 12).boxed().toList();
        var plain = IntStream.range(0, 12).mapToObj(i -> new DagGraph.Edge(i, i, i + 1, List.of(), true, -1)).toList();
        var rules = IntStream.range(0, 16).mapToObj(i -> "minecraft:" + "a".repeat(110) + i).toList();
        var filtered = IntStream.range(0, 12).mapToObj(i -> new DagGraph.Edge(i, i, i + 1, rules, true, -1)).toList();
        assertTrue(GraphWorkQueue.estimate(new DagGraph(nodes, filtered))
                > 4 * GraphWorkQueue.estimate(new DagGraph(nodes, plain)));
    }

    @Test
    void unexpectedFailureAfterAWriteFinishesWithAnUnknownReceiptWithoutReplay() {
        var governor = new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, () -> 0);
        var dispatcher = new GraphWorkQueue.Dispatcher(governor);
        var context = new Context(new UUID(1, 0), "overworld", "line-1");
        var writes = new AtomicInteger();
        var results = new ArrayList<String>();
        governor.beginTick(1);
        try (var work = governor.work(context)) {
            assertTrue(work.compile(governor.limits().compile()));
        }
        dispatcher.submit(context, this, new UUID(0, 1), 8, 0, 1, () -> true, () -> null, compiler -> {
            writes.incrementAndGet();
            throw new IllegalStateException("failed while preparing the response");
        }, results::add);
        dispatcher.pump(2);
        dispatcher.pump(3);
        assertEquals(1, writes.get());
        assertEquals(List.of("edit_reply_unknown"), results);
    }
}
