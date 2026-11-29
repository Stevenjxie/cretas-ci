package com.cretas.aims.service.factorydata;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.regex.Pattern;

/**
 * Stable, non-secret replacement values used in exported packages.
 *
 * <p>A single constant replacement is not safe for a unique credential column:
 * two source rows would become the same value and the package could not be
 * restored.  The ordinal is assigned while reading the source snapshot and
 * contains no part of the original credential.</p>
 */
public final class FactoryDataRedaction {

    private FactoryDataRedaction() {}

    /** Lowercase SHA-256 hex shape; the hex-64 marker must satisfy it. */
    public static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    /**
     * The only CHECK shape a redacted column may carry, as rendered by
     * {@code pg_get_constraintdef} for {@code col IS NULL OR col ~ '^[0-9a-f]{64}$'} on a varchar column.
     * Anything else (other width, extra condition, NOT VALID, quoted or another column) does not match.
     */
    private static final String HEX64_CHECK_TEMPLATE =
            "CHECK (((%1$s IS NULL) OR ((%1$s)::text ~ '^[0-9a-f]{64}$'::text)))";
    private static final Pattern PLAIN_IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]*");

    public static byte[] newKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    /**
     * Single decision shared by the export preflight and every writer: a sensitive column whose CHECK is
     * exactly the hex-64 shape on a varchar(&gt;=64) column is exported with the {@link #hex64Value} marker.
     * The preflight records the accepted columns in the snapshot; writers only consume that record.
     */
    public static boolean isHex64DigestCheck(String column, String definition, String dataType, Object maxLength) {
        if (column == null || definition == null || !PLAIN_IDENTIFIER.matcher(column).matches()) return false;
        if (!"character varying".equalsIgnoreCase(String.valueOf(dataType))) return false;
        if (!(maxLength instanceof Number width) || width.longValue() < 64) return false;
        return definition.equals(HEX64_CHECK_TEMPLATE.formatted(column));
    }

    /** Stable package-scoped HMAC marker; the source value is never included in the marker. */
    public static String value(String table, String column, String original, byte[] key, int maxLength) {
        if (original == null) return null;
        String marker = "r" + java.util.HexFormat.of().formatHex(hmac(table, column, original, key), 0, 16);
        if (maxLength <= 0 || marker.length() <= maxLength) return marker;
        throw new IllegalStateException("凭证脱敏占位符无法适配源列长度: " + table + "." + column);
    }

    /** Writer entry point; {@code hex64} comes only from the preflight's {@link #isHex64DigestCheck} record. */
    public static String value(String table, String column, String original, byte[] key, int maxLength,
                               boolean hex64) {
        return hex64 ? hex64Value(table, column, original, key, maxLength)
                : value(table, column, original, key, maxLength);
    }

    /**
     * Full lowercase HMAC-SHA256 hex under the package key, so a column guarded by the hex-64 CHECK still
     * restores. It is never the source digest: a restored package's push token will not authenticate and
     * must be reissued by the platform. That is intended.
     */
    public static String hex64Value(String table, String column, String original, byte[] key, int maxLength) {
        if (original == null) return null;
        String marker = java.util.HexFormat.of().formatHex(hmac(table, column, original, key));
        if ((maxLength > 0 && maxLength < 64) || !HEX64.matcher(marker).matches()) {
            throw new IllegalStateException("凭证脱敏占位符无法满足 hex-64 CHECK: " + table + "." + column);
        }
        return marker;
    }

    private static byte[] hmac(String table, String column, String original, byte[] key) {
        if (key == null || key.length < 16) throw new IllegalArgumentException("脱敏映射 key 不足");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(original.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("生成脱敏映射失败: " + table + "." + column, e);
        }
    }
}
