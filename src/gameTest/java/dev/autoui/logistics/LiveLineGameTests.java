package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

@GameTestHolder("autoui")
@PrefixGameTestTemplate(false)
public final class LiveLineGameTests {
    private static final BlockPos SOURCE = new BlockPos(1, 1, 1);
    private static final BlockPos TARGET = new BlockPos(7, 1, 1);

    @GameTest(template = "line_test")
    public static void movesBetweenRealChestsAndRecoversAfterBlockage(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var input = chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            input.setItem(0, new ItemStack(Items.IRON_INGOT, 12));
            for (int slot = 0; slot < output.getContainerSize(); slot++) {
                output.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
            }
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.running = true;
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot().status(), Status.BLOCKED, "full chest status");
            helper.assertValueEqual(input.getItem(0).getCount(), 12, "input remains intact");

            output.setItem(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot().moved(), 8, "cycle budget");
            helper.assertValueEqual(input.getItem(0).getCount(), 4, "input remaining");
            helper.assertValueEqual(output.getItem(0).getCount(), 8, "actual destination");
            LiveLineService.runCycle(owner, data, line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot().status(), Status.EMPTY, "empty input status");
            helper.assertValueEqual(output.getItem(0).getCount(), 12, "total items conserved");

            helper.setBlock(TARGET, Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot().status(), Status.UNAVAILABLE, "removed endpoint status");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void savedBindingsAndRemainderDoNotResumeAutomatically(GameTestHelper helper) {
        var owner = UUID.randomUUID();
        var data = new LiveLineData();
        var line = data.edit(owner);
        line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.EAST);
        line.target = new Endpoint(helper.absolutePos(TARGET), Direction.WEST);
        line.pending = new ItemStack(Items.IRON_INGOT, 3);
        line.running = true;
        var registries = helper.getLevel().registryAccess();
        var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner);
        helper.assertValueEqual(restored.source, line.source, "source and face");
        helper.assertValueEqual(restored.target, line.target, "target and face");
        helper.assertTrue(ItemStack.matches(restored.pending, line.pending), "buffered items survive save and load");
        helper.assertFalse(restored.running, "running is not persisted");
        helper.assertValueEqual(restored.snapshot().status(), Status.PAUSED, "restored status");
        helper.succeed();
    }

    private static ChestBlockEntity chest(GameTestHelper helper, BlockPos position) {
        helper.setBlock(position, Blocks.CHEST);
        return helper.getBlockEntity(position);
    }
}
