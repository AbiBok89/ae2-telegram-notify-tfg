package com.abi.ae2telegramnotify.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerTelegramStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void bindSaveReloadAndResolve() {
        Path file = tempDir.resolve("players.json");
        UUID uuid = UUID.randomUUID();

        PlayerTelegramStore store = new PlayerTelegramStore(file);
        store.bind(uuid, "Steve", "123456789");
        assertEquals(Optional.of("123456789"), store.resolveChatId(uuid, "999999"));

        // Reload from disk
        PlayerTelegramStore reloaded = new PlayerTelegramStore(file);
        reloaded.load();
        assertEquals(Optional.of("123456789"), reloaded.resolveChatId(uuid, "999999"));
        assertNotNull(reloaded.getBinding(uuid));
        assertEquals("Steve", reloaded.getBinding(uuid).lastKnownName);

        // Toggle pauses notifications even when fallback exists
        assertFalse(reloaded.toggleEnabled(uuid));
        assertEquals(Optional.empty(), reloaded.resolveChatId(uuid, "999999"));

        // Toggle back resumes
        assertTrue(reloaded.toggleEnabled(uuid));
        assertEquals(Optional.of("123456789"), reloaded.resolveChatId(uuid, "999999"));

        // Unbind falls back to defaultChatId if provided
        assertTrue(reloaded.unbind(uuid));
        assertEquals(Optional.of("999999"), reloaded.resolveChatId(uuid, "999999"));
        assertEquals(Optional.empty(), reloaded.resolveChatId(uuid, ""));
    }

    @Test
    void linkCodeGenerationAndValidation() {
        Path file = tempDir.resolve("players.json");
        UUID uuid = UUID.randomUUID();

        PlayerTelegramStore store = new PlayerTelegramStore(file);
        String code = store.createLinkCode(uuid);
        assertTrue(code.startsWith("AE-"));
        assertEquals(9, code.length());

        PlayerTelegramStore.PendingLink pending = store.getValidLinkCode(uuid);
        assertNotNull(pending);
        assertEquals(code, pending.code());

        // Binding clears pending link code
        store.bind(uuid, "Alex", "-100555444");
        assertNull(store.getValidLinkCode(uuid));
    }

    @Test
    void threadIdAndOfflineOnlyPersistAtomically() {
        Path file = tempDir.resolve("players.json");
        Path tmpFile = tempDir.resolve("players.json.tmp");
        UUID uuid = UUID.randomUUID();

        PlayerTelegramStore store = new PlayerTelegramStore(file);
        store.bind(uuid, "Alex", "-1001234567890", 42);
        assertFalse(java.nio.file.Files.exists(tmpFile));

        Optional<PlayerTelegramStore.ResolvedTarget> target = store.resolveTarget(uuid, "999", 7);
        assertTrue(target.isPresent());
        assertEquals("-1001234567890", target.get().chatId());
        assertEquals(42, target.get().threadId());
        assertEquals("-1001234567890:42", target.get().formatDisplay());

        // Default global false -> toggled true
        assertFalse(store.isEffectiveOnlyWhenOffline(uuid, false));
        assertTrue(store.toggleOnlyWhenOffline(uuid, false));
        assertTrue(store.isEffectiveOnlyWhenOffline(uuid, false));

        // Reload and verify
        PlayerTelegramStore reloaded = new PlayerTelegramStore(file);
        reloaded.load();
        assertTrue(reloaded.isEffectiveOnlyWhenOffline(uuid, false));
        Optional<PlayerTelegramStore.ResolvedTarget> reloadedTarget = reloaded.resolveTarget(uuid, "", 0);
        assertTrue(reloadedTarget.isPresent());
        assertEquals(42, reloadedTarget.get().threadId());
    }

    @Test
    void updateOffsetAndSetEnabledPersist() {
        Path file = tempDir.resolve("ae2telegramnotify-players.json");
        UUID uuid = UUID.randomUUID();
        PlayerTelegramStore store = new PlayerTelegramStore(file);

        store.bind(uuid, "Steve", "12345");
        assertTrue(store.setEnabled(uuid, false));
        assertFalse(store.setEnabled(uuid, false));
        assertFalse(store.getBinding(uuid).enabled);

        store.saveUpdateOffset(98765L);
        assertEquals(98765L, store.loadUpdateOffset());

        // Dashboard state and recent notification IDs persist without clobbering offset
        store.saveDashboardMessageId("12345", 555L);
        store.saveRecentNotificationIds("12345", java.util.List.of(601L, 602L, 603L));
        assertEquals(98765L, store.loadUpdateOffset());
        assertEquals(555L, store.loadDashboardMessageIds().get("12345"));
        assertEquals(java.util.List.of(601L, 602L, 603L), store.loadRecentNotificationIds().get("12345"));

        // Per-player dashboard & keep preferences
        assertTrue(store.isEffectiveDashboardEnabled(uuid, true));
        assertFalse(store.toggleDashboardEnabled(uuid, true));
        assertTrue(store.setMaxVisibleNotifications(uuid, 5));
        assertEquals(5, store.getEffectiveMaxVisibleNotifications(uuid, 3));

        // Stuck alert refs persist cleanly alongside other state
        String craftingId = UUID.randomUUID().toString();
        PlayerTelegramStore.StuckAlertRef ref = new PlayerTelegramStore.StuckAlertRef("12345", null, 777L);
        store.saveStuckAlertMessages(craftingId, java.util.List.of(ref));
        assertEquals(98765L, store.loadUpdateOffset());
        assertEquals(555L, store.loadDashboardMessageIds().get("12345"));
        assertEquals(java.util.List.of(ref), store.loadStuckAlertMessages().get(craftingId));

        store.saveStuckAlertMessages(craftingId, java.util.List.of());
        assertNull(store.loadStuckAlertMessages().get(craftingId));

        // Personal thresholds, language, and chatId lookup
        assertTrue(store.setMinElapsedSeconds(uuid, 45));
        assertEquals(45, store.getEffectiveMinElapsedSeconds(uuid, 0));
        assertTrue(store.setMinAmount(uuid, 16L));
        assertEquals(16L, store.getEffectiveMinAmount(uuid, 1L));
        assertTrue(store.setLanguage(uuid, "en"));
        assertEquals("en", store.getEffectiveLanguage(uuid, "ru"));
        assertEquals(uuid, store.findUuidByChatId("12345"));

        String code = store.createLinkCode(uuid);
        assertEquals(uuid, store.findPendingLinkOwner("/start " + code.toLowerCase()));
    }
}
