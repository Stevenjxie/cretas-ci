package com.cretas.aims.service.importrecon;

import com.cretas.aims.dto.smartbi.SheetConfig;
import com.cretas.aims.dto.smartbi.SheetInfo;
import com.cretas.aims.dto.smartbi.SheetUploadResult;
import com.cretas.aims.service.smartbi.ExcelDynamicParserService;
import com.cretas.aims.service.smartbi.SmartBIUploadFlowService.UploadFlowResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;

import static com.cretas.aims.service.importrecon.ImportReconEngine.*;

@Component
@ConditionalOnProperty(name = "smartbi.postgres.enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class ImportReconCapture {
    private static final long MAX_SINGLE_WORKBOOK_BYTES = 8L * 1024 * 1024;
    private static final long MAX_SINGLE_EXPANDED_BYTES = 32L * 1024 * 1024;
    private final ImportReconStore store;
    private final ImportReconRows rows;

    @FunctionalInterface
    public interface FileStream {
        InputStream open() throws java.io.IOException;
    }

    @FunctionalInterface
    public interface Inventory {
        List<SheetInfo> read() throws java.io.IOException;
    }

    public void completed(String factory, String name, FileStream file, Inventory inventory,
                          List<SheetConfig> configs, List<SheetUploadResult> results) {
        try {
            Map<String, Profile> profiles = store.profiles(factory);
            if (profiles.isEmpty()) return;
            List<SheetInfo> allSheets = inventory.read();
            if (allSheets.stream().noneMatch(info -> profiles.containsKey(info.getReconHeaderSignature()))) return;
            List<Sheet> sheets = manifest(allSheets, configs, results);
            if (sheets.stream().allMatch(sheet -> sheet.observed().isEmpty())) return;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream stream = new DigestInputStream(file.open(), digest)) {
                byte[] buffer = new byte[8192];
                while (stream.read(buffer) != -1) {
                    // DigestInputStream updates the fingerprint as bytes are read.
                }
            }
            store.register(factory, new Workbook(HexFormat.of().formatHex(digest.digest()),
                    name == null || name.isBlank() ? "Excel" : name, sheets));
        } catch (Exception ex) {
            log.warn("Could not register import reconciliation for factory {} ({})", factory, ex.getClass().getSimpleName());
            wake(factory);
        }
    }

    public void completedSingle(String factory, MultipartFile file, ExcelDynamicParserService parser,
                                Integer index, Integer headerRow, boolean reshaped, UploadFlowResult result) {
        if (result.getUploadId() == null) return;
        int sheetIndex = index == null ? 0 : index;
        SheetConfig config = SheetConfig.builder().sheetIndex(sheetIndex).headerRow(headerRow).transpose(reshaped).build();
        completed(factory, file.getOriginalFilename(), file::getInputStream, () -> {
            checkSingleSize(file);
            try (InputStream stream = file.getInputStream()) {
                return parser.listSheetsForReconciliation(stream);
            }
        }, List.of(config), List.of(SheetUploadResult.success(sheetIndex, "", result)));
    }

    private static void checkSingleSize(MultipartFile file) throws java.io.IOException {
        if (file.getSize() > MAX_SINGLE_WORKBOOK_BYTES) throw new java.io.IOException("Workbook exceeds inspection limit");
        try (var zip = new java.util.zip.ZipInputStream(file.getInputStream())) {
            long expanded = 0;
            byte[] buffer = new byte[8192];
            while (zip.getNextEntry() != null) {
                int count;
                while ((count = zip.read(buffer)) != -1) {
                    expanded += count;
                    if (expanded > MAX_SINGLE_EXPANDED_BYTES) {
                        throw new java.io.IOException("Workbook exceeds expanded inspection limit");
                    }
                }
            }
        }
    }

    public void wake(String factory) {
        try {
            if (store.configured(factory)) store.queue(factory);
        } catch (RuntimeException ex) {
            log.warn("Could not enqueue import reconciliation for factory {} ({})", factory, ex.getClass().getSimpleName());
        }
    }

    static List<Sheet> manifest(List<SheetInfo> inventory, List<SheetConfig> configs, List<SheetUploadResult> results) {
        Map<Integer, List<SheetConfig>> byConfig = configs.stream().filter(c -> c.getSheetIndex() != null)
                .collect(Collectors.groupingBy(SheetConfig::getSheetIndex));
        Map<Integer, List<SheetUploadResult>> byResult = results.stream().filter(r -> r.getSheetIndex() != null)
                .collect(Collectors.groupingBy(SheetUploadResult::getSheetIndex));
        return inventory.stream().filter(info -> !Boolean.TRUE.equals(info.getEmpty()) || date(info.getName()) != null).map(info -> {
            List<SheetConfig> choices = byConfig.getOrDefault(info.getIndex(), List.of());
            List<SheetUploadResult> attempts = byResult.getOrDefault(info.getIndex(), List.of());
            SheetUploadResult result = attempts.size() == 1 ? attempts.getFirst() : null;
            List<Long> observed = attempts.stream().map(SheetUploadResult::getUploadId).filter(Objects::nonNull).distinct().toList();
            boolean unmodified = choices.size() == 1 && !Boolean.TRUE.equals(choices.getFirst().getTranspose())
                    && Integer.valueOf(1).equals(choices.getFirst().getHeaderRowCount());
            int rows = info.getRowCount() == null ? -1 : info.getRowCount() - 1;
            List<Long> readings = unmodified && result != null && result.getFlowResult() != null
                    && result.getFlowResult().isReconFullSheet() ? observed : List.of();
            return new Sheet(info.getName(), Objects.toString(info.getReconHeaderSignature(), ""), rows, readings, observed);
        }).toList();
    }

    public boolean configured(String factory) {
        try {
            return store.configured(factory);
        } catch (RuntimeException ex) {
            log.warn("Could not read import reconciliation configuration ({})", ex.getClass().getSimpleName());
            return false;
        }
    }

    public void changed(String factory, long uploadId) {
        try {
            store.changed(factory, uploadId);
        } catch (RuntimeException ex) {
            log.warn("Could not refresh import reconciliation for factory {} ({})", factory, ex.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelayString = "${cretas.import-recon.poll-ms:10000}")
    void poll() {
        store.poll(rows);
    }
}
