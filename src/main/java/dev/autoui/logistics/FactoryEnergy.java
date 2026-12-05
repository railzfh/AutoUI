package dev.autoui.logistics;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.energy.IEnergyStorage;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/** The host's private FE balance, shared by all sides and all of its lines. */
public final class FactoryEnergy {
    private static final String STORED = "factory_energy_fe", IDLE_TICK = "factory_energy_idle_tick";
    private static final WeakHashMap<ServerLevel, Set<FactoryController.Entity>> LOADED = new WeakHashMap<>();
    private static final WeakHashMap<MinecraftServer, Settings> SETTINGS = new WeakHashMap<>();

    public record Snapshot(boolean enabled, int storedFe, int capacityFe) {}

    private record Settings(boolean enabled, int capacity) {}
    private enum Charge { CHECK, IDLE, OPERATION }

    private final FactoryController.Entity host;
    private int stored;
    private long idlePaidTick = Long.MIN_VALUE;
    private final IEnergyStorage input = new IEnergyStorage() {
        @Override public int receiveEnergy(int amount, boolean simulate) {
            var balance = FactoryBalance.current();
            if (!balance.powerEnabled() || amount <= 0) return 0;
            var chunk = writableChunk();
            if (chunk == null) return 0;
            int usable = Math.min(stored, balance.capacityFe());
            int accepted = Math.min(amount, balance.capacityFe() - usable);
            if (!simulate && accepted > 0) update(chunk, usable + accepted);
            return accepted;
        }

        @Override public int extractEnergy(int amount, boolean simulate) { return 0; }
        @Override public int getEnergyStored() { return Math.min(stored, getMaxEnergyStored()); }
        @Override public int getMaxEnergyStored() {
            var balance = FactoryBalance.current();
            return balance.powerEnabled() && writableChunk() != null ? balance.capacityFe() : 0;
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
        return balance.powerEnabled()
                ? new Snapshot(true, Math.min(stored, balance.capacityFe()), balance.capacityFe())
                : new Snapshot(false, 0, 0);
    }

    boolean canRun(long tick) { return charge(tick, Charge.CHECK); }
    boolean admitIdle(long tick) { return charge(tick, Charge.IDLE); }
    boolean admitOperation(long tick) { return charge(tick, Charge.OPERATION); }

    private boolean charge(long tick, Charge charge) {
        var balance = FactoryBalance.current();
        if (!balance.powerEnabled()) return true;
        if (!(host.getLevel() instanceof ServerLevel level)) return false;
        // Persist on the world clock; the scheduler's server tick counter resets on restart.
        long worldTick = level.getGameTime() + (tick - level.getServer().getTickCount());
        int idle = idlePaidTick == worldTick ? 0 : balance.idleFe();
        var levels = host.upgrades().levels();
        long operation = balance.operationFe()
                + ((long) levels.speed() + levels.throughput() + levels.array()) * balance.upgradeSurchargeFe();
        int usable = Math.min(stored, balance.capacityFe());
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
        if (stored != 0) tag.putInt(STORED, Math.min(stored, FactoryBalance.current().capacityFe()));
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
        LOADED.computeIfAbsent(level, ignored -> Collections.newSetFromMap(new WeakHashMap<>())).add(host);
    }

    void untrack(ServerLevel level) {
        var entities = LOADED.get(level);
        if (entities != null && entities.remove(host) && entities.isEmpty()) LOADED.remove(level);
    }

    static void forget(ServerLevel level) { LOADED.remove(level); }
    static void forget(MinecraftServer server) { SETTINGS.remove(server); }

    static void reconcileConfig(MinecraftServer server) {
        var balance = FactoryBalance.current();
        var previous = SETTINGS.get(server);
        if (previous != null && previous.enabled() == balance.powerEnabled()
                && previous.capacity() == balance.capacityFe()) return;
        SETTINGS.put(server, new Settings(balance.powerEnabled(), balance.capacityFe()));
        boolean invalidate = (previous != null && previous.enabled()) != balance.powerEnabled();
        for (var level : server.getAllLevels()) {
            var entities = LOADED.get(level);
            if (entities == null) continue;
            for (var host : List.copyOf(entities)) {
                var buffer = host.energy();
                var chunk = buffer.currentChunk();
                if (chunk == null) continue;
                buffer.update(chunk, Math.min(buffer.stored, balance.capacityFe()));
                if (invalidate) level.invalidateCapabilities(host.getBlockPos());
            }
        }
    }
}
