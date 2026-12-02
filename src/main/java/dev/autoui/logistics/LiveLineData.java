package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Devices;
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
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class LiveLineData extends SavedData {
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    private final Map<UUID, Line> lines = new HashMap<>();

    static LiveLineData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, "autoui_item_lines");
    }

    Line find(UUID player) { return lines.get(player); }
    Line edit(UUID player) { return lines.computeIfAbsent(player, id -> new Line()); }

    static final class Line {
        static final int MAX_RELAY_THRESHOLD = 27;
        static final int MAX_SOURCES = 64;
        Endpoint source;
        final ArrayList<Endpoint> additionalSources = new ArrayList<>();
        int nextSource;
        int nextSourceCheck;
        final Map<BlockPos, Availability> sourceAvailability = new HashMap<>();
        BlockPos lastSourceFault;
        Availability sourceFault = Availability.UNKNOWN;
        Endpoint target;
        BlockPos machine;
        MachineKind machineKind = MachineKind.FURNACE;
        BlockPos relay;
        int relayThreshold = 21;
        ControlSource controlSource = ControlSource.TARGET;
        ControlCompare controlCompare = ControlCompare.AT_LEAST;
        final Leg feed = new Leg();
        final Leg output = new Leg();
        MachineState machineState = MachineState.UNKNOWN;
        Devices devices = Devices.UNKNOWN;
        Route route = Route.DIRECT;
        boolean running;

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

        Snapshot snapshot() {
            return snapshot(null, RouteEdit.NONE, ControlEdit.NONE);
        }

        Snapshot snapshot(RelayReading relayReading, RouteEdit routeEdit, ControlEdit controlEdit) {
            var inactive = new Result(source == null || target == null ? Status.UNBOUND
                    : route == Route.DISCONNECTED ? Status.DISCONNECTED : Status.PAUSED, 0);
            return new Snapshot(source, target, machine, machineState, running, running ? feed.result : inactive,
                    running ? output.result : inactive, pendingCount(), relayReading, devices, route, routeEdit,
                    new SourceGroupReading(sourceCount(), lastSourceFault, sourceFault), machineKind, controlEdit);
        }
    }

    static final class Leg {
        ItemStack pending = ItemStack.EMPTY;
        Result result = new Result(Status.WAITING, 0);
    }

    static LiveLineData load(CompoundTag tag, HolderLookup.Provider registries) {
        var data = new LiveLineData();
        for (Tag element : tag.getList("lines", Tag.TAG_COMPOUND)) {
            var lineTag = (CompoundTag) element;
            if (!lineTag.hasUUID("owner")) continue;
            var line = data.edit(lineTag.getUUID("owner"));
            line.source = readEndpoint(lineTag.getCompound("source"));
            line.target = readEndpoint(lineTag.getCompound("target"));
            if (lineTag.contains("machine", Tag.TAG_LONG)) line.machine = BlockPos.of(lineTag.getLong("machine"));
            if (lineTag.contains("machine_kind")) {
                line.machineKind = switch (lineTag.getString("machine_kind")) {
                    case "FURNACE" -> MachineKind.FURNACE;
                    case "ENRICHMENT_CHAMBER" -> MachineKind.ENRICHMENT_CHAMBER;
                    default -> MachineKind.UNKNOWN;
                };
            }
            if (line.source != null) {
                var members = lineTag.getList("additional_sources", Tag.TAG_COMPOUND);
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
            line.route = lineTag.contains("route") ? switch (lineTag.getString("route")) {
                case "DIRECT" -> Route.DIRECT;
                case "FURNACE" -> Route.FURNACE;
                default -> Route.DISCONNECTED;
            } : line.machine == null ? Route.DIRECT : Route.FURNACE;
            line.output.pending = ItemStack.parseOptional(registries, lineTag.getCompound("pending"));
            line.feed.pending = ItemStack.parseOptional(registries, lineTag.getCompound("feed_pending"));
            if (lineTag.contains("relay_threshold", Tag.TAG_INT)) {
                line.relayThreshold = Math.clamp(lineTag.getInt("relay_threshold"), 1, Line.MAX_RELAY_THRESHOLD);
            }
            if (lineTag.contains("control_source", Tag.TAG_STRING)) {
                line.controlSource = switch (lineTag.getString("control_source")) {
                    case "NONE" -> ControlSource.NONE;
                    case "TARGET" -> ControlSource.TARGET;
                    case "SOURCE" -> ControlSource.SOURCE;
                    default -> ControlSource.NONE;
                };
            }
            if (lineTag.contains("control_compare", Tag.TAG_STRING)) {
                line.controlCompare = switch (lineTag.getString("control_compare")) {
                    case "AT_LEAST" -> ControlCompare.AT_LEAST;
                    case "AT_MOST" -> ControlCompare.AT_MOST;
                    default -> ControlCompare.AT_LEAST;
                };
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        var list = new ListTag();
        lines.forEach((owner, line) -> {
            var lineTag = new CompoundTag();
            lineTag.putUUID("owner", owner);
            if (line.source != null) lineTag.put("source", writeEndpoint(line.source));
            if (!line.additionalSources.isEmpty()) {
                var members = new ListTag();
                line.additionalSources.forEach(source -> members.add(writeEndpoint(source)));
                lineTag.put("additional_sources", members);
            }
            if (line.target != null) lineTag.put("target", writeEndpoint(line.target));
            if (line.machine != null) {
                lineTag.putLong("machine", line.machine.asLong());
                lineTag.putString("machine_kind", line.machineKind.name());
            }
            lineTag.putString("route", line.route.name());
            if (!line.output.pending.isEmpty()) lineTag.put("pending", line.output.pending.saveOptional(registries));
            if (!line.feed.pending.isEmpty()) lineTag.put("feed_pending", line.feed.pending.saveOptional(registries));
            lineTag.putInt("relay_threshold", line.relayThreshold);
            lineTag.putString("control_source", line.controlSource.name());
            lineTag.putString("control_compare", line.controlCompare.name());
            list.add(lineTag);
        });
        tag.put("lines", list);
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
