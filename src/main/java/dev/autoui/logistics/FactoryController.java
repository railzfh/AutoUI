package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.UUID;

public final class FactoryController extends BaseEntityBlock {
    private static final String NAME = "factory_controller";
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(AutoUi.ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    private static final DeferredRegister<BlockEntityType<?>> ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, AutoUi.ID);
    static final DeferredBlock<FactoryController> BLOCK =
            BLOCKS.registerBlock(NAME, FactoryController::new, Properties.of().strength(3.0f));
    private static final DeferredHolder<BlockEntityType<?>, BlockEntityType<Entity>> TYPE =
            ENTITIES.register(NAME, () -> BlockEntityType.Builder.of(Entity::new, BLOCK.get()).build(null));
    private static final MapCodec<FactoryController> CODEC = simpleCodec(FactoryController::new);

    private FactoryController(Properties properties) { super(properties); }

    public static void register(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(BLOCK);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        ENTITIES.register(bus);
    }

    @Override protected MapCodec<FactoryController> codec() { return CODEC; }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Entity(pos, state); }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, LivingEntity placer, ItemStack stack) {
        if (!level.isClientSide() && placer instanceof Player player && level.getBlockEntity(pos) instanceof Entity controller) {
            controller.setOwner(player.getUUID());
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
                if (controller.owner == null) controller.setOwner(actor.getUUID());
                if (controller.ownedBy(actor.getUUID())) {
                    ControllerLifecycle.activate(actor, pos);
                } else if (actor.hasPermissions(2)) {
                    ControllerLifecycle.openConsole(actor, LiveLineData.get(serverLevel).editLines(actor.getUUID()));
                } else {
                    actor.displayClientMessage(Component.translatable("autoui.controller.not_owner"), true);
                }
            }
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState replacement, boolean moving) {
        if (!state.is(replacement.getBlock()) && level instanceof ServerLevel serverLevel) {
            var owner = level.getBlockEntity(pos) instanceof Entity controller ? controller.owner : null;
            ControllerLifecycle.removed(serverLevel, pos, owner);
        }
        super.onRemove(state, level, pos, replacement, moving);
    }

    static Entity loaded(ServerLevel level, BlockPos pos) {
        return pos != null && level.hasChunkAt(pos) && level.getBlockState(pos).is(BLOCK.get())
                && level.getBlockEntity(pos) instanceof Entity controller && !controller.isRemoved() ? controller : null;
    }

    static final class Entity extends BlockEntity {
        private UUID owner;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }
        boolean ownedBy(UUID id) { return id.equals(owner); }

        private void setOwner(UUID owner) {
            this.owner = owner;
            setChanged();
            trackOwner();
        }

        @Override
        protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.loadAdditional(tag, registries);
            owner = tag.hasUUID("owner") ? tag.getUUID("owner") : null;
        }

        @Override
        protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.saveAdditional(tag, registries);
            if (owner != null) tag.putUUID("owner", owner);
        }

        @Override
        public void onLoad() { trackOwner(); }

        private void trackOwner() {
            if (level instanceof ServerLevel serverLevel && owner != null) FactoryScheduler.track(serverLevel, worldPosition, owner);
        }

        @Override
        public void setRemoved() {
            if (level instanceof ServerLevel serverLevel) FactoryScheduler.untrack(serverLevel, worldPosition);
            super.setRemoved();
        }
    }
}
