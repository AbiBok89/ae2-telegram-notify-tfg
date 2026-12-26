package com.abi.ae2telegramnotify.telegram;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class QuietHoursHelperTest {

    @Test
    void handlesOvernightQuietHours() {
        ZoneId utc = ZoneId.of("UTC");
        Instant at2330 = LocalDateTime.of(2026, 12, 26, 23, 30).atZone(utc).toInstant();
        Instant at0300 = LocalDateTime.of(2026, 12, 27, 3, 0).atZone(utc).toInstant();
        Instant at0800 = LocalDateTime.of(2026, 12, 27, 8, 0).atZone(utc).toInstant();
        Instant at1500 = LocalDateTime.of(2026, 12, 27, 15, 0).atZone(utc).toInstant();

        assertTrue(QuietHoursHelper.isQuietAt(at2330, "23:00", "08:00", "UTC"));
        assertTrue(QuietHoursHelper.isQuietAt(at0300, "23:00", "08:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietAt(at0800, "23:00", "08:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietAt(at1500, "23:00", "08:00", "UTC"));
    }

    @Test
    void handlesDaytimeRangeAndInvalidInputs() {
        ZoneId utc = ZoneId.of("UTC");
        Instant at1000 = LocalDateTime.of(2026, 12, 27, 10, 0).atZone(utc).toInstant();
        Instant at2000 = LocalDateTime.of(2026, 12, 27, 20, 0).atZone(utc).toInstant();

        assertTrue(QuietHoursHelper.isQuietAt(at1000, "09:00", "17:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietAt(at2000, "09:00", "17:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietAt(at1000, "invalid", "17:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietAt(at1000, "10:00", "10:00", "UTC"));
        assertFalse(QuietHoursHelper.isQuietNow(false, "00:00", "23:59", "UTC"));
    }
}
