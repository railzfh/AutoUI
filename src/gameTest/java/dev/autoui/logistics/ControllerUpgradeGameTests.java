package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.ControllerUpgrades.Levels;
import dev.autoui.logistics.ControllerUpgrades.State;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.ControllerUpgrades.Action.*;
import static dev.autoui.logistics.ControllerUpgrades.Result.*;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
@EventBusSubscriber(modid = AutoUi.ID)
public final class ControllerUpgradeGameTests {
    private static final BlockPos HOST = new BlockPos(3, 1, 3);
    private static BlockPos refuseDropsAt;
    private static BlockPos refusePlacementAt;
    private static Runnable duringPayout;

    @SubscribeEvent
    public static void observeDrops(EntityJoinLevelEvent event) {
        if (!(event.getEntity() instanceof ItemEntity entity)) return;
        if (entity.blockPosition().equals(refuseDropsAt)) event.setCanceled(true);
        if (duringPayout != null && entity.getItem().is(FactoryUpgrades.T1.get())) {
            var callback = duringPayout;
            duringPayout = null;
            callback.run();
        }
    }

    @SubscribeEvent
    public static void refusePlacement(BlockEvent.EntityPlaceEvent event) {
        if (event.getPos().equals(refusePlacementAt)) event.setCanceled(true);
    }

    @GameTest(template = "line_test")
    public static void savedHostRetainsItsOwnThreeLevelsAndRevision(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var physical = place(level, pos, new Actor(level, 0));
        try {
            var registries = level.registryAccess();
            var saved = LiveLineData.get(level).save(new CompoundTag(), registries);
            var upgrades = new CompoundTag();
            upgrades.putInt("speed", 2);
            upgrades.putInt("throughput", 1);
            upgrades.putInt("array", 3);
            upgrades.putLong("revision", 7);
            hostTag(saved, physical.controllerId()).put("upgrades", upgrades);
            var reloaded = LiveLineData.load(saved, registries).save(new CompoundTag(), registries);
            helper.assertValueEqual(hostTag(reloaded, physical.controllerId()).getCompound("upgrades"), upgrades,
                    "saved progression must survive a host table round trip");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void spendsExactCostsOnlyForCurrentWritableSession(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var viewer = new Actor(level, 0);
        var collaborator = new Actor(level, 0);
        var operator = new Actor(level, 2);
        var physical = place(level, pos, owner);
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            helper.assertValueEqual(ControllerAccess.grant(owner, physical.controllerId(), viewer.getUUID(), ControllerRole.VIEWER),
                    ControllerAccess.AclResult.APPLIED, "owner grants read-only access");
            helper.assertValueEqual(ControllerAccess.grant(owner, physical.controllerId(), collaborator.getUUID(),
                    ControllerRole.COLLABORATOR), ControllerAccess.AclResult.APPLIED, "owner grants write access");
            for (var actor : List.of(viewer, operator)) {
                if (actor == operator) helper.assertTrue(ControllerAccess.openRemote(actor, level, pos) != null, "operator opens remote");
                else helper.assertTrue(ControllerAccess.openLocal(actor, level, pos), "viewer opens local");
                actor.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 4));
                helper.assertValueEqual(act(actor, physical, UPGRADE_SPEED), DENIED, "read access cannot spend chips");
                helper.assertValueEqual(actor.getInventory().getItem(0).getCount(), 4, "denial changes no inventory");
            }
            helper.assertTrue(ControllerAccess.openLocal(collaborator, level, pos), "collaborator opens host");
            var session = ControllerSessions.get(collaborator).id;
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), NOT_ENOUGH_CHIPS, "empty inventory cannot upgrade");
            collaborator.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 2));
            collaborator.getInventory().setItem(9, new ItemStack(FactoryUpgrades.CHIP.get(), 2));
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), APPLIED, "collaborator buys first speed level for one chip");
            helper.assertValueEqual(collaborator.getInventory().getItem(0).getCount(), 1, "exact first cost");
            helper.assertValueEqual(ControllerUpgrades.apply(collaborator, physical.controllerId(), session, 0, UPGRADE_SPEED),
                    STALE, "old revision cannot buy a second level");
            helper.assertValueEqual(ControllerUpgrades.apply(collaborator, UUID.randomUUID(), session, 1, UPGRADE_SPEED),
                    STALE, "wrong host identity cannot debit chips");
            helper.assertTrue(ControllerAccess.openLocal(collaborator, level, pos), "reopen renews session");
            helper.assertValueEqual(ControllerUpgrades.apply(collaborator, physical.controllerId(), session, 1, UPGRADE_SPEED),
                    STALE, "old session cannot debit chips");
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), APPLIED, "second speed level draws two stacks");
            helper.assertTrue(collaborator.getInventory().getItem(0).isEmpty(), "consume final hotbar chip");
            helper.assertValueEqual(collaborator.getInventory().getItem(9).getCount(), 1, "consume just one backpack chip");
            helper.assertValueEqual(physical.upgrades(), new State(new Levels(2, 0, 0), 0, 2), "only one track and its revision change");
            collaborator.getInventory().setItem(10, new ItemStack(FactoryUpgrades.CHIP.get(), 16));
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), APPLIED, "buy third level for four chips");
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), APPLIED, "buy fourth level for eight chips");
            helper.assertValueEqual(act(collaborator, physical, UPGRADE_SPEED), MAX_LEVEL, "capped track refuses a fifth purchase");
            helper.assertValueEqual(collaborator.getInventory().getItem(10).getCount(), 5, "rejection at max does not spend");
            helper.assertValueEqual(physical.upgrades(), new State(new Levels(4, 0, 0), 0, 4), "rejection at max does not bump revision");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void authorityCallbackCannotOverwriteAnInventoryThatChangedDuringPurchase(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var physical = place(level, pos, owner);
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            owner.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 1));
            owner.onSecondPermissionCheck = () -> owner.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 2));
            helper.assertValueEqual(act(owner, physical, UPGRADE_SPEED), STALE, "final permission callback changed the slot");
            helper.assertValueEqual(physical.upgrades(), new State(Levels.ZERO, 0, 0), "no level was granted");
            helper.assertTrue(ItemStack.matches(owner.getInventory().getItem(0), new ItemStack(Items.IRON_INGOT, 2)),
                    "the newer slot value must not be overwritten");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void fullInventoryCardSwapReusesTheSlotFreedByTheIncomingCard(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var physical = place(level, pos, owner);
        try {
            var line = LiveLineData.get(level).controllerAt(pos).active();
            var graph = line.dag;
            var named = namedCard();
            var inventory = owner.getInventory();
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            inventory.setItem(0, named.copy());
            helper.assertValueEqual(act(owner, physical, INSTALL_T1), APPLIED, "installing a card takes the real stack");
            helper.assertTrue(inventory.getItem(0).isEmpty(), "the inserted card left the inventory");
            helper.assertValueEqual(line.profile.controllerRadius(), 32, "the actual loaded host sees T1 immediately");
            for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) inventory.setItem(i, new ItemStack(Items.COBBLESTONE, 64));

            helper.assertValueEqual(act(owner, physical, REMOVE_CARD), INVENTORY_FULL, "no emergency world drop on full inventory");
            helper.assertValueEqual(physical.upgrades(), new State(Levels.ZERO, 1, 1), "refused removal keeps card and revision");
            var incoming = new ItemStack(FactoryUpgrades.T2.get(), 2);
            incoming.set(DataComponents.MAX_STACK_SIZE, 16);
            inventory.setItem(9, incoming);
            helper.assertValueEqual(act(owner, physical, INSTALL_T2), INVENTORY_FULL, "a partial debit cannot make room for the old card");
            helper.assertValueEqual(inventory.getItem(9).getCount(), 2, "refused swap leaves both incoming cards");
            inventory.setItem(9, incoming.copyWithCount(1));
            helper.assertValueEqual(act(owner, physical, INSTALL_T2), APPLIED, "consuming the last incoming card makes room");
            helper.assertTrue(ItemStack.matches(inventory.getItem(9), named), "return the original card stack with exact components");
            helper.assertValueEqual(physical.upgrades(), new State(Levels.ZERO, 2, 2), "the swap applies once");
            helper.assertValueEqual(line.profile.controllerRadius(), 64, "the actual loaded host sees T2 immediately");
            inventory.setItem(10, ItemStack.EMPTY);
            helper.assertValueEqual(act(owner, physical, REMOVE_CARD), APPLIED, "the now empty slot can receive the removed card");
            helper.assertTrue(ItemStack.matches(inventory.getItem(10), incoming.copyWithCount(1)), "the incoming card kept its components");
            helper.assertValueEqual(line.profile.controllerRadius(), 16, "the actual loaded host has the base range again");
            helper.assertTrue(line.dag == graph, "profile refresh must not replace the program");
            helper.assertTrue(drops(level, pos).isEmpty(), "no swap silently drops cards in the world");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void survivalMiningAndBlockItemPlacementRoundTripOnlyTheLevels(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            owner.getInventory().setItem(9, new ItemStack(FactoryUpgrades.CHIP.get(), 3));
            for (var action : List.of(UPGRADE_SPEED, UPGRADE_THROUGHPUT, UPGRADE_ARRAY)) {
                helper.assertValueEqual(act(owner, original, action), APPLIED, "buy each first level");
            }
            var card = installNamedCard(helper, owner, original);
            var data = LiveLineData.get(level);
            var host = data.controllerAt(pos);
            host.active().name = "Not portable";
            host.active().dag.edge(0).pending = new ItemStack(Items.DIAMOND, 3);
            var picked = original.getBlockState().getCloneItemStack(hit(pos), level, pos, owner);
            original.saveToItem(picked, level.registryAccess());
            helper.assertTrue(picked.getComponentsPatch().isEmpty(), "normal and block-entity pick do not export controller data");
            helper.assertFalse(new Actor(level, 0).gameMode.destroyBlock(pos), "non-owner survival break is refused");
            helper.assertTrue(drops(level, pos).isEmpty(), "refused break pays out nothing");

            helper.assertTrue(owner.gameMode.destroyBlock(pos), "owner uses vanilla survival break");
            helper.assertTrue(data.findController(original.controllerId()) == null, "old factory was removed");
            var drops = drops(level, pos);
            helper.assertValueEqual(drops.size(), 3, "exactly one controller, one card, and one escrow stack");
            helper.assertTrue(drops.stream().anyMatch(stack -> ItemStack.matches(stack, card)), "the card is separate and keeps its components");
            helper.assertTrue(drops.stream().anyMatch(stack -> stack.is(Items.DIAMOND) && stack.getCount() == 3), "escrow is independent");
            var salvaged = drops.stream().filter(stack -> stack.is(FactoryController.BLOCK.get().asItem())).findFirst().orElseThrow();
            helper.assertValueEqual(salvaged.getComponentsPatch().size(), 1, "the controller loot has only the levels patch");
            helper.assertValueEqual(salvaged.get(ControllerUpgrades.LEVELS.get()), new Levels(1, 1, 1), "loot retained all tracks");
            helper.assertTrue(salvaged.getTooltipLines(Item.TooltipContext.EMPTY, owner, TooltipFlag.NORMAL).stream()
                    .anyMatch(line -> line.getContents() instanceof TranslatableContents message
                            && message.getKey().equals("item.autoui.factory_controller.saved_levels")
                            && Arrays.equals(message.getArgs(), new Object[]{1, 1, 1})), "tooltip includes the saved levels");

            var replacing = salvaged.copy();
            var injection = original.saveWithFullMetadata(level.registryAccess());
            BlockItem.setBlockEntityData(replacing, original.getType(), injection);
            owner.getInventory().setItem(0, replacing);
            var before = replacing.copy();
            refusePlacementAt = pos;
            helper.assertFalse(replacing.useOn(new UseOnContext(owner, InteractionHand.MAIN_HAND, hit(pos))).consumesAction(),
                    "NeoForge placement cancellation rejects the controller");
            helper.assertTrue(ItemStack.matches(replacing, before), "canceled placement preserves the exact item");
            helper.assertTrue(FactoryController.loaded(level, pos) == null && data.controllerAt(pos) == null,
                    "canceled placement never registers a host");
            refusePlacementAt = null;
            helper.assertTrue(replacing.useOn(new UseOnContext(owner, InteractionHand.MAIN_HAND, hit(pos))).consumesAction(),
                    "vanilla BlockItem places the salvage");
            helper.assertTrue(replacing.isEmpty(), "survival placement consumes the actual stack");
            var restored = FactoryController.loaded(level, pos);
            restored.trackController();
            helper.assertFalse(restored.controllerId().equals(original.controllerId()), "item cannot import a world identity");
            helper.assertValueEqual(restored.upgrades(), new State(new Levels(1, 1, 1), 0, 0), "only the levels restore");
            var fresh = data.controllerAt(pos).active();
            helper.assertValueEqual(fresh.name, "Line 1", "replacement gets the default canvas");
            helper.assertTrue(fresh.dag.graph.nodes().isEmpty() && fresh.pendingCount() == 0, "replacement has no graph or escrow");
            helper.assertValueEqual(fresh.profile.intervalTicks(), 15, "the newly registered world host uses the carried speed");
            helper.assertValueEqual(fresh.profile.maxParallelMembersPerNode(), 32, "the newly registered world host uses the carried array level");
            var pickedAgain = FactoryController.BLOCK.get().asItem().getDefaultInstance();
            restored.saveToItem(pickedAgain, level.registryAccess());
            helper.assertTrue(pickedAgain.getComponentsPatch().isEmpty(), "placement never stores the carried component as pick data");
            helper.succeed();
        } finally {
            refusePlacementAt = null;
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void rollbackAndBlockEntityReloadKeepTheCardUntilOneSuccessfulPayout(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        var data = LiveLineData.get(level);
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            var card = installNamedCard(helper, owner, original);
            data.controllerAt(pos).active().dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 4);
            var snapshot = captureRemoval(level, pos);
            helper.assertTrue(drops(level, pos).isEmpty(), "tentative removal has no payout");
            restoreRemoval(helper, level, snapshot);
            var restored = FactoryController.loaded(level, pos);
            helper.assertValueEqual(restored.upgrades(), new State(Levels.ZERO, 1, 1), "rollback still has exactly one installed card");
            var registries = level.registryAccess();
            var state = restored.getBlockState();
            var saved = restored.saveWithFullMetadata(registries);
            level.removeBlockEntity(pos);
            helper.assertTrue(drops(level, pos).isEmpty(), "unload has no payout");
            var reloaded = BlockEntity.loadStatic(pos, state, saved, registries);
            level.setBlockEntity(reloaded);
            reloaded.onLoad();
            helper.assertValueEqual(FactoryController.loaded(level, pos).upgrades(), new State(Levels.ZERO, 1, 1),
                    "the real host identity finds its single saved slot after the entity reloads");

            refuseDropsAt = pos;
            level.removeBlock(pos, false);
            helper.assertTrue(drops(level, pos).isEmpty(), "canceling the spawn does not make a duplicate world stack");
            var savedData = data.save(new CompoundTag(), registries);
            var pending = LiveLineData.load(savedData, registries).save(new CompoundTag(), registries);
            helper.assertValueEqual(queuedAt(pending, pos).size(), 2, "the canceled card and escrow both survive storage reload");
            refuseDropsAt = null;
            duringPayout = () -> data.retryDrops(level);
            data.retryDrops(level);
            data.retryDrops(level);
            var payout = drops(level, pos);
            helper.assertValueEqual(payout.size(), 2, "reentrant retry still pays two stacks once");
            helper.assertTrue(payout.stream().anyMatch(stack -> ItemStack.matches(stack, card)), "queued card's exact components survive");
            helper.assertTrue(payout.stream().anyMatch(stack -> stack.is(Items.IRON_INGOT) && stack.getCount() == 4), "queued escrow survives");
            helper.succeed();
        } finally {
            refuseDropsAt = null;
            duringPayout = null;
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test", batch = "upgradeRestart")
    public static void snapshotDismantleRecoversOnceAfterLevelRestartButNeverForcesAChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var rolledBackPos = pos.south(2);
        var unloadedPos = pos.east(4096);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        var rolledBack = place(level, rolledBackPos, owner);
        var data = LiveLineData.get(level);
        var storage = level.getDataStorage();
        var unloadedId = UUID.randomUUID();
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens the soon-removed host");
            var card = installNamedCard(helper, owner, original);
            data.controllerAt(pos).active().dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 4);
            helper.assertTrue(ControllerAccess.openLocal(owner, level, rolledBackPos), "owner opens the rolled-back host");
            installNamedCard(helper, owner, rolledBack);
            captureRemoval(level, pos);
            restoreRemoval(helper, level, captureRemoval(level, rolledBackPos));
            helper.assertTrue(drops(level, pos).isEmpty() && drops(level, rolledBackPos).isEmpty(), "no post-tick payout yet");

            helper.assertTrue(FactoryController.loadedChunk(level, unloadedPos) == null, "far fixture chunk starts unloaded");
            data.registerController(unloadedId, owner.getUUID(), unloadedPos);
            var registries = level.registryAccess();
            var saved = data.save(new CompoundTag(), registries);
            hostTag(saved, unloadedId).putString("pending_dismantle", "world");
            ControllerLifecycle.unload(new LevelEvent.Unload(level));
            var reloaded = LiveLineData.load(saved, registries);
            storage.set(LiveLineData.FILE_ID, reloaded);
            ControllerLifecycle.loadRecoveryQueue(new LevelEvent.Load(level));
            for (int i = 0; i < 2; i++) {
                ControllerLifecycle.settleWorldChanges(new ServerTickEvent.Post(() -> true, level.getServer()));
            }

            helper.assertTrue(reloaded.findController(original.controllerId()) == null, "committed removal recovered after restart");
            var payout = drops(level, pos);
            helper.assertValueEqual(payout.size(), 2, "restarted teardown pays the card and escrow once");
            helper.assertTrue(payout.stream().anyMatch(stack -> ItemStack.matches(stack, card)), "restarted payout keeps the exact card");
            helper.assertTrue(payout.stream().anyMatch(stack -> stack.is(Items.IRON_INGOT) && stack.getCount() == 4), "escrow is also conserved");
            helper.assertTrue(drops(level, rolledBackPos).isEmpty(), "matching physical rollback must not pay");
            var retained = FactoryController.loaded(level, rolledBackPos);
            helper.assertValueEqual(retained.upgrades(), new State(Levels.ZERO, 1, 1), "rollback keeps the installed card");
            helper.assertFalse(hostTag(reloaded.save(new CompoundTag(), registries), retained.controllerId()).contains("pending_dismantle"),
                    "matching rollback clears its saved pending marker");
            helper.assertTrue(FactoryController.loadedChunk(level, unloadedPos) == null && reloaded.findController(unloadedId) != null,
                    "unloaded removal remains pending without loading terrain");
            helper.succeed();
        } finally {
            ControllerLifecycle.unload(new LevelEvent.Unload(level));
            storage.set(LiveLineData.FILE_ID, data);
            var committed = data.findController(original.controllerId());
            if (committed != null) data.removeController(committed);
            var unloaded = data.findController(unloadedId);
            if (unloaded != null) data.removeController(unloaded);
            ControllerLifecycle.loadRecoveryQueue(new LevelEvent.Load(level));
            level.removeBlock(rolledBackPos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void conflictingReplacementCannotInheritOrPubliclyDropTheOriginalCard(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        var data = LiveLineData.get(level);
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner opens host");
            var card = installNamedCard(helper, owner, original);
            var registries = level.registryAccess();
            var tag = original.saveWithFullMetadata(registries);
            tag.putUUID("owner", UUID.randomUUID());
            var replacement = (FactoryController.Entity) BlockEntity.loadStatic(pos, original.getBlockState(), tag, registries);
            level.removeBlockEntity(pos);
            level.setBlockEntity(replacement);
            replacement.onLoad();
            helper.assertFalse(replacement.controllerId().equals(original.controllerId()), "conflict gets an independent identity");
            helper.assertValueEqual(replacement.upgrades(), new State(Levels.ZERO, 0, 0), "conflict inherits no progression or inventory");
            helper.assertTrue(drops(level, pos).isEmpty(), "do not pay the original card publicly");
            var pending = queuedAt(data.save(new CompoundTag(), registries), pos);
            helper.assertValueEqual(pending.size(), 1, "exactly one private recovery entry");
            helper.assertValueEqual(pending.getFirst().getUUID("recovery_owner"), owner.getUUID(), "recovery remains tied to original owner");
            helper.assertTrue(ItemStack.matches(ItemStack.parseOptional(registries, pending.getFirst().getCompound("stack")), card),
                    "private recovery entry preserves the exact card");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    private static ControllerUpgrades.Result act(Actor actor, FactoryController.Entity controller, ControllerUpgrades.Action action) {
        return ControllerUpgrades.apply(actor, controller.controllerId(), ControllerSessions.get(actor).id,
                controller.upgrades().revision(), action);
    }

    private static ItemStack namedCard() {
        var card = new ItemStack(FactoryUpgrades.T1.get());
        card.set(DataComponents.CUSTOM_NAME, Component.literal("Original range card"));
        var stamp = new CompoundTag();
        stamp.putString("stamp", "one physical card");
        card.set(DataComponents.CUSTOM_DATA, CustomData.of(stamp));
        return card;
    }

    private static ItemStack installNamedCard(GameTestHelper helper, Actor actor, FactoryController.Entity controller) {
        var card = namedCard();
        actor.getInventory().setItem(8, card.copy());
        helper.assertValueEqual(act(actor, controller, INSTALL_T1), APPLIED, "install the named card");
        return card;
    }

    private static List<ItemStack> drops(ServerLevel level, BlockPos pos) {
        return level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(0.5)).stream().map(ItemEntity::getItem).toList();
    }

    private static List<CompoundTag> queuedAt(CompoundTag data, BlockPos pos) {
        return data.getList("dismantle_drops", Tag.TAG_COMPOUND).stream().map(CompoundTag.class::cast)
                .filter(row -> row.getLong("pos") == pos.asLong()).toList();
    }

    private static BlockSnapshot captureRemoval(ServerLevel level, BlockPos pos) {
        level.captureBlockSnapshots = true;
        try {
            level.removeBlock(pos, false);
            return level.capturedBlockSnapshots.removeLast();
        } finally {
            level.captureBlockSnapshots = false;
        }
    }

    private static void restoreRemoval(GameTestHelper helper, ServerLevel level, BlockSnapshot snapshot) {
        level.restoringBlockSnapshots = true;
        try {
            helper.assertTrue(snapshot.restore(), "NeoForge rolls back the removal");
        } finally {
            level.restoringBlockSnapshots = false;
        }
    }

    private static BlockHitResult hit(BlockPos pos) { return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false); }

    private static CompoundTag hostTag(CompoundTag data, UUID id) {
        return data.getList("controllers", Tag.TAG_COMPOUND).stream().map(CompoundTag.class::cast)
                .filter(row -> row.getUUID("controller_id").equals(id)).findFirst().orElseThrow();
    }

    private static FactoryController.Entity place(ServerLevel level, BlockPos pos, Actor actor) {
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, actor, block.asItem().getDefaultInstance());
        return FactoryController.loaded(level, pos);
    }

    private static final class Actor extends FakePlayer {
        private final int permission;
        private Runnable onSecondPermissionCheck;
        private int permissionChecks;

        Actor(ServerLevel level, int permission) {
            super(level, new GameProfile(UUID.randomUUID(), "upgrade-fixture"));
            this.permission = permission;
            gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
        }

        @Override protected int getPermissionLevel() { return permission; }

        @Override
        public boolean mayInteract(Level level, BlockPos pos) {
            if (onSecondPermissionCheck != null && ++permissionChecks == 2) {
                var callback = onSecondPermissionCheck;
                onSecondPermissionCheck = null;
                callback.run();
            }
            return super.mayInteract(level, pos);
        }
    }
}
