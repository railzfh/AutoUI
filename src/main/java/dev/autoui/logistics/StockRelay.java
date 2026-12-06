package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.SignalGetter;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

/** A redstone input for graph edges. Keeps the registered block entity for existing worlds. */
public final class StockRelay extends BaseEntityBlock {
    public static final DirectionProperty FACING = BlockStateProperties.HORIZONTAL_FACING;
    public static final BooleanProperty POWERED = BlockStateProperties.POWERED;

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

    private StockRelay(Properties properties) {
        super(properties);
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.NORTH).setValue(POWERED, false));
    }

    public static void register(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(BLOCK);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        ENTITIES.register(bus);
    }

    @Override protected MapCodec<StockRelay> codec() { return CODEC; }
    @Override protected RenderShape getRenderShape(BlockState state) { return RenderShape.MODEL; }
    @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Entity(pos, state); }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, POWERED);
    }

    @Override
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        var state = defaultBlockState().setValue(FACING, context.getHorizontalDirection().getOpposite());
        return state.setValue(POWERED, receivesPower(context.getLevel(), context.getClickedPos(), state));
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
    protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighbor, BlockPos from, boolean moving) {
        if (!(level instanceof ServerLevel server)) return;
        var chunk = loadedChunk(server, pos);
        if (chunk == null) return;
        recordDirectSignal(server, pos, from);
        var current = chunk.getBlockState(pos);
        if (current.is(this)) updateVisualPower(server, pos, current);
    }

    @Override
    protected void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        updateVisualPower(level, pos, state);
    }

    private static void updateVisualPower(ServerLevel level, BlockPos pos, BlockState state) {
        boolean powered = receivesPower(level, pos, state);
        if (state.getValue(POWERED) != powered) {
            level.setBlock(pos, state.setValue(POWERED, powered), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
    }

    private static boolean receivesPower(Level level, BlockPos pos, BlockState state) {
        return new LoadedSignals(level, pos, state).hasNeighborSignal(pos);
    }

    private static LevelChunk loadedChunk(Level level, BlockPos pos) {
        return level.isInWorldBounds(pos) ? level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) : null;
    }

    /** Unscoped visual input; never used to authorize transfers or to fetch new chunks. */
    private record LoadedSignals(Level level, BlockPos receiver, BlockState receiverState) implements SignalGetter {
        @Override public int getHeight() { return level.getHeight(); }
        @Override public int getMinBuildHeight() { return level.getMinBuildHeight(); }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (pos.equals(receiver)) return receiverState;
            var chunk = loadedChunk(level, pos);
            return chunk == null ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(pos);
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            var chunk = loadedChunk(level, pos);
            return chunk == null ? null : chunk.getBlockEntity(pos);
        }

        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    }

    private static void recordDirectSignal(ServerLevel level, BlockPos pos, BlockPos from) {
        if (pos.distManhattan(from) != 1) return;
        var sourceChunk = loadedChunk(level, from);
        var receiverChunk = loadedChunk(level, pos);
        if (sourceChunk == null || receiverChunk == null || !(receiverChunk.getBlockEntities().get(pos) instanceof Entity relay)) return;
        var side = Direction.fromDelta(from.getX() - pos.getX(), from.getY() - pos.getY(), from.getZ() - pos.getZ());
        // For pulses between rounds, record only power emitted by this neighbor itself.
        // The normal scoped read still handles conduction and signals that require a world view.
        try {
            var input = sourceChunk.getBlockState(from);
            relay.directSignal(side, input.isSignalSource() && input.getSignal(EmptyBlockGetter.INSTANCE, from, side) > 0);
        } catch (RuntimeException unsupportedIsolatedRead) {
            // No pulse evidence; the scheduler rechecks the actual scoped level next round.
        }
    }

    static final class Entity extends BlockEntity {
        private static final Direction[] SIDES = Direction.values();
        private final long[] revisions = new long[SIDES.length];
        private int powered;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }

        @Override
        public void onLoad() {
            super.onLoad();
            if (level instanceof ServerLevel server && loadedChunk(server, worldPosition) != null) {
                // Recheck once the chunk can tick, after its immediate neighbors are ready.
                server.scheduleTick(worldPosition, BLOCK.get(), 1);
            }
        }

        private void directSignal(Direction side, boolean on) {
            int bit = 1 << side.ordinal();
            if (((powered & bit) != 0) == on) return;
            powered ^= bit;
            revisions[side.ordinal()]++;
        }

        long visibleRevision(ControllerAccess.ProbeScope scope) {
            long sum = 0;
            for (var side : SIDES) {
                long rev = revisions[side.ordinal()];
                if (rev != 0 && scope.check(worldPosition.relative(side)) == Availability.AVAILABLE) sum += rev;
            }
            return sum;
        }
    }
}
