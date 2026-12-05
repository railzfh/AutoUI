package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.MediaCapabilityAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RelativeFace;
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
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class FactoryControllerGameTests {
    private static final BlockPos ANCHOR = new BlockPos(3, 1, 3);
    private static final ResourceLocation CONTROLLER = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "factory_controller");
    private static final Map<BlockPos, Ports> PORTS = new HashMap<>();

    record Ports(EnergyStorage energy, FluidTank fluid, boolean exposeNorth) {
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
        var edge = anchor.offset(16, 16, 16);
        var outside = edge.east();
        helper.assertFalse(consoleAllowed(player), "a permission-zero player needs a controller");
        try {
            helper.setBlock(ANCHOR.west(), Blocks.CHEST);
            level.setBlockAndUpdate(edge, Blocks.CHEST.defaultBlockState());
            level.setBlockAndUpdate(outside, Blocks.CHEST.defaultBlockState());
            var controller = place(level, anchor, player);
            click(player, anchor);
            helper.assertTrue(consoleAllowed(player), "survival permission was unlocked by right-click");

            var data = LiveLineData.get(level);
            var line = data.find(controller.controllerId());
            helper.assertValueEqual(add(player, line, source, Direction.NORTH), "ok", "in-area input");
            helper.assertValueEqual(add(player, line, outside, Direction.NORTH), "denied", "17 on one axis is outside");
            helper.assertValueEqual(add(player, line, edge, Direction.NORTH), "ok", "16 on all three axes is included");
            helper.assertValueEqual(edit(player, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(), "ok", "bind a real edge");
            chest(level, source).setItem(0, new ItemStack(Items.IRON_INGOT, 12));
            helper.assertTrue(startItems(player, data, line), "configured line can start");
            FactoryScheduler.runInterval(level.getServer(), List.of(player));
            helper.assertValueEqual(chest(level, edge).getItem(0).getCount(), 12, "real chest received the whole seeded load");
            helper.assertValueEqual(chest(level, source).getItem(0).getCount(), 0, "input lost only what was delivered");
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
            helper.assertFalse(consoleAllowed(guest), "someone else's controller cannot unlock survival access");
            helper.assertValueEqual(guest.message, Component.translatable("autoui.controller.not_owner"), "ownership feedback");
            helper.assertTrue(consoleAllowed(owner), "the original owner can activate it");
            var data = LiveLineData.get(level);
            var owned = data.controllerAt(anchor);
            guest.permission = 2;
            helper.assertFalse(consoleAllowed(guest), "OP has no personal direct path");
            guest.permission = 0;
            owned.permissions = owned.permissions.withExplicit(guest.getUUID(), ControllerRole.VIEWER);
            click(guest, anchor);
            var guestView = ControllerAccess.activeGraph(guest);
            helper.assertTrue(guestView.owner() == owned && !guestView.scope().canWrite(), "viewer sees exactly the owner's graph");
            helper.assertTrue(data.findController(guest.getUUID()) == null, "viewing never creates a personal factory");
            helper.succeed();
        } finally {
            level.removeBlock(anchor, false);
        }
    }

    @GameTest(template = "line_test")
    public static void removingControllerStopsEveryLineAndReplacementStartsBlank(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.configure();
            fixture.enableResume(first);
            fixture.start(first);
            fixture.createLine();
            var second = fixture.configure();
            fixture.start(second);
            fixture.level.removeBlock(fixture.anchor, false);
            helper.assertTrue(fixture.data.findController(fixture.hostId) == null, "host table removed synchronously");
            helper.assertFalse(first.running || second.running, "every graph stopped, including the nonselected one");
            helper.assertFalse(first.desiredRunning, "removal cancels recorded intent");
            var replacement = place(fixture.level, fixture.anchor, fixture.owner);
            click(fixture.owner, fixture.anchor);
            helper.assertFalse(fixture.hostId.equals(replacement.controllerId()), "same position receives a different host ID");
            helper.assertTrue(fixture.data.find(replacement.controllerId()).dag.graph.nodes().isEmpty(),
                    "replacement cannot inherit the removed program");
            FactoryScheduler.runInterval(fixture.level.getServer(), List.of());
            fixture.assertStock(32, 0);
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void playerTravelDoesNotPauseLiveControllersButOnlyOptedInGraphsResumeAfterReload(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, 80_000, 4000)) {
            fixture.seedItems(640);
            var running = fixture.configure();
            fixture.enableResume(running);
            helper.assertValueEqual(edit(fixture.owner, running, DagNetwork.Op.TOGGLE_EDGE, 2, -1).diagnostic(),
                    "ok", "disable only the fluid edge before starting");
            fixture.start(running);

            fixture.createLine();
            var paused = fixture.configure();
            fixture.enableResume(paused);
            fixture.start(paused);
            LiveLineService.stop(fixture.data, paused);

            fixture.createLine();
            var ordinary = fixture.configure();
            fixture.start(ordinary);
            var registries = fixture.level.registryAccess();
            var saved = fixture.data.save(new CompoundTag(), registries);

            var server = fixture.level.getServer();
            var traveler = new Owner(server.getLevel(Level.NETHER), fixture.owner.getGameProfile());
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerChangedDimensionEvent(traveler, fixture.level.dimension(), Level.NETHER));
            helper.assertTrue(running.running, "opted-in graph keeps running in the original dimension");
            helper.assertTrue(ordinary.running, "loaded controller keeps running independently of the owner");
            LiveLineService.stop(fixture.data, ordinary);
            FactoryScheduler.runInterval(server, List.of(traveler));
            fixture.assertDelivery(384, 32_768);

            var reloaded = LiveLineData.load(saved, registries);
            var storage = fixture.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            LiveLineData.get(fixture.level);
            try {
                var restored = reloaded.findController(fixture.hostId);
                helper.assertValueEqual(restored.controllerPos, fixture.anchor, "the physical controller position persisted");
                helper.assertFalse(restored.byId(running.id).running, "loading NBT does not itself start transport");
                var controller = fixture.level.getBlockEntity(fixture.anchor);
                var controllerTag = controller.saveWithFullMetadata(registries);
                fixture.level.removeBlockEntity(fixture.anchor);
                FactoryScheduler.runInterval(server, List.of());
                fixture.assertDelivery(384, 32_768);
                var restoredController = BlockEntity.loadStatic(fixture.anchor, fixture.level.getBlockState(fixture.anchor),
                        controllerTag, registries);
                fixture.level.setBlockEntity(restoredController);
                restoredController.onLoad();
                FactoryScheduler.runInterval(server, List.of());
                fixture.assertDelivery(128, 65_536);
                helper.assertTrue(restored.byId(running.id).autoResume && restored.byId(running.id).running, "valid offline line resumes");
                helper.assertFalse(restored.byId(paused.id).running || restored.byId(paused.id).desiredRunning,
                        "manual pause survives reload even with auto-resume on");
                helper.assertFalse(restored.byId(ordinary.id).autoResume || restored.byId(ordinary.id).running,
                        "non-opt-in line reloads paused");
                helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 0, "manually paused fluid stays paused independently");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
                LiveLineData.get(fixture.level);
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
            helper.assertValueEqual(line.dag.transit.get(0).state, "denied", "no offline key bypass for items");
            helper.assertValueEqual(line.dag.transit.get(1).state, "denied", "no offline key bypass for energy");
            helper.assertValueEqual(line.dag.transit.get(2).state, "denied", "no offline key bypass for fluid");
            target.loadWithComponents(unlocked, registries);
            target.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 1);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 0);
            helper.assertValueEqual(target.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "loot table remains unopened");
            target.loadWithComponents(unlocked, registries);

            var far = new BlockPos(28_000_000, fixture.source.getY(), 28_000_000);
            var scope = ControllerAccess.world(fixture.level, fixture.hostId, fixture.anchor);
            helper.assertFalse(fixture.level.hasChunkAt(far), "far endpoint starts unloaded");
            helper.assertValueEqual(UniversalDeviceAdapter.probeContainer(scope, far, Direction.NORTH).status(),
                    Availability.INACCESSIBLE, "the control cube denies a distant probe before checking its chunk");
            var missing = ControllerAccess.world(fixture.level, fixture.hostId, far);
            helper.assertFalse(UniversalDeviceAdapter.probeContainer(missing, fixture.source, Direction.NORTH).isAvailable(),
                    "an unloaded anchor gives no world access");
            helper.assertFalse(fixture.level.hasChunkAt(far), "neither probe loaded the chunk");
            PORTS.put(fixture.source, new Ports(fixture.from.energy(), fixture.from.fluid(), false));
            fixture.level.invalidateCapabilities(fixture.source);
            var closed = MediaCapabilityAdapter.probeEnergy(scope, fixture.source, Direction.NORTH);
            helper.assertValueEqual(closed.status(), Availability.INACCESSIBLE, "all faces disabled is not an unsided fallback");

            fixture.level.removeBlockEntity(fixture.anchor);
            fixture.level.removeBlock(fixture.anchor, false);
            helper.assertTrue(fixture.data.findController(fixture.hostId) == null && !line.desiredRunning,
                    "removal must cancel the position's saved intent even if the block entity is already gone");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 0);
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void controllerFieldsAndCommandsRoundTrip(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var line = fixture.configure();
            helper.assertValueEqual(LiveLineService.toggleAutoResume(fixture.owner, fixture.data, "line-99"),
                    "line_changed", "stale line rejected");
            helper.assertValueEqual(LiveLineService.toggleAutoResume(fixture.owner, fixture.data, null),
                    "line_changed", "missing expected line rejected");
            helper.assertFalse(line.autoResume, "stale and absent IDs cannot toggle the active setting");
            fixture.enableResume(line);
            var snap = DagLineView.snapshot(fixture.owner, fixture.owned);
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level.registryAccess());
            try {
                var snapshot = LiveLineNetwork.Snapshot.CODEC;
                snapshot.encode(buf, snap);
                helper.assertValueEqual(snapshot.decode(buf), snap, "controller position, availability and setting roundtrip");
                buf.clear();
                var empty = LiveLineNetwork.Snapshot.empty(BlockingReason.CONTROLLER_REQUIRED, null);
                snapshot.encode(buf, empty);
                helper.assertValueEqual(snapshot.decode(buf), empty, "absent controller position roundtrip");
                buf.clear();
                var token = LiveLineNetwork.token(ControllerAccess.activeGraph(fixture.owner));
                var request = new LiveLineNetwork.Request(token, Action.TOGGLE_AUTO_RESUME, line.id);
                LiveLineNetwork.Request.CODEC.encode(buf, request);
                helper.assertValueEqual(LiveLineNetwork.Request.CODEC.decode(buf), request, "expected line ID and action roundtrip");
                helper.assertValueEqual(buf.readableBytes(), 0, "payload is consumed exactly");
            } finally {
                buf.release();
            }
            helper.succeed();
        }
    }

    private static Block controller(GameTestHelper helper) {
        var block = BuiltInRegistries.BLOCK.getOptional(CONTROLLER).orElse(null);
        helper.assertTrue(block != null, "factory controller block is not registered");
        return block;
    }

    static FactoryController.Entity place(ServerLevel level, BlockPos pos, ServerPlayer owner) {
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, owner, new ItemStack(block));
        return FactoryController.loaded(level, pos);
    }

    static boolean open(ServerPlayer player, BlockPos pos) {
        player.setPos(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
        return ControllerAccess.openLocal(player, player.serverLevel(), pos);
    }

    private static void click(Owner player, BlockPos pos) {
        var level = player.serverLevel();
        player.setPos(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
        var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.NORTH, pos, false);
        level.getBlockState(pos).useWithoutItem(level, player, hit);
    }

    static String add(Owner owner, LiveLineData.Line line, BlockPos pos, Direction side) {
        return add(owner, line, pos, side, ITEM);
    }

    static String add(Owner owner, LiveLineData.Line line, BlockPos pos, Direction side, MediaType type) {
        owner.aimed = new BlockHitResult(Vec3.atCenterOf(pos), side, pos, false);
        return GraphGameTestEdits.apply(owner, new DagNetwork.Request(line.id, DagNetwork.Op.ADD_NODE, -1, -1,
                type, -1, -1)).diagnostic();
    }

    static DagNetwork.Reply edit(Owner owner, LiveLineData.Line line, DagNetwork.Op op, int a, int b) {
        if (op == DagNetwork.Op.ADD_EDGE) {
            return connect(owner, line, a, b, ITEM, Direction.NORTH, Direction.NORTH);
        }
        return GraphGameTestEdits.apply(owner, new DagNetwork.Request(line.id, op, a, b));
    }

    static DagNetwork.Reply connect(ServerPlayer player, LiveLineData.Line line, int a, int b,
                                    MediaType type, Direction from, Direction to) {
        return GraphGameTestEdits.apply(player, new DagNetwork.Request(line.id, DagNetwork.Op.ADD_EDGE, a, b,
                type, RelativeFace.fromPhysical(Direction.NORTH, from).code(), RelativeFace.fromPhysical(Direction.NORTH, to).code()));
    }

    static boolean startItems(Owner owner, LiveLineData data, LiveLineData.Line line) {
        var graph = ControllerAccess.activeGraph(owner);
        if (graph.scope() == null || graph.owner().byId(line.id) != line) return false;
        if (graph.line() == line) return LiveLineService.start(graph.scope(), data, line).runnable();
        if (!ControllerAccess.selectLine(owner, line.id)) return false;
        try {
            return LiveLineService.start(ControllerAccess.activeGraph(owner).scope(), data, line).runnable();
        } finally {
            ControllerAccess.selectLine(owner, graph.line().id);
        }
    }

    private static ChestBlockEntity chest(ServerLevel level, BlockPos pos) {
        return (ChestBlockEntity) level.getBlockEntity(pos);
    }

    private static boolean consoleAllowed(ServerPlayer player) {
        return ControllerAccess.activeGraph(player).scope() != null;
    }

    static class Owner extends ServerPlayer {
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

    static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final ServerLevel level;
        final Owner owner;
        final BlockPos anchor, source, target;
        final UUID hostId;
        final LiveLineData data;
        final LiveLineData.PlayerLines owned;
        final Ports from, to;
        private final int initialEnergy;
        private int initialItems;

        Fixture(GameTestHelper helper) {
            this(helper, 18_000, 4000);
        }

        Fixture(GameTestHelper helper, int initialEnergy, int initialFluid) {
            this.helper = helper;
            this.initialEnergy = initialEnergy;
            int batterySize = Math.max(20_000, initialEnergy);
            from = new Ports(new EnergyStorage(batterySize, batterySize, batterySize, initialEnergy), new FluidTank(initialFluid));
            to = new Ports(new EnergyStorage(batterySize), new FluidTank(initialFluid));
            level = helper.getLevel();
            owner = new Owner(level);
            anchor = helper.absolutePos(ANCHOR);
            source = anchor.west();
            target = anchor.east(2);
            hostId = place(level, anchor, owner).controllerId();
            helper.assertTrue(open(owner, anchor), "fixture installs an authorized controller session");
            level.setBlockAndUpdate(source, Blocks.CHEST.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.CHEST.defaultBlockState());
            seedItems(32);
            from.fluid().setFluid(new FluidStack(WATER, initialFluid));
            PORTS.put(source, from);
            PORTS.put(target, to);
            data = LiveLineData.get(level);
            owned = data.findController(hostId);
        }

        void seedItems(int count) {
            initialItems = count;
            var input = chest(level, source);
            input.clearContent();
            for (int slot = 0; count > 0; slot++) {
                int batch = Math.min(count, Items.IRON_INGOT.getDefaultMaxStackSize());
                input.setItem(slot, new ItemStack(Items.IRON_INGOT, batch));
                count -= batch;
            }
        }

        LiveLineData.Line configure() {
            var line = owned.active();
            helper.assertTrue(ControllerAccess.selectLine(owner, line.id), "fixture selects the controller's canvas in the actor session");
            bindItems(line, source, target);
            bindMedia(line, ENERGY);
            bindMedia(line, FLUID);
            return line;
        }

        LiveLineData.Line createLine() {
            helper.assertTrue(owned.create(), "fixture creates another canvas on the same controller");
            var line = owned.active();
            helper.assertTrue(ControllerAccess.selectLine(owner, line.id), "fixture selects the new canvas in the actor session");
            return line;
        }

        void bindMedia(LiveLineData.Line line, MediaType type) {
            helper.assertValueEqual(add(owner, line, source, Direction.NORTH, type), "ok", "fixture media source");
            helper.assertValueEqual(add(owner, line, target, Direction.NORTH, type), "ok", "fixture media target");
            helper.assertValueEqual(connect(owner, line, 0, 1, type, Direction.NORTH, Direction.NORTH).diagnostic(),
                    "ok", "fixture media edge");
        }

        void bindItems(LiveLineData.Line line, BlockPos input, BlockPos output) {
            helper.assertValueEqual(add(owner, line, input, Direction.NORTH), "ok", "fixture item source");
            helper.assertValueEqual(add(owner, line, output, Direction.NORTH), "ok", "fixture item target");
            helper.assertValueEqual(edit(owner, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(), "ok", "fixture item edge");
        }

        void enableResume(LiveLineData.Line line) {
            helper.assertTrue(LiveLineService.toggleAutoResume(owner, data, line.id) == null && line.autoResume,
                    "valid controller and current line can enable resume");
        }

        void start(LiveLineData.Line line) {
            helper.assertTrue(startItems(owner, data, line), "configured fixture starts");
        }

        void assertStock(int sourceCount, int energyReceived) {
            helper.assertValueEqual(chest(level, source).countItem(Items.IRON_INGOT), sourceCount, "item extraction");
            helper.assertValueEqual(to.energy().getEnergyStored(), energyReceived, "energy delivery");
            helper.assertValueEqual(from.energy().getEnergyStored(), initialEnergy - energyReceived, "energy conservation");
        }

        void assertDelivery(int sourceCount, int energyReceived) {
            assertStock(sourceCount, energyReceived);
            helper.assertValueEqual(chest(level, target).countItem(Items.IRON_INGOT), initialItems - sourceCount, "item conservation");
        }

        @Override public void close() {
            level.removeBlock(anchor, false);
            PORTS.remove(source);
            PORTS.remove(target);
        }
    }
}
