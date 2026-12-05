package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.media.IndexedFluidHandler;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.IFluidHandlerItem;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.registries.RegisterEvent;

import java.util.ArrayList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.EXACT_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.DENYLIST;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import static dev.autoui.logistics.dag.ThresholdRule.Mode.*;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.*;
import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class MediaTransportGameTests {
    private static final BlockPos SOURCE = new BlockPos(1, 1, 1), TARGET = new BlockPos(7, 1, 1);
    private static final Map<BlockPos, Ports> DEVICES = new HashMap<>();
    private static final Set<BlockPos> FAILING_ENERGY_PROBES = new HashSet<>();
    private static int legacyPatchEncodes;
    private record LegacyProbe(String label) {
        @Override public int hashCode() { return 0; }
    }
    private static final DataComponentType<LegacyProbe> LEGACY_PROBE = DataComponentType.<LegacyProbe>builder()
            .persistent(Codec.STRING.flatXmap(label -> DataResult.success(new LegacyProbe(label)), probe -> {
                legacyPatchEncodes++;
                return probe.label().equals("unencodable") ? DataResult.error(() -> "Cannot encode this test value")
                        : DataResult.success(probe.label());
            })).build();

    private record Ports(Direction side, IEnergyStorage energy, IFluidHandler fluid, ItemStackHandler items) {
        boolean exposes(Direction requested) { return requested == side || requested == null; }
    }

    @SubscribeEvent
    public static void legacyProbeComponent(RegisterEvent event) {
        event.register(Registries.DATA_COMPONENT_TYPE, ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "legacy_fluid_probe"),
                () -> LEGACY_PROBE);
    }

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            if (FAILING_ENERGY_PROBES.contains(pos)) throw new IllegalStateException("capability query failed");
            var device = DEVICES.get(pos);
            return device != null && device.exposes(side) ? device.energy() : null;
        }, Blocks.IRON_BLOCK);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var device = DEVICES.get(pos);
            return device != null && device.exposes(side) ? device.fluid() : null;
        }, Blocks.IRON_BLOCK);
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var device = DEVICES.get(pos);
            return device != null && device.exposes(side) ? device.items() : null;
        }, Blocks.IRON_BLOCK);
        event.registerItem(Capabilities.FluidHandler.ITEM, (stack, unused) -> {
            var data = stack.get(DataComponents.CUSTOM_DATA);
            return data != null && data.contains("salt") ? new SampleTank(stack, data) : null;
        }, Items.PAPER);
    }

    @GameTest(template = "line_test")
    public static void advancedItemTagRetainsExactStockThroughGatePauseAndBackpressure(GameTestHelper helper) {
        var matching = new ItemStack(Items.OAK_PLANKS, 6);
        matching.set(DataComponents.CUSTOM_DATA, salt("marked"));
        var source = new ItemStackHandler(3);
        source.setStackInSlot(0, matching.copy());
        source.setStackInSlot(1, new ItemStack(Items.BIRCH_PLANKS, 5));
        source.setStackInSlot(2, new ItemStack(Items.COBBLESTONE, 4));
        var reserved = new ItemStackHandler(2);
        reserved.setStackInSlot(0, matching.copyWithCount(64));
        reserved.setStackInSlot(1, new ItemStack(Items.COBBLESTONE, 64));
        var fallback = new ItemStackHandler(3);
        try (var f = new Fixture(helper, null, null, null, null)) {
            var spare = f.source().above(2);
            f.port(f.source(), NORTH, null, null, source);
            f.port(f.target(), SOUTH, null, null, reserved);
            f.port(spare, SOUTH, null, null, fallback);
            f.bind(ITEM);
            f.addPort(spare, SOUTH, ITEM);
            f.policy(ITEM, 0, 2, NORTH, SOUTH, EdgeRole.OVERFLOW, 0, ThresholdRule.NONE);
            var power = f.relay(f.source().above(4), 3, 0);
            f.player.setItemInHand(InteractionHand.MAIN_HAND, matching.copyWithCount(1));
            var selection = new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("#minecraft:planks"));
            applyFilter(f, 0, selection, true);

            f.start();
            for (int i = 0; i < 3; i++) f.cycle();
            helper.assertValueEqual(f.edge(0).state(), "gated", "explicit owner is unpowered");
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 6, "unpowered owner reserves its exact item");
            helper.assertValueEqual(count(fallback), 9, "overflow receives only the mismatched variant and material");

            f.set(power, Blocks.REDSTONE_BLOCK);
            f.cycle();
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 6, "a full exact destination cannot release its stock");
            helper.assertValueEqual(count(fallback), 9, "no exact items leaked under backpressure");

            f.edit(TOGGLE_EDGE, 0, -1);
            reserved.setStackInSlot(0, ItemStack.EMPTY);
            reserved.setStackInSlot(1, ItemStack.EMPTY);
            f.start();
            f.cycle();
            helper.assertValueEqual(source.getStackInSlot(0).getCount(), 6, "paused edge still owns matching items");
            helper.assertTrue(reserved.getStackInSlot(0).isEmpty(), "paused edge cannot extract or deliver");

            f.edit(TOGGLE_EDGE, 0, -1);
            var samePatch = new ItemStack(Items.BIRCH_PLANKS, 3);
            samePatch.set(DataComponents.CUSTOM_DATA, salt("marked"));
            source.setStackInSlot(1, samePatch);
            f.start();
            for (int i = 0; i < 3; i++) f.cycle();
            helper.assertValueEqual(count(source), 0, "re-enabled owner extracts the reserved stock");
            helper.assertTrue(ItemStack.isSameItemSameComponents(matching, reserved.getStackInSlot(0)), "patch is preserved");
            helper.assertTrue(ItemStack.isSameItemSameComponents(samePatch, reserved.getStackInSlot(1)), "same patch on a different tag member");
            helper.assertValueEqual(count(reserved) + count(fallback), 18, "all source items are accounted for");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void advancedExactTagRebindsAgainstDifferentItemDefaults(GameTestHelper helper) {
        var items = BuiltInRegistries.ITEM;
        var tag = TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "advanced_filter_probe"));
        var previous = new HashMap<TagKey<Item>, List<Holder<Item>>>();
        items.getTags().forEach(pair -> previous.put(pair.getFirst(), pair.getSecond().stream().toList()));
        var replacement = new HashMap<>(previous);
        var registries = helper.getLevel().registryAccess();
        var paper = new ItemStack(Items.PAPER);
        var tool = new ItemStack(Items.DIAMOND_PICKAXE);
        var name = net.minecraft.network.chat.Component.literal("Probe");
        paper.set(DataComponents.CUSTOM_NAME, name);
        tool.set(DataComponents.CUSTOM_NAME, name);
        try {
            replacement.put(tag, List.of(Items.PAPER.builtInRegistryHolder()));
            items.bindTags(replacement);
            var filter = EdgeFilter.create(ITEM, new Selection(ALLOWLIST, EXACT_COMPONENTS, List.of("#" + tag.location())),
                    paper.getComponentsPatch(), registries);
            helper.assertTrue(filter.matches(paper) && !filter.matches(tool), "only the initially bound member is selected");

            replacement.put(tag, List.of(Items.DIAMOND_PICKAXE.builtInRegistryHolder()));
            items.bindTags(replacement);
            helper.assertTrue(filter.matches(tool), "new member matches the named patch over a different native default");
            helper.assertFalse(filter.matches(paper), "removed member no longer matches");
            tool.remove(DataComponents.CUSTOM_NAME);
            helper.assertFalse(filter.matches(tool), "a default tool still has no matching patch");
        } finally {
            previous.putIfAbsent(tag, List.of());
            items.bindTags(previous);
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void advancedFluidTagDenylistCanIgnoreOrCompareARealHeldFluidPatch(GameTestHelper helper) {
        var brine = tank(3000, Fluids.WATER, 200);
        brine.getFluid().set(DataComponents.CUSTOM_DATA, salt("brine"));
        var plain = tank(3000, Fluids.WATER, 250);
        var lava = tank(3000, Fluids.LAVA, 350);
        var treated = new FluidTank(4000);
        var reserve = new FluidTank(4000);
        var discard = new FluidTank(4000);
        var fallback = new TankBank(discard, reserve);
        try (var f = new Fixture(helper, null, null, new TankBank(brine, plain, lava), treated)) {
            f.bind(FLUID);
            var spare = f.source().above(3);
            f.port(spare, SOUTH, null, fallback, null);
            f.addPort(spare, SOUTH, FLUID);
            f.policy(FLUID, 0, 2, NORTH, SOUTH, EdgeRole.OVERFLOW, 0, ThresholdRule.NONE);

            var exactDeny = new Selection(DENYLIST, EXACT_COMPONENTS, List.of("#minecraft:water"));
            var sample = new ItemStack(Items.PAPER);
            sample.set(DataComponents.CUSTOM_DATA, salt("brine"));
            f.player.setItemInHand(InteractionHand.MAIN_HAND, sample);
            applyFilter(f, 0, exactDeny, true);
            helper.assertTrue(f.player.getMainHandItem().get(DataComponents.CUSTOM_DATA).equals(salt("brine")),
                    "capture never drains the held sample");
            f.start();
            f.cycle();
            helper.assertValueEqual(treated.getFluidAmount(), 250, "plain water was admitted by the exact denylist");
            helper.assertValueEqual(discard.getFluidAmount(), 200, "excluded brine instead reaches overflow");

            plain.setFluid(new FluidStack(Fluids.WATER, 100));
            brine.setFluid(discard.getFluid().copyWithAmount(160));
            applyFilter(f, 0, new Selection(DENYLIST, IGNORE_COMPONENTS, List.of("#minecraft:water")), false);
            helper.assertFalse(f.line().running || f.line().desiredRunning, "successful edits pause the line");
            f.start();
            f.cycle();
            helper.assertValueEqual(treated.getFluidAmount(), 250, "both water variants are excluded by their real tag");
            for (int i = 0; i < 3; i++) f.cycle();
            helper.assertValueEqual(treated.getFluidAmount(), 250, "lava cannot enter the occupied explicit destination");
            helper.assertValueEqual(lava.getFluidAmount(), 350, "admitted lava is reserved even while its destination refuses it");
            helper.assertValueEqual(discard.getFluidAmount(), 360, "all marked water goes to overflow");
            helper.assertValueEqual(reserve.getFluidAmount(), 100, "all plain water goes to a separate overflow tank");
            helper.assertValueEqual(brine.getFluidAmount() + plain.getFluidAmount() + lava.getFluidAmount()
                    + treated.getFluidAmount() + discard.getFluidAmount() + reserve.getFluidAmount(), 1060, "mB conservation");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void advancedFilterEditsRejectProtectedEndpointsHeldStockAndStaleTopology(GameTestHelper helper) {
        try (var f = new Fixture(helper, null, null, null, null)) {
            f.port(f.source(), NORTH, null, tank(3000, Fluids.WATER, 200), new ItemStackHandler(1));
            f.port(f.target(), SOUTH, null, new FluidTank(3000), new ItemStackHandler(1));
            f.bind(FLUID);
            f.bind(ITEM);
            f.start();
            var snapshot = f.apply(READ, -1, -1);
            var selection = new Selection(ALLOWLIST, IGNORE_COMPONENTS, List.of("#minecraft:water"));
            var request = filterEdit(f.player, snapshot, 0, selection, false);
            f.player.denied = f.target();
            helper.assertValueEqual(DagFilterNetwork.apply(f.player, request).view().diagnostic(), "denied", "protected endpoint veto");
            f.player.denied = null;
            f.line().dag.edge(1).pending = new ItemStack(Items.PAPER);
            helper.assertTrue(f.line().running && f.edge(0).filter().isEmpty(), "refused edits changed neither state nor rule");
            var installed = DagFilterNetwork.apply(f.player, request);
            helper.assertValueEqual(installed.view().diagnostic(), "ok", "independent fluid edge can be edited");
            helper.assertTrue(ItemStack.matches(f.line().dag.edge(1).pending, new ItemStack(Items.PAPER)),
                    "unrelated item remained in its original escrow");
            f.line().dag.edge(1).pending = ItemStack.EMPTY;
            helper.assertTrue(installed.step() != null, "filter edit contributes an undoable step");
            f.start();
            helper.assertValueEqual(DagFilterNetwork.apply(f.player, request).view().diagnostic(), "edit_conflict", "old edge is stale");
            var invalid = new Selection(DENYLIST, IGNORE_COMPONENTS, List.of("#autoui:missing"));
            var invalidEdit = filterEdit(f.player, f.apply(READ, -1, -1), 0, invalid, false);
            helper.assertValueEqual(DagFilterNetwork.apply(f.player, invalidEdit).view().diagnostic(), "filter_invalid", "unknown tag");
            helper.assertTrue(f.line().running && f.edge(0).filter().selection().equals(selection), "invalid draft keeps live ownership");
            var undone = CanvasEditService.apply(f.player, new dev.autoui.logistics.productivity.CanvasEditNetwork.Request(
                    GraphGameTestEdits.token(f.player), UUID.randomUUID(), snapshot.lineId(), installed.view().revision(),
                    new dev.autoui.logistics.productivity.CanvasEditNetwork.Restore(installed.step().before())));
            helper.assertTrue("ok".equals(undone.view().diagnostic()) && f.edge(0).filter().isEmpty(), "undo removes rule");
            var redone = CanvasEditService.apply(f.player, new dev.autoui.logistics.productivity.CanvasEditNetwork.Request(
                    GraphGameTestEdits.token(f.player), UUID.randomUUID(), snapshot.lineId(), undone.view().revision(),
                    new dev.autoui.logistics.productivity.CanvasEditNetwork.Restore(installed.step().after())));
            helper.assertTrue("ok".equals(redone.view().diagnostic()) && f.edge(0).filter().selection().equals(selection),
                    "redo restores full selector configuration through the server checkpoint");
            helper.succeed();
        }
    }

    private static int count(ItemStackHandler items) {
        int count = 0;
        for (int i = 0; i < items.getSlots(); i++) count += items.getStackInSlot(i).getCount();
        return count;
    }

    private static CustomData salt(String name) {
        var data = new CompoundTag();
        data.putString("salt", name);
        return CustomData.of(data);
    }

    private static DagFilterNetwork.Request filterEdit(ServerPlayer actor, DagNetwork.Reply snapshot, int edge,
                                                       Selection selection, boolean capture) {
        var target = snapshot.edges().stream().filter(value -> value.id() == edge).findFirst().orElseThrow();
        return new DagFilterNetwork.Request(GraphGameTestEdits.token(actor), UUID.randomUUID(), snapshot.lineId(), edge, target.type(),
                snapshot.revision(), selection, capture);
    }

    private static void applyFilter(Fixture fixture, int edge, Selection selection, boolean capture) {
        var request = filterEdit(fixture.player, fixture.apply(READ, -1, -1), edge, selection, capture);
        fixture.helper.assertValueEqual(DagFilterNetwork.apply(fixture.player, request).view().diagnostic(), "ok", "filter edit");
    }

    @GameTest(template = "line_test")
    public static void failedEnergyProbeCannotHideGraphOrBlockHealthyFluid(GameTestHelper helper) {
        var bad = new EnergyStorage(10000) {
            @Override public int getEnergyStored() { throw new IllegalStateException("device is restarting"); }
        };
        var sourceFluid = tank(3000, Fluids.WATER, 2000);
        var targetFluid = new FluidTank(3000);
        try (var fixture = new Fixture(helper, bad, new EnergyStorage(10000), sourceFluid, targetFluid)) {
            fixture.bind(ENERGY);
            var initial = fixture.snapshot();
            helper.assertTrue(initial.runnable(), "readiness need not read the provider's storage total");
            fixture.bind(FLUID);
            FAILING_ENERGY_PROBES.add(fixture.source());
            fixture.level().invalidateCapabilities(fixture.source());
            var partial = fixture.snapshot();
            helper.assertValueEqual(partial.lineId(), fixture.line().id, "graph snapshot delivered");
            helper.assertValueEqual(partial.edges().stream().map(EdgeView::type).toList(), List.of(ENERGY, FLUID),
                    "failing capability provider cannot drop a healthy sibling or its world bindings");
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "unavailable", "provider exception is local to its edge");
            helper.assertValueEqual(targetFluid.getFluidAmount(), 2000, "healthy fluid edge transfers");
            helper.assertValueEqual(sourceFluid.getFluidAmount(), 0, "healthy transfer is conserved");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void recoveredLiquidWinsBeforeFreshTopUpAndLeavesHalfATankFree(GameTestHelper helper) {
        var fresh = tank(4000, Fluids.WATER, 3000);
        var buffer = tank(2000, Fluids.WATER, 430);
        var recovered = tank(2000, Fluids.WATER, 540);
        try (var f = new Fixture(helper, null, null, fresh, buffer)) {
            var returnPos = f.source().above(2);
            f.port(returnPos, SOUTH, null, recovered, null);
            f.addPort(f.source(), NORTH, FLUID);
            f.addPort(f.target(), SOUTH, FLUID);
            f.addPort(returnPos, SOUTH, FLUID);
            // Give fresh stock the lower ID and the highest within-role priority.
            f.policy(FLUID, 0, 1, NORTH, SOUTH, EdgeRole.NORMAL, 3, new ThresholdRule(TARGET_BELOW, PERCENT, 50));
            f.policy(FLUID, 2, 1, SOUTH, SOUTH, EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
            f.start();
            f.cycle();
            helper.assertValueEqual(recovered.getFluidAmount(), 0, "return flow spends its budget first");
            helper.assertValueEqual(fresh.getFluidAmount(), 2970, "only the remaining 30 mB come from fresh stock");
            helper.assertValueEqual(buffer.getFluidAmount(), 1000, "top-up stops at half capacity");
            f.cycle();
            helper.assertValueEqual(f.edge(0).state(), "threshold_met", "threshold is an idle condition");
            helper.assertTrue(f.line().running && buffer.getFluidAmount() == 1000, "headroom survives another turn");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void excessAboveEightyPercentUsesOverflowAfterNormalDemand(GameTestHelper helper) {
        var source = tank(4000, Fluids.WATER, 3900);
        var downstream = tank(2000, Fluids.WATER, 1800);
        var waste = new FluidTank(4000);
        try (var f = new Fixture(helper, null, null, source, downstream)) {
            var wastePos = f.source().above(2);
            f.port(wastePos, SOUTH, null, waste, null);
            f.addPort(f.source(), NORTH, FLUID);
            f.addPort(f.target(), SOUTH, FLUID);
            f.addPort(wastePos, SOUTH, FLUID);
            f.policy(FLUID, 0, 2, NORTH, SOUTH, EdgeRole.OVERFLOW, 3, new ThresholdRule(SOURCE_ABOVE, PERCENT, 80));
            f.policy(FLUID, 0, 1, NORTH, SOUTH, EdgeRole.NORMAL, 0, ThresholdRule.NONE);
            f.start();
            f.cycle();
            helper.assertValueEqual(downstream.getFluidAmount(), 2000, "normal sink receives its 200 mB first");
            helper.assertValueEqual(waste.getFluidAmount(), 500, "only the remaining excess goes to waste");
            helper.assertValueEqual(source.getFluidAmount(), 3200, "80% reserve remains");
            f.cycle();
            helper.assertValueEqual(f.edge(0).state(), "threshold_met", "overflow is idle at the reserve");
            helper.assertValueEqual(waste.getFluidAmount(), 500, "no further waste without new byproduct");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void energyThresholdClipsRealCapabilityTransferAtBothEnds(GameTestHelper helper) {
        var source = new EnergyStorage(10001, 10001, 10001, 8500);
        var target = new EnergyStorage(20001, 20001, 20001, 9500);
        try (var f = new Fixture(helper, source, target, null, null)) {
            f.addPort(f.source(), NORTH, ENERGY);
            f.addPort(f.target(), SOUTH, ENERGY);
            f.policy(ENERGY, 0, 1, NORTH, SOUTH, EdgeRole.OVERFLOW, 0, new ThresholdRule(SOURCE_ABOVE, PERCENT, 80));
            f.start();
            f.cycle();
            helper.assertValueEqual(source.getEnergyStored(), 8001, "fractional FE reserve rounds up");
            var change = new Request(f.line().id, SET_POLICY, 0, -1, ITEM, -1, -1, EdgeRole.NORMAL, 2,
                    new ThresholdRule(TARGET_BELOW, PERCENT, 50));
            helper.assertValueEqual(GraphGameTestEdits.apply(f.player, change).diagnostic(), "ok", "edit running policy");
            f.start();
            f.cycle();
            helper.assertValueEqual(target.getEnergyStored(), 10000, "fractional FE upper bound rounds down");
            helper.assertValueEqual(target.getEnergyStored() + source.getEnergyStored(), 18000, "both turns conserve energy");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void savedV12WorldBindingsAndFiltersReloadPausedWithoutObservations(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, battery(5000), new EnergyStorage(10000),
                tank(4000, Fluids.WATER, 2000), new FluidTank(4000))) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.sample(1, new ItemStack(Items.WATER_BUCKET));
            fixture.start();
            fixture.cycle();

            var registries = helper.getLevel().registryAccess();
            var tag = fixture.data.save(new CompoundTag(), registries);
            helper.assertValueEqual(tag.getInt("version"), 12, "saved port graph uses v12");
            var loaded = LiveLineData.load(tag, registries).find(fixture.hostId);
            helper.assertValueEqual(loaded.dag.graph, fixture.line().dag.graph, "both ports and the exact filter persisted");
            helper.assertValueEqual(loaded.dag.devices, fixture.line().dag.devices, "world positions, block identity and faces persisted");
            helper.assertTrue(loaded.dag.graph.edges().getLast().allow().getFirst().matches("minecraft:water#[0-9a-f]{64}"),
                    "the held variant is represented by a stable component fingerprint");
            helper.assertFalse(loaded.running || loaded.desiredRunning, "a non-resuming graph reloads paused");
            helper.assertTrue(loaded.dag.transit.isEmpty(), "transient movement is not reloaded");
            helper.assertValueEqual(loaded.timingSnapshot().samples(), 0L, "profiler history is not persisted");
            tag.putInt("version", 6);
            helper.assertTrue(LiveLineData.load(tag, registries).find(fixture.hostId) == null, "reject the old sidecar table");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void typedV28RoundTripRejectsMalformedAndStaleWrites(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, battery(5000), new EnergyStorage(10000),
                tank(4000, Fluids.WATER, 2000), new FluidTank(4000))) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.sample(1, new ItemStack(Items.WATER_BUCKET));
            fixture.start();
            fixture.cycle();
            var line = fixture.line();
            var request = new Request(line.id, ADD_EDGE, 0, 1, FLUID, 0, 1);
            var reply = GraphGameTestEdits.apply(fixture.player, new Request(line.id, READ, -1, -1));
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level().registryAccess());
            try {
                var graph = ControllerAccess.activeGraph(fixture.player);
                var snapshot = fixture.snapshot().withHost(new LiveLineNetwork.HostView(GraphGameTestEdits.token(fixture.player),
                        fixture.anchor, FactoryController.BLOCK.get().getName().getString(), graph.role()));
                LiveLineNetwork.Snapshot.CODEC.encode(buf, snapshot);
                helper.assertValueEqual(LiveLineNetwork.Snapshot.CODEC.decode(buf), snapshot, "v28 host and snapshot roundtrip");
                helper.assertValueEqual(buf.readableBytes(), 0, "snapshot consumed exactly");
                buf.clear();
                DagNetwork.Reply.CODEC.encode(buf, reply);
                helper.assertValueEqual(DagNetwork.Reply.CODEC.decode(buf), reply, "reply roundtrip retains medium and ports");
                buf.clear();
                Request.CODEC.encode(buf, request);
                helper.assertValueEqual(Request.CODEC.decode(buf), request, "typed edge request roundtrip");
                helper.assertValueEqual(buf.readableBytes(), 0, "request consumed exactly");
                buf.readerIndex(0);
                buf.readUtf(); // Skip line ID, operation, source node, target node, media and source face.
                for (int i = 0; i < 5; i++) buf.readVarInt();
                buf.setByte(buf.readerIndex(), 6);
                buf.readerIndex(0);
                assertInvalidRequest(helper, buf);
                buf.clear();
                buf.writeUtf(line.id).writeVarInt(99).writeVarInt(0).writeVarInt(1)
                        .writeVarInt(FLUID.ordinal()).writeVarInt(0).writeVarInt(1);
                assertInvalidRequest(helper, buf);
                buf.clear();
                buf.writeUtf("x".repeat(25)).writeEnum(ADD_EDGE).writeVarInt(0).writeVarInt(1)
                        .writeEnum(FLUID).writeVarInt(0).writeVarInt(1);
                assertInvalidRequest(helper, buf);
            } finally {
                buf.release();
            }
            fixture.createLine();
            helper.assertValueEqual(GraphGameTestEdits.apply(fixture.player, request).diagnostic(), "stale", "old line cannot edit new line");
            helper.assertTrue(fixture.line().dag.graph.edges().isEmpty() && line.running, "neither graph changed");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void energyConservesAndReportsFullOrClosedPorts(GameTestHelper helper) {
        var from = battery(9000);
        var to = new EnergyStorage(4096);
        try (var fixture = new Fixture(helper, from, to, null, null)) {
            fixture.bind(ENERGY);
            helper.assertValueEqual(fixture.connect(ENERGY, 0, 0, NORTH, NORTH), "cycle", "cannot link one world node to itself");
            var outside = fixture.anchor.above(17);
            fixture.port(outside, SOUTH, new EnergyStorage(100), null, null);
            helper.assertValueEqual(fixture.add(fixture.player, outside, SOUTH, ENERGY), "denied",
                    "a loaded device outside the controller cube cannot be added");
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(from.getEnergyStored(), 4904, "only the receiver's capacity was extracted");
            helper.assertValueEqual(to.getEnergyStored(), 4096, "the receiver's capacity was filled");
            helper.assertValueEqual(fixture.edge(0).moved(), 4096, "actual delivery is visible on the edge");
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "blocked", "full target");
            helper.assertValueEqual(from.getEnergyStored(), 4904, "simulated blocked write never extracts");
            var overview = fixture.owned().overview(fixture.level().getGameTime()).getFirst();
            helper.assertTrue(overview.running() && overview.hasFault(), "running energy fault reaches overview");
            fixture.port(fixture.target(), NORTH, to, null, null);
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "denied", "unsided storage cannot override the closed face");
            helper.assertValueEqual(fixture.snapshot().blockedNode(), 1, "closed target is located");
            helper.assertValueEqual(from.getEnergyStored(), 4904, "closed face left source unchanged");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void shortEnergyWriteStopsWholeGraphAndPersistsLossWithoutResuming(GameTestHelper helper) {
        var from = new EnergyStorage(50_000, 0, 50_000, 40_000);
        var to = new EnergyStorage(50_000) {
            @Override public int receiveEnergy(int amount, boolean simulate) {
                return super.receiveEnergy(simulate ? amount : Math.min(amount, 100), simulate);
            }
        };
        var fluid = new FluidTank(4000);
        try (var fixture = new Fixture(helper, from, to, tank(4000, Fluids.WATER, 3000), fluid)) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.enableResume();
            fixture.start();
            var damaged = fixture.line();
            fixture.createLine();
            fixture.cycle();
            fixture.cycle();
            helper.assertValueEqual(from.getEnergyStored(), 7232, "only one full allowance was drained before shutdown");
            helper.assertValueEqual(to.getEnergyStored(), 100, "only actual delivery is credited");
            helper.assertValueEqual(damaged.dag.edge(0).moved, 100, "last delivery survives shutdown");
            helper.assertValueEqual(damaged.dag.edge(0).lost, 32_668, "all unrecoverable FE was recorded");
            helper.assertValueEqual(fluid.getFluidAmount(), 0, "later healthy edge did not dispatch in the same turn");
            helper.assertFalse(damaged.running || damaged.desiredRunning, "damage cancels the whole graph intent");
            var overview = fixture.owned().overview(fixture.level().getGameTime()).getFirst();
            helper.assertTrue(overview.hasFault() && !overview.running(), "stopped background line still reports damage");

            var restored = fixture.reload();
            var storage = fixture.level().getDataStorage();
            storage.set(LiveLineData.FILE_ID, restored);
            LiveLineData.get(fixture.level());
            try {
                var owned = restored.findController(fixture.hostId);
                helper.assertTrue(ControllerAccess.selectLine(fixture.player, damaged.id), "select the damaged saved line");
                FactoryScheduler.runInterval(fixture.level().getServer());
                var line = owned.byId(damaged.id);
                var snapshot = DagLineView.snapshot(fixture.player, owned);
                helper.assertTrue(line.autoResume && !line.running && !line.desiredRunning, "loss prevents offline auto-resume");
                helper.assertValueEqual(snapshot.blockingReason(), BlockingReason.EDGE_FAULT, "manual start also fails closed");
                helper.assertValueEqual(snapshot.blockedEdge(), 0, "loss identifies its edge");
                helper.assertValueEqual(line.dag.edge(0).lost, 32_668, "loss quantity survives saved data");
                helper.assertValueEqual(from.getEnergyStored(), 7232, "the stopped drain was not retried after reload");
                helper.assertValueEqual(to.getEnergyStored(), 100, "no additional write occurred after reload");
                helper.assertValueEqual(fluid.getFluidAmount(), 0, "other media remains stopped after reload");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
                LiveLineData.get(fixture.level());
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void realFluidDistinguishesFilterFromDestinationBackpressure(GameTestHelper helper) {
        var from = tank(8000, Fluids.WATER, 4000);
        try (var fixture = new Fixture(helper, null, null, from, new FluidTank(1000, s -> s.is(Fluids.LAVA)))) {
            fixture.bind(FLUID);
            fixture.sample(0, new ItemStack(Items.LAVA_BUCKET));
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "empty", "the source has no fluid owned by this edge");
            helper.assertValueEqual(fixture.apply(READ, -1, -1).xray().get(0).state(), EdgeDiagnostic.State.STARVED,
                    "a source-side filter does not diagnose pressure on the target");
            helper.assertTrue(fixture.player.getMainHandItem().is(Items.LAVA_BUCKET), "sampling does not empty held item");
            helper.assertValueEqual(from.getFluidAmount(), 4000, "filter never drains source water");
            fixture.edit(CLEAR_FILTER, 0, -1);
            fixture.sample(0, new ItemStack(Items.WATER_BUCKET));
            helper.assertFalse(fixture.line().running, "editing a filter pauses the graph");
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "rejected", "empty tank rejects this variant");
            helper.assertValueEqual(fixture.apply(READ, -1, -1).xray().get(0).state(), EdgeDiagnostic.State.BACKPRESSURED,
                    "the same route now has a real target refusal");
            fixture.port(fixture.target(), SOUTH, null, tank(2000, Fluids.LAVA, 500), null);
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "blocked", "occupied tank refuses incompatible fluid");
            var target = new FluidTank(1000);
            fixture.port(fixture.target(), SOUTH, null, target, null);
            fixture.cycle();
            helper.assertValueEqual(from.getFluidAmount(), 3000, "1000 mB extracted");
            helper.assertValueEqual(target.getFluidAmount(), 1000, "1000 mB delivered");
            helper.assertTrue(target.getFluid().is(Fluids.WATER), "actual variant is preserved");
            helper.assertValueEqual(fixture.edge(0).moved(), 1000, "only measured delivery is credited");
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "blocked", "full tank is not rejected");
            helper.assertValueEqual(fixture.edge(0).moved(), 0, "blocked edge does not report motion");
            fixture.edit(CLEAR_FILTER, 0, -1);
            helper.assertTrue(fixture.edge(0).allow().isEmpty() && fixture.edge(0).moved() == 0, "clear resets old observations");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fluidCursorContinuesPastTheBoundedWindowAndResetsOnEdit(GameTestHelper helper) {
        var source = new TailTank(70, 67);
        var target = new FluidTank(8000);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(source.reads, 64, "one transfer scans one window");
            helper.assertValueEqual(target.getFluidAmount(), 0, "tail tank is not in the first window");
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 3000, "next attempt reaches the tail tank");
            helper.assertTrue(source.tank.isEmpty(), "first tail delivery accounts for the whole batch");
            source.tank.setFluid(new FluidStack(Fluids.WATER, 3000));
            fixture.sample(0, new ItemStack(Items.WATER_BUCKET));
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 3000, "filter edit restarts the scan at zero");
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 6000, "second window can be reached again");
            helper.assertTrue(source.tank.isEmpty(), "second tail delivery accounts for the new batch");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fluidDiagnosticsDoNotDoubleReadAFullTransferWindow(GameTestHelper helper) {
        var source = new TailTank(64, 63);
        var target = new FluidTank(4000);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            fixture.start();
            fixture.cycle();
            fixture.snapshot();
            helper.assertValueEqual(target.getFluidAmount(), 3000, "last tank still transfers");
            helper.assertTrue(source.tank.isEmpty(), "last tank's stock is conserved");
            helper.assertValueEqual(source.reads, 64, "diagnostics do not extend the source query budget");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void indexedFluidTransferReachesTheLastOf4096TanksOnBothSides(GameTestHelper helper) {
        var source = new TailTank(4096, 4095);
        var target = new TailTank(4096, 4095);
        target.tank.setFluid(FluidStack.EMPTY);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            fixture.start();
            for (int turn = 0; turn < 130 && target.tank.isEmpty(); turn++) {
                int sourceReads = source.reads, targetReads = target.reads, targetFills = target.fills;
                fixture.cycle();
                helper.assertTrue(source.reads - sourceReads <= 64, "source window has a fixed read bound");
                helper.assertTrue(target.reads - targetReads <= 64, "refusal diagnostics have a fixed read bound");
                helper.assertTrue(target.fills - targetFills <= 65, "all simulations share one receiver window");
            }
            helper.assertValueEqual(source.tank.getFluidAmount(), 0, "only the selected last source tank was drained");
            helper.assertValueEqual(target.tank.getFluidAmount(), 3000, "only the selected last target tank was filled");
            helper.assertValueEqual(fixture.edge(0).moved(), 3000, "actual delivery is credited");

            for (int round = 1; round <= 128; round++) {
                fixture.cycle();
                helper.assertValueEqual(fixture.line().dag.edge(0).state, round % 64 == 0 ? "empty" : "waiting",
                        "only the last window of a 4096-tank sweep proves starvation");
                helper.assertValueEqual(fixture.line().dag.backoffMultiplier(0), round == 128 ? 2 : 1,
                        "starvation can defer after repeated complete sweeps");
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void anIncompleteFeedbackSweepReservesOnlyItsSharedReceiver(GameTestHelper helper) {
        var source = new TailTank(65, 64);
        source.tank.setFluid(new FluidStack(Fluids.WATER, 600));
        var target = new FluidTank(1000);
        var normal = tank(2000, Fluids.WATER, 1500);
        var unrelatedSource = tank(1000, Fluids.WATER, 100);
        var unrelatedTarget = new FluidTank(1000);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.addPort(fixture.source(), NORTH, FLUID);
            fixture.addPort(fixture.target(), SOUTH, FLUID);
            for (var pos : List.of(fixture.source().above(2), fixture.source().above(3), fixture.target().above(3))) {
                var port = pos.equals(fixture.source().above(2)) ? normal
                        : pos.equals(fixture.source().above(3)) ? unrelatedSource : unrelatedTarget;
                fixture.port(pos, NORTH, null, port, null);
                fixture.addPort(pos, NORTH, FLUID);
            }
            fixture.policy(FLUID, 0, 1, NORTH, SOUTH, EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
            helper.assertValueEqual(fixture.connect(FLUID, 2, 1, NORTH, SOUTH), "ok", "bind competing normal delivery");
            helper.assertValueEqual(fixture.connect(FLUID, 3, 4, NORTH, NORTH), "ok", "bind an independent fluid edge");
            fixture.start();

            fixture.cycle();
            helper.assertValueEqual(source.reads, 64, "the first attempt visits exactly one source window");
            helper.assertValueEqual(target.getFluidAmount(), 0, "lower priority must not consume unobserved headroom");
            helper.assertValueEqual(unrelatedTarget.getFluidAmount(), 100, "unrelated fluid moves in the same round");
            helper.assertValueEqual(fixture.line().dag.backoffMultiplier(0), 1, "feedback scan stays awake");

            fixture.cycle();
            helper.assertValueEqual(fixture.line().dag.edge(0).moved, 600, "feedback receives first after finding the tail");
            int normalMoved = fixture.line().dag.edge(1).moved;
            helper.assertTrue(normalMoved > 0 && normalMoved <= 400, "normal edge can use the remaining budget");
            helper.assertValueEqual(target.getFluidAmount(), 600 + normalMoved, "the two deliveries are conserved");

            target.setFluid(FluidStack.EMPTY);
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 0, "an empty prefix still leaves the feedback tail unknown");
            fixture.cycle();
            helper.assertValueEqual(fixture.line().dag.edge(0).state, "empty", "the last source tank proves starvation");
            helper.assertTrue(fixture.line().dag.edge(1).moved > 0, "a completed empty sweep releases the competitor");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void aRejectingArrayMemberDoesNotHideTheUnobservedFluidTail(GameTestHelper helper) {
        var source = new TailTank(257, 256);
        var reject = tank(1000, Fluids.LAVA, 1000);
        var target = new FluidTank(1000, stack -> stack.is(Fluids.WATER));
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            var extra = fixture.source().above(2);
            fixture.port(extra, NORTH, null, reject, null);
            fixture.player.aim(extra, NORTH);
            fixture.edit(ADD_MEMBER, 0, -1);
            fixture.start();

            for (int turn = 0; turn < 4; turn++) {
                fixture.cycle();
                helper.assertValueEqual(fixture.line().dag.edge(0).state, "waiting", "the rejecting member is not whole-array proof");
                helper.assertValueEqual(fixture.line().dag.backoffMultiplier(0), 1, "the array stays at base cadence");
            }
            fixture.cycle();
            var observation = fixture.line().dag.edge(0);
            helper.assertValueEqual(observation.moved, 1000, "tail delivery keeps the full turn budget");
            helper.assertValueEqual(EdgeTelemetry.classify(observation.state, observation.moved, false),
                    EdgeDiagnostic.State.FLOWING, "positive delivery is observed");
            helper.assertValueEqual(target.getFluidAmount(), 1000, "only the accepted member delivered");
            helper.assertValueEqual(reject.getFluidAmount(), 1000, "rejection did not drain the other member");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void indexedFluidProbeFailureIsLocalAndNeverCommits(GameTestHelper helper) {
        var source = new TailTank(4096, 0);
        var failed = new TailTank(4096, 0);
        failed.tank.setFluid(FluidStack.EMPTY);
        failed.rejectProbe = true;
        var energy = new EnergyStorage(10000);
        try (var fixture = new Fixture(helper, battery(9000), energy, source, failed)) {
            fixture.bind(FLUID);
            fixture.bind(ENERGY);
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "unavailable", "broken simulation stays a local fault");
            helper.assertValueEqual(fixture.line().dag.memberStatus(1, 0), "fault", "fault is on the throwing receiver");
            helper.assertValueEqual(fixture.line().dag.memberStatus(0, 0), "healthy", "source was not faulted");
            helper.assertValueEqual(failed.fills, 1, "no other tank was attempted after the exception");
            helper.assertValueEqual(source.tank.getFluidAmount(), 3000, "simulation failure never drains the source");
            helper.assertTrue(failed.tank.isEmpty(), "simulation never delivers fluid");
            helper.assertValueEqual(energy.getEnergyStored(), 9000, "healthy sibling continues in the same turn");
            helper.assertTrue(fixture.line().running, "a read-only failure is not a loss");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void eightMixedLineTurnsRotateByControllerWithoutMultiplyingBudgets(GameTestHelper helper) {
        var from = new EnergyStorage(200000, 200000, 200000, 200000);
        var to = new EnergyStorage(200000);
        try (var budgets = GameTestBudgets.limit(helper, Map.of(ITEM, 8, ENERGY, 4096));
             var fixture = new Fixture(helper, from, to, null, null)) {
            var input = new ItemStackHandler(4);
            input.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            input.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 64));
            var output = new ItemStackHandler(4);
            fixture.port(fixture.source(), NORTH, from, null, input);
            fixture.port(fixture.target(), SOUTH, to, null, output);
            LiveLineData.Line last = fixture.bindMixedAndStart(fixture.player);
            for (int i = 0; i < 8; i++) {
                var actor = new MediaPlayer(fixture.level());
                fixture.placeHost(actor, fixture.anchor.east(i + 1));
                last = fixture.bindMixedAndStart(actor);
            }
            fixture.createLine();
            var extra = fixture.bindMixedAndStart(fixture.player);

            FactoryScheduler.runInterval(fixture.level().getServer());
            helper.assertValueEqual(to.getEnergyStored(), 8 * 4096, "eight shared turns across all controllers");
            helper.assertValueEqual(output.getStackInSlot(0).getCount(), 64, "FE transport did not consume the item budget");
            helper.assertValueEqual(input.getStackInSlot(1).getCount(), 64, "deferred controllers still have a full item batch");
            helper.assertTrue(extra.dag.transit.isEmpty() && last.dag.transit.isEmpty(), "ninth controller and extra line were deferred");
            FactoryScheduler.runInterval(fixture.level().getServer());
            helper.assertValueEqual(extra.dag.transit.get(1).moved, 4096, "deferred second line received a turn");
            helper.assertValueEqual(last.dag.transit.get(1).moved, 4096, "last controller received a turn");
            helper.assertValueEqual(to.getEnergyStored(), 16 * 4096, "the second cycle respected the same cap");
            helper.assertValueEqual(output.getStackInSlot(1).getCount(), 64, "both cycles delivered eight items per line");
            helper.assertTrue(input.getStackInSlot(0).isEmpty() && input.getStackInSlot(1).isEmpty(), "both item batches are conserved");
            helper.assertValueEqual(from.getEnergyStored() + to.getEnergyStored(), 200_000, "both cycles conserve FE");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void permissionAndLifecycleChangesRevokeMediaAccessWithoutLoadingChunks(GameTestHelper helper) {
        var from = battery(15000);
        var level = helper.getLevel();
        var source = new BlockPos(19_000_001, 100, 19_000_001);
        level.getChunk(source);
        try (var fixture = new Fixture(helper, from, new EnergyStorage(20000), null, null, source, source.east(6))) {
            var unloaded = source.east(15);
            helper.assertFalse(fixture.level().hasChunkAt(unloaded), "endpoint starts unloaded");
            helper.assertValueEqual(fixture.add(fixture.player, unloaded, NORTH, ENERGY), "unavailable", "reject an unloaded edit");
            fixture.bind(ENERGY);
            fixture.start();
            fixture.player.denied = fixture.target();
            DagDispatch.run(ControllerAccess.writableGraph(fixture.player).scope(), fixture.data, fixture.line());
            helper.assertValueEqual(fixture.edge(0).state(), "denied", "mayInteract is mandatory");
            helper.assertValueEqual(from.getEnergyStored(), 15000, "denied target never consumes energy");
            fixture.player.denied = null;
            var first = fixture.line();
            fixture.createLine();
            fixture.bind(ENERGY);
            fixture.start();
            helper.assertFalse(fixture.snapshot().selection().canDelete(), "running media-only graph cannot be deleted");
            fixture.player.spectator = true;
            helper.assertValueEqual(fixture.apply(TOGGLE_LINE, -1, -1).diagnostic(), "denied", "unprivileged write refused");
            helper.assertTrue(first.running && fixture.line().running, "revoked actor authority does not stop either graph");
            fixture.player.spectator = false;
            fixture.open();
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(fixture.player));
            fixture.assertClosedAndRunning("logout");
            fixture.open();
            var respawned = new MediaPlayer(level, fixture.player.getGameProfile());
            NeoForge.EVENT_BUS.post(new PlayerEvent.Clone(respawned, fixture.player, true));
            fixture.assertClosedAndRunning("death");
            helper.assertValueEqual(fixture.line().dag.devices.size(), 2, "death preserves both bindings");
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerRespawnEvent(respawned, false));
            helper.assertTrue(ControllerAccess.activeGraph(respawned).scope() == null && fixture.line().running,
                    "the new actor has no console and the factory continues");
            fixture.open();
            var nether = fixture.level().getServer().getLevel(Level.NETHER);
            fixture.player.setServerLevel(nether);
            try {
                NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerChangedDimensionEvent(fixture.player, level.dimension(), Level.NETHER));
                fixture.assertClosedAndRunning("dimension change");
            } finally {
                fixture.player.setServerLevel(level);
            }
            fixture.open();

            var binding = new DagLineState.Device(unloaded, ResourceLocation.withDefaultNamespace("iron_block"), NORTH, NORTH);
            var other = new DagLineState.Device(unloaded.east(), binding.block(), SOUTH, SOUTH);
            LiveLineService.replaceGraph(fixture.data, fixture.line(), new DagLineState(first.dag.graph, Map.of(0, binding, 1, other)));
            var snapshot = fixture.snapshot();
            helper.assertValueEqual(snapshot.blockingReason(), BlockingReason.UNLOADED, "saved unloaded source cannot start");
            helper.assertValueEqual(snapshot.blockedNode(), 0, "unloaded source is located");
            fixture.cycle();
            helper.assertFalse(fixture.level().hasChunkAt(unloaded), "neither edit, probe nor scheduling loaded the chunk");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void oneGraphDirectsExactWaterLavaAndFallbackAlongsideItemsAndEnergy(GameTestHelper helper) {
        var salt = new CompoundTag();
        salt.putString("salt", "brine");
        salt.putInt("strength", 2);
        var sample = new ItemStack(Items.PAPER);
        sample.set(DataComponents.CUSTOM_DATA, CustomData.of(salt));
        var saltReversed = new CompoundTag();
        saltReversed.putInt("strength", 2);
        saltReversed.putString("salt", "brine");
        var brine = tank(4000, Fluids.WATER, 2000);
        brine.getFluid().set(DataComponents.CUSTOM_DATA, CustomData.of(saltReversed));
        var lava = tank(4000, Fluids.LAVA, 2000);
        var plain = tank(4000, Fluids.WATER, 2000);
        var from = new TankBank(brine, lava, plain);
        var brineOut = new FluidTank(4000);
        var lavaOut = new FluidTank(4000);
        var fallback = new FluidTank(4000);
        var battery = battery(9000);
        var energy = new EnergyStorage(10000);
        var itemSource = new ItemStackHandler(1);
        var itemTarget = new ItemStackHandler(1);
        itemSource.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 20));
        try (var budgets = GameTestBudgets.limit(helper, FLUID, 1000);
             var fixture = new Fixture(helper, battery, energy, from, brineOut)) {
            fixture.port(fixture.source(), NORTH, battery, from, itemSource);
            fixture.port(fixture.target(), SOUTH, energy, brineOut, itemTarget);
            fixture.bind(FLUID);
            fixture.sample(0, sample);
            helper.assertValueEqual(fixture.player.getMainHandItem().get(DataComponents.CUSTOM_DATA), CustomData.of(salt),
                    "sampling preserves the held item's full components");
            fixture.bind(ITEM);
            fixture.bind(ENERGY);
            fixture.branch(FLUID, fixture.target().above(2), 2, null, lavaOut);
            fixture.sample(3, new ItemStack(Items.LAVA_BUCKET));
            fixture.branch(FLUID, fixture.target().above(3), 3, null, fallback);
            fixture.start();
            fixture.cycle();

            helper.assertValueEqual(brine.getFluidAmount(), 1667, "shared 1000 mB budget, first leg");
            helper.assertValueEqual(lava.getFluidAmount(), 1667, "shared 1000 mB budget, second leg");
            helper.assertValueEqual(plain.getFluidAmount(), 1666, "fallback gets only unmatched plain water");
            helper.assertTrue(FluidStack.isSameFluidSameComponents(brineOut.getFluid(), brine.getFluid()), "exact components arrive");
            helper.assertTrue(lavaOut.getFluid().is(Fluids.LAVA), "lava never enters either water destination");
            helper.assertTrue(fallback.getFluid().is(Fluids.WATER) && fallback.getFluid().isComponentsPatchEmpty(),
                    "the fallback never takes the component-filtered water");
            helper.assertValueEqual(brineOut.getFluidAmount(), 333, "component-filtered delivery is conserved");
            helper.assertValueEqual(lavaOut.getFluidAmount(), 333, "lava delivery is conserved");
            helper.assertValueEqual(fallback.getFluidAmount(), 334, "fallback delivery is conserved");
            helper.assertValueEqual(itemTarget.getStackInSlot(0).getCount(), 20, "item delivery runs in the same turn");
            helper.assertTrue(itemSource.getStackInSlot(0).isEmpty(), "all seeded items are accounted for");
            helper.assertValueEqual(energy.getEnergyStored(), 9000, "energy runs in the same turn");
            helper.assertValueEqual(battery.getEnergyStored(), 0, "all seeded FE is accounted for");
            helper.assertValueEqual(fixture.line().timingSnapshot().samples(), 1L, "all media share one timing sample");
            helper.assertValueEqual(fixture.snapshot().rates().outputPerMin(), 20.0, "item throughput never sums mB or FE");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void legacyFluidSelectorSkipsTheCodecForUnrelatedIds(GameTestHelper helper) {
        var source = tank(8000, Fluids.LAVA, 100);
        var reserved = new FluidTank(8000);
        var fallback = new FluidTank(8000);
        try (var f = new Fixture(helper, null, null, source, reserved)) {
            source.getFluid().set(LEGACY_PROBE, new LegacyProbe("probe"));
            installLegacyWaterFilter(f, fallback, source.getFluid().get(LEGACY_PROBE));
            legacyPatchEncodes = 0;
            f.start();
            f.cycle();
            helper.assertValueEqual(fallback.getFluidAmount(), 100, "lava reaches the fallback");
            helper.assertValueEqual(reserved.getFluidAmount(), 0, "the same patch cannot make lava selected as water");
            helper.assertValueEqual(legacyPatchEncodes, 0, "the water selector never serializes lava's patch");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void legacyFluidCachesEqualPatchesAndRechecksChangesBeforeRouting(GameTestHelper helper) {
        var source = tank(36_000, Fluids.WATER, 36_000);
        var reserved = new FluidTank(20_000);
        var fallback = new FluidTank(20_000);
        var f = new Fixture(helper, null, null, source, reserved);
        // Exercise the cache's world clock independently of the server's global line quota.
        Runnable dispatch = () -> DagDispatch.run(ControllerAccess.writableGraph(f.player).scope(), f.data, f.line());
        try {
            var accepted = new LegacyProbe("selected");
            var other = new LegacyProbe("other");
            source.getFluid().set(LEGACY_PROBE, accepted);
            installLegacyWaterFilter(f, fallback, accepted);
            legacyPatchEncodes = 0;
            f.start();
            dispatch.run();
            helper.assertValueEqual(reserved.getFluidAmount(), 4000, "a non-empty legacy filter patch still routes after reloading");
            helper.assertValueEqual(legacyPatchEncodes, 1, "each edge on the port shares the same resolution");
            dispatch.run();
            int selected = 8000;
            helper.assertValueEqual(reserved.getFluidAmount(), selected, "changing only the quantity still routes to the owner");
            helper.assertValueEqual(legacyPatchEncodes, 1, "an unchanged patch is not encoded on later turns");
            var live = source.getFluid();
            live.set(LEGACY_PROBE, other);
            dispatch.run();
            helper.assertValueEqual(legacyPatchEncodes, 1, "cold patches are rate limited");
            helper.assertValueEqual(reserved.getFluidAmount(), selected, "same Java hash does not make another patch selected");
            helper.assertValueEqual(fallback.getFluidAmount(), 0, "an unresolved patch cannot escape via fallback");

            LiveLineService.stop(f.data, f.line());
            helper.runAfterDelay(3, () -> {
                try (f) {
                    // Other GameTests may use the codec while this test is waiting.
                    int encodes = legacyPatchEncodes;
                    f.start();
                    dispatch.run();
                    helper.assertValueEqual(legacyPatchEncodes - encodes, 1, "the changed patch is resolved once");
                    helper.assertValueEqual(reserved.getFluidAmount(), selected, "the changed patch never entered the reserved tank");
                    helper.assertValueEqual(fallback.getFluidAmount(), 8000, "the confirmed mismatch reaches fallback");
                    dispatch.run();
                    helper.assertValueEqual(legacyPatchEncodes - encodes, 1, "mismatches are also cached");
                    source.getFluid().set(LEGACY_PROBE, new LegacyProbe("selected"));
                    helper.assertValueEqual(fallback.getFluidAmount(), 16_000, "the cached mismatch still reaches fallback");
                    dispatch.run();
                    helper.assertValueEqual(reserved.getFluidAmount(), 12_000, "the original patch matches even on a new component value");
                    helper.assertValueEqual(fallback.getFluidAmount(), 16_000, "the exact owner still reserves the original patch");
                    helper.assertValueEqual(legacyPatchEncodes - encodes, 1, "cached matches survive intervening variants");
                    helper.assertValueEqual(source.getFluidAmount() + reserved.getFluidAmount() + fallback.getFluidAmount(),
                            36_000, "all fluid remains accounted for");
                    helper.succeed();
                }
            });
        } catch (RuntimeException | Error failure) {
            f.close();
            throw failure;
        }
    }

    @GameTest(template = "line_test")
    public static void legacyFluidKeepsAnUnencodableCandidateOutOfFallback(GameTestHelper helper) {
        var source = tank(8000, Fluids.WATER, 100);
        var reserved = new FluidTank(8000);
        var fallback = new FluidTank(8000);
        try (var f = new Fixture(helper, null, null, source, reserved)) {
            source.getFluid().set(LEGACY_PROBE, new LegacyProbe("unencodable"));
            installLegacyWaterFilter(f, fallback, new LegacyProbe("selected"));
            f.start();
            f.cycle();
            helper.assertValueEqual(source.getFluidAmount(), 100, "unresolvable stock stays at the source");
            helper.assertValueEqual(reserved.getFluidAmount() + fallback.getFluidAmount(), 0, "neither receiver can claim it");
            helper.succeed();
        }
    }

    private static void installLegacyWaterFilter(Fixture f, FluidTank fallback, LegacyProbe expected) {
        f.bind(FLUID);
        f.branch(FLUID, f.target().above(2), 2, null, fallback);
        var sample = new FluidStack(Fluids.WATER, 1);
        sample.set(LEGACY_PROBE, expected);
        var registries = f.level().registryAccess();
        var rule = "minecraft:water#" + FluidIdentity.componentHash(sample, registries);
        var dag = f.line().dag;
        var edges = new ArrayList<>(dag.graph.edges());
        edges.set(0, new DagGraph.Edge(0, 0, 1, List.of(rule), true, DagGraph.NO_RELAY, FLUID, 0, 1));
        var saved = new CompoundTag();
        DagLineStore.write(saved, new DagLineState(new DagGraph(dag.graph.nodes(), edges, dag.graph.ports()), dag.devices), registries);
        LiveLineService.replaceGraph(f.data, f.line(), DagLineStore.read(saved, registries));
    }

    @GameTest(template = "line_test")
    public static void independentGatesSharePowerButNeverRerouteFilteredFluid(GameTestHelper helper) {
        var from = tank(4000, Fluids.WATER, 3000);
        var exact = tank(1000, Fluids.WATER, 1000);
        var fallback = new FluidTank(4000);
        var energy = new EnergyStorage(12000);
        var energyFallback = new EnergyStorage(12000);
        try (var budgets = GameTestBudgets.limit(helper, ENERGY, 4096);
             var fixture = new Fixture(helper, battery(14000), energy, from, exact)) {
            fixture.bind(FLUID);
            fixture.sample(0, new ItemStack(Items.WATER_BUCKET));
            fixture.bind(ENERGY);
            var other = fixture.target().above(2);
            fixture.branch(FLUID, other, 2, energyFallback, fallback);
            fixture.addPort(other, SOUTH, ENERGY);
            helper.assertValueEqual(fixture.connect(ENERGY, 0, 2, NORTH, SOUTH), "ok", "higher FE edge shares source face");
            var waterPower = fixture.relay(fixture.source().above(2), 3, 0);
            var energyPower = fixture.relay(fixture.source().above(5), 4, 1);
            fixture.set(energyPower, Blocks.REDSTONE_BLOCK);
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "gated", "water gate is evaluated before full target capacity");
            helper.assertValueEqual(energy.getEnergyStored(), 2048, "powered branches share one FE budget");
            helper.assertValueEqual(energyFallback.getEnergyStored(), 2048, "second device also receives power");
            helper.assertValueEqual(fallback.getFluidAmount(), 0, "gated water keeps ownership against fallback");
            fixture.set(waterPower, Blocks.REDSTONE_BLOCK);
            fixture.set(energyPower, Blocks.AIR);
            fixture.cycle();
            helper.assertValueEqual(fixture.edge(0).state(), "blocked", "opening its gate reveals full tank");
            helper.assertValueEqual(fixture.edge(1).state(), "gated", "unpowered FE state belongs to its own edge");
            helper.assertValueEqual(from.getFluidAmount(), 3000, "even full destination cannot leak to fallback");
            helper.assertValueEqual(energyFallback.getEnergyStored(), 6144, "unpowered relay does not gate its sibling");
            helper.assertValueEqual(energy.getEnergyStored(), 2048, "unpowered branch received no FE");
            fixture.edit(TOGGLE_EDGE, 0, -1);
            fixture.edit(TOGGLE_EDGE, 1, -1);
            exact.setFluid(FluidStack.EMPTY);
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(fallback.getFluidAmount(), 0, "disabled exact edge still reserves water");
            helper.assertValueEqual(energyFallback.getEnergyStored(), 10240, "disabling one FE edge leaves its sibling live");
            helper.assertValueEqual(from.getFluidAmount(), 3000, "disabled branches did not drain");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fluidLossHaltsSiblingsAndSurvivesReload(GameTestHelper helper) {
        var from = new FluidTank(12_000) {
            @Override public int fill(FluidStack stack, FluidAction action) {
                return action.execute() ? 0 : super.fill(stack, action);
            }
        };
        from.setFluid(new FluidStack(Fluids.WATER, 10_000));
        var to = new FluidTank(12_000) {
            @Override public int fill(FluidStack stack, FluidAction action) {
                return super.fill(action.execute() ? stack.copyWithAmount(300) : stack, action);
            }
        };
        var energy = new EnergyStorage(10000);
        try (var fixture = new Fixture(helper, battery(9000), energy, from, to)) {
            fixture.bind(FLUID);
            fixture.bind(ENERGY);
            fixture.enableResume();
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(from.getFluidAmount(), 2000, "source lost one bounded drain");
            helper.assertValueEqual(to.getFluidAmount(), 300, "only part of the drain arrived");
            helper.assertValueEqual(energy.getEnergyStored(), 0, "fluid loss stopped later energy in the same turn");
            helper.assertValueEqual(fixture.edge(0).state(), "lost", "edge reports unrecoverable fluid");
            helper.assertValueEqual(fixture.line().dag.edge(0).lost, 7700, "all missing fluid is charged exactly once");
            var reloaded = fixture.reload().find(fixture.hostId);
            helper.assertFalse(reloaded.running || reloaded.desiredRunning, "restart cannot reactivate the graph");
            helper.assertValueEqual(reloaded.dag.edge(0).lost, 7700, "the saved fault retains the exact mB count");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offlineResumeWaitsForMediaPortsAndRestartsTheMixedGraph(GameTestHelper helper) {
        var energy = new EnergyStorage(10000);
        var fluid = new FluidTank(2000);
        var sourceEnergy = battery(9000);
        var sourceFluid = tank(4000, Fluids.WATER, 2000);
        try (var fixture = new Fixture(helper, sourceEnergy, energy, sourceFluid, fluid)) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.enableResume();
            fixture.start();
            var reloaded = fixture.reload();
            var storage = fixture.level().getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            LiveLineData.get(fixture.level());
            try {
                fixture.set(fixture.target(), Blocks.AIR);
                var line = reloaded.find(fixture.hostId);
                FactoryScheduler.runInterval(fixture.level().getServer());
                helper.assertTrue(line.desiredRunning && !line.running, "missing target preserves postponed intent");
                helper.assertValueEqual(energy.getEnergyStored(), 0, "no FE while waiting");
                helper.assertValueEqual(fluid.getFluidAmount(), 0, "no fluid while waiting");
                fixture.port(fixture.target(), SOUTH, energy, fluid, null);
                FactoryScheduler.runInterval(fixture.level().getServer());
                helper.assertTrue(line.running, "restored capability allows an offline resume");
                helper.assertValueEqual(energy.getEnergyStored(), 9000, "FE resumes with the entire seeded charge");
                helper.assertValueEqual(fluid.getFluidAmount(), 2000, "fluid resumes with the same intent");
                helper.assertValueEqual(sourceEnergy.getEnergyStored(), 0, "the resumed charge is conserved");
                helper.assertValueEqual(sourceFluid.getFluidAmount(), 0, "the resumed fluid is conserved");
                helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "blocked resume is not a transfer sample");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
                LiveLineData.get(fixture.level());
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void oneUnitPowerBudgetTakesTurnsAcrossSiblings(GameTestHelper helper) {
        var limits = new ExecutionProfile(3, 2, 2, Set.of(ENERGY), false, false, 2, 0, 0, 1, 20, 64, 128);
        var storage = helper.getLevel().getDataStorage();
        var original = LiveLineData.get(helper.getLevel());
        storage.set(LiveLineData.FILE_ID, new LiveLineData(limits));
        var a = new EnergyStorage(10);
        var b = new EnergyStorage(10);
        try (var fixture = new Fixture(helper, battery(10), a, null, null)) {
            fixture.bind(ENERGY);
            fixture.branch(ENERGY, fixture.target().above(2), 2, b, null);
            fixture.start();
            for (int i = 0; i < 4; i++) fixture.cycle();
            helper.assertValueEqual(a.getEnergyStored(), 2, "first eligible branch gets two turns");
            helper.assertValueEqual(b.getEnergyStored(), 2, "second branch cannot starve under a one-unit budget");
            helper.succeed();
        } finally {
            storage.set(LiveLineData.FILE_ID, original);
        }
    }

    @GameTest(template = "line_test")
    public static void restrictedProfileLimitsEditsGeometryCadenceAndEveryTransferBudget(GameTestHelper helper) {
        var profile = new ExecutionProfile(3, 3, 2, Set.of(ITEM, FLUID, ENERGY), false, false,
                2, 2, 350, 128, 40, 12, 8);
        var level = helper.getLevel();
        var storage = level.getDataStorage();
        var original = LiveLineData.get(level);
        storage.set(LiveLineData.FILE_ID, new LiveLineData(profile));
        var targetFluid = new FluidTank(2000);
        var targetEnergy = new EnergyStorage(4000);
        var items = new ItemStackHandler(1);
        items.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 20));
        var received = new ItemStackHandler(1);
        var sourceFluid = tank(4000, Fluids.WATER, 2000);
        var sourceEnergy = battery(8000);
        try (var fixture = new Fixture(helper, sourceEnergy, targetEnergy, sourceFluid, targetFluid)) {
            fixture.port(fixture.source(), NORTH, sourceEnergy, sourceFluid, items);
            fixture.port(fixture.target(), SOUTH, targetEnergy, targetFluid, received);
            ControllerAccess.close(fixture.player);
            helper.assertValueEqual(fixture.add(fixture.player, fixture.source(), NORTH, ITEM), "denied",
                    "a configured profile does not grant scope without a session");
            fixture.open();
            fixture.bind(ITEM);
            fixture.bind(FLUID);
            fixture.bind(ENERGY);
            var anchor = fixture.anchor;
            fixture.set(anchor.above(13), Blocks.BARREL);
            helper.assertValueEqual(fixture.add(fixture.player, anchor.above(13), NORTH, ITEM), "denied", "profile's controller radius");
            fixture.set(anchor.above(12), Blocks.BARREL);
            fixture.addPort(anchor.above(12), NORTH, ITEM);
            fixture.set(anchor.above(11), Blocks.BARREL);
            helper.assertValueEqual(fixture.add(fixture.player, anchor.above(11), NORTH, ITEM), "limit", "fourth node rejected");
            helper.assertValueEqual(fixture.snapshot().profile(), profile, "advertised limits match the host policy");
            fixture.start();
            fixture.cycle();
            helper.assertValueEqual(received.getStackInSlot(0).getCount(), 2, "restricted item allowance");
            helper.assertValueEqual(targetFluid.getFluidAmount(), 350, "restricted fluid allowance");
            helper.assertValueEqual(targetEnergy.getEnergyStored(), 0, "third edge did not fit in attempt window");
            fixture.cycle();
            helper.assertValueEqual(fixture.line().timingSnapshot().samples(), 1L, "20 ticks do not satisfy a 40 tick interval");
            fixture.cycle();
            helper.assertValueEqual(targetEnergy.getEnergyStored(), 128, "rotated edge gets the restricted energy allowance");
            helper.assertValueEqual(received.getStackInSlot(0).getCount(), 4, "rotation retained the item cap");
            helper.assertValueEqual(targetFluid.getFluidAmount(), 350, "second window did not include the fluid edge");
            helper.assertValueEqual(fixture.line().timingSnapshot().samples(), 2L, "both dispatched turns timed");
            helper.succeed();
        } finally {
            storage.set(LiveLineData.FILE_ID, original);
        }
    }

    private static void assertInvalidRequest(GameTestHelper helper, RegistryFriendlyByteBuf buf) {
        try {
            Request.CODEC.decode(buf);
        } catch (DecoderException expected) {
            return;
        }
        helper.fail("malformed typed command was decoded");
    }

    private static EnergyStorage battery(int amount) { return new EnergyStorage(20000, 20000, 20000, amount); }

    private static FluidTank tank(int capacity, Fluid fluid, int amount) {
        var tank = new FluidTank(capacity);
        tank.setFluid(new FluidStack(fluid, amount));
        return tank;
    }

    private static final class SampleTank extends FluidTank implements IFluidHandlerItem {
        private final ItemStack item;
        SampleTank(ItemStack item, CustomData data) {
            super(1000);
            this.item = item;
            var variant = new FluidStack(Fluids.WATER, 750);
            variant.set(DataComponents.CUSTOM_DATA, data);
            setFluid(variant);
        }
        @Override public ItemStack getContainer() { return item; }
        @Override public FluidStack drain(int amount, FluidAction action) {
            if (action.execute()) throw new AssertionError("Sampling must not drain the item");
            // The item's transfer adapter normalizes the stack, unlike the raw tank sample.
            return new FluidStack(Fluids.WATER, Math.min(amount, getFluidAmount()));
        }
    }

    private record TankBank(FluidTank... tanksInOrder) implements IndexedFluidHandler {
        @Override public int getTanks() { return tanksInOrder.length; }
        @Override public int getTankCapacity(int index) { return tanksInOrder[index].getCapacity(); }
        @Override public FluidStack getFluidInTank(int index) { return tanksInOrder[index].getFluid(); }
        @Override public boolean isFluidValid(int index, FluidStack stack) { return tanksInOrder[index].isFluidValid(stack); }
        @Override public int fillTank(int index, FluidStack stack, FluidAction action) { return tanksInOrder[index].fill(stack, action); }
        @Override public FluidStack drainTank(int index, FluidStack stack, FluidAction action) { return tanksInOrder[index].drain(stack, action); }
        @Override public int fill(FluidStack stack, FluidAction action) {
            throw new AssertionError("Graph transfers must fill an indexed tank");
        }
        @Override public FluidStack drain(FluidStack stack, FluidAction action) {
            throw new AssertionError("Graph transfers must drain an indexed tank");
        }
        @Override public FluidStack drain(int amount, FluidAction action) {
            throw new AssertionError("Graph transfers must drain the selected variant, not an amount alone");
        }
    }

    private static final class TailTank implements IndexedFluidHandler {
        private final FluidTank tank = tank(4000, Fluids.WATER, 3000);
        private final int tanks, tail;
        int reads, fills;
        boolean rejectProbe;

        TailTank(int tanks, int tail) { this.tanks = tanks; this.tail = tail; }
        @Override public int getTanks() { return tanks; }
        @Override public int getTankCapacity(int index) { return index == tail ? tank.getCapacity() : 0; }
        @Override public FluidStack getFluidInTank(int index) { reads++; return index == tail ? tank.getFluid() : FluidStack.EMPTY; }
        @Override public boolean isFluidValid(int index, FluidStack stack) { return index == tail && tank.isFluidValid(stack); }
        @Override public int fillTank(int index, FluidStack stack, FluidAction action) {
            fills++;
            if (rejectProbe && action.simulate()) throw new IllegalStateException("Broken tank");
            return index == tail ? tank.fill(stack, action) : 0;
        }
        @Override public FluidStack drainTank(int index, FluidStack stack, FluidAction action) {
            return index == tail ? tank.drain(stack, action) : FluidStack.EMPTY;
        }
        @Override public int fill(FluidStack stack, FluidAction action) { throw new AssertionError("Aggregate fill"); }
        @Override public FluidStack drain(FluidStack stack, FluidAction action) { throw new AssertionError("Aggregate drain"); }
        @Override public FluidStack drain(int amount, FluidAction action) { throw new AssertionError("Untyped aggregate drain"); }
    }

    private static final class MediaPlayer extends ServerPlayer {
        private BlockHitResult hit;
        BlockPos denied;
        boolean spectator;

        MediaPlayer(ServerLevel level) { this(level, new GameProfile(UUID.randomUUID(), "media-fixture")); }
        MediaPlayer(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }
        void aim(BlockPos pos, Direction side) { hit = new BlockHitResult(Vec3.atCenterOf(pos), side, pos, false); }
        @Override public HitResult pick(double distance, float partialTick, boolean fluids) { return hit; }
        @Override public boolean isSpectator() { return spectator; }
        @Override public boolean mayInteract(Level level, BlockPos pos) { return !pos.equals(denied) && super.mayInteract(level, pos); }
    }

    private static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final MediaPlayer player;
        final LiveLineData data;
        final BlockPos source, target, anchor;
        final UUID hostId;
        final List<BlockPos> blocks = new ArrayList<>();

        Fixture(GameTestHelper helper, IEnergyStorage energyFrom, IEnergyStorage energyTo,
                IFluidHandler fluidFrom, IFluidHandler fluidTo) {
            this(helper, energyFrom, energyTo, fluidFrom, fluidTo, helper.absolutePos(SOURCE), helper.absolutePos(TARGET));
        }

        Fixture(GameTestHelper helper, IEnergyStorage energyFrom, IEnergyStorage energyTo,
                IFluidHandler fluidFrom, IFluidHandler fluidTo, BlockPos source, BlockPos target) {
            this.helper = helper;
            this.source = source;
            this.target = target;
            anchor = source.above(5).south();
            player = new MediaPlayer(level());
            data = LiveLineData.get(level());
            hostId = placeHost(player, anchor);
            port(source(), NORTH, energyFrom, fluidFrom, null);
            port(target(), SOUTH, energyTo, fluidTo, null);
        }

        UUID placeHost(MediaPlayer actor, BlockPos pos) {
            var host = FactoryControllerGameTests.place(level(), pos, actor);
            blocks.add(pos);
            helper.assertTrue(FactoryControllerGameTests.open(actor, pos), "actor opens a real controller");
            return host.controllerId();
        }

        ServerLevel level() { return helper.getLevel(); }
        BlockPos source() { return source; }
        BlockPos target() { return target; }
        LiveLineData.PlayerLines owned() { return data.findController(hostId); }
        LiveLineData.Line line() { return owned().active(); }
        LiveLineNetwork.Snapshot snapshot() { return DagLineView.snapshot(player, owned()); }
        EdgeView edge(int id) { return apply(READ, -1, -1).edges().stream().filter(edge -> edge.id() == id).findFirst().orElseThrow(); }
        void cycle() { FactoryScheduler.runInterval(level().getServer()); }
        LiveLineData reload() { return LiveLineData.load(data.save(new CompoundTag(), level().registryAccess()), level().registryAccess()); }

        void set(BlockPos position, Block block) {
            blocks.add(position);
            level().setBlockAndUpdate(position, block.defaultBlockState());
        }
        void port(BlockPos pos, Direction side, IEnergyStorage energy, IFluidHandler fluid, ItemStackHandler items) {
            set(pos, Blocks.IRON_BLOCK);
            var previous = DEVICES.put(pos, new Ports(side, energy, fluid, items));
            if (previous == null || previous.side() != side || previous.energy() != energy
                    || previous.fluid() != fluid || previous.items() != items) {
                level().invalidateCapabilities(pos);
            }
        }
        void open() {
            helper.assertTrue(FactoryControllerGameTests.open(player, anchor), "the owner can reopen their host");
        }
        void createLine() {
            helper.assertTrue(owned().create() && ControllerAccess.selectLine(player, line().id), "create and select another canvas");
        }
        void assertClosedAndRunning(String event) {
            helper.assertTrue(ControllerAccess.activeGraph(player).scope() == null, event + " closes the console");
            helper.assertTrue(line().running && line().desiredRunning, event + " does not stop the world-owned graph");
        }
        void enableResume() {
            helper.assertTrue(LiveLineService.toggleAutoResume(player, data, line().id) == null, "owner can opt in");
        }
        BlockPos relay(BlockPos pos, int id, int edge) {
            set(pos, StockRelay.BLOCK.get());
            addPort(pos, NORTH, ITEM);
            edit(BIND_RELAY, edge, id);
            return pos.above();
        }

        String add(MediaPlayer actor, BlockPos pos, Direction side, MediaType type) {
            actor.aim(pos, side);
            var selected = ControllerAccess.activeGraph(actor).line();
            return GraphGameTestEdits.apply(actor,
                    new Request(selected == null ? line().id : selected.id, ADD_NODE, -1, -1, type, -1, -1)).diagnostic();
        }
        void addPort(BlockPos pos, Direction side, MediaType type) {
            helper.assertValueEqual(add(player, pos, side, type), "ok", "add port " + type);
        }
        String connect(MediaType type, int a, int b, Direction from, Direction to) {
            return FactoryControllerGameTests.connect(player, line(), a, b, type, from, to).diagnostic();
        }
        void bind(MediaType type) {
            addPort(source(), NORTH, type);
            addPort(target(), SOUTH, type);
            helper.assertValueEqual(connect(type, 0, 1, NORTH, SOUTH), "ok", "connect " + type);
        }
        void policy(MediaType type, int from, int to, Direction output, Direction input, EdgeRole role, int priority,
                    ThresholdRule threshold) {
            var request = new Request(line().id, ADD_EDGE, from, to, type,
                    RelativeFace.fromPhysical(NORTH, output).code(),
                    RelativeFace.fromPhysical(NORTH, input).code(),
                    role, priority, threshold);
            helper.assertValueEqual(GraphGameTestEdits.apply(player, request).diagnostic(), "ok", "add " + role);
        }
        void branch(MediaType type, BlockPos pos, int id, IEnergyStorage energy, IFluidHandler fluid) {
            port(pos, SOUTH, energy, fluid, null);
            addPort(pos, SOUTH, type);
            helper.assertValueEqual(connect(type, 0, id, NORTH, SOUTH), "ok", "connect branch " + type);
        }
        void sample(int edge, ItemStack stack) {
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            edit(SET_HELD, edge, -1);
        }
        LiveLineData.Line bindMixedAndStart(MediaPlayer actor) {
            var line = ControllerAccess.writableGraph(actor).line();
            for (var type : List.of(ITEM, ENERGY)) {
                helper.assertValueEqual(add(actor, source(), NORTH, type), "ok", "bind mixed source");
                helper.assertValueEqual(add(actor, target(), SOUTH, type), "ok", "bind mixed target");
                helper.assertValueEqual(FactoryControllerGameTests.connect(actor, line, 0, 1, type, NORTH, SOUTH).diagnostic(),
                        "ok", "connect mixed route");
            }
            helper.assertValueEqual(GraphGameTestEdits.apply(actor, new Request(line.id, TOGGLE_LINE, -1, -1)).diagnostic(),
                    "ok", "start a mixed graph");
            return line;
        }
        DagNetwork.Reply apply(Op op, int a, int b) { return GraphGameTestEdits.apply(player, new Request(line().id, op, a, b)); }
        void edit(Op op, int a, int b) { helper.assertValueEqual(apply(op, a, b).diagnostic(), "ok", op.name()); }
        void start() { edit(TOGGLE_LINE, -1, -1); }

        @Override public void close() {
            for (var pos : blocks.reversed()) {
                FAILING_ENERGY_PROBES.remove(pos);
                DEVICES.remove(pos);
                level().removeBlock(pos, false);
            }
        }
    }
}
