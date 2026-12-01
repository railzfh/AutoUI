package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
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
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.WeakHashMap;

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
            PacketDistributor.sendToPlayer(player, new Snapshot(null, null, false, Status.UNAUTHORIZED, 0, 0));
            return;
        }
        var data = LiveLineData.get(level);
        var line = data.find(player.getUUID());
        switch (action) {
            case SYNC -> { }
            case BIND_SOURCE, BIND_TARGET -> {
                if (line != null && !line.pending.isEmpty()) {
                    feedback(player, "pending");
                } else if (player.pick(Math.min(5, player.blockInteractionRange()), 1, false) instanceof BlockHitResult hit
                        && hit.getType() == HitResult.Type.BLOCK) {
                    var endpoint = new Endpoint(hit.getBlockPos().immutable(), hit.getDirection());
                    boolean source = action == Action.BIND_SOURCE;
                    var opposite = line == null ? null : source ? line.target : line.source;
                    if (handler(level, player, endpoint) == null) feedback(player, "choose_chest");
                    else if (opposite != null && endpoint.pos().equals(opposite.pos())) feedback(player, "same_chest");
                    else if (opposite != null && endpoint.pos().distSqr(opposite.pos()) > MAX_RANGE_SQUARED) {
                        feedback(player, "too_far");
                    } else {
                        line = data.edit(player.getUUID());
                        if (source) line.source = endpoint;
                        else line.target = endpoint;
                        line.stop();
                        data.setDirty();
                        feedback(player, source ? "source_bound" : "target_bound");
                    }
                } else {
                    feedback(player, "choose_chest");
                }
            }
            case START -> {
                if (line != null && validPair(line)) {
                    line.running = true;
                    line.status = Status.WAITING;
                    line.moved = 0;
                }
            }
            case STOP -> { if (line != null) line.stop(); }
            case RECOVER -> {
                if (line != null && !line.pending.isEmpty() && !line.running) {
                    var remaining = line.pending.copy();
                    // Avoid creative inventory's add() shortcut, which can discard an unmatched remainder.
                    player.getInventory().placeItemBackInInventory(remaining);
                    line.pending = ItemStack.EMPTY;
                    data.setDirty();
                    feedback(player, "recovered");
                }
            }
        }
        PacketDistributor.sendToPlayer(player, line == null
                ? new Snapshot(null, null, false, Status.UNBOUND, 0, 0) : line.snapshot());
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
        line.moved = 0;
        var level = player.serverLevel();
        var from = validPair(line) ? handler(level, player, line.source) : null;
        var to = from == null ? null : handler(level, player, line.target);
        if (from == null || to == null || from == to) {
            line.status = Status.UNAVAILABLE;
            return;
        }
        var result = ItemTransfer.step(from.getSlots(), from::extractItem,
                (stack, simulate) -> ItemHandlerHelper.insertItemStacked(to, stack.copy(), simulate),
                ItemStack::getCount, line.pending, ITEMS_PER_CYCLE);
        if (!ItemStack.matches(line.pending, result.pending())) {
            line.pending = result.pending();
            data.setDirty();
        }
        line.moved = result.moved();
        line.status = switch (result.status()) {
            case MOVED -> Status.MOVED;
            case EMPTY -> Status.EMPTY;
            case BLOCKED -> Status.BLOCKED;
        };
    }

    private static boolean validPair(LiveLineData.Line line) {
        return line.source != null && line.target != null && !line.source.pos().equals(line.target.pos())
                && line.source.pos().distSqr(line.target.pos()) <= MAX_RANGE_SQUARED;
    }

    private static IItemHandler handler(ServerLevel level, ServerPlayer player, Endpoint endpoint) {
        var pos = endpoint.pos();
        if (!level.isInWorldBounds(pos) || !level.hasChunkAt(pos) || !player.mayInteract(level, pos)) return null;
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                || !(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)
                || chest.getLootTable() != null || !chest.canOpen(player)) return null;
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, endpoint.side());
        return handler != null && handler.getSlots() == 27 ? handler : null;
    }

    private static boolean allowed(ServerPlayer player) {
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
        if (line != null) line.stop();
        LAST_REQUEST.remove(player);
        LAST_SYNC.remove(player);
    }

    private static void feedback(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable("autoui.live.feedback." + key), true);
    }
}
