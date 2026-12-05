package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.RelativeNeed;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Requirement;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.EdgeFilter.ComponentMode.IGNORE_COMPONENTS;
import static dev.autoui.logistics.dag.EdgeFilter.Mode.ALLOWLIST;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.ThresholdRule.Mode.SOURCE_ABOVE;
import static dev.autoui.logistics.dag.ThresholdRule.Mode.TARGET_BELOW;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.ABSOLUTE;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ChemicalTransportGameTests {
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");
    private static final ResourceLocation HYDROGEN = ResourceLocation.parse("mekanism:hydrogen");
    private static final ResourceLocation OXIDIZER = ResourceLocation.parse("c:oxidizers");

    @GameTest(template = "line_test")
    public static void heldChemicalIsReadOnTheServerOnlyAfterCompareAndSet(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var held = new Tank(1000);
            held.stack = oxygen(25);
            var bridge = new Bridge(Map.of(f.source, new Tank(1000), f.target, new Tank(1000)), held);
            f.owner.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.GLASS_BOTTLE, 16));
            if (!ModList.get().isLoaded("mekanism")) {
                helper.assertTrue(ChemicalCapabilities.heldSampleId(f.owner.getMainHandItem()) == null,
                        "missing Mekanism is safe on the dedicated server");
            }
            ChemicalCapabilities.withBridge(bridge, () -> {
                var line = f.owned.active();
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, f.source, SOUTH, CHEMICAL),
                        "unavailable", "an unexposed face cannot use another face's tank");
                f.bindMedia(line, CHEMICAL);
                applyFilter(f, line, UUID.randomUUID(), Selection.EMPTY, true, "edit_conflict");
                var capture = new DagFilterNetwork.Request(GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, 0,
                        CHEMICAL, line.graphRevision, Selection.EMPTY, true);
                f.owner.spectator = true;
                helper.assertValueEqual(DagFilterNetwork.apply(f.owner, capture).view().diagnostic(), "denied",
                        "an otherwise valid capture cannot sample after the actor loses authorization");
                f.owner.spectator = false;
                helper.assertTrue(FactoryControllerGameTests.open(f.owner, f.anchor), "owner reopens the revoked console");
                helper.assertValueEqual(bridge.itemProbes, 0, "stale packets cannot sample the held capability");
                applyFilter(f, line, line.graphRevision, Selection.EMPTY, true, "ok");
                helper.assertValueEqual(line.dag.graph.edges().getFirst().filter().selection().selectors(),
                        List.of("mekanism:oxygen"), "server-resolved registry ID");
                helper.assertValueEqual(bridge.itemProbes, 1, "one item capability probe");
                helper.assertValueEqual(f.owner.getMainHandItem().getCount(), 16, "the original hand stack is untouched");
                helper.assertValueEqual(held.stack.amount(), 25L, "sample does not drain the container");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void gatedRejectingAndThresholdIdleTagEdgeKeepsItsMaterial(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var fallbackPos = f.anchor.east();
            var relay = f.anchor.above(2);
            f.level.setBlockAndUpdate(fallbackPos, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            var source = new Tank(5000);
            var receiver = new Tank(5000);
            var fallback = new Tank(5000);
            source.stack = oxygen(2500);
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, source, f.target, receiver, fallbackPos, fallback), null), () -> {
                var line = f.owned.active();
                f.bindMedia(line, CHEMICAL);
                add(f, line, fallbackPos);
                expect(f, FactoryControllerGameTests.connect(f.owner, line, 0, 2, CHEMICAL, NORTH, NORTH));
                helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, relay, NORTH),
                        "ok", "bind the stock relay");
                expect(f, FactoryControllerGameTests.edit(f.owner, line, Op.BIND_RELAY, 0, 3));
                expect(f, GraphGameTestEdits.apply(f.owner, new Request(line.id, Op.SET_POLICY, 0, -1, CHEMICAL,
                        -1, -1, EdgeRole.NORMAL, 0, new ThresholdRule(TARGET_BELOW, ABSOLUTE, 600))));
                applyFilter(f, line, line.graphRevision,
                        new Selection(ALLOWLIST, IGNORE_COMPONENTS, List.of("#c:oxidizers")), false, "ok");
                f.start(line);
                turn(f);
                helper.assertValueEqual(line.dag.edge(0).state, "gated", "unpowered chemical edge");
                helper.assertValueEqual(source.stack.amount(), 2500L, "gated stock remains at its source");
                f.level.setBlockAndUpdate(relay.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                receiver.reject = true;
                turn(f);
                helper.assertValueEqual(line.dag.edge(0).state, "rejected", "target refuses oxygen");
                helper.assertTrue(fallback.stack.isEmpty(), "rejection never falls through an explicit tag route");
                receiver.reject = false;
                for (int round = 0; round < 16 && !"threshold_met".equals(line.dag.edge(0).state); round++) turn(f);
                helper.assertValueEqual(receiver.stack.amount(), 600L, "whole-tank threshold clips delivery");
                helper.assertValueEqual(line.dag.edge(0).state, "threshold_met", "target is at threshold");
                helper.assertTrue(fallback.stack.isEmpty(), "threshold idle keeps the same owner");
                source.stack = new ChemicalStack(HYDROGEN, 100);
                for (int round = 0; round < 16 && fallback.stack.isEmpty(); round++) turn(f);
                helper.assertValueEqual(fallback.stack.id(), HYDROGEN, "unmatched chemical goes to the fallback");
                helper.assertValueEqual(fallback.stack.amount(), 100L, "fallback does not move reserved oxygen");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void unknownChemicalCommitStopsTheLineWithoutRefundingDeliveredStock(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var source = new Tank(8_000_000_000L);
            var target = new Tank(8_000_000_000L);
            source.stack = oxygen(6_000_000_000L);
            target.throwAfterInsert = true;
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, source, f.target, target), null), () -> {
                var line = f.owned.active();
                f.bindMedia(line, CHEMICAL);
                f.start(line);
                turn(f);
                helper.assertTrue(!line.running && !line.desiredRunning, "unaccounted write immediately stops the line");
                helper.assertValueEqual(line.dag.edge(0).lost, 8000, "only this turn's chemical budget is at risk");
                helper.assertValueEqual(line.dag.edge(0).telemetryFaultNode, 1, "fault points to the uncertain receiver");
                helper.assertValueEqual(source.stack.amount(), 5_999_992_000L, "source is not blindly refunded");
                helper.assertValueEqual(target.stack.amount(), 8000L, "third-party write happened exactly once");
                turn(f);
                helper.assertValueEqual(target.stack.amount(), 8000L, "a stopped line does not retry the write");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void parallelChemicalSourcesRotateWithinTheSameLogicalBudget(GameTestHelper helper) {
        try (var budgets = GameTestBudgets.limit(helper, CHEMICAL, 1000); var f = new FactoryControllerGameTests.Fixture(helper)) {
            var extra = f.anchor.west(2);
            f.level.setBlockAndUpdate(extra, Blocks.CHEST.defaultBlockState());
            var first = new Tank(5000);
            var second = new Tank(5000);
            var target = new Tank(5000);
            first.stack = oxygen(2500);
            second.stack = oxygen(2500);
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, first, f.target, target, extra, second), null), () -> {
                var line = f.owned.active();
                f.bindMedia(line, CHEMICAL);
                f.owner.aimed = new BlockHitResult(Vec3.atCenterOf(extra), NORTH, extra, false);
                expect(f, FactoryControllerGameTests.edit(f.owner, line, Op.ADD_MEMBER, 0, -1));
                f.start(line);
                turn(f);
                helper.assertValueEqual(List.of(first.stack.amount(), second.stack.amount(), target.stack.amount()),
                        List.of(1500L, 2500L, 1000L), "the primary spent the shared budget once");
                turn(f);
                helper.assertValueEqual(List.of(first.stack.amount(), second.stack.amount(), target.stack.amount()),
                        List.of(1500L, 1500L, 2000L), "both physical sources participate");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void anEmptyChemicalArrayWaitsForTheLargeSourceThenBacksOff(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var extra = f.anchor.west(2);
            f.level.setBlockAndUpdate(extra, Blocks.CHEST.defaultBlockState());
            var large = new Tank(5000) {
                @Override public int tanks() { return 4096; }
            };
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, large, f.target, new Tank(5000),
                    extra, new Tank(5000)), null), () -> {
                var line = f.owned.active();
                f.bindMedia(line, CHEMICAL);
                f.owner.aimed = new BlockHitResult(Vec3.atCenterOf(extra), NORTH, extra, false);
                expect(f, FactoryControllerGameTests.edit(f.owner, line, Op.ADD_MEMBER, 0, -1));
                f.start(line);
                for (int round = 1; round <= 128; round++) {
                    turn(f);
                    helper.assertValueEqual(line.dag.edge(0).state, round % 64 == 0 ? "empty" : "waiting",
                            "an empty member cannot make the large member's incomplete scan conclusive");
                    helper.assertValueEqual(line.dag.backoffMultiplier(0), round == 128 ? 2 : 1,
                            "only completed source sweeps contribute to adaptive backoff");
                }
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void feedbackChemicalReturnsIntoARealBufferWithoutSameTurnReextraction(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var upstream = new Tank(5000);
            var downstream = new Tank(5000);
            downstream.stack = oxygen(1600);
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, upstream, f.target, downstream), null), () -> {
                var line = f.owned.active();
                f.bindMedia(line, CHEMICAL);
                expect(f, GraphGameTestEdits.apply(f.owner, new Request(line.id, Op.ADD_EDGE, 1, 0, CHEMICAL,
                        0, 0, EdgeRole.FEEDBACK, 0, new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 1000))));
                f.start(line);
                turn(f);
                helper.assertValueEqual(upstream.stack.amount(), 600L, "feedback reaches upstream storage");
                helper.assertValueEqual(downstream.stack.amount(), 1000L, "feedback preserves its source reserve");
                helper.assertValueEqual(line.dag.edge(0).moved, 0, "received stock is not extracted again this turn");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void chemicalHandoffTracksOnlyTheSharedPhysicalTank(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var bufferPos = f.anchor.east();
            f.level.setBlockAndUpdate(bufferPos, Blocks.BARREL.defaultBlockState());
            var from = new Tank(10_000);
            var buffer = new Tank(10_000);
            var to = new Tank(10_000);
            from.stack = oxygen(10_000);
            ChemicalCapabilities.withBridge(new Bridge(Map.of(f.source, from, bufferPos, buffer, f.target, to), null), () -> {
                var first = f.owned.active();
                add(f, first, f.source);
                add(f, first, bufferPos);
                expect(f, FactoryControllerGameTests.connect(f.owner, first, 0, 1, CHEMICAL, NORTH, NORTH));
                expect(f, FactoryControllerGameTests.edit(f.owner, first, Op.TOGGLE_HANDOFF, 1, -1));
                f.start(first);
                turn(f);
                helper.assertValueEqual(List.of(from.stack.amount(), buffer.stack.amount(), to.stack.amount()),
                        List.of(2000L, 8000L, 0L), "producer delivers only to the physical buffer");
                LiveLineService.stop(f.data, first);
                var second = f.createLine();
                add(f, second, bufferPos);
                add(f, second, f.target);
                expect(f, FactoryControllerGameTests.connect(f.owner, second, 0, 1, CHEMICAL, NORTH, NORTH));
                expect(f, FactoryControllerGameTests.edit(f.owner, second, Op.TOGGLE_HANDOFF, 0, -1));
                var peer = DagLineView.snapshot(f.owner, f.owned).nodes().getFirst().peers();
                helper.assertTrue(peer.size() == 1 && first.id.equals(peer.getFirst().lineId()), "same raw handler proves the peer");
                f.start(second);
                turn(f);
                helper.assertValueEqual(List.of(from.stack.amount(), buffer.stack.amount(), to.stack.amount()),
                        List.of(2000L, 0L, 8000L), "only the shared storage carries stock between canvases");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintScanMatchesTheChemicalFaceAndStorageRequirement(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var bridge = new Bridge(Map.of(f.target, new Tank(500)), null);
            ChemicalCapabilities.withBridge(bridge, () -> {
                var block = ResourceLocation.withDefaultNamespace("chest");
                var need = new Need(CHEMICAL, NORTH, true, false, true);
                var requirement = new RelativeNeed(CHEMICAL, RelativeFace.FRONT, true, false, true);
                var scan = BlueprintDeviceScan.collect(f.owner, f.anchor, 10, f.owned.active().id,
                        List.of(new Requirement(0, block, List.of(requirement))), Map.of());
                helper.assertTrue(scan.candidates().stream().anyMatch(candidate -> candidate.pos().equals(f.target)
                                && candidate.ports().stream().anyMatch(port -> port.supports(need))),
                        "loaded sided tank proves the blueprint's buffer need");
                helper.assertTrue(scan.candidates().stream().noneMatch(candidate -> candidate.pos().equals(f.source)),
                        "item/fluid capabilities are not evidence of a chemical port");
            });
            helper.succeed();
        }
    }

    private static void applyFilter(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, UUID expected,
                                    Selection selection, boolean capture, String diagnostic) {
        var request = new DagFilterNetwork.Request(GraphGameTestEdits.token(f.owner), UUID.randomUUID(), line.id, 0,
                CHEMICAL, expected, selection, capture);
        f.helper.assertTrue(request.valid(), "valid chemical filter request");
        f.helper.assertValueEqual(DagFilterNetwork.apply(f.owner, request).view().diagnostic(), diagnostic, "filter edit");
    }

    private static void add(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, BlockPos pos) {
        f.helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, pos, NORTH, CHEMICAL), "ok", "chemical binding");
    }

    private static void expect(FactoryControllerGameTests.Fixture f, DagNetwork.Reply reply) {
        f.helper.assertValueEqual(reply.diagnostic(), "ok", "graph edit");
    }

    private static void turn(FactoryControllerGameTests.Fixture f) {
        FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
    }

    private static ChemicalStack oxygen(long amount) { return new ChemicalStack(OXYGEN, amount, OXIDIZER::equals); }

    private static final class Bridge implements ChemicalCapabilities.Bridge {
        private final Map<BlockPos, Tank> ports;
        private final Tank held;
        private int itemProbes;

        Bridge(Map<BlockPos, Tank> ports, Tank held) {
            this.ports = ports;
            this.held = held;
        }

        @Override public ChemicalPort block(Level level, BlockPos pos, Direction face) {
            var tank = face == NORTH ? ports.get(pos) : null;
            // Distinct adapters must still identify one proven underlying handler.
            return tank == null ? null : new ChemicalPort() {
                @Override public Object backingIdentity() { return tank; }
                @Override public int tanks() { return tank.tanks(); }
                @Override public ChemicalStack contents(int slot) { return tank.contents(slot); }
                @Override public long capacity(int slot) { return tank.capacity(slot); }
                @Override public ChemicalStack extract(int slot, long amount, boolean simulate) { return tank.extract(slot, amount, simulate); }
                @Override public ChemicalStack insert(int slot, ChemicalStack stack, boolean simulate) { return tank.insert(slot, stack, simulate); }
            };
        }

        @Override public ChemicalPort item(ItemStack item) {
            itemProbes++;
            return item.is(Items.GLASS_BOTTLE) && item.getCount() == 1 ? held : null;
        }
    }

    private static class Tank implements ChemicalPort {
        private final long capacity;
        private ChemicalStack stack = ChemicalStack.EMPTY;
        private boolean reject, throwAfterInsert;

        Tank(long capacity) { this.capacity = capacity; }
        @Override public int tanks() { return 1; }
        @Override public ChemicalStack contents(int tank) { return stack; }
        @Override public long capacity(int tank) { return capacity; }

        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            long taken = Math.min(amount, stack.amount());
            var result = stack.withAmount(taken);
            if (!simulate) stack = stack.withAmount(stack.amount() - taken);
            return result;
        }

        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            if (reject || !stack.isEmpty() && !stack.id().equals(offer.id())) return offer;
            long accepted = Math.min(capacity - stack.amount(), offer.amount());
            if (!simulate && accepted > 0) {
                stack = offer.withAmount(stack.amount() + accepted);
                if (throwAfterInsert) throw new IllegalStateException("uncertain delivery");
            }
            return offer.withAmount(offer.amount() - accepted);
        }
    }
}
