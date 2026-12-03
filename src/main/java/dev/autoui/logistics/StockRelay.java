package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.Objects;
import java.util.UUID;

/** An explicitly armed, non-persistent signal source for one line's stock rule. */
public final class StockRelay extends BaseEntityBlock {
    private static final String NAME = "stock_relay";
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(AutoUi.ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    private static final DeferredRegister<BlockEntityType<?>> ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, AutoUi.ID);
    static final DeferredBlock<StockRelay> BLOCK =
            BLOCKS.registerBlock(NAME, StockRelay::new, Properties.of().strength(2));
    private static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Entity>> TYPE =
            ENTITIES.register(NAME, () -> BlockEntityType.Builder.of(Entity::new, BLOCK.get()).build(null));
    private static final MapCodec<StockRelay> CODEC = simpleCodec(StockRelay::new);

    private StockRelay(Properties properties) { super(properties); }

    public static void register(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(BLOCK);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        ENTITIES.register(bus);
    }

    @Override protected MapCodec<StockRelay> codec() { return CODEC; }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Entity(pos, state); }
    @Override protected boolean isSignalSource(BlockState state) { return true; }

    @Override
    protected int getSignal(BlockState state, BlockGetter level, BlockPos pos, Direction side) {
        return level.getBlockEntity(pos) instanceof Entity relay && relay.powered ? 15 : 0;
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (level instanceof ServerLevel serverLevel && player instanceof ServerPlayer owner) {
            var denial = ControllerAccess.denial(owner, ControllerAccess.position(owner));
            if (denial != null) LiveLineService.feedback(owner, denial);
            else toggleArmed(serverLevel, owner, pos, LiveLineData.get(serverLevel));
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    static boolean toggleArmed(ServerLevel serverLevel, ServerPlayer owner, BlockPos pos, LiveLineData data) {
        if (!serverLevel.hasChunkAt(pos) || !(serverLevel.getBlockEntity(pos) instanceof Entity relay)) return false;
        if (!owner.mayInteract(serverLevel, pos)) {
            message(owner, "permission");
            return false;
        }
        if (relay.owner != null && !relay.owner.equals(owner.getUUID())) {
            message(owner, "busy");
            return false;
        }
        var line = data.find(owner.getUUID());
        if (relay.owner != null) {
            var attached = data.find(owner.getUUID(), relay.lineId);
            if (attached != null && pos.equals(attached.relay)) {
                LiveLineService.stopRelay(serverLevel, attached, owner.getUUID());
            }
            relay.release();
            message(owner, "off");
            return true;
        }
        if (line != null && line.dag != null) {
            owner.displayClientMessage(Component.translatable("autoui.dag.status.invalid"), true);
            return false;
        }
        var issue = ControllerAccess.bindingIssue(owner, pos);
        if (issue != null) {
            LiveLineService.feedback(owner, issue);
            return false;
        }
        var source = line == null ? LiveLineNetwork.ControlSource.TARGET : line.controlSource;
        if (source == LiveLineNetwork.ControlSource.NONE) {
            LiveLineService.stopRelay(serverLevel, line, owner.getUUID());
            line.relay = pos.immutable();
            relay.arm(owner.getUUID(), line.id, LiveLineNetwork.ControlSource.NONE, null);
            relay.clearReading();
            message(owner, "on_unwired");
            return true;
        }
        var endpoint = LiveLineService.controlEndpoint(line, source);
        var handler = endpoint == null || !LiveLineService.inRange(pos, endpoint.pos())
                ? null : LiveLineService.containerHandler(serverLevel, owner, endpoint);
        if (handler == null) {
            message(owner, source == LiveLineNetwork.ControlSource.SOURCE ? "bind_source_first" : "bind_first");
            return false;
        }
        LiveLineService.stopRelay(serverLevel, line, owner.getUUID());
        line.relay = pos.immutable();
        relay.arm(owner.getUUID(), line.id, source, endpoint);
        relay.update(handler, line.relayThreshold, line.controlCompare);
        String onKey = switch (source) {
            case SOURCE -> line.controlCompare == LiveLineNetwork.ControlCompare.AT_MOST
                    ? "autoui.relay.on_source_at_most" : "autoui.relay.on_source_at_least";
            default -> line.controlCompare == LiveLineNetwork.ControlCompare.AT_MOST
                    ? "autoui.relay.on_at_most" : "autoui.relay.on";
        };
        owner.displayClientMessage(Component.translatable(onKey, relay.effectiveThreshold(line.relayThreshold)), true);
        return true;
    }

    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState replacement, boolean moving) {
        if (!state.is(replacement.getBlock()) && level.getBlockEntity(pos) instanceof Entity relay) relay.release();
        super.onRemove(state, level, pos, replacement, moving);
    }

    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        return level.isClientSide() ? null : createTickerHelper(type, TYPE.get(), Entity::tick);
    }

    private static void message(ServerPlayer owner, String key) {
        owner.displayClientMessage(Component.translatable("autoui.relay." + key), true);
    }

    private static void notifyLoadedNeighbors(ServerLevel level, BlockPos pos, Block block) {
        for (var side : Direction.Plane.HORIZONTAL) {
            if (level.hasChunkAt(pos.relative(side))) continue;
            for (var direction : NeighborUpdater.UPDATE_ORDER) {
                var neighbor = pos.relative(direction);
                if (level.hasChunkAt(neighbor)) level.neighborChanged(neighbor, block, pos);
            }
            return;
        }
        level.updateNeighborsAt(pos, block);
    }

    static final class Entity extends BlockEntity {
        private UUID owner;
        private String lineId;
        private LiveLineNetwork.ControlSource monitoredSource;
        private LiveLineNetwork.Endpoint monitored;
        private boolean powered;
        private boolean initialized;
        private int occupied = -1;
        private int totalSlots = -1;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }

        private static void tick(Level level, BlockPos pos, BlockState state, Entity relay) {
            if (!(level instanceof ServerLevel serverLevel)) return;
            if (!relay.initialized) {
                relay.initialized = true;
                // Redstone receivers can have saved their previous powered state.
                notifyLoadedNeighbors(serverLevel, pos, state.getBlock());
            }
            if (relay.owner == null || level.getGameTime() % 20 != 0) return;
            var owner = serverLevel.getServer().getPlayerList().getPlayer(relay.owner);
            var line = LiveLineData.get(serverLevel).find(relay.owner, relay.lineId);
            if (owner == null || owner.serverLevel() != serverLevel || !LiveLineService.allowed(owner)
                    || !owner.mayInteract(level, pos) || line == null || !pos.equals(line.relay)) {
                relay.release();
                return;
            }
            LiveLineService.refreshRelay(serverLevel, owner, line);
        }

        void arm(UUID player, String lineId, LiveLineNetwork.ControlSource source, LiveLineNetwork.Endpoint endpoint) {
            owner = player;
            this.lineId = lineId;
            bind(source, endpoint);
        }

        void bind(LiveLineNetwork.ControlSource source, LiveLineNetwork.Endpoint endpoint) {
            monitoredSource = source;
            monitored = endpoint;
        }

        boolean matches(LiveLineNetwork.ControlSource source, LiveLineNetwork.Endpoint endpoint) {
            return monitoredSource == source && Objects.equals(monitored, endpoint);
        }

        static boolean evaluate(int occupied, int threshold, LiveLineNetwork.ControlCompare compare) {
            if (occupied < 0) return false;
            return compare == LiveLineNetwork.ControlCompare.AT_MOST ? occupied <= threshold : occupied >= threshold;
        }

        void update(IItemHandler inventory, int threshold) {
            update(inventory, threshold, LiveLineNetwork.ControlCompare.AT_LEAST);
        }

        void update(IItemHandler inventory, int threshold, LiveLineNetwork.ControlCompare compare) {
            if (inventory == null) {
                clearReading();
                return;
            }
            var counts = UniversalDeviceAdapter.countInventorySlots(inventory);
            occupied = counts.occupied();
            totalSlots = counts.total();
            signal(evaluate(occupied, effectiveThreshold(threshold), compare));
        }

        int effectiveThreshold(long threshold) {
            return Math.clamp(threshold, 1, Math.max(LiveLineData.Line.LEGACY_RELAY_LIMIT, totalSlots));
        }

        void clearReading() {
            occupied = -1;
            totalSlots = -1;
            signal(false);
        }

        void release() {
            owner = null;
            lineId = null;
            monitoredSource = null;
            monitored = null;
            clearReading();
        }

        boolean isOwnedBy(UUID player, String lineId) { return player.equals(owner) && lineId.equals(this.lineId); }

        LiveLineNetwork.RelayReading reading(UUID player, String lineId, int threshold,
                                             LiveLineNetwork.ControlSource source, LiveLineNetwork.ControlCompare compare) {
            return isOwnedBy(player, lineId)
                    ? new LiveLineNetwork.RelayReading(occupied, totalSlots, effectiveThreshold(threshold), powered,
                    source, compare, worldPosition) : null;
        }

        private void signal(boolean high) {
            if (powered == high) return;
            powered = high;
            if (level instanceof ServerLevel serverLevel) notifyLoadedNeighbors(serverLevel, worldPosition, getBlockState().getBlock());
        }
    }
}
