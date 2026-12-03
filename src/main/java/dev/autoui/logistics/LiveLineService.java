package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Devices;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.LiveLineNetwork.MachineKind;
import dev.autoui.logistics.LiveLineNetwork.MemberDetails;
import dev.autoui.logistics.LiveLineNetwork.MemberEdit;
import dev.autoui.logistics.LiveLineNetwork.RelayReading;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.TargetDistribution;
import dev.autoui.logistics.LiveLineNetwork.Telemetry;
import dev.autoui.logistics.adapter.DeviceTelemetry;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.MachineHandle;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.filter.FilterRule;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.media.MediaLinkService;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineService {
    private static final int INTERVAL = 20, ITEMS_PER_CYCLE = 8, PLAYERS_PER_INTERVAL = 8, LINES_PER_INTERVAL = 8;
    private static final int SOURCE_ATTEMPTS = 4, TARGET_ATTEMPTS = 4, MACHINE_ATTEMPTS = 4;
    private static final int MAX_RANGE_SQUARED = 128 * 128;
    private static final WeakHashMap<MinecraftServer, Integer> CURSORS = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_SYNC = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_MEMBER_QUERY = new WeakHashMap<>();

    private LiveLineService() {}

    static boolean acceptRequest(ServerPlayer player, boolean sync) {
        if (!NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) return false;
        int tick = player.serverLevel().getServer().getTickCount();
        var requests = sync ? LAST_SYNC : LAST_REQUEST;
        var last = requests.get(player);
        if (last != null && tick - last < (sync ? 10 : 2)) return false;
        requests.put(player, tick);
        if (!allowed(player)) {
            if (!sync) feedback(player, "unauthorized");
            PacketDistributor.sendToPlayer(player, Snapshot.empty(Status.UNAUTHORIZED));
            return false;
        }
        return true;
    }

    static void handle(ServerPlayer player, Action action, String expectedLine) {
        if (!acceptRequest(player, action == Action.SYNC)) return;
        var level = player.serverLevel();
        var data = LiveLineData.get(level);
        var owned = data.editLines(player.getUUID());
        var line = owned.active();
        if (action != Action.SYNC && expectedLine != null && !line.id.equals(expectedLine)) {
            feedback(player, "line_changed");
            sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
            return;
        }
        var routeEdit = RouteEdit.NONE;
        var controlEdit = ControlEdit.NONE;
        switch (action) {
            case SYNC -> { }
            case PREV_LINE, NEXT_LINE, CREATE_LINE, DELETE_LINE -> {
                String message = manageLine(player, data, action);
                if (message != null) feedback(player, message);
            }
            case BIND_SOURCE, BIND_TARGET, BIND_MACHINE -> {
                if (line.pendingCount() > 0) {
                    feedback(player, "pending");
                } else if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    var endpoint = new Endpoint(hit.getBlockPos().immutable(), hit.getDirection());
                    feedback(player, bindEndpoint(player, data, line, action, endpoint));
                } else {
                    feedback(player, action == Action.BIND_MACHINE ? "choose_furnace" : "choose_chest");
                }
            }
            case TOGGLE_SOURCE_MEMBER, TOGGLE_TARGET_MEMBER, TOGGLE_MACHINE_MEMBER -> {
                if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    var endpoint = new Endpoint(hit.getBlockPos().immutable(), hit.getDirection());
                    feedback(player, switch (action) {
                        case TOGGLE_SOURCE_MEMBER -> toggleSourceMember(player, data, line, endpoint);
                        case TOGGLE_TARGET_MEMBER -> toggleTargetMember(player, data, line, endpoint);
                        default -> toggleMachineMember(player, data, line, endpoint.pos());
                    });
                } else {
                    feedback(player, action == Action.TOGGLE_MACHINE_MEMBER ? "choose_furnace" : "choose_chest");
                }
            }
            case CYCLE_TARGET_DISTRIBUTION -> cycleTargetDistribution(data, line);
            case CLEAR_MACHINE -> {
                var message = clearMachine(data, line);
                if (message != null) feedback(player, message);
            }
            case START -> start(line);
            case STOP -> line.stop();
            case CYCLE_MACHINE_INPUT_SIDE, CYCLE_MACHINE_OUTPUT_SIDE -> {
                if (line.pendingCount() > 0) feedback(player, "pending");
                else cycleMachineSide(data, line, action == Action.CYCLE_MACHINE_INPUT_SIDE);
            }
            case FILTER_TOGGLE_MODE, FILTER_ADD_HELD_ITEM, FILTER_ADD_HELD_MOD, FILTER_CLEAR -> {
                var message = editFilter(player, data, line, action);
                if (message != null) feedback(player, message);
            }
            case ROUTE_DIRECT, ROUTE_FURNACE, ROUTE_DISCONNECT -> {
                var route = switch (action) {
                    case ROUTE_DIRECT -> Route.DIRECT;
                    case ROUTE_FURNACE -> Route.FURNACE;
                    default -> Route.DISCONNECTED;
                };
                routeEdit = changeRoute(player, data, line, route);
            }
            case DISARM_RELAY -> stopRelay(level, line, player.getUUID());
            case LOWER_THRESHOLD -> adjustRelayThreshold(player, data, line, -1);
            case RAISE_THRESHOLD -> adjustRelayThreshold(player, data, line, 1);
            case CONTROL_NONE -> controlEdit = changeControlSource(player, data, line, ControlSource.NONE);
            case CONTROL_TARGET -> controlEdit = changeControlSource(player, data, line, ControlSource.TARGET);
            case CONTROL_SOURCE -> controlEdit = changeControlSource(player, data, line, ControlSource.SOURCE);
            case CONTROL_AT_LEAST -> changeControlCompare(player, data, line, ControlCompare.AT_LEAST);
            case CONTROL_AT_MOST -> changeControlCompare(player, data, line, ControlCompare.AT_MOST);
            case RECOVER -> {
                if (line.pendingCount() > 0 && !line.running) {
                    boolean output = recover(player, line.output);
                    boolean feed = recover(player, line.feed);
                    if (output || feed) data.setDirty();
                    feedback(player, line.pendingCount() == 0 ? "recovered" : "recovery_failed");
                }
            }
        }
        sendSnapshot(player, owned, routeEdit, controlEdit);
    }

    static void sendSnapshot(ServerPlayer player, LiveLineData.PlayerLines owned, RouteEdit routeEdit, ControlEdit controlEdit) {
        var line = owned.active();
        var level = player.serverLevel();
        inspect(player, line);
        refreshRelay(level, player, line);
        MediaLinkService.inspectPaused(player, line.media);
        long now = level.getGameTime();
        PacketDistributor.sendToPlayer(player, line.snapshot(now,
                relayReading(level, line, player.getUUID()), routeEdit, controlEdit, owned.selection(), owned.overview(now)));
    }

    static void handleRename(ServerPlayer player, String expectedLine, String name) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        var message = renameLine(data, owned, expectedLine, name);
        if (message != null) feedback(player, message);
        sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
    }

    static String renameLine(LiveLineData data, LiveLineData.PlayerLines owned, String expectedLine, String name) {
        var line = owned.active();
        if (!line.id.equals(expectedLine)) return "line_changed";
        var clean = LineSelection.cleanName(name);
        if (clean.isEmpty()) return "line_name_empty";
        if (!line.name.equals(clean)) {
            line.name = clean;
            data.setDirty();
        }
        return null;
    }

    static void handleSelect(ServerPlayer player, String lineId) {
        if (!acceptRequest(player, false)) return;
        var data = LiveLineData.get(player.serverLevel());
        var owned = data.editLines(player.getUUID());
        var message = selectLine(data, owned, lineId);
        if (message != null) feedback(player, message);
        sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
    }

    static String selectLine(LiveLineData data, LiveLineData.PlayerLines owned, String lineId) {
        if (owned.active().id.equals(lineId)) return null;
        if (!owned.select(lineId)) return "line_changed";
        owned.active().telemetry.reset();
        data.setDirty();
        return null;
    }

    static String bindEndpoint(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Action action, Endpoint endpoint) {
        if (line.pendingCount() > 0) return "pending";
        var level = player.serverLevel();
        boolean machine = action == Action.BIND_MACHINE;
        var source = action == Action.BIND_SOURCE ? endpoint : line.source;
        var target = action == Action.BIND_TARGET ? endpoint : line.target;
        var middle = machine ? endpoint.pos() : line.machine;
        var sourcePos = pos(source);
        var targetPos = pos(target);
        if (sameDevice(level, sourcePos, targetPos) || sameDevice(level, sourcePos, middle)
                || sameDevice(level, middle, targetPos)) return "same_chest";
        if (overlapsBindings(level, line.additionalSources, sourcePos, targetPos, middle)
                || overlapsBindings(level, line.additionalTargets, sourcePos, targetPos, middle)
                || line.additionalMachines.stream().anyMatch(member -> sameDevice(level, member, sourcePos)
                || sameDevice(level, member, targetPos) || sameDevice(level, member, middle))) return "group_overlap";
        if (outsideGroupRange(line.additionalSources, sourcePos, targetPos, middle)
                || outsideGroupRange(line.additionalTargets, sourcePos, targetPos, middle)
                || line.additionalMachines.stream().anyMatch(member -> !inGroupRange(member, sourcePos, targetPos, middle))
                || !inRange(sourcePos, targetPos) || !inRange(sourcePos, middle) || !inRange(middle, targetPos)) return "too_far";
        if (machine) {
            var machineBlock = bindableMachineBlock(level, player, middle);
            if (machineBlock == null) return "choose_furnace";
            if (!line.additionalMachines.isEmpty() && !machineBlock.equals(line.machineBlockId)) return "machine_group_type";
            if (line.machine == null && line.route == Route.DIRECT) line.route = Route.FURNACE;
            if (!Objects.equals(line.machine, middle) || !machineBlock.equals(line.machineBlockId)) line.setMachine(middle, machineBlock);
        } else if (containerHandler(level, player, endpoint) == null) {
            return "choose_chest";
        }
        boolean monitoredChanged = (line.controlSource == ControlSource.TARGET && !Objects.equals(line.target, target))
                || (line.controlSource == ControlSource.SOURCE && !Objects.equals(line.source, source));
        if (monitoredChanged) stopRelay(level, line, player.getUUID());
        line.source = source;
        line.target = target;
        line.resetSourceObservations();
        line.resetTargetObservations();
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return switch (action) {
            case BIND_SOURCE -> "source_bound";
            case BIND_TARGET -> "target_bound";
            default -> line.machineKind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_bound" : "machine_bound";
        };
    }

    static String clearMachine(LiveLineData data, LiveLineData.Line line) {
        if (line.machine == null) return null;
        if (line.pendingCount() > 0) return "pending";
        var kind = line.machineKind;
        line.setMachine(null, null);
        if (line.route == Route.FURNACE) line.route = Route.DIRECT;
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return kind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_cleared" : "machine_cleared";
    }

    static String manageLine(ServerPlayer player, LiveLineData data, Action action) {
        var owned = data.editLines(player.getUUID());
        switch (action) {
            case PREV_LINE, NEXT_LINE -> {
                if (owned.size() > 1) {
                    owned.selectRelative(action == Action.PREV_LINE ? -1 : 1);
                    owned.active().telemetry.reset();
                    data.setDirty();
                }
                return null;
            }
            case CREATE_LINE -> {
                if (!owned.create()) return "line_full";
                data.setDirty();
                return "line_created";
            }
            case DELETE_LINE -> {
                var line = owned.active();
                if (owned.size() <= 1) return "line_last";
                if (line.running || line.media.hasRunning()) return "line_running";
                if (line.pendingCount() > 0) return "pending";
                if (line.relay != null) {
                    var level = player.serverLevel();
                    var relay = relayEntity(level, line.relay);
                    if (relay != null && relay.isOwnedBy(player.getUUID(), line.id)) return "line_relay";
                    stopRelay(level, line, player.getUUID());
                }
                owned.deleteActive();
                owned.active().telemetry.reset();
                data.setDirty();
                return "line_deleted";
            }
            default -> throw new IllegalArgumentException("Not a line management action: " + action);
        }
    }

    static boolean cycleMachineSide(LiveLineData data, LiveLineData.Line line, boolean input) {
        if (line.machine == null || line.pendingCount() > 0) return false;
        var sides = Direction.values();
        var side = input ? line.machineInputSide : line.machineOutputSide;
        var next = sides[(side.ordinal() + 1) % sides.length];
        if (input) line.machineInputSide = next;
        else line.machineOutputSide = next;
        line.resetMachineObservations();
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return true;
    }

    static String editFilter(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Action action) {
        var filter = line.filter;
        switch (action) {
            case FILTER_CLEAR -> line.filter = ItemFilter.ALLOW_ALL;
            case FILTER_TOGGLE_MODE -> line.filter = filter.withMode(filter.mode() == ItemFilter.Mode.WHITELIST
                    ? ItemFilter.Mode.BLACKLIST : ItemFilter.Mode.WHITELIST);
            case FILTER_ADD_HELD_ITEM, FILTER_ADD_HELD_MOD -> {
                var held = player.getMainHandItem();
                if (held.isEmpty()) return "filter_hold_item";
                var id = BuiltInRegistries.ITEM.getKey(held.getItem());
                var rule = FilterRule.parse(action == Action.FILTER_ADD_HELD_ITEM ? id.toString() : "@" + id.getNamespace())
                        .orElse(null);
                if (rule == null) return "filter_invalid";
                if (filter.rules().contains(rule)) line.filter = filter.withoutRule(rule);
                else {
                    var next = filter.withAddedRule(rule);
                    if (next.isEmpty()) return "filter_full";
                    line.filter = next.get();
                }
            }
            default -> throw new IllegalArgumentException("Not a filter action: " + action);
        }
        if (!filter.equals(line.filter)) {
            line.resetTransferScans();
            data.setDirty();
        }
        return null;
    }

    static boolean start(LiveLineData.Line line) {
        if (!validRoute(line, line.route)) return false;
        line.running = true;
        line.resetResults();
        return true;
    }

    static void handleMembers(ServerPlayer player, Endpoint removal, String expectedLine, GroupKind kind) {
        if (!NetworkRegistry.hasChannel(player.connection, MemberDetails.ID.id())) return;
        var level = player.serverLevel();
        int tick = level.getServer().getTickCount();
        var requests = removal == null ? LAST_MEMBER_QUERY : LAST_REQUEST;
        var last = requests.get(player);
        if (last != null && tick - last < (removal == null ? 20 : 2)) return;
        requests.put(player, tick);
        if (!allowed(player)) {
            PacketDistributor.sendToPlayer(player, new MemberDetails(List.of(), false, MemberEdit.UNAUTHORIZED, null, kind));
            return;
        }
        var data = LiveLineData.get(level);
        var owned = data.editLines(player.getUUID());
        var line = owned.active();
        if (removal != null && !line.id.equals(expectedLine)) {
            if (NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
                sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
            }
            PacketDistributor.sendToPlayer(player, new MemberDetails(List.of(), false, MemberEdit.STALE_LINE, line.id, kind));
            return;
        }
        var edit = removal == null ? MemberEdit.NONE : removeMember(data, line, removal, kind);
        refreshMembers(player, line, kind);
        if (edit == MemberEdit.REMOVED && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
            sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
        }
        PacketDistributor.sendToPlayer(player,
                new MemberDetails(line.memberDetails(kind), line.pendingCount() > 0, edit, line.id, kind));
    }

    static void refreshMembers(ServerPlayer player, LiveLineData.Line line, GroupKind kind) {
        if (kind == GroupKind.MACHINE) {
            int count = line.machineCount();
            for (int i = 0; i < Math.min(count, MACHINE_ATTEMPTS); i++) {
                observeMachine(player, line, line.machineAt(line.nextMachineCheck));
                line.nextMachineCheck = (line.nextMachineCheck + 1) % count;
            }
            return;
        }
        boolean source = kind == GroupKind.SOURCE;
        int count = source ? line.sourceCount() : line.targetCount();
        int next = source ? line.nextSourceCheck : line.nextTargetCheck;
        for (int i = 0; i < Math.min(count, source ? SOURCE_ATTEMPTS : TARGET_ATTEMPTS); i++) {
            var endpoint = source ? line.sourceAt(next) : line.targetAt(next);
            next = (next + 1) % count;
            var status = probeGroupEndpoint(player, line, endpoint, kind).status();
            if (source) line.observeSource(endpoint.pos(), status);
            else line.observeTarget(endpoint.pos(), status);
        }
        if (source) line.nextSourceCheck = next;
        else line.nextTargetCheck = next;
    }

    static MemberEdit removeMember(LiveLineData data, LiveLineData.Line line, Endpoint endpoint, GroupKind kind) {
        if (line == null) return MemberEdit.NOT_MEMBER;
        if (kind == GroupKind.MACHINE) {
            if (endpoint.side() != line.machineInputSide || !line.additionalMachines.contains(endpoint.pos())) return MemberEdit.NOT_MEMBER;
            if (line.pendingCount() > 0) return MemberEdit.PENDING;
            line.additionalMachines.remove(endpoint.pos());
            line.resetMachineCursors();
            line.observeMachine(endpoint.pos(), Availability.UNKNOWN, MachineState.UNKNOWN);
        } else {
            var members = line.additionalContainers(kind);
            if (!members.contains(endpoint)) return MemberEdit.NOT_MEMBER;
            if (line.pendingCount() > 0) return MemberEdit.PENDING;
            members.remove(endpoint);
            if (kind == GroupKind.SOURCE) {
                line.nextSource = line.nextSourceCheck = 0;
                line.observeSource(endpoint.pos(), Availability.UNKNOWN);
            } else {
                line.nextTarget = line.nextTargetCheck = 0;
                line.observeTarget(endpoint.pos(), Availability.UNKNOWN);
            }
        }
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return MemberEdit.REMOVED;
    }

    static String toggleSourceMember(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Endpoint endpoint) {
        return toggleMember(player, data, line, endpoint, GroupKind.SOURCE);
    }

    static String toggleTargetMember(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Endpoint endpoint) {
        return toggleMember(player, data, line, endpoint, GroupKind.TARGET);
    }

    static String toggleMachineMember(ServerPlayer player, LiveLineData data, LiveLineData.Line line, BlockPos pos) {
        if (line == null || line.machine == null || line.machineBlockId == null) return "machine_group_needs_machine";
        if (line.pendingCount() > 0) return "pending";
        if (line.additionalMachines.contains(pos)) {
            removeMember(data, line, new Endpoint(pos, line.machineInputSide), GroupKind.MACHINE);
            return "machine_group_removed";
        }
        var level = player.serverLevel();
        if (sameDevice(level, pos, line.machine) || sameDevice(level, pos, pos(line.source)) || sameDevice(level, pos, pos(line.target))
                || overlapsBindings(level, line.additionalSources, pos, null, null)
                || overlapsBindings(level, line.additionalTargets, pos, null, null)
                || line.additionalMachines.stream().anyMatch(machine -> sameDevice(level, pos, machine))) return "group_overlap";
        if (line.machineCount() >= GroupKind.MACHINE.maxMembers()) return "machine_group_full";
        if (!fitsMachineGroup(line, pos)) return "too_far";
        if (!line.machineBlockId.equals(bindableMachineBlock(level, player, pos))) return "machine_group_type";
        line.additionalMachines.add(pos.immutable());
        line.resetMachineCursors();
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return "machine_group_added";
    }

    // Saved positions do not need to be loaded to validate their layout.
    static boolean fitsMachineGroup(LiveLineData.Line line, BlockPos pos) {
        return !same(pos, line.machine) && !boundContainer(line, pos)
                && inGroupRange(pos, pos(line.source), pos(line.target), line.machine)
                && !outsideGroupRange(line.additionalSources, pos, null, null)
                && !outsideGroupRange(line.additionalTargets, pos, null, null)
                && line.additionalMachines.stream().noneMatch(machine -> same(pos, machine) || !inRange(pos, machine));
    }

    private static String toggleMember(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Endpoint endpoint,
                                       GroupKind kind) {
        boolean source = kind == GroupKind.SOURCE;
        String prefix = source ? "group_" : "target_group_";
        if (line == null || (source ? line.source : line.target) == null) return prefix + (source ? "needs_source" : "needs_target");
        if (line.pendingCount() > 0) return "pending";
        var group = line.additionalContainers(kind);
        for (var member : group) {
            if (member.pos().equals(endpoint.pos())) {
                removeMember(data, line, member, kind);
                return prefix + "removed";
            }
        }
        var pos = endpoint.pos();
        var input = pos(line.source);
        var output = pos(line.target);
        var level = player.serverLevel();
        if (sameDevice(level, pos, input) || sameDevice(level, pos, output) || sameDevice(level, pos, line.machine)
                || overlapsBindings(level, line.additionalSources, pos, null, null)
                || overlapsBindings(level, line.additionalTargets, pos, null, null)
                || line.additionalMachines.stream().anyMatch(machine -> sameDevice(level, pos, machine))) return "group_overlap";
        if (group.size() + 1 >= kind.maxMembers()) return prefix + "full";
        if (!inGroupRange(pos, input, output, line.machine)
                || outsideGroupRange(source ? line.additionalTargets : line.additionalSources, pos, null, null)
                || line.additionalMachines.stream().anyMatch(machine -> !inRange(pos, machine))) return "too_far";
        if (containerHandler(level, player, endpoint) == null) return "choose_chest";
        group.add(endpoint);
        if (source) line.resetSourceObservations();
        else line.resetTargetObservations();
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return prefix + "added";
    }

    static void cycleTargetDistribution(LiveLineData data, LiveLineData.Line line) {
        line.distribution = line.distribution == TargetDistribution.PRIORITY ? TargetDistribution.ROUND_ROBIN
                : TargetDistribution.PRIORITY;
        line.nextTarget = 0;
        line.output.resetScans();
        data.setDirty();
    }

    static RouteEdit changeRoute(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Route route) {
        if (line == null) return RouteEdit.NOT_READY;
        if (line.route == route) return RouteEdit.UNCHANGED;
        if (line.pendingCount() > 0) return RouteEdit.PENDING;
        if (route != Route.DISCONNECTED) {
            if (!validRoute(line, route)) return RouteEdit.NOT_READY;
            var devices = inspectDevices(player, line);
            if (route == Route.FURNACE && devices.machine() == null && line.additionalMachines.stream()
                    .noneMatch(pos -> observeMachine(player, line, pos).isAvailable())) return RouteEdit.NOT_READY;
            if (!devices.target().isAvailable() && line.additionalTargets.stream()
                    .noneMatch(member -> probeGroupEndpoint(player, line, member, GroupKind.TARGET).isAvailable())) return RouteEdit.NOT_READY;
            if (devices.source().value() == null && line.additionalSources.stream()
                    .noneMatch(member -> probeSource(player, line, member).isAvailable())) return RouteEdit.NOT_READY;
        }
        line.route = route;
        line.resetTransferHistory();
        line.stop();
        data.setDirty();
        return RouteEdit.APPLIED;
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        var server = event.getServer();
        if (server.getTickCount() % INTERVAL != 0) return;
        var players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        int size = players.size();
        int cursor = CURSORS.getOrDefault(server, 0) % size;
        int quota = Math.min(size, PLAYERS_PER_INTERVAL);
        var candidates = new ArrayList<ServerPlayer>(quota);
        for (int offset = 0; offset < quota; offset++) {
            var player = players.get((cursor + offset) % size);
            if (allowed(player)) candidates.add(player);
            else stopLines(player.serverLevel(), player.getUUID(), LiveLineData.get(player.serverLevel()));
        }
        runScheduledLines(candidates);
        CURSORS.put(server, (cursor + (quota == size ? 1 : quota)) % size);
    }

    static void runScheduledLines(List<ServerPlayer> players) {
        record Candidate(ServerPlayer player, LiveLineData data, LiveLineData.PlayerLines lines) {}
        var candidates = new ArrayList<Candidate>(players.size());
        for (var player : players) {
            var data = LiveLineData.get(player.serverLevel());
            var owned = data.findLines(player.getUUID());
            if (owned != null) candidates.add(new Candidate(player, data, owned));
        }
        var scheduled = new HashSet<LiveLineData.Line>();
        // Give each player a turn before spending spare budget on another of that player's lines.
        while (scheduled.size() < LINES_PER_INTERVAL) {
            int before = scheduled.size();
            for (var candidate : candidates) {
                var line = candidate.lines().nextRunning(scheduled);
                if (line == null) continue;
                scheduled.add(line);
                runCycle(candidate.player(), candidate.data(), line);
                if (scheduled.size() == LINES_PER_INTERVAL) return;
            }
            if (scheduled.size() == before) return;
        }
    }

    static void runCycle(ServerPlayer player, LiveLineData data, LiveLineData.Line line) {
        if (line.route == Route.DISCONNECTED) {
            line.stop();
            return;
        }
        if (!validRoute(line, line.route)) {
            inspectDevices(player, line);
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        var source = probeSource(player, line, line.source);
        line.devices = new Devices(source.status(), line.devices.machine(), line.devices.target());
        if (line.sourceCount() > 1) line.observeSource(line.source.pos(), source.status());
        if (line.route == Route.DIRECT) {
            observeMachine(player, line, line.machine);
            deliverToTargets(player, data, line, source, null, ITEMS_PER_CYCLE);
            return;
        }
        var machines = new MachineCycle(player, line);
        if (deliverToTargets(player, data, line, source, machines, ITEMS_PER_CYCLE / 2)) {
            line.feed.result = new Result(Status.HELD, 0);
        } else {
            feedMachines(player, data, line, source, machines, ITEMS_PER_CYCLE / 2);
        }
    }

    private static final class MachineCycle {
        private final ServerPlayer player;
        private final LiveLineData.Line line;
        private final Map<Integer, ProbeResult<MachineHandle>> cache = new HashMap<>();

        MachineCycle(ServerPlayer player, LiveLineData.Line line) {
            this.player = player;
            this.line = line;
        }

        ProbeResult<MachineHandle> probe(int index) {
            var probe = cache.get(index);
            if (probe == null && cache.size() < MACHINE_ATTEMPTS) {
                probe = observeMachine(player, line, line.machineAt(index));
                cache.put(index, probe);
            }
            return probe;
        }
    }

    private record Origin(BlockPos pos, IItemHandler handler) {}

    /** Returns whether the output leg needs to hold feed while it finds room or delivers its buffer. */
    private static boolean deliverToTargets(ServerPlayer player, LiveLineData data, LiveLineData.Line line,
                                            ProbeResult<IItemHandler> primarySource, MachineCycle machines, int budget) {
        var leg = line.output;
        long tick = player.serverLevel().getGameTime();
        boolean pending = !leg.pending.isEmpty();
        boolean fromSources = !pending && machines == null, fromMachines = !pending && machines != null;
        int sources = pending ? 1 : fromSources ? line.sourceCount() : line.machineCount();
        int start = fromSources ? line.nextSource : fromMachines ? line.nextMachineOutput : 0;
        // Keep the same cohort until the target sweep completes. Large arrays reserve one
        // new probe for feed, which may start outside this cohort.
        int machineAttempts = sources > MACHINE_ATTEMPTS ? MACHINE_ATTEMPTS - 1 : MACHINE_ATTEMPTS;
        int sourceAttempts = pending ? 1 : Math.min(fromSources ? SOURCE_ATTEMPTS : machineAttempts, sources - leg.examinedSources);
        var origins = new Origin[sourceAttempts];
        if (pending) origins[0] = new Origin(null, null);
        if (fromMachines) {
            for (int offset = 0; offset < sourceAttempts; offset++) {
                int index = (start + offset) % sources;
                var machine = machines.probe(index).value();
                origins[offset] = new Origin(line.machineAt(index), machine == null ? null : machine.output());
            }
        }
        Predicate<ItemStack> filter = fromSources ? line.filter::matches : null;
        int targets = line.targetCount();
        int targetAttempts = Math.min(TARGET_ATTEMPTS, targets - leg.examinedTargets);
        boolean roundRobin = line.distribution == TargetDistribution.ROUND_ROBIN;

        for (int attempt = 0; attempt < targetAttempts; attempt++) {
            int index = ((roundRobin ? line.nextTarget : 0) + leg.examinedTargets) % targets;
            var endpoint = line.targetAt(index);
            var to = probeDeliveryTarget(player, line, index).value();
            var outcome = Status.UNAVAILABLE;
            if (to != null) {
                int checked = leg.checkedOrigins;
                boolean dry = leg.currentTargetDry;
                outcome = leg.currentTargetOutcome;
                // Reuse the same input candidates at each target. If the output sweep spans
                // cycles, keep the cohort until it finishes so compatible pairs cannot be skipped.
                for (int offset = 0; offset < sourceAttempts; offset++) {
                    int bit = 1 << offset;
                    if ((checked & bit) != 0) continue;
                    int sourceIndex = (start + offset) % sources;
                    if (origins[offset] == null) {
                        var member = line.sourceAt(sourceIndex);
                        var probe = sourceIndex == 0 ? primarySource : probeSource(player, line, member);
                        if (sources > 1) line.observeSource(member.pos(), probe.status());
                        origins[offset] = new Origin(member.pos(), probe.value());
                    }
                    var origin = origins[offset];
                    transfer(data, line, leg, tick, origin.pos(), origin.handler(), endpoint.pos(), to, budget, filter);
                    var status = leg.result.status();
                    if (status == Status.MOVED || !pending && !leg.pending.isEmpty()) {
                        if (fromSources) line.nextSource = (sourceIndex + 1) % sources;
                        if (fromMachines) line.nextMachineOutput = (sourceIndex + 1) % sources;
                        if (roundRobin && status == Status.MOVED) line.nextTarget = (index + 1) % targets;
                        leg.resetSourceSweep();
                        leg.resetTargetSweep();
                        leg.outputBackpressured = !leg.pending.isEmpty();
                        return leg.outputBackpressured;
                    }
                    if (status == Status.SEARCHING) continue;
                    checked |= bit;
                    dry &= status == Status.EMPTY || !pending && origin.handler() == null;
                    outcome = mergeOutcome(outcome, status);
                }
                if (checked != (1 << sourceAttempts) - 1) {
                    // Finish the current target's slot windows before folding its result into the sweep.
                    leg.checkedOrigins = checked;
                    leg.currentTargetOutcome = outcome;
                    leg.currentTargetDry = dry;
                    leg.result = new Result(Status.SEARCHING, 0);
                    return true;
                }
                if (dry) {
                    // No extractable stock in this cohort, so other outputs cannot help.
                    finishTargetSweep(line, sources, sourceAttempts, fromSources, fromMachines, outcome);
                    return leg.outputBackpressured || deliveryBlocked(leg.groupOutcome);
                }
            }
            leg.resetTargetOrigins();
            leg.targetOutcome = mergeOutcome(leg.targetOutcome, outcome);
            if (++leg.examinedTargets == targets) {
                finishTargetSweep(line, sources, sourceAttempts, fromSources, fromMachines, leg.targetOutcome);
                return true;
            }
        }
        leg.result = new Result(Status.SEARCHING, 0);
        return true;
    }

    private static void finishTargetSweep(LiveLineData.Line line, int sources, int attempts,
                                          boolean fromSources, boolean fromMachines, Status outcome) {
        var leg = line.output;
        leg.resetTargetSweep();
        if (fromSources || fromMachines) {
            if (fromSources) line.nextSource = (line.nextSource + attempts) % sources;
            else line.nextMachineOutput = (line.nextMachineOutput + attempts) % sources;
            leg.groupOutcome = mergeOutcome(leg.groupOutcome, outcome);
            leg.examinedSources += attempts;
            if (leg.examinedSources < sources) {
                leg.result = new Result(Status.SEARCHING, 0);
                return;
            }
            outcome = leg.groupOutcome;
            leg.resetSourceSweep();
        }
        leg.result = new Result(outcome, 0);
        // A dry cohort does not clear blockage seen in this or the last completed array sweep.
        leg.outputBackpressured = fromMachines && deliveryBlocked(outcome);
    }

    private static boolean deliveryBlocked(Status status) {
        return status == Status.BLOCKED || status == Status.REJECTED;
    }

    private static Status mergeOutcome(Status previous, Status next) {
        if (previous == Status.BLOCKED || next == Status.BLOCKED) return Status.BLOCKED;
        if (previous == Status.REJECTED || next == Status.REJECTED) return Status.REJECTED;
        return previous == Status.EMPTY || next == Status.EMPTY ? Status.EMPTY : Status.UNAVAILABLE;
    }

    private static ProbeResult<IItemHandler> probeDeliveryTarget(ServerPlayer player, LiveLineData.Line line, int index) {
        var member = line.targetAt(index);
        var probe = probeGroupEndpoint(player, line, member, GroupKind.TARGET);
        if (index == 0) line.devices = new Devices(line.devices.source(), line.devices.machine(), probe.status());
        if (line.targetCount() > 1) line.observeTarget(member.pos(), probe.status());
        return probe;
    }

    private static void feedMachines(ServerPlayer player, LiveLineData data, LiveLineData.Line line,
                                     ProbeResult<IItemHandler> primary, MachineCycle machines, int budget) {
        var leg = line.feed;
        int count = line.machineCount(), start = line.nextMachineFeed;
        int visited = 0;
        boolean hadPending = !leg.pending.isEmpty();
        var sources = new HashMap<Integer, ProbeResult<IItemHandler>>();
        for (; visited < Math.min(count, MACHINE_ATTEMPTS); visited++) {
            int index = (start + visited) % count;
            var probe = machines.probe(index);
            if (probe == null) break; // The other leg already used the remaining world probes.
            var status = Status.UNAVAILABLE;
            if (probe.isAvailable()) {
                pullFromSources(player, data, line, primary, sources, line.machineAt(index), probe.value(), budget);
                status = leg.result.status();
                if (status == Status.MOVED || !hadPending && !leg.pending.isEmpty()) {
                    line.nextMachineFeed = (index + 1) % count;
                    leg.resetSourceSweep();
                    return;
                }
            }
            if (status == Status.SEARCHING) continue;
            // One bit per machine. A partial slot or source sweep is not a completed result.
            leg.checkedMachines |= 1L << index;
            leg.groupOutcome = mergeOutcome(leg.groupOutcome, status);
            if (Long.bitCount(leg.checkedMachines) == count) {
                line.nextMachineFeed = (index + 1) % count;
                leg.result = new Result(leg.groupOutcome, 0);
                leg.resetSourceSweep();
                return;
            }
        }
        // If every machine fit this cycle, give a different machine first use of the source probes.
        line.nextMachineFeed = (start + (visited == count ? 1 : visited)) % count;
        leg.result = new Result(Status.SEARCHING, 0);
    }

    private static void pullFromSources(ServerPlayer player, LiveLineData data, LiveLineData.Line line,
                                        ProbeResult<IItemHandler> primary, Map<Integer, ProbeResult<IItemHandler>> probes,
                                        BlockPos machinePos, MachineHandle machine, int budget) {
        var leg = line.feed;
        var level = player.serverLevel();
        long tick = level.getGameTime();
        if (!leg.pending.isEmpty()) {
            transfer(data, line, leg, tick, null, null, machinePos, machine.input(), budget,
                    stack -> machine.acceptsInput(level, stack));
            return;
        }
        int members = line.sourceCount();
        var sweep = line.machineSources.computeIfAbsent(machinePos, pos -> new LiveLineData.FeedSweep());
        for (int i = 0; i < Math.min(members, SOURCE_ATTEMPTS); i++) {
            int index = sweep.nextSource;
            var member = line.sourceAt(index);
            var probe = probes.get(index);
            if (probe == null) {
                if (probes.size() >= SOURCE_ATTEMPTS) break;
                probe = index == 0 ? primary : probeSource(player, line, member);
                probes.put(index, probe);
                if (members > 1) line.observeSource(member.pos(), probe.status());
            }
            var from = probe.value();
            var status = Status.UNAVAILABLE;
            if (from != null) {
                transfer(data, line, leg, tick, member.pos(), from, machinePos, machine.input(), budget,
                        stack -> line.filter.matches(stack) && machine.acceptsInput(level, stack));
                status = leg.result.status();
                if (status == Status.SEARCHING) return;
            }
            sweep.nextSource = (index + 1) % members;
            if (status == Status.MOVED || status == Status.BLOCKED || !leg.pending.isEmpty()) {
                sweep.reset();
                return;
            }
            sweep.outcome = mergeOutcome(sweep.outcome, status);
            if (++sweep.examined == members) {
                leg.result = new Result(sweep.outcome, 0);
                sweep.reset();
                return;
            }
        }
        leg.result = new Result(Status.SEARCHING, 0);
    }

    private static void transfer(LiveLineData data, LiveLineData.Line line, LiveLineData.Leg leg, long tick,
                                 BlockPos source, IItemHandler from, BlockPos target, IItemHandler to, int budget,
                                 Predicate<ItemStack> inputFilter) {
        if (from == to || (from == null && leg.pending.isEmpty())) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        boolean delivering = !leg.pending.isEmpty();
        int sourceSlots = delivering ? 0 : from.getSlots(), targetSlots = to.getSlots();
        TransferSlots.Cursor cursor = null;
        if (sourceSlots > TransferSlots.PER_STEP || targetSlots > TransferSlots.PER_STEP) {
            cursor = delivering ? leg.pendingSlotsByTarget.computeIfAbsent(target, key -> new TransferSlots.Cursor())
                    : leg.slotsByPair.computeIfAbsent(new LiveLineData.Leg.SlotPair(source, target), key -> new TransferSlots.Cursor());
            cursor.prepare(sourceSlots, targetSlots);
        }
        int firstSource = cursor == null ? 0 : cursor.sourceStart;
        int firstTarget = cursor == null ? 0 : cursor.targetStart;
        var targetWindow = targetSlots <= TransferSlots.PER_STEP ? to
                : new TransferSlots(to, firstTarget, Math.min(TransferSlots.PER_STEP, targetSlots - firstTarget));
        var pending = leg.pending;
        int deferred = Math.max(0, pending.getCount() - budget);
        var result = ItemTransfer.step(Math.min(TransferSlots.PER_STEP, sourceSlots - firstSource),
                (slot, count, simulate) -> from.extractItem(firstSource + slot, count, simulate),
                (stack, simulate) -> ItemHandlerHelper.insertItemStacked(targetWindow, stack.copy(), simulate),
                stack -> (inputFilter == null || inputFilter.test(stack)) && accepts(targetWindow, stack),
                ItemStack::getCount, deferred == 0 ? pending : pending.copyWithCount(budget), budget);
        var remainder = deferred == 0 ? result.pending() : pending.copyWithCount(deferred + result.pending().getCount());
        if (!ItemStack.matches(pending, remainder)) {
            leg.pending = remainder;
            if (delivering && remainder.isEmpty()) leg.pendingSlotsByTarget.clear();
            data.setDirty();
        }
        var status = switch (result.status()) {
            case MOVED -> Status.MOVED;
            case EMPTY -> Status.EMPTY;
            case BLOCKED -> Status.BLOCKED;
            case REJECTED -> Status.REJECTED;
        };
        if (cursor != null) status = cursor.advance(status);
        leg.result = new Result(status, result.moved());
        if (result.moved() > 0) {
            if (leg == line.feed) line.telemetry.recordFeed(tick, result.moved());
            else line.telemetry.recordOutput(tick, result.moved());
        }
    }

    static boolean accepts(IItemHandler target, ItemStack stack) {
        if (stack.isEmpty()) return false;
        int slots = target.getSlots();
        for (int slot = 0; slot < slots; slot++) {
            if (!target.isItemValid(slot, stack)) continue;
            if (!target.getStackInSlot(slot).isEmpty() || target.getSlotLimit(slot) <= 0) return true;
            // Sided proxies can defer recipe checks to insertion even when isItemValid is true.
            if (target.insertItem(slot, stack.copyWithCount(1), true).isEmpty()) return true;
        }
        return slots == 0;
    }

    private static boolean validRoute(LiveLineData.Line line, Route route) {
        if (route == Route.DISCONNECTED || line.source == null || line.target == null) return false;
        var source = line.source.pos();
        var target = line.target.pos();
        return !same(source, target) && inRange(source, target)
                && (route == Route.DIRECT || (line.machine != null && !same(source, line.machine)
                && !same(target, line.machine) && inRange(source, line.machine) && inRange(target, line.machine)));
    }

    private static boolean same(BlockPos a, BlockPos b) { return a != null && a.equals(b); }
    static boolean inRange(BlockPos a, BlockPos b) {
        return a == null || b == null || a.distSqr(b) <= MAX_RANGE_SQUARED;
    }

    static boolean inGroupRange(BlockPos member, BlockPos source, BlockPos target, BlockPos machine) {
        return inRange(member, source) && inRange(member, target) && inRange(member, machine);
    }

    private static boolean outsideGroupRange(List<Endpoint> members, BlockPos source, BlockPos target, BlockPos machine) {
        return members.stream().anyMatch(member -> !inGroupRange(member.pos(), source, target, machine));
    }

    private static boolean overlapsBindings(ServerLevel level, List<Endpoint> members, BlockPos source, BlockPos target,
                                            BlockPos machine) {
        return members.stream().anyMatch(member -> sameDevice(level, member.pos(), source)
                || sameDevice(level, member.pos(), target) || sameDevice(level, member.pos(), machine));
    }

    private record Inspection(ProbeResult<IItemHandler> source, MachineHandle machine, ProbeResult<IItemHandler> target) {}

    private static BlockPos pos(Endpoint endpoint) { return endpoint == null ? null : endpoint.pos(); }

    private static boolean sameDevice(ServerLevel level, BlockPos a, BlockPos b) {
        return same(a, b) || a != null && b != null && a.distManhattan(b) == 1
                && b.equals(UniversalDeviceAdapter.connectedChestPartner(level, a));
    }

    private static ResourceLocation blockId(ServerLevel level, BlockPos pos) {
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock());
    }

    static ResourceLocation bindableMachineBlock(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return UniversalDeviceAdapter.canBindMachine(level, player, pos) ? blockId(level, pos) : null;
    }

    private static ProbeResult<MachineHandle> observeMachine(ServerPlayer player, LiveLineData.Line line, BlockPos pos) {
        var probe = probeMachine(player.serverLevel(), player, line, pos);
        if (Objects.equals(pos, line.machine)) {
            line.devices = new Devices(line.devices.source(), probe.status(), line.devices.target());
        }
        if (pos != null) line.observeMachine(pos, probe.status(), probe.isAvailable() ? probe.value().state() : MachineState.UNKNOWN);
        return probe;
    }

    private static ProbeResult<MachineHandle> probeMachine(ServerLevel level, ServerPlayer player, LiveLineData.Line line, BlockPos pos) {
        var status = UniversalDeviceAdapter.checkAccess(level, player, pos);
        if (status != Availability.AVAILABLE) return new ProbeResult<>(status, null);
        if (!blockId(level, pos).equals(line.machineBlockId)) return new ProbeResult<>(Availability.MISSING, null);
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
        if (same(pos, pos(line.source)) || same(pos, pos(line.target))
                || boundContainer(line, partner) || boundMachine(line, partner)) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        var probe = UniversalDeviceAdapter.probeMachine(level, player, pos, line.machineInputSide, line.machineOutputSide);
        return probe.status() == Availability.MISSING ? new ProbeResult<>(Availability.INACCESSIBLE, null) : probe;
    }

    private static ProbeResult<IItemHandler> probeSource(ServerPlayer player, LiveLineData.Line line, Endpoint endpoint) {
        return probeGroupEndpoint(player, line, endpoint, GroupKind.SOURCE);
    }

    private static ProbeResult<IItemHandler> probeGroupEndpoint(ServerPlayer player, LiveLineData.Line line, Endpoint endpoint,
                                                                GroupKind kind) {
        var level = player.serverLevel();
        var probe = probeContainer(level, player, endpoint);
        if (!probe.isAvailable()) return probe;
        // Already bound single chests can be joined later. Do not move items between
        // two faces of the same inventory or give a joined chest two scheduling turns.
        var pos = endpoint.pos();
        var opposite = kind == GroupKind.SOURCE ? line.target : line.source;
        if (same(pos, pos(opposite)) || same(pos, line.machine)) return new ProbeResult<>(Availability.INACCESSIBLE, null);
        var partner = UniversalDeviceAdapter.connectedChestPartner(level, pos);
        if (boundMachine(line, partner) || boundContainer(line, partner)) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return probe;
    }

    private static boolean boundContainer(LiveLineData.Line line, BlockPos pos) {
        return pos != null && (same(pos, pos(line.source)) || same(pos, pos(line.target))
                || line.additionalSources.stream().anyMatch(member -> pos.equals(member.pos()))
                || line.additionalTargets.stream().anyMatch(member -> pos.equals(member.pos())));
    }

    private static boolean boundMachine(LiveLineData.Line line, BlockPos pos) {
        return pos != null && (same(pos, line.machine) || line.additionalMachines.contains(pos));
    }

    private static Inspection inspectDevices(ServerPlayer player, LiveLineData.Line line) {
        var source = probeSource(player, line, line.source);
        var target = probeGroupEndpoint(player, line, line.target, GroupKind.TARGET);
        var processing = observeMachine(player, line, line.machine);
        line.devices = new Devices(source.status(), processing.status(), target.status());
        if (line.sourceCount() > 1) line.observeSource(line.source.pos(), source.status());
        if (line.targetCount() > 1) line.observeTarget(line.target.pos(), target.status());
        return new Inspection(source, processing.value(), target);
    }

    static void inspect(ServerPlayer player, LiveLineData.Line line) {
        var level = player.serverLevel();
        var devices = inspectDevices(player, line);
        line.sourceBlockId = devices.source().isAvailable() ? blockId(level, line.source.pos()) : null;
        line.targetBlockId = devices.target().isAvailable() ? blockId(level, line.target.pos()) : null;
        var machineStatus = line.devices.machine();
        var machine = machineStatus == Availability.AVAILABLE || machineStatus == Availability.INACCESSIBLE
                ? UniversalDeviceAdapter.probeMachineTelemetry(level, player, line.machine, line.machineInputSide,
                        line.machineOutputSide) : DeviceTelemetry.UNKNOWN;
        line.deviceTelemetry = new Telemetry(
                devices.source().isAvailable() ? UniversalDeviceAdapter.probeTelemetry(level, player, line.source.pos(), line.source.side())
                        : DeviceTelemetry.UNKNOWN,
                machine,
                devices.target().isAvailable() ? UniversalDeviceAdapter.probeTelemetry(level, player, line.target.pos(), line.target.side())
                        : DeviceTelemetry.UNKNOWN);
    }

    private static boolean recover(ServerPlayer player, LiveLineData.Leg leg) {
        if (leg.pending.isEmpty()) return false;
        var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), leg.pending.copy());
        entity.setTarget(player.getUUID());
        if (!player.serverLevel().addFreshEntity(entity)) return false;
        leg.pending = ItemStack.EMPTY;
        leg.resetScans();
        return true;
    }

    static IItemHandler containerHandler(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        return probeContainer(level, player, endpoint).value();
    }

    private static ProbeResult<IItemHandler> probeContainer(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        return UniversalDeviceAdapter.probeContainer(level, player, pos(endpoint), endpoint == null ? null : endpoint.side());
    }

    public static boolean allowed(ServerPlayer player) {
        return player.isAlive() && !player.isSpectator()
                && (player.hasPermissions(2) || player.serverLevel().getServer().isSingleplayerOwner(player.getGameProfile()));
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) stop(player.serverLevel(), player);
    }

    @SubscribeEvent
    public static void onDimensionChange(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var previous = player.serverLevel().getServer().getLevel(event.getFrom());
            if (previous != null) stop(previous, player);
        }
    }

    @SubscribeEvent
    public static void onClone(PlayerEvent.Clone event) {
        // A death or End exit can replace the player directly in another dimension.
        if (event.getOriginal() instanceof ServerPlayer original) stop(original.serverLevel(), original);
    }

    @SubscribeEvent
    public static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) stop(player.serverLevel(), player);
    }

    private static void stop(ServerLevel level, ServerPlayer player) {
        stopLines(level, player.getUUID(), LiveLineData.get(level));
        LAST_REQUEST.remove(player);
        LAST_SYNC.remove(player);
        LAST_MEMBER_QUERY.remove(player);
    }

    private static void stopLines(ServerLevel level, UUID owner, LiveLineData data) {
        var owned = data.findLines(owner);
        if (owned == null) return;
        for (var line : owned.all()) {
            line.stop();
            line.media.pauseAll();
            stopRelay(level, line, owner);
        }
    }

    static Endpoint controlEndpoint(LiveLineData.Line line, ControlSource source) {
        if (line == null || source == null) return null;
        return switch (source) {
            case NONE -> null;
            case TARGET -> line.target;
            case SOURCE -> line.source;
        };
    }

    static ControlEdit changeControlSource(ServerPlayer player, LiveLineData data, LiveLineData.Line line, ControlSource source) {
        if (line == null || source == null) return ControlEdit.NOT_READY;
        var level = player.serverLevel();
        var relay = relayEntity(level, line.relay);
        if (relay == null || !relay.isOwnedBy(player.getUUID(), line.id) || !player.mayInteract(level, line.relay)) {
            return ControlEdit.NOT_READY;
        }
        if (source == ControlSource.NONE) {
            boolean changed = line.controlSource != ControlSource.NONE;
            line.controlSource = ControlSource.NONE;
            relay.bind(ControlSource.NONE, null);
            relay.clearReading();
            if (changed) {
                data.setDirty();
                return ControlEdit.DISCONNECTED;
            }
            return ControlEdit.UNCHANGED;
        }
        var endpoint = controlEndpoint(line, source);
        if (endpoint == null || !inRange(line.relay, endpoint.pos())) return ControlEdit.NOT_READY;
        var handler = containerHandler(level, player, endpoint);
        if (handler == null) return ControlEdit.NOT_READY;
        boolean changed = line.controlSource != source;
        line.controlSource = source;
        relay.bind(source, endpoint);
        relay.update(handler, line.relayThreshold, line.controlCompare);
        if (changed) {
            data.setDirty();
            return ControlEdit.APPLIED;
        }
        return ControlEdit.UNCHANGED;
    }

    static boolean changeControlCompare(ServerPlayer player, LiveLineData data, LiveLineData.Line line, ControlCompare compare) {
        if (line == null || compare == null) return false;
        var level = player.serverLevel();
        var relay = relayEntity(level, line.relay);
        if (relay == null || !relay.isOwnedBy(player.getUUID(), line.id) || !player.mayInteract(level, line.relay)) return false;
        if (line.controlCompare != compare) {
            line.controlCompare = compare;
            data.setDirty();
        }
        refreshRelay(level, player, line);
        return true;
    }

    static boolean adjustRelayThreshold(ServerPlayer player, LiveLineData data, LiveLineData.Line line, int delta) {
        if (line == null) return false;
        var level = player.serverLevel();
        var relay = relayEntity(level, line.relay);
        if (relay == null || !relay.isOwnedBy(player.getUUID(), line.id) || !player.mayInteract(level, line.relay)) return false;
        refreshRelay(level, player, line);
        if (!relay.isOwnedBy(player.getUUID(), line.id)) return false;
        int effective = relay.effectiveThreshold(line.relayThreshold);
        int threshold = relay.effectiveThreshold((long) effective + delta);
        if (threshold == effective) return true;
        if (threshold != line.relayThreshold) {
            line.relayThreshold = threshold;
            data.setDirty();
        }
        refreshRelay(level, player, line);
        return true;
    }

    static void refreshRelay(ServerLevel level, ServerPlayer player, LiveLineData.Line line) {
        if (line == null || line.relay == null) return;
        var relay = relayEntity(level, line.relay);
        if (relay == null || !relay.isOwnedBy(player.getUUID(), line.id) || !player.mayInteract(level, line.relay)) {
            stopRelay(level, line, player.getUUID());
            return;
        }
        var endpoint = controlEndpoint(line, line.controlSource);
        if (!relay.matches(line.controlSource, endpoint)) {
            stopRelay(level, line, player.getUUID());
            return;
        }
        if (endpoint == null || !inRange(line.relay, endpoint.pos())) {
            relay.clearReading();
            return;
        }
        var handler = containerHandler(level, player, endpoint);
        if (handler == null) {
            relay.clearReading();
        } else {
            relay.update(handler, line.relayThreshold, line.controlCompare);
        }
    }

    static void stopRelay(ServerLevel level, LiveLineData.Line line, UUID owner) {
        if (line == null || line.relay == null) return;
        BlockPos pos = line.relay;
        line.relay = null;
        var relay = relayEntity(level, pos);
        if (relay != null && relay.isOwnedBy(owner, line.id)) relay.release();
    }

    static RelayReading relayReading(ServerLevel level, LiveLineData.Line line, UUID owner) {
        var relay = relayEntity(level, line.relay);
        return relay == null ? null : relay.reading(owner, line.id, line.relayThreshold, line.controlSource, line.controlCompare);
    }

    private static StockRelay.Entity relayEntity(ServerLevel level, BlockPos pos) {
        return pos != null && level.hasChunkAt(pos) && level.getBlockEntity(pos) instanceof StockRelay.Entity relay
                ? relay : null;
    }

    static void feedback(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }
}
