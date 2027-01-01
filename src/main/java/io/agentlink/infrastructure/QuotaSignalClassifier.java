package io.agentlink.infrastructure;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects provider quota/usage-window traps from bounded, redacted CLI diagnostics or HTTP responses
 * without leaking credentials or raw stderr content.
 */
public final class QuotaSignalClassifier {
    private static final Duration MIN_COOLDOWN = Duration.ofSeconds(1);
    private static final Duration MAX_COOLDOWN = Duration.ofHours(24);

    private static final List<String> QUOTA_PHRASES = List.of(
            "usage_limit_reached",
            "usage limit",
            "5-hour",
            "5 hour",
            "five-hour",
            "quota exceeded",
            "quota exhausted",
            "quota_exhausted",
            "out of quota",
            "insufficient_quota",
            "rate_limit_exceeded",

            "too many requests",
            "resource_exhausted",
            "billing_hard_limit",
            "credits exhausted",
            "credit balance is too low",
            "plan limit"
    );

    private static final Pattern RATE_LIMIT = Pattern.compile("(?i)\\brate[ _-]limit(?:ed|ing|s)?\\b");
    private static final Pattern HTTP_429 = Pattern.compile("(?i)\\b(?:http\\s*|status\\s*|code\\s*)429\\b");

    private static final Pattern RESET_WINDOW = Pattern.compile(
            "(?i)(?:try again|retry|resets?|available|cooldown)\\s+(?:in|after)?\\s*"
                    + "(?:(\\d+)\\s*h(?:ours?|rs?)?\\s*)?"
                    + "(?:(\\d+)\\s*m(?:in(?:utes?|s)?)?\\s*)?"
                    + "(?:(\\d+)\\s*s(?:ec(?:onds?|s)?)?)?"
    );

    private static final Pattern SECRET_PATTERNS = Pattern.compile(
            "(?i)(bearer\\s+[A-Za-z0-9._~+/=-]+|sk-[A-Za-z0-9_-]{10,}|AIza[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{16,})"
    );

    private QuotaSignalClassifier() {
    }

    public static boolean isQuotaSignal(String diagnostic) {
        if (diagnostic == null || diagnostic.isBlank()) {
            return false;
        }
        String normalized = diagnostic.toLowerCase(Locale.ROOT);
        for (String phrase : QUOTA_PHRASES) {
            if (normalized.contains(phrase)) {
                return true;
            }
        }
        return RATE_LIMIT.matcher(diagnostic).find() || HTTP_429.matcher(diagnostic).find();
    }

    public static Optional<Duration> parseRetryAfter(String diagnostic) {
        if (diagnostic == null || diagnostic.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = RESET_WINDOW.matcher(diagnostic);
        while (matcher.find()) {
            String h = matcher.group(1);
            String m = matcher.group(2);
            String s = matcher.group(3);
            if (h == null && m == null && s == null) {
                continue;
            }
            long seconds = 0L;
            if (h != null) seconds += Long.parseLong(h) * 3600L;
            if (m != null) seconds += Long.parseLong(m) * 60L;
            if (s != null) seconds += Long.parseLong(s);
            if (seconds > 0) {
                return Optional.of(clamp(Duration.ofSeconds(seconds)));
            }
        }
        return Optional.empty();
    }

    public static Optional<Duration> parseHttpRetryAfterHeader(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return Optional.empty();
        }
        try {
            long seconds = Long.parseLong(headerValue.trim());
            if (seconds > 0) {
                return Optional.of(clamp(Duration.ofSeconds(seconds)));
            }
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    public static String redact(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = SECRET_PATTERNS.matcher(raw).replaceAll("[REDACTED]")
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.length() <= maxChars) {
            return cleaned;
        }
        return cleaned.substring(cleaned.length() - maxChars);
    }

    private static Duration clamp(Duration duration) {
        if (duration.compareTo(MIN_COOLDOWN) < 0) {
            return MIN_COOLDOWN;
        }
        if (duration.compareTo(MAX_COOLDOWN) > 0) {
            return MAX_COOLDOWN;
        }
        return duration;
    }
}
