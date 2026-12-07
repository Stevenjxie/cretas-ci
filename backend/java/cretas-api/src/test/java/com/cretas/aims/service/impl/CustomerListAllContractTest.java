package com.cretas.aims.service.impl;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CustomerListAllContractTest {
    private final ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();

    private String format(List<Map<String, Object>> customers, String totalKey, int total) {
        return formatter.format(IntentExecuteResponse.builder().intentCode("CUSTOMER_QUERY")
                .intentCategory("CRM").status("SUCCESS").message("查询成功")
                .resultData(Map.of("content", customers, totalKey, total)).build());
    }

    private List<Map<String, Object>> customers(int count) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= count; i++) rows.add(Map.of("name", "叮咚客户" + i));
        return rows;
    }

    @Test
    void listsEveryReturnedCustomer() {
        String text = format(customers(7), "totalElements", 7);
        for (int i = 1; i <= 7; i++) assertThat(text).contains(i + ". 叮咚客户" + i + "\n");
        assertThat(text).doesNotContain("另有");
    }

    @Test
    void reportsCustomersOutsideTheReturnedPage() {
        String text = format(customers(5), "total", 7);
        for (int i = 1; i <= 5; i++) assertThat(text).contains(i + ". 叮咚客户" + i + "\n");
        assertThat(text).contains("另有 2 位未列出，请加条件缩小或到客户管理页查看");
    }

    @Test
    void omitsBlankContactAndPhone() {
        Map<String, Object> nulls = new HashMap<>();
        nulls.put("name", "空值"); nulls.put("contactPerson", null); nulls.put("phone", null);
        String text = format(List.of(nulls, Map.of("name", "空串", "contactPerson", "", "phone", ""),
                Map.of("name", "空格", "contactPerson", "  ", "phone", "  ")), "total", 3);
        assertThat(text).doesNotContain("联系人：").doesNotContain(" | ");
    }

    @Test
    void reportsAnEmptyPageWithRemainingCustomers() {
        assertThat(format(List.of(), "totalElements", 7)).contains("另有 7 位未列出");
    }
}
