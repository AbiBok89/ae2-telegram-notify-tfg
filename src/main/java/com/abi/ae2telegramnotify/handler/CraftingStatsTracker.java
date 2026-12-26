package com.abi.ae2telegramnotify.handler;

import javax.annotation.Nullable;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class CraftingStatsTracker {
    private static final AtomicInteger FINISHED_COUNT = new AtomicInteger(0);
    private static final AtomicInteger CANCELLED_COUNT = new AtomicInteger(0);
    private static final AtomicInteger STUCK_ALERT_COUNT = new AtomicInteger(0);
    private static final AtomicLong LONGEST_NANOS = new AtomicLong(0L);
    private static final AtomicReference<String> LONGEST_ITEM = new AtomicReference<>("");
    private static final Map<String, AtomicInteger> ITEM_COUNTS = new ConcurrentHashMap<>();

    private CraftingStatsTracker() {
    }

    public static void recordFinished(@Nullable String itemName, long elapsedNanos) {
        FINISHED_COUNT.incrementAndGet();
        if (itemName != null && !itemName.isBlank()) {
            ITEM_COUNTS.computeIfAbsent(itemName, k -> new AtomicInteger(0)).incrementAndGet();
            while (true) {
                long prev = LONGEST_NANOS.get();
                if (elapsedNanos <= prev) {
                    break;
                }
                if (LONGEST_NANOS.compareAndSet(prev, elapsedNanos)) {
                    LONGEST_ITEM.set(itemName);
                    break;
                }
            }
        }
    }

    public static void recordCancelled() {
        CANCELLED_COUNT.incrementAndGet();
    }

    public static void recordStuckAlert() {
        STUCK_ALERT_COUNT.incrementAndGet();
    }

    public static Snapshot snapshot() {
        List<Map.Entry<String, Integer>> top = ITEM_COUNTS.entrySet().stream()
                .map(e -> Map.entry(e.getKey(), e.getValue().get()))
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(5)
                .toList();
        return new Snapshot(
                FINISHED_COUNT.get(),
                CANCELLED_COUNT.get(),
                STUCK_ALERT_COUNT.get(),
                LONGEST_ITEM.get(),
                LONGEST_NANOS.get(),
                top
        );
    }

    public static void reset() {
        FINISHED_COUNT.set(0);
        CANCELLED_COUNT.set(0);
        STUCK_ALERT_COUNT.set(0);
        LONGEST_NANOS.set(0L);
        LONGEST_ITEM.set("");
        ITEM_COUNTS.clear();
    }

    public record Snapshot(
            int finished,
            int cancelled,
            int stuckAlerts,
            String longestItem,
            long longestNanos,
            List<Map.Entry<String, Integer>> topItems
    ) {
    }
}
