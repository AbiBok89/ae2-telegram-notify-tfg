package com.abi.ae2telegramnotify.command;

import com.abi.ae2telegramnotify.Config;
import com.abi.ae2telegramnotify.handler.CraftingDashboardManager;
import com.abi.ae2telegramnotify.handler.CraftingStatsTracker;
import com.abi.ae2telegramnotify.handler.CraftingStuckWatchdog;
import com.abi.ae2telegramnotify.storage.PlayerTelegramStore;
import com.abi.ae2telegramnotify.telegram.ServerRussianLocalizer;
import com.abi.ae2telegramnotify.telegram.TelegramBotPollingService;
import com.abi.ae2telegramnotify.telegram.TelegramClient;
import com.abi.ae2telegramnotify.telegram.TelegramMessageFormatter;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import javax.annotation.Nullable;
import java.util.Optional;
import java.util.UUID;

public final class NotifyCommands {

    private NotifyCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("aenotify")
                .then(Commands.literal("bind")
                        .then(Commands.argument("chat_id", StringArgumentType.word())
                                .executes(NotifyCommands::bindSelf)))
                .then(Commands.literal("link")
                        .executes(NotifyCommands::startLink))
                .then(Commands.literal("verify")
                        .executes(NotifyCommands::verifyLink))
                .then(Commands.literal("unbind")
                        .executes(NotifyCommands::unbindSelf))
                .then(Commands.literal("toggle")
                        .executes(NotifyCommands::toggleSelf))
                .then(Commands.literal("offlineonly")
                        .executes(NotifyCommands::toggleOfflineOnly))
                .then(Commands.literal("dashboard")
                        .executes(NotifyCommands::toggleDashboard)
                        .then(Commands.literal("reset")
                                .executes(NotifyCommands::resetDashboard)))
                .then(Commands.literal("keep")
                        .then(Commands.argument("count", IntegerArgumentType.integer(0, 50))
                                .executes(NotifyCommands::setKeepCount)))
                .then(Commands.literal("mintime")
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(0, 86400))
                                .executes(NotifyCommands::setMinTime)))
                .then(Commands.literal("minamount")
                        .then(Commands.argument("amount", LongArgumentType.longArg(1L))
                                .executes(NotifyCommands::setMinAmount)))
                .then(Commands.literal("lang")
                        .then(Commands.argument("language", StringArgumentType.word())
                                .executes(NotifyCommands::setLanguage)))
                .then(Commands.literal("stats")
                        .executes(NotifyCommands::showStats))
                .then(Commands.literal("status")
                        .executes(NotifyCommands::statusSelf))
                .then(Commands.literal("test")
                        .executes(NotifyCommands::testSelf))
                .then(Commands.literal("admin")
                        .requires(src -> src.hasPermission(2))
                        .then(Commands.literal("bind")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .then(Commands.argument("chat_id", StringArgumentType.word())
                                                .executes(NotifyCommands::adminBind))))
                        .then(Commands.literal("unbind")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(NotifyCommands::adminUnbind)))
                        .then(Commands.literal("test")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(NotifyCommands::adminTest)))
                        .then(Commands.literal("status")
                                .executes(NotifyCommands::adminStatus)))
        );
    }

    private static int bindSelf(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        String raw = StringArgumentType.getString(ctx, "chat_id").trim();
        ParsedTarget parsed = parseChatTarget(raw);
        if (parsed == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Некорректный chat_id. Пример: 123456789, -1001234567890 или -1001234567890:42 (для топика).",
                    "Invalid chat_id. Example: 123456789, -1001234567890, or -1001234567890:42 (for forum topic)."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }

        PlayerTelegramStore.getInstance().bind(
                player.getUUID(),
                player.getGameProfile().getName(),
                parsed.chatId(),
                parsed.threadId()
        );
        CraftingDashboardManager.resetChat(parsed.formatDisplay());
        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Telegram привязан к " + parsed.formatDisplay() + ". Проверьте отправку командой /aenotify test",
                "Telegram linked to " + parsed.formatDisplay() + ". Test it with /aenotify test"
        )).withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int startLink(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        Config.syncApiKey();
        if (!Config.isBotConfigured()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Бот ещё не настроен на сервере (укажите botToken или apiKey в конфиге ae2telegramnotify-common.toml).",
                    "Bot is not configured on the server yet (set botToken or apiKey in ae2telegramnotify-common.toml)."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        String botToken = Config.BOT_TOKEN.get();

        UUID playerUuid = player.getUUID();
        String code = PlayerTelegramStore.getInstance().createLinkCode(playerUuid);
        String configuredUsername = normalizeBotUsername(Config.BOT_USERNAME.get());

        sendLinkMessage(player, code, configuredUsername);

        if (configuredUsername == null) {
            MinecraftServer server = ctx.getSource().getServer();
            TelegramClient.getBotUsernameAsync(
                    Config.API_BASE_URL.get(),
                    botToken,
                    Config.REQUEST_TIMEOUT_SECONDS.get(),
                    Config.proxyConfig()
            ).thenAccept(res -> {
                if (res.username() != null && !res.username().isBlank()) {
                    String botName = res.username();
                    server.execute(() -> {
                        ServerPlayer online = server.getPlayerList().getPlayer(playerUuid);
                        if (online != null) {
                            online.sendSystemMessage(buildDeepLinkComponent(botName, code));
                        }
                    });
                }
            });
        }
        return 1;
    }

    private static void sendLinkMessage(ServerPlayer player, String code, @Nullable String botUsername) {
        MutableComponent codeComponent = Component.literal(code)
                .withStyle(style -> style
                        .withColor(ChatFormatting.YELLOW)
                        .withBold(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, code))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal(tr("Нажмите, чтобы скопировать код", "Click to copy code")))));

        MutableComponent verifyComponent = Component.literal("/aenotify verify")
                .withStyle(style -> style
                        .withColor(ChatFormatting.GREEN)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/aenotify verify"))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal(tr("Нажмите, чтобы проверить привязку", "Click to verify link")))));

        MutableComponent msg = Component.literal(tr("Код привязки: ", "Link code: "))
                .withStyle(ChatFormatting.AQUA)
                .append(codeComponent)
                .append(Component.literal(tr(" (действует 5 минут).\n", " (valid for 5 minutes).\n")).withStyle(ChatFormatting.AQUA))
                .append(Component.literal(tr(
                        "1) Откройте бота и отправьте ему код (или /start " + code + ")\n2) Затем выполните: ",
                        "1) Open the bot and send it the code (or /start " + code + ")\n2) Then run: "
                )).withStyle(ChatFormatting.AQUA))
                .append(verifyComponent);

        player.sendSystemMessage(msg);

        if (botUsername != null) {
            player.sendSystemMessage(buildDeepLinkComponent(botUsername, code));
        }
    }

    private static Component buildDeepLinkComponent(String botUsername, String code) {
        String url = "https://t.me/" + botUsername + "?start=" + code;
        return Component.literal(tr("🔗 Открыть бота в Telegram: ", "🔗 Open bot in Telegram: "))
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(url).withStyle(style -> style
                        .withColor(ChatFormatting.GOLD)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal(tr("Открыть ссылку в браузере/Telegram", "Open link in browser/Telegram"))))));
    }

    private static int verifyLink(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        UUID playerUuid = player.getUUID();
        String playerName = player.getGameProfile().getName();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        PlayerTelegramStore.PendingLink pending = store.getValidLinkCode(playerUuid);
        if (pending == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Нет активного кода привязки. Сначала выполните /aenotify link",
                    "No active link code. Run /aenotify link first."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }

        Config.syncApiKey();
        if (!Config.isBotConfigured()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Ни botToken, ни apiKey не указаны в конфиге сервера.",
                    "Neither botToken nor apiKey is configured on the server."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        String botToken = Config.BOT_TOKEN.get();

        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Проверяем сообщения у Telegram-бота...",
                "Checking messages in Telegram bot..."
        )).withStyle(ChatFormatting.GRAY), false);

        MinecraftServer server = ctx.getSource().getServer();
        String apiBaseUrl = Config.API_BASE_URL.get();
        int timeout = Config.REQUEST_TIMEOUT_SECONDS.get();
        String language = Config.LANGUAGE.get();
        TelegramClient.ProxyConfig proxyConfig = Config.proxyConfig();

        TelegramClient.findChatByLinkCodeAsync(apiBaseUrl, botToken, pending.code(), timeout, proxyConfig)
                .thenAccept(pollResult -> server.execute(() -> {
                    store.saveUpdateOffset(TelegramClient.getLastUpdateOffset());
                    ServerPlayer online = server.getPlayerList().getPlayer(playerUuid);
                    if (pollResult.error() != null) {
                        if (online != null) {
                            online.sendSystemMessage(Component.literal(tr(
                                    "Ошибка Telegram API: " + TelegramClient.redactSecrets(pollResult.error()),
                                    "Telegram API error: " + TelegramClient.redactSecrets(pollResult.error())
                            )).withStyle(ChatFormatting.RED));
                        }
                        return;
                    }
                    if (!pollResult.found() || pollResult.chatId() == null) {
                        if (online != null) {
                            online.sendSystemMessage(Component.literal(tr(
                                    "Сообщение с кодом " + pending.code() + " пока не найдено. "
                                            + "Убедитесь, что отправили его боту, и повторите /aenotify verify",
                                    "Message with code " + pending.code() + " was not found yet. "
                                            + "Make sure you sent it to the bot and retry /aenotify verify"
                            )).withStyle(ChatFormatting.YELLOW));
                        }
                        return;
                    }

                    String chatId = pollResult.chatId();
                    store.bind(playerUuid, playerName, chatId);
                    CraftingDashboardManager.resetChat(chatId);

                    if (online != null) {
                        online.sendSystemMessage(Component.literal(tr(
                                "Telegram успешно привязан! (" + pollResult.telegramLabel() + ", chat_id: " + chatId + ")",
                                "Telegram linked successfully! (" + pollResult.telegramLabel() + ", chat_id: " + chatId + ")"
                        )).withStyle(ChatFormatting.GREEN));
                    }

                    String confirmMsg = TelegramMessageFormatter.isRussian(language)
                            ? "✅ Аккаунт Minecraft <b>" + TelegramMessageFormatter.escapeHtml(playerName)
                            + "</b> успешно привязан к этому чату!"
                            : "✅ Minecraft account <b>" + TelegramMessageFormatter.escapeHtml(playerName)
                            + "</b> has been linked to this chat!";
                    TelegramClient.sendMessageAsync(apiBaseUrl, botToken, chatId, null, confirmMsg, timeout, proxyConfig);
                }));
        return 1;
    }

    private static int unbindSelf(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        boolean removed = PlayerTelegramStore.getInstance().unbind(player.getUUID());
        if (removed) {
            ctx.getSource().sendSuccess(() -> Component.literal(tr(
                    "Привязка Telegram удалена.",
                    "Telegram link removed."
            )).withStyle(ChatFormatting.GREEN), false);
            return 1;
        }
        ctx.getSource().sendFailure(Component.literal(tr(
                "У вас нет привязанного Telegram.",
                "You do not have a linked Telegram chat."
        )).withStyle(ChatFormatting.YELLOW));
        return 0;
    }

    private static int toggleSelf(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        boolean nowEnabled = store.toggleEnabled(player.getUUID());
        ctx.getSource().sendSuccess(() -> Component.literal(
                nowEnabled
                        ? tr("Уведомления Telegram включены.", "Telegram notifications enabled.")
                        : tr("Уведомления Telegram поставлены на паузу.", "Telegram notifications paused.")
        ).withStyle(nowEnabled ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int toggleOfflineOnly(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        boolean nowOfflineOnly = store.toggleOnlyWhenOffline(player.getUUID(), Config.ONLY_WHEN_PLAYER_OFFLINE.get());
        ctx.getSource().sendSuccess(() -> Component.literal(
                nowOfflineOnly
                        ? tr("Режим уведомлений: только когда вы оффлайн.", "Notification mode: offline only.")
                        : tr("Режим уведомлений: всегда (онлайн и оффлайн).", "Notification mode: always (online & offline).")
        ).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int toggleDashboard(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        boolean nowEnabled = store.toggleDashboardEnabled(player.getUUID(), Config.DASHBOARD_ENABLED.get());
        if (nowEnabled) {
            CraftingDashboardManager.forceRefreshNextTick();
        }
        ctx.getSource().sendSuccess(() -> Component.literal(
                nowEnabled
                        ? tr("Живая панель ЦП в Telegram включена.", "Live CPU dashboard in Telegram enabled.")
                        : tr("Живая панель ЦП в Telegram выключена.", "Live CPU dashboard in Telegram disabled.")
        ).withStyle(nowEnabled ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
        return 1;
    }

    private static int resetDashboard(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        Optional<PlayerTelegramStore.ResolvedTarget> targetOpt = PlayerTelegramStore.getInstance()
                .resolveTarget(player.getUUID(), Config.DEFAULT_CHAT_ID.get(), Config.DEFAULT_THREAD_ID.get());
        if (targetOpt.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        CraftingDashboardManager.resetChat(targetOpt.get().formatDisplay());
        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Панель ЦП сброшена — новая панель появится при следующем обновлении.",
                "CPU dashboard reset — a new panel will appear on the next refresh."
        )).withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int setKeepCount(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        int count = IntegerArgumentType.getInteger(ctx, "count");
        store.setMaxVisibleNotifications(player.getUUID(), count);
        ctx.getSource().sendSuccess(() -> Component.literal(
                count == 0
                        ? tr("Автоудаление старых уведомлений выключено (хранятся все).", "Auto-delete of old notifications disabled (keeping all).")
                        : tr("В чате будет храниться последних уведомлений: " + count + " (старые удаляются автоматически).",
                        "Keeping the last " + count + " notifications in chat (older ones are auto-deleted).")
        ).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int setMinTime(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        int seconds = IntegerArgumentType.getInteger(ctx, "seconds");
        store.setMinElapsedSeconds(player.getUUID(), seconds);
        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Персональный мин. порог времени: " + seconds + " сек.",
                "Personal min duration threshold: " + seconds + "s"
        )).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int setMinAmount(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        long amount = LongArgumentType.getLong(ctx, "amount");
        store.setMinAmount(player.getUUID(), amount);
        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Персональный мин. объём заказа: " + amount,
                "Personal min order amount: " + amount
        )).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int setLanguage(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        if (store.getBinding(player.getUUID()) == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Сначала привяжите Telegram через /aenotify link или /aenotify bind <chat_id>.",
                    "Link Telegram first via /aenotify link or /aenotify bind <chat_id>."
            )).withStyle(ChatFormatting.YELLOW));
            return 0;
        }
        String langArg = StringArgumentType.getString(ctx, "language").trim().toLowerCase(java.util.Locale.ROOT);
        if (!langArg.equals("ru") && !langArg.equals("en")) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Доступные языки: ru или en.",
                    "Available languages: ru or en."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        store.setLanguage(player.getUUID(), langArg);
        CraftingDashboardManager.forceRefreshNextTick();
        ctx.getSource().sendSuccess(() -> Component.literal(
                langArg.equals("ru") ? "Язык уведомлений: Русский (ru)." : "Notification language: English (en)."
        ).withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    private static int showStats(CommandContext<CommandSourceStack> ctx) {
        CraftingStatsTracker.Snapshot s = CraftingStatsTracker.snapshot();
        StringBuilder sb = new StringBuilder();
        sb.append("=== AE2 Telegram Notify — ").append(tr("Статистика сессии", "Session Stats")).append(" ===\n");
        sb.append(tr("Завершено: ", "Finished: ")).append(s.finished())
                .append(" | ").append(tr("Отменено: ", "Cancelled: ")).append(s.cancelled())
                .append(" | ").append(tr("Зависаний: ", "Stalled alerts: ")).append(s.stuckAlerts()).append('\n');
        if (s.longestNanos() > 0 && !s.longestItem().isBlank()) {
            sb.append(tr("Самый долгий: ", "Longest: ")).append(s.longestItem())
                    .append(" (").append(TelegramMessageFormatter.formatTerminalDuration(s.longestNanos())).append(")\n");
        }
        if (!s.topItems().isEmpty()) {
            sb.append(tr("Топ предметов:\n", "Top items:\n"));
            for (var e : s.topItems()) {
                sb.append(" • ").append(e.getKey()).append(" — ").append(e.getValue()).append('\n');
            }
        }
        ctx.getSource().sendSuccess(() -> Component.literal(sb.toString().stripTrailing()).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static int statusSelf(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        PlayerTelegramStore store = PlayerTelegramStore.getInstance();
        PlayerTelegramStore.PlayerBinding binding = store.getBinding(player.getUUID());

        boolean botConfigured = Config.isBotConfigured();
        String defaultChat = Config.DEFAULT_CHAT_ID.get();
        boolean offlineOnly = store.isEffectiveOnlyWhenOffline(player.getUUID(), Config.ONLY_WHEN_PLAYER_OFFLINE.get());

        StringBuilder msg = new StringBuilder();
        msg.append("=== AE2 Telegram Notify ===\n");
        msg.append(tr("Мод включён: ", "Mod enabled: "))
                .append(Config.ENABLED.get() ? tr("да", "yes") : tr("нет", "no")).append("\n");
        msg.append(tr("Бот настроен: ", "Bot configured: "))
                .append(botConfigured ? tr("да", "yes") : tr("нет (укажите botToken или apiKey в конфиге)", "no (set botToken or apiKey in config)")).append("\n");
        if (binding != null) {
            String targetDisplay = binding.threadId != null && binding.threadId > 0
                    ? binding.chatId + ":" + binding.threadId
                    : binding.chatId;
            msg.append(tr("Ваш chat_id: ", "Your chat_id: ")).append(targetDisplay).append("\n");
            msg.append(tr("Ваши уведомления: ", "Your notifications: "))
                    .append(binding.enabled ? tr("включены", "enabled") : tr("на паузе", "paused")).append("\n");
            msg.append(tr("Только оффлайн: ", "Offline only: "))
                    .append(offlineOnly ? tr("да", "yes") : tr("нет", "no")).append("\n");
            boolean dashEnabled = store.isEffectiveDashboardEnabled(player.getUUID(), Config.DASHBOARD_ENABLED.get());
            int keepCount = store.getEffectiveMaxVisibleNotifications(player.getUUID(), Config.MAX_VISIBLE_NOTIFICATIONS.get());
            int minTime = store.getEffectiveMinElapsedSeconds(player.getUUID(), Config.MIN_ELAPSED_SECONDS.get());
            long minAmt = store.getEffectiveMinAmount(player.getUUID(), Config.MIN_AMOUNT.get());
            String lang = store.getEffectiveLanguage(player.getUUID(), Config.LANGUAGE.get());
            msg.append(tr("Панель ЦП: ", "CPU dashboard: "))
                    .append(dashEnabled ? tr("вкл", "on") : tr("выкл", "off")).append("\n");
            msg.append(tr("Хранить уведомлений: ", "Keep notifications: "))
                    .append(keepCount == 0 ? tr("все", "all") : String.valueOf(keepCount)).append("\n");
            msg.append(tr("Порог: ", "Threshold: ")).append(minTime).append("s / ×").append(minAmt)
                    .append(" | ").append(tr("Язык: ", "Lang: ")).append(lang);
            if (Config.QUIET_HOURS_ENABLED.get()) {
                msg.append("\n").append(tr("Тихие часы: ", "Quiet hours: "))
                        .append(Config.QUIET_HOURS_START.get()).append("–").append(Config.QUIET_HOURS_END.get())
                        .append(Config.isQuietHoursActive() ? tr(" (сейчас активны)", " (active now)") : "");
            }
        } else if (defaultChat != null && !defaultChat.isBlank()) {
            msg.append(tr(
                    "Персональный chat_id не задан (используется общий чат сервера).",
                    "Personal chat_id not set (using server default chat)."
            ));
        } else {
            msg.append(tr(
                    "Telegram не привязан. Используйте /aenotify link или /aenotify bind <chat_id>",
                    "Telegram is not linked. Use /aenotify link or /aenotify bind <chat_id>"
            ));
        }

        MutableComponent output = Component.literal(msg.toString()).withStyle(ChatFormatting.AQUA);
        if (binding != null) {
            output.append(Component.literal("\n"))
                    .append(actionBtn(tr("[Панель]", "[Dashboard]"), "/aenotify dashboard", ChatFormatting.GREEN))
                    .append(Component.literal(" "))
                    .append(actionBtn(tr("[Оффлайн]", "[Offline]"), "/aenotify offlineonly", ChatFormatting.YELLOW))
                    .append(Component.literal(" "))
                    .append(actionBtn("[1]", "/aenotify keep 1", ChatFormatting.GOLD))
                    .append(Component.literal(" "))
                    .append(actionBtn("[3]", "/aenotify keep 3", ChatFormatting.GOLD))
                    .append(Component.literal(" "))
                    .append(actionBtn("[5]", "/aenotify keep 5", ChatFormatting.GOLD))
                    .append(Component.literal(" "))
                    .append(actionBtn(tr("[Тест]", "[Test]"), "/aenotify test", ChatFormatting.LIGHT_PURPLE));
        }

        ctx.getSource().sendSuccess(() -> output, false);
        return 1;
    }

    private static MutableComponent actionBtn(String label, String command, ChatFormatting color) {
        return Component.literal(label).withStyle(style -> style
                .withColor(color)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(command))));
    }

    private static int testSelf(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer player = ctx.getSource().getPlayerOrException();
        UUID playerUuid = player.getUUID();
        Config.syncApiKey();
        if (!Config.isBotConfigured()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Ни botToken, ни apiKey не указаны в конфиге config/ae2telegramnotify-common.toml",
                    "Neither botToken nor apiKey is set in config/ae2telegramnotify-common.toml"
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        String botToken = Config.BOT_TOKEN.get();

        Optional<PlayerTelegramStore.ResolvedTarget> targetOpt = PlayerTelegramStore.getInstance()
                .resolveTarget(playerUuid, Config.DEFAULT_CHAT_ID.get(), Config.DEFAULT_THREAD_ID.get());
        if (targetOpt.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Не найден chat_id (привяжите через /aenotify link или /aenotify bind <chat_id>, либо снимите паузу /aenotify toggle).",
                    "No chat_id found (link via /aenotify link or /aenotify bind <chat_id>, or resume with /aenotify toggle)."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }

        PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
        String playerName = player.getGameProfile().getName();
        String text = TelegramMessageFormatter.formatTestMessage(Config.LANGUAGE.get(), playerName, target.formatDisplay());
        MinecraftServer server = ctx.getSource().getServer();

        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Отправка тестового сообщения в Telegram...",
                "Sending test message to Telegram..."
        )).withStyle(ChatFormatting.GRAY), false);

        TelegramClient.sendMessageAsync(
                Config.API_BASE_URL.get(),
                botToken,
                target.chatId(),
                target.threadId(),
                text,
                Config.REQUEST_TIMEOUT_SECONDS.get(),
                Config.proxyConfig()
        ).thenAccept(result -> server.execute(() -> {
            ServerPlayer online = server.getPlayerList().getPlayer(playerUuid);
            if (online == null) {
                return;
            }
            if (result.ok()) {
                CraftingDashboardManager.forceRefreshNextTick();
                online.sendSystemMessage(Component.literal(tr(
                        "Тестовое уведомление отправлено в Telegram (" + target.formatDisplay() + ")!",
                        "Test notification sent to Telegram (" + target.formatDisplay() + ")!"
                )).withStyle(ChatFormatting.GREEN));
            } else {
                online.sendSystemMessage(Component.literal(tr(
                        "Ошибка отправки в Telegram: " + TelegramClient.redactSecrets(result.error()),
                        "Failed to send Telegram message: " + TelegramClient.redactSecrets(result.error())
                )).withStyle(ChatFormatting.RED));
            }
        }));
        return 1;
    }

    private static int adminBind(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
        String raw = StringArgumentType.getString(ctx, "chat_id").trim();
        ParsedTarget parsed = parseChatTarget(raw);
        if (parsed == null) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Некорректный chat_id.",
                    "Invalid chat_id."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        PlayerTelegramStore.getInstance().bind(
                target.getUUID(),
                target.getGameProfile().getName(),
                parsed.chatId(),
                parsed.threadId()
        );
        ctx.getSource().sendSuccess(() -> Component.literal(tr(
                "Привязан игрок " + target.getGameProfile().getName() + " -> " + parsed.formatDisplay(),
                "Linked player " + target.getGameProfile().getName() + " -> " + parsed.formatDisplay()
        )).withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private static int adminUnbind(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer target = EntityArgument.getPlayer(ctx, "player");
        boolean removed = PlayerTelegramStore.getInstance().unbind(target.getUUID());
        if (removed) {
            ctx.getSource().sendSuccess(() -> Component.literal(tr(
                    "Отвязан игрок " + target.getGameProfile().getName(),
                    "Unlinked player " + target.getGameProfile().getName()
            )).withStyle(ChatFormatting.GREEN), true);
            return 1;
        }
        ctx.getSource().sendFailure(Component.literal(tr(
                "У игрока нет привязки.",
                "Player has no Telegram binding."
        )).withStyle(ChatFormatting.YELLOW));
        return 0;
    }

    private static int adminTest(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer targetPlayer = EntityArgument.getPlayer(ctx, "player");
        Config.syncApiKey();
        if (!Config.isBotConfigured()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "Ни botToken, ни apiKey не указаны в конфиге config/ae2telegramnotify-common.toml",
                    "Neither botToken nor apiKey is set in config/ae2telegramnotify-common.toml"
            )).withStyle(ChatFormatting.RED));
            return 0;
        }
        String botToken = Config.BOT_TOKEN.get();

        Optional<PlayerTelegramStore.ResolvedTarget> targetOpt = PlayerTelegramStore.getInstance()
                .resolveTarget(targetPlayer.getUUID(), Config.DEFAULT_CHAT_ID.get(), Config.DEFAULT_THREAD_ID.get());
        if (targetOpt.isEmpty()) {
            ctx.getSource().sendFailure(Component.literal(tr(
                    "У игрока " + targetPlayer.getGameProfile().getName() + " не найден активный chat_id.",
                    "No active chat_id found for player " + targetPlayer.getGameProfile().getName() + "."
            )).withStyle(ChatFormatting.RED));
            return 0;
        }

        PlayerTelegramStore.ResolvedTarget target = targetOpt.get();
        String targetName = targetPlayer.getGameProfile().getName();
        String text = TelegramMessageFormatter.formatTestMessage(Config.LANGUAGE.get(), targetName, target.formatDisplay());
        CommandSourceStack source = ctx.getSource();
        MinecraftServer server = source.getServer();

        TelegramClient.sendMessageAsync(
                Config.API_BASE_URL.get(),
                botToken,
                target.chatId(),
                target.threadId(),
                text,
                Config.REQUEST_TIMEOUT_SECONDS.get(),
                Config.proxyConfig(),
                Config.DISABLE_NOTIFICATION.get()
        ).thenAccept(result -> server.execute(() -> {
            if (result.ok()) {
                source.sendSuccess(() -> Component.literal(tr(
                        "Тест отправлен для " + targetName + " (" + target.formatDisplay() + ").",
                        "Test sent for " + targetName + " (" + target.formatDisplay() + ")."
                )).withStyle(ChatFormatting.GREEN), false);
            } else {
                source.sendFailure(Component.literal(tr(
                        "Ошибка отправки для " + targetName + ": " + TelegramClient.redactSecrets(result.error()),
                        "Failed to send for " + targetName + ": " + TelegramClient.redactSecrets(result.error())
                )).withStyle(ChatFormatting.RED));
            }
        }));
        return 1;
    }

    private static int adminStatus(CommandContext<CommandSourceStack> ctx) {
        int count = PlayerTelegramStore.getInstance().getAllBindings().size();
        boolean hasToken = Config.isBotConfigured();
        String mode = Config.API_KEY.get() != null && !Config.API_KEY.get().isBlank() ? "worker-apiKey" : "botToken";
        String defaultChat = Config.DEFAULT_CHAT_ID.get();
        ctx.getSource().sendSuccess(() -> Component.literal(
                "AE2 Telegram Notify | enabled=" + Config.ENABLED.get()
                        + " | botConfigured=" + hasToken
                        + " | mode=" + mode
                        + " | defaultChat=" + (defaultChat != null && !defaultChat.isBlank() ? defaultChat : "none")
                        + " | defaultThread=" + Config.DEFAULT_THREAD_ID.get()
                        + " | notifyOnCancel=" + Config.NOTIFY_ON_CANCEL.get()
                        + " | stuckAlertMin=" + Config.STUCK_ALERT_MINUTES.get()
                        + " | activeStuck=" + CraftingStuckWatchdog.getActiveAlertCount()
                        + " | retryQueue=" + TelegramClient.getPendingRetryCount()
                        + " | polling=" + TelegramBotPollingService.isActive()
                        + " | quiet=" + Config.isQuietHoursActive()
                        + " | langKeys=" + ServerRussianLocalizer.getRuKeyCount() + "ru/" + ServerRussianLocalizer.getEnKeyCount() + "en"
                        + " | proxy=" + Config.proxyConfig().describe()
                        + " | boundPlayers=" + count)
                .withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private static String tr(String ru, String en) {
        return TelegramMessageFormatter.isRussian(Config.LANGUAGE.get()) ? ru : en;
    }

    @Nullable
    private static String normalizeBotUsername(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1);
        }
        return trimmed.isBlank() ? null : trimmed;
    }

    @Nullable
    static ParsedTarget parseChatTarget(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        String chatPart = trimmed;
        Integer threadId = null;

        if (!trimmed.startsWith("@")) {
            int colonIdx = trimmed.indexOf(':');
            if (colonIdx >= 0) {
                chatPart = trimmed.substring(0, colonIdx).trim();
                String threadPart = trimmed.substring(colonIdx + 1).trim();
                if (!threadPart.matches("\\d{1,10}")) {
                    return null;
                }
                int parsedThread = Integer.parseInt(threadPart);
                if (parsedThread <= 0) {
                    return null;
                }
                threadId = parsedThread;
            }
        }

        if (!isValidChatId(chatPart)) {
            return null;
        }
        return new ParsedTarget(chatPart, threadId);
    }

    private static boolean isValidChatId(String chatId) {
        if (chatId.isBlank()) {
            return false;
        }
        if (chatId.startsWith("@") && chatId.length() > 1) {
            return true;
        }
        return chatId.matches("-?\\d{1,20}");
    }

    record ParsedTarget(String chatId, @Nullable Integer threadId) {
        String formatDisplay() {
            return threadId != null && threadId > 0 ? chatId + ":" + threadId : chatId;
        }
    }
}
