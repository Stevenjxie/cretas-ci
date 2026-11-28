package com.cretas.aims.ai.tool.impl.material;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class ReadLookupLiteral {
    private ReadLookupLiteral() {}

    static List<String> validate(Map<String, Object> params, String key, List<String> missing) {
        return validate(params, key, missing, false);
    }

    static List<String> validateIdentifier(Map<String, Object> params, String key, List<String> missing) {
        return validate(params, key, missing, true);
    }

    private static List<String> validate(Map<String, Object> params, String key, List<String> missing,
                                         boolean exactIdentifier) {
        if (!missing.isEmpty()) return missing;
        Object source = params.get("originalUserInput");
        if (source == null) source = params.get("userInput");
        if (source == null) return missing;
        String text = normalize(source.toString());
        String value = normalize(params.get(key).toString());
        if (value.isBlank()) return List.of(key);
        boolean present = exactIdentifier ? containsIdentifier(text, value) : text.contains(value);
        return present ? missing : List.of(key);
    }

    private static boolean containsIdentifier(String text, String value) {
        int at = text.indexOf(value);
        while (at >= 0) {
            int end = at + value.length();
            if ((at == 0 || !identifierChar(text.charAt(at - 1)))
                    && (end == text.length() || !identifierChar(text.charAt(end)))) return true;
            at = text.indexOf(value, at + 1);
        }
        return false;
    }

    private static boolean identifierChar(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_' || c == '.';
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }
}
