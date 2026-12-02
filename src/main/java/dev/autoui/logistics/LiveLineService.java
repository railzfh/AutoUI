package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Devices;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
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
import dev.autoui.logistics.LiveLineNetwork.Telemetry;
import dev.autoui.logistics.adapter.DeviceTelemetry;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.MachineHandle;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter.ProbeResult;
import dev.autoui.logistics.filter.FilterRule;
import dev.autoui.logistics.filter.ItemFilter;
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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineService {
    private static final int INTERVAL = 20, ITEMS_PER_CYCLE = 8, PLAYERS_PER_INTERVAL = 8, LINES_PER_INTERVAL = 8;
    private static final int SOURCE_ATTEMPTS = 4;
    private static final int MAX_RANGE_SQUARED = 128 * 128;
    private static final WeakHashMap<MinecraftServer, Integer> CURSORS = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_SYNC = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_MEMBER_QUERY = new WeakHashMap<>();

    private LiveLineService() {}

    static void handle(ServerPlayer player, Action action, String expectedLine) {
        if (!NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) return;
        var level = player.serverLevel();
        int tick = level.getServer().getTickCount();
        var requests = action == Action.SYNC ? LAST_SYNC : LAST_REQUEST;
        var last = requests.get(player);
        if (last != null && tick - last < (action == Action.SYNC ? 10 : 2)) return;
        requests.put(player, tick);
        if (!allowed(player)) {
            if (action != Action.SYNC) feedback(player, "unauthorized");
            PacketDistributor.sendToPlayer(player, Snapshot.empty(Status.UNAUTHORIZED));
            return;
        }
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
                    boolean machine = action == Action.BIND_MACHINE;
                    var machineBlock = machine ? bindableMachineBlock(level, player, endpoint.pos()) : null;
                    if (machine ? machineBlock == null : containerHandler(level, player, endpoint) == null) {
                        feedback(player, machine ? "choose_furnace" : "choose_chest");
                    } else {
                        var source = action == Action.BIND_SOURCE ? endpoint : line.source;
                        var target = action == Action.BIND_TARGET ? endpoint : line.target;
                        var middle = machine ? endpoint.pos() : line.machine;
                        var sourcePos = source == null ? null : source.pos();
                        var targetPos = target == null ? null : target.pos();
                        if (sameDevice(level, sourcePos, targetPos) || sameDevice(level, sourcePos, middle)
                                || sameDevice(level, middle, targetPos)) {
                            feedback(player, "same_chest");
                        } else if (line.additionalSources.stream().anyMatch(member ->
                                sameDevice(level, member.pos(), sourcePos) || sameDevice(level, member.pos(), targetPos)
                                        || sameDevice(level, member.pos(), middle))) {
                            feedback(player, "group_overlap");
                        } else if (line.additionalSources.stream()
                                .anyMatch(member -> !inGroupRange(member.pos(), sourcePos, targetPos, middle))) {
                            feedback(player, "too_far");
                        } else if (!inRange(sourcePos, targetPos) || !inRange(sourcePos, middle) || !inRange(middle, targetPos)) {
                            feedback(player, "too_far");
                        } else {
                            boolean monitoredChanged = (line.controlSource == ControlSource.TARGET && !Objects.equals(line.target, target))
                                    || (line.controlSource == ControlSource.SOURCE && !Objects.equals(line.source, source));
                            if (monitoredChanged) stopRelay(level, line, player.getUUID());
                            line.source = source;
                            line.target = target;
                            if (machine) {
                                if (line.machine == null && line.route == Route.DIRECT) line.route = Route.FURNACE;
                                if (!Objects.equals(line.machine, middle) || !machineBlock.equals(line.machineBlockId)) {
                                    line.setMachine(middle, machineBlock);
                                }
                            }
                            line.resetSourceObservations();
                            line.stop();
                            data.setDirty();
                            feedback(player, switch (action) {
                                case BIND_SOURCE -> "source_bound";
                                case BIND_TARGET -> "target_bound";
                                default -> line.machineKind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_bound" : "machine_bound";
                            });
                        }
                    }
                } else {
                    feedback(player, action == Action.BIND_MACHINE ? "choose_furnace" : "choose_chest");
                }
            }
            case TOGGLE_SOURCE_MEMBER -> {
                if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    feedback(player, toggleSourceMember(player, data, line,
                            new Endpoint(hit.getBlockPos().immutable(), hit.getDirection())));
                } else {
                    feedback(player, "choose_chest");
                }
            }
            case CLEAR_MACHINE -> {
                if (line.machine != null) {
                    if (line.pendingCount() > 0) feedback(player, "pending");
                    else {
                        var machineKind = line.machineKind;
                        line.setMachine(null, null);
                        if (line.route == Route.FURNACE) line.route = Route.DIRECT;
                        line.resetTransferHistory();
                        line.stop();
                        data.setDirty();
                        feedback(player, machineKind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_cleared" : "machine_cleared");
                    }
                }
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

    private static void sendSnapshot(ServerPlayer player, LiveLineData.PlayerLines owned, RouteEdit routeEdit,
                                     ControlEdit controlEdit) {
        var line = owned.active();
        var level = player.serverLevel();
        inspect(player, line);
        refreshRelay(level, player, line);
        PacketDistributor.sendToPlayer(player, line.snapshot(level.getGameTime(),
                relayReading(level, line, player.getUUID()), routeEdit, controlEdit, owned.selection()));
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
                if (line.running) return "line_running";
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

    static void handleMembers(ServerPlayer player, Endpoint removal, String expectedLine) {
        if (!NetworkRegistry.hasChannel(player.connection, MemberDetails.ID.id())) return;
        var level = player.serverLevel();
        int tick = level.getServer().getTickCount();
        var requests = removal == null ? LAST_MEMBER_QUERY : LAST_REQUEST;
        var last = requests.get(player);
        if (last != null && tick - last < (removal == null ? 20 : 2)) return;
        requests.put(player, tick);
        if (!allowed(player)) {
            PacketDistributor.sendToPlayer(player, new MemberDetails(List.of(), false, MemberEdit.UNAUTHORIZED, null));
            return;
        }
        var data = LiveLineData.get(level);
        var owned = data.editLines(player.getUUID());
        var line = owned.active();
        if (removal != null && !line.id.equals(expectedLine)) {
            if (NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
                sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
            }
            PacketDistributor.sendToPlayer(player, new MemberDetails(List.of(), false, MemberEdit.STALE_LINE, line.id));
            return;
        }
        var edit = removal == null ? MemberEdit.NONE : removeSourceMember(data, line, removal);
        refreshSourceMembers(player, line);
        if (edit == MemberEdit.REMOVED && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
            sendSnapshot(player, owned, RouteEdit.NONE, ControlEdit.NONE);
        }
        PacketDistributor.sendToPlayer(player,
                new MemberDetails(line.sourceMemberDetails(), line.pendingCount() > 0, edit, line.id));
    }

    static void refreshSourceMembers(ServerPlayer player, LiveLineData.Line line) {
        int count = line.sourceCount();
        for (int i = 0; i < Math.min(count, SOURCE_ATTEMPTS); i++) {
            var endpoint = line.sourceAt(line.nextSourceCheck);
            line.nextSourceCheck = (line.nextSourceCheck + 1) % count;
            line.observeSource(endpoint.pos(), probeSource(player, line, endpoint).status());
        }
    }

    static MemberEdit removeSourceMember(LiveLineData data, LiveLineData.Line line, Endpoint endpoint) {
        if (line == null || !line.additionalSources.contains(endpoint)) return MemberEdit.NOT_MEMBER;
        if (line.pendingCount() > 0) return MemberEdit.PENDING;
        line.additionalSources.remove(endpoint);
        line.nextSource = line.nextSourceCheck = 0;
        line.resetTransferHistory();
        line.sourceAvailability.remove(endpoint.pos());
        if (endpoint.pos().equals(line.lastSourceFault)) {
            line.lastSourceFault = null;
            line.sourceFault = Availability.UNKNOWN;
        }
        line.stop();
        data.setDirty();
        return MemberEdit.REMOVED;
    }

    static String toggleSourceMember(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Endpoint endpoint) {
        if (line == null || line.source == null) return "group_needs_source";
        if (line.pendingCount() > 0) return "pending";
        for (var member : line.additionalSources) {
            if (member.pos().equals(endpoint.pos())) {
                return removeSourceMember(data, line, member) == MemberEdit.REMOVED ? "group_removed" : "pending";
            }
        }
        var pos = endpoint.pos();
        var target = line.target == null ? null : line.target.pos();
        var level = player.serverLevel();
        if (sameDevice(level, pos, line.source.pos()) || sameDevice(level, pos, target)
                || sameDevice(level, pos, line.machine)
                || line.additionalSources.stream().anyMatch(member -> sameDevice(level, pos, member.pos()))) return "group_overlap";
        if (line.sourceCount() >= LiveLineData.Line.MAX_SOURCES) return "group_full";
        if (!inGroupRange(pos, line.source.pos(), target, line.machine)) return "too_far";
        if (containerHandler(level, player, endpoint) == null) return "choose_chest";
        line.additionalSources.add(endpoint);
        line.resetSourceObservations();
        line.stop();
        data.setDirty();
        return "group_added";
    }

    static RouteEdit changeRoute(ServerPlayer player, LiveLineData data, LiveLineData.Line line, Route route) {
        if (line == null) return RouteEdit.NOT_READY;
        if (line.route == route) return RouteEdit.UNCHANGED;
        if (line.pendingCount() > 0) return RouteEdit.PENDING;
        if (route != Route.DISCONNECTED) {
            if (!validRoute(line, route)) return RouteEdit.NOT_READY;
            var devices = inspectDevices(player, line);
            if (devices.target() == null
                    || (route == Route.FURNACE && devices.machine() == null)) return RouteEdit.NOT_READY;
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
        var level = player.serverLevel();
        var inspected = inspectDevices(player, line);
        if (!validRoute(line, line.route)) {
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        var to = inspected.target();
        if (line.route == Route.DIRECT) {
            pullFromSources(player, data, line, line.output, inspected.source(), to, ITEMS_PER_CYCLE, null);
            return;
        }
        var machine = inspected.machine();
        if (machine == null) {
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        transfer(data, line, line.output, level.getGameTime(), line.machine, machine.output(), to, ITEMS_PER_CYCLE / 2, null);
        var outStatus = line.output.result.status();
        if (outStatus == Status.BLOCKED || outStatus == Status.UNAVAILABLE || outStatus == Status.SEARCHING) {
            line.feed.result = new Result(Status.HELD, 0);
        } else {
            pullFromSources(player, data, line, line.feed, inspected.source(), machine.input(), ITEMS_PER_CYCLE / 2,
                    stack -> machine.acceptsInput(level, stack));
        }
    }

    private static void pullFromSources(ServerPlayer player, LiveLineData data, LiveLineData.Line line,
                                        LiveLineData.Leg leg, ProbeResult<IItemHandler> primary, IItemHandler to,
                                        int budget, Predicate<ItemStack> recipe) {
        if (to == null) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        long tick = player.serverLevel().getGameTime();
        if (!leg.pending.isEmpty()) {
            transfer(data, line, leg, tick, null, null, to, budget, null);
            return;
        }
        int members = line.sourceCount();
        int attempts = Math.min(members, SOURCE_ATTEMPTS);
        var outcome = Status.SEARCHING;
        for (int i = 0; i < attempts; i++) {
            int index = line.nextSource;
            line.nextSource = (line.nextSource + 1) % members;
            var member = line.sourceAt(index);
            var probe = index == 0 ? primary : probeSource(player, line, member);
            if (members > 1) line.observeSource(member.pos(), probe.status());
            var from = probe.value();
            var status = Status.UNAVAILABLE;
            if (from != null) {
                transfer(data, line, leg, tick, member.pos(), from, to, budget,
                        stack -> line.filter.matches(stack) && (recipe == null || recipe.test(stack)));
                status = leg.result.status();
                if (status == Status.MOVED || status == Status.BLOCKED) {
                    leg.resetSourceSweep();
                    return;
                }
            }
            if (status == Status.SEARCHING || leg.groupOutcome == Status.UNAVAILABLE
                    || status == Status.REJECTED && leg.groupOutcome != Status.SEARCHING) {
                leg.groupOutcome = status;
            }
            if (++leg.examinedSources == members) {
                outcome = leg.groupOutcome;
                leg.resetSourceSweep();
            }
        }
        leg.result = new Result(members == 0 ? Status.UNAVAILABLE : outcome, 0);
    }

    private static void transfer(LiveLineData data, LiveLineData.Line line, LiveLineData.Leg leg, long tick,
                                 BlockPos source, IItemHandler from, IItemHandler to, int budget, Predicate<ItemStack> inputFilter) {
        if (to == null || from == to || (from == null && leg.pending.isEmpty())) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        boolean delivering = !leg.pending.isEmpty();
        int sourceSlots = delivering ? 0 : from.getSlots(), targetSlots = to.getSlots();
        TransferSlots.Cursor cursor = null;
        if (sourceSlots > TransferSlots.PER_STEP || targetSlots > TransferSlots.PER_STEP) {
            cursor = delivering ? leg.pendingSlots : leg.slotsBySource.computeIfAbsent(source, pos -> new TransferSlots.Cursor());
            cursor.prepare(sourceSlots, targetSlots);
        }
        int firstSource = cursor == null ? 0 : cursor.sourceStart;
        int firstTarget = cursor == null ? 0 : cursor.targetStart;
        var targetWindow = targetSlots <= TransferSlots.PER_STEP ? to
                : new TransferSlots(to, firstTarget, Math.min(TransferSlots.PER_STEP, targetSlots - firstTarget));
        boolean[] rejectedInput = {false};
        var result = ItemTransfer.step(Math.min(TransferSlots.PER_STEP, sourceSlots - firstSource), (slot, count, simulate) -> {
            var stack = from.extractItem(firstSource + slot, count, simulate);
            if (simulate && inputFilter != null && !stack.isEmpty() && !inputFilter.test(stack)) {
                rejectedInput[0] = true;
                return ItemStack.EMPTY;
            }
            return stack;
        }, (stack, simulate) -> ItemHandlerHelper.insertItemStacked(targetWindow, stack.copy(), simulate),
                ItemStack::getCount, leg.pending, budget);
        if (!ItemStack.matches(leg.pending, result.pending())) {
            leg.pending = result.pending();
            data.setDirty();
        }
        var status = switch (result.status()) {
            case MOVED -> Status.MOVED;
            case EMPTY -> rejectedInput[0] ? Status.REJECTED : Status.EMPTY;
            case BLOCKED -> Status.BLOCKED;
        };
        if (cursor != null) status = cursor.advance(status, delivering);
        leg.result = new Result(status, result.moved());
        if (result.moved() > 0) {
            if (leg == line.feed) line.telemetry.recordFeed(tick, result.moved());
            else line.telemetry.recordOutput(tick, result.moved());
        }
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

    private record Inspection(ProbeResult<IItemHandler> source, MachineHandle machine, IItemHandler target) {}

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

    private static ProbeResult<MachineHandle> probeMachine(ServerLevel level, ServerPlayer player, LiveLineData.Line line) {
        var status = UniversalDeviceAdapter.checkAccess(level, player, line.machine);
        if (status != Availability.AVAILABLE) return new ProbeResult<>(status, null);
        if (!blockId(level, line.machine).equals(line.machineBlockId)) return new ProbeResult<>(Availability.MISSING, null);
        if (sameDevice(level, line.machine, pos(line.target))) return new ProbeResult<>(Availability.INACCESSIBLE, null);
        var probe = UniversalDeviceAdapter.probeMachine(level, player, line.machine, line.machineInputSide, line.machineOutputSide);
        return probe.status() == Availability.MISSING ? new ProbeResult<>(Availability.INACCESSIBLE, null) : probe;
    }

    private static ProbeResult<IItemHandler> probeSource(ServerPlayer player, LiveLineData.Line line, Endpoint endpoint) {
        var level = player.serverLevel();
        if (sameDevice(level, pos(endpoint), pos(line.target))
                || line.route == Route.FURNACE && sameDevice(level, pos(endpoint), line.machine)) {
            return new ProbeResult<>(Availability.INACCESSIBLE, null);
        }
        return probeContainer(level, player, endpoint);
    }

    private static Inspection inspectDevices(ServerPlayer player, LiveLineData.Line line) {
        var level = player.serverLevel();
        var source = probeSource(player, line, line.source);
        var target = probeContainer(level, player, line.target);
        var processing = probeMachine(level, player, line);
        var machine = processing.value();
        line.devices = new Devices(source.status(), processing.status(), target.status());
        line.machineState = machine == null ? MachineState.UNKNOWN : machine.state();
        return new Inspection(source, machine, target.value());
    }

    static void inspect(ServerPlayer player, LiveLineData.Line line) {
        var level = player.serverLevel();
        var devices = inspectDevices(player, line);
        var machineStatus = line.devices.machine();
        var machine = machineStatus == Availability.AVAILABLE || machineStatus == Availability.INACCESSIBLE
                ? UniversalDeviceAdapter.probeMachineTelemetry(level, player, line.machine, line.machineInputSide,
                        line.machineOutputSide) : DeviceTelemetry.UNKNOWN;
        line.deviceTelemetry = new Telemetry(
                devices.source().isAvailable() ? UniversalDeviceAdapter.probeTelemetry(level, player, line.source.pos(), line.source.side())
                        : DeviceTelemetry.UNKNOWN,
                machine,
                devices.target() != null ? UniversalDeviceAdapter.probeTelemetry(level, player, line.target.pos(), line.target.side())
                        : DeviceTelemetry.UNKNOWN);
    }

    private static boolean recover(ServerPlayer player, LiveLineData.Leg leg) {
        if (leg.pending.isEmpty()) return false;
        var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), leg.pending.copy());
        entity.setTarget(player.getUUID());
        if (!player.serverLevel().addFreshEntity(entity)) return false;
        leg.pending = ItemStack.EMPTY;
        return true;
    }

    static IItemHandler containerHandler(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        return probeContainer(level, player, endpoint).value();
    }

    private static ProbeResult<IItemHandler> probeContainer(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        return UniversalDeviceAdapter.probeContainer(level, player, pos(endpoint), endpoint == null ? null : endpoint.side());
    }

    static boolean allowed(ServerPlayer player) {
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

    private static void feedback(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }
}
