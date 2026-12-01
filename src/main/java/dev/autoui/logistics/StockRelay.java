package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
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
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.Objects;
import java.util.UUID;

/** An explicitly armed, non-persistent signal source for the current line's output stock. */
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
        if (level instanceof ServerLevel serverLevel && player instanceof ServerPlayer owner
                && level.getBlockEntity(pos) instanceof Entity relay) {
            if (!LiveLineService.allowed(owner) || !owner.mayInteract(level, pos)) {
                message(owner, "permission");
            } else if (relay.owner != null && !relay.owner.equals(owner.getUUID())) {
                message(owner, "busy");
            } else if (relay.owner != null) {
                LiveLineService.stopRelay(serverLevel, LiveLineData.get(serverLevel).find(owner.getUUID()), owner.getUUID());
                relay.release();
                message(owner, "off");
            } else {
                var line = LiveLineData.get(serverLevel).find(owner.getUUID());
                var handler = line == null || line.target == null || !LiveLineService.inRange(pos, line.target.pos())
                        ? null : LiveLineService.chestHandler(serverLevel, owner, line.target);
                if (handler == null) message(owner, "bind_first");
                else {
                    LiveLineService.stopRelay(serverLevel, line, owner.getUUID());
                    line.relay = pos.immutable();
                    relay.owner = owner.getUUID();
                    relay.target = line.target;
                    relay.update(handler, line.relayThreshold);
                    owner.displayClientMessage(Component.translatable("autoui.relay.on", line.relayThreshold), true);
                }
            }
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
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

    static final class Entity extends BlockEntity {
        private UUID owner;
        private LiveLineNetwork.Endpoint target;
        private boolean powered;
        private boolean initialized;
        private int occupied;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }

        private static void tick(Level level, BlockPos pos, BlockState state, Entity relay) {
            if (!(level instanceof ServerLevel serverLevel)) return;
            if (!relay.initialized) {
                relay.initialized = true;
                // Redstone receivers can have saved their previous powered state.
                level.updateNeighborsAt(pos, state.getBlock());
            }
            if (relay.owner == null || level.getGameTime() % 20 != 0) return;
            var owner = serverLevel.getServer().getPlayerList().getPlayer(relay.owner);
            var line = LiveLineData.get(serverLevel).find(relay.owner);
            if (owner == null || owner.serverLevel() != serverLevel || !LiveLineService.allowed(owner)
                    || !owner.mayInteract(level, pos) || line == null || !pos.equals(line.relay)
                    || !Objects.equals(relay.target, line.target)) {
                relay.release();
                return;
            }
            var handler = LiveLineService.chestHandler(serverLevel, owner, relay.target);
            if (handler == null) {
                line.relay = null;
                relay.release();
            } else {
                relay.update(handler, line.relayThreshold);
            }
        }

        void update(IItemHandler inventory, int threshold) {
            occupied = 0;
            for (int slot = 0; slot < inventory.getSlots(); slot++) {
                if (!inventory.getStackInSlot(slot).isEmpty()) occupied++;
            }
            signal(occupied >= threshold);
        }

        void release() {
            owner = null;
            target = null;
            signal(false);
        }

        void releaseIfOwnedBy(UUID player) {
            if (isOwnedBy(player)) release();
        }

        boolean isOwnedBy(UUID player) { return player.equals(owner); }

        LiveLineNetwork.RelayReading reading(UUID player, int threshold) {
            return isOwnedBy(player) ? new LiveLineNetwork.RelayReading(occupied, threshold, powered) : null;
        }

        private void signal(boolean high) {
            if (powered == high) return;
            powered = high;
            if (level instanceof ServerLevel) level.updateNeighborsAt(worldPosition, getBlockState().getBlock());
        }
    }
}
