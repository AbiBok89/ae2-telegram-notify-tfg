package com.abi.ae2telegramnotify.handler;

import appeng.api.features.IPlayerRegistry;
import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.CraftingJobStatus;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.stacks.AmountFormat;
import appeng.api.stacks.GenericStack;
import appeng.crafting.CraftingLink;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import com.abi.ae2telegramnotify.Config;
import com.abi.ae2telegramnotify.mixin.ExecutingCraftingJobAccessor;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.abi.ae2telegramnotify.telegram.NotificationBatcher;
import com.abi.ae2telegramnotify.telegram.ServerRussianLocalizer;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import com.abi.ae2telegramnotify.telegram.TelegramMessageFormatter;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class CraftingDashboardManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(CraftingDashboardManager.class);
    private static final int MAX_FREE_ROWS_SHOWN = 6;

    private static final Map<String, List<WeakReference<IGrid>>> CHAT_GRIDS = new ConcurrentHashMap<>();
    private static final Map<String, Long> DASHBOARD_MSG_IDS = new ConcurrentHashMap<>();
    private static final Map<String, String> LAST_RENDERED_TEXT = new ConcurrentHashMap<>();
    private static final Map<String, List<Long>> RECENT_NOTIFICATION_IDS = new ConcurrentHashMap<>();
    private static final Set<String> IN_FLIGHT_UPDATES = ConcurrentHashMap.newKeySet();
    private static final Map<String, UUID> CHAT_OWNER_HINT = new ConcurrentHashMap<>();
    private static final Map<String, ProgressSample> ETA_SAMPLES = new ConcurrentHashMap<>();
    private static final Map<String, Integer> POWER_DOWN_STREAK = new ConcurrentHashMap<>();
    private static final Map<String, Long> POWER_ALERT_MSG_IDS = new ConcurrentHashMap<>();

    private static volatile int tickCounter = 0;

    private static final class ClusterCancelReflect {
        @Nullable
        static final Field CRAFTING_LOGIC = findField(CraftingCPUCluster.class, "craftingLogic");
        @Nullable
        static final Field LOGIC_JOB = CRAFTING_LOGIC != null
                ? findField(CRAFTING_LOGIC.getType(), "job") : null;
        @Nullable
        static final Field JOB_LINK = findField(ExecutingCraftingJob.class, "link");

        @Nullable
        private static Field findField(Class<?> cls, String name) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException | SecurityException e) {
                return null;
            }
        }
    }

    private CraftingDashboardManager() {
    }

    public static void loadState(PlayerTelegramStore store) {
        DASHBOARD_MSG_IDS.clear();
        DASHBOARD_MSG_IDS.putAll(store.loadDashboardMessageIds());
        RECENT_NOTIFICATION_IDS.clear();
        for (var e : store.loadRecentNotificationIds().entrySet()) {
            RECENT_NOTIFICATION_IDS.put(e.getKey(), Collections.synchronizedList(new ArrayList<>(e.getValue())));
        }
        LAST_RENDERED_TEXT.clear();
        IN_FLIGHT_UPDATES.clear();
        ETA_SAMPLES.clear();
        POWER_DOWN_STREAK.clear();
        POWER_ALERT_MSG_IDS.clear();
        tickCounter = 0;
    }

    public static void clearRuntime() {
        CHAT_GRIDS.clear();
        LAST_RENDERED_TEXT.clear();
        IN_FLIGHT_UPDATES.clear();
        CHAT_OWNER_HINT.clear();
        ETA_SAMPLES.clear();
        POWER_DOWN_STREAK.clear();
        POWER_ALERT_MSG_IDS.clear();
        tickCounter = 0;
    }

    public static void observeCluster(@Nullable CraftingCPUCluster cluster, @Nullable ExecutingCraftingJob job) {
        try {
            if (cluster == null || job == null) {
                return;
            }
            if (!(cluster.getLevel() instanceof ServerLevel serverLevel)) {
                return;
            }
            IGrid grid = cluster.getGrid();
            if (grid == null) {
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
                return;
            }
            PlayerTelegramStore store = PlayerTelegramStore.getInstance();
            Optional<PlayerTelegramStore.ResolvedTarget> targetOpt = store.resolveTarget(
                    playerUuid,
                    Config.DEFAULT_CHAT_ID.get(),
                    Config.DEFAULT_THREAD_ID.get()
            );
            if (targetOpt.isEmpty()) {
                return;
            }
            String chatKey = targetOpt.get().formatDisplay();
            CHAT_OWNER_HINT.putIfAbsent(chatKey, playerUuid);
            registerGrid(chatKey, grid);
        } catch (Exception e) {
            LOGGER.debug("Failed to observe crafting CPU grid for dashboard", e);
        }
    }

    private static void registerGrid(String chatKey, IGrid grid) {
        CHAT_GRIDS.compute(chatKey, (k, existing) -> {
            List<WeakReference<IGrid>> list = existing != null ? existing : Collections.synchronizedList(new ArrayList<>());
            synchronized (list) {
                boolean present = false;
                Iterator<WeakReference<IGrid>> it = list.iterator();
                while (it.hasNext()) {
                    IGrid g = it.next().get();
                    if (g == null) {
                        it.remove();
                    } else if (g == grid) {
                        present = true;
                    }
                }
                if (!present) {
                    list.add(new WeakReference<>(grid));
                }
            }
            return list;
        });
    }

    public static void onServerTick(MinecraftServer server) {
        try {
            if (!Config.ENABLED.get()) {
                return;
            }
            int intervalTicks = Math.max(5, Config.DASHBOARD_UPDATE_SECONDS.get()) * 20;
            if (++tickCounter < intervalTicks) {
                return;
            }
            tickCounter = 0;

            Config.syncApiKey();
            if (!Config.isBotConfigured()) {
                return;
            }

            PlayerTelegramStore store = PlayerTelegramStore.getInstance();
            String apiBaseUrl = Config.API_BASE_URL.get();
            String botToken = Config.BOT_TOKEN.get();
            int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
            TelegramClient.ProxyConfig proxy = Config.proxyConfig();
            String globalLang = Config.LANGUAGE.get();
            boolean globalDashEnabled = Config.DASHBOARD_ENABLED.get();
            boolean pinMessage = Config.DASHBOARD_PIN_MESSAGE.get();
            boolean compactFree = Config.DASHBOARD_COMPACT_FREE_CPUS.get();
            boolean powerAlerts = Config.POWER_ALERT_ENABLED.get();
            boolean includeRefreshBtn = Config.ENABLE_BOT_POLLING.get();

            for (var entry : CHAT_GRIDS.entrySet()) {
                String chatKey = entry.getKey();
                UUID ownerHint = CHAT_OWNER_HINT.get(chatKey);
                String language = ownerHint != null
                        ? store.getEffectiveLanguage(ownerHint, globalLang)
                        : globalLang;

                if (powerAlerts) {
                    checkNetworkPower(chatKey, ownerHint, entry.getValue(), store,
                            apiBaseUrl, botToken, language, timeout, proxy);
                }

                boolean dashEnabled = ownerHint != null
                        ? store.isEffectiveDashboardEnabled(ownerHint, globalDashEnabled)
                        : globalDashEnabled;
                if (!dashEnabled) {
                    continue;
                }

                List<CpuSnapshot> snapshots = collectSnapshots(chatKey, entry.getValue(), language);
                if (snapshots.isEmpty()) {
                    continue;
                }

                String rendered = formatDashboardMessage(language, snapshots, compactFree);
                if (rendered.equals(LAST_RENDERED_TEXT.get(chatKey))) {
                    continue;
                }
                if (!IN_FLIGHT_UPDATES.add(chatKey)) {
                    continue;
                }

                JsonObject markup = includeRefreshBtn ? buildRefreshKeyboard(language) : null;
                NotificationBatcher.TargetKey target = parseTargetKey(chatKey);
                long existingMsgId = DASHBOARD_MSG_IDS.getOrDefault(chatKey, 0L);

                if (existingMsgId > 0L) {
                    TelegramClient.editMessageAsync(
                            apiBaseUrl, botToken, target.chatId(), existingMsgId, rendered, markup, timeout, proxy
                    ).thenAccept(res -> {
                        if (res.ok()) {
                            IN_FLIGHT_UPDATES.remove(chatKey);
                            LAST_RENDERED_TEXT.put(chatKey, rendered);
                        } else if (shouldRecreateDashboard(res)) {
                            LOGGER.info("Dashboard message {} for chat {} is missing/uneditable ({}), recreating",
                                    existingMsgId, chatKey, TelegramClient.redactSecrets(res.error()));
                            DASHBOARD_MSG_IDS.remove(chatKey);
                            LAST_RENDERED_TEXT.remove(chatKey);
                            store.saveDashboardMessageId(chatKey, 0L);
                            sendAndPinDashboard(store, chatKey, target, apiBaseUrl, botToken, rendered, markup, timeout, proxy, pinMessage);
                        } else if (isChatInaccessible(res)) {
                            DASHBOARD_MSG_IDS.remove(chatKey);
                            LAST_RENDERED_TEXT.remove(chatKey);
                            store.saveDashboardMessageId(chatKey, 0L);
                            IN_FLIGHT_UPDATES.remove(chatKey);
                        } else {
                            IN_FLIGHT_UPDATES.remove(chatKey);
                        }
                    });
                } else {
                    sendAndPinDashboard(store, chatKey, target, apiBaseUrl, botToken, rendered, markup, timeout, proxy, pinMessage);
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Unexpected error updating Telegram CPU dashboard", e);
        }
    }

    private static void checkNetworkPower(
            String chatKey,
            @Nullable UUID ownerHint,
            List<WeakReference<IGrid>> gridRefs,
            PlayerTelegramStore store,
            String apiBaseUrl,
            String botToken,
            String language,
            int timeout,
            TelegramClient.ProxyConfig proxy
    ) {
        boolean anyUnpowered = false;
        boolean anyGrid = false;
        synchronized (gridRefs) {
            for (WeakReference<IGrid> ref : gridRefs) {
                IGrid grid = ref.get();
                if (grid == null) {
                    continue;
                }
                anyGrid = true;
                try {
                    if (!grid.getEnergyService().isNetworkPowered()) {
                        anyUnpowered = true;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        if (!anyGrid) {
            return;
        }

        NotificationBatcher.TargetKey target = parseTargetKey(chatKey);
        int globalMax = Config.MAX_VISIBLE_NOTIFICATIONS.get();
        int effectiveMax = ownerHint != null
                ? store.getEffectiveMaxVisibleNotifications(ownerHint, globalMax)
                : globalMax;

        if (anyUnpowered) {
            int streak = POWER_DOWN_STREAK.merge(chatKey, 1, Integer::sum);
            if (streak >= 2 && !POWER_ALERT_MSG_IDS.containsKey(chatKey)) {
                String msg = formatPowerAlertMessage(language, false);
                POWER_ALERT_MSG_IDS.put(chatKey, -1L);
                TelegramClient.sendMessageAsync(
                        apiBaseUrl, botToken, target.chatId(), target.threadId(), msg,
                        timeout, proxy, Config.shouldDisableNotification()
                ).thenAccept(res -> {
                    if (res.ok() && res.messageId() > 0L) {
                        POWER_ALERT_MSG_IDS.put(chatKey, res.messageId());
                        recordNotification(target, res.messageId(), effectiveMax);
                    } else {
                        POWER_ALERT_MSG_IDS.remove(chatKey);
                    }
                });
            }
        } else {
            POWER_DOWN_STREAK.remove(chatKey);
            Long alertMsgId = POWER_ALERT_MSG_IDS.remove(chatKey);
            if (alertMsgId != null && alertMsgId > 0L) {
                String okMsg = formatPowerAlertMessage(language, true);
                TelegramClient.editMessageAsync(
                        apiBaseUrl, botToken, target.chatId(), alertMsgId, okMsg, timeout, proxy
                ).thenAccept(res -> {
                    if (res.ok()) {
                        recordNotification(target, alertMsgId, effectiveMax);
                    }
                });
            }
        }
    }

    public static String formatPowerAlertMessage(String language, boolean restored) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        String header = restored
                ? (isRu ? "AE2 // ПИТАНИЕ ОК" : "AE2 // POWER RESTORED")
                : (isRu ? "AE2 // НЕТ ПИТАНИЯ" : "AE2 // POWER OFFLINE");
        String icon = restored ? "✅" : "⚡";
        String body = restored
                ? (isRu ? "МЭ-сеть снова запитана и\nработает в штатном режиме." : "ME network power is restored\nand operating normally.")
                : (isRu ? "МЭ-сеть обесточена!\nПроверьте генераторы и\nхранилище энергии." : "ME network lost power!\nCheck generators and\nenergy storage.");
        return icon + " <b><code>" + header + "</code></b>\n<blockquote><code>" + body + "</code></blockquote>";
    }

    @Nullable
    public static String renderStatusForChat(String chatKey, String language) {
        List<WeakReference<IGrid>> gridRefs = CHAT_GRIDS.get(chatKey);
        if (gridRefs == null || gridRefs.isEmpty()) {
            return null;
        }
        List<CpuSnapshot> snapshots = collectSnapshots(chatKey, gridRefs, language);
        if (snapshots.isEmpty()) {
            return null;
        }
        return formatDashboardMessage(language, snapshots, Config.DASHBOARD_COMPACT_FREE_CPUS.get());
    }

    public static void refreshChatMessageNow(String chatKey, long messageId, String language) {
        String rendered = renderStatusForChat(chatKey, language);
        if (rendered == null) {
            return;
        }
        NotificationBatcher.TargetKey target = parseTargetKey(chatKey);
        JsonObject markup = Config.ENABLE_BOT_POLLING.get() ? buildRefreshKeyboard(language) : null;
        TelegramClient.editMessageAsync(
                Config.API_BASE_URL.get(),
                Config.BOT_TOKEN.get(),
                target.chatId(),
                messageId,
                rendered,
                markup,
                Config.REQUEST_TIMEOUT_SECONDS.get(),
                Config.proxyConfig()
        ).thenAccept(res -> {
            if (res.ok()) {
                LAST_RENDERED_TEXT.put(chatKey, rendered);
            }
        });
    }

    public static boolean cancelJobById(MinecraftServer server, UUID craftingId, String requesterChatId) {
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        UUID ownerUuid = store.findUuidByChatId(requesterChatId);
        boolean isDefaultChat = requesterChatId.equals(Config.DEFAULT_CHAT_ID.get());

        for (var entry : CHAT_GRIDS.entrySet()) {
            List<WeakReference<IGrid>> gridRefs = entry.getValue();
            synchronized (gridRefs) {
                for (WeakReference<IGrid> ref : gridRefs) {
                    IGrid grid = ref.get();
                    if (grid == null) {
                        continue;
                    }
                    for (ICraftingCPU cpu : grid.getCraftingService().getCpus()) {
                        if (!cpu.isBusy()) {
                            continue;
                        }
                        if (cpu instanceof CraftingCPUCluster cluster) {
                            UUID foundId = extractCraftingId(cluster);
                            if (craftingId.equals(foundId)) {
                                UUID jobOwner = extractJobOwner(server, cluster);
                                if (jobOwner != null && ownerUuid != null && !jobOwner.equals(ownerUuid) && !isDefaultChat) {
                                    return false;
                                }
                                cpu.cancelJob();
                                forceRefreshNextTick();
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    @Nullable
    private static UUID extractCraftingId(CraftingCPUCluster cluster) {
        try {
            if (ClusterCancelReflect.CRAFTING_LOGIC == null || ClusterCancelReflect.LOGIC_JOB == null || ClusterCancelReflect.JOB_LINK == null) {
                return null;
            }
            Object logic = ClusterCancelReflect.CRAFTING_LOGIC.get(cluster);
            if (logic == null) {
                return null;
            }
            Object job = ClusterCancelReflect.LOGIC_JOB.get(logic);
            if (job == null) {
                return null;
            }
            Object link = ClusterCancelReflect.JOB_LINK.get(job);
            if (link instanceof CraftingLink cl) {
                return cl.getCraftingID();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @Nullable
    private static UUID extractJobOwner(MinecraftServer server, CraftingCPUCluster cluster) {
        try {
            if (ClusterCancelReflect.CRAFTING_LOGIC == null || ClusterCancelReflect.LOGIC_JOB == null) {
                return null;
            }
            Object logic = ClusterCancelReflect.CRAFTING_LOGIC.get(cluster);
            Object job = logic != null ? ClusterCancelReflect.LOGIC_JOB.get(logic) : null;
            if (job instanceof ExecutingCraftingJob ecj) {
                Integer playerId = ((ExecutingCraftingJobAccessor) (Object) ecj).ae2tg$getPlayerId();
                if (playerId != null) {
                    return IPlayerRegistry.getMapping(server).getProfileId(playerId);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static JsonObject buildRefreshKeyboard(String language) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        return TelegramClient.buildInlineKeyboard(List.of(
                List.of(new TelegramClient.InlineButton(isRu ? "↻ Обновить" : "↻ Refresh", "dash:refresh"))
        ));
    }

    public static void resetChat(@Nullable String chatKey) {
        if (chatKey == null || chatKey.isBlank()) {
            return;
        }
        DASHBOARD_MSG_IDS.remove(chatKey);
        LAST_RENDERED_TEXT.remove(chatKey);
        RECENT_NOTIFICATION_IDS.remove(chatKey);
        IN_FLIGHT_UPDATES.remove(chatKey);
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        store.saveDashboardMessageId(chatKey, 0L);
        store.saveRecentNotificationIds(chatKey, List.of());
        forceRefreshNextTick();
    }

    public static void forceRefreshNextTick() {
        LAST_RENDERED_TEXT.clear();
        tickCounter = Integer.MAX_VALUE - 1;
    }

    private static void sendAndPinDashboard(
            PlayerTelegramStore store,
            String chatKey,
            NotificationBatcher.TargetKey target,
            String apiBaseUrl,
            String botToken,
            String rendered,
            @Nullable JsonObject markup,
            int timeout,
            TelegramClient.ProxyConfig proxy,
            boolean pinMessage
    ) {
        TelegramClient.sendMessageAsync(
                apiBaseUrl, botToken, target.chatId(), target.threadId(), rendered, markup, timeout, proxy, true
        ).thenAccept(res -> {
            IN_FLIGHT_UPDATES.remove(chatKey);
            if (res.ok() && res.messageId() > 0L) {
                LAST_RENDERED_TEXT.put(chatKey, rendered);
                DASHBOARD_MSG_IDS.put(chatKey, res.messageId());
                store.saveDashboardMessageId(chatKey, res.messageId());
                if (pinMessage) {
                    TelegramClient.pinMessageAsync(
                            apiBaseUrl, botToken, target.chatId(), res.messageId(), true, timeout, proxy
                    );
                }
            }
        });
    }

    public static void recordNotification(
            NotificationBatcher.TargetKey target,
            long messageId,
            int maxKeep
    ) {
        if (messageId <= 0L) {
            return;
        }
        String chatKey = target.formatDisplay();
        List<Long> ids = RECENT_NOTIFICATION_IDS.computeIfAbsent(chatKey, k -> Collections.synchronizedList(new ArrayList<>()));
        List<Long> toDelete;
        List<Long> snapshot;
        synchronized (ids) {
            ids.remove(messageId);
            ids.add(messageId);
            toDelete = trimMessageIds(ids, maxKeep);
            snapshot = new ArrayList<>(ids);
        }

        PlayerTelegramStore.getInstance().saveRecentNotificationIds(chatKey, snapshot);

        if (!toDelete.isEmpty()) {
            String apiBaseUrl = Config.API_BASE_URL.get();
            String botToken = Config.BOT_TOKEN.get();
            int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
            TelegramClient.ProxyConfig proxy = Config.proxyConfig();
            for (Long oldId : toDelete) {
                TelegramClient.deleteMessageAsync(apiBaseUrl, botToken, target.chatId(), oldId, timeout, proxy)
                        .thenAccept(res -> {
                            if (!res.ok() && res.statusCode() != 400) {
                                LOGGER.debug("Failed to delete old Telegram notification {}: {}",
                                        oldId, TelegramClient.redactSecrets(res.error()));
                            }
                        });
            }
        }
    }

    public static List<Long> trimMessageIds(List<Long> ids, int maxKeep) {
        if (maxKeep <= 0 || ids.size() <= maxKeep) {
            return List.of();
        }
        int excess = ids.size() - maxKeep;
        List<Long> removed = new ArrayList<>(excess);
        for (int i = 0; i < excess; i++) {
            removed.add(ids.remove(0));
        }
        return removed;
    }

    static boolean shouldRecreateDashboard(TelegramClient.SendResult res) {
        if (res.statusCode() != 400 || res.error() == null) {
            return false;
        }
        String err = res.error().toLowerCase(Locale.ROOT);
        return err.contains("message to edit not found")
                || err.contains("message_to_edit_not_found")
                || err.contains("message can't be edited")
                || err.contains("message_id_invalid")
                || err.contains("there is no text in the message");
    }

    static boolean isChatInaccessible(TelegramClient.SendResult res) {
        if (res.statusCode() == 403) {
            return true;
        }
        if (res.statusCode() == 400 && res.error() != null) {
            return res.error().toLowerCase(Locale.ROOT).contains("chat not found");
        }
        return false;
    }

    private static NotificationBatcher.TargetKey parseTargetKey(String chatKey) {
        if (!chatKey.startsWith("@")) {
            int colon = chatKey.indexOf(':');
            if (colon > 0) {
                String chat = chatKey.substring(0, colon);
                try {
                    int thread = Integer.parseInt(chatKey.substring(colon + 1));
                    if (thread > 0) {
                        return new NotificationBatcher.TargetKey(chat, thread);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new NotificationBatcher.TargetKey(chatKey, null);
    }

    private static List<CpuSnapshot> collectSnapshots(String chatKey, List<WeakReference<IGrid>> gridRefs, String language) {
        List<CpuSnapshot> result = new ArrayList<>();
        Set<ICraftingCPU> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        long nowMs = System.currentTimeMillis();
        int idx = 1;

        synchronized (gridRefs) {
            Iterator<WeakReference<IGrid>> it = gridRefs.iterator();
            while (it.hasNext()) {
                IGrid grid = it.next().get();
                if (grid == null) {
                    it.remove();
                    continue;
                }
                for (ICraftingCPU cpu : grid.getCraftingService().getCpus()) {
                    if (!seen.add(cpu)) {
                        continue;
                    }
                    Component nameComp = cpu.getName();
                    String name = (nameComp != null && !nameComp.getString().isBlank())
                            ? nameComp.getString()
                            : "#" + idx;
                    idx++;

                    boolean busy = cpu.isBusy();
                    String craftingItem = null;
                    String craftingAmount = null;
                    int progressPercent = 0;
                    long elapsedNanos = 0L;
                    long etaNanos = 0L;

                    CraftingJobStatus status = cpu.getJobStatus();
                    String sampleKey = chatKey + "|" + name;
                    if (busy && status != null) {
                        GenericStack crafting = status.crafting();
                        if (crafting != null && crafting.what() != null) {
                            craftingItem = ServerRussianLocalizer.localize(crafting.what().getDisplayName(), language);
                            craftingAmount = crafting.what().formatAmount(crafting.amount(), AmountFormat.FULL);
                        }
                        long total = status.totalItems();
                        long done = status.progress();
                        if (total > 0) {
                            progressPercent = (int) Math.max(0, Math.min(100, (done * 100L) / total));
                            etaNanos = estimateEtaNanos(sampleKey, done, total, nowMs);
                        }
                        elapsedNanos = Math.max(0L, status.elapsedTimeNanos());
                    } else {
                        ETA_SAMPLES.remove(sampleKey);
                    }

                    result.add(new CpuSnapshot(
                            name,
                            cpu.getAvailableStorage(),
                            cpu.getCoProcessors(),
                            busy,
                            craftingItem,
                            craftingAmount,
                            progressPercent,
                            elapsedNanos,
                            etaNanos
                    ));
                }
            }
        }

        result.sort(Comparator.comparing(CpuSnapshot::busy).reversed().thenComparing(CpuSnapshot::name));
        return result;
    }

    static long estimateEtaNanos(String sampleKey, long done, long total, long nowMs) {
        if (total <= 0 || done >= total) {
            ETA_SAMPLES.remove(sampleKey);
            return 0L;
        }
        ProgressSample prev = ETA_SAMPLES.get(sampleKey);
        if (prev == null || prev.total != total || done < prev.done) {
            ETA_SAMPLES.put(sampleKey, new ProgressSample(done, total, nowMs));
            return 0L;
        }
        long dtMs = nowMs - prev.timeMs;
        long dDone = done - prev.done;
        if (dtMs < 1_000L || dDone <= 0L) {
            return 0L;
        }
        long remaining = total - done;
        double ratePerMs = (double) dDone / (double) dtMs;
        long etaMs = Math.round(remaining / ratePerMs);
        if (etaMs <= 0L || etaMs > 7L * 24 * 3600 * 1000L) {
            return 0L;
        }
        // Keep sliding sample updated when window grows past 60s
        if (dtMs > 60_000L) {
            ETA_SAMPLES.put(sampleKey, new ProgressSample(done, total, nowMs));
        }
        return etaMs * 1_000_000L;
    }

    public static String formatDashboardMessage(String language, List<CpuSnapshot> cpus) {
        return formatDashboardMessage(language, cpus, false);
    }

    public static String formatDashboardMessage(String language, List<CpuSnapshot> cpus, boolean compactFreeCpus) {
        boolean isRu = TelegramMessageFormatter.isRussian(language);
        int total = cpus.size();
        int busyCount = (int) cpus.stream().filter(CpuSnapshot::busy).count();
        int freeCount = total - busyCount;

        StringBuilder table = new StringBuilder();
        if (isRu) {
            table.append("ЦП : ").append(busyCount).append('/').append(total)
                    .append(" занято | Свободно: ").append(freeCount).append('\n');
        } else {
            table.append("CPU : ").append(busyCount).append('/').append(total)
                    .append(" busy | Free: ").append(freeCount).append('\n');
        }
        table.append("──────────────────────────\n");

        List<CpuSnapshot> freeCpus = new ArrayList<>();
        for (CpuSnapshot cpu : cpus) {
            if (cpu.busy()) {
                table.append("[>>] ").append(TelegramMessageFormatter.escapeHtml(cpu.name()))
                        .append(" (").append(formatStorage(cpu.storageBytes()))
                        .append(" · ").append(cpu.coProcessors()).append("x)\n");
                if (cpu.craftingItem() != null) {
                    String itemText = TelegramMessageFormatter.stripFormattingCodes(cpu.craftingItem());
                    if (cpu.craftingAmount() != null && !cpu.craftingAmount().isBlank()) {
                        itemText = itemText + " ×\u00A0" + TelegramMessageFormatter.stripFormattingCodes(cpu.craftingAmount());
                    }
                    for (String line : TelegramMessageFormatter.wrapValue(itemText, 24)) {
                        table.append("     ").append(TelegramMessageFormatter.escapeHtml(line)).append('\n');
                    }
                }
                table.append("     ").append(renderProgressBar(cpu.progressPercent()))
                        .append(' ').append(cpu.progressPercent()).append('%');
                if (cpu.elapsedNanos() > 0L) {
                    table.append(" · ").append(TelegramMessageFormatter.formatTerminalDuration(cpu.elapsedNanos()));
                }
                if (cpu.etaNanos() > 0L) {
                    table.append(" (~").append(TelegramMessageFormatter.formatTerminalDuration(cpu.etaNanos())).append(')');
                }
                table.append('\n');
            } else {
                freeCpus.add(cpu);
            }
        }

        if (busyCount > 0 && !freeCpus.isEmpty()) {
            table.append("──────────────────────────\n");
        }

        if (!compactFreeCpus && freeCpus.size() <= MAX_FREE_ROWS_SHOWN) {
            for (CpuSnapshot cpu : freeCpus) {
                table.append("[OK] ").append(TelegramMessageFormatter.escapeHtml(cpu.name()))
                        .append(" (").append(formatStorage(cpu.storageBytes()))
                        .append(" · ").append(cpu.coProcessors()).append("x)")
                        .append(isRu ? " — свободен\n" : " — idle\n");
            }
        } else if (!freeCpus.isEmpty()) {
            table.append(isRu
                    ? "[OK] Свободно ЦП: " + freeCpus.size() + "\n"
                    : "[OK] Idle CPUs: " + freeCpus.size() + "\n");
        }

        String header = isRu ? "AE2 // СТАТУС ЦП" : "AE2 // CPU STATUS";
        return "🖥 <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    static String renderProgressBar(int percent) {
        int clamped = Math.max(0, Math.min(100, percent));
        int filled = clamped / 10;
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < 10; i++) {
            bar.append(i < filled ? '█' : '░');
        }
        bar.append(']');
        return bar.toString();
    }

    static String formatStorage(long bytes) {
        if (bytes >= 1_048_576L) {
            return (bytes / 1_048_576L) + "M";
        }
        if (bytes >= 1024L) {
            return (bytes / 1024L) + "K";
        }
        return bytes + "B";
    }

    private record ProgressSample(long done, long total, long timeMs) {
    }

    public record CpuSnapshot(
            String name,
            long storageBytes,
            int coProcessors,
            boolean busy,
            @Nullable String craftingItem,
            @Nullable String craftingAmount,
            int progressPercent,
            long elapsedNanos,
            long etaNanos
    ) {
        public CpuSnapshot(
                String name,
                long storageBytes,
                int coProcessors,
                boolean busy,
                @Nullable String craftingItem,
                @Nullable String craftingAmount,
                int progressPercent,
                long elapsedNanos
        ) {
            this(name, storageBytes, coProcessors, busy, craftingItem, craftingAmount, progressPercent, elapsedNanos, 0L);
        }
    }
}
