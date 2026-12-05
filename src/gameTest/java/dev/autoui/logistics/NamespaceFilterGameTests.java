package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.DagNetwork.Op.TOGGLE_EDGE;
import static dev.autoui.logistics.FactoryControllerGameTests.add;
import static dev.autoui.logistics.FactoryControllerGameTests.connect;
import static dev.autoui.logistics.FactoryControllerGameTests.edit;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.NORTH;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class NamespaceFilterGameTests {
    @GameTest(template = "line_test")
    public static void namespaceDenyKeepsRealChestStockIsolatedWhileBlockedOrDisabled(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var spare = f.anchor.above(2);
            f.level.setBlockAndUpdate(spare, Blocks.BARREL.defaultBlockState());
            try {
                f.bindItems(line, f.source, f.target);
                helper.assertValueEqual(add(f.owner, line, spare, NORTH), "ok", "register fallback");
                helper.assertValueEqual(connect(f.owner, line, 0, 2, ITEM, NORTH, NORTH).diagnostic(), "ok", "connect fallback");
                var selection = new Selection(DENYLIST, IGNORE_COMPONENTS, List.of("@autoui"));
                var request = new DagFilterNetwork.Request(GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, 0, ITEM, line.graphRevision,
                        selection, false);
                helper.assertValueEqual(DagFilterNetwork.apply(f.owner, request).view().diagnostic(), "ok", "install denylist");
                var registries = f.level.registryAccess();
                var restored = LiveLineData.load(f.data.save(new CompoundTag(), registries), registries)
                        .findController(f.hostId).active();
                helper.assertValueEqual(restored.dag.graph.edges().getFirst().filter().selection(), selection, "saved world rule");

                var modItem = StockRelay.BLOCK.get().asItem();
                var source = (BaseContainerBlockEntity) f.level.getBlockEntity(f.source);
                var destination = (BaseContainerBlockEntity) f.level.getBlockEntity(f.target);
                var fallback = (BaseContainerBlockEntity) f.level.getBlockEntity(spare);
                source.setItem(1, new ItemStack(modItem, 4));
                for (int slot = 0; slot < destination.getContainerSize(); slot++) {
                    destination.setItem(slot, new ItemStack(Items.STONE, 64));
                }
                f.start(line);
                boolean sawBlocked = false;
                for (int i = 0; i < 16; i++) {
                    FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                    sawBlocked |= "blocked".equals(line.dag.edge(0).state);
                }
                helper.assertTrue(sawBlocked, "a complete scan proves the explicit destination is backpressured");
                helper.assertValueEqual(fallback.countItem(modItem), 4, "denied stock reaches fallback");
                helper.assertValueEqual(source.countItem(Items.IRON_INGOT), 32, "owned stock stays at source");
                helper.assertValueEqual(fallback.countItem(Items.IRON_INGOT), 0, "blocked route does not leak");

                helper.assertValueEqual(edit(f.owner, line, TOGGLE_EDGE, 0, -1).diagnostic(), "ok", "disable explicit edge");
                destination.clearContent();
                f.start(line);
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                helper.assertValueEqual(fallback.countItem(Items.IRON_INGOT), 0, "disabled route does not leak");
                helper.assertValueEqual(destination.countItem(Items.IRON_INGOT), 0, "disabled destination stays empty");

                helper.assertValueEqual(edit(f.owner, line, TOGGLE_EDGE, 0, -1).diagnostic(), "ok", "enable explicit edge");
                f.start(line);
                for (int i = 0; i < 16; i++) FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                helper.assertValueEqual(destination.countItem(Items.IRON_INGOT), 32, "only the owner can deliver iron");
                helper.assertValueEqual(destination.countItem(modItem), 0, "denylist never accepts the mod item");
                helper.assertTrue(source.isEmpty(), "both inputs are fully accounted for");
                helper.succeed();
            } finally {
                f.level.removeBlock(spare, false);
            }
        }
    }
}
