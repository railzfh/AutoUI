package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaPort;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaSpec;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.NodeSpec;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class BlueprintScanGameTests {
    private record ItemPort(Direction face, ItemStackHandler handler) {}
    private static final Map<BlockPos, ItemPort> ITEMS = new HashMap<>();
    private static final Map<BlockPos, EnergyStorage> ENERGY = new HashMap<>();
    private static final Map<BlockPos, FluidTank> FLUID = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var port = ITEMS.get(pos);
            return port != null && side == port.face() ? port.handler() : null;
        }, Blocks.BEACON, Blocks.ENCHANTING_TABLE);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK,
                (level, pos, state, entity, side) -> side == null || side == Direction.NORTH ? ENERGY.get(pos) : null,
                Blocks.DROPPER, Blocks.DISPENSER);
        event.registerBlock(Capabilities.FluidHandler.BLOCK,
                (level, pos, state, entity, side) -> side == null || side == Direction.NORTH ? FLUID.get(pos) : null,
                Blocks.HOPPER, Blocks.TRAPPED_CHEST);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK,
                (level, pos, state, entity, side) -> side == null ? ENERGY.get(pos) : null, Blocks.BEACON);
    }

    @GameTest(template = "line_test")
    public static void blueprintIncludes64InThreeDimensionsButExcludes65AndDoesNotLoadChunks(GameTestHelper helper) {
        var anchor = new BlockPos(2_000_007, 100, 2_000_007);
        helper.getLevel().getChunk(anchor);
        try (var fixture = new Fixture(helper, anchor)) {
            var edge = fixture.put(anchor.above(64), Blocks.BARREL);
            fixture.put(anchor.above(65), Blocks.CHEST);
            var unloaded = anchor.east(32);
            helper.assertFalse(fixture.level.hasChunkAt(unloaded), "neighbor chunk starts unloaded inside the scan radius");
            var old = fixture.line.dag;
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL), node(1, Blocks.CHEST)));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "out-of-range chest cannot complete the preview");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), edge, "64 blocks is included");
            helper.assertValueEqual(preview.slots().getLast().missing(), MissingReason.COMPATIBLE_DEVICES_EXHAUSTED,
                    "65 blocks is excluded and the only compatible device is already claimed");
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
            var guestLine = fixture.data.editLines(guest.getUUID());
            guestLine.controllerPos = fixture.anchor;
            helper.assertValueEqual(BlueprintScanService.scan(guest, ScanRequest.forBlueprint(UUID.randomUUID(),
                    guestLine.active().id, itemBlueprint(node(0, Blocks.CHEST)))).status(), Status.CONTROLLER_REQUIRED,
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
            ENERGY.put(unsided, new EnergyStorage(8000, 8000, 8000, 4000));

            var preview = fixture.scan(new WorkflowBlueprint(2, "Protected", List.of(node(0, Blocks.CHEST)), List.of(),
                    List.of(new MediaSpec(MediaKind.ENERGY, media(16, Blocks.BEACON), null, 4096, null))));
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
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.CHEST), node(1, Blocks.CHEST)));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "a joined inventory cannot fill two logical device IDs");
            helper.assertTrue(preview.slots().getFirst().placement() != null && preview.slots().getLast().placement() == null,
                    "exactly one node has the double chest");

            var player = new Owner(fixture.level, fixture.owner.getGameProfile());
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
            var legacy = new ScanRequest(UUID.randomUUID(), fixture.line.id, """
                    {"schemaVersion":1,"nodes":[{"id":"a","kind":"SOURCE","x":0,"y":0}],"edges":[]}
                    """);
            var forged = new ScanRequest(UUID.randomUUID(), fixture.line.id, """
                    {"schemaVersion":2,"nodes":[{"id":0,"worldPos":[0,90,0]}],"edges":[]}
                    """);
            var result = BlueprintScanService.scan(fixture.owner, legacy);
            helper.assertValueEqual(result.status(), Status.LEGACY_VERSION, "legacy format has a distinct rejection");
            helper.assertTrue(result.token() == null, "legacy has no confirmation token");
            helper.assertValueEqual(BlueprintScanService.scan(fixture.otherConnection(), forged).status(),
                    Status.INVALID_REQUIREMENTS, "server parses the portable graph itself");
            helper.assertTrue(fixture.line.dag == original && fixture.line.running, "rejected input leaves the old line untouched");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void registeredBlueprintPacketCarriesTheMaximumGraph(GameTestHelper helper) {
        var nodes = new ArrayList<NodeSpec>();
        var edges = new ArrayList<Edge>();
        var filters = Collections.nCopies(DagGraph.MAX_ALLOW, "test:" + "a".repeat(123));
        for (int i = 0; i < DagGraph.MAX_NODES; i++) nodes.add(node(i, Blocks.BARREL));
        for (int i = 0; i < DagGraph.MAX_EDGES; i++) {
            edges.add(new Edge(i, i / 8, 8 + i % 8, filters, true, DagGraph.NO_RELAY));
        }
        var blueprint = new WorkflowBlueprint(2, "Largest graph", nodes, edges, List.of());
        var request = ScanRequest.forBlueprint(UUID.randomUUID(), "line-1", blueprint);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = ServerboundCustomPayloadPacket.STREAM_CODEC;
            codec.encode(buf, new ServerboundCustomPayloadPacket(request));
            helper.assertTrue(buf.readableBytes() > 32_767, "exercise the registered codec beyond the unknown-payload cap");
            helper.assertValueEqual(codec.decode(buf).payload(), request, "registered packet preserves the complete graph");
        } finally {
            buf.release();
        }
        helper.succeed();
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
    public static void blueprintConfirmRechecksDevicePermissionsAndEveryMediaPort(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var from = fixture.put(fixture.anchor.north(2), Blocks.DROPPER);
            var to = fixture.put(fixture.anchor.north(4), Blocks.DISPENSER);
            ENERGY.put(from, new EnergyStorage(8000, 0, 8000, 4000));
            ENERGY.put(to, new EnergyStorage(8000, 8000, 0));
            fixture.startMedia(MediaKind.ENERGY, from, to);
            var oldMedia = fixture.line.media.snapshot(0);
            var source = fixture.put(fixture.anchor.south(2), Blocks.HOPPER);
            var target = fixture.put(fixture.anchor.south(4), Blocks.TRAPPED_CHEST);
            FLUID.put(source, new FluidTank(1000));
            FLUID.put(target, new FluidTank(1000));
            var blueprint = new WorkflowBlueprint(2, "Replacement", List.of(node(0, Blocks.HOPPER)), List.of(),
                    List.of(new MediaSpec(MediaKind.FLUID, new MediaPort(0, null, Direction.NORTH),
                            media(16, Blocks.TRAPPED_CHEST), 1000, null)));

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "both ports are initially available");
            fixture.owner.denied = source;
            helper.assertValueEqual(fixture.confirm(preview), Status.DEVICE_CHANGED, "protection changed on a graph node");
            var other = fixture.otherConnection();
            var second = fixture.scan(other, blueprint);
            helper.assertValueEqual(second.status(), Status.READY, "both ports are visible in the other connection");
            FLUID.remove(target);
            fixture.level.invalidateCapabilities(target);
            helper.assertValueEqual(BlueprintScanService.confirm(other, new ConfirmRequest(UUID.randomUUID(), fixture.line.id,
                    second.token())).status(), Status.DEVICE_CHANGED, "same fluid block lost its chosen sided handler");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running, "neither failure updated graph or run intent");
            helper.assertValueEqual(fixture.line.media.snapshot(0), oldMedia, "old FE remains configured and running");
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
            var confirm = new ConfirmRequest(UUID.randomUUID(), fixture.line.id, preview.token());
            helper.assertValueEqual(BlueprintScanService.confirm(alternateConnection, confirm).status(), Status.STALE_PREVIEW,
                    "a token cannot be used from another session");
            original.edge(0).pending = new ItemStack(Items.IRON_INGOT, 3);
            fixture.owned.create();
            helper.assertValueEqual(fixture.confirm(preview), Status.STALE_LINE, "the expected line must still be active");
            fixture.owned.select(fixture.line.id);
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
            fixture.startEnergyPair();
            var oldMedia = fixture.line.media.snapshot(0);
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL)));
            helper.assertValueEqual(preview.status(), Status.READY, "clear transfer buffers permit a preview");
            old.edge(0).pending = new ItemStack(Items.IRON_INGOT, 5);
            helper.assertValueEqual(fixture.confirm(preview), Status.PENDING_ITEMS,
                    "confirmation rechecks items that became held after scanning");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.desiredRunning,
                    "old topology and run intent retained");
            helper.assertValueEqual(fixture.line.media.snapshot(0), oldMedia, "refused graph replacement left media unchanged");
            helper.assertValueEqual(old.edge(0).pending.getCount(), 5, "held items retained for recovery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsInPlaceMediaEditsAfterPreview(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var preview = fixture.scan(itemBlueprint(node(0, Blocks.BARREL)));
            helper.assertValueEqual(preview.status(), Status.READY, "preview tracks the original line");
            fixture.startEnergyPair();
            helper.assertValueEqual(fixture.confirm(preview), Status.STALE_PREVIEW, "media added after scan will not be overwritten");
            helper.assertTrue(fixture.line.dag == old && fixture.line.running && fixture.line.media.hasRunning(),
                    "the other edit and all existing run states survive");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmInstallsAnEmptyDagAndClearsOmittedBindings(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.bindRunningPair();
            fixture.startEnergyPair();

            var preview = fixture.scan(itemBlueprint());
            helper.assertValueEqual(preview.status(), Status.READY, "an empty DAG can be previewed");
            helper.assertTrue(preview.slots().isEmpty(), "an empty DAG needs no device placements");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "explicit confirmation installs the empty graph");
            helper.assertTrue(fixture.line.dag.graph.nodes().isEmpty() && fixture.line.dag.devices.isEmpty() && !fixture.line.running,
                    "the line has an empty graph and is paused");
            helper.assertFalse(fixture.line.media.snapshot(0).energy().configured() || fixture.line.media.hasResumeIntent(),
                    "the omitted media port bindings and their run intents are cleared");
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
            var graph = new DagGraph(List.of(0, 1), List.of(new Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY)));
            LiveLineService.replaceGraph(fixture.data, fixture.line, new DagLineState(graph, devices));
            fixture.line.autoResume = true;
            var scope = ControllerAccess.graph(fixture.owner, fixture.anchor);
            helper.assertTrue(LiveLineService.start(scope, fixture.data, fixture.line).runnable(),
                    "the graph starts with only the two active item faces");

            var exported = WorkflowBlueprint.fromSnapshot("One-way", LiveLineService.snapshot(fixture.owner, fixture.owned));
            var preview = fixture.scan(exported);
            helper.assertValueEqual(preview.status(), Status.READY, "unused sides without capabilities do not block matching");
            helper.assertValueEqual(preview.slots().getFirst().placement().faces(), Map.of(Port.ITEM_OUTPUT, Direction.NORTH),
                    "the source matches just its output");
            helper.assertValueEqual(preview.slots().getLast().placement().faces(), Map.of(Port.ITEM_INPUT, Direction.EAST),
                    "the target matches just its input");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "confirm accepts the same physical devices");
            var installed = fixture.line.dag;
            helper.assertValueEqual(installed.devices, devices, "world bindings and both unused configured faces survive");
            helper.assertValueEqual(installed.graph, graph, "the exported edge survives");
            helper.assertTrue(fixture.line.autoResume && !fixture.line.running && !fixture.line.desiredRunning,
                    "confirm pauses and clears item intent without clearing automatic resume settings");

            var session = fixture.otherConnection();
            var rescanned = fixture.scan(session, exported);
            helper.assertValueEqual(rescanned.status(), Status.READY, "the paused graph remains matchable");
            ITEMS.remove(source);
            fixture.level.invalidateCapabilities(source);
            var confirm = new ConfirmRequest(UUID.randomUUID(), fixture.line.id, rescanned.token());
            helper.assertValueEqual(BlueprintScanService.confirm(session, confirm).status(), Status.DEVICE_CHANGED,
                    "confirm rechecks the output face even when the block entity did not change");
            helper.assertTrue(fixture.line.dag == installed, "failed recheck keeps the installed graph");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void importedFurnaceUsesOnlyTheFaceRequiredByItsEdge(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.put(fixture.anchor.north(2), Blocks.FURNACE);
            fixture.put(fixture.anchor.south(2), Blocks.BLAST_FURNACE);
            var blueprint = new WorkflowBlueprint(2, "One-way furnaces",
                    List.of(new NodeSpec(0, id(Blocks.FURNACE), Direction.WEST, Direction.DOWN),
                            new NodeSpec(1, id(Blocks.BLAST_FURNACE), Direction.UP, Direction.EAST)),
                    List.of(new Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY)), List.of());
            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "active furnace sides are compatible");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "confirmed bindings installed");
            var state = LiveLineService.snapshot(fixture.owner, fixture.owned);
            helper.assertTrue(!state.running() && state.runnable(), "unused sides must not block actual furnace ports");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintDefaultsUnusedFurnaceSidesWithoutMatchingThem(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var source = fixture.put(fixture.anchor.north(2), Blocks.FURNACE);
            var target = fixture.put(fixture.anchor.south(2), Blocks.BLAST_FURNACE);
            var blueprint = new WorkflowBlueprint(2, "Furnace ports",
                    List.of(node(0, Blocks.FURNACE), node(1, Blocks.BLAST_FURNACE)),
                    List.of(new Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY)), List.of());

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "both used furnace ports can be found by default");
            helper.assertValueEqual(preview.slots().getFirst().placement().faces(), Map.of(Port.ITEM_OUTPUT, Direction.DOWN),
                    "the source matches only its isolated result slot");
            helper.assertValueEqual(preview.slots().getLast().placement().faces(), Map.of(Port.ITEM_INPUT, Direction.UP),
                    "the target matches only its isolated recipe input slot");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "confirm rechecks the used furnace faces");
            helper.assertValueEqual(fixture.line.dag.devices, Map.of(
                    0, new DagLineState.Device(source, id(Blocks.FURNACE), Direction.UP, Direction.DOWN),
                    1, new DagLineState.Device(target, id(Blocks.BLAST_FURNACE), Direction.UP, Direction.DOWN)),
                    "unspecified unused sides keep canonical furnace defaults");
            var state = LiveLineService.snapshot(fixture.owner, fixture.owned);
            helper.assertTrue(!state.running() && state.runnable(), "both isolated furnace ports are usable after paused import");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmInstallsBranchedRelayGraphAndAllChannelsStayPausedAfterReload(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.bindRunningPair();
            var input = fixture.put(fixture.anchor.west(2), Blocks.HOPPER);
            var furnace = fixture.put(fixture.anchor.east(2), Blocks.FURNACE);
            var output = fixture.put(fixture.anchor.east(4), Blocks.BARREL);
            var relay = fixture.put(fixture.anchor.above(2), StockRelay.BLOCK.get());
            var fromFe = fixture.put(fixture.anchor.north(2), Blocks.DROPPER);
            var toFe = fixture.put(fixture.anchor.north(4), Blocks.DISPENSER);
            var toFluid = fixture.put(fixture.anchor.south(4), Blocks.TRAPPED_CHEST);
            ENERGY.put(fromFe, new EnergyStorage(10_000, 0, 10_000, 8000));
            ENERGY.put(toFe, new EnergyStorage(10_000, 10_000, 0));
            var filled = new FluidTank(4000);
            filled.setFluid(new FluidStack(WATER, 4000));
            FLUID.put(input, filled);
            FLUID.put(toFluid, new FluidTank(4000));
            var oldFe = fixture.put(fixture.anchor.above(7), Blocks.DROPPER);
            var oldFluid = fixture.put(fixture.anchor.above(6), Blocks.HOPPER);
            ENERGY.put(oldFe, new EnergyStorage(10_000, 0, 10_000, 8000));
            FLUID.put(oldFluid, filled);
            fixture.startMedia(MediaKind.ENERGY, oldFe, toFe);
            fixture.startMedia(MediaKind.FLUID, oldFluid, toFluid);
            fixture.line.autoResume = true;
            var edges = List.of(new Edge(1, 0, 2, List.of("minecraft:iron_ore"), false, 5),
                    new Edge(3, 0, 3, List.of(), true, DagGraph.NO_RELAY),
                    new Edge(5, 2, 3, List.of(), true, DagGraph.NO_RELAY));
            var blueprint = new WorkflowBlueprint(2, "Branch",
                    List.of(node(0, Blocks.HOPPER), new NodeSpec(2, id(Blocks.FURNACE), Direction.UP, Direction.DOWN),
                            node(3, Blocks.BARREL), node(5, StockRelay.BLOCK.get())), edges,
                    List.of(new MediaSpec(MediaKind.ENERGY, media(16, Blocks.DROPPER), media(17, Blocks.DISPENSER), 1976, null),
                            new MediaSpec(MediaKind.FLUID, new MediaPort(0, null, Direction.NORTH),
                                    media(18, Blocks.TRAPPED_CHEST), 385, new FluidFilter("minecraft:water"))));

            var preview = fixture.scan(blueprint);
            helper.assertValueEqual(preview.status(), Status.READY, "branch with independent item, relay, FE and fluid faces can bind");
            helper.assertValueEqual(preview.slots().size(), 7, "item node and fluid source share one physical device");
            helper.assertTrue(fixture.line.running && fixture.line.media.hasRunning() && fixture.line.dag == old,
                    "read-only preview did not alter active transport");
            helper.assertValueEqual(fixture.confirm(preview), Status.APPLIED, "explicit confirm binds the plan");
            helper.assertValueEqual(fixture.line.dag.graph, blueprint.graph(), "edge IDs, filters, enabled flags and relay survive import");
            helper.assertValueEqual(fixture.line.dag.devices.get(0).pos(), input, "new physical input is installed");
            helper.assertValueEqual(fixture.line.dag.devices.get(2).pos(), furnace, "furnace faces coexist with other devices");
            helper.assertValueEqual(fixture.line.dag.devices.get(3).pos(), output, "new item output is installed");
            helper.assertValueEqual(fixture.line.dag.devices.get(5).pos(), relay, "relay is installed as an edge gate");
            var media = fixture.line.media.snapshot(0);
            helper.assertValueEqual(pos(media.energy().source().endpoint()), fromFe, "new FE source is installed");
            helper.assertValueEqual(pos(media.fluid().source().endpoint()), input, "new fluid source shares the hopper");
            helper.assertValueEqual(media.energy().budget(), 1976, "FE budget is imported");
            helper.assertValueEqual(media.fluid().budget(), 385, "fluid budget is imported");
            helper.assertValueEqual(media.fluid().filter(), new FluidFilter("minecraft:water"), "fluid filter is imported");
            helper.assertTrue(fixture.line.autoResume && !fixture.line.running && !fixture.line.desiredRunning
                    && !fixture.line.media.hasRunning() && !fixture.line.media.hasResumeIntent(),
                    "all run states and intents are cleared while keeping the opt-in setting");
            var exported = WorkflowBlueprint.fromSnapshot("Round trip", LiveLineService.snapshot(fixture.owner, fixture.owned));
            var decoded = WorkflowBlueprint.decode(exported.toCompactJson());
            helper.assertTrue(decoded.isSuccess(), "the actual line can be exported back to portable v2 JSON");
            helper.assertValueEqual(decoded.blueprint().graph(), blueprint.graph(), "re-export keeps original routing semantics");
            var exportedEnergy = decoded.blueprint().media().getFirst();
            var exportedFluid = decoded.blueprint().media().getLast();
            helper.assertValueEqual(exportedEnergy.source().block(), id(Blocks.DROPPER), "re-export keeps the FE device hint");
            helper.assertValueEqual(exportedEnergy.target().side(), Direction.NORTH, "re-export keeps the FE face");
            helper.assertValueEqual(exportedFluid.source().device(), 0, "re-export keeps the shared fluid and item device");
            helper.assertValueEqual(exportedFluid.filter(), new FluidFilter("minecraft:water"), "re-export keeps the fluid rule");
            ((Container) fixture.level.getBlockEntity(input)).setItem(0, new ItemStack(Items.IRON_INGOT, 16));

            var registries = fixture.level.registryAccess();
            var reloaded = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            var storage = fixture.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            try {
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of());
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of(fixture.owner));
                var line = reloaded.find(fixture.owner.getUUID());
                helper.assertValueEqual(line.dag.graph, blueprint.graph(), "graph survived reload");
                helper.assertFalse(line.running || line.media.hasRunning(), "no offline or online auto-resume after reload");
                helper.assertValueEqual(((Container) fixture.level.getBlockEntity(input)).getItem(0).getCount(), 16, "no items transferred");
                helper.assertValueEqual(ENERGY.get(toFe).getEnergyStored(), 0, "no FE transferred");
                helper.assertValueEqual(FLUID.get(toFluid).getFluidAmount(), 0, "no fluid transferred");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
            }
            helper.succeed();
        }
    }

    private static WorkflowBlueprint itemBlueprint(NodeSpec... nodes) {
        return new WorkflowBlueprint(2, "Items", List.of(nodes), List.of(), List.of());
    }

    private static ResourceLocation id(Block block) { return BuiltInRegistries.BLOCK.getKey(block); }

    private static NodeSpec node(int id, Block block) { return new NodeSpec(id, id(block), null, null); }

    private static MediaPort media(int id, Block block) { return new MediaPort(id, id(block), Direction.NORTH); }

    private static BlockPos pos(dev.autoui.logistics.media.MediaLinkSpec.Endpoint endpoint) {
        return new BlockPos(endpoint.x(), endpoint.y(), endpoint.z());
    }

    private static final class Owner extends ServerPlayer {
        private BlockPos denied;
        private BlockHitResult aimed;

        Owner(ServerLevel level) { this(level, new GameProfile(UUID.randomUUID(), "blueprint-fixture")); }

        Owner(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }

        @Override protected int getPermissionLevel() { return 0; }
        @Override public void displayClientMessage(Component message, boolean overlay) {}
        @Override public HitResult pick(double distance, float partialTick, boolean fluids) { return aimed; }
        @Override public boolean mayInteract(Level level, BlockPos pos) {
            return !pos.equals(denied) && super.mayInteract(level, pos);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final List<BlockPos> placed = new ArrayList<>();
        final GameTestHelper helper;
        final ServerLevel level;
        final Owner owner;
        final BlockPos anchor;
        final LiveLineData data;
        final LiveLineData.PlayerLines owned;
        final LiveLineData.Line line;

        Fixture(GameTestHelper helper) {
            this(helper, helper.absolutePos(new BlockPos(3, 1, 3)).atY(130));
        }

        Fixture(GameTestHelper helper, BlockPos anchor) {
            this.helper = helper;
            this.anchor = anchor;
            level = helper.getLevel();
            owner = new Owner(level);
            var block = FactoryController.BLOCK.get();
            put(anchor, block);
            var state = level.getBlockState(anchor);
            block.setPlacedBy(level, anchor, state, owner, new ItemStack(block));
            state.useWithoutItem(level, owner, new BlockHitResult(Vec3.atCenterOf(anchor), Direction.NORTH, anchor, false));
            data = LiveLineData.get(level);
            owned = data.findLines(owner.getUUID());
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
            var graph = new DagLineState(new DagGraph(List.of(0, 1), List.of(new Edge(0, 0, 1, List.of(), true, -1))),
                    Map.of(0, device(source, Blocks.CHEST), 1, device(target, Blocks.BARREL)));
            LiveLineService.replaceGraph(data, line, graph);
            line.running = line.desiredRunning = true;
            return graph;
        }

        private static DagLineState.Device device(BlockPos pos, Block block) {
            return new DagLineState.Device(pos, id(block), Direction.NORTH, Direction.NORTH);
        }

        Owner otherConnection() { return new Owner(level, owner.getGameProfile()); }

        Reply scan(WorkflowBlueprint blueprint) { return scan(owner, blueprint); }

        Reply scan(Owner player, WorkflowBlueprint blueprint) {
            return BlueprintScanService.scan(player, ScanRequest.forBlueprint(UUID.randomUUID(), line.id, blueprint));
        }

        Status confirm(Reply preview) {
            return BlueprintScanService.confirm(owner, new ConfirmRequest(UUID.randomUUID(), line.id, preview.token())).status();
        }

        void startEnergyPair() {
            var from = put(anchor.north(2), Blocks.DROPPER);
            var to = put(anchor.north(4), Blocks.DISPENSER);
            ENERGY.put(from, new EnergyStorage(8000, 0, 8000, 4000));
            ENERGY.put(to, new EnergyStorage(8000, 8000, 0));
            startMedia(MediaKind.ENERGY, from, to);
        }

        void startMedia(MediaKind kind, BlockPos from, BlockPos to) {
            owner.aimed = new BlockHitResult(Vec3.atCenterOf(from), Direction.NORTH, from, false);
            media(kind, MediaAction.BIND_SOURCE);
            owner.aimed = new BlockHitResult(Vec3.atCenterOf(to), Direction.NORTH, to, false);
            media(kind, MediaAction.BIND_TARGET);
            media(kind, MediaAction.START);
        }

        private void media(MediaKind kind, MediaAction action) {
            helper.assertValueEqual(MediaLinkService.apply(owner, new MediaRequest(kind, action, line.id)),
                    MediaLinkService.Edit.UPDATED, "old media " + action);
        }

        @Override public void close() {
            for (var pos : placed.reversed()) {
                ITEMS.remove(pos);
                ENERGY.remove(pos);
                FLUID.remove(pos);
                level.removeBlock(pos, false);
            }
        }
    }
}
