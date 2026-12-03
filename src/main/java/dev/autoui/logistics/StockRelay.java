package dev.autoui.logistics;

import com.mojang.serialization.MapCodec;
import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

/** A redstone input for graph edges. Keeps the registered block entity for existing worlds. */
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

    @Override
    protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighbor, BlockPos from, boolean moving) {
        if (!level.isClientSide && level.getBlockEntity(pos) instanceof Entity relay) relay.redstoneRevision++;
    }

    static final class Entity extends BlockEntity {
        private long redstoneRevision;

        Entity(BlockPos pos, BlockState state) { super(TYPE.get(), pos, state); }
        long redstoneRevision() { return redstoneRevision; }
    }
}
