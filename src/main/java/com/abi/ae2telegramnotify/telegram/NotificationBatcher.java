package com.abi.ae2telegramnotify.telegram;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public final class NotificationBatcher {
    private static final int MAX_ENTRIES_PER_BATCH = 25;

    private final ScheduledExecutorService scheduler;
    private final Map<TargetKey, PendingBatch> pending = new ConcurrentHashMap<>();
    private final BiConsumer<TargetKey, List<BatchEntry>> dispatcher;

    public NotificationBatcher(BiConsumer<TargetKey, List<BatchEntry>> dispatcher) {
        this.dispatcher = dispatcher;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ae2-telegram-batcher");
            t.setDaemon(true);
            return t;
        });
    }

    public void enqueue(TargetKey key, BatchEntry entry, int windowSeconds) {
        if (windowSeconds <= 0) {
            dispatcher.accept(key, List.of(entry));
            return;
        }

        List<BatchEntry> immediateFlush = null;
        synchronized (this) {
            PendingBatch batch = pending.computeIfAbsent(key, ignored -> new PendingBatch());
            batch.entries.add(entry);

            if (batch.entries.size() >= MAX_ENTRIES_PER_BATCH) {
                if (batch.flushTask != null) {
                    batch.flushTask.cancel(false);
                    batch.flushTask = null;
                }
                immediateFlush = new ArrayList<>(batch.entries);
                pending.remove(key);
            } else if (batch.flushTask == null) {
                batch.flushTask = scheduler.schedule(
                        () -> flushKey(key),
                        windowSeconds,
                        TimeUnit.SECONDS
                );
            }
        }

        if (immediateFlush != null && !immediateFlush.isEmpty()) {
            dispatcher.accept(key, immediateFlush);
        }
    }

    public void flushKey(TargetKey key) {
        List<BatchEntry> toSend;
        synchronized (this) {
            PendingBatch batch = pending.remove(key);
            if (batch == null || batch.entries.isEmpty()) {
                return;
            }
            if (batch.flushTask != null) {
                batch.flushTask.cancel(false);
                batch.flushTask = null;
            }
            toSend = new ArrayList<>(batch.entries);
        }
        dispatcher.accept(key, toSend);
    }

    public void flushAll() {
        List<Map.Entry<TargetKey, List<BatchEntry>>> toFlush = new ArrayList<>();
        synchronized (this) {
            for (var entry : pending.entrySet()) {
                PendingBatch batch = entry.getValue();
                if (batch.flushTask != null) {
                    batch.flushTask.cancel(false);
                    batch.flushTask = null;
                }
                if (!batch.entries.isEmpty()) {
                    toFlush.add(Map.entry(entry.getKey(), new ArrayList<>(batch.entries)));
                }
            }
            pending.clear();
        }
        for (var entry : toFlush) {
            dispatcher.accept(entry.getKey(), entry.getValue());
        }
    }

    public void shutdown() {
        flushAll();
        scheduler.shutdownNow();
    }

    private static final class PendingBatch {
        final List<BatchEntry> entries = new ArrayList<>();
        @Nullable
        ScheduledFuture<?> flushTask;
    }

    public record TargetKey(String chatId, @Nullable Integer threadId) {
        public String formatDisplay() {
            return threadId != null && threadId > 0 ? chatId + ":" + threadId : chatId;
        }
    }

    public record BatchEntry(
            UUID playerUuid,
            String playerName,
            boolean personalBinding,
            boolean cancelled,
            String itemName,
            String formattedAmount,
            @Nullable String cpuName,
            long elapsedNanos,
            @Nullable String dimensionId
    ) {
    }
}
