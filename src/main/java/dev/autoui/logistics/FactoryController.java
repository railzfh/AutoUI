package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

public final class FactoryController extends BaseEntityBlock {
    public static final DirectionProperty FACING = BlockStateProperties.HORIZONTAL_FACING;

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

    private FactoryController(Properties properties) {
        super(properties);
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.NORTH));
    }

    public static void register(IEventBus bus) {
        ITEMS.register(NAME, () -> new BlockItem(BLOCK.get(), new Item.Properties()) {
            @Override
            protected boolean updateCustomBlockEntityTag(BlockPos pos, Level level, Player player, ItemStack stack,
                                                         BlockState state) {
                return false; // A controller item never imports world identity.
            }

            @Override
            public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
                super.appendHoverText(stack, context, tooltip, flag);
                var levels = stack.get(ControllerUpgrades.LEVELS.get());
                if (levels != null) tooltip.add(Component.translatable("item.autoui.factory_controller.saved_levels",
                        levels.speed(), levels.throughput(), levels.array()).withStyle(ChatFormatting.GRAY));
            }
        });
        ControllerUpgrades.register(bus);
        ControllerLevelLoot.register(bus);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        ENTITIES.register(bus);
        bus.addListener(FactoryController::registerCapabilities);
    }

    private static void registerCapabilities(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.EnergyStorage.BLOCK, TYPE.get(),
                (entity, side) -> entity.energy().capability());
    }

    @Override protected MapCodec<FactoryController> codec() { return CODEC; }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Entity(pos, state); }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Override
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        return defaultBlockState().setValue(FACING, context.getHorizontalDirection().getOpposite());
    }

    @Override
    protected BlockState rotate(BlockState state, Rotation rotation) {
        return state.setValue(FACING, rotation.rotate(state.getValue(FACING)));
    }

    @Override
    protected BlockState mirror(BlockState state, Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(FACING)));
    }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, LivingEntity placer, ItemStack stack) {
        if (level instanceof ServerLevel server && placer instanceof Player player) {
            var controller = loaded(server, pos);
            if (controller != null && controller.ownerId() == null) {
                controller.placementLevels = stack.getOrDefault(ControllerUpgrades.LEVELS.get(), ControllerUpgrades.Levels.ZERO);
                controller.claim(player.getUUID());
            }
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
            var chunk = loadedChunk(serverLevel, pos);
            if (chunk != null) {
                if (chunk.getBlockState(pos).is(this)) return;
                var entity = chunk.getBlockEntities().get(pos);
                if (entity != null && !(entity instanceof Entity)) return;
                dismantle = ControllerLifecycle.detach(serverLevel, chunk, pos, (Entity) entity);
            }
        }
        try {
            super.onRemove(state, level, pos, replacement, moving);
        } finally {
            if (dismantle != null) dismantle.finish();
        }
    }

    @Override
    protected void onExplosionHit(BlockState state, Level level, BlockPos pos, Explosion explosion,
                                  BiConsumer<ItemStack, BlockPos> drops) {
        // Explosions are not an owner-authorized dismantle.
    }

    @Override
    public boolean canEntityDestroy(BlockState state, BlockGetter level, BlockPos pos, net.minecraft.world.entity.Entity entity) {
        return false;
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
        private static final String ID = "controller_id", OWNER = "owner", PLACEMENT_LEVELS = "placement_levels";
        private final FactoryEnergy energy = new FactoryEnergy(this);
        private UUID controllerId = UUID.randomUUID();
        private UUID ownerId;
        private boolean needsIdentitySave = true;
        private ControllerUpgrades.Levels placementLevels = ControllerUpgrades.Levels.ZERO;
        private ControllerUpgrades.Levels removedLevels;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }
        public UUID controllerId() { return controllerId; }
        public UUID ownerId() { return ownerId; }
        public FactoryEnergy.Snapshot powerSnapshot() { return energy.snapshot(); }
        FactoryEnergy energy() { return energy; }
        boolean ownedBy(UUID id) { return id.equals(ownerId); }

        public ControllerUpgrades.State upgrades() {
            var data = level instanceof ServerLevel server ? LiveLineData.existing(server) : null;
            var hosted = data == null ? null : data.findController(controllerId);
            return hosted != null && hosted.matches(controllerId, ownerId, worldPosition)
                    ? hosted.upgrades.state() : new ControllerUpgrades.State(placementLevels, 0, 0);
        }

        ControllerUpgrades.Levels lootLevels() { return removedLevels == null ? upgrades().levels() : removedLevels; }

        void recordLootLevels(ControllerUpgrades.Levels levels) { removedLevels = levels; }

        void renewIdentity() {
            controllerId = UUID.randomUUID();
            energy.reset();
            needsIdentitySave = true;
            setChanged();
        }

        private void claim(UUID owner) {
            if (ownerId != null) return;
            ownerId = owner;
            setChanged();
            trackController();
            if (level instanceof ServerLevel server && !ControllerLifecycle.capturing(server)) {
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
            var savedId = tag.hasUUID(ID) ? tag.getUUID(ID) : null;
            var savedOwner = tag.hasUUID(OWNER) ? tag.getUUID(OWNER) : null;
            if (level instanceof ServerLevel server
                    && !ControllerLifecycle.restoringIdentity(server, worldPosition, savedId, savedOwner)) return;
            if (savedId != null) {
                controllerId = savedId;
                needsIdentitySave = false;
            }
            ownerId = savedOwner;
            placementLevels = ControllerUpgrades.Levels.read(tag.getCompound(PLACEMENT_LEVELS));
            energy.load(tag);
            if (level instanceof ServerLevel server) ControllerLifecycle.deferRegistration(server, worldPosition);
        }

        @Override
        protected void applyImplicitComponents(DataComponentInput components) {
            super.applyImplicitComponents(components);
            // Consume it from the generic BE component map; setPlacedBy imports it only for a fresh host.
            components.get(ControllerUpgrades.LEVELS.get());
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
                if (!placementLevels.equals(ControllerUpgrades.Levels.ZERO)) tag.put(PLACEMENT_LEVELS, placementLevels.save());
                energy.save(tag);
            }
        }

        @Override
        public void removeComponentsFromTag(CompoundTag tag) {
            tag.remove(ID);
            tag.remove(OWNER);
            tag.remove(PLACEMENT_LEVELS);
            FactoryEnergy.strip(tag);
        }

        @Override
        public void onLoad() {
            if (level instanceof ServerLevel server) energy.track(server);
            if (level instanceof ServerLevel && needsIdentitySave) {
                setChanged();
                needsIdentitySave = false;
            }
            trackController();
        }

        void trackController() {
            if (!(level instanceof ServerLevel server) || ownerId == null) return;
            if (ControllerLifecycle.capturing(server) || loadedChunk(server, worldPosition) == null) {
                ControllerLifecycle.deferRegistration(server, worldPosition);
                return;
            }
            if (loaded(server, worldPosition) != this) return;
            var data = LiveLineData.get(server);
            var atPosition = data.controllerAt(worldPosition);
            if (atPosition != null && !atPosition.matches(controllerId, ownerId, worldPosition)
                    && ControllerLifecycle.deferPendingDismantle(server, atPosition)) return;
            var existing = data.findController(controllerId);
            if (existing != null && !existing.matches(controllerId, ownerId, worldPosition)) {
                renewIdentity();
            }
            atPosition = data.controllerAt(worldPosition);
            if (atPosition != null && !atPosition.matches(controllerId, ownerId, worldPosition)) {
                var retired = ControllerLifecycle.retire(server, data, atPosition, true);
                if (retired != null) retired.finish();
            }
            if (loaded(server, worldPosition) == this && LiveLineData.existing(server) == data) {
                boolean fresh = data.findController(controllerId) == null;
                var hosted = data.registerController(controllerId, ownerId, worldPosition);
                if (hosted == null) return;
                if (!placementLevels.equals(ControllerUpgrades.Levels.ZERO)) {
                    if (fresh) hosted.upgrades.seed(placementLevels);
                    placementLevels = ControllerUpgrades.Levels.ZERO;
                    server.blockEntityChanged(worldPosition);
                }
                ControllerAccess.refreshProfile(server, this);
                FactoryScheduler.track(server, worldPosition, controllerId);
                if (needsIdentitySave) {
                    needsIdentitySave = false;
                    setChanged();
                    var state = getBlockState();
                    server.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
                }
            }
        }

        @Override
        public void setRemoved() {
            if (level instanceof ServerLevel server) {
                energy.untrack(server);
                var installed = loaded(server, worldPosition);
                if (installed == null || installed == this) FactoryScheduler.untrack(server, worldPosition, controllerId);
            }
            super.setRemoved();
        }
    }
}
