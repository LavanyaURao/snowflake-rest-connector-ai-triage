package com.ordersync.triage;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks PII (emails) and redacts accidental secrets (Basic/Bearer tokens, passwords)
 * before any text is sent to an external LLM endpoint.
 */
public final class PiiMasker {

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "([A-Za-z0-9._%+-])([A-Za-z0-9._%+-]*)(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})"
    );
    private static final Pattern BASIC_AUTH_PATTERN = Pattern.compile("(?i)Basic\\s+[A-Za-z0-9+/=]+");
    private static final Pattern BEARER_AUTH_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern PASSWORD_KV_PATTERN = Pattern.compile("(?i)(password|passwd|secret|api[_-]?key|token)\\s*[=:]\\s*[^\\s,;\"']+");

    private PiiMasker() {
    }

    /**
     * Masks an email address: "alice.smith@example.com" -> "a***@example.com".
     */
    public static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String trimmed = email.trim();
        int atIdx = trimmed.indexOf('@');
        if (atIdx <= 0 || atIdx == trimmed.length() - 1) {
            return "***";
        }
        return trimmed.charAt(0) + "***" + trimmed.substring(atIdx);
    }

    /**
     * Redacts emails, Authorization tokens, and credential key-value pairs inside error strings.
     */
    public static String sanitizeErrorText(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        String result = BASIC_AUTH_PATTERN.matcher(rawText).replaceAll("Basic [REDACTED]");
        result = BEARER_AUTH_PATTERN.matcher(result).replaceAll("Bearer [REDACTED]");
        result = PASSWORD_KV_PATTERN.matcher(result).replaceAll("$1=[REDACTED]");

        Matcher emailMatcher = EMAIL_PATTERN.matcher(result);
        StringBuilder sb = new StringBuilder();
        while (emailMatcher.find()) {
            String replacement = emailMatcher.group(1) + "***" + emailMatcher.group(3);
            emailMatcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        emailMatcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Returns true if text still contains an unmasked email address (used by {@link TriageValidator}).
     */
    public static boolean containsUnmaskedEmail(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Matcher m = EMAIL_PATTERN.matcher(text);
        while (m.find()) {
            String localPart = m.group(1) + m.group(2);
            if (!localPart.endsWith("***")) {
                return true;
            }
        }
        return false;
    }
}
