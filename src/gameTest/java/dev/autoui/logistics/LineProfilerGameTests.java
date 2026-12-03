package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.ControlEdit;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.RouteEdit;
import dev.autoui.logistics.media.MediaLinkService;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

import static dev.autoui.logistics.media.MediaKind.ENERGY;
import static dev.autoui.logistics.media.MediaKind.FLUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class LineProfilerGameTests {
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
}
