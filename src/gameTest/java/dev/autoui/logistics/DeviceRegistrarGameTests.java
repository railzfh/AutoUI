package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.minecraft.core.Direction.*;

@GameTestHolder(AutoUi.ID)
@EventBusSubscriber(modid = AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DeviceRegistrarGameTests {
    private static final String GLOBAL = "GLOBAL";
    private static final String[] PORTS = {"FRONT", "BACK", "LEFT", "RIGHT", "UP", "DOWN"};
    // Expected sides are independently enumerated, not calculated by the code being tested.
    private static final Direction[] FACING_NORTH = {NORTH, SOUTH, EAST, WEST, UP, DOWN};
    private static final Direction[] FACING_EAST = {EAST, WEST, SOUTH, NORTH, UP, DOWN};
    private static final Map<BlockPos, EnumMap<Direction, ItemStackHandler>> MACHINES = new HashMap<>();

    @SubscribeEvent
    public static void registerPorts(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var slots = MACHINES.get(pos);
            return slots == null || side == null ? null : slots.get(side);
        }, Blocks.WAXED_CHISELED_COPPER);
    }

    @GameTest(template = "line_test")
    public static void registrarRotatesSixIndependentItemPortsAfterLoss(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var from = f.anchor.above(2);
            var old = f.anchor.east().above(2);
            var replacement = old.above();
            try {
                var source = machine(f, from);
                var original = machine(f, old);
                var line = f.owned.active();
                hold(f);
                apply(f, "SELECT_SCOPE", line.id, "", 0);
                click(f, from, NORTH, false);
                click(f, old, NORTH, false);
                var id = deviceAt(f, old).getString("id");
                int a = node(deviceAt(f, from), line.id), b = node(deviceAt(f, old), line.id);
                for (int i = 0; i < PORTS.length; i++) {
                    port(f, line, a, i);
                    port(f, line, b, i);
                    connect(f, line, a, b, i);
                }
                var before = line.dag.graph.edges();
                stock(source);
                f.start(line);
                run(f, line);
                int firstDelivery = verifyBins(f, original, FACING_NORTH);
                helper.assertValueEqual(firstDelivery, 21, "first batch reached all six separate physical inventories");
                // Empty the first machine before destruction; account for the removed items separately.
                original.values().forEach(slot -> slot.extractItem(0, 64, false));
                f.level.removeBlock(old, false);
                RegistrarService.observeMissing(f.level, old);
                helper.assertValueEqual(device(f, id).getString("status"), "LOST", "confirmed removal retained the identity");
                helper.assertValueEqual(line.dag.graph.edges(), before, "all original edges including policy survived");
                stock(source);
                machine(f, old);
                run(f, line);
                helper.assertValueEqual(verifyBins(f, source, FACING_NORTH), 21, "same-kind block cannot take over a LOST binding");
                var rotated = machine(f, replacement);
                apply(f, "REBIND_SELECT", line.id, id, 0);
                click(f, replacement, EAST, false);
                helper.assertValueEqual(device(f, id).getLong("pos"), replacement.asLong(), "same UUID now points to new machine");
                helper.assertValueEqual(device(f, id).getString("status"), "ACTIVE", "rebind restored same device");
                helper.assertValueEqual(line.dag.graph.edges(), before, "rotation did not rewrite relative edges");
                run(f, line); // No second start.
                int secondDelivery = verifyBins(f, rotated, FACING_EAST);
                helper.assertValueEqual(source.values().stream().mapToInt(x -> x.getStackInSlot(0).getCount()).sum(), 0, "source paid the second delivery");
                helper.assertValueEqual(firstDelivery + secondDelivery + line.pendingCount(), 42, "two 21-item batches fully accounted");
                helper.succeed();
            } finally {
                for (var pos : new BlockPos[]{from, old, replacement}) {
                    MACHINES.remove(pos);
                    f.level.removeBlock(pos, false);
                }
            }
        }
    }

    @GameTest(template = "line_test")
    public static void oneGlobalRebindFromSecondCanvasRestoresBothRunningLines(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var a = f.owned.active();
            var buffer = f.anchor.above(2);
            var replacement = buffer.above();
            try {
                f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
                apply(f, "SELECT_SCOPE", GLOBAL, "", 0);
                click(f, buffer, NORTH, false);
                var id = deviceAt(f, buffer).getString("id");
                apply(f, "SELECT_SCOPE", a.id, "", 0);
                click(f, f.source, NORTH, false);
                apply(f, "REFERENCE", a.id, id, -1);
                wireFront(f, a, deviceAt(f, f.source), device(f, id));
                helper.assertTrue(f.owned.create(), "second canvas created");
                var b = f.owned.active();
                apply(f, "SELECT_SCOPE", b.id, "", 0);
                apply(f, "REFERENCE", b.id, id, -1);
                click(f, f.target, NORTH, false);
                wireFront(f, b, device(f, id), deviceAt(f, f.target));
                f.start(a);
                f.start(b);
                turn(f, a);
                turn(f, b);
                int transferred = count(f, f.target);
                helper.assertTrue(transferred > 0 && transferred < 32, "both lines first transported through same global buffer");
                // Empty the buffer into the downstream chest before breaking it.
                run(f, b);
                helper.assertValueEqual(count(f, buffer), 0, "breaking an empty buffer does not destroy stock");
                f.level.removeBlock(buffer, false);
                RegistrarService.observeMissing(f.level, buffer);
                var lost = device(f, id);
                helper.assertValueEqual(lost.getString("status"), "LOST", "global device lost");
                helper.assertTrue(node(lost, a.id) >= 0 && node(lost, b.id) >= 0, "both canvas references survive");
                f.level.setBlockAndUpdate(replacement, Blocks.BARREL.defaultBlockState());
                apply(f, "REBIND_SELECT", b.id, id, 0);
                click(f, replacement, EAST, true);
                for (int i = 0; i < 48; i++) { turn(f, a); turn(f, b); }
                helper.assertValueEqual(count(f, f.target), 32, "both running lines recovered after one B-side rebind");
                helper.assertValueEqual(count(f, f.source) + count(f, replacement) + a.pendingCount() + b.pendingCount(), 0, "no stock duplicated or left behind");
                apply(f, "REMOVE", b.id, id, 0);
                helper.assertTrue(node(device(f, id), a.id) >= 0 && node(device(f, id), b.id) < 0, "detach only removes B's reference");
                apply(f, "DELETE_MODE", b.id, "", 1);
                click(f, replacement, EAST, false);
                helper.assertTrue(find(f, id) != null, "plain click in delete mode cannot unregister");
                click(f, replacement, EAST, true);
                helper.assertTrue(find(f, id) == null && a.dag.graph.edges().isEmpty(), "shift delete removes the global record and A's remaining edge");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
                f.level.removeBlock(replacement, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void lostIdentityCanMoveAwayFromAnInaccessibleFormerPosition(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var line = f.owned.active();
            apply(f, "SELECT_SCOPE", line.id, "", 0);
            click(f, f.target, WEST, false);
            String id = deviceAt(f, f.target).getString("id");
            f.level.removeBlock(f.target, false);
            RegistrarService.observeMissing(f.level, f.target);
            f.level.setBlockAndUpdate(f.target, Blocks.BARREL.defaultBlockState());
            ((BaseContainerBlockEntity) f.level.getBlockEntity(f.target)).lockKey = new net.minecraft.world.LockCode("unrelated");
            helper.assertValueEqual(device(f, id).getString("status"), "LOST", "old lock does not hide owner's lost identity");
            apply(f, "REBIND_SELECT", line.id, id, 0);
            click(f, f.source, EAST, false);
            helper.assertValueEqual(device(f, id).getLong("pos"), f.source.asLong(), "authorized new site is enough to rebind");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintPreviewKeepsRegisteredSlotsEvenWhenDistancesSuggestASwap(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var line = f.owned.active();
            apply(f, "SELECT_SCOPE", line.id, "", 0);
            click(f, f.target, WEST, false); // farther from the controller, registered first
            click(f, f.source, EAST, false);
            var block = BuiltInRegistries.BLOCK.getKey(Blocks.CHEST);
            var first = node(deviceAt(f, f.target), line.id);
            var second = node(deviceAt(f, f.source), line.id);
            var blueprint = new WorkflowBlueprint(8, "Two chests",
                    List.of(new WorkflowBlueprint.NodeSpec(first, block, List.of()),
                            new WorkflowBlueprint.NodeSpec(second, block, List.of())), List.of());
            var request = BlueprintScanNetwork.ScanRequest.forBlueprint(UUID.randomUUID(), line.id, blueprint);
            var reply = BlueprintScanService.scan(f.owner, request);
            helper.assertValueEqual(reply.status(), BlueprintScanNetwork.Status.READY, "unchanged bindings can be previewed");
            helper.assertValueEqual(reply.slots().getFirst().placement().pos(), f.target, "nearest candidate cannot take another slot");
            var result = BlueprintScanService.confirm(f.owner, new BlueprintScanNetwork.ConfirmRequest(UUID.randomUUID(), line.id, reply.token()));
            helper.assertValueEqual(result.status(), BlueprintScanNetwork.Status.APPLIED, "an unchanged ready preview can be applied");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offhandWandClaimsInteractiveBlocksAndEntityUseDoesNotOpenMenu(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var line = f.owned.active();
            apply(f, "SELECT_SCOPE", line.id, "", 0);
            f.owner.setItemInHand(InteractionHand.OFF_HAND, f.owner.getMainHandItem().copy());
            f.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STICK));
            var hit = new BlockHitResult(Vec3.atCenterOf(f.target).add(0, 0, -.5), NORTH, f.target, false);
            f.owner.aimed = hit;
            f.owner.setPos(f.target.getX() + .5, f.target.getY(), f.target.getZ() - 1.5);
            var event = new PlayerInteractEvent.RightClickBlock(f.owner, InteractionHand.MAIN_HAND, f.target, hit);
            NeoForge.EVENT_BUS.post(event);
            helper.assertTrue(event.isCanceled() && event.getCancellationResult().consumesAction(), "offhand wand consumes the first interaction before a chest opens");
            var registered = deviceAt(f, f.target);
            helper.assertValueEqual(registered.getString("front"), "north", "side from the first packet registered once");
            int node = node(registered, line.id);
            String invalid = RegistrarService.apply(f.owner, "PORT", line.id,
                    "ITEM:LEFT:00000000-0000-0000-0000-000000000000", node);
            helper.assertValueEqual(invalid, "stale", "a former primary cannot configure its replacement's ports");
            apply(f, "DELETE_MODE", line.id, "", 1);
            f.owner.setPos(f.anchor.getX() + .5, f.anchor.getY() + 8, f.anchor.getZ() + .5);
            f.owner.setXRot(0);
            f.owner.setYRot(0);
            var pig = EntityType.PIG.create(f.level);
            helper.assertTrue(pig != null, "pig created");
            pig.setPos(f.owner.getX(), f.owner.getEyeY() - .4, f.owner.getZ() + 2);
            f.level.addFreshEntity(pig);
            try {
                var wand = f.owner.getOffhandItem().getItem();
                wand.use(f.level, f.owner, InteractionHand.OFF_HAND);
                helper.assertTrue(snapshot(f).getBoolean("delete"), "entity PASS followed by item use cannot reset delete mode");
                pig.discard();
                f.owner.setShiftKeyDown(true);
                wand.use(f.level, f.owner, InteractionHand.OFF_HAND);
                helper.assertFalse(snapshot(f).getBoolean("delete"), "sneaking use in air opens and resets delete mode");
            } finally { pig.discard(); }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintCanReplaceTheCurrentCanvasNativeHalfOfAHandoffChest(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var near = f.source;
            var far = near.south();
            try {
                var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, EAST);
                f.level.setBlockAndUpdate(near, state.setValue(ChestBlock.TYPE,
                        ChestType.LEFT));
                f.level.setBlockAndUpdate(far, state.setValue(ChestBlock.TYPE,
                        ChestType.RIGHT));
                var line = f.owned.active();
                var chest = BuiltInRegistries.BLOCK.getKey(Blocks.CHEST);
                var port = new DagGraph.Port(0, MediaType.ITEM, 0);
                var original = new DagGraph(List.of(0), List.of(), List.of(port));
                line.installGraph(new DagLineState(original, Map.of(0, new DagLineState.Device(far, chest, NORTH, NORTH))));
                var blueprint = new WorkflowBlueprint(8, "Native to handoff", List.of(new WorkflowBlueprint.NodeSpec(
                        0, chest, List.of(port), true, ParallelDispatchMode.ROUND_ROBIN, List.of())), List.of());
                var reply = BlueprintScanService.scan(f.owner, BlueprintScanNetwork.ScanRequest.forBlueprint(UUID.randomUUID(), line.id, blueprint));
                helper.assertValueEqual(reply.status(), BlueprintScanNetwork.Status.READY, "preview excludes only the native reservation it replaces");
                helper.assertValueEqual(reply.slots().getFirst().placement().pos(), near, "closest half of same inventory was selected");
                var result = BlueprintScanService.confirm(f.owner, new BlueprintScanNetwork.ConfirmRequest(UUID.randomUUID(), line.id, reply.token()));
                helper.assertValueEqual(result.status(), BlueprintScanNetwork.Status.APPLIED, "same exception applies to precommit readiness");
                helper.succeed();
            } finally { f.level.removeBlock(far, false); }
        }
    }

    @GameTest(template = "line_test", timeoutTicks = 1800)
    public static void breakNotificationAndRuntimeSweepDetectIndependentLosses(GameTestHelper helper) {
        var f = new FactoryControllerGameTests.Fixture(helper);
        try {
            hold(f);
            var line = f.owned.active();
            apply(f, "SELECT_SCOPE", line.id, "", 0);
            apply(f, "TAG_CREATE", line.id, "old", 0);
            apply(f, "TAG_TOGGLE", line.id, "old", 0);
            click(f, f.source, NORTH, false);
            click(f, f.target, NORTH, false);
            String first = deviceAt(f, f.source).getString("id"), second = deviceAt(f, f.target).getString("id");
            // The event precedes vanilla's removal. A same-type replacement in the same tick
            // can only be distinguished by the old block entity, not by looking up the block ID later.
            NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(f.level, f.target, f.level.getBlockState(f.target), f.owner));
            f.level.removeBlock(f.target, false);
            f.level.setBlockAndUpdate(f.target, Blocks.CHEST.defaultBlockState());
            apply(f, "TAG_DELETE", line.id, "old", 0); // changes metadata, not the identity observed by the event
            // World edits need not emit a player break event. The independent loaded-block sweep must handle this.
            f.level.setBlockAndUpdate(f.source, Blocks.BARREL.defaultBlockState());
            // The shared server world can contain earlier test runs. Wait for the real bounded scan
            // to reach this owner; its turn is not guaranteed within a fixed 45 ticks.
            helper.runAtTickTime(helper.testInfo.getTimeoutTicks() - 1L, f::close);
            helper.succeedWhen(() -> {
                helper.assertValueEqual(device(f, second).getString("status"), "LOST", "same-kind replacement did not inherit identity");
                helper.assertValueEqual(device(f, first).getString("status"), "LOST", "silent type change detected by normal server ticks");
                helper.assertValueEqual(line.dag.graph.nodes().size(), 2, "both placeholders remain bound to their nodes");
                f.close();
            });
        } catch (Throwable failure) {
            f.close();
            throw failure;
        }
    }

    @GameTest(template = "line_test")
    public static void mixedBlocksCannotEnterNamedArrayFromWorldOrCanvas(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var line = f.owned.active();
            var barrel = f.anchor.above(2);
            try {
                f.level.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
                apply(f, "SELECT_SCOPE", line.id, "", 0);
                apply(f, "ARRAY_CREATE", line.id, "Smelters", 0);
                int array = -1;
                var scopes = snapshot(f).getList("scopes", Tag.TAG_COMPOUND);
                for (int i = 0; i < scopes.size(); i++) if (scopes.getCompound(i).getString("id").equals(line.id)) {
                    var arrays = scopes.getCompound(i).getList("arrays", Tag.TAG_COMPOUND);
                    for (int j = 0; j < arrays.size(); j++) if ("Smelters".equals(arrays.getCompound(j).getString("name"))) array = arrays.getCompound(j).getInt("id");
                }
                helper.assertTrue(array >= 0, "named empty array was created");
                apply(f, "ARRAY_SELECT", line.id, "", array);
                click(f, f.source, NORTH, true);
                var original = line.dag.graph;
                click(f, barrel, EAST, true);
                helper.assertTrue(findAt(f, barrel) == null && line.dag.graph.equals(original), "mixed block world click rejected atomically");
                apply(f, "SELECT_SCOPE", GLOBAL, "", 0);
                click(f, barrel, NORTH, false);
                var id = deviceAt(f, barrel).getString("id");
                apply(f, "SELECT_SCOPE", line.id, "", 0);
                String reason = RegistrarService.apply(f.owner, "REFERENCE", line.id, id, array);
                helper.assertValueEqual(reason, "type_mismatch", "canvas reference uses the same strict block-ID rule");
                helper.assertTrue(node(device(f, id), line.id) < 0 && line.dag.graph.equals(original), "rejected reference did not mutate graph or registry");
                helper.succeed();
            } finally { f.level.removeBlock(barrel, false); }
        }
    }

    private static EnumMap<Direction, ItemStackHandler> machine(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        var sides = new EnumMap<Direction, ItemStackHandler>(Direction.class);
        for (var d : Direction.values()) sides.put(d, new ItemStackHandler(1));
        MACHINES.put(pos, sides);
        f.level.setBlockAndUpdate(pos, Blocks.WAXED_CHISELED_COPPER.defaultBlockState());
        return sides;
    }

    private static void stock(Map<Direction, ItemStackHandler> sides) {
        for (int i = 0; i < PORTS.length; i++) sides.get(FACING_NORTH[i]).setStackInSlot(0, new ItemStack(Items.IRON_INGOT, i + 1));
    }

    private static int verifyBins(FactoryControllerGameTests.Fixture f, Map<Direction, ItemStackHandler> bins, Direction[] expected) {
        int total = 0;
        for (int i = 0; i < expected.length; i++) {
            int count = bins.get(expected[i]).getStackInSlot(0).getCount();
            f.helper.assertValueEqual(count, i + 1, "stock on world " + expected[i] + " for relative " + PORTS[i]);
            total += count;
        }
        return total;
    }

    private static void hold(FactoryControllerGameTests.Fixture f) {
        var item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "device_registrar")).orElseThrow();
        f.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(item));
        RegistrarService.open(f.owner);
    }

    private static void click(FactoryControllerGameTests.Fixture f, BlockPos pos, Direction face, boolean sneak) {
        var hit = Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(face.getNormal()).scale(.5));
        var eye = hit.add(Vec3.atLowerCornerOf(face.getNormal()).scale(2));
        f.owner.setPos(eye.x, eye.y - f.owner.getEyeHeight(), eye.z);
        f.owner.setShiftKeyDown(sneak);
        f.owner.aimed = new BlockHitResult(hit, face, pos, false);
        RegistrarService.click(f.owner, pos, face, sneak);
        f.owner.setShiftKeyDown(false);
    }

    private static void apply(FactoryControllerGameTests.Fixture f, String op, String scope, String value, int number) {
        String reason = RegistrarService.apply(f.owner, op, scope, value, number);
        f.helper.assertTrue(reason == null, op + " failed: " + reason);
    }

    private static CompoundTag snapshot(FactoryControllerGameTests.Fixture f) { return RegistrarService.snapshot(f.owner); }
    private static CompoundTag findAt(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        var devices = snapshot(f).getList("devices", Tag.TAG_COMPOUND);
        for (int i = 0; i < devices.size(); i++) if (devices.getCompound(i).getLong("pos") == pos.asLong()) return devices.getCompound(i);
        return null;
    }
    private static CompoundTag deviceAt(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        var d = findAt(f, pos);
        f.helper.assertTrue(d != null, "missing registered device at " + pos + "; feedback: " + f.owner.message);
        return d;
    }
    private static CompoundTag find(FactoryControllerGameTests.Fixture f, String id) {
        var devices = snapshot(f).getList("devices", Tag.TAG_COMPOUND);
        for (int i = 0; i < devices.size(); i++) if (id.equals(devices.getCompound(i).getString("id"))) return devices.getCompound(i);
        return null;
    }
    private static CompoundTag device(FactoryControllerGameTests.Fixture f, String id) {
        var d = find(f, id); f.helper.assertTrue(d != null, "missing registered identity " + id); return d;
    }
    private static int node(CompoundTag device, String line) {
        var refs = device.getList("refs", Tag.TAG_COMPOUND);
        for (int i = 0; i < refs.size(); i++) if (line.equals(refs.getCompound(i).getString("line"))) return refs.getCompound(i).getInt("node");
        return -1;
    }
    private static int count(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        return ((BaseContainerBlockEntity) f.level.getBlockEntity(pos)).countItem(Items.IRON_INGOT);
    }
    private static void port(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, int node, int face) {
        var exists = line.dag.graph.ports().stream().anyMatch(p -> p.node() == node && p.type() == MediaType.ITEM && p.face() == face);
        if (!exists) apply(f, "PORT", line.id, "ITEM:" + PORTS[face] + ":" + line.dag.devices.get(node).deviceId(), node);
    }
    private static void connect(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, int a, int b, int face) {
        var request = new DagNetwork.Request(line.id, DagNetwork.Op.ADD_EDGE, a, b, MediaType.ITEM, face, face);
        f.helper.assertValueEqual(LiveLineService.applyGraph(f.owner, request).diagnostic(), "ok", "connect " + PORTS[face]);
    }
    private static void wireFront(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, CompoundTag from, CompoundTag to) {
        int a = node(from, line.id), b = node(to, line.id);
        port(f, line, a, 0); port(f, line, b, 0); connect(f, line, a, b, 0);
    }
    private static void turn(FactoryControllerGameTests.Fixture f, LiveLineData.Line line) {
        DagDispatch.run(ControllerAccess.graph(f.owner, f.owned.controllerPos), f.data, line);
    }
    private static void run(FactoryControllerGameTests.Fixture f, LiveLineData.Line line) {
        for (int i = 0; i < 48; i++) turn(f, line);
    }
}
