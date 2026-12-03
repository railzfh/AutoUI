package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.TargetDistribution;
import dev.autoui.logistics.filter.FilterRule;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.model.Endpoint;
import dev.autoui.logistics.model.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.LockCode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagExecutionGraphGameTests {
    private record TestPorts(ItemStackHandler north, ItemStackHandler south) {}
    private static final Map<BlockPos, TestPorts> PORTS = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            return ports == null ? null : side == Direction.NORTH || side == null ? ports.north()
                    : side == Direction.SOUTH ? ports.south() : null;
        }, Blocks.DIAMOND_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void topologicalDispatchUsesRealFurnacePortsAndOneProfileSample(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var furnacePos = fixture.put(fixture.base.anchor.above(2), Blocks.FURNACE);
            var last = fixture.put(fixture.base.anchor.above(4), Blocks.BARREL);
            var furnace = (AbstractFurnaceBlockEntity) fixture.base.level.getBlockEntity(furnacePos);
            furnace.setItem(1, new ItemStack(Items.COAL, 11));
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 5));
            fixture.container(fixture.base.source).setItem(0, new ItemStack(Items.RAW_IRON, 32));

            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(furnacePos, Direction.UP);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(last, Direction.NORTH);
            fixture.edit(ADD_EDGE, 2, 3); // Edge IDs are deliberately not in topological order.
            fixture.edit(ADD_EDGE, 1, 2);
            fixture.edit(ADD_EDGE, 0, 1);
            helper.assertFalse(fixture.line.autoResume || fixture.line.desiredRunning, "graph edits never opt in or start");
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();

            helper.assertValueEqual(furnace.getItem(0).getCount(), 2, "only input reaches the recipe slot");
            helper.assertValueEqual(furnace.getItem(1).getCount(), 11, "fuel is not routed out");
            helper.assertValueEqual(furnace.getItem(2).getCount(), 2, "result was extracted through its own face");
            helper.assertValueEqual(fixture.container(last).getItem(0).getCount(), 3, "later edge sees actual upstream inventory");
            helper.assertValueEqual(fixture.view().edges().stream().mapToInt(EdgeView::moved).sum(), 8, "shared item budget");
            helper.assertValueEqual(fixture.line.snapshot(0).timing().samples(), 1L, "one graph turn is one sampled dispatch");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void exactRouteNeverSpillsToFallbackWhenFullOrDisabled(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var fallback = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            var exact = fixture.container(fixture.base.target);
            for (int slot = 0; slot < exact.getContainerSize(); slot++) exact.setItem(slot, new ItemStack(Items.STONE, 64));
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 7));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(fallback, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 1, 0);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.view().edges().get(1).state(), "blocked", "full exact port is blocked");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 4, "fallback receives only unmatched stock");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "iron stays at the source");

            fixture.edit(TOGGLE_EDGE, 1, 0);
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning, "accepted edits clear run intent");
            exact.clearContent();
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.count(fallback, Items.IRON_INGOT), 0, "disabled exact route still wins the match");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 0, "disabled port is untouched");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void relayGatesOnlyItsEdgeAndMissingRelayFailsClosed(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var fallback = fixture.put(fixture.base.anchor.above(2), Blocks.BARREL);
            var relay = fixture.put(fixture.base.anchor.above(4), StockRelay.BLOCK.get());
            var power = fixture.put(relay.above(), Blocks.AIR);
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 24));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.add(fallback, Direction.NORTH);
            fixture.add(relay, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 0, 0);
            fixture.edit(BIND_RELAY, 0, 3);
            fixture.edit(TOGGLE_LINE, 0, 0);

            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 0, "unpowered edge is held");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 8, "ungated edge still moves");
            fixture.base.level.setBlockAndUpdate(power, Blocks.REDSTONE_BLOCK.defaultBlockState());
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 4, "power opens only the bound edge");
            fixture.base.level.removeBlock(relay, false);
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.IRON_INGOT), 4, "missing relay fails closed");
            helper.assertValueEqual(fixture.count(fallback, Items.GOLD_INGOT), 20, "sibling keeps transferring");
            helper.assertTrue(fixture.view().running(), "a missing relay does not stop the whole line");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void rejectedCycleDepthAndStaleWritesLeaveRunningGraphUnchanged(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            for (int i = 0; i < 5; i++) fixture.add(fixture.put(fixture.base.anchor.above(i + 2), Blocks.BARREL), Direction.NORTH);
            for (int i = 0; i < 5; i++) fixture.edit(ADD_EDGE, i, i + 1);
            var initial = fixture.edit(TOGGLE_LINE, 0, 0);
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 5, 0).diagnostic(), "cycle", "cycle rejected atomically");
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 5, 6).diagnostic(), "limit", "seventh level rejected");
            helper.assertValueEqual(fixture.apply(ADD_EDGE, 0, 1).diagnostic(), "invalid", "duplicate link rejected");
            helper.assertValueEqual(DagLineService.apply(fixture.base.owner, new Request("line-999", REMOVE_NODE, 0, 0))
                    .diagnostic(), "stale", "write must address the selected line");
            helper.assertValueEqual(fixture.view().edges(), initial.edges(), "refused edits did not publish");
            helper.assertTrue(fixture.line.running && fixture.line.desiredRunning, "refused edits did not pause");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void deviceAdmissionChecksOwnershipRangeLocksChunksAndFaces(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var guest = new FactoryControllerGameTests.Owner(fixture.base.level);
            fixture.base.data.edit(guest.getUUID());
            helper.assertValueEqual(DagLineService.apply(guest, new Request(fixture.line.id, READ, 0, 0)).diagnostic(),
                    "denied", "another owner's line ID cannot authorize reads");
            var outside = fixture.put(fixture.base.anchor.above(65), Blocks.BARREL);
            var boundary = fixture.put(fixture.base.anchor.above(64), Blocks.BARREL);
            fixture.aim(outside, Direction.NORTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "denied", "65 is outside the controller radius");
            var unloaded = new BlockPos(24_000_000, 64, 24_000_000);
            fixture.aim(unloaded, Direction.NORTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "unavailable", "unloaded binding rejected");
            helper.assertFalse(fixture.base.level.hasChunkAt(unloaded), "edit did not generate a chunk");
            var locked = fixture.container(fixture.base.target);
            locked.lockKey = new LockCode("DAG Test Key");
            fixture.aim(fixture.base.target, Direction.NORTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "denied", "cannot bind a locked container");
            var sided = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1));
            fixture.aim(sided, Direction.SOUTH);
            helper.assertValueEqual(fixture.apply(ADD_NODE, 0, 0).diagnostic(), "unavailable", "unsided handler cannot override disabled face");
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(boundary, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.container(boundary).lockKey = new LockCode("DAG Test Key");
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "lock is rechecked on dispatch");
            fixture.container(boundary).lockKey = LockCode.NO_LOCK;
            fixture.turn();
            helper.assertValueEqual(fixture.count(boundary, Items.IRON_INGOT), 8, "exactly 64 blocks is authorized");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void directOperatorBindingStillHonorsThe128BlockRadius(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var operator = new FactoryControllerGameTests.Owner(fixture.base.level);
            operator.permission = 2;
            var origin = fixture.base.anchor.above();
            operator.setPos(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
            var line = fixture.base.data.edit(operator.getUUID());
            var boundary = fixture.put(origin.above(128), Blocks.BARREL);
            var outside = fixture.put(origin.above(129), Blocks.BARREL);
            var add = new Request(line.id, ADD_NODE, 0, 0);
            operator.aimed = new BlockHitResult(Vec3.atCenterOf(outside), Direction.NORTH, outside, false);
            helper.assertValueEqual(DagLineService.apply(operator, add).diagnostic(), "denied", "129 blocks is outside direct scope");
            operator.aimed = new BlockHitResult(Vec3.atCenterOf(boundary), Direction.NORTH, boundary, false);
            helper.assertValueEqual(DagLineService.apply(operator, add).diagnostic(), "ok", "128 blocks is included without a controller");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void bufferedItemsSurviveReloadAndRecoverWithoutDuplication(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var target = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? super.insertItem(slot, stack, true) : stack;
                }
            });
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.line.pendingCount(), 8, "commit remainder is buffered");
            helper.assertValueEqual(fixture.apply(REMOVE_EDGE, 0, 0).diagnostic(), "held", "cannot orphan buffered stock");

            var reloaded = fixture.reload();
            var line = reloaded.find(fixture.base.owner.getUUID());
            helper.assertFalse(line.running || line.desiredRunning, "non-resuming saved graph is paused");
            helper.assertValueEqual(line.pendingCount(), 8, "buffer survives saved-data reload");
            helper.assertTrue(DagLineService.recover(fixture.base.owner, reloaded, line), "paused owner can recover");
            helper.assertFalse(DagLineService.recover(fixture.base.owner, reloaded, line), "recovery is single-use");
            var box = new AABB(fixture.base.owner.blockPosition()).inflate(2);
            var drops = fixture.base.level.getEntitiesOfClass(ItemEntity.class, box);
            helper.assertValueEqual(drops.stream().filter(drop -> drop.getItem().is(Items.IRON_INGOT))
                    .mapToInt(drop -> drop.getItem().getCount()).sum(), 8, "all held items recovered once");
            drops.forEach(ItemEntity::discard);
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 24, "source paid only for held items");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void unaccountedCommitQuarantinesOnlyItsEdgeAndPersistsAcrossResume(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var dishonest = fixture.port(fixture.base.anchor.above(2), new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    return simulate ? ItemStack.EMPTY : new ItemStack(Items.STONE, stack.getCount());
                }
            });
            fixture.container(fixture.base.source).setItem(1, new ItemStack(Items.GOLD_INGOT, 20));
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(dishonest, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 0, 2);
            fixture.base.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_INGOT));
            fixture.edit(SET_HELD, 0, 0);
            fixture.base.enableResume(fixture.line);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertValueEqual(fixture.view().edges().getFirst().state(), "lost", "ambiguous commit quarantines the damaged edge");
            helper.assertValueEqual(fixture.line.pendingCount(), 0, "impossible remainder does not mint recovery items");
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 28, "only one bounded attempt extracted");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 4, "sibling runs despite the damage");

            var reloaded = fixture.reload();
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            try {
                FactoryScheduler.runInterval(fixture.base.level.getServer(), List.of());
                helper.assertValueEqual(fixture.view().edges().getFirst().state(), "lost", "fault survives world-owned auto-resume");
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 28, "damaged edge never retries");
                helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 12, "healthy sibling resumed within its budget");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void reaimingDeviceKeepsItsIdAndOriginalInputFace(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var input = new ItemStackHandler(1);
            var output = new ItemStackHandler(1);
            output.setStackInSlot(0, new ItemStack(Items.GOLD_INGOT, 9));
            var device = fixture.port(fixture.base.anchor.above(2), input, output);
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(device, Direction.NORTH);
            fixture.add(device, Direction.SOUTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            helper.assertValueEqual(fixture.view().nodes().size(), 3, "re-aim updates instead of duplicating the device");
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(ADD_EDGE, 1, 2);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            helper.assertTrue(input.getStackInSlot(0).is(Items.IRON_INGOT), "inbound edge actually uses the north port");
            helper.assertValueEqual(input.getStackInSlot(0).getCount(), 4, "input counted once");
            helper.assertValueEqual(output.getStackInSlot(0).getCount(), 5, "outbound edge actually uses the south port");
            helper.assertValueEqual(fixture.count(fixture.base.target, Items.GOLD_INGOT), 4, "output reaches destination");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void requestThrottleDoesNotSpendAnotherEditOrInterfereWithReads(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var player = fixture.base.owner;
            var read = new Request(fixture.line.id, READ, 0, 0);
            var add = new Request(fixture.line.id, ADD_NODE, 0, 0);
            fixture.aim(fixture.base.source, Direction.NORTH);
            helper.assertValueEqual(DagLineService.handle(player, read).diagnostic(), "ok", "first read admitted");
            helper.assertValueEqual(DagLineService.handle(player, add).diagnostic(), "ok", "first edit independently admitted");
            fixture.aim(fixture.base.target, Direction.NORTH);
            helper.assertValueEqual(DagLineService.handle(player, add).diagnostic(), "throttled", "same-tick second edit refused");
            helper.assertValueEqual(DagLineService.handle(player, read).diagnostic(), "throttled", "same-tick second read refused");
            helper.assertValueEqual(fixture.view().nodes().size(), 1, "rate-limited request did not bind a device");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void corruptExplicitSaveNeverFallsBackToLegacyAndKeepsItsMarker(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.base.configure();
            fixture.base.enableResume(fixture.line);
            LiveLineService.start(fixture.line);
            var registries = fixture.base.level.registryAccess();
            var saved = fixture.base.data.save(new CompoundTag(), registries);
            lineTag(saved, fixture).putString("item_dag", "malformed explicit graph");
            var data = LiveLineData.load(saved, registries);
            var storage = fixture.base.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, data);
            try {
                fixture.turn();
                helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "no legacy fallback");
                helper.assertValueEqual(fixture.view().diagnostic(), "invalid", "show explicit quarantine rather than legacy");
                helper.assertValueEqual(fixture.apply(TOGGLE_LINE, 0, 0).diagnostic(), "invalid", "corrupt graph cannot start");
                helper.assertValueEqual(lineTag(data.save(new CompoundTag(), registries), fixture).getString("item_dag"),
                        "malformed explicit graph", "preserve marker and invalid data on subsequent saves");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.base.data);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void legacyGroupsProjectWithoutChangingTheirPersistedOrderingFilterOrMedia(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.base.configure();
            var member = fixture.put(fixture.base.anchor.above(3), Blocks.BARREL);
            fixture.line.additionalSources.add(new Endpoint(member, Direction.SOUTH));
            fixture.line.distribution = TargetDistribution.ROUND_ROBIN;
            fixture.line.filter = ItemFilter.blacklist(FilterRule.mod("test"));
            fixture.line.relayThreshold = 9;
            var registries = fixture.base.level.registryAccess();
            var before = fixture.base.data.save(new CompoundTag(), registries);
            var projected = fixture.view();
            helper.assertFalse(projected.explicit(), "legacy read does not migrate the line");
            helper.assertValueEqual(projected.nodes().size(), 2, "two source members still project as one node");
            helper.assertValueEqual(projected.edges().size(), 1, "legacy direct route is one edge");
            helper.assertValueEqual(fixture.base.data.save(new CompoundTag(), registries), before, "projection does not write any configuration");
            var after = fixture.reload().find(fixture.base.owner.getUUID());
            helper.assertValueEqual(after.sourceAt(1), new Endpoint(member, Direction.SOUTH), "member order and selected face");
            helper.assertValueEqual(after.distribution, TargetDistribution.ROUND_ROBIN, "legacy distribution");
            helper.assertValueEqual(after.filter, ItemFilter.blacklist(FilterRule.mod("test")), "opaque legacy filter semantics");
            helper.assertValueEqual(after.relayThreshold, 9, "legacy stock threshold");
            helper.assertTrue(after.media.snapshot(0).energy().complete() && after.media.snapshot(0).fluid().complete(), "legacy media preserved");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void legacyBindingsRejectExplicitGraphButConfirmedBlueprintReplacesItPaused(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.add(fixture.base.source, Direction.NORTH);
            helper.assertValueEqual(fixture.line.snapshot(0).status(), Status.UNAVAILABLE, "isolated node is not runnable");
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            helper.assertValueEqual(fixture.line.snapshot(0).status(), Status.PAUSED, "connected DAG is paused, not disconnected");
            fixture.base.enableResume(fixture.line);
            fixture.edit(TOGGLE_LINE, 0, 0);
            LiveLineService.bindEndpoint(fixture.base.owner, fixture.base.data, fixture.line, Action.BIND_SOURCE,
                    new Endpoint(fixture.base.source, Direction.NORTH));
            helper.assertTrue(fixture.line.source == null && fixture.view().explicit() && fixture.line.running,
                    "legacy shortcut rejected without changing explicit configuration");
            helper.assertTrue(fixture.base.owned.selection().explicitGraph(), "legacy canvas must disable lossy blueprint export");
            var preview = BlueprintScanService.scan(fixture.base.owner, new BlueprintScanNetwork.ScanRequest(UUID.randomUUID(),
                    fixture.line.id, List.of(new SlotRequirement("source", Role.SOURCE, 1, "minecraft:chest"),
                    new SlotRequirement("target", Role.TARGET, 1, "minecraft:chest"))));
            helper.assertValueEqual(preview.status(), BlueprintScanNetwork.Status.READY, "read-only legacy scan succeeded");
            var confirmed = BlueprintScanService.confirm(fixture.base.owner,
                    new BlueprintScanNetwork.ConfirmRequest(UUID.randomUUID(), fixture.line.id, preview.token()));
            helper.assertValueEqual(confirmed.status(), BlueprintScanNetwork.Status.APPLIED, "validated legacy blueprint replaced graph");
            helper.assertFalse(fixture.view().explicit() || fixture.line.running || fixture.line.desiredRunning, "replacement is legacy and paused");
            helper.assertFalse(fixture.base.owned.selection().explicitGraph(), "legacy blueprint export available after replacement");
            fixture.turn();
            helper.assertValueEqual(fixture.count(fixture.base.source, Items.IRON_INGOT), 32, "replacement could not resume old intent");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void explicitGraphKeepsSeparateConservativeEnergyAndFluidBudgets(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            for (var kind : List.of(ENERGY, FLUID)) {
                fixture.aim(fixture.base.source, Direction.NORTH);
                fixture.base.media(fixture.line, kind, MediaAction.BIND_SOURCE);
                fixture.aim(fixture.base.target, Direction.NORTH);
                fixture.base.media(fixture.line, kind, MediaAction.BIND_TARGET);
                fixture.base.media(fixture.line, kind, MediaAction.START);
            }
            fixture.add(fixture.base.source, Direction.NORTH);
            fixture.add(fixture.base.target, Direction.NORTH);
            fixture.edit(ADD_EDGE, 0, 1);
            fixture.edit(TOGGLE_LINE, 0, 0);
            fixture.turn();
            fixture.base.assertStock(24, 4096);
            helper.assertValueEqual(fixture.base.to.fluid().getFluidAmount(), 1000, "fluid uses existing budget");
            helper.assertValueEqual(fixture.base.from.fluid().getFluidAmount(), 3000, "fluid source lost only delivered amount");
            helper.assertValueEqual(fixture.line.snapshot(0).timing().samples(), 3L, "one item plus independent FE and fluid turns");
            helper.succeed();
        }
    }

    private static CompoundTag lineTag(CompoundTag saved, Fixture fixture) {
        for (var raw : saved.getList("players", Tag.TAG_COMPOUND)) {
            var owner = (CompoundTag) raw;
            if (owner.getUUID("owner").equals(fixture.base.owner.getUUID())) {
                return owner.getList("lines", Tag.TAG_COMPOUND).getCompound(0);
            }
        }
        throw new IllegalStateException("fixture owner not saved");
    }

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        final List<BlockPos> extra = new ArrayList<>();

        Fixture(GameTestHelper helper) {
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
            base.owner.setPos(base.anchor.getX() + 0.5, base.anchor.getY() + 1, base.anchor.getZ() + 0.5);
        }

        BlockPos put(BlockPos pos, Block block) {
            base.level.setBlockAndUpdate(pos, block.defaultBlockState());
            extra.add(pos);
            return pos;
        }

        BlockPos port(BlockPos pos, ItemStackHandler handler) {
            return port(pos, handler, null);
        }

        BlockPos port(BlockPos pos, ItemStackHandler input, ItemStackHandler output) {
            PORTS.put(pos, new TestPorts(input, output));
            return put(pos, Blocks.DIAMOND_BLOCK);
        }

        BaseContainerBlockEntity container(BlockPos pos) { return (BaseContainerBlockEntity) base.level.getBlockEntity(pos); }
        int count(BlockPos pos, Item item) { return container(pos).countItem(item); }

        void aim(BlockPos pos, Direction face) { base.owner.aimed = new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false); }

        void add(BlockPos pos, Direction face) {
            aim(pos, face);
            edit(ADD_NODE, 0, 0);
        }

        Reply apply(Op op, int a, int b) { return DagLineService.apply(base.owner, new Request(line.id, op, a, b)); }
        Reply view() { return apply(READ, 0, 0); }

        Reply edit(Op op, int a, int b) {
            var reply = apply(op, a, b);
            base.helper.assertValueEqual(reply.diagnostic(), "ok", op.name());
            return reply;
        }

        void turn() { FactoryScheduler.runInterval(base.level.getServer(), List.of(base.owner)); }
        LiveLineData reload() {
            var registries = base.level.registryAccess();
            return LiveLineData.load(base.data.save(new CompoundTag(), registries), registries);
        }

        @Override public void close() {
            for (var pos : extra.reversed()) {
                PORTS.remove(pos);
                base.level.removeBlock(pos, false);
            }
            base.close();
        }
    }
}
