package com.abi.ae2telegramnotify.handler;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CraftingDashboardManagerTest {

    @Test
    void trimMessageIdsHandles1_3_5AndZero() {
        List<Long> ids1 = new ArrayList<>(List.of(10L, 11L, 12L));
        List<Long> del1 = CraftingDashboardManager.trimMessageIds(ids1, 1);
        assertEquals(List.of(10L, 11L), del1);
        assertEquals(List.of(12L), ids1);

        List<Long> ids3 = new ArrayList<>(List.of(1L, 2L, 3L, 4L, 5L));
        List<Long> del3 = CraftingDashboardManager.trimMessageIds(ids3, 3);
        assertEquals(List.of(1L, 2L), del3);
        assertEquals(List.of(3L, 4L, 5L), ids3);

        List<Long> ids5 = new ArrayList<>(List.of(1L, 2L, 3L));
        assertTrue(CraftingDashboardManager.trimMessageIds(ids5, 5).isEmpty());
        assertEquals(List.of(1L, 2L, 3L), ids5);

        List<Long> ids0 = new ArrayList<>(List.of(1L, 2L, 3L, 4L));
        assertTrue(CraftingDashboardManager.trimMessageIds(ids0, 0).isEmpty());
        assertEquals(4, ids0.size());
    }

    @Test
    void formatsRussianAndEnglishDashboardWithProgressBar() {
        List<CraftingDashboardManager.CpuSnapshot> cpus = List.of(
                new CraftingDashboardManager.CpuSnapshot("Main", 65536L, 4, true,
                        "Стальной слиток", "64", 60, 72_000_000_000L),
                new CraftingDashboardManager.CpuSnapshot("#2", 16384L, 2, false,
                        null, null, 0, 0L)
        );

        String ru = CraftingDashboardManager.formatDashboardMessage("ru", cpus);
        assertTrue(ru.contains("AE2 // СТАТУС ЦП"));
        assertTrue(ru.contains("1/2 занято | Свободно: 1"));
        assertTrue(ru.contains("Main (64K · 4x)"));
        assertTrue(ru.contains("Стальной слиток ×\u00A064"));
        assertTrue(ru.contains("██████░░░░"));
        assertTrue(ru.contains("60% · 01:12"));
        assertTrue(ru.contains("#2 (16K · 2x) — свободен"));

        String en = CraftingDashboardManager.formatDashboardMessage("en", cpus);
        assertTrue(en.contains("AE2 // CPU STATUS"));
        assertTrue(en.contains("1/2 busy | Free: 1"));
        assertTrue(en.contains("— idle"));
    }

    @Test
    void wrapsLongCraftingItemWithoutBreakingAmount() {
        List<CraftingDashboardManager.CpuSnapshot> cpus = List.of(
                new CraftingDashboardManager.CpuSnapshot("#1", 16384L, 1, true,
                        "Прочный алюминиевый корпус", "10", 44, 9_000_000_000L),
                new CraftingDashboardManager.CpuSnapshot("#2", 16384L, 1, false,
                        null, null, 0, 0L)
        );
        String ru = CraftingDashboardManager.formatDashboardMessage("ru", cpus);
        assertTrue(ru.contains("     Прочный алюминиевый\n     корпус ×\u00A010\n"));
    }

    @Test
    void collapsesFreeCpusWhenMoreThanSix() {
        List<CraftingDashboardManager.CpuSnapshot> cpus = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            cpus.add(new CraftingDashboardManager.CpuSnapshot("#" + i, 65536L, 1, false, null, null, 0, 0L));
        }
        String ru = CraftingDashboardManager.formatDashboardMessage("ru", cpus);
        assertTrue(ru.contains("0/8 занято | Свободно: 8"));
        assertTrue(ru.contains("[OK] Свободно ЦП: 8"));
    }

    @Test
    void detectsDeletedOrInaccessibleDashboardResponses() {
        assertTrue(CraftingDashboardManager.shouldRecreateDashboard(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(400, "Bad Request: message to edit not found")));
        assertTrue(CraftingDashboardManager.shouldRecreateDashboard(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(400, "Bad Request: message can't be edited")));
        assertTrue(CraftingDashboardManager.shouldRecreateDashboard(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(400, "Bad Request: MESSAGE_ID_INVALID")));
        assertFalse(CraftingDashboardManager.shouldRecreateDashboard(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(500, "Internal Server Error")));

        assertTrue(CraftingDashboardManager.isChatInaccessible(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(400, "Bad Request: chat not found")));
        assertTrue(CraftingDashboardManager.isChatInaccessible(
                com.abi.ae2telegramnotify.telegram.TelegramClient.SendResult.failure(403, "Forbidden: bot was blocked by the user")));
    }

    @Test
    void estimatesEtaCompactModeAndPowerAlertMessages() {
        String key = "eta-test-cpu";
        assertEquals(0L, CraftingDashboardManager.estimateEtaNanos(key, 10, 100, 1_000L));
        long etaNanos = CraftingDashboardManager.estimateEtaNanos(key, 20, 100, 11_000L);
        // 10 items in 10s => 80 remaining => ~80s
        assertTrue(etaNanos >= 79_000_000_000L && etaNanos <= 81_000_000_000L);

        List<CraftingDashboardManager.CpuSnapshot> cpus = List.of(
                new CraftingDashboardManager.CpuSnapshot("#1", 65536L, 4, true, "Сталь", "100", 20, 10_000_000_000L, etaNanos),
                new CraftingDashboardManager.CpuSnapshot("#2", 16384L, 1, false, null, null, 0, 0L, 0L)
        );
        String compact = CraftingDashboardManager.formatDashboardMessage("ru", cpus, true);
        assertTrue(compact.contains("(~01:20)"));
        assertTrue(compact.contains("[OK] Свободно ЦП: 1"));
        assertFalse(compact.contains("#2 (16K"));

        assertTrue(CraftingDashboardManager.formatPowerAlertMessage("ru", false).contains("НЕТ ПИТАНИЯ"));
        assertTrue(CraftingDashboardManager.formatPowerAlertMessage("ru", true).contains("ПИТАНИЕ ОК"));
    }
}
