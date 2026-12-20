package com.abi.ae2telegramnotify.telegram;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class TelegramRetryQueueTest {

    private static TelegramRetryQueue.QueuedMessage msg(String chatId, String text) {
        return new TelegramRetryQueue.QueuedMessage(
                "https://api.telegram.org",
                "123456:SECRET_TOKEN",
                chatId,
                null,
                text,
                5,
                TelegramClient.ProxyConfig.NONE,
                false
        );
    }

    @Test
    void transientErrorsEnqueueAndRetryUntilSuccess() {
        AtomicLong now = new AtomicLong(0L);
        AtomicInteger calls = new AtomicInteger(0);
        List<String> delivered = new ArrayList<>();

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    int attempt = calls.incrementAndGet();
                    if (attempt == 1) {
                        return CompletableFuture.completedFuture(TelegramClient.SendResult.failure(502, "Bad Gateway"));
                    }
                    delivered.add(m.chatId());
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.success(200));
                },
                now::get,
                100,
                15_000L,
                300_000L,
                1_800_000L,
                8,
                null,
                0L
        );

        assertTrue(queue.enqueueIfRetryable(msg("100", "<b>Net</b>"), TelegramClient.SendResult.failure(0, "Connection reset")));
        assertTrue(queue.enqueueIfRetryable(msg("200", "<b>5xx</b>"), TelegramClient.SendResult.failure(503, "Service Unavailable")));
        assertEquals(2, queue.size());

        // Not due yet
        assertEquals(0, queue.drainDue(14_999L));
        assertEquals(0, calls.get());

        // First retry at 15s: chat 100 gets 502 and is rescheduled; chat 200 succeeds
        now.set(15_000L);
        assertEquals(2, queue.drainDue(now.get()));
        assertEquals(2, calls.get());
        assertEquals(List.of("200"), delivered);
        assertEquals(1, queue.size());

        // Because chat 200 succeeded, chat 100 was pulled forward for clean recovery draining
        assertEquals(1, queue.drainDue(now.get()));
        assertEquals(3, calls.get());
        assertEquals(List.of("200", "100"), delivered);
        assertEquals(0, queue.size());
    }

    @Test
    void exponentialBackoffDoublesAndCapsAtFiveMinutes() {
        AtomicLong now = new AtomicLong(0L);
        AtomicInteger calls = new AtomicInteger(0);

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.failure(500, "Server error"));
                },
                now::get,
                100,
                15_000L,
                300_000L,
                3_600_000L,
                8,
                null,
                0L
        );

        assertTrue(queue.enqueueIfRetryable(msg("42", "<b>Backoff</b>"), TelegramClient.SendResult.failure(0, "Timeout")));

        // Expected intervals between retries: 15s, 30s, 60s, 120s, 240s, 300s (cap), 300s (cap)
        long[] expectedDueTimes = {
                15_000L,
                45_000L,   // +30s
                105_000L,  // +60s
                225_000L,  // +120s
                465_000L,  // +240s
                765_000L,  // +300s (capped)
                1_065_000L // +300s (capped)
        };

        for (int i = 0; i < expectedDueTimes.length; i++) {
            long dueAt = expectedDueTimes[i];
            now.set(dueAt - 1L);
            assertEquals(0, queue.drainDue(now.get()), "Attempt " + (i + 1) + " fired too early");
            assertEquals(i, calls.get());

            now.set(dueAt);
            assertEquals(1, queue.drainDue(now.get()), "Attempt " + (i + 1) + " did not fire at " + dueAt);
            assertEquals(i + 1, calls.get());
            assertEquals(1, queue.size());
        }
    }

    @Test
    void maxQueueCapacityDropsOldestMessages() {
        AtomicLong now = new AtomicLong(0L);
        List<String> delivered = new ArrayList<>();

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    delivered.add(m.chatId());
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.success(200));
                },
                now::get,
                3,
                15_000L,
                300_000L,
                1_800_000L,
                8,
                null,
                0L
        );

        queue.enqueue(msg("1", "one"));
        queue.enqueue(msg("2", "two"));
        queue.enqueue(msg("3", "three"));
        queue.enqueue(msg("4", "four"));
        queue.enqueue(msg("5", "five"));

        assertEquals(3, queue.size());

        now.set(15_000L);
        assertEquals(3, queue.drainDue(now.get()));
        assertEquals(List.of("3", "4", "5"), delivered);
        assertEquals(0, queue.size());
    }

    @Test
    void nonRetryableClientErrorsAreIgnoredAndDroppedOnRetry() {
        AtomicLong now = new AtomicLong(0L);
        AtomicInteger calls = new AtomicInteger(0);

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.failure(403, "Forbidden: bot was blocked"));
                },
                now::get,
                100,
                15_000L,
                300_000L,
                1_800_000L,
                8,
                null,
                0L
        );

        int[] nonRetryableCodes = {200, 400, 401, 403, 404, 409, 429};
        for (int code : nonRetryableCodes) {
            TelegramClient.SendResult result = code == 200
                    ? TelegramClient.SendResult.success(200)
                    : TelegramClient.SendResult.failure(code, "HTTP " + code);
            assertFalse(TelegramRetryQueue.isRetryable(result), "Expected non-retryable for " + code);
            assertFalse(queue.enqueueIfRetryable(msg("999", "nope"), result));
        }
        assertEquals(0, queue.size());

        // If a previously queued transient error later returns 403 on retry, it must be dropped immediately
        assertTrue(queue.enqueueIfRetryable(msg("777", "later 403"), TelegramClient.SendResult.failure(503, "Service Unavailable")));
        assertEquals(1, queue.size());

        now.set(15_000L);
        assertEquals(1, queue.drainDue(now.get()));
        assertEquals(1, calls.get());
        assertEquals(0, queue.size());
    }

    @Test
    void ttlExpirationDropsPendingMessages() {
        AtomicLong now = new AtomicLong(0L);
        AtomicInteger calls = new AtomicInteger(0);

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.failure(503, "Still down"));
                },
                now::get,
                100,
                15_000L,
                300_000L,
                60_000L, // 1 min TTL
                8,
                null,
                0L
        );

        queue.enqueue(msg("555", "expiring"));
        assertEquals(1, queue.size());

        // Jump straight past TTL without draining earlier
        now.set(60_000L);
        assertEquals(0, queue.drainDue(now.get()));
        assertEquals(0, calls.get());
        assertEquals(0, queue.size());
    }

    @Test
    void maxAttemptsExpirationDropsMessageAfterLimit() {
        AtomicLong now = new AtomicLong(0L);
        AtomicInteger calls = new AtomicInteger(0);

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(TelegramClient.SendResult.failure(0, "Network unreachable"));
                },
                now::get,
                100,
                10_000L,
                300_000L,
                1_800_000L,
                3,
                null,
                0L
        );

        queue.enqueue(msg("888", "max-attempts"));

        // Attempt 1 at 10s -> rescheduled +20s (30s)
        now.set(10_000L);
        assertEquals(1, queue.drainDue(now.get()));
        assertEquals(1, queue.size());

        // Attempt 2 at 30s -> rescheduled +40s (70s)
        now.set(30_000L);
        assertEquals(1, queue.drainDue(now.get()));
        assertEquals(1, queue.size());

        // Attempt 3 at 70s -> hits maxAttempts=3 and is dropped
        now.set(70_000L);
        assertEquals(1, queue.drainDue(now.get()));
        assertEquals(3, calls.get());
        assertEquals(0, queue.size());
    }

    @Test
    void shutdownClearsQueueAndPreventsFurtherEnqueue() {
        AtomicLong now = new AtomicLong(0L);
        CompletableFuture<TelegramClient.SendResult> pendingSend = new CompletableFuture<>();

        TelegramRetryQueue queue = new TelegramRetryQueue(
                m -> pendingSend,
                now::get,
                100,
                15_000L,
                300_000L,
                1_800_000L,
                8,
                null,
                0L
        );

        queue.enqueue(msg("1", "inflight"));
        queue.enqueue(msg("2", "waiting"));
        assertEquals(2, queue.size());

        // Start drain of msg 1 & 2, leaving their futures incomplete
        now.set(15_000L);
        assertEquals(2, queue.drainDue(now.get()));

        queue.shutdown();
        assertTrue(queue.isShutdown());
        assertEquals(0, queue.size());
        assertFalse(queue.enqueue(msg("3", "after-shutdown")));

        // Completing in-flight send with retryable error after shutdown must NOT re-enqueue
        pendingSend.complete(TelegramClient.SendResult.failure(500, "late failure"));
        assertEquals(0, queue.size());
    }

    @Test
    void telegramClientEnqueuesOnlyRetryableFailuresAndClearsOnShutdown() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/botQUEUE_TEST_TOKEN/sendMessage", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status;
                String resp;
                if (body.contains("\"chat_id\":\"503\"")) {
                    status = 503;
                    resp = "{\"ok\":false,\"error_code\":503,\"description\":\"Service Unavailable\"}";
                } else {
                    status = 400;
                    resp = "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request\"}";
                }
                byte[] out = resp.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
            });
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            TelegramClient.shutdown();
            assertEquals(0, TelegramClient.getPendingRetryCount());

            TelegramClient.SendResult clientErr = TelegramClient
                    .sendMessageAsync(baseUrl, "QUEUE_TEST_TOKEN", "400", "<b>Bad</b>", 5)
                    .join();
            assertFalse(clientErr.ok());
            assertEquals(400, clientErr.statusCode());
            assertEquals(0, TelegramClient.getPendingRetryCount());

            TelegramClient.SendResult serverErr = TelegramClient
                    .sendMessageAsync(baseUrl, "QUEUE_TEST_TOKEN", "503", "<b>Temp</b>", 5)
                    .join();
            assertFalse(serverErr.ok());
            assertEquals(503, serverErr.statusCode());
            assertEquals(1, TelegramClient.getPendingRetryCount());
        } finally {
            TelegramClient.shutdown();
            server.stop(0);
        }
        assertEquals(0, TelegramClient.getPendingRetryCount());
    }
}
