package com.cretas.aims.service.yield.costview;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Filter;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.regex.Pattern;

@Component
public class CostLaborImportWorkbook {
    static final int MAX_ROWS = 50;
    static final int MAX_FILE_BYTES = 512 * 1024;
    private static final List<String> COLUMNS =
            List.of("planIdentifier", "product", "process", "currentLabor", "replacementLabor");
    private static final String ID_SEPARATOR = " | ";
    private static final Pattern DECIMAL = Pattern.compile("[+-]?[0-9]{1,24}(?:\\.[0-9]{1,24})?");

    record TemplateRow(String planId, String planNumber, String product, String process, BigDecimal current) {}
    record InputRow(int line, String planId, BigDecimal amount, String problem) {}

    byte[] template(String factoryId, Filter filter, Instant dataAsOf, List<TemplateRow> rows) {
        var labels = labels(RequestLocaleContext.currentLanguage());
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var guide = workbook.createSheet(labels.getString("guide"));
            var entries = List.of(
                    List.of(labels.getString("key"), labels.getString("value")),
                    List.of(labels.getString("factory"), factoryId),
                    List.of(labels.getString("startDate"), filter.startDate().toString()),
                    List.of(labels.getString("endDate"), filter.endDate().toString()),
                    List.of(labels.getString("processFilter"), filter.process()),
                    List.of(labels.getString("productFilter"), filter.productId()),
                    List.of(labels.getString("orderFilter"), filter.order()),
                    List.of(labels.getString("dataAsOf"), dataAsOf.toString()),
                    List.of(labels.getString("exportedAt"), Instant.now().toString()),
                    List.of(labels.getString("amountPolicy"), labels.getString("importPolicy")),
                    List.of(labels.getString("replacementLabor"), labels.getString("importInstructions")));
            for (int i = 0; i < entries.size(); i++) {
                var row = guide.createRow(i);
                row.createCell(0).setCellValue(entries.get(i).getFirst());
                row.createCell(1).setCellValue(entries.get(i).getLast());
            }
            guide.setColumnWidth(0, 26 * 256);
            guide.setColumnWidth(1, 100 * 256);
            var wrapped = workbook.createCellStyle();
            wrapped.setWrapText(true);
            for (int i = entries.size() - 2; i < entries.size(); i++) {
                guide.getRow(i).getCell(1).setCellStyle(wrapped);
                guide.getRow(i).setHeightInPoints(34);
            }

            var sheet = workbook.createSheet(labels.getString("importSheet"));
            var header = sheet.createRow(0);
            for (int i = 0; i < COLUMNS.size(); i++) {
                header.createCell(i).setCellValue(labels.getString(COLUMNS.get(i)));
                sheet.setColumnWidth(i, (i == 0 ? 56 : 30) * 256);
            }
            var editable = workbook.createCellStyle();
            editable.setLocked(false);
            editable.setDataFormat(workbook.createDataFormat().getFormat("0.00"));
            for (int i = 0; i < rows.size(); i++) {
                var entry = rows.get(i);
                var row = sheet.createRow(i + 1);
                row.createCell(0).setCellValue(entry.planNumber() + ID_SEPARATOR + entry.planId());
                row.createCell(1).setCellValue(entry.product());
                row.createCell(2).setCellValue(entry.process());
                if (entry.current() != null) row.createCell(3).setCellValue(entry.current().doubleValue());
                row.createCell(4).setCellStyle(editable);
            }
            sheet.createFreezePane(1, 1);
            sheet.protectSheet("");
            workbook.setActiveSheet(1);
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    List<InputRow> read(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES) {
            throw CostLaborImportService.error(400, "fileSize");
        }
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            if (workbook.getNumberOfSheets() != 2) throw CostLaborImportService.error(400, "workbook");
            var sheet = workbook.getSheetAt(1);
            var header = sheet.getRow(0);
            boolean knownHeader = header != null && header.getLastCellNum() == COLUMNS.size()
                    && List.of("zh-CN", "en-US", "it-IT").stream().anyMatch(language -> {
                        var expected = COLUMNS.stream().map(labels(language)::getString).toList();
                        for (int column = 0; column < expected.size(); column++) {
                            if (!expected.get(column).equals(cellText(header.getCell(column)))) return false;
                        }
                        return true;
                    });
            if (!knownHeader) throw CostLaborImportService.error(400, "workbook");
            if (sheet.getLastRowNum() > MAX_ROWS) throw CostLaborImportService.error(400, "tooManyPlans");
            var rows = new ArrayList<InputRow>();
            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                var row = sheet.getRow(i);
                if (row == null) continue;
                var cell = row.getCell(4);
                if (cell == null || cell.getCellType() == CellType.BLANK
                        || (cellText(cell) != null && cellText(cell).isBlank())) continue;
                String identifier = cellText(row.getCell(0));
                int separator = identifier == null ? -1 : identifier.lastIndexOf(ID_SEPARATOR);
                String planId = separator < 0 ? null : identifier.substring(separator + ID_SEPARATOR.length());
                BigDecimal amount = parseAmount(cell);
                String problem = planId == null || planId.isBlank() || planId.length() > 191 ? "planUnavailable"
                        : amount == null || amount.signum() < 0 || amount.scale() > 2
                            || amount.compareTo(new BigDecimal("99999999.99")) > 0 ? "invalidAmount" : null;
                rows.add(new InputRow(i + 1, planId, problem == null ? amount : null, problem));
            }
            return List.copyOf(rows);
        } catch (com.cretas.aims.exception.BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw CostLaborImportService.error(400, "workbook");
        }
    }

    private static BigDecimal parseAmount(XSSFCell cell) {
        if (cell.getCellType() == CellType.NUMERIC && !org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell)) {
            String raw = cell.getRawValue();
            if (raw == null || raw.length() > 64) return null;
            try {
                var value = new BigDecimal(raw).stripTrailingZeros();
                return value.scale() > 2 || (long) value.precision() - value.scale() > 8
                        ? null : value.setScale(2);
            } catch (NumberFormatException | ArithmeticException e) {
                return null;
            }
        }
        String text = cellText(cell);
        return text != null && DECIMAL.matcher(text.strip()).matches() ? new BigDecimal(text.strip()) : null;
    }

    private static String cellText(XSSFCell cell) {
        return cell != null && cell.getCellType() == CellType.STRING ? cell.getStringCellValue() : null;
    }

    private static ResourceBundle labels(String language) {
        return ResourceBundle.getBundle("i18n.cost_labor_workbook", Locale.forLanguageTag(language),
                ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES));
    }
}
