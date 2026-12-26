package com.abi.ae2telegramnotify.handler;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CraftingStuckWatchdogTest {

    private static final long MINUTE = 60_000L;

    @Test
    void noAlertWhenDisabled() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID jobId = UUID.randomUUID();

        assertFalse(tracker.recordObservation(jobId, 1000L, 0, 0L));
        assertFalse(tracker.recordObservation(jobId, 1000L, 0, 30 * MINUTE));
        assertFalse(tracker.recordObservation(jobId, 1000L, -5, 60 * MINUTE));
        assertEquals(0, tracker.trackedCount());
    }

    @Test
    void alertsOnceAfterThresholdWithoutProgress() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID jobId = UUID.randomUUID();

        assertFalse(tracker.recordObservation(jobId, 500L, 10, 0L));
        assertFalse(tracker.recordObservation(jobId, 500L, 10, 9 * MINUTE + 59_999L));
        assertTrue(tracker.recordObservation(jobId, 500L, 10, 10 * MINUTE));
        // Must not spam for the same stall episode.
        assertFalse(tracker.recordObservation(jobId, 500L, 10, 15 * MINUTE));
        assertFalse(tracker.recordObservation(jobId, 500L, 10, 25 * MINUTE));
        assertEquals(25 * MINUTE, tracker.getStallDurationMs(jobId, 25 * MINUTE));
    }

    @Test
    void alertResetsAfterProgressResumes() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID jobId = UUID.randomUUID();

        assertFalse(tracker.recordObservation(jobId, 500L, 64L, 10, 0L));
        assertTrue(tracker.recordObservation(jobId, 500L, 64L, 10, 10 * MINUTE));

        // Progress resumes via remainingItemCount decrease.
        assertFalse(tracker.recordObservation(jobId, 490L, 64L, 10, 11 * MINUTE));
        assertFalse(tracker.recordObservation(jobId, 490L, 64L, 10, 20 * MINUTE));
        assertTrue(tracker.recordObservation(jobId, 490L, 64L, 10, 21 * MINUTE));

        // Progress resumes via remainingAmount decrease (even if normalized count unchanged).
        assertFalse(tracker.recordObservation(jobId, 490L, 63L, 10, 22 * MINUTE));
        assertFalse(tracker.recordObservation(jobId, 490L, 63L, 10, 31 * MINUTE));
        assertTrue(tracker.recordObservation(jobId, 490L, 63L, 10, 32 * MINUTE));
    }

    @Test
    void increasingRemainingCountDoesNotResetStallTimer() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID jobId = UUID.randomUUID();

        assertFalse(tracker.recordObservation(jobId, 500L, 10, 0L));
        assertFalse(tracker.recordObservation(jobId, 700L, 10, 6 * MINUTE));
        assertTrue(tracker.recordObservation(jobId, 700L, 10, 10 * MINUTE));
    }

    @Test
    void clearRemovesTrackedJob() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID jobId = UUID.randomUUID();

        assertFalse(tracker.recordObservation(jobId, 500L, 10, 0L));
        assertEquals(1, tracker.trackedCount());

        tracker.clear(jobId);
        assertEquals(0, tracker.trackedCount());

        // Re-observing the same ID starts a brand new baseline rather than alerting immediately.
        assertFalse(tracker.recordObservation(jobId, 500L, 10, 15 * MINUTE));
        assertFalse(tracker.recordObservation(jobId, 500L, 10, 24 * MINUTE));
        assertTrue(tracker.recordObservation(jobId, 500L, 10, 25 * MINUTE));
    }

    @Test
    void clearAllAndPruneStaleRemoveInactiveJobs() {
        CraftingStuckWatchdog.ProgressTracker tracker = new CraftingStuckWatchdog.ProgressTracker();
        UUID staleJob = UUID.randomUUID();
        UUID activeJob = UUID.randomUUID();

        assertFalse(tracker.recordObservation(staleJob, 100L, 10, 0L));
        assertFalse(tracker.recordObservation(activeJob, 200L, 10, 20 * MINUTE));
        assertEquals(2, tracker.trackedCount());

        int pruned = tracker.pruneStale(CraftingStuckWatchdog.INACTIVE_TTL_MS + 1_000L);
        assertEquals(1, pruned);
        assertEquals(1, tracker.trackedCount());

        tracker.clearAll();
        assertEquals(0, tracker.trackedCount());
    }

    @Test
    void formatsRussianAndEnglishStuckMessagesWithHtmlEscaping() {
        String ruOffline = CraftingStuckWatchdog.formatStuckMessage(
                "ru",
                "Steel <Ingot> & Dust",
                "16 / 64",
                "Abi",
                "CPU #1",
                10 * MINUTE,
                "minecraft:overworld",
                false,
                true,
                true,
                true
        );
        assertTrue(ruOffline.contains("AE2 // ЗАВИСАНИЕ"));
        assertTrue(ruOffline.contains("Steel &lt;Ingot&gt; &amp;"));
        assertTrue(ruOffline.contains("          : Dust"));
        assertTrue(ruOffline.contains("16 / 64"));
        assertTrue(ruOffline.contains("10:00"));
        assertTrue(ruOffline.contains("НЕТ ПИТАНИЯ"));

        String enActive = CraftingStuckWatchdog.formatStuckMessage(
                "en",
                "Iron Plate",
                "32",
                "Alex",
                null,
                15 * MINUTE,
                "minecraft:overworld",
                true,
                true,
                true,
                false
        );
        assertTrue(enActive.contains("AE2 // STALL ALERT"));
        assertTrue(enActive.contains("15:00"));
        assertTrue(enActive.contains("CHECK RESOURCES"));
        assertFalse(enActive.contains("minecraft:overworld"));
    }

    @Test
    void tracksPersistsAndRemovesStuckAlertRefs() {
        CraftingStuckWatchdog.clearAll();
        UUID jobId = UUID.randomUUID();
        var ref1 = new com.abi.ae2telegramnotify.storage.PlayerTelegramStore.StuckAlertRef("123", null, 10L);
        var ref2 = new com.abi.ae2telegramnotify.storage.PlayerTelegramStore.StuckAlertRef("123", null, 11L);

        CraftingStuckWatchdog.recordAlertRef(jobId, ref1, null);
        assertEquals(ref1, CraftingStuckWatchdog.findLatestAlertForTarget(jobId, "123"));

        CraftingStuckWatchdog.recordAlertRef(jobId, ref2, null);
        assertEquals(ref2, CraftingStuckWatchdog.findLatestAlertForTarget(jobId, "123"));

        CraftingStuckWatchdog.removeSingleAlertRef(jobId, ref2, null);
        assertEquals(ref1, CraftingStuckWatchdog.findLatestAlertForTarget(jobId, "123"));

        var taken = CraftingStuckWatchdog.takeSentAlerts(null);
        assertTrue(taken.isEmpty());

        var removed = CraftingStuckWatchdog.removeAlertRefs(jobId, null);
        assertEquals(java.util.List.of(ref1), removed);
        assertNull(CraftingStuckWatchdog.findLatestAlertForTarget(jobId, "123"));
    }
}
