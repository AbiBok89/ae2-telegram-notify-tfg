package com.abi.ae2telegramnotify.handler;

import appeng.api.features.IPlayerRegistry;
import appeng.api.networking.IGrid;
import appeng.api.networking.crafting.CraftingJobStatus;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.stacks.AmountFormat;
import appeng.api.stacks.GenericStack;
import appeng.crafting.execution.ExecutingCraftingJob;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import com.abi.ae2telegramnotify.Config;
import com.abi.ae2telegramnotify.mixin.ExecutingCraftingJobAccessor;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.abi.ae2telegramnotify.telegram.NotificationBatcher;
import com.abi.ae2telegramnotify.telegram.ServerRussianLocalizer;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import com.abi.ae2telegramnotify.telegram.TelegramMessageFormatter;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.lang.ref.WeakReference;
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

    // Maps chatKey ("chatId" or "chatId:threadId") -> tracked ME grids (weak refs to avoid leaks)
    private static final Map<String, List<WeakReference<IGrid>>> CHAT_GRIDS = new ConcurrentHashMap<>();
    private static final Map<String, Long> DASHBOARD_MSG_IDS = new ConcurrentHashMap<>();
    private static final Map<String, String> LAST_RENDERED_TEXT = new ConcurrentHashMap<>();
    private static final Map<String, List<Long>> RECENT_NOTIFICATION_IDS = new ConcurrentHashMap<>();
    private static final Set<String> IN_FLIGHT_UPDATES = ConcurrentHashMap.newKeySet();
    private static final Map<String, UUID> CHAT_OWNER_HINT = new ConcurrentHashMap<>();

    private static volatile int tickCounter = 0;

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
        tickCounter = 0;
    }

    public static void clearRuntime() {
        CHAT_GRIDS.clear();
        LAST_RENDERED_TEXT.clear();
        IN_FLIGHT_UPDATES.clear();
        CHAT_OWNER_HINT.clear();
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
            String language = Config.LANGUAGE.get();
            boolean globalDashEnabled = Config.DASHBOARD_ENABLED.get();
            boolean pinMessage = Config.DASHBOARD_PIN_MESSAGE.get();

            for (var entry : CHAT_GRIDS.entrySet()) {
                String chatKey = entry.getKey();
                UUID ownerHint = CHAT_OWNER_HINT.get(chatKey);
                boolean dashEnabled = ownerHint != null
                        ? store.isEffectiveDashboardEnabled(ownerHint, globalDashEnabled)
                        : globalDashEnabled;
                if (!dashEnabled) {
                    continue;
                }

                List<CpuSnapshot> snapshots = collectSnapshots(entry.getValue(), language);
                if (snapshots.isEmpty()) {
                    continue;
                }

                String rendered = formatDashboardMessage(language, snapshots);
                if (rendered.equals(LAST_RENDERED_TEXT.get(chatKey))) {
                    continue;
                }
                if (!IN_FLIGHT_UPDATES.add(chatKey)) {
                    continue;
                }

                NotificationBatcher.TargetKey target = parseTargetKey(chatKey);
                long existingMsgId = DASHBOARD_MSG_IDS.getOrDefault(chatKey, 0L);

                if (existingMsgId > 0L) {
                    TelegramClient.editMessageAsync(
                            apiBaseUrl, botToken, target.chatId(), existingMsgId, rendered, timeout, proxy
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
                            sendAndPinDashboard(store, chatKey, target, apiBaseUrl, botToken, rendered, timeout, proxy, pinMessage);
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
                    sendAndPinDashboard(store, chatKey, target, apiBaseUrl, botToken, rendered, timeout, proxy, pinMessage);
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Unexpected error updating Telegram CPU dashboard", e);
        }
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

    private static void sendAndPinDashboard(
            PlayerTelegramStore store,
            String chatKey,
            NotificationBatcher.TargetKey target,
            String apiBaseUrl,
            String botToken,
            String rendered,
            int timeout,
            TelegramClient.ProxyConfig proxy,
            boolean pinMessage
    ) {
        TelegramClient.sendMessageAsync(
                apiBaseUrl, botToken, target.chatId(), target.threadId(), rendered, timeout, proxy, true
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

    private static List<CpuSnapshot> collectSnapshots(List<WeakReference<IGrid>> gridRefs, String language) {
        List<CpuSnapshot> result = new ArrayList<>();
        Set<ICraftingCPU> seen = Collections.newSetFromMap(new IdentityHashMap<>());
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

                    CraftingJobStatus status = cpu.getJobStatus();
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
                        }
                        elapsedNanos = Math.max(0L, status.elapsedTimeNanos());
                    }

                    result.add(new CpuSnapshot(
                            name,
                            cpu.getAvailableStorage(),
                            cpu.getCoProcessors(),
                            busy,
                            craftingItem,
                            craftingAmount,
                            progressPercent,
                            elapsedNanos
                    ));
                }
            }
        }

        // Busy CPUs first, then by name
        result.sort(Comparator.comparing(CpuSnapshot::busy).reversed().thenComparing(CpuSnapshot::name));
        return result;
    }

    public static String formatDashboardMessage(String language, List<CpuSnapshot> cpus) {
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
                        // Use non-breaking space between '×' and amount so they never split across lines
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
                table.append('\n');
            } else {
                freeCpus.add(cpu);
            }
        }

        if (busyCount > 0 && !freeCpus.isEmpty()) {
            table.append("──────────────────────────\n");
        }

        if (freeCpus.size() <= MAX_FREE_ROWS_SHOWN) {
            for (CpuSnapshot cpu : freeCpus) {
                table.append("[OK] ").append(TelegramMessageFormatter.escapeHtml(cpu.name()))
                        .append(" (").append(formatStorage(cpu.storageBytes()))
                        .append(" · ").append(cpu.coProcessors()).append("x)")
                        .append(isRu ? " — свободен\n" : " — idle\n");
            }
        } else {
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

    public record CpuSnapshot(
            String name,
            long storageBytes,
            int coProcessors,
            boolean busy,
            @Nullable String craftingItem,
            @Nullable String craftingAmount,
            int progressPercent,
            long elapsedNanos
    ) {
    }
}
