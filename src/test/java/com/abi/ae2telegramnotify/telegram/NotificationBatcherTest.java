package com.abi.ae2telegramnotify.telegram;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NotificationBatcherTest {

    @Test
    void enqueuesImmediatelyWhenWindowIsZero() {
        List<List<NotificationBatcher.BatchEntry>> dispatched = new ArrayList<>();
        NotificationBatcher batcher = new NotificationBatcher((key, entries) -> dispatched.add(entries));
        try {
            NotificationBatcher.TargetKey key = new NotificationBatcher.TargetKey("123", null);
            batcher.enqueue(key, sampleEntry("Iron Ingot", false), 0);
            assertEquals(1, dispatched.size());
            assertEquals(1, dispatched.get(0).size());
        } finally {
            batcher.shutdown();
        }
    }

    @Test
    void batchesMultipleEntriesAndFlushesOnShutdown() {
        List<List<NotificationBatcher.BatchEntry>> dispatched = new ArrayList<>();
        NotificationBatcher batcher = new NotificationBatcher((key, entries) -> dispatched.add(entries));
        NotificationBatcher.TargetKey key = new NotificationBatcher.TargetKey("-100555", 7);

        batcher.enqueue(key, sampleEntry("Steel Plate", false), 30);
        batcher.enqueue(key, sampleEntry("Copper Wire", true), 30);
        assertEquals(0, dispatched.size());

        batcher.flushAll();
        assertEquals(1, dispatched.size());
        assertEquals(2, dispatched.get(0).size());
        assertEquals("Steel Plate", dispatched.get(0).get(0).itemName());
        assertEquals("Copper Wire", dispatched.get(0).get(1).itemName());

        batcher.shutdown();
    }

    private static NotificationBatcher.BatchEntry sampleEntry(String itemName, boolean cancelled) {
        return new NotificationBatcher.BatchEntry(
                UUID.randomUUID(),
                "Abi",
                true,
                cancelled,
                itemName,
                "64",
                "CPU-1",
                5_000_000_000L,
                "minecraft:overworld"
        );
    }
}
