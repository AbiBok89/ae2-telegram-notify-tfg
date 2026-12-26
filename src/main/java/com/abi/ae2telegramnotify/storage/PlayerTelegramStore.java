package com.abi.ae2telegramnotify.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class PlayerTelegramStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlayerTelegramStore.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, PlayerBinding>>() {}.getType();
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final long LINK_CODE_TTL_SECONDS = 300;

    private static volatile PlayerTelegramStore instance;

    private final Path storagePath;
    private final Map<UUID, PlayerBinding> bindings = new ConcurrentHashMap<>();
    private final Map<UUID, PendingLink> pendingLinks = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean dirty = false;

    public PlayerTelegramStore(Path storagePath) {
        this.storagePath = storagePath;
    }

    public static PlayerTelegramStore getInstance() {
        if (instance == null) {
            synchronized (PlayerTelegramStore.class) {
                if (instance == null) {
                    Path path = FMLPaths.CONFIGDIR.get().resolve("ae2telegramnotify-players.json");
                    instance = new PlayerTelegramStore(path);
                }
            }
        }
        return instance;
    }

    public synchronized void load() {
        bindings.clear();
        if (!Files.exists(storagePath)) {
            return;
        }
        try {
            String json = Files.readString(storagePath, StandardCharsets.UTF_8);
            if (json.isBlank()) {
                return;
            }
            Map<String, PlayerBinding> loaded = GSON.fromJson(json, MAP_TYPE);
            if (loaded != null) {
                for (var entry : loaded.entrySet()) {
                    try {
                        UUID uuid = UUID.fromString(entry.getKey());
                        PlayerBinding binding = entry.getValue();
                        if (binding != null && binding.chatId != null && !binding.chatId.isBlank()) {
                            bindings.put(uuid, binding);
                        }
                    } catch (IllegalArgumentException e) {
                        LOGGER.warn("Skipping invalid player UUID in {}: {}", storagePath, entry.getKey());
                    }
                }
            }
            dirty = false;
            LOGGER.info("Loaded {} Telegram player bindings from {}", bindings.size(), storagePath);
        } catch (Exception e) {
            LOGGER.error("Failed to load Telegram player bindings from {}", storagePath, e);
        }
    }

    public synchronized void save() {
        Path tempPath = storagePath.resolveSibling(storagePath.getFileName().toString() + ".tmp");
        try {
            Path parent = storagePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, PlayerBinding> serializable = new LinkedHashMap<>();
            bindings.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> serializable.put(e.getKey().toString(), e.getValue()));

            Files.writeString(tempPath, GSON.toJson(serializable), StandardCharsets.UTF_8);
            try {
                Files.move(tempPath, storagePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempPath, storagePath, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException e) {
            LOGGER.error("Failed to save Telegram player bindings to {}", storagePath, e);
            try {
                Files.deleteIfExists(tempPath);
            } catch (IOException ignored) {
            }
        }
    }

    public void saveIfDirty() {
        if (dirty) {
            save();
        }
    }

    public void bind(UUID playerUuid, String playerName, String chatId) {
        bind(playerUuid, playerName, chatId, null);
    }

    public void bind(UUID playerUuid, String playerName, String chatId, @Nullable Integer threadId) {
        String trimmedChatId = chatId.trim();
        Integer normalizedThreadId = (threadId != null && threadId > 0) ? threadId : null;
        PlayerBinding existing = bindings.get(playerUuid);
        Boolean previousOfflineOnly = existing != null ? existing.onlyWhenOffline : null;
        Boolean previousDashboard = existing != null ? existing.dashboardEnabled : null;
        Integer previousMaxKeep = existing != null ? existing.maxVisibleNotifications : null;
        Integer previousMinElapsed = existing != null ? existing.minElapsedSeconds : null;
        Long previousMinAmount = existing != null ? existing.minAmount : null;
        String previousLanguage = existing != null ? existing.language : null;

        PlayerBinding binding = new PlayerBinding(
                playerName,
                trimmedChatId,
                normalizedThreadId,
                true,
                previousOfflineOnly,
                Instant.now().getEpochSecond()
        );
        binding.dashboardEnabled = previousDashboard;
        binding.maxVisibleNotifications = previousMaxKeep;
        binding.minElapsedSeconds = previousMinElapsed;
        binding.minAmount = previousMinAmount;
        binding.language = previousLanguage;
        bindings.put(playerUuid, binding);
        pendingLinks.remove(playerUuid);
        dirty = true;
        save();
    }

    public boolean unbind(UUID playerUuid) {
        PlayerBinding removed = bindings.remove(playerUuid);
        pendingLinks.remove(playerUuid);
        if (removed != null) {
            dirty = true;
            save();
            return true;
        }
        return false;
    }

    public boolean toggleEnabled(UUID playerUuid) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return false;
        }
        existing.enabled = !existing.enabled;
        dirty = true;
        save();
        return existing.enabled;
    }

    public boolean setEnabled(UUID playerUuid, boolean enabled) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null || existing.enabled == enabled) {
            return false;
        }
        existing.enabled = enabled;
        dirty = true;
        save();
        return true;
    }

    private static final Type STATE_TYPE = new TypeToken<StateData>() {}.getType();

    public long loadUpdateOffset() {
        return readState().lastUpdateOffset;
    }

    public synchronized void saveUpdateOffset(long offset) {
        if (offset <= 0L) {
            return;
        }
        StateData state = readState();
        if (offset > state.lastUpdateOffset) {
            state.lastUpdateOffset = offset;
            writeState(state);
        }
    }

    public Map<String, Long> loadDashboardMessageIds() {
        StateData state = readState();
        return state.dashboardMessages != null ? new LinkedHashMap<>(state.dashboardMessages) : new LinkedHashMap<>();
    }

    public synchronized void saveDashboardMessageId(String chatKey, long messageId) {
        if (chatKey == null || chatKey.isBlank()) {
            return;
        }
        StateData state = readState();
        if (state.dashboardMessages == null) {
            state.dashboardMessages = new LinkedHashMap<>();
        }
        if (messageId > 0L) {
            state.dashboardMessages.put(chatKey, messageId);
        } else {
            state.dashboardMessages.remove(chatKey);
        }
        writeState(state);
    }

    public Map<String, java.util.List<Long>> loadRecentNotificationIds() {
        StateData state = readState();
        Map<String, java.util.List<Long>> copy = new LinkedHashMap<>();
        if (state.recentNotificationIds != null) {
            for (var e : state.recentNotificationIds.entrySet()) {
                if (e.getValue() != null) {
                    copy.put(e.getKey(), new java.util.ArrayList<>(e.getValue()));
                }
            }
        }
        return copy;
    }

    public synchronized void saveRecentNotificationIds(String chatKey, java.util.List<Long> messageIds) {
        if (chatKey == null || chatKey.isBlank()) {
            return;
        }
        StateData state = readState();
        if (state.recentNotificationIds == null) {
            state.recentNotificationIds = new LinkedHashMap<>();
        }
        if (messageIds == null || messageIds.isEmpty()) {
            state.recentNotificationIds.remove(chatKey);
        } else {
            state.recentNotificationIds.put(chatKey, new java.util.ArrayList<>(messageIds));
        }
        writeState(state);
    }

    public Map<String, java.util.List<StuckAlertRef>> loadStuckAlertMessages() {
        StateData state = readState();
        Map<String, java.util.List<StuckAlertRef>> copy = new LinkedHashMap<>();
        if (state.stuckAlertMessages != null) {
            for (var e : state.stuckAlertMessages.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    copy.put(e.getKey(), new java.util.ArrayList<>(e.getValue()));
                }
            }
        }
        return copy;
    }

    public synchronized void saveStuckAlertMessages(String craftingId, @Nullable java.util.List<StuckAlertRef> refs) {
        if (craftingId == null || craftingId.isBlank()) {
            return;
        }
        StateData state = readState();
        if (state.stuckAlertMessages == null) {
            state.stuckAlertMessages = new LinkedHashMap<>();
        }
        if (refs == null || refs.isEmpty()) {
            state.stuckAlertMessages.remove(craftingId);
        } else {
            state.stuckAlertMessages.put(craftingId, new java.util.ArrayList<>(refs));
        }
        writeState(state);
    }

    private StateData readState() {
        Path statePath = getStatePath();
        if (!Files.exists(statePath)) {
            return new StateData();
        }
        try {
            String raw = Files.readString(statePath, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return new StateData();
            }
            StateData loaded = GSON.fromJson(raw, STATE_TYPE);
            if (loaded != null) {
                loaded.lastUpdateOffset = Math.max(0L, loaded.lastUpdateOffset);
                if (loaded.dashboardMessages == null) {
                    loaded.dashboardMessages = new LinkedHashMap<>();
                }
                if (loaded.recentNotificationIds == null) {
                    loaded.recentNotificationIds = new LinkedHashMap<>();
                }
                if (loaded.stuckAlertMessages == null) {
                    loaded.stuckAlertMessages = new LinkedHashMap<>();
                }
                return loaded;
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load Telegram state from {}: {}", statePath, e.getMessage());
        }
        return new StateData();
    }

    private void writeState(StateData state) {
        Path statePath = getStatePath();
        Path tempPath = statePath.resolveSibling(statePath.getFileName().toString() + ".tmp");
        try {
            Path parent = statePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(tempPath, GSON.toJson(state), StandardCharsets.UTF_8);
            try {
                Files.move(tempPath, statePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempPath, statePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to save Telegram state to {}: {}", statePath, e.getMessage());
            try {
                Files.deleteIfExists(tempPath);
            } catch (IOException ignored) {
            }
        }
    }

    private static final class StateData {
        long lastUpdateOffset = 0L;
        Map<String, Long> dashboardMessages = new LinkedHashMap<>();
        Map<String, java.util.List<Long>> recentNotificationIds = new LinkedHashMap<>();
        Map<String, java.util.List<StuckAlertRef>> stuckAlertMessages = new LinkedHashMap<>();
    }

    public record StuckAlertRef(String chatId, @Nullable Integer threadId, long messageId) {
        public String targetKey() {
            return threadId != null && threadId > 0 ? chatId + ":" + threadId : chatId;
        }
    }

    private Path getStatePath() {
        String name = storagePath.getFileName().toString();
        if (name.endsWith("-players.json")) {
            return storagePath.resolveSibling(name.replace("-players.json", "-state.json"));
        }
        return storagePath.resolveSibling("ae2telegramnotify-state.json");
    }

    public boolean toggleOnlyWhenOffline(UUID playerUuid, boolean globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return globalDefault;
        }
        boolean current = existing.onlyWhenOffline != null ? existing.onlyWhenOffline : globalDefault;
        existing.onlyWhenOffline = !current;
        dirty = true;
        save();
        return existing.onlyWhenOffline;
    }

    public boolean isEffectiveOnlyWhenOffline(UUID playerUuid, boolean globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.onlyWhenOffline != null) {
            return existing.onlyWhenOffline;
        }
        return globalDefault;
    }

    public boolean toggleDashboardEnabled(UUID playerUuid, boolean globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return globalDefault;
        }
        boolean current = existing.dashboardEnabled != null ? existing.dashboardEnabled : globalDefault;
        existing.dashboardEnabled = !current;
        dirty = true;
        save();
        return existing.dashboardEnabled;
    }

    public boolean isEffectiveDashboardEnabled(UUID playerUuid, boolean globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.dashboardEnabled != null) {
            return existing.dashboardEnabled;
        }
        return globalDefault;
    }

    public boolean setMaxVisibleNotifications(UUID playerUuid, int maxKeep) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return false;
        }
        existing.maxVisibleNotifications = Math.max(0, Math.min(50, maxKeep));
        dirty = true;
        save();
        return true;
    }

    public int getEffectiveMaxVisibleNotifications(UUID playerUuid, int globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.maxVisibleNotifications != null && existing.maxVisibleNotifications >= 0) {
            return existing.maxVisibleNotifications;
        }
        return Math.max(0, globalDefault);
    }

    public boolean setMinElapsedSeconds(UUID playerUuid, int seconds) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return false;
        }
        existing.minElapsedSeconds = Math.max(0, Math.min(86400, seconds));
        dirty = true;
        save();
        return true;
    }

    public int getEffectiveMinElapsedSeconds(UUID playerUuid, int globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.minElapsedSeconds != null && existing.minElapsedSeconds >= 0) {
            return existing.minElapsedSeconds;
        }
        return Math.max(0, globalDefault);
    }

    public boolean setMinAmount(UUID playerUuid, long amount) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return false;
        }
        existing.minAmount = Math.max(1L, amount);
        dirty = true;
        save();
        return true;
    }

    public long getEffectiveMinAmount(UUID playerUuid, long globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.minAmount != null && existing.minAmount >= 1L) {
            return existing.minAmount;
        }
        return Math.max(1L, globalDefault);
    }

    public boolean setLanguage(UUID playerUuid, @Nullable String language) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing == null) {
            return false;
        }
        if (language == null || language.isBlank()) {
            existing.language = null;
        } else {
            existing.language = language.trim().toLowerCase(java.util.Locale.ROOT).startsWith("en") ? "en" : "ru";
        }
        dirty = true;
        save();
        return true;
    }

    public String getEffectiveLanguage(UUID playerUuid, String globalDefault) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && existing.language != null && !existing.language.isBlank()) {
            return existing.language;
        }
        return globalDefault;
    }

    @Nullable
    public UUID findUuidByChatId(@Nullable String chatId) {
        if (chatId == null || chatId.isBlank()) {
            return null;
        }
        String trimmed = chatId.trim();
        for (var entry : bindings.entrySet()) {
            PlayerBinding b = entry.getValue();
            if (b != null && b.chatId != null && b.chatId.trim().equals(trimmed)) {
                return entry.getKey();
            }
        }
        return null;
    }

    @Nullable
    public UUID findPendingLinkOwner(@Nullable String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        purgeExpiredCodes();
        String upper = rawText.trim().toUpperCase(java.util.Locale.ROOT);
        String candidate = upper.startsWith("/START ") ? upper.substring("/START ".length()).trim() : upper;
        if (candidate.isEmpty()) {
            return null;
        }
        for (var entry : pendingLinks.entrySet()) {
            if (entry.getValue().code().equalsIgnoreCase(candidate)) {
                return entry.getKey();
            }
        }
        return null;
    }

    public void updateKnownName(UUID playerUuid, String playerName) {
        PlayerBinding existing = bindings.get(playerUuid);
        if (existing != null && playerName != null && !playerName.equals(existing.lastKnownName)) {
            existing.lastKnownName = playerName;
            dirty = true;
        }
    }

    @Nullable
    public PlayerBinding getBinding(UUID playerUuid) {
        return bindings.get(playerUuid);
    }

    public Map<UUID, PlayerBinding> getAllBindings() {
        return Collections.unmodifiableMap(bindings);
    }

    public Optional<String> resolveChatId(UUID playerUuid, @Nullable String fallbackDefaultChatId) {
        return resolveTarget(playerUuid, fallbackDefaultChatId, 0).map(ResolvedTarget::chatId);
    }

    /**
     * Resolves the target Telegram chat ID and optional forum topic thread ID for a player.
     * Returns empty if the player explicitly disabled their binding or if neither a personal binding
     * nor a fallback defaultChatId is configured.
     */
    public Optional<ResolvedTarget> resolveTarget(
            UUID playerUuid,
            @Nullable String fallbackDefaultChatId,
            int fallbackDefaultThreadId
    ) {
        PlayerBinding binding = bindings.get(playerUuid);
        if (binding != null) {
            if (!binding.enabled) {
                return Optional.empty();
            }
            if (binding.chatId != null && !binding.chatId.isBlank()) {
                Integer threadId = (binding.threadId != null && binding.threadId > 0) ? binding.threadId : null;
                return Optional.of(new ResolvedTarget(binding.chatId.trim(), threadId));
            }
        }
        if (fallbackDefaultChatId != null && !fallbackDefaultChatId.isBlank()) {
            Integer threadId = fallbackDefaultThreadId > 0 ? fallbackDefaultThreadId : null;
            return Optional.of(new ResolvedTarget(fallbackDefaultChatId.trim(), threadId));
        }
        return Optional.empty();
    }

    public String createLinkCode(UUID playerUuid) {
        purgeExpiredCodes();
        StringBuilder sb = new StringBuilder("AE-");
        for (int i = 0; i < 6; i++) {
            sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        String code = sb.toString();
        long now = Instant.now().getEpochSecond();
        pendingLinks.put(playerUuid, new PendingLink(code, now + LINK_CODE_TTL_SECONDS));
        return code;
    }

    @Nullable
    public PendingLink getValidLinkCode(UUID playerUuid) {
        purgeExpiredCodes();
        PendingLink pending = pendingLinks.get(playerUuid);
        if (pending != null && pending.expiresAtEpochSeconds >= Instant.now().getEpochSecond()) {
            return pending;
        }
        return null;
    }

    private void purgeExpiredCodes() {
        long now = Instant.now().getEpochSecond();
        pendingLinks.entrySet().removeIf(e -> e.getValue().expiresAtEpochSeconds < now);
    }

    public static class PlayerBinding {
        public String lastKnownName;
        public String chatId;
        @Nullable
        public Integer threadId;
        public boolean enabled;
        @Nullable
        public Boolean onlyWhenOffline;
        @Nullable
        public Boolean dashboardEnabled;
        @Nullable
        public Integer maxVisibleNotifications;
        @Nullable
        public Integer minElapsedSeconds;
        @Nullable
        public Long minAmount;
        @Nullable
        public String language;
        public long boundAtEpochSeconds;

        public PlayerBinding() {
        }

        public PlayerBinding(String lastKnownName, String chatId, boolean enabled, long boundAtEpochSeconds) {
            this(lastKnownName, chatId, null, enabled, null, boundAtEpochSeconds);
        }

        public PlayerBinding(
                String lastKnownName,
                String chatId,
                @Nullable Integer threadId,
                boolean enabled,
                @Nullable Boolean onlyWhenOffline,
                long boundAtEpochSeconds
        ) {
            this.lastKnownName = lastKnownName;
            this.chatId = chatId;
            this.threadId = threadId;
            this.enabled = enabled;
            this.onlyWhenOffline = onlyWhenOffline;
            this.boundAtEpochSeconds = boundAtEpochSeconds;
        }
    }

    public record ResolvedTarget(String chatId, @Nullable Integer threadId) {
        public String formatDisplay() {
            return threadId != null && threadId > 0 ? chatId + ":" + threadId : chatId;
        }
    }

    public record PendingLink(String code, long expiresAtEpochSeconds) {
    }
}
