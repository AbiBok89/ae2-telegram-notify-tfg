package com.abi.ae2telegramnotify.telegram;

import javax.annotation.Nullable;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

public final class QuietHoursHelper {

    private QuietHoursHelper() {
    }

    public static boolean isQuietNow(
            boolean enabled,
            @Nullable String startStr,
            @Nullable String endStr,
            @Nullable String timezoneId
    ) {
        if (!enabled) {
            return false;
        }
        return isQuietAt(Instant.now(), startStr, endStr, timezoneId);
    }

    public static boolean isQuietAt(
            Instant instant,
            @Nullable String startStr,
            @Nullable String endStr,
            @Nullable String timezoneId
    ) {
        LocalTime start = parseTime(startStr);
        LocalTime end = parseTime(endStr);
        if (start == null || end == null || start.equals(end)) {
            return false;
        }
        ZoneId zone = parseZone(timezoneId);
        LocalTime current = instant.atZone(zone).toLocalTime();
        return isWithinRange(current, start, end);
    }

    static boolean isWithinRange(LocalTime time, LocalTime start, LocalTime end) {
        if (start.isBefore(end)) {
            return !time.isBefore(start) && time.isBefore(end);
        }
        // Crosses midnight (e.g. 23:00 -> 08:00)
        return !time.isBefore(start) || time.isBefore(end);
    }

    @Nullable
    public static LocalTime parseTime(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        String[] parts = trimmed.split(":");
        if (parts.length != 2) {
            return null;
        }
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) {
                return null;
            }
            return LocalTime.of(h, m);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static ZoneId parseZone(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(raw.trim());
        } catch (Exception e) {
            return ZoneId.systemDefault();
        }
    }
}
