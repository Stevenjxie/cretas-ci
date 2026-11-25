package com.cretas.aims.util;

import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** Keeps the file reference separate from the temporary credentials used to read it. */
public final class SopDocumentLink {
    private static final Pattern INVALID_PERCENT_ESCAPE = Pattern.compile("%(?![0-9a-fA-F]{2})");

    private SopDocumentLink() {
    }

    public static String storageReference(String url) {
        int queryAt = url.indexOf('?');
        String reference = queryAt < 0 ? url : url.substring(0, queryAt);
        String text = reference;
        for (int depth = 0; depth < 3 && text.indexOf('%') >= 0; depth++) {
            String decoded = decodePercentEscapes(text);
            if (decoded.equals(text)) return reference;
            queryAt = decoded.indexOf('?');
            // A percent-encoded URL is not a read target. Inspect a decoded copy only.
            if (queryAt >= 0 && (!isHttpUrl(url) && isHttpUrl(decoded)
                    || hasSigningParameter(decoded.substring(queryAt + 1)))) {
                return null;
            }
            text = decoded;
        }
        return text.indexOf('%') >= 0 && !decodePercentEscapes(text).equals(text) ? null : reference;
    }

    public static String decodePercentEscapes(String text) {
        return UriUtils.decode(INVALID_PERCENT_ESCAPE.matcher(text).replaceAll("%25"), StandardCharsets.UTF_8);
    }

    public static boolean isSigningParameter(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("signature") || lower.equals("ossaccesskeyid") || lower.equals("security-token")
                || lower.endsWith("-signature") || lower.endsWith("-credential") || lower.endsWith("-security-token");
    }

    private static boolean hasSigningParameter(String query) {
        for (String pair : query.split("&")) {
            int equalsAt = pair.indexOf('=');
            if (equalsAt > 0 && isSigningParameter(pair.substring(0, equalsAt))) return true;
        }
        return false;
    }

    private static boolean isHttpUrl(String url) {
        return url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7);
    }
}
