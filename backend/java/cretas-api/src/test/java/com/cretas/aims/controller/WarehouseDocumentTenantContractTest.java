package com.cretas.aims.controller;

import com.cretas.aims.controller.inventory.WarehouseDocumentController;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery.DocumentPage;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery.DocumentRow;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WarehouseDocumentTenantContractTest {
    private final WarehouseDocumentQuery query = mock(WarehouseDocumentQuery.class);
    private final FactoryWarehouseRepository warehouses = mock(FactoryWarehouseRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PriceVisibility prices = mock(PriceVisibility.class);
    private final AuthenticatedActor actor = new AuthenticatedActor(
            AuthenticatedActorType.FACTORY_USER, 47L, "F1", "warehouse_manager");
    private final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new WarehouseDocumentController(query, warehouses, users, prices))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void foreignPathQueryAndWarehouseAreRejectedBeforeReadingDocuments() throws Exception {
        mvc.perform(get("/api/mobile/F2/inventory/documents").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/F1/inventory/documents").param("targetFactoryId", "F2")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/F1/inventory/documents").param("warehouseId", "foreign-warehouse")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isNotFound());
        verify(warehouses).findByIdAndFactoryIdAndDeletedAtIsNull("foreign-warehouse", "F1");
        verifyNoInteractions(query);
    }

    @Test
    void sameFactoryPriceGrantControlsFinancialProjection() throws Exception {
        User user = new User();
        user.setIsActive(true);
        user.setRoleCode("warehouse_manager");
        when(users.findByIdAndFactoryId(47L, "F1")).thenReturn(Optional.of(user));
        for (boolean granted : new boolean[] {false, true}) {
            when(prices.canView(user, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).thenReturn(granted);
            when(prices.canView(user, PriceSensitive.PURCHASE)).thenReturn(granted);
            var row = new DocumentRow("PR-1", "PURCHASE_RECEIPT", "IN", "Main", "CONFIRMED",
                    LocalDate.of(2026, 12, 11), BigDecimal.ONE, "kg", granted ? BigDecimal.TEN : null);
            when(query.documents("F1", null, null, null, 0, 50, granted, granted))
                    .thenReturn(new DocumentPage(List.of(row), false, granted));
            var call = mvc.perform(get("/api/mobile/F1/inventory/documents")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.showAmount").value(granted))
                    .andExpect(jsonPath("$.data.rows[0].documentNumber").value("PR-1"));
            if (granted) call.andExpect(jsonPath("$.data.rows[0].amount").value(10));
            else call.andExpect(jsonPath("$.data.rows[0].amount").doesNotHaveJsonPath());
            verify(query).documents("F1", null, null, null, 0, 50, granted, granted);
        }
    }
}
