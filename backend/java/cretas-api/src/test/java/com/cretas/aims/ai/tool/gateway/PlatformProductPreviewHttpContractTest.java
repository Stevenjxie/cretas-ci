package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.controller.AiProductCreateController;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.ProductCreateCommandReceiptService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformProductPreviewHttpContractTest {
    @Test
    void platformWriteToolRefusalReturnsForbiddenBeforeResolutionOrConfirmation() throws Exception {
        var mapper = new ObjectMapper();
        var factories = mock(FactoryRepository.class);
        var factory = new Factory();
        factory.setId("FACTORY-A");
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factories.findById("FACTORY-A")).thenReturn(Optional.of(factory));
        var principals = mock(ToolPrincipalPolicy.class);
        when(principals.rehydrate(any())).thenAnswer(call -> Optional.of(
                new ToolPrincipalPolicy.RehydratedPrincipal(call.getArgument(0), Map.of())));
        var registry = mock(ToolRuntimeRegistry.class);
        when(registry.approvedActionType("product_create")).thenReturn(Optional.of(ToolExecutor.ActionType.WRITE));
        var ledger = mock(ToolExecutionLedgerService.class);
        when(ledger.beginAudit(any(), any())).thenReturn("audit-event");
        var tokens = mock(PreviewTokenService.class);
        var gateway = new DefaultToolExecutionGateway(principals, registry, mock(ToolConfirmationLease.class), ledger, mapper);
        var controller = new AiProductCreateController(gateway, new AuthenticatedToolPrincipalFactory(factories),
                tokens, mock(ProductCreateCommandReceiptService.class), mapper);
        var http = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        http.perform(post("/api/mobile/FACTORY-A/ai-product-create/preview")
                        .contentType("application/json").content("{\"productName\":\"Sample product\"}")
                        .requestAttr("factoryId", "FACTORY-A")
                        .requestAttr("userId", 42L)
                        .requestAttr("role", "platform_admin")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, null, "platform_admin")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(DefaultToolExecutionGateway.PLATFORM_WRITE_DENIED_MESSAGE));
        verify(ledger).completeAudit("audit-event", ToolExecutionStatus.DENIED, GatewayResultCode.PLATFORM_WRITE_DENIED);
        verify(registry, never()).resolve(any(), any());
        verifyNoInteractions(tokens);
    }
}
