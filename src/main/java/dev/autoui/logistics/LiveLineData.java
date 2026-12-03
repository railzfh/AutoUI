package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Devices;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.GroupMember;
import dev.autoui.logistics.LiveLineNetwork.GroupReading;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.MachineBinding;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.LiveLineNetwork.MachineKind;
import dev.autoui.logistics.LiveLineNetwork.RelayReading;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.TargetDistribution;
import dev.autoui.logistics.LiveLineNetwork.Telemetry;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.media.MediaLineSection;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

public final class LiveLineData extends SavedData {
    static final String FILE_ID = "autoui_item_lines";
    static final int MAX_LINES = 8;
    static final ResourceLocation FURNACE = ResourceLocation.withDefaultNamespace("furnace");
    static final ResourceLocation ENRICHMENT_CHAMBER = ResourceLocation.fromNamespaceAndPath("mekanism", "enrichment_chamber");
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    private final Map<UUID, PlayerLines> players = new HashMap<>();

    public static LiveLineData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, FILE_ID);
    }

    PlayerLines findLines(UUID player) { return players.get(player); }
    PlayerLines editLines(UUID player) { return players.computeIfAbsent(player, id -> new PlayerLines()); }
    Line find(UUID player) {
        var lines = findLines(player);
        return lines == null ? null : lines.active();
    }
    Line find(UUID player, String id) {
        var lines = findLines(player);
        return lines == null ? null : lines.byId(id);
    }
    Line edit(UUID player) { return editLines(player).active(); }

    List<UUID> ownersAt(BlockPos pos) {
        return players.entrySet().stream().filter(entry -> pos.equals(entry.getValue().controllerPos)).map(Map.Entry::getKey).toList();
    }

    public MediaLineSection activeMedia(UUID owner, String expectedLine) {
        var line = find(owner);
        return line != null && line.id.equals(expectedLine) ? line.media : null;
    }

    static final class PlayerLines {
        private final ArrayList<Line> lines = new ArrayList<>();
        BlockPos controllerPos;
        private int activeIndex;
        private long nextId = 1;
        private int cursor;
        int mediaCursor;

        PlayerLines() { create(); }

        int size() { return lines.size(); }
        Line active() { return lines.get(activeIndex); }

        Line byId(String id) {
            for (var line : lines) if (line.id.equals(id)) return line;
            return null;
        }

        LineSelection selection() {
            var line = active();
            return new LineSelection(line.id, line.name, activeIndex, size(),
                    size() > 1 && !line.running && !line.media.hasRunning() && !line.hasPendingItems() && line.relay == null,
                    line.dag != null);
        }

        void selectRelative(int offset) { activeIndex = Math.floorMod(activeIndex + offset, size()); }

        boolean select(String id) {
            for (int i = 0; i < size(); i++) {
                if (lines.get(i).id.equals(id)) {
                    activeIndex = i;
                    return true;
                }
            }
            return false;
        }

        List<LineOverview> overview(long tick) {
            return lines.stream().map(line -> new LineOverview(line.id, line.name, line.running || line.media.hasRunning(), line.hasFault(),
                    line.telemetry.snapshot(tick).outputPerMin(), line.timingSnapshot())).toList();
        }

        boolean create() {
            if (size() >= MAX_LINES || nextId == Long.MAX_VALUE) return false;
            lines.add(new Line(nextId++, ""));
            activeIndex = size() - 1;
            return true;
        }

        void deleteActive() {
            lines.remove(activeIndex).releaseTiming();
            if (activeIndex < cursor) cursor--;
            cursor %= size();
            activeIndex = Math.min(activeIndex, size() - 1);
        }

        Line nextItem(Set<Line> scheduled, Predicate<Line> eligible) {
            for (int i = 0; i < size(); i++) {
                var line = lines.get(cursor);
                cursor = (cursor + 1) % size();
                if (!scheduled.contains(line) && eligible.test(line)) return line;
            }
            return null;
        }

        List<Line> all() { return lines; }
    }

    static final class Line {
        static final int LEGACY_RELAY_LIMIT = 27;
        static final int MAX_SOURCES = 64;
        static final int MAX_TARGETS = 64;
        static final int MAX_MACHINES = 64;
        final String id;
        String name;
        Endpoint source;
        final ArrayList<Endpoint> additionalSources = new ArrayList<>();
        int nextSource;
        int nextSourceCheck;
        final LinkedHashMap<BlockPos, Availability> sourceAvailability = new LinkedHashMap<>();
        BlockPos lastSourceFault;
        Availability sourceFault = Availability.UNKNOWN;
        Endpoint target;
        final ArrayList<Endpoint> additionalTargets = new ArrayList<>();
        int nextTarget;
        int nextTargetCheck;
        final LinkedHashMap<BlockPos, Availability> targetAvailability = new LinkedHashMap<>();
        BlockPos lastTargetFault;
        Availability targetFault = Availability.UNKNOWN;
        TargetDistribution distribution = TargetDistribution.PRIORITY;
        ResourceLocation sourceBlockId, targetBlockId;
        BlockPos machine;
        final ArrayList<BlockPos> additionalMachines = new ArrayList<>();
        int nextMachineFeed;
        int nextMachineOutput;
        int nextMachineCheck;
        final LinkedHashMap<BlockPos, Availability> machineAvailability = new LinkedHashMap<>();
        BlockPos lastMachineFault;
        Availability machineFault = Availability.UNKNOWN;
        private final Map<BlockPos, MachineState> machineActivity = new HashMap<>();
        private int litMachines;
        private int idleMachines;
        final Map<BlockPos, FeedSweep> machineSources = new HashMap<>();
        MachineKind machineKind = MachineKind.UNKNOWN;
        ResourceLocation machineBlockId;
        Direction machineInputSide = Direction.UP;
        Direction machineOutputSide = Direction.DOWN;
        ItemFilter filter = ItemFilter.ALLOW_ALL;
        BlockPos relay;
        int relayThreshold = 21;
        ControlSource controlSource = ControlSource.TARGET;
        ControlCompare controlCompare = ControlCompare.AT_LEAST;
        final Leg feed = new Leg();
        final Leg output = new Leg();
        final LineTelemetry telemetry = new LineTelemetry();
        final MediaLineSection media = new MediaLineSection(this::releaseTiming);
        DagLineState dag;
        LineTimingRegistry.Binding timing;
        MachineState machineState = MachineState.UNKNOWN;
        Devices devices = Devices.UNKNOWN;
        Telemetry deviceTelemetry = Telemetry.UNKNOWN;
        Route route = Route.DIRECT;
        boolean running, autoResume, desiredRunning;

        Line(long number, String name) {
            this.id = "line-" + number;
            var clean = LineSelection.cleanName(name);
            this.name = clean.isEmpty() ? "Line " + number : clean;
        }

        void setMachine(BlockPos pos, ResourceLocation blockId) {
            if (pos == null) additionalMachines.clear();
            machine = pos;
            machineBlockId = blockId;
            if (blockId == null) machineKind = MachineKind.UNKNOWN;
            else if (ENRICHMENT_CHAMBER.equals(blockId)) machineKind = MachineKind.ENRICHMENT_CHAMBER;
            else if (FURNACE.equals(blockId) || ResourceLocation.withDefaultNamespace("blast_furnace").equals(blockId)
                    || ResourceLocation.withDefaultNamespace("smoker").equals(blockId)) machineKind = MachineKind.FURNACE;
            else machineKind = MachineKind.GENERIC;
            machineInputSide = Direction.UP;
            machineOutputSide = Direction.DOWN;
            resetMachineObservations();
        }

        void stop() {
            running = desiredRunning = false;
            resetResults();
        }

        void resetResults() {
            feed.result = output.result = new Result(Status.WAITING, 0);
        }

        int pendingCount() { return feed.pending.getCount() + output.pending.getCount() + (dag == null ? 0 : dag.pendingCount()); }
        boolean hasPendingItems() { return pendingCount() > 0 || dag != null && dag.invalidTransit != null; }

        int sourceCount() { return source == null ? 0 : additionalSources.size() + 1; }
        Endpoint sourceAt(int index) { return index == 0 ? source : additionalSources.get(index - 1); }
        int targetCount() { return target == null ? 0 : additionalTargets.size() + 1; }
        Endpoint targetAt(int index) { return index == 0 ? target : additionalTargets.get(index - 1); }
        int machineCount() { return machine == null ? 0 : additionalMachines.size() + 1; }
        BlockPos machineAt(int index) { return index == 0 ? machine : additionalMachines.get(index - 1); }

        List<Endpoint> additionalContainers(GroupKind kind) {
            return switch (kind) {
                case SOURCE -> additionalSources;
                case TARGET -> additionalTargets;
                case MACHINE -> throw new IllegalArgumentException("Machine members share their port faces");
            };
        }

        List<GroupMember> memberDetails(GroupKind kind) {
            int count = switch (kind) {
                case SOURCE -> sourceCount();
                case MACHINE -> machineCount();
                case TARGET -> targetCount();
            };
            var availability = switch (kind) {
                case SOURCE -> sourceAvailability;
                case MACHINE -> machineAvailability;
                case TARGET -> targetAvailability;
            };
            var result = new ArrayList<GroupMember>(count);
            for (int i = 0; i < count; i++) {
                var endpoint = switch (kind) {
                    case SOURCE -> sourceAt(i);
                    case MACHINE -> new Endpoint(machineAt(i), machineInputSide);
                    case TARGET -> targetAt(i);
                };
                result.add(new GroupMember(endpoint, availability.getOrDefault(endpoint.pos(), Availability.UNKNOWN), i == 0));
            }
            return result;
        }

        void resetSourceObservations() {
            nextSource = 0;
            nextSourceCheck = 0;
            sourceAvailability.clear();
            lastSourceFault = null;
            sourceFault = Availability.UNKNOWN;
        }

        void resetTargetObservations() {
            nextTarget = nextTargetCheck = 0;
            targetAvailability.clear();
            lastTargetFault = null;
            targetFault = Availability.UNKNOWN;
        }

        void resetMachineCursors() { nextMachineOutput = nextMachineFeed = nextMachineCheck = 0; }

        void resetMachineObservations() {
            resetMachineCursors();
            machineAvailability.clear();
            machineActivity.clear();
            litMachines = idleMachines = 0;
            machineState = MachineState.UNKNOWN;
            lastMachineFault = null;
            machineFault = Availability.UNKNOWN;
            devices = new Devices(devices.source(), machine == null ? Availability.UNBOUND : Availability.UNKNOWN, devices.target());
        }

        void resetTransferHistory() {
            resetTransferScans();
            telemetry.reset();
            releaseTiming();
        }

        void releaseTiming() {
            if (timing != null) timing.registry().release(this);
        }

        private LineTimingSnapshot timingSnapshot() {
            return timing == null ? LineTimingSnapshot.EMPTY : timing.profiler().snapshot();
        }

        void resetTransferScans() {
            feed.resetScans();
            output.resetScans();
            machineSources.clear();
        }

        void observeSource(BlockPos pos, Availability availability) {
            var fault = observeAvailability(sourceAvailability, pos, availability);
            lastSourceFault = fault == null ? null : fault.getKey();
            sourceFault = fault == null ? Availability.UNKNOWN : fault.getValue();
        }

        void observeTarget(BlockPos pos, Availability availability) {
            var fault = observeAvailability(targetAvailability, pos, availability);
            lastTargetFault = fault == null ? null : fault.getKey();
            targetFault = fault == null ? Availability.UNKNOWN : fault.getValue();
        }

        void observeMachine(BlockPos pos, Availability availability, MachineState state) {
            var fault = observeAvailability(machineAvailability, pos, availability);
            lastMachineFault = fault == null ? null : fault.getKey();
            machineFault = fault == null ? Availability.UNKNOWN : fault.getValue();
            var previous = state == MachineState.UNKNOWN ? machineActivity.remove(pos) : machineActivity.put(pos, state);
            if (previous == MachineState.LIT) litMachines--;
            if (previous == MachineState.IDLE) idleMachines--;
            if (state == MachineState.LIT) litMachines++;
            if (state == MachineState.IDLE) idleMachines++;
            machineState = litMachines > 0 ? MachineState.LIT : idleMachines > 0 ? MachineState.IDLE : MachineState.UNKNOWN;
        }

        private static Map.Entry<BlockPos, Availability> observeAvailability(LinkedHashMap<BlockPos, Availability> observed,
                                                                            BlockPos pos, Availability availability) {
            // Faults occupy the tail, newest last. A recovery reveals the preceding fault in O(1).
            if (availability.fault()) observed.putLast(pos, availability);
            else if (availability == Availability.UNKNOWN) observed.remove(pos);
            else observed.putFirst(pos, availability);
            var latest = observed.lastEntry();
            return latest != null && latest.getValue().fault() ? latest : null;
        }

        private boolean hasFault() {
            if (dag != null) return media.hasFault() || hasPendingItems() || dag.hasFault();
            return media.hasFault() || devices.source().fault() || devices.target().fault() || devices.machine().fault()
                    || lastSourceFault != null || lastTargetFault != null || lastMachineFault != null || pendingCount() > 0
                    || running && (transferFault(feed.result.status()) || transferFault(output.result.status())
                    || (route == Route.DIRECT ? output.result.status() : feed.result.status()) == Status.EMPTY
                    && machineState != MachineState.LIT);
        }

        private static boolean transferFault(Status status) {
            return status == Status.BLOCKED || status == Status.REJECTED || status == Status.UNAVAILABLE;
        }

        Snapshot snapshot(long nowTick) {
            return snapshot(nowTick, null, RouteEdit.NONE, ControlEdit.NONE, null, List.of());
        }

        Snapshot snapshot(long nowTick, RelayReading relayReading, RouteEdit routeEdit, ControlEdit controlEdit,
                          LineSelection selection) {
            return snapshot(nowTick, relayReading, routeEdit, controlEdit, selection, List.of());
        }

        Snapshot snapshot(long nowTick, RelayReading relayReading, RouteEdit routeEdit, ControlEdit controlEdit,
                          LineSelection selection, List<LineOverview> overview) {
            return snapshot(nowTick, relayReading, routeEdit, controlEdit, selection, overview, null, false);
        }

        Snapshot snapshot(long nowTick, RelayReading relayReading, RouteEdit routeEdit, ControlEdit controlEdit,
                          LineSelection selection, List<LineOverview> overview, BlockPos controllerPos, boolean controllerAvailable) {
            var inactive = new Result(source == null || target == null ? Status.UNBOUND
                    : route == Route.DISCONNECTED ? Status.DISCONNECTED : Status.PAUSED, 0);
            var activeTiming = selection != null && selection.index() < overview.size() && id.equals(overview.get(selection.index()).id())
                    ? overview.get(selection.index()).timing() : timingSnapshot();
            if (dag != null) {
                var result = new Result(running ? Status.WAITING : dag.runnable() ? Status.PAUSED : Status.UNAVAILABLE, 0);
                return new Snapshot(null, null, null, MachineState.UNKNOWN, running, result, result, pendingCount(), null,
                        Devices.UNKNOWN, Route.DISCONNECTED, routeEdit, new GroupReading(0, null, Availability.UNKNOWN),
                        new GroupReading(0, null, Availability.UNKNOWN), new GroupReading(0, null, Availability.UNKNOWN),
                        TargetDistribution.PRIORITY, MachineKind.UNKNOWN, controlEdit, selection,
                        new MachineBinding(null, Direction.UP, Direction.DOWN), Telemetry.UNKNOWN, ItemFilter.ALLOW_ALL,
                        telemetry.snapshot(nowTick), null, null, overview, media.snapshot(nowTick),
                        controllerPos, controllerAvailable, autoResume, activeTiming);
            }
            return new Snapshot(source, target, machine, machineState, running, running ? feed.result : inactive,
                    running ? output.result : inactive, pendingCount(), relayReading, devices, route, routeEdit,
                    new GroupReading(sourceCount(), lastSourceFault, sourceFault),
                    new GroupReading(targetCount(), lastTargetFault, targetFault),
                    new GroupReading(machineCount(), lastMachineFault, machineFault), distribution, machineKind, controlEdit,
                    selection, new MachineBinding(machineBlockId, machineInputSide, machineOutputSide),
                    deviceTelemetry, filter, telemetry.snapshot(nowTick), sourceBlockId, targetBlockId, overview, media.snapshot(nowTick),
                    controllerPos, controllerAvailable, autoResume, activeTiming);
        }
    }

    static final class FeedSweep {
        int nextSource;
        int examined;
        Status outcome = Status.UNAVAILABLE;

        void reset() {
            examined = 0;
            outcome = Status.UNAVAILABLE;
        }
    }

    static final class Leg {
        record SlotPair(BlockPos source, BlockPos target) {}

        ItemStack pending = ItemStack.EMPTY;
        Result result = new Result(Status.WAITING, 0);
        final Map<SlotPair, TransferSlots.Cursor> slotsByPair = new HashMap<>();
        final Map<BlockPos, TransferSlots.Cursor> pendingSlotsByTarget = new HashMap<>();
        Status groupOutcome = Status.UNAVAILABLE;
        Status targetOutcome = Status.UNAVAILABLE;
        Status currentTargetOutcome = Status.UNAVAILABLE;
        int examinedSources;
        long checkedMachines;
        int examinedTargets;
        int checkedOrigins;
        boolean currentTargetDry = true;
        boolean outputBackpressured;

        void resetSourceSweep() {
            examinedSources = 0;
            checkedMachines = 0;
            groupOutcome = Status.UNAVAILABLE;
        }

        void resetScans() {
            slotsByPair.clear();
            pendingSlotsByTarget.clear();
            resetSourceSweep();
            resetTargetSweep();
            outputBackpressured = false;
        }

        void resetTargetSweep() {
            examinedTargets = 0;
            targetOutcome = Status.UNAVAILABLE;
            resetTargetOrigins();
        }

        void resetTargetOrigins() {
            checkedOrigins = 0;
            currentTargetOutcome = Status.UNAVAILABLE;
            currentTargetDry = true;
        }
    }

    static LiveLineData load(CompoundTag tag, HolderLookup.Provider registries) {
        var data = new LiveLineData();
        for (Tag element : tag.getList("players", Tag.TAG_COMPOUND)) {
            var playerTag = (CompoundTag) element;
            if (!playerTag.hasUUID("owner")) continue;
            var owned = new PlayerLines();
            if (playerTag.contains("controller_pos", Tag.TAG_LONG)) {
                owned.controllerPos = BlockPos.of(playerTag.getLong("controller_pos"));
            }
            var saved = playerTag.getList("lines", Tag.TAG_COMPOUND);
            if (!saved.isEmpty()) {
                owned.lines.clear();
                owned.nextId = Math.max(1, playerTag.getLong("next_id"));
                for (int i = 0; i < Math.min(saved.size(), MAX_LINES); i++) {
                    long id = readLineNumber(saved.getCompound(i).getString("id"));
                    if (id > 0 && id < Long.MAX_VALUE) owned.nextId = Math.max(owned.nextId, id + 1);
                }
                for (int i = 0; i < Math.min(saved.size(), MAX_LINES); i++) {
                    var lineTag = saved.getCompound(i);
                    long id = readLineNumber(lineTag.getString("id"));
                    if (id <= 0 || owned.byId("line-" + id) != null) {
                        if (owned.nextId == Long.MAX_VALUE) owned.nextId = 1;
                        while (owned.byId("line-" + owned.nextId) != null) owned.nextId++;
                        id = owned.nextId++;
                    }
                    var line = new Line(id, lineTag.getString("name"));
                    readLine(line, lineTag, registries, false);
                    owned.lines.add(line);
                }
                owned.activeIndex = Math.clamp(playerTag.getInt("active_index"), 0, owned.size() - 1);
            }
            data.players.put(playerTag.getUUID("owner"), owned);
        }
        for (Tag element : tag.getList("lines", Tag.TAG_COMPOUND)) {
            var oldLine = (CompoundTag) element;
            if (!oldLine.hasUUID("owner") || data.players.containsKey(oldLine.getUUID("owner"))) continue;
            readLine(data.edit(oldLine.getUUID("owner")), oldLine, registries, true);
            data.setDirty();
        }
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

    private static void readLine(Line line, CompoundTag tag, HolderLookup.Provider registries, boolean legacy) {
        line.source = readEndpoint(tag.getCompound("source"));
        line.target = readEndpoint(tag.getCompound("target"));
        if (tag.contains("machine", Tag.TAG_LONG)) {
            var blockId = tag.contains("machine_block_id")
                    ? ResourceLocation.tryParse(tag.getString("machine_block_id"))
                    : switch (tag.contains("machine_kind") ? tag.getString("machine_kind") : "FURNACE") {
                        case "FURNACE" -> FURNACE;
                        case "ENRICHMENT_CHAMBER" -> ENRICHMENT_CHAMBER;
                        default -> null;
                    };
            line.setMachine(BlockPos.of(tag.getLong("machine")), blockId);
            var input = Direction.byName(tag.getString("machine_input_side"));
            var output = Direction.byName(tag.getString("machine_output_side"));
            if (input != null) line.machineInputSide = input;
            if (output != null) line.machineOutputSide = output;
        }
        if (line.source != null) {
            var members = tag.getList("additional_sources", Tag.TAG_COMPOUND);
            for (int i = 0; i < Math.min(members.size(), Line.MAX_SOURCES - 1); i++) {
                var endpoint = readEndpoint(members.getCompound(i));
                if (endpoint != null && !endpoint.pos().equals(line.source.pos())
                        && (line.target == null || !endpoint.pos().equals(line.target.pos()))
                        && !endpoint.pos().equals(line.machine)
                        && line.additionalSources.stream().noneMatch(source -> source.pos().equals(endpoint.pos()))
                        && LiveLineService.inGroupRange(endpoint.pos(), line.source.pos(),
                        line.target == null ? null : line.target.pos(), line.machine)) {
                    line.additionalSources.add(endpoint);
                }
            }
        }
        if (line.target != null) {
            var members = tag.getList("additional_targets", Tag.TAG_COMPOUND);
            for (int i = 0; i < members.size() && line.targetCount() < Line.MAX_TARGETS; i++) {
                var endpoint = readEndpoint(members.getCompound(i));
                if (endpoint == null) continue;
                var pos = endpoint.pos();
                if (!pos.equals(line.target.pos()) && (line.source == null || !pos.equals(line.source.pos()))
                        && !pos.equals(line.machine)
                        && line.additionalTargets.stream().noneMatch(target -> target.pos().equals(pos))
                        && line.additionalSources.stream().noneMatch(source -> source.pos().equals(pos)
                                || !LiveLineService.inRange(source.pos(), pos))
                        && LiveLineService.inGroupRange(pos, line.source == null ? null : line.source.pos(), line.target.pos(), line.machine)) {
                    line.additionalTargets.add(endpoint);
                }
            }
        }
        if (line.machine != null && line.machineBlockId != null) {
            var members = tag.getList("additional_machines", Tag.TAG_LONG);
            for (int i = 0; i < members.size() && line.machineCount() < Line.MAX_MACHINES; i++) {
                var pos = BlockPos.of(((LongTag) members.get(i)).getAsLong());
                if (LiveLineService.fitsMachineGroup(line, pos)) line.additionalMachines.add(pos);
            }
        }
        if ("ROUND_ROBIN".equals(tag.getString("target_distribution"))) line.distribution = TargetDistribution.ROUND_ROBIN;
        line.route = tag.contains("route") ? switch (tag.getString("route")) {
            case "DIRECT" -> Route.DIRECT;
            case "FURNACE" -> Route.FURNACE;
            default -> Route.DISCONNECTED;
        } : line.machine == null ? Route.DIRECT : Route.FURNACE;
        line.output.pending = ItemStack.parseOptional(registries, tag.getCompound("pending"));
        line.feed.pending = ItemStack.parseOptional(registries, tag.getCompound("feed_pending"));
        line.filter = ItemFilter.fromTag(tag.getCompound("filter"));
        line.autoResume = !legacy && tag.getBoolean("auto_resume");
        line.desiredRunning = line.autoResume && tag.getBoolean("desired_running");
        if (!legacy && tag.contains("media", Tag.TAG_COMPOUND)) line.media.read(tag.getCompound("media"), line.autoResume);
        if (tag.contains("relay_threshold", Tag.TAG_INT)) {
            line.relayThreshold = Math.clamp(tag.getInt("relay_threshold"), 1,
                    legacy ? Line.LEGACY_RELAY_LIMIT : Integer.MAX_VALUE);
        }
        if (tag.contains("control_source", Tag.TAG_STRING)) {
            line.controlSource = switch (tag.getString("control_source")) {
                case "TARGET" -> ControlSource.TARGET;
                case "SOURCE" -> ControlSource.SOURCE;
                default -> ControlSource.NONE;
            };
        }
        if (tag.contains("control_compare", Tag.TAG_STRING)) {
            line.controlCompare = "AT_MOST".equals(tag.getString("control_compare")) ? ControlCompare.AT_MOST : ControlCompare.AT_LEAST;
        }
        line.dag = DagLineStore.read(tag, registries);
        if (line.dag != null && !line.dag.runnable()) line.desiredRunning = false;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        var owners = new ListTag();
        players.forEach((owner, lines) -> {
            var playerTag = new CompoundTag();
            playerTag.putUUID("owner", owner);
            if (lines.controllerPos != null) playerTag.putLong("controller_pos", lines.controllerPos.asLong());
            playerTag.putInt("active_index", lines.activeIndex);
            playerTag.putLong("next_id", lines.nextId);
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
        if (line.source != null) tag.put("source", writeEndpoint(line.source));
        if (!line.additionalSources.isEmpty()) {
            var members = new ListTag();
            line.additionalSources.forEach(source -> members.add(writeEndpoint(source)));
            tag.put("additional_sources", members);
        }
        if (line.target != null) tag.put("target", writeEndpoint(line.target));
        if (!line.additionalTargets.isEmpty()) {
            var members = new ListTag();
            line.additionalTargets.forEach(target -> members.add(writeEndpoint(target)));
            tag.put("additional_targets", members);
        }
        tag.putString("target_distribution", line.distribution.name());
        if (line.machine != null) {
            tag.putLong("machine", line.machine.asLong());
            tag.putString("machine_kind", line.machineKind.name());
            tag.putString("machine_block_id", line.machineBlockId == null ? "" : line.machineBlockId.toString());
            tag.putString("machine_input_side", line.machineInputSide.getName());
            tag.putString("machine_output_side", line.machineOutputSide.getName());
            if (!line.additionalMachines.isEmpty()) {
                var members = new ListTag();
                line.additionalMachines.forEach(machine -> members.add(LongTag.valueOf(machine.asLong())));
                tag.put("additional_machines", members);
            }
        }
        tag.putString("route", line.route.name());
        if (line.autoResume) {
            tag.putBoolean("auto_resume", true);
            if (line.desiredRunning) tag.putBoolean("desired_running", true);
        }
        if (!line.output.pending.isEmpty()) tag.put("pending", line.output.pending.saveOptional(registries));
        if (!line.feed.pending.isEmpty()) tag.put("feed_pending", line.feed.pending.saveOptional(registries));
        tag.putInt("relay_threshold", line.relayThreshold);
        tag.putString("control_source", line.controlSource.name());
        tag.putString("control_compare", line.controlCompare.name());
        if (!line.filter.isAllowAll()) tag.put("filter", line.filter.toTag());
        var media = line.media.write(line.autoResume);
        if (!media.isEmpty()) tag.put("media", media);
        DagLineStore.write(tag, line.dag, registries);
        return tag;
    }

    private static Endpoint readEndpoint(CompoundTag tag) {
        var direction = Direction.byName(tag.getString("side"));
        return direction == null ? null : new Endpoint(BlockPos.of(tag.getLong("pos")), direction);
    }

    private static CompoundTag writeEndpoint(Endpoint endpoint) {
        var tag = new CompoundTag();
        tag.putLong("pos", endpoint.pos().asLong());
        tag.putString("side", endpoint.side().getName());
        return tag;
    }
}
