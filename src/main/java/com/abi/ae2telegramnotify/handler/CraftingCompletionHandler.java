package com.abi.ae2telegramnotify.handler;

import appeng.api.features.IPlayerRegistry;
import appeng.api.stacks.AmountFormat;
import appeng.api.stacks.GenericStack;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

public final class CraftingCompletionHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(CraftingCompletionHandler.class);
    private static final NotificationBatcher BATCHER = new NotificationBatcher(CraftingCompletionHandler::dispatchBatch);

    private CraftingCompletionHandler() {
    }

    public static void shutdownBatcher() {
        BATCHER.shutdown();
    }

    public static void handleJobFinished(CraftingCPUCluster cluster, ExecutingCraftingJob job) {
        handleJobStatus(cluster, job, false, List.of());
    }

    public static void handleJobStatus(CraftingCPUCluster cluster, ExecutingCraftingJob job, boolean cancelled) {
        handleJobStatus(cluster, job, cancelled, List.of());
    }

    public static void handleJobStatus(
            CraftingCPUCluster cluster,
            ExecutingCraftingJob job,
            boolean cancelled,
            @Nullable List<PlayerTelegramStore.StuckAlertRef> stuckAlerts
    ) {
        List<PlayerTelegramStore.StuckAlertRef> alerts = stuckAlerts != null ? stuckAlerts : List.of();
        try {
            if (!Config.ENABLED.get()) {
                return;
            }
            if (cancelled && !Config.NOTIFY_ON_CANCEL.get()) {
                if (!alerts.isEmpty()) {
                    Config.syncApiKey();
                    if (Config.isBotConfigured()) {
                        deleteAlertMessages(alerts, Config.API_BASE_URL.get(), Config.BOT_TOKEN.get(),
                                Config.REQUEST_TIMEOUT_SECONDS.get(), Config.proxyConfig());
                    }
                }
                return;
            }

            Config.syncApiKey();
            if (!Config.isBotConfigured()) {
                return;
            }
            String botToken = Config.BOT_TOKEN.get();

            if (!(cluster.getLevel() instanceof ServerLevel serverLevel)) {
                return;
            }

            ExecutingCraftingJobAccessor accessor = (ExecutingCraftingJobAccessor) (Object) job;
            Integer playerId = accessor.ae2tg$getPlayerId();
            if (playerId == null) {
                return;
            }

            MinecraftServer server = serverLevel.getServer();
            UUID playerUuid = IPlayerRegistry.getMapping(server).getProfileId(playerId);
            if (playerUuid == null) {
                LOGGER.debug("Unknown AE2 playerId={} for {} crafting job", playerId, cancelled ? "cancelled" : "finished");
                return;
            }

            PlayerTelegramStore store = PlayerTelegramStore.getInstance();
            ServerPlayer onlinePlayer = server.getPlayerList().getPlayer(playerUuid);
            String playerName = resolvePlayerName(server, store, playerUuid, onlinePlayer);

            if (Config.IGNORE_FAKE_PLAYERS.get()) {
                if (onlinePlayer instanceof FakePlayer || isLikelyFakePlayerName(playerName)) {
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

            long amount = finalOutput.amount();
            long minAmount = store.getEffectiveMinAmount(playerUuid, Config.MIN_AMOUNT.get());
            if (amount < minAmount && alerts.isEmpty()) {
                return;
            }

            String itemId = finalOutput.what().getId().toString();
            if (!shouldNotifyItem(itemId, Config.ITEM_WHITELIST.get(), Config.ITEM_BLACKLIST.get()) && alerts.isEmpty()) {
                return;
            }

            ElapsedTimeTracker tracker = accessor.ae2tg$getTimeTracker();
            long elapsedNanos = tracker != null ? Math.max(0L, tracker.getElapsedTime()) : 0L;
            long minElapsedNanos = store.getEffectiveMinElapsedSeconds(playerUuid, Config.MIN_ELAPSED_SECONDS.get()) * 1_000_000_000L;
            if (!cancelled && elapsedNanos < minElapsedNanos && alerts.isEmpty()) {
                return;
            }

            String playerLanguage = store.getEffectiveLanguage(playerUuid, Config.LANGUAGE.get());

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

            String itemName = ServerRussianLocalizer.localize(finalOutput.what().getDisplayName(), playerLanguage);
            if (cancelled) {
                CraftingStatsTracker.recordCancelled();
            } else {
                CraftingStatsTracker.recordFinished(itemName, elapsedNanos);
            }
            String formattedAmount = finalOutput.what().formatAmount(amount, AmountFormat.FULL);
            Component cpuNameComponent = cluster.getName();
            String cpuName = cpuNameComponent != null ? cpuNameComponent.getString() : null;
            String dimensionId = serverLevel.dimension().location().toString();

            PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
            CraftingDashboardManager.observeCluster(cluster, job);
            boolean personalBinding = store.getBinding(playerUuid) != null
                    && store.getBinding(playerUuid).enabled;

            NotificationBatcher.TargetKey key = new NotificationBatcher.TargetKey(target.chatId(), target.threadId());
            if (!alerts.isEmpty()) {
                int globalMax = Config.MAX_VISIBLE_NOTIFICATIONS.get();
                int effectiveMax = personalBinding
                        ? store.getEffectiveMaxVisibleNotifications(playerUuid, globalMax)
                        : globalMax;
                String statusMessage = cancelled
                        ? TelegramMessageFormatter.formatCancelledMessage(
                        playerLanguage, itemName, formattedAmount, playerName, cpuName,
                        elapsedNanos, dimensionId, Config.INCLUDE_CPU_NAME.get(),
                        Config.INCLUDE_DURATION.get(), Config.INCLUDE_DIMENSION.get())
                        : TelegramMessageFormatter.formatCompletionMessage(
                        playerLanguage, itemName, formattedAmount, playerName, cpuName,
                        elapsedNanos, dimensionId, Config.INCLUDE_CPU_NAME.get(),
                        Config.INCLUDE_DURATION.get(), Config.INCLUDE_DIMENSION.get());
                replaceStuckAlertsWithStatus(
                        key, alerts, statusMessage, botToken, playerUuid, playerName,
                        personalBinding, effectiveMax, store
                );
                return;
            }

            NotificationBatcher.BatchEntry entry = new NotificationBatcher.BatchEntry(
                    playerUuid,
                    playerName,
                    personalBinding,
                    cancelled,
                    itemName,
                    formattedAmount,
                    cpuName,
                    elapsedNanos,
                    dimensionId
            );
            BATCHER.enqueue(key, entry, Config.BATCH_WINDOW_SECONDS.get());
        } catch (Exception e) {
            LOGGER.error("Unexpected error handling AE2 crafting completion", e);
        }
    }

    private static void replaceStuckAlertsWithStatus(
            NotificationBatcher.TargetKey target,
            List<PlayerTelegramStore.StuckAlertRef> alerts,
            String statusMessage,
            String botToken,
            UUID playerUuid,
            String playerName,
            boolean personalBinding,
            int effectiveMax,
            PlayerTelegramStore store
    ) {
        String apiBaseUrl = Config.API_BASE_URL.get();
        int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
        TelegramClient.ProxyConfig proxy = Config.proxyConfig();
        String targetKey = target.formatDisplay();

        PlayerTelegramStore.StuckAlertRef toEdit = null;
        List<PlayerTelegramStore.StuckAlertRef> toDelete = new ArrayList<>();
        for (int i = alerts.size() - 1; i >= 0; i--) {
            PlayerTelegramStore.StuckAlertRef ref = alerts.get(i);
            if (toEdit == null && ref.targetKey().equals(targetKey) && ref.messageId() > 0L) {
                toEdit = ref;
            } else {
                toDelete.add(ref);
            }
        }

        if (!toDelete.isEmpty()) {
            deleteAlertMessages(toDelete, apiBaseUrl, botToken, timeout, proxy);
        }

        if (toEdit == null) {
            sendFreshCompletionMessage(target, statusMessage, botToken, playerUuid, playerName,
                    personalBinding, effectiveMax, store, apiBaseUrl, timeout, proxy);
            return;
        }

        final PlayerTelegramStore.StuckAlertRef editRef = toEdit;
        TelegramClient.editMessageAsync(
                apiBaseUrl, botToken, editRef.chatId(), editRef.messageId(), statusMessage, timeout, proxy
        ).thenAccept(editRes -> {
            if (editRes.ok()) {
                CraftingDashboardManager.recordNotification(target, editRef.messageId(), effectiveMax);
                CraftingDashboardManager.forceRefreshNextTick();
            } else if (CraftingDashboardManager.shouldRecreateDashboard(editRes)) {
                // Old stuck alert was deleted (e.g. by user or by keep limit) — send fresh status message
                sendFreshCompletionMessage(target, statusMessage, botToken, playerUuid, playerName,
                        personalBinding, effectiveMax, store, apiBaseUrl, timeout, proxy);
            } else {
                String safeError = TelegramClient.redactSecrets(editRes.error());
                LOGGER.warn("Failed to replace stuck alert messageId={} for player={}: {}",
                        editRef.messageId(), playerName, safeError);
                if (editRes.statusCode() == 403 && personalBinding && store.setEnabled(playerUuid, false)) {
                    LOGGER.warn("Auto-paused Telegram notifications for player={} (HTTP 403: bot blocked or chat inaccessible)",
                            playerName);
                }
            }
        });
    }

    private static void sendFreshCompletionMessage(
            NotificationBatcher.TargetKey target,
            String statusMessage,
            String botToken,
            UUID playerUuid,
            String playerName,
            boolean personalBinding,
            int effectiveMax,
            PlayerTelegramStore store,
            String apiBaseUrl,
            int timeout,
            TelegramClient.ProxyConfig proxy
    ) {
        TelegramClient.sendMessageAsync(
                apiBaseUrl, botToken, target.chatId(), target.threadId(), statusMessage,
                timeout, proxy, Config.shouldDisableNotification()
        ).thenAccept(result -> {
            if (!result.ok()) {
                String safeError = TelegramClient.redactSecrets(result.error());
                LOGGER.warn("Failed to deliver AE2 Telegram notification to target={} for player={}: {}",
                        target.formatDisplay(), playerName, safeError);
                if (result.statusCode() == 403 && personalBinding && store.setEnabled(playerUuid, false)) {
                    LOGGER.warn("Auto-paused Telegram notifications for player={} (HTTP 403: bot blocked or chat inaccessible)",
                            playerName);
                }
            } else {
                CraftingDashboardManager.recordNotification(target, result.messageId(), effectiveMax);
                CraftingDashboardManager.forceRefreshNextTick();
            }
        });
    }

    private static void deleteAlertMessages(
            List<PlayerTelegramStore.StuckAlertRef> alerts,
            String apiBaseUrl,
            String botToken,
            int timeout,
            TelegramClient.ProxyConfig proxy
    ) {
        for (PlayerTelegramStore.StuckAlertRef ref : alerts) {
            if (ref.messageId() > 0L) {
                TelegramClient.deleteMessageAsync(apiBaseUrl, botToken, ref.chatId(), ref.messageId(), timeout, proxy)
                        .thenAccept(res -> {
                            if (!res.ok() && res.statusCode() != 400) {
                                LOGGER.debug("Failed to delete old stuck alert {}: {}",
                                        ref.messageId(), TelegramClient.redactSecrets(res.error()));
                            }
                        });
            }
        }
    }

    private static void dispatchBatch(
            NotificationBatcher.TargetKey target,
            List<NotificationBatcher.BatchEntry> entries
    ) {
        try {
            if (!Config.ENABLED.get() || entries.isEmpty()) {
                return;
            }
            Config.syncApiKey();
            if (!Config.isBotConfigured()) {
                return;
            }
            String botToken = Config.BOT_TOKEN.get();

            String batchLang = Config.LANGUAGE.get();
            PlayerTelegramStore storeForLang = PlayerTelegramStore.getInstance();
            for (NotificationBatcher.BatchEntry e : entries) {
                if (e.personalBinding()) {
                    batchLang = storeForLang.getEffectiveLanguage(e.playerUuid(), batchLang);
                    break;
                }
            }
            String message = TelegramMessageFormatter.formatBatchMessage(
                    batchLang,
                    entries,
                    Config.INCLUDE_CPU_NAME.get(),
                    Config.INCLUDE_DURATION.get(),
                    Config.INCLUDE_DIMENSION.get()
            );

            TelegramClient.sendMessageAsync(
                    Config.API_BASE_URL.get(),
                    botToken,
                    target.chatId(),
                    target.threadId(),
                    message,
                    Config.REQUEST_TIMEOUT_SECONDS.get(),
                    Config.proxyConfig(),
                    Config.shouldDisableNotification()
            ).thenAccept(result -> {
                if (!result.ok()) {
                    String safeError = TelegramClient.redactSecrets(result.error());
                    LOGGER.warn("Failed to deliver AE2 Telegram notification to target={} (count={}): {}",
                            target.formatDisplay(), entries.size(), safeError);
                    if (result.statusCode() == 403) {
                        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
                        for (NotificationBatcher.BatchEntry entry : entries) {
                            if (entry.personalBinding() && store.setEnabled(entry.playerUuid(), false)) {
                                LOGGER.warn("Auto-paused Telegram notifications for player={} (HTTP 403: bot blocked or chat inaccessible)",
                                        entry.playerName());
                            }
                        }
                    }
                } else {
                    PlayerTelegramStore store = PlayerTelegramStore.getInstance();
                    int globalMax = Config.MAX_VISIBLE_NOTIFICATIONS.get();
                    int effectiveMax = globalMax;
                    for (NotificationBatcher.BatchEntry entry : entries) {
                        if (entry.personalBinding()) {
                            effectiveMax = store.getEffectiveMaxVisibleNotifications(entry.playerUuid(), globalMax);
                            break;
                        }
                    }
                    CraftingDashboardManager.recordNotification(target, result.messageId(), effectiveMax);
                    CraftingDashboardManager.forceRefreshNextTick();
                }
            });
        } catch (Exception e) {
            LOGGER.error("Unexpected error dispatching batched AE2 Telegram notification", e);
        }
    }

    public static boolean shouldNotifyItem(
            @Nullable String itemId,
            @Nullable List<? extends String> whitelist,
            @Nullable List<? extends String> blacklist
    ) {
        if (itemId == null || itemId.isBlank()) {
            return true;
        }
        String normalizedId = itemId.trim().toLowerCase(Locale.ROOT);
        if (whitelist != null && !whitelist.isEmpty()) {
            boolean matched = false;
            for (String pattern : whitelist) {
                if (matchesPattern(normalizedId, pattern)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        if (blacklist != null && !blacklist.isEmpty()) {
            for (String pattern : blacklist) {
                if (matchesPattern(normalizedId, pattern)) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean matchesPattern(String normalizedId, @Nullable String rawPattern) {
        if (rawPattern == null || rawPattern.isBlank()) {
            return false;
        }
        String pattern = rawPattern.trim().toLowerCase(Locale.ROOT);
        if (!pattern.contains("*")) {
            return normalizedId.equals(pattern);
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if ("\\.^$|?+()[]{}".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        regex.append('$');
        return normalizedId.matches(regex.toString());
    }

    static boolean isLikelyFakePlayerName(@Nullable String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return name.startsWith("[") && name.endsWith("]");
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
}
