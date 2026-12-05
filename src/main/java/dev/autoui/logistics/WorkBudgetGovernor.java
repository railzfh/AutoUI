package dev.autoui.logistics;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Server-thread admission. Time limits are cooperative and only measure active AutoUI work. */
public final class WorkBudgetGovernor {
    // One candidate can include a feedback capacity scan and three bounded, two-read-per-entry threshold scans.
    private static final int MAX_ENDPOINT_OVERRUN_PROBES = 512;

    public record Limits(int probes, int rechecks, int commits, int compile, int maintenance,
                         long probeNanos, long recheckNanos, long commitNanos, long compileNanos, long maintenanceNanos,
                         long slowCallNanos, int ownerProfiles, int contextProfiles, int slowEndpoints) {
        public static final Limits DEFAULT = new Limits(2048, 256, 256, 100_000, 4096,
                1_250_000, 250_000, 1_000_000, 2_000_000, 1_000_000, 750_000, 128, 256, 256);

        public Limits {
            if (probes < 0 || rechecks < 0 || commits < 0 || compile < 0 || maintenance < 0
                    || probeNanos < 0 || recheckNanos < 0 || commitNanos < 0 || compileNanos < 0 || maintenanceNanos < 0
                    || slowCallNanos <= 0 || ownerProfiles < 0 || contextProfiles < 0 || slowEndpoints < 0) {
                throw new IllegalArgumentException("Invalid work budget");
            }
        }
    }

    /** Null fields are permitted for work not associated with an owner, dimension, controller, or line. */
    public record Context(UUID owner, String dimension, UUID controllerId, String line) {
        public Context(UUID owner, String dimension, String line) { this(owner, dimension, null, line); }
    }

    /** A previously authorized physical capability face, not a handler or block-entity reference. */
    public record Endpoint(String dimension, long position, int face, String media) {}

    public record Usage(long units, long nanos, long denied) {}
    public record Totals(Usage probe, Usage recheck, Usage commit, Usage compile, Usage maintenance, long deferred,
                         long slowCalls, long cooldownSkips, long attempts, long moved, long maxCallNanos) {}
    public record Snapshot(long tick, Totals current, Totals total, Limits limits) {}
    public record SlowEndpoint(long retryAtTick, long lastNanos, long maxNanos, long slowCalls, boolean commit, int streak, Context lastContext) {}

    private enum Lane { PROBE, RECHECK, COMMIT, COMPILE, MAINTENANCE }
    private enum Metric { DEFERRED, SLOW_CALLS, COOLDOWN_SKIPS, ATTEMPTS, MOVED, MAX_CALL }

    private final Limits limits;
    private final LongSupplier clock;
    private final Counter server = new Counter();
    private final LinkedHashMap<UUID, Counter> owners = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<Context, Counter> contexts = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<Endpoint, SlowEndpoint> slow = new LinkedHashMap<>(16, .75f, true);
    private long tick = Long.MIN_VALUE, since;
    private Work active;
    private boolean endpointOverrunUsed;

    public WorkBudgetGovernor() { this(Limits.DEFAULT, System::nanoTime); }

    public WorkBudgetGovernor(Limits limits, LongSupplier clock) {
        this.limits = Objects.requireNonNull(limits);
        this.clock = Objects.requireNonNull(clock);
    }

    public Limits limits() { return limits; }

    public void beginTick(long now) {
        if (now == tick) return;
        checkpoint();
        tick = now;
        endpointOverrunUsed = false;
    }

    /** Always close a metered scope before returning to the host; nested scopes do not double-charge time. */
    public Work work(Context context) {
        checkpoint();
        var work = new Work(this, Objects.requireNonNull(context), active);
        active = work;
        return work;
    }

    public Snapshot snapshot() { return snapshotOf(server); }
    public Snapshot snapshot(Context context) { return snapshotOf(contexts.get(context)); }
    public Snapshot ownerSnapshot(UUID owner) { return snapshotOf(owners.get(owner)); }

    public Map<Context, Snapshot> profiles() {
        checkpoint();
        var result = new LinkedHashMap<Context, Snapshot>();
        contexts.forEach((context, counter) -> result.put(context, counter.snapshot(tick, limits)));
        return Map.copyOf(result);
    }

    public Map<Endpoint, SlowEndpoint> slowEndpoints() { return Map.copyOf(slow); }

    private Snapshot snapshotOf(Counter counter) {
        checkpoint();
        return (counter != null ? counter : new Counter()).snapshot(tick, limits);
    }

    private long checkpoint() {
        long now = clock.getAsLong();
        if (active != null && active.lane != null) {
            long nanos = now - since;
            if (nanos > 0) active.charge(active.lane, 0, nanos);
        }
        since = now;
        return now;
    }

    private int available(Lane lane) {
        return available(lane, false);
    }

    private int available(Lane lane, boolean countOnly) {
        int units = switch (lane) {
            case PROBE -> limits.probes();
            case RECHECK -> limits.rechecks();
            case COMMIT -> limits.commits();
            case COMPILE -> limits.compile();
            case MAINTENANCE -> limits.maintenance();
        };
        long nanos = switch (lane) {
            case PROBE -> limits.probeNanos();
            case RECHECK -> limits.recheckNanos();
            case COMMIT -> limits.commitNanos();
            case COMPILE -> limits.compileNanos();
            case MAINTENANCE -> limits.maintenanceNanos();
        };
        var current = server.current(tick);
        return nanos == 0 || !countOnly && current.nanos[lane.ordinal()] >= nanos
                ? 0 : (int) Math.max(0, units - current.units[lane.ordinal()]);
    }

    public static final class Work implements AutoCloseable {
        /** Only for operations explicitly running outside the production scheduler, such as fixtures. */
        public static final Work UNLIMITED = new Work(null, null, null);
        private final WorkBudgetGovernor governor;
        private final Context context;
        private final Work outer;
        private Counter owner, profile;
        private Lane lane;
        private int heldWrites, heldProbe, heldRecheck, heldCompile;
        private int endpointOverrunProbes;
        private boolean endpointSequence, endpointAdmitted;
        private boolean rechecking, paused, closed;

        private Work(WorkBudgetGovernor governor, Context context, Work outer) {
            this.governor = governor;
            this.context = context;
            this.outer = outer;
        }

        public long now() { return governor == null ? System.nanoTime() : governor.clock.getAsLong(); }
        public boolean paused() { return paused; }

        // Rechecks consume their own lane first; ordinary probes cannot borrow it.
        public boolean probe(int units) { return rechecking ? recheck(units) : admit(Lane.PROBE, units); }

        public boolean recheck(int units) {
            return admitProbes(units, true, false);
        }

        /** A single physical candidate, not the enclosing pair or member sweep. */
        void endpointSequence(boolean active) {
            if (governor == null) return;
            endpointSequence = active;
            endpointAdmitted = false;
            endpointOverrunProbes = 0;
        }

        boolean endpointProbe() { return admitProbes(1, rechecking, true); }

        private boolean admitProbes(int units, boolean useRechecks, boolean endpoint) {
            if (governor == null) return true;
            requirePositive(units);
            governor.checkpoint();
            int reserved = rechecksFor(units, useRechecks, endpoint);
            if (reserved < 0) return defer(useRechecks ? Lane.RECHECK : Lane.PROBE);
            charge(Lane.RECHECK, reserved, 0);
            charge(Lane.PROBE, units - reserved, 0);
            lane = reserved == units ? Lane.RECHECK : Lane.PROBE;
            if (endpoint && endpointSequence) endpointAdmitted = true;
            return true;
        }

        private int rechecksFor(int units, boolean useRechecks, boolean endpoint) {
            int rechecks = useRechecks ? Math.min(units, governor.available(Lane.RECHECK)) : 0;
            if (units - rechecks <= governor.available(Lane.PROBE)) return rechecks;
            if (!endpoint || !endpointAdmitted || endpointOverrunProbes == 0 && governor.endpointOverrunUsed
                    || units > MAX_ENDPOINT_OVERRUN_PROBES - endpointOverrunProbes) return -1;
            rechecks = useRechecks ? Math.min(units, governor.available(Lane.RECHECK, true)) : 0;
            if (units - rechecks > governor.available(Lane.PROBE, true)) return -1;
            // Only a sequence that started on ordinary admission may overrun. Counts and disabled lanes stay hard.
            governor.endpointOverrunUsed = true;
            endpointOverrunProbes += units;
            return rechecks;
        }

        public boolean reserveCommit(int worstCaseWrites) { return admit(Lane.COMMIT, worstCaseWrites); }

        /** Reserve an entire indivisible transaction before it starts, including post-write probes. */
        public boolean reserveCommit(int worstCaseWrites, int worstCaseSettlementProbes) {
            return reserveCommit(worstCaseWrites, worstCaseSettlementProbes, false);
        }

        /**
         * A fresh tick must fit the required preflight plus worst-case settlement reads and writes
         * (one write for item escrow, two for fresh items, three when a refund can be needed).
         * A lower hard count or a disabled lane cannot be fixed by resuming or overrunning time.
         */
        boolean reserveEndpointCommit(int writes, int settlementProbes) {
            return reserveCommit(writes, settlementProbes, true);
        }

        private boolean reserveCommit(int worstCaseWrites, int worstCaseSettlementProbes, boolean endpoint) {
            if (governor == null) return true;
            requirePositive(worstCaseWrites);
            if (worstCaseSettlementProbes < 0 || heldWrites != 0) throw new IllegalStateException("Invalid commit reservation");
            governor.checkpoint();
            if (worstCaseWrites > governor.available(Lane.COMMIT)) return defer(Lane.COMMIT);
            int rechecks = rechecksFor(worstCaseSettlementProbes, rechecking, endpoint);
            if (rechecks < 0) return defer(rechecking ? Lane.RECHECK : Lane.PROBE);
            heldWrites = worstCaseWrites;
            heldProbe = worstCaseSettlementProbes - rechecks;
            heldRecheck = rechecks;
            charge(Lane.COMMIT, heldWrites, 0);
            charge(Lane.PROBE, heldProbe, 0);
            charge(Lane.RECHECK, heldRecheck, 0);
            lane = Lane.COMMIT;
            return true;
        }

        /** Reconcile worst-case reservations even after an overrun. This never requires admission. */
        public void finishCommit(int actualWrites, int actualSettlementProbes) {
            if (governor == null) return;
            if (heldWrites == 0 || actualWrites < 0 || actualWrites > heldWrites || actualSettlementProbes < 0
                    || actualSettlementProbes > heldProbe + heldRecheck) {
                throw new IllegalStateException("Commit did not fit its reservation");
            }
            governor.checkpoint();
            int actualRechecks = Math.min(actualSettlementProbes, heldRecheck);
            charge(Lane.COMMIT, actualWrites - heldWrites, 0);
            charge(Lane.RECHECK, actualRechecks - heldRecheck, 0);
            charge(Lane.PROBE, actualSettlementProbes - actualRechecks - heldProbe, 0);
            heldWrites = heldProbe = heldRecheck = 0;
        }

        public boolean compile(int units) {
            if (!admit(Lane.COMPILE, units)) return false;
            if (governor != null) heldCompile += units;
            return true;
        }

        /** Charge measured work after admitting one indivisible candidate, including any overrun. */
        public void recordCompile(int additionalUnits) {
            if (governor == null) return;
            if (additionalUnits < 0) throw new IllegalArgumentException("Negative compile work");
            governor.checkpoint();
            charge(Lane.COMPILE, additionalUnits, 0);
            lane = Lane.COMPILE;
        }

        public void releaseCompile(int reservedUnits) {
            if (governor == null) return;
            if (reservedUnits < 0 || reservedUnits > heldCompile) throw new IllegalStateException("No compile reservation");
            heldCompile -= reservedUnits;
            charge(Lane.COMPILE, -reservedUnits, 0);
        }

        public boolean maintenance(int units) { return admit(Lane.MAINTENANCE, units); }

        public boolean endpointReady(Endpoint endpoint) {
            if (governor == null) return true;
            var row = governor.slow.get(endpoint);
            if (row == null || governor.tick >= row.retryAtTick()) return true;
            metric(Metric.COOLDOWN_SKIPS, 1);
            return false;
        }

        public void recordEndpointCall(Endpoint endpoint, long startedNanos) {
            recordEndpointCall(endpoint, startedNanos, false);
        }

        public void recordEndpointCall(Endpoint endpoint, long startedNanos, boolean commit) {
            if (governor == null) return;
            long elapsed = Math.max(0, now() - startedNanos);
            metric(Metric.MAX_CALL, elapsed);
            var previous = governor.slow.get(endpoint);
            if (elapsed < governor.limits.slowCallNanos()) {
                if (previous != null && governor.tick >= previous.retryAtTick()) governor.slow.remove(endpoint);
                return;
            }
            metric(Metric.SLOW_CALLS, 1);
            if (governor.limits.slowEndpoints() == 0) return;
            int streak = previous == null ? 0 : previous.streak();
            if (previous != null && governor.tick >= previous.retryAtTick()) streak = Math.min(4, streak + 1);
            long retryAt = governor.tick + (4L << streak);
            long max = previous == null ? elapsed : Math.max(previous.maxNanos(), elapsed);
            long calls = previous == null ? 1 : previous.slowCalls() + 1;
            governor.slow.put(endpoint, new SlowEndpoint(retryAt, elapsed, max, calls, commit, streak, context));
            trim(governor.slow, governor.limits.slowEndpoints());
        }

        public void progress(int moved) {
            if (governor == null) return;
            metric(Metric.ATTEMPTS, 1);
            if (moved > 0) metric(Metric.MOVED, moved);
        }

        void rechecking(boolean value) { if (governor != null) rechecking = value; }
        void resume() { if (governor != null) paused = false; }

        private boolean admit(Lane kind, int units) {
            if (governor == null) return true;
            requirePositive(units);
            governor.checkpoint();
            if (units > governor.available(kind)) return defer(kind);
            charge(kind, units, 0);
            lane = kind;
            return true;
        }

        private boolean defer(Lane deniedLane) {
            paused = true;
            metric(Metric.DEFERRED, 1);
            governor.server.denied(governor.tick, deniedLane);
            if (owner != null) owner.denied(governor.tick, deniedLane);
            if (profile != null) profile.denied(governor.tick, deniedLane);
            return false;
        }

        private void charge(Lane kind, int units, long nanos) {
            if (units == 0 && nanos == 0) return;
            bindCounters();
            governor.server.charge(governor.tick, kind, units, nanos);
            if (owner != null) owner.charge(governor.tick, kind, units, nanos);
            if (profile != null) profile.charge(governor.tick, kind, units, nanos);
        }

        private void metric(Metric metric, long value) {
            bindCounters();
            governor.server.metric(governor.tick, metric, value);
            if (owner != null) owner.metric(governor.tick, metric, value);
            if (profile != null) profile.metric(governor.tick, metric, value);
        }

        private void bindCounters() {
            if (owner == null && context.owner() != null && governor.limits.ownerProfiles() > 0) {
                owner = counter(governor.owners, context.owner(), governor.limits.ownerProfiles());
            }
            if (profile == null && governor.limits.contextProfiles() > 0) {
                profile = counter(governor.contexts, context, governor.limits.contextProfiles());
            }
        }

        @Override public void close() {
            if (governor == null || closed) return;
            if (governor.active != this) throw new IllegalStateException("Work scopes must close in order");
            governor.checkpoint();
            governor.active = outer;
            closed = true;
        }
    }

    private static void requirePositive(int units) {
        if (units <= 0) throw new IllegalArgumentException("Work units must be positive");
    }

    private static <Key> Counter counter(LinkedHashMap<Key, Counter> rows, Key key, int max) {
        var counter = rows.computeIfAbsent(key, ignored -> new Counter());
        trim(rows, max);
        return counter;
    }

    private static void trim(LinkedHashMap<?, ?> rows, int max) {
        if (rows.size() > max) rows.pollFirstEntry();
    }

    private static final class Counter {
        private long tick = Long.MIN_VALUE;
        private final Counts current = new Counts(), total = new Counts();

        Counts current(long now) {
            if (tick != now) {
                current.clear();
                tick = now;
            }
            return current;
        }

        void charge(long now, Lane kind, int units, long nanos) {
            current(now).charge(kind.ordinal(), units, nanos);
            total.charge(kind.ordinal(), units, nanos);
        }

        void denied(long now, Lane lane) {
            current(now).denied[lane.ordinal()]++;
            total.denied[lane.ordinal()]++;
        }

        void metric(long now, Metric key, long value) {
            current(now).metric(key, value);
            total.metric(key, value);
        }

        Snapshot snapshot(long now, Limits limits) { return new Snapshot(now, current(now).freeze(), total.freeze(), limits); }
    }

    private static final class Counts {
        private final long[] units = new long[Lane.values().length], nanos = new long[units.length];
        private final long[] metrics = new long[Metric.values().length];
        private final long[] denied = new long[units.length];

        void charge(int kind, long count, long elapsed) {
            units[kind] += count;
            nanos[kind] += elapsed;
        }

        void metric(Metric key, long value) {
            int index = key.ordinal();
            metrics[index] = key == Metric.MAX_CALL ? Math.max(metrics[index], value) : metrics[index] + value;
        }

        void clear() {
            Arrays.fill(units, 0);
            Arrays.fill(nanos, 0);
            Arrays.fill(metrics, 0);
            Arrays.fill(denied, 0);
        }

        private Usage usage(Lane kind) { return new Usage(units[kind.ordinal()], nanos[kind.ordinal()], denied[kind.ordinal()]); }

        Totals freeze() {
            return new Totals(usage(Lane.PROBE), usage(Lane.RECHECK), usage(Lane.COMMIT), usage(Lane.COMPILE),
                    usage(Lane.MAINTENANCE), metrics[0], metrics[1], metrics[2], metrics[3], metrics[4], metrics[5]);
        }
    }
}
