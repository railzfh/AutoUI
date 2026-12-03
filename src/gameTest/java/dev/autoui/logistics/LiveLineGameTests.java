package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.GroupKind;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.MachineState;
import dev.autoui.logistics.LiveLineNetwork.MemberEdit;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.TargetDistribution;
import dev.autoui.logistics.filter.ItemFilter;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder("autoui")
@PrefixGameTestTemplate(false)
public final class LiveLineGameTests {
    private static final BlockPos SOURCE = new BlockPos(1, 1, 1);
    private static final BlockPos MACHINE = new BlockPos(4, 1, 1);
    private static final BlockPos TARGET = new BlockPos(7, 1, 1);
    private static final Map<BlockPos, DeviceFixture> DEVICES = new HashMap<>();
    private static final Map<BlockPos, ItemStackHandler> UNSIDED_INVENTORIES = new HashMap<>();

    private record DeviceFixture(ItemStackHandler input, ItemStackHandler output, EnergyStorage energy, FluidTank fluid) {}

    @SubscribeEvent
    public static void registerTestCapabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            if (side == null) return UNSIDED_INVENTORIES.get(pos);
            var device = DEVICES.get(pos);
            return device == null ? null : side == Direction.WEST ? device.input()
                    : side == Direction.EAST ? device.output() : null;
        }, Blocks.COPPER_BLOCK);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            var device = DEVICES.get(pos);
            return device == null || side != Direction.NORTH ? null : device.energy();
        }, Blocks.COPPER_BLOCK);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var device = DEVICES.get(pos);
            return device == null || side != Direction.SOUTH ? null : device.fluid();
        }, Blocks.COPPER_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void ratesCountActualDeliveryAndAgeAcrossAnIdleCycle(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var target = helper.absolutePos(TARGET);
        var level = helper.getLevel();
        var data = new LiveLineData();
        var line = data.edit(owner.getUUID());
        var input = chest(helper, SOURCE);
        input.setItem(0, new ItemStack(Items.IRON_INGOT, 8));
        helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
        int[] realRoom = {3};
        var inventory = new ItemStackHandler(1) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (simulate) return super.insertItem(slot, stack, true);
                int offered = Math.min(realRoom[0], stack.getCount());
                int accepted = offered - super.insertItem(slot, stack.copyWithCount(offered), false).getCount();
                realRoom[0] -= accepted;
                return stack.copyWithCount(stack.getCount() - accepted);
            }
        };
        UNSIDED_INVENTORIES.put(target, inventory);
        line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
        line.target = new Endpoint(target, Direction.UP);
        LiveLineService.start(line);
        long firstTick = level.getGameTime();
        helper.assertValueEqual(line.snapshot(firstTick).rates(), new RateSnapshot(0, 0, -1), "no flow before any delivery");
        LiveLineService.runCycle(owner, data, line);
        helper.assertValueEqual(inventory.getStackInSlot(0).getCount(), 3, "real insertion is shorter than simulation");
        helper.assertValueEqual(line.pendingCount(), 5, "remaining extracted items wait for delivery");
        helper.assertValueEqual(line.snapshot(firstTick).rates(), new RateSnapshot(0, 3, 0), "only received items count");

        helper.runAfterDelay(3, () -> {
            try {
                long tick = level.getGameTime();
                LiveLineService.runCycle(owner, data, line);
                var blocked = line.snapshot(tick);
                helper.assertValueEqual(blocked.status(), Status.BLOCKED, "pending items are blocked");
                helper.assertTrue(blocked.rates().idleTicks() > 0, "blocked delivery does not refresh idle age");
                helper.assertValueEqual(blocked.rates(), new RateSnapshot(0, 3, (int) (tick - firstTick)),
                        "no throughput is added while blocked");
                realRoom[0] = 5;
                LiveLineService.runCycle(owner, data, line);
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot(tick).status(), Status.EMPTY, "the remaining input is empty");
                helper.assertValueEqual(line.snapshot(tick).rates(), new RateSnapshot(0, 8, 0), "pending delivery is counted once");
                helper.assertValueEqual(inventory.getStackInSlot(0).getCount(), 8, "all items were delivered");
                helper.succeed();
            } finally {
                UNSIDED_INVENTORIES.remove(target);
                owner.discard();
            }
        });
    }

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
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.BLOCKED, "full chest status");
            helper.assertValueEqual(input.getItem(0).getCount(), 12, "input remains intact");

            output.setItem(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).moved(), 8, "cycle budget");
            helper.assertValueEqual(input.getItem(0).getCount(), 4, "input remaining");
            helper.assertValueEqual(output.getItem(0).getCount(), 8, "actual destination");
            LiveLineService.runCycle(owner, data, line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.EMPTY, "empty input status");
            helper.assertValueEqual(output.getItem(0).getCount(), 12, "total items conserved");

            helper.setBlock(TARGET, Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.UNAVAILABLE, "removed endpoint status");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().source(), Availability.AVAILABLE, "source still works");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().target(), Availability.MISSING, "only target is missing");
            chest(helper, TARGET);
            helper.setBlock(SOURCE, Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().source(), Availability.MISSING, "only source is missing");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().target(), Availability.AVAILABLE, "target still works");
            line.stop();
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().source(), Availability.MISSING, "paused state preserves last observation");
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
        line.output.pending = new ItemStack(Items.IRON_INGOT, 3);
        line.feed.pending = new ItemStack(Items.RAW_IRON, 2);
        line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("minecraft:furnace"));
        line.route = Route.FURNACE;
        line.relay = helper.absolutePos(MACHINE.east());
        line.relayThreshold = 13;
        line.controlSource = ControlSource.SOURCE;
        line.controlCompare = ControlCompare.AT_MOST;
        line.running = true;
        var registries = helper.getLevel().registryAccess();
        var saved = data.save(new CompoundTag(), registries);
        var restored = LiveLineData.load(saved, registries).find(owner);
        helper.assertValueEqual(restored.source, line.source, "source and face");
        helper.assertValueEqual(restored.target, line.target, "target and face");
        helper.assertValueEqual(restored.machine, line.machine, "furnace binding");
        helper.assertValueEqual(restored.route, Route.FURNACE, "furnace route");
        helper.assertValueEqual(restored.relayThreshold, 13, "relay threshold persists");
        helper.assertValueEqual(restored.controlSource, ControlSource.SOURCE, "control source persists");
        helper.assertValueEqual(restored.controlCompare, ControlCompare.AT_MOST, "control compare persists");
        helper.assertTrue(restored.relay == null, "relay stays disarmed when loaded");
        helper.assertTrue(ItemStack.matches(restored.output.pending, line.output.pending), "buffered output survives save and load");
        helper.assertTrue(ItemStack.matches(restored.feed.pending, line.feed.pending), "buffered input survives save and load");
        helper.assertFalse(restored.running, "running is not persisted");
        helper.assertValueEqual(restored.snapshot(helper.getLevel().getGameTime()).status(), Status.PAUSED, "restored status");
        // Alpha.14/15 used one flat entry per player, with no explicit line identity or machine block ID.
        var entry = new CompoundTag();
        entry.putUUID("owner", owner);
        entry.put("source", legacyEndpoint(line.source));
        entry.put("target", legacyEndpoint(line.target));
        entry.putLong("machine", line.machine.asLong());
        entry.putString("machine_kind", "FURNACE");
        entry.putString("route", "FURNACE");
        entry.put("pending", new ItemStack(Items.IRON_INGOT, 3).saveOptional(registries));
        entry.put("feed_pending", new ItemStack(Items.RAW_IRON, 2).saveOptional(registries));
        entry.putInt("relay_threshold", 13);
        entry.putString("control_source", "SOURCE");
        entry.putString("control_compare", "AT_MOST");
        var member = new Endpoint(helper.absolutePos(SOURCE.south()), Direction.UP);
        var members = new ListTag();
        members.add(legacyEndpoint(member));
        entry.put("additional_sources", members);
        var old = new CompoundTag();
        var entries = new ListTag();
        entries.add(entry);
        old.put("lines", entries);
        var migratedData = LiveLineData.load(old, registries);
        var migrated = migratedData.find(owner);
        helper.assertValueEqual(migratedData.editLines(owner).size(), 1, "one migrated line");
        helper.assertValueEqual(migrated.id, "line-1", "legacy identity keeps its layout");
        helper.assertValueEqual(migrated.name, "Line 1", "legacy default name");
        helper.assertValueEqual(migrated.source, line.source, "migrated source and side");
        helper.assertValueEqual(migrated.target, line.target, "migrated target and side");
        helper.assertValueEqual(migrated.additionalSources.getFirst(), member, "migrated input group member and side");
        helper.assertValueEqual(migrated.targetCount(), 1, "old saves keep only the primary output");
        helper.assertValueEqual(migrated.distribution, TargetDistribution.PRIORITY, "old saves default to priority");
        helper.assertValueEqual(migrated.machineBlockId, ResourceLocation.parse("minecraft:furnace"), "legacy furnace block ID");
        helper.assertValueEqual(migrated.route, Route.FURNACE, "legacy explicit route");
        helper.assertValueEqual(migrated.relayThreshold, 13, "legacy relay threshold");
        helper.assertValueEqual(migrated.controlSource, ControlSource.SOURCE, "legacy control source");
        helper.assertValueEqual(migrated.controlCompare, ControlCompare.AT_MOST, "legacy control compare");
        helper.assertTrue(ItemStack.matches(migrated.feed.pending, line.feed.pending)
                && ItemStack.matches(migrated.output.pending, line.output.pending), "migration keeps both pending stacks");
        helper.assertValueEqual(migrated.filter, ItemFilter.ALLOW_ALL, "legacy filter default");
        helper.assertFalse(migrated.running, "legacy remains paused");

        entry.remove("route");
        helper.assertValueEqual(LiveLineData.load(old, registries).find(owner).route, Route.FURNACE, "legacy furnace routing");
        entry.remove("machine");
        helper.assertValueEqual(LiveLineData.load(old, registries).find(owner).route, Route.DIRECT, "legacy direct routing");
        entry.remove("relay_threshold");
        helper.assertValueEqual(LiveLineData.load(old, registries).find(owner).relayThreshold, 21, "legacy default");
        entry.putInt("relay_threshold", 100);
        helper.assertValueEqual(LiveLineData.load(old, registries).find(owner).relayThreshold, 27, "old-format out-of-range clamp");
        entry.remove("control_source");
        entry.remove("control_compare");
        var legacy = LiveLineData.load(old, registries).find(owner);
        helper.assertValueEqual(legacy.controlSource, ControlSource.TARGET, "legacy saves default to target control");
        helper.assertValueEqual(legacy.controlCompare, ControlCompare.AT_LEAST, "legacy saves default to at-least compare");
        entry.putString("control_source", "UNKNOWN_SOURCE");
        entry.putString("control_compare", "UNKNOWN_COMPARE");
        var malformed = LiveLineData.load(old, registries).find(owner);
        helper.assertValueEqual(malformed.controlSource, ControlSource.NONE, "unknown control source fails safe to unwired");
        helper.assertValueEqual(malformed.controlCompare, ControlCompare.AT_LEAST, "unknown compare fails safe to at-least");
        helper.succeed();
    }

    private static CompoundTag legacyEndpoint(Endpoint endpoint) {
        var tag = new CompoundTag();
        tag.putLong("pos", endpoint.pos().asLong());
        tag.putString("side", endpoint.side().getName());
        return tag;
    }

    private static CompoundTag savedLine(CompoundTag saved) {
        return saved.getList("players", Tag.TAG_COMPOUND).getCompound(0).getList("lines", Tag.TAG_COMPOUND).getCompound(0);
    }

    @GameTest(template = "line_test")
    public static void acceptsUnsidedOnlyContainersWithoutBypassingSidedPorts(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var source = helper.absolutePos(SOURCE);
        var target = helper.absolutePos(TARGET);
        try {
            helper.setBlock(SOURCE, Blocks.COPPER_BLOCK);
            helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
            var unsidedOnly = new ItemStackHandler(1);
            var sided = new ItemStackHandler(1);
            unsidedOnly.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            UNSIDED_INVENTORIES.put(source, unsidedOnly);
            UNSIDED_INVENTORIES.put(target, sided);
            DEVICES.put(target, new DeviceFixture(sided, null, null, null));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(source, Direction.NORTH);
            line.target = new Endpoint(target, Direction.SOUTH);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().source(), Availability.AVAILABLE, "unsided-only capability can be used");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().target(), Availability.INACCESSIBLE, "sided capability rejects the wrong face");
            helper.assertTrue(sided.getStackInSlot(0).isEmpty(), "wrong face does not fall back to unrestricted insertion");
            line.target = new Endpoint(target, Direction.WEST);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(sided.getStackInSlot(0).getCount(), 8, "unsided-only input reaches the explicitly allowed face");
            helper.succeed();
        } finally {
            UNSIDED_INVENTORIES.remove(source);
            UNSIDED_INVENTORIES.remove(target);
            DEVICES.remove(target);
            owner.discard();
        }
    }

    private static ChestBlockEntity chest(GameTestHelper helper, BlockPos position) {
        helper.setBlock(position, Blocks.CHEST);
        return helper.getBlockEntity(position);
    }

    @GameTest(template = "line_test")
    public static void processesWithTheSavedArrayAfterItsPrimaryIsRemoved(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var second = MACHINE.south();
            helper.setBlock(MACHINE, Blocks.FURNACE);
            helper.setBlock(second, Blocks.FURNACE);
            chest(helper, SOURCE).setItem(0, new ItemStack(Items.RAW_IRON, 8));
            var output = chest(helper, TARGET);
            FurnaceBlockEntity backup = helper.getBlockEntity(second);
            backup.setItem(2, new ItemStack(Items.IRON_INGOT, 6));
            var registries = helper.getLevel().registryAccess();
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(helper.absolutePos(MACHINE), LiveLineData.FURNACE);
            line.route = Route.FURNACE;
            var saved = data.save(new CompoundTag(), registries);
            var members = new ListTag();
            members.add(LongTag.valueOf(helper.absolutePos(second).asLong()));
            savedLine(saved).put("additional_machines", members);
            var loaded = LiveLineData.load(saved, registries);
            var restored = loaded.find(owner.getUUID());
            helper.setBlock(MACHINE, Blocks.AIR);
            LiveLineService.start(restored);
            LiveLineService.runCycle(owner, loaded, restored);
            helper.assertValueEqual(output.getItem(0).getCount(), 4, "saved backup moves one output budget despite a missing primary");
            helper.assertValueEqual(backup.getItem(0).getCount(), 4, "saved backup receives one feed budget");
            var group = restored.snapshot(helper.getLevel().getGameTime()).machineGroup();
            helper.assertValueEqual(group.lastFault(), line.machine, "the primary, not the healthy backup, is marked missing");
            helper.assertValueEqual(group.fault(), Availability.MISSING, "the failure reason is reported");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void boundMachineTypeIsPersistedAndCannotBeReplacedSilently(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            chest(helper, SOURCE).setItem(0, new ItemStack(Items.RAW_IRON, 5));
            var output = chest(helper, TARGET);
            helper.setBlock(MACHINE, Blocks.FURNACE);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.route = Route.FURNACE;
            line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("mekanism:enrichment_chamber"));
            var registries = helper.getLevel().registryAccess();
            var saved = data.save(new CompoundTag(), registries);
            var restored = LiveLineData.load(saved, registries).find(owner.getUUID());
            helper.assertValueEqual(restored.machineKind, line.machineKind, "type survives persistence");
            LiveLineService.start(restored);
            LiveLineService.runCycle(owner, data, restored);
            helper.assertValueEqual(restored.snapshot(helper.getLevel().getGameTime()).devices().machine(), Availability.MISSING, "wrong replacement type is rejected");
            helper.assertTrue(output.isEmpty(), "replacement cannot silently change transport");
            var entry = savedLine(saved);
            entry.remove("machine_block_id");
            helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner.getUUID()).machineBlockId,
                    ResourceLocation.parse("mekanism:enrichment_chamber"), "old Mekanism block ID stays locked");
            entry.remove("machine_kind");
            helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner.getUUID()).machineKind,
                    LiveLineNetwork.MachineKind.FURNACE, "old saves retain the furnace");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void schedulesMultipleLinesAndProtectsRunningPendingAndArmedLines(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var secondSource = SOURCE.south();
            var secondTarget = TARGET.south();
            chest(helper, SOURCE).setItem(0, new ItemStack(Items.IRON_INGOT, 24));
            chest(helper, secondSource).setItem(0, new ItemStack(Items.GOLD_INGOT, 24));
            var firstOut = chest(helper, TARGET);
            var secondOut = chest(helper, secondTarget);
            var data = LiveLineData.get(helper.getLevel());
            var first = data.edit(owner.getUUID());
            first.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            first.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            LiveLineService.start(first);
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.DELETE_LINE), "line_last", "keep one line");
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.CREATE_LINE), "line_created", "create a line");
            var second = data.find(owner.getUUID());
            helper.assertValueEqual(second.id, "line-2", "creation selects a fresh identity");
            second.source = new Endpoint(helper.absolutePos(secondSource), Direction.UP);
            second.target = new Endpoint(helper.absolutePos(secondTarget), Direction.UP);
            LiveLineService.start(second);
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.DELETE_LINE), "line_running", "running cannot be deleted");
            LiveLineService.runScheduledLines(List.of(owner));
            helper.assertValueEqual(firstOut.getItem(0).getCount(), 8, "non-selected first line gets its turn");
            helper.assertValueEqual(secondOut.getItem(0).getItem(), Items.GOLD_INGOT, "second line moves only its items");
            helper.assertValueEqual(secondOut.getItem(0).getCount(), 8, "both lines use their share of the interval budget");
            long tick = helper.getLevel().getGameTime();
            helper.assertValueEqual(first.snapshot(tick).rates().outputPerMin(), 8.0, "first line tracks its own delivery");
            LiveLineService.manageLine(owner, data, Action.PREV_LINE);
            helper.assertValueEqual(first.snapshot(tick).rates(), new RateSnapshot(0, 0, -1), "switching clears the selected rate");
            helper.assertValueEqual(second.snapshot(tick).rates().outputPerMin(), 8.0, "switch leaves the other line intact");
            LiveLineService.runScheduledLines(List.of(owner));
            helper.assertValueEqual(secondOut.getItem(0).getCount(), 16, "switching does not affect scheduling");
            helper.assertValueEqual(firstOut.getItem(0).getCount(), 16, "first line gets the next turn");

            var relayPos = helper.absolutePos(MACHINE);
            helper.setBlock(MACHINE, StockRelay.BLOCK.get());
            helper.assertTrue(StockRelay.toggleArmed(helper.getLevel(), owner, relayPos, data), "arm first line's relay");
            LiveLineService.manageLine(owner, data, Action.NEXT_LINE);
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries);
            helper.assertValueEqual(restored.find(owner.getUUID()).id, second.id, "active line persists");
            helper.assertValueEqual(restored.editLines(owner.getUUID()).size(), 2, "both lines persist");
            helper.assertFalse(restored.find(owner.getUUID()).running, "new-format lines reload paused");
            helper.assertTrue(LiveLineService.relayReading(helper.getLevel(), first, owner.getUUID()) != null,
                    "switching does not disarm the original line");
            helper.assertTrue(StockRelay.toggleArmed(helper.getLevel(), owner, relayPos, data), "right-click a non-selected line's relay");
            helper.assertTrue(first.relay == null, "the actual owning line is detached");
            helper.assertTrue(StockRelay.toggleArmed(helper.getLevel(), owner, relayPos, data), "arm second line");
            second.stop();
            second.output.pending = new ItemStack(Items.GOLD_INGOT);
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.DELETE_LINE), "pending", "buffered items block deletion");
            second.output.pending = ItemStack.EMPTY;
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.DELETE_LINE), "line_relay", "armed relay blocks deletion");
            LiveLineService.onLogout(new PlayerEvent.PlayerLoggedOutEvent(owner));
            helper.assertFalse(first.running, "logout stops a non-selected line");
            helper.assertTrue(second.relay == null, "logout releases the relay");
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.DELETE_LINE), "line_deleted", "safe removal");
            helper.assertTrue(data.find(owner.getUUID()) == first, "remaining selection is the original line");
            for (int i = 0; i < 7; i++) LiveLineService.manageLine(owner, data, Action.CREATE_LINE);
            helper.assertValueEqual(data.find(owner.getUUID()).id, "line-9", "deleted identities are not reused");
            helper.assertValueEqual(LiveLineService.manageLine(owner, data, Action.CREATE_LINE), "line_full", "cap is eight");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void reportsOtherLinesAndSelectsByIdWithoutRenamingTheWrongLine(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            chest(helper, SOURCE).setItem(0, new ItemStack(Items.IRON_INGOT, 20));
            chest(helper, TARGET);
            var level = helper.getLevel();
            var data = new LiveLineData();
            var owned = data.editLines(owner.getUUID());
            var first = owned.active();
            first.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            first.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            LiveLineService.start(first);
            helper.assertTrue(LiveLineService.renameLine(data, owned, first.id, "  Iron\u0000 Works  ") == null,
                    "rename succeeds while running");
            helper.assertTrue(first.running, "rename does not stop a line");
            LiveLineService.runCycle(owner, data, first);
            LiveLineService.manageLine(owner, data, Action.CREATE_LINE);
            var second = owned.active();
            LiveLineService.manageLine(owner, data, Action.CREATE_LINE);
            var third = owned.active();
            helper.setBlock(TARGET, Blocks.AIR);
            LiveLineService.runCycle(owner, data, first);
            long now = level.getGameTime();
            var unsampled = LineTimingSnapshot.EMPTY;
            var expected = List.of(new LineOverview(first.id, "Iron Works", true, true, 8, unsampled),
                    new LineOverview(second.id, "Line 2", false, false, 0, unsampled),
                    new LineOverview(third.id, "Line 3", false, false, 0, unsampled));
            helper.assertValueEqual(owned.overview(now), expected, "overview includes running, faulted off-screen line and actual delivery");
            helper.assertValueEqual(LiveLineService.renameLine(data, owned, first.id, "late request"), "line_changed",
                    "a rename from before switching cannot change either line");
            helper.assertValueEqual(LiveLineService.renameLine(data, owned, third.id, " \r\n "), "line_name_empty",
                    "a blank rename keeps the current name");
            helper.assertValueEqual(LiveLineService.selectLine(data, owned, "line-999"), "line_changed",
                    "cannot select a missing or foreign line");
            helper.assertValueEqual(owned.active(), third, "rejected requests keep the active line");

            var snapshot = third.snapshot(now, null, RouteEdit.NONE, ControlEdit.NONE, owned.selection(), owned.overview(now));
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
            try {
                LiveLineNetwork.Snapshot.CODEC.encode(buf, snapshot);
                helper.assertValueEqual(LiveLineNetwork.Snapshot.CODEC.decode(buf).overview(), expected, "v16 overview round trip");
                helper.assertValueEqual(buf.readableBytes(), 0, "v16 overview fully consumed");
                var rename = new LiveLineNetwork.RenameLineRequest(third.id, "  Copper\u0000  ");
                LiveLineNetwork.RenameLineRequest.CODEC.encode(buf, rename);
                helper.assertValueEqual(LiveLineNetwork.RenameLineRequest.CODEC.decode(buf), rename, "v16 rename request round trip");
                var select = new LiveLineNetwork.SelectLineRequest(first.id);
                LiveLineNetwork.SelectLineRequest.CODEC.encode(buf, select);
                helper.assertValueEqual(LiveLineNetwork.SelectLineRequest.CODEC.decode(buf), select, "v16 select request round trip");
            } finally {
                buf.release();
            }
            helper.assertTrue(LiveLineService.selectLine(data, owned, first.id) == null, "jump over the middle line by ID");
            helper.assertValueEqual(owned.active(), first, "selected requested line");
            helper.assertTrue(first.running, "switch does not stop the line");
            helper.assertTrue(LiveLineService.renameLine(data, owned, first.id, "A".repeat(40)) == null,
                    "overlength payload is sanitized on the server");
            var registry = level.registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registry), registry).find(owner.getUUID());
            helper.assertValueEqual(restored.id, first.id, "direct selection persists");
            helper.assertValueEqual(restored.name, "A".repeat(32), "clean name persists without changing the identity");
            helper.assertFalse(restored.running, "loading keeps lines paused");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void sharesGlobalCycleBudgetAndGivesDeferredLinesTheNextTurn(GameTestHelper helper) {
        var first = helper.makeMockServerPlayerInLevel();
        var second = helper.makeMockServerPlayerInLevel();
        try {
            var input = chest(helper, SOURCE);
            for (int i = 0; i < 3; i++) input.setItem(i, new ItemStack(Items.IRON_INGOT, 64));
            var output = chest(helper, TARGET);
            var data = LiveLineData.get(helper.getLevel());
            var players = List.of(first, second);
            for (var player : players) {
                for (int i = 0; i < 5; i++) {
                    if (i > 0) LiveLineService.manageLine(player, data, Action.CREATE_LINE);
                    var line = data.edit(player.getUUID());
                    line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
                    line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
                    LiveLineService.start(line);
                }
            }
            LiveLineService.runScheduledLines(players);
            helper.assertValueEqual(output.getItem(0).getCount(), 64, "eight transfers are allowed globally");
            helper.assertTrue(output.getItem(1).isEmpty(), "the ninth line waits");
            for (var player : players) {
                var snap = data.find(player.getUUID()).snapshot(helper.getLevel().getGameTime());
                helper.assertValueEqual(snap.status(), Status.WAITING, "each owner deferred their fifth line");
                helper.assertValueEqual(snap.timing().samples(), 0L, "a deferred line has not been measured yet");
            }
            LiveLineService.runScheduledLines(players);
            for (var player : players) {
                var snap = data.find(player.getUUID()).snapshot(helper.getLevel().getGameTime());
                helper.assertValueEqual(snap.status(), Status.MOVED, "both deferred lines get a turn on the next interval");
                helper.assertValueEqual(snap.timing().samples(), 1L, "their first scheduled turn produced exactly one sample");
            }
            helper.assertValueEqual(output.getItem(1).getCount(), 64, "the next interval is also within budget");
            helper.assertTrue(output.getItem(2).isEmpty(), "no extra cycles overrun the interval");
            helper.succeed();
        } finally {
            first.discard();
            second.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void respawningInAnotherDimensionStopsEveryLineInTheOriginalDimension(GameTestHelper helper) {
        var replacement = helper.makeMockServerPlayerInLevel();
        try {
            var server = helper.getLevel().getServer();
            var oldLevel = server.getLevel(Level.NETHER);
            var original = new ServerPlayer(server, oldLevel, replacement.getGameProfile(), ClientInformation.createDefault());
            var data = LiveLineData.get(oldLevel);
            var first = data.edit(original.getUUID());
            first.running = true;
            first.output.pending = new ItemStack(Items.IRON_INGOT, 7);
            LiveLineService.manageLine(original, data, Action.CREATE_LINE);
            var second = data.find(original.getUUID());
            second.running = true;

            NeoForge.EVENT_BUS.post(new PlayerEvent.Clone(replacement, original, true));
            helper.assertFalse(first.running, "old dimension's non-selected line stays stopped");
            helper.assertFalse(second.running, "old dimension's selected line stays stopped");
            helper.assertValueEqual(first.output.pending.getCount(), 7, "respawn does not discard buffered items");
            helper.succeed();
        } finally {
            replacement.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void probesBarrelsDoubleChestsAndBlastFurnaceWithoutTouchingFuel(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var partner = TARGET.south();
            helper.setBlock(SOURCE, Blocks.BARREL);
            helper.setBlock(TARGET, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                    .setValue(ChestBlock.TYPE, ChestType.LEFT));
            helper.setBlock(partner, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                    .setValue(ChestBlock.TYPE, ChestType.RIGHT));
            helper.setBlock(MACHINE, Blocks.BLAST_FURNACE);
            BarrelBlockEntity barrel = helper.getBlockEntity(SOURCE);
            BlastFurnaceBlockEntity furnace = helper.getBlockEntity(MACHINE);
            barrel.setItem(0, new ItemStack(Items.SAND, 6));
            barrel.setItem(1, new ItemStack(Items.RAW_IRON, 6));
            furnace.setItem(1, new ItemStack(Items.COAL, 3));
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 2));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("minecraft:blast_furnace"));
            line.route = Route.FURNACE;
            var alias = new Endpoint(helper.absolutePos(partner), Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, alias), "group_overlap",
                    "the other half of the output is also the output");
            helper.assertTrue(LiveLineService.start(line), "route starts with the bound devices");
            helper.assertTrue(LiveLineService.cycleMachineSide(data, line, true), "machine input side can be changed");
            helper.assertFalse(line.running, "changing a face pauses the line");
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).devices().machine(), Availability.INACCESSIBLE, "a non-inlet face cannot feed fuel");
            helper.assertTrue(furnace.getItem(0).isEmpty(), "no input through the wrong side");
            line.feed.pending = new ItemStack(Items.RAW_IRON);
            helper.assertFalse(LiveLineService.cycleMachineSide(data, line, false), "pending items lock side configuration");
            line.feed.pending = ItemStack.EMPTY;
            while (line.machineInputSide != Direction.UP) LiveLineService.cycleMachineSide(data, line, true);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(furnace.getItem(0).getItem(), Items.RAW_IRON, "blast recipe accepts ore");
            helper.assertValueEqual(furnace.getItem(0).getCount(), 4, "blast feed respects the leg budget");
            helper.assertValueEqual(barrel.getItem(0).getCount(), 6, "ordinary smelting recipe is rejected");
            helper.assertValueEqual(furnace.getItem(1).getCount(), 3, "blast furnace fuel is untouched");
            helper.assertTrue(furnace.getItem(2).isEmpty(), "finished products are removed from the output slot");
            LiveLineService.inspect(owner, line);
            var telemetry = line.snapshot(helper.getLevel().getGameTime()).telemetry();
            helper.assertValueEqual(telemetry.source().totalSlots(), 27, "barrel inventory telemetry");
            helper.assertValueEqual(telemetry.target().totalSlots(), 54, "double chest telemetry");
            helper.assertValueEqual(telemetry.target().occupiedSlots(), 1, "real occupancy after transfer");
            helper.assertFalse(telemetry.machine().hasEnergy(), "unsupported energy stays unknown");
            helper.assertFalse(telemetry.machine().hasFluid(), "unsupported fluid stays unknown");
            var relayPos = helper.absolutePos(MACHINE.south());
            helper.setBlock(MACHINE.south(), StockRelay.BLOCK.get());
            helper.assertTrue(StockRelay.toggleArmed(helper.getLevel(), owner, relayPos, data), "arm on a large inventory");
            for (int i = 0; i < 40; i++) LiveLineService.adjustRelayThreshold(owner, data, line, 1);
            var relay = LiveLineService.relayReading(helper.getLevel(), line, owner.getUUID());
            helper.assertValueEqual(relay.totalSlots(), 54, "relay reports both chest halves");
            helper.assertValueEqual(relay.threshold(), 54, "dynamic threshold reaches the larger capacity");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(restored.relayThreshold, 54, "large threshold survives reload");
            helper.assertValueEqual(restored.machineBlockId, line.machineBlockId, "exact blast furnace ID survives reload");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void filtersOnlyInputsAndNeverConsumesRejectedItems(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var input = chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            input.setItem(0, new ItemStack(Items.STICK, 9));
            input.setItem(1, new ItemStack(Items.RAW_IRON, 10));
            helper.setBlock(MACHINE, Blocks.FURNACE);
            FurnaceBlockEntity furnace = helper.getBlockEntity(MACHINE);
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT, 3));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("minecraft:furnace"));
            line.route = Route.FURNACE;
            owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.RAW_IRON));
            LiveLineService.editFilter(owner, data, line, Action.FILTER_TOGGLE_MODE);
            LiveLineService.editFilter(owner, data, line, Action.FILTER_ADD_HELD_ITEM);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(furnace.getItem(0).getCount(), 4, "exact whitelist accepts only the ore");
            helper.assertValueEqual(output.getItem(0).getCount(), 3, "the same whitelist cannot block finished products");
            helper.assertValueEqual(input.getItem(0).getCount(), 9, "nonmatching stack is unchanged");
            LiveLineService.editFilter(owner, data, line, Action.FILTER_ADD_HELD_ITEM);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).feed().status(), Status.REJECTED, "empty whitelist rejects the offered stacks");
            helper.assertValueEqual(input.getItem(1).getCount(), 6, "whitelist rejection does not extract");

            line.route = Route.DIRECT;
            LiveLineService.editFilter(owner, data, line, Action.FILTER_TOGGLE_MODE);
            LiveLineService.editFilter(owner, data, line, Action.FILTER_ADD_HELD_MOD);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.REJECTED, "namespace blacklist works on direct transport");
            helper.assertValueEqual(input.getItem(0).getCount() + input.getItem(1).getCount(), 15, "all rejected input remains");
            helper.assertValueEqual(line.pendingCount(), 0, "no rejected items are taken into the buffer");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(restored.filter.formatRules(), "@minecraft", "namespace filter survives save");
            helper.assertValueEqual(restored.filter.mode(), ItemFilter.Mode.BLACKLIST, "mode survives save");
            LiveLineService.editFilter(owner, data, line, Action.FILTER_CLEAR);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(input.getItem(0).getCount(), 1, "clearing the filter restores the eight-item transfer");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void genericMachineUsesItsConfiguredPortsAndReportsReadOnlyMedia(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var machinePos = helper.absolutePos(MACHINE);
        try {
            helper.setBlock(MACHINE, Blocks.COPPER_BLOCK);
            var inlet = new ItemStackHandler(4);
            var outlet = new ItemStackHandler(4);
            var energy = new EnergyStorage(2000, 2000, 2000, 900);
            var fluid = new FluidTank(4000);
            fluid.setFluid(new FluidStack(Fluids.WATER, 1250));
            outlet.setStackInSlot(3, new ItemStack(Items.GOLD_INGOT, 3));
            DEVICES.put(machinePos, new DeviceFixture(inlet, outlet, energy, fluid));
            var source = chest(helper, SOURCE);
            var target = chest(helper, TARGET);
            source.setItem(0, new ItemStack(Items.RAW_GOLD, 6));
            var data = new LiveLineData();
            var owned = data.editLines(owner.getUUID());
            var line = owned.active();
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            var machineId = LiveLineService.bindableMachineBlock(helper.getLevel(), owner, machinePos);
            helper.assertValueEqual(machineId, ResourceLocation.parse("minecraft:copper_block"), "binding finds non-default machine ports");
            line.setMachine(machinePos, machineId);
            line.route = Route.FURNACE;
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(source.getItem(0).getCount(), 6, "default faces on a differently configured machine do not move items");
            while (line.machineInputSide != Direction.WEST) LiveLineService.cycleMachineSide(data, line, true);
            while (line.machineOutputSide != Direction.EAST) LiveLineService.cycleMachineSide(data, line, false);
            owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.RAW_GOLD));
            LiveLineService.editFilter(owner, data, line, Action.FILTER_TOGGLE_MODE);
            LiveLineService.editFilter(owner, data, line, Action.FILTER_ADD_HELD_ITEM);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(inlet.getStackInSlot(0).getCount(), 4, "feed through west-facing port");
            helper.assertValueEqual(target.getItem(0).getCount(), 3, "collect from any exposed output slot on the east face");
            LiveLineService.inspect(owner, line);
            var level = helper.getLevel();
            long tick = level.getGameTime();
            var relayPos = helper.absolutePos(MACHINE.south());
            helper.setBlock(MACHINE.south(), StockRelay.BLOCK.get());
            helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "arm relay for the live snapshot");
            var relay = LiveLineService.relayReading(level, line, owner.getUUID());
            var snapshot = line.snapshot(tick, relay, RouteEdit.NONE, ControlEdit.NONE, owned.selection());
            helper.assertValueEqual(snapshot.relay().relayPos(), relayPos, "snapshot exposes the world position of the armed relay");
            helper.assertValueEqual(snapshot.rates(), new RateSnapshot(4, 3, 0), "feed and output are measured separately");
            var readings = snapshot.telemetry().machine();
            helper.assertValueEqual(readings.occupiedSlots(), 1, "item telemetry uses exposed inventory");
            helper.assertValueEqual(readings.energyStored(), 900L, "energy is detected on a different side");
            helper.assertValueEqual(readings.energyCapacity(), 2000L, "energy capacity");
            helper.assertValueEqual(readings.fluidAmount(), 1250L, "fluid is detected independently of energy");
            helper.assertValueEqual(readings.fluidCapacity(), 4000L, "fluid capacity");
            helper.assertValueEqual(energy.getEnergyStored(), 900, "inspection does not extract energy");
            helper.assertValueEqual(fluid.getFluidAmount(), 1250, "inspection does not drain fluid");
            var registries = level.registryAccess();
            var frame = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
            try {
                LiveLineNetwork.Snapshot.CODEC.encode(frame, snapshot);
                helper.assertValueEqual(LiveLineNetwork.Snapshot.CODEC.decode(frame), snapshot, "v12 snapshot round trips");
                helper.assertValueEqual(frame.readableBytes(), 0, "snapshot decoding consumes the entire payload");
                helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "disarm the relay");
                var disarmed = line.snapshot(tick, LiveLineService.relayReading(level, line, owner.getUUID()),
                        RouteEdit.NONE, ControlEdit.NONE, owned.selection());
                frame.clear();
                LiveLineNetwork.Snapshot.CODEC.encode(frame, disarmed);
                helper.assertTrue(LiveLineNetwork.Snapshot.CODEC.decode(frame).relay() == null,
                        "disarmed relay has no reading or position on the wire");
                helper.assertValueEqual(frame.readableBytes(), 0, "disarmed payload is consumed");
            } finally {
                frame.release();
            }
            var saved = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(saved.machineInputSide, Direction.WEST, "configured input face persists");
            helper.assertValueEqual(saved.machineOutputSide, Direction.EAST, "configured output face persists");
            helper.assertValueEqual(saved.snapshot(tick).rates(), new RateSnapshot(0, 0, -1), "rates are not saved");
            helper.assertTrue(LiveLineService.cycleMachineSide(data, line, true), "change the input face");
            helper.assertValueEqual(line.snapshot(tick).rates(), new RateSnapshot(0, 0, -1), "face rebind clears both legs");
            helper.succeed();
        } finally {
            DEVICES.remove(machinePos);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void genericMachineDistinguishesInvalidInputFromAFullValidSlot(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var machine = helper.absolutePos(MACHINE);
        try {
            var input = chest(helper, SOURCE);
            chest(helper, TARGET);
            helper.setBlock(MACHINE, Blocks.COPPER_BLOCK);
            var inlet = new ItemStackHandler(1) {
                @Override
                public boolean isItemValid(int slot, ItemStack stack) { return stack.is(Items.RAW_IRON); }
            };
            DEVICES.put(machine, new DeviceFixture(inlet, new ItemStackHandler(1), null, null));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(machine, ResourceLocation.withDefaultNamespace("copper_block"));
            line.machineInputSide = Direction.WEST;
            line.machineOutputSide = Direction.EAST;
            line.route = Route.FURNACE;
            LiveLineService.start(line);

            input.setItem(0, new ItemStack(Items.STICK, 8));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.REJECTED, "the machine's empty port rejects invalid input");
            inlet.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
            input.setItem(1, new ItemStack(Items.RAW_IRON, 8));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.BLOCKED, "one valid stack is blocked by capacity despite other invalid items");
            helper.assertValueEqual(input.getItem(0).getCount() + input.getItem(1).getCount(), 16, "neither failed attempt extracts");
            helper.assertValueEqual(line.pendingCount(), 0, "failed simulation never buffers input");
            inlet.setStackInSlot(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.MOVED, "the valid later stack can be delivered");
            helper.assertValueEqual(inlet.getStackInSlot(0).getCount(), 4, "the furnace feed budget still applies");
            helper.succeed();
        } finally {
            DEVICES.remove(machine);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void mergesMekanismStyleFeedRejectionAcrossTwoMachines(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var first = helper.absolutePos(MACHINE);
        var second = helper.absolutePos(MACHINE.south());
        try {
            var source = chest(helper, SOURCE);
            chest(helper, TARGET);
            var firstInlet = simulatedRecipePort(1, (slot, stack) -> stack.is(Items.RAW_GOLD));
            var secondInlet = simulatedRecipePort(1, (slot, stack) -> stack.is(Items.RAW_IRON));
            addCopperMachine(helper, MACHINE, firstInlet, new ItemStackHandler(1));
            addCopperMachine(helper, MACHINE.south(), secondInlet, new ItemStackHandler(1));
            var data = new LiveLineData();
            var line = copperMachineLine(helper, data, owner, Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, second),
                    "machine_group_added", "bind the second machine");
            LiveLineService.start(line);

            source.setItem(0, new ItemStack(Items.COBBLESTONE, 8));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.REJECTED, "both empty proxies return the offered item");
            helper.assertValueEqual(source.getItem(0).getCount(), 8, "rejection leaves stock at the source");

            secondInlet.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.BLOCKED, "an occupied port takes precedence over rejection");
            helper.assertValueEqual(source.getItem(0).getCount(), 8, "blockage leaves stock at the source");
            helper.assertValueEqual(line.pendingCount(), 0, "neither failure stages any items");

            secondInlet.setStackInSlot(0, ItemStack.EMPTY);
            source.setItem(0, new ItemStack(Items.RAW_IRON, 8));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.MOVED, "the second machine takes the first machine's rejected input");
            helper.assertTrue(firstInlet.getStackInSlot(0).isEmpty(), "the rejecting port was not fed");
            helper.assertValueEqual(secondInlet.getStackInSlot(0).getCount(), 4, "one shared feed budget reaches the receptive machine");
            helper.succeed();
        } finally {
            DEVICES.remove(first);
            DEVICES.remove(second);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void keepsAConfirmedBlockAcrossMachineFeedBatches(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var locations = new ArrayList<BlockPos>();
        try {
            var source = chest(helper, SOURCE);
            source.setItem(0, new ItemStack(Items.COBBLESTONE, 8));
            chest(helper, TARGET);
            var data = new LiveLineData();
            var line = copperMachineLine(helper, data, owner, Direction.UP);
            for (int i = 0; i < 6; i++) {
                var relative = MACHINE.above(i);
                locations.add(relative);
                var inlet = simulatedRecipePort(1, (slot, stack) -> stack.is(Items.RAW_IRON));
                if (i == 0) inlet.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
                addCopperMachine(helper, relative, inlet, new ItemStackHandler(1));
                if (i > 0) helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, helper.absolutePos(relative)),
                        "machine_group_added", "bind machine " + (i + 1));
            }
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.feed.result.status(), Status.SEARCHING, "a partial machine sweep has not checked the entire array");
            for (int cycle = 1; cycle < 6 && line.feed.result.status() == Status.SEARCHING; cycle++) {
                LiveLineService.runCycle(owner, data, line);
            }
            helper.assertValueEqual(line.feed.result.status(), Status.BLOCKED, "late rejections cannot erase the earlier full port");
            helper.assertValueEqual(source.getItem(0).getCount(), 8, "no extraction during the sweep");
            helper.succeed();
        } finally {
            clearCopperMachines(helper, locations);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void mergesSidedRejectionAcrossOutputSlotWindows(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var first = helper.absolutePos(MACHINE);
        var second = helper.absolutePos(MACHINE.south());
        var target = helper.absolutePos(TARGET);
        try {
            chest(helper, SOURCE).setItem(0, new ItemStack(Items.RAW_IRON, 8));
            helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
            boolean[] recipeEnabled = {false};
            var output = simulatedRecipePort(65, (slot, stack) -> recipeEnabled[0] && slot == 64);
            DEVICES.put(target, new DeviceFixture(output, null, null, null));
            var firstOutlet = new ItemStackHandler(1);
            firstOutlet.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 8));
            addCopperMachine(helper, MACHINE, new ItemStackHandler(1), firstOutlet);
            var secondOutlet = new ItemStackHandler(1);
            secondOutlet.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 8));
            addCopperMachine(helper, MACHINE.south(), new ItemStackHandler(1), secondOutlet);
            var data = new LiveLineData();
            var line = copperMachineLine(helper, data, owner, Direction.WEST);
            LiveLineService.toggleMachineMember(owner, data, line, second);
            LiveLineService.cycleTargetDistribution(data, line);
            LiveLineService.start(line);

            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.SEARCHING, "an unvisited slot prevents a final rejection");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.REJECTED, "all empty output windows reject both origins");
            helper.assertValueEqual(line.feed.result.status(), Status.HELD, "rejected finished goods hold feed");

            output.setStackInSlot(0, new ItemStack(Items.RAW_IRON, 64));
            LiveLineService.runCycle(owner, data, line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.BLOCKED, "a full slot in the first window still takes precedence");
            helper.assertValueEqual(line.feed.result.status(), Status.HELD, "a full output holds feed");
            helper.assertValueEqual(firstOutlet.getStackInSlot(0).getCount() + secondOutlet.getStackInSlot(0).getCount(), 16,
                    "rejected and blocked attempts never remove output");

            recipeEnabled[0] = true;
            LiveLineService.runCycle(owner, data, line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.MOVED, "a receptive late slot restores output");
            helper.assertValueEqual(output.getStackInSlot(64).getCount(), 4, "one shared output budget is delivered");
            helper.succeed();
        } finally {
            DEVICES.remove(first);
            DEVICES.remove(second);
            DEVICES.remove(target);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void holdsFeedWhenLaterMachineBatchesHaveNothingToDeliver(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var locations = new ArrayList<BlockPos>();
        try {
            var source = chest(helper, SOURCE);
            source.setItem(0, new ItemStack(Items.RAW_IRON, 8));
            var output = chest(helper, TARGET);
            fill(output);
            var data = new LiveLineData();
            var line = copperMachineLine(helper, data, owner, Direction.UP);
            for (int i = 0; i < 5; i++) {
                var relative = MACHINE.above(i);
                locations.add(relative);
                var outlet = new ItemStackHandler(1);
                if (i == 0) outlet.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 4));
                addCopperMachine(helper, relative, new ItemStackHandler(1), outlet);
                if (i > 0) LiveLineService.toggleMachineMember(owner, data, line, helper.absolutePos(relative));
            }
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.BLOCKED, "a later dry batch does not clear the full output");
            helper.assertValueEqual(line.feed.result.status(), Status.HELD, "feed stays held on the dry batch");
            helper.assertValueEqual(source.getItem(0).getCount(), 8, "no source input is taken while output is blocked");

            output.setItem(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.MOVED, "opening the chest lets the blocked stock out");
            helper.assertValueEqual(line.feed.result.status(), Status.MOVED, "successful delivery releases feed");
            helper.succeed();
        } finally {
            clearCopperMachines(helper, locations);
            owner.discard();
        }
    }

    private static ItemStackHandler simulatedRecipePort(int slots, BiPredicate<Integer, ItemStack> recipe) {
        return new ItemStackHandler(slots) {
            // Deliberately inherit the permissive isItemValid used by sided proxies.
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                return recipe.test(slot, stack) ? super.insertItem(slot, stack, simulate) : stack;
            }
        };
    }

    private static void addCopperMachine(GameTestHelper helper, BlockPos relative, ItemStackHandler input, ItemStackHandler output) {
        helper.setBlock(relative, Blocks.COPPER_BLOCK);
        DEVICES.put(helper.absolutePos(relative), new DeviceFixture(input, output, null, null));
    }

    private static void clearCopperMachines(GameTestHelper helper, List<BlockPos> locations) {
        for (var relative : locations) {
            DEVICES.remove(helper.absolutePos(relative));
            helper.setBlock(relative, Blocks.AIR);
        }
    }

    private static LiveLineData.Line copperMachineLine(GameTestHelper helper, LiveLineData data, ServerPlayer owner, Direction targetFace) {
        var line = data.edit(owner.getUUID());
        line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
        line.target = new Endpoint(helper.absolutePos(TARGET), targetFace);
        line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.withDefaultNamespace("copper_block"));
        line.machineInputSide = Direction.WEST;
        line.machineOutputSide = Direction.EAST;
        line.route = Route.FURNACE;
        return line;
    }

    @GameTest(template = "line_test")
    public static void visitsLateSlotsInLargeHandlersWithoutAnUnboundedScan(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var sourcePos = helper.absolutePos(SOURCE);
        var targetPos = helper.absolutePos(TARGET);
        try {
            helper.setBlock(SOURCE, Blocks.COPPER_BLOCK);
            helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
            int[] probes = {0};
            var extractOnlyAtTail = new ItemStackHandler(128) {
                @Override
                public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (simulate) probes[0]++;
                    return super.extractItem(slot, amount, simulate);
                }
            };
            var insertOnlyAtTail = new ItemStackHandler(128) {
                @Override
                public boolean isItemValid(int slot, ItemStack stack) { return slot == 96; }
            };
            extractOnlyAtTail.setStackInSlot(80, new ItemStack(Items.GOLD_INGOT, 8));
            DEVICES.put(sourcePos, new DeviceFixture(null, extractOnlyAtTail, null, null));
            DEVICES.put(targetPos, new DeviceFixture(insertOnlyAtTail, null, null, null));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(sourcePos, Direction.EAST);
            line.target = new Endpoint(targetPos, Direction.WEST);
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.SEARCHING, "stop after the initial slot window");
            helper.assertTrue(probes[0] > 0 && probes[0] <= 64, "the first turn probes no more than one window");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.SEARCHING, "continue looking for a receptive destination slot");
            helper.assertValueEqual(extractOnlyAtTail.getStackInSlot(80).getCount(), 8, "no extraction until the target can take items");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.MOVED, "late source and destination slots meet on the rotation");
            helper.assertTrue(extractOnlyAtTail.getStackInSlot(80).isEmpty(), "successful source extraction");
            helper.assertValueEqual(insertOnlyAtTail.getStackInSlot(96).getCount(), 8, "all items reached the late destination slot");
            helper.succeed();
        } finally {
            DEVICES.remove(sourcePos);
            DEVICES.remove(targetPos);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void inspectsAndRemovesAMissingMemberWithoutTouchingInventory(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            chest(helper, SOURCE);
            chest(helper, TARGET);
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            for (int i = 1; i <= 6; i++) {
                var position = SOURCE.above(i);
                chest(helper, position).setItem(0, new ItemStack(Items.IRON_INGOT, 4));
                line.additionalSources.add(new Endpoint(helper.absolutePos(position), Direction.UP));
            }
            var retained = line.sourceAt(1);
            var missing = line.sourceAt(6);
            helper.setBlock(SOURCE.above(6), Blocks.AIR);
            LiveLineService.refreshMembers(owner, line, GroupKind.SOURCE);
            var rows = line.memberDetails(GroupKind.SOURCE);
            helper.assertValueEqual(rows.size(), 7, "all bindings are available immediately");
            helper.assertValueEqual(rows.get(1).availability(), Availability.AVAILABLE, "first checked member");
            helper.assertValueEqual(rows.get(6).availability(), Availability.UNKNOWN, "unprobed member remains unknown");
            LiveLineService.refreshMembers(owner, line, GroupKind.SOURCE);
            helper.assertValueEqual(line.memberDetails(GroupKind.SOURCE).get(6).availability(), Availability.MISSING, "next page of checks finds missing block");
            helper.assertFalse(line.running, "inspecting a paused line never starts transport");
            helper.assertValueEqual(((ChestBlockEntity) helper.getBlockEntity(SOURCE.above())).getItem(0).getCount(),
                    4, "inspection does not extract inventory");
            helper.assertValueEqual(LiveLineService.removeMember(data, line, line.source, GroupKind.SOURCE),
                    LiveLineNetwork.MemberEdit.NOT_MEMBER, "the primary cannot be removed here");
            helper.assertValueEqual(LiveLineService.removeMember(data, line, new Endpoint(missing.pos(), Direction.DOWN), GroupKind.SOURCE),
                    LiveLineNetwork.MemberEdit.NOT_MEMBER, "a stale face cannot remove a binding");
            line.output.pending = new ItemStack(Items.STICK);
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.SOURCE),
                    LiveLineNetwork.MemberEdit.PENDING, "buffered items prevent removal");
            line.output.pending = ItemStack.EMPTY;
            LiveLineService.start(line);
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.SOURCE),
                    LiveLineNetwork.MemberEdit.REMOVED, "missing block need not be reachable to unbind");
            helper.assertFalse(line.running, "accepted removal pauses transport");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertFalse(restored.additionalSources.contains(missing), "removed member remains unbound after load");
            helper.assertTrue(restored.additionalSources.contains(retained), "other members are preserved");
            helper.succeed();
        } finally {
            for (int i = 1; i <= 6; i++) helper.setBlock(SOURCE.above(i), Blocks.AIR);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void inputGroupSkipsBrokenMembersWithoutGrowingTheBudget(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var second = SOURCE.east(2);
            var third = SOURCE.east(4);
            var primary = chest(helper, SOURCE);
            var alternate = chest(helper, second);
            var thirdChest = chest(helper, third);
            var output = chest(helper, TARGET);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            var secondary = new Endpoint(helper.absolutePos(second), Direction.UP);
            var other = new Endpoint(helper.absolutePos(third), Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, line.target), "group_overlap",
                    "the output cannot also supply itself");
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, secondary), "group_added", "add member");
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, other), "group_added", "add third member");
            alternate.setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            thirdChest.setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertTrue(primary.isEmpty(), "empty primary is skipped");
            helper.assertValueEqual(output.getItem(0).getCount(), 8, "only one line budget is moved");
            helper.assertValueEqual(alternate.getItem(0).getCount(), 8, "the first available member supplied items");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(thirdChest.getItem(0).getCount(), 8, "rotation grants the next member a turn");
            helper.setBlock(SOURCE, Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(output.getItem(0).getCount(), 24, "other members keep feeding after a fault");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).group().lastFault(), line.source.pos(), "diagnosis identifies the missing member");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(restored.snapshot(helper.getLevel().getGameTime()).group().members(), 3, "membership persisted");
            helper.assertFalse(restored.running, "a restored group stays stopped");
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, secondary), "group_removed",
                    "repeat targeting removes a member");
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).group().members(), 2, "the remaining devices stay bound");
            helper.assertFalse(line.running, "changing membership pauses transport");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void aSixtyFourMemberGroupFindsLateStockWithBoundedProbes(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var created = new java.util.ArrayList<BlockPos>();
        try {
            chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            for (int i = 1; i < 64; i++) {
                var relative = SOURCE.above(i);
                created.add(relative);
                var member = chest(helper, relative);
                if (i == 63) member.setItem(0, new ItemStack(Items.IRON_INGOT, 12));
                helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line,
                        new Endpoint(helper.absolutePos(relative), Direction.UP)), "group_added", "member " + i);
            }
            helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).group().members(), 64, "the primary counts toward the group limit");
            var extra = SOURCE.above(64);
            created.add(extra);
            chest(helper, extra);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line,
                    new Endpoint(helper.absolutePos(extra), Direction.UP)), "group_full", "member 65 is rejected");

            LiveLineService.start(line);
            for (int i = 0; i < 15; i++) {
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).status(), Status.SEARCHING, "more members remain to be checked");
                helper.assertTrue(output.isEmpty(), "one cycle cannot scan the entire group");
            }
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(output.getItem(0).getCount(), 8, "the last member gets a turn");
            helper.assertValueEqual(((ChestBlockEntity) helper.getBlockEntity(SOURCE.above(63))).getItem(0).getCount(), 4,
                    "a large group retains the original line budget");
            helper.succeed();
        } finally {
            created.forEach(relative -> helper.setBlock(relative, Blocks.AIR));
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void priorityOutputsSpillPastFullAndMissingMembers(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            helper.setBlock(SOURCE, Blocks.BARREL);
            BarrelBlockEntity input = helper.getBlockEntity(SOURCE);
            var primary = chest(helper, TARGET);
            var secondary = chest(helper, TARGET.above());
            var alternate = chest(helper, TARGET.above(2));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            var second = new Endpoint(helper.absolutePos(TARGET.above()), Direction.UP);
            var third = new Endpoint(helper.absolutePos(TARGET.above(2)), Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, second), "target_group_added",
                    "bind the first overflow member");
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, third), "target_group_added",
                    "bind the second overflow member");
            input.setItem(0, new ItemStack(Items.IRON_INGOT, 40));
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(primary.getItem(0).getCount(), 8, "priority starts at the primary");
            helper.assertTrue(secondary.isEmpty() && alternate.isEmpty(), "a later member waits for overflow");
            fill(primary);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(secondary.getItem(0).getCount(), 8, "priority spills to the first available member");
            helper.assertTrue(alternate.isEmpty(), "the last member remains unused");
            helper.setBlock(TARGET.above(), Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(alternate.getItem(0).getCount(), 8, "a broken member does not prevent delivery");
            LiveLineService.inspect(owner, line);
            var snapshot = line.snapshot(helper.getLevel().getGameTime());
            helper.assertValueEqual(snapshot.targetGroup().lastFault(), second.pos(), "fault identifies the skipped device");
            helper.assertValueEqual(snapshot.targetGroup().fault(), Availability.MISSING, "fault reason comes from the probe");
            helper.assertValueEqual(snapshot.sourceBlockId(), ResourceLocation.withDefaultNamespace("barrel"), "actual input icon ID");
            helper.assertValueEqual(snapshot.targetBlockId(), ResourceLocation.withDefaultNamespace("chest"), "actual primary output icon ID");
            var frame = new RegistryFriendlyByteBuf(Unpooled.buffer(), helper.getLevel().registryAccess());
            try {
                LiveLineNetwork.Snapshot.CODEC.encode(frame, snapshot);
                helper.assertValueEqual(LiveLineNetwork.Snapshot.CODEC.decode(frame), snapshot, "target group and icon IDs survive the wire");
                helper.assertValueEqual(frame.readableBytes(), 0, "v12 snapshot consumed");
                var details = new LiveLineNetwork.MemberDetails(line.memberDetails(GroupKind.TARGET), false,
                        MemberEdit.NONE, line.id, GroupKind.TARGET);
                frame.clear();
                LiveLineNetwork.MemberDetails.CODEC.encode(frame, details);
                helper.assertValueEqual(LiveLineNetwork.MemberDetails.CODEC.decode(frame), details, "target members keep their group and sides");
                helper.assertValueEqual(frame.readableBytes(), 0, "v12 member details consumed");
                var request = new LiveLineNetwork.MemberRequest(second, line.id, GroupKind.TARGET);
                frame.clear();
                LiveLineNetwork.MemberRequest.CODEC.encode(frame, request);
                helper.assertValueEqual(LiveLineNetwork.MemberRequest.CODEC.decode(frame), request, "target removal is scoped to the requested group and line");
                helper.assertValueEqual(frame.readableBytes(), 0, "v12 member request consumed");
            } finally {
                frame.release();
            }
            fill(alternate);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.BLOCKED, "both remaining destinations are full");
            helper.assertValueEqual(input.getItem(0).getCount(), 16, "blocked transfer leaves stock intact");
            primary.setItem(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(primary.getItem(0).getCount(), 8, "priority returns to the primary when it frees up");
            primary.clearContent();
            helper.setBlock(TARGET, Blocks.AIR);
            LiveLineService.inspect(owner, line);
            helper.assertTrue(line.snapshot(helper.getLevel().getGameTime()).targetBlockId() == null,
                    "unavailable primary output has no icon ID");
            alternate.setItem(0, ItemStack.EMPTY);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(alternate.countItem(Items.IRON_INGOT), 8, "a missing primary does not prevent delivery");
            helper.succeed();
        } finally {
            helper.setBlock(TARGET.above(), Blocks.AIR);
            helper.setBlock(TARGET.above(2), Blocks.AIR);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void priorityChecksLateSlotsBeforeSpilling(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var target = helper.absolutePos(TARGET);
        try {
            var input = chest(helper, SOURCE);
            input.setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
            var inventory = new ItemStackHandler(128);
            for (int slot = 0; slot < 64; slot++) inventory.setStackInSlot(slot, new ItemStack(Items.COBBLESTONE, 64));
            UNSIDED_INVENTORIES.put(target, inventory);
            var secondary = chest(helper, TARGET.above());
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(target, Direction.UP);
            LiveLineService.toggleTargetMember(owner, data, line, new Endpoint(helper.absolutePos(TARGET.above()), Direction.UP));
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.SEARCHING, "an unsearched slot is not proof that the primary is full");
            helper.assertTrue(secondary.isEmpty(), "priority does not spill during a partial search");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(inventory.getStackInSlot(64).getCount(), 8, "the next window in the primary takes the delivery");
            helper.assertTrue(secondary.isEmpty(), "priority is retained across slot windows");
            helper.succeed();
        } finally {
            UNSIDED_INVENTORIES.remove(target);
            helper.setBlock(TARGET.above(), Blocks.AIR);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void pendingOutputCanReachTheNextMemberWithoutAnotherExtraction(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var target = helper.absolutePos(TARGET);
        try {
            var input = chest(helper, SOURCE);
            input.setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            helper.setBlock(TARGET, Blocks.COPPER_BLOCK);
            var inventory = new ItemStackHandler(1) {
                @Override
                public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (simulate) return super.insertItem(slot, stack, true);
                    int room = Math.min(stack.getCount(), Math.max(0, 3 - getStackInSlot(slot).getCount()));
                    return room == 0 ? stack : stack.copyWithCount(stack.getCount() - room
                            + super.insertItem(slot, stack.copyWithCount(room), false).getCount());
                }
            };
            UNSIDED_INVENTORIES.put(target, inventory);
            var secondary = chest(helper, TARGET.above());
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(target, Direction.UP);
            LiveLineService.toggleTargetMember(owner, data, line, new Endpoint(helper.absolutePos(TARGET.above()), Direction.UP));
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.pendingCount(), 5, "three items arrived, five are waiting after the short write");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.pendingCount(), 0, "the fallback takes the buffered remainder");
            helper.assertValueEqual(secondary.countItem(Items.IRON_INGOT), 5, "only pending items reached the fallback");
            helper.assertValueEqual(input.countItem(Items.IRON_INGOT), 8, "the fallback never re-extracts");
            helper.succeed();
        } finally {
            UNSIDED_INVENTORIES.remove(target);
            helper.setBlock(TARGET.above(), Blocks.AIR);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void targetGroupBoundsItsSweepAndProtectsBindings(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var level = helper.getLevel();
        var created = new ArrayList<BlockPos>();
        try {
            var input = chest(helper, SOURCE);
            input.setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            ItemStackHandler last = null;
            for (int i = 0; i <= 64; i++) {
                var relative = TARGET.above(i);
                created.add(relative);
                helper.setBlock(relative, Blocks.COPPER_BLOCK);
                var member = new Endpoint(helper.absolutePos(relative), Direction.UP);
                var inventory = new ItemStackHandler(1);
                if (i < 63) inventory.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
                UNSIDED_INVENTORIES.put(member.pos(), inventory);
                if (i == 0) continue;
                helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, member),
                        i == 64 ? "target_group_full" : "target_group_added", "target member " + (i + 1));
                if (i == 63) last = inventory;
            }
            helper.assertValueEqual(line.targetCount(), 64, "the primary target occupies a slot");
            LiveLineService.refreshMembers(owner, line, GroupKind.TARGET);
            var rows = line.memberDetails(GroupKind.TARGET);
            helper.assertValueEqual(rows.get(3).availability(), Availability.AVAILABLE, "last inspected member in the first batch");
            helper.assertValueEqual(rows.get(4).availability(), Availability.UNKNOWN, "fifth member still unchecked");
            LiveLineService.start(line);
            for (int cycle = 0; cycle < 15; cycle++) {
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.output.result.status(), Status.SEARCHING, "there are still unsearched outputs");
                helper.assertTrue(last.getStackInSlot(0).isEmpty(), "the last target was not probed early");
            }
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(last.getStackInSlot(0).getCount(), 8, "the last output receives one cycle's budget");
            var missing = line.targetAt(1);
            helper.setBlock(TARGET.above(), Blocks.AIR);
            helper.assertValueEqual(LiveLineService.removeMember(data, line, line.target, GroupKind.TARGET),
                    MemberEdit.NOT_MEMBER, "the inspector cannot remove the primary");
            helper.assertValueEqual(LiveLineService.removeMember(data, line, new Endpoint(missing.pos(), Direction.DOWN), GroupKind.TARGET),
                    MemberEdit.NOT_MEMBER, "a stale face does not remove a binding");
            line.output.pending = new ItemStack(Items.IRON_INGOT, 2);
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.TARGET),
                    MemberEdit.PENDING, "pending items protect membership");
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, missing),
                    "pending", "the shortcut cannot remove a member while items are buffered");
            LiveLineService.cycleTargetDistribution(data, line);
            helper.assertTrue(line.running && line.pendingCount() == 2, "changing the mode keeps the run state and buffered stacks");
            var roundTrip = LiveLineData.load(data.save(new CompoundTag(), level.registryAccess()), level.registryAccess())
                    .find(owner.getUUID());
            helper.assertValueEqual(roundTrip.distribution, TargetDistribution.ROUND_ROBIN, "mode persists");
            helper.assertValueEqual(roundTrip.additionalTargets, line.additionalTargets, "saved target faces and order persist");
            helper.assertValueEqual(roundTrip.pendingCount(), 2, "saved target group retains pending stacks");
            helper.assertFalse(roundTrip.running, "lines stay paused after load");
            line.output.pending = ItemStack.EMPTY;
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.TARGET),
                    MemberEdit.REMOVED, "a broken device can be unbound");
            helper.assertFalse(line.running, "member edit pauses the line");
            var saved = data.save(new CompoundTag(), level.registryAccess());
            var tag = savedLine(saved);
            var entries = tag.getList("additional_targets", Tag.TAG_COMPOUND);
            entries.add(legacyEndpoint(line.source));
            entries.add(legacyEndpoint(line.targetAt(1)));
            entries.add(legacyEndpoint(new Endpoint(line.target.pos().above(129), Direction.UP)));
            entries.add(legacyEndpoint(new Endpoint(helper.absolutePos(TARGET.above(64)), Direction.UP)));
            tag.putString("target_distribution", "future_mode");
            var sanitized = LiveLineData.load(saved, level.registryAccess()).find(owner.getUUID());
            helper.assertValueEqual(sanitized.targetCount(), 64, "reject overlaps and out-of-range entries without truncating valid entries");
            helper.assertFalse(sanitized.additionalTargets.contains(missing), "removed binding remains absent");
            helper.assertValueEqual(sanitized.distribution, TargetDistribution.PRIORITY, "unknown modes fall back to priority");
            tag.remove("additional_targets");
            tag.remove("target_distribution");
            var upgraded = LiveLineData.load(saved, level.registryAccess()).find(owner.getUUID());
            helper.assertValueEqual(upgraded.targetCount(), 1, "pre-v12 multi-line save retains only its primary");
            helper.assertValueEqual(upgraded.distribution, TargetDistribution.PRIORITY, "pre-v12 mode defaults to priority");
            helper.succeed();
        } finally {
            for (var relative : created) {
                UNSIDED_INVENTORIES.remove(helper.absolutePos(relative));
                helper.setBlock(relative, Blocks.AIR);
            }
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void pairedGroupsFindCompatibleMembersAndRejectOverlappingBindings(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var alternate = TARGET.above(4);
        var lastPos = helper.absolutePos(alternate);
        try {
            var main = chest(helper, SOURCE);
            var second = chest(helper, SOURCE.above());
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            var member = new Endpoint(helper.absolutePos(SOURCE.above()), Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, member), "group_added", "add a second source");
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, member), "group_overlap",
                    "an input member cannot also be an output");
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line,
                    new Endpoint(line.target.pos().above(129), Direction.UP)), "too_far", "reject remote target");
            for (int i = 0; i < 4; i++) {
                fill(chest(helper, TARGET.above(i)));
                if (i > 0) helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line,
                        new Endpoint(helper.absolutePos(TARGET.above(i)), Direction.UP)), "target_group_added", "add full target");
            }
            helper.setBlock(alternate, Blocks.COPPER_BLOCK);
            var selective = new ItemStackHandler(1) {
                @Override
                public boolean isItemValid(int slot, ItemStack stack) { return stack.is(Items.GOLD_INGOT); }
            };
            UNSIDED_INVENTORIES.put(lastPos, selective);
            var last = new Endpoint(lastPos, Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleTargetMember(owner, data, line, last), "target_group_added", "add selective target");
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, last), "group_overlap",
                    "an output member cannot also be an input");
            main.setItem(0, new ItemStack(Items.IRON_INGOT, 8));
            second.setItem(0, new ItemStack(Items.GOLD_INGOT, 8));
            LiveLineService.start(line);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.output.result.status(), Status.SEARCHING, "early full outputs do not prove the group is blocked");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(selective.getStackInSlot(0).getCount(), 8, "the later output finds the compatible source");
            helper.assertTrue(second.isEmpty(), "only the compatible source was extracted");
            helper.assertValueEqual(main.getItem(0).getCount(), 8, "incompatible input stays in place");
            helper.succeed();
        } finally {
            for (int i = 1; i <= 4; i++) helper.setBlock(TARGET.above(i), Blocks.AIR);
            helper.setBlock(SOURCE.above(), Blocks.AIR);
            UNSIDED_INVENTORIES.remove(lastPos);
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void eightLinesWithSixtyFourTargetsGiveEveryOpenMemberATurn(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var data = LiveLineData.get(helper.getLevel());
        var owned = data.editLines(owner.getUUID());
        var created = new ArrayList<BlockPos>();
        var sources = new ArrayList<BarrelBlockEntity>();
        var targets = new ArrayList<List<BarrelBlockEntity>>();
        try {
            for (int lane = 0; lane < 8; lane++) {
                if (lane > 0) helper.assertTrue(owned.create(), "create line " + (lane + 1));
                var line = owned.active();
                var base = new BlockPos(1 + 2 * (lane % 4), 1, 1 + lane / 4);
                var input = barrel(helper, base, created);
                sources.add(input);
                for (int slot = 0; slot < 6; slot++) input.setItem(slot, new ItemStack(Items.IRON_INGOT, 64));
                line.source = new Endpoint(helper.absolutePos(base), Direction.UP);
                var outputs = new ArrayList<BarrelBlockEntity>();
                targets.add(outputs);
                for (int index = 0; index < 64; index++) {
                    var relative = base.above(index + 1);
                    var output = barrel(helper, relative, created);
                    outputs.add(output);
                    if (index % 2 != 0) fill(output);
                    var endpoint = new Endpoint(helper.absolutePos(relative), Direction.UP);
                    if (index == 0) line.target = endpoint;
                    else line.additionalTargets.add(endpoint);
                }
                LiveLineService.cycleTargetDistribution(data, line);
                helper.assertFalse(line.running, "policy edit must not start a paused line");
                LiveLineService.start(line);
            }
            var players = List.of(owner);
            long totalNanos = 0, maxNanos = 0;
            for (int round = 0; round < 40; round++) {
                long start = System.nanoTime();
                LiveLineService.runScheduledLines(players);
                long elapsed = System.nanoTime() - start;
                totalNanos += elapsed;
                maxNanos = Math.max(maxNanos, elapsed);
                for (var line : owned.all()) {
                    helper.assertValueEqual(line.output.result.moved(), 8, "each scheduled line moves up to eight items");
                }
            }
            int delivered = 0;
            for (int lane = 0; lane < 8; lane++) {
                int moved = 0;
                for (int index = 0; index < 64; index++) {
                    var output = targets.get(lane).get(index);
                    int count = output.countItem(Items.IRON_INGOT);
                    int expected = index % 2 != 0 ? 0 : index < 16 ? 16 : 8;
                    helper.assertValueEqual(count, expected, "round robin turns at output " + index);
                    moved += count;
                }
                helper.assertValueEqual(moved, 320, "forty cycles serve each line");
                helper.assertValueEqual(moved + sources.get(lane).countItem(Items.IRON_INGOT), 384, "items conserved on line " + lane);
                delivered += moved;
            }
            LogUtils.getLogger().info("Alpha.18 baseline: 8 lines x 64 targets, 40 cycles, {} items, avg {} ms/cycle, max {} ms",
                    delivered, totalNanos / 40_000_000.0, maxNanos / 1_000_000.0);
            helper.succeed();
        } finally {
            for (var line : owned.all()) line.stop();
            sources.forEach(Container::clearContent);
            targets.forEach(group -> group.forEach(Container::clearContent));
            created.forEach(relative -> helper.setBlock(relative, Blocks.AIR));
            owner.discard();
        }
    }

    private static void fill(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            container.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
        }
    }

    @GameTest(template = "line_test", timeoutTicks = 155)
    public static void roundsFeedAndOutputAcrossTwoActiveBlastFurnaces(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var second = MACHINE.south();
        var different = MACHINE.south(2);
        helper.setBlock(MACHINE, Blocks.BLAST_FURNACE);
        helper.setBlock(second, Blocks.BLAST_FURNACE);
        helper.setBlock(different, Blocks.FURNACE);
        BlastFurnaceBlockEntity firstFurnace = helper.getBlockEntity(MACHINE);
        BlastFurnaceBlockEntity secondFurnace = helper.getBlockEntity(second);
        firstFurnace.setItem(1, new ItemStack(Items.COAL, 2));
        secondFurnace.setItem(1, new ItemStack(Items.COAL, 2));
        var input = chest(helper, SOURCE);
        input.setItem(0, new ItemStack(Items.RAW_IRON, 8));
        var output = chest(helper, TARGET);
        var data = new LiveLineData();
        var line = data.edit(owner.getUUID());
        line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
        line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
        var secondary = helper.absolutePos(second);
        helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, secondary),
                "machine_group_needs_machine", "a primary is required");
        helper.assertValueEqual(LiveLineService.bindEndpoint(owner, data, line, Action.BIND_MACHINE,
                new Endpoint(helper.absolutePos(MACHINE), Direction.NORTH)), "machine_bound", "bind primary");
        LiveLineService.start(line);
        helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, helper.absolutePos(different)),
                "machine_group_type", "a smelting furnace cannot join a blast furnace group");
        helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, line.target.pos()), "group_overlap",
                "an output cannot be used as a machine");
        helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, secondary.above(129)), "too_far",
                "bound devices must remain within range");
        helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, secondary),
                "machine_group_added", "add another blast furnace");
        helper.assertFalse(line.running, "adding a member pauses transport");
        helper.assertValueEqual(LiveLineService.bindEndpoint(owner, data, line, Action.BIND_MACHINE,
                new Endpoint(helper.absolutePos(different), Direction.NORTH)), "machine_group_type",
                "rebinding cannot change the type of existing members");
        LiveLineService.start(line);
        LiveLineService.runCycle(owner, data, line);
        helper.assertValueEqual(firstFurnace.getItem(0).getCount(), 4, "first furnace takes one cycle's budget");
        helper.assertTrue(secondFurnace.getItem(0).isEmpty(), "first cycle cannot feed eight items");
        LiveLineService.runCycle(owner, data, line);
        helper.assertValueEqual(secondFurnace.getItem(0).getCount(), 4, "second furnace takes the next turn");
        helper.assertTrue(input.isEmpty(), "source delivered eight items in two cycles");

        helper.runAfterDelay(115, () -> {
            try {
                helper.assertTrue(firstFurnace.getItem(2).is(Items.IRON_INGOT)
                        && secondFurnace.getItem(2).is(Items.IRON_INGOT), "both furnaces actually cook in parallel");
                fill(output);
                input.setItem(0, new ItemStack(Items.RAW_IRON, 2));
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.feed.result.status(), Status.HELD, "output blockage holds the full feed leg");
                helper.assertValueEqual(input.getItem(0).getCount(), 2, "input stays put under backpressure");
                output.setItem(0, ItemStack.EMPTY);
                LiveLineService.runCycle(owner, data, line);
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(output.getItem(0).getCount(), 2, "output visits both furnaces");
                helper.assertTrue(firstFurnace.getItem(2).isEmpty() && secondFurnace.getItem(2).isEmpty(),
                        "both result slots are drained");

                helper.setBlock(MACHINE, Blocks.AIR);
                input.setItem(0, new ItemStack(Items.RAW_IRON, 2));
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.feed.result.moved(), 2, "healthy member still takes stock after the primary breaks");
                helper.assertValueEqual(line.lastMachineFault, line.machine, "fault attributed to missing primary");
                helper.assertValueEqual(line.machineState, MachineState.LIT, "the active backup keeps the group lit");
                helper.succeed();
            } finally {
                owner.discard();
            }
        });
    }

    @GameTest(template = "line_test")
    public static void boundsMachineProbesAndProtectsMachineMembership(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var created = new ArrayList<BlockPos>();
        try {
            chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(helper.absolutePos(MACHINE), LiveLineData.FURNACE);
            line.route = Route.FURNACE;
            for (int i = 0; i <= 64; i++) {
                var relative = MACHINE.above(i);
                created.add(relative);
                helper.setBlock(relative, Blocks.FURNACE);
                if (i == 0) continue;
                helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, helper.absolutePos(relative)),
                        i == 64 ? "machine_group_full" : "machine_group_added", "machine " + (i + 1));
            }
            helper.assertValueEqual(line.machineCount(), 64, "count includes the primary");
            var nearLateMachine = new Endpoint(helper.absolutePos(MACHINE.above(64)), Direction.UP);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line,
                    new Endpoint(line.machineAt(63), Direction.UP)), "group_overlap",
                    "an existing machine cannot also be an input");
            helper.assertValueEqual(LiveLineService.bindEndpoint(owner, data, line, Action.BIND_TARGET,
                    new Endpoint(line.machineAt(63), Direction.DOWN)), "group_overlap",
                    "rebinding an output cannot overlap a machine");
            var distantPos = helper.absolutePos(SOURCE.north(122));
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, new Endpoint(distantPos, Direction.UP)),
                    "too_far", "new source must be close to the last machine, not only the primary");

            FurnaceBlockEntity last = helper.getBlockEntity(MACHINE.above(63));
            last.setItem(2, new ItemStack(Items.IRON_INGOT, 6));
            LiveLineService.start(line);
            int cycles = 0;
            while (++cycles <= 24 && output.isEmpty()) {
                int before = line.machineAvailability.size();
                LiveLineService.runCycle(owner, data, line);
                helper.assertTrue(line.machineAvailability.size() - before <= 4, "at most four machines probed each cycle");
                if (cycles < 16) helper.assertTrue(output.isEmpty(), "late stock cannot be found by an unbounded scan");
            }
            helper.assertValueEqual(output.getItem(0).getCount(), 4, "bounded scanning reaches late stock with the usual budget");
            helper.assertValueEqual(last.getItem(2).getCount(), 2, "remainder stays in the machine");

            helper.setBlock(MACHINE.above(), Blocks.AIR);
            helper.setBlock(MACHINE.above(2), Blocks.AIR);
            LiveLineService.refreshMembers(owner, line, GroupKind.MACHINE);
            var rows = line.memberDetails(GroupKind.MACHINE);
            var missing = rows.get(1).endpoint();
            helper.assertValueEqual(rows.get(1).availability(), Availability.MISSING, "inspector diagnoses missing machine");
            helper.assertValueEqual(line.lastMachineFault, rows.get(2).endpoint().pos(), "most recent fault is shown");
            helper.setBlock(MACHINE.above(2), Blocks.FURNACE);
            for (int i = 0; i < 16; i++) LiveLineService.refreshMembers(owner, line, GroupKind.MACHINE);
            helper.assertValueEqual(line.lastMachineFault, missing.pos(), "clearing one fault leaves the other visible");
            helper.assertValueEqual(LiveLineService.removeMember(data, line, rows.getFirst().endpoint(), GroupKind.MACHINE),
                    MemberEdit.NOT_MEMBER, "the primary is protected");
            helper.assertValueEqual(LiveLineService.removeMember(data, line, new Endpoint(missing.pos(), Direction.DOWN), GroupKind.MACHINE),
                    MemberEdit.NOT_MEMBER, "a stale input face cannot remove a member");
            line.feed.pending = new ItemStack(Items.RAW_IRON, 2);
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.MACHINE),
                    MemberEdit.PENDING, "pending items guard inspector removal");
            helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, missing.pos()), "pending",
                    "pending items guard shortcut removal");
            helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, nearLateMachine.pos()), "pending",
                    "pending items guard shortcut additions");
            helper.assertValueEqual(LiveLineService.clearMachine(data, line), "pending", "pending items guard clearing the array");
            var regs = helper.getLevel().registryAccess();
            var saved = data.save(new CompoundTag(), regs);
            var restored = LiveLineData.load(saved, regs).find(owner.getUUID());
            helper.assertValueEqual(restored.additionalMachines, line.additionalMachines, "saved member locations stay ordered");
            helper.assertValueEqual(restored.pendingCount(), 2, "reload keeps the pending feed");
            helper.assertFalse(restored.running, "an array never restarts automatically");
            var tag = savedLine(saved);
            var positions = tag.getList("additional_machines", Tag.TAG_LONG);
            positions.add(LongTag.valueOf(line.machine.asLong()));
            positions.add(LongTag.valueOf(line.machine.above(129).asLong()));
            helper.assertValueEqual(LiveLineData.load(saved, regs).find(owner.getUUID()).machineCount(), 64, "saved cap includes primary");
            tag.remove("additional_machines");
            helper.assertValueEqual(LiveLineData.load(saved, regs).find(owner.getUUID()).machineCount(), 1,
                    "old saves without the list keep their primary machine");

            var details = new LiveLineNetwork.MemberDetails(rows, true, MemberEdit.NONE, line.id, GroupKind.MACHINE);
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), regs);
            try {
                LiveLineNetwork.MemberDetails.CODEC.encode(buf, details);
                helper.assertValueEqual(LiveLineNetwork.MemberDetails.CODEC.decode(buf), details, "v13 machine rows round trip");
                helper.assertValueEqual(buf.readableBytes(), 0, "machine rows fully consumed");
                var request = new LiveLineNetwork.MemberRequest(missing, line.id, GroupKind.MACHINE);
                LiveLineNetwork.MemberRequest.CODEC.encode(buf, request);
                helper.assertValueEqual(LiveLineNetwork.MemberRequest.CODEC.decode(buf), request, "v13 machine removal round trip");
            } finally {
                buf.release();
            }
            line.feed.pending = ItemStack.EMPTY;
            helper.assertValueEqual(LiveLineService.removeMember(data, line, missing, GroupKind.MACHINE),
                    MemberEdit.REMOVED, "a removed block can be unbound");
            helper.assertFalse(line.running, "removing a member pauses the line");
            helper.assertValueEqual(line.machineCount(), 63, "remaining machines stay bound");
            helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, nearLateMachine.pos()),
                    "machine_group_added", "capacity can be reused");
            helper.assertValueEqual(LiveLineService.toggleMachineMember(owner, data, line, nearLateMachine.pos()),
                    "machine_group_removed", "a repeated shortcut removes an attached machine");
            helper.assertValueEqual(LiveLineService.clearMachine(data, line), "machine_cleared", "clear the primary and group");
            helper.assertTrue(line.additionalMachines.isEmpty() && line.machineAvailability.isEmpty(),
                    "clearing removes membership and diagnostics");
            helper.assertValueEqual(line.route, Route.DIRECT, "clearing returns the line to the direct route");
            helper.succeed();
        } finally {
            created.forEach(relative -> helper.setBlock(relative, Blocks.AIR));
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void rotatesSparseInputsIndependentlyForEachMachine(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var first = helper.absolutePos(MACHINE);
        var second = helper.absolutePos(MACHINE.south());
        try {
            helper.setBlock(MACHINE, Blocks.COPPER_BLOCK);
            helper.setBlock(MACHINE.south(), Blocks.COPPER_BLOCK);
            var ironOnly = new ItemStackHandler(1) {
                @Override
                public boolean isItemValid(int slot, ItemStack stack) { return stack.is(Items.RAW_IRON); }
            };
            var goldOnly = new ItemStackHandler(1) {
                @Override
                public boolean isItemValid(int slot, ItemStack stack) { return stack.is(Items.RAW_GOLD); }
            };
            DEVICES.put(first, new DeviceFixture(ironOnly, new ItemStackHandler(1), null, null));
            DEVICES.put(second, new DeviceFixture(goldOnly, new ItemStackHandler(1), null, null));
            chest(helper, TARGET);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(first, ResourceLocation.withDefaultNamespace("copper_block"));
            line.machineInputSide = Direction.WEST;
            line.machineOutputSide = Direction.EAST;
            line.route = Route.FURNACE;
            LiveLineService.toggleMachineMember(owner, data, line, second);
            for (int i = 0; i < 8; i++) {
                var pos = SOURCE.above(i);
                var chest = chest(helper, pos);
                chest.setItem(0, new ItemStack(i == 7 ? Items.RAW_IRON : i == 0 ? Items.RAW_GOLD : Items.STICK, 4));
                if (i > 0) LiveLineService.toggleSourceMember(owner, data, line, new Endpoint(helper.absolutePos(pos), Direction.UP));
            }
            LiveLineService.start(line);
            for (int i = 0; i < 8; i++) LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(ironOnly.getStackInSlot(0).getCount(), 4, "the late iron source reaches its only valid machine");
            helper.assertValueEqual(goldOnly.getStackInSlot(0).getCount(), 4, "early gold source reaches its only valid machine");
            helper.assertValueEqual(((ChestBlockEntity) helper.getBlockEntity(SOURCE.above(3))).getItem(0).getCount(), 4,
                    "rejected items were not removed");
            helper.succeed();
        } finally {
            for (int i = 1; i < 8; i++) helper.setBlock(SOURCE.above(i), Blocks.AIR);
            DEVICES.remove(first);
            DEVICES.remove(second);
            owner.discard();
        }
    }

    private static BarrelBlockEntity barrel(GameTestHelper helper, BlockPos relative, List<BlockPos> created) {
        helper.setBlock(relative, Blocks.BARREL);
        created.add(relative);
        return helper.getBlockEntity(relative);
    }

    @GameTest(template = "line_test")
    public static void reroutesARealLineAndRejectsUnsafeEdits(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        try {
            var input = chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            helper.setBlock(MACHINE, Blocks.FURNACE);
            FurnaceBlockEntity furnace = helper.getBlockEntity(MACHINE);
            input.setItem(0, new ItemStack(Items.RAW_IRON, 5));
            furnace.setItem(2, new ItemStack(Items.IRON_INGOT));
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("minecraft:furnace"));
            line.route = Route.FURNACE;
            line.running = true;
            line.feed.pending = new ItemStack(Items.RAW_IRON);
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.DIRECT), RouteEdit.PENDING,
                    "editing while an item is in transit is rejected");
            helper.assertValueEqual(line.route, Route.FURNACE, "the active route is preserved");
            helper.assertTrue(line.running, "rejected edit does not pause the line");
            helper.assertValueEqual(line.feed.pending.getCount(), 1, "the waiting item stays recoverable");
            line.feed.pending = ItemStack.EMPTY;
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.DIRECT), RouteEdit.APPLIED,
                    "can bypass a bound furnace");
            helper.assertFalse(line.running, "an accepted edit pauses the line");
            helper.assertTrue(LiveLineService.start(line), "direct route can start");
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(output.getItem(0).getItem(), Items.RAW_IRON, "direct path delivers unprocessed items");
            helper.assertValueEqual(output.getItem(0).getCount(), 5, "the whole input arrives at the output");
            long tick = helper.getLevel().getGameTime();
            helper.assertValueEqual(line.snapshot(tick).rates(), new RateSnapshot(0, 5, 0), "direct flow is tracked as output");
            helper.assertValueEqual(furnace.getItem(2).getCount(), 1, "bypassed furnace keeps its items");
            helper.setBlock(MACHINE, Blocks.AIR);
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.FURNACE), RouteEdit.NOT_READY,
                    "a removed furnace cannot be selected");
            helper.assertValueEqual(line.snapshot(tick).rates().outputPerMin(), 5.0, "rejected edits keep throughput");
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.DISCONNECTED), RouteEdit.APPLIED,
                    "a damaged line can still be disconnected");
            helper.assertValueEqual(line.snapshot(tick).rates(), new RateSnapshot(0, 0, -1), "an applied route change clears rates");
            helper.assertFalse(LiveLineService.start(line), "a disconnected line cannot start");
            input.setItem(0, new ItemStack(Items.COPPER_INGOT));
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(input.getItem(0).getCount(), 1, "no inventory is drained while disconnected");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(restored.route, Route.DISCONNECTED, "disconnect persists independently of binding");
            helper.assertValueEqual(restored.machine, line.machine, "the furnace binding survives disconnect");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void stockRelayLocksAndReleasesAdjacentHopperAtThreshold(GameTestHelper helper) {
        var stock = chest(helper, SOURCE);
        helper.setBlock(MACHINE, StockRelay.BLOCK.get());
        var hopper = MACHINE.east();
        helper.setBlock(hopper, Blocks.HOPPER);
        StockRelay.Entity relay = helper.getBlockEntity(MACHINE);
        var inventory = new net.neoforged.neoforge.items.wrapper.InvWrapper(stock);
        for (int slot = 0; slot < 20; slot++) stock.setItem(slot, new ItemStack(Items.COBBLESTONE));
        relay.update(inventory, 21);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        stock.setItem(20, new ItemStack(Items.IRON_INGOT));
        relay.update(inventory, 21);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);
        relay.update(inventory, 22);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        relay.update(inventory, 21);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);
        stock.setItem(20, ItemStack.EMPTY);
        relay.update(inventory, 21);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        stock.setItem(20, new ItemStack(Items.IRON_INGOT));
        relay.update(inventory, 21);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);
        relay.release();
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        // AT_MOST mode triggers at or below threshold, including a real empty chest, but never on unknown (-1).
        relay.update(inventory, 21, ControlCompare.AT_MOST);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);
        relay.update(inventory, 20, ControlCompare.AT_MOST);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        stock.clearContent();
        relay.update(inventory, 1, ControlCompare.AT_MOST);
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);
        relay.clearReading();
        helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void controlWiringSwitchesSourcesCompareModesAndStaysIndependentOfTransfer(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var level = helper.getLevel();
        try {
            var input = chest(helper, SOURCE);
            var output = chest(helper, TARGET);
            helper.setBlock(MACHINE, StockRelay.BLOCK.get());
            var hopper = MACHINE.east();
            helper.setBlock(hopper, Blocks.HOPPER);
            var relayPos = helper.absolutePos(MACHINE);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
            for (int slot = 0; slot < 3; slot++) input.setItem(slot, new ItemStack(Items.RAW_IRON));
            for (int slot = 0; slot < 22; slot++) output.setItem(slot, new ItemStack(Items.COBBLESTONE));
            LiveLineService.start(line);

            helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "arms on default target source");
            var reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.source(), ControlSource.TARGET, "default control source");
            helper.assertValueEqual(reading.compare(), ControlCompare.AT_LEAST, "default compare mode");
            helper.assertValueEqual(reading.occupied(), 22, "reads output slots");
            helper.assertTrue(reading.powered(), "22 >= 21 powers relay");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);

            // Switch blue control wire to primary input chest without altering running transfer state.
            helper.assertValueEqual(LiveLineService.changeControlSource(owner, data, line, ControlSource.SOURCE),
                    ControlEdit.APPLIED, "switch control source to input");
            helper.assertTrue(line.running, "switching control source never pauses transfer");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.source(), ControlSource.SOURCE, "control switched to source");
            helper.assertValueEqual(reading.occupied(), 3, "reads primary input chest");
            helper.assertFalse(reading.powered(), "3 < 21 releases signal");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);

            // Switch to AT_MOST (<=) and verify exact boundary at 3 vs 2.
            helper.assertTrue(LiveLineService.changeControlCompare(owner, data, line, ControlCompare.AT_MOST), "switch to <=");
            line.relayThreshold = 3;
            LiveLineService.refreshRelay(level, owner, line);
            helper.assertTrue(line.running, "changing compare mode never pauses transfer");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.compare(), ControlCompare.AT_MOST, "compare mode updated");
            helper.assertTrue(reading.powered(), "3 <= 3 powers relay");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);

            helper.assertTrue(LiveLineService.adjustRelayThreshold(owner, data, line, -1), "lower threshold to 2");
            helper.assertTrue(line.running, "adjusting threshold never pauses transfer");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.threshold(), 2, "threshold lowered");
            helper.assertFalse(reading.powered(), "3 <= 2 releases signal");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);

            helper.assertTrue(LiveLineService.adjustRelayThreshold(owner, data, line, 1), "raise threshold back to 3");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);

            // Disconnect blue control wire: releases signal, marks reading unknown (-1), keeps relay armed for reconnecting.
            helper.assertValueEqual(LiveLineService.changeControlSource(owner, data, line, ControlSource.NONE),
                    ControlEdit.DISCONNECTED, "disconnect control cable");
            helper.assertTrue(line.running, "disconnecting control cable never pauses transfer");
            helper.assertTrue(line.relay != null, "relay stays armed when unwired");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertTrue(reading != null, "unwired relay still reports snapshot");
            helper.assertValueEqual(reading.source(), ControlSource.NONE, "control source is NONE");
            helper.assertValueEqual(reading.occupied(), -1, "unwired reading is unknown, never 0");
            helper.assertFalse(reading.powered(), "unwired relay never fires <= falsely");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);

            // Pause transfer, reconnect to target, verify transfer stays paused and relay responds immediately.
            line.stop();
            line.relayThreshold = 27;
            helper.assertValueEqual(LiveLineService.changeControlSource(owner, data, line, ControlSource.TARGET),
                    ControlEdit.APPLIED, "reconnect blue wire to output chest");
            helper.assertFalse(line.running, "reconnecting control cable never starts paused transfer");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.occupied(), 22, "reads output again");
            helper.assertTrue(reading.powered(), "22 <= 27 powers relay");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);

            // Removing the monitored chest marks reading unknown (-1) and releases signal even in AT_MOST (<= 27) mode.
            helper.setBlock(TARGET, Blocks.AIR);
            LiveLineService.refreshRelay(level, owner, line);
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertTrue(reading != null, "armed relay reports unknown reading when target breaks");
            helper.assertValueEqual(reading.occupied(), -1, "missing chest reports unknown reading");
            helper.assertFalse(reading.powered(), "missing chest must not trigger AT_MOST");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);

            // Wiring to a missing chest is rejected cleanly.
            helper.assertValueEqual(LiveLineService.changeControlSource(owner, data, line, ControlSource.NONE),
                    ControlEdit.DISCONNECTED, "can always unwire a broken source");
            helper.assertValueEqual(LiveLineService.changeControlSource(owner, data, line, ControlSource.TARGET),
                    ControlEdit.NOT_READY, "cannot wire to a missing chest");
            helper.succeed();
        } finally {
            owner.discard();
        }
    }

    @GameTest(template = "line_test")
    public static void relayArmingRespectsControlSourceAndRebindSafety(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var level = helper.getLevel();
        try {
            helper.setBlock(MACHINE, StockRelay.BLOCK.get());
            var hopper = MACHINE.east();
            helper.setBlock(hopper, Blocks.HOPPER);
            var relayPos = helper.absolutePos(MACHINE);
            var data = new LiveLineData();
            var line = data.edit(owner.getUUID());

            // Default TARGET source requires a bound output chest.
            helper.assertFalse(StockRelay.toggleArmed(level, owner, relayPos, data), "cannot arm TARGET without output chest");

            // NONE source allows arming unwired with signal 0 and unknown reading (-1).
            line.controlSource = ControlSource.NONE;
            line.controlCompare = ControlCompare.AT_MOST;
            helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "can arm unwired relay");
            var reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.occupied(), -1, "unwired armed relay reports -1");
            helper.assertFalse(reading.powered(), "unwired armed relay never powers in AT_MOST");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
            helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "second right-click disarms");
            helper.assertTrue(line.relay == null, "disarmed relay clears line binding");

            // SOURCE mode requires a bound primary input chest and triggers on verified empty (0 slots) in AT_MOST.
            line.controlSource = ControlSource.SOURCE;
            helper.assertFalse(StockRelay.toggleArmed(level, owner, relayPos, data), "cannot arm SOURCE without input chest");
            chest(helper, SOURCE);
            line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
            helper.assertTrue(StockRelay.toggleArmed(level, owner, relayPos, data), "arms on bound primary input chest");
            reading = LiveLineService.relayReading(level, line, owner.getUUID());
            helper.assertValueEqual(reading.occupied(), 0, "real empty chest reports 0 slots");
            helper.assertTrue(reading.powered(), "verified 0 <= 21 triggers AT_MOST");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, false);

            // Rebinding the monitored chest releases and disarms the relay safely.
            var alternatePos = SOURCE.above();
            chest(helper, alternatePos);
            line.source = new Endpoint(helper.absolutePos(alternatePos), Direction.UP);
            LiveLineService.refreshRelay(level, owner, line);
            helper.assertTrue(line.relay == null, "rebound monitored chest disarms relay");
            helper.assertBlockProperty(hopper, HopperBlock.ENABLED, true);
            helper.succeed();
        } finally {
            helper.setBlock(SOURCE.above(), Blocks.AIR);
            owner.discard();
        }
    }

    @GameTest(template = "line_test", timeoutTicks = 260)
    public static void feedsAndCollectsFromAnActualFurnaceWithoutTakingFuel(GameTestHelper helper) {
        var owner = helper.makeMockServerPlayerInLevel();
        var input = chest(helper, SOURCE);
        var output = chest(helper, TARGET);
        helper.setBlock(MACHINE, Blocks.FURNACE);
        FurnaceBlockEntity furnace = helper.getBlockEntity(MACHINE);
        input.setItem(0, new ItemStack(Items.RAW_IRON, 5));
        input.setItem(1, new ItemStack(Items.STICK, 8));
        furnace.setItem(1, new ItemStack(Items.COAL, 2));
        var data = new LiveLineData();
        var line = data.edit(owner.getUUID());
        line.source = new Endpoint(helper.absolutePos(SOURCE), Direction.UP);
        line.target = new Endpoint(helper.absolutePos(TARGET), Direction.UP);
        line.setMachine(helper.absolutePos(MACHINE), ResourceLocation.parse("minecraft:furnace"));
        line.route = Route.FURNACE;
        line.running = true;
        LiveLineService.runCycle(owner, data, line);
        helper.assertValueEqual(furnace.getItem(0).getCount(), 4, "bounded feed into cooking slot");
        helper.assertValueEqual(input.getItem(0).getCount(), 1, "source retains excess");
        helper.assertValueEqual(furnace.getItem(1).getCount(), 2, "first transfer does not touch fuel");
        helper.runAfterDelay(225, () -> {
            try {
                for (int slot = 0; slot < output.getContainerSize(); slot++) {
                    output.setItem(slot, new ItemStack(Items.COBBLESTONE, 64));
                }
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).output().status(), Status.BLOCKED, "finished product blocked");
                helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).feed().status(), Status.HELD, "backpressure holds the input leg");
                helper.assertValueEqual(input.getItem(0).getCount(), 1, "no further feed while output is blocked");
                output.setItem(0, ItemStack.EMPTY);
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(output.getItem(0).getItem(), Items.IRON_INGOT, "real furnace result");
                helper.assertValueEqual(output.getItem(0).getCount(), 1, "collect one smelted product");
                helper.assertValueEqual(furnace.getItem(1).getCount(), 1, "remaining fuel stays in the furnace");
                helper.assertValueEqual(input.getItem(1).getCount(), 8, "non-smeltable stacks stay in the source");
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot(helper.getLevel().getGameTime()).feed().status(), Status.REJECTED, "only non-smeltable input remains");
                helper.assertTrue(line.snapshot(helper.getLevel().getGameTime()).lit(), "lit flag is observed from the real block");
                helper.succeed();
            } finally {
                owner.discard();
            }
        });
    }
}
