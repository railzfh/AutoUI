package dev.autoui.logistics;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.PagedWire.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class PagedWireTest {
    private static final UUID R1 = new UUID(0, 1), R2 = new UUID(0, 2), TICKET = new UUID(0, 3);
    private static final String WORLD = "minecraft:overworld", LINE = "line-1";
    private static final HostToken HOST_A = new HostToken(new UUID(0, 4), new UUID(0, 5), ResourceLocation.parse(WORLD));
    private static final HostToken HOST_B = new HostToken(new UUID(0, 6), new UUID(0, 7), ResourceLocation.parse(WORLD));

    @Test
    void onlyCompleteOutOfOrderBatchesPublishInPageOrder() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(wire(page(READ, 1, R1, 2, 3)), 0));
        assertNull(inbox.accept(wire(page(READ, 1, R1, 0, 3)), 1));
        var batch = inbox.accept(wire(page(READ, 1, R1, 1, 3)), 2);
        assertNotNull(batch);
        assertEquals(List.of(0, 1, 2), batch.stream().map(PagedWire.Page::index).toList());
        assertNull(inbox.accept(page(READ, 1, R1, 0, 3), 3));
    }

    @Test
    void newerRevisionObservedOnAnotherLaneDiscardsEvenOutOfOrderOldGraph() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(page(READ, 1, R1, 0, 2), 0));
        assertNull(inbox.accept(page(LIVE, 2, R2, 1, 2), 1));
        assertNull(inbox.accept(page(READ, 1, R1, 1, 2), 2));
        assertFalse(inbox.pending(READ));
        assertNotNull(inbox.accept(page(LIVE, 2, R2, 0, 2), 3));
        assertNull(inbox.accept(page(JUMP, 1, R1, 0, 1), 4));
    }

    @Test
    void revisionsDoNotMakeTwoTelemetryBatchesInterchangeable() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(page(READ, 10, R1, 0, 2), 0));
        assertNull(inbox.accept(page(READ, 11, R1, 1, 2), 1));
        assertNull(inbox.accept(page(READ, 10, R1, 1, 2), 2));
        var batch = inbox.accept(page(READ, 11, R1, 0, 2), 3);
        assertNotNull(batch);
        assertEquals(List.of(11L, 11L), batch.stream().map(PagedWire.Page::sequence).toList());
    }

    @Test
    void duplicateOrMixedIndexPoisonsBatchAndExpiryDoesNotAllowReplay() {
        var inbox = new PagedWire.Inbox();
        var first = page(READ, 1, R1, 0, 2);
        assertNull(inbox.accept(first, 0));
        assertNull(inbox.accept(first, 1));
        assertNull(inbox.accept(page(READ, 1, R1, 1, 2), 2));
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 2, R1, 0, 2), 3));
        assertNull(inbox.accept(page(READ, 2, R1, 1, 3), 4));
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 3, R1, 0, 2), 5));
        inbox.expire(5 + PagedWire.IDLE_TICKS);
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 3, R1, 1, 2), 5 + PagedWire.IDLE_TICKS));
        assertNotNull(inbox.accept(page(READ, 4, R1, 0, 1), 6 + PagedWire.IDLE_TICKS));
    }

    @Test
    void wireRejectsPacketBytesCountAndIndexBeforeReadingABody() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeZero(PagedWire.MAX_PAGE_BYTES + 1);
            assertThrows(DecoderException.class, () -> PagedWire.Page.CODEC.decode(buf));
            assertEquals(0, buf.readerIndex());
            for (int[] invalid : List.of(new int[]{1, 1, 1}, new int[]{0, 999999, 1},
                    new int[]{0, 1, PagedWire.MAX_PAGE_ENTRIES + 1})) {
                buf.clear();
                buf.writeEnum(LIVE).writeLong(1);
                HostToken.CODEC.encode(buf, HOST_A);
                LiveLineNetwork.writeLineId(buf, LINE);
                buf.writeBoolean(true).writeUUID(R1);
                buf.writeBoolean(false).writeVarInt(invalid[0]).writeVarInt(invalid[1]).writeVarInt(invalid[2]);
                assertThrows(DecoderException.class, () -> PagedWire.Page.CODEC.decode(buf));
                assertEquals(0, buf.readableBytes());
            }
        } finally {
            buf.release();
        }
    }

    @Test
    void v28RejectsAnOtherwiseValidUnboundV27Page() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeEnum(LIVE).writeLong(1).writeUtf(WORLD);
            LiveLineNetwork.writeLineId(buf, LINE);
            buf.writeBoolean(true).writeUUID(R1);
            buf.writeBoolean(false).writeVarInt(0).writeVarInt(1).writeVarInt(1).writeByte(0);
            assertThrows(DecoderException.class, () -> PagedWire.Page.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void sameLineAndRevisionCannotFinishAPageBatchFromAnotherHostOrSession() {
        for (var other : List.of(HOST_B, new HostToken(HOST_A.hostId(), HOST_B.sessionId(), HOST_A.dimension()),
                new HostToken(HOST_A.hostId(), HOST_A.sessionId(), ResourceLocation.withDefaultNamespace("the_nether")))) {
            var inbox = new PagedWire.Inbox();
            assertNull(inbox.accept(wire(page(READ, 1, HOST_A, R1, 0, 2)), 0));
            assertNull(inbox.accept(wire(page(READ, 1, other, R1, 1, 2)), 1));
            assertFalse(inbox.pending(READ));
            var complete = inbox.accept(wire(page(READ, 2, other, R1, 0, 1)), 2);
            assertNotNull(complete);
            assertEquals(other, complete.getFirst().host());
        }
    }

    @Test
    void switchingHostsDropsThePriorReadEvenWhenBothHaveLineOne() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(page(READ, 1, HOST_A, R1, 0, 2), 0));
        assertNotNull(inbox.accept(page(LIVE, 2, HOST_B, R1, 0, 1), 1));
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 1, HOST_A, R1, 1, 2), 2));
    }

    @Test
    void wandAndConsoleWithTheSameLineDoNotInvalidateEachOther() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(page(READ, 1, HOST_A, R1, 0, 2), 0));
        assertNull(inbox.accept(page(WAND, 2, HOST_B, R2, 0, 2), 1));
        assertNotNull(inbox.accept(page(LIVE, 3, HOST_A, R1, 0, 1), 2));
        assertNotNull(inbox.accept(page(READ, 1, HOST_A, R1, 1, 2), 3));
        assertNotNull(inbox.accept(page(WAND, 2, HOST_B, R2, 1, 2), 4));
    }

    @Test
    void staleHostOfferCannotEraseTheAuthorizedTransferInItsLane() {
        var outbox = new PagedNetwork.Outbox<String>();
        try (var builder = new PagedWire.Builder()) {
            builder.add(buf -> buf.writeZero(18_000));
            builder.add(buf -> buf.writeZero(18_000));
            var batch = builder.finish();
            var received = new ArrayList<Integer>();
            assertTrue(outbox.offer("actor", READ, HOST_B, LINE, R2, batch, 1,
                    () -> true, () -> true, null, received::add, failure -> fail(failure.toString())));
            assertFalse(outbox.offer("actor", READ, HOST_A, LINE, R1, batch, 1,
                    () -> false, () -> true, null, index -> fail("stale page sent"), failure -> fail(failure.toString())));
            outbox.pump(2);
            assertEquals(List.of(0, 1), received);
        }
    }

    @Test
    void clientRejectsOversizedAggregateEvenIfEveryPageFits() {
        var inbox = new PagedWire.Inbox();
        var body = new byte[20_000];
        for (int index = 0; index < 511 && (index == 0 || inbox.pending(LIVE)); index++) {
            assertNull(inbox.accept(new PagedWire.Page(LIVE, 1, HOST_A, LINE, R1, null, index, 512, 128, body), 1));
        }
        assertFalse(inbox.pending(LIVE), "the declared maximum page count is not also a memory allowance");
        assertNull(inbox.accept(new PagedWire.Page(LIVE, 1, HOST_A, LINE, R1, null, 511, 512, 1, body), 1));
    }

    @Test
    void lineSwitchAndClosingTheReadSessionDoNotKeepPartialPages() {
        var inbox = new PagedWire.Inbox();
        assertNull(inbox.accept(page(READ, 1, R1, 0, 2), 0));
        var nextLine = new PagedWire.Page(LIVE, 2, HOST_A, "line-2", R2, null, 1, 2, 1, new byte[]{1});
        assertNull(inbox.accept(nextLine, 1));
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 1, R1, 1, 2), 2));
        var read = new PagedWire.Page(READ, 3, HOST_A, "line-2", R2, TICKET, 0, 2, 1, new byte[]{1});
        assertNull(inbox.accept(read, 3));
        inbox.cancel(READ);
        assertNull(inbox.accept(new PagedWire.Page(READ, 3, HOST_A, "line-2", R2, TICKET, 1, 2, 1, new byte[]{2}), 4));
        assertFalse(inbox.pending(READ));
    }

    @Test
    void compactLiveStatusAllowsOnlyTheMatchingGraphAndCannotReopenAnExpiredBatch() {
        var inbox = new PagedWire.Inbox();
        var pending = new PagedWire.Control(page(LIVE, 11, R1, 0, 1), PagedWire.GraphState.PENDING);
        assertEquals(PagedWire.Inbox.ControlAcceptance.ACCEPT, inbox.acceptControl(pending, 1));
        assertNull(inbox.accept(page(LIVE, 11, R1, 1, 2), 2));
        var complete = inbox.accept(page(LIVE, 11, R1, 0, 2), 3);
        assertNotNull(complete);
        assertEquals(PagedWire.Inbox.ControlAcceptance.IGNORE, inbox.acceptControl(pending, 4));

        var later = new PagedWire.Control(page(LIVE, 12, R2, 0, 1), PagedWire.GraphState.PENDING);
        assertEquals(PagedWire.Inbox.ControlAcceptance.ACCEPT, inbox.acceptControl(later, 5));
        inbox.expire(53);
        assertFalse(inbox.pending(LIVE));
        assertEquals(PagedWire.Inbox.ControlAcceptance.IGNORE, inbox.acceptControl(later, 53));
        assertNull(inbox.accept(page(LIVE, 12, R2, 0, 2), 54));
    }

    @Test
    void compactDenialClosesTheOldAuthorityEvenWhenItAbortsTheSameLiveSequence() {
        var inbox = new PagedWire.Inbox();
        var pending = new PagedWire.Control(page(LIVE, 5, R1, 0, 1), PagedWire.GraphState.PENDING);
        assertEquals(PagedWire.Inbox.ControlAcceptance.ACCEPT, inbox.acceptControl(pending, 1));
        var denied = new PagedWire.Page(LIVE, 5, HOST_A, null, null, null, 0, 1, 1, new byte[]{0});
        assertEquals(PagedWire.Inbox.ControlAcceptance.ACCEPT,
                inbox.acceptControl(new PagedWire.Control(denied, PagedWire.GraphState.COMPLETE), 2));
        assertNull(inbox.accept(page(READ, 4, R1, 0, 1), 3));
        assertEquals(PagedWire.Inbox.ControlAcceptance.STALE,
                inbox.acceptControl(new PagedWire.Control(page(EDIT, 3, R1, 0, 1), PagedWire.GraphState.PENDING), 3));
    }

    @Test
    void trickleProgressCannotKeepAnIncompleteBatchForever() {
        var inbox = new PagedWire.Inbox();
        int deadline = PagedWire.hardTicks(10);
        int i = 0;
        for (int tick = 0; tick < deadline; tick += 40) {
            assertNull(inbox.accept(page(READ, 1, R1, i++, 10), tick));
            assertTrue(inbox.pending(READ));
        }
        inbox.expire(deadline - 1);
        assertTrue(inbox.pending(READ));
        inbox.expire(deadline);
        assertFalse(inbox.pending(READ));
        assertNull(inbox.accept(page(READ, 1, R1, i, 10), deadline + 1));
    }

    @Test
    void packingUsesActualBytesAndCountAndNeverCreatesAnOverweightPage() {
        try (var builder = new PagedWire.Builder()) {
            builder.add(buf -> buf.writeZero(18_000));
            builder.add(buf -> buf.writeZero(18_000));
            for (int i = 0; i < 256; i++) builder.add(buf -> buf.writeByte(1));
            var batch = builder.finish();
            assertEquals(4, batch.size());
            int entries = 0;
            for (int index = 0; index < batch.size(); index++) {
                var page = batch.page(LIVE, 1, HOST_A, LINE, R1, null, index);
                assertEquals(page.entries(), wire(page).entries());
                entries += page.entries();
            }
            assertEquals(258, entries);
        }
        try (var builder = new PagedWire.Builder()) {
            assertThrows(IllegalArgumentException.class, () -> builder.add(buf -> buf.writeZero(PagedWire.MAX_PAGE_BYTES)));
        }
    }

    private static PagedWire.Page page(PagedWire.Kind kind, long seq, UUID rev, int index, int total) {
        return page(kind, seq, HOST_A, rev, index, total);
    }

    private static PagedWire.Page page(PagedWire.Kind kind, long seq, HostToken host, UUID rev, int index, int total) {
        return new PagedWire.Page(kind, seq, host, LINE, rev, kind == LIVE || kind == WAND ? null : TICKET,
                index, total, 1, new byte[]{(byte) index});
    }

    private static PagedWire.Page wire(PagedWire.Page page) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            PagedWire.Page.CODEC.encode(buf, page);
            assertTrue(buf.readableBytes() <= PagedWire.MAX_PAGE_BYTES);
            return PagedWire.Page.CODEC.decode(buf);
        } finally {
            buf.release();
        }
    }
}
