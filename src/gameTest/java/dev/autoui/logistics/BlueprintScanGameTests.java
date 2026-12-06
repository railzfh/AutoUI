package dev.autoui.logistics;

import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MemberSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.FluidIdentity;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RelativeFace;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.network.registration.ChannelAttributes;
import net.neoforged.neoforge.network.registration.NetworkChannel;
import net.neoforged.neoforge.network.registration.NetworkPayloadSetup;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.*;
import static net.minecraft.core.Direction.*;
import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class BlueprintScanGameTests {
    private record ItemPort(Direction face, ItemStackHandler handler, Runnable onProbe) {
        ItemPort(Direction face, ItemStackHandler handler) { this(face, handler, () -> {}); }
    }
    private record EnergyPort(Direction face, EnergyStorage handler) {}
    private static final Map<BlockPos, ItemPort> ITEMS = new HashMap<>();
    private static final Map<BlockPos, EnergyPort> ENERGY_PORTS = new HashMap<>();
    private static final Map<BlockPos, Map<Direction, FluidTank>> FLUID_PORTS = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var port = ITEMS.get(pos);
            if (port == null || side != port.face()) return null;
            port.onProbe().run();
            return port.handler();
        }, Blocks.BEACON, Blocks.ENCHANTING_TABLE);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            var port = ENERGY_PORTS.get(pos);
            return port != null && side == port.face() ? port.handler() : null;
        }, Blocks.DROPPER, Blocks.DISPENSER, Blocks.BEACON);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = FLUID_PORTS.get(pos);
            return ports == null ? null : ports.get(side);
        }, Blocks.HOPPER, Blocks.TRAPPED_CHEST, Blocks.BEACON);
    }

    @GameTest(template = "line_test")
    public static void blueprintIncludesCubeCornerButExcludesSeventeenthBlockAndDoesNotLoadChunks(GameTestHelper helper) {
        var anchor = new BlockPos(2_000_007, 100, 2_000_007);
        helper.getLevel().getChunk(anchor);
        try (var fixture = new Fixture(helper, anchor)) {
            var edge = fixture.put(anchor.offset(16, 16, 16), Blocks.BARREL);
            fixture.put(edge.east(), Blocks.CHEST);
            var unloaded = anchor.offset(-16, 0, -16);
            helper.assertFalse(fixture.level.hasChunkAt(unloaded), "neighbor chunk starts unloaded inside the scan radius");
            var old = fixture.line.dag;
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL), node(1, Blocks.CHEST)));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "out-of-range chest cannot complete the preview");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), edge, "the inclusive 16-block cube corner is included");
            helper.assertValueEqual(preview.slots().getLast().missing(), MissingReason.COMPATIBLE_DEVICES_EXHAUSTED,
                    "the seventeenth block is excluded and the only compatible device is already claimed");
            helper.assertFalse(fixture.level.hasChunkAt(unloaded), "scan acquired no new chunk");
            helper.assertTrue(fixture.line.dag == old && old.graph.nodes().isEmpty(), "scan did not write bindings");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintRequiresOwnedControllerAndDoesNotProbeProtectedLootLockedOrUnsidedDevices(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var guest = new Owner(fixture.level);
            helper.assertFalse(guest.hasPermissions(1), "fixture guest has level-zero permissions");
            helper.assertValueEqual(guest.gameMode.getGameModeForPlayer(), GameType.SURVIVAL, "fixture is in survival");
            helper.assertFalse(ControllerAccess.openLocal(guest, fixture.level, fixture.anchor), "the other owner's session is denied");
            helper.assertValueEqual(BlueprintScanService.scan(guest, ScanRequest.forBlueprint(fixture.host, UUID.randomUUID(),
                    fixture.line.id, itemBlueprint(node(0, Blocks.CHEST)))).status(), Status.CONTROLLER_REQUIRED,
                    "pointing to another player's loaded controller grants no scan authority");
            var locked = fixture.put(fixture.anchor.west(), Blocks.CHEST);
            var inventory = (ChestBlockEntity) fixture.level.getBlockEntity(locked);
            var tag = inventory.saveWithoutMetadata(fixture.level.registryAccess());
            tag.putString("Lock", "Fixture key");
            inventory.loadWithComponents(tag, fixture.level.registryAccess());
            fixture.owner.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, new ItemStack(Items.PAPER));
            fixture.owner.getMainHandItem().set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal("Fixture key"));
            helper.assertTrue(!net.minecraft.world.LockCode.NO_LOCK.equals(inventory.lockKey) && inventory.canOpen(fixture.owner),
                    "the fixture chest is locked but the player has its key");
            var loot = fixture.put(fixture.anchor.east(), Blocks.CHEST);
            var lootChest = (ChestBlockEntity) fixture.level.getBlockEntity(loot);
            lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 1);
            fixture.owner.denied = fixture.put(fixture.anchor.north(), Blocks.BARREL);
            var unsided = fixture.put(fixture.anchor.south(), Blocks.BEACON);
            ENERGY_PORTS.put(unsided, new EnergyPort(null, new EnergyStorage(8000, 8000, 8000, 4000)));

            var preview = fixture.scan(new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Protected",
                    List.of(node(0, Blocks.CHEST), node(16, Blocks.BEACON, port(16, ENERGY, NORTH))), List.of()));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "no forbidden endpoint may become a proposal");
            helper.assertValueEqual(preview.slots().getFirst().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "locked, protected and lootable containers cannot be assigned");
            helper.assertValueEqual(preview.slots().getLast().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "an unsided-only FE capability cannot be assigned");
            helper.assertValueEqual(lootChest.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "scan leaves loot unopened");
            helper.assertValueEqual(fixture.scan(itemBlueprint(node(0, Blocks.CHEST))).status(), Status.THROTTLED,
                    "requests are throttled per player");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintSkipsRegisteredDraftThatDoesNotFitTheSlot(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var near = f.put(f.anchor.east(), Blocks.BARREL);
            var far = f.put(f.anchor.east(3), Blocks.BARREL);
            var device = new dev.autoui.logistics.registry.RegistrarRegistry.Device(UUID.randomUUID(),
                    f.line.id, near, NORTH, id(Blocks.BARREL), false, Map.of());
            f.owned.registrar.put(device);
            var preview = f.scan(itemBlueprint(node(0, Blocks.BARREL, new DagGraph.Port(0, ITEM, 0, DagGraph.Port.OUTPUT))));
            helper.assertValueEqual(preview.status(), Status.READY, "a farther device fits without changing the nearer draft");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), far, "skipped incompatible registered device");
            helper.assertValueEqual(f.confirm(preview), Status.APPLIED, "proposed binding is committable");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintTreatsJoinedChestsAsOneDeviceAndChecksBothHalves(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.put(fixture.anchor.west(), Blocks.CHEST);
            var second = fixture.put(first.west(), Blocks.CHEST);
            fixture.level.setBlockAndUpdate(first, Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
            fixture.level.setBlockAndUpdate(second, Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.RIGHT));
            helper.assertValueEqual(dev.autoui.logistics.adapter.UniversalDeviceAdapter.connectedChestPartner(fixture.level, first),
                    second, "fixture chest halves are joined");
            var scope = ControllerAccess.graph(fixture.owner, fixture.anchor);
            var lost = new DagLineState.Device(second, id(Blocks.CHEST), UUID.randomUUID(), NORTH, true, false);
            helper.assertValueEqual(DagDeviceAccess.access(scope, first, Map.of(1, lost)),
                    dev.autoui.logistics.model.Availability.AVAILABLE, "a lost reference does not reserve the adjacent live half");
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.CHEST), node(1, Blocks.CHEST)));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "a joined inventory cannot fill two logical device IDs");
            helper.assertTrue(preview.slots().getFirst().placement() != null && preview.slots().getLast().placement() == null,
                    "exactly one node has the double chest");

            var player = fixture.otherConnection();
            player.denied = second;
            var blocked = fixture.scan(player, itemBlueprint(node(0, Blocks.CHEST)));
            helper.assertValueEqual(blocked.slots().getFirst().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "the accessible half cannot bypass protection of its partner");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintServerRejectsLegacyAndWorldBoundJsonBeforeAnyWrite(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            fixture.line.autoResume = true;
            var tag = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());
            var v1 = """
                    {"schemaVersion":1,"nodes":[{"id":"a","kind":"SOURCE","x":0,"y":0}],"edges":[]}
                    """;
            var v2 = """
                    {"schemaVersion":2,"nodes":[],"edges":[],"media":[]}
                    """;
            var v3 = """
                    {"schemaVersion":3,"name":"Old port graph","nodes":[],"edges":[]}
                    """;
            var v4 = """
                    {"schemaVersion":4,"nodes":[{"id":0,"worldPos":[0,90,0],"ports":[]}],"edges":[]}
                    """;
            var v5 = """
                    {"schemaVersion":5,"name":"Previous release","nodes":[],"edges":[]}
                    """;
            var v6 = """
                    {"schemaVersion":6,"name":"Previous release","nodes":[],"edges":[]}
                    """;
            var v7 = """
                    {"schemaVersion":7,"nodes":[{"id":0,"worldPos":[0,90,0],"ports":[]}],"edges":[]}
                    """;
            var v8 = """
                    {"schemaVersion":8,"nodes":[{"id":0,"worldPos":[0,90,0],"ports":[]}],"edges":[]}
                    """;
            var previous = """
                    {"schemaVersion":11,"name":"Pre-controller release","nodes":[],"edges":[]}
                    """;
            var portable = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Forged position",
                    List.of(node(0, Blocks.BARREL)), List.of());
            var edited = JsonParser.parseString(portable.toCompactJson()).getAsJsonObject();
            edited.getAsJsonArray("nodes").get(0).getAsJsonObject().add("worldPos", JsonParser.parseString("[0,90,0]"));
            for (var legacy : List.of(v1, v2, v3, v4, v5, v6, v7, v8, previous)) {
                var connection = fixture.otherConnection();
                var host = Fixture.token(connection);
                var result = BlueprintScanService.scan(connection, new ScanRequest(host, UUID.randomUUID(), fixture.line.id, legacy));
                helper.assertValueEqual(result.status(), Status.LEGACY_VERSION, "legacy format has a distinct rejection");
                helper.assertTrue(result.token() == null && result.slots().isEmpty(), "legacy has no confirmation plan");
                helper.assertValueEqual(BlueprintScanService.confirm(connection,
                                new ConfirmRequest(host, UUID.randomUUID(), fixture.line.id, UUID.randomUUID())).status(),
                        Status.STALE_PREVIEW, "legacy scan cannot be confirmed");
            }
            var connection = fixture.otherConnection();
            var forged = new ScanRequest(Fixture.token(connection), UUID.randomUUID(), fixture.line.id, edited.toString());
            helper.assertValueEqual(BlueprintScanService.scan(connection, forged).status(),
                    Status.INVALID_REQUIREMENTS, "server parses the portable graph itself");
            edited.addProperty("schemaVersion", 12);
            var oldConnection = fixture.otherConnection();
            var forgedV12 = new ScanRequest(Fixture.token(oldConnection), UUID.randomUUID(), fixture.line.id, edited.toString());
            helper.assertValueEqual(BlueprintScanService.scan(oldConnection, forgedV12).status(),
                    Status.INVALID_REQUIREMENTS, "v12 compatibility does not permit direct world binding");
            helper.assertTrue(fixture.line.dag == original && fixture.line.running && fixture.line.desiredRunning,
                    "rejected input leaves the old line untouched");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()), tag,
                    "legacy and forged blueprints change no persistent data");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void wave25BlueprintStillRequiresAConfirmedHostBoundPreview(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            var json = """
                    {"schemaVersion":12,"nodes":[
                      {"id":42,"block":"minecraft:chest","ports":[{"type":"item","face":0,"mode":2}],"layout":[123,456]},
                      {"id":77,"block":"minecraft:barrel","ports":[{"type":"item","face":0,"mode":1}]}],
                     "edges":[{"id":91,"from":42,"to":77,"type":"item","fromFace":0,"toFace":0,"allow":[],
                      "enabled":true,"role":"normal","priority":0,"threshold":{"mode":"none","unit":"absolute","value":0}}]}
                    """;
            var request = new ScanRequest(fixture.host, UUID.randomUUID(), fixture.line.id, json);
            var preview = BlueprintScanService.scan(fixture.owner, request);
            helper.assertValueEqual(preview.status(), Status.READY, "v12 JSON is accepted by the regular preview path");
            helper.assertTrue(fixture.line.dag == original && fixture.line.running && fixture.owned.registrar.devices().isEmpty(),
                    "preview never changes a running line or its registry");
            var other = fixture.otherConnection();
            var staleConfirm = new ConfirmRequest(Fixture.token(other), UUID.randomUUID(), fixture.line.id, preview.token());
            helper.assertValueEqual(BlueprintScanService.confirm(other, staleConfirm).status(), Status.STALE_PREVIEW,
                    "even another session of the same owner cannot use the token");
            helper.assertTrue(fixture.line.dag == original, "foreign confirmation does not bind any device");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "the original session can explicitly confirm");
            helper.assertValueEqual(fixture.line.dag.graph.position(42), new CanvasPosition(123, 456), "layout keeps stable IDs");
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning || fixture.line.dag.graph.edgeById(91).enabled(),
                    "a confirmed import starts with the line and all edges paused");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void canvasEditsKeepAtomicHistoryAndRequireTheActiveRevision(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var before = fixture.bindRunningPair();
            var line = fixture.line;
            var expected = line.graphRevision;
            var move = new CanvasEditNetwork.Move(0, new CanvasPosition(2048, 3000));
            var wrongOwner = CanvasEditService.apply(new Owner(fixture.level),
                    new CanvasEditNetwork.Request(fixture.host, UUID.randomUUID(), line.id, expected, move));
            helper.assertValueEqual(wrongOwner.view().diagnostic(), "denied", "foreign revision grants no authority");
            before.edge(0).pending = new ItemStack(Items.IRON_INGOT, 6);
            var result = fixture.canvas(expected, move);
            helper.assertValueEqual(result.view().diagnostic(), "ok", "layout succeeds without changing the held route");
            var held = line.dag.edge(0).pending;
            helper.assertTrue(held.is(Items.IRON_INGOT) && held.getCount() == 6, "the same stable edge retains all six items");
            line.dag.edge(0).pending = ItemStack.EMPTY;
            helper.assertValueEqual(result.view().nodes().getFirst().layout(), move.position(), "confirmed layout on the wire view");
            helper.assertFalse(line.running || line.desiredRunning, "layout transaction follows edit pause rules");
            var stale = fixture.canvas(expected, new CanvasEditNetwork.AutoLayout());
            helper.assertValueEqual(stale.view().diagnostic(), "edit_conflict", "old revision cannot replace the layout");
            helper.assertValueEqual(line.dag.graph.position(0), move.position(), "rejected edit preserves the acknowledged position");

            var remove = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Apply(new Request(line.id, Op.REMOVE_EDGE, 0, -1)));
            helper.assertTrue(line.dag.graph.edges().isEmpty() && remove.step() != null, "ordinary removal has an undo receipt");
            fixture.owner.denied = before.devices.get(0).pos();
            var denied = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(remove.step().before()));
            helper.assertValueEqual(denied.view().diagnostic(), "denied", "restoring an edge rechecks current world permissions");
            helper.assertTrue(line.dag.graph.edges().isEmpty(), "denied undo writes nothing");
            fixture.owner.denied = null;
            var undo = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(remove.step().before()));
            helper.assertValueEqual(undo.view().diagnostic(), "ok", "undo restores a non-layout edit");
            helper.assertValueEqual(line.dag.graph.edges(), before.graph.edges(), "undo restores edge topology");
            var redo = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(remove.step().after()));
            helper.assertValueEqual(redo.view().diagnostic(), "ok", "redo removes the edge again");
            helper.assertTrue(line.dag.graph.edges().isEmpty(), "redo restored the removed configuration");
            helper.assertValueEqual(line.dag.graph.position(0), move.position(), "edge history preserves layout");

            var auto = fixture.canvas(line.graphRevision, new CanvasEditNetwork.AutoLayout());
            helper.assertTrue(line.dag.graph.layout().isEmpty() && auto.step() != null, "auto layout clears all overrides in one step");
            fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(auto.step().before()));
            helper.assertValueEqual(line.dag.graph.position(0), move.position(), "undo restores the manual layout");

            var oldTicket = new CanvasEditNetwork.Request(fixture.host, UUID.randomUUID(), line.id, line.graphRevision,
                    new CanvasEditNetwork.AutoLayout());
            helper.assertTrue(ControllerAccess.openLocal(fixture.owner, fixture.level, fixture.anchor), "reopen the same physical host");
            helper.assertValueEqual(CanvasEditService.apply(fixture.owner, oldTicket).view().diagnostic(),
                    "stale", "opening a new session invalidates captured packets");
            helper.assertTrue(result.step() != null, "successful layout edit is recorded");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void canvasPasteUsesAnAuthoritativeCopyAndKeepsTheTargetWireIdentity(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            var line = fixture.line;
            var target = fixture.put(fixture.anchor.above(14), Blocks.BARREL);
            var devices = new HashMap<>(original.devices);
            devices.put(2, Fixture.device(target, Blocks.BARREL));
            var threshold = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 19);
            var source = new Edge(0, 0, 1, List.of("minecraft:iron_ore"), true, -1, ITEM, 0, 0,
                    EdgeRole.OVERFLOW, 2, threshold);
            var destination = new Edge(1, 0, 2, List.of(), false, -1, ITEM, 0, 0);
            LiveLineService.replaceGraph(fixture.data, line, new DagLineState(new DagGraph(List.of(0, 1, 2),
                    List.of(source, destination), List.of(port(0, ITEM, NORTH), port(1, ITEM, NORTH), port(2, ITEM, NORTH))), devices));
            var copy = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Copy(0));
            helper.assertTrue(copy.clipboard() != null && copy.step() == null, "copy is not counted as an edit");
            fixture.canvas(line.graphRevision, new CanvasEditNetwork.Apply(new Request(line.id, Op.CLEAR_FILTER, 0, -1)));
            var forged = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Paste(1, UUID.randomUUID()));
            helper.assertValueEqual(forged.view().diagnostic(), "clipboard_stale", "unknown clipboard token rejected");
            var paste = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Paste(1, copy.clipboard()));
            var pasted = new Edge(1, 0, 2, source.allow(), false, -1, ITEM, 0, 0, source.role(), source.priority(), threshold);
            helper.assertValueEqual(line.dag.graph.edges().getLast(), pasted, "copy preserves the full rule group and target identity");
            helper.assertTrue(paste.step() != null && !line.running, "paste is a single paused history step");
            fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(paste.step().before()));
            helper.assertValueEqual(line.dag.graph.edges().getLast(), destination, "undo restores the entire old rule group");

            var feedback = new Edge(2, 1, 0, List.of(), false, -1, ITEM, 0, 0, EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
            var beforeCycle = new DagLineState(new DagGraph(List.of(0, 1, 2), List.of(source, destination, feedback),
                    line.dag.graph.ports()), devices);
            LiveLineService.replaceGraph(fixture.data, line, beforeCycle);
            var forward = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Copy(0));
            var denied = fixture.canvas(line.graphRevision, new CanvasEditNetwork.Paste(2, forward.clipboard()));
            helper.assertValueEqual(denied.view().diagnostic(), "cycle", "pasting a normal role cannot introduce a cycle");
            helper.assertTrue(line.dag == beforeCycle && denied.step() == null, "invalid rules change no state");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void featureSpecificCanvasEditsShareGuardsReceiptsAndNoOpSemantics(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var line = fixture.line;
            var revision = line.graphRevision;
            var retry = fixture.otherConnection();
            var stale = new CanvasEditNetwork.Ticket(Fixture.token(retry), UUID.randomUUID(), line.id, UUID.randomUUID());
            var mismatch = CanvasEditService.applyExternal(retry, stale,
                    (scope, current, profile) -> { throw new AssertionError("stale mutation ran"); });
            helper.assertValueEqual(mismatch.view().diagnostic(), "edit_conflict", "feature packets check revision before mutation");
            helper.assertTrue(mismatch.id().equals(stale.id()) && mismatch.step() == null, "rejection is correlated and does not create a step");

            var retryExact = new CanvasEditNetwork.Ticket(Fixture.token(retry), UUID.randomUUID(), line.id, revision);
            var noOp = CanvasEditService.applyExternal(retry, retryExact,
                    (scope, current, profile) -> new DagLineState(current.graph, current.devices, current.members));
            helper.assertTrue("ok".equals(noOp.view().diagnostic()) && noOp.step() == null && line.dag == old && line.running,
                    "an unchanged configuration does not publish, pause or append");

            var exact = new CanvasEditNetwork.Ticket(fixture.host, UUID.randomUUID(), line.id, revision);
            var changed = CanvasEditService.applyExternal(fixture.owner, exact, (scope, current, profile) ->
                    DagGraphEditing.edit(scope, scope.player(), current, new Request(line.id, Op.TOGGLE_EDGE, 0, -1), profile));
            helper.assertTrue(changed.id().equals(exact.id()) && changed.step() != null && !line.running
                    && !line.dag.graph.edges().getFirst().enabled(), "external mutation publishes once and receives an undo step");
            fixture.canvas(line.graphRevision, new CanvasEditNetwork.Restore(changed.step().before()));
            helper.assertTrue(line.dag.graph.edges().getFirst().enabled() && !line.running, "shared undo restores the edit without restarting");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintDoesNotIssueAPreviewForMediaProhibitedByTheLineProfile(GameTestHelper helper) {
        var data = LiveLineData.get(helper.getLevel());
        var profile = new ExecutionProfile(8, 8, 4, Set.of(ITEM), false, false, 2, 4, 0, 0, 20, 16, 128, 1, 0);
        GameTestBudgets.install(helper.getLevel(), new LiveLineData(profile));
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var energy = fixture.put(fixture.anchor.north(2), Blocks.BEACON);
            ENERGY_PORTS.put(energy, new EnergyPort(NORTH, new EnergyStorage(8000)));
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "FE device",
                    List.of(node(16, Blocks.BEACON, port(16, ENERGY, NORTH))), List.of());
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.INVALID_REQUIREMENTS, "line policy rejects unsupported media");
            helper.assertTrue(preview.token() == null && fixture.line.dag == old && fixture.line.desiredRunning,
                    "no confirmation or state change when the line rejects the graph");
            helper.succeed();
        } finally {
            GameTestBudgets.install(helper.getLevel(), data);
        }
    }

    @GameTest(template = "line_test")
    public static void registeredBlueprintFragmentsCarryTheExactGraph(GameTestHelper helper) throws CharacterCodingException {
        int sampleNodes = 32, sampleEdges = 48;
        var nodes = new ArrayList<NodeSpec>();
        var edges = new ArrayList<Edge>();
        var filters = java.util.stream.IntStream.range(0, DagGraph.MAX_ALLOW)
                .mapToObj(i -> "test:" + "a".repeat(121) + "%02d".formatted(i)).toList();
        for (int i = 0; i < sampleNodes; i++) nodes.add(node(i, Blocks.BARREL));
        for (int i = 0; i < sampleEdges; i++) {
            edges.add(new Edge(i, i % 8, 8 + i / 8, filters, true, DagGraph.NO_RELAY, ITEM, 0, 0));
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Fragmented graph", nodes, edges);
        var host = new HostToken(UUID.randomUUID(), UUID.randomUUID(), helper.getLevel().dimension().location());
        var request = ScanRequest.forBlueprint(host, UUID.randomUUID(), "line-1", blueprint);
        var bytes = request.blueprintJson().getBytes(StandardCharsets.UTF_8);
        helper.assertTrue(bytes.length > 32_767, "exercise a document larger than a single serverbound frame");
        var outgoing = new BlueprintUploads.Outgoing(host, request.requestId(), request.expectedLine(), bytes);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = ServerboundCustomPayloadPacket.STREAM_CODEC;
            BlueprintUploads.Incoming incoming = null;
            int tick = 0;
            while (!outgoing.done()) {
                buf.clear();
                codec.encode(buf, new ServerboundCustomPayloadPacket(outgoing.next()));
                helper.assertTrue(buf.readableBytes() < 32_767, "each registered frame fits the serverbound budget");
                var payload = (BlueprintScanNetwork.ScanPage) codec.decode(buf).payload();
                if (incoming == null) incoming = new BlueprintUploads.Incoming(payload, tick, () -> true);
                helper.assertTrue(incoming.accept(payload, tick++), "registered fragment is accepted at its exact offset");
            }
            helper.assertValueEqual(incoming.json(), request.blueprintJson(), "reassembly preserves the complete graph JSON");
        } finally {
            buf.release();
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void registeredClientboundGraphPageReassemblesThroughGameplayCodec(GameTestHelper helper) {
        var level = helper.getLevel();
        var view = DagLineView.emptyReply("compile_budget");
        var batch = DagGraphPages.reply(view, null);
        var host = new HostToken(UUID.randomUUID(), UUID.randomUUID(), level.dimension().location());
        var page = batch.page(PagedWire.Kind.READ, 1, host,
                null, null, UUID.randomUUID(), 0);
        helper.assertTrue(NetworkRegistry.getCodec(ResourceLocation.parse("autoui:view_page_v27"), ConnectionProtocol.PLAY,
                PacketFlow.CLIENTBOUND) == null, "no v27 graph transport is registered");
        helper.assertTrue(NetworkRegistry.getCodec(ResourceLocation.parse("autoui:view_page_v28"), ConnectionProtocol.PLAY,
                PacketFlow.CLIENTBOUND) == null, "no v28 graph transport is registered");
        for (var path : List.of("blueprint_scan", "blueprint_confirm")) {
            helper.assertTrue(NetworkRegistry.getCodec(ResourceLocation.fromNamespaceAndPath("autoui", path + "_v28"),
                    ConnectionProtocol.PLAY, PacketFlow.SERVERBOUND) == null, "no v28 blueprint upload or confirm is registered");
        }
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            var codec = ClientboundCustomPayloadPacket.GAMEPLAY_STREAM_CODEC;
            codec.encode(buf, new ClientboundCustomPayloadPacket(page));
            var decoded = (PagedWire.Page) codec.decode(buf).payload();
            helper.assertValueEqual(decoded.host(), host, "registered clientbound codec transports host and session");
            var complete = new PagedWire.Inbox().accept(decoded, 0);
            helper.assertValueEqual(DagGraphPages.decode(complete, level.registryAccess()).reply(), view,
                    "the registered clientbound codec preserves the complete confirmed view");
        } finally {
            buf.release();
        }
        helper.succeed();
    }

    @GameTest(template = "line_test", timeoutTicks = 240)
    public static void blueprintPreviewYieldsDuringStorageProbes(GameTestHelper helper) {
        var anchor = new BlockPos(2_003_007, 100, 2_003_007);
        helper.getLevel().getChunk(anchor);
        var fixture = new Fixture(helper, anchor);
        var clock = new AtomicLong();
        var run = new ScanRun(fixture, new WorkBudgetGovernor(WorkBudgetGovernor.Limits.DEFAULT, clock::get));
        fixture.put(anchor.above(), Blocks.DROPPER);
        var calls = new AtomicInteger();
        var slowCalls = new AtomicInteger();
        var total = new AtomicInteger();
        var maxCalls = new AtomicInteger();
        var maxSlowCalls = new AtomicInteger();
        for (int i = 0; i < 12; i++) {
            var pos = fixture.put(anchor.offset(i % 4, 2, i / 4), Blocks.BEACON);
            boolean slow = i == 0;
            ITEMS.put(pos, new ItemPort(NORTH, new ItemStackHandler(64) {
                @Override public int getSlotLimit(int slot) {
                    calls.incrementAndGet();
                    total.incrementAndGet();
                    if (slow) {
                        slowCalls.incrementAndGet();
                        clock.addAndGet(700_000);
                    }
                    return slot == 63 ? 64 : 0;
                }
            }));
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Sliced capacity",
                List.of(node(0, Blocks.DROPPER), node(1, Blocks.BEACON)),
                List.of(new Edge(0, 0, 1, List.of(), false, -1, ITEM, 0, 0,
                        EdgeRole.FEEDBACK, 0, ThresholdRule.NONE)));
        var old = fixture.line.dag;
        run.scan(fixture.owner, blueprint);
        run.tick(() -> {
            int counted = calls.getAndSet(0);
            int slowCount = slowCalls.getAndSet(0);
            maxCalls.accumulateAndGet(counted, Math::max);
            maxSlowCalls.accumulateAndGet(slowCount, Math::max);
            helper.assertTrue(counted <= 192, "one scan tick ran " + counted + " modded storage getters");
            helper.assertTrue(slowCount <= 2, "yield after slow getters; this tick ran " + slowCount);
            var reply = run.take();
            if (reply == null) {
                helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(), "no partial publication");
                return;
            }
            if (reply.status() == Status.READY) {
                helper.assertValueEqual(total.get(), 832, "discovery and feedback finish the entire capacity window without rereading its prefix");
                helper.assertTrue(run.heartbeats >= 2, "long work refreshed the correlated client timeout");
                helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(), "preview is read-only");
                run.confirm(fixture.owner, reply);
            } else {
                helper.assertValueEqual(reply.status(), Status.APPLIED, "confirmation also finishes via the tick scheduler");
                helper.assertValueEqual(total.get(), 960, "confirmation resamples exactly one face and one feedback window");
                helper.assertValueEqual(fixture.owned.registrar.devices().size(), 2, "both bindings appear at once");
                System.out.printf("Blueprint capacity getters: max %d/tick, max %d slow/tick, total %d%n",
                        maxCalls.get(), maxSlowCalls.get(), total.get());
                run.succeed();
            }
        });
    }

    // This multi-tick player session must see one level store throughout. Other fixture batches
    // replace that same DimensionDataStorage entry to exercise save/reload and reduced budgets.
    @GameTest(template = "line_test", batch = "autoui_scale_blueprint_session", timeoutTicks = 240)
    public static void largeSparseBlueprintBindsAndExportsTheRealWorldGraph(GameTestHelper helper) {
        var anchor = new BlockPos(2_002_823, 100, 2_002_823);
        var level = helper.getLevel();
        var chunk = new ChunkPos(anchor);
        level.setChunkForced(chunk.x, chunk.z, true);
        level.getChunk(anchor);
        var player = helper.makeMockServerPlayerInLevel();
        var connection = player.connection.getConnection();
        var channel = (EmbeddedChannel) connection.channel();
        var progressId = BlueprintScanNetwork.Progress.ID.id();
        var channels = new HashMap<ResourceLocation, NetworkChannel>();
        for (var type : List.of(PagedWire.Page.ID.id(), PagedWire.Control.ID.id(), progressId)) {
            channels.put(type, new NetworkChannel(type, LiveLineNetwork.PROTOCOL));
        }
        ChannelAttributes.setPayloadSetup(connection, new NetworkPayloadSetup(Map.of(ConnectionProtocol.PLAY, channels)));
        var fixture = new Fixture(helper, anchor, player);
        var start = anchor.offset(-7, 2, -7);
        var layout = new CanvasPosition(3300, 777);
        var ids = IntStream.range(0, 500).map(i -> 1_000_003 + 33 * i).toArray();
        var nodes = new ArrayList<NodeSpec>();
        for (int i = 0; i < ids.length; i++) {
            fixture.put(start.offset(i % 16, i / 256, (i / 16) % 16), Blocks.BARREL);
            var ports = List.of(port(ids[i], ITEM, NORTH), port(ids[i], ITEM, UP));
            nodes.add(new NodeSpec(ids[i], id(Blocks.BARREL), ports, false, ParallelDispatchMode.ROUND_ROBIN,
                    List.of(), i == 0 ? layout : null));
        }
        var edges = new ArrayList<Edge>();
        for (int i = 0; i < 38; i++) edges.add(edge(2_000_005 + i, ids[i], ids[i + 1], ITEM, NORTH, UP));
        for (int from = 39; from < 76; from++) {
            for (int to = 76; to < 102; to++) edges.add(edge(2_000_005 + edges.size(), ids[from], ids[to], ITEM, NORTH, UP));
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "World scale", nodes, edges);
        var request = ScanRequest.forBlueprint(fixture.host, UUID.randomUUID(), fixture.line.id, blueprint);
        var upload = new BlueprintUploads.Outgoing(fixture.host, request.requestId(), request.expectedLine(),
                request.blueprintJson().getBytes(StandardCharsets.UTF_8));
        var before = fixture.line.dag;
        helper.onEachTick(new Runnable() {
            private final PagedWire.Inbox inbox = new PagedWire.Inbox();
            private Reply preview;
            private long confirmedAt;
            private boolean progressSeen, closed;

            @Override public void run() {
                if (closed) return;
                try {
                    if (!upload.done()) BlueprintUploads.receive(player, upload.next());
                    var reply = read();
                    if (preview == null) {
                        helper.assertTrue(fixture.line.dag == before && fixture.owned.registrar.devices().isEmpty(), "preview is read-only");
                        if (reply != null) {
                            helper.assertValueEqual(reply.status(), Status.READY, "all sparse IDs can be matched");
                            helper.assertValueEqual(reply.slots().size(), 500, "all loaded device positions are in the preview");
                            helper.assertTrue(!reply.truncated() && progressSeen, "completed preview is untruncated and refreshed client timeout");
                            preview = reply;
                            confirmedAt = helper.getTick();
                            BlueprintScanService.enqueueConfirm(player,
                                    new ConfirmRequest(fixture.host, UUID.randomUUID(), fixture.line.id, preview.token()));
                        }
                    } else if (reply == null) {
                        helper.assertTrue(fixture.line.dag == before || fixture.owned.registrar.devices().size() == 500,
                                "confirmation never publishes a partial registry");
                    } else {
                        helper.assertValueEqual(reply.status(), Status.APPLIED, "the candidate is committed only on confirm");
                        helper.assertTrue(confirmedAt > 10 && helper.getTick() - confirmedAt > 5, "both player requests consumed multiple ticks");
                        helper.assertValueEqual(fixture.owned.registrar.devices().size(), 500, "all 500 identities are registered");
                        var graph = fixture.line.dag.graph;
                        helper.assertValueEqual(graph.depth(), 39, "deep topology remains intact");
                        helper.assertValueEqual(graph.edges().size(), 1_000, "all edges are present");
                        helper.assertValueEqual(graph.position(ids[0]), layout, "layout is stored by stable node ID");
                        helper.assertTrue(!fixture.line.running && graph.edges().stream().noneMatch(Edge::enabled), "the line stays paused");
                        var exported = WorkflowBlueprint.fromSnapshot("Re-exported factory", DagLineView.snapshot(player, fixture.owned));
                        var imported = WorkflowBlueprint.decode(exported.toCompactJson(), fixture.level.registryAccess());
                        helper.assertTrue(imported.isSuccess(), "the large canvas exports valid portable JSON");
                        helper.assertValueEqual(imported.blueprint().graph(), graph, "re-import keeps stable IDs, ports and layout");
                        var rescan = BlueprintScanService.scan(player, ScanRequest.forBlueprint(
                                fixture.host, UUID.randomUUID(), fixture.line.id, imported.blueprint()));
                        helper.assertValueEqual(rescan.status(), Status.READY, "the registered device drafts can be matched again");
                        helper.assertValueEqual(rescan.slots(), preview.slots(), "existing sparse references keep their physical identities");
                        System.out.printf("Blueprint 500/1000/39: preview %d ticks, confirm %d ticks%n",
                                confirmedAt, helper.getTick() - confirmedAt);
                        close();
                        helper.succeed();
                    }
                    if (!closed && helper.getTick() >= 220) helper.fail("player scan and confirmation exceeded supported cadence");
                } catch (RuntimeException | Error failure) {
                    close();
                    throw failure;
                }
            }

            private Reply read() {
                channel.flushOutbound();
                Reply result = null;
                for (Object packet; (packet = channel.readOutbound()) != null;) {
                    try {
                        if (!(packet instanceof ClientboundCustomPayloadPacket custom)) continue;
                        var payload = custom.payload();
                        if (payload.type().id().equals(progressId)) progressSeen = true;
                        List<PagedWire.Page> pages = switch (payload) {
                            case PagedWire.Page page when page.kind() == PagedWire.Kind.BLUEPRINT -> inbox.accept(page, helper.getTick());
                            case PagedWire.Control control when control.page().kind() == PagedWire.Kind.BLUEPRINT ->
                                    inbox.acceptControl(control, helper.getTick()) == PagedWire.Inbox.ControlAcceptance.ACCEPT
                                            ? List.of(control.page()) : null;
                            default -> null;
                        };
                        if (pages != null) result = BlueprintScanNetwork.decodePages(pages, player.registryAccess());
                    } finally {
                        ReferenceCountUtil.release(packet);
                    }
                }
                return result;
            }

            private void close() {
                closed = true;
                fixture.close();
                level.setChunkForced(chunk.x, chunk.z, false);
                level.getServer().getPlayerList().remove(player);
                channel.finishAndReleaseAll();
            }
        });
    }

    @GameTest(template = "line_test")
    public static void blueprintScanBudgetDoesNotChangeAnExistingLine(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            var nodes = IntStream.range(0, 1_025).mapToObj(i -> node(1_000_003 + 33 * i, Blocks.BARREL)).toList();
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Portable but needs too many bindings", nodes, List.of());
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "a file larger than the scan budget is still portable");
            helper.assertTrue(preview.truncated() && preview.token() == null && preview.slots().isEmpty(),
                    "an over-budget scan never supplies an actionable preview");
            helper.assertTrue(fixture.line.dag == original && fixture.line.running, "the existing line was not changed");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test", timeoutTicks = 240)
    public static void blueprintRevalidatesRevisionAndAuthorityBetweenTurns(GameTestHelper helper) {
        var anchor = new BlockPos(2_003_103, 100, 2_003_103);
        helper.getLevel().getChunk(anchor);
        var fixture = new Fixture(helper, anchor);
        var calls = new AtomicInteger();
        var nodes = new ArrayList<NodeSpec>();
        for (int i = 0; i < 3; i++) {
            var pos = fixture.put(anchor.above(i + 2), Blocks.BEACON);
            ITEMS.put(pos, new ItemPort(NORTH, new ItemStackHandler(1), calls::incrementAndGet));
            nodes.add(node(i, Blocks.BEACON));
        }
        var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Interrupted work", nodes, List.of());
        var old = fixture.line.dag;
        var run = new ScanRun(fixture, sixProbeGovernor());
        run.scan(fixture.otherConnection(), blueprint);
        run.tick(new Runnable() {
            private int stage;

            @Override public void run() {
                int probed = calls.getAndSet(0);
                var reply = run.take();
                helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(), "no intermediate write");
                switch (stage) {
                    case 0 -> {
                        if (probed == 0) return;
                        helper.assertTrue(reply == null, "preview yielded after live probes");
                        fixture.line.graphRevision = UUID.randomUUID();
                        stage++;
                    }
                    case 1 -> {
                        helper.assertTrue(reply != null && reply.status() == Status.STALE_PREVIEW && reply.slots().isEmpty(),
                                "a resumed scan rejects the obsolete revision without exposing placements");
                        helper.assertValueEqual(probed, 0, "the obsolete scan did not open another capability");
                        run.scan(fixture.owner, blueprint);
                        stage++;
                    }
                    case 2 -> {
                        if (reply == null) return;
                        helper.assertValueEqual(reply.status(), Status.READY, "new revision is previewable");
                        run.confirm(fixture.owner, reply);
                        stage++;
                    }
                    case 3 -> {
                        if (probed == 0) return;
                        helper.assertTrue(reply == null, "confirmation yielded after live probes");
                        fixture.owner.denied = fixture.anchor;
                        stage++;
                    }
                    case 4 -> {
                        helper.assertTrue(reply != null && reply.status() == Status.CONTROLLER_REQUIRED,
                                "revoking controller access during confirmation prevents publication");
                        helper.assertValueEqual(probed, 0, "revoked work stopped before opening another capability");
                        run.succeed();
                    }
                    default -> throw new AssertionError("unexpected scan stage");
                }
            }
        });
    }

    @GameTest(template = "line_test", timeoutTicks = 240)
    public static void blueprintCommitRejectsEarlierPartnerReplacedAfterYield(GameTestHelper helper) {
        var anchor = new BlockPos(2_003_151, 100, 2_003_151);
        helper.getLevel().getChunk(anchor);
        var fixture = new Fixture(helper, anchor);
        var first = fixture.put(anchor.west(2), Blocks.CHEST);
        var other = fixture.put(first.west(), Blocks.CHEST);
        fixture.level.setBlockAndUpdate(first, Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
        fixture.level.setBlockAndUpdate(other, Blocks.CHEST.defaultBlockState()
                .setValue(ChestBlock.FACING, SOUTH).setValue(ChestBlock.TYPE, ChestType.RIGHT));
        var later = fixture.put(anchor.east(3), Blocks.BEACON);
        var handler = new ItemStackHandler(1);
        ITEMS.put(later, new ItemPort(NORTH, handler));
        var old = fixture.line.dag;
        var preview = fixture.scan(itemBlueprint(node(0, Blocks.CHEST), node(1, Blocks.BEACON)));
        helper.assertValueEqual(preview.status(), Status.READY, "the original joined inventory can bind");
        helper.assertValueEqual(preview.slots().getFirst().placement().pos(), first, "the nearer chest is the selected half");
        var state = fixture.level.getBlockState(other);
        var originalPartner = fixture.level.getBlockEntity(other);
        var replacement = new ChestBlockEntity(other, state);
        ITEMS.put(later, new ItemPort(NORTH, handler, () -> {
            fixture.level.removeBlockEntity(other);
            fixture.level.setBlockEntity(replacement);
        }));
        var run = new ScanRun(fixture, sixProbeGovernor());
        long requestedAt = helper.getTick();
        run.confirm(fixture.owner, preview);
        run.tick(() -> {
            var reply = run.take();
            if (reply == null) return;
            helper.assertValueEqual(reply.status(), Status.DEVICE_CHANGED, "a later provider cannot replace an earlier checked partner");
            helper.assertTrue(helper.getTick() > requestedAt, "confirmation yielded before the later provider ran");
            helper.assertTrue(originalPartner.isRemoved() && fixture.level.getBlockEntity(other) == replacement
                            && fixture.level.getBlockState(other) == state, "only the partner instance changed");
            helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(), "no graph or binding was published");
            run.succeed();
        });
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRefusesAClaimRevokedByALaterProvider(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.put(fixture.anchor.west(4), Blocks.BARREL);
            var later = fixture.put(fixture.anchor.east(4), Blocks.BEACON);
            var handler = new ItemStackHandler(1);
            ITEMS.put(later, new ItemPort(NORTH, handler));
            var old = fixture.line.dag;
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL), handoffNode(1, Blocks.BEACON)));
            helper.assertValueEqual(preview.status(), Status.READY, "both devices are initially available");
            var calls = new AtomicInteger();
            ITEMS.put(later, new ItemPort(NORTH, handler, () -> {
                if (calls.incrementAndGet() == 2) fixture.owner.denied = first;
            }));
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "the final access pass detects a claim revoked by a later handoff probe");
            helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(),
                    "the revoked endpoint prevented any publication");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmDoesNotExtendAConsumedPreviewPastItsExpiry(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.put(fixture.anchor.above(2), Blocks.BARREL);
            fixture.put(fixture.anchor.above(3), Blocks.BARREL);
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL), node(1, Blocks.BARREL)));
            helper.assertValueEqual(preview.status(), Status.READY, "fixture has a confirmation token");
            var old = fixture.line.dag;
            var dispatcher = new BlueprintScanService.Dispatcher(sixProbeGovernor());
            int created = fixture.level.getServer().getTickCount();
            var replies = new ArrayList<Reply>();
            try {
                dispatcher.confirm(fixture.owner, new ConfirmRequest(fixture.host, UUID.randomUUID(), fixture.line.id, preview.token()),
                        () -> true, (reply, revision) -> replies.add(reply), () -> {}, created + 2_399);
                dispatcher.tick(created + 2_399);
                helper.assertTrue(replies.isEmpty(), "confirmation is still verifying devices after its last valid tick");
                dispatcher.tick(created + 2_400);
                helper.assertTrue(replies.size() == 1 && replies.getFirst().status() == Status.STALE_PREVIEW,
                        "an expired confirmation lease must be refused at the next turn");
                helper.assertTrue(fixture.line.dag == old && fixture.owned.registrar.devices().isEmpty(), "no writes after expiry");
                helper.succeed();
            } finally {
                dispatcher.stop();
            }
        }
    }

    private static WorkBudgetGovernor sixProbeGovernor() {
        return new WorkBudgetGovernor(new WorkBudgetGovernor.Limits(6, 0, 0, 100_000, 4096,
                1_000_000, 0, 0, 2_000_000, 1_000_000, 750_000, 8, 8, 8), () -> 0);
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmationRechecksControllerAfterTheLastDeviceAuthorization(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            var candidate = fixture.put(fixture.anchor.north(4), Blocks.TRAPPED_CHEST);
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.TRAPPED_CHEST)));
            helper.assertValueEqual(preview.status(), Status.READY, "the device can initially be bound");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), candidate, "the preview selected this device");
            var before = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());
            var authorizations = new AtomicInteger();
            fixture.owner.onAccess = pos -> {
                if (pos.equals(candidate) && authorizations.incrementAndGet() == 2) fixture.owner.denied = fixture.anchor;
            };
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "losing access to the controller during final device validation prevents publication");
            helper.assertTrue(fixture.line.dag == original && fixture.line.running, "the previously active graph stays active");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()), before,
                    "confirmation without authority writes no bindings or registry rows");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsDeviceReplacementWithoutTouchingExistingBindings(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var input = fixture.put(fixture.anchor.north(2), Blocks.CHEST);
            fixture.put(fixture.anchor.south(2), Blocks.TRAPPED_CHEST);
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.CHEST), node(1, Blocks.TRAPPED_CHEST)));
            helper.assertValueEqual(preview.status(), Status.READY, "both new endpoints are previewable");
            fixture.level.removeBlock(input, false);
            fixture.level.setBlockAndUpdate(input, Blocks.CHEST.defaultBlockState());
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "a same-type replacement is not the previewed device");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "failed confirm preserved the old binding and running state");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsEarlierDeviceReplacedByLaterCapabilityProvider(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var previousGraph = fixture.bindRunningPair();
            var first = fixture.put(fixture.anchor.west(4), Blocks.BARREL);
            var later = fixture.put(fixture.anchor.east(4), Blocks.BEACON);
            var draft = RegistrarPorts.EMPTY.with(0, 3);
            var registered = new RegistrarRegistry.Device(UUID.randomUUID(), fixture.line.id, first, NORTH,
                    id(Blocks.BARREL), false, Map.of()).withPorts(fixture.line.id, draft);
            fixture.owned.registrar.put(registered);
            var handler = new ItemStackHandler(1);
            ITEMS.put(later, new ItemPort(NORTH, handler));
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL), handoffNode(1, Blocks.BEACON)));
            helper.assertValueEqual(preview.status(), Status.READY, "both devices are ready before the swap");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), first, "the first slot uses the registered barrel");

            var state = fixture.level.getBlockState(first);
            var original = fixture.level.getBlockEntity(first);
            var replacement = new BarrelBlockEntity(first, state);
            var probes = new AtomicInteger();
            ITEMS.put(later, new ItemPort(NORTH, handler, () -> {
                // The second lookup is the handoff check after the candidate has been prepared.
                if (probes.incrementAndGet() == 2) {
                    fixture.level.removeBlockEntity(first);
                    fixture.level.setBlockEntity(replacement);
                }
            }));
            fixture.level.invalidateCapabilities(later);
            var before = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());
            var result = fixture.confirm(preview);
            helper.assertTrue(original != replacement && original.isRemoved()
                    && fixture.level.getBlockEntity(first) == replacement && fixture.level.getBlockState(first) == state,
                    "the later capability provider replaced the earlier entity without changing its block state");
            helper.assertValueEqual(result, Status.DEVICE_CHANGED, "a replaced entity cannot be published");
            helper.assertTrue(fixture.line.dag == previousGraph && fixture.line.running && fixture.line.desiredRunning,
                    "the previously active graph stays unchanged and running");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()), before,
                    "the failed confirmation adds no registry rows or graph edits");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintArrayConfirmRechecksTheFaceOfAnExtraMember(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var primary = fixture.put(fixture.anchor.west(4), Blocks.BEACON);
            var member = fixture.put(primary.south(2), Blocks.BEACON);
            ITEMS.put(primary, new ItemPort(NORTH, new ItemStackHandler(1)));
            ITEMS.put(member, new ItemPort(NORTH, new ItemStackHandler(1)));
            var blueprint = itemBlueprint(arrayNode(0, new BlockPos(0, 0, 2)));
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "both machines expose the shared declared face");
            helper.assertValueEqual(preview.slots().stream().map(Slot::memberId).toList(), List.of(0, 7), "preview includes the extra member");
            helper.assertValueEqual(preview.slots().getLast().placement().pos(), member, "member offset is relative to the primary");

            ITEMS.put(member, new ItemPort(SOUTH, new ItemStackHandler(1)));
            fixture.level.invalidateCapabilities(member);
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "a changed face on the same extra block invalidated the whole plan");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "member failure did not replace or stop the previous line");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintScansAndConfirms513BindingsAfterRecheckingTheFinalDevice(GameTestHelper helper) {
        var anchor = new BlockPos(2_001_607, 100, 2_001_607);
        helper.getLevel().getChunk(anchor);
        try (var fixture = new Fixture(helper, anchor)) {
            var start = anchor.offset(-7, 2, -7);
            var members = IntStream.range(1, 16).mapToObj(i -> new MemberSpec(i, new BlockPos(i, 0, 0))).toList();
            var nodes = new ArrayList<NodeSpec>();
            for (int node = 0; node < 32; node++) {
                nodes.add(new NodeSpec(node, id(Blocks.BARREL), List.of(port(node, ITEM, NORTH)), false,
                        ParallelDispatchMode.PRIORITY_FILL, members));
                for (int member = 0; member < 16; member++) fixture.put(start.offset(member, node / 16, node % 16), Blocks.BARREL);
            }
            var last = fixture.put(anchor.above(15), Blocks.BARREL);
            nodes.add(new NodeSpec(32, id(Blocks.BARREL), List.of(port(32, ITEM, NORTH))));
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Full arrays", nodes,
                    List.of(edge(0, 0, 1, ITEM, NORTH, NORTH)));
            var denied = fixture.put(anchor.east(), Blocks.BARREL);
            fixture.owner.denied = denied;
            var old = fixture.line.dag;
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "513 legal devices behind a closer protected device can bind");
            helper.assertValueEqual(preview.slots().size(), 513, "every device has a placement");
            helper.assertFalse(preview.truncated(), "discarding a protected device does not consume a binding");
            helper.assertTrue(fixture.line.dag == old, "preview did not install the graph");

            helper.assertValueEqual(preview.slots().getLast().placement().pos(), last, "the last device is in the preview");
            fixture.owner.denied = last;
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED, "confirmation still checks permissions on slot 513");
            helper.assertTrue(fixture.line.dag == old, "failed confirmation leaves the line untouched");

            var retry = fixture.otherConnection();
            retry.denied = denied;
            fixture.put(anchor.above(16), Blocks.BARREL);
            var refreshed = fixture.scan(retry, blueprint);
            helper.assertValueEqual(refreshed.status(), Status.READY, "the nearest 513 still fill the graph");
            helper.assertFalse(refreshed.truncated(), "another compatible device is within the independent scan candidate budget");
            helper.assertValueEqual(BlueprintScanService.confirm(retry,
                    new ConfirmRequest(Fixture.token(retry), UUID.randomUUID(), fixture.line.id, refreshed.token())).status(), Status.APPLIED,
                    "confirmation can install all 513 verified bindings");
            helper.assertValueEqual(fixture.line.dag.devices.size(), 33, "all primaries are installed");
            helper.assertValueEqual(fixture.line.dag.members.values().stream().mapToInt(Map::size).sum(), 480,
                    "all additional members are installed");
            helper.assertValueEqual(fixture.line.dag.devices.get(32).pos(), last, "the final device was installed too");
            helper.assertValueEqual(fixture.owned.registrar.at(last).device().id(), fixture.line.dag.devices.get(32).deviceId(),
                    "the final device is indexed by its installed identity");
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning
                    || fixture.line.dag.graph.edges().getFirst().enabled(), "the confirmed graph stays paused");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintStopsProbingTheWorldEvenWhenTheBindingCapacityIsUnused(GameTestHelper helper) {
        var anchor = new BlockPos(2_001_767, 100, 2_001_767);
        helper.getLevel().getChunk(anchor);
        try (var fixture = new Fixture(helper, anchor)) {
            var start = anchor.offset(-7, 2, -7);
            for (int i = 0; i < 1024; i++) fixture.put(start.offset(i % 16, i / 256, i / 16 % 16), Blocks.BARREL);
            var energy = fixture.put(anchor.above(16), Blocks.DROPPER);
            ENERGY_PORTS.put(energy, new EnergyPort(NORTH, new EnergyStorage(1000)));
            var blueprint = itemBlueprint(node(0, Blocks.DROPPER, port(0, ENERGY, NORTH)));

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "the only compatible device is beyond the probe budget");
            helper.assertTrue(preview.truncated() && preview.token() == null, "a capped probe cannot be mistaken for a complete scan");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintHandoffConfirmRechecksActualBufferCapacity(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var buffer = fixture.put(fixture.anchor.west(4), Blocks.BEACON);
            var capacity = new AtomicBoolean(true);
            ITEMS.put(buffer, new ItemPort(NORTH, new ItemStackHandler(1) {
                @Override public int getSlotLimit(int slot) { return capacity.get() ? 64 : 0; }
            }));
            var blueprint = itemBlueprint(handoffNode(0, Blocks.BEACON));
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "marked node starts with real inventory capacity");
            capacity.set(false);
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "the block still exposes a sided inventory but is no longer a buffer");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "no write or stop occurred for an ineligible handoff");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintHandoffAndArrayStayPausedThenResumeThroughTheFactoryScheduler(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var primary = fixture.put(fixture.anchor.west(4), Blocks.BEACON);
            var member = fixture.put(primary.south(2), Blocks.BEACON);
            var shared = fixture.put(fixture.anchor.east(4), Blocks.BARREL);
            var goldTarget = fixture.put(fixture.anchor.south(4), Blocks.DISPENSER);
            var ironTarget = fixture.put(fixture.anchor.north(4), Blocks.TRAPPED_CHEST);
            var gold = new ItemStackHandler(1);
            var iron = new ItemStackHandler(1);
            gold.setStackInSlot(0, new ItemStack(Items.GOLD_INGOT, 4));
            iron.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            ITEMS.put(primary, new ItemPort(NORTH, gold));
            ITEMS.put(member, new ItemPort(NORTH, iron));
            var sharedId = UUID.randomUUID();
            var global = new RegistrarRegistry.Device(sharedId, RegistrarRegistry.GLOBAL, shared, NORTH,
                    id(Blocks.BARREL), false, Map.of()).withPorts(fixture.line.id, RegistrarPorts.EMPTY.with(0, 3));
            fixture.owned.registrar.put(global);

            var producer = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Producer", List.of(arrayNode(0, new BlockPos(0, 0, 2)),
                    handoffNode(1, Blocks.BARREL), node(2, Blocks.DISPENSER)), List.of(
                    new Edge(3, 0, 1, List.of("minecraft:iron_ingot"), true, -1, ITEM, 0, 0),
                    new Edge(5, 0, 2, List.of("minecraft:gold_ingot"), true, -1, ITEM, 0, 0)));
            fixture.line.autoResume = true;
            var preview = fixture.scan(producer);
            helper.assertValueEqual(preview.status(), Status.READY, "producer has a physical match for every member");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "producer confirmed");
            helper.assertTrue(fixture.line.dag.graph.policy(1).handoff(), "shared buffer marking was applied");
            helper.assertValueEqual(fixture.line.dag.device(1, 0).deviceId(), sharedId, "the producer references the local global buffer");
            helper.assertValueEqual(fixture.line.dag.members.get(0).get(7).pos(), member, "extra physical binding was applied");
            var exported = WorkflowBlueprint.fromSnapshot("Export", DagLineView.snapshot(fixture.owner, fixture.owned));
            helper.assertValueEqual(exported.nodes().getFirst().members(), List.of(new MemberSpec(7, new BlockPos(0, 0, 2))),
                    "clipboard export preserves the relative offset from the server view");

            helper.assertTrue(fixture.owned.create(), "create a separate consumer canvas");
            var receiverLine = fixture.owned.active();
            fixture.owned.registrar.put(global.withPorts(receiverLine.id, RegistrarPorts.EMPTY.with(0, 3)));
            receiverLine.autoResume = true;
            var consumer = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Consumer", List.of(handoffNode(0, Blocks.BARREL),
                    node(1, Blocks.TRAPPED_CHEST)), List.of(edge(2, 0, 1, ITEM, NORTH, NORTH)));
            var second = fixture.otherConnection();
            helper.assertTrue(ControllerAccess.selectLine(second, receiverLine.id), "choose the receiving line in this session");
            var secondHost = Fixture.token(second);
            var receiverPreview = BlueprintScanService.scan(second, ScanRequest.forBlueprint(secondHost, UUID.randomUUID(),
                    receiverLine.id, consumer));
            helper.assertValueEqual(receiverPreview.status(), Status.READY, "the existing shared buffer is offered again");
            helper.assertValueEqual(BlueprintScanService.confirm(second,
                    new ConfirmRequest(secondHost, UUID.randomUUID(), receiverLine.id, receiverPreview.token())).status(),
                    Status.APPLIED, "consumer confirmed");
            helper.assertValueEqual(receiverLine.dag.devices.get(0).pos(), shared, "both graphs bind the same physical buffer");
            helper.assertValueEqual(receiverLine.dag.device(0, 0).deviceId(), sharedId, "the consumer reuses the local global identity");

            var level = fixture.level;
            var registries = level.registryAccess();
            var reloaded = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            GameTestBudgets.install(helper.getLevel(), reloaded);
            try {
                helper.assertTrue(ControllerAccess.openLocal(fixture.owner, level, fixture.anchor), "reopen against reloaded data");
                var lines = reloaded.findController(fixture.host.hostId());
                var restoredProducer = lines.byId(fixture.line.id);
                var restoredConsumer = lines.byId(receiverLine.id);
                for (var line : List.of(restoredProducer, restoredConsumer)) {
                    helper.assertTrue(line.autoResume && !line.running && !line.desiredRunning
                            && line.dag.graph.edges().stream().noneMatch(Edge::enabled), "confirmed bindings survived in a fully paused state");
                }
                FactoryScheduler.runInterval(level.getServer(), List.of());
                helper.assertValueEqual(iron.getStackInSlot(0).getCount(), 8, "paused import does not transfer offline");

                ControllerAccess.selectLine(fixture.owner, restoredProducer.id);
                GraphGameTestEdits.apply(fixture.owner, new Request(restoredProducer.id, Op.TOGGLE_EDGE, 3, -1));
                helper.assertFalse(restoredProducer.dag.graph.edges().getLast().enabled(), "enabling one edge leaves the other paused");
                GraphGameTestEdits.apply(fixture.owner, new Request(restoredProducer.id, Op.TOGGLE_EDGE, 5, -1));
                GraphGameTestEdits.apply(fixture.owner, new Request(restoredProducer.id, Op.TOGGLE_LINE, -1, -1));
                ControllerAccess.selectLine(fixture.owner, restoredConsumer.id);
                GraphGameTestEdits.apply(fixture.owner, new Request(restoredConsumer.id, Op.TOGGLE_EDGE, 2, -1));
                GraphGameTestEdits.apply(fixture.owner, new Request(restoredConsumer.id, Op.TOGGLE_LINE, -1, -1));
                helper.assertTrue(restoredProducer.desiredRunning && restoredConsumer.desiredRunning, "explicit starts set both run intents");

                var withIntent = LiveLineData.load(reloaded.save(new CompoundTag(), registries), registries);
                GameTestBudgets.install(helper.getLevel(), withIntent);
                for (int i = 0; i < 4; i++) FactoryScheduler.runInterval(level.getServer(), List.of());

                helper.assertTrue(withIntent.find(fixture.host.hostId(), restoredProducer.id).running
                        && withIntent.find(fixture.host.hostId(), restoredConsumer.id).running, "both canvases resumed offline");
                helper.assertTrue(gold.getStackInSlot(0).isEmpty() && iron.getStackInSlot(0).isEmpty(), "both array members supplied their stock");
                helper.assertTrue(((Container) level.getBlockEntity(shared)).isEmpty(), "the consumer drained the actual handoff buffer");
                helper.assertValueEqual(((Container) level.getBlockEntity(ironTarget)).countItem(Items.IRON_INGOT), 8,
                        "only the transferred iron reached the consumer");
                helper.assertValueEqual(((Container) level.getBlockEntity(goldTarget)).countItem(Items.GOLD_INGOT), 4,
                        "the second enabled edge still works");
            } finally {
                GameTestBudgets.install(helper.getLevel(), fixture.data);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRechecksDevicePermissionsAndEveryMediaPort(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var source = fixture.put(fixture.anchor.south(2), Blocks.HOPPER);
            var target = fixture.put(fixture.anchor.south(4), Blocks.TRAPPED_CHEST);
            for (var pos : List.of(source, target)) {
                fluid(pos, NORTH, new FluidTank(1000));
                fluid(pos, WEST, new FluidTank(1000));
            }
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Replacement",
                    List.of(node(0, Blocks.HOPPER, port(0, FLUID, NORTH), port(0, FLUID, WEST)),
                            node(1, Blocks.TRAPPED_CHEST, port(1, FLUID, NORTH), port(1, FLUID, WEST))),
                    List.of(edge(0, 0, 1, FLUID, NORTH, NORTH), edge(1, 0, 1, FLUID, WEST, WEST)));

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "both typed faces are initially available");
            fixture.owner.denied = source;
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED, "protection changed on a graph node");
            var other = fixture.otherConnection();
            var second = fixture.scan(other, blueprint);
            helper.assertValueEqual(second.status(), Status.READY, "all ports are visible in the other connection");
            FLUID_PORTS.get(target).remove(WEST);
            fixture.level.invalidateCapabilities(target);
            helper.assertValueEqual(BlueprintScanService.confirm(other, new ConfirmRequest(Fixture.token(other), UUID.randomUUID(), fixture.line.id,
                    second.token())).status(), Status.DEVICE_CHANGED, "one lost fluid face is enough even though another still exists");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "neither failure updated graph or run intent");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsStaleLinePendingItemsAndForeignTokens(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.bindRunningPair();
            var blueprint = itemBlueprint(node(0, Blocks.BARREL));
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "owner has a preview");
            var alternateConnection = fixture.otherConnection();
            var confirm = new ConfirmRequest(fixture.host, UUID.randomUUID(), fixture.line.id, preview.token());
            helper.assertValueEqual(BlueprintScanService.confirm(alternateConnection, confirm).status(), Status.STALE_PREVIEW,
                    "a token cannot be used from another session");
            original.edge(0).pending = new ItemStack(Items.IRON_INGOT, 3);
            fixture.owned.create();
            ControllerAccess.selectLine(fixture.owner, fixture.owned.active().id);
            helper.assertValueEqual(fixture.confirm(preview), Status.STALE_LINE, "the expected line must still be active");
            ControllerAccess.selectLine(fixture.owner, fixture.line.id);
            var pendingPreview = fixture.scan(alternateConnection, blueprint);
            helper.assertValueEqual(pendingPreview.status(), Status.PENDING_ITEMS, "in-flight items prevent binding");
            helper.assertTrue(pendingPreview.token() == null && fixture.line.dag == original, "unsafe plan has no token and never binds");
            helper.assertValueEqual(fixture.line.pendingCount(), 3, "pending inventory was not discarded");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmDoesNotOverwriteAStartedLineWithNewlyHeldItems(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL)));
            helper.assertValueEqual(preview.status(), Status.READY, "clear transfer buffers permit a preview");
            old.edge(0).pending = new ItemStack(Items.IRON_INGOT, 5);
            helper.assertValueEqual(fixture.confirm(preview), Status.PENDING_ITEMS,
                    "confirmation rechecks items that became held after scanning");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "old topology and run intent retained");
            helper.assertValueEqual(old.edge(0).pending.getCount(), 5, "held items retained for recovery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsGraphEditsAfterPreview(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL)));
            helper.assertValueEqual(preview.status(), Status.READY, "preview tracks the original line");
            var change = new Edge(0, 0, 1, List.of("minecraft:iron_ore"), false, DagGraph.NO_RELAY, ITEM, 0, 0);
            var edited = new DagLineState(new DagGraph(old.graph.nodes(), List.of(change), old.graph.ports()), old.devices);
            LiveLineService.replaceGraph(fixture.data, fixture.line, edited);
            helper.assertValueEqual(fixture.confirm(preview), Status.STALE_PREVIEW, "the graph edit after scan is not overwritten");
            helper.assertTrue(fixture.line.dag == edited, "the new edge configuration survives");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmInstallsAnEmptyDagAndClearsOmittedBindings(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.bindRunningPair();

            var preview = fixture.scan(itemBlueprint());
            helper.assertValueEqual(preview.status(), Status.READY, "an empty DAG can be previewed");
            helper.assertTrue(preview.slots().isEmpty(), "an empty DAG needs no device placements");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "explicit confirmation installs the empty graph");
            helper.assertTrue(fixture.line.dag.graph.nodes().isEmpty() && fixture.line.dag.devices.isEmpty()
                    && !fixture.line.running && !fixture.line.desiredRunning, "the line has an empty graph and no run intent");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintRoundTripsAnOutputOnlySourceAndInputOnlyTarget(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var source = fixture.put(fixture.anchor.north(2), Blocks.BEACON);
            var target = fixture.put(fixture.anchor.east(2), Blocks.ENCHANTING_TABLE);
            ITEMS.put(source, new ItemPort(Direction.NORTH, new ItemStackHandler(1) {
                @Override public boolean isItemValid(int slot, ItemStack stack) { return false; }
            }));
            ITEMS.put(target, new ItemPort(Direction.EAST, new ItemStackHandler(1) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) { return ItemStack.EMPTY; }
            }));
            var devices = Map.of(0, new DagLineState.Device(source, id(Blocks.BEACON), Direction.SOUTH, Direction.NORTH),
                    1, new DagLineState.Device(target, id(Blocks.ENCHANTING_TABLE), Direction.EAST, Direction.UP));
            var graph = new DagGraph(List.of(0, 1), List.of(edge(0, 0, 1, ITEM, NORTH, EAST)),
                    List.of(port(0, ITEM, NORTH), port(1, ITEM, EAST)));
            LiveLineService.replaceGraph(fixture.data, fixture.line, new DagLineState(graph, devices));
            fixture.line.autoResume = true;
            var scope = ControllerAccess.graph(fixture.owner, fixture.anchor);
            helper.assertTrue(LiveLineService.start(scope, fixture.data, fixture.line).runnable(),
                    "the graph starts with only the two active item faces");

            var exported = WorkflowBlueprint.fromSnapshot("One-way", DagLineView.snapshot(fixture.owner, fixture.owned));
            var preview = fixture.scan(exported);
            helper.assertValueEqual(preview.status(), Status.READY, "unused sides without capabilities do not block matching");
            helper.assertValueEqual(preview.slots().getFirst().placement().ports(), List.of(new Need(ITEM, NORTH, false, true)),
                    "the source matches just its output");
            helper.assertValueEqual(preview.slots().getLast().placement().ports(), List.of(new Need(ITEM, EAST, true, false)),
                    "the target matches just its input");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "confirm accepts the same physical devices");
            var installed = fixture.line.dag;
            helper.assertValueEqual(installed.devices.get(0).pos(), source, "source binding survives");
            helper.assertValueEqual(installed.devices.get(1).pos(), target, "target binding survives");
            helper.assertValueEqual(installed.graph.ports(), graph.ports(), "the exported ports survive");
            helper.assertValueEqual(installed.graph.edges(), List.of(new Edge(0, 0, 1, List.of(), false, DagGraph.NO_RELAY,
                    ITEM, 0, 2)), "the exported route survives with a disabled edge");
            helper.assertTrue(fixture.line.autoResume && !fixture.line.running && !fixture.line.desiredRunning,
                    "confirm pauses and clears item intent without clearing automatic resume settings");

            var session = fixture.otherConnection();
            var rescanned = fixture.scan(session, exported);
            helper.assertValueEqual(rescanned.status(), Status.READY, "the paused graph remains matchable");
            ITEMS.remove(source);
            fixture.level.invalidateCapabilities(source);
            var confirm = new ConfirmRequest(Fixture.token(session), UUID.randomUUID(), fixture.line.id, rescanned.token());
            helper.assertValueEqual(BlueprintScanService.confirm(session, confirm).status(), Status.DEVICE_CHANGED,
                    "confirm rechecks the output face even when the block entity did not change");
            helper.assertTrue(fixture.line.dag == installed, "failed recheck keeps the installed graph");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void itemFeedbackRejectsAnOutputOnlyFaceDuringEditingAndStart(GameTestHelper helper) {
        feedbackEditingAndStart(helper, ITEM);
    }

    @GameTest(template = "line_test")
    public static void fluidFeedbackRejectsAnOutputOnlyFaceDuringEditingAndStart(GameTestHelper helper) {
        feedbackEditingAndStart(helper, FLUID);
    }

    private static void feedbackEditingAndStart(GameTestHelper helper, MediaType type) {
        try (var fixture = new Fixture(helper)) {
            var route = feedbackRoute(fixture, type);
            var forward = edge(0, 1, 0, type, EAST, NORTH);
            var old = new DagLineState(new DagGraph(List.of(0, 1), List.of(forward), route.ports()),
                    Map.of(0, Fixture.device(route.source(), Blocks.BEACON), 1, Fixture.device(route.target(), route.targetBlock())));
            LiveLineService.replaceGraph(fixture.data, fixture.line, old);
            var scope = ControllerAccess.graph(fixture.owner, fixture.anchor);
            route.receives().set(false);
            helper.assertTrue(LiveLineService.start(scope, fixture.data, fixture.line).runnable(),
                    "the target can still serve as an output for the original edge");
            var saved = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());

            var add = new Request(fixture.line.id, Op.ADD_EDGE, 0, 1, type, 0, 2,
                    EdgeRole.FEEDBACK, 0, ThresholdRule.NONE);
            helper.assertValueEqual(GraphGameTestEdits.apply(fixture.owner, add).diagnostic(), "unavailable",
                    "an output-only face with positive capacity refuses feedback");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "refusing feedback keeps the original graph and its run intent");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()), saved,
                    "a refused edit writes no persistent state");

            route.receives().set(true);
            helper.assertValueEqual(GraphGameTestEdits.apply(fixture.owner, add).diagnostic(), "ok",
                    "a full buffer with compatible stock still accepts a feedback binding");
            GraphGameTestEdits.apply(fixture.owner, new Request(fixture.line.id, Op.TOGGLE_EDGE, 0, -1));
            helper.assertTrue(LiveLineService.start(scope, fixture.data, fixture.line).runnable(),
                    "the full buffer also qualifies at start");

            LiveLineService.stop(fixture.data, fixture.line);
            route.receives().set(false);
            var start = new Request(fixture.line.id, Op.TOGGLE_LINE, -1, -1);
            var refusal = GraphGameTestEdits.apply(fixture.owner, start);
            helper.assertValueEqual(refusal.diagnostic(), "unavailable", "start rechecks the saved feedback binding");
            helper.assertValueEqual(refusal.blockedNode(), 1, "the receiver is the blocked node");
            helper.assertValueEqual(refusal.blockedEdge(), 1, "the feedback edge is the blocked edge");
            helper.assertFalse(fixture.line.running || fixture.line.desiredRunning, "a refused start preserves the paused line");

            route.clearSource().run();
            helper.assertTrue(GraphGameTestEdits.apply(fixture.owner, start).running(),
                    "an empty unfiltered source does not establish permanent rejection");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintRejectsFeedbackWithAKnownFilterEvenBeforeTheFirstItem(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var route = feedbackRoute(fixture, ITEM);
            route.receives().set(false);
            route.clearSource().run();

            var preview = fixture.scan(route.blueprint(List.of("minecraft:iron_ingot")));
            helper.assertValueEqual(preview.status(), Status.INVALID_REQUIREMENTS,
                    "the explicit filter establishes rejection even though the source has no stock yet");
            helper.assertTrue(preview.token() == null && fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "an incompatible feedback binding issues no token and leaves the original line running");

            var unfiltered = fixture.scan(fixture.otherConnection(), route.blueprint(List.of()));
            helper.assertValueEqual(unfiltered.status(), Status.READY, "without a material sample the same face cannot be ruled out");
            var mixed = fixture.scan(fixture.otherConnection(), route.blueprint(List.of("minecraft:iron_ingot", "autoui:unknown_item")));
            helper.assertValueEqual(mixed.status(), Status.READY, "a second unresolved item keeps the decision open");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmationAtomicallyRejectsAFluidFaceThatBecameOutputOnly(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var route = feedbackRoute(fixture, FLUID);
            var sample = new FluidStack(WATER, 250);
            sample.set(DataComponents.CUSTOM_NAME, Component.literal("Recycled water"));
            FLUID_PORTS.get(route.source()).get(NORTH).setFluid(sample);
            var filter = "minecraft:water#" + FluidIdentity.componentHash(sample, fixture.level.registryAccess());
            var blueprint = route.blueprint(List.of(filter));
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "present fluid is valid for a temporarily full target");
            var saved = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());

            route.receives().set(false);
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED,
                    "the same tank and capacity no longer ever accept the source fluid");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "failed confirmation preserves the running graph and intent");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()), saved,
                    "failed confirmation writes no persistent state");
            route.clearSource().run();
            var withoutSample = fixture.scan(fixture.otherConnection(), blueprint);
            helper.assertValueEqual(withoutSample.status(), Status.READY,
                    "an absent component variant cannot be reconstructed from its fingerprint");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void importedFurnaceMatchesItsActualHorizontalFuelInterface(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var source = fixture.put(fixture.anchor.north(2), Blocks.FURNACE);
            fixture.put(fixture.anchor.south(2), Blocks.BLAST_FURNACE);
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Side fuel outlet",
                    List.of(node(0, Blocks.FURNACE, port(0, ITEM, WEST)),
                            node(1, Blocks.BLAST_FURNACE, port(1, ITEM, UP))),
                    List.of(edge(0, 0, 1, ITEM, WEST, UP)));
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "the empty vanilla fuel interface is a real item capability");
            helper.assertValueEqual(preview.slots().getFirst().placement().ports(), List.of(new Need(ITEM, WEST, false, true)),
                    "the preview reports the actual fuel face, not the bottom result");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "the physical fuel face can be confirmed");
            helper.assertValueEqual(fixture.line.dag.device(0, 0).pos(), source, "the requested furnace kind matched");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintKeepsTheExplicitCookingFacesWithoutInventingPorts(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var source = fixture.put(fixture.anchor.north(2), Blocks.FURNACE);
            var target = fixture.put(fixture.anchor.south(2), Blocks.BLAST_FURNACE);
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Furnace ports",
                    List.of(node(0, Blocks.FURNACE, port(0, ITEM, DOWN)),
                            node(1, Blocks.BLAST_FURNACE, port(1, ITEM, UP))),
                    List.of(edge(0, 0, 1, ITEM, DOWN, UP)));

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "both configured furnace ports are available");
            helper.assertValueEqual(preview.slots().getFirst().placement().ports(), List.of(new Need(ITEM, DOWN, false, true)),
                    "the source matches its declared output face");
            helper.assertValueEqual(preview.slots().getLast().placement().ports(), List.of(new Need(ITEM, UP, true, false)),
                    "the target matches its declared input face");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "confirm rechecks the used furnace faces");
            for (var entry : Map.of(0, source, 1, target).entrySet()) {
                var binding = fixture.line.dag.device(entry.getKey(), 0);
                helper.assertValueEqual(binding.pos(), entry.getValue(), "the corresponding furnace was bound");
                helper.assertValueEqual(binding.block(), BuiltInRegistries.BLOCK.getKey(fixture.level.getBlockState(entry.getValue()).getBlock()),
                        "the binding preserves the actual furnace type");
                var output = entry.getKey() == 0;
                helper.assertValueEqual(output ? binding.output() : binding.input(), output ? DOWN : UP,
                        "the bound face matches the declaration");
                helper.assertValueEqual(output ? binding.input() : binding.output(), binding.frontFace(),
                        "a legacy field for an unused role does not assume a stock furnace face");
                helper.assertValueEqual(fixture.line.dag.ports.get(entry.getKey()).size(), 1,
                        "the import did not add an undeclared port");
                helper.assertTrue(binding.deviceId() != null, "confirmation registers the local furnace");
            }
            var state = DagLineView.snapshot(fixture.owner, fixture.owned);
            helper.assertFalse(state.running() || state.runnable(), "confirmed furnace edges stay disabled");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmsAllPortsOnOneBlockAndKeepsEveryTypePausedAfterReload(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            fixture.line.autoResume = true;
            var machine = fixture.put(fixture.anchor.west(4), Blocks.BEACON);
            var decoy = fixture.put(fixture.anchor.west(2), Blocks.BEACON);
            var itemTarget = fixture.put(fixture.anchor.east(4), Blocks.BARREL);
            var fluidTarget = fixture.put(fixture.anchor.south(4), Blocks.TRAPPED_CHEST);
            var energyTarget = fixture.put(fixture.anchor.north(4), Blocks.DISPENSER);
            var relay = fixture.put(fixture.anchor.above(2), StockRelay.BLOCK.get());
            var itemSource = new ItemStackHandler(1);
            itemSource.setStackInSlot(0, new ItemStack(Items.IRON_ORE, 16));
            ITEMS.put(machine, new ItemPort(NORTH, itemSource));
            ITEMS.put(decoy, new ItemPort(NORTH, new ItemStackHandler(1)));
            var fluidWest = fluid(machine, WEST, new FluidTank(4000));
            var fluidUp = fluid(machine, UP, new FluidTank(4000));
            fluidWest.setFluid(new FluidStack(WATER, 4000));
            fluidUp.setFluid(new FluidStack(WATER, 1500));
            fluid(decoy, WEST, new FluidTank(4000));
            var westTarget = fluid(fluidTarget, WEST, new FluidTank(4000));
            var northTarget = fluid(fluidTarget, NORTH, new FluidTank(4000));
            ENERGY_PORTS.put(machine, new EnergyPort(EAST, new EnergyStorage(10_000, 0, 10_000, 8000)));
            ENERGY_PORTS.put(decoy, new EnergyPort(EAST, new EnergyStorage(10_000, 0, 10_000, 8000)));
            var receiver = new EnergyStorage(10_000, 10_000, 0);
            ENERGY_PORTS.put(energyTarget, new EnergyPort(NORTH, receiver));
            var reserve = new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.PERCENT, 80);
            var refill = new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 16);
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Branched machine", List.of(
                    node(0, Blocks.BEACON, port(0, ITEM, NORTH), port(0, FLUID, WEST),
                            port(0, FLUID, UP), port(0, ENERGY, EAST)),
                    node(1, Blocks.BARREL, port(1, ITEM, SOUTH)),
                    node(2, Blocks.TRAPPED_CHEST, port(2, FLUID, WEST), port(2, FLUID, NORTH)),
                    new NodeSpec(3, id(Blocks.DISPENSER), List.of(port(3, ENERGY, NORTH)), false,
                            ParallelDispatchMode.ROUND_ROBIN, List.of(), new CanvasPosition(3300, 777)),
                    new NodeSpec(5, WorkflowBlueprint.RELAY_BLOCK, List.of())),
                    List.of(new Edge(1, 0, 1, List.of("minecraft:iron_ore"), true, 5, ITEM, 0, 1, EdgeRole.NORMAL, 1, refill),
                            new Edge(3, 0, 2, List.of("minecraft:water"), true, DagGraph.NO_RELAY, FLUID, 3, 3,
                                    EdgeRole.OVERFLOW, 2, reserve),
                            edge(4, 0, 2, FLUID, UP, NORTH), edge(5, 0, 3, ENERGY, EAST, NORTH),
                            new Edge(6, 2, 0, List.of(), true, -1, FLUID, 3, 3, EdgeRole.FEEDBACK, 3, ThresholdRule.NONE)));

            var savedBeforePreview = fixture.data.save(new CompoundTag(), fixture.level.registryAccess());
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "all typed faces can bind");
            helper.assertValueEqual(preview.slots().size(), 5, "one proposed position per graph node");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), machine,
                    "the nearer identical block cannot supply the second fluid face");
            helper.assertValueEqual(preview.slots().getFirst().placement().ports(), List.of(
                    new Need(ITEM, NORTH, false, true), new Need(FLUID, WEST, true, true, true),
                    new Need(FLUID, UP, false, true), new Need(ENERGY, EAST, false, true)), "all four faces are previewed");
            helper.assertTrue(fixture.line.running && fixture.line.desiredRunning && fixture.line.dag == old,
                    "read-only preview did not alter the active graph or its run intent");
            helper.assertValueEqual(fixture.data.save(new CompoundTag(), fixture.level.registryAccess()),
                    savedBeforePreview, "preview changes no persistent data");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "explicit confirm binds the plan");
            var graph = fixture.line.dag.graph;
            helper.assertValueEqual(graph.ports(), blueprint.graph().ports(), "all declared ports are installed");
            helper.assertValueEqual(graph.layout(), Map.of(3, new CanvasPosition(3300, 777)), "canvas layout is installed");
            helper.assertValueEqual(graph.edges(), List.of(
                    new Edge(1, 0, 1, List.of("minecraft:iron_ore"), false, 5, ITEM, 0, 1, EdgeRole.NORMAL, 1, refill),
                    new Edge(3, 0, 2, List.of("minecraft:water"), false, DagGraph.NO_RELAY, FLUID, 3, 3,
                            EdgeRole.OVERFLOW, 2, reserve),
                    new Edge(4, 0, 2, List.of(), false, DagGraph.NO_RELAY, FLUID, 4, 0),
                    new Edge(5, 0, 3, List.of(), false, DagGraph.NO_RELAY, ENERGY, 2, 0),
                    new Edge(6, 2, 0, List.of(), false, -1, FLUID, 3, 3, EdgeRole.FEEDBACK, 3, ThresholdRule.NONE)),
                    "feedback loop, reserve, refill, priorities and gate survive with every edge disabled");
            helper.assertValueEqual(fixture.line.dag.devices.get(0).pos(), machine, "all source ports share the new binding");
            helper.assertValueEqual(fixture.line.dag.devices.get(5).pos(), relay, "the relay is a regular distinct binding");
            helper.assertTrue(fixture.line.autoResume && !fixture.line.running && !fixture.line.desiredRunning,
                    "confirmation clears run intent without clearing the opt-in setting");
            var exported = WorkflowBlueprint.fromSnapshot("Round trip", DagLineView.snapshot(fixture.owner, fixture.owned));
            var json = exported.toCompactJson();
            helper.assertFalse(json.contains(fixture.owner.getUUID().toString()) || json.contains("\"pos\""),
                    "export omits the owner and coordinates");
            var decoded = WorkflowBlueprint.decode(json);
            helper.assertTrue(decoded.isSuccess(), "the actual line exports portable v12 JSON");
            helper.assertValueEqual(decoded.blueprint().graph(), graph, "re-export keeps the paused routes and ports");

            var registries = fixture.level.registryAccess();
            var reloaded = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            GameTestBudgets.install(helper.getLevel(), reloaded);
            try {
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of());
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of(fixture.owner));
                var line = reloaded.find(fixture.host.hostId());
                helper.assertValueEqual(line.dag.graph, graph, "paused graph survived reload");
                helper.assertFalse(line.running || line.desiredRunning, "no offline or online auto-resume after reload");
                helper.assertTrue(((Container) fixture.level.getBlockEntity(itemTarget)).isEmpty(), "no items were delivered");
                helper.assertValueEqual(itemSource.getStackInSlot(0).getCount(), 16, "no items were extracted");
                helper.assertValueEqual(receiver.getEnergyStored(), 0, "no FE was delivered");
                helper.assertValueEqual(westTarget.getFluidAmount(), 0, "no fluid was delivered to the first face");
                helper.assertValueEqual(northTarget.getFluidAmount(), 0, "no fluid was delivered to the second face");
            } finally {
                GameTestBudgets.install(helper.getLevel(), fixture.data);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void advancedFilterBlueprintConfirmsAndReloadsPaused(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var previous = f.bindRunningPair();
            f.line.autoResume = true;
            var source = f.put(f.anchor.west(4), Blocks.BEACON);
            var target = f.put(f.anchor.east(4), Blocks.TRAPPED_CHEST);
            var sourceFluid = fluid(source, NORTH, new FluidTank(2000));
            var targetFluid = fluid(target, SOUTH, new FluidTank(2000));
            var sample = new FluidStack(WATER, 750);
            sample.set(DataComponents.DAMAGE, 7);
            sourceFluid.setFluid(sample);
            var registries = f.level.registryAccess();
            var filter = EdgeFilter.create(FLUID, new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST,
                    EdgeFilter.ComponentMode.EXACT_COMPONENTS, List.of("#minecraft:water")), sample.getComponentsPatch(), registries);
            var sourcePosition = new CanvasPosition(750, 1536);
            var blueprint = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Filtered", List.of(
                    new NodeSpec(0, id(Blocks.BEACON), List.of(port(0, FLUID, NORTH)), false,
                            ParallelDispatchMode.ROUND_ROBIN, List.of(), sourcePosition),
                    node(1, Blocks.TRAPPED_CHEST, port(1, FLUID, SOUTH))),
                    List.of(new Edge(5, 0, 1, List.of(), true, -1, FLUID, 0, 1,
                            EdgeRole.NORMAL, 1, ThresholdRule.NONE, filter)));
            var preview = f.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "real fluid tag survives blueprint decoding");
            helper.assertTrue(f.line.dag == previous && f.line.running, "preview is read-only");
            helper.assertValueEqual(f.confirm(preview), Status.APPLIED, "explicit confirmation");
            var installed = f.line.dag.graph.edges().getFirst();
            helper.assertTrue(!installed.enabled() && !f.line.running && !f.line.desiredRunning, "line and edge are paused");
            helper.assertValueEqual(installed.filter(), filter, "confirmation retains selector and sample");
            var exported = WorkflowBlueprint.fromSnapshot("Exported exact rule", DagLineView.snapshot(f.owner, f.owned));
            helper.assertValueEqual(exported.edges().getFirst(), installed, "snapshot exports the complete paused rule");
            helper.assertValueEqual(exported.graph().position(0), sourcePosition, "snapshot exports the same custom layout");

            var reloaded = LiveLineData.load(f.data.save(new CompoundTag(), registries), registries);
            var loaded = reloaded.find(f.host.hostId());
            var edge = loaded.dag.graph.edges().getFirst();
            helper.assertTrue(!edge.enabled() && !loaded.running && !loaded.desiredRunning, "pause also survives SavedData reload");
            helper.assertValueEqual(edge.filter(), filter, "actual component patch survives SavedData and registry re-resolution");
            helper.assertValueEqual(loaded.dag.graph.position(0), sourcePosition, "custom layout survives with the filtered edge");
            helper.assertTrue(loaded.dag.graph.routesTo(edge, sample, null), "a paused reloaded rule still reserves the sample");
            helper.assertFalse(loaded.dag.graph.routesTo(edge, new FluidStack(WATER, 25), null), "unpatched fluid is not reserved");
            GameTestBudgets.install(helper.getLevel(), reloaded);
            try {
                FactoryScheduler.runInterval(f.level.getServer(), List.of());
                FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
                helper.assertValueEqual(sourceFluid.getFluidAmount(), 750, "reload never extracts from the paused source");
                helper.assertValueEqual(targetFluid.getFluidAmount(), 0, "reload never feeds the paused target");
            } finally {
                GameTestBudgets.install(helper.getLevel(), f.data);
            }
            helper.succeed();
        }
    }

    private static WorkflowBlueprint itemBlueprint(NodeSpec... nodes) {
        return new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Items", List.of(nodes), List.of());
    }

    private static ResourceLocation id(Block block) { return BuiltInRegistries.BLOCK.getKey(block); }

    private static NodeSpec node(int id, Block block) { return node(id, block, port(id, ITEM, NORTH)); }

    private static NodeSpec arrayNode(int id, BlockPos offset) {
        return new NodeSpec(id, id(Blocks.BEACON), List.of(port(id, ITEM, NORTH)), false,
                ParallelDispatchMode.PRIORITY_FILL, List.of(new MemberSpec(7, offset)));
    }

    private static NodeSpec handoffNode(int id, Block block) {
        return new NodeSpec(id, id(block), List.of(port(id, ITEM, NORTH)), true, ParallelDispatchMode.ROUND_ROBIN, List.of());
    }

    private static NodeSpec node(int id, Block block, DagGraph.Port... ports) {
        return new NodeSpec(id, id(block), List.of(ports));
    }

    private static DagGraph.Port port(int node, MediaType type, Direction side) {
        return new DagGraph.Port(node, type, face(side));
    }

    private static Edge edge(int id, int from, int to, MediaType type, Direction fromFace, Direction toFace) {
        return new Edge(id, from, to, List.of(), true, DagGraph.NO_RELAY, type, face(fromFace), face(toFace));
    }

    private static int face(Direction side) { return RelativeFace.fromPhysical(NORTH, side).code(); }

    private static FluidTank fluid(BlockPos pos, Direction side, FluidTank tank) {
        FLUID_PORTS.computeIfAbsent(pos, ignored -> new HashMap<>()).put(side, tank);
        return tank;
    }

    private record FeedbackRoute(MediaType type, BlockPos source, BlockPos target, Block targetBlock,
                                 AtomicBoolean receives, Runnable clearSource) {
        List<DagGraph.Port> ports() { return List.of(port(0, type, NORTH), port(1, type, EAST)); }

        WorkflowBlueprint blueprint(List<String> allow) {
            return new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Feedback", List.of(
                    node(0, Blocks.BEACON, ports().getFirst()), node(1, targetBlock, ports().getLast())),
                    List.of(new Edge(1, 0, 1, allow, true, DagGraph.NO_RELAY, type, 0, 2,
                            EdgeRole.FEEDBACK, 0, ThresholdRule.NONE)));
        }
    }

    private static FeedbackRoute feedbackRoute(Fixture fixture, MediaType type) {
        var source = fixture.put(fixture.anchor.north(2), Blocks.BEACON);
        var block = type == ITEM ? Blocks.ENCHANTING_TABLE : Blocks.TRAPPED_CHEST;
        var target = fixture.put(fixture.anchor.east(2), block);
        var receives = new AtomicBoolean(true);
        if (type == ITEM) {
            var output = new ItemStackHandler(1);
            output.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 8));
            var buffer = new ItemStackHandler(1) {
                @Override public boolean isItemValid(int slot, ItemStack stack) { return receives.get(); }
            };
            buffer.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 64));
            ITEMS.put(source, new ItemPort(NORTH, output));
            ITEMS.put(target, new ItemPort(EAST, buffer));
            return new FeedbackRoute(type, source, target, block, receives, () -> output.setStackInSlot(0, ItemStack.EMPTY));
        }
        var output = fluid(source, NORTH, new FluidTank(1000));
        output.setFluid(new FluidStack(WATER, 250));
        var buffer = fluid(target, EAST, new FluidTank(1000, stack -> receives.get()));
        buffer.setFluid(new FluidStack(WATER, 1000));
        return new FeedbackRoute(type, source, target, block, receives, () -> output.setFluid(FluidStack.EMPTY));
    }

    private static final class Owner extends ServerPlayer {
        private BlockPos denied;
        private Consumer<BlockPos> onAccess;

        Owner(ServerLevel level) { this(level, new GameProfile(UUID.randomUUID(), "blueprint-fixture")); }

        Owner(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }

        @Override protected int getPermissionLevel() { return 0; }
        @Override public void displayClientMessage(Component message, boolean overlay) {}
        @Override public boolean mayInteract(Level level, BlockPos pos) {
            if (onAccess != null) onAccess.accept(pos);
            return !pos.equals(denied) && super.mayInteract(level, pos);
        }
    }

    private static final class ScanRun implements AutoCloseable {
        final Fixture fixture;
        final BlueprintScanService.Dispatcher dispatcher;
        final ChunkPos chunk;
        int heartbeats;
        private Reply reply;
        private boolean closed;

        ScanRun(Fixture fixture, WorkBudgetGovernor governor) {
            this.fixture = fixture;
            dispatcher = new BlueprintScanService.Dispatcher(governor);
            chunk = new ChunkPos(fixture.anchor);
            fixture.level.setChunkForced(chunk.x, chunk.z, true);
        }

        private int now() { return fixture.level.getServer().getTickCount(); }

        void scan(Owner player, WorkflowBlueprint blueprint) {
            dispatcher.scan(player, ScanRequest.forBlueprint(Fixture.token(player), UUID.randomUUID(), fixture.line.id, blueprint),
                    () -> true, (result, revision) -> reply = result, () -> heartbeats++, now());
        }

        void confirm(Owner player, Reply preview) {
            dispatcher.confirm(player, new ConfirmRequest(Fixture.token(player), UUID.randomUUID(), fixture.line.id, preview.token()),
                    () -> true, (result, revision) -> reply = result, () -> heartbeats++, now());
        }

        Reply take() {
            var result = reply;
            reply = null;
            return result;
        }

        void tick(Runnable afterWork) {
            fixture.helper.onEachTick(() -> {
                if (closed) return;
                try {
                    dispatcher.tick(now());
                    afterWork.run();
                    if (!closed && fixture.helper.getTick() >= 220) fixture.helper.fail("sliced work did not complete in 220 ticks");
                } catch (RuntimeException | Error failure) {
                    close();
                    throw failure;
                }
            });
        }

        void succeed() {
            close();
            fixture.helper.succeed();
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            dispatcher.stop();
            fixture.close();
            fixture.level.setChunkForced(chunk.x, chunk.z, false);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final List<BlockPos> placed = new ArrayList<>();
        final GameTestHelper helper;
        final ServerLevel level;
        final Owner owner;
        final HostToken host;
        final BlockPos anchor;
        final LiveLineData data;
        final LiveLineData.PlayerLines owned;
        final LiveLineData.Line line;

        Fixture(GameTestHelper helper) {
            this(helper, helper.absolutePos(new BlockPos(3, 1, 3)).atY(130));
        }

        Fixture(GameTestHelper helper, BlockPos anchor) {
            this(helper, anchor, null);
        }

        Fixture(GameTestHelper helper, BlockPos anchor, ServerPlayer connected) {
            this.helper = helper;
            this.anchor = anchor;
            level = helper.getLevel();
            owner = connected == null ? new Owner(level) : null;
            var actor = connected == null ? owner : connected;
            FactoryControllerGameTests.place(level, anchor, actor);
            placed.add(anchor);
            helper.assertTrue(ControllerAccess.openLocal(actor, level, anchor), "fixture owns a real loaded host");
            var graph = ControllerAccess.activeGraph(actor);
            host = LiveLineNetwork.token(graph);
            data = graph.data();
            owned = graph.owner();
            line = owned.active();
        }

        BlockPos put(BlockPos pos, Block block) {
            level.setBlockAndUpdate(pos, block.defaultBlockState());
            placed.add(pos);
            return pos;
        }

        DagLineState bindRunningPair() {
            var source = put(anchor.above(10), Blocks.CHEST);
            var target = put(anchor.above(12), Blocks.BARREL);
            var graph = new DagLineState(new DagGraph(List.of(0, 1), List.of(edge(0, 0, 1, ITEM, NORTH, NORTH)),
                    List.of(port(0, ITEM, NORTH), port(1, ITEM, NORTH))),
                    Map.of(0, device(source, Blocks.CHEST), 1, device(target, Blocks.BARREL)));
            LiveLineService.replaceGraph(data, line, graph);
            line.running = line.desiredRunning = true;
            return graph;
        }

        private static DagLineState.Device device(BlockPos pos, Block block) {
            return new DagLineState.Device(pos, id(block), Direction.NORTH, Direction.NORTH);
        }

        Owner otherConnection() {
            var player = new Owner(level, owner.getGameProfile());
            helper.assertTrue(ControllerAccess.openLocal(player, level, anchor), "fresh connection may open the same owned host");
            helper.assertTrue(ControllerAccess.selectLine(player, line.id), "fresh connection can inspect the fixture line");
            return player;
        }

        static HostToken token(ServerPlayer player) { return LiveLineNetwork.token(ControllerAccess.activeGraph(player)); }

        Reply scan(WorkflowBlueprint blueprint) { return scan(owner, blueprint); }

        Reply scan(Owner player, WorkflowBlueprint blueprint) {
            return BlueprintScanService.scan(player, ScanRequest.forBlueprint(token(player), UUID.randomUUID(), line.id, blueprint));
        }

        CanvasEditNetwork.Result canvas(UUID revision, CanvasEditNetwork.Change edit) {
            return CanvasEditService.apply(owner, new CanvasEditNetwork.Request(host, UUID.randomUUID(), line.id, revision, edit));
        }

        Status confirm(Reply preview) {
            return BlueprintScanService.confirm(owner, new ConfirmRequest(host, UUID.randomUUID(), line.id, preview.token())).status();
        }

        @Override public void close() {
            // GameTest runs reuse SavedData; release this fixture's reservations at its fixed test coordinates.
            for (var line : owned.all()) line.installGraph(DagLineState.empty());
            for (var device : List.copyOf(owned.registrar.devices())) owned.registrar.remove(device.id());
            data.setDirty();
            for (var pos : placed.reversed()) {
                ITEMS.remove(pos);
                ENERGY_PORTS.remove(pos);
                FLUID_PORTS.remove(pos);
                level.removeBlock(pos, false);
            }
        }
    }
}
