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
    static final int MAX_CONTROL_BYTES = 2048;
    static final int MAX_PENDING = 128, PER_PLAYER_TICK = 2, PER_SERVER_TICK = 16;
    static final int IDLE_TICKS = 48;
    private static final int MAX_CLIENT_COST = 12 * 1024 * 1024;
    private static final int MAX_BODY_BYTES = MAX_PAGE_BYTES - 512;
    private static final int MAX_REVISIONS = 2 * LiveLineData.MAX_LINES;
    private PagedWire() {}

    static int hardTicks(int pages) {
        // A round-robin page can wait behind the capped global queue and its player's other lanes.
        int round = Math.ceilDiv(MAX_PENDING, PER_SERVER_TICK) + Math.ceilDiv(Kind.values().length, PER_PLAYER_TICK);
        return IDLE_TICKS + pages * round;
    }

    public enum Kind {
        LIVE(false), READ(true), EDIT(true), JUMP(true), REGISTRAR(false), BLUEPRINT(true), WAND(false);

        private final boolean correlated;
        Kind(boolean correlated) { this.correlated = correlated; }
    }

    public enum GraphState {
        COMPLETE(""), PENDING("graph_pending"), LIMIT("graph_limit"), BUSY("graph_busy"), DENIED("denied"),
        UNAVAILABLE("unavailable");

        private final String diagnostic;
        GraphState(String diagnostic) { this.diagnostic = diagnostic; }
        public String diagnostic() { return diagnostic; }
    }

    /** A strictly small, single-record publication on its own negotiated channel. */
    public record Control(Page page, GraphState graphState) implements CustomPacketPayload {
        public static final Type<Control> ID = new Type<>(LiveLineNetwork.channel("view_control"));
        static final StreamCodec<FriendlyByteBuf, Control> CODEC = StreamCodec.of((buf, control) -> {
            buf.writeEnum(control.graphState);
            Page.write(buf, control.page);
        }, buf -> DagNetwork.decodeBounded(buf, MAX_CONTROL_BYTES, "view control", in -> {
            var state = GraphState.values()[DagNetwork.readRange(in, 0, GraphState.values().length - 1, "graph view state")];
            return new Control(Page.read(in), state);
        }));

        public Control {
            if (page == null || graphState == null || page.total != 1 || page.entries != 1
                    || page.controlBytes() > MAX_CONTROL_BYTES
                    || graphState != GraphState.COMPLETE && (page.line == null
                        || page.kind == Kind.REGISTRAR || page.kind == Kind.WAND || page.kind == Kind.BLUEPRINT)) {
                throw new IllegalArgumentException("Invalid compact view");
            }
        }

        boolean provisional() { return page.kind == Kind.LIVE && graphState == GraphState.PENDING; }

        @Override public Type<Control> type() { return ID; }
    }

    public record Page(Kind kind, long sequence, HostToken host, String line, UUID revision, UUID request,
                       int index, int total, int entries, byte[] body) implements CustomPacketPayload {
        public static final Type<Page> ID = new Type<>(LiveLineNetwork.channel("view_page"));
        static final StreamCodec<FriendlyByteBuf, Page> CODEC = StreamCodec.of(Page::write,
                buf -> DagNetwork.decodeBounded(buf, MAX_PAGE_BYTES, "view page", Page::read));

        public Page {
            if (!validHeader(kind, sequence, host, line, revision, request, index, total, entries)
                    || body == null || body.length < entries || body.length > MAX_BODY_BYTES) {
                throw new IllegalArgumentException("Invalid view page");
            }
        }

        private static boolean validHeader(Kind kind, long sequence, HostToken host, String line, UUID revision,
                                           UUID request, int index, int total, int entries) {
            return kind != null && sequence > 0 && host != null
                    && (line == null) == (revision == null) && (line == null || LiveLineNetwork.validLineId(line))
                    && kind.correlated == (request != null)
                    && total >= 1 && total <= MAX_PAGES && index >= 0 && index < total
                    && entries >= 1 && entries <= MAX_PAGE_ENTRIES;
        }

        private static void write(FriendlyByteBuf buf, Page page) {
            buf.writeEnum(page.kind).writeLong(page.sequence);
            HostToken.CODEC.encode(buf, page.host);
            LiveLineNetwork.writeLineId(buf, page.line);
            writeUuid(buf, page.revision);
            writeUuid(buf, page.request);
            buf.writeVarInt(page.index).writeVarInt(page.total).writeVarInt(page.entries).writeBytes(page.body);
        }

        private static Page read(FriendlyByteBuf buf) {
            var kind = Kind.values()[DagNetwork.readRange(buf, 0, Kind.values().length - 1, "view kind")];
            long sequence = buf.readLong();
            var host = HostToken.CODEC.decode(buf);
            var line = LiveLineNetwork.readLineId(buf);
            var revision = readUuid(buf);
            var request = readUuid(buf);
            int index = DagNetwork.readCanonicalVarInt(buf), total = DagNetwork.readCanonicalVarInt(buf);
            int entries = DagNetwork.readCanonicalVarInt(buf);
            int bytes = buf.readableBytes();
            if (!validHeader(kind, sequence, host, line, revision, request, index, total, entries)
                    || bytes < entries || bytes > MAX_BODY_BYTES) throw new DecoderException("Invalid view page geometry");
            var body = new byte[bytes];
            buf.readBytes(body);
            return new Page(kind, sequence, host, line, revision, request, index, total, entries, body);
        }

        @Override public Type<Page> type() { return ID; }

        public String dimension() { return host.dimension().toString(); }

        private boolean sameBatch(Page other) {
            return total == other.total && samePublication(other);
        }

        private boolean samePublication(Page other) {
            return kind == other.kind && sequence == other.sequence
                    && host.equals(other.host) && Objects.equals(line, other.line)
                    && Objects.equals(revision, other.revision) && Objects.equals(request, other.request);
        }

        private int controlBytes() {
            // A compact page has single-byte enums and geometry; the line ID is bounded ASCII.
            return 2 + Long.BYTES + host.wireBytes() + 1 + (line == null ? 0 : 1 + line.length())
                    + uuidBytes(revision) + uuidBytes(request) + 3 + body.length;
        }

        private static int uuidBytes(UUID value) { return 1 + (value == null ? 0 : 2 * Long.BYTES); }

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

    static final class LimitExceeded extends IllegalArgumentException {
        LimitExceeded(String message) { super(message); }
        LimitExceeded(String message, Throwable cause) { super(message, cause); }
    }

    public static final class Builder implements AutoCloseable {
        private final FriendlyByteBuf scratch = new FriendlyByteBuf(Unpooled.buffer(256, MAX_BODY_BYTES));
        private final List<Part> parts = new ArrayList<>();
        private final List<Consumer<FriendlyByteBuf>> current = new ArrayList<>(MAX_PAGE_ENTRIES);
        private final int maxPages;
        private int bytes, cost;

        public Builder() { this(MAX_PAGES); }
        Builder(int maxPages) { this.maxPages = maxPages; }

        public void add(Consumer<FriendlyByteBuf> writer) {
            addIndexed(writer);
        }

        /** Returns the zero-based page that owns this record. */
        public int addIndexed(Consumer<FriendlyByteBuf> writer) {
            scratch.clear();
            int size;
            try {
                writer.accept(scratch);
                size = scratch.writerIndex();
            } catch (IndexOutOfBoundsException tooLarge) {
                throw new LimitExceeded("View record exceeds page limit", tooLarge);
            }
            if (size < 1) throw new IllegalArgumentException("Empty view record");
            if (current.size() == MAX_PAGE_ENTRIES || size > MAX_BODY_BYTES - bytes) flush();
            if (parts.size() >= maxPages || cost + Page.cost(bytes + size, current.size() + 1) > MAX_BATCH_COST) {
                throw new LimitExceeded("View batch exceeds transfer budget");
            }
            current.add(writer);
            bytes += size;
            return parts.size();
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

        int maintenanceUnits(int index) {
            var part = parts.get(index);
            return 1 + part.writers.size() + Math.ceilDiv(part.bytes, 1024);
        }

        Page page(Kind kind, long sequence, HostToken host, String line, UUID revision, UUID request, int index) {
            var part = parts.get(index);
            var buf = new FriendlyByteBuf(Unpooled.buffer(part.bytes, part.bytes));
            try {
                for (var writer : part.writers) writer.accept(buf);
                var body = new byte[part.bytes];
                if (buf.readableBytes() != body.length) throw new IllegalArgumentException("View record size changed");
                buf.readBytes(body);
                return new Page(kind, sequence, host, line, revision, request, index, size(), part.writers.size(), body);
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

    public static void requireComplete(List<Page> pages) {
        if (pages.isEmpty() || pages.size() != pages.getFirst().total) throw new DecoderException("Incomplete view batch");
        var first = pages.getFirst();
        int cost = 0;
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            if (page.index != i || !first.sameBatch(page) || (cost += page.cost()) > MAX_BATCH_COST) {
                throw new DecoderException("Invalid view batch");
            }
        }
    }

    static final class Inbox {
        enum ControlAcceptance { ACCEPT, STALE, IGNORE }

        private final EnumMap<Kind, Lane> lanes = new EnumMap<>(Kind.class);
        private final LinkedHashMap<GraphKey, Stamp> revisions = new LinkedHashMap<>(16, 0.75f, true);
        private long evictedSequence, selectionSequence;
        private HostToken selectedHost;
        private String selectedLine;
        private int cost;

        List<Page> accept(Page page, long tick) {
            expire(tick);
            var lane = lanes.computeIfAbsent(page.kind, ignored -> new Lane());
            if (page.sequence < lane.sequence) return null;
            if (page.sequence == lane.sequence) {
                if (lane.pending == null && lane.provisional == null) return null;
                if (lane.pending != null ? !lane.pending.first.sameBatch(page) : !lane.provisional.samePublication(page)) {
                    discard(lane);
                    return null;
                }
            }
            if (!observeAuthority(page)) return null;
            if (lane.sequence != page.sequence) begin(lane, page.sequence);
            if (lane.pending == null) lane.pending = new Partial(page, tick);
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
            lane.published = true;
            return Arrays.asList(pending.pages);
        }

        ControlAcceptance acceptControl(Control packet, long tick) {
            return acceptPublication(packet.page, packet.provisional(), tick);
        }

        ControlAcceptance acceptPublication(Page page, boolean provisional, long tick) {
            expire(tick);
            var lane = lanes.computeIfAbsent(page.kind, ignored -> new Lane());
            if (page.sequence < lane.sequence || page.sequence == lane.sequence && (lane.published
                    || provisional && (lane.provisional != null || lane.closed))) return ControlAcceptance.IGNORE;
            if (page.line != null && page.sequence == lane.sequence && (lane.pending != null && !lane.pending.first.samePublication(page)
                    || lane.provisional != null && !lane.provisional.samePublication(page))) {
                return ControlAcceptance.IGNORE;
            }
            boolean current = observeAuthority(page);
            if (lane.sequence != page.sequence) begin(lane, page.sequence);
            if (current && provisional) {
                lane.provisional = page;
                lane.provisionalAt = tick;
            } else {
                discard(lane);
                lane.published = true;
            }
            return current ? ControlAcceptance.ACCEPT : ControlAcceptance.STALE;
        }

        private void begin(Lane lane, long sequence) {
            discard(lane);
            lane.sequence = sequence;
            lane.published = false;
            lane.closed = false;
        }

        private boolean observeAuthority(Page page) {
            if (page.kind == Kind.WAND || page.kind == Kind.REGISTRAR) return true;
            if (page.line != null && page.sequence < selectionSequence
                    && (!page.host.equals(selectedHost) || !page.line.equals(selectedLine))) return false;
            if (!observeRevision(page)) return false;
            if (page.kind == Kind.LIVE && (page.sequence > selectionSequence
                    || page.sequence == selectionSequence && page.line == null && selectedLine != null)) {
                selectionSequence = page.sequence;
                selectedHost = page.host;
                selectedLine = page.line;
                for (var entry : lanes.entrySet()) {
                    if (entry.getKey() == Kind.WAND || entry.getKey() == Kind.REGISTRAR) continue;
                    var other = entry.getValue();
                    var first = other.first();
                    if (first != null && other.sequence < selectionSequence
                            && first.line != null && (!first.host.equals(selectedHost)
                            || !Objects.equals(first.line, selectedLine))) discard(other);
                }
            }
            return true;
        }

        private boolean observeRevision(Page page) {
            if (page.line == null) return true;
            var key = new GraphKey(page.host, page.line);
            var stamp = revisions.get(key);
            if (stamp == null) {
                if (page.sequence <= evictedSequence) return false;
                revisions.put(key, new Stamp(page.revision, page.sequence));
                if (revisions.size() > MAX_REVISIONS) {
                    evictedSequence = Math.max(evictedSequence, revisions.pollFirstEntry().getValue().sequence);
                }
                return true;
            }
            if (stamp.revision.equals(page.revision)) {
                if (page.sequence > stamp.sequence) revisions.put(key, new Stamp(page.revision, page.sequence));
                return true;
            }
            if (page.sequence <= stamp.sequence) return false;
            revisions.put(key, new Stamp(page.revision, page.sequence));
            for (var entry : lanes.entrySet()) {
                if (entry.getKey() == Kind.WAND || entry.getKey() == Kind.REGISTRAR) continue;
                var lane = entry.getValue();
                var first = lane.first();
                if (first != null && page.host.equals(first.host) && page.line.equals(first.line) && !page.revision.equals(first.revision)
                        && lane.sequence < page.sequence) discard(lane);
            }
            return true;
        }

        boolean pending(Kind kind) {
            var lane = lanes.get(kind);
            return lane != null && lane.first() != null;
        }

        void cancel(Kind kind) {
            var lane = lanes.get(kind);
            if (lane != null) {
                discard(lane);
                lane.published = true;
            }
        }

        void expire(long tick) {
            for (var lane : lanes.values()) {
                var pending = lane.pending;
                if (pending != null ? tick - pending.created >= hardTicks(pending.pages.length)
                        || tick - pending.last >= IDLE_TICKS
                        : lane.provisional != null && tick - lane.provisionalAt >= IDLE_TICKS) discard(lane);
            }
        }

        private void discard(Lane lane) {
            lane.closed = true;
            lane.provisional = null;
            if (lane.pending != null) {
                cost -= lane.pending.cost;
                lane.pending = null;
            }
        }

        private record GraphKey(HostToken host, String line) {}
        private record Stamp(UUID revision, long sequence) {}
        private static final class Lane {
            long sequence, provisionalAt;
            boolean published, closed;
            Page provisional;
            Partial pending;

            Page first() { return pending == null ? provisional : pending.first; }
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
