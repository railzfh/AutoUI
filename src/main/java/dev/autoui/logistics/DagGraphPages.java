package dev.autoui.logistics;

import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.PagedWire.Batch;
import dev.autoui.logistics.PagedWire.Kind;
import dev.autoui.logistics.PagedWire.Page;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Result;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Step;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Builds logical graph pages for every graph sender, and validates the reconstructed view before publication. */
final class DagGraphPages {
    private static final int HEADER = 0, NODE = 1, EDGE = 2, XRAY = 3;

    private DagGraphPages() {}

    static Batch reply(Reply reply, Result receipt) {
        reply.validateEnvelope();
        try (var pages = new PagedWire.Builder()) {
            pages.add(buf -> {
                buf.writeByte(HEADER).writeBoolean(reply.running());
                DagNetwork.PROFILE_CODEC.encode(buf, reply.profile());
                buf.writeUtf(reply.diagnostic(), 32).writeVarInt(reply.blockedNode()).writeVarInt(reply.blockedEdge())
                        .writeVarInt(reply.focusedNode());
                if (receipt != null) writeReceipt(buf, receipt);
            });
            topology(pages, reply.nodes(), reply.edges());
            reply.xray().forEach((edge, sample) -> pages.add(buf -> {
                buf.writeByte(XRAY);
                DagXrayCodec.writeEntry(buf, edge, sample);
            }));
            return pages.finish();
        }
    }

    static Batch live(Snapshot snap) {
        snap.validate();
        try (var pages = new PagedWire.Builder()) {
            pages.add(buf -> {
                buf.writeByte(HEADER);
                Snapshot.writeMetadata(buf, snap, ignored -> {});
            });
            topology(pages, snap.nodes(), snap.edges());
            return pages.finish();
        }
    }

    private static void topology(PagedWire.Builder pages, List<NodeView> nodes, List<EdgeView> edges) {
        for (var node : nodes) pages.add(buf -> { buf.writeByte(NODE); DagNetwork.writeNode(buf, node); });
        for (var edge : edges) pages.add(buf -> { buf.writeByte(EDGE); DagNetwork.writeEdge(buf, edge); });
    }

    private static void writeReceipt(FriendlyByteBuf buf, Result receipt) {
        var step = receipt.step();
        buf.writeBoolean(step != null);
        if (step != null) buf.writeUUID(step.before()).writeUUID(step.after());
        buf.writeBoolean(receipt.clipboard() != null);
        if (receipt.clipboard() != null) buf.writeUUID(receipt.clipboard());
    }

    static Decoded decode(List<Page> pages, RegistryAccess registries) {
        var input = new Reader(pages.getFirst());
        PagedWire.readRecords(pages, registries, input::read);
        return input.complete();
    }

    record Decoded(Reply reply, Snapshot live, Result receipt) {}

    private static final class Reader {
        private final Page key;
        private final ArrayList<NodeView> nodes = new ArrayList<>();
        private final ArrayList<EdgeView> edges = new ArrayList<>();
        private final HashMap<Integer, EdgeDiagnostic> xray = new HashMap<>();
        private Snapshot live;
        private ExecutionProfile profile;
        private boolean running;
        private String diagnostic;
        private int blockedNode, blockedEdge, focusedNode;
        private Step step;
        private UUID clipboard;
        private int lastTag = HEADER;

        Reader(Page key) { this.key = key; }

        void read(FriendlyByteBuf buf) {
            int tag = buf.readUnsignedByte();
            if (tag < lastTag || (tag == HEADER) != (profile == null)) throw new DecoderException("Misordered graph records");
            lastTag = tag;
            switch (tag) {
                case HEADER -> header(buf);
                case NODE -> {
                    if (nodes.size() >= profile.maxNodes()) throw new DecoderException("Too many graph nodes");
                    nodes.add(DagNetwork.readNode(buf, profile));
                }
                case EDGE -> {
                    if (edges.size() >= profile.maxEdges()) throw new DecoderException("Too many graph edges");
                    edges.add(DagNetwork.readEdge(buf));
                }
                case XRAY -> {
                    if (live != null || xray.size() >= edges.size()) throw new DecoderException("Too many graph samples");
                    DagXrayCodec.readEntry(buf, xray);
                }
                default -> throw new DecoderException("Unknown graph record");
            }
        }

        private void header(FriendlyByteBuf buf) {
            if (key.kind() == Kind.LIVE) {
                live = Snapshot.readMetadata(buf, ignored -> new DagNetwork.Topology(List.of(), List.of()));
                profile = live.profile();
                if (!Objects.equals(live.lineId(), key.line()) || !Objects.equals(live.graphRevision(), key.revision())) {
                    throw new DecoderException("Conflicting line snapshot identity");
                }
                return;
            }
            running = DagNetwork.readFlag(buf, "DAG running");
            profile = DagNetwork.PROFILE_CODEC.decode(buf);
            diagnostic = buf.readUtf(32);
            blockedNode = buf.readVarInt();
            blockedEdge = buf.readVarInt();
            focusedNode = buf.readVarInt();
            if (key.kind() == Kind.EDIT) {
                step = DagNetwork.readFlag(buf, "history presence") ? new Step(buf.readUUID(), buf.readUUID()) : null;
                clipboard = DagNetwork.readFlag(buf, "clipboard presence") ? buf.readUUID() : null;
            }
        }

        Decoded complete() {
            DagNetwork.validateTopology(nodes, edges, profile);
            if (live != null) {
                var snap = live.withTopology(nodes, edges);
                snap.validate();
                return new Decoded(null, snap, null);
            }
            var reply = new Reply(key.line(), running, nodes, edges, diagnostic, profile,
                    blockedNode, blockedEdge, focusedNode, xray, key.revision());
            reply.validateEnvelope();
            var receipt = key.kind() == Kind.EDIT ? new Result(key.request(), reply, step, clipboard) : null;
            return new Decoded(reply, null, receipt);
        }
    }
}
