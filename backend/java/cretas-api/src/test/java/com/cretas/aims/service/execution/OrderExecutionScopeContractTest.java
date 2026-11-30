package com.cretas.aims.service.execution;

import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderExecutionScopeContractTest {
    @Test
    void trustedExecutionBindsCustomerActorOwnersBeforePaging() {
        var repository = mock(SalesOrderRepository.class);
        var resolver = mock(DataScopeResolver.class);
        var service = new SalesServiceImpl(repository, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(service, "businessRowScope", new BusinessRowScope(resolver, mock(JdbcTemplate.class)));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        when(resolver.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L)
                .roleCode("sales").scope(DataScope.SELF).build());
        when(resolver.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        when(repository.searchFiltered(eq("F006"), eq(List.of(42L)), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));
        var foreign = new com.cretas.aims.entity.inventory.SalesOrder();
        foreign.setId("other-owner-order"); foreign.setCreatedBy(99L);
        when(repository.searchFiltered(eq("F006"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(foreign)));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var result = service.getSalesOrdersInExecutionScope("F006", null, null, null, 1, 20, 42L, "sales");
            assertThat(result.getTotalElements()).isZero();
            assertThat(result.getContent()).isEmpty();
        }
        verify(repository).searchFiltered(eq("F006"), eq(List.of(42L)), isNull(), isNull(), isNull(), any(Pageable.class));
    }
}
