package com.minibrowser.server.m3.client;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

public final class RetryAfter {
    private RetryAfter() {}
    public static long delayMs(String value, Instant now) {
        if (value == null || value.isBlank()) return 0;
        String text = value.trim();
        try {
            if (text.matches("[0-9]+")) return Math.multiplyExact(Long.parseLong(text), 1000L);
            Instant until = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0, Duration.between(now, until).toMillis());
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException invalid) { return 0; }
    }
}
