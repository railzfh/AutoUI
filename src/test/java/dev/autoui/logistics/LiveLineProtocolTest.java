package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import dev.autoui.logistics.telemetry.LineTelemetry.RateSnapshot;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveLineProtocolTest {
    static final HostToken HOST = new HostToken(new UUID(8, 28), new UUID(9, 28),
            ResourceLocation.withDefaultNamespace("overworld"));

    @Test
    void v29UsesTheSameHostBoundPagedChannelForAllLiveViews() {
        var channels = List.of(LiveLineNetwork.Request.ID, PagedWire.Page.ID, LiveLineNetwork.OpenConsolePayload.ID,
                LiveLineNetwork.RenameLineRequest.ID, LiveLineNetwork.SelectLineRequest.ID);
        assertEquals("29", LiveLineNetwork.PROTOCOL);
        assertEquals(List.of("autoui:line_request_v29", "autoui:view_page_v29", "autoui:open_console_v29",
                        "autoui:rename_line_v29", "autoui:select_line_v29"),
                channels.stream().map(CustomPacketPayload.Type::id).map(Object::toString).toList());
    }

    @Test
    void aRunningButBlockedLineRoundTripsItsBindingsAndDiagnostics() {
        var source = new NodeView(3, "Supply", new BlockPos(5, 80, 9), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN, List.of(new DagGraph.Port(3, FLUID, 2)));
        var target = new NodeView(7, "Output", new BlockPos(6, 80, 9), ResourceLocation.withDefaultNamespace("barrel"),
                Direction.WEST, Direction.EAST, List.of(new DagGraph.Port(7, FLUID, 5)));
        var edge = new EdgeView(10, 3, 7, List.of("minecraft:water#" + "c".repeat(64)), true, -1, "held", 3, FLUID, 2, 5,
                EdgeRole.OVERFLOW, 3, new ThresholdRule(ThresholdRule.Mode.SOURCE_ABOVE, ThresholdRule.Unit.PERCENT, 80));
        var timing = new LineTimingSnapshot(3, 45, 45, 45, 60, 0.125);
        var profile = new ExecutionProfile(2, 1, 2, Set.of(FLUID), false, false, 4, 0, 100, 0, 60, 32, 64);
        var snap = new Snapshot(new LineSelection("line-2", "Foundry", 1, 2, false), true, false,
                BlockingReason.INACCESSIBLE, 7, 10, List.of(source, target), List.of(edge), 2,
                new RateSnapshot(0, 16, 2),
                List.of(new LineOverview("line-1", "Idle", false, false, 0, LineTimingSnapshot.EMPTY),
                        new LineOverview("line-2", "Foundry", true, true, 16, timing)),
                profile, new BlockPos(5, 79, 0), true, true, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Snapshot.CODEC.encode(buf, snap);
            var decoded = Snapshot.CODEC.decode(buf);
            assertEquals(snap, decoded);
            assertEquals(profile, decoded.profile());
            assertEquals(7, decoded.blockedNode());
            assertEquals(10, decoded.blockedEdge());
            assertEquals(timing, decoded.timing());
            assertTrue(decoded.canStop());
            assertFalse(decoded.resumePending());
            assertEquals(0, buf.readableBytes());
            var denied = Snapshot.empty(BlockingReason.CONTROLLER_REQUIRED, null);
            Snapshot.CODEC.encode(buf, denied);
            assertEquals(denied, Snapshot.CODEC.decode(buf));
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test
    void blockedResumeIntentRoundTripsAndOffersStopOnlyWhilePending() {
        var pending = blockedSnapshot(false, true, true);
        var paused = blockedSnapshot(false, true, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Snapshot.CODEC.encode(buf, pending);
            var decoded = Snapshot.CODEC.decode(buf);
            assertEquals(pending, decoded);
            assertTrue(decoded.canStop());
            assertFalse(decoded.runnable());
            Snapshot.CODEC.encode(buf, paused);
            var stopped = Snapshot.CODEC.decode(buf);
            assertEquals(paused, stopped);
            assertFalse(stopped.canStop());
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test
    void acceptsPowerWaitWithoutAutoResumeButRejectsWaitingWhileRunningOrWithoutASelection() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> Snapshot.CODEC.encode(buf, blockedSnapshot(true, true, true)));
            buf.clear();
            var noPower = blockedSnapshot(false, false, true, BlockingReason.NO_POWER);
            Snapshot.CODEC.encode(buf, noPower);
            assertEquals(noPower, Snapshot.CODEC.decode(buf));
            for (var snap : List.of(blockedSnapshot(true, true, false), Snapshot.empty(BlockingReason.CONTROLLER_REQUIRED, null))) {
                buf.clear();
                Snapshot.CODEC.encode(buf, snap);
                buf.setBoolean(buf.writerIndex() - 1, true);
                assertThrows(DecoderException.class, () -> Snapshot.CODEC.decode(buf));
            }
        } finally {
            buf.release();
        }
    }

    private static Snapshot blockedSnapshot(boolean running, boolean autoResume, boolean resumePending) {
        return blockedSnapshot(running, autoResume, resumePending, BlockingReason.MISSING);
    }

    private static Snapshot blockedSnapshot(boolean running, boolean autoResume, boolean resumePending, BlockingReason reason) {
        return new Snapshot(new LineSelection("line-1", "Foundry", 0, 1, false), running, false,
                reason, -1, -1, List.of(), List.of(), 0, RateSnapshot.EMPTY,
                List.of(new LineOverview("line-1", "Foundry", running, false, 0, LineTimingSnapshot.EMPTY)),
                ExecutionProfile.DEFAULT, new BlockPos(5, 79, 0), true, autoResume, resumePending);
    }

    @Test
    void rejectsUnknownBlockingReasonsAndWritesWithoutALineId() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeBoolean(false).writeBoolean(false).writeBoolean(false);
            buf.writeVarInt(255);
            assertThrows(DecoderException.class, () -> Snapshot.CODEC.decode(buf));
            buf.clear();
            buf.writeEnum(Action.START).writeBoolean(false);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.Request.CODEC.decode(buf));
            buf.clear();
            var sync = new LiveLineNetwork.Request(HOST, Action.SYNC, null);
            LiveLineNetwork.Request.CODEC.encode(buf, sync);
            assertEquals(sync, LiveLineNetwork.Request.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void lineActionsRejectTrailingDataAndRequireIdsForTargetedWrites() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            LiveLineNetwork.Request.CODEC.encode(buf, new LiveLineNetwork.Request(HOST, Action.SYNC, null));
            buf.writeByte(0);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.Request.CODEC.decode(buf));
            buf.clear();
            buf.writeBoolean(false);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.SelectLineRequest.CODEC.decode(buf));
            buf.clear();
            buf.writeBoolean(false).writeUtf("Factory");
            assertThrows(DecoderException.class, () -> LiveLineNetwork.RenameLineRequest.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void maximumSnapshotWithFullOverviewFitsTheClientboundBudget() {
        var timing = new LineTimingSnapshot(Long.MAX_VALUE, Long.MAX_VALUE, 0, Long.MAX_VALUE, Long.MAX_VALUE, 0);
        var overview = IntStream.range(0, 8)
                .mapToObj(i -> new LineOverview("line-" + (Long.MAX_VALUE - i), "\u0800".repeat(32), true, true, 0, timing))
                .toList();
        var first = overview.getFirst();
        var max = new Snapshot(new LineSelection(first.id(), first.name(), 0, 8, true), true, false,
                BlockingReason.MISSING, -1, -1, DagNetworkTest.maximumHandoffNodes(), DagNetworkTest.maximumEdges(),
                Integer.MAX_VALUE, RateSnapshot.EMPTY, overview, DagNetworkTest.widestHandoffProfile(),
                BlockPos.ZERO, true, true, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Snapshot.CODEC.encode(buf, max);
            assertTrue(buf.readableBytes() > 192 * 1024 && buf.readableBytes() <= 256 * 1024);
            assertEquals(max, Snapshot.CODEC.decode(buf));
            assertEquals(0, buf.readableBytes());
            buf.writeZero(256 * 1024 + 1);
            assertThrows(DecoderException.class, () -> Snapshot.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void compactControlFitsAllEightWideNamedLinesWithTimingAndPreservesResumeIntent() {
        var timing = new LineTimingSnapshot(Long.MAX_VALUE, Long.MAX_VALUE, 0, Long.MAX_VALUE, Long.MAX_VALUE, 0);
        var overview = IntStream.range(0, 8)
                .mapToObj(i -> new LineOverview("line-" + (Long.MAX_VALUE - i), "\u0800".repeat(32), false, true, 0, timing))
                .toList();
        var first = overview.getFirst();
        var revision = new UUID(0, 1);
        var host = new HostToken(HOST.hostId(), HOST.sessionId(), ResourceLocation.parse("mod:" + "a".repeat(124)));
        var descriptor = new LiveLineNetwork.HostView(host, BlockPos.ZERO, "\u0800".repeat(32), ControllerRole.OWNER);
        var expected = new Snapshot(new LineSelection(first.id(), first.name(), 0, 8, true), false, false,
                BlockingReason.MISSING, -1, -1, List.of(), List.of(), 18, RateSnapshot.EMPTY, overview,
                DagNetworkTest.widestHandoffProfile(), BlockPos.ZERO, true, true, true, revision, PagedWire.GraphState.LIMIT,
                descriptor);
        var page = DagGraphPages.live(expected).page(PagedWire.Kind.LIVE, 1, host,
                first.id(), revision, null, 0);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            PagedWire.Control.CODEC.encode(buf, new PagedWire.Control(page, expected.graphState()));
            assertTrue(buf.readableBytes() <= PagedWire.MAX_CONTROL_BYTES);
            var decoded = DagGraphPages.decodeControl(PagedWire.Control.CODEC.decode(buf),
                    net.minecraft.core.RegistryAccess.EMPTY).live();
            assertEquals(expected, decoded);
            assertTrue(decoded.canStop());
            assertFalse(decoded.running());
            assertFalse(decoded.hasTopology());
        } finally {
            buf.release();
        }
    }

    @Test
    void consoleOpenCarriesThePhysicalHostAndCannotDecodeLegacyEmptyOpen() {
        var host = new HostToken(HOST.hostId(), HOST.sessionId(), ResourceLocation.withDefaultNamespace("the_nether"));
        var view = new LiveLineNetwork.HostView(host, new BlockPos(-7, 63, 5), "Nether Works", ControllerRole.VIEWER);
        var open = new LiveLineNetwork.OpenConsolePayload(view);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            assertThrows(DecoderException.class, () -> LiveLineNetwork.OpenConsolePayload.CODEC.decode(buf));
            LiveLineNetwork.OpenConsolePayload.CODEC.encode(buf, open);
            assertEquals(open, LiveLineNetwork.OpenConsolePayload.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void rejectsForgedProfileBitsAndExpandedCapsBeforeReadingTheTopology() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            // Unselected and blocked, with no location, followed by the execution profile.
            buf.writeBoolean(false).writeBoolean(false).writeBoolean(false);
            buf.writeEnum(BlockingReason.CONTROLLER_REQUIRED).writeVarInt(-1).writeVarInt(-1);
            int profile = buf.writerIndex();
            DagNetwork.PROFILE_CODEC.encode(buf, DagNetworkTest.widestHandoffProfile());
            int newLimits = buf.writerIndex() - profile - 5;
            for (int[] forged : List.of(new int[] {3, 16}, new int[] {4, 2}, new int[] {5, 2},
                    new int[] {6, 9}, new int[] {newLimits, 65}, new int[] {newLimits + 1, 9})) {
                buf.readerIndex(0);
                int index = profile + forged[0];
                byte original = buf.getByte(index);
                buf.setByte(index, forged[1]);
                var failure = assertThrows(DecoderException.class, () -> Snapshot.CODEC.decode(buf));
                assertTrue(failure.getMessage().contains("execution profile"));
                buf.setByte(index, original);
            }
        } finally {
            buf.release();
        }
    }

    @Test
    void sharedProfileCodecConsumesChemicalAndBackoffLimitsAndRejectsMalformedValues() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int[] limits : new int[][] {{321, 4}, {128_001, 4}, {-1, 4}, {321, 0}, {321, 9}, {321, 16}}) {
                buf.clear();
                buf.writeVarInt(32).writeVarInt(48).writeVarInt(8).writeVarInt(7)
                        .writeBoolean(true).writeBoolean(true)
                        .writeVarInt(8).writeVarInt(8).writeVarInt(1000).writeVarInt(4096)
                        .writeVarInt(20).writeVarInt(64).writeVarInt(128).writeVarInt(16).writeVarInt(8)
                        .writeVarInt(limits[0]).writeVarInt(limits[1]);
                var encoded = buf.copy();
                try {
                    if (limits[0] == 321 && limits[1] == 4) {
                        var decoded = DagNetwork.PROFILE_CODEC.decode(buf);
                        assertFalse(buf.isReadable(), "both execution limits are part of the profile");
                        assertEquals(321, decoded.chemicalBudgetPerTurn());
                        assertEquals(4, decoded.maxBackoffMultiplier());
                        buf.clear();
                        DagNetwork.PROFILE_CODEC.encode(buf, decoded);
                        assertEquals(encoded, buf, "both settings survive on the wire");
                    } else assertThrows(DecoderException.class, () -> DagNetwork.PROFILE_CODEC.decode(buf));
                } finally {
                    encoded.release();
                }
            }
        } finally {
            buf.release();
        }
    }

    @Test
    void timingWireFormatDistinguishesUnmeasuredFromMeasuredZero() {
        var zero = new LineTimingSnapshot(3, 0, 0, 0, 0, 0);
        var expensive = new LineTimingSnapshot(257, 21_220, 51_000.125, 55_500, 80_000, 102.00025);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = LiveLineNetwork.TIMING_CODEC;
            codec.encode(buf, LineTimingSnapshot.EMPTY);
            codec.encode(buf, zero);
            codec.encode(buf, expensive);
            assertEquals(LineTimingSnapshot.EMPTY, codec.decode(buf));
            assertEquals(zero, codec.decode(buf));
            assertEquals(expensive, codec.decode(buf));
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test
    void rejectsNegativeCountsAndNonFiniteTimesFromTheWire() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeVarLong(-1);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.TIMING_CODEC.decode(buf));
            buf.clear();
            buf.writeVarLong(2).writeVarLong(4);
            buf.writeDouble(Double.NaN);
            buf.writeVarLong(4).writeVarLong(4);
            buf.writeDouble(0);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.TIMING_CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }
}
