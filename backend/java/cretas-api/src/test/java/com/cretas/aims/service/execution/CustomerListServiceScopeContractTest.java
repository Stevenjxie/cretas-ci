package com.cretas.aims.service.execution;

import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerListServiceScopeContractTest {
    @Test
    void emptyAndCustomCustomerScopesNeverBecomeAll() {
        var resolver = mock(DataScopeResolver.class);
        var rowScope = new BusinessRowScope(resolver, mock(org.springframework.jdbc.core.JdbcTemplate.class));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        var context = DataScopeContext.builder().factoryId("F006").userId(42L).roleCode("sales").scope(DataScope.DEPT_AND_BELOW).build();
        when(resolver.resolve(42L)).thenReturn(context);
        when(resolver.resolveCreatedByChain(context)).thenReturn(List.of());
        var own = new Customer(); own.setFactoryId("F006"); own.setCreatedBy(42L);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var owners = rowScope.recordAccessForExecution("F006", 42L, "sales").creatorIds();
            assertThat(owners).isEmpty();
            assertThat(BusinessRowScope.isCustomerVisible("F006", own, owners)).isFalse();
            when(resolver.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).roleCode("sales").scope(DataScope.CUSTOM).build());
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> rowScope.recordAccessForExecution("F006", 42L, "sales"))
                    .isInstanceOf(com.cretas.aims.exception.BusinessException.class);
        }
    }
    @Test
    void customerPageBindsActorBeforeDatabasePagination() {
        var repository = mock(CustomerRepository.class);
        var resolver = mock(DataScopeResolver.class);
        var service = new CustomerServiceImpl(repository, new CustomerMapper(), null);
        ReflectionTestUtils.setField(service, "dataScopeResolver", resolver);
        ReflectionTestUtils.setField(service, "businessRowScope", new BusinessRowScope(resolver, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        when(resolver.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L)
                .roleCode("sales").scope(DataScope.SELF).build());
        var own = new Customer(); own.setId("own"); own.setName("visible-customer");
        var outside = new Customer(); outside.setId("outside"); outside.setName("private-customer");
        when(resolver.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        when(repository.searchByFiltersPagedAndCreatedBy(eq("F006"), isNull(), isNull(), isNull(), isNull(), eq(42L), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(own)));
        when(repository.searchByFiltersPaged(eq("F006"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(own, outside)));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var result = service.getCustomerListInActorScope("F006", PageRequest.of(1, 20));
            assertThat(result.getContent()).extracting("id").containsExactly("own");
            assertThat(result.getTotalElements()).isEqualTo(1L);
        }
    }
}
