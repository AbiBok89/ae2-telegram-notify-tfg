package com.abi.ae2telegramnotify.telegram;

import com.abi.ae2telegramnotify.Config;
import com.abi.ae2telegramnotify.handler.CraftingDashboardManager;
import com.abi.ae2telegramnotify.handler.CraftingStatsTracker;
import com.abi.ae2telegramnotify.handler.CraftingStuckWatchdog;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight background Telegram polling for incoming bot commands
 * (/cpus, /status, /pause, /resume, /unlink, /help), auto-linking by code,
 * and inline button callbacks ([Refresh], [Cancel craft] with confirmation).
 */
public final class TelegramBotPollingService {
    private static final Logger LOGGER = LoggerFactory.getLogger(TelegramBotPollingService.class);

    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static volatile boolean disabledByWebhookConflict = false;
    private static volatile int tickCounter = 0;

    private TelegramBotPollingService() {
    }

    public static void reset() {
        IN_FLIGHT.set(false);
        disabledByWebhookConflict = false;
        tickCounter = 0;
    }

    public static boolean isActive() {
        return Config.ENABLED.get() && Config.ENABLE_BOT_POLLING.get() && !disabledByWebhookConflict;
    }

    public static void onServerTick(MinecraftServer server) {
        try {
            if (disabledByWebhookConflict || !Config.ENABLED.get() || !Config.ENABLE_BOT_POLLING.get()) {
                return;
            }
            int intervalTicks = Math.max(3, Config.BOT_POLL_INTERVAL_SECONDS.get()) * 20;
            if (++tickCounter < intervalTicks) {
                return;
            }
            tickCounter = 0;

            Config.syncApiKey();
            if (!Config.isBotConfigured()) {
                return;
            }
            if (!IN_FLIGHT.compareAndSet(false, true)) {
                return;
            }

            String apiBaseUrl = Config.API_BASE_URL.get();
            String botToken = Config.BOT_TOKEN.get();
            int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
            TelegramClient.ProxyConfig proxy = Config.proxyConfig();
            long offset = TelegramClient.getLastUpdateOffset();

            TelegramClient.getUpdatesAsync(apiBaseUrl, botToken, offset, timeout, proxy)
                    .whenComplete((result, err) -> {
                        IN_FLIGHT.set(false);
                        if (err != null || result == null) {
                            return;
                        }
                        if (!result.ok()) {
                            if (result.statusCode() == 409 && !disabledByWebhookConflict) {
                                disabledByWebhookConflict = true;
                                LOGGER.warn("Telegram bot polling auto-paused: webhook is active (HTTP 409). Delete webhook to enable Telegram commands/buttons.");
                            }
                            return;
                        }
                        if (result.updates().isEmpty()) {
                            return;
                        }
                        server.execute(() -> {
                            PlayerTelegramStore.getInstance().saveUpdateOffset(TelegramClient.getLastUpdateOffset());
                            for (TelegramClient.TelegramUpdate update : result.updates()) {
                                handleUpdate(server, update);
                            }
                        });
                    });
        } catch (Exception e) {
            IN_FLIGHT.set(false);
            LOGGER.debug("Unexpected error in Telegram bot polling tick", e);
        }
    }

    private static void handleUpdate(MinecraftServer server, TelegramClient.TelegramUpdate update) {
        try {
            if (update.callbackQuery() != null) {
                handleCallback(server, update.callbackQuery());
            } else if (update.message() != null) {
                handleMessage(server, update.message());
            }
        } catch (Exception e) {
            LOGGER.debug("Failed to process Telegram update {}", update.updateId(), e);
        }
    }

    private static void handleMessage(MinecraftServer server, TelegramClient.IncomingMessage msg) {
        String text = msg.text() != null ? msg.text().trim() : "";
        if (text.isEmpty()) {
            return;
        }
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        String apiBaseUrl = Config.API_BASE_URL.get();
        String botToken = Config.BOT_TOKEN.get();
        int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
        TelegramClient.ProxyConfig proxy = Config.proxyConfig();

        // 1) Auto-link pending AE-XXXXXX code without requiring /aenotify verify
        UUID pendingOwner = store.findPendingLinkOwner(text);
        if (pendingOwner != null) {
            ServerPlayer online = server.getPlayerList().getPlayer(pendingOwner);
            String playerName = online != null ? online.getGameProfile().getName()
                    : (store.getBinding(pendingOwner) != null ? store.getBinding(pendingOwner).lastKnownName : pendingOwner.toString().substring(0, 8));
            store.bind(pendingOwner, playerName, msg.chatId(), msg.threadId());
            String targetKey = msg.threadId() != null && msg.threadId() > 0
                    ? msg.chatId() + ":" + msg.threadId() : msg.chatId();
            CraftingDashboardManager.resetChat(targetKey);
            String lang = store.getEffectiveLanguage(pendingOwner, Config.LANGUAGE.get());
            boolean isRu = TelegramMessageFormatter.isRussian(lang);

            if (online != null) {
                online.sendSystemMessage(Component.literal(isRu
                        ? "Telegram автоматически привязан! (" + msg.senderLabel() + ", chat_id: " + targetKey + ")"
                        : "Telegram linked automatically! (" + msg.senderLabel() + ", chat_id: " + targetKey + ")")
                        .withStyle(ChatFormatting.GREEN));
            }
            String reply = isRu
                    ? "✅ <b><code>AE2 // ПРИВЯЗКА ОК</code></b>\n<blockquote><code>Аккаунт : "
                    + TelegramMessageFormatter.escapeHtml(playerName) + "\nСтатус  : ПОДКЛЮЧЕНО</code></blockquote>"
                    : "✅ <b><code>AE2 // LINKED</code></b>\n<blockquote><code>Account : "
                    + TelegramMessageFormatter.escapeHtml(playerName) + "\nStatus  : CONNECTED</code></blockquote>";
            TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            return;
        }

        if (!text.startsWith("/")) {
            return;
        }

        String command = text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        int atIdx = command.indexOf('@');
        if (atIdx > 0) {
            command = command.substring(0, atIdx);
        }

        UUID ownerUuid = store.findUuidByChatId(msg.chatId());
        boolean isDefaultChat = msg.chatId().equals(Config.DEFAULT_CHAT_ID.get());
        if (ownerUuid == null && !isDefaultChat) {
            return;
        }

        String lang = ownerUuid != null
                ? store.getEffectiveLanguage(ownerUuid, Config.LANGUAGE.get())
                : Config.LANGUAGE.get();
        boolean isRu = TelegramMessageFormatter.isRussian(lang);
        String chatKey = msg.threadId() != null && msg.threadId() > 0
                ? msg.chatId() + ":" + msg.threadId() : msg.chatId();

        switch (command) {
            case "/cpus" -> {
                String status = CraftingDashboardManager.renderStatusForChat(chatKey, lang);
                if (status == null) {
                    status = CraftingDashboardManager.renderStatusForChat(msg.chatId(), lang);
                }
                if (status == null) {
                    status = isRu
                            ? "🖥 <b><code>AE2 // СТАТУС ЦП</code></b>\n<blockquote><code>Нет данных о МЭ-сети.\nЗапустите любой крафт, чтобы\nобнаружить ЦП.</code></blockquote>"
                            : "🖥 <b><code>AE2 // CPU STATUS</code></b>\n<blockquote><code>No ME network data yet.\nStart any crafting order to\ndiscover CPUs.</code></blockquote>";
                }
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), status, timeout, proxy, false);
            }
            case "/status" -> {
                CraftingStatsTracker.Snapshot stats = CraftingStatsTracker.snapshot();
                boolean enabled = ownerUuid == null || (store.getBinding(ownerUuid) != null && store.getBinding(ownerUuid).enabled);
                boolean quiet = Config.isQuietHoursActive();
                StringBuilder body = new StringBuilder();
                if (isRu) {
                    body.append("Статус  : ").append(enabled ? "АКТИВЕН" : "ПАУЗА").append('\n');
                    body.append("Тихий   : ").append(quiet ? "ДА" : "НЕТ").append('\n');
                    body.append("Очередь : ").append(TelegramClient.getPendingRetryCount()).append('\n');
                    body.append("Готово  : ").append(stats.finished()).append('\n');
                    body.append("Отменено: ").append(stats.cancelled()).append('\n');
                    body.append("Зависло : ").append(CraftingStuckWatchdog.getActiveAlertCount());
                } else {
                    body.append("Status  : ").append(enabled ? "ACTIVE" : "PAUSED").append('\n');
                    body.append("Quiet   : ").append(quiet ? "YES" : "NO").append('\n');
                    body.append("Retries : ").append(TelegramClient.getPendingRetryCount()).append('\n');
                    body.append("Done    : ").append(stats.finished()).append('\n');
                    body.append("Cancel  : ").append(stats.cancelled()).append('\n');
                    body.append("Stalled : ").append(CraftingStuckWatchdog.getActiveAlertCount());
                }
                String reply = "📊 <b><code>" + (isRu ? "AE2 // СТАТУС" : "AE2 // STATUS") + "</code></b>\n<blockquote><code>"
                        + body + "</code></blockquote>";
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            }
            case "/pause" -> {
                if (ownerUuid == null) {
                    return;
                }
                store.setEnabled(ownerUuid, false);
                String reply = isRu ? "⏸ Уведомления поставлены на паузу." : "⏸ Notifications paused.";
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            }
            case "/resume" -> {
                if (ownerUuid == null) {
                    return;
                }
                store.setEnabled(ownerUuid, true);
                String reply = isRu ? "▶️ Уведомления возобновлены." : "▶️ Notifications resumed.";
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            }
            case "/unlink" -> {
                if (ownerUuid == null) {
                    return;
                }
                store.unbind(ownerUuid);
                CraftingDashboardManager.resetChat(chatKey);
                String reply = isRu ? "🔌 Аккаунт Minecraft отвязан от этого чата." : "🔌 Minecraft account unlinked from this chat.";
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            }
            case "/help" -> {
                String reply = isRu
                        ? "📖 <b><code>AE2 // КОМАНДЫ</code></b>\n<blockquote><code>/cpus   — статус ЦП\n/status — сводка и статистика\n/pause  — пауза уведомлений\n/resume — возобновить\n/unlink — отвязать аккаунт</code></blockquote>"
                        : "📖 <b><code>AE2 // COMMANDS</code></b>\n<blockquote><code>/cpus   — CPU status\n/status — summary &amp; stats\n/pause  — pause alerts\n/resume — resume alerts\n/unlink — unlink account</code></blockquote>";
                TelegramClient.sendMessageAsync(apiBaseUrl, botToken, msg.chatId(), msg.threadId(), reply, timeout, proxy, false);
            }
            default -> {
            }
        }
    }

    private static void handleCallback(MinecraftServer server, TelegramClient.CallbackQuery cq) {
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        UUID ownerUuid = store.findUuidByChatId(cq.chatId());
        boolean isDefaultChat = cq.chatId().equals(Config.DEFAULT_CHAT_ID.get());
        String apiBaseUrl = Config.API_BASE_URL.get();
        String botToken = Config.BOT_TOKEN.get();
        int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
        TelegramClient.ProxyConfig proxy = Config.proxyConfig();

        if (ownerUuid == null && !isDefaultChat) {
            TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(), "Unauthorized", true, timeout, proxy);
            return;
        }

        String lang = ownerUuid != null
                ? store.getEffectiveLanguage(ownerUuid, Config.LANGUAGE.get())
                : Config.LANGUAGE.get();
        boolean isRu = TelegramMessageFormatter.isRussian(lang);
        String chatKey = cq.threadId() != null && cq.threadId() > 0
                ? cq.chatId() + ":" + cq.threadId() : cq.chatId();
        String data = cq.data() != null ? cq.data() : "";

        if ("dash:refresh".equals(data)) {
            CraftingDashboardManager.refreshChatMessageNow(chatKey, cq.messageId(), lang);
            TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(),
                    isRu ? "Обновлено" : "Refreshed", false, timeout, proxy);
            return;
        }

        if (data.startsWith("cancel:") || data.startsWith("cancel_no:") || data.startsWith("cancel_ok:")) {
            int colon = data.indexOf(':');
            String action = data.substring(0, colon);
            UUID craftingId;
            try {
                craftingId = UUID.fromString(data.substring(colon + 1));
            } catch (IllegalArgumentException e) {
                TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(),
                        isRu ? "Неверный ID заказа" : "Invalid job ID", true, timeout, proxy);
                return;
            }

            if ("cancel".equals(action)) {
                JsonObject confirmKb = CraftingStuckWatchdog.buildConfirmCancelKeyboard(craftingId, lang);
                TelegramClient.editMessageAsync(apiBaseUrl, botToken, cq.chatId(), cq.messageId(),
                        isRu ? "⚠️ <b><code>AE2 // ОТМЕНИТЬ?</code></b>\n<blockquote><code>Подтвердите отмену крафта</code></blockquote>"
                                : "⚠️ <b><code>AE2 // CANCEL?</code></b>\n<blockquote><code>Confirm crafting cancellation</code></blockquote>",
                        confirmKb, timeout, proxy);
                TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(), "", false, timeout, proxy);
            } else if ("cancel_no".equals(action)) {
                JsonObject normalKb = CraftingStuckWatchdog.buildCancelKeyboard(craftingId, lang);
                TelegramClient.editMessageAsync(apiBaseUrl, botToken, cq.chatId(), cq.messageId(),
                        isRu ? "⚠️ <b><code>AE2 // ЗАВИСАНИЕ</code></b>\n<blockquote><code>Отмена не подтверждена</code></blockquote>"
                                : "⚠️ <b><code>AE2 // STALL ALERT</code></b>\n<blockquote><code>Cancellation aborted</code></blockquote>",
                        normalKb, timeout, proxy);
                TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(),
                        isRu ? "Отмена прервана" : "Aborted", false, timeout, proxy);
            } else {
                boolean cancelled = CraftingDashboardManager.cancelJobById(server, craftingId, cq.chatId());
                TelegramClient.answerCallbackQueryAsync(apiBaseUrl, botToken, cq.id(),
                        cancelled
                                ? (isRu ? "Крафт отменён!" : "Craft cancelled!")
                                : (isRu ? "Заказ уже завершён или недоступен" : "Order already finished or unavailable"),
                        !cancelled, timeout, proxy);
            }
        }
    }
}
