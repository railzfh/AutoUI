package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.ControlCompare;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.ControlSource;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

@GameTestHolder("autoui")
@PrefixGameTestTemplate(false)
public final class LiveLineGameTests {
    private static final BlockPos SOURCE = new BlockPos(1, 1, 1);
    private static final BlockPos MACHINE = new BlockPos(4, 1, 1);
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
            helper.assertValueEqual(line.snapshot().devices().source(), Availability.AVAILABLE, "source still works");
            helper.assertValueEqual(line.snapshot().devices().target(), Availability.MISSING, "only target is missing");
            chest(helper, TARGET);
            helper.setBlock(SOURCE, Blocks.AIR);
            LiveLineService.runCycle(owner, data, line);
            helper.assertValueEqual(line.snapshot().devices().source(), Availability.MISSING, "only source is missing");
            helper.assertValueEqual(line.snapshot().devices().target(), Availability.AVAILABLE, "target still works");
            line.stop();
            helper.assertValueEqual(line.snapshot().devices().source(), Availability.MISSING, "paused state preserves last observation");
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
        line.machine = helper.absolutePos(MACHINE);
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
        helper.assertValueEqual(restored.snapshot().status(), Status.PAUSED, "restored status");
        var entry = saved.getList("lines", net.minecraft.nbt.Tag.TAG_COMPOUND).getCompound(0);
        entry.remove("route");
        helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner).route, Route.FURNACE, "legacy furnace routing");
        entry.remove("machine");
        helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner).route, Route.DIRECT, "legacy direct routing");
        entry.remove("relay_threshold");
        helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner).relayThreshold, 21, "legacy default");
        entry.putInt("relay_threshold", 100);
        helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner).relayThreshold, 27, "out-of-range clamp");
        entry.remove("control_source");
        entry.remove("control_compare");
        var legacy = LiveLineData.load(saved, registries).find(owner);
        helper.assertValueEqual(legacy.controlSource, ControlSource.TARGET, "legacy saves default to target control");
        helper.assertValueEqual(legacy.controlCompare, ControlCompare.AT_LEAST, "legacy saves default to at-least compare");
        entry.putString("control_source", "UNKNOWN_SOURCE");
        entry.putString("control_compare", "UNKNOWN_COMPARE");
        var malformed = LiveLineData.load(saved, registries).find(owner);
        helper.assertValueEqual(malformed.controlSource, ControlSource.NONE, "unknown control source fails safe to unwired");
        helper.assertValueEqual(malformed.controlCompare, ControlCompare.AT_LEAST, "unknown compare fails safe to at-least");
        helper.succeed();
    }

    private static ChestBlockEntity chest(GameTestHelper helper, BlockPos position) {
        helper.setBlock(position, Blocks.CHEST);
        return helper.getBlockEntity(position);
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
            line.machine = helper.absolutePos(MACHINE);
            line.route = Route.FURNACE;
            line.machineKind = LiveLineNetwork.MachineKind.ENRICHMENT_CHAMBER;
            var registries = helper.getLevel().registryAccess();
            var saved = data.save(new CompoundTag(), registries);
            var restored = LiveLineData.load(saved, registries).find(owner.getUUID());
            helper.assertValueEqual(restored.machineKind, line.machineKind, "type survives persistence");
            LiveLineService.start(restored);
            LiveLineService.runCycle(owner, data, restored);
            helper.assertValueEqual(restored.snapshot().devices().machine(), Availability.MISSING, "wrong replacement type is rejected");
            helper.assertTrue(output.isEmpty(), "replacement cannot silently change transport");
            saved.getList("lines", net.minecraft.nbt.Tag.TAG_COMPOUND).getCompound(0).remove("machine_kind");
            helper.assertValueEqual(LiveLineData.load(saved, registries).find(owner.getUUID()).machineKind,
                    LiveLineNetwork.MachineKind.FURNACE, "old saves retain the furnace");
            helper.succeed();
        } finally {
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
            LiveLineService.refreshSourceMembers(owner, line);
            var rows = line.sourceMemberDetails();
            helper.assertValueEqual(rows.size(), 7, "all bindings are available immediately");
            helper.assertValueEqual(rows.get(1).availability(), Availability.AVAILABLE, "first checked member");
            helper.assertValueEqual(rows.get(6).availability(), Availability.UNKNOWN, "unprobed member remains unknown");
            LiveLineService.refreshSourceMembers(owner, line);
            helper.assertValueEqual(line.sourceMemberDetails().get(6).availability(), Availability.MISSING, "next page of checks finds missing block");
            helper.assertFalse(line.running, "inspecting a paused line never starts transport");
            helper.assertValueEqual(((ChestBlockEntity) helper.getBlockEntity(SOURCE.above())).getItem(0).getCount(),
                    4, "inspection does not extract inventory");
            helper.assertValueEqual(LiveLineService.removeSourceMember(data, line, line.source),
                    LiveLineNetwork.MemberEdit.NOT_MEMBER, "the primary cannot be removed here");
            helper.assertValueEqual(LiveLineService.removeSourceMember(data, line, new Endpoint(missing.pos(), Direction.DOWN)),
                    LiveLineNetwork.MemberEdit.NOT_MEMBER, "a stale face cannot remove a binding");
            line.output.pending = new ItemStack(Items.STICK);
            helper.assertValueEqual(LiveLineService.removeSourceMember(data, line, missing),
                    LiveLineNetwork.MemberEdit.PENDING, "buffered items prevent removal");
            line.output.pending = ItemStack.EMPTY;
            LiveLineService.start(line);
            helper.assertValueEqual(LiveLineService.removeSourceMember(data, line, missing),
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
            helper.assertValueEqual(line.snapshot().group().lastFault(), line.source.pos(), "diagnosis identifies the missing member");
            var registries = helper.getLevel().registryAccess();
            var restored = LiveLineData.load(data.save(new CompoundTag(), registries), registries).find(owner.getUUID());
            helper.assertValueEqual(restored.snapshot().group().members(), 3, "membership persisted");
            helper.assertFalse(restored.running, "a restored group stays stopped");
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line, secondary), "group_removed",
                    "repeat targeting removes a member");
            helper.assertValueEqual(line.snapshot().group().members(), 2, "the remaining devices stay bound");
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
            helper.assertValueEqual(line.snapshot().group().members(), 64, "the primary counts toward the group limit");
            var extra = SOURCE.above(64);
            created.add(extra);
            chest(helper, extra);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(owner, data, line,
                    new Endpoint(helper.absolutePos(extra), Direction.UP)), "group_full", "member 65 is rejected");

            LiveLineService.start(line);
            for (int i = 0; i < 15; i++) {
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot().status(), Status.SEARCHING, "more members remain to be checked");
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
            line.machine = helper.absolutePos(MACHINE);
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
            helper.assertValueEqual(furnace.getItem(2).getCount(), 1, "bypassed furnace keeps its items");
            helper.setBlock(MACHINE, Blocks.AIR);
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.FURNACE), RouteEdit.NOT_READY,
                    "a removed furnace cannot be selected");
            helper.assertValueEqual(LiveLineService.changeRoute(owner, data, line, Route.DISCONNECTED), RouteEdit.APPLIED,
                    "a damaged line can still be disconnected");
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
        line.machine = helper.absolutePos(MACHINE);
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
                helper.assertValueEqual(line.snapshot().output().status(), Status.BLOCKED, "finished product blocked");
                helper.assertValueEqual(line.snapshot().feed().status(), Status.HELD, "backpressure holds the input leg");
                helper.assertValueEqual(input.getItem(0).getCount(), 1, "no further feed while output is blocked");
                output.setItem(0, ItemStack.EMPTY);
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(output.getItem(0).getItem(), Items.IRON_INGOT, "real furnace result");
                helper.assertValueEqual(output.getItem(0).getCount(), 1, "collect one smelted product");
                helper.assertValueEqual(furnace.getItem(1).getCount(), 1, "remaining fuel stays in the furnace");
                helper.assertValueEqual(input.getItem(1).getCount(), 8, "non-smeltable stacks stay in the source");
                LiveLineService.runCycle(owner, data, line);
                helper.assertValueEqual(line.snapshot().feed().status(), Status.REJECTED, "only non-smeltable input remains");
                helper.assertTrue(line.snapshot().lit(), "lit flag is observed from the real block");
                helper.succeed();
            } finally {
                owner.discard();
            }
        });
    }
}
