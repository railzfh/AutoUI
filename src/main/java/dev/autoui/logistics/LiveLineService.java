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
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.wrapper.SidedInvWrapper;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.WeakHashMap;
import java.util.Objects;
import java.util.UUID;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineService {
    private static final ResourceLocation ENRICHMENT_CHAMBER = ResourceLocation.fromNamespaceAndPath("mekanism", "enrichment_chamber");
    private static final int INTERVAL = 20, ITEMS_PER_CYCLE = 8, PLAYERS_PER_INTERVAL = 8;
    private static final int SOURCE_ATTEMPTS = 4;
    private static final int MAX_RANGE_SQUARED = 128 * 128;
    private static final WeakHashMap<MinecraftServer, Integer> CURSORS = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_SYNC = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_MEMBER_QUERY = new WeakHashMap<>();

    private LiveLineService() {}

    static void handle(ServerPlayer player, Action action) {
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
        var line = data.find(player.getUUID());
        var routeEdit = RouteEdit.NONE;
        var controlEdit = ControlEdit.NONE;
        switch (action) {
            case SYNC -> { }
            case BIND_SOURCE, BIND_TARGET, BIND_MACHINE -> {
                if (line != null && line.pendingCount() > 0) {
                    feedback(player, "pending");
                } else if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    var endpoint = new Endpoint(hit.getBlockPos().immutable(), hit.getDirection());
                    boolean machine = action == Action.BIND_MACHINE;
                    var kind = machine ? machineKind(level, player, endpoint.pos()) : MachineKind.UNKNOWN;
                    if (machine ? probeMachine(level, player, endpoint.pos(), kind).value() == null
                            : chestHandler(level, player, endpoint) == null) {
                        feedback(player, machine ? "choose_furnace" : "choose_chest");
                    } else {
                        var source = action == Action.BIND_SOURCE ? endpoint : line == null ? null : line.source;
                        var target = action == Action.BIND_TARGET ? endpoint : line == null ? null : line.target;
                        var middle = machine ? endpoint.pos() : line == null ? null : line.machine;
                        var sourcePos = source == null ? null : source.pos();
                        var targetPos = target == null ? null : target.pos();
                        if (same(sourcePos, targetPos) || same(sourcePos, middle) || same(middle, targetPos)) {
                            feedback(player, "same_chest");
                        } else if (line != null && line.additionalSources.stream().anyMatch(member ->
                                same(member.pos(), sourcePos) || same(member.pos(), targetPos) || same(member.pos(), middle))) {
                            feedback(player, "group_overlap");
                        } else if (line != null && line.additionalSources.stream()
                                .anyMatch(member -> !inGroupRange(member.pos(), sourcePos, targetPos, middle))) {
                            feedback(player, "too_far");
                        } else if (!inRange(sourcePos, targetPos) || !inRange(sourcePos, middle) || !inRange(middle, targetPos)) {
                            feedback(player, "too_far");
                        } else {
                            line = data.edit(player.getUUID());
                            boolean monitoredChanged = (line.controlSource == ControlSource.TARGET && !Objects.equals(line.target, target))
                                    || (line.controlSource == ControlSource.SOURCE && !Objects.equals(line.source, source));
                            if (monitoredChanged) stopRelay(level, line, player.getUUID());
                            line.source = source;
                            line.target = target;
                            if (machine && line.machine == null && line.route == Route.DIRECT) line.route = Route.FURNACE;
                            line.machine = middle;
                            if (machine) line.machineKind = kind;
                            line.resetSourceObservations();
                            line.stop();
                            data.setDirty();
                            feedback(player, switch (action) {
                                case BIND_SOURCE -> "source_bound";
                                case BIND_TARGET -> "target_bound";
                                default -> kind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_bound" : "machine_bound";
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
                if (line != null && line.machine != null) {
                    if (line.pendingCount() > 0) feedback(player, "pending");
                    else {
                        var machineKind = line.machineKind;
                        line.machine = null;
                        if (line.route == Route.FURNACE) line.route = Route.DIRECT;
                        line.stop();
                        data.setDirty();
                        feedback(player, machineKind == MachineKind.ENRICHMENT_CHAMBER ? "enrichment_cleared" : "machine_cleared");
                    }
                }
            }
            case START -> { if (line != null) start(line); }
            case STOP -> { if (line != null) line.stop(); }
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
                if (line != null && line.pendingCount() > 0 && !line.running) {
                    boolean output = recover(player, line.output);
                    boolean feed = recover(player, line.feed);
                    if (output || feed) data.setDirty();
                    feedback(player, line.pendingCount() == 0 ? "recovered" : "recovery_failed");
                }
            }
        }
        if (line != null) {
            inspect(player, line);
            refreshRelay(level, player, line);
        }
        PacketDistributor.sendToPlayer(player, line == null ? Snapshot.empty(Status.UNBOUND)
                : line.snapshot(relayReading(level, line, player.getUUID()), routeEdit, controlEdit));
    }

    static boolean start(LiveLineData.Line line) {
        if (!validRoute(line, line.route)) return false;
        line.running = true;
        line.resetResults();
        return true;
    }

    static void handleMembers(ServerPlayer player, Endpoint removal) {
        if (!NetworkRegistry.hasChannel(player.connection, MemberDetails.ID.id())) return;
        var level = player.serverLevel();
        int tick = level.getServer().getTickCount();
        var requests = removal == null ? LAST_MEMBER_QUERY : LAST_REQUEST;
        var last = requests.get(player);
        if (last != null && tick - last < (removal == null ? 20 : 2)) return;
        requests.put(player, tick);
        if (!allowed(player)) {
            PacketDistributor.sendToPlayer(player, new MemberDetails(java.util.List.of(), false, MemberEdit.UNAUTHORIZED));
            return;
        }
        var data = LiveLineData.get(level);
        var line = data.find(player.getUUID());
        var edit = removal == null ? MemberEdit.NONE : removeSourceMember(data, line, removal);
        if (line != null) {
            refreshSourceMembers(player, line);
            if (edit == MemberEdit.REMOVED && NetworkRegistry.hasChannel(player.connection, Snapshot.ID.id())) {
                inspect(player, line);
                refreshRelay(level, player, line);
                PacketDistributor.sendToPlayer(player, line.snapshot(relayReading(level, line, player.getUUID()),
                        RouteEdit.NONE, ControlEdit.NONE));
            }
        }
        PacketDistributor.sendToPlayer(player, new MemberDetails(line == null ? java.util.List.of() : line.sourceMemberDetails(),
                line != null && line.pendingCount() > 0, edit));
    }

    static void refreshSourceMembers(ServerPlayer player, LiveLineData.Line line) {
        int count = line.sourceCount();
        for (int i = 0; i < Math.min(count, SOURCE_ATTEMPTS); i++) {
            var endpoint = line.sourceAt(line.nextSourceCheck);
            line.nextSourceCheck = (line.nextSourceCheck + 1) % count;
            line.observeSource(endpoint.pos(), probeChest(player.serverLevel(), player, endpoint).status());
        }
    }

    static MemberEdit removeSourceMember(LiveLineData data, LiveLineData.Line line, Endpoint endpoint) {
        if (line == null || !line.additionalSources.contains(endpoint)) return MemberEdit.NOT_MEMBER;
        if (line.pendingCount() > 0) return MemberEdit.PENDING;
        line.additionalSources.remove(endpoint);
        line.nextSource = line.nextSourceCheck = 0;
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
        if (same(pos, line.source.pos()) || same(pos, target) || same(pos, line.machine)) return "group_overlap";
        if (line.sourceCount() >= LiveLineData.Line.MAX_SOURCES) return "group_full";
        if (!inGroupRange(pos, line.source.pos(), target, line.machine)) return "too_far";
        if (chestHandler(player.serverLevel(), player, endpoint) == null) return "choose_chest";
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
            var devices = inspect(player, line);
            if (devices.target() == null
                    || (route == Route.FURNACE && devices.machine() == null)) return RouteEdit.NOT_READY;
            if (devices.source().value() == null && line.additionalSources.stream()
                    .noneMatch(member -> chestHandler(player.serverLevel(), player, member) != null)) return RouteEdit.NOT_READY;
        }
        line.route = route;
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
        for (int offset = 0; offset < quota; offset++) {
            var player = players.get((cursor + offset) % size);
            var data = LiveLineData.get(player.serverLevel());
            var line = data.find(player.getUUID());
            if (line == null || !line.running) continue;
            if (allowed(player)) runCycle(player, data, line);
            else line.stop();
        }
        CURSORS.put(server, (cursor + quota) % size);
    }

    static void runCycle(ServerPlayer player, LiveLineData data, LiveLineData.Line line) {
        if (line.route == Route.DISCONNECTED) {
            line.stop();
            return;
        }
        var level = player.serverLevel();
        var inspected = inspect(player, line);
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
        transfer(data, line.output, machine.output(), to, 1, ITEMS_PER_CYCLE / 2, null);
        if (line.output.result.status() == Status.BLOCKED || line.output.result.status() == Status.UNAVAILABLE) {
            line.feed.result = new Result(Status.HELD, 0);
        } else {
            pullFromSources(player, data, line, line.feed, inspected.source(), machine.input(), ITEMS_PER_CYCLE / 2,
                    line.machineKind == MachineKind.FURNACE ? level : null);
        }
    }

    private static void pullFromSources(ServerPlayer player, LiveLineData data, LiveLineData.Line line,
                                        LiveLineData.Leg leg, Probe<IItemHandler> primary, IItemHandler to,
                                        int budget, ServerLevel smeltingLevel) {
        if (to == null) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        int members = line.sourceCount();
        int attempts = Math.min(members, SOURCE_ATTEMPTS);
        var outcome = Status.UNAVAILABLE;
        for (int i = 0; i < attempts; i++) {
            int index = line.nextSource;
            line.nextSource = (line.nextSource + 1) % members;
            var member = line.sourceAt(index);
            var probe = index == 0 ? primary : probeChest(player.serverLevel(), player, member);
            if (members > 1) line.observeSource(member.pos(), probe.status());
            var from = probe.value();
            if (from == null) continue;
            transfer(data, leg, from, to, from.getSlots(), budget, smeltingLevel);
            var status = leg.result.status();
            if (status == Status.MOVED || status == Status.BLOCKED) return;
            if (status == Status.REJECTED || outcome == Status.UNAVAILABLE) outcome = status;
        }
        leg.result = new Result(attempts < members ? Status.SEARCHING : outcome, 0);
    }

    private static void transfer(LiveLineData data, LiveLineData.Leg leg, IItemHandler from, IItemHandler to,
                                 int slots, int budget, ServerLevel smeltingLevel) {
        if (from == null || to == null || from == to) {
            leg.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        boolean[] rejectedInput = {false};
        var result = ItemTransfer.step(slots, (slot, count, simulate) -> {
            var stack = from.extractItem(slot, count, simulate);
            if (simulate && smeltingLevel != null && !stack.isEmpty() && smeltingLevel.getRecipeManager()
                    .getRecipeFor(RecipeType.SMELTING, new SingleRecipeInput(stack), smeltingLevel).isEmpty()) {
                rejectedInput[0] = true;
                return ItemStack.EMPTY;
            }
            return stack;
        }, (stack, simulate) -> ItemHandlerHelper.insertItemStacked(to, stack.copy(), simulate),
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
        leg.result = new Result(status, result.moved());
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

    private record Probe<T>(Availability status, T value) {}
    private record ProcessingPorts(IItemHandler input, IItemHandler output, MachineState state) {}
    private record Inspection(Probe<IItemHandler> source, ProcessingPorts machine, IItemHandler target) {}

    private static Availability access(ServerLevel level, ServerPlayer player, BlockPos pos) {
        if (pos == null) return Availability.UNBOUND;
        if (!level.isInWorldBounds(pos)) return Availability.MISSING;
        if (!level.hasChunkAt(pos)) return Availability.UNLOADED;
        return player.mayInteract(level, pos) ? Availability.AVAILABLE : Availability.INACCESSIBLE;
    }

    private static MachineKind machineKind(ServerLevel level, ServerPlayer player, BlockPos pos) {
        if (access(level, player, pos) != Availability.AVAILABLE) return MachineKind.UNKNOWN;
        var state = level.getBlockState(pos);
        if (state.is(Blocks.FURNACE)) return MachineKind.FURNACE;
        return ENRICHMENT_CHAMBER.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()))
                ? MachineKind.ENRICHMENT_CHAMBER : MachineKind.UNKNOWN;
    }

    private static Probe<ProcessingPorts> probeMachine(ServerLevel level, ServerPlayer player, BlockPos pos, MachineKind expected) {
        var status = access(level, player, pos);
        if (status != Availability.AVAILABLE) return new Probe<>(status, null);
        var state = level.getBlockState(pos);
        if (expected == MachineKind.FURNACE && state.is(Blocks.FURNACE)
                && level.getBlockEntity(pos) instanceof FurnaceBlockEntity furnace) {
            // The furnace bottom also exposes the fuel container; transfer reads only result slot 0 of this view.
            if (!furnace.canOpen(player) || SidedInvWrapper.getSlot(furnace, 0, Direction.DOWN) != 2
                    || SidedInvWrapper.getSlot(furnace, 0, Direction.UP) != 0) {
                return new Probe<>(Availability.INACCESSIBLE, null);
            }
            return new Probe<>(Availability.AVAILABLE, new ProcessingPorts(new SidedInvWrapper(furnace, Direction.UP),
                    new SidedInvWrapper(furnace, Direction.DOWN),
                    state.getValue(AbstractFurnaceBlock.LIT) ? MachineState.LIT : MachineState.IDLE));
        }
        if (expected == MachineKind.ENRICHMENT_CHAMBER
                && ENRICHMENT_CHAMBER.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()))) {
            var input = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, Direction.UP);
            var output = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, Direction.DOWN);
            if (input == null || output == null || input == output || input.getSlots() != 1 || output.getSlots() != 1) {
                return new Probe<>(Availability.INACCESSIBLE, null);
            }
            var property = state.getBlock().getStateDefinition().getProperty("active");
            var active = property instanceof BooleanProperty flag
                    ? state.getValue(flag) ? MachineState.LIT : MachineState.IDLE : MachineState.UNKNOWN;
            return new Probe<>(Availability.AVAILABLE, new ProcessingPorts(input, output, active));
        }
        return new Probe<>(Availability.MISSING, null);
    }

    private static Inspection inspect(ServerPlayer player, LiveLineData.Line line) {
        var level = player.serverLevel();
        var source = probeChest(level, player, line.source);
        var target = probeChest(level, player, line.target);
        var processing = probeMachine(level, player, line.machine, line.machineKind);
        var machine = processing.value();
        line.devices = new Devices(source.status(), processing.status(), target.status());
        line.machineState = machine == null ? MachineState.UNKNOWN : machine.state();
        return new Inspection(source, machine, target.value());
    }

    private static boolean recover(ServerPlayer player, LiveLineData.Leg leg) {
        if (leg.pending.isEmpty()) return false;
        var entity = new ItemEntity(player.serverLevel(), player.getX(), player.getY(), player.getZ(), leg.pending.copy());
        entity.setTarget(player.getUUID());
        if (!player.serverLevel().addFreshEntity(entity)) return false;
        leg.pending = ItemStack.EMPTY;
        return true;
    }

    static IItemHandler chestHandler(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        return probeChest(level, player, endpoint).value();
    }

    private static Probe<IItemHandler> probeChest(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        var pos = endpoint == null ? null : endpoint.pos();
        var status = access(level, player, pos);
        if (status != Availability.AVAILABLE) return new Probe<>(status, null);
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || !(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
            return new Probe<>(Availability.MISSING, null);
        }
        if (chest.getLootTable() != null || !chest.canOpen(player)) return new Probe<>(Availability.INACCESSIBLE, null);
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, endpoint.side());
        return handler != null && handler.getSlots() == 27 ? new Probe<>(Availability.AVAILABLE, handler)
                : new Probe<>(Availability.INACCESSIBLE, null);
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
    public static void onRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) stop(player.serverLevel(), player);
    }

    private static void stop(ServerLevel level, ServerPlayer player) {
        var line = LiveLineData.get(level).find(player.getUUID());
        if (line != null) {
            line.stop();
            stopRelay(level, line, player.getUUID());
        }
        LAST_REQUEST.remove(player);
        LAST_SYNC.remove(player);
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
        if (relay == null || !relay.isOwnedBy(player.getUUID()) || !player.mayInteract(level, line.relay)) {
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
        var handler = chestHandler(level, player, endpoint);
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
        if (relay == null || !relay.isOwnedBy(player.getUUID()) || !player.mayInteract(level, line.relay)) return false;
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
        if (relay == null || !relay.isOwnedBy(player.getUUID()) || !player.mayInteract(level, line.relay)) return false;
        int threshold = Math.clamp(line.relayThreshold + delta, 1, LiveLineData.Line.MAX_RELAY_THRESHOLD);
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
        if (relay == null || !relay.isOwnedBy(player.getUUID()) || !player.mayInteract(level, line.relay)) {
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
        var handler = chestHandler(level, player, endpoint);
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
        if (relay != null) relay.releaseIfOwnedBy(owner);
    }

    static RelayReading relayReading(ServerLevel level, LiveLineData.Line line, UUID owner) {
        var relay = relayEntity(level, line.relay);
        return relay == null ? null : relay.reading(owner, line.relayThreshold, line.controlSource, line.controlCompare);
    }

    private static StockRelay.Entity relayEntity(ServerLevel level, BlockPos pos) {
        return pos != null && level.hasChunkAt(pos) && level.getBlockEntity(pos) instanceof StockRelay.Entity relay
                ? relay : null;
    }

    private static void feedback(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }
}
