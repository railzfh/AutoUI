package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.media.InventoryFilterSample;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class InventoryFilterGameTests {
    @GameTest(template = "line_test")
    public static void inventoryCaptureDoesNotBypassAuthorizationOrConsumeTheStack(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var paper = new ItemStack(Items.PAPER, 8);
            paper.set(DataComponents.CUSTOM_NAME, Component.literal("Sample"));
            var inventory = f.owner.getInventory();
            var registries = f.level.registryAccess();
            var sample = InventoryFilterSample.samples(ITEM, paper).getFirst();
            var reference = sample.reference(12, registries);
            var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("minecraft:paper"));
            var before = line.graphRevision;
            var request = new DagFilterNetwork.Request(GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, 0,
                    ITEM, before, selection, false, reference);

            var barrel = (BaseContainerBlockEntity) f.level.getBlockEntity(f.target);
            barrel.lockKey = new LockCode("inventory_filter_test");
            helper.assertValueEqual(DagFilterNetwork.apply(f.owner, request).view().diagnostic(), "denied", "locked endpoint");
            barrel.lockKey = LockCode.NO_LOCK;
            inventory.setItem(13, paper);
            helper.assertValueEqual(DagFilterNetwork.apply(f.owner, request).view().diagnostic(), "filter_sample_changed", "wrong slot");
            helper.assertValueEqual(line.graphRevision, before, "refusals do not modify the graph");

            inventory.setItem(13, ItemStack.EMPTY);
            inventory.setItem(12, paper);
            helper.assertValueEqual(DagFilterNetwork.apply(f.owner, request).view().diagnostic(), "ok", "verified capture");
            var filter = line.dag.graph.edges().getFirst().filter();
            helper.assertTrue(filter.matches(paper) && !filter.matches(Items.PAPER.getDefaultInstance()), "patch is copied into rule");
            helper.assertValueEqual(inventory.getItem(12).getCount(), 8, "the sampled inventory stack stays intact");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void filledBucketIsAnExactFluidSourceWithoutDraining(GameTestHelper helper) {
        var bucket = Items.WATER_BUCKET.getDefaultInstance();
        var registries = helper.getLevel().registryAccess();
        var sample = InventoryFilterSample.samples(FLUID, bucket).getFirst();
        helper.assertValueEqual(sample.id().toString(), "minecraft:water", "native bucket capability");
        helper.assertTrue(sample.reference(17, registries).resolve(FLUID, slot -> bucket, registries).isPresent(), "verified raw sample");
        helper.assertTrue(bucket.is(Items.WATER_BUCKET), "bucket stays filled");
        helper.succeed();
    }
}
