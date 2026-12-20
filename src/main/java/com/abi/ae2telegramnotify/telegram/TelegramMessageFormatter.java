package com.abi.ae2telegramnotify.telegram;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class TelegramMessageFormatter {
    private static final Pattern MC_FORMATTING_CODES = Pattern.compile("(?i)§(?:x(?:§[0-9a-f]){6}|[0-9a-fk-or])");

    private TelegramMessageFormatter() {
    }

    public static String formatCompletionMessage(
            String language,
            String itemName,
            String formattedAmount,
            String playerName,
            @Nullable String cpuName,
            long elapsedNanos,
            @Nullable String dimensionId,
            boolean includeCpuName,
            boolean includeDuration,
            boolean includeDimension
    ) {
        boolean isRu = isRussian(language);
        int width = isRu ? 9 : 9;
        StringBuilder table = new StringBuilder();
        appendRow(table, isRu ? "Предмет" : "Item", width, itemName);
        appendRow(table, isRu ? "Кол-во" : "Amount", width, "× " + formattedAmount);
        if (includeDuration && elapsedNanos > 0) {
            appendRow(table, isRu ? "Время" : "Time", width, formatTerminalDuration(elapsedNanos));
        }
        if (includeCpuName && cpuName != null && !cpuName.isBlank()) {
            appendRow(table, isRu ? "ЦП" : "CPU", width, cpuName);
        }
        appendRow(table, isRu ? "Игрок" : "Player", width, playerName);
        if (includeDimension && dimensionId != null && !dimensionId.isBlank()) {
            appendRow(table, isRu ? "Измерение" : "Dimension", width, dimensionId);
        }

        String header = isRu ? "AE2 // ГОТОВО" : "AE2 // CRAFT DONE";
        return "✅ <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    public static String formatCancelledMessage(
            String language,
            String itemName,
            String formattedAmount,
            String playerName,
            @Nullable String cpuName,
            long elapsedNanos,
            @Nullable String dimensionId,
            boolean includeCpuName,
            boolean includeDuration,
            boolean includeDimension
    ) {
        boolean isRu = isRussian(language);
        int width = 9;
        StringBuilder table = new StringBuilder();
        appendRow(table, isRu ? "Предмет" : "Item", width, itemName);
        appendRow(table, isRu ? "Кол-во" : "Amount", width, "× " + formattedAmount);
        if (includeDuration && elapsedNanos > 0) {
            appendRow(table, isRu ? "Прошло" : "Elapsed", width, formatTerminalDuration(elapsedNanos));
        }
        if (includeCpuName && cpuName != null && !cpuName.isBlank()) {
            appendRow(table, isRu ? "ЦП" : "CPU", width, cpuName);
        }
        appendRow(table, isRu ? "Игрок" : "Player", width, playerName);
        if (includeDimension && dimensionId != null && !dimensionId.isBlank()) {
            appendRow(table, isRu ? "Измерение" : "Dimension", width, dimensionId);
        }

        String header = isRu ? "AE2 // ОТМЕНЕНО" : "AE2 // CRAFT CANCELLED";
        return "⛔ <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    public static String formatBatchMessage(
            String language,
            List<NotificationBatcher.BatchEntry> entries,
            boolean includeCpuName,
            boolean includeDuration,
            boolean includeDimension
    ) {
        if (entries.size() == 1) {
            NotificationBatcher.BatchEntry e = entries.get(0);
            return e.cancelled()
                    ? formatCancelledMessage(language, e.itemName(), e.formattedAmount(), e.playerName(),
                    e.cpuName(), e.elapsedNanos(), e.dimensionId(), includeCpuName, includeDuration, includeDimension)
                    : formatCompletionMessage(language, e.itemName(), e.formattedAmount(), e.playerName(),
                    e.cpuName(), e.elapsedNanos(), e.dimensionId(), includeCpuName, includeDuration, includeDimension);
        }

        boolean isRu = isRussian(language);
        boolean allCancelled = entries.stream().allMatch(NotificationBatcher.BatchEntry::cancelled);
        boolean anyCancelled = entries.stream().anyMatch(NotificationBatcher.BatchEntry::cancelled);

        String icon = allCancelled ? "⛔" : (anyCancelled ? "📦" : "✅");
        String header = allCancelled
                ? (isRu ? "AE2 // ОТМЕНЕНО [" : "AE2 // CANCELLED [") + entries.size() + "]"
                : (isRu ? "AE2 // СВОДКА [" : "AE2 // BATCH [") + entries.size() + "]";

        StringBuilder table = new StringBuilder();
        int maxShown = 20;
        int count = Math.min(entries.size(), maxShown);
        for (int i = 0; i < count; i++) {
            NotificationBatcher.BatchEntry e = entries.get(i);
            table.append(e.cancelled() ? "[--] " : "[OK] ")
                    .append(escapeHtml(e.itemName()))
                    .append(" × ")
                    .append(escapeHtml(e.formattedAmount()));
            if (includeDuration && e.elapsedNanos() > 0) {
                table.append(" (").append(escapeHtml(formatTerminalDuration(e.elapsedNanos()))).append(')');
            }
            if (e.cancelled()) {
                table.append(isRu ? " [отмена]" : " [cancel]");
            }
            if (includeCpuName && e.cpuName() != null && !e.cpuName().isBlank()) {
                table.append(" · ").append(escapeHtml(e.cpuName()));
            }
            table.append('\n');
        }

        if (entries.size() > maxShown) {
            int remaining = entries.size() - maxShown;
            table.append(isRu ? "... +" + remaining : "... +" + remaining + " more");
        }

        return icon + " <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    public static String formatTestMessage(String language, String playerName, String chatId) {
        boolean isRu = isRussian(language);
        int width = 7;
        StringBuilder table = new StringBuilder();
        appendRow(table, isRu ? "Игрок" : "Player", width, playerName);
        appendRow(table, "Chat ID", width, chatId);
        appendRow(table, isRu ? "Статус" : "Status", width, isRu ? "ПОДКЛЮЧЕНО" : "CONNECTED");

        String header = isRu ? "AE2 // ТЕСТ ОК" : "AE2 // TEST OK";
        return "🔔 <b><code>" + header + "</code></b>\n<blockquote><code>" + table.toString().stripTrailing() + "</code></blockquote>";
    }

    public static void appendRow(StringBuilder sb, String label, int labelWidth, @Nullable String value) {
        sb.append(escapeHtml(label));
        for (int i = label.length(); i < labelWidth; i++) {
            sb.append(' ');
        }
        sb.append(" : ").append(escapeHtml(value)).append('\n');
    }

    public static String formatTerminalDuration(long elapsedNanos) {
        long totalSeconds = Math.max(0L, elapsedNanos / 1_000_000_000L);
        if (totalSeconds == 0) {
            long millis = Math.max(1L, elapsedNanos / 1_000_000L);
            return millis + "ms";
        }
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    public static String formatDuration(long elapsedNanos, boolean russian) {
        long totalSeconds = Math.max(0L, elapsedNanos / 1_000_000_000L);
        if (totalSeconds == 0) {
            long millis = Math.max(1L, elapsedNanos / 1_000_000L);
            return russian ? millis + " мс" : millis + "ms";
        }

        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;

        StringBuilder sb = new StringBuilder();
        if (hours > 0) {
            sb.append(hours).append(russian ? " ч. " : "h ");
        }
        if (minutes > 0 || hours > 0) {
            sb.append(minutes).append(russian ? " мин. " : "m ");
        }
        sb.append(seconds).append(russian ? " сек." : "s");
        return sb.toString().trim();
    }

    public static String stripFormattingCodes(@Nullable String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if (input.indexOf('§') < 0) {
            return input;
        }
        return MC_FORMATTING_CODES.matcher(input).replaceAll("").replaceAll(" {2,}", " ").trim();
    }

    public static String escapeHtml(@Nullable String input) {
        if (input == null) {
            return "";
        }
        return stripFormattingCodes(input)
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    public static boolean isRussian(@Nullable String language) {
        return language == null || language.trim().toLowerCase(Locale.ROOT).startsWith("ru");
    }
}
