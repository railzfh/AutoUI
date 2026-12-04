package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
                helper.assertTrue(f.owned.create(), "separate consumer canvas");
                var downstream = f.owned.active();
                f.bindItems(downstream, buffer, f.target);
                expect(f, downstream, Op.TOGGLE_HANDOFF, 0, -1, "ok");

                f.start(upstream);
                turn(f);
                assertStocks(f, buffer, 320, 256, 0);
                assertPeer(f, 0, upstream.id, "UPSTREAM", "RUNNING", "NONE");
                var back = new JumpRequest(downstream.id, 0, upstream.id, 1);
                var wrongNode = new JumpRequest(downstream.id, 0, upstream.id, 0);
                helper.assertTrue(CanvasEditService.jump(f.owner, wrongNode).lineId() == null
                        && f.owned.active() == downstream, "a forged endpoint cannot select a canvas");
                var selected = CanvasEditService.jump(f.owner, back);
                helper.assertTrue(f.owned.active() == upstream && upstream.id.equals(selected.lineId()),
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
                LiveLineService.selectLine(f.data, f.owned, downstream.id);
                assertPeer(f, 0, upstream.id, "UPSTREAM", "PAUSED", "NONE");
                LiveLineService.selectLine(f.data, f.owned, upstream.id);
                var target = container(f, f.target);
                target.lockKey = new LockCode("handoff test lock");
                assertPeer(f, 1, downstream.id, "DOWNSTREAM", "BLOCKED", "INACCESSIBLE");
                target.lockKey = LockCode.NO_LOCK;

                var forward = new JumpRequest(upstream.id, 1, downstream.id, 0);
                f.owner.spectator = true;
                helper.assertTrue(CanvasEditService.jump(f.owner, forward).lineId() == null,
                        "jump gets no target after viewer access is revoked");
                f.owner.spectator = false;
                helper.assertTrue(f.owned.active() == upstream, "denied jump does not select another canvas");
                f.owner.permission = 2;
                f.owned.controllerPos = null;
                f.owner.setPos(f.anchor.getX() + 256.5, f.anchor.getY() + 1, f.anchor.getZ() + 0.5);
                helper.assertTrue(DagLineView.snapshot(f.owner, f.owned).nodes().stream().allMatch(n -> n.peers().isEmpty()),
                        "direct access outside the buffer's range discloses no peer count or details");
                helper.assertTrue(CanvasEditService.jump(f.owner, forward).lineId() == null && f.owned.active() == upstream,
                        "the range check is repeated even for direct access");
                f.owned.controllerPos = f.anchor;
                f.owner.permission = 0;
                moveOwner(f);
                expect(f, upstream, Op.TOGGLE_HANDOFF, 1, -1, "ok");
                helper.assertTrue(CanvasEditService.jump(f.owner, forward).lineId() == null,
                        "a stale jump is denied after the source is unmarked");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
            }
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
                aim(f, f.anchor.east(1024), Direction.NORTH);
                expect(f, line, Op.ADD_MEMBER, 0, -1, "unavailable");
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
