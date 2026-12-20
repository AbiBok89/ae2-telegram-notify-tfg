package com.abi.ae2telegramnotify.telegram;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class TelegramMessageFormatter {
    private static final Pattern MC_FORMATTING_CODES = Pattern.compile("(?i)§(?:x(?:§[0-9a-f]){6}|[0-9a-fk-or])");
    public static final int DEFAULT_VALUE_WIDTH = 19;
    public static final String MOBILE_DIVIDER = "-------------------------------";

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
        int width = 9;
        StringBuilder table = new StringBuilder();
        appendRow(table, isRu ? "Предмет" : "Item", width, itemName);
        table.append(MOBILE_DIVIDER).append('\n');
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
        table.append(MOBILE_DIVIDER).append('\n');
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
        appendRow(sb, label, labelWidth, value, DEFAULT_VALUE_WIDTH);
    }

    public static void appendRow(StringBuilder sb, String label, int labelWidth, @Nullable String value, int maxValueWidth) {
        String cleanValue = stripFormattingCodes(value);
        List<String> lines = wrapValue(cleanValue, maxValueWidth);
        String firstLabel = escapeHtml(label);
        sb.append(firstLabel);
        for (int i = label.length(); i < labelWidth; i++) {
            sb.append(' ');
        }
        sb.append(" : ").append(escapeHtmlNoStrip(lines.get(0))).append('\n');

        if (lines.size() > 1) {
            String indent = " ".repeat(Math.max(0, labelWidth)) + " : ";
            for (int i = 1; i < lines.size(); i++) {
                sb.append(indent).append(escapeHtmlNoStrip(lines.get(i))).append('\n');
            }
        }
    }

    public static List<String> wrapValue(@Nullable String text, int maxWidth) {
        if (text == null || text.isEmpty()) {
            return List.of("");
        }
        int limit = Math.max(8, maxWidth);
        if (text.length() <= limit) {
            return List.of(text);
        }
        List<String> result = new java.util.ArrayList<>();
        String[] words = text.split("\\s+");
        StringBuilder current = new StringBuilder();
        for (String word : words) {
            if (word.isEmpty()) {
                continue;
            }
            if (current.length() == 0) {
                if (word.length() <= limit) {
                    current.append(word);
                } else {
                    int pos = 0;
                    while (pos < word.length()) {
                        int end = Math.min(word.length(), pos + limit);
                        String chunk = word.substring(pos, end);
                        if (end < word.length()) {
                            result.add(chunk);
                        } else {
                            current.append(chunk);
                        }
                        pos = end;
                    }
                }
            } else if (current.length() + 1 + word.length() <= limit) {
                current.append(' ').append(word);
            } else {
                result.add(current.toString());
                current.setLength(0);
                if (word.length() <= limit) {
                    current.append(word);
                } else {
                    int pos = 0;
                    while (pos < word.length()) {
                        int end = Math.min(word.length(), pos + limit);
                        String chunk = word.substring(pos, end);
                        if (end < word.length()) {
                            result.add(chunk);
                        } else {
                            current.append(chunk);
                        }
                        pos = end;
                    }
                }
            }
        }
        if (current.length() > 0) {
            result.add(current.toString());
        }
        return result.isEmpty() ? List.of("") : result;
    }

    private static String escapeHtmlNoStrip(@Nullable String input) {
        if (input == null) {
            return "";
        }
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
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
