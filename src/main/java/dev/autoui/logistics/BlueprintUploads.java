package dev.autoui.logistics;

import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** The one opaque document on this protocol has a separate upload limit and one lease per connection. */
final class BlueprintUploads {
    static final int MAX_BYTES = 2 * 1024 * 1024, PAGE_BYTES = 24 * 1024, FRAGMENT_BYTES = PAGE_BYTES - 128;
    private static final int QUEUE_BYTES = 16 * 1024 * 1024, IDLE_TICKS = 40, BURST = 8;
    private static final Map<ServerPlayer, Incoming> incoming = new HashMap<>();
    private static int reserved;
    private static Outgoing outgoing;

    private BlueprintUploads() {}

    static int pages(int length) { return (length + FRAGMENT_BYTES - 1) / FRAGMENT_BYTES; }

    static boolean valid(UUID request, String line, int length, int index) {
        return request != null && LiveLineNetwork.validLineId(line) && length > 0 && length <= MAX_BYTES
                && index >= 0 && index < pages(length);
    }

    static int fragmentBytes(int length, int index) {
        return Math.min(FRAGMENT_BYTES, length - index * FRAGMENT_BYTES);
    }

    static void send(ScanRequest scan) {
        outgoing = new Outgoing(scan.requestId(), scan.expectedLine(), scan.blueprintJson().getBytes(StandardCharsets.UTF_8));
        clientTick();
    }

    static boolean sending() { return outgoing != null; }

    static void clientTick() {
        if (outgoing == null) return;
        var packet = outgoing.next();
        if (outgoing.done()) outgoing = null;
        PacketDistributor.sendToServer(packet);
    }

    static void clearClient() { outgoing = null; }

    static void receive(ServerPlayer player, ScanPage page) {
        int now = player.serverLevel().getServer().getTickCount();
        var session = incoming.get(player);
        if (session == null || !session.matches(page)) {
            if (page.index() != 0 || !LineRequestLimits.admit(player, LineRequestLimits.Lane.BLUEPRINT_UPLOAD)) return;
            drop(player);
            PagedNetwork.cancelServer(player, PagedWire.Kind.BLUEPRINT);
            var target = ControllerAccess.activeGraph(player);
            Status denied = !ControllerAccess.canAct(player) ? Status.UNAUTHORIZED
                    : target.owner() == null || !ControllerAccess.available(player.serverLevel(), player, target.owner().controllerPos)
                            ? Status.CONTROLLER_REQUIRED
                    : target.targetError(page.line()) != null ? Status.STALE_LINE : null;
            if (denied != null || page.length() > QUEUE_BYTES - reserved) {
                BlueprintScanNetwork.sendStatus(player, page.request(), denied == null ? Status.THROTTLED : denied);
                return;
            }
            var guard = PagedNetwork.graphGuard(player, page.line(), target.line().graphRevision);
            session = new Incoming(page, now, guard);
            incoming.put(player, session);
            reserved += page.length();
        }
        if (!session.authorized.getAsBoolean() || !session.accept(page, now)) {
            drop(player);
            BlueprintScanNetwork.sendStatus(player, page.request(), Status.STALE_PREVIEW);
            return;
        }
        if (!session.done()) return;
        drop(player);
        try {
            var request = new ScanRequest(page.request(), page.line(), session.json());
            BlueprintScanNetwork.sendPreview(player, page.line(), BlueprintScanService.scan(player, request));
        } catch (CharacterCodingException malformed) {
            BlueprintScanNetwork.sendStatus(player, page.request(), Status.INVALID_REQUIREMENTS);
        }
    }

    static void expire(MinecraftServer server, int now) {
        var iterator = incoming.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var upload = entry.getValue();
            if (entry.getKey().serverLevel().getServer() == server && (upload.expired(now) || !upload.authorized.getAsBoolean())) {
                reserved -= upload.bytes.length;
                iterator.remove();
            }
        }
    }

    static void drop(ServerPlayer player) {
        var upload = incoming.remove(player);
        if (upload != null) reserved -= upload.bytes.length;
    }

    static void stop(MinecraftServer server) {
        for (var player : incoming.keySet().stream().filter(player -> player.serverLevel().getServer() == server).toList()) drop(player);
    }

    static final class Outgoing {
        private final UUID request;
        private final String line;
        private final byte[] bytes;
        private int index;

        Outgoing(UUID request, String line, byte[] bytes) {
            if (!valid(request, line, bytes.length, 0)) throw new IllegalArgumentException("Invalid blueprint upload");
            this.request = request;
            this.line = line;
            this.bytes = bytes;
        }

        ScanPage next() {
            int offset = index * FRAGMENT_BYTES;
            int size = fragmentBytes(bytes.length, index);
            return new ScanPage(request, line, bytes.length, index++, Arrays.copyOfRange(bytes, offset, offset + size));
        }

        boolean done() { return index == pages(bytes.length); }
    }

    static final class Incoming {
        final byte[] bytes;
        final BooleanSupplier authorized;
        final UUID request;
        final String line;
        final int created;
        int last, burst, index;

        Incoming(ScanPage first, int now, BooleanSupplier authorized) {
            this.authorized = authorized;
            bytes = new byte[first.length()];
            request = first.request();
            line = first.line();
            created = last = now;
        }

        boolean matches(ScanPage page) { return request.equals(page.request()) && line.equals(page.line()); }

        boolean accept(ScanPage page, int now) {
            if (!matches(page) || bytes.length != page.length() || index != page.index() || expired(now)) return false;
            if (now != last) burst = 0;
            if (++burst > BURST) return false;
            last = now;
            System.arraycopy(page.fragment(), 0, bytes, index * FRAGMENT_BYTES, page.fragment().length);
            index++;
            return true;
        }

        boolean expired(int now) { return now - last >= IDLE_TICKS || now - created >= PagedWire.TTL_TICKS; }
        boolean done() { return index == pages(bytes.length); }

        String json() throws CharacterCodingException {
            if (!done()) throw new IllegalStateException("Incomplete blueprint upload");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }
}
