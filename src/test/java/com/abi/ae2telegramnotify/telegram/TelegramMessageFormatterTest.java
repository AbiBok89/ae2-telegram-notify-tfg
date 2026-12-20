package com.abi.ae2telegramnotify.telegram;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TelegramMessageFormatterTest {

    @Test
    void formatsRussianMessageWithHtmlEscaping() {
        String msg = TelegramMessageFormatter.formatCompletionMessage(
                "ru",
                "<Quantum & Core>",
                "64",
                "Player<1>",
                "CPU #1 & Main",
                134_000_000_000L, // 2m 14s
                "minecraft:overworld",
                true,
                true,
                false
        );

        assertTrue(msg.contains("AE2 // ГОТОВО"));
        assertTrue(msg.contains("<blockquote><code>"));
        assertTrue(msg.contains("</code></blockquote>"));
        assertFalse(msg.contains("<pre>"));
        assertTrue(msg.contains("&lt;Quantum &amp; Core&gt;"));
        assertTrue(msg.contains("× 64"));
        assertTrue(msg.contains("Player&lt;1&gt;"));
        assertTrue(msg.contains("CPU #1 &amp; Main"));
        assertTrue(msg.contains("02:14"));
        assertFalse(msg.contains("minecraft:overworld"));
    }

    @Test
    void formatsEnglishMessageAndDurations() {
        String msg = TelegramMessageFormatter.formatCompletionMessage(
                "en",
                "ME Glass Cable",
                "128",
                "Alex",
                null,
                3_665_000_000_000L, // 1h 1m 5s
                "minecraft:the_end",
                true,
                true,
                true
        );

        assertTrue(msg.contains("AE2 // CRAFT DONE"));
        assertTrue(msg.contains("ME Glass Cable"));
        assertTrue(msg.contains("× 128"));
        assertTrue(msg.contains("01:01:05"));
        assertTrue(msg.contains("minecraft:the_end"));
        assertFalse(msg.contains("CPU "));
    }

    @Test
    void formatsCancelledMessagesRuAndEn() {
        String ru = TelegramMessageFormatter.formatCancelledMessage(
                "ru", "Steel Ingot", "32", "Abi", "Main CPU", 12_000_000_000L, null, true, true, false
        );
        assertTrue(ru.contains("AE2 // ОТМЕНЕНО"));
        assertTrue(ru.contains("Steel Ingot"));
        assertTrue(ru.contains("× 32"));
        assertTrue(ru.contains("00:12"));

        String en = TelegramMessageFormatter.formatCancelledMessage(
                "en", "Steel Ingot", "32", "Abi", null, 5_000_000_000L, "minecraft:overworld", false, true, true
        );
        assertTrue(en.contains("AE2 // CRAFT CANCELLED"));
        assertTrue(en.contains("Elapsed"));
        assertTrue(en.contains("minecraft:overworld"));
    }

    @Test
    void formatsBatchSummaryForMultipleOrders() {
        java.util.List<NotificationBatcher.BatchEntry> entries = java.util.List.of(
                new NotificationBatcher.BatchEntry(java.util.UUID.randomUUID(), "Abi", true, false,
                        "Steel Ingot", "64", "CPU-1", 10_000_000_000L, null),
                new NotificationBatcher.BatchEntry(java.util.UUID.randomUUID(), "Abi", true, true,
                        "Glass", "16", "CPU-2", 3_000_000_000L, null)
        );

        String summary = TelegramMessageFormatter.formatBatchMessage("ru", entries, true, true, false);
        assertTrue(summary.contains("AE2 // СВОДКА [2]"));
        assertTrue(summary.contains("[OK] Steel Ingot × 64 (00:10)"));
        assertTrue(summary.contains("[--] Glass × 16 (00:03) [отмена]"));
    }

    @Test
    void formatsTestMessageInTerminalStyle() {
        String ru = TelegramMessageFormatter.formatTestMessage("ru", "AbiBok", "371887150");
        assertTrue(ru.contains("AE2 // ТЕСТ ОК"));
        assertTrue(ru.contains("AbiBok"));
        assertTrue(ru.contains("371887150"));
        assertTrue(ru.contains("ПОДКЛЮЧЕНО"));
    }

    @Test
    void stripsMinecraftColorAndFormattingCodes() {
        assertEquals("Улучшенный химический реактор",
                TelegramMessageFormatter.stripFormattingCodes("§bУлучшенный химический реактор §r"));
        assertEquals("Электрический поршень (HV)",
                TelegramMessageFormatter.stripFormattingCodes("Электрический поршень (§6HV§r)"));
        assertEquals("Test",
                TelegramMessageFormatter.stripFormattingCodes("§x§f§f§0§0§a§a§lTest§r"));

        String msg = TelegramMessageFormatter.formatCompletionMessage(
                "ru", "Электрический поршень (§6HV§r)", "10", "AbiBok", "§bMain§r", 10_000_000_000L, null, true, true, false);
        assertFalse(msg.contains("§"));
        assertTrue(msg.contains("Электрический"));
        assertTrue(msg.contains("          : поршень (HV)"));
        assertTrue(msg.contains(TelegramMessageFormatter.MOBILE_DIVIDER));
        assertTrue(msg.contains("Main"));
    }

    @Test
    void wrapsLongItemNameWithAlignedContinuationAndDivider() {
        String msg = TelegramMessageFormatter.formatCompletionMessage(
                "ru", "Прочный алюминиевый корпус", "1", "AbiBok", null, 6_000_000_000L, null, false, true, false
        );
        assertTrue(msg.contains("Предмет   : Прочный алюминиевый\n          : корпус\n"
                + TelegramMessageFormatter.MOBILE_DIVIDER + "\n"));
        assertTrue(msg.contains("Кол-во    : × 1"));
        assertTrue(msg.contains("Время     : 00:06"));
    }
}
