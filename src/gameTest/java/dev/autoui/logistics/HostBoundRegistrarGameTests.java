package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class HostBoundRegistrarGameTests {
    @GameTest(template = "line_test")
    public static void plainControllerClickIsNotConsumedByTheWand(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            equip(fixture.owner, InteractionHand.MAIN_HAND);
            helper.assertFalse(interact(fixture.owner, fixture.anchor, InteractionHand.MAIN_HAND, false).isCanceled(),
                    "plain right-click must still reach the console");
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void mainHandBindingDoesNotAlsoWriteTheOtherWand(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var main = equip(fixture.owner, InteractionHand.MAIN_HAND);
            var off = equip(fixture.owner, InteractionHand.OFF_HAND);
            interact(fixture.owner, fixture.anchor, InteractionHand.MAIN_HAND, true);
            helper.assertValueEqual(DeviceRegistrar.binding(main), ControllerAccess.hostAt(fixture.level, fixture.anchor),
                    "the main-hand item receives the binding");
            helper.assertTrue(DeviceRegistrar.binding(off) == null, "one action never binds both items");
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void sneakControllerClickPersistsOnlyTheActualOffhandWand(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var actor = fixture.owner;
            var stick = new ItemStack(Items.STICK);
            actor.setItemInHand(InteractionHand.MAIN_HAND, stick);
            var wand = equip(actor, InteractionHand.OFF_HAND);
            var before = wand.getComponentsPatch();
            helper.assertTrue(interact(actor, fixture.anchor, InteractionHand.MAIN_HAND, true).isCanceled(),
                    "one action with the offhand wand binds the controller");
            helper.assertTrue(actor.getMainHandItem() == stick && stick.isComponentsPatchEmpty(),
                    "the other held stack must stay intact");
            helper.assertFalse(before.equals(wand.getComponentsPatch()), "the actual wand stack must gain its binding component");
            var saved = ItemStack.parse(fixture.level.registryAccess(), wand.save(fixture.level.registryAccess())).orElseThrow();
            helper.assertTrue(ItemStack.isSameItemSameComponents(wand, saved), "the bound stack must survive a save round trip");
            helper.assertValueEqual(DeviceRegistrar.binding(saved), ControllerAccess.hostAt(fixture.level, fixture.anchor),
                    "the persisted component contains dimension, block position and physical identity");
            var packet = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level.registryAccess());
            try {
                ItemStack.STREAM_CODEC.encode(packet, wand);
                helper.assertValueEqual(DeviceRegistrar.binding(ItemStack.STREAM_CODEC.decode(packet)), DeviceRegistrar.binding(saved),
                        "vanilla's inventory sync carries the same typed binding to the client");
            } finally {
                packet.release();
            }
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void offhandWandWithoutWriteAccessLeavesMainHandUsable(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var viewer = new FactoryControllerGameTests.Owner(f.level);
            viewer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE));
            var wand = equip(viewer, InteractionHand.OFF_HAND);
            helper.assertFalse(interact(viewer, f.target, InteractionHand.MAIN_HAND, false).isCanceled(),
                    "unbound tool leaves a chest or building interaction alone");
            ControllerAccess.grant(f.owner, f.hostId, viewer.getUUID(), ControllerRole.VIEWER);
            wand.set(DeviceRegistrar.HOST.get(), ControllerAccess.hostAt(f.level, f.anchor));
            helper.assertFalse(interact(viewer, f.target, InteractionHand.MAIN_HAND, false).isCanceled(),
                    "read-only tool cannot suppress a main-hand action");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void overlappingWandLibrariesDoNotRetargetTheConsoleOrJade(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var actor = fixture.owner;
            var pos = fixture.target;
            var a = equip(actor, InteractionHand.MAIN_HAND);
            interact(actor, fixture.anchor, InteractionHand.MAIN_HAND, true);
            helper.assertValueEqual(record(actor, pos), "registered", "controller A registers its buffer");
            var controller = fixture.anchor.east(4);
            FactoryControllerGameTests.place(fixture.level, controller, actor);
            try {
                var b = equip(actor, InteractionHand.MAIN_HAND);
                interact(actor, controller, InteractionHand.MAIN_HAND, true);
                helper.assertValueEqual(record(actor, pos), "registered", "overlap does not reserve world positions for another host");
                var console = ControllerAccess.activeGraph(actor);
                helper.assertValueEqual(console.hostId(), DeviceRegistrar.binding(a).hostId(), "binding B never selects its console");
                var first = fixture.owned.registrar.at(pos).device().id();
                var second = fixture.data.findController(DeviceRegistrar.binding(b).hostId()).registrar.at(pos).device().id();
                helper.assertFalse(first.equals(second), "physical libraries have independent registry identities");
                helper.assertValueEqual(RegistrarSessions.deviceRead(actor, pos).device(), second,
                        "Jade checks the current authorized wand, not the active console");
                actor.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                helper.assertValueEqual(RegistrarSessions.deviceRead(actor, pos).device(), first,
                        "without a bound wand, Jade can inspect the active console's registered row");
            } finally {
                fixture.level.removeBlock(controller, false);
            }
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void registrarChecksTheCubeCornersAndBothHalvesOfABorderChest(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var actor = fixture.owner;
            equip(actor, InteractionHand.MAIN_HAND);
            interact(actor, fixture.anchor, InteractionHand.MAIN_HAND, true);
            var corner = fixture.anchor.offset(16, 16, 16);
            var outside = corner.east();
            var half = fixture.anchor.offset(16, 16, 0);
            var partner = half.east();
            try {
                fixture.level.setBlockAndUpdate(corner, Blocks.BARREL.defaultBlockState());
                fixture.level.setBlockAndUpdate(outside, Blocks.BARREL.defaultBlockState());
                var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
                fixture.level.setBlockAndUpdate(half, state.setValue(ChestBlock.TYPE, ChestType.LEFT));
                fixture.level.setBlockAndUpdate(partner, state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
                helper.assertValueEqual(record(actor, corner), "registered", "the far diagonal corner is included");
                helper.assertValueEqual(record(actor, outside), "outside_range", "an axis offset of 17 is excluded");
                helper.assertValueEqual(UniversalDeviceAdapter.connectedChestPartner(fixture.level, half), partner, "fixture is a joined chest");
                helper.assertValueEqual(record(actor, half), "outside_range", "the in-range chest half cannot hide its out-of-range partner");
                helper.assertTrue(fixture.owned.registrar.at(half) == null, "rejected double chest produced no registration");
            } finally {
                for (var pos : new BlockPos[]{corner, outside, half, partner}) fixture.level.removeBlock(pos, false);
            }
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void ordinaryWandRecordDoesNotLoadAnInRangeChunk(GameTestHelper helper) {
        var level = helper.getLevel();
        var actor = new FactoryControllerGameTests.Owner(level);
        var anchor = new BlockPos(24_176_031, 70, 24_176_016);
        FactoryControllerGameTests.place(level, anchor, actor);
        try {
            var target = List.of(anchor.east(16), anchor.west(16), anchor.north(16), anchor.south(16)).stream()
                    .filter(pos -> !level.hasChunkAt(pos)).findFirst().orElseThrow();
            equip(actor, InteractionHand.MAIN_HAND);
            interact(actor, anchor, InteractionHand.MAIN_HAND, true);
            helper.assertValueEqual(record(actor, target), "unavailable", "an unloaded in-range target cannot be recorded");
            helper.assertFalse(level.hasChunkAt(target), "the wand did not load the target chunk");
        } finally {
            level.removeBlock(anchor, false);
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void viewerCanReadAHandedWandButCannotBindOrWriteAndRevocationHidesJade(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var owner = fixture.owner;
            var wand = equip(owner, InteractionHand.MAIN_HAND);
            interact(owner, fixture.anchor, InteractionHand.MAIN_HAND, true);
            helper.assertValueEqual(record(owner, fixture.target), "registered", "fixture device exists");
            var viewer = new FactoryControllerGameTests.Owner(fixture.level);
            var host = DeviceRegistrar.binding(wand);
            helper.assertValueEqual(ControllerAccess.grant(owner, host.hostId(), viewer.getUUID(), ControllerRole.VIEWER),
                    ControllerAccess.AclResult.APPLIED, "viewer grant");
            var fresh = equip(viewer, InteractionHand.MAIN_HAND);
            interact(viewer, fixture.anchor, InteractionHand.MAIN_HAND, true);
            helper.assertTrue(DeviceRegistrar.binding(fresh) == null, "viewer cannot bind a fresh item");
            viewer.setItemInHand(InteractionHand.MAIN_HAND, wand.copy());
            var read = RegistrarService.context(viewer, Source.WAND);
            helper.assertTrue(read != null && !read.writable(), "the handed wand admits only an authorized read");
            helper.assertValueEqual(RegistrarService.snapshot(read).getList("devices", Tag.TAG_COMPOUND).size(), 1,
                    "the viewer can inspect the host library");
            helper.assertValueEqual(record(viewer, fixture.target), "denied", "viewer cannot record or rebind a device");
            helper.assertValueEqual(DeviceRegistrarGameTests.registrarEdit(viewer, "TAG_CREATE", read.line().id, "denied", 0),
                    "denied", "viewer cannot edit tags");
            helper.assertTrue(RegistrarSessions.deviceRead(viewer, fixture.target) != null, "read-only actor can see Jade ownership");
            helper.assertValueEqual(ControllerAccess.remove(owner, host.hostId(), viewer.getUUID()), ControllerAccess.AclResult.APPLIED,
                    "viewer grant removed");
            helper.assertTrue(RegistrarSessions.deviceRead(viewer, fixture.target) == null
                    && RegistrarService.context(viewer, Source.WAND) == null, "revocation applies to wand views and Jade immediately on the server");
            helper.assertValueEqual(ControllerAccess.grant(owner, host.hostId(), viewer.getUUID(), ControllerRole.COLLABORATOR),
                    ControllerAccess.AclResult.APPLIED, "collaborator grant");
            viewer.setItemInHand(InteractionHand.MAIN_HAND, fresh);
            interact(viewer, fixture.anchor, InteractionHand.MAIN_HAND, true);
            helper.assertValueEqual(DeviceRegistrar.binding(fresh), host, "collaborator can bind their actual item");
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void unboundWrongDimensionAndReplacedWandsNeverUseTheConsoleAsFallback(GameTestHelper helper) {
        try (var fixture = new FactoryControllerGameTests.Fixture(helper)) {
            var actor = fixture.owner;
            var wand = equip(actor, InteractionHand.MAIN_HAND);
            helper.assertTrue(RegistrarService.context(actor, Source.WAND) == null, "a valid console doesn't authorize an unbound item");
            interact(actor, fixture.anchor, InteractionHand.MAIN_HAND, true);
            var host = DeviceRegistrar.binding(wand);
            wand.set(DeviceRegistrar.HOST.get(), new ControllerAccess.HostRef(Level.NETHER, host.pos(), host.hostId()));
            helper.assertTrue(RegistrarService.context(actor, Source.WAND) == null, "a binding in a different dimension is inert");
            RegistrarSessions.open(actor);
            helper.assertValueEqual(((TranslatableContents) actor.message.getContents()).getKey(),
                    "autoui.registrar.feedback.wand_wrong_dimension", "the wand explains a wrong-dimension binding");
            wand.set(DeviceRegistrar.HOST.get(), host);
            fixture.level.removeBlock(fixture.anchor, false);
            var replacement = FactoryControllerGameTests.place(fixture.level, fixture.anchor, actor);
            helper.assertFalse(host.hostId().equals(replacement.controllerId()), "same position is a new physical identity");
            helper.assertTrue(ControllerAccess.openLocal(actor, fixture.level, fixture.anchor), "the new console can be selected");
            helper.assertTrue(RegistrarService.context(actor, Source.WAND) == null, "the old bound wand cannot read the new controller");
        }
        helper.succeed();
    }

    private static String record(ServerPlayer actor, BlockPos pos) {
        actor.setPos(pos.getX() + .5, pos.getY() + 1, pos.getZ() - 1.5);
        return RegistrarService.click(RegistrarService.context(actor, Source.WAND), pos, Direction.NORTH, false, GraphWorkQueue.Compiler.DIRECT);
    }

    static ItemStack equip(ServerPlayer actor, InteractionHand hand) {
        var wand = new ItemStack(DeviceRegistrar.ITEM.get());
        actor.setItemInHand(hand, wand);
        return wand;
    }

    static PlayerInteractEvent.RightClickBlock interact(ServerPlayer actor, BlockPos pos, InteractionHand hand, boolean sneak) {
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.NORTH, pos, false);
        actor.setPos(pos.getX() + .5, pos.getY() + 1, pos.getZ() - 1.5);
        actor.setShiftKeyDown(sneak);
        var event = new PlayerInteractEvent.RightClickBlock(actor, hand, pos, hit);
        DeviceRegistrar.useOnBlock(event);
        actor.setShiftKeyDown(false);
        return event;
    }
}
