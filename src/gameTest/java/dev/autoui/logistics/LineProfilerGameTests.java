package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.LiveLineNetwork.Action;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class LineProfilerGameTests {
    @GameTest(template = "line_test")
    public static void offlineItemTurnProfilesOnlyTheDispatchedLineAndDropsTimingOnUnbindAndDelete(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.seedItems(576);
            var line = fixture.owned.active();
            fixture.bindItems(line, fixture.source, fixture.target);
            fixture.enableResume(line);
            helper.assertTrue(FactoryControllerGameTests.startItems(fixture.owner, fixture.data, line), "start the item graph only");
            fixture.owned.create();
            var selected = fixture.owned.active();
            var guest = new Owner(fixture.level);
            var guestLine = fixture.data.editLines(guest.getUUID()).active();
            helper.assertValueEqual(guestLine.id, line.id, "owners can have the same line ID");

            var server = fixture.level.getServer();
            var now = fixture.level.getGameTime();
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertDelivery(320, 0);
            var sampled = line.timingSnapshot();
            helper.assertValueEqual(sampled.samples(), 1L, "only one actual item dispatch was sampled");
            helper.assertTrue(sampled.avgMicros() > 0, "time was measured around real item transfer");
            helper.assertValueEqual(selected.timingSnapshot().samples(), 0L, "the selected but idle line was not sampled");
            helper.assertValueEqual(guestLine.timingSnapshot().samples(), 0L, "another owner's line-1 was not sampled");

            var snapshot = DagLineView.snapshot(fixture.owner, fixture.owned);
            var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), fixture.level.registryAccess());
            try {
                LiveLineNetwork.Snapshot.CODEC.encode(buf, snapshot);
                var decoded = LiveLineNetwork.Snapshot.CODEC.decode(buf);
                helper.assertValueEqual(decoded.timing().samples(), 0L, "selected timing preserved as unmeasured");
                helper.assertValueEqual(decoded.overview().getFirst().timing(), sampled, "background timing carried on its own row");
                helper.assertValueEqual(buf.readableBytes(), 0, "v20 payload consumed exactly");
            } finally {
                buf.release();
            }

            var registries = fixture.level.registryAccess();
            var saved = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            helper.assertValueEqual(saved.find(fixture.owner.getUUID(), line.id).timingSnapshot().samples(), 0L,
                    "saved resume intent does not persist the samples");

            LiveLineService.selectLine(fixture.data, fixture.owned, line.id);
            helper.assertValueEqual(line.timingSnapshot(), sampled, "selection does not reset timing");
            helper.assertValueEqual(FactoryControllerGameTests.edit(fixture.owner, line, DagNetwork.Op.REMOVE_EDGE, 0, -1).diagnostic(),
                    "ok", "unbind the item edge");
            helper.assertValueEqual(line.timingSnapshot().samples(), 0L, "edge removal immediately drops the timing");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertDelivery(320, 0);

            helper.assertValueEqual(FactoryControllerGameTests.edit(fixture.owner, line, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(),
                    "ok", "reconnect the edge");
            helper.assertTrue(FactoryControllerGameTests.startItems(fixture.owner, fixture.data, line), "new edge is runnable");
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertDelivery(64, 0);
            LiveLineService.stop(fixture.data, line);
            helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "reconnect starts fresh; manual stop preserves timing");
            helper.assertValueEqual(LiveLineService.manageLine(fixture.data, fixture.owned, Action.DELETE_LINE),
                    "line_deleted", "delete the paused line");
            helper.assertValueEqual(line.timingSnapshot().samples(), 0L, "deletion releases even a retained line reference");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void offlineEnergyAndFluidAreSampledAndUnbindingEitherDropsTheOldWindow(GameTestHelper helper) {
        try (var fixture = new Fixture(helper, 80_000, 12_000)) {
            var line = fixture.owned.active();
            fixture.bindMedia(line, ENERGY);
            fixture.enableResume(line);
            var server = fixture.level.getServer();
            fixture.start(line);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 32_768);
            helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "actual FE-only turn is sampled");

            fixture.bindMedia(line, FLUID);
            fixture.start(line);
            fixture.owned.create();
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 65_536);
            helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 8000, "the nonselected fluid link actually transferred");
            helper.assertValueEqual(fixture.from.fluid().getFluidAmount(), 4000, "the first fluid turn is conserved");
            helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "FE and fluid share one sample after graph edit");
            helper.assertValueEqual(fixture.owned.active().timingSnapshot().samples(), 0L, "the selected line is untouched");

            LiveLineService.selectLine(fixture.data, fixture.owned, line.id);
            helper.assertValueEqual(FactoryControllerGameTests.edit(fixture.owner, line, DagNetwork.Op.REMOVE_EDGE, 0, -1).diagnostic(),
                    "ok", "remove the energy edge");
            helper.assertValueEqual(line.timingSnapshot().samples(), 0L, "unbinding FE invalidates the old combined window");
            fixture.start(line);
            FactoryScheduler.runInterval(server, List.of());
            fixture.assertStock(32, 65_536);
            helper.assertValueEqual(fixture.to.fluid().getFluidAmount(), 12_000, "fluid continues without FE");
            helper.assertValueEqual(fixture.from.fluid().getFluidAmount(), 0, "the final fluid turn is conserved");
            helper.assertValueEqual(line.timingSnapshot().samples(), 1L, "fluid alone creates a fresh sample");

            helper.assertValueEqual(FactoryControllerGameTests.edit(fixture.owner, line, DagNetwork.Op.REMOVE_EDGE, 1, -1).diagnostic(),
                    "ok", "remove the fluid edge");
            DagLineView.snapshot(fixture.owner, fixture.owned);
            FactoryScheduler.runInterval(server, List.of());
            helper.assertValueEqual(line.timingSnapshot().samples(), 0L, "neither observation nor cleared ports creates a sample");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void worldUnloadDiscardsOnlyItsSamplesAndServerStopDiscardsTheRest(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var original = fixture.owned.active();
            fixture.bindItems(original, fixture.source, fixture.target);
            fixture.enableResume(original);
            helper.assertTrue(FactoryControllerGameTests.startItems(fixture.owner, fixture.data, original), "start overworld item graph");
            var server = fixture.level.getServer();
            var nether = server.getLevel(Level.NETHER);
            var traveler = new Owner(nether, fixture.owner.getGameProfile());
            traveler.permission = 2;
            var data = LiveLineData.get(nether);
            var visiting = data.editLines(traveler.getUUID()).active();
            var from = nether.getSharedSpawnPos().atY(120);
            var to = from.east();
            traveler.setPos(from.getX() + 0.5, from.getY() + 1, from.getZ() + 0.5);
            var oldFrom = nether.getBlockState(from);
            var oldTo = nether.getBlockState(to);
            nether.setBlockAndUpdate(from, Blocks.BARREL.defaultBlockState());
            nether.setBlockAndUpdate(to, Blocks.BARREL.defaultBlockState());
            try {
                helper.assertValueEqual(FactoryControllerGameTests.add(traveler, visiting, from, Direction.NORTH),
                        "ok", "bind visiting input");
                helper.assertValueEqual(FactoryControllerGameTests.add(traveler, visiting, to, Direction.NORTH),
                        "ok", "bind visiting output");
                helper.assertValueEqual(FactoryControllerGameTests.edit(traveler, visiting, DagNetwork.Op.ADD_EDGE, 0, 1).diagnostic(),
                        "ok", "bind visiting edge");
                helper.assertTrue(FactoryControllerGameTests.startItems(traveler, data, visiting), "start visiting item graph");
                FactoryScheduler.runInterval(server, List.of(traveler));
                helper.assertValueEqual(original.timingSnapshot().samples(), 1L, "online in the Nether did not stop the old anchor");
                helper.assertValueEqual(visiting.timingSnapshot().samples(), 1L, "an empty but usable device still costs a scheduling turn");
                FactoryScheduler.onLevelUnload(new LevelEvent.Unload(nether));
                helper.assertValueEqual(visiting.timingSnapshot().samples(), 0L, "unload clears only the departing dimension");
                helper.assertValueEqual(original.timingSnapshot().samples(), 1L, "the other dimension retains its own sample");
                FactoryScheduler.onServerStopped(new ServerStoppedEvent(server));
                helper.assertValueEqual(original.timingSnapshot().samples(), 0L, "shutdown drops all remaining timing");
            } finally {
                LiveLineService.stop(data, visiting);
                nether.setBlockAndUpdate(from, oldFrom);
                nether.setBlockAndUpdate(to, oldTo);
            }
            helper.succeed();
        }
    }
}
