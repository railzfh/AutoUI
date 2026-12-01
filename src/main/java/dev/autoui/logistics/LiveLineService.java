package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.LiveLineNetwork.RelayReading;
import dev.autoui.logistics.LiveLineNetwork.Result;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
    private static final int INTERVAL = 20, ITEMS_PER_CYCLE = 8, PLAYERS_PER_INTERVAL = 8;
    private static final int MAX_RANGE_SQUARED = 128 * 128;
    private static final WeakHashMap<MinecraftServer, Integer> CURSORS = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();
    private static final WeakHashMap<ServerPlayer, Integer> LAST_SYNC = new WeakHashMap<>();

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
        switch (action) {
            case SYNC -> { }
            case BIND_SOURCE, BIND_TARGET, BIND_MACHINE -> {
                if (line != null && line.pendingCount() > 0) {
                    feedback(player, "pending");
                } else if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    var endpoint = new Endpoint(hit.getBlockPos().immutable(), hit.getDirection());
                    boolean machine = action == Action.BIND_MACHINE;
                    if (machine ? furnace(level, player, endpoint.pos()) == null : chestHandler(level, player, endpoint) == null) {
                        feedback(player, machine ? "choose_furnace" : "choose_chest");
                    } else {
                        var source = action == Action.BIND_SOURCE ? endpoint : line == null ? null : line.source;
                        var target = action == Action.BIND_TARGET ? endpoint : line == null ? null : line.target;
                        var middle = machine ? endpoint.pos() : line == null ? null : line.machine;
                        var sourcePos = source == null ? null : source.pos();
                        var targetPos = target == null ? null : target.pos();
                        if (same(sourcePos, targetPos) || same(sourcePos, middle) || same(middle, targetPos)) {
                            feedback(player, "same_chest");
                        } else if (!inRange(sourcePos, targetPos) || !inRange(sourcePos, middle) || !inRange(middle, targetPos)) {
                            feedback(player, "too_far");
                        } else {
                            line = data.edit(player.getUUID());
                            if (!Objects.equals(line.target, target)) stopRelay(level, line, player.getUUID());
                            line.source = source;
                            line.target = target;
                            line.machine = middle;
                            line.stop();
                            data.setDirty();
                            feedback(player, switch (action) {
                                case BIND_SOURCE -> "source_bound";
                                case BIND_TARGET -> "target_bound";
                                default -> "machine_bound";
                            });
                        }
                    }
                } else {
                    feedback(player, action == Action.BIND_MACHINE ? "choose_furnace" : "choose_chest");
                }
            }
            case CLEAR_MACHINE -> {
                if (line != null && line.machine != null) {
                    if (line.pendingCount() > 0) feedback(player, "pending");
                    else {
                        line.machine = null;
                        line.stop();
                        data.setDirty();
                        feedback(player, "machine_cleared");
                    }
                }
            }
            case START -> {
                if (line != null && validPair(line)) {
                    line.running = true;
                    line.resetResults();
                }
            }
            case STOP -> { if (line != null) line.stop(); }
            case DISARM_RELAY -> stopRelay(level, line, player.getUUID());
            case LOWER_THRESHOLD, RAISE_THRESHOLD -> {
                var relay = line == null ? null : relayEntity(level, line.relay);
                if (relay != null && relay.isOwnedBy(player.getUUID()) && player.mayInteract(level, line.relay)) {
                    var handler = line.target == null ? null : chestHandler(level, player, line.target);
                    if (handler == null) stopRelay(level, line, player.getUUID());
                    else {
                        int delta = action == Action.RAISE_THRESHOLD ? 1 : -1;
                        int threshold = Math.clamp(line.relayThreshold + delta, 1, LiveLineData.Line.MAX_RELAY_THRESHOLD);
                        if (threshold != line.relayThreshold) {
                            line.relayThreshold = threshold;
                            data.setDirty();
                            relay.update(handler, threshold);
                        }
                    }
                }
            }
            case RECOVER -> {
                if (line != null && line.pendingCount() > 0 && !line.running) {
                    boolean output = recover(player, line.output);
                    boolean feed = recover(player, line.feed);
                    if (output || feed) data.setDirty();
                    feedback(player, line.pendingCount() == 0 ? "recovered" : "recovery_failed");
                }
            }
        }
        if (line != null) observeMachine(player, line);
        PacketDistributor.sendToPlayer(player, line == null ? Snapshot.empty(Status.UNBOUND)
                : line.snapshot(relayReading(level, line, player.getUUID())));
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
        var level = player.serverLevel();
        if (!validPair(line)) {
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            line.machineState = MachineState.UNKNOWN;
            return;
        }
        var from = chestHandler(level, player, line.source);
        var to = chestHandler(level, player, line.target);
        if (line.machine == null) {
            transfer(data, line.output, from, to, from == null ? 0 : from.getSlots(), ITEMS_PER_CYCLE, null);
            return;
        }
        var machine = observeMachine(player, line);
        if (machine == null) {
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        // The vanilla bottom view also exposes the fuel container slot; only expose result slot 0 of the view.
        var machineOutput = new SidedInvWrapper(machine, Direction.DOWN);
        var machineInput = new SidedInvWrapper(machine, Direction.UP);
        if (SidedInvWrapper.getSlot(machine, 0, Direction.DOWN) != 2
                || SidedInvWrapper.getSlot(machine, 0, Direction.UP) != 0) {
            line.feed.result = line.output.result = new Result(Status.UNAVAILABLE, 0);
            return;
        }
        transfer(data, line.output, machineOutput, to, 1, ITEMS_PER_CYCLE / 2, null);
        if (line.output.result.status() == Status.BLOCKED || line.output.result.status() == Status.UNAVAILABLE) {
            line.feed.result = new Result(Status.HELD, 0);
        } else {
            transfer(data, line.feed, from, machineInput, from == null ? 0 : from.getSlots(), ITEMS_PER_CYCLE / 2, level);
        }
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

    private static boolean validPair(LiveLineData.Line line) {
        if (line.source == null || line.target == null) return false;
        var source = line.source.pos();
        var target = line.target.pos();
        return !same(source, target) && !same(source, line.machine) && !same(target, line.machine)
                && inRange(source, target) && inRange(source, line.machine) && inRange(target, line.machine);
    }

    private static boolean same(BlockPos a, BlockPos b) { return a != null && a.equals(b); }
    static boolean inRange(BlockPos a, BlockPos b) {
        return a == null || b == null || a.distSqr(b) <= MAX_RANGE_SQUARED;
    }

    private static boolean accessible(ServerLevel level, ServerPlayer player, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.hasChunkAt(pos) && player.mayInteract(level, pos);
    }

    private static FurnaceBlockEntity furnace(ServerLevel level, ServerPlayer player, BlockPos pos) {
        if (!accessible(level, player, pos) || !level.getBlockState(pos).is(Blocks.FURNACE)) return null;
        return level.getBlockEntity(pos) instanceof FurnaceBlockEntity furnace && furnace.canOpen(player) ? furnace : null;
    }

    private static FurnaceBlockEntity observeMachine(ServerPlayer player, LiveLineData.Line line) {
        var machine = line.machine == null ? null : furnace(player.serverLevel(), player, line.machine);
        line.machineState = machine == null ? MachineState.UNKNOWN
                : machine.getBlockState().getValue(AbstractFurnaceBlock.LIT) ? MachineState.LIT : MachineState.IDLE;
        return machine;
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
        var pos = endpoint.pos();
        if (!accessible(level, player, pos)) return null;
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || !(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)
                || chest.getLootTable() != null || !chest.canOpen(player)) return null;
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, endpoint.side());
        return handler != null && handler.getSlots() == 27 ? handler : null;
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

    static void stopRelay(ServerLevel level, LiveLineData.Line line, UUID owner) {
        if (line == null || line.relay == null) return;
        BlockPos pos = line.relay;
        line.relay = null;
        var relay = relayEntity(level, pos);
        if (relay != null) relay.releaseIfOwnedBy(owner);
    }

    private static RelayReading relayReading(ServerLevel level, LiveLineData.Line line, UUID owner) {
        var relay = relayEntity(level, line.relay);
        return relay == null ? null : relay.reading(owner, line.relayThreshold);
    }

    private static StockRelay.Entity relayEntity(ServerLevel level, BlockPos pos) {
        return pos != null && level.hasChunkAt(pos) && level.getBlockEntity(pos) instanceof StockRelay.Entity relay
                ? relay : null;
    }

    private static void feedback(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }
}
