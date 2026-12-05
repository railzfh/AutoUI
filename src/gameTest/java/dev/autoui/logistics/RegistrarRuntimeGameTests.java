package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;
import static net.minecraft.core.Direction.NORTH;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class RegistrarRuntimeGameTests {
    private static final ResourceLocation CHEST = ResourceLocation.withDefaultNamespace("chest");

    @GameTest(template = "line_test")
    public static void joinedOrdinaryChestCannotReadAnotherCanvasReservation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var partner = f.source.south();
            f.level.setBlockAndUpdate(partner, Blocks.CHEST.defaultBlockState());
            try {
                hold(f);
                var line = f.owned.active();
                var source = register(f, line.id, f.source);
                var target = register(f, line.id, f.target);
                var threshold = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.ABSOLUTE, 8);
                wire(f, line, source, target, threshold);
                f.start(line);
                helper.assertTrue(f.owned.create(), "second canvas created");
                register(f, f.owned.active().id, partner);
                box(f, f.source).setItem(0, ItemStack.EMPTY);
                box(f, partner).setItem(0, new ItemStack(Items.IRON_INGOT, 32));
                join(f, f.source, partner);

                turn(f, line);
                helper.assertValueEqual(List.of(iron(f, f.target), iron(f, partner)), List.of(0, 32),
                        "source threshold and extraction cannot read another canvas's reserved half");
                helper.assertValueEqual(line.dag.edge(0).state, "denied", "the merged source is inaccessible");
                helper.succeed();
            } finally {
                f.level.removeBlock(partner, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void joinedTargetCannotWriteIntoSameHostNativeReservation(GameTestHelper helper) {
        joinedTargetCannotWriteIntoSameHostReservation(helper, true);
    }

    @GameTest(template = "line_test")
    public static void joinedTargetCannotWriteIntoSameHostGlobalReservation(GameTestHelper helper) {
        joinedTargetCannotWriteIntoSameHostReservation(helper, false);
    }

    private static void joinedTargetCannotWriteIntoSameHostReservation(GameTestHelper helper, boolean nativeBinding) {
        try (var f = new Fixture(helper)) {
            var partner = f.target.south();
            var id = UUID.randomUUID();
            f.level.setBlockAndUpdate(partner, Blocks.CHEST.defaultBlockState());
            try {
                hold(f);
                var line = f.owned.active();
                var source = register(f, line.id, f.source);
                var target = register(f, line.id, f.target);
                wire(f, line, source, target, ThresholdRule.NONE);
                f.start(line);

                if (nativeBinding) {
                    helper.assertTrue(f.owned.create(), "the same host owns both canvases");
                    f.owned.active().installGraph(new DagLineState(new DagGraph(List.of(0), List.of()),
                            Map.of(0, new DagLineState.Device(partner, CHEST, NORTH, NORTH))));
                } else {
                    f.owned.registrar.put(new RegistrarRegistry.Device(id, GLOBAL, partner, NORTH, CHEST, false, Map.of()));
                }
                for (int i = 0; i < box(f, f.target).getContainerSize(); i++) {
                    box(f, f.target).setItem(i, new ItemStack(Items.COBBLESTONE, 64));
                }
                join(f, f.target, partner);

                turn(f, line);
                helper.assertValueEqual(List.of(iron(f, f.source), iron(f, partner)), List.of(32, 0),
                        "a full target cannot overflow into a reserved half on the same host");
                helper.assertValueEqual(line.dag.edge(0).state, "denied", "the merged target is inaccessible");
                helper.succeed();
            } finally {
                f.owned.registrar.remove(id);
                f.level.removeBlock(partner, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void oneGlobalDoubleChestRemainsUsableByBothAuthorizedCanvases(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var partner = buffer.south();
            f.level.setBlockAndUpdate(buffer, Blocks.CHEST.defaultBlockState());
            f.level.setBlockAndUpdate(partner, Blocks.CHEST.defaultBlockState());
            try {
                join(f, buffer, partner);
                var lines = throughGlobal(f, buffer);
                box(f, partner).lockKey = new LockCode("independent half");
                turn(f, lines.upstream());
                turn(f, lines.downstream());
                helper.assertValueEqual(List.of(iron(f, f.source), iron(f, f.target)), List.of(32, 0),
                        "GLOBAL does not override the other half's lock");
                box(f, partner).lockKey = LockCode.NO_LOCK;
                box(f, f.source).setItem(0, new ItemStack(Items.IRON_INGOT, 19));
                box(f, partner).setItem(0, new ItemStack(Items.IRON_INGOT, 13));
                turn(f, lines.upstream());
                turn(f, lines.downstream());
                helper.assertValueEqual(iron(f, f.target), 32, "both lines can use the full shared inventory");
                helper.assertValueEqual(iron(f, f.source) + iron(f, buffer) + iron(f, partner), 0,
                        "the authorized global buffer conserved stock across both halves");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
                f.level.removeBlock(partner, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void dispatchLossIsStickyAcrossGlobalReferencesAndKeepsEscrow(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var buffer = f.anchor.above(2);
            var primary = buffer.above();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            f.level.setBlockAndUpdate(primary, Blocks.BARREL.defaultBlockState());
            try {
                var lines = throughGlobal(f, buffer);
                var a = lines.upstream();
                var b = lines.downstream();
                helper.assertTrue(f.owned.create(), "third canvas created");
                var c = f.owned.active();
                helper.assertTrue(ControllerAccess.selectLine(f.owner, c.id), "third canvas selected in this console");
                var other = register(f, c.id, primary);
                var array = f.owned.registrar.scope(c.id).createArray("Barrels");
                var batch = new RegistrarGraphEdits.Batch(f.owned);
                batch.attach(c, array.id(), f.owned.registrar.device(other), true);
                batch.commit();
                apply(f, "REFERENCE", c.id, lines.id().toString(), array.id());
                helper.assertTrue(RegistrarGraphEdits.find(c.dag, lines.id()).member() > 0, "GLOBAL is a member of C's array");
                var revisions = List.of(a.graphRevision, b.graphRevision, c.graphRevision);
                var transit = a.dag.edge(0);
                transit.pending = box(f, f.source).removeItem(0, 3);
                f.data.setDirty(false);

                f.level.removeBlock(buffer, false);
                turn(f, a); // The destination probe, not BreakEvent or the periodic sweep, sees the deletion.
                helper.assertValueEqual(transit.state, "unavailable", "the in-flight attempt sees the missing target");
                f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
                box(f, buffer).setItem(0, new ItemStack(Items.IRON_INGOT, 7));
                turn(f, a);
                turn(f, b);

                helper.assertValueEqual(List.of(iron(f, f.source), iron(f, buffer), iron(f, f.target), a.pendingCount()),
                        List.of(29, 7, 0, 3), "same-kind replacement cannot deliver escrow, take stock or become a source");
                var lost = f.owned.registrar.device(lines.id());
                helper.assertTrue(lost.lost() && f.data.isDirty(), "runtime observation persisted the lost UUID");
                helper.assertTrue(a.running && b.running && a.dag.edge(0) == transit,
                        "observing loss preserves running lines and their live escrow instead of copying state");
                for (var line : List.of(a, b, c)) {
                    helper.assertTrue(binding(line, lost.id()).lost(), "loss projected to " + line.id);
                    helper.assertFalse(revisions.contains(line.graphRevision), "old edit view invalidated on " + line.id);
                }
                helper.assertValueEqual(a.dag.graph.edges().size() + b.dag.graph.edges().size(), 2, "both wires remain");
                helper.assertFalse(binding(c, other).lost(), "the healthy array primary is unchanged");
                var registries = f.level.registryAccess();
                var restored = LiveLineData.load(f.data.save(new CompoundTag(), registries), registries);
                var owner = restored.findController(f.owned.controllerId);
                helper.assertTrue(owner.registrar.device(lost.id()).lost(), "restored library retained the lost UUID");
                for (var line : List.of(a, b, c)) {
                    helper.assertTrue(binding(owner.byId(line.id), lost.id()).lost(), "restored reference in " + line.id);
                }
                helper.assertValueEqual(owner.byId(a.id).pendingCount(), 3, "restore owns exactly one escrow stack");
                helper.succeed();
            } finally {
                f.level.removeBlock(buffer, false);
                f.level.removeBlock(primary, false);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void outOfRangeUnloadedBindingIsNotLostOrForceLoaded(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var pos = new BlockPos(27_100_039, f.source.getY(), 27_100_007);
            helper.assertFalse(f.level.hasChunkAt(pos), "fixture binding's chunk is unloaded");
            var line = f.owned.active();
            var device = new RegistrarRegistry.Device(UUID.randomUUID(), line.id, pos, NORTH, CHEST, false, Map.of());
            f.owned.registrar.put(device);
            try {
                var batch = new RegistrarGraphEdits.Batch(f.owned);
                batch.attach(line, -1, device, false);
                batch.commit();
                f.data.setDirty(false);
                var binding = binding(line, device.id());
                var port = DagDeviceAccess.port(ControllerAccess.graph(f.owner, f.anchor), binding, ITEM, NORTH, true, line.dag);
                helper.assertValueEqual(port.status(), Availability.OUT_OF_RANGE, "the host range rejects the device before any world read");
                helper.assertFalse(f.owned.registrar.device(device.id()).lost() || line.dag.device(0, 0).lost() || f.data.isDirty(),
                        "an unloaded probe did not persist a loss");
                helper.assertFalse(f.level.hasChunkAt(pos), "the probe did not load the chunk");
                helper.succeed();
            } finally {
                line.installGraph(DagLineState.empty());
                f.owned.registrar.remove(device.id());
            }
        }
    }

    private record GlobalLines(Line upstream, Line downstream, UUID id) {}

    private static GlobalLines throughGlobal(Fixture f, BlockPos buffer) {
        hold(f);
        var global = register(f, GLOBAL, buffer);
        var a = f.owned.active();
        var source = register(f, a.id, f.source);
        apply(f, "REFERENCE", a.id, global.toString(), -1);
        wire(f, a, source, global, ThresholdRule.NONE);
        f.start(a);
        f.helper.assertTrue(f.owned.create(), "second canvas created");
        var b = f.owned.active();
        f.helper.assertTrue(ControllerAccess.selectLine(f.owner, b.id), "second canvas selected in this console");
        var target = register(f, b.id, f.target);
        apply(f, "REFERENCE", b.id, global.toString(), -1);
        wire(f, b, global, target, ThresholdRule.NONE);
        f.start(b);
        return new GlobalLines(a, b, global);
    }

    private static void hold(Fixture f) {
        HostBoundRegistrarGameTests.equip(f.owner, InteractionHand.MAIN_HAND);
        HostBoundRegistrarGameTests.interact(f.owner, f.anchor, InteractionHand.MAIN_HAND, true);
        RegistrarSessions.open(f.owner);
    }

    private static UUID register(Fixture f, String scope, BlockPos pos) {
        apply(f, "SELECT_SCOPE", scope, "", 0);
        var hit = Vec3.atCenterOf(pos).add(0, 0, -.5);
        f.owner.setPos(hit.x, hit.y - f.owner.getEyeHeight(), hit.z - 2);
        f.owner.aimed = new BlockHitResult(hit, NORTH, pos, false);
        DeviceRegistrarGameTests.registrarClick(f, pos, NORTH, false);
        var at = f.owned.registrar.at(pos);
        f.helper.assertTrue(at != null && at.device().scope().equals(scope),
                "registration for " + pos + " failed: " + f.owner.message);
        return at.device().id();
    }

    private static void apply(Fixture f, String op, String scope, String text, int number) {
        var result = DeviceRegistrarGameTests.registrarEdit(f.owner, op, scope, text, number);
        f.helper.assertTrue(result == null, op + " refused: " + result);
    }

    private static void wire(Fixture f, Line line, UUID source, UUID target, ThresholdRule threshold) {
        apply(f, "REFERENCE", line.id, source.toString(), -1);
        apply(f, "REFERENCE", line.id, target.toString(), -1);
        var from = RegistrarGraphEdits.find(line.dag, source);
        var to = RegistrarGraphEdits.find(line.dag, target);
        apply(f, "PORT", line.id, source.toString(), 2);
        apply(f, "PORT", line.id, target.toString(), 1);
        var edge = new DagNetwork.Request(line.id, DagNetwork.Op.ADD_EDGE, from.node(), to.node(), ITEM, 0, 0,
                EdgeRole.NORMAL, 0, threshold);
        f.helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, edge).diagnostic(), "ok", "item edge created");
    }

    private static DagLineState.Device binding(Line line, UUID id) {
        var slot = RegistrarGraphEdits.find(line.dag, id);
        return line.dag.device(slot.node(), slot.member());
    }

    private static void join(Fixture f, BlockPos first, BlockPos second) {
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST);
        f.level.setBlockAndUpdate(first, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
        f.level.setBlockAndUpdate(second, chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        var capability = f.level.getCapability(Capabilities.ItemHandler.BLOCK, first, NORTH);
        f.helper.assertTrue(capability != null && capability.getSlots() == 54, "NeoForge exposes both chest inventories");
    }

    private static BaseContainerBlockEntity box(Fixture f, BlockPos pos) {
        return (BaseContainerBlockEntity) f.level.getBlockEntity(pos);
    }

    private static int iron(Fixture f, BlockPos pos) { return box(f, pos).countItem(Items.IRON_INGOT); }

    private static void turn(Fixture f, Line line) {
        var scope = ControllerAccess.graph(f.owner, f.anchor);
        for (int i = 0; i < 16; i++) DagDispatch.run(scope, f.data, line);
    }
}
