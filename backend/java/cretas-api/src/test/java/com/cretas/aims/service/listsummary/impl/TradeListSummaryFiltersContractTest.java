package com.cretas.aims.service.listsummary.impl;

import com.cretas.aims.dto.listsummary.ListSummaryRequest;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.MaterialBatchService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TradeListSummaryFiltersContractTest {

    @ParameterizedTest
    @CsvSource({"salesOrder,sales_orders,customers,customer_id", "purchaseOrder,purchase_orders,suppliers,supplier_id"})
    void orderSummaryBindsTheListFiltersAlongsideTenantAndCreatorScope(
            String entity, String table, String partyTable, String partyId) {
        EntityManager em = mock(EntityManager.class);
        Query query = mock(Query.class);
        DataScopeResolver resolver = mock(DataScopeResolver.class);
        ListSummaryServiceImpl service = new ListSummaryServiceImpl(mock(MaterialBatchService.class), resolver);
        ReflectionTestUtils.setField(service, "em", em);
        when(em.createNativeQuery(anyString())).thenReturn(query);
        when(query.getSingleResult()).thenReturn(new Object[]{0L, BigDecimal.ZERO});
        DataScopeContext scope = DataScopeContext.builder().factoryId("F006").userId(8L)
                .scope(DataScope.SELF).column("created_by").build();
        when(resolver.resolveCreatedByChain(scope)).thenReturn(List.of(8L));
        LocalDate start = LocalDate.of(2026, 11, 1);
        LocalDate end = LocalDate.of(2026, 11, 24);

        DataScopeContext.push(scope);
        try {
            var result = service.computeSummary("F006", entity,
                    new ListSummaryRequest(Map.of("status", "DRAFT", "keyword", " A%_\\ "), null, start, end));
            assertThat(result.getStats().getFirst().getValue()).isEqualTo(0L);
            assertThat(result.getStats().get(1).getCanViewPrice()).isTrue();
        } finally {
            DataScopeContext.pop();
        }

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(em).createNativeQuery(sql.capture());
        assertThat(sql.getValue()).contains("FROM " + table, "o.factory_id = :fid",
                "created_by IN (:createdByIds)", "UPPER(status)", "o.order_date >= :dateFrom", "o.order_date <= :dateTo",
                "FROM " + partyTable + " party WHERE party.id = o." + partyId, "party.factory_id = :fid",
                "LOWER(:keyword)", "ESCAPE").doesNotContain("A%_");
        verify(query).setParameter("fid", "F006");
        verify(query).setParameter("createdByIds", List.of(8L));
        verify(query).setParameter("status", "DRAFT");
        verify(query).setParameter("dateFrom", start);
        verify(query).setParameter("dateTo", end);
        verify(query).setParameter("keyword", "%A\\%\\_\\\\%");
    }
}
