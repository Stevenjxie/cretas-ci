package com.cretas.aims.service.impl;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ResultFormatterListAllContractTest {
    private final ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();

    private String format(String category, String intent, Map<String, Object> data) {
        return formatter.format(IntentExecuteResponse.builder().intentCategory(category).intentCode(intent)
                .status("SUCCESS").message("查询成功").resultData(data).build());
    }

    private List<Map<String, Object>> rows(String key) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= 7; i++) rows.add(Map.of(key, "条目" + i));
        return rows;
    }

    private void all(String category, String intent, String key, String field) {
        String text = format(category, intent, Map.of("content", rows(key), "totalElements", 7, "total", 7));
        for (int i = 1; i <= 7; i++) assertThat(text).contains(field + i);
        assertThat(text).doesNotContain("另有");
    }

    private void remaining(String category, String intent, String key, String totalKey) {
        String text = format(category, intent, Map.of("content", rows(key), totalKey, 9));
        assertThat(text).contains("另有 2 ").contains("未列出");
    }

    @Test void qualityAll() { all("QUALITY", "QUALITY_CHECK_QUERY", "qualityGrade", "条目"); }
    @Test void qualityRemaining() { remaining("QUALITY", "QUALITY_CHECK_QUERY", "qualityGrade", "totalElements"); }
    @Test void productionAll() { all("REPORT", "PRODUCTION_STATUS_QUERY", "productName", "条目"); }
    @Test void productionRemaining() { remaining("REPORT", "PRODUCTION_STATUS_QUERY", "productName", "totalElements"); }
    @Test void workerAll() { all("HR", "WORKER_QUERY", "name", "条目"); }
    @Test void workerRemaining() { remaining("HR", "WORKER_QUERY", "name", "totalElements"); }
    @Test void supplierAll() { all("CRM", "SUPPLIER_LIST", "name", "条目"); }
    @Test void supplierRemaining() { remaining("CRM", "SUPPLIER_LIST", "name", "total"); }
    @Test void alertAll() { all("ALERT", "ALERT_LIST", "message", "条目"); }
    @Test void alertRemaining() { remaining("ALERT", "ALERT_LIST", "message", "total"); }

    @Test void emptyPagesWithTotalsReportRemaining() {
        assertThat(format("QUALITY", "QUALITY_CHECK_QUERY", Map.of("content", List.of(), "totalElements", 2))).contains("另有 2 条未列出");
        assertThat(format("REPORT", "PRODUCTION_STATUS_QUERY", Map.of("content", List.of(), "totalElements", 2))).contains("另有 2 条未列出");
        assertThat(format("HR", "WORKER_QUERY", Map.of("content", List.of(), "total", 2))).contains("另有 2 位未列出");
        assertThat(format("CRM", "SUPPLIER_LIST", Map.of("content", List.of(), "total", 2))).contains("另有 2 个未列出");
        assertThat(format("ALERT", "ALERT_LIST", Map.of("activeAlerts", List.of(), "totalActive", 2))).contains("另有 2 条未列出");
    }

    @Test void customerSearchWithoutKeywordDoesNotInventOne() {
        assertThat(format("CRM", "CUSTOMER_SEARCH", Map.of("customers", List.of())))
                .contains("没有找到匹配的客户").doesNotContain("请先在客户管理中添加客户信息");
    }

    @Test void customerKeywordNoMatch() {
        String text = format("CRM", "CUSTOMER_SEARCH", Map.of("customers", List.of(), "count", 0, "keyword", "叮咚"));
        assertThat(text).contains("没有找到", "叮咚", "匹配").doesNotContain("请先在客户管理中添加客户信息");
    }

    @Test void customerUnfilteredEmpty() {
        assertThat(format("CRM", "CUSTOMER_LIST", Map.of("content", List.of(), "totalElements", 0)))
                .contains("请先在客户管理中添加客户信息");
    }
}
