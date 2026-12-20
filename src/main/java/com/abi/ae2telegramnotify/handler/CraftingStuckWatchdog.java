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

    // Optional AE2 fields resolved lazily via reflection holder for compatibility across AE2 15.4.x/15.5.x-uelm
    // and to avoid loading AE2 classes during pure unit tests.
    private static final class JobFields {
        @Nullable
        static final Field LINK = findField(ExecutingCraftingJob.class, "link");
        @Nullable
        static final Field REMAINING_AMOUNT = findField(ExecutingCraftingJob.class, "remainingAmount");
        @Nullable
        static final Field SUSPENDED = findField(ExecutingCraftingJob.class, "suspended");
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
            sendStuckAlert(cluster, accessor, botToken, stallDurationMs, remainingAmount);
        } catch (Exception e) {
            LOGGER.error("Unexpected error in AE2 crafting stuck watchdog", e);
        }
    }

    public static void clearJob(@Nullable ExecutingCraftingJob job) {
        if (job == null) {
            return;
        }
        try {
            TRACKER.clear(resolveJobKey(job));
        } catch (Exception e) {
            LOGGER.debug("Failed to clear stuck watchdog state for job", e);
        }
    }

    public static void clearAll() {
        TRACKER.clearAll();
    }

    private static void sendStuckAlert(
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

        String itemName = ServerRussianLocalizer.localize(finalOutput.what().getDisplayName(), Config.LANGUAGE.get());
        Component cpuNameComponent = cluster.getName();
        String cpuName = cpuNameComponent != null ? cpuNameComponent.getString() : null;
        String dimensionId = serverLevel.dimension().location().toString();
        boolean cpuActive = cluster.isActive();

        String message = formatStuckMessage(
                Config.LANGUAGE.get(),
                itemName,
                formattedAmount,
                playerName,
                cpuName,
                stallDurationMs,
                dimensionId,
                cpuActive,
                Config.INCLUDE_CPU_NAME.get(),
                Config.INCLUDE_DURATION.get(),
                Config.INCLUDE_DIMENSION.get()
        );

        PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
        boolean personalBinding = store.getBinding(playerUuid) != null
                && store.getBinding(playerUuid).enabled;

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
                LOGGER.warn("Failed to deliver AE2 stuck alert to target={} (player={}): {}",
                        target.formatDisplay(), playerName, safeError);
                if (result.statusCode() == 403 && personalBinding && store.setEnabled(playerUuid, false)) {
                    LOGGER.warn("Auto-paused Telegram notifications for player={} (HTTP 403: bot blocked or chat inaccessible)",
                            playerName);
                }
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
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        long stallNanos = Math.max(0L, stallDurationMs) * 1_000_000L;
        StringBuilder sb = new StringBuilder();

        if (isRu) {
            sb.append("⏳ <b>Заказ AE2 завис!</b>\n\n");
            sb.append("📦 <b>Предмет:</b> ").append(TelegramMessageFormatter.escapeHtml(itemName))
                    .append(" × ").append(TelegramMessageFormatter.escapeHtml(formattedAmount)).append('\n');
            sb.append("👤 <b>Игрок:</b> ").append(TelegramMessageFormatter.escapeHtml(playerName)).append('\n');
            if (includeCpuName && cpuName != null && !cpuName.isBlank()) {
                sb.append("🖥 <b>Процессор:</b> ").append(TelegramMessageFormatter.escapeHtml(cpuName)).append('\n');
            }
            if (includeDuration && stallNanos > 0) {
                sb.append("⏱ <b>Без прогресса:</b> ")
                        .append(TelegramMessageFormatter.escapeHtml(TelegramMessageFormatter.formatDuration(stallNanos, true)))
                        .append('\n');
            }
            if (includeDimension && dimensionId != null && !dimensionId.isBlank()) {
                sb.append("🌍 <b>Измерение:</b> ").append(TelegramMessageFormatter.escapeHtml(dimensionId)).append('\n');
            }
            sb.append(cpuActive
                    ? "💡 Проверьте энергию, каналы и наличие ресурсов."
                    : "⚡ МЭ-сеть / процессор неактивен — проверьте питание!");
        } else {
            sb.append("⏳ <b>AE2 Crafting Order Stuck!</b>\n\n");
            sb.append("📦 <b>Item:</b> ").append(TelegramMessageFormatter.escapeHtml(itemName))
                    .append(" × ").append(TelegramMessageFormatter.escapeHtml(formattedAmount)).append('\n');
            sb.append("👤 <b>Player:</b> ").append(TelegramMessageFormatter.escapeHtml(playerName)).append('\n');
            if (includeCpuName && cpuName != null && !cpuName.isBlank()) {
                sb.append("🖥 <b>CPU:</b> ").append(TelegramMessageFormatter.escapeHtml(cpuName)).append('\n');
            }
            if (includeDuration && stallNanos > 0) {
                sb.append("⏱ <b>No progress for:</b> ")
                        .append(TelegramMessageFormatter.escapeHtml(TelegramMessageFormatter.formatDuration(stallNanos, false)))
                        .append('\n');
            }
            if (includeDimension && dimensionId != null && !dimensionId.isBlank()) {
                sb.append("🌍 <b>Dimension:</b> ").append(TelegramMessageFormatter.escapeHtml(dimensionId)).append('\n');
            }
            sb.append(cpuActive
                    ? "💡 Check power, channels, and missing resources."
                    : "⚡ ME network / CPU is offline — check power!");
        }

        return sb.toString().trim();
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
