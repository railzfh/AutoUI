package dev.autoui.logistics;

import dev.autoui.logistics.WorkBudgetGovernor.Context;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.WeakHashMap;

/** The host's private FE balance, shared by all sides and all of its lines. */
public final class FactoryEnergy {
    private static final String STORED = "factory_energy_fe", IDLE_TICK = "factory_energy_idle_tick";
    private static final int RECONCILES_PER_TICK = 16;
    private static final Context CONFIG_WORK = new Context(null, null, null);
    private static final WeakHashMap<ServerLevel, Set<FactoryEnergy>> LOADED = new WeakHashMap<>();
    private static final WeakHashMap<MinecraftServer, Reconciliation> RECONCILIATIONS = new WeakHashMap<>();

    public record Snapshot(boolean enabled, int storedFe, int capacityFe) {}

    private enum Charge { CHECK, IDLE, OPERATION }

    private final FactoryController.Entity host;
    private int stored;
    private long idlePaidTick = Long.MIN_VALUE;
    private ServerLevel trackedLevel;
    private Reconciliation reconciliation;
    private long reconciledEpoch, unpublishedTick = Long.MIN_VALUE;
    private final IEnergyStorage input = new IEnergyStorage() {
        @Override public int receiveEnergy(int amount, boolean simulate) {
            var balance = FactoryBalance.current();
            int capacity = capacity(balance);
            if (!balance.powerEnabled() || amount <= 0) return 0;
            var chunk = writableChunk();
            if (chunk == null) return 0;
            int usable = Math.min(stored, capacity);
            int accepted = Math.min(amount, capacity - usable);
            if (!simulate && accepted > 0) update(chunk, usable + accepted);
            return accepted;
        }

        @Override public int extractEnergy(int amount, boolean simulate) { return 0; }
        @Override public int getEnergyStored() { return Math.min(stored, getMaxEnergyStored()); }
        @Override public int getMaxEnergyStored() {
            var balance = FactoryBalance.current();
            int capacity = capacity(balance);
            return balance.powerEnabled() && writableChunk() != null ? capacity : 0;
        }
        @Override public boolean canExtract() { return false; }
        @Override public boolean canReceive() { return getMaxEnergyStored() > 0; }
    };

    FactoryEnergy(FactoryController.Entity host) { this.host = host; }

    IEnergyStorage capability() {
        // A neighbor may cache absence before NeoForge delivers the new block entity's onLoad.
        if (host.getLevel() instanceof ServerLevel level && level.getServer().isSameThread() && !host.isRemoved()) track(level);
        return FactoryBalance.current().powerEnabled() ? input : null;
    }

    Snapshot snapshot() {
        var balance = FactoryBalance.current();
        int capacity = capacity(balance);
        return balance.powerEnabled()
                ? new Snapshot(true, Math.min(stored, capacity), capacity)
                : new Snapshot(false, 0, 0);
    }

    boolean canRun(long tick) { return charge(tick, Charge.CHECK); }
    boolean admitIdle(long tick) { return charge(tick, Charge.IDLE); }
    boolean admitOperation(long tick) { return charge(tick, Charge.OPERATION); }

    private boolean charge(long tick, Charge charge) {
        var balance = FactoryBalance.current();
        int capacity = capacity(balance);
        if (!balance.powerEnabled()) return true;
        if (!(host.getLevel() instanceof ServerLevel level)) return false;
        // Persist on the world clock; the scheduler's server tick counter resets on restart.
        long worldTick = level.getGameTime() + (tick - level.getServer().getTickCount());
        int idle = idlePaidTick == worldTick ? 0 : balance.idleFe();
        var levels = host.upgrades().levels();
        long operation = balance.operationFe()
                + ((long) levels.speed() + levels.throughput() + levels.array()) * balance.upgradeSurchargeFe();
        int usable = Math.min(stored, capacity);
        // Do not burn a trickle refill on idle while no indivisible operation can be funded.
        if (operation + idle > usable) return false;
        if (charge == Charge.CHECK) return true;
        var chunk = writableChunk();
        if (chunk == null) return false;
        if (idle > 0) idlePaidTick = worldTick;
        update(chunk, usable - (charge == Charge.OPERATION ? (int) operation : 0) - idle);
        return true;
    }

    private LevelChunk currentChunk() {
        if (!(host.getLevel() instanceof ServerLevel level) || !level.getServer().isSameThread()
                || host.isRemoved()) return null;
        var pos = host.getBlockPos();
        var chunk = FactoryController.loadedChunk(level, pos);
        return chunk != null && chunk.getBlockEntities().get(pos) == host
                && chunk.getBlockState(pos).is(FactoryController.BLOCK.get()) ? chunk : null;
    }

    private LevelChunk writableChunk() {
        return host.getLevel() instanceof ServerLevel level && !ControllerLifecycle.capturing(level)
                ? currentChunk() : null;
    }

    private void update(LevelChunk chunk, int next) {
        if (stored == next) return;
        stored = next;
        // Mark persistence without invoking neighbor callbacks before an admitted provider write.
        chunk.setUnsaved(true);
    }

    void load(CompoundTag tag) {
        stored = Math.clamp(tag.getInt(STORED), 0, FactoryBalance.current().capacityFe());
        idlePaidTick = tag.contains(IDLE_TICK, Tag.TAG_LONG) ? tag.getLong(IDLE_TICK) : Long.MIN_VALUE;
    }

    void save(CompoundTag tag) {
        if (stored != 0) tag.putInt(STORED, Math.min(stored, capacity(FactoryBalance.current())));
        if (idlePaidTick != Long.MIN_VALUE) tag.putLong(IDLE_TICK, idlePaidTick);
    }

    void reset() {
        stored = 0;
        idlePaidTick = Long.MIN_VALUE;
    }

    static void strip(CompoundTag tag) {
        tag.remove(STORED);
        tag.remove(IDLE_TICK);
    }

    static FactoryController.Entity controller(ControllerAccess.ProbeScope scope) {
        if (scope == null || !scope.anchored()) return null;
        var data = LiveLineData.existing(scope.level());
        var owned = data == null ? null : data.findController(scope.hostId());
        var entity = owned == null ? null : FactoryController.loaded(scope.level(), owned.controllerPos);
        return entity != null && owned.matches(entity.controllerId(), entity.ownerId(), entity.getBlockPos()) ? entity : null;
    }

    static boolean starved(ControllerAccess.ProbeScope scope) {
        if (!FactoryBalance.current().powerEnabled()) return false;
        var host = controller(scope);
        return host != null && !host.energy().canRun(scope.level().getServer().getTickCount());
    }

    void track(ServerLevel level) {
        if (trackedLevel != null && trackedLevel != level) untrack(trackedLevel);
        if (reconciliation == null) {
            trackedLevel = level;
            unpublishedTick = Long.MIN_VALUE;
            reconciliation = RECONCILIATIONS.computeIfAbsent(level.getServer(), ignored -> new Reconciliation());
            reconciliation.observe(FactoryBalance.current());
            reconciliation.add(this);
            LOADED.computeIfAbsent(level, ignored -> new LinkedHashSet<>()).add(this);
        } else {
            reconciliation.observe(FactoryBalance.current());
        }
    }

    void untrack(ServerLevel level) {
        if (trackedLevel != level) return;
        unlink();
        var entities = LOADED.get(level);
        if (entities != null && entities.remove(this) && entities.isEmpty()) LOADED.remove(level);
    }

    private void unlink() {
        reconciliation.remove(this);
        reconciliation = null;
        trackedLevel = null;
    }

    static void forget(ServerLevel level) {
        var entities = LOADED.remove(level);
        if (entities != null) entities.forEach(FactoryEnergy::unlink);
    }

    static void forget(MinecraftServer server) {
        for (var level : server.getAllLevels()) forget(level);
        RECONCILIATIONS.remove(server);
    }

    private int capacity(FactoryBalance balance) {
        if (!(host.getLevel() instanceof ServerLevel level) || !level.getServer().isSameThread()
                || reconciliation == null) return balance.capacityFe();
        reconciliation.observe(balance);
        return reconciliation.capacity;
    }

    static void reconcileConfig(MinecraftServer server, long tick, WorkBudgetGovernor governor) {
        var reconciliation = RECONCILIATIONS.get(server);
        if (reconciliation != null) reconciliation.run(tick, governor);
    }

    private static final class Reconciliation {
        private final LinkedHashSet<FactoryEnergy> buffers = new LinkedHashSet<>();
        private FactoryBalance observed = FactoryBalance.current();
        private int capacity = observed.capacityFe(), pending, visited;
        private long epoch, tick = Long.MIN_VALUE;
        private boolean running;

        void observe(FactoryBalance balance) {
            // Snapshot identity also catches enable/disable/enable between scheduler ticks.
            if (observed == balance) return;
            observed = balance;
            epoch++;
            pending = buffers.size();
            // Do not expose discarded FE if a capacity increase overtakes an unfinished shrink.
            capacity = pending == 0 ? balance.capacityFe() : Math.min(capacity, balance.capacityFe());
        }

        void add(FactoryEnergy buffer) {
            buffers.add(buffer);
            buffer.reconciledEpoch = epoch;
            if (buffer.stored > capacity) {
                buffer.reconciledEpoch--;
                pending++;
            }
        }

        void remove(FactoryEnergy buffer) {
            if (buffers.remove(buffer) && buffer.reconciledEpoch != epoch && --pending == 0) {
                capacity = observed.capacityFe();
            }
        }

        void run(long now, WorkBudgetGovernor governor) {
            if (running) return;
            observe(FactoryBalance.current());
            if (tick != now) {
                tick = now;
                visited = 0;
            }
            if (pending == 0 || visited == RECONCILES_PER_TICK) return;
            running = true;
            try (var work = governor.work(CONFIG_WORK)) {
                int limit = Math.min(RECONCILES_PER_TICK - visited, buffers.size());
                for (int i = 0; i < limit && pending > 0 && work.maintenance(1); i++) {
                    visited++;
                    var buffer = buffers.getFirst();
                    // New publications invalidate the generation, not the position of this cursor.
                    buffers.addLast(buffer);
                    if (buffer.reconciledEpoch == epoch) continue;
                    var chunk = publishedChunk(buffer, now);
                    if (chunk == null) continue;
                    buffer.update(chunk, Math.min(buffer.stored, capacity));
                    buffer.reconciledEpoch = epoch;
                    if (--pending == 0) capacity = observed.capacityFe();
                    buffer.trackedLevel.invalidateCapabilities(buffer.host.getBlockPos());
                }
            } finally {
                running = false;
            }
        }

        private LevelChunk publishedChunk(FactoryEnergy buffer, long tick) {
            var level = buffer.trackedLevel;
            var host = buffer.host;
            if (ControllerLifecycle.capturing(level)) return null;
            if (host.isRemoved() || host.getLevel() != level) {
                buffer.untrack(level);
                return null;
            }
            var pos = host.getBlockPos();
            var chunk = FactoryController.loadedChunk(level, pos);
            var installed = chunk == null ? null : chunk.getBlockEntities().get(pos);
            if (chunk != null && (!chunk.getBlockState(pos).is(FactoryController.BLOCK.get())
                    || installed != null && installed != host)) {
                buffer.untrack(level);
                return null;
            }
            if (installed == null) {
                // onLoad can precede publication. Retry on another tick, but don't keep a dead
                // registration in a shrink forever. Future insertion invalidates the position.
                if (buffer.unpublishedTick == Long.MIN_VALUE) buffer.unpublishedTick = tick;
                else if (buffer.unpublishedTick != tick) buffer.untrack(level);
                return null;
            }
            buffer.unpublishedTick = Long.MIN_VALUE;
            return chunk;
        }
    }
}
