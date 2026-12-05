package dev.autoui.logistics;

import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** The one opaque document on this protocol has a separate upload limit and one lease per connection. */
final class BlueprintUploads {
    static final int MAX_BYTES = 2 * 1024 * 1024, PAGE_BYTES = 24 * 1024, FRAGMENT_BYTES = PAGE_BYTES - 256;
    private static final int ASSEMBLY_BYTES = 16 * 1024 * 1024, IDLE_TICKS = 40, HARD_TICKS = 320, BURST = 8;
    private static final Map<MinecraftServer, QueuedFragments> fragmentQueues = new HashMap<>();
    private static final Map<MinecraftServer, LinkedHashMap<ServerPlayer, Incoming>> incoming = new HashMap<>();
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
        outgoing = new Outgoing(scan.host(), scan.requestId(), scan.expectedLine(), scan.blueprintJson().getBytes(StandardCharsets.UTF_8));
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

    static QueuedFragments queuedFragments(MinecraftServer server, Channel channel) {
        synchronized (fragmentQueues) {
            if (channel == null || !channel.isOpen()) return null;
            return fragmentQueues.computeIfAbsent(server, ignored -> new QueuedFragments());
        }
    }

    static void receive(ServerPlayer player, ScanPage page) {
        var server = player.serverLevel().getServer();
        var uploads = incoming.computeIfAbsent(server, ignored -> new LinkedHashMap<>());
        int now = server.getTickCount();
        var session = uploads.get(player);
        if (session == null || !session.matches(page)) {
            if (page.index() != 0 || !LineRequestLimits.admit(player, LineRequestLimits.Lane.BLUEPRINT_UPLOAD)) return;
            var target = ControllerAccess.writableGraph(player);
            var error = LiveLineNetwork.targetError(target, page.host(), page.line());
            if (error != null) {
                BlueprintScanNetwork.sendStatus(player, page.host(), page.request(),
                        "denied".equals(error) ? Status.UNAUTHORIZED : Status.STALE_LINE);
                return;
            }
            drop(player);
            PagedNetwork.cancelServer(player, PagedWire.Kind.BLUEPRINT);
            if (page.length() > ASSEMBLY_BYTES - reserved) {
                BlueprintScanNetwork.sendStatus(player, page.host(), page.request(), Status.THROTTLED);
                return;
            }
            var guard = PagedNetwork.graphGuard(player, page.host(), page.line(), target.line().graphRevision, true);
            session = new Incoming(page, now, guard);
            uploads.put(player, session);
            reserved += page.length();
        }
        if (!session.authorized.getAsBoolean() || !session.accept(page, now)) {
            drop(player);
            BlueprintScanNetwork.sendStatus(player, page.host(), page.request(), Status.STALE_PREVIEW);
            return;
        }
        if (!session.done()) return;
        uploads.remove(player);
        reserved -= session.bytes.length;
        BlueprintScanService.enqueueScan(player, session);
    }

    static void refuse(ServerPlayer player, HostToken host, UUID request) {
        var uploads = incoming.get(player.serverLevel().getServer());
        var upload = uploads == null ? null : uploads.get(player);
        if (upload != null && upload.host.equals(host) && upload.request.equals(request)) drop(player);
        BlueprintScanNetwork.sendStatus(player, host, request, Status.THROTTLED);
    }

    static void expire(MinecraftServer server, int now, PagedNetwork.Outbox.Maintenance<ServerPlayer> maintenance) {
        var uploads = incoming.get(server);
        if (uploads == null) return;
        int visits = Math.min(16, uploads.size());
        for (int i = 0; i < visits && !uploads.isEmpty(); i++) {
            var entry = uploads.firstEntry();
            var player = entry.getKey();
            var upload = entry.getValue();
            if (!maintenance.run(player, upload.host, upload.line, 1, () -> {
                var status = upload.expired(now) ? Status.THROTTLED
                        : !upload.authorized.getAsBoolean() ? Status.STALE_PREVIEW : null;
                if (uploads.get(player) != upload) return;
                if (status != null) {
                    drop(player);
                    BlueprintScanNetwork.sendStatus(player, upload.host, upload.request, status);
                } else {
                    uploads.putLast(player, upload);
                }
            })) break;
        }
    }

    static void drop(ServerPlayer player) {
        var uploads = incoming.get(player.serverLevel().getServer());
        var upload = uploads == null ? null : uploads.remove(player);
        if (upload != null) reserved -= upload.bytes.length;
    }

    static void stop(MinecraftServer server) {
        var uploads = incoming.remove(server);
        if (uploads != null) for (var upload : uploads.values()) reserved -= upload.bytes.length;
        QueuedFragments queue;
        synchronized (fragmentQueues) {
            queue = fragmentQueues.remove(server);
        }
        if (queue != null) queue.stop();
    }

    /** Owns fragments retained by the executor, separately from server-thread document assembly. */
    static final class QueuedFragments {
        private static final int CONNECTION_BYTES = 256 * 1024, TOTAL_BYTES = 4 * 1024 * 1024;
        private static final int CONNECTION_TASKS = 16, TOTAL_TASKS = 256, REFUSAL_HEADROOM = 16;
        private final Map<Channel, ConnectionQuota> connections = new HashMap<>();
        private int bytes, tasks;
        private boolean stopped;

        void enqueue(Channel channel, ScanPage page, Function<Runnable, CompletableFuture<Void>> submit,
                     Consumer<ScanPage> receive, Consumer<UUID> reject) {
            var job = reserve(channel, page, receive, reject);
            if (job == null) return;
            try {
                channel.closeFuture().addListener(job.onClose);
                submit.apply(job).whenComplete((unused, failure) -> job.finish());
            } catch (RuntimeException | Error failure) {
                job.finish();
                throw failure;
            }
        }

        private synchronized Job reserve(Channel channel, ScanPage page, Consumer<ScanPage> receive, Consumer<UUID> reject) {
            if (stopped || !channel.isOpen() || tasks >= TOTAL_TASKS) return null;
            var quota = connections.get(channel);
            if (quota != null && quota.refusal != null) return null;
            int size = page.fragment().length;
            int connectionBytes = quota == null ? 0 : quota.bytes;
            boolean refuse = size > CONNECTION_BYTES - connectionBytes || size > TOTAL_BYTES - bytes
                    || tasks >= TOTAL_TASKS - REFUSAL_HEADROOM
                    || quota != null && quota.jobs.size() >= CONNECTION_TASKS - 1;
            if (quota == null) {
                quota = new ConnectionQuota();
                connections.put(channel, quota);
            }
            Job job;
            if (refuse) {
                // Keep one small, correlated notice, not the rejected fragment or a job per rejected packet.
                var request = page.request();
                job = quota.refusal = new Job(channel, quota, 0, () -> reject.accept(request));
            } else {
                job = new Job(channel, quota, size, () -> receive.accept(page));
            }
            quota.jobs.add(job);
            quota.bytes += job.bytes;
            bytes += job.bytes;
            tasks++;
            return job;
        }

        private synchronized Runnable take(Job job) {
            var action = job.action;
            job.action = null;
            return action;
        }

        private synchronized void disconnect(Job job) {
            if (job.action == null) return; // Running work still owns its bytes.
            job.action = null;
            freeBytes(job);
            // The executor still holds this job. Only completion can return the task slot.
        }

        private synchronized void retire(Job job) {
            var quota = job.quota;
            if (!quota.jobs.remove(job)) return;
            job.action = null;
            freeBytes(job);
            tasks--;
            if (quota.refusal == job) quota.refusal = null;
            if (quota.jobs.isEmpty()) connections.remove(job.channel);
        }

        private void freeBytes(Job job) {
            bytes -= job.bytes;
            job.quota.bytes -= job.bytes;
            job.bytes = 0;
        }

        private void stop() {
            List<Job> abandoned;
            synchronized (this) {
                stopped = true;
                abandoned = connections.values().stream().flatMap(quota -> quota.jobs.stream()).toList();
            }
            abandoned.forEach(Job::finish);
        }

        private static final class ConnectionQuota {
            final Set<Job> jobs = new HashSet<>();
            int bytes;
            Job refusal;
        }

        private final class Job implements Runnable {
            final Channel channel;
            final ConnectionQuota quota;
            final ChannelFutureListener onClose = ignored -> disconnect(this);
            int bytes;
            Runnable action;

            Job(Channel channel, ConnectionQuota quota, int bytes, Runnable action) {
                this.channel = channel;
                this.quota = quota;
                this.bytes = bytes;
                this.action = action;
            }

            @Override public void run() {
                var work = take(this);
                if (work != null && channel.isOpen()) work.run();
            }

            void finish() {
                channel.closeFuture().removeListener(onClose);
                retire(this);
            }
        }
    }

    static final class Outgoing {
        private final HostToken host;
        private final UUID request;
        private final String line;
        private final byte[] bytes;
        private int index;

        Outgoing(HostToken host, UUID request, String line, byte[] bytes) {
            if (host == null || !valid(request, line, bytes.length, 0)) throw new IllegalArgumentException("Invalid blueprint upload");
            this.host = host;
            this.request = request;
            this.line = line;
            this.bytes = bytes;
        }

        ScanPage next() {
            int offset = index * FRAGMENT_BYTES;
            int size = fragmentBytes(bytes.length, index);
            return new ScanPage(host, request, line, bytes.length, index++, Arrays.copyOfRange(bytes, offset, offset + size));
        }

        boolean done() { return index == pages(bytes.length); }
    }

    static final class Incoming {
        final byte[] bytes;
        final BooleanSupplier authorized;
        final HostToken host;
        final UUID request;
        final String line;
        final int created;
        int last, burst, index;

        Incoming(ScanPage first, int now, BooleanSupplier authorized) {
            this.authorized = authorized;
            bytes = new byte[first.length()];
            host = first.host();
            request = first.request();
            line = first.line();
            created = last = now;
        }

        boolean matches(ScanPage page) { return host.equals(page.host()) && request.equals(page.request()) && line.equals(page.line()); }

        boolean accept(ScanPage page, int now) {
            if (!matches(page) || bytes.length != page.length() || index != page.index() || expired(now)) return false;
            if (now != last) burst = 0;
            if (++burst > BURST) return false;
            last = now;
            System.arraycopy(page.fragment(), 0, bytes, index * FRAGMENT_BYTES, page.fragment().length);
            index++;
            return true;
        }

        boolean expired(int now) { return now - last >= IDLE_TICKS || now - created >= HARD_TICKS; }
        boolean done() { return index == pages(bytes.length); }

        String json() throws CharacterCodingException {
            if (!done()) throw new IllegalStateException("Incomplete blueprint upload");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
    }
}
