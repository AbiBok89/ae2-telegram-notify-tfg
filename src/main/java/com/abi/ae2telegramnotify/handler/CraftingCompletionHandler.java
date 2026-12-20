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
        handleJobStatus(cluster, job, false);
    }

    public static void handleJobStatus(CraftingCPUCluster cluster, ExecutingCraftingJob job, boolean cancelled) {
        try {
            if (!Config.ENABLED.get()) {
                return;
            }
            if (cancelled && !Config.NOTIFY_ON_CANCEL.get()) {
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
            if (amount < Config.MIN_AMOUNT.get()) {
                return;
            }

            String itemId = finalOutput.what().getId().toString();
            if (!shouldNotifyItem(itemId, Config.ITEM_WHITELIST.get(), Config.ITEM_BLACKLIST.get())) {
                return;
            }

            ElapsedTimeTracker tracker = accessor.ae2tg$getTimeTracker();
            long elapsedNanos = tracker != null ? Math.max(0L, tracker.getElapsedTime()) : 0L;
            long minElapsedNanos = Config.MIN_ELAPSED_SECONDS.get() * 1_000_000_000L;
            if (!cancelled && elapsedNanos < minElapsedNanos) {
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

            String itemName = ServerRussianLocalizer.localize(finalOutput.what().getDisplayName(), Config.LANGUAGE.get());
            String formattedAmount = finalOutput.what().formatAmount(amount, AmountFormat.FULL);
            Component cpuNameComponent = cluster.getName();
            String cpuName = cpuNameComponent != null ? cpuNameComponent.getString() : null;
            String dimensionId = serverLevel.dimension().location().toString();

            PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
            CraftingDashboardManager.observeCluster(cluster, job);
            boolean personalBinding = store.getBinding(playerUuid) != null
                    && store.getBinding(playerUuid).enabled;

            NotificationBatcher.TargetKey key = new NotificationBatcher.TargetKey(target.chatId(), target.threadId());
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

            String message = TelegramMessageFormatter.formatBatchMessage(
                    Config.LANGUAGE.get(),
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
                    Config.DISABLE_NOTIFICATION.get()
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
