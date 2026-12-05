package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Apply;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Change;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Copy;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Paste;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Restore;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.DagNetwork.Op.*;
import static dev.autoui.logistics.FactoryControllerGameTests.add;
import static dev.autoui.logistics.FactoryControllerGameTests.connect;
import static dev.autoui.logistics.FactoryControllerGameTests.edit;
import static dev.autoui.logistics.GraphGameTestEdits.token;
import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.NORTH;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class CanvasFilterAuthorizationGameTests {
    private static final Selection IRON = new Selection(ALLOWLIST, IGNORE_COMPONENTS, List.of("minecraft:iron_ingot"));

    @GameTest(template = "line_test")
    public static void pasteRechecksTheLockedTargetMemberBeforePublishingFilters(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var donor = f.filter(0).step();
            helper.assertTrue(donor != null, "donor rule edited");
            var paste = new Paste(1, f.canvas(new Copy(0)).clipboard());
            f.start();
            f.member().lockKey = new LockCode("canvas_filter_test");
            f.line.dag.edge(1).pending = new ItemStack(Items.IRON_INGOT, 3);
            f.assertUnchanged(paste, "denied"); // A locked endpoint takes precedence over disclosing escrow.
            helper.assertValueEqual(f.line.pendingCount(), 3, "the escrow stays with its original edge");
            f.member().lockKey = LockCode.NO_LOCK;
            f.assertUnchanged(paste, "held");
            f.member().lockKey = new LockCode("canvas_filter_test");
            f.line.dag.edge(1).pending = ItemStack.EMPTY;
            f.assertUnchanged(paste, "denied");

            f.member().lockKey = LockCode.NO_LOCK;
            var pasted = f.canvas(paste);
            helper.assertTrue(pasted.step() != null, "the same clipboard can be pasted after unlocking");
            helper.assertValueEqual(pasted.step().before(), donor.after(), "refused pastes did not append a checkpoint");
            helper.assertValueEqual(f.line.dag.graph.edges().getLast().filter().selection(), IRON, "target rule entered history");
            helper.assertFalse(f.line.running || f.line.desiredRunning, "a real edit pauses");
            f.start();
            f.member().lockKey = new LockCode("canvas_filter_test");
            f.assertUnchanged(paste, "ok");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void undoRechecksTheRelayAfterWorldInteractionIsRevoked(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var undo = new Restore(f.filter(1).step().before());
            f.start();
            var border = f.base.level.getWorldBorder();
            var original = border.createSettings();
            try {
                border.setCenter(f.base.anchor.getX(), f.base.anchor.getZ());
                border.setSize(8);
                helper.assertFalse(f.base.owner.mayInteract(f.base.level, f.relay), "vanilla denies the relay outside the border");
                helper.assertTrue(f.base.owner.mayInteract(f.base.level, f.memberPos), "the target member remains accessible");
                f.assertUnchanged(undo, "denied");
            } finally {
                border.applySettings(original);
            }
            helper.assertValueEqual(f.canvas(undo).view().diagnostic(), "ok", "the same undo remains available");
            helper.assertTrue(f.line.dag.graph.edges().getLast().filter().isEmpty(), "authorized undo removes the rule");
            helper.assertFalse(f.line.running || f.line.desiredRunning, "authorized undo pauses");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void redoRechecksTheLockedMemberBeforeRestoringALegacyRule(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var threshold = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 200);
            var policy = new Request(f.line.id, SET_POLICY, 1, -1, ITEM, -1, -1, EdgeRole.OVERFLOW, 2, threshold);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.base.owner, policy).diagnostic(), "ok", "configure branch policy");
            helper.assertValueEqual(edit(f.base.owner, f.line, TOGGLE_EDGE, 1, -1).diagnostic(), "ok", "pause branch edge");
            var unfiltered = f.line.dag.graph.edges().getLast();
            f.base.owner.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT));
            var legacy = f.canvas(new Apply(new Request(f.line.id, SET_HELD, 1, -1)));
            helper.assertValueEqual(f.canvas(new Restore(legacy.step().before())).view().diagnostic(), "ok", "initial undo");
            var redo = new Restore(legacy.step().after());
            f.start();
            f.member().lockKey = new LockCode("canvas_filter_test");
            f.assertUnchanged(redo, "denied");

            f.member().lockKey = LockCode.NO_LOCK;
            helper.assertValueEqual(f.canvas(redo).view().diagnostic(), "ok", "the same redo remains available");
            helper.assertValueEqual(f.line.dag.graph.edges().getLast().allow(), List.of("minecraft:iron_ingot"), "legacy rule restored");
            helper.assertFalse(f.line.running || f.line.desiredRunning, "authorized redo pauses");
            f.start();
            var clear = new Apply(new Request(f.line.id, CLEAR_FILTER, 1, -1));
            f.member().lockKey = new LockCode("canvas_filter_test");
            f.assertUnchanged(clear, "denied");
            f.member().lockKey = LockCode.NO_LOCK;
            helper.assertValueEqual(f.canvas(clear).view().diagnostic(), "ok", "legacy rule can be cleared after unlocking");
            helper.assertValueEqual(f.line.dag.graph.edges().getLast(), unfiltered, "clearing preserves all non-filter fields");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void policyOnlyPasteAndUndoDoNotRecheckUnchangedFilters(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            f.filter(0);
            f.filter(1);
            var policy = new Request(f.line.id, SET_POLICY, 0, -1, ITEM, -1, -1, EdgeRole.NORMAL, 2, ThresholdRule.NONE);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.base.owner, policy).diagnostic(), "ok", "donor priority edited");
            var paste = new Paste(1, f.canvas(new Copy(0)).clipboard());
            f.member().lockKey = new LockCode("canvas_filter_test");
            var pasted = f.canvas(paste);
            helper.assertTrue(pasted.step() != null, "policy-only paste still succeeds");
            helper.assertValueEqual(f.line.dag.graph.edges().getLast().priority(), 2, "priority pasted");
            helper.assertValueEqual(f.canvas(new Restore(pasted.step().before())).view().diagnostic(), "ok", "policy-only undo");
            helper.assertValueEqual(f.line.dag.graph.edges().getLast().priority(), 0, "priority restored");
            helper.succeed();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        final BlockPos target, memberPos, relay;

        Fixture(GameTestHelper helper) {
            this.helper = helper;
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
            target = base.anchor.above(2);
            memberPos = base.anchor.above(4);
            relay = base.anchor.east(5);
            base.bindItems(line, base.source, base.target);
            base.level.setBlockAndUpdate(target, Blocks.BARREL.defaultBlockState());
            base.level.setBlockAndUpdate(memberPos, Blocks.BARREL.defaultBlockState());
            base.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            helper.assertValueEqual(add(base.owner, line, target, NORTH), "ok", "branch target");
            helper.assertValueEqual(connect(base.owner, line, 0, 2, ITEM, NORTH, NORTH).diagnostic(), "ok", "branch edge");
            base.owner.aimed = new BlockHitResult(Vec3.atCenterOf(memberPos), NORTH, memberPos, false);
            helper.assertValueEqual(edit(base.owner, line, ADD_MEMBER, 2, -1).diagnostic(), "ok", "non-primary branch receiver");
            helper.assertValueEqual(add(base.owner, line, relay, NORTH), "ok", "branch relay");
            helper.assertValueEqual(edit(base.owner, line, BIND_RELAY, 1, 3).diagnostic(), "ok", "bind relay");
            member().setItem(0, new ItemStack(Items.IRON_INGOT, 5));
        }

        Result filter(int edge) {
            var result = DagFilterNetwork.apply(base.owner,
                    new DagFilterNetwork.Request(token(base.owner), UUID.randomUUID(), line.id, edge, ITEM,
                            line.graphRevision, IRON, false));
            helper.assertValueEqual(result.view().diagnostic(), "ok", "authorized direct filter edit");
            return result;
        }

        Result canvas(Change change) {
            return CanvasEditService.apply(base.owner,
                    new CanvasEditNetwork.Request(token(base.owner), UUID.randomUUID(), line.id, line.graphRevision, change));
        }

        void assertUnchanged(Change change, String diagnostic) {
            var before = line.dag;
            var revision = line.graphRevision;
            var items = stock();
            var result = canvas(change);
            helper.assertValueEqual(result.view().diagnostic(), diagnostic, "canvas result");
            helper.assertTrue(result.step() == null && result.clipboard() == null, "no history receipt");
            helper.assertValueEqual(result.view().revision(), revision, "unchanged revision on the wire");
            helper.assertTrue(line.dag == before && line.graphRevision.equals(revision), "graph and revision untouched");
            helper.assertTrue(line.running && line.desiredRunning, "running and desired states untouched");
            helper.assertValueEqual(stock(), items, "source, primary and member inventory untouched");
        }

        private List<Integer> stock() {
            return List.of(container(base.source).countItem(Items.IRON_INGOT), container(base.target).countItem(Items.IRON_INGOT),
                    container(target).countItem(Items.IRON_INGOT), member().countItem(Items.IRON_INGOT));
        }

        private BaseContainerBlockEntity container(BlockPos pos) { return (BaseContainerBlockEntity) base.level.getBlockEntity(pos); }
        BaseContainerBlockEntity member() { return container(memberPos); }
        void start() { base.start(line); }

        @Override public void close() {
            CanvasEditService.clear(base.owner);
            for (var pos : List.of(memberPos, target, relay)) base.level.removeBlock(pos, false);
            base.close();
        }
    }
}
