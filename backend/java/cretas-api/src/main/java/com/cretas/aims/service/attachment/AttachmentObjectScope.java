package com.cretas.aims.service.attachment;

import com.cretas.aims.entity.Attachment.EntityType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/** The upload grant determines which reader can later use the stored object. */
public record AttachmentObjectScope(Long ownerId, EntityType entityType, String entityId, Purpose purpose) {
    public enum Purpose {
        DISPOSAL("disposal"), WASTAGE("wastage");

        private final String directory;

        Purpose(String directory) {
            this.directory = directory;
        }

        public String directory() {
            return "attachments/proof/" + directory;
        }
    }

    public String directory() {
        if (purpose != null) return purpose.directory() + "/uploader/" + ownerId;
        if (entityType == null || entityId == null || entityId.isBlank()) return ownerDirectory(ownerId);
        return recordDirectory(entityType, entityId);
    }

    public static String ownerDirectory(Long ownerId) {
        return "attachments/uploader/" + ownerId;
    }

    public static String uploadedFileDirectory(String category, Long ownerId) {
        if (ownerId == null) throw new BusinessException(401, ErrorMessages.text("auth.signIn"));
        return category + "/uploader/" + ownerId;
    }

    public static void requireYieldEvidenceOwner(String factoryId, Long ownerId,
                                                 java.util.List<String> stored, java.util.List<String> previous) {
        if (stored == null) return;
        for (String value : stored) {
            if (value == null || (previous != null && previous.contains(value))) continue;
            String path = readPath(value);
            if (path == null) continue;
            for (String kind : java.util.List.of("images", "videos")) {
                String marker = "/" + kind + "/yield-evidence/uploader/";
                if (!path.contains(marker)) continue;
                if (ownerId == null || !path.startsWith("/" + factoryId + marker + ownerId + "/")
                        || hasSuffix(value)) throw bindingDenied();
            }
        }
    }

    public static void requireUploadedFileOwner(String factoryId, String category, Long ownerId, String stored) {
        if (stored == null || stored.isBlank()) return;
        String path = readPath(stored);
        if (path == null) return;
        for (String kind : java.util.List.of("files", "images")) {
            String marker = "/" + kind + "/" + category + "/";
            if (!path.contains(marker)) continue;
            String expected = "/" + factoryId + marker + "uploader/" + ownerId + "/";
            if (ownerId == null || !path.startsWith(expected) || hasSuffix(stored)) throw bindingDenied();
        }
    }

    /** The dated attachment directory is readable on existing records only. */
    public static void requireProofOwner(String factoryId, Purpose purpose, Long ownerId, String stored) {
        if (stored == null || stored.isBlank()) return;
        String path = readPath(stored);
        if (path == null) return;
        String lowerPath = path.toLowerCase(Locale.ROOT);
        int directoryStart = lowerPath.indexOf('/', 1);
        boolean attachmentKey = directoryStart >= 0 && lowerPath.startsWith("/attachments/", directoryStart);
        if (!attachmentKey && !lowerPath.contains("/attachments/proof/")) return;

        // Use the exact tenant and uploader prefix. OSS object keys are case sensitive.
        String expected = "/" + factoryId + "/" + purpose.directory() + "/uploader/" + ownerId + "/";
        if (ownerId == null || !path.startsWith(expected) || hasSuffix(stored)
                || path.indexOf('\\') >= 0 || path.chars().anyMatch(Character::isISOControl)
                || java.util.Arrays.stream(path.substring(expected.length()).split("/", -1))
                        .anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
            throw new BusinessException(403, ErrorMessages.text("oss.proofUploadRequired"))
                    .withCode("OSS_BINDING_DENIED");
        }
    }

    private static String readPath(String stored) {
        try {
            String path = URI.create(stored.trim()).getPath();
            return path == null || path.startsWith("/") ? path : "/" + path;
        } catch (IllegalArgumentException invalid) {
            // The OSS reader also accepts older unescaped filenames, so compare their raw path.
            int scheme = stored.indexOf("://");
            if (scheme < 0) return stored.startsWith("/") ? stored : "/" + stored;
            int start = stored.indexOf('/', scheme + 3);
            return start < 0 ? null : stored.substring(start);
        }
    }

    private static boolean hasSuffix(String stored) {
        return stored.indexOf('?') >= 0 || stored.indexOf('#') >= 0;
    }

    public static BusinessException bindingDenied() {
        return new BusinessException(403, ErrorMessages.text("oss.bindingDenied")).withCode("OSS_BINDING_DENIED");
    }

    public static String recordDirectory(EntityType type, String entityId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(entityId.getBytes(StandardCharsets.UTF_8));
            return "attachments/record/" + type.name() + "/" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", failure);
        }
    }
}
