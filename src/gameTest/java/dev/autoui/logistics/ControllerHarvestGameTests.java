package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ControllerHarvestGameTests {
    private static final BlockPos HOST = new BlockPos(1, 1, 1);
    private static final ControllerUpgrades.Levels LEVELS = new ControllerUpgrades.Levels(2, 1, 3);
    private static final Component CUSTOM_LOOT_NAME = Component.literal("Custom harvest");

    @GameTest(template = "line_test")
    public static void capturedSurvivalCommitPaysTheExactControllerOnce(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        var original = place(level, pos, owner);
        Consumer<BlockDropsEvent> replaceLoot = event -> {
            if (!event.getPos().equals(pos) || event.getDrops().isEmpty()) return;
            var drop = event.getDrops().getFirst();
            var stack = drop.getItem().copy();
            stack.set(DataComponents.CUSTOM_NAME, CUSTOM_LOOT_NAME);
            event.getDrops().set(0, new ItemEntity(level, drop.getX(), drop.getY(), drop.getZ(), stack));
        };
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, replaceLoot);
        try {
            capture(helper, pos, () -> owner.gameMode.destroyBlock(pos));
            var early = drops(level, pos);
            settle(level);
            settle(level);
            var expected = upgradedController();
            expected.set(DataComponents.CUSTOM_NAME, CUSTOM_LOOT_NAME);
            assertPayout(helper, pos, expected);
            helper.assertTrue(early.isEmpty(), "tentative survival removal does not pay");
            helper.assertTrue(LiveLineData.get(level).findController(original.controllerId()) == null, "the original host retired");
            helper.succeed();
        } finally {
            NeoForge.EVENT_BUS.unregister(replaceLoot);
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void capturedSurvivalRollbackThenSameTickHarvestNeverDuplicates(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        var original = place(level, pos, owner);
        try {
            restore(helper, capture(helper, pos, () -> owner.gameMode.destroyBlock(pos)));
            var restored = FactoryController.loaded(level, pos);
            helper.assertTrue(restored != null && restored.controllerId().equals(original.controllerId()), "the original host was restored");
            helper.assertValueEqual(restored.upgrades().levels(), LEVELS, "rollback kept the original progression");
            helper.assertTrue(owner.gameMode.destroyBlock(pos), "owner harvests normally before reconciliation");
            settle(level);
            assertPayout(helper, pos, upgradedController());
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void rolledBackLootDoesNotLeakIntoASameTickRemovalWithoutDrops(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        place(level, pos, owner);
        try {
            restore(helper, capture(helper, pos, () -> owner.gameMode.destroyBlock(pos)));
            capture(helper, pos, () -> level.removeBlock(pos, false));
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "a different captured removal cannot spend rolled-back loot");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void capturedAutomationOnlyPaysForACommittedDestroyBlock(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        place(level, pos, owner(level, GameType.SURVIVAL));
        try {
            restore(helper, capture(helper, pos, () -> level.destroyBlock(pos, true)));
            capture(helper, pos, () -> level.destroyBlock(pos, true));
            var early = drops(level, pos);
            settle(level);
            assertPayout(helper, pos, upgradedController());
            helper.assertTrue(early.isEmpty(), "neither tentative automation break pays");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void previewsAndLootCanceledAfterTheAutoUiListenerNeverPay(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        var original = place(level, pos, owner);
        Consumer<BlockDropsEvent> cancelLoot = event -> {
            if (event.getPos().equals(pos)) event.setCanceled(true);
        };
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, cancelLoot);
        try {
            capture(helper, pos, () -> {
                helper.assertValueEqual(Block.getDrops(original.getBlockState(), level, pos, original).size(), 1,
                        "a preview computes the loot table but does not harvest");
                return owner.gameMode.destroyBlock(pos);
            });
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "a late loot cancellation is not a payout claim");

            var next = place(level, pos, owner);
            capture(helper, pos, () -> {
                Block.getDrops(next.getBlockState(), level, pos, next);
                return level.removeBlock(pos, false);
            });
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "a preview and zero-loot removal never mint a controller");
            helper.succeed();
        } finally {
            NeoForge.EVENT_BUS.unregister(cancelLoot);
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void aSecondNoDropRemovalCannotDiscardAnAlreadyCommittedPayout(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        place(level, pos, owner);
        try {
            capture(helper, pos, () -> owner.gameMode.destroyBlock(pos));
            place(level, pos, owner);
            helper.assertTrue(level.destroyBlock(pos, false), "replacement is removed before reconciliation");
            settle(level);
            settle(level);
            assertPayout(helper, pos, upgradedController());
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void liveDropResourcesDoesNotAuthorizeAnUnrelatedNoDropRemoval(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var original = place(level, pos, owner(level, GameType.SURVIVAL));
        try {
            capture(helper, pos, () -> {
                Block.dropResources(original.getBlockState(), level, pos, original, null, ItemStack.EMPTY);
                return level.destroyBlock(pos, false);
            });
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "pre-removal loot only pays after an actual destroyBlock harvest");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void creativeAndMissingHostLootContextNeverPay(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var creative = owner(level, GameType.CREATIVE);
        place(level, pos, creative);
        try {
            capture(helper, pos, () -> creative.gameMode.destroyBlock(pos));
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "creative did not produce block loot");
            place(level, pos, creative);
            level.removeBlockEntity(pos);
            helper.assertTrue(drops(level, pos).isEmpty(), "unloading the block entity does not pay");
            capture(helper, pos, () -> level.destroyBlock(pos, true));
            settle(level);
            helper.assertTrue(drops(level, pos).isEmpty(), "an unrelated or missing block entity cannot authorize salvage");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test", batch = "harvestRestart")
    public static void capturedLootAndCanceledSpawnSurviveSavedDataReload(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = owner(level, GameType.SURVIVAL);
        var original = place(level, pos, owner);
        var data = LiveLineData.get(level);
        Consumer<EntityJoinLevelEvent> refuseSpawn = event -> {
            if (event.getEntity() instanceof ItemEntity item && item.blockPosition().equals(pos)
                    && isController(item.getItem())) event.setCanceled(true);
        };
        NeoForge.EVENT_BUS.addListener(refuseSpawn);
        try {
            capture(helper, pos, () -> owner.gameMode.destroyBlock(pos));
            var recovered = reloadSavedData(level, data);
            settle(level);
            helper.assertTrue(recovered.findController(original.controllerId()) == null, "the reloaded host settled");
            helper.assertTrue(drops(level, pos).isEmpty(), "a canceled spawn is not present");

            var retried = reloadSavedData(level, recovered);
            NeoForge.EVENT_BUS.unregister(refuseSpawn);
            retried.retryDrops(level);
            retried.retryDrops(level);
            assertPayout(helper, pos, upgradedController());
            helper.succeed();
        } finally {
            NeoForge.EVENT_BUS.unregister(refuseSpawn);
            if (data.findController(original.controllerId()) != null) data.removeController(data.findController(original.controllerId()));
            ControllerLifecycle.unload(new LevelEvent.Unload(level));
            level.getDataStorage().set(LiveLineData.FILE_ID, data);
            ControllerLifecycle.loadRecoveryQueue(new LevelEvent.Load(level));
            level.removeBlock(pos, false);
        }
    }

    private static FactoryController.Entity place(ServerLevel level, BlockPos pos, FakePlayer owner) {
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, owner, upgradedController());
        return FactoryController.loaded(level, pos);
    }

    private static FakePlayer owner(ServerLevel level, GameType gameType) {
        var owner = new FakePlayer(level, new GameProfile(UUID.randomUUID(), "harvest-fixture"));
        owner.gameMode.changeGameModeForPlayer(gameType);
        return owner;
    }

    private static ItemStack upgradedController() {
        var stack = FactoryController.BLOCK.get().asItem().getDefaultInstance();
        stack.set(ControllerUpgrades.LEVELS.get(), LEVELS);
        return stack;
    }

    private static boolean isController(ItemStack stack) {
        return stack.is(FactoryController.BLOCK.get().asItem());
    }

    private static List<ItemStack> drops(ServerLevel level, BlockPos pos) {
        return level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(0.5)).stream()
                .map(ItemEntity::getItem).filter(ControllerHarvestGameTests::isController).toList();
    }

    private static void assertPayout(GameTestHelper helper, BlockPos pos, ItemStack expected) {
        var actual = drops(helper.getLevel(), pos);
        helper.assertValueEqual(actual.size(), 1, "one controller stack pays");
        helper.assertTrue(LEVELS.equals(actual.getFirst().get(ControllerUpgrades.LEVELS.get())),
                "the controller keeps all three upgrade levels");
        helper.assertTrue(ItemStack.matches(actual.getFirst(), expected), "salvage keeps only the expected loot components");
    }

    private static BlockSnapshot capture(GameTestHelper helper, BlockPos pos, BooleanSupplier destroy) {
        var level = helper.getLevel();
        int start = level.capturedBlockSnapshots.size();
        level.captureBlockSnapshots = true;
        try {
            helper.assertTrue(destroy.getAsBoolean(), "block removal succeeded");
            helper.assertTrue(level.getBlockState(pos).isAir(), "the captured controller is temporarily absent");
            helper.assertValueEqual(level.capturedBlockSnapshots.size(), start + 1, "one vanilla block snapshot");
            return level.capturedBlockSnapshots.getLast();
        } finally {
            level.captureBlockSnapshots = false;
            level.capturedBlockSnapshots.subList(start, level.capturedBlockSnapshots.size()).clear();
        }
    }

    private static void restore(GameTestHelper helper, BlockSnapshot snapshot) {
        var level = helper.getLevel();
        level.restoringBlockSnapshots = true;
        try {
            helper.assertTrue(snapshot.restore(), "NeoForge restored the captured block");
        } finally {
            level.restoringBlockSnapshots = false;
        }
    }

    private static LiveLineData reloadSavedData(ServerLevel level, LiveLineData data) {
        var registries = level.registryAccess();
        var saved = data.save(new CompoundTag(), registries);
        ControllerLifecycle.unload(new LevelEvent.Unload(level));
        var reloaded = LiveLineData.load(saved, registries);
        level.getDataStorage().set(LiveLineData.FILE_ID, reloaded);
        ControllerLifecycle.loadRecoveryQueue(new LevelEvent.Load(level));
        return reloaded;
    }

    private static void settle(ServerLevel level) {
        ControllerLifecycle.settleWorldChanges(new ServerTickEvent.Post(() -> true, level.getServer()));
    }
}
