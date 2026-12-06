package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.autoui.logistics.dag.MediaType.CHEMICAL;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryEnergyGameTests {
    private static final Map<BlockPos, ItemStackHandler> ITEMS = new HashMap<>();
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK,
                (level, pos, state, entity, face) -> face == Direction.NORTH ? ITEMS.get(pos) : null, Blocks.GOLD_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void enabledControllerAcceptsEnergyThroughThePublicCapability(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var north = f.level.getCapability(Capabilities.EnergyStorage.BLOCK, f.anchor, Direction.NORTH);
            var unsided = f.level.getCapability(Capabilities.EnergyStorage.BLOCK, f.anchor, null);
            helper.assertTrue(north != null && north == unsided, "enabled faces share one standard FE receiver");
            helper.assertTrue(north.canReceive() && !north.canExtract(), "the controller only accepts FE");
            int capacity = north.getMaxEnergyStored();
            helper.assertTrue(capacity > 0, "the enabled receiver has capacity");
            helper.assertValueEqual(north.receiveEnergy(Integer.MAX_VALUE, true), capacity, "simulation reports available room");
            helper.assertValueEqual(unsided.getEnergyStored(), 0, "simulation never changes the charge");
            helper.assertValueEqual(unsided.receiveEnergy(Integer.MAX_VALUE, false), capacity, "execute respects the same room");
            helper.assertValueEqual(north.getEnergyStored(), capacity, "sides share the executed charge");
            helper.assertValueEqual(north.receiveEnergy(-12, false), 0, "invalid offers do not debit");
            helper.assertValueEqual(unsided.extractEnergy(12, false), 0, "cached external handles cannot discharge");
            helper.assertValueEqual(north.getEnergyStored(), capacity, "unauthorized writes do not change the buffer");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void reloadInvalidatesCachedDiscoveryAndClampsCapacity(GameTestHelper helper) {
        try (var power = new Config(false, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var governor = budget(256, 4096);
            tick(f, 1, governor);
            var invalidations = new AtomicInteger();
            var cache = BlockCapabilityCache.create(Capabilities.EnergyStorage.BLOCK, f.level, f.anchor, Direction.SOUTH,
                    () -> true, invalidations::incrementAndGet);
            helper.assertTrue(cache.getCapability() == null, "disabled mode publishes no FE port");
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            tick(f, 2, governor);
            f.assertDelivery(0, 0);
            LiveLineService.stop(f.data, line);

            Config.apply(true, 100, 2, 7, 1);
            tick(f, 3, governor);
            helper.assertTrue(f.level.getCapability(Capabilities.EnergyStorage.BLOCK, f.anchor, Direction.SOUTH) != null,
                    "direct lookup sees the published enable setting");
            helper.assertTrue(invalidations.get() > 0, "the loaded host notifies a previously cached absence");
            var enabled = cache.getCapability();
            helper.assertTrue(enabled != null, "cached absence is invalidated on enable");
            helper.assertValueEqual(enabled.receiveEnergy(100, false), 100, "enabled controller can be charged");
            Config.apply(true, 40, 2, 7, 1);
            tick(f, 4, governor);
            helper.assertValueEqual(enabled.getEnergyStored(), 40, "oversize stored FE is dropped");
            Config.apply(false, 120, 2, 7, 1);
            tick(f, 5, governor);
            helper.assertTrue(cache.getCapability() == null, "cached port is invalidated on disable");
            helper.assertFalse(enabled.canReceive(), "retained port cannot accept FE while disabled");
            helper.assertValueEqual(enabled.receiveEnergy(10, false), 0, "disabled FE does not change charge");
            Config.apply(true, 120, 2, 7, 1);
            tick(f, 6, governor);
            helper.assertValueEqual(cache.getCapability().getEnergyStored(), 40, "raising capacity cannot restore dropped FE");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void capabilityReloadUsesTheMaintenanceLaneAndKeepsItsPlaceAcrossNewEpochs(GameTestHelper helper) {
        try (var power = new Config(false, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var positions = new ArrayList<BlockPos>();
            var caches = new ArrayList<BlockCapabilityCache<IEnergyStorage, Direction>>();
            var invalidations = new AtomicInteger();
            try {
                for (int i = 1; i <= 40; i++) {
                    var pos = f.anchor.above(i);
                    f.level.setBlockAndUpdate(pos, FactoryController.BLOCK.get().defaultBlockState());
                    positions.add(pos);
                    var cache = BlockCapabilityCache.create(Capabilities.EnergyStorage.BLOCK, f.level, pos, Direction.SOUTH,
                            () -> true, invalidations::incrementAndGet);
                    caches.add(cache);
                    helper.assertTrue(cache.getCapability() == null, "unclaimed controller cached no FE while disabled");
                }
                tick(f, 1, budget(256, 4096));
                Config.apply(true, 100, 2, 7, 1);
                tick(f, 2, budget(256, 0));
                helper.assertValueEqual(invalidations.get(), 0, "a closed maintenance lane cannot invalidate FE capabilities");

                var generous = budget(256, 4096);
                tick(f, 3, generous);
                int first = invalidations.get();
                helper.assertTrue(first > 0 && first < caches.size(), "one tick does bounded work even with ample lane budget");
                tick(f, 3, generous);
                helper.assertValueEqual(invalidations.get(), first, "another call in the same tick cannot repeat the burst");

                var single = budget(256, 1);
                for (int time = 4; time <= 4 + positions.size(); time++) {
                    // Keep publishing while the sweep is behind. It must not return to the first host.
                    Config.apply(true, 100, 3 + time % 2, 7, 1);
                    int before = invalidations.get();
                    tick(f, time, single);
                    helper.assertTrue(invalidations.get() - before <= 1, "a single maintenance unit cannot publish multiple hosts");
                }
                helper.assertValueEqual(invalidations.get(), caches.size(), "every loaded controller converges despite repeated reloads");
                for (var cache : caches) {
                    var port = cache.getCapability();
                    helper.assertTrue(port != null, "all cached absences can refresh");
                    helper.assertValueEqual(port.receiveEnergy(100, false), 100, "charge every receiver before shrinking");
                }

                long shrink = 5L + positions.size();
                Config.apply(true, 40, 2, 7, 1);
                tick(f, shrink, budget(256, 0));
                Config.apply(true, 100, 2, 7, 1);
                for (long time = shrink + 1; time <= shrink + 1 + positions.size(); time++) {
                    tick(f, time, generous);
                    if (caches.getFirst().getCapability().getMaxEnergyStored() == 100) break;
                }
                for (var cache : caches) {
                    var port = cache.getCapability();
                    helper.assertValueEqual(port.getMaxEnergyStored(), 100, "raising capacity takes effect when the sweep finishes");
                    helper.assertValueEqual(port.getEnergyStored(), 40, "unvisited stock cannot reappear after a skipped shrink");
                }
                helper.succeed();
            } finally {
                positions.forEach(pos -> f.level.removeBlock(pos, false));
            }
        }
    }

    @GameTest(template = "line_test")
    public static void reloadConvergesWhenCapabilityDiscoveryHappensBetweenSchedulerTicks(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var governor = budget(256, 4096);
            tick(f, 1, governor);
            var old = input(f);
            helper.assertValueEqual(old.receiveEnergy(70, false), 70, "charge before a transient disable");
            Config.apply(false, 100, 2, 7, 1);
            helper.assertValueEqual(old.receiveEnergy(30, false), 0, "retained handler fails closed before maintenance");
            helper.assertValueEqual(old.getEnergyStored(), 0, "disabled handler exposes no stored charge");
            var late = BlockCapabilityCache.create(Capabilities.EnergyStorage.BLOCK, f.level, f.anchor, Direction.SOUTH);
            helper.assertTrue(late.getCapability() == null, "a late consumer caches the disabled publication");
            Config.apply(true, 100, 2, 7, 1);
            tick(f, 2, governor);
            var enabled = late.getCapability();
            helper.assertTrue(enabled != null, "the scheduler still invalidates discovery after a skipped disable");
            helper.assertValueEqual(enabled.getEnergyStored(), 70, "temporary disable neither loses nor adds FE");

            Config.apply(false, 100, 2, 7, 1);
            tick(f, 3, governor);
            Config.apply(true, 100, 2, 7, 1);
            var transientCache = BlockCapabilityCache.create(Capabilities.EnergyStorage.BLOCK, f.level, f.anchor, Direction.WEST);
            var transientHandle = transientCache.getCapability();
            helper.assertTrue(transientHandle != null, "a consumer discovers the short-lived enable");
            Config.apply(false, 100, 2, 7, 1);
            helper.assertFalse(transientHandle.canReceive(), "the retained input cannot stay live after disable");
            tick(f, 4, governor);
            helper.assertTrue(transientCache.getCapability() == null, "cached availability converges after a skipped enable");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void missingAndReplacedRegistrationsCannotPinLiveControllerCapacity(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var unseenPos = f.anchor.offset(1024, 0, 1024);
            var unseen = new FactoryController.Entity(unseenPos, FactoryController.BLOCK.get().defaultBlockState());
            unseen.setLevel(f.level);
            var replaced = new FactoryController.Entity(f.anchor, FactoryController.BLOCK.get().defaultBlockState());
            replaced.setLevel(f.level);
            // Registration can arrive ahead of publication, including for an abandoned block entity.
            unseen.energy().track(f.level);
            replaced.energy().track(f.level);
            try {
                var port = input(f);
                helper.assertValueEqual(port.receiveEnergy(100, false), 100, "charge the published controller");
                Config.apply(true, 40, 2, 7, 1);
                tick(f, 1, budget(256, 0));
                Config.apply(true, 100, 2, 7, 1);
                var available = budget(256, 4096);
                for (long time = 2; time <= 12; time++) tick(f, time, available);
                helper.assertValueEqual(port.getMaxEnergyStored(), 100, "a missing registration cannot keep the sweep open");
                helper.assertValueEqual(port.getEnergyStored(), 40, "the live buffer still settled the shrink");
                helper.assertFalse(f.level.hasChunkAt(unseenPos), "reconciliation never loads a chunk");
                helper.succeed();
            } finally {
                unseen.energy().untrack(f.level);
                replaced.energy().untrack(f.level);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void bufferSurvivesChunkReloadButNeverFollowsThePickedItem(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var was = input(f);
            helper.assertValueEqual(was.receiveEnergy(43, false), 43, "initial charge");
            helper.assertValueEqual(CompletableFuture.supplyAsync(() -> was.receiveEnergy(10, false)).join(),
                    0, "foreign threads cannot mutate the server buffer");
            var entity = FactoryController.loaded(f.level, f.anchor);
            var stack = new ItemStack(FactoryController.BLOCK.get());
            entity.saveToItem(stack, f.level.registryAccess());
            helper.assertFalse(stack.has(DataComponents.BLOCK_ENTITY_DATA), "Ctrl-pick contains no energy or identity");

            var tag = entity.saveWithFullMetadata(f.level.registryAccess());
            f.level.removeBlockEntity(f.anchor);
            helper.assertValueEqual(was.receiveEnergy(10, false), 0, "a stale handle cannot charge an unloaded entity");
            var restored = BlockEntity.loadStatic(f.anchor, f.level.getBlockState(f.anchor), tag, f.level.registryAccess());
            f.level.setBlockEntity(restored);
            restored.onLoad();
            helper.assertValueEqual(input(f).getEnergyStored(), 43, "the world block-entity tag restores exactly the stored FE");
            helper.assertValueEqual(was.getEnergyStored(), 0, "a replaced handle cannot observe the new entity");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void depletedStartKeepsIntentAndRefillSettlesAllFourMedia(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var from = new Tank(50);
            var to = new Tank(0);
            ChemicalCapabilities.withBridge(new ChemicalCapabilities.Bridge() {
                @Override public ChemicalPort block(Level level, BlockPos pos, Direction face) {
                    if (f.level != level || face != Direction.NORTH) return null;
                    return pos.equals(f.source) ? from : pos.equals(f.target) ? to : null;
                }
                @Override public ChemicalPort item(ItemStack stack) { return null; }
            }, () -> {
                var line = f.configure();
                f.bindMedia(line, CHEMICAL);
                var governor = budget(256, 4096);
                var active = ControllerAccess.activeGraph(f.owner);
                helper.assertValueEqual(DagStart.request(active, governor, 1, false, ignored -> {}), "no_power",
                        "authorized Start records intent without reporting running");
                var paused = DagLineView.snapshot(f.owner, f.owned);
                paused.validate();
                helper.assertTrue(!paused.running() && paused.canStop() && !paused.autoResume() && line.desiredRunning,
                        "power waiting is cancelable and independent of restart auto-resume");
                helper.assertValueEqual(paused.blockingReason(), LiveLineNetwork.BlockingReason.NO_POWER, "line-level diagnostic");
                tick(f, 2, governor);
                f.assertDelivery(32, 0);
                helper.assertValueEqual(f.to.fluid().getFluidAmount(), 0, "fluid has not moved");
                helper.assertValueEqual(to.contents(0).amount(), 0L, "chemical has not moved");

                var input = input(f);
                helper.assertValueEqual(input.receiveEnergy(1, false), 1, "trickle charge");
                tick(f, 3, governor);
                helper.assertValueEqual(input.getEnergyStored(), 1, "a starved controller cannot consume its trickle refill");
                helper.assertValueEqual(input.receiveEnergy(29, false), 29, "one idle fee and four operations");
                for (int slice = 0; slice < 12; slice++) tick(f, 4, governor);
                f.assertDelivery(0, 18_000);
                helper.assertValueEqual(f.to.fluid().getFluidAmount(), 4000, "fluid delivered once");
                helper.assertValueEqual(f.from.fluid().getFluidAmount(), 0, "fluid conserved");
                helper.assertValueEqual(to.contents(0).amount(), 50L, "chemical delivered once");
                helper.assertTrue(from.contents(0).isEmpty(), "chemical conserved");
                helper.assertValueEqual(input.getEnergyStored(), 0, "the controller paid exactly one idle and four operation fees");
                helper.assertTrue(!line.running && line.desiredRunning && !line.dag.hasFault(),
                        "depleted again without a failed endpoint or lost shipment");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void trickleRefillsSettleAllFourMediaInOneLogicalTurn(GameTestHelper helper) {
        try (var power = new Config(true, 9, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper, 80_000, 16_000)) {
            f.seedItems(1024);
            var from = new Tank(50);
            var to = new Tank(0);
            ChemicalCapabilities.withBridge(new ChemicalCapabilities.Bridge() {
                @Override public ChemicalPort block(Level level, BlockPos pos, Direction face) {
                    if (f.level != level || face != Direction.NORTH) return null;
                    return pos.equals(f.source) ? from : pos.equals(f.target) ? to : null;
                }
                @Override public ChemicalPort item(ItemStack stack) { return null; }
            }, () -> {
                var line = f.configure();
                f.bindMedia(line, CHEMICAL);
                var storage = input(f);
                storage.receiveEnergy(9, false);
                f.start(line);
                var governor = budget(256, 4096);
                // Four 64-item packets, then one operation for each of the three other media.
                for (long time = 1; time <= 7; time++) {
                    storage.receiveEnergy(9, false);
                    for (int slice = 0; slice < 4; slice++) tick(f, time, governor);
                }
                f.assertDelivery(768, 32_768);
                helper.assertValueEqual(f.from.fluid().getFluidAmount(), 8_000, "one fluid allowance extracted");
                helper.assertValueEqual(f.to.fluid().getFluidAmount(), 8_000, "one fluid allowance delivered");
                helper.assertTrue(from.contents(0).isEmpty(), "chemical source was served");
                helper.assertValueEqual(to.contents(0).amount(), 50L, "the chemical move was conserved");
                helper.assertFalse(line.dag.hasFault(), "power suspension was not a write fault");
                helper.assertValueEqual(storage.getEnergyStored(), 0, "each refill paid for one committed operation");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void equalPriorityDisjointRoutesBothKeepTheirTrickleFedTurnShare(GameTestHelper helper) {
        try (var power = new Config(true, 9, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var anotherSource = f.source.south(2);
            var anotherTarget = f.target.south(2);
            f.level.setBlockAndUpdate(anotherSource, Blocks.CHEST.defaultBlockState());
            f.level.setBlockAndUpdate(anotherTarget, Blocks.CHEST.defaultBlockState());
            try {
                f.seedItems(512);
                var second = f.level.getBlockEntity(anotherSource, BlockEntityType.CHEST).orElseThrow();
                for (int slot = 0; slot < 8; slot++) second.setItem(slot, new ItemStack(Items.IRON_INGOT, 64));
                var line = f.owned.active();
                f.bindItems(line, f.source, f.target);
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, anotherSource, Direction.NORTH),
                        "ok", "second edge uses a distinct source buffer");
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, anotherTarget, Direction.NORTH),
                        "ok", "second edge uses a distinct target buffer");
                helper.assertValueEqual(FactoryControllerGameTests.edit(f.owner, line, DagNetwork.Op.ADD_EDGE, 2, 3)
                        .diagnostic(), "ok", "second edge has the same default priority");
                var storage = input(f);
                storage.receiveEnergy(9, false);
                f.start(line);
                var governor = budget(256, 4096);
                for (long time : new long[]{1, 2, 3, 4, 21, 22, 23, 24}) {
                    storage.receiveEnergy(9, false);
                    for (int slice = 0; slice < 4; slice++) tick(f, time, governor);
                }
                f.assertDelivery(256, 0);
                helper.assertValueEqual(second.countItem(Items.IRON_INGOT), 256, "the second source was served in both turns");
                helper.assertValueEqual(f.level.getBlockEntity(anotherTarget, BlockEntityType.CHEST).orElseThrow()
                        .countItem(Items.IRON_INGOT), 256, "both peers got the same share of the two item allowances");
                helper.assertValueEqual(storage.getEnergyStored(), 0, "all refills funded real item packets");
                helper.succeed();
            } finally {
                f.level.removeBlock(anotherSource, false);
                f.level.removeBlock(anotherTarget, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void aTrickleFedSingleRouteCannotStartAnotherTurnBeforeItsSpeedInterval(GameTestHelper helper) {
        try (var power = new Config(true, 9, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            f.seedItems(1024);
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var storage = input(f);
            storage.receiveEnergy(9, false);
            f.start(line);
            var governor = budget(256, 4096);
            for (long time = 1; time <= 21; time++) {
                storage.receiveEnergy(9, false);
                for (int slice = 0; slice < 4; slice++) tick(f, time, governor);
                f.assertDelivery(1024 - 64 * (time == 21 ? 5 : Math.min((int) time, 4)), 0);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void escrowDeliveryPaysOnceAndStopCancelsLaterRefills(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            f.seedItems(0);
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var transit = line.dag.edge(0);
            transit.pending = new ItemStack(Items.IRON_INGOT, 8);
            var scope = ControllerAccess.activeGraph(f.owner).scope();
            helper.assertValueEqual(LiveLineService.start(scope, f.data, line).diagnostic(), "no_power",
                    "escrow is not a free write");
            var governor = budget(256, 4096);
            long now = f.level.getServer().getTickCount();
            tick(f, now, governor);
            helper.assertValueEqual(transit.pending.getCount(), 8, "starvation keeps confirmed escrow");
            helper.assertTrue(transit.fault == null, "starvation is not an unknown write");
            var storage = input(f);
            storage.receiveEnergy(9, false);
            for (int slice = 0; slice < 8; slice++) tick(f, now + 1, governor);
            helper.assertTrue(transit.pending.isEmpty(), "resumed delivery settles escrow: FE=" + storage.getEnergyStored()
                    + ", running=" + line.running + ", next=" + line.nextTurn + ", state=" + transit.state
                    + ", commits=" + governor.snapshot().current().commit().units()
                    + ", denied=" + governor.snapshot().current().commit().denied());
            helper.assertValueEqual(f.level.getBlockEntity(f.target, BlockEntityType.CHEST)
                    .orElseThrow().countItem(Items.IRON_INGOT), 8, "escrow delivered exactly once");
            helper.assertValueEqual(storage.getEnergyStored(), 0, "escrow was charged one operation");
            LiveLineService.stop(f.data, line);
            storage.receiveEnergy(20, false);
            for (long time = now + 2; time < now + 25; time++) tick(f, time, governor);
            helper.assertFalse(line.running || line.desiredRunning, "Stop cancels power resume");
            helper.assertValueEqual(storage.getEnergyStored(), 20, "a stopped host does not burn idle");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void idleMeterIsOncePerHostEvenWithoutADueTurn(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var storage = input(f);
            storage.receiveEnergy(30, false);
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            line.nextTurn = 50;
            var governor = budget(256, 4096);
            for (int slice = 0; slice < 8; slice++) tick(f, 1, governor);
            helper.assertValueEqual(storage.getEnergyStored(), 28, "the visited running host paid once despite many slices");
            tick(f, 2, governor);
            helper.assertValueEqual(storage.getEnergyStored(), 26, "the between-turn tick also paid idle");
            var tag = FactoryController.loaded(f.level, f.anchor).saveWithFullMetadata(f.level.registryAccess());
            f.level.removeBlockEntity(f.anchor);
            tick(f, 2, governor);
            var restored = BlockEntity.loadStatic(f.anchor, f.level.getBlockState(f.anchor), tag, f.level.registryAccess());
            f.level.setBlockEntity(restored);
            restored.onLoad();
            tick(f, 2, governor);
            helper.assertValueEqual(input(f).getEnergyStored(), 26, "a reload in the same host tick cannot bill idle again");
            tick(f, 4, governor);
            helper.assertValueEqual(input(f).getEnergyStored(), 24, "no catch-up debt for a skipped tick");
            f.assertDelivery(32, 0);
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void eachUpgradeLevelAddsToTheSameWideOperationCost(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.owner.getInventory().setItem(0, new ItemStack(FactoryUpgrades.CHIP.get(), 5));
            var active = ControllerAccess.activeGraph(f.owner);
            long revision = 0;
            for (var action : new ControllerUpgrades.Action[] {ControllerUpgrades.Action.UPGRADE_SPEED,
                    ControllerUpgrades.Action.UPGRADE_THROUGHPUT, ControllerUpgrades.Action.UPGRADE_ARRAY}) {
                helper.assertValueEqual(ControllerUpgrades.apply(f.owner, f.hostId, active.sessionId(), revision++, action),
                        ControllerUpgrades.Result.APPLIED, "each actual track contributes to the FE fee");
            }
            var storage = input(f);
            storage.receiveEnergy(40, false);
            f.start(line);
            tick(f, 1, budget(256, 4096));
            f.assertDelivery(0, 0);
            helper.assertValueEqual(storage.getEnergyStored(), 28, "2 idle, 7 base, and 1 for each of three levels");
            Config.apply(true, 100, 2, 7, 1_000_000_000);
            f.seedItems(32);
            tick(f, 2, budget(256, 4096));
            helper.assertValueEqual(storage.getEnergyStored(), 28, "an operation cost above int range cannot create FE");
            helper.assertTrue(!line.running && line.desiredRunning, "too-expensive operation pauses the running host");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void governorRejectionAndStopCallbackDoNotDebitAnOperation(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var source = new ItemStackHandler();
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 32));
            var stopOnProbe = new boolean[1];
            var target = new ItemStackHandler() {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (simulate && stopOnProbe[0]) LiveLineService.stop(f.data, line);
                    return super.insertItem(slot, stack, simulate);
                }
            };
            f.level.setBlockAndUpdate(f.source, Blocks.GOLD_BLOCK.defaultBlockState());
            f.level.setBlockAndUpdate(f.target, Blocks.GOLD_BLOCK.defaultBlockState());
            ITEMS.put(f.source, source);
            ITEMS.put(f.target, target);
            try {
                f.bindItems(line, f.source, f.target);
                var storage = input(f);
                storage.receiveEnergy(30, false);
                f.start(line);
                var hardLimit = budget(0, 4096);
                tick(f, 1, hardLimit);
                helper.assertTrue(hardLimit.snapshot().current().commit().denied() > 0, "governor refused the reservation");
                helper.assertValueEqual(storage.getEnergyStored(), 28, "CPU denial costs idle only");
                stopOnProbe[0] = true;
                tick(f, 2, budget(256, 4096));
                helper.assertFalse(line.running || line.desiredRunning, "Stop from a simulation callback wins");
                helper.assertValueEqual(storage.getEnergyStored(), 26, "no operation fee after Stop");
                helper.assertValueEqual(source.getStackInSlot(0).getCount(), 32, "no stale extraction");
                helper.assertTrue(target.getStackInSlot(0).isEmpty() && !line.dag.hasFault(), "no stale insert or fake loss");
                helper.succeed();
            } finally {
                ITEMS.remove(f.source);
                ITEMS.remove(f.target);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void stoppedDuringAnActualExtractionStillSettlesThePaidDelivery(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var source = new ItemStackHandler() {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (!simulate) LiveLineService.stop(f.data, line);
                    return super.extractItem(slot, amount, simulate);
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 32));
            var target = new ItemStackHandler();
            f.level.setBlockAndUpdate(f.source, Blocks.GOLD_BLOCK.defaultBlockState());
            f.level.setBlockAndUpdate(f.target, Blocks.GOLD_BLOCK.defaultBlockState());
            ITEMS.put(f.source, source);
            ITEMS.put(f.target, target);
            try {
                f.bindItems(line, f.source, f.target);
                var storage = input(f);
                storage.receiveEnergy(9, false);
                f.start(line);
                tick(f, 1, budget(256, 4096));
                helper.assertTrue(source.getStackInSlot(0).isEmpty() && line.pendingCount() == 0,
                        "the extracted items were settled, not left or repeated in escrow");
                helper.assertValueEqual(target.getStackInSlot(0).getCount(), 32, "the paid delivery does not need a second fee");
                helper.assertValueEqual(storage.getEnergyStored(), 0, "one idle and one operation");
                helper.assertFalse(line.running || line.desiredRunning, "the callback Stop still cancels further work");
                helper.succeed();
            } finally {
                ITEMS.remove(f.source);
                ITEMS.remove(f.target);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void zeroCostDoesNotBypassBlockSnapshotCapture(GameTestHelper helper) {
        try (var power = new Config(true, 100, 0, 0); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            var governor = budget(256, 4096);
            var storage = input(f);
            f.level.captureBlockSnapshots = true;
            try {
                helper.assertValueEqual(storage.receiveEnergy(10, false), 0, "captured world cannot accept speculative FE");
                tick(f, 1, governor);
                f.assertDelivery(32, 0);
            } finally {
                f.level.captureBlockSnapshots = false;
            }
            tick(f, 2, governor);
            f.assertDelivery(0, 0);
            helper.assertValueEqual(storage.getEnergyStored(), 0, "zero configured costs never debit ordinary work");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test", batch = "autoui_one_host_power")
    public static void retainedTurnRechecksPowerAfterSimulationAndNeverChargesAVetoedCommit(GameTestHelper helper) {
        try (var power = new Config(true, 100, 2, 7); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var line = f.owned.active();
            var source = new ItemStackHandler();
            source.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 32));
            var raiseCostOnProbe = new boolean[1];
            var target = new ItemStackHandler() {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (simulate && raiseCostOnProbe[0]) Config.apply(true, 100, 2, 50, 1);
                    return super.insertItem(slot, stack, simulate);
                }
            };
            f.level.setBlockAndUpdate(f.source, Blocks.GOLD_BLOCK.defaultBlockState());
            f.level.setBlockAndUpdate(f.target, Blocks.GOLD_BLOCK.defaultBlockState());
            ITEMS.put(f.source, source);
            ITEMS.put(f.target, target);
            try {
                f.bindItems(line, f.source, f.target);
                var buffer = input(f);
                buffer.receiveEnergy(30, false);
                f.start(line);
                tick(f, 1, budget(0, 4096));
                helper.assertTrue(line.dag.turn != null, "commit budget left a retained turn");
                helper.assertValueEqual(buffer.getEnergyStored(), 28, "retained turn paid only idle");
                raiseCostOnProbe[0] = true;
                tick(f, 2, budget(256, 4096));
                helper.assertValueEqual(source.getStackInSlot(0).getCount(), 32, "reloaded cost vetoes the real extraction");
                helper.assertTrue(target.getStackInSlot(0).isEmpty(), "no real insert was attempted");
                helper.assertValueEqual(buffer.getEnergyStored(), 26, "a vetoed operation charged only the host's idle");
                helper.assertFalse(line.dag.hasFault(), "late power starvation is not a provider fault");
                helper.assertTrue(!line.running && line.desiredRunning, "stale turn cannot report running");
                helper.succeed();
            } finally {
                ITEMS.remove(f.source);
                ITEMS.remove(f.target);
            }
        }
    }

    private static IEnergyStorage input(FactoryControllerGameTests.Fixture f) {
        return f.level.getCapability(Capabilities.EnergyStorage.BLOCK, f.anchor, null);
    }

    private static WorkBudgetGovernor budget(int commits, int maintenance) {
        return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(2048, 256, commits, 4096, maintenance,
                100, 100, 100, 100, 100, 100, 16, 64, 32), () -> 0);
    }

    private static void tick(FactoryControllerGameTests.Fixture f, long tick, WorkBudgetGovernor governor) {
        FactoryScheduler.runTick(f.level.getServer(), tick, governor);
    }

    private static final class Tank implements ChemicalPort {
        private ChemicalStack stack;
        Tank(int amount) { stack = amount == 0 ? ChemicalStack.EMPTY : new ChemicalStack(OXYGEN, amount); }
        @Override public int tanks() { return 1; }
        @Override public ChemicalStack contents(int tank) { return stack; }
        @Override public long capacity(int tank) { return 1000; }
        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            long taken = Math.min(amount, stack.amount());
            var offer = stack.withAmount(taken);
            if (!simulate) stack = stack.withAmount(stack.amount() - taken);
            return offer;
        }
        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            long accepted = Math.min(1000 - stack.amount(), offer.amount());
            if (!simulate) stack = offer.withAmount(stack.amount() + accepted);
            return offer.withAmount(offer.amount() - accepted);
        }
    }

    private static final class Config implements AutoCloseable {
        private final FactoryBalance previous = FactoryBalance.current();

        Config(boolean enabled, int capacity, int idle, int operation) {
            apply(enabled, capacity, idle, operation, 1);
        }

        static void apply(boolean enabled, int capacity, int idle, int operation, int surcharge) {
            FactoryServerConfig.POWER_ENABLED.set(enabled);
            FactoryServerConfig.CAPACITY_FE.set(capacity);
            FactoryServerConfig.IDLE_FE.set(idle);
            FactoryServerConfig.OPERATION_FE.set(operation);
            FactoryServerConfig.UPGRADE_SURCHARGE_FE.set(surcharge);
            FactoryServerConfig.refresh();
        }

        @Override public void close() {
            apply(previous.powerEnabled(), previous.capacityFe(), previous.idleFe(),
                    previous.operationFe(), previous.upgradeSurchargeFe());
        }
    }
}
