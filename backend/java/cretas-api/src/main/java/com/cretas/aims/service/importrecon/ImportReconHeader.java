package com.cretas.aims.service.importrecon;

import com.cretas.aims.dto.smartbi.ExcelParseResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

public final class ImportReconHeader {
    private ImportReconHeader() {}

    public static String signature(List<String> headers) {
        if (headers == null || headers.isEmpty()) return null;
        int end = headers.size();
        while (end > 0 && Objects.toString(headers.get(end - 1), "").isBlank()) end--;
        if (end == 0 || end > 256) return null;
        String value = headers.subList(0, end).stream().map(header -> URLEncoder.encode(Objects.toString(header, "").strip(),
                StandardCharsets.UTF_8)).collect(Collectors.joining("|"));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    public static boolean firstRowShape(ExcelParseResponse response) {
        if (!"row".equalsIgnoreCase(response.getDirection())) return false;
        var structure = response.getStructureInfo();
        return structure != null && Integer.valueOf(1).equals(structure.getHeaderRows())
                && Integer.valueOf(1).equals(structure.getDataStartRow());
    }
}
