package com.abi.ae2telegramnotify.telegram;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Thread-safe bounded in-memory FIFO retry queue with exponential backoff
 * for transient Telegram API failures (network/transport errors and HTTP 5xx).
 */
public final class TelegramRetryQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger(TelegramRetryQueue.class);

    public static final int DEFAULT_MAX_CAPACITY = 100;
    public static final long DEFAULT_INITIAL_BACKOFF_MS = 15_000L;
    public static final long DEFAULT_MAX_BACKOFF_MS = 300_000L;
    public static final long DEFAULT_MAX_TTL_MS = 1_800_000L;
    public static final int DEFAULT_MAX_ATTEMPTS = 8;
    public static final long DEFAULT_POLL_INTERVAL_MS = 5_000L;

    private final Function<QueuedMessage, CompletableFuture<TelegramClient.SendResult>> sender;
    private final LongSupplier clock;
    private final int maxCapacity;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final long maxTtlMs;
    private final int maxAttempts;
    private final long pollIntervalMs;
    private final boolean autoCreateScheduler;

    private final Object lock = new Object();
    private final Deque<PendingEntry> queue = new ArrayDeque<>();

    @Nullable
    private ScheduledExecutorService scheduler;
    private boolean ownsScheduler;
    @Nullable
    private ScheduledFuture<?> drainTask;
    private boolean shutdown;

    public TelegramRetryQueue(Function<QueuedMessage, CompletableFuture<TelegramClient.SendResult>> sender) {
        this(
                sender,
                System::currentTimeMillis,
                DEFAULT_MAX_CAPACITY,
                DEFAULT_INITIAL_BACKOFF_MS,
                DEFAULT_MAX_BACKOFF_MS,
                DEFAULT_MAX_TTL_MS,
                DEFAULT_MAX_ATTEMPTS,
                null,
                DEFAULT_POLL_INTERVAL_MS,
                true
        );
    }

    /**
     * Configurable constructor intended for deterministic unit tests and custom scheduling.
     * When {@code scheduler} is {@code null}, no background thread is created and callers
     * drive retries manually via {@link #drainDue(long)}.
     */
    public TelegramRetryQueue(
            Function<QueuedMessage, CompletableFuture<TelegramClient.SendResult>> sender,
            LongSupplier clock,
            int maxCapacity,
            long initialBackoffMs,
            long maxBackoffMs,
            long maxTtlMs,
            int maxAttempts,
            @Nullable ScheduledExecutorService scheduler,
            long pollIntervalMs
    ) {
        this(
                sender,
                clock,
                maxCapacity,
                initialBackoffMs,
                maxBackoffMs,
                maxTtlMs,
                maxAttempts,
                scheduler,
                pollIntervalMs,
                false
        );
    }

    private TelegramRetryQueue(
            Function<QueuedMessage, CompletableFuture<TelegramClient.SendResult>> sender,
            LongSupplier clock,
            int maxCapacity,
            long initialBackoffMs,
            long maxBackoffMs,
            long maxTtlMs,
            int maxAttempts,
            @Nullable ScheduledExecutorService scheduler,
            long pollIntervalMs,
            boolean autoCreateScheduler
    ) {
        this.sender = Objects.requireNonNull(sender, "sender");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxCapacity < 1) {
            throw new IllegalArgumentException("maxCapacity must be >= 1");
        }
        if (initialBackoffMs < 0) {
            throw new IllegalArgumentException("initialBackoffMs must be >= 0");
        }
        if (maxBackoffMs < initialBackoffMs) {
            throw new IllegalArgumentException("maxBackoffMs must be >= initialBackoffMs");
        }
        if (maxTtlMs < 0) {
            throw new IllegalArgumentException("maxTtlMs must be >= 0");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (pollIntervalMs < 0) {
            throw new IllegalArgumentException("pollIntervalMs must be >= 0");
        }

        this.maxCapacity = maxCapacity;
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.maxTtlMs = maxTtlMs;
        this.maxAttempts = maxAttempts;
        this.scheduler = scheduler;
        this.ownsScheduler = false;
        this.pollIntervalMs = pollIntervalMs;
        this.autoCreateScheduler = autoCreateScheduler;

        if (scheduler != null && pollIntervalMs > 0) {
            startDrainTaskLocked();
        }
    }

    /**
     * Returns {@code true} only for transient failures eligible for retry:
     * transport/network errors ({@code statusCode == 0}) and server errors ({@code statusCode >= 500}).
     * Client errors (4xx, including 400/401/403/404/429) are never retried by this queue.
     */
    public static boolean isRetryable(@Nullable TelegramClient.SendResult result) {
        if (result == null || result.ok()) {
            return false;
        }
        int statusCode = result.statusCode();
        return statusCode == 0 || statusCode >= 500;
    }

    /**
     * Enqueues a message only when {@code failure} is a retryable error.
     */
    public boolean enqueueIfRetryable(QueuedMessage message, @Nullable TelegramClient.SendResult failure) {
        if (!isRetryable(failure)) {
            return false;
        }
        return enqueue(message, failure);
    }

    /**
     * Enqueues a message for background retry starting after {@code initialBackoffMs}.
     */
    public boolean enqueue(QueuedMessage message) {
        return enqueue(message, null);
    }

    /**
     * Enqueues a message for background retry, logging the redacted reason if available.
     * When the queue is at max capacity, the oldest pending message is dropped with a warning.
     */
    public boolean enqueue(QueuedMessage message, @Nullable TelegramClient.SendResult initialFailure) {
        Objects.requireNonNull(message, "message");
        long nowMs = clock.getAsLong();
        long delayMs = computeBackoffMs(0);
        PendingEntry entry = new PendingEntry(message, nowMs, nowMs + delayMs, 0);

        PendingEntry dropped = null;
        int newSize;
        synchronized (lock) {
            if (shutdown) {
                return false;
            }
            if (queue.size() >= maxCapacity) {
                dropped = queue.pollFirst();
            }
            queue.addLast(entry);
            newSize = queue.size();
            ensureSchedulerStartedLocked();
        }

        if (dropped != null) {
            LOGGER.warn("Telegram retry queue full (capacity={}); dropping oldest pending message for chat {}",
                    maxCapacity, TelegramClient.redactSecrets(dropped.message.chatId()));
        }

        if (initialFailure != null) {
            String safeError = TelegramClient.redactSecrets(initialFailure.error());
            LOGGER.warn("Queued Telegram message for chat {} for retry in {}s (status={}, pending={}, error={})",
                    TelegramClient.redactSecrets(message.chatId()),
                    delayMs / 1000L,
                    initialFailure.statusCode(),
                    newSize,
                    safeError);
        } else {
            LOGGER.debug("Queued Telegram message for chat {} for retry in {}s (pending={})",
                    TelegramClient.redactSecrets(message.chatId()),
                    delayMs / 1000L,
                    newSize);
        }
        return true;
    }

    /**
     * Expires items past {@code maxTtlMs} and dispatches all items due at {@code nowMs}.
     *
     * @return the number of due items dispatched for delivery
     */
    public int drainDue(long nowMs) {
        List<PendingEntry> due = new ArrayList<>();
        List<PendingEntry> expired = new ArrayList<>();

        synchronized (lock) {
            if (shutdown || queue.isEmpty()) {
                return 0;
            }
            Deque<PendingEntry> remaining = new ArrayDeque<>(queue.size());
            while (!queue.isEmpty()) {
                PendingEntry entry = queue.pollFirst();
                if (nowMs - entry.enqueuedAtMs >= maxTtlMs) {
                    expired.add(entry);
                } else if (entry.nextAttemptAtMs <= nowMs) {
                    due.add(entry);
                } else {
                    remaining.addLast(entry);
                }
            }
            queue.addAll(remaining);
        }

        for (PendingEntry entry : expired) {
            LOGGER.warn("Dropping expired Telegram retry message for chat {} after {} attempt(s) (TTL={}ms)",
                    TelegramClient.redactSecrets(entry.message.chatId()),
                    entry.attempts,
                    maxTtlMs);
        }

        for (PendingEntry entry : due) {
            dispatchEntry(entry, nowMs);
        }
        return due.size();
    }

    public int size() {
        synchronized (lock) {
            return queue.size();
        }
    }

    public boolean isShutdown() {
        synchronized (lock) {
            return shutdown;
        }
    }

    public void shutdown() {
        ScheduledFuture<?> taskToCancel;
        ScheduledExecutorService schedulerToStop;
        int droppedCount;

        synchronized (lock) {
            if (shutdown) {
                return;
            }
            shutdown = true;
            droppedCount = queue.size();
            queue.clear();
            taskToCancel = drainTask;
            drainTask = null;
            schedulerToStop = ownsScheduler ? scheduler : null;
            if (ownsScheduler) {
                scheduler = null;
                ownsScheduler = false;
            }
        }

        if (taskToCancel != null) {
            taskToCancel.cancel(false);
        }
        if (schedulerToStop != null) {
            schedulerToStop.shutdownNow();
        }
        if (droppedCount > 0) {
            LOGGER.warn("Telegram retry queue shut down with {} pending message(s) discarded", droppedCount);
        }
    }

    private void dispatchEntry(PendingEntry entry, long dispatchTimeMs) {
        CompletableFuture<TelegramClient.SendResult> future;
        try {
            future = sender.apply(entry.message);
            if (future == null) {
                handleFailure(entry, TelegramClient.SendResult.failure(0, "Sender returned null future"), dispatchTimeMs);
                return;
            }
        } catch (Throwable ex) {
            String safeMsg = TelegramClient.redactSecrets(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            handleFailure(entry, TelegramClient.SendResult.failure(0, safeMsg), dispatchTimeMs);
            return;
        }

        future.whenComplete((result, throwable) -> {
            long finishMs = Math.max(dispatchTimeMs, clock.getAsLong());
            if (throwable != null) {
                Throwable cause = throwable.getCause() != null ? throwable.getCause() : throwable;
                String safeMsg = TelegramClient.redactSecrets(cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
                handleFailure(entry, TelegramClient.SendResult.failure(0, safeMsg), finishMs);
            } else if (result == null) {
                handleFailure(entry, TelegramClient.SendResult.failure(0, "Empty send result"), finishMs);
            } else if (result.ok()) {
                handleSuccess(entry, finishMs);
            } else {
                handleFailure(entry, result, finishMs);
            }
        });
    }

    private void handleSuccess(PendingEntry entry, long finishMs) {
        int pulledForward = 0;
        synchronized (lock) {
            if (shutdown) {
                return;
            }
            if (!queue.isEmpty()) {
                List<PendingEntry> snapshot = new ArrayList<>(queue);
                queue.clear();
                for (PendingEntry other : snapshot) {
                    if (other.attempts > 0 && other.nextAttemptAtMs > finishMs) {
                        queue.addLast(new PendingEntry(other.message, other.enqueuedAtMs, finishMs, other.attempts));
                        pulledForward++;
                    } else {
                        queue.addLast(other);
                    }
                }
            }
        }
        LOGGER.info("Delivered queued Telegram message to chat {} after {} retry attempt(s){}",
                TelegramClient.redactSecrets(entry.message.chatId()),
                entry.attempts + 1,
                pulledForward > 0 ? (" (pulled " + pulledForward + " queued item(s) forward)") : "");
    }

    private void handleFailure(PendingEntry entry, TelegramClient.SendResult result, long finishMs) {
        int nextAttempts = entry.attempts + 1;
        String safeError = TelegramClient.redactSecrets(result.error());

        if (!isRetryable(result)) {
            LOGGER.warn("Dropping non-retryable Telegram message for chat {} (status={}, error={})",
                    TelegramClient.redactSecrets(entry.message.chatId()),
                    result.statusCode(),
                    safeError);
            return;
        }

        if (nextAttempts >= maxAttempts) {
            LOGGER.warn("Dropping Telegram message for chat {} after reaching max attempts ({}, status={}, error={})",
                    TelegramClient.redactSecrets(entry.message.chatId()),
                    maxAttempts,
                    result.statusCode(),
                    safeError);
            return;
        }

        if (finishMs - entry.enqueuedAtMs >= maxTtlMs) {
            LOGGER.warn("Dropping expired Telegram message for chat {} after {} attempt(s) (TTL={}ms, status={}, error={})",
                    TelegramClient.redactSecrets(entry.message.chatId()),
                    nextAttempts,
                    maxTtlMs,
                    result.statusCode(),
                    safeError);
            return;
        }

        long delayMs = computeBackoffMs(nextAttempts);
        PendingEntry rescheduled = new PendingEntry(entry.message, entry.enqueuedAtMs, finishMs + delayMs, nextAttempts);

        PendingEntry dropped = null;
        int newSize;
        synchronized (lock) {
            if (shutdown) {
                return;
            }
            if (queue.size() >= maxCapacity) {
                dropped = queue.pollFirst();
            }
            queue.addLast(rescheduled);
            newSize = queue.size();
        }

        if (dropped != null) {
            LOGGER.warn("Telegram retry queue full (capacity={}); dropping oldest pending message for chat {}",
                    maxCapacity, TelegramClient.redactSecrets(dropped.message.chatId()));
        }

        LOGGER.warn("Retry #{} failed for Telegram message to chat {} (status={}, nextRetryIn={}s, pending={}, error={})",
                nextAttempts,
                TelegramClient.redactSecrets(entry.message.chatId()),
                result.statusCode(),
                delayMs / 1000L,
                newSize,
                safeError);
    }

    long computeBackoffMs(int retryCount) {
        if (initialBackoffMs == 0 || maxBackoffMs == 0) {
            return 0L;
        }
        long delay = initialBackoffMs;
        for (int i = 0; i < retryCount; i++) {
            if (delay >= maxBackoffMs || delay > maxBackoffMs / 2) {
                return maxBackoffMs;
            }
            delay *= 2;
        }
        return Math.min(delay, maxBackoffMs);
    }

    private void ensureSchedulerStartedLocked() {
        if (shutdown || pollIntervalMs <= 0 || drainTask != null) {
            return;
        }
        if (scheduler == null && autoCreateScheduler) {
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "ae2-telegram-retry");
                t.setDaemon(true);
                return t;
            });
            ownsScheduler = true;
        }
        if (scheduler != null) {
            startDrainTaskLocked();
        }
    }

    private void startDrainTaskLocked() {
        if (scheduler == null || pollIntervalMs <= 0 || drainTask != null) {
            return;
        }
        drainTask = scheduler.scheduleWithFixedDelay(() -> {
            try {
                drainDue(clock.getAsLong());
            } catch (Throwable ex) {
                String safeMsg = TelegramClient.redactSecrets(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                LOGGER.warn("Unexpected error while draining Telegram retry queue: {}", safeMsg);
            }
        }, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
    }

    public record QueuedMessage(
            String apiBaseUrl,
            String botToken,
            String chatId,
            @Nullable Integer messageThreadId,
            String htmlMessage,
            int timeoutSeconds,
            @Nullable TelegramClient.ProxyConfig proxyConfig,
            boolean disableNotification
    ) {
    }

    private record PendingEntry(
            QueuedMessage message,
            long enqueuedAtMs,
            long nextAttemptAtMs,
            int attempts
    ) {
    }
}
