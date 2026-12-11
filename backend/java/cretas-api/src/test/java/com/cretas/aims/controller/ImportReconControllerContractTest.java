package com.cretas.aims.controller;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.config.aiconfig.ImportReconToleranceConfig;
import com.cretas.aims.service.importrecon.ImportReconStore;
import com.cretas.aims.service.importrecon.ImportReconTolerance;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ImportReconControllerContractTest {
    @Test
    void onlyTheFactoryWithWholeFactoryScopeCanReadTheSummary() {
        var store = mock(ImportReconStore.class);
        var resolver = mock(DataScopeResolver.class);
        var controller = new ImportReconController(store, new BusinessRowScope(resolver, null),
                mock(ImportReconToleranceConfig.class));
        var all = context(DataScope.ALL);
        var self = context(DataScope.SELF);
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 17L, "F_A", "production_manager"));

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            when(resolver.resolve(17L)).thenReturn(self);
            when(resolver.resolveCreatedByChain(self)).thenReturn(List.of(17L));
            assertThatThrownBy(() -> controller.summary("F_A", null, null, null, request))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("全厂");
            assertThatThrownBy(() -> controller.summary("F_B", null, null, null, request))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("不属于该工厂");
            verifyNoInteractions(store);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        var allowed = new MockHttpServletRequest();
        allowed.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, request.getAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(allowed));
        var value = new ImportReconStore.Summary("NOT_CONFIGURED", null, 0, List.of(), ImportReconTolerance.DEFAULT);
        try {
            when(resolver.resolve(17L)).thenReturn(all);
            when(store.summary("F_A", null, null, null)).thenReturn(value);
            assertThat(controller.summary("F_A", null, null, null, allowed).getData().summary()).isEqualTo(value);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void tolerancePutCannotOverwriteUnreadableProductionSettings() {
        var settings = mock(FactorySettingsRepository.class);
        var logs = mock(OperationLogRepository.class);
        var principals = mock(AuthenticatedToolPrincipalFactory.class);
        var policy = mock(ToolPrincipalPolicy.class);
        var controller = new ImportReconController(null, null,
                new ImportReconToleranceConfig(settings, logs, principals, policy, new ObjectMapper()));
        var principal = new ExecutionPrincipal("F_A", "FACTORY", "17", PrincipalType.FACTORY_USER,
                Set.of("factory_super_admin"), Set.of(), Set.of());
        when(principals.create(PrincipalType.FACTORY_USER, "F_A", 17L, "factory_super_admin"))
                .thenReturn(principal);
        when(policy.rehydrate(principal))
                .thenReturn(Optional.of(new ToolPrincipalPolicy.RehydratedPrincipal(principal, Map.of())));
        var row = FactorySettings.builder().factoryId("F_A").productionSettings("{").build();
        row.setId(1);
        row.setVersion(0L);
        when(settings.findByFactoryId("F_A")).thenReturn(Optional.of(row));
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 17L, "F_A", "factory_super_admin"));

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            var body = "{\"mode\":\"PERCENT\",\"value\":\"2\"}";
            assertThatThrownBy(() -> controller.updateTolerance("F_A", body))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
            assertThat(row.getProductionSettings()).isEqualTo("{");
            verify(settings, never()).saveAndFlush(any());
            verifyNoInteractions(logs);

            row.setProductionSettings("{\"defaultBatchSize\":140}");
            assertThat(controller.updateTolerance("F_A", body).getData().value()).isEqualTo("2");
            assertThat(ImportReconTolerance.requestBody(row.getProductionSettings()).path("defaultBatchSize").intValue())
                    .isEqualTo(140);
            verify(settings).saveAndFlush(row);
            verify(logs).saveAndFlush(any());
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static DataScopeContext context(DataScope scope) {
        return DataScopeContext.builder().scope(scope).factoryId("F_A").userId(17L).roleCode("production_manager").build();
    }
}
