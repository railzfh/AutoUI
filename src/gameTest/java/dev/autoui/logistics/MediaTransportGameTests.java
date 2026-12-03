package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaReply;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.media.MediaSnapshot;
import dev.autoui.logistics.model.Availability;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.autoui.logistics.LiveLineNetwork.MediaAction.*;
import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;
import static dev.autoui.logistics.media.MediaLinkService.Edit.*;
import static dev.autoui.logistics.media.MediaTransferStatus.*;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class MediaTransportGameTests {
    private static final BlockPos SOURCE = new BlockPos(1, 1, 1), TARGET = new BlockPos(7, 1, 1);
    private static final Map<BlockPos, Device> DEVICES = new HashMap<>();
    private static final Set<BlockPos> FAILING_ENERGY_PROBES = new java.util.HashSet<>();
    private record Device(Direction side, IEnergyStorage energy, IFluidHandler fluid) {
        boolean exposes(Direction requested) { return requested == side || requested == null; }
    }

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            if (FAILING_ENERGY_PROBES.contains(pos)) throw new IllegalStateException("capability query failed");
            var device = DEVICES.get(pos);
            return device != null && device.exposes(side) ? device.energy() : null;
        }, Blocks.IRON_BLOCK);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var device = DEVICES.get(pos);
            return device != null && device.exposes(side) ? device.fluid() : null;
        }, Blocks.IRON_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void failedMediaReadingCannotHideTheSelectedGraph(GameTestHelper helper) {
        var bad = new EnergyStorage(10000) {
            @Override public int getEnergyStored() { throw new IllegalStateException("device is restarting"); }
        };
        try (var fixture = new Fixture(helper, bad, new EnergyStorage(10000), null, null)) {
            fixture.bind(MediaKind.ENERGY);
            var snapshot = LiveLineService.snapshot(fixture.player, fixture.data.findLines(fixture.player.getUUID()));
            helper.assertValueEqual(snapshot.lineId(), fixture.line().id, "graph snapshot delivered");
            helper.assertFalse(snapshot.media().energy().source().hasStorage(), "unreadable source has unknown amounts");
            helper.assertTrue(snapshot.media().energy().target().hasStorage(), "healthy target reading survives");
            FAILING_ENERGY_PROBES.add(fixture.source());
            try {
                var partial = LiveLineService.snapshot(fixture.player, fixture.data.findLines(fixture.player.getUUID()));
                helper.assertValueEqual(partial.media().energy().source().availability(), Availability.UNKNOWN,
                        "throwing provider leaves only its own bound port unknown");
                helper.assertTrue(partial.media().energy().target().hasStorage(), "healthy target still reports its storage");
            } finally {
                FAILING_ENERGY_PROBES.remove(fixture.source());
            }
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void savedV2MediaReloadsPausedWithoutRuntimeObservations(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, new EnergyStorage(10000, 10000, 10000, 5000), new EnergyStorage(10000),
                tank(4000, Fluids.WATER, 2000), new FluidTank(4000))) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
            fixture.apply(FLUID, SET_HELD_FILTER, UPDATED);
            fixture.apply(ENERGY, START, UPDATED);
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            var registries = helper.getLevel().registryAccess();
            var tag = fixture.data.save(new CompoundTag(), registries);
            helper.assertValueEqual(tag.getInt("version"), 2, "media is in the v2 save");
            var entry = tag.getList("players", Tag.TAG_COMPOUND).getCompound(0);
            for (var value : tag.getList("players", Tag.TAG_COMPOUND)) {
                var owner = (CompoundTag) value;
                if (owner.getUUID("owner").equals(fixture.player.getUUID())) entry = owner;
            }
            var lineTag = entry.getList("lines", Tag.TAG_COMPOUND).getCompound(0);
            var energyTag = lineTag.getCompound("media").getCompound("energy");
            helper.assertTrue(energyTag.getAllKeys().equals(Set.of("source", "target", "budget")),
                    "only configuration was written to the energy section");
            energyTag.putInt("budget", 512);

            var loaded = LiveLineData.load(tag, registries).find(fixture.player.getUUID()).media.snapshot(fixture.time());
            helper.assertValueEqual(loaded.energy().id(), "energy-1", "fixed energy slot");
            helper.assertValueEqual(loaded.energy().budget(), 512, "custom saved energy budget");
            helper.assertValueEqual(loaded.fluid().budget(), 1000, "fluid default budget");
            helper.assertValueEqual(loaded.energy().source().endpoint(), fixture.link(ENERGY).source().endpoint(), "saved source face");
            helper.assertValueEqual(loaded.fluid().target().endpoint(), fixture.link(FLUID).target().endpoint(), "saved fluid target");
            helper.assertValueEqual(loaded.fluid().filter().rule(), "minecraft:water", "saved exact filter");
            helper.assertFalse(loaded.energy().running() || loaded.fluid().running(), "restart does not enable either link");
            helper.assertValueEqual(loaded.energy().rate(), 0.0, "restart does not reload throughput");
            helper.assertTrue(loaded.fluid().status() == null && loaded.fluid().lost() == 0, "restart forgets diagnostics");

            lineTag.remove("media");
            var noMedia = LiveLineData.load(tag, registries).find(fixture.player.getUUID()).media.snapshot(fixture.time());
            helper.assertFalse(noMedia.energy().configured() || noMedia.fluid().configured(), "the sidecar can be absent in v2");
            tag.putInt("version", 1);
            helper.assertTrue(LiveLineData.load(tag, registries).find(fixture.player.getUUID()) == null,
                    "a v1 save does not create a line or migrate media");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void v18RoundTripsMediaAndRejectsStaleOrMalformedWrites(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, new EnergyStorage(10000, 10000, 10000, 5000), new EnergyStorage(10000),
                tank(4000, Fluids.WATER, 2000), new FluidTank(4000))) {
            fixture.bind(ENERGY);
            fixture.bind(FLUID);
            fixture.player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
            fixture.apply(FLUID, SET_HELD_FILTER, UPDATED);
            fixture.apply(ENERGY, START, UPDATED);
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            var line = fixture.line();
            var request = new MediaRequest(FLUID, CLEAR, line.id);
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), helper.getLevel().registryAccess());
            try {
                var snapshot = LiveLineService.snapshot(fixture.player, fixture.data.findLines(fixture.player.getUUID()));
                LiveLineNetwork.Snapshot.CODEC.encode(buf, snapshot);
                helper.assertValueEqual(LiveLineNetwork.Snapshot.CODEC.decode(buf), snapshot, "media holdings, filter and rates survive v18");
                helper.assertValueEqual(buf.readableBytes(), 0, "sync packet consumed exactly");
                buf.clear();
                MediaRequest.CODEC.encode(buf, request);
                helper.assertValueEqual(MediaRequest.CODEC.decode(buf), request, "typed mutation roundtrip");
                helper.assertValueEqual(buf.readableBytes(), 0, "action packet consumed exactly");
                buf.clear();
                var reply = new MediaReply(FLUID, HOLD_FLUID);
                MediaReply.CODEC.encode(buf, reply);
                helper.assertValueEqual(MediaReply.CODEC.decode(buf), reply, "failed filter edit reaches the open screen");
                buf.clear();
                buf.writeVarInt(99).writeVarInt(0).writeUtf(line.id);
                assertInvalidRequest(helper, buf);
                buf.clear();
                buf.writeVarInt(FLUID.ordinal()).writeVarInt(99).writeUtf(line.id);
                assertInvalidRequest(helper, buf);
                buf.clear();
                buf.writeVarInt(FLUID.ordinal()).writeVarInt(CLEAR.ordinal()).writeUtf("x".repeat(25));
                assertInvalidRequest(helper, buf);
                buf.clear();
                buf.writeVarInt(ENERGY.ordinal()).writeVarInt(SET_HELD_FILTER.ordinal()).writeUtf(line.id);
                assertInvalidRequest(helper, buf);
            } finally {
                buf.release();
            }
            var owned = fixture.data.findLines(fixture.player.getUUID());
            owned.create();
            helper.assertValueEqual(MediaLinkService.apply(fixture.player, request), STALE_LINE, "old ID cannot edit the new active line");
            helper.assertFalse(fixture.link(FLUID).configured(), "new line unchanged");
            helper.assertTrue(line.media.snapshot(fixture.time()).fluid().running(), "old line unchanged");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void energyConservesAndReportsFullOrClosedPorts(GameTestHelper helper) {
        var from = new EnergyStorage(12000, 12000, 12000, 9000);
        var to = new EnergyStorage(4096);
        try (var fixture = new Fixture(helper, from, to, null, null)) {
            fixture.bind(ENERGY);
            fixture.player.aim(fixture.source(), Direction.SOUTH);
            fixture.apply(ENERGY, BIND_TARGET, SAME_BLOCK);
            fixture.player.aim(fixture.source().offset(129, 0, 0), Direction.SOUTH);
            fixture.apply(ENERGY, BIND_TARGET, OUT_OF_RANGE);
            fixture.apply(ENERGY, START, UPDATED);
            fixture.cycle();
            var link = fixture.link(ENERGY);
            helper.assertValueEqual(from.getEnergyStored(), 4904, "exact budget extracted");
            helper.assertValueEqual(to.getEnergyStored(), 4096, "exact budget received");
            helper.assertValueEqual(link.source().amount(), 4904L, "energy telemetry reflects actual holdings");
            helper.assertValueEqual(link.target().blockId().toString(), "minecraft:iron_block", "block identity comes from the loaded device");
            helper.assertValueEqual(link.rate(), 4096 / 60.0, "only delivery counts in FE/s");
            fixture.cycle();
            helper.assertValueEqual(fixture.link(ENERGY).status(), BLOCKED, "full target");
            helper.assertValueEqual(from.getEnergyStored(), 4904, "simulated blocked write never extracts");
            var overview = fixture.data.findLines(fixture.player.getUUID()).overview(fixture.time()).getFirst();
            helper.assertTrue(overview.running() && overview.hasFault(), "running energy fault reaches health overview");
            DEVICES.put(fixture.target(), new Device(Direction.NORTH, to, null));
            fixture.cycle();
            helper.assertValueEqual(fixture.link(ENERGY).target().availability(), Availability.INACCESSIBLE,
                    "an unsided handler does not bypass a disabled face");
            helper.assertValueEqual(fixture.link(ENERGY).status(), UNAVAILABLE, "invalid port prevents transfer");
            helper.assertValueEqual(from.getEnergyStored(), 4904, "closed face left source unchanged");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void shortWriteStopsAndPreservesLossInOtherLineOverview(GameTestHelper helper) {
        var from = new EnergyStorage(10000, 0, 10000, 8000);
        var to = new EnergyStorage(10000) {
            @Override public int receiveEnergy(int amount, boolean simulate) {
                return super.receiveEnergy(simulate ? amount : Math.min(amount, 100), simulate);
            }
        };
        try (var fixture = new Fixture(helper, from, to, null, null)) {
            fixture.bind(ENERGY);
            fixture.apply(ENERGY, START, UPDATED);
            var first = fixture.line();
            fixture.data.findLines(fixture.player.getUUID()).create();
            fixture.cycle();
            fixture.cycle();
            var link = first.media.snapshot(fixture.time()).energy();
            helper.assertValueEqual(from.getEnergyStored(), 3904, "only one draining attempt before shutdown");
            helper.assertValueEqual(to.getEnergyStored(), 100, "only actual delivery is credited");
            helper.assertValueEqual(link.status(), MOVED, "last outcome survives automatic shutdown");
            helper.assertValueEqual(link.lost(), 3996, "diagnostic retains unrecoverable loss");
            helper.assertValueEqual(link.rate(), 100 / 60.0, "loss is excluded from rate");
            helper.assertFalse(link.running() || link.flowing(), "loss stops the link and pulse");
            var overview = fixture.data.findLines(fixture.player.getUUID()).overview(fixture.time());
            helper.assertTrue(overview.getFirst().hasFault() && !overview.getFirst().running(),
                    "stopped background line still reports loss");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void realFluidDistinguishesFilterEmptyRejectionAndBackpressure(GameTestHelper helper) {
        var from = tank(8000, Fluids.WATER, 4000);
        try (var fixture = new Fixture(helper, null, null, from, new FluidTank(1000, s -> s.is(Fluids.LAVA)))) {
            fixture.bind(FLUID);
            fixture.player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LAVA_BUCKET));
            fixture.apply(FLUID, SET_HELD_FILTER, UPDATED);
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            helper.assertValueEqual(fixture.link(FLUID).status(), REJECTED, "different held fluid filters water");
            helper.assertValueEqual(fixture.player.getMainHandItem().getItem(), Items.LAVA_BUCKET, "filter does not drain held item");
            helper.assertValueEqual(from.getFluidAmount(), 4000, "filter has no source side effect");
            fixture.player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
            fixture.apply(FLUID, SET_HELD_FILTER, UPDATED);
            helper.assertFalse(fixture.link(FLUID).running(), "saving a filter pauses only that link");
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            helper.assertValueEqual(fixture.link(FLUID).status(), REJECTED, "open space in an empty tank rejects the variant");
            DEVICES.put(fixture.target(), new Device(Direction.SOUTH, null, tank(2000, Fluids.LAVA, 500)));
            fixture.cycle();
            helper.assertValueEqual(fixture.link(FLUID).status(), BLOCKED, "different liquid in the tank blocks mixing");
            var target = new FluidTank(1000);
            DEVICES.put(fixture.target(), new Device(Direction.SOUTH, null, target));
            fixture.cycle();
            helper.assertValueEqual(from.getFluidAmount(), 3000, "1000 mB extracted");
            helper.assertValueEqual(target.getFluidAmount(), 1000, "1000 mB delivered");
            helper.assertTrue(target.getFluid().is(Fluids.WATER), "actual variant is preserved");
            helper.assertValueEqual(fixture.link(FLUID).rate(), 1000 / 60.0, "only fill is credited");
            fixture.cycle();
            helper.assertValueEqual(fixture.link(FLUID).status(), BLOCKED, "full tank is not rejected");
            helper.assertFalse(fixture.link(FLUID).flowing(), "blocked media does not animate");
            fixture.apply(FLUID, CLEAR_FILTER, UPDATED);
            helper.assertTrue(fixture.link(FLUID).filter() == null && fixture.link(FLUID).rate() == 0.0, "filter edit resets rate");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fluidCursorContinuesPastTheBoundedWindowAndResetsOnEdit(GameTestHelper helper) {
        var source = new TailTank();
        var target = new FluidTank(4000);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            fixture.apply(FLUID, START, UPDATED);
            source.reads = 0;
            fixture.cycle();
            helper.assertValueEqual(source.reads, 64, "first transfer looks at one window, not the full handler");
            helper.assertValueEqual(target.getFluidAmount(), 0, "tank 67 is not in the first window");
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 1000, "next attempt reaches the out-of-window tank");
            fixture.player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
            fixture.apply(FLUID, SET_HELD_FILTER, UPDATED);
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 1000, "filter edit restarts scanning at zero");
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 2000, "next window is visited again");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void fluidTelemetryDoesNotDoubleReadAFullTransferWindow(GameTestHelper helper) {
        var source = new TailTank(64, 63);
        var target = new FluidTank(4000);
        try (var fixture = new Fixture(helper, null, null, source, target)) {
            fixture.bind(FLUID);
            fixture.apply(FLUID, START, UPDATED);
            fixture.cycle();
            helper.assertValueEqual(target.getFluidAmount(), 1000, "last tank in the window still transfers");
            helper.assertValueEqual(source.reads, 64, "telemetry cannot extend the source query budget");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void eightMediaAttemptsRotateAcrossPlayersAndDoNotSpendItemBudget(GameTestHelper helper) {
        var from = new EnergyStorage(200000, 200000, 200000, 200000);
        var to = new EnergyStorage(200000);
        try (var fixture = new Fixture(helper, from, to, null, null)) {
            fixture.bind(ENERGY);
            fixture.apply(ENERGY, START, UPDATED);
            var players = new ArrayList<MediaPlayer>();
            players.add(fixture.player);
            for (int i = 0; i < 8; i++) {
                var player = new MediaPlayer(helper.getLevel());
                var line = fixture.data.editLines(player.getUUID()).active();
                player.aim(fixture.source(), Direction.NORTH);
                helper.assertValueEqual(MediaLinkService.apply(player, new MediaRequest(ENERGY, BIND_SOURCE, line.id)), UPDATED, "bind source");
                player.aim(fixture.target(), Direction.SOUTH);
                helper.assertValueEqual(MediaLinkService.apply(player, new MediaRequest(ENERGY, BIND_TARGET, line.id)), UPDATED, "bind target");
                helper.assertValueEqual(MediaLinkService.apply(player, new MediaRequest(ENERGY, START, line.id)), UPDATED, "start link");
                players.add(player);
            }
            var ownerLines = fixture.data.findLines(fixture.player.getUUID());
            ownerLines.create();
            fixture.bind(ENERGY);
            fixture.apply(ENERGY, START, UPDATED);
            var extra = fixture.line();
            var input = SOURCE.south();
            var output = TARGET.south();
            helper.setBlock(input, Blocks.CHEST);
            helper.setBlock(output, Blocks.CHEST);
            ((ChestBlockEntity) helper.getBlockEntity(input)).setItem(0, new ItemStack(Items.IRON_INGOT, 12));
            for (var port : List.of(input, output)) {
                fixture.player.aim(helper.absolutePos(port), Direction.UP);
                var reply = LiveLineService.applyGraph(fixture.player, new DagNetwork.Request(extra.id, DagNetwork.Op.ADD_NODE, -1, -1));
                helper.assertValueEqual(reply.diagnostic(), "ok", "bind an item graph device");
            }
            helper.assertValueEqual(LiveLineService.applyGraph(fixture.player,
                    new DagNetwork.Request(extra.id, DagNetwork.Op.ADD_EDGE, 0, 1)).diagnostic(), "ok", "bind item graph edge");
            helper.assertValueEqual(LiveLineService.applyGraph(fixture.player,
                    new DagNetwork.Request(extra.id, DagNetwork.Op.TOGGLE_LINE, -1, -1)).diagnostic(), "ok", "start item graph");
            var list = List.<ServerPlayer>copyOf(players);
            FactoryScheduler.runInterval(helper.getLevel().getServer(), list);
            helper.assertValueEqual(to.getEnergyStored(), 8 * 4096, "global media cap, not a cap per player");
            helper.assertTrue(extra.media.snapshot(fixture.time()).energy().status() == null, "player gets no second turn before others");
            var last = fixture.data.find(players.getLast().getUUID());
            helper.assertTrue(last.media.snapshot(fixture.time()).energy().status() == null, "ninth player deferred");
            helper.assertValueEqual(extra.dag.transit.get(0).moved, 8, "media cap did not consume the item scheduler turn");
            FactoryScheduler.runInterval(helper.getLevel().getServer(), list);
            helper.assertValueEqual(last.media.snapshot(fixture.time()).energy().moved(), 4096, "deferred player gets a turn next cycle");
            helper.assertValueEqual(extra.media.snapshot(fixture.time()).energy().moved(), 4096, "deferred line gets its owner's next turn");
            helper.assertValueEqual(to.getEnergyStored(), 16 * 4096, "second cycle also obeys cap");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void permissionsAndLifecycleStopMediaWithoutForcingChunks(GameTestHelper helper) {
        var from = new EnergyStorage(20000, 20000, 20000, 15000);
        try (var fixture = new Fixture(helper, from, new EnergyStorage(20000), null, null)) {
            var unloaded = new BlockPos(19000000, helper.getLevel().getSeaLevel(), 19000000);
            helper.assertFalse(helper.getLevel().hasChunkAt(unloaded), "test endpoint starts unloaded");
            fixture.player.aim(unloaded, Direction.NORTH);
            fixture.apply(ENERGY, BIND_SOURCE, ENDPOINT_UNLOADED);
            helper.assertFalse(helper.getLevel().hasChunkAt(unloaded), "binding does not load chunk");
            fixture.bind(ENERGY);
            fixture.apply(ENERGY, START, UPDATED);
            fixture.player.denied = fixture.target();
            fixture.cycle();
            helper.assertValueEqual(fixture.link(ENERGY).target().availability(), Availability.INACCESSIBLE, "mayInteract is mandatory");
            helper.assertValueEqual(from.getEnergyStored(), 15000, "denied target never consumes energy");
            fixture.player.denied = null;
            var first = fixture.line();
            fixture.data.findLines(fixture.player.getUUID()).create();
            fixture.bind(ENERGY);
            fixture.apply(ENERGY, START, UPDATED);
            helper.assertFalse(fixture.data.findLines(fixture.player.getUUID()).selection().canDelete(),
                    "a running media-only line cannot be deleted");
            fixture.player.permission = 0;
            fixture.apply(ENERGY, START, UNAUTHORIZED);
            fixture.cycle();
            helper.assertFalse(first.media.hasRunning() || fixture.line().media.hasRunning(), "permissions revoke all running links");
            fixture.player.permission = 2;
            fixture.apply(ENERGY, START, UPDATED);
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(fixture.player));
            helper.assertFalse(fixture.link(ENERGY).running(), "logout stops, even after explicit re-enable");
            fixture.apply(ENERGY, START, UPDATED);
            var replacement = new MediaPlayer(helper.getLevel());
            NeoForge.EVENT_BUS.post(new PlayerEvent.Clone(replacement, fixture.player, true));
            helper.assertTrue(!fixture.link(ENERGY).running() && fixture.link(ENERGY).complete(),
                    "clone stops while preserving both endpoint bindings");
            fixture.apply(ENERGY, START, UPDATED);
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerRespawnEvent(fixture.player, false));
            helper.assertFalse(fixture.link(ENERGY).running(), "respawn also pauses saved endpoint pairs");
            fixture.apply(ENERGY, START, UPDATED);
            // The destination entity normally retains the original owner UUID.
            var changed = new MediaPlayer(helper.getLevel().getServer().getLevel(Level.NETHER), fixture.player.getGameProfile());
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerChangedDimensionEvent(changed, helper.getLevel().dimension(), Level.NETHER));
            helper.assertFalse(fixture.link(ENERGY).running(), "dimension change pauses the old world's saved links");

            var saved = new CompoundTag();
            var energy = new CompoundTag();
            energy.put("source", savedEndpoint(unloaded, Direction.NORTH));
            energy.put("target", savedEndpoint(unloaded.east(), Direction.SOUTH));
            saved.put("energy", energy);
            fixture.line().media.read(saved);
            fixture.apply(ENERGY, START, UPDATED);
            fixture.cycle();
            helper.assertValueEqual(fixture.link(ENERGY).source().availability(), Availability.UNLOADED,
                    "a saved running link cannot load its source chunk");
            helper.assertValueEqual(fixture.link(ENERGY).status(), UNAVAILABLE, "unloaded endpoint stays unavailable");
            helper.assertFalse(helper.getLevel().hasChunkAt(unloaded), "attempt did not force a chunk");
            helper.succeed();
        }
    }

    private static CompoundTag savedEndpoint(BlockPos pos, Direction side) {
        var tag = new CompoundTag();
        tag.putLong("pos", pos.asLong());
        tag.putString("side", side.name());
        return tag;
    }

    private static void assertInvalidRequest(GameTestHelper helper, RegistryFriendlyByteBuf buf) {
        try {
            MediaRequest.CODEC.decode(buf);
        } catch (DecoderException expected) {
            return;
        }
        helper.fail("malformed media command was decoded");
    }

    private static FluidTank tank(int capacity, Fluid fluid, int amount) {
        var tank = new FluidTank(capacity);
        tank.setFluid(new FluidStack(fluid, amount));
        return tank;
    }

    private static final class TailTank implements IFluidHandler {
        private final FluidTank tank = tank(4000, Fluids.WATER, 3000);
        private final int tanks, tail;
        int reads;

        TailTank() { this(70, 67); }
        TailTank(int tanks, int tail) { this.tanks = tanks; this.tail = tail; }

        @Override public int getTanks() { return tanks; }
        @Override public int getTankCapacity(int index) { return 4000; }
        @Override public FluidStack getFluidInTank(int index) { reads++; return index == tail ? tank.getFluid() : FluidStack.EMPTY; }
        @Override public boolean isFluidValid(int index, FluidStack stack) { return tank.isFluidValid(stack); }
        @Override public int fill(FluidStack stack, FluidAction action) { return tank.fill(stack, action); }
        @Override public FluidStack drain(FluidStack stack, FluidAction action) { return tank.drain(stack, action); }
        @Override public FluidStack drain(int amount, FluidAction action) { return tank.drain(amount, action); }
    }

    private static final class MediaPlayer extends ServerPlayer {
        private BlockHitResult hit;
        BlockPos denied;
        int permission = 2;

        MediaPlayer(ServerLevel level) {
            this(level, new GameProfile(UUID.randomUUID(), "media-fixture"));
        }

        MediaPlayer(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }

        void aim(BlockPos pos, Direction side) { hit = new BlockHitResult(Vec3.atCenterOf(pos), side, pos, false); }
        @Override public HitResult pick(double distance, float partialTick, boolean fluids) { return hit; }
        @Override protected int getPermissionLevel() { return permission; }
        @Override public boolean mayInteract(Level level, BlockPos pos) { return !pos.equals(denied) && super.mayInteract(level, pos); }
    }

    private static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final MediaPlayer player;
        final LiveLineData data;

        Fixture(GameTestHelper helper, IEnergyStorage energyFrom, IEnergyStorage energyTo,
                IFluidHandler fluidFrom, IFluidHandler fluidTo) {
            this.helper = helper;
            player = new MediaPlayer(helper.getLevel());
            data = LiveLineData.get(helper.getLevel());
            data.editLines(player.getUUID());
            player.setPos(source().getX() + 0.5, source().getY() + 1, source().getZ() + 0.5);
            helper.setBlock(SOURCE, Blocks.IRON_BLOCK);
            helper.setBlock(TARGET, Blocks.IRON_BLOCK);
            DEVICES.put(source(), new Device(Direction.NORTH, energyFrom, fluidFrom));
            DEVICES.put(target(), new Device(Direction.SOUTH, energyTo, fluidTo));
        }

        BlockPos source() { return helper.absolutePos(SOURCE); }
        BlockPos target() { return helper.absolutePos(TARGET); }
        LiveLineData.Line line() { return data.find(player.getUUID()); }
        long time() { return helper.getLevel().getGameTime(); }
        MediaSnapshot.Link link(MediaKind kind) { return line().media.snapshot(time()).link(kind); }
        void cycle() { FactoryScheduler.runInterval(helper.getLevel().getServer(), List.of(player)); }

        void bind(MediaKind kind) {
            player.aim(source(), Direction.NORTH);
            apply(kind, BIND_SOURCE, UPDATED);
            player.aim(target(), Direction.SOUTH);
            apply(kind, BIND_TARGET, UPDATED);
        }

        void apply(MediaKind kind, MediaAction action, MediaLinkService.Edit expected) {
            helper.assertValueEqual(MediaLinkService.apply(player, new MediaRequest(kind, action, line().id)), expected, action.name());
        }

        @Override public void close() {
            DEVICES.remove(source());
            DEVICES.remove(target());
        }
    }
}
