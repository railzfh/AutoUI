package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;
import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryControllerGameTests {
    private static final BlockPos ANCHOR = new BlockPos(3, 1, 3);
    private static final ResourceLocation CONTROLLER = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "factory_controller");
    private static final Map<BlockPos, Ports> PORTS = new HashMap<>();

    private record Ports(EnergyStorage energy, FluidTank fluid, boolean exposeNorth) {
        Ports(EnergyStorage energy, FluidTank fluid) { this(energy, fluid, true); }
        boolean exposes(Direction side) { return side == null || exposeNorth && side == Direction.NORTH; }
    }

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            return ports != null && ports.exposes(side) ? ports.energy() : null;
        }, Blocks.CHEST);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            return ports != null && ports.exposes(side) ? ports.fluid() : null;
        }, Blocks.CHEST);
    }

    @GameTest(template = "line_test")
    public static void survivalActivationEnablesRealTransferAtTheAreaBoundary(GameTestHelper helper) {
        var level = helper.getLevel();
        var player = new Owner(level);
        var anchor = helper.absolutePos(ANCHOR);
        var source = helper.absolutePos(ANCHOR.west());
        var edge = anchor.above(64);
        var outside = edge.above();
        helper.assertFalse(LiveLineService.allowed(player), "a permission-zero player needs a controller");
        var controller = controller(helper);
        try {
            helper.setBlock(ANCHOR.west(), Blocks.CHEST);
            level.setBlockAndUpdate(edge, Blocks.CHEST.defaultBlockState());
            level.setBlockAndUpdate(outside, Blocks.CHEST.defaultBlockState());
            place(level, anchor, controller, player);
            click(player, anchor);
            helper.assertTrue(LiveLineService.allowed(player), "survival permission was unlocked by right-click");

            var data = LiveLineData.get(level);
            var line = data.find(player.getUUID());
            helper.assertValueEqual(bind(player, data, line, Action.BIND_SOURCE, source), "source_bound", "in-area input");
            helper.assertValueEqual(bind(player, data, line, Action.BIND_TARGET, outside), "controller_range", "65 blocks is outside");
            helper.assertValueEqual(bind(player, data, line, Action.BIND_TARGET, edge), "target_bound", "64 blocks is included");
            chest(level, source).setItem(0, new ItemStack(Items.IRON_INGOT, 12));
            helper.assertTrue(LiveLineService.start(line), "configured line can start");
            FactoryScheduler.runInterval(level.getServer(), List.of(player));
            helper.assertValueEqual(chest(level, edge).getItem(0).getCount(), 8, "real chest received one bounded turn");
            helper.assertValueEqual(chest(level, source).getItem(0).getCount(), 4, "input lost only what was delivered");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
            level.removeBlock(edge, false);
            level.removeBlock(outside, false);
        }
    }

    @GameTest(template = "line_test")
    public static void foreignPlayersCannotClaimAnOwnedController(GameTestHelper helper) {
        var level = helper.getLevel();
        var owner = new Owner(level);
        var guest = new Owner(level);
        var anchor = helper.absolutePos(ANCHOR);
        var block = controller(helper);
        level.setBlockAndUpdate(anchor, block.defaultBlockState());
        try {
            guest.spectator = true;
            click(guest, anchor);
            helper.assertFalse(level.getBlockEntity(anchor).saveWithoutMetadata(level.registryAccess()).hasUUID("owner"),
                    "spectators cannot claim an unowned controller");
            click(owner, anchor);
            var state = level.getBlockState(anchor);
            var loaded = BlockEntity.loadStatic(anchor, state, level.getBlockEntity(anchor).saveWithFullMetadata(level.registryAccess()),
                    level.registryAccess());
            helper.assertValueEqual(loaded.saveWithoutMetadata(level.registryAccess()).getUUID("owner"), owner.getUUID(),
                    "claimed ownership survives a block entity reload");
            guest.spectator = false;
            click(guest, anchor);
            helper.assertFalse(LiveLineService.allowed(guest), "someone else's controller cannot unlock survival access");
            helper.assertValueEqual(guest.message, Component.translatable("autoui.controller.not_owner"), "ownership feedback");
            helper.assertTrue(LiveLineService.allowed(owner), "the original owner can activate it");
            guest.permission = 2;
            click(guest, anchor);
            helper.assertTrue(LiveLineService.allowed(guest), "an OP keeps direct access");
            helper.assertValueEqual(ControllerLifecycle.toggleAutoResume(guest, LiveLineData.get(level), "line-1"),
                    "controller_required", "an OP cannot resume through another owner's controller");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void removingControllerImmediatelyStopsEveryLineAndRelay(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.configure();
            fixture.enableResume(first);
            fixture.start(first);
            var relay = fixture.anchor.east();
            fixture.level.setBlockAndUpdate(relay, StockRelay.BLOCK.get().defaultBlockState());
            chest(fixture.level, fixture.target).setItem(0, new ItemStack(Items.IRON_INGOT));
            first.relayThreshold = 1;
            helper.assertTrue(StockRelay.toggleArmed(fixture.level, fixture.owner, relay, fixture.data), "relay armed");
            helper.assertTrue(LiveLineService.relayReading(fixture.level, first, fixture.owner.getUUID()).powered(), "relay asserts signal");
            fixture.owned.create();
            var second = fixture.configure();
            fixture.start(second);

            fixture.level.removeBlock(fixture.anchor, false);
            helper.assertTrue(fixture.owned.controllerPos == null, "anchor pointer cleared synchronously");
            helper.assertFalse(first.running || first.media.hasRunning() || second.running || second.media.hasRunning(),
                    "item and media stopped on every line, including the nonselected one");
            helper.assertFalse(first.desiredRunning || first.media.hasResumeIntent(), "removal cancels recorded intent");
            helper.assertTrue(first.relay == null && fixture.level.getBestNeighborSignal(relay.above()) == 0, "relay released");
            place(fixture.level, fixture.anchor, controller(helper), fixture.owner);
            click(fixture.owner, fixture.anchor);
            FactoryScheduler.runInterval(fixture.level.getServer(), List.of());
            fixture.assertStock(32, 0);
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void onlyOptedInRunningPartsSurviveLeavingAndReload(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var running = fixture.configure();
            fixture.enableResume(running);
            fixture.start(running);
            fixture.media(running, FLUID, MediaAction.STOP);

            fixture.owned.create();
            var paused = fixture.configure();
            fixture.enableResume(paused);
            fixture.start(paused);
            paused.stop();
            fixture.media(paused, ENERGY, MediaAction.STOP);
            fixture.media(paused, FLUID, MediaAction.STOP);

            fixture.owned.create();
            var ordinary = fixture.configure();
            fixture.start(ordinary);
            var registries = fixture.level.registryAccess();
            var saved = fixture.data.save(new CompoundTag(), registries);

            var server = fixture.level.getServer();
            var traveler = new Owner(server.getLevel(Level.NETHER), fixture.owner.getGameProfile());
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerChangedDimensionEvent(traveler, fixture.level.dimension(), Level.NETHER));
            helper.assertTrue(running.running && running.media.hasRunning(), "opted-in parts keep running in the original dimension");
            helper.assertFalse(ordinary.running || ordinary.media.hasRunning(), "unopted parts stop on dimension change");
            FactoryScheduler.runInterval(server, List.of(traveler));
            fixture.assertStock(24, 4096);

            var reloaded = LiveLineData.load(saved, registries);
            var storage = fixture.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            try {
                var restored = reloaded.findLines(fixture.owner.getUUID());
                helper.assertValueEqual(restored.controllerPos, fixture.anchor, "player's dimension anchor persisted");
                helper.assertFalse(restored.byId(running.id).running, "loading NBT does not itself start transport");
                var controller = fixture.level.getBlockEntity(fixture.anchor);
                var controllerTag = controller.saveWithFullMetadata(registries);
                fixture.level.removeBlockEntity(fixture.anchor);
                FactoryScheduler.runInterval(server, List.of());
                fixture.assertStock(24, 4096);
                var restoredController = BlockEntity.loadStatic(fixture.anchor, fixture.level.getBlockState(fixture.anchor),
                        controllerTag, registries);
                fixture.level.setBlockEntity(restoredController);
                restoredController.onLoad();
                FactoryScheduler.runInterval(server, List.of());
                fixture.assertStock(16, 8192);
                helper.assertTrue(restored.byId(running.id).autoResume && restored.byId(running.id).running, "valid offline line resumes");
                helper.assertFalse(restored.byId(paused.id).running || restored.byId(paused.id).media.hasRunning(),
                        "manual pause survives reload even with auto-resume on");
                helper.assertFalse(restored.byId(ordinary.id).autoResume || restored.byId(ordinary.id).running
                        || restored.byId(ordinary.id).media.hasRunning(), "non-opt-in line reloads paused");
                helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 0, "manually paused fluid stays paused independently");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offlineProbesNeverTouchLockedOrUnopenedInventories(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.configure();
            fixture.enableResume(line);
            fixture.start(line);
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(fixture.owner));
            var server = fixture.level.getServer();
            var target = chest(fixture.level, fixture.target);
            var registries = fixture.level.registryAccess();
            var unlocked = target.saveWithoutMetadata(registries);
            var locked = unlocked.copy();
            locked.putString("Lock", "key required");
            target.loadWithComponents(locked, registries);

            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 0);
            helper.assertValueEqual(line.devices.target(), Availability.INACCESSIBLE, "no offline key bypass for items");
            helper.assertValueEqual(line.media.snapshot(0).energy().target().availability(), Availability.INACCESSIBLE,
                    "no offline key bypass for media");
            target.loadWithComponents(unlocked, registries);
            target.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 1);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 0);
            helper.assertValueEqual(target.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "loot table remains unopened");
            target.loadWithComponents(unlocked, registries);

            var far = new BlockPos(28_000_000, fixture.source.getY(), 28_000_000);
            var scope = ControllerAccess.world(fixture.level, fixture.owner.getUUID(), fixture.anchor);
            helper.assertFalse(fixture.level.hasChunkAt(far), "far endpoint starts unloaded");
            helper.assertValueEqual(UniversalDeviceAdapter.probeContainer(scope, far, Direction.NORTH).status(),
                    Availability.UNLOADED, "offline probe refuses unloaded endpoint");
            var missing = ControllerAccess.world(fixture.level, fixture.owner.getUUID(), far);
            helper.assertFalse(UniversalDeviceAdapter.probeContainer(missing, fixture.source, Direction.NORTH).isAvailable(),
                    "an unloaded anchor gives no world access");
            helper.assertFalse(fixture.level.hasChunkAt(far), "neither probe loaded the chunk");
            PORTS.put(fixture.source, new Ports(fixture.from.energy(), fixture.from.fluid(), false));
            var closed = MediaCapabilityAdapter.probeEnergy(scope, fixture.source, Direction.NORTH);
            helper.assertValueEqual(closed.status(), Availability.INACCESSIBLE, "all faces disabled is not an unsided fallback");

            fixture.level.removeBlockEntity(fixture.anchor);
            fixture.level.removeBlock(fixture.anchor, false);
            helper.assertTrue(fixture.owned.controllerPos == null && !line.desiredRunning && !line.media.hasResumeIntent(),
                    "removal must cancel the position's saved intent even if the block entity is already gone");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 0);
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void controllerFieldsAndCommandsRoundTripWithV16(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.configure();
            helper.assertValueEqual(ControllerLifecycle.toggleAutoResume(fixture.owner, fixture.data, "line-99"),
                    "line_changed", "stale line rejected");
            helper.assertValueEqual(ControllerLifecycle.toggleAutoResume(fixture.owner, fixture.data, null),
                    "line_changed", "missing expected line rejected");
            helper.assertFalse(line.autoResume, "stale and absent IDs cannot toggle the active setting");
            fixture.enableResume(line);
            var snap = line.snapshot(0, null, RouteEdit.NONE, ControlEdit.NONE, fixture.owned.selection(),
                    List.of(), fixture.anchor, true);
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level.registryAccess());
            try {
                var snapshot = LiveLineNetwork.Snapshot.CODEC;
                snapshot.encode(buf, snap);
                helper.assertValueEqual(snapshot.decode(buf), snap, "controller position, availability and setting roundtrip");
                buf.clear();
                var empty = LiveLineNetwork.Snapshot.empty(LiveLineNetwork.Status.CONTROLLER_REQUIRED);
                snapshot.encode(buf, empty);
                helper.assertValueEqual(snapshot.decode(buf), empty, "absent controller position roundtrip");
                buf.clear();
                var request = new LiveLineNetwork.Request(Action.TOGGLE_AUTO_RESUME, line.id);
                LiveLineNetwork.Request.CODEC.encode(buf, request);
                helper.assertValueEqual(LiveLineNetwork.Request.CODEC.decode(buf), request, "expected line ID and action roundtrip");
                buf.clear();
                var open = new LiveLineNetwork.OpenConsolePayload();
                LiveLineNetwork.OpenConsolePayload.CODEC.encode(buf, open);
                helper.assertValueEqual(LiveLineNetwork.OpenConsolePayload.CODEC.decode(buf), open, "console open roundtrip");
                helper.assertValueEqual(buf.readableBytes(), 0, "payload is consumed exactly");
            } finally {
                buf.release();
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offlineItemTurnProfilesOnlyTheDispatchedLineAndDropsTimingOnUnbindAndDelete(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.configure();
            fixture.enableResume(line);
            helper.assertTrue(LiveLineService.start(line), "start the item route only");
            fixture.owned.create();
            var selected = fixture.owned.active();
            var guest = new Owner(fixture.level);
            var guestLine = fixture.data.edit(guest.getUUID());
            helper.assertValueEqual(guestLine.id, line.id, "owners can have the same line ID");

            var server = fixture.level.getServer();
            var now = fixture.level.getGameTime();
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(24, 0);
            var sampled = line.snapshot(now).timing();
            helper.assertValueEqual(sampled.samples(), 1L, "only one actual item dispatch was sampled");
            helper.assertTrue(sampled.avgMicros() > 0, "time was measured around real item transfer");
            helper.assertValueEqual(selected.snapshot(now).timing().samples(), 0L, "the selected but idle line was not sampled");
            helper.assertValueEqual(guestLine.snapshot(now).timing().samples(), 0L, "another owner's line-1 was not sampled");

            var snapshot = selected.snapshot(now, null, RouteEdit.NONE, ControlEdit.NONE, fixture.owned.selection(),
                    fixture.owned.overview(now));
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level.registryAccess());
            try {
                LiveLineNetwork.Snapshot.CODEC.encode(buf, snapshot);
                var decoded = LiveLineNetwork.Snapshot.CODEC.decode(buf);
                helper.assertValueEqual(decoded.timing().samples(), 0L, "selected timing preserved as unmeasured");
                helper.assertValueEqual(decoded.overview().getFirst().timing(), sampled, "background timing carried on its own row");
                helper.assertValueEqual(buf.readableBytes(), 0, "v16 payload consumed exactly");
            } finally {
                buf.release();
            }

            var registries = fixture.level.registryAccess();
            var saved = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            helper.assertValueEqual(saved.find(fixture.owner.getUUID(), line.id).snapshot(now).timing().samples(), 0L,
                    "saved resume intent does not persist the samples");

            LiveLineService.selectLine(fixture.data, fixture.owned, line.id);
            helper.assertValueEqual(line.snapshot(now).timing(), sampled, "selection does not reset timing");
            helper.assertValueEqual(LiveLineService.changeRoute(fixture.owner, fixture.data, line, LiveLineNetwork.Route.DISCONNECTED),
                    RouteEdit.APPLIED, "unbind the item route");
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 0L, "route unbind immediately drops the timing");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(24, 0);

            helper.assertValueEqual(LiveLineService.changeRoute(fixture.owner, fixture.data, line, LiveLineNetwork.Route.DIRECT),
                    RouteEdit.APPLIED, "reconnect the route");
            LiveLineService.start(line);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(16, 0);
            line.stop();
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 1L, "reconnect starts fresh; manual stop preserves timing");
            helper.assertValueEqual(LiveLineService.manageLine(fixture.owner, fixture.data, Action.DELETE_LINE),
                    "line_deleted", "delete the paused line");
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 0L, "deletion releases even a retained line reference");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offlineEnergyAndFluidAreSampledAndUnbindingEitherDropsTheOldWindow(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.configure();
            fixture.enableResume(line);
            var server = fixture.level.getServer();
            var now = fixture.level.getGameTime();
            fixture.media(line, ENERGY, MediaAction.START);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 4096);
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 1L, "actual FE-only turn is sampled");

            fixture.media(line, FLUID, MediaAction.START);
            fixture.owned.create();
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 8192);
            helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 1000, "the nonselected fluid link actually transferred");
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 3L, "FE and fluid each add one sample to the same line");
            helper.assertValueEqual(fixture.owned.active().snapshot(now).timing().samples(), 0L, "the selected line is untouched");

            LiveLineService.selectLine(fixture.data, fixture.owned, line.id);
            fixture.media(line, ENERGY, MediaAction.CLEAR);
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 0L, "unbinding FE invalidates the old combined window");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 8192);
            helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 2000, "fluid continues without FE");
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 1L, "fluid alone creates a fresh sample");

            fixture.media(line, FLUID, MediaAction.CLEAR);
            MediaLinkService.inspectPaused(ControllerAccess.player(fixture.level, fixture.owner), line.media);
            FactoryScheduler.runInterval(server, List.of());
            helper.assertValueEqual(line.snapshot(now).timing().samples(), 0L, "neither observation nor cleared ports creates a sample");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void worldUnloadDiscardsOnlyItsSamplesAndServerStopDiscardsTheRest(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.configure();
            fixture.enableResume(original);
            LiveLineService.start(original);
            var server = fixture.level.getServer();
            var nether = server.getLevel(Level.NETHER);
            var traveler = new Owner(nether, fixture.owner.getGameProfile());
            traveler.permission = 2;
            var visiting = LiveLineData.get(nether).edit(traveler.getUUID());
            var unloaded = new BlockPos(28_000_000, 64, 28_000_000);
            visiting.source = new Endpoint(unloaded, Direction.UP);
            visiting.target = new Endpoint(unloaded.east(), Direction.UP);
            LiveLineService.start(visiting);
            try {
                FactoryScheduler.runInterval(server, List.of(traveler));
                helper.assertValueEqual(original.snapshot(0).timing().samples(), 1L, "online in the Nether did not stop the old anchor");
                helper.assertValueEqual(visiting.snapshot(0).timing().samples(), 1L, "unavailable devices still cost a real scheduling turn");
                FactoryScheduler.onLevelUnload(new LevelEvent.Unload(nether));
                helper.assertValueEqual(visiting.snapshot(0).timing().samples(), 0L, "unload clears only the departing dimension");
                helper.assertValueEqual(original.snapshot(0).timing().samples(), 1L, "the other dimension retains its own sample");
                FactoryScheduler.onServerStopped(new ServerStoppedEvent(server));
                helper.assertValueEqual(original.snapshot(0).timing().samples(), 0L, "shutdown drops all remaining timing");
            } finally {
                visiting.stop();
            }
            helper.succeed();
        }
    }

    private static Block controller(GameTestHelper helper) {
        var block = BuiltInRegistries.BLOCK.getOptional(CONTROLLER).orElse(null);
        helper.assertTrue(block != null, "factory controller block is not registered");
        return block;
    }

    private static void place(ServerLevel level, BlockPos pos, Block block, Owner owner) {
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, owner, new ItemStack(block));
    }

    private static void click(Owner player, BlockPos pos) {
        var level = player.serverLevel();
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.NORTH, pos, false);
        level.getBlockState(pos).useWithoutItem(level, player, hit);
    }

    private static String bind(Owner owner, LiveLineData data, LiveLineData.Line line, Action action, BlockPos pos) {
        return LiveLineService.bindEndpoint(owner, data, line, action, new Endpoint(pos, Direction.NORTH));
    }

    private static ChestBlockEntity chest(ServerLevel level, BlockPos pos) {
        return (ChestBlockEntity) level.getBlockEntity(pos);
    }

    private static final class Owner extends ServerPlayer {
        Component message;
        BlockHitResult aimed;
        int permission;
        boolean spectator;

        Owner(ServerLevel level) {
            this(level, new GameProfile(UUID.randomUUID(), "controller-fixture"));
        }

        Owner(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }

        @Override protected int getPermissionLevel() { return permission; }
        @Override public boolean isSpectator() { return spectator; }
        @Override public void displayClientMessage(Component message, boolean overlay) { this.message = message; }
        @Override public HitResult pick(double distance, float partialTick, boolean fluids) { return aimed; }
    }

    private static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final ServerLevel level;
        final Owner owner;
        final BlockPos anchor, source, target;
        final LiveLineData data;
        final LiveLineData.PlayerLines owned;
        final Ports from = new Ports(new EnergyStorage(20000, 20000, 20000, 18000), new FluidTank(4000));
        final Ports to = new Ports(new EnergyStorage(20000), new FluidTank(4000));

        Fixture(GameTestHelper helper) {
            this.helper = helper;
            level = helper.getLevel();
            owner = new Owner(level);
            anchor = helper.absolutePos(ANCHOR);
            source = anchor.west();
            target = anchor.east(2);
            var controller = controller(helper);
            place(level, anchor, controller, owner);
            click(owner, anchor);
            level.setBlockAndUpdate(source, Blocks.CHEST.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.CHEST.defaultBlockState());
            chest(level, source).setItem(0, new ItemStack(Items.IRON_INGOT, 32));
            from.fluid().setFluid(new FluidStack(WATER, 4000));
            PORTS.put(source, from);
            PORTS.put(target, to);
            data = LiveLineData.get(level);
            owned = data.findLines(owner.getUUID());
        }

        LiveLineData.Line configure() {
            var line = owned.active();
            helper.assertValueEqual(bind(owner, data, line, Action.BIND_SOURCE, source), "source_bound", "fixture item source");
            helper.assertValueEqual(bind(owner, data, line, Action.BIND_TARGET, target), "target_bound", "fixture item target");
            for (var kind : List.of(ENERGY, FLUID)) {
                owner.aimed = new BlockHitResult(Vec3.atCenterOf(source), Direction.NORTH, source, false);
                media(line, kind, MediaAction.BIND_SOURCE);
                owner.aimed = new BlockHitResult(Vec3.atCenterOf(target), Direction.NORTH, target, false);
                media(line, kind, MediaAction.BIND_TARGET);
            }
            return line;
        }

        void enableResume(LiveLineData.Line line) {
            helper.assertTrue(ControllerLifecycle.toggleAutoResume(owner, data, line.id) == null && line.autoResume,
                    "valid controller and current line can enable resume");
        }

        void start(LiveLineData.Line line) {
            helper.assertTrue(LiveLineService.start(line), "configured fixture starts");
            media(line, ENERGY, MediaAction.START);
            media(line, FLUID, MediaAction.START);
        }

        void media(LiveLineData.Line line, MediaKind kind, MediaAction action) {
            helper.assertValueEqual(MediaLinkService.apply(owner, new MediaRequest(kind, action, line.id)),
                    MediaLinkService.Edit.UPDATED, "fixture media " + action);
        }

        void assertStock(int sourceCount, int energyReceived) {
            helper.assertValueEqual(chest(level, source).getItem(0).getCount(), sourceCount, "item extraction");
            helper.assertValueEqual(to.energy().getEnergyStored(), energyReceived, "energy delivery");
            helper.assertValueEqual(from.energy().getEnergyStored(), 18000 - energyReceived, "energy conservation");
        }

        @Override public void close() {
            level.removeBlock(anchor, false);
            PORTS.remove(source);
            PORTS.remove(target);
        }
    }
}
