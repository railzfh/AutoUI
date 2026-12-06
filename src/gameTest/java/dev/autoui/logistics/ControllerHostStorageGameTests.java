package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
@EventBusSubscriber(modid = AutoUi.ID)
public final class ControllerHostStorageGameTests {
    private static final BlockPos HOST = new BlockPos(3, 1, 3);
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");
    private static BlockPos refuseDropsAt;
    private static Runnable whenRecovering;

    @SubscribeEvent
    public static void denyFixtureDrops(EntityJoinLevelEvent event) {
        if (!(event.getEntity() instanceof ItemEntity item)) return;
        if (item.blockPosition().equals(refuseDropsAt)) event.setCanceled(true);
        if (whenRecovering != null && item.getTarget() != null) {
            var callback = whenRecovering;
            whenRecovering = null;
            callback.run();
        }
    }

    @GameTest(template = "line_test")
    public static void sameOwnerHostsSurviveBlockEntityReloadAndHaveIndependentWorldIndexes(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var otherPos = pos.south(2);
        var owner = new Actor(level, 0);
        var first = place(level, pos, owner);
        var second = place(level, otherPos, owner);
        var data = LiveLineData.get(level);
        try {
            helper.assertFalse(first.controllerId().equals(second.controllerId()), "same owner has two physical identities");
            var publicIdentity = first.getUpdatePacket().getTag();
            helper.assertValueEqual(publicIdentity.getAllKeys().size(), 1, "world tracking exposes no owner or controller data");
            helper.assertValueEqual(publicIdentity.getUUID("controller_id"), first.controllerId(), "tracking uses the server's exact UUID");
            var one = data.findController(first.controllerId());
            var two = data.findController(second.controllerId());
            helper.assertValueEqual(one.ownerId, two.ownerId, "ownership is independent from identity");
            one.active().name = "First";
            two.active().name = "Second";
            var share = pos.east();
            one.active().installGraph(edge(share, share.east()));
            var registered = new RegistrarRegistry.Device(UUID.randomUUID(), RegistrarRegistry.GLOBAL, share,
                    Direction.NORTH, BARREL, false, Map.of());
            two.registrar.put(registered);

            var registries = level.registryAccess();
            var dataTag = data.save(new CompoundTag(), registries);
            var restored = LiveLineData.load(dataTag, registries);
            helper.assertValueEqual(restored.controllerAt(pos).active().name, "First", "first host restores its own canvas");
            helper.assertValueEqual(restored.controllerAt(otherPos).active().name, "Second", "second host restores its own canvas");
            helper.assertTrue(restored.controllerAt(pos).nativeBound(share, null), "foreign registration cannot quarantine the first graph");
            helper.assertValueEqual(restored.controllerAt(otherPos).registrar.at(share).device().id(), registered.id(),
                    "second host retains its overlapping registered position");

            one.active().dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 6);
            var state = level.getBlockState(pos);
            var saved = first.saveWithFullMetadata(registries);
            level.removeBlockEntity(pos);
            helper.assertTrue(data.findController(first.controllerId()) == one, "a block entity unload is not a dismantle");
            helper.assertTrue(drops(level, pos).isEmpty(), "a block entity unload does not pay out held stock");
            var loaded = (FactoryController.Entity) BlockEntity.loadStatic(pos, state, saved, registries);
            level.setBlockEntity(loaded);
            loaded.onLoad();
            helper.assertValueEqual(loaded.controllerId(), first.controllerId(), "the same physical host reloads with the same UUID");
            helper.assertValueEqual(data.findController(loaded.controllerId()).active().pendingCount(), 6, "held stock remains in escrow");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
            level.removeBlock(otherPos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void dismantlingDrainsLiveAndQuarantinedEscrowOnlyOnce(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        var secondPos = pos.south(2);
        var second = place(level, secondPos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        try {
            var hosted = data.findController(original.controllerId());
            var firstLine = hosted.active();
            firstLine.running = firstLine.desiredRunning = true;
            var named = new ItemStack(Items.IRON_INGOT, 7);
            named.set(DataComponents.CUSTOM_NAME, Component.literal("Original escrow"));
            firstLine.dag.edge(0).pending = named;
            hosted.create();
            var raw = new ListTag();
            raw.add(savedStack(level, 11, new ItemStack(Items.GOLD_INGOT, 9)));
            raw.add(savedStack(level, 12, new ItemStack(Items.COPPER_INGOT, 3)));
            raw.getCompound(1).putString("pending", "unreadable stack");
            raw.add(raw.getCompound(0).copy()); // Duplicate bookkeeping must not manufacture another stack.
            hosted.active().installGraph(new DagLineState(new CompoundTag(), raw));

            var shared = pos.east();
            hosted.registrar.put(device(shared));
            var neighbor = data.findController(second.controllerId());
            var neighborBinding = device(shared);
            neighbor.registrar.put(neighborBinding);
            helper.assertTrue(level.removeBlock(pos, false), "world-authorized block replacement");
            helper.assertTrue(data.findController(original.controllerId()) == null, "destroyed controller table was removed");
            helper.assertFalse(firstLine.running || firstLine.desiredRunning, "nonselected line was stopped");
            helper.assertValueEqual(neighbor.registrar.at(shared).device(), neighborBinding, "other host's reservation is untouched");
            var drops = drops(level, pos);
            helper.assertValueEqual(drops.size(), 2, "only the two confirmed escrow stacks are dropped");
            helper.assertTrue(drops.stream().anyMatch(item -> ItemStack.matches(item.getItem(), named)), "escrow components survived");
            helper.assertTrue(drops.stream().anyMatch(item -> item.getItem().is(Items.GOLD_INGOT) && item.getItem().getCount() == 9),
                    "a recoverable quarantined record drops once");

            var replacement = place(level, pos, owner);
            helper.assertFalse(replacement.controllerId().equals(original.controllerId()), "replacement gets a fresh world identity");
            FactoryController.BLOCK.get().onRemove(original.getBlockState(), level, pos, Blocks.AIR.defaultBlockState(), false);
            helper.assertTrue(FactoryController.loaded(level, pos) == replacement, "stale removal cannot detach the replacement");
            helper.assertTrue(data.controllerAt(pos) != null, "replacement data stays indexed");
            helper.assertValueEqual(drops(level, pos).size(), 2, "duplicate teardown must not repay escrow");
            var picked = new ItemStack(FactoryController.BLOCK.get());
            replacement.saveToItem(picked, level.registryAccess());
            helper.assertFalse(picked.has(DataComponents.BLOCK_ENTITY_DATA), "picked item does not carry world identity or program");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
            level.removeBlock(secondPos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void providerCanBreakHostAfterDebitingButBeforeReturningTheStack(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var physical = place(level, pos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        var line = data.findController(physical.controllerId()).active();
        line.installGraph(edge(pos.west(), pos.east()));
        line.running = line.desiredRunning = true;
        var source = new ItemStackHandler(1) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                var extracted = super.extractItem(slot, amount, simulate);
                if (!simulate && !extracted.isEmpty()) level.removeBlock(pos, false);
                return extracted;
            }
        };
        source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 10));
        var target = new ItemStackHandler(1);
        var cursor = new TransferSlots.TargetCursor();
        var destination = new DagItemExecution.Destination() {
            @Override public ItemStackHandler open() { return target; }
            @Override public boolean accepts(ItemStack stack) { return true; }
            @Override public TransferSlots.TargetCursor slots() { return cursor; }
            @Override public void accessing(boolean sourcePort) {}
            @Override public void failed() {}
            @Override public boolean portCurrent(boolean sourcePort) { return FactoryController.loaded(level, pos) == physical; }
        };
        try {
            DagDispatch.run(null, data, line, (scope, table, active, edge, transit, budget) ->
                    DagItemExecution.transfer(table, transit, source, destination, stack -> true, budget,
                            ThresholdRule.NONE, new TransferSlots.Cursor()));
            helper.assertTrue(source.getStackInSlot(0).isEmpty(), "original provider debited all ten items");
            helper.assertTrue(target.getStackInSlot(0).isEmpty(), "no new insert after authority disappears");
            helper.assertTrue(data.findController(physical.controllerId()) == null && !line.running, "host detached during the callback");
            helper.assertValueEqual(drops(level, pos).stream().mapToInt(item -> item.getItem().getCount()).sum(), 10,
                    "settled extraction is paid out at the original position");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void rejectedItemSpawnRemainsSavedUntilItsOriginalLocationCanReceiveIt(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var physical = place(level, pos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        data.findController(physical.controllerId()).active().dag.edge(0).pending = new ItemStack(Items.GOLD_INGOT, 5);
        refuseDropsAt = pos;
        try {
            level.removeBlock(pos, false);
            helper.assertTrue(drops(level, pos).isEmpty(), "another mod may refuse the first spawn");
            var saved = data.save(new CompoundTag(), level.registryAccess());
            var reloaded = LiveLineData.load(saved, level.registryAccess()).save(new CompoundTag(), level.registryAccess());
            var queued = reloaded.getList("dismantle_drops", Tag.TAG_COMPOUND).stream().map(CompoundTag.class::cast)
                    .filter(row -> BlockPos.of(row.getLong("pos")).equals(pos)).toList();
            helper.assertValueEqual(queued.size(), 1, "escrow is saved independently of the removed program");
            helper.assertFalse(queued.getFirst().contains("recovery_owner"), "public dismantle drop stays separate from private recovery");
        } finally {
            refuseDropsAt = null;
        }
        data.retryDrops(level);
        data.retryDrops(level);
        helper.assertValueEqual(drops(level, pos).stream().mapToInt(item -> item.getItem().getCount()).sum(), 5,
                "a successful retry settles the five items only once");
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void breakingASharedBufferInvalidatesEachHostsOwnOldBinding(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var actor = new Actor(level, 0);
        var first = place(level, pos, actor);
        var second = place(level, pos.south(2), new Actor(level, 0));
        var shared = pos.east();
        var state = Blocks.BARREL.defaultBlockState();
        level.setBlockAndUpdate(shared, state);
        var data = LiveLineData.get(level);
        try {
            var checks = new ArrayList<RegistrarRegistry.Located>();
            for (var controller : List.of(first, second)) {
                var host = data.findController(controller.controllerId());
                var row = device(shared);
                var edit = new RegistrarGraphEdits.Batch(host);
                edit.attach(host.active(), -1, row, false);
                edit.commit();
                checks.add(host.registrar.at(shared));
            }
            NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, shared, state, actor));
            level.removeBlock(shared, false);
            level.setBlockAndUpdate(shared, state);
            for (var previous : checks) {
                helper.assertTrue(RegistrarWorldEvents.pendingLoss(level, previous),
                        "same-kind replacement cannot be used through a prior registration");
                helper.assertFalse(previous.library().device(previous.device().id()).lost(),
                        "read-only inspection detects the loss without writing it");
                RegistrarWorldEvents.recordLoss(level, data, previous);
                helper.assertTrue(previous.library().device(previous.device().id()).lost(),
                        "each controller receives a separate referenced tombstone");
            }
            helper.succeed();
        } finally {
            level.removeBlock(shared, false);
            level.removeBlock(pos, false);
            level.removeBlock(pos.south(2), false);
        }
    }

    @GameTest(template = "line_test")
    public static void canceledBlockSnapshotRestoresIdentityPermissionsAndHeldStock(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var original = place(level, pos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        var host = data.findController(original.controllerId());
        var invited = UUID.randomUUID();
        host.permissions = host.permissions.withExplicit(invited, ControllerRole.VIEWER);
        host.active().dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 4);
        try {
            var snapshot = captureRemoval(level, pos);
            helper.assertTrue(drops(level, pos).isEmpty(), "the tentative removal has not paid anything out");
            level.restoringBlockSnapshots = true;
            try {
                helper.assertTrue(snapshot.restore(), "NeoForge rolls the removal back");
            } finally {
                level.restoringBlockSnapshots = false;
            }
            var restored = FactoryController.loaded(level, pos);
            helper.assertValueEqual(restored.controllerId(), original.controllerId(), "rollback recovers the authoritative UUID");
            helper.assertTrue(data.controllerAt(pos) == host, "rollback keeps the same factory table");
            helper.assertValueEqual(host.permissions.explicitRoles().get(invited), ControllerRole.VIEWER, "rollback keeps permissions");
            helper.assertValueEqual(host.active().pendingCount(), 4, "rollback keeps escrow in the original program");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void committedBlockSnapshotRetiresTheOriginalProgramAfterCaptureEnds(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var original = place(level, pos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        data.findController(original.controllerId()).active().dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 4);
        captureRemoval(level, pos);
        helper.assertTrue(data.findController(original.controllerId()) != null && drops(level, pos).isEmpty(),
                "snapshot transactions cannot retire or pay out until the next stable world observation");
        helper.runAfterDelay(2, () -> {
            helper.assertTrue(data.findController(original.controllerId()) == null, "the committed removal retires the saved host");
            helper.assertValueEqual(drops(level, pos).stream().mapToInt(item -> item.getItem().getCount()).sum(), 4,
                    "committed removal pays out exactly once");
            helper.succeed();
        });
    }

    @GameTest(template = "line_test")
    public static void conflictingPhysicalOwnerCannotInheritTheRetiredHostOrItsEscrow(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var original = place(level, pos, new Actor(level, 0));
        var data = LiveLineData.get(level);
        data.findController(original.controllerId()).active().dag.edge(0).pending = new ItemStack(Items.GOLD_INGOT, 12);
        try {
            var registries = level.registryAccess();
            var forgedOwner = UUID.randomUUID();
            var tag = original.saveWithFullMetadata(registries);
            tag.putUUID("owner", forgedOwner);
            var replacement = (FactoryController.Entity) BlockEntity.loadStatic(pos, original.getBlockState(), tag, registries);
            level.removeBlockEntity(pos);
            level.setBlockEntity(replacement);
            replacement.onLoad();
            helper.assertFalse(replacement.controllerId().equals(original.controllerId()), "a conflicting physical identity cannot reuse the UUID");
            helper.assertTrue(data.findController(original.controllerId()) == null, "the retired program cannot occupy the coordinate");
            var fresh = data.controllerAt(pos);
            helper.assertValueEqual(fresh.ownerId, forgedOwner, "the replacement has its own independent owner and empty program");
            helper.assertValueEqual(fresh.active().pendingCount(), 0, "no escrow can be inherited");
            helper.assertTrue(drops(level, pos).isEmpty(), "conflicting owner cannot take the original owner's escrow from the world");
            var saved = data.save(new CompoundTag(), registries).getList("dismantle_drops", Tag.TAG_COMPOUND);
            helper.assertTrue(saved.stream().map(CompoundTag.class::cast).anyMatch(row ->
                            BlockPos.of(row.getLong("pos")).equals(pos) && row.getUUID("recovery_owner").equals(original.ownerId())),
                    "only the original owner can receive the saved escrow");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void recoverUsesTheOriginalHostAndStopsAfterTheActorsSessionChanges(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        var original = place(level, pos, owner);
        var other = pos.south(2);
        place(level, other, owner);
        var data = LiveLineData.get(level);
        var line = data.findController(original.controllerId()).active();
        line.dag.edge(0).pending = new ItemStack(Items.GOLD_INGOT, 5);
        line.dag.edge(1).pending = new ItemStack(Items.IRON_INGOT, 7);
        helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner has an authenticated session on the original host");
        owner.getInventory().setItem(0, new ItemStack(dev.autoui.item.FactoryUpgrades.CHIP.get(), FactoryBalance.current().speedCost(0)));
        whenRecovering = () -> {
            var active = ControllerAccess.activeGraph(owner);
            helper.assertValueEqual(ControllerUpgrades.apply(owner, active.hostId(), active.sessionId(),
                    original.upgrades().revision(), ControllerUpgrades.Action.UPGRADE_SPEED),
                    ControllerUpgrades.Result.APPLIED, "purchase during payout was committed");
            helper.assertTrue(active.owner().profilePending(), "new schedule waits until the spawn settles");
            helper.assertTrue(ControllerAccess.openLocal(owner, level, other), "spawn callback opens another host");
        };
        try {
            helper.assertTrue(LiveLineService.recover(owner, data, line), "the first escrow entry was authorized");
            helper.assertValueEqual(line.profile.intervalTicks(), FactoryBalance.current().speedTicks(1),
                    "the stopped original line adopts its deferred profile without another dispatch");
            var dropped = drops(level, pos);
            helper.assertValueEqual(dropped.size(), 1, "no second spawn from the now stale session");
            helper.assertValueEqual(dropped.getFirst().getItem().getCount() + line.pendingCount(), 12, "recoverable stocks are conserved");
            helper.assertValueEqual(dropped.getFirst().getTarget(), owner.getUUID(), "manual recovery targets the requester");
            helper.assertTrue(drops(level, other).isEmpty(), "payout is at the host, not the player or new session");
            helper.succeed();
        } finally {
            whenRecovering = null;
            level.removeBlock(pos, false);
            level.removeBlock(other, false);
        }
    }

    @GameTest(template = "line_test")
    public static void onlyOwnerOrOperatorCanBreakTheController(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(HOST);
        var owner = new Actor(level, 0);
        place(level, pos, owner);
        try {
            var state = level.getBlockState(pos);
            helper.assertTrue(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, state, new Actor(level, 0))).isCanceled(),
                    "unrelated survival player cannot dismantle the host");
            helper.assertFalse(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, state, owner)).isCanceled(),
                    "owner can dismantle the host");
            helper.assertFalse(NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, pos, state, new Actor(level, 2))).isCanceled(),
                    "operator can dismantle the host");
            helper.assertFalse(state.canEntityDestroy(level, pos, EntityType.WITHER.create(level)), "wither cannot bypass owner protection");
            helper.assertFalse(state.canEntityDestroy(level, pos, EntityType.ENDER_DRAGON.create(level)),
                    "dragon cannot bypass owner protection");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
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

    private static FactoryController.Entity place(ServerLevel level, BlockPos pos, Actor actor) {
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        actor.setPos(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, actor, new ItemStack(block));
        return FactoryController.loaded(level, pos);
    }

    private static RegistrarRegistry.Device device(BlockPos pos) {
        return new RegistrarRegistry.Device(UUID.randomUUID(), RegistrarRegistry.GLOBAL, pos, Direction.NORTH, BARREL, false, Map.of());
    }

    private static DagLineState edge(BlockPos input, BlockPos output) {
        int north = Direction.NORTH.ordinal();
        var graph = new DagGraph(List.of(0, 1), List.of(new DagGraph.Edge(0, 0, 1, List.of(), true, -1, MediaType.ITEM, north, north)),
                List.of(new DagGraph.Port(0, MediaType.ITEM, north), new DagGraph.Port(1, MediaType.ITEM, north)));
        return new DagLineState(graph, Map.of(
                0, new DagLineState.Device(input, BARREL, Direction.NORTH, Direction.NORTH),
                1, new DagLineState.Device(output, BARREL, Direction.NORTH, Direction.NORTH)));
    }

    private static CompoundTag savedStack(ServerLevel level, int id, ItemStack stack) {
        var tag = new CompoundTag();
        tag.putInt("id", id);
        tag.put("pending", stack.saveOptional(level.registryAccess()));
        return tag;
    }

    private static List<ItemEntity> drops(ServerLevel level, BlockPos pos) {
        return level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(0.2));
    }

    private static final class Actor extends ServerPlayer {
        private final int permission;

        Actor(ServerLevel level, int permission) {
            super(level.getServer(), level, new GameProfile(UUID.randomUUID(), "storage-fixture"), ClientInformation.createDefault());
            this.permission = permission;
        }

        @Override protected int getPermissionLevel() { return permission; }
        @Override public void displayClientMessage(Component message, boolean overlay) {}
    }
}
