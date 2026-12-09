package com.cretas.aims.service.outsource;

import com.alibaba.excel.annotation.ExcelProperty;
import com.cretas.aims.dto.outsource.OutsourceDtos.OrderSummary;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.utils.ExcelUtil;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class OutsourceOrderExport {
    private static final int PAGE_SIZE = 200;
    private static final int MAX_ROWS = 10_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final OutsourceService service;
    private final ExcelUtil excel;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] export(String factoryId, String supplierId, List<String> statuses, String keyword, boolean maskPrice) {
        Page<OrderSummary> page = service.list(factoryId, supplierId, statuses, keyword, 1, PAGE_SIZE);
        if (page.getTotalElements() > MAX_ROWS) {
            throw new BusinessException(400, "导出最多支持 10000 条，请缩小委外单筛选范围后重试");
        }
        List<ExportRow> rows = new ArrayList<>();
        for (int number = 1; ; number++) {
            page.getContent().stream().map(order -> toRow(order, maskPrice)).forEach(rows::add);
            if (!page.hasNext()) break;
            page = service.list(factoryId, supplierId, statuses, keyword, number + 1, PAGE_SIZE);
        }
        return excel.exportToExcel(rows, ExportRow.class, "委外单");
    }

    private static ExportRow toRow(OrderSummary order, boolean maskPrice) {
        String status = switch (order.status()) {
            case "DRAFT" -> "草稿";
            case "RELEASED" -> "已下达";
            case "CLOSED" -> "已结单";
            case "CANCELLED" -> "已取消";
            default -> order.status();
        };
        return new ExportRow(order.orderNo(), order.supplierName(), status, order.lineCount(),
                order.receivedGoodQuantity(), order.plannedQuantity(), order.outsourceBalance(), maskPrice ? null : order.feeAmount(),
                order.expectedReturnDate() == null ? null : order.expectedReturnDate().toString(),
                order.createdAt() == null ? null : TIME.format(order.createdAt()));
    }

    @Getter
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    public static class ExportRow {
        @ExcelProperty("委外单号") private final String orderNo;
        @ExcelProperty("委外厂") private final String supplier;
        @ExcelProperty("状态") private final String status;
        @ExcelProperty("任务行") private final int lineCount;
        @ExcelProperty("已收合格") private final BigDecimal received;
        @ExcelProperty("计划数量") private final BigDecimal planned;
        @ExcelProperty("委外厂结存") private final BigDecimal balance;
        @ExcelProperty("加工费") private final BigDecimal fee;
        @ExcelProperty("预计回厂") private final String expected;
        @ExcelProperty("创建时间") private final String created;
    }
}
