package com.abi.ae2telegramnotify.handler;

import appeng.api.features.IPlayerRegistry;
import appeng.api.stacks.AmountFormat;
import appeng.api.stacks.GenericStack;
import appeng.crafting.CraftingLink;
import appeng.crafting.execution.ElapsedTimeTracker;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import com.abi.ae2telegramnotify.Config;
import com.abi.ae2telegramnotify.mixin.ExecutingCraftingJobAccessor;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.abi.ae2telegramnotify.telegram.NotificationBatcher;
import com.abi.ae2telegramnotify.telegram.ServerRussianLocalizer;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import com.abi.ae2telegramnotify.telegram.TelegramMessageFormatter;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.util.FakePlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class CraftingStuckWatchdog {
    private static final Logger LOGGER = LoggerFactory.getLogger(CraftingStuckWatchdog.class);

    /** Check each active crafting job at most once every 100 ticks (~5 seconds at 20 TPS). */
    public static final int CHECK_INTERVAL_TICKS = 100;

    static final long PRUNE_INTERVAL_MS = 5 * 60_000L;
    static final long INACTIVE_TTL_MS = 30 * 60_000L;

    private static final ProgressTracker TRACKER = new ProgressTracker();
    private static final Map<Object, List<PlayerTelegramStore.StuckAlertRef>> SENT_ALERTS = new ConcurrentHashMap<>();

    // Optional AE2 fields resolved lazily via reflection holder for compatibility across AE2 15.4.x/15.5.x-uelm
    // and to avoid loading AE2 classes during pure unit tests.
    private static final class JobFields {
        @Nullable
        static final Field LINK = findField(ExecutingCraftingJob.class, "link");
        @Nullable
        static final Field REMAINING_AMOUNT = findField(ExecutingCraftingJob.class, "remainingAmount");
        @Nullable
        static final Field SUSPENDED = findField(ExecutingCraftingJob.class, "suspended");
        @Nullable
        static final Field WAITING_FOR = findField(ExecutingCraftingJob.class, "waitingFor");
    }

    @Nullable
    private static String describeFirstWaitingItem(ExecutingCraftingJob job, String language) {
        if (JobFields.WAITING_FOR == null) {
            return null;
        }
        try {
            Object inv = JobFields.WAITING_FOR.get(job);
            if (!(inv instanceof appeng.crafting.inv.ListCraftingInventory lci) || lci.list == null || lci.list.isEmpty()) {
                return null;
            }
            appeng.api.stacks.AEKey bestKey = null;
            long bestAmount = 0L;
            for (var entry : lci.list) {
                long amt = entry.getLongValue();
                if (amt > bestAmount && entry.getKey() != null) {
                    bestAmount = amt;
                    bestKey = entry.getKey();
                }
            }
            if (bestKey == null) {
                return null;
            }
            String name = ServerRussianLocalizer.localize(bestKey.getDisplayName(), language);
            String formatted = bestKey.formatAmount(bestAmount, AmountFormat.FULL);
            return name + " ×\u00A0" + formatted;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int getActiveAlertCount() {
        return SENT_ALERTS.size();
    }

    public static com.google.gson.JsonObject buildCancelKeyboard(UUID craftingId, String language) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        return TelegramClient.buildInlineKeyboard(List.of(
                List.of(new TelegramClient.InlineButton(
                        isRu ? "✕ Отменить крафт" : "✕ Cancel craft",
                        "cancel:" + craftingId))
        ));
    }

    public static com.google.gson.JsonObject buildConfirmCancelKeyboard(UUID craftingId, String language) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        return TelegramClient.buildInlineKeyboard(List.of(
                List.of(
                        new TelegramClient.InlineButton(isRu ? "✓ Да, отменить" : "✓ Yes, cancel", "cancel_ok:" + craftingId),
                        new TelegramClient.InlineButton(isRu ? "← Нет" : "← No", "cancel_no:" + craftingId)
                )
        ));
    }

    @Nullable
    private static Field findField(Class<?> type, String name) {
        try {
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException | SecurityException e) {
            return null;
        }
    }

    private static boolean isJobSuspended(ExecutingCraftingJob job) {
        if (JobFields.SUSPENDED == null) {
            return false;
        }
        try {
            return JobFields.SUSPENDED.getBoolean(job);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            return false;
        }
    }

    private static long getRemainingAmount(ExecutingCraftingJob job) {
        if (JobFields.REMAINING_AMOUNT == null) {
            return 0L;
        }
        try {
            return JobFields.REMAINING_AMOUNT.getLong(job);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            return 0L;
        }
    }

    @Nullable
    private static CraftingLink getCraftingLink(ExecutingCraftingJob job) {
        if (JobFields.LINK == null) {
            return null;
        }
        try {
            Object val = JobFields.LINK.get(job);
            return val instanceof CraftingLink link ? link : null;
        } catch (IllegalAccessException | IllegalArgumentException e) {
            return null;
        }
    }

    private CraftingStuckWatchdog() {
    }

    public static void onJobTick(CraftingCPUCluster cluster, ExecutingCraftingJob job) {
        try {
            if (cluster == null || job == null) {
                return;
            }
            if (!Config.ENABLED.get()) {
                return;
            }
            int stuckAlertMinutes = Config.STUCK_ALERT_MINUTES.get();
            ExecutingCraftingJobAccessor accessor = (ExecutingCraftingJobAccessor) (Object) job;
            Object jobKey = resolveJobKey(job);
            if (stuckAlertMinutes <= 0) {
                TRACKER.clear(jobKey);
                return;
            }
            Config.syncApiKey();
            if (!Config.isBotConfigured()) {
                return;
            }
            String botToken = Config.BOT_TOKEN.get();
            if (isJobSuspended(job)) {
                TRACKER.clear(jobKey);
                return;
            }

            ElapsedTimeTracker timeTracker = accessor.ae2tg$getTimeTracker();
            long remainingItemCount = timeTracker != null ? timeTracker.getRemainingItemCount() : 0L;
            long remainingAmount = getRemainingAmount(job);
            long nowMs = System.currentTimeMillis();

            boolean shouldAlert = TRACKER.recordObservation(
                    jobKey,
                    remainingItemCount,
                    remainingAmount,
                    stuckAlertMinutes,
                    nowMs
            );
            if (!shouldAlert) {
                return;
            }

            long stallDurationMs = TRACKER.getStallDurationMs(jobKey, nowMs);
            sendStuckAlert(jobKey, job, cluster, accessor, botToken, stallDurationMs, remainingAmount);
        } catch (Exception e) {
            LOGGER.error("Unexpected error in AE2 crafting stuck watchdog", e);
        }
    }

    public static void loadState(PlayerTelegramStore store) {
        SENT_ALERTS.clear();
        for (var entry : store.loadStuckAlertMessages().entrySet()) {
            try {
                UUID craftingId = UUID.fromString(entry.getKey());
                SENT_ALERTS.put(craftingId, Collections.synchronizedList(new ArrayList<>(entry.getValue())));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    public static List<PlayerTelegramStore.StuckAlertRef> takeSentAlerts(@Nullable ExecutingCraftingJob job) {
        if (job == null) {
            return List.of();
        }
        try {
            Object jobKey = resolveJobKey(job);
            TRACKER.clear(jobKey);
            return removeAlertRefs(jobKey, PlayerTelegramStore.getInstance());
        } catch (Exception e) {
            LOGGER.debug("Failed to take sent stuck alerts for job", e);
            return List.of();
        }
    }

    static List<PlayerTelegramStore.StuckAlertRef> removeAlertRefs(Object jobKey, @Nullable PlayerTelegramStore store) {
        List<PlayerTelegramStore.StuckAlertRef> removed = SENT_ALERTS.remove(jobKey);
        if (store != null && jobKey instanceof UUID uuid) {
            store.saveStuckAlertMessages(uuid.toString(), List.of());
        }
        if (removed == null || removed.isEmpty()) {
            return List.of();
        }
        synchronized (removed) {
            return new ArrayList<>(removed);
        }
    }

    static void recordAlertRef(
            Object jobKey,
            PlayerTelegramStore.StuckAlertRef ref,
            @Nullable PlayerTelegramStore store
    ) {
        List<PlayerTelegramStore.StuckAlertRef> list = SENT_ALERTS.computeIfAbsent(
                jobKey, k -> Collections.synchronizedList(new ArrayList<>()));
        List<PlayerTelegramStore.StuckAlertRef> snapshot;
        synchronized (list) {
            list.removeIf(existing -> existing.messageId() == ref.messageId()
                    && existing.targetKey().equals(ref.targetKey()));
            list.add(ref);
            snapshot = new ArrayList<>(list);
        }
        if (store != null && jobKey instanceof UUID uuid) {
            store.saveStuckAlertMessages(uuid.toString(), snapshot);
        }
    }

    static void removeSingleAlertRef(
            Object jobKey,
            PlayerTelegramStore.StuckAlertRef ref,
            @Nullable PlayerTelegramStore store
    ) {
        List<PlayerTelegramStore.StuckAlertRef> list = SENT_ALERTS.get(jobKey);
        if (list == null) {
            return;
        }
        List<PlayerTelegramStore.StuckAlertRef> snapshot;
        synchronized (list) {
            list.removeIf(existing -> existing.messageId() == ref.messageId()
                    && existing.targetKey().equals(ref.targetKey()));
            if (list.isEmpty()) {
                SENT_ALERTS.remove(jobKey, list);
                snapshot = List.of();
            } else {
                snapshot = new ArrayList<>(list);
            }
        }
        if (store != null && jobKey instanceof UUID uuid) {
            store.saveStuckAlertMessages(uuid.toString(), snapshot);
        }
    }

    @Nullable
    static PlayerTelegramStore.StuckAlertRef findLatestAlertForTarget(Object jobKey, String targetKey) {
        List<PlayerTelegramStore.StuckAlertRef> list = SENT_ALERTS.get(jobKey);
        if (list == null) {
            return null;
        }
        synchronized (list) {
            for (int i = list.size() - 1; i >= 0; i--) {
                PlayerTelegramStore.StuckAlertRef ref = list.get(i);
                if (ref.targetKey().equals(targetKey)) {
                    return ref;
                }
            }
        }
        return null;
    }

    public static void clearJob(@Nullable ExecutingCraftingJob job) {
        if (job == null) {
            return;
        }
        try {
            Object jobKey = resolveJobKey(job);
            TRACKER.clear(jobKey);
            removeAlertRefs(jobKey, PlayerTelegramStore.getInstance());
        } catch (Exception e) {
            LOGGER.debug("Failed to clear stuck watchdog state for job", e);
        }
    }

    public static void clearAll() {
        TRACKER.clearAll();
        SENT_ALERTS.clear();
    }

    private static void sendStuckAlert(
            Object jobKey,
            ExecutingCraftingJob job,
            CraftingCPUCluster cluster,
            ExecutingCraftingJobAccessor accessor,
            String botToken,
            long stallDurationMs,
            long remainingAmount
    ) {
        if (!(cluster.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }

        Integer playerId = accessor.ae2tg$getPlayerId();
        if (playerId == null) {
            return;
        }

        MinecraftServer server = serverLevel.getServer();
        UUID playerUuid = IPlayerRegistry.getMapping(server).getProfileId(playerId);
        if (playerUuid == null) {
            LOGGER.debug("Unknown AE2 playerId={} for stuck crafting job", playerId);
            return;
        }

        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        ServerPlayer onlinePlayer = server.getPlayerList().getPlayer(playerUuid);
        String playerName = resolvePlayerName(server, store, playerUuid, onlinePlayer);

        if (Config.IGNORE_FAKE_PLAYERS.get()) {
            if (onlinePlayer instanceof FakePlayer || CraftingCompletionHandler.isLikelyFakePlayerName(playerName)) {
                return;
            }
        }

        if (onlinePlayer != null) {
            boolean offlineOnly = store.isEffectiveOnlyWhenOffline(playerUuid, Config.ONLY_WHEN_PLAYER_OFFLINE.get());
            if (offlineOnly) {
                return;
            }
        }

        GenericStack finalOutput = accessor.ae2tg$getFinalOutput();
        if (finalOutput == null) {
            return;
        }

        String itemId = finalOutput.what().getId().toString();
        if (!CraftingCompletionHandler.shouldNotifyItem(itemId, Config.ITEM_WHITELIST.get(), Config.ITEM_BLACKLIST.get())) {
            return;
        }

        Optional<PlayerTelegramStore.ResolvedTarget> targetOpt = store.resolveTarget(
                playerUuid,
                Config.DEFAULT_CHAT_ID.get(),
                Config.DEFAULT_THREAD_ID.get()
        );
        if (targetOpt.isEmpty()) {
            return;
        }

        if (onlinePlayer != null) {
            store.updateKnownName(playerUuid, playerName);
        }

        long totalAmount = finalOutput.amount();
        String formattedAmount = finalOutput.what().formatAmount(totalAmount, AmountFormat.FULL);
        if (remainingAmount > 0L && remainingAmount < totalAmount) {
            String formattedRemaining = finalOutput.what().formatAmount(remainingAmount, AmountFormat.FULL);
            formattedAmount = formattedRemaining + " / " + formattedAmount;
        }

        String language = store.getEffectiveLanguage(playerUuid, Config.LANGUAGE.get());
        String itemName = ServerRussianLocalizer.localize(finalOutput.what().getDisplayName(), language);
        String waitingHint = describeFirstWaitingItem(job, language);
        Component cpuNameComponent = cluster.getName();
        String cpuName = cpuNameComponent != null ? cpuNameComponent.getString() : null;
        String dimensionId = serverLevel.dimension().location().toString();
        boolean cpuActive = cluster.isActive();

        String message = formatStuckMessage(
                language,
                itemName,
                formattedAmount,
                playerName,
                cpuName,
                stallDurationMs,
                dimensionId,
                cpuActive,
                Config.INCLUDE_CPU_NAME.get(),
                Config.INCLUDE_DURATION.get(),
                Config.INCLUDE_DIMENSION.get(),
                waitingHint
        );

        PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
        String targetKey = target.formatDisplay();
        boolean personalBinding = store.getBinding(playerUuid) != null
                && store.getBinding(playerUuid).enabled;
        int globalMax = Config.MAX_VISIBLE_NOTIFICATIONS.get();
        int effectiveMax = personalBinding
                ? store.getEffectiveMaxVisibleNotifications(playerUuid, globalMax)
                : globalMax;

        String apiBaseUrl = Config.API_BASE_URL.get();
        int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
        TelegramClient.ProxyConfig proxy = Config.proxyConfig();
        boolean disableNotification = Config.shouldDisableNotification();
        com.google.gson.JsonObject cancelMarkup = (Config.ENABLE_BOT_POLLING.get() && jobKey instanceof UUID craftingUuid)
                ? buildCancelKeyboard(craftingUuid, language)
                : null;

        CraftingStatsTracker.recordStuckAlert();

        NotificationBatcher.TargetKey batchTarget = new NotificationBatcher.TargetKey(target.chatId(), target.threadId());
        PlayerTelegramStore.StuckAlertRef existing = findLatestAlertForTarget(jobKey, targetKey);
        if (existing != null) {
            TelegramClient.editMessageAsync(
                    apiBaseUrl, botToken, existing.chatId(), existing.messageId(), message, cancelMarkup, timeout, proxy
            ).thenAccept(editRes -> {
                if (editRes.ok()) {
                    CraftingDashboardManager.recordNotification(batchTarget, existing.messageId(), effectiveMax);
                } else if (CraftingDashboardManager.shouldRecreateDashboard(editRes)) {
                    removeSingleAlertRef(jobKey, existing, store);
                    sendNewStuckAlert(jobKey, store, playerUuid, playerName, personalBinding,
                            batchTarget, apiBaseUrl, botToken, message, cancelMarkup, timeout, proxy, disableNotification, effectiveMax);
                } else {
                    String safeError = TelegramClient.redactSecrets(editRes.error());
                    LOGGER.warn("Failed to update AE2 stuck alert messageId={} for player={}: {}",
                            existing.messageId(), playerName, safeError);
                }
            });
            return;
        }

        sendNewStuckAlert(jobKey, store, playerUuid, playerName, personalBinding,
                batchTarget, apiBaseUrl, botToken, message, cancelMarkup, timeout, proxy, disableNotification, effectiveMax);
    }

    private static void sendNewStuckAlert(
            Object jobKey,
            PlayerTelegramStore store,
            UUID playerUuid,
            String playerName,
            boolean personalBinding,
            NotificationBatcher.TargetKey target,
            String apiBaseUrl,
            String botToken,
            String message,
            @Nullable com.google.gson.JsonObject replyMarkup,
            int timeout,
            TelegramClient.ProxyConfig proxy,
            boolean disableNotification,
            int effectiveMax
    ) {
        TelegramClient.sendMessageAsync(
                apiBaseUrl,
                botToken,
                target.chatId(),
                target.threadId(),
                message,
                replyMarkup,
                timeout,
                proxy,
                disableNotification
        ).thenAccept(result -> {
            if (!result.ok()) {
                String safeError = TelegramClient.redactSecrets(result.error());
                LOGGER.warn("Failed to deliver AE2 stuck alert to target={} (player={}): {}",
                        target.formatDisplay(), playerName, safeError);
                if (result.statusCode() == 403 && personalBinding && store.setEnabled(playerUuid, false)) {
                    LOGGER.warn("Auto-paused Telegram notifications for player={} (HTTP 403: bot blocked or chat inaccessible)",
                            playerName);
                }
            } else if (result.messageId() > 0L) {
                recordAlertRef(
                        jobKey,
                        new PlayerTelegramStore.StuckAlertRef(target.chatId(), target.threadId(), result.messageId()),
                        store
                );
                CraftingDashboardManager.recordNotification(target, result.messageId(), effectiveMax);
            }
        });
    }

    public static String formatStuckMessage(
            String language,
            String itemName,
            String formattedAmount,
            String playerName,
            @Nullable String cpuName,
            long stallDurationMs,
            @Nullable String dimensionId,
            boolean cpuActive,
            boolean includeCpuName,
            boolean includeDuration,
            boolean includeDimension
    ) {
        return formatStuckMessage(language, itemName, formattedAmount, playerName, cpuName,
                stallDurationMs, dimensionId, cpuActive, includeCpuName, includeDuration, includeDimension, null);
    }

    public static String formatStuckMessage(
            String language,
            String itemName,
            String formattedAmount,
            String playerName,
            @Nullable String cpuName,
            long stallDurationMs,
            @Nullable String dimensionId,
            boolean cpuActive,
            boolean includeCpuName,
            boolean includeDuration,
            boolean includeDimension,
            @Nullable String waitingHint
    ) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        long stallNanos = Math.max(0L, stallDurationMs) * 1_000_000L;
        int width = 9;
        StringBuilder table = new StringBuilder();

        TelegramMessageFormatter.appendRow(table, isRu ? "Предмет" : "Item", width, itemName);
        table.append(TelegramMessageFormatter.MOBILE_DIVIDER).append('\n');
        TelegramMessageFormatter.appendRow(table, isRu ? "Осталось" : "Remaining", width, formattedAmount);
        if (waitingHint != null && !waitingHint.isBlank()) {
            TelegramMessageFormatter.appendRow(table, isRu ? "Ожидает" : "Waiting", width, waitingHint);
        }
        if (includeDuration && stallNanos > 0) {
            TelegramMessageFormatter.appendRow(table, isRu ? "Простой" : "Stalled", width,
                    TelegramMessageFormatter.formatTerminalDuration(stallNanos));
        }
        if (includeCpuName && cpuName != null && !cpuName.isBlank()) {
            TelegramMessageFormatter.appendRow(table, isRu ? "ЦП" : "CPU", width, cpuName);
        }
        TelegramMessageFormatter.appendRow(table, isRu ? "Игрок" : "Player", width, playerName);
        if (includeDimension && dimensionId != null && !dimensionId.isBlank()) {
            TelegramMessageFormatter.appendRow(table, isRu ? "Измерение" : "Dimension", width, dimensionId);
        }
        String status = isRu
                ? (cpuActive ? "ПРОВЕРЬТЕ РЕСУРСЫ" : "НЕТ ПИТАНИЯ")
                : (cpuActive ? "CHECK RESOURCES" : "POWER OFFLINE");
        TelegramMessageFormatter.appendRow(table, isRu ? "Статус" : "Status", width, status);

        String header = isRu ? "AE2 // ЗАВИСАНИЕ" : "AE2 // STALL ALERT";
        return "⚠️ <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    private static Object resolveJobKey(ExecutingCraftingJob job) {
        CraftingLink link = getCraftingLink(job);
        if (link != null && link.getCraftingID() != null) {
            return link.getCraftingID();
        }
        return new IdentityKey(job);
    }

    private static String resolvePlayerName(
            MinecraftServer server,
            PlayerTelegramStore store,
            UUID playerUuid,
            @Nullable ServerPlayer onlinePlayer
    ) {
        if (onlinePlayer != null) {
            return onlinePlayer.getGameProfile().getName();
        }
        PlayerTelegramStore.PlayerBinding binding = store.getBinding(playerUuid);
        if (binding != null && binding.lastKnownName != null && !binding.lastKnownName.isBlank()) {
            return binding.lastKnownName;
        }
        if (server.getProfileCache() != null) {
            Optional<GameProfile> cached = server.getProfileCache().get(playerUuid);
            if (cached.isPresent() && cached.get().getName() != null) {
                return cached.get().getName();
            }
        }
        return playerUuid.toString().substring(0, 8);
    }

    private static final class IdentityKey {
        private final Object target;
        private final int hash;

        private IdentityKey(Object target) {
            this.target = target;
            this.hash = System.identityHashCode(target);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityKey key && this.target == key.target;
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /**
     * Pure, thread-safe progress tracker for unit testing without Minecraft/AE2 runtime.
     */
    static final class ProgressTracker {
        private final Map<Object, JobState> states = new ConcurrentHashMap<>();
        private volatile long lastPruneTimeMs = 0L;

        boolean recordObservation(
                @Nullable Object jobKey,
                long remainingItemCount,
                int stuckAlertMinutes,
                long nowMs
        ) {
            return recordObservation(jobKey, remainingItemCount, 0L, stuckAlertMinutes, nowMs);
        }

        boolean recordObservation(
                @Nullable Object jobKey,
                long remainingItemCount,
                long remainingAmount,
                int stuckAlertMinutes,
                long nowMs
        ) {
            if (jobKey == null) {
                return false;
            }
            if (stuckAlertMinutes <= 0) {
                states.remove(jobKey);
                return false;
            }

            if (nowMs - lastPruneTimeMs >= PRUNE_INTERVAL_MS) {
                pruneStale(nowMs);
            }

            long thresholdMs = stuckAlertMinutes * 60_000L;
            boolean[] shouldAlert = {false};

            states.compute(jobKey, (key, existing) -> {
                if (existing == null) {
                    return new JobState(remainingItemCount, remainingAmount, nowMs);
                }
                existing.lastSeenTimeMs = nowMs;
                boolean madeProgress = remainingItemCount < existing.lastRemainingItemCount
                        || remainingAmount < existing.lastRemainingAmount;
                if (madeProgress) {
                    existing.lastRemainingItemCount = Math.min(existing.lastRemainingItemCount, remainingItemCount);
                    existing.lastRemainingAmount = Math.min(existing.lastRemainingAmount, remainingAmount);
                    existing.lastProgressTimeMs = nowMs;
                    existing.alertSent = false;
                    return existing;
                }
                if (!existing.alertSent && (nowMs - existing.lastProgressTimeMs) >= thresholdMs) {
                    existing.alertSent = true;
                    shouldAlert[0] = true;
                }
                return existing;
            });

            return shouldAlert[0];
        }

        void clear(@Nullable Object jobKey) {
            if (jobKey != null) {
                states.remove(jobKey);
            }
        }

        void clearAll() {
            states.clear();
            lastPruneTimeMs = 0L;
        }

        int pruneStale(long nowMs) {
            lastPruneTimeMs = nowMs;
            int before = states.size();
            states.entrySet().removeIf(entry -> (nowMs - entry.getValue().lastSeenTimeMs) >= INACTIVE_TTL_MS);
            return Math.max(0, before - states.size());
        }

        long getStallDurationMs(@Nullable Object jobKey, long nowMs) {
            if (jobKey == null) {
                return 0L;
            }
            JobState state = states.get(jobKey);
            return state != null ? Math.max(0L, nowMs - state.lastProgressTimeMs) : 0L;
        }

        int trackedCount() {
            return states.size();
        }

        private static final class JobState {
            long lastRemainingItemCount;
            long lastRemainingAmount;
            long lastProgressTimeMs;
            volatile long lastSeenTimeMs;
            boolean alertSent;

            JobState(long remainingItemCount, long remainingAmount, long nowMs) {
                this.lastRemainingItemCount = remainingItemCount;
                this.lastRemainingAmount = remainingAmount;
                this.lastProgressTimeMs = nowMs;
                this.lastSeenTimeMs = nowMs;
                this.alertSent = false;
            }
        }
    }
}
