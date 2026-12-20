package com.harsh.hospitalmanagement.security;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Utility for validating and sanitizing internal redirection paths.
 * Enforces strict validation against open redirects, protocol-relative URLs,
 * scheme-based bypasses, path traversal, control character injection, and host confusion.
 */
public final class RedirectValidationUtils {

    private static final Pattern SCHEME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");
    private static final Pattern ENCODED_CTRL_PATTERN = Pattern.compile("(?i)%(?:0[0-9a-f]|1[0-9a-f]|7f)");
    private static final Pattern INVALID_PERCENT_ESCAPE = Pattern.compile("%(?![0-9a-fA-F]{2})");
    private static final String PATIENT_PREFIX = "/patient";

    private RedirectValidationUtils() {
    }

    /**
     * Strictly validates that a redirect target is a safe internal patient path.
     * Rejects external schemes, protocol-relative slashes, backslashes (and %5c),
     * double slashes, directory traversal (and %2e), control characters (raw and encoded),
     * and host confusion.
     *
     * @param target candidate redirect target
     * @return true if valid safe internal patient route, false otherwise
     */
    public static boolean isValidPatientRedirect(String target) {
        if (target == null || target.isBlank()) {
            return false;
        }

        // 1. Reject raw control characters, non-ASCII Unicode whitespace, U+FEFF, and U+FFFD on original un-trimmed input
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == 0xFEFF || c == 0xFFFD ||
                    (Character.isWhitespace(c) && c > 0x7F) || (Character.isSpaceChar(c) && c > 0x7F)) {
                return false;
            }
        }

        String trimmed = target.strip();

        // Reject invalid, incomplete, or non-ASCII percent-encodings (e.g. %2, %, %G0, %\uFF11\uFF12)
        if (INVALID_PERCENT_ESCAPE.matcher(trimmed).find()) {
            return false;
        }

        // 2. Reject percent-encoded control characters (%00-%1F, %7F, including %0d/%0a CRLF)
        if (ENCODED_CTRL_PATTERN.matcher(trimmed).find()) {
            return false;
        }

        // 3. Reject protocol-relative URLs (e.g. //evil.example)
        if (trimmed.startsWith("//")) {
            return false;
        }

        // 4. Reject backslashes or percent-encoded backslashes (%5c / %5C)
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (trimmed.contains("\\") || lower.contains("%5c")) {
            return false;
        }

        // 5. Reject parent-directory traversal and percent-encoded dots (even if whitespace stripped)
        String cleaned = lower.replaceAll("[\\t\\r\\n]", "");
        if (cleaned.contains("..") || cleaned.contains("%2e")) {
            return false;
        }

        // 6. Reject absolute URLs with schemes (http:, https:, javascript:, data:, etc.)
        if (SCHEME_PATTERN.matcher(trimmed).find()) {
            return false;
        }

        // 7. Must begin with "/patient"
        if (!trimmed.startsWith(PATIENT_PREFIX)) {
            return false;
        }

        // 8. Reject double slashes anywhere in the path (e.g. /patient//evil.com)
        if (trimmed.contains("//")) {
            return false;
        }

        // 9. Character immediately following "/patient" must be end-of-string, '?', or '/'
        // Rejects host confusion such as "/patient.evil.com", "/patients", "/patient-portal"
        if (trimmed.length() > PATIENT_PREFIX.length()) {
            char charAfter = trimmed.charAt(PATIENT_PREFIX.length());
            if (charAfter != '?' && charAfter != '/') {
                return false;
            }
        }

        // 10. Perform URL decoding and re-validate decoded string against injection/traversal and double encoding
        try {
            String decoded = URLDecoder.decode(trimmed, StandardCharsets.UTF_8);

            // Reject malformed UTF-8 replacement characters, U+FFFD, or U+FEFF
            if (decoded.contains("\uFFFD") || decoded.contains("\uFEFF")) {
                return false;
            }

            // Reject decoded control characters, Unicode whitespace, U+FEFF, and U+FFFD
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c <= 0x1F || c == 0x7F || c == 0xFEFF || c == 0xFFFD ||
                        (Character.isWhitespace(c) && c > 0x7F) || (Character.isSpaceChar(c) && c > 0x7F)) {
                    return false;
                }
            }

            // Reject decoded backslashes or double slashes
            if (decoded.contains("\\") || decoded.startsWith("//") || decoded.contains("//")) {
                return false;
            }

            // Reject decoded directory traversal
            String decodedLower = decoded.toLowerCase(Locale.ROOT);
            String decodedCleaned = decodedLower.replaceAll("[\\t\\r\\n]", "");
            if (decodedCleaned.contains("..")) {
                return false;
            }

            // Reject residual encoded controls, encoded dots (%2e), encoded backslashes (%5c), encoded slashes (%2f)
            if (ENCODED_CTRL_PATTERN.matcher(decoded).find() ||
                    decodedLower.contains("%2e") ||
                    decodedLower.contains("%5c") ||
                    decodedLower.contains("%2f")) {
                return false;
            }

            // Reject decoded schemes
            if (SCHEME_PATTERN.matcher(decoded).find()) {
                return false;
            }

            // Decoded path must also start with "/patient"
            if (!decoded.startsWith(PATIENT_PREFIX)) {
                return false;
            }
            if (decoded.length() > PATIENT_PREFIX.length()) {
                char charAfterDecoded = decoded.charAt(PATIENT_PREFIX.length());
                if (charAfterDecoded != '?' && charAfterDecoded != '/') {
                    return false;
                }
            }

            // If decoded still contains '%', check for nested double-decoding attacks
            if (decoded.contains("%")) {
                if (INVALID_PERCENT_ESCAPE.matcher(decoded).find()) {
                    return false;
                }
                try {
                    String doubleDecoded = URLDecoder.decode(decoded, StandardCharsets.UTF_8);
                    if (doubleDecoded.contains("\uFFFD") || doubleDecoded.contains("\uFEFF")) {
                        return false;
                    }
                    if (doubleDecoded.contains("%") && INVALID_PERCENT_ESCAPE.matcher(doubleDecoded).find()) {
                        return false;
                    }
                    if (!doubleDecoded.equals(decoded)) {
                        for (int i = 0; i < doubleDecoded.length(); i++) {
                            char c = doubleDecoded.charAt(i);
                            if (c <= 0x1F || c == 0x7F || c == 0xFEFF || c == 0xFFFD ||
                                    (Character.isWhitespace(c) && c > 0x7F) || (Character.isSpaceChar(c) && c > 0x7F)) {
                                return false;
                            }
                        }
                        if (doubleDecoded.contains("\\") || doubleDecoded.contains("//") ||
                                doubleDecoded.toLowerCase(Locale.ROOT).replaceAll("[\\t\\r\\n]", "").contains("..") ||
                                SCHEME_PATTERN.matcher(doubleDecoded).find() ||
                                !doubleDecoded.startsWith(PATIENT_PREFIX)) {
                            return false;
                        }
                    }
                } catch (IllegalArgumentException ex) {
                    return false;
                }
            }
        } catch (IllegalArgumentException ex) {
            // Malformed percent-encoding
            return false;
        }

        return true;
    }

    /**
     * Sanitizes a candidate patient redirect string.
     *
     * @param target candidate redirect target
     * @return trimmed safe redirect path if valid, null otherwise
     */
    public static String sanitizePatientRedirect(String target) {
        if (isValidPatientRedirect(target)) {
            return target.trim();
        }
        return null;
    }
}
