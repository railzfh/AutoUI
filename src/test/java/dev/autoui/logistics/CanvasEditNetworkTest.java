package dev.autoui.logistics;

import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import dev.autoui.logistics.productivity.CanvasEditNetwork.*;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.LiveLineProtocolTest.HOST;
import static org.junit.jupiter.api.Assertions.*;

class CanvasEditNetworkTest {
    private static final String LINE = "line-4";
    private static final UUID CALL = new UUID(1, 2), VERSION = new UUID(3, 4), TOKEN = new UUID(5, 6);

    @Test
    void writesCarryARevisionAndPasteCarriesOnlyAServerTokenAndTarget() {
        for (var edit : List.of(new Apply(new DagNetwork.Request(LINE, DagNetwork.Op.REMOVE_NODE, 1024, -1)),
                new Move(Integer.MAX_VALUE, new CanvasPosition(4096, 0)), new AutoLayout(), new Copy(65_536), new Paste(1_000_000, TOKEN),
                new Restore(TOKEN), new Run(false))) {
            var request = new Request(HOST, CALL, LINE, VERSION, edit);
            var buffer = new FriendlyByteBuf(Unpooled.buffer());
            try {
                Request.CODEC.encode(buffer, request);
                assertEquals(request, Request.CODEC.decode(buffer));
                assertFalse(buffer.isReadable());
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void rejectsOutOfBoundsCanvasCoordinatesAndTrailingClientData() {
        var request = new Request(HOST, CALL, LINE, VERSION, new Move(0, new CanvasPosition(1, 0)));
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            Request.CODEC.encode(buffer, request);
            buffer.setShort(buffer.writerIndex() - 2, 4097);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buffer));
            buffer.clear();
            Request.CODEC.encode(buffer, request);
            buffer.writeByte(0);
            assertThrows(DecoderException.class, () -> Request.CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
    }

    @Test
    void rejectsAnInnerOperationAimedAtAnotherLine() {
        assertThrows(IllegalArgumentException.class, () -> new Request(HOST, CALL, LINE, VERSION,
                new Apply(new DagNetwork.Request("line-5", DagNetwork.Op.REMOVE_NODE, 0, -1))));
    }

    @Test
    void receiptUsesTheSameSnapshotPositionAndRevisionAsOrdinaryGraphReads() {
        var layout = new CanvasPosition(2500, 1740);
        var node = new DagNetwork.NodeView(0, "Barrel", BlockPos.ZERO, ResourceLocation.withDefaultNamespace("barrel"),
                Direction.NORTH, Direction.NORTH, List.of(), false, ParallelDispatchMode.ROUND_ROBIN,
                List.of(new DagNetwork.MemberView(0, BlockPos.ZERO, "healthy")), List.of(), layout);
        var view = new DagNetwork.Reply(LINE, false, List.of(node), List.of(), "ok",
                ExecutionProfile.DEFAULT, -1, -1, -1, VERSION);
        var receipt = new Result(CALL, view, new Step(TOKEN, new UUID(7, 8)), null);
        var batch = DagGraphPages.reply(view, receipt);
        var page = batch.page(PagedWire.Kind.EDIT, 1, HOST, LINE, VERSION, CALL, 0);
        var decoded = DagGraphPages.decode(List.of(page), RegistryAccess.EMPTY).receipt();
        assertEquals(receipt, decoded);
        assertEquals(layout, decoded.view().graph().position(0));
    }
}
