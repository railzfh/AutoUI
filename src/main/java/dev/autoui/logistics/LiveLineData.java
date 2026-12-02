package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Devices;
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
import dev.autoui.logistics.LiveLineNetwork.SourceGroupReading;
import dev.autoui.logistics.LiveLineNetwork.SourceMember;
import dev.autoui.logistics.LiveLineNetwork.Telemetry;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.telemetry.LineTelemetry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class LiveLineData extends SavedData {
    static final int MAX_LINES = 8;
    static final ResourceLocation FURNACE = ResourceLocation.withDefaultNamespace("furnace");
    static final ResourceLocation ENRICHMENT_CHAMBER = ResourceLocation.fromNamespaceAndPath("mekanism", "enrichment_chamber");
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    private final Map<UUID, PlayerLines> players = new HashMap<>();

    static LiveLineData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, "autoui_item_lines");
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

    static final class PlayerLines {
        private final ArrayList<Line> lines = new ArrayList<>();
        private int activeIndex;
        private long nextId = 1;
        private int cursor;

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
                    size() > 1 && !line.running && line.pendingCount() == 0 && line.relay == null);
        }

        void selectRelative(int offset) { activeIndex = Math.floorMod(activeIndex + offset, size()); }

        boolean create() {
            if (size() >= MAX_LINES || nextId == Long.MAX_VALUE) return false;
            lines.add(new Line(nextId++, ""));
            activeIndex = size() - 1;
            return true;
        }

        void deleteActive() {
            lines.remove(activeIndex);
            if (activeIndex < cursor) cursor--;
            cursor %= size();
            activeIndex = Math.min(activeIndex, size() - 1);
        }

        Line nextRunning(Set<Line> scheduled) {
            for (int i = 0; i < size(); i++) {
                var line = lines.get(cursor);
                cursor = (cursor + 1) % size();
                if (line.running && !scheduled.contains(line)) return line;
            }
            return null;
        }

        Iterable<Line> all() { return lines; }
    }

    static final class Line {
        static final int LEGACY_RELAY_LIMIT = 27;
        static final int MAX_SOURCES = 64;
        final String id;
        final String name;
        Endpoint source;
        final ArrayList<Endpoint> additionalSources = new ArrayList<>();
        int nextSource;
        int nextSourceCheck;
        final Map<BlockPos, Availability> sourceAvailability = new HashMap<>();
        BlockPos lastSourceFault;
        Availability sourceFault = Availability.UNKNOWN;
        Endpoint target;
        BlockPos machine;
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
        MachineState machineState = MachineState.UNKNOWN;
        Devices devices = Devices.UNKNOWN;
        Telemetry deviceTelemetry = Telemetry.UNKNOWN;
        Route route = Route.DIRECT;
        boolean running;

        Line(long number, String name) {
            this.id = "line-" + number;
            var trimmed = name.strip();
            this.name = trimmed.isEmpty() ? "Line " + number
                    : trimmed.substring(0, Math.min(trimmed.length(), LineSelection.MAX_NAME_LENGTH));
        }

        void setMachine(BlockPos pos, ResourceLocation blockId) {
            machine = pos;
            machineBlockId = blockId;
            if (blockId == null) machineKind = MachineKind.UNKNOWN;
            else if (ENRICHMENT_CHAMBER.equals(blockId)) machineKind = MachineKind.ENRICHMENT_CHAMBER;
            else if (FURNACE.equals(blockId) || ResourceLocation.withDefaultNamespace("blast_furnace").equals(blockId)
                    || ResourceLocation.withDefaultNamespace("smoker").equals(blockId)) machineKind = MachineKind.FURNACE;
            else machineKind = MachineKind.GENERIC;
            machineInputSide = Direction.UP;
            machineOutputSide = Direction.DOWN;
        }

        void stop() {
            running = false;
            resetResults();
        }

        void resetResults() {
            feed.result = output.result = new Result(Status.WAITING, 0);
        }

        int pendingCount() { return feed.pending.getCount() + output.pending.getCount(); }

        int sourceCount() { return source == null ? 0 : additionalSources.size() + 1; }
        Endpoint sourceAt(int index) { return index == 0 ? source : additionalSources.get(index - 1); }

        List<SourceMember> sourceMemberDetails() {
            var result = new ArrayList<SourceMember>(sourceCount());
            for (int i = 0; i < sourceCount(); i++) {
                var endpoint = sourceAt(i);
                result.add(new SourceMember(endpoint, sourceAvailability.getOrDefault(endpoint.pos(), Availability.UNKNOWN), i == 0));
            }
            return result;
        }

        void resetSourceObservations() {
            nextSource = 0;
            nextSourceCheck = 0;
            sourceAvailability.clear();
            lastSourceFault = null;
            sourceFault = Availability.UNKNOWN;
            resetTransferHistory();
        }

        void resetTransferHistory() {
            resetTransferScans();
            telemetry.reset();
        }

        void resetTransferScans() {
            feed.resetScans();
            output.resetScans();
        }

        void observeSource(BlockPos pos, Availability availability) {
            sourceAvailability.put(pos, availability);
            if (availability.fault()) {
                lastSourceFault = pos;
                sourceFault = availability;
            } else if (pos.equals(lastSourceFault)) {
                lastSourceFault = null;
                sourceFault = Availability.UNKNOWN;
            }
        }

        Snapshot snapshot(long nowTick) {
            return snapshot(nowTick, null, RouteEdit.NONE, ControlEdit.NONE, null);
        }

        Snapshot snapshot(long nowTick, RelayReading relayReading, RouteEdit routeEdit, ControlEdit controlEdit,
                          LineSelection selection) {
            var inactive = new Result(source == null || target == null ? Status.UNBOUND
                    : route == Route.DISCONNECTED ? Status.DISCONNECTED : Status.PAUSED, 0);
            return new Snapshot(source, target, machine, machineState, running, running ? feed.result : inactive,
                    running ? output.result : inactive, pendingCount(), relayReading, devices, route, routeEdit,
                    new SourceGroupReading(sourceCount(), lastSourceFault, sourceFault), machineKind, controlEdit,
                    selection, new MachineBinding(machineBlockId, machineInputSide, machineOutputSide),
                    deviceTelemetry, filter, telemetry.snapshot(nowTick));
        }
    }

    static final class Leg {
        ItemStack pending = ItemStack.EMPTY;
        Result result = new Result(Status.WAITING, 0);
        final Map<BlockPos, TransferSlots.Cursor> slotsBySource = new HashMap<>();
        TransferSlots.Cursor pendingSlots = new TransferSlots.Cursor();
        Status groupOutcome = Status.UNAVAILABLE;
        int examinedSources;

        void resetSourceSweep() {
            examinedSources = 0;
            groupOutcome = Status.UNAVAILABLE;
        }

        void resetScans() {
            slotsBySource.clear();
            pendingSlots = new TransferSlots.Cursor();
            resetSourceSweep();
        }
    }

    static LiveLineData load(CompoundTag tag, HolderLookup.Provider registries) {
        var data = new LiveLineData();
        for (Tag element : tag.getList("players", Tag.TAG_COMPOUND)) {
            var playerTag = (CompoundTag) element;
            if (!playerTag.hasUUID("owner")) continue;
            var owned = new PlayerLines();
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
        line.route = tag.contains("route") ? switch (tag.getString("route")) {
            case "DIRECT" -> Route.DIRECT;
            case "FURNACE" -> Route.FURNACE;
            default -> Route.DISCONNECTED;
        } : line.machine == null ? Route.DIRECT : Route.FURNACE;
        line.output.pending = ItemStack.parseOptional(registries, tag.getCompound("pending"));
        line.feed.pending = ItemStack.parseOptional(registries, tag.getCompound("feed_pending"));
        line.filter = ItemFilter.fromTag(tag.getCompound("filter"));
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
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        var owners = new ListTag();
        players.forEach((owner, lines) -> {
            var playerTag = new CompoundTag();
            playerTag.putUUID("owner", owner);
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
        if (line.machine != null) {
            tag.putLong("machine", line.machine.asLong());
            tag.putString("machine_kind", line.machineKind.name());
            tag.putString("machine_block_id", line.machineBlockId == null ? "" : line.machineBlockId.toString());
            tag.putString("machine_input_side", line.machineInputSide.getName());
            tag.putString("machine_output_side", line.machineOutputSide.getName());
        }
        tag.putString("route", line.route.name());
        if (!line.output.pending.isEmpty()) tag.put("pending", line.output.pending.saveOptional(registries));
        if (!line.feed.pending.isEmpty()) tag.put("feed_pending", line.feed.pending.saveOptional(registries));
        tag.putInt("relay_threshold", line.relayThreshold);
        tag.putString("control_source", line.controlSource.name());
        tag.putString("control_compare", line.controlCompare.name());
        if (!line.filter.isAllowAll()) tag.put("filter", line.filter.toTag());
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
