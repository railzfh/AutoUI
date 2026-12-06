package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.telemetry.LineTelemetry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class LiveLineData extends SavedData {
    static final String FILE_ID = "autoui_item_lines";
    static final int MAX_LINES = 8;
    private static final int WAVE_25_VERSION = 12, VERSION = 13;
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    // The diagnostics path must never load (and therefore migrate) a dormant dimension's table.
    private static final Map<ServerLevel, LiveLineData> ACTIVE = new WeakHashMap<>();
    private final Map<UUID, PlayerLines> controllers = new HashMap<>();
    private final Map<BlockPos, PlayerLines> controllerPositions = new HashMap<>();
    private final ArrayDeque<DismantleDrop> drops = new ArrayDeque<>();
    private final CompoundTag quarantined;
    private boolean retryingDrops;
    final RegistrarRegistry registrar = new RegistrarRegistry();
    final ExecutionProfile profile;
    final boolean balanceManaged;

    public LiveLineData() { this(ExecutionProfile.DEFAULT, null, true); }
    LiveLineData(ExecutionProfile profile) { this(profile, null, false); }

    private LiveLineData(ExecutionProfile profile, CompoundTag quarantined, boolean balanceManaged) {
        this.profile = Objects.requireNonNull(profile);
        this.quarantined = quarantined;
        this.balanceManaged = balanceManaged;
    }

    @Override
    public void setDirty(boolean dirty) { super.setDirty(dirty && quarantined == null); }

    public static LiveLineData get(ServerLevel level) {
        var data = level.getDataStorage().computeIfAbsent(FACTORY, FILE_ID);
        ACTIVE.put(level, data);
        return data;
    }

    static LiveLineData existing(ServerLevel level) { return ACTIVE.get(level); }
    static void forget(ServerLevel level) { ACTIVE.remove(level); }

    Collection<PlayerLines> controllers() { return Collections.unmodifiableCollection(controllers.values()); }
    PlayerLines findController(UUID controllerId) { return controllers.get(controllerId); }
    PlayerLines controllerAt(BlockPos pos) { return controllerPositions.get(pos); }

    PlayerLines registerController(UUID controllerId, UUID ownerId, BlockPos pos) {
        if (quarantined != null) return null;
        Objects.requireNonNull(controllerId);
        Objects.requireNonNull(ownerId);
        Objects.requireNonNull(pos);
        var previous = findController(controllerId);
        if (previous != null) return previous.matches(controllerId, ownerId, pos) ? previous : null;
        if (controllerPositions.containsKey(pos) || !DagLineStore.validPosition(pos)) return null;
        var hosted = new PlayerLines(profile, registrar.library(controllerId), controllerId, ownerId, pos);
        controllers.put(controllerId, hosted);
        controllerPositions.put(hosted.controllerPos, hosted);
        setDirty();
        return hosted;
    }

    boolean removeController(PlayerLines hosted) {
        if (controllerPositions.get(hosted.controllerPos) != hosted || !controllers.remove(hosted.controllerId, hosted)) return false;
        controllerPositions.remove(hosted.controllerPos, hosted);
        hosted.registrar.destroy();
        hosted.permissions = ControllerAcl.EMPTY;
        hosted.nativePositions.clear();
        for (var line : hosted.lines) {
            hosted.handoffs.remove(line, line.dag);
            line.graphRevision = UUID.randomUUID();
        }
        setDirty();
        return true;
    }

    private record DismantleDrop(BlockPos pos, ItemStack stack, UUID recoveryOwner) {
        boolean pay(ServerLevel level) {
            if (FactoryController.loadedChunk(level, pos) == null || ControllerLifecycle.capturing(level)) return false;
            if (recoveryOwner != null) return returnToOriginalOwner(level);
            var item = new ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, stack.copy());
            item.setDefaultPickUpDelay();
            return level.addFreshEntity(item);
        }

        private boolean returnToOriginalOwner(ServerLevel level) {
            var player = level.getServer().getPlayerList().getPlayer(recoveryOwner);
            if (!ControllerAccess.canAct(player) || player.serverLevel() != level
                    || !ControllerAccess.inRange(pos, player.blockPosition(), 4)) return false;
            var inventory = player.getInventory();
            int slot = inventory.getSlotWithRemainingSpace(stack);
            if (slot < 0) slot = inventory.getFreeSlot();
            if (slot < 0) return false;
            var existing = inventory.getItem(slot);
            int count = Math.min(stack.getCount(), stack.getMaxStackSize() - existing.getCount());
            if (count <= 0) return false;
            inventory.setItem(slot, stack.copyWithCount(existing.getCount() + count));
            inventory.setChanged();
            stack.shrink(count);
            return stack.isEmpty();
        }
    }

    void dropAt(ServerLevel level, BlockPos pos, ItemStack stack, UUID recoveryOwner) {
        var drop = new DismantleDrop(pos, stack, recoveryOwner);
        if (!drop.pay(level)) {
            // A canceled spawn or unloaded chunk does not destroy confirmed escrow.
            drops.addLast(drop);
            setDirty();
        }
    }

    void retryDrops(ServerLevel level) {
        if (retryingDrops) return;
        retryingDrops = true;
        try {
            for (int attempts = Math.min(drops.size(), 16); attempts > 0; attempts--) {
                var drop = drops.removeFirst();
                int before = drop.stack().getCount();
                if (drop.pay(level)) {
                    setDirty();
                } else {
                    drops.addLast(drop);
                    if (before != drop.stack().getCount()) setDirty();
                }
            }
        } finally {
            retryingDrops = false;
        }
    }

    Line find(UUID controllerId) {
        var lines = findController(controllerId);
        return lines == null ? null : lines.active();
    }

    Line find(UUID controllerId, String id) {
        var lines = findController(controllerId);
        return lines == null ? null : lines.byId(id);
    }

    static final class PlayerLines {
        private ExecutionProfile profile, deferredProfile;
        private FactoryBalance appliedBalance;
        private ControllerUpgrades.State appliedUpgrades;
        private final ArrayList<Line> lines = new ArrayList<>();
        final DagHandoffIndex handoffs = new DagHandoffIndex();
        final RegistrarRegistry.Library registrar;
        private final Map<BlockPos, Set<Line>> nativePositions = new HashMap<>();
        final UUID controllerId, ownerId;
        final BlockPos controllerPos;
        final ControllerUpgrades.Stored upgrades = new ControllerUpgrades.Stored();
        ControllerAcl permissions = ControllerAcl.EMPTY;
        ControllerLifecycle.PendingDismantle pendingDismantle = ControllerLifecycle.PendingDismantle.NONE;
        ItemStack pendingControllerDrop = ItemStack.EMPTY;
        private int activeIndex;
        private long nextId = 1;
        private int cursor, freshCursor;

        PlayerLines(ExecutionProfile profile, RegistrarRegistry.Library registrar, UUID controllerId, UUID ownerId, BlockPos pos) {
            this.profile = profile;
            this.registrar = registrar;
            this.controllerId = controllerId;
            this.ownerId = ownerId;
            this.controllerPos = pos.immutable();
            create();
        }

        boolean matches(UUID id, UUID owner, BlockPos pos) {
            return controllerId.equals(id) && ownerId.equals(owner) && controllerPos.equals(pos);
        }

        ExecutionProfile profile() { return profile; }

        void refreshProfile(FactoryBalance balance, ControllerUpgrades.State upgrades) {
            if (balance == appliedBalance && upgrades.equals(appliedUpgrades)) return;
            var levels = upgrades.levels();
            updateProfile(ExecutionProfile.controller(balance.speedTicks(levels.speed()), balance.throughputMultiplier(levels.throughput()),
                    balance.arrayMembers(levels.array()), balance.radius(upgrades.rangeTier())));
            appliedBalance = balance;
            appliedUpgrades = upgrades;
        }

        void updateProfile(ExecutionProfile next) {
            if (profile.equals(next)) {
                deferredProfile = null;
            } else if (lines.stream().anyMatch(line -> line.dag.dispatching)) {
                // A capability can reenter the server mid-write. Let the admitted settlement finish.
                deferredProfile = next;
            } else {
                profile = next;
                deferredProfile = null;
                for (var line : lines) line.updateProfile(next);
            }
        }

        void settleProfile() {
            if (deferredProfile != null) updateProfile(deferredProfile);
        }

        boolean profilePending() { return deferredProfile != null; }

        boolean nativeBound(BlockPos pos, Line except) { return bound(nativePositions, pos, except); }

        int size() { return lines.size(); }
        Line active() { return lines.get(activeIndex); }

        Line byId(String id) {
            for (var line : lines) if (line.id.equals(id)) return line;
            return null;
        }

        LineSelection selection() {
            var line = active();
            return new LineSelection(line.id, line.name, activeIndex, size(),
                    size() > 1 && !line.running && !line.hasPendingItems());
        }

        void selectRelative(int offset) { activate(Math.floorMod(activeIndex + offset, size())); }

        boolean select(String id) {
            for (int i = 0; i < size(); i++) {
                if (lines.get(i).id.equals(id)) {
                    activate(i);
                    return true;
                }
            }
            return false;
        }

        List<LineOverview> overview(long tick) {
            return overview(tick, false);
        }

        List<LineOverview> overview(long tick, boolean starved) {
            return lines.stream().map(line -> new LineOverview(line.id, line.name, line.running && !starved,
                    line.hasFault(), line.telemetry.snapshot(tick).outputPerMin(), line.timingSnapshot())).toList();
        }

        boolean create() {
            if (size() >= MAX_LINES || nextId == Long.MAX_VALUE) return false;
            lines.add(new Line(nextId++, "", profile, handoffs, nativePositions));
            activate(size() - 1);
            return true;
        }

        void deleteActive() { delete(active()); }

        boolean delete(Line removed) {
            int index = lines.indexOf(removed);
            if (index < 0 || lines.size() == 1) return false;
            lines.remove(index);
            registrar.removeLine(removed.id);
            RegistrarGraphEdits.dropUnreferencedLosses(this);
            handoffs.remove(removed, removed.dag);
            removed.indexNative(removed.dag, false);
            removed.releaseTiming();
            if (index < cursor) cursor--;
            cursor %= size();
            if (index < freshCursor) freshCursor--;
            freshCursor %= size();
            activeIndex = Math.min(activeIndex - (index < activeIndex ? 1 : 0), size() - 1);
            return true;
        }

        private void activate(int index) {
            if (index != activeIndex) {
                activeIndex = index;
                active().graphRevision = UUID.randomUUID();
            }
        }

        Line nextLine(Set<Line> scheduled, Predicate<Line> eligible) {
            return nextLine(scheduled, eligible, false);
        }

        Line nextLine(Set<Line> scheduled, Predicate<Line> eligible, boolean firstAccess) {
            // Empty-budget visits later in the tick must not advance the next first-access grant.
            int pos = firstAccess ? freshCursor : cursor;
            for (int i = 0; i < size(); i++) {
                var line = lines.get(pos);
                pos = (pos + 1) % size();
                if (!scheduled.contains(line) && eligible.test(line)) {
                    if (firstAccess) freshCursor = pos;
                    else cursor = pos;
                    return line;
                }
            }
            return null;
        }

        List<Line> all() { return lines; }
    }

    private static boolean bound(Map<BlockPos, Set<Line>> positions, BlockPos pos, Line except) {
        var lines = positions.get(pos);
        return lines != null && (lines.size() > 1 || !lines.contains(except));
    }

    static final class Line {
        final String id;
        ExecutionProfile profile;
        private final DagHandoffIndex handoffs;
        private final Map<BlockPos, Set<Line>> nativePositions;
        String name;
        DagLineState dag = DagLineState.empty();
        UUID graphRevision = UUID.randomUUID();
        final LineTelemetry telemetry = new LineTelemetry();
        LineTimingRegistry.Binding timing;
        long nextTurn;
        DagStart start;
        ControllerLifecycle.Dismantle dismantle;
        boolean running, autoResume, desiredRunning, powerPaused;

        Line(long number, String name) { this(number, name, ExecutionProfile.DEFAULT); }

        Line(long number, String name, ExecutionProfile profile) {
            this(number, name, profile, null, null);
        }

        private Line(long number, String name, ExecutionProfile profile, DagHandoffIndex handoffs,
                     Map<BlockPos, Set<Line>> nativePositions) {
            this.id = "line-" + number;
            this.profile = profile;
            this.handoffs = handoffs;
            this.nativePositions = nativePositions;
            var clean = LineSelection.cleanName(name);
            this.name = clean.isEmpty() ? "Line " + number : clean;
        }

        private Line(Line original) {
            id = original.id;
            name = original.name;
            profile = original.profile;
            handoffs = null;
            nativePositions = null;
            dag = original.dag;
            graphRevision = original.graphRevision;
            running = original.running;
            autoResume = original.autoResume;
            desiredRunning = original.desiredRunning;
            powerPaused = original.powerPaused;
        }

        Line detached() { return new Line(this); }

        private void updateProfile(ExecutionProfile next) {
            int delay = next.intervalTicks() - profile.intervalTicks();
            if (nextTurn > 0) nextTurn = Math.max(0, nextTurn + delay);
            profile = next;
            dag.resetProfileObservations();
        }

        void settleDismantle() {
            if (dismantle != null) dismantle.settle(this);
        }

        int pendingCount() { return dag.pendingCount(); }
        boolean hasPendingItems() { return pendingCount() > 0 || dag.invalidTransit != null; }

        void installGraph(DagLineState next) {
            indexNative(dag, false);
            if (handoffs != null) {
                handoffs.remove(this, dag);
                handoffs.add(this, next);
            }
            dag = next;
            indexNative(dag, true);
            graphRevision = UUID.randomUUID();
        }

        void markLost(int node, int member) {
            if (member == 0 && handoffs != null) handoffs.removeNode(this, node, dag.devices.get(node).pos());
            dag.markLost(node, member);
            graphRevision = UUID.randomUUID();
        }

        private void indexNative(DagLineState state, boolean add) {
            if (nativePositions == null) return;
            RegistrarGraphEdits.forEach(state, (slot, binding) -> {
                if (binding.deviceId() != null) return;
                var pos = binding.pos();
                if (add) nativePositions.computeIfAbsent(pos, ignored -> new HashSet<>()).add(this);
                else {
                    var lines = nativePositions.get(pos);
                    if (lines != null) {
                        lines.remove(this);
                        if (lines.isEmpty()) nativePositions.remove(pos);
                    }
                }
            });
        }

        void handoffWritten(ProbeScope scope, DagGraph.Edge edge, long tick) {
            if (handoffs != null) handoffs.written(scope, this, edge, tick);
        }

        void handoffHint(DagGraph.Edge edge, long tick) {
            if (handoffs != null) handoffs.hintWritten(this, edge, tick);
        }

        void releaseTiming() {
            if (timing != null) timing.registry().release(this);
        }

        LineTimingSnapshot timingSnapshot() {
            return timing == null ? LineTimingSnapshot.EMPTY : timing.profiler().snapshot();
        }

        private boolean hasFault() {
            return hasPendingItems() || dag.hasFault();
        }
    }

    static LiveLineData load(CompoundTag tag, HolderLookup.Provider registries) {
        boolean hasVersion = tag.contains("version", Tag.TAG_INT);
        int version = hasVersion ? tag.getInt("version") : 0;
        if (version > VERSION || !hasVersion && tag.contains("version")) {
            LOGGER.error("Quarantining AutoUI SavedData '{}': unreadable schema {} (supported: {} and {}). "
                            + "Controllers are disabled in this dimension; the original data will not be overwritten.",
                    FILE_ID, hasVersion ? version : "non-integer", WAVE_25_VERSION, VERSION);
            // Minecraft treats a failed deserializer as absent data and allows a new table to replace it.
            return new LiveLineData(ExecutionProfile.DEFAULT, tag.copy(), false);
        }
        var data = new LiveLineData();
        if (version < WAVE_25_VERSION) {
            LOGGER.warn("Resetting AutoUI SavedData '{}': legacy schema {} (supported: {} and {}). "
                            + "No world blocks or player inventory were changed.",
                    FILE_ID, hasVersion ? version : "unversioned", WAVE_25_VERSION, VERSION);
            data.setDirty();
            return data;
        }
        var savedGraphs = new HashMap<Line, CompoundTag>();
        for (var element : tag.getList("controllers", Tag.TAG_COMPOUND)) {
            var hostTag = (CompoundTag) element;
            if (!hostTag.hasUUID("controller_id") || !hostTag.hasUUID("owner")
                    || !hostTag.contains("controller_pos", Tag.TAG_LONG)) continue;
            var controllerId = hostTag.getUUID("controller_id");
            var owner = hostTag.getUUID("owner");
            var pos = BlockPos.of(hostTag.getLong("controller_pos"));
            if (data.controllers.containsKey(controllerId) || data.controllerPositions.containsKey(pos) || !DagLineStore.validPosition(pos)) {
                LOGGER.warn("Ignoring conflicting AutoUI controller {} at {}", controllerId, pos);
                continue;
            }
            var owned = new PlayerLines(data.profile, data.registrar.library(controllerId), controllerId, owner, pos);
            owned.upgrades.load(hostTag.getCompound("upgrades"), registries);
            owned.pendingDismantle = ControllerLifecycle.PendingDismantle.read(hostTag.getString("pending_dismantle"));
            if (owned.pendingDismantle == ControllerLifecycle.PendingDismantle.WORLD) {
                var stack = ItemStack.parseOptional(registries, hostTag.getCompound("pending_controller_drop"));
                if (stack.getCount() == 1 && ControllerLevelLoot.isController(stack)) owned.pendingControllerDrop = stack;
            }
            owned.permissions = ControllerAcl.read(hostTag.getCompound("acl"));
            var saved = hostTag.getList("lines", Tag.TAG_COMPOUND);
            if (!saved.isEmpty()) {
                owned.lines.clear();
                owned.nextId = Math.max(1, hostTag.getLong("next_id"));
                int count = Math.min(saved.size(), MAX_LINES);
                for (int i = 0; i < count; i++) {
                    long id = readLineNumber(saved.getCompound(i).getString("id"));
                    if (id > 0) owned.nextId = Math.max(owned.nextId, id + 1);
                }
                for (int i = 0; i < count; i++) {
                    var lineTag = saved.getCompound(i);
                    long id = readLineNumber(lineTag.getString("id"));
                    if (id <= 0 || owned.byId("line-" + id) != null) {
                        if (owned.nextId == Long.MAX_VALUE) owned.nextId = 1;
                        while (owned.byId("line-" + owned.nextId) != null) owned.nextId++;
                        id = owned.nextId++;
                    }
                    var line = new Line(id, lineTag.getString("name"), data.profile, owned.handoffs, owned.nativePositions);
                    line.installGraph(DagLineStore.read(lineTag, registries));
                    if (line.dag.valid() && !line.dag.devices.isEmpty()) savedGraphs.put(line, lineTag.getCompound("dag"));
                    line.autoResume = lineTag.getBoolean("auto_resume");
                    line.desiredRunning = line.autoResume && line.dag.valid() && line.dag.lossEdge() < 0
                            && lineTag.getBoolean("desired_running");
                    owned.lines.add(line);
                }
                owned.activeIndex = Math.clamp(hostTag.getInt("active_index"), 0, owned.size() - 1);
            }
            owned.registrar.load(hostTag.getCompound("registrar"),
                    owned.lines.stream().map(line -> line.id).collect(Collectors.toUnmodifiableSet()));
            data.controllers.put(controllerId, owned);
            data.controllerPositions.put(pos, owned);
        }
        data.controllers.forEach((id, owned) -> {
            for (var line : owned.lines) {
                if (savedGraphs.containsKey(line) && !RegistrarGraphEdits.savedBindingsValid(owned, line)) {
                    LOGGER.warn("Quarantining AutoUI canvas {} with inconsistent registrar bindings for {}", line.id, id);
                    var quarantined = new DagLineState(savedGraphs.get(line), null);
                    quarantined.transit.putAll(line.dag.transit);
                    line.installGraph(quarantined);
                    line.desiredRunning = false;
                    data.setDirty();
                }
                if (line.dag.valid()) {
                    var scope = owned.registrar.scope(line.id);
                    for (var array : List.copyOf(scope.arrays())) {
                        var binding = line.dag.devices.get(array.node());
                        if (array.node() != -1 && (binding == null || binding.deviceId() == null || !binding.block().equals(array.block()))) {
                            scope.bindArray(array.id(), -1, array.block());
                            data.setDirty();
                        }
                    }
                }
            }
        });
        for (var element : tag.getList("dismantle_drops", Tag.TAG_COMPOUND)) {
            var row = (CompoundTag) element;
            if (!row.contains("pos", Tag.TAG_LONG)) continue;
            var pos = BlockPos.of(row.getLong("pos"));
            if (!DagLineStore.validPosition(pos)) continue;
            var stack = ItemStack.parseOptional(registries, row.getCompound("stack"));
            if (row.contains("recovery_owner") && !row.hasUUID("recovery_owner")) continue;
            var owner = row.hasUUID("recovery_owner") ? row.getUUID("recovery_owner") : null;
            if (!stack.isEmpty()) data.drops.addLast(new DismantleDrop(pos, stack, owner));
        }
        if (version == WAVE_25_VERSION) data.setDirty();
        return data;
    }

    private static long readLineNumber(String id) {
        if (!id.startsWith("line-")) return 0;
        try {
            long number = Long.parseLong(id.substring(5));
            return number > 0 && number < Long.MAX_VALUE && ("line-" + number).equals(id) ? number : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        if (quarantined != null) return quarantined.copy();
        tag.putInt("version", VERSION);
        var hosts = new ListTag();
        controllers.forEach((id, lines) -> {
            var hostTag = new CompoundTag();
            hostTag.putUUID("controller_id", id);
            hostTag.putUUID("owner", lines.ownerId);
            hostTag.putLong("controller_pos", lines.controllerPos.asLong());
            hostTag.putInt("active_index", lines.activeIndex);
            hostTag.putLong("next_id", lines.nextId);
            hostTag.put("upgrades", lines.upgrades.save(registries));
            if (lines.pendingDismantle != ControllerLifecycle.PendingDismantle.NONE)
                hostTag.putString("pending_dismantle", lines.pendingDismantle.tag);
            if (lines.pendingDismantle == ControllerLifecycle.PendingDismantle.WORLD && !lines.pendingControllerDrop.isEmpty())
                hostTag.put("pending_controller_drop", lines.pendingControllerDrop.saveOptional(registries));
            hostTag.put("acl", lines.permissions.save());
            hostTag.put("registrar", lines.registrar.save());
            var saved = new ListTag();
            lines.lines.forEach(line -> saved.add(writeLine(line, registries)));
            hostTag.put("lines", saved);
            hosts.add(hostTag);
        });
        tag.put("controllers", hosts);
        if (!drops.isEmpty()) {
            var pending = new ListTag();
            for (var drop : drops) {
                var row = new CompoundTag();
                row.putLong("pos", drop.pos().asLong());
                row.put("stack", drop.stack().saveOptional(registries));
                if (drop.recoveryOwner() != null) row.putUUID("recovery_owner", drop.recoveryOwner());
                pending.add(row);
            }
            tag.put("dismantle_drops", pending);
        }
        return tag;
    }

    private static CompoundTag writeLine(Line line, HolderLookup.Provider registries) {
        var tag = new CompoundTag();
        tag.putString("id", line.id);
        tag.putString("name", line.name);
        if (line.autoResume) {
            tag.putBoolean("auto_resume", true);
            if (line.desiredRunning) tag.putBoolean("desired_running", true);
        }
        DagLineStore.write(tag, line.dag, registries);
        return tag;
    }
}
