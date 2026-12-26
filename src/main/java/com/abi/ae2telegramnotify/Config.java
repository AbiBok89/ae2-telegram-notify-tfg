package com.abi.ae2telegramnotify;

import com.abi.ae2telegramnotify.telegram.QuietHoursHelper;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import net.minecraftforge.common.ForgeConfigSpec;

import java.util.List;

public final class Config {
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();

    public static final ForgeConfigSpec.BooleanValue ENABLED;
    public static final ForgeConfigSpec.ConfigValue<String> BOT_TOKEN;
    public static final ForgeConfigSpec.ConfigValue<String> API_KEY;
    public static final ForgeConfigSpec.ConfigValue<String> DEFAULT_CHAT_ID;
    public static final ForgeConfigSpec.IntValue DEFAULT_THREAD_ID;
    public static final ForgeConfigSpec.ConfigValue<String> BOT_USERNAME;
    public static final ForgeConfigSpec.ConfigValue<String> API_BASE_URL;
    public static final ForgeConfigSpec.IntValue REQUEST_TIMEOUT_SECONDS;
    public static final ForgeConfigSpec.ConfigValue<String> PROXY_TYPE;
    public static final ForgeConfigSpec.ConfigValue<String> PROXY_HOST;
    public static final ForgeConfigSpec.IntValue PROXY_PORT;
    public static final ForgeConfigSpec.ConfigValue<String> PROXY_USERNAME;
    public static final ForgeConfigSpec.ConfigValue<String> PROXY_PASSWORD;

    public static final ForgeConfigSpec.BooleanValue ONLY_WHEN_PLAYER_OFFLINE;
    public static final ForgeConfigSpec.BooleanValue NOTIFY_ON_CANCEL;
    public static final ForgeConfigSpec.IntValue STUCK_ALERT_MINUTES;
    public static final ForgeConfigSpec.BooleanValue DISABLE_NOTIFICATION;
    public static final ForgeConfigSpec.IntValue BATCH_WINDOW_SECONDS;
    public static final ForgeConfigSpec.BooleanValue IGNORE_FAKE_PLAYERS;
    public static final ForgeConfigSpec.IntValue MIN_ELAPSED_SECONDS;
    public static final ForgeConfigSpec.LongValue MIN_AMOUNT;
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> ITEM_BLACKLIST;
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> ITEM_WHITELIST;
    public static final ForgeConfigSpec.ConfigValue<String> LANGUAGE;
    public static final ForgeConfigSpec.BooleanValue INCLUDE_CPU_NAME;
    public static final ForgeConfigSpec.BooleanValue INCLUDE_DURATION;
    public static final ForgeConfigSpec.BooleanValue INCLUDE_DIMENSION;

    public static final ForgeConfigSpec.BooleanValue DASHBOARD_ENABLED;
    public static final ForgeConfigSpec.IntValue DASHBOARD_UPDATE_SECONDS;
    public static final ForgeConfigSpec.BooleanValue DASHBOARD_PIN_MESSAGE;
    public static final ForgeConfigSpec.BooleanValue DASHBOARD_COMPACT_FREE_CPUS;
    public static final ForgeConfigSpec.IntValue MAX_VISIBLE_NOTIFICATIONS;
    public static final ForgeConfigSpec.BooleanValue POWER_ALERT_ENABLED;

    public static final ForgeConfigSpec.BooleanValue ENABLE_BOT_POLLING;
    public static final ForgeConfigSpec.IntValue BOT_POLL_INTERVAL_SECONDS;

    public static final ForgeConfigSpec.BooleanValue QUIET_HOURS_ENABLED;
    public static final ForgeConfigSpec.ConfigValue<String> QUIET_HOURS_START;
    public static final ForgeConfigSpec.ConfigValue<String> QUIET_HOURS_END;
    public static final ForgeConfigSpec.ConfigValue<String> QUIET_HOURS_TIMEZONE;

    public static final ForgeConfigSpec SPEC;

    static {
        BUILDER.push("telegram");

        ENABLED = BUILDER
                .comment("Enable or disable Telegram notifications globally.")
                .define("enabled", true);

        BOT_TOKEN = BUILDER
                .comment("Telegram Bot API token from @BotFather (e.g. 123456789:ABCdef...). Leave empty if using Cloudflare Worker mode with apiKey.")
                .define("botToken", "");

        API_KEY = BUILDER
                .comment("Optional shared API key for Cloudflare Worker proxy mode (sends X-API-Key header to /tg/<method>; keeps BOT_TOKEN exclusively in Cloudflare Secrets).")
                .define("apiKey", "");

        DEFAULT_CHAT_ID = BUILDER
                .comment("Optional fallback Telegram chat_id used when a player has not bound their own chat_id via /aenotify.")
                .define("defaultChatId", "");

        DEFAULT_THREAD_ID = BUILDER
                .comment("Optional Telegram forum topic ID (message_thread_id) for defaultChatId. 0 = disabled.")
                .defineInRange("defaultThreadId", 0, 0, Integer.MAX_VALUE);

        BOT_USERNAME = BUILDER
                .comment("Optional bot username without '@' (used to build clickable t.me deep links in /aenotify link). Leave empty to auto-detect via getMe.")
                .define("botUsername", "");

        API_BASE_URL = BUILDER
                .comment("Base URL for Telegram Bot API. Change only if you use a custom Bot API server or reverse proxy.")
                .define("apiBaseUrl", "https://ae2telegramnotify.abibok89.workers.dev");

        REQUEST_TIMEOUT_SECONDS = BUILDER
                .comment("HTTP timeout in seconds for Telegram API requests.")
                .defineInRange("requestTimeoutSeconds", 10, 2, 60);

        PROXY_TYPE = BUILDER
                .comment("Proxy type for Telegram API requests only: NONE, SOCKS5, or HTTP.")
                .define("proxyType", "NONE");

        PROXY_HOST = BUILDER
                .comment("Proxy server hostname or IP (e.g. 127.0.0.1).")
                .define("proxyHost", "");

        PROXY_PORT = BUILDER
                .comment("Proxy server port (e.g. 1080 for SOCKS5 or 8080 for HTTP).")
                .defineInRange("proxyPort", 1080, 1, 65535);

        PROXY_USERNAME = BUILDER
                .comment("Optional proxy username (leave empty if no authentication is required).")
                .define("proxyUsername", "");

        PROXY_PASSWORD = BUILDER
                .comment("Optional proxy password (leave empty if no authentication is required).")
                .define("proxyPassword", "");

        BUILDER.pop();

        BUILDER.push("notifications");

        ONLY_WHEN_PLAYER_OFFLINE = BUILDER
                .comment("If true, send Telegram notifications only when the ordering player is currently offline (can be overridden per player via /aenotify offlineonly).")
                .define("onlyWhenPlayerOffline", false);

        NOTIFY_ON_CANCEL = BUILDER
                .comment("If true, also send Telegram notifications when a player's AE2 crafting order is cancelled.")
                .define("notifyOnCancel", true);

        STUCK_ALERT_MINUTES = BUILDER
                .comment("Send a Telegram alert if an active AE2 crafting job makes no progress for this many minutes (0 = disabled).")
                .defineInRange("stuckAlertMinutes", 10, 0, 1440);

        DISABLE_NOTIFICATION = BUILDER
                .comment("If true, send Telegram notifications silently (no sound/vibration).")
                .define("disableNotification", false);

        BATCH_WINDOW_SECONDS = BUILDER
                .comment("Batch multiple notifications for the same chat within this window in seconds (0 = send immediately).")
                .defineInRange("batchWindowSeconds", 3, 0, 60);

        IGNORE_FAKE_PLAYERS = BUILDER
                .comment("Ignore orders submitted by fake players (automated machines masquerading as players).")
                .define("ignoreFakePlayers", true);

        MIN_ELAPSED_SECONDS = BUILDER
                .comment("Minimum crafting duration in seconds required to send a notification (0 = notify for all orders).")
                .defineInRange("minElapsedSeconds", 0, 0, 86400);

        MIN_AMOUNT = BUILDER
                .comment("Minimum requested output amount required to send a notification.")
                .defineInRange("minAmount", 1L, 1L, Long.MAX_VALUE);

        ITEM_BLACKLIST = BUILDER
                .comment("Item/fluid IDs to ignore (supports '*' wildcard, e.g. 'ae2:*_cable', 'minecraft:glass').")
                .defineListAllowEmpty("itemBlacklist", List.of(), obj -> obj instanceof String);

        ITEM_WHITELIST = BUILDER
                .comment("Optional allow-list of item/fluid IDs (supports '*' wildcard). If non-empty, only matching items notify.")
                .defineListAllowEmpty("itemWhitelist", List.of(), obj -> obj instanceof String);

        LANGUAGE = BUILDER
                .comment("Notification message language: 'ru' or 'en'.")
                .define("language", "ru");

        INCLUDE_CPU_NAME = BUILDER
                .comment("Include the AE2 Crafting CPU name (if set) in the notification.")
                .define("includeCpuName", true);

        INCLUDE_DURATION = BUILDER
                .comment("Include elapsed crafting time in the notification.")
                .define("includeDuration", true);

        INCLUDE_DIMENSION = BUILDER
                .comment("Include the world dimension ID where the Crafting CPU is located.")
                .define("includeDimension", false);

        BUILDER.pop();

        BUILDER.push("dashboard");

        DASHBOARD_ENABLED = BUILDER
                .comment("Show a live AE2 Crafting CPU status message in Telegram (edited in place, can be toggled per player via /aenotify dashboard).")
                .define("dashboardEnabled", true);

        DASHBOARD_UPDATE_SECONDS = BUILDER
                .comment("Minimum interval in seconds between dashboard updates (sent only when content changes).")
                .defineInRange("dashboardUpdateSeconds", 15, 5, 300);

        DASHBOARD_PIN_MESSAGE = BUILDER
                .comment("Automatically pin the live CPU dashboard message when it is first created.")
                .define("dashboardPinMessage", true);

        DASHBOARD_COMPACT_FREE_CPUS = BUILDER
                .comment("If true, collapse idle CPUs into a single summary line in the live dashboard.")
                .define("dashboardCompactFreeCpus", false);

        MAX_VISIBLE_NOTIFICATIONS = BUILDER
                .comment("Maximum number of completion/cancel/stuck notifications to keep below the dashboard (e.g. 1, 3, or 5; 0 = keep all). Can be overridden per player via /aenotify keep <N>.")
                .defineInRange("maxVisibleNotifications", 3, 0, 50);

        POWER_ALERT_ENABLED = BUILDER
                .comment("If true, send a Telegram alert when an ME network loses power (and update it when power returns).")
                .define("powerAlertEnabled", true);

        BUILDER.pop();

        BUILDER.push("interactive");

        ENABLE_BOT_POLLING = BUILDER
                .comment("Enable lightweight background polling for Telegram bot commands (/cpus, /status, /pause, /resume, /unlink) and inline buttons ([Cancel], [Refresh]). Auto-pauses if webhook (409) is active.")
                .define("enableBotPolling", true);

        BOT_POLL_INTERVAL_SECONDS = BUILDER
                .comment("Polling interval in seconds for incoming Telegram commands and button presses.")
                .defineInRange("botPollIntervalSeconds", 5, 3, 60);

        QUIET_HOURS_ENABLED = BUILDER
                .comment("Enable quiet hours during which Telegram notifications are sent silently (disable_notification = true).")
                .define("quietHoursEnabled", false);

        QUIET_HOURS_START = BUILDER
                .comment("Quiet hours start time (HH:mm, 24h format).")
                .define("quietHoursStart", "23:00");

        QUIET_HOURS_END = BUILDER
                .comment("Quiet hours end time (HH:mm, 24h format).")
                .define("quietHoursEnd", "08:00");

        QUIET_HOURS_TIMEZONE = BUILDER
                .comment("IANA timezone ID for quiet hours (e.g. 'Europe/Moscow', 'UTC').")
                .define("quietHoursTimezone", "Europe/Moscow");

        BUILDER.pop();

        SPEC = BUILDER.build();
    }

    public static boolean isBotConfigured() {
        String token = BOT_TOKEN.get();
        String key = API_KEY.get();
        return (token != null && !token.isBlank()) || (key != null && !key.isBlank());
    }

    public static boolean shouldDisableNotification() {
        return DISABLE_NOTIFICATION.get() || isQuietHoursActive();
    }

    public static boolean isQuietHoursActive() {
        return QuietHoursHelper.isQuietNow(
                QUIET_HOURS_ENABLED.get(),
                QUIET_HOURS_START.get(),
                QUIET_HOURS_END.get(),
                QUIET_HOURS_TIMEZONE.get()
        );
    }

    public static void syncApiKey() {
        TelegramClient.setApiKey(API_KEY.get());
    }

    public static TelegramClient.ProxyConfig proxyConfig() {
        return new TelegramClient.ProxyConfig(
                TelegramClient.ProxyType.parse(PROXY_TYPE.get()),
                PROXY_HOST.get(),
                PROXY_PORT.get(),
                PROXY_USERNAME.get(),
                PROXY_PASSWORD.get()
        );
    }

    private Config() {
    }
}
