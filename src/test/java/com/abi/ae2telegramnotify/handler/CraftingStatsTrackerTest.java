package com.abi.ae2telegramnotify.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CraftingStatsTrackerTest {

    @Test
    void tracksCountsLongestAndTopItems() {
        CraftingStatsTracker.reset();
        CraftingStatsTracker.recordFinished("Steel Ingot", 10_000_000_000L);
        CraftingStatsTracker.recordFinished("Steel Ingot", 25_000_000_000L);
        CraftingStatsTracker.recordFinished("Circuit", 60_000_000_000L);
        CraftingStatsTracker.recordCancelled();
        CraftingStatsTracker.recordStuckAlert();

        CraftingStatsTracker.Snapshot s = CraftingStatsTracker.snapshot();
        assertEquals(3, s.finished());
        assertEquals(1, s.cancelled());
        assertEquals(1, s.stuckAlerts());
        assertEquals("Circuit", s.longestItem());
        assertEquals(60_000_000_000L, s.longestNanos());
        assertEquals("Steel Ingot", s.topItems().get(0).getKey());
        assertEquals(2, s.topItems().get(0).getValue());
        CraftingStatsTracker.reset();
    }
}
