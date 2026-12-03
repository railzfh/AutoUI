package dev.autoui.logistics;

import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import dev.autoui.logistics.profiling.LineTimingSnapshot;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LiveLineProtocolTest {
    @Test
    void v16ReplacesEveryChannelSoOldPeersCannotPartlyNegotiateTheProtocol() {
        var channels = List.of(LiveLineNetwork.Request.ID, LiveLineNetwork.Snapshot.ID, LiveLineNetwork.OpenConsolePayload.ID,
                LiveLineNetwork.MemberRequest.ID, LiveLineNetwork.MemberDetails.ID, LiveLineNetwork.RenameLineRequest.ID,
                LiveLineNetwork.SelectLineRequest.ID, LiveLineNetwork.MediaRequest.ID,
                new LiveLineNetwork.MediaReply(MediaKind.ENERGY, MediaLinkService.Edit.UPDATED).type());
        assertEquals(List.of("autoui:line_request_v16", "autoui:line_snapshot_v16", "autoui:open_console_v16",
                        "autoui:group_members_request_v16", "autoui:group_members_v16", "autoui:rename_line_v16",
                        "autoui:select_line_v16", "autoui:line_media_v16", "autoui:line_media_reply_v16"),
                channels.stream().map(CustomPacketPayload.Type::id).map(Object::toString).toList());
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
