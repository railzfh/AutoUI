package dev.autoui.logistics;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Carries only unstarted requests, not candidates or partially applied edits. */
final class GraphWorkBacklog {
    private static final int MAX_OWNER = 4, MAX_PENDING = 64, MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_OWNERS_PER_TICK = 16, TTL = 36; // Leave room to deliver a refusal before the canvas times out.
    private final LinkedHashMap<UUID, ArrayDeque<Entry>> owners = new LinkedHashMap<>();
    private int pending, bytes;
    private Integer lastPump;
    private Job executing;

    /** Admission may decline without running its argument, but must not decline after calling it. */
    record Job(UUID owner, UUID ticket, Object connection, int bytes, Supplier<String> currentError,
               Predicate<Runnable> admit, Runnable execute, Consumer<String> refuse) {
        boolean matches(Job other) {
            return other != null && connection == other.connection && ticket.equals(other.ticket);
        }
    }

    private record Entry(Job job, int queuedAt) {}

    void submit(Job job, int now) {
        var queued = owners.get(job.owner());
        if (job.matches(executing) || queued != null && queued.stream().anyMatch(entry -> job.matches(entry.job()))) return;
        if (pending == 0 && executing == null && attempt(job)) return;
        if (pending >= MAX_PENDING || job.bytes() > MAX_BYTES - bytes || queued != null && queued.size() >= MAX_OWNER) {
            job.refuse().accept("throttled");
            return;
        }
        owners.computeIfAbsent(job.owner(), ignored -> new ArrayDeque<>()).addLast(new Entry(job, now));
        pending++;
        bytes += job.bytes();
    }

    void pump(int now) {
        if (executing != null || lastPump != null && lastPump == now) return;
        lastPump = now;
        int visits = Math.min(owners.size(), MAX_OWNERS_PER_TICK);
        for (int i = 0; i < visits && !owners.isEmpty(); i++) {
            var first = owners.firstEntry();
            var queue = first.getValue();
            var entry = queue.getFirst();
            if (entry.queuedAt() == now) break;
            var job = entry.job();
            queue.removeFirst();
            owners.remove(first.getKey());
            if (!queue.isEmpty()) owners.putLast(first.getKey(), queue);
            remove(job);
            if (now - entry.queuedAt() >= TTL) job.refuse().accept("throttled");
            else if (!attempt(job)) {
                // Give this owner first use of the next tick, even if smaller requests would still fit.
                queue.addFirst(entry);
                owners.putFirst(first.getKey(), queue);
                pending++;
                bytes += job.bytes();
                break;
            }
        }
    }

    void drop(UUID owner, Object connection) {
        var queue = owners.get(owner);
        if (queue == null) return;
        queue.removeIf(entry -> {
            var job = entry.job();
            if (job.connection() != connection) return false;
            remove(job);
            return true;
        });
        if (queue.isEmpty()) owners.remove(owner);
    }

    private void remove(Job job) {
        pending--;
        bytes -= job.bytes();
    }

    private boolean attempt(Job job) {
        executing = job;
        try {
            return job.admit().test(() -> {
                var error = job.currentError().get();
                if (error != null) job.refuse().accept(error);
                else job.execute().run();
            });
        } finally {
            executing = null;
        }
    }
}
