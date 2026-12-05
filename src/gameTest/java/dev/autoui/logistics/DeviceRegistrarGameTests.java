package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
    public static void furnaceDraftRoundTripsEveryItemFaceAndModeBeforeItIsConnected(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            f.level.setBlockAndUpdate(f.target, Blocks.FURNACE.defaultBlockState());
            hold(f);
            var line = f.owned.active().id;
            apply(f, "SELECT_SCOPE", line, "", 0);
            click(f, f.target, NORTH, false);
            var id = deviceAt(f, f.target).getString("id");
            for (int face = 0; face < 6; face++) {
                for (int mode : new int[] {1, 2, 3, 0}) {
                    apply(f, "PORT", line, id, face * 4 + mode);
                    helper.assertValueEqual((int) device(f, id).getByteArray("ports")[face], mode,
                            "server retains the requested direction on face " + face);
                }
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void libraryDraftSurvivesRemovalAndScopesKeepTheirOwnPorts(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var a = f.owned.active();
            apply(f, "SELECT_SCOPE", GLOBAL, "", 0);
            click(f, f.source, NORTH, false);
            var source = deviceAt(f, f.source).getString("id");
            apply(f, "SELECT_SCOPE", a.id, "", 0);
            click(f, f.target, NORTH, false);
            var target = deviceAt(f, f.target).getString("id");
            helper.assertTrue(a.dag.graph.nodes().isEmpty(), "ordinary recording does not allocate a node");
            apply(f, "PORT", a.id, source, 2); // item/front/output
            apply(f, "PORT", a.id, target, 1); // item/front/input
            apply(f, "PORT", a.id, source, 37); // fluid/right/input
            apply(f, "PORT", a.id, source, 70); // energy/down/output
            apply(f, "PORT", a.id, source, 95); // chemical/down/bidirectional
            var draft = device(f, source).getByteArray("ports");
            helper.assertTrue(draft.length == 24 && draft[9] == 1 && draft[17] == 2 && draft[23] == 3,
                    "media and relative faces have independent draft modes");
            apply(f, "PORT", a.id, source, 92); // chemical/down/closed
            apply(f, "REFERENCE", a.id, source, -1);
            apply(f, "REMOVE", a.id, source, 0);
            helper.assertValueEqual((int) device(f, source).getByteArray("ports")[0], 2, "loosening a reference leaves its draft");
            apply(f, "REFERENCE", a.id, source, -1);
            apply(f, "REFERENCE", a.id, target, -1);
            int from = node(device(f, source), a.id), to = node(device(f, target), a.id);
            var backwards = new DagNetwork.Request(a.id, DagNetwork.Op.ADD_EDGE, to, from, MediaType.ITEM, 0, 0);
            helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, backwards).diagnostic(), "invalid", "input cannot source an edge");
            connect(f, a, from, to, 0);
            helper.assertValueEqual(registrarEdit(f.owner, "PORT", a.id, source, 1), "port_in_use",
                    "wired output cannot become input only");
            helper.assertValueEqual((int) device(f, source).getByteArray("ports")[0], 2, "rejection left original draft intact");
            helper.assertTrue(f.owned.create(), "second canvas created");
            var b = f.owned.active();
            helper.assertTrue(ControllerAccess.selectLine(f.owner, b.id), "second canvas selected in this console");
            helper.assertValueEqual((int) device(f, source).getByteArray("ports")[0], 0, "global drafts are canvas-local");
            apply(f, "PORT", b.id, source, 1);
            apply(f, "REFERENCE", b.id, source, -1);
            helper.assertTrue(f.owned.select(a.id), "return to first canvas");
            helper.assertTrue(ControllerAccess.selectLine(f.owner, a.id), "first canvas selected in this console");
            helper.assertValueEqual((int) device(f, source).getByteArray("ports")[0], 2, "second canvas cannot rewrite the first port");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void changingScopePartitionsReferencesWithoutTakingOverOldRoutes(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var old = f.owned.active();
            apply(f, "SELECT_SCOPE", GLOBAL, "", 0);
            click(f, f.source, NORTH, false);
            var live = deviceAt(f, f.source).getString("id");
            apply(f, "REFERENCE", old.id, live, -1);
            apply(f, "SELECT_SCOPE", old.id, "", 0);
            click(f, f.target, NORTH, false);
            var target = deviceAt(f, f.target).getString("id");
            apply(f, "REFERENCE", old.id, target, -1);
            apply(f, "PORT", old.id, live, 2);
            apply(f, "PORT", old.id, target, 1);
            connect(f, old, node(device(f, live), old.id), node(device(f, target), old.id), 0);
            var edge = old.dag.graph.edges().getFirst();
            old.dag.edge(edge.id()).pending = ((BaseContainerBlockEntity) f.level.getBlockEntity(f.source)).removeItem(0, 3);
            helper.assertTrue(f.owned.create(), "second canvas created");
            var keep = f.owned.active();
            helper.assertTrue(ControllerAccess.selectLine(f.owner, keep.id), "second canvas selected in this console");
            apply(f, "REFERENCE", keep.id, live, -1);
            apply(f, "SELECT_SCOPE", keep.id, "", 0);
            apply(f, "TAG_CREATE", keep.id, "feed", 0);
            apply(f, "TAG_TOGGLE", keep.id, "feed", 0);
            click(f, f.source, EAST, false);
            helper.assertValueEqual(f.owned.registrar.at(f.source).device().id().toString(), live, "live identity still owns the physical position");
            helper.assertValueEqual(device(f, live).getString("scope"), keep.id, "normal click changed the live library");
            helper.assertTrue(node(device(f, live), keep.id) >= 0, "still lawful reference kept its slot");
            var detached = old.dag.devices.get(edge.from());
            helper.assertTrue(detached.lost() && !detached.deviceId().toString().equals(live), "old line received a separate lost identity");
            helper.assertValueEqual(old.pendingCount(), 3, "old line kept escrow");
            helper.assertValueEqual(old.dag.graph.edges().getFirst(), edge, "old filter and route are intact");
            helper.assertTrue(f.owned.select(old.id), "return to displaced line");
            helper.assertTrue(ControllerAccess.selectLine(f.owner, old.id), "displaced line selected in this console");
            helper.assertValueEqual(registrarEdit(f.owner, "PORT", old.id, live, 3), "denied", "displaced canvas cannot configure live identity");
            helper.assertValueEqual(registrarEdit(f.owner, "REMOVE", old.id, detached.deviceId().toString(), 0),
                    "held", "removing a tombstone cannot discard the original route's escrow");
            apply(f, "SELECT_SCOPE", old.id, "", 0);
            apply(f, "REBIND_SELECT", old.id, detached.deviceId().toString(), 0);
            click(f, f.source, EAST, false);
            helper.assertTrue(old.dag.devices.get(edge.from()).lost(), "the already registered position cannot be reclaimed");
            helper.assertValueEqual((int) device(f, detached.deviceId().toString()).getByteArray("ports")[0], 2,
                    "tombstone still owns its old directional draft");
            var registries = f.level.registryAccess();
            var loaded = LiveLineData.load(f.data.save(new CompoundTag(), registries), registries);
            var restored = loaded.findController(f.owned.controllerId);
            helper.assertTrue(restored.registrar.device(detached.deviceId()).lost(), "the tombstone survives reload at the same position");
            helper.assertValueEqual(restored.byId(old.id).pendingCount() + count(f, f.source), 32, "reload retains one escrow stack");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void namedArrayMembersSharePortsAndKeepTheirDraftAfterPromotion(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            var line = f.owned.active();
            apply(f, "ARRAY_CREATE", line.id, "Chest bank", 0);
            int array = f.owned.registrar.scope(line.id).arrays().iterator().next().id();
            click(f, f.source, NORTH, false);
            click(f, f.target, NORTH, false);
            var primary = deviceAt(f, f.source).getString("id");
            var member = deviceAt(f, f.target).getString("id");
            apply(f, "PORT", line.id, primary, 2);
            apply(f, "PORT", line.id, member, 1);
            apply(f, "REFERENCE", line.id, primary, array);
            helper.assertValueEqual(registrarEdit(f.owner, "REFERENCE", line.id, member, array), "port_conflict",
                    "joining cannot silently overwrite a conflicting nonempty draft");
            helper.assertValueEqual((int) device(f, member).getByteArray("ports")[0], 1, "rejected member kept its draft");
            apply(f, "PORT", line.id, member, 0);
            apply(f, "REFERENCE", line.id, member, array);
            var slot = node(device(f, primary), line.id);
            helper.assertValueEqual(node(device(f, member), line.id), slot, "both devices refer to the same logical node");
            helper.assertValueEqual((int) device(f, member).getByteArray("ports")[0], 2, "an unconfigured member adopts the common mode");
            apply(f, "PORT", line.id, member, 3);
            helper.assertValueEqual((int) device(f, primary).getByteArray("ports")[0], 3, "editing by member ID changes the shared port");
            apply(f, "REMOVE", line.id, primary, 0);
            helper.assertValueEqual(line.dag.device(slot, 0).deviceId().toString(), member, "remaining member is promoted");
            helper.assertValueEqual((int) device(f, primary).getByteArray("ports")[0], 3, "removed primary keeps the last reusable mode");
            helper.assertValueEqual(line.dag.graph.ports(), List.of(new DagGraph.Port(slot, MediaType.ITEM, 0, 3)),
                    "promotion does not rebuild a different port contract");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void confirmedBreakDeletesAnUnreferencedLibraryDevice(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            hold(f);
            click(f, f.target, NORTH, false);
            var id = deviceAt(f, f.target).getString("id");
            f.level.removeBlock(f.target, false);
            observeMissing(f.level, f.target);
            helper.assertTrue(find(f, id) == null && f.owned.registrar.at(f.target) == null,
                    "a broken library-only device does not create a lost row or keep a reservation");
            helper.succeed();
        }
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
                referenceAt(f, line, from);
                referenceAt(f, line, old);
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
                observeMissing(f.level, old);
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
            f.seedItems(320);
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
                referenceAt(f, a, f.source);
                apply(f, "REFERENCE", a.id, id, -1);
                wireFront(f, a, deviceAt(f, f.source), device(f, id));
                helper.assertTrue(f.owned.create(), "second canvas created");
                var b = f.owned.active();
                helper.assertTrue(ControllerAccess.selectLine(f.owner, b.id), "second canvas selected in this console");
                apply(f, "SELECT_SCOPE", b.id, "", 0);
                apply(f, "REFERENCE", b.id, id, -1);
                click(f, f.target, NORTH, false);
                referenceAt(f, b, f.target);
                wireFront(f, b, device(f, id), deviceAt(f, f.target));
                helper.assertTrue(ControllerAccess.selectLine(f.owner, a.id), "first canvas selected for the start command");
                f.start(a);
                helper.assertTrue(ControllerAccess.selectLine(f.owner, b.id), "second canvas selected for the start command");
                f.start(b);
                turn(f, a);
                turn(f, b);
                helper.assertValueEqual(count(f, f.target), 256, "both lines first transport one turn through the same global buffer");
                helper.assertValueEqual(count(f, f.source), 64, "a second batch still requires the restored route");
                // Empty the buffer into the downstream chest before breaking it.
                run(f, b);
                helper.assertValueEqual(count(f, buffer), 0, "breaking an empty buffer does not destroy stock");
                f.level.removeBlock(buffer, false);
                observeMissing(f.level, buffer);
                var lost = device(f, id);
                helper.assertValueEqual(lost.getString("status"), "LOST", "global device lost");
                helper.assertTrue(node(lost, a.id) >= 0 && node(lost, b.id) >= 0, "both canvas references survive");
                f.level.setBlockAndUpdate(replacement, Blocks.BARREL.defaultBlockState());
                apply(f, "REBIND_SELECT", b.id, id, 0);
                click(f, replacement, EAST, true);
                for (int i = 0; i < 48; i++) { turn(f, a); turn(f, b); }
                helper.assertValueEqual(count(f, f.target), 320, "both running lines recovered after one B-side rebind");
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
            referenceAt(f, line, f.target);
            String id = deviceAt(f, f.target).getString("id");
            f.level.removeBlock(f.target, false);
            observeMissing(f.level, f.target);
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
            referenceAt(f, line, f.target);
            referenceAt(f, line, f.source);
            var block = BuiltInRegistries.BLOCK.getKey(Blocks.CHEST);
            var first = node(deviceAt(f, f.target), line.id);
            var second = node(deviceAt(f, f.source), line.id);
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Two chests",
                    List.of(new WorkflowBlueprint.NodeSpec(first, block, List.of()),
                            new WorkflowBlueprint.NodeSpec(second, block, List.of())), List.of());
            var host = GraphGameTestEdits.token(f.owner);
            var request = BlueprintScanNetwork.ScanRequest.forBlueprint(host, UUID.randomUUID(), line.id, blueprint);
            var reply = BlueprintScanService.scan(f.owner, request);
            helper.assertValueEqual(reply.status(), BlueprintScanNetwork.Status.READY, "unchanged bindings can be previewed");
            helper.assertValueEqual(reply.slots().getFirst().placement().pos(), f.target, "nearest candidate cannot take another slot");
            var result = BlueprintScanService.confirm(f.owner, new BlueprintScanNetwork.ConfirmRequest(host, UUID.randomUUID(), line.id, reply.token()));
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
            helper.assertTrue(f.owned.registrar.at(f.target) == null, "disconnected fixture cannot schedule a production write");
            registrarClick(f, f.target, NORTH, false);
            var registered = deviceAt(f, f.target);
            helper.assertValueEqual(registered.getString("front"), "north", "side from the first packet registered once");
            String invalid = registrarEdit(f.owner, "PORT", line.id,
                    "00000000-0000-0000-0000-000000000000", 9);
            helper.assertValueEqual(invalid, "stale", "an unknown identity cannot configure the registered device");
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
                var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Native to handoff", List.of(new WorkflowBlueprint.NodeSpec(
                        0, chest, List.of(port), true, ParallelDispatchMode.ROUND_ROBIN, List.of())), List.of());
                var host = GraphGameTestEdits.token(f.owner);
                var reply = BlueprintScanService.scan(f.owner, BlueprintScanNetwork.ScanRequest.forBlueprint(host, UUID.randomUUID(), line.id, blueprint));
                helper.assertValueEqual(reply.status(), BlueprintScanNetwork.Status.READY, "preview excludes only the native reservation it replaces");
                helper.assertValueEqual(reply.slots().getFirst().placement().pos(), near, "closest half of same inventory was selected");
                var result = BlueprintScanService.confirm(f.owner, new BlueprintScanNetwork.ConfirmRequest(host, UUID.randomUUID(), line.id, reply.token()));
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
            referenceAt(f, line, f.source);
            referenceAt(f, line, f.target);
            String first = deviceAt(f, f.source).getString("id"), second = deviceAt(f, f.target).getString("id");
            // The event precedes vanilla's removal. A same-type replacement in the same tick
            // can only be distinguished by the old block entity, not by looking up the block ID later.
            NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(f.level, f.target, f.level.getBlockState(f.target), f.owner));
            f.level.removeBlock(f.target, false);
            f.level.setBlockAndUpdate(f.target, Blocks.CHEST.defaultBlockState());
            apply(f, "TAG_DELETE", line.id, "old", 0); // changes metadata, not the identity observed by the event
            var slot = line.dag.registeredSlot(UUID.fromString(second));
            var access = DagDeviceAccess.access(ControllerAccess.graph(f.owner, f.anchor),
                    line.dag.device(slot.node(), slot.member()), line.dag);
            helper.assertTrue(access != dev.autoui.logistics.model.Availability.AVAILABLE,
                    "same-tick replacement is denied before the background break queue reaches it");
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
                String reason = registrarEdit(f.owner, "REFERENCE", line.id, id, array);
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
        HostBoundRegistrarGameTests.equip(f.owner, InteractionHand.MAIN_HAND);
        HostBoundRegistrarGameTests.interact(f.owner, f.anchor, InteractionHand.MAIN_HAND, true);
        RegistrarSessions.open(f.owner);
    }

    private static void click(FactoryControllerGameTests.Fixture f, BlockPos pos, Direction face, boolean sneak) {
        var hit = Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(face.getNormal()).scale(.5));
        var eye = hit.add(Vec3.atLowerCornerOf(face.getNormal()).scale(2));
        f.owner.setPos(eye.x, eye.y - f.owner.getEyeHeight(), eye.z);
        f.owner.setShiftKeyDown(sneak);
        f.owner.aimed = new BlockHitResult(hit, face, pos, false);
        registrarClick(f, pos, face, sneak);
        f.owner.setShiftKeyDown(false);
    }

    static void registrarClick(FactoryControllerGameTests.Fixture f, BlockPos pos, Direction face, boolean sneak) {
        f.helper.assertTrue(DeviceRegistrar.binding(DeviceRegistrar.held(f.owner)) != null && f.owner.canInteractWithBlock(pos, 1.0),
                "fixture can use its bound wand at the clicked block");
        var context = RegistrarService.context(f.owner, Source.WAND);
        f.helper.assertTrue(context != null, "fixture retains graph authority");
        RegistrarService.feedback(f.owner, RegistrarService.click(context, pos, face, sneak, GraphWorkQueue.Compiler.DIRECT));
    }

    private static void apply(FactoryControllerGameTests.Fixture f, String op, String scope, String value, int number) {
        String reason = registrarEdit(f.owner, op, scope, value, number);
        f.helper.assertTrue(reason == null, op + " failed: " + reason);
    }

    static String registrarEdit(ServerPlayer player, String op, String scope, String value, int number) {
        try {
            var operation = RegistrarNetwork.Op.valueOf(op);
            var source = operation.canvasEdit() || operation == RegistrarNetwork.Op.COLOR || operation == RegistrarNetwork.Op.ARRAY_CREATE
                    ? Source.CONSOLE : Source.WAND;
            var ctx = RegistrarService.context(player, source);
            if (ctx == null) return "denied";
            var request = new RegistrarNetwork.Request(operation, scope, value, number, RegistrarNetwork.NO_VIEW,
                    source, ctx.graph().hostId(), ctx.graph().sessionId());
            return RegistrarService.apply(player, ctx, request);
        } catch (IllegalArgumentException invalid) {
            return "invalid";
        }
    }

    private static void observeMissing(ServerLevel level, BlockPos pos) {
        var data = LiveLineData.get(level);
        data.registrar.registrationsAt(pos).forEach(row -> RegistrarWorldEvents.observe(level, data, row, null));
    }

    private static CompoundTag snapshot(FactoryControllerGameTests.Fixture f) {
        return RegistrarService.snapshot(RegistrarService.context(f.owner, Source.WAND));
    }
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
    private static void referenceAt(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, BlockPos pos) {
        apply(f, "REFERENCE", line.id, deviceAt(f, pos).getString("id"), -1);
    }
    private static void port(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, int node, int face) {
        var exists = line.dag.graph.ports().stream().anyMatch(p -> p.node() == node && p.type() == MediaType.ITEM && p.face() == face);
        if (!exists) apply(f, "PORT", line.id, line.dag.devices.get(node).deviceId().toString(), face * 4 + 3);
    }
    private static void connect(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, int a, int b, int face) {
        var request = new DagNetwork.Request(line.id, DagNetwork.Op.ADD_EDGE, a, b, MediaType.ITEM, face, face);
        f.helper.assertValueEqual(GraphGameTestEdits.apply(f.owner, request).diagnostic(), "ok", "connect " + PORTS[face]);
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
