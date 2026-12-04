package dev.autoui.logistics;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared framing for typed views. A page body consists of complete feature records, never packet slices. */
public final class PagedWire {
    static final int MAX_PAGE_BYTES = 24 * 1024;
    static final int MAX_PAGE_ENTRIES = 128;
    static final int MAX_PAGES = 512;
    static final int MAX_BATCH_COST = 8 * 1024 * 1024;
    private static final int MAX_CLIENT_COST = 12 * 1024 * 1024;
    private static final int MAX_DIMENSION = 128;
    private static final int MAX_BODY_BYTES = MAX_PAGE_BYTES - 512;
    private static final int MAX_REVISIONS = 2 * LiveLineData.MAX_LINES;
    static final int TTL_TICKS = 320;
    private static final int IDLE_TICKS = 48;

    private PagedWire() {}

    public enum Kind {
        LIVE(false), READ(true), EDIT(true), JUMP(true), REGISTRAR(false), BLUEPRINT(true);

        private final boolean correlated;
        Kind(boolean correlated) { this.correlated = correlated; }
    }

    public record Page(Kind kind, long sequence, String dimension, String line, UUID revision, UUID request,
                       int index, int total, int entries, byte[] body) implements CustomPacketPayload {
        public static final Type<Page> ID = new Type<>(LiveLineNetwork.channel("view_page"));
        static final StreamCodec<FriendlyByteBuf, Page> CODEC = StreamCodec.of(Page::write,
                buf -> DagNetwork.decodeBounded(buf, MAX_PAGE_BYTES, "view page", Page::read));

        public Page {
            if (!validHeader(kind, sequence, dimension, line, revision, request, index, total, entries)
                    || body == null || body.length < entries || body.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Invalid view page");
            }
        }

        private static boolean validHeader(Kind kind, long sequence, String dimension, String line, UUID revision,
                                           UUID request, int index, int total, int entries) {
            if (kind == null || sequence <= 0 || dimension == null || dimension.length() > MAX_DIMENSION
                    || (line == null) != (revision == null) || line != null && !LiveLineNetwork.validLineId(line)
                    || kind.correlated != (request != null)
                    || total < 1 || total > MAX_PAGES || index < 0 || index >= total
                    || entries < 1 || entries > MAX_PAGE_ENTRIES) return false;
            var id = ResourceLocation.tryParse(dimension);
            return id != null && dimension.equals(id.toString()) && !id.getPath().isEmpty();
        }

        private static void write(FriendlyByteBuf buf, Page page) {
            buf.writeEnum(page.kind).writeLong(page.sequence).writeUtf(page.dimension, MAX_DIMENSION);
            LiveLineNetwork.writeLineId(buf, page.line);
            writeUuid(buf, page.revision);
            writeUuid(buf, page.request);
            buf.writeVarInt(page.index).writeVarInt(page.total).writeVarInt(page.entries).writeBytes(page.body);
        }

        private static Page read(FriendlyByteBuf buf) {
            var kind = Kind.values()[DagNetwork.readRange(buf, 0, Kind.values().length - 1, "view kind")];
            long sequence = buf.readLong();
            var dimension = buf.readUtf(MAX_DIMENSION);
            var line = LiveLineNetwork.readLineId(buf);
            var revision = readUuid(buf);
            var request = readUuid(buf);
            int index = DagNetwork.readCanonicalVarInt(buf), total = DagNetwork.readCanonicalVarInt(buf);
            int entries = DagNetwork.readCanonicalVarInt(buf);
            int bytes = buf.readableBytes();
            if (!validHeader(kind, sequence, dimension, line, revision, request, index, total, entries)
                    || bytes < entries || bytes > MAX_BODY_BYTES) throw new DecoderException("Invalid view page geometry");
            var body = new byte[bytes];
            buf.readBytes(body);
            return new Page(kind, sequence, dimension, line, revision, request, index, total, entries, body);
        }

        @Override public Type<Page> type() { return ID; }

        private boolean sameBatch(Page other) {
            return kind == other.kind && sequence == other.sequence && total == other.total
                    && dimension.equals(other.dimension) && Objects.equals(line, other.line)
                    && Objects.equals(revision, other.revision) && Objects.equals(request, other.request);
        }

        int cost() { return cost(body.length, entries); }
        private static int cost(int bytes, int entries) { return bytes + 32 * entries + 128; }
    }

    private static void writeUuid(FriendlyByteBuf buf, UUID value) {
        buf.writeBoolean(value != null);
        if (value != null) buf.writeUUID(value);
    }

    private static UUID readUuid(FriendlyByteBuf buf) {
        return DagNetwork.readFlag(buf, "view UUID") ? buf.readUUID() : null;
    }

    private record Part(List<Consumer<FriendlyByteBuf>> writers, int bytes) {}

    public static final class Builder implements AutoCloseable {
        private final FriendlyByteBuf scratch = new FriendlyByteBuf(Unpooled.buffer(256, MAX_BODY_BYTES));
        private final List<Part> parts = new ArrayList<>();
        private final List<Consumer<FriendlyByteBuf>> current = new ArrayList<>(MAX_PAGE_ENTRIES);
        private int bytes, cost;

        public void add(Consumer<FriendlyByteBuf> writer) {
            scratch.clear();
            int size;
            try {
                writer.accept(scratch);
                size = scratch.writerIndex();
            } catch (IndexOutOfBoundsException tooLarge) {
                throw new IllegalArgumentException("View record exceeds page limit", tooLarge);
            }
            if (size < 1) throw new IllegalArgumentException("Empty view record");
            if (current.size() == MAX_PAGE_ENTRIES || size > MAX_BODY_BYTES - bytes) flush();
            if (parts.size() >= MAX_PAGES || cost + Page.cost(bytes + size, current.size() + 1) > MAX_BATCH_COST) {
                throw new IllegalArgumentException("View batch exceeds transfer budget");
            }
            current.add(writer);
            bytes += size;
        }

        private void flush() {
            if (current.isEmpty()) return;
            parts.add(new Part(List.copyOf(current), bytes));
            cost += Page.cost(bytes, current.size());
            current.clear();
            bytes = 0;
        }

        public Batch finish() {
            flush();
            if (parts.isEmpty()) throw new IllegalArgumentException("Empty view batch");
            return new Batch(List.copyOf(parts), cost);
        }

        @Override public void close() { scratch.release(); }
    }

    public static final class Batch {
        private final List<Part> parts;
        private final int cost;

        private Batch(List<Part> parts, int cost) { this.parts = parts; this.cost = cost; }
        int size() { return parts.size(); }
        int cost() { return cost; }

        Page page(Kind kind, long sequence, String dimension, String line, UUID revision, UUID request, int index) {
            var part = parts.get(index);
            var buf = new FriendlyByteBuf(Unpooled.buffer(part.bytes, part.bytes));
            try {
                for (var writer : part.writers) writer.accept(buf);
                var body = new byte[part.bytes];
                if (buf.readableBytes() != body.length) throw new IllegalArgumentException("View record size changed");
                buf.readBytes(body);
                return new Page(kind, sequence, dimension, line, revision, request, index, size(), part.writers.size(), body);
            } finally {
                buf.release();
            }
        }
    }

    public static void readRecords(List<Page> pages, RegistryAccess registries, Consumer<FriendlyByteBuf> read) {
        for (var page : pages) {
            var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(page.body), registries);
            try {
                for (int i = 0; i < page.entries; i++) read.accept(buf);
                if (buf.isReadable()) throw new DecoderException("Trailing view record bytes");
            } finally {
                buf.release();
            }
        }
    }

    static final class Inbox {
        private final EnumMap<Kind, Lane> lanes = new EnumMap<>(Kind.class);
        private final LinkedHashMap<String, Stamp> revisions = new LinkedHashMap<>(16, 0.75f, true);
        private long evictedSequence, selectionSequence;
        private String selectedLine;
        private int cost;

        List<Page> accept(Page page, long tick) {
            expire(tick);
            var lane = lanes.computeIfAbsent(page.kind, ignored -> new Lane());
            if (page.sequence < lane.sequence || page.sequence == lane.sequence && lane.pending == null) return null;
            if (page.sequence == lane.sequence && !lane.pending.first.sameBatch(page)) {
                cancel(page.kind);
                return null;
            }
            if (page.line != null && page.sequence < selectionSequence && !page.line.equals(selectedLine)) return null;
            if (!observeRevision(page)) return null;
            if (page.kind == Kind.LIVE && page.sequence > selectionSequence) {
                selectionSequence = page.sequence;
                selectedLine = page.line;
                for (var other : lanes.values()) {
                    if (other.pending != null && other.sequence < selectionSequence
                            && other.pending.first.line != null && !Objects.equals(other.pending.first.line, selectedLine)) {
                        discard(other);
                    }
                }
            }
            if (lane.sequence != page.sequence) {
                discard(lane);
                lane.sequence = page.sequence;
                lane.pending = new Partial(page, tick);
            }
            var pending = lane.pending;
            int charge = page.cost();
            if (pending.pages[page.index] != null || charge > MAX_BATCH_COST - pending.cost
                    || charge > MAX_CLIENT_COST - cost) {
                discard(lane);
                return null;
            }
            pending.pages[page.index] = page;
            pending.cost += charge;
            pending.last = tick;
            cost += charge;
            if (++pending.received != page.total) return null;
            discard(lane);
            return Arrays.asList(pending.pages);
        }

        private boolean observeRevision(Page page) {
            if (page.line == null) return true;
            var stamp = revisions.get(page.line);
            if (stamp == null) {
                if (page.sequence <= evictedSequence) return false;
                revisions.put(page.line, new Stamp(page.revision, page.sequence));
                if (revisions.size() > MAX_REVISIONS) {
                    evictedSequence = Math.max(evictedSequence, revisions.pollFirstEntry().getValue().sequence);
                }
                return true;
            }
            if (stamp.revision.equals(page.revision)) {
                if (page.sequence > stamp.sequence) revisions.put(page.line, new Stamp(page.revision, page.sequence));
                return true;
            }
            if (page.sequence <= stamp.sequence) return false;
            revisions.put(page.line, new Stamp(page.revision, page.sequence));
            for (var lane : lanes.values()) {
                if (lane.pending != null && page.line.equals(lane.pending.first.line)
                        && !page.revision.equals(lane.pending.first.revision)) discard(lane);
            }
            return true;
        }

        boolean pending(Kind kind) {
            var lane = lanes.get(kind);
            return lane != null && lane.pending != null;
        }

        void cancel(Kind kind) {
            var lane = lanes.get(kind);
            if (lane != null) discard(lane);
        }

        void expire(long tick) {
            for (var lane : lanes.values()) {
                if (lane.pending != null && (tick - lane.pending.created >= TTL_TICKS
                        || tick - lane.pending.last >= IDLE_TICKS)) discard(lane);
            }
        }

        private void discard(Lane lane) {
            if (lane.pending != null) {
                cost -= lane.pending.cost;
                lane.pending = null;
            }
        }

        private record Stamp(UUID revision, long sequence) {}
        private static final class Lane {
            long sequence;
            Partial pending;
        }

        private static final class Partial {
            final Page first;
            final Page[] pages;
            final long created;
            long last;
            int received, cost;

            Partial(Page page, long tick) {
                first = page;
                pages = new Page[page.total];
                created = last = tick;
            }
        }
    }
}
