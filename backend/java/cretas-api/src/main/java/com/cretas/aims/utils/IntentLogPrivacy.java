package com.cretas.aims.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class IntentLogPrivacy {
    private IntentLogPrivacy() {}

    /** Never pass the raw question to the appender, even as a truncated prefix. */
    public static String intentInputSummary(String input) {
        if (input == null) {
            return "inputHash=null, inputLength=0";
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return "inputHash=" + HexFormat.of().formatHex(hash) + ", inputLength=" + input.length();
        } catch (NoSuchAlgorithmException unavailable) {
            return "inputHash=unavailable, inputLength=" + input.length();
        }
    }
}
