package dev.autoui.logistics;

import dev.autoui.logistics.productivity.CanvasEditNetwork.Ticket;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilterCodec;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.InventoryFilterSample;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

/** A dedicated compare-and-set edit. The client selects rules; only the server may supply a new patch. */
public final class DagFilterNetwork {
    private static final MediaType[] MEDIA = MediaType.values();
    private static final int UUID_BYTES = 2 * Long.BYTES;
    private static final int SAMPLE_BYTES = 2 + 3 + DagGraph.MAX_ITEM_ID_LENGTH + InventoryFilterSample.HASH_LENGTH;
    private static final int MAX_REQUEST_BYTES = HostToken.MAX_WIRE_BYTES + 2 * UUID_BYTES + 1 + LiveLineNetwork.MAX_LINE_ID_LENGTH
            + 3 * 5 + EdgeFilterCodec.MAX_SELECTION_BYTES + SAMPLE_BYTES;

    private DagFilterNetwork() {}

    public record Request(HostToken host, UUID id, String line, int edge, MediaType media, UUID expected, Selection selection,
                          boolean captureHeld, InventoryFilterSample.Source sample) implements CustomPacketPayload {
        public Request(UUID id, String line, int edge, MediaType media, UUID expected, Selection selection,
                       boolean captureHeld) {
            this(LiveLineNetwork.hostToken(), id, line, edge, media, expected, selection, captureHeld, null);
        }

        public Request(UUID id, String line, int edge, MediaType media, UUID expected, Selection selection,
                       boolean captureHeld, InventoryFilterSample.Source sample) {
            this(LiveLineNetwork.hostToken(), id, line, edge, media, expected, selection, captureHeld, sample);
        }

        public Request(HostToken host, UUID id, String line, int edge, MediaType media, UUID expected, Selection selection,
                       boolean captureHeld) {
            this(host, id, line, edge, media, expected, selection, captureHeld, null);
        }

        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("dag_filter_edit"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((buf, request) -> {
            if (!request.valid()) throw new IllegalArgumentException("Invalid filter edit");
            HostToken.CODEC.encode(buf, request.host());
            buf.writeUUID(request.id()).writeUtf(request.line(), LiveLineNetwork.MAX_LINE_ID_LENGTH)
                    .writeVarInt(request.edge()).writeEnum(request.media()).writeUUID(request.expected());
            buf.writeByte(request.sample() != null ? 2 : request.captureHeld() ? 1 : 0);
            if (request.sample() != null) {
                var sample = request.sample();
                buf.writeByte(sample.slot()).writeByte(sample.tank());
                buf.writeUtf(sample.id().toString(), DagGraph.MAX_ITEM_ID_LENGTH);
                buf.writeUtf(sample.hash(), InventoryFilterSample.HASH_LENGTH);
            }
            try {
                EdgeFilterCodec.writeSelection(new ByteBufOutputStream(buf), request.selection());
            } catch (IOException impossible) {
                throw new UncheckedIOException(impossible);
            }
        }, buf -> DagNetwork.decodeBounded(buf, MAX_REQUEST_BYTES, "filter edit", input -> {
            var host = HostToken.CODEC.decode(input);
            var id = input.readUUID();
            var line = input.readUtf(LiveLineNetwork.MAX_LINE_ID_LENGTH);
            int edge = DagNetwork.readStableId(input, "filter edge");
            var media = MEDIA[DagNetwork.readRange(input, 0, MEDIA.length - 1, "filter medium")];
            var expected = input.readUUID();
            int source = input.readUnsignedByte();
            if (source > 2) throw new DecoderException("Invalid filter sample");
            var sample = source == 2 ? readInventorySample(input) : null;
            try {
                var request = new Request(host, id, line, edge, media, expected,
                        EdgeFilterCodec.readSelection(new ByteBufInputStream(input)), source == 1, sample);
                if (!request.valid()) throw new DecoderException("Invalid filter edit");
                return request;
            } catch (IOException malformed) {
                throw new DecoderException("Invalid filter edit", malformed);
            }
        }));

        private static InventoryFilterSample.Source readInventorySample(FriendlyByteBuf input) {
            int slot = input.readUnsignedByte(), tank = input.readByte();
            String raw = input.readUtf(DagGraph.MAX_ITEM_ID_LENGTH);
            var id = ResourceLocation.tryParse(raw);
            if (id == null || !id.toString().equals(raw)) throw new DecoderException("Invalid filter sample ID");
            return new InventoryFilterSample.Source(slot, tank, id, input.readUtf(InventoryFilterSample.HASH_LENGTH));
        }

        boolean valid() {
            if (host == null || id == null || !LiveLineNetwork.validLineId(line) || edge < 0
                    || media == null || expected == null || selection == null) return false;
            if (sample != null && (captureHeld || !selection.isExact() || !sample.validFor(media))) return false;
            return switch (media) {
                case ITEM, FLUID -> !captureHeld || selection.isExact();
                case CHEMICAL -> !selection.isExact() && (!captureHeld || selection.isEmpty());
                case ENERGY -> false;
            };
        }

        @Override public Type<Request> type() { return ID; }
    }

    static Result apply(ServerPlayer player, Request request) {
        return apply(player, request, GraphWorkQueue.Compiler.DIRECT);
    }

    private static Result apply(ServerPlayer player, Request request, GraphWorkQueue.Compiler compiler) {
        return CanvasEditService.applyExternal(player, new Ticket(request.host(), request.id(), request.line(), request.expected()), compiler,
                (scope, current, profile, budget) -> {
                    var edge = CanvasGraphEdits.edge(current, request.edge());
                    if (edge.type() != request.media()) throw new DagGraphEditing.Refused("filter_conflict");
                    return DagGraphEditing.editFilter(scope, current, edge, request.selection(), request.captureHeld(),
                            request.sample(), profile, budget);
                });
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.ID, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player && LiveLineNetwork.supports(player, PagedWire.Page.ID)) {
                var ticket = new Ticket(request.host(), request.id(), request.line(), request.expected());
                if (!LineRequestLimits.admit(player, LineRequestLimits.Lane.GRAPH_WRITE)) {
                    PagedNetwork.sendEdit(player, request.host(), CanvasEditService.failure(ticket, "throttled"), true);
                    return;
                }
                CanvasEditService.enqueue(player, ticket, false, request.captureHeld(),
                        compiler -> CanvasEditService.deliver(player, request.host(), apply(player, request, compiler)));
            }
        });
    }
}
