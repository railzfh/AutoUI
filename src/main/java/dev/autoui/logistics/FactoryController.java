package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.UUID;
import java.util.function.BiConsumer;

public final class FactoryController extends BaseEntityBlock {
    private static final String NAME = "factory_controller";
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(AutoUi.ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    private static final DeferredRegister<BlockEntityType<?>> ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, AutoUi.ID);
    static final DeferredBlock<FactoryController> BLOCK =
            BLOCKS.registerBlock(NAME, FactoryController::new, Properties.of().strength(3.0f, 3_600_000.0f)
                    .pushReaction(PushReaction.BLOCK));
    private static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Entity>> TYPE =
            ENTITIES.register(NAME, () -> BlockEntityType.Builder.of(Entity::new, BLOCK.get()).build(null));
    private static final MapCodec<FactoryController> CODEC = simpleCodec(FactoryController::new);

    private FactoryController(Properties properties) { super(properties); }

    public static void register(IEventBus bus) {
        ITEMS.register(NAME, () -> new BlockItem(BLOCK.get(), new Item.Properties()) {
            @Override
            protected boolean updateCustomBlockEntityTag(BlockPos pos, Level level, Player player, ItemStack stack,
                                                         BlockState state) {
                return false; // A controller item never imports world identity.
            }
        });
        BLOCKS.register(bus);
        ITEMS.register(bus);
        ENTITIES.register(bus);
    }

    @Override protected MapCodec<FactoryController> codec() { return CODEC; }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Entity(pos, state); }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, LivingEntity placer, ItemStack stack) {
        if (level instanceof ServerLevel server && placer instanceof Player player) {
            var controller = loaded(server, pos);
            if (controller != null) controller.claim(player.getUUID());
        }
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (level instanceof ServerLevel serverLevel && player instanceof ServerPlayer actor) {
            if (!ControllerAccess.canAct(actor) || !actor.mayInteract(level, pos)) {
                actor.displayClientMessage(Component.translatable("autoui.controller.permission"), true);
            } else {
                var controller = loaded(serverLevel, pos);
                if (controller == null) return InteractionResult.PASS;
                if (controller.ownerId() == null) controller.claim(actor.getUUID());
                if (ControllerAccess.openLocal(actor, serverLevel, pos)) {
                    LiveLineNetwork.openConsole(actor);
                } else {
                    actor.displayClientMessage(Component.translatable("autoui.controller.not_owner"), true);
                }
            }
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState replacement, boolean moving) {
        ControllerLifecycle.Dismantle dismantle = null;
        if (!state.is(replacement.getBlock()) && level instanceof ServerLevel serverLevel) {
            // The chunk changes its block state first, while the old block entity is still installed.
            if (level.getBlockState(pos).is(this)) return;
            var entity = level.getBlockEntity(pos);
            if (entity != null && !(entity instanceof Entity)) return;
            dismantle = ControllerLifecycle.detach(serverLevel, pos, (Entity) entity);
        }
        super.onRemove(state, level, pos, replacement, moving);
        if (dismantle != null) dismantle.finish();
    }

    @Override
    protected void onExplosionHit(BlockState state, Level level, BlockPos pos, Explosion explosion,
                                  BiConsumer<ItemStack, BlockPos> drops) {
        // Explosions are not an owner-authorized dismantle.
    }

    public static Entity loaded(ServerLevel level, BlockPos pos) {
        var chunk = loadedChunk(level, pos);
        return chunk != null && chunk.getBlockState(pos).is(BLOCK.get())
                && chunk.getBlockEntities().get(pos) instanceof Entity controller && !controller.isRemoved() ? controller : null;
    }

    static LevelChunk loadedChunk(ServerLevel level, BlockPos pos) {
        return level == null || pos == null || !level.isInWorldBounds(pos)
                ? null : level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static final class Entity extends BlockEntity {
        private static final String ID = "controller_id", OWNER = "owner";
        private UUID controllerId = UUID.randomUUID();
        private UUID ownerId;
        private boolean identityLoaded, needsIdentitySave = true;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }
        public UUID controllerId() { return controllerId; }
        public UUID ownerId() { return ownerId; }
        boolean ownedBy(UUID id) { return id.equals(ownerId); }

        private void claim(UUID owner) {
            if (ownerId != null) return;
            ownerId = owner;
            setChanged();
            trackController();
            if (level instanceof ServerLevel server) {
                var state = getBlockState();
                server.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
            }
        }

        @Override
        protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.loadAdditional(tag, registries);
            if (level != null && level.isClientSide()) {
                if (tag.hasUUID(ID)) controllerId = tag.getUUID(ID);
                return;
            }
            if (identityLoaded) return;
            if (tag.hasUUID(ID)) {
                controllerId = tag.getUUID(ID);
                needsIdentitySave = false;
            }
            ownerId = tag.hasUUID(OWNER) ? tag.getUUID(OWNER) : null;
        }

        @Override
        public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
            var tag = new CompoundTag();
            tag.putUUID(ID, controllerId);
            return tag;
        }

        @Override
        public ClientboundBlockEntityDataPacket getUpdatePacket() {
            return ClientboundBlockEntityDataPacket.create(this);
        }

        @Override
        protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.saveAdditional(tag, registries);
            if (level == null || !level.isClientSide()) {
                tag.putUUID(ID, controllerId);
                if (ownerId != null) tag.putUUID(OWNER, ownerId);
            }
        }

        @Override
        public void removeComponentsFromTag(CompoundTag tag) {
            tag.remove(ID);
            tag.remove(OWNER);
        }

        @Override
        public void onLoad() {
            identityLoaded = true;
            if (level instanceof ServerLevel && needsIdentitySave) {
                setChanged();
                needsIdentitySave = false;
            }
            trackController();
        }

        private void trackController() {
            if (level instanceof ServerLevel server && ownerId != null
                    && LiveLineData.get(server).registerController(controllerId, ownerId, worldPosition) != null) {
                FactoryScheduler.track(server, worldPosition, controllerId);
            }
        }

        @Override
        public void setRemoved() {
            if (level instanceof ServerLevel server) {
                var installed = loaded(server, worldPosition);
                if (installed == null || installed == this) FactoryScheduler.untrack(server, worldPosition, controllerId);
            }
            super.setRemoved();
        }
    }
}
