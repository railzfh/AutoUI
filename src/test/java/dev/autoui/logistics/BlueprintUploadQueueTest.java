package dev.autoui.logistics;

import dev.autoui.logistics.BlueprintScanNetwork.ScanPage;
import dev.autoui.logistics.BlueprintUploads.QueuedFragments;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static dev.autoui.logistics.LiveLineProtocolTest.HOST;
import static org.junit.jupiter.api.Assertions.*;

class BlueprintUploadQueueTest {
    private static final UUID REQUEST = new UUID(1, 1), RETRY = new UUID(1, 2);

    @Test
    void connectionByteLimitIsEnforcedBeforeSchedulingOrWorldAccess() {
        try (var f = new Fixture()) {
            var client = f.client();
            f.fullPages(client, 20);
            assertEquals(11, f.main.size(), "only ten full fragments and one refusal can wait");
            assertTrue(f.received.isEmpty());
            assertTrue(f.refused.isEmpty());
            f.drain();
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), f.received.stream().map(ScanPage::index).toList());
            assertEquals(List.of(REQUEST), f.refused, "report the refused request once, on the executor");
        }
    }

    @Test
    void tinyFragmentsHitTheConnectionTaskLimitAndRetryAfterDrain() {
        try (var f = new Fixture()) {
            var client = f.client();
            for (int i = 0; i < 20; i++) f.offer(client, tiny(REQUEST));
            assertEquals(16, f.main.size(), "small fragments cannot bypass the task limit");
            f.drain();
            assertEquals(15, f.received.size());
            assertEquals(List.of(REQUEST), f.refused);

            f.offer(client, tiny(RETRY));
            f.drain();
            assertEquals(RETRY, f.received.getLast().request());
        }
    }

    @Test
    void connectionsShareTheByteLimitAndDisconnectDropsQueuedFragments() {
        try (var f = new Fixture()) {
            var disconnecting = f.client();
            f.fullPages(disconnecting, 10);
            for (int i = 0; i < 16; i++) f.fullPages(f.client(), 10);
            f.fullPages(f.client(), 3);
            assertEquals(173, f.main.size(), "only 172 full fragments fit globally, plus one refusal");
            disconnecting.close();

            f.fullPages(f.client(), 10);
            assertEquals(183, f.main.size(), "disconnected fragment bytes are no longer retained by the jobs");
            f.drain();
            assertEquals(172, f.received.size(), "the ten disconnected fragments never run");
            assertEquals(List.of(REQUEST), f.refused);
        }
    }

    @Test
    void disconnectedClientsCannotRefundTasksStillInTheExecutorQueue() {
        try (var f = new Fixture()) {
            for (int i = 0; i < 16; i++) {
                var client = f.client();
                for (int j = 0; j < 15; j++) f.offer(client, tiny(REQUEST));
            }
            for (int i = 0; i < 24; i++) f.offer(f.client(), tiny(REQUEST));
            assertEquals(256, f.main.size(), "only sixteen refusal slots remain when the fragment task budget is full");
            f.channels.forEach(Channel::close);

            var retry = f.client();
            f.offer(retry, tiny(RETRY));
            assertEquals(256, f.main.size(), "even cancelled jobs occupy slots until dequeued");
            f.drain();
            assertTrue(f.received.isEmpty());
            assertTrue(f.refused.isEmpty());
            f.offer(retry, tiny(RETRY));
            f.drain();
            assertEquals(List.of(RETRY), f.received.stream().map(ScanPage::request).toList());
        }
    }

    @Test
    void disconnectDoesNotRefundTheBytesOfAFragmentAlreadyRunning() {
        try (var f = new Fixture()) {
            var active = f.client();
            var waiting = f.client();
            f.queue.enqueue(active, full(0), f::hold, page -> {
                active.close();
                f.offer(waiting, full(0));
            }, f.refused::add);
            for (int i = 0; i < 17; i++) f.fullPages(f.client(), 10);
            f.fullPages(f.client(), 1);

            f.main.removeFirst().run();
            f.drain();
            assertEquals(171, f.received.size(), "no extra fragment fits while the disconnected callback holds its bytes");
            assertEquals(List.of(REQUEST), f.refused);
        }
    }

    @Test
    void queueAndCallbackFailuresReturnCapacityBeforeRetry() {
        try (var f = new Fixture()) {
            var client = f.client();
            var rejected = new RejectedExecutionException("fixture executor stopped");
            assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> f.queue.enqueue(client, full(0),
                    task -> { throw rejected; }, f.received::add, f.refused::add)));
            f.queue.enqueue(client, full(0), task -> CompletableFuture.failedFuture(rejected), f.received::add, f.refused::add);
            f.queue.enqueue(client, full(0), f::hold,
                    page -> { throw new IllegalStateException("fixture receiver failed"); }, f.refused::add);
            assertTrue(f.main.removeFirst().run().isCompletedExceptionally());

            f.fullPages(client, 12);
            f.drain();
            assertEquals(10, f.received.size(), "every failed job returns its exact byte charge");
            assertEquals(List.of(REQUEST), f.refused);
        }
    }

    private static ScanPage full(int index) {
        return new ScanPage(HOST, REQUEST, "line-1", BlueprintUploads.MAX_BYTES, index,
                new byte[BlueprintUploads.FRAGMENT_BYTES]);
    }

    private static ScanPage tiny(UUID request) { return new ScanPage(HOST, request, "line-1", 1, 0, new byte[1]); }

    private record Scheduled(Runnable task, CompletableFuture<Void> completion) {
        CompletableFuture<Void> run() {
            try {
                task.run();
                completion.complete(null);
            } catch (RuntimeException failure) {
                completion.completeExceptionally(failure);
            }
            return completion;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final QueuedFragments queue = new QueuedFragments();
        final List<EmbeddedChannel> channels = new ArrayList<>();
        final ArrayDeque<Scheduled> main = new ArrayDeque<>();
        final List<ScanPage> received = new ArrayList<>();
        final List<UUID> refused = new ArrayList<>();

        EmbeddedChannel client() {
            var channel = new EmbeddedChannel();
            channels.add(channel);
            return channel;
        }

        CompletableFuture<Void> hold(Runnable task) {
            var completion = new CompletableFuture<Void>();
            main.add(new Scheduled(task, completion));
            return completion;
        }

        void offer(Channel channel, ScanPage page) { queue.enqueue(channel, page, this::hold, received::add, refused::add); }

        void fullPages(Channel channel, int count) {
            for (int i = 0; i < count; i++) offer(channel, full(i));
        }

        void drain() { while (!main.isEmpty()) assertFalse(main.removeFirst().run().isCompletedExceptionally()); }

        @Override public void close() { channels.forEach(EmbeddedChannel::finishAndReleaseAll); }
    }
}
