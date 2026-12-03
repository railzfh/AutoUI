package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.BlockingReason;
import dev.autoui.logistics.LiveLineNetwork.LineOverview;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.media.MediaSnapshot;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveLineProtocolTest {
    @Test
    void v18ReplacesEveryLiveLineChannelSoOldPeersCannotPartlyNegotiateIt() {
        var channels = List.of(LiveLineNetwork.Request.ID, LiveLineNetwork.Snapshot.ID, LiveLineNetwork.OpenConsolePayload.ID,
                LiveLineNetwork.RenameLineRequest.ID,
                LiveLineNetwork.SelectLineRequest.ID, LiveLineNetwork.MediaRequest.ID,
                new LiveLineNetwork.MediaReply(MediaKind.ENERGY, MediaLinkService.Edit.UPDATED).type());
        assertEquals(List.of("autoui:line_request_v18", "autoui:line_snapshot_v18", "autoui:open_console_v18",
                        "autoui:rename_line_v18", "autoui:select_line_v18", "autoui:line_media_v18", "autoui:line_media_reply_v18"),
                channels.stream().map(CustomPacketPayload.Type::id).map(Object::toString).toList());
    }

    @Test
    void aRunningButBlockedLineRoundTripsItsBindingsAndDiagnostics() {
        var source = new NodeView(3, "Supply", new BlockPos(5, 80, 9), ResourceLocation.withDefaultNamespace("chest"),
                Direction.UP, Direction.DOWN);
        var target = new NodeView(7, "Output", new BlockPos(6, 80, 9), ResourceLocation.withDefaultNamespace("barrel"),
                Direction.WEST, Direction.EAST);
        var edge = new EdgeView(10, 3, 7, List.of("minecraft:iron_ingot"), true, -1, "held", 3);
        var timing = new LineTimingSnapshot(3, 45, 45, 45, 60, 0.125);
        var snap = new Snapshot(new LineSelection("line-2", "Foundry", 1, 2, false), true, false,
                BlockingReason.INACCESSIBLE, 7, 10, List.of(source, target), List.of(edge), 2,
                new RateSnapshot(0, 16, 2),
                List.of(new LineOverview("line-1", "Idle", false, false, 0, LineTimingSnapshot.EMPTY),
                        new LineOverview("line-2", "Foundry", true, true, 16, timing)),
                MediaSnapshot.EMPTY, new BlockPos(5, 79, 0), true, true, false);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Snapshot.CODEC.encode(buf, snap);
            var decoded = Snapshot.CODEC.decode(buf);
            assertEquals(snap, decoded);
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
            Snapshot.CODEC.encode(buf, paused);
            var decoded = Snapshot.CODEC.decode(buf);
            assertEquals(pending, decoded);
            assertTrue(decoded.canStop());
            assertFalse(decoded.runnable());
            var stopped = Snapshot.CODEC.decode(buf);
            assertEquals(paused, stopped);
            assertFalse(stopped.canStop());
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test
    void v18RejectsPendingResumeForRunningOrUnoptedLinesAndWithoutSelection() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> Snapshot.CODEC.encode(buf, blockedSnapshot(true, true, true)));
            assertThrows(IllegalArgumentException.class,
                    () -> Snapshot.CODEC.encode(buf, blockedSnapshot(false, false, true)));
            for (var snap : List.of(blockedSnapshot(true, true, false), blockedSnapshot(false, false, false),
                    Snapshot.empty(BlockingReason.CONTROLLER_REQUIRED, null))) {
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
        return new Snapshot(new LineSelection("line-1", "Foundry", 0, 1, false), running, false,
                BlockingReason.MISSING, -1, -1, List.of(), List.of(), 0, RateSnapshot.EMPTY,
                List.of(new LineOverview("line-1", "Foundry", running, false, 0, LineTimingSnapshot.EMPTY)),
                MediaSnapshot.EMPTY, new BlockPos(5, 79, 0), true, autoResume, resumePending);
    }

    @Test
    void v18RejectsUnknownBlockingReasonsAndWritesWithoutALineId() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeBoolean(false).writeBoolean(false).writeBoolean(false);
            buf.writeVarInt(255);
            assertThrows(DecoderException.class, () -> Snapshot.CODEC.decode(buf));
            buf.clear();
            buf.writeEnum(Action.START).writeBoolean(false);
            assertThrows(DecoderException.class, () -> LiveLineNetwork.Request.CODEC.decode(buf));
            buf.clear();
            var sync = new LiveLineNetwork.Request(Action.SYNC, null);
            LiveLineNetwork.Request.CODEC.encode(buf, sync);
            assertEquals(sync, LiveLineNetwork.Request.CODEC.decode(buf));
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
