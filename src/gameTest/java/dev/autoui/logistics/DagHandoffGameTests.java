package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.FactoryControllerGameTests.add;
import static dev.autoui.logistics.FactoryControllerGameTests.edit;
import static dev.autoui.logistics.FactoryControllerGameTests.open;
import static dev.autoui.logistics.FactoryControllerGameTests.place;
import static dev.autoui.logistics.GraphGameTestEdits.token;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagHandoffGameTests {
    private record SidedStorage(Direction face, ItemStackHandler items) {}
    private static final Map<BlockPos, SidedStorage> SIDED = new HashMap<>();

    @SubscribeEvent
    public static void registerStorage(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, face) -> {
            var storage = SIDED.get(pos);
            return storage == null || storage.face() != face ? null : storage.items();
        }, Blocks.LAPIS_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void twoCanvasesMoveOnlyThroughTheSharedBarrelAndJumpToItsCurrentBinding(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            f.seedItems(576);
            moveOwner(f);
            var buffer = f.anchor.east();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                var upstream = f.owned.active();
                f.bindItems(upstream, f.source, buffer);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1, -1, "ok");
                var downstream = f.createLine();
                f.bindItems(downstream, buffer, f.target);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0, -1, "ok");

                f.start(upstream);
                turn(f);
                assertStocks(f, buffer, 320, 256, 0);
                assertPeer(f, 0, upstream.id, "UPSTREAM", "RUNNING", "NONE");
                var host = token(f.owner);
                var back = new JumpRequest(host, UUID.randomUUID(), downstream.id, 0, upstream.id, 1);
                var wrongNode = new JumpRequest(host, UUID.randomUUID(), downstream.id, 0, upstream.id, 0);
                helper.assertTrue(CanvasEditService.jump(f.owner, wrongNode).lineId() == null
                        && ControllerAccess.activeGraph(f.owner).line() == downstream, "a forged endpoint cannot select a canvas");
                var selected = CanvasEditService.jump(f.owner, back);
                helper.assertTrue(ControllerAccess.activeGraph(f.owner).line() == upstream && upstream.id.equals(selected.lineId()),
                        "the checked target becomes active");
                helper.assertValueEqual(selected.focusedNode(), 1, "jump locates the shared node, not the source chest");
                assertPeer(f, 1, downstream.id, "DOWNSTREAM", "PAUSED", "NONE");

                f.start(downstream);
                turn(f);
                assertStocks(f, buffer, 64, 256, 256);
                assertPeer(f, 1, downstream.id, "DOWNSTREAM", "RUNNING", "NONE");

                LiveLineService.stop(f.data, upstream);
                turn(f);
                assertStocks(f, buffer, 64, 0, 512);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, downstream.id), "select consumer");
                assertPeer(f, 0, upstream.id, "UPSTREAM", "PAUSED", "NONE");
                helper.assertTrue(ControllerAccess.selectLine(f.owner, upstream.id), "select producer");
                var target = container(f, f.target);
                target.lockKey = new LockCode("handoff test lock");
                assertPeer(f, 1, downstream.id, "DOWNSTREAM", "BLOCKED", "INACCESSIBLE");
                target.lockKey = LockCode.NO_LOCK;

                var forward = new JumpRequest(host, UUID.randomUUID(), upstream.id, 1, downstream.id, 0);
                f.owner.spectator = true;
                helper.assertTrue(CanvasEditService.jump(f.owner, forward).lineId() == null,
                        "jump gets no target after viewer access is revoked");
                f.owner.spectator = false;
                helper.assertTrue(open(f.owner, f.anchor) && ControllerAccess.selectLine(f.owner, upstream.id),
                        "restore the previously selected producer after revocation");
                f.owner.permission = 2;
                ControllerAccess.close(f.owner);
                f.owner.setPos(f.anchor.getX() + 256.5, f.anchor.getY() + 1, f.anchor.getZ() + 0.5);
                helper.assertTrue(DagLineView.snapshot(f.owner, f.owned).nodes().isEmpty(),
                        "an operator without a console session gets no buffer or peer details");
                helper.assertTrue(CanvasEditService.jump(f.owner, forward).lineId() == null,
                        "an operator cannot jump to a peer after the console session closes");
                f.owner.permission = 0;
                moveOwner(f);
                helper.assertTrue(open(f.owner, f.anchor) && ControllerAccess.selectLine(f.owner, upstream.id),
                        "owner can reopen and select the original line");
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1, -1, "ok");
                var fresh = new JumpRequest(token(f.owner), UUID.randomUUID(), upstream.id, 1, downstream.id, 0);
                helper.assertTrue(CanvasEditService.jump(f.owner, fresh).lineId() == null,
                        "a stale jump is denied after the source is unmarked");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void overlappingControllersCanSendBothWaysThroughOneRegisteredBarrel(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var other = new Owner(f.level);
            var otherPos = f.anchor.south(2);
            var buffer = f.anchor.east();
            var otherHost = place(f.level, otherPos, other).controllerId();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                helper.assertTrue(open(other, otherPos), "second survival owner can open their own controller");
                var right = f.data.findController(otherHost);
                var a = f.owned.active();
                var b = right.active();
                helper.assertFalse(f.hostId.equals(otherHost), "the overlapping factories have different host IDs");
                helper.assertValueEqual(a.id, b.id, "line IDs are local to each controller");

                var leftDevice = registerBuffer(f, f.owner, f.anchor, f.owned, a, buffer);
                var rightDevice = registerBuffer(f, other, otherPos, right, b, buffer);
                helper.assertFalse(leftDevice.equals(rightDevice), "both registrations keep distinct identities");
                helper.assertValueEqual(f.data.registrar.registrationsAt(buffer).size(), 2, "one barrel, two host-local reservations");
                helper.assertValueEqual(add(f.owner, a, f.source, Direction.NORTH), "ok", "left endpoint");
                helper.assertValueEqual(add(other, b, f.target, Direction.NORTH), "ok", "right endpoint");
                connectBuffer(helper, f.owner, a, 1, 0);
                connectBuffer(helper, other, b, 0, 1);

                f.start(a);
                FactoryScheduler.runInterval(f.level.getServer());
                assertStocks(f, buffer, 0, 32, 0);
                helper.assertTrue(FactoryControllerGameTests.startItems(other, f.data, b), "right controller starts");
                FactoryScheduler.runInterval(f.level.getServer());
                assertStocks(f, buffer, 0, 0, 32);
                helper.assertValueEqual(a.pendingCount() + b.pendingCount(), 0, "no forward escrow remains");

                helper.assertValueEqual(edit(f.owner, a, Op.REMOVE_EDGE, 0, -1).diagnostic(), "ok", "remove left outbound route");
                helper.assertValueEqual(edit(other, b, Op.REMOVE_EDGE, 0, -1).diagnostic(), "ok", "remove right inbound route");
                connectBuffer(helper, f.owner, a, 0, 1);
                connectBuffer(helper, other, b, 1, 0);
                helper.assertTrue(FactoryControllerGameTests.startItems(other, f.data, b), "right controller sends in reverse");
                FactoryScheduler.runInterval(f.level.getServer());
                assertStocks(f, buffer, 0, 32, 0);
                f.start(a);
                FactoryScheduler.runInterval(f.level.getServer());
                assertStocks(f, buffer, 32, 0, 0);
                helper.assertValueEqual(a.pendingCount() + b.pendingCount(), 0, "no return escrow remains");
                helper.succeed();
            } finally {
                f.level.removeBlock(otherPos, false);
                f.level.removeBlock(buffer, false);
            }
        }
    }

    private static UUID registerBuffer(FactoryControllerGameTests.Fixture f, Owner owner, BlockPos anchor,
                                       LiveLineData.PlayerLines host, LiveLineData.Line line, BlockPos buffer) {
        var hand = InteractionHand.MAIN_HAND;
        var wand = new ItemStack(DeviceRegistrar.ITEM.get());
        owner.setItemInHand(hand, wand);
        owner.setPos(anchor.getX() + 0.5, anchor.getY() + 1, anchor.getZ() - 1.5);
        owner.setShiftKeyDown(true);
        var hit = new BlockHitResult(Vec3.atCenterOf(anchor), Direction.NORTH, anchor, false);
        DeviceRegistrar.useOnBlock(new PlayerInteractEvent.RightClickBlock(owner, hand, anchor, hit));
        owner.setShiftKeyDown(false);
        var binding = DeviceRegistrar.binding(wand);
        f.helper.assertTrue(binding != null && binding.hostId().equals(host.controllerId), "wand is bound to its actual controller");
        f.helper.assertValueEqual(RegistrarService.click(RegistrarService.context(owner, Source.WAND), buffer,
                Direction.NORTH, false, GraphWorkQueue.Compiler.DIRECT), "registered", "physical buffer registration");
        var row = host.registrar.at(buffer);
        f.helper.assertTrue(row != null, "successful registration is indexed under this host");
        var device = row.device().id();
        var context = RegistrarService.context(owner, Source.CONSOLE);
        var session = token(owner);
        var reference = new RegistrarNetwork.Request(RegistrarNetwork.Op.REFERENCE, line.id, device.toString(), -1,
                RegistrarNetwork.NO_VIEW, Source.CONSOLE, session.hostId(), session.sessionId());
        f.helper.assertTrue(RegistrarService.apply(owner, context, reference) == null, "reference the buffer into this host's line");
        var frontBoth = new RegistrarNetwork.Request(RegistrarNetwork.Op.PORT, line.id, device.toString(), Port.BOTH,
                RegistrarNetwork.NO_VIEW, Source.CONSOLE, session.hostId(), session.sessionId());
        f.helper.assertTrue(RegistrarService.apply(owner, RegistrarService.context(owner, Source.CONSOLE), frontBoth) == null,
                "configure the registered front as an item input and output");
        return device;
    }

    private static void connectBuffer(GameTestHelper helper, Owner owner, LiveLineData.Line line, int from, int to) {
        helper.assertValueEqual(edit(owner, line, Op.ADD_EDGE, from, to).diagnostic(), "ok", "wire a route through the shared barrel");
        if (!line.dag.graph.policy(0).handoff()) {
            helper.assertValueEqual(edit(owner, line, Op.TOGGLE_HANDOFF, 0, -1).diagnostic(), "ok", "mark the registered barrel as a buffer");
        }
    }

    @GameTest(template = "line_test")
    public static void membersCannotSubstituteADifferentSideEvenOnTheSameBlockType(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            moveOwner(f);
            var primary = f.anchor.above(2);
            var candidate = primary.above();
            SIDED.put(primary, new SidedStorage(Direction.NORTH, new ItemStackHandler(1)));
            SIDED.put(candidate, new SidedStorage(Direction.SOUTH, new ItemStackHandler(1)));
            try {
                f.level.setBlockAndUpdate(primary, Blocks.LAPIS_BLOCK.defaultBlockState());
                f.level.setBlockAndUpdate(candidate, Blocks.LAPIS_BLOCK.defaultBlockState());
                var line = f.owned.active();
                aim(f, primary, Direction.NORTH);
                expect(f, line, Op.ADD_NODE, -1, -1, "ok");
                aim(f, candidate, Direction.SOUTH);
                var before = line.dag;
                expect(f, line, Op.ADD_MEMBER, 0, -1, "unavailable");
                helper.assertTrue(line.dag == before, "the south capability did not change the shared north port");
                helper.succeed();
            } finally {
                for (var pos : List.of(primary, candidate)) {
                    f.level.removeBlock(pos, false);
                    SIDED.remove(pos);
                }
            }
        }
    }

    @GameTest(template = "line_test")
    public static void nonBufferAndInvalidMemberEditsDoNotMutateRunIntentOrBindings(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            moveOwner(f);
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            var before = line.dag;
            var candidate = f.anchor.east();
            f.level.setBlockAndUpdate(candidate, Blocks.FURNACE.defaultBlockState());
            try {
                aim(f, candidate, Direction.UP);
                expect(f, line, Op.ADD_MEMBER, 0, -1, "unavailable");
                aim(f, f.target, Direction.NORTH);
                expect(f, line, Op.ADD_MEMBER, 0, -1, "invalid");
                var outside = f.anchor.east(1024);
                aim(f, outside, Direction.NORTH);
                expect(f, line, Op.ADD_MEMBER, 0, -1, "denied");
                helper.assertFalse(f.level.hasChunkAt(outside), "reject the out-of-range member without loading its chunk");
                f.level.setBlockAndUpdate(candidate, Blocks.CHEST.defaultBlockState());
                container(f, candidate).lockKey = new LockCode("member test lock");
                aim(f, candidate, Direction.NORTH);
                expect(f, line, Op.ADD_MEMBER, 0, -1, "denied");
                helper.assertTrue(line.dag == before && line.running && line.desiredRunning, "no failed edit published");

                container(f, candidate).lockKey = LockCode.NO_LOCK;
                expect(f, line, Op.ADD_MEMBER, 0, -1, "ok");
                expect(f, line, Op.SET_DISPATCH, 0, ParallelDispatchMode.PRIORITY_FILL.ordinal(), "ok");
                var views = DagLineView.snapshot(f.owner, f.owned).nodes();
                helper.assertValueEqual(views.getFirst().members().getLast().pos(), candidate, "member appears in owner snapshot");
                expect(f, line, Op.REMOVE_MEMBER, 0, 1, "ok");
                helper.assertValueEqual(line.dag.graph.policy(0).members(), List.of(), "removal clears the logical member");

                f.level.setBlockAndUpdate(candidate, Blocks.FURNACE.defaultBlockState());
                aim(f, candidate, Direction.UP);
                expect(f, line, Op.ADD_NODE, -1, -1, "ok");
                var furnaceGraph = line.dag;
                expect(f, line, Op.TOGGLE_HANDOFF, 2, -1, "unavailable");
                helper.assertTrue(line.dag == furnaceGraph, "a processor is not a physical storage buffer");
                helper.succeed();
            } finally {
                f.level.removeBlock(candidate, false);
            }
        }
    }

    private static void moveOwner(FactoryControllerGameTests.Fixture f) {
        f.owner.setPos(f.anchor.getX() + 0.5, f.anchor.getY() + 1, f.anchor.getZ() + 0.5);
    }

    private static void turn(FactoryControllerGameTests.Fixture f) {
        FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
    }

    private static BaseContainerBlockEntity container(FactoryControllerGameTests.Fixture f, BlockPos pos) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(pos);
    }

    private static void assertStocks(FactoryControllerGameTests.Fixture f, BlockPos buffer, int source, int held, int target) {
        f.helper.assertValueEqual(List.of(container(f, f.source).countItem(Items.IRON_INGOT),
                container(f, buffer).countItem(Items.IRON_INGOT), container(f, f.target).countItem(Items.IRON_INGOT)),
                List.of(source, held, target), "source, shared barrel and target conserve the seeded stock");
    }

    private static void assertPeer(FactoryControllerGameTests.Fixture f, int node, String target, String direction,
                                   String state, String reason) {
        var view = DagLineView.snapshot(f.owner, f.owned).nodes().stream().filter(n -> n.id() == node).findFirst().orElseThrow();
        f.helper.assertValueEqual(view.peers().size(), 1, "exactly one visible peer");
        var peer = view.peers().getFirst();
        f.helper.assertValueEqual(List.of(peer.lineId(), peer.direction(), peer.state(), peer.reason()),
                List.of(target, direction, state, reason), "handoff direction and peer state");
    }

    private static void aim(FactoryControllerGameTests.Fixture f, BlockPos pos, Direction face) {
        f.owner.aimed = new BlockHitResult(Vec3.atCenterOf(pos), face, pos, false);
    }

    private static void expect(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, Op op, int a, int b, String diagnostic) {
        f.helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, new Request(line.id, op, a, b)).diagnostic(), diagnostic, op.name());
    }
}
