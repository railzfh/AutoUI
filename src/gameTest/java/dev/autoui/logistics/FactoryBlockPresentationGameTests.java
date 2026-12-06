package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

import static net.minecraft.world.level.block.state.properties.BlockStateProperties.ATTACH_FACE;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER;
import static net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryBlockPresentationGameTests {
    private static final BlockPos SITE = new BlockPos(3, 2, 1);

    @GameTest(template = "line_test")
    public static void bothBlocksPlaceWithTheirFrontFacingThePlayer(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(SITE);
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        var fronts = List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST);
        for (var block : List.of(FactoryController.BLOCK.get(), StockRelay.BLOCK.get())) {
            for (int i = 0; i < fronts.size(); i++) {
                player.setYRot(i * 90);
                place(helper, player, block, pos);
                helper.assertTrue(level.getBlockState(pos).getOptionalValue(HORIZONTAL_FACING).orElse(null) == fronts.get(i),
                        block + " front should be " + fronts.get(i) + " at player yaw " + i * 90);
                level.removeBlock(pos, false);
            }
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void transformsKeepBlockEntitiesAndRotateOnlyTheFront(GameTestHelper helper) {
        var level = helper.getLevel();
        var host = helper.absolutePos(SITE);
        var relay = host.east(2);
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        place(helper, player, FactoryController.BLOCK.get(), host);
        level.setBlockAndUpdate(relay.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        place(helper, player, StockRelay.BLOCK.get(), relay);
        var controllerEntity = FactoryController.loaded(level, host);
        var controllerId = controllerEntity.controllerId();
        var relayEntity = level.getBlockEntity(relay);

        for (var pos : List.of(host, relay)) {
            var north = level.getBlockState(pos);
            helper.assertTrue(north.getOptionalValue(HORIZONTAL_FACING).orElse(null) == Direction.NORTH, "front starts north");
            var east = north.rotate(Rotation.CLOCKWISE_90);
            helper.assertValueEqual(east.getValue(HORIZONTAL_FACING), Direction.EAST, "clockwise front");
            helper.assertValueEqual(north.rotate(Rotation.COUNTERCLOCKWISE_90).getValue(HORIZONTAL_FACING),
                    Direction.WEST, "counterclockwise front");
            helper.assertValueEqual(north.rotate(Rotation.CLOCKWISE_180).getValue(HORIZONTAL_FACING),
                    Direction.SOUTH, "half-turn front");
            helper.assertValueEqual(north.mirror(Mirror.LEFT_RIGHT).getValue(HORIZONTAL_FACING),
                    Direction.SOUTH, "north/south mirror");
            helper.assertValueEqual(east.mirror(Mirror.FRONT_BACK).getValue(HORIZONTAL_FACING),
                    Direction.WEST, "east/west mirror");
            level.setBlockAndUpdate(pos, east);
        }

        helper.assertTrue(FactoryController.loaded(level, host) == controllerEntity, "rotation keeps the live controller entity");
        helper.assertValueEqual(controllerEntity.controllerId(), controllerId, "rotation keeps the controller identity");
        helper.assertValueEqual(controllerEntity.ownerId(), player.getUUID(), "rotation keeps the owner");
        helper.assertTrue(level.getBlockEntity(relay) == relayEntity, "rotation keeps the relay entity");
        assertPowered(helper, relay, true, "rotation keeps the received signal");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void relayLightsForSignalOneAndGoesDarkWithoutEmittingPower(GameTestHelper helper) {
        var level = helper.getLevel();
        var relay = helper.absolutePos(SITE);
        var input = relay.above();
        place(helper, helper.makeMockPlayer(GameType.SURVIVAL), StockRelay.BLOCK.get(), relay);
        var original = level.getBlockEntity(relay);
        assertPowered(helper, relay, false, "unpowered placement stays dark");

        var target = Blocks.TARGET.defaultBlockState();
        level.setBlockAndUpdate(input, target);
        level.setBlockAndUpdate(input, target.setValue(POWER, 1));
        helper.assertValueEqual(level.getSignal(input, Direction.UP), 1, "a nonzero sub-maximal input");
        assertPowered(helper, relay, true, "signal one lights the relay");
        var state = level.getBlockState(relay);
        for (var side : Direction.values()) {
            helper.assertValueEqual(state.getSignal(level, relay, side), 0, "the lit relay emits no weak signal");
            helper.assertValueEqual(state.getDirectSignal(level, relay, side), 0, "the lit relay emits no strong signal");
        }

        level.removeBlock(input, false);
        assertPowered(helper, relay, false, "removing power does not latch the relay");
        helper.assertTrue(level.getBlockEntity(relay) == original, "power changes preserve the relay and its pulse tracking");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void relayStartsLitBesideAnAlreadyPoweredNeighbor(GameTestHelper helper) {
        var level = helper.getLevel();
        var relay = helper.absolutePos(SITE);
        level.setBlockAndUpdate(relay.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        place(helper, helper.makeMockPlayer(GameType.SURVIVAL), StockRelay.BLOCK.get(), relay);
        assertPowered(helper, relay, true, "the placed state already reflects power");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void relayReadsPowerConductedThroughAnAdjacentSolidBlock(GameTestHelper helper) {
        var level = helper.getLevel();
        var relay = helper.absolutePos(SITE);
        var conductor = relay.east();
        var input = conductor.above();
        level.setBlockAndUpdate(conductor, Blocks.STONE.defaultBlockState());
        var lever = Blocks.LEVER.defaultBlockState().setValue(ATTACH_FACE, AttachFace.FLOOR);
        level.setBlockAndUpdate(input, lever);
        place(helper, helper.makeMockPlayer(GameType.SURVIVAL), StockRelay.BLOCK.get(), relay);
        ((LeverBlock) Blocks.LEVER).pull(lever, level, input, null);
        assertPowered(helper, relay, true, "a conductor passes the redstone input");
        ((LeverBlock) Blocks.LEVER).pull(lever.setValue(POWERED, true), level, input, null);
        assertPowered(helper, relay, false, "the conducted input went away");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void relayRechecksAStaleSavedVisualStateWhenItsEntityLoads(GameTestHelper helper) {
        var level = helper.getLevel();
        var lit = helper.absolutePos(SITE);
        var dark = lit.east(3);
        level.setBlockAndUpdate(lit.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        place(helper, player, StockRelay.BLOCK.get(), lit);
        place(helper, player, StockRelay.BLOCK.get(), dark);
        helper.runAfterDelay(2, () -> {
            helper.assertTrue(level.getBlockState(lit).hasProperty(POWERED), "the relay stores a visual state");
            var litEntity = restoreRelayWithSavedPower(level, lit, false);
            var darkEntity = restoreRelayWithSavedPower(level, dark, true);
            helper.runAfterDelay(2, () -> {
                assertPowered(helper, lit, true, "a saved dark state is corrected by a live input");
                assertPowered(helper, dark, false, "a saved lit state is not treated as input");
                helper.assertTrue(level.getBlockEntity(lit) == litEntity && level.getBlockEntity(dark) == darkEntity,
                        "refresh preserves the newly loaded entities");
                helper.succeed();
            });
        });
    }

    @GameTest(template = "line_test")
    public static void relayPlacementProbeDoesNotLoadTheNeighboringChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var relay = new BlockPos(24_200_015, 100, 24_200_007);
        var outside = relay.east();
        level.getChunkAt(relay);
        helper.assertFalse(level.hasChunkAt(outside), "adjacent chunk starts unloaded");
        var block = StockRelay.BLOCK.get();
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        var state = block.getStateForPlacement(context(player, block, relay));
        helper.assertFalse(level.hasChunkAt(outside), "calculating visual power did not load the neighbor");
        helper.assertTrue(state.getOptionalValue(POWERED).orElse(null) == Boolean.FALSE, "no loaded input to light the relay");
        helper.succeed();
    }

    private static BlockEntity restoreRelayWithSavedPower(ServerLevel level, BlockPos pos, boolean powered) {
        var tag = level.getBlockEntity(pos).saveWithFullMetadata(level.registryAccess());
        var saved = level.getBlockState(pos).setValue(POWERED, powered);
        level.setBlock(pos, saved, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        var restored = BlockEntity.loadStatic(pos, saved, tag, level.registryAccess());
        level.setBlockEntity(restored);
        return restored;
    }

    private static void assertPowered(GameTestHelper helper, BlockPos pos, boolean powered, String message) {
        helper.assertTrue(helper.getLevel().getBlockState(pos).getOptionalValue(POWERED).orElse(null)
                == Boolean.valueOf(powered), message);
    }

    private static void place(GameTestHelper helper, Player player, Block block, BlockPos pos) {
        var item = (BlockItem) block.asItem();
        helper.assertTrue(item.place(context(player, block, pos)).consumesAction(), "placed " + block);
    }

    private static BlockPlaceContext context(Player player, Block block, BlockPos pos) {
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        return new BlockPlaceContext(player, InteractionHand.MAIN_HAND, new ItemStack(block), hit);
    }
}
