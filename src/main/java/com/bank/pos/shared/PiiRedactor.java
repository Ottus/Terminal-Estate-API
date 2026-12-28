package com.bank.pos.shared;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pre-persistence PAN/Track2/CVV/PIN/BVN/NIN redactor and CRLF log sanitizer.
 * Run before writing payloads to PostgreSQL or emitting any log line.
 */
public final class PiiRedactor {

    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern TRACK2_PATTERN = Pattern.compile(";\\d{12,19}=\\d{4}[^?\\s]*\\??");
    private static final Pattern CARD_CANDIDATE_PATTERN = Pattern.compile("(?<!\\d)(\\d[\\d -]{11,22}\\d)(?!\\d)");
    private static final Pattern PIN_CVV_KV_PATTERN =
            Pattern.compile("(?i)\\b(cvv2?|cvc|pin|pinblock|track2|bvn|nin)\\s*[:=]\\s*['\"]?[^\\s,;'\"]+['\"]?");
    private static final Pattern ELEVEN_DIGIT_PATTERN = Pattern.compile("(?<!\\d)(\\d{11})(?!\\d)");

    private PiiRedactor() {
    }

    public static String redactText(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String step1 = TRACK2_PATTERN.matcher(input).replaceAll("[REDACTED_TRACK2]");
        String step2 = PIN_CVV_KV_PATTERN.matcher(step1).replaceAll("$1=[REDACTED]");
        String step3 = redactLuhnCandidates(step2);
        return ELEVEN_DIGIT_PATTERN.matcher(step3).replaceAll("[REDACTED_ID]");
    }

    public static String maskCardLast4(String rawPanOrMasked) {
        if (rawPanOrMasked == null || rawPanOrMasked.isBlank()) {
            return null;
        }
        String digits = rawPanOrMasked.replaceAll("\\D", "");
        if (digits.length() < 4) {
            return "****";
        }
        return "****" + digits.substring(digits.length() - 4);
    }

    /**
     * Produces a keyed, domain-separated HMAC-SHA256 correlation token so disputes can trace
     * transactions across days without storing raw PANs (or vulnerable unsalted hashes).
     */
    public static String computeTxHmacToken(String masterSecret, String rawIdentifier) {
        if (rawIdentifier == null || rawIdentifier.isBlank()) {
            return null;
        }
        try {
            Mac kdf = Mac.getInstance("HmacSHA256");
            kdf.init(new SecretKeySpec(masterSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] subkey = kdf.doFinal("pos-tx-correlation-v1".getBytes(StandardCharsets.UTF_8));

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(subkey, "HmacSHA256"));
            return HEX.formatHex(mac.doFinal(rawIdentifier.trim().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    public static String sanitizeLog(String value) {
        if (value == null) {
            return "";
        }
        String redacted = redactText(value);
        StringBuilder sb = new StringBuilder(redacted.length());
        for (int i = 0; i < redacted.length(); i++) {
            char ch = redacted.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\t' || Character.isISOControl(ch)) {
                sb.append(' ');
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String redactLuhnCandidates(String input) {
        Matcher matcher = CARD_CANDIDATE_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        while (matcher.find()) {
            String candidate = matcher.group(1);
            String digits = candidate.replaceAll("\\D", "");
            if (digits.length() >= 13 && digits.length() <= 19 && passesLuhn(digits)) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement("****" + digits.substring(digits.length() - 4)));
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(candidate));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (alternate) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            alternate = !alternate;
        }
        return sum % 10 == 0;
    }
}
