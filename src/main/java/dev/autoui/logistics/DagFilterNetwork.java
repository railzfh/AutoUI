package dev.autoui.logistics;

import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Ticket;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilterCodec;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

/** A dedicated compare-and-set edit. The client selects rules; only the server may supply a new patch. */
public final class DagFilterNetwork {
    private static final MediaType[] MEDIA = MediaType.values();
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int MAX_REQUEST_BYTES = 2 * UUID_BYTES + 1 + LiveLineNetwork.MAX_LINE_ID_LENGTH
            + 3 * 5 + EdgeFilterCodec.MAX_SELECTION_BYTES;

    private DagFilterNetwork() {}

    public record Request(UUID id, String line, int edge, MediaType media, UUID expected, Selection selection,
                          boolean captureHeld) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("dag_filter_edit"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid filter edit");
            buf.writeUUID(request.id()).writeUtf(request.line(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                    .writeVarInt(request.edge()).writeEnum(request.media()).writeUUID(request.expected()).writeBoolean(request.captureHeld());
            try {
                EdgeFilterCodec.writeSelection(new ByteBufOutputStream(buf), request.selection());
            } catch (IOException impossible) {
                throw new UncheckedIOException(impossible);
            }
        }, buf -> DagNetwork.decodeBounded(buf, MAX_REQUEST_BYTES, "filter edit", input -> {
            var id = input.readUUID();
            var line = input.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH);
            int edge = DagNetwork.readRange(input, 0, DagGraph.MAX_EDGES - 1, "filter edge");
            var media = MEDIA[DagNetwork.readRange(input, 0, MEDIA.length - 1, "filter medium")];
            var expected = input.readUUID();
            boolean capture = DagNetwork.readFlag(input, "filter sample");
            try {
                var request = new Request(id, line, edge, media, expected,
                        EdgeFilterCodec.readSelection(new ByteBufInputStream(input)), capture);
                if (!request.valid()) throw new DecoderException("Invalid filter edit");
                return request;
            } catch (IOException malformed) {
                throw new DecoderException("Invalid filter edit", malformed);
            }
        }));

        boolean valid() {
            if (id == null || !LiveLineNetwork.validLineId(line) || edge < 0 || edge >= DagGraph.MAX_EDGES
                    || media == null || expected == null || selection == null) return false;
            return switch (media) {
                case ITEM, FLUID -> !captureHeld || selection.isExact();
                case CHEMICAL -> !selection.isExact() && (!captureHeld || selection.isEmpty());
                case ENERGY -> false;
            };
        }

        @Override public Type<Request> type() { return ID; }
    }

    static Result apply(ServerPlayer player, Request request) {
        return CanvasEditService.transactExternal(player, new Ticket(request.id(), request.line(), request.expected()),
                (scope, current, profile) -> {
                    var edge = CanvasGraphEdits.edge(current, request.edge());
                    if (edge.type() != request.media()) throw new DagGraphEditing.Refused("filter_conflict");
                    return DagGraphEditing.editFilter(scope, current, edge, request.selection(), request.captureHeld(), profile);
                });
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && player.connection != null
                    && NetworkRegistry.hasChannel(player.connection, Result.ID.id())) {
                var result = LiveLineService.admitGraphWrite(player) ? apply(player, request)
                        : new Result(request.id(), LiveLineService.emptyReply("throttled"), null, null);
                PacketDistributor.sendToPlayer(player, result);
                if ("ok".equals(result.view().diagnostic())) {
                    LiveLineService.sendSnapshot(player, LiveLineData.get(player.serverLevel()).findLines(player.getUUID()));
                }
            }
        });
    }
}
