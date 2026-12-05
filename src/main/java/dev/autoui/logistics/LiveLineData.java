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
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class LiveLineData extends SavedData {
    static final String FILE_ID = "autoui_item_lines";
    static final int MAX_LINES = 8;
    private static final int VERSION = 11;
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    // The diagnostics path must never load (and therefore migrate) a dormant dimension's table.
    private static final Map<ServerLevel, LiveLineData> ACTIVE = new WeakHashMap<>();
    private final Map<UUID, PlayerLines> players = new HashMap<>();
    private final Map<BlockPos, Set<Line>> nativePositions = new HashMap<>();
    final RegistrarRegistry registrar = new RegistrarRegistry();
    final ExecutionProfile profile;

    public LiveLineData() { this(ExecutionProfile.DEFAULT); }
    LiveLineData(ExecutionProfile profile) { this.profile = Objects.requireNonNull(profile); }

    public static LiveLineData get(ServerLevel level) {
        var data = level.getDataStorage().computeIfAbsent(FACTORY, FILE_ID);
        ACTIVE.put(level, data);
        return data;
    }

    static LiveLineData existing(ServerLevel level) { return ACTIVE.get(level); }
    static void forget(ServerLevel level) { ACTIVE.remove(level); }

    void forEachOwner(BiConsumer<UUID, PlayerLines> visitor) { players.forEach(visitor); }

    PlayerLines findLines(UUID player) { return players.get(player); }

    PlayerLines editLines(UUID player) {
        return players.computeIfAbsent(player, id -> {
            setDirty();
            return new PlayerLines(profile, registrar.library(id), nativePositions);
        });
    }

    Line find(UUID player) {
        var lines = findLines(player);
        return lines == null ? null : lines.active();
    }

    Line find(UUID player, String id) {
        var lines = findLines(player);
        return lines == null ? null : lines.byId(id);
    }

    boolean nativeBound(BlockPos pos, Line except) {
        var lines = nativePositions.get(pos);
        return lines != null && (lines.size() > 1 || !lines.contains(except));
    }

    List<UUID> ownersAt(BlockPos pos) {
        return players.entrySet().stream().filter(entry -> pos.equals(entry.getValue().controllerPos))
                .map(Map.Entry::getKey).toList();
    }

    static final class PlayerLines {
        private final ExecutionProfile profile;
        private final ArrayList<Line> lines = new ArrayList<>();
        final DagHandoffIndex handoffs = new DagHandoffIndex();
        final RegistrarRegistry.Library registrar;
        private final Map<BlockPos, Set<Line>> nativePositions;
        BlockPos controllerPos;
        private int activeIndex;
        private long nextId = 1;
        private int cursor, freshCursor;

        PlayerLines(ExecutionProfile profile, RegistrarRegistry.Library registrar, Map<BlockPos, Set<Line>> nativePositions) {
            this.profile = profile;
            this.registrar = registrar;
            this.nativePositions = nativePositions;
            create();
        }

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
            return lines.stream().map(line -> new LineOverview(line.id, line.name, line.running,
                    line.hasFault(), line.telemetry.snapshot(tick).outputPerMin(), line.timingSnapshot())).toList();
        }

        boolean create() {
            if (size() >= MAX_LINES || nextId == Long.MAX_VALUE) return false;
            lines.add(new Line(nextId++, "", profile, handoffs, nativePositions));
            activate(size() - 1);
            return true;
        }

        void deleteActive() {
            var removed = lines.remove(activeIndex);
            registrar.removeLine(removed.id);
            RegistrarGraphEdits.dropUnreferencedLosses(this);
            handoffs.remove(removed, removed.dag);
            removed.indexNative(removed.dag, false);
            removed.releaseTiming();
            if (activeIndex < cursor) cursor--;
            cursor %= size();
            if (activeIndex < freshCursor) freshCursor--;
            freshCursor %= size();
            activeIndex = Math.min(activeIndex, size() - 1);
            active().graphRevision = UUID.randomUUID();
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

    static final class Line {
        final String id;
        final ExecutionProfile profile;
        private final DagHandoffIndex handoffs;
        private final Map<BlockPos, Set<Line>> nativePositions;
        String name;
        DagLineState dag = DagLineState.empty();
        UUID graphRevision = UUID.randomUUID();
        final LineTelemetry telemetry = new LineTelemetry();
        LineTimingRegistry.Binding timing;
        long nextTurn;
        DagStart start;
        boolean running, autoResume, desiredRunning;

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
        }

        Line detached() { return new Line(this); }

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
        var data = new LiveLineData();
        if (!tag.contains("version", Tag.TAG_INT) || tag.getInt("version") != VERSION) {
            LOGGER.warn("Resetting AutoUI SavedData '{}': unsupported schema {} (expected {}). No world blocks or player inventory were changed.",
                    FILE_ID, tag.contains("version", Tag.TAG_INT) ? tag.getInt("version") : "unversioned", VERSION);
            data.setDirty();
            return data;
        }
        var savedGraphs = new HashMap<Line, CompoundTag>();
        for (var element : tag.getList("players", Tag.TAG_COMPOUND)) {
            var playerTag = (CompoundTag) element;
            if (!playerTag.hasUUID("owner")) continue;
            var owner = playerTag.getUUID("owner");
            if (data.players.containsKey(owner)) continue;
            var owned = new PlayerLines(data.profile, data.registrar.library(owner), data.nativePositions);
            if (playerTag.contains("controller_pos", Tag.TAG_LONG)) {
                owned.controllerPos = BlockPos.of(playerTag.getLong("controller_pos"));
            }
            var saved = playerTag.getList("lines", Tag.TAG_COMPOUND);
            if (!saved.isEmpty()) {
                owned.lines.clear();
                owned.nextId = Math.max(1, playerTag.getLong("next_id"));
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
                    var line = new Line(id, lineTag.getString("name"), data.profile, owned.handoffs, data.nativePositions);
                    line.installGraph(DagLineStore.read(lineTag, registries));
                    if (line.dag.valid() && !line.dag.devices.isEmpty()) savedGraphs.put(line, lineTag.getCompound("dag"));
                    line.autoResume = lineTag.getBoolean("auto_resume");
                    line.desiredRunning = line.autoResume && line.dag.valid() && line.dag.lossEdge() < 0
                            && lineTag.getBoolean("desired_running");
                    owned.lines.add(line);
                }
                owned.activeIndex = Math.clamp(playerTag.getInt("active_index"), 0, owned.size() - 1);
            }
            owned.registrar.load(playerTag.getCompound("registrar"),
                    owned.lines.stream().map(line -> line.id).collect(Collectors.toUnmodifiableSet()));
            data.players.put(owner, owned);
        }
        data.players.forEach((id, owned) -> {
            for (var line : owned.lines) {
                if (savedGraphs.containsKey(line) && !RegistrarGraphEdits.savedBindingsValid(data, owned, line)) {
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
        tag.putInt("version", VERSION);
        var owners = new ListTag();
        players.forEach((owner, lines) -> {
            var playerTag = new CompoundTag();
            playerTag.putUUID("owner", owner);
            if (lines.controllerPos != null) playerTag.putLong("controller_pos", lines.controllerPos.asLong());
            playerTag.putInt("active_index", lines.activeIndex);
            playerTag.putLong("next_id", lines.nextId);
            playerTag.put("registrar", lines.registrar.save());
            var saved = new ListTag();
            lines.lines.forEach(line -> saved.add(writeLine(line, registries)));
            playerTag.put("lines", saved);
            owners.add(playerTag);
        });
        tag.put("players", owners);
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
