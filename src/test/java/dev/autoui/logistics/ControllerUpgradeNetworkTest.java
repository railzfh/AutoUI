package dev.autoui.logistics;

import dev.autoui.logistics.ControllerUpgradeNetwork.Power;
import dev.autoui.logistics.ControllerUpgradeNetwork.Range;
import dev.autoui.logistics.ControllerUpgradeNetwork.Request;
import dev.autoui.logistics.ControllerUpgradeNetwork.Summary;
import dev.autoui.logistics.ControllerUpgradeNetwork.Track;
import dev.autoui.logistics.ControllerUpgradeNetwork.View;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static dev.autoui.logistics.ControllerRole.COLLABORATOR;
import static dev.autoui.logistics.ControllerRole.DENIED;
import static dev.autoui.logistics.ControllerUpgrades.Action.INSTALL_T2;
import static dev.autoui.logistics.ControllerUpgrades.Result.APPLIED;
import static dev.autoui.logistics.ControllerUpgrades.Result.STALE;
import static org.junit.jupiter.api.Assertions.*;

class ControllerUpgradeNetworkTest {
    private final HostToken host = new HostToken(UUID.randomUUID(), UUID.randomUUID(), ResourceLocation.withDefaultNamespace("overworld"));
    private final UUID id = UUID.randomUUID();

    @Test
    void readAndMutationCarryTheFullHostTokenAndCorrelateTheReply() {
        var request = new Request(host, id, 42, 7, INSTALL_T2);
        var read = Request.read(host, id);
        var summary = new Summary(43, 7, new Track(2, 10, 6, 8), new Track(1, 2, 4, 6), new Track(3, 64, 0, 0),
                new Range(2, 16, 32, 64, false, true), 17, new Power(true, 200, 500));
        var receipt = new View(host, id, COLLABORATOR, APPLIED, summary);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Request.CODEC.encode(buffer, request);
            assertEquals(request, Request.CODEC.decode(buffer));
            Request.CODEC.encode(buffer, read);
            assertEquals(read, Request.CODEC.decode(buffer));
            View.CODEC.encode(buffer, receipt);
            assertEquals(receipt, View.CODEC.decode(buffer));
            var redacted = new View(host, id, DENIED, STALE, null);
            View.CODEC.encode(buffer, redacted);
            assertEquals(redacted, View.CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
    }

    @Test
    void malformedOrTrailingBytesAreNotTreatedAsARead() {
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            HostToken.CODEC.encode(buffer, host);
            buffer.writeUUID(id).writeLong(-1).writeLong(-1).writeByte(0xff);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buffer));
            buffer.clear();
            Request.CODEC.encode(buffer, Request.read(host, id));
            buffer.writeByte(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buffer));
            buffer.clear();
            buffer.writeZero(HostToken.MAX_WIRE_BYTES + 100);
            assertThrows(DecoderException.class, () -> View.CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
        assertThrows(IllegalArgumentException.class, () -> new Request(host, id, -1, 7, INSTALL_T2));
    }

    @Test
    void aLateReadOrLowerRevisionCannotReplaceTheCurrentReceipt() {
        var oldRead = Request.read(host, UUID.randomUUID());
        var pending = Request.read(host, id);
        var current = new View(host, UUID.randomUUID(), COLLABORATOR, APPLIED, summary(10));
        assertFalse(ControllerUpgradeNetwork.accepts(pending, current, new View(host, oldRead.requestId(), COLLABORATOR, null, summary(10))));
        assertFalse(ControllerUpgradeNetwork.accepts(pending, current, new View(host, id, COLLABORATOR, null, summary(9))));
        assertTrue(ControllerUpgradeNetwork.accepts(pending, current, new View(host, id, COLLABORATOR, null, summary(10))));
        assertTrue(ControllerUpgradeNetwork.accepts(pending, current, new View(host, id, DENIED, STALE, null)));
    }

    private Summary summary(long revision) {
        return new Summary(revision, 7, new Track(0, 20, 15, 6), new Track(1, 2, 4, 4), new Track(3, 64, 0, 0),
                new Range(1, 16, 32, 64, true, true), 7, new Power(false, 0, 0));
    }
}
