package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.BatchRelationService;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.factory.SemiFinishedStocktakeService;
import com.cretas.aims.service.factory.StocktakeBulkImportService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.WastageReportService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InventoryReadEndpointsContractTest {
    private static final String FACTORY = "F1";
    private static final long USER_ID = 47L;
    private static final String PREFIX = "/api/mobile/" + FACTORY;

    private final UserRepository users = mock(UserRepository.class);
    private final FactoryStocktakeService stocktakes = mock(FactoryStocktakeService.class);
    private final SemiFinishedStocktakeService semiFinished = mock(SemiFinishedStocktakeService.class);
    private final WastageReportService wastage = mock(WastageReportService.class);
    private final BatchRelationService relations = mock(BatchRelationService.class);
    private final StocktakeBulkImportService imports = mock(StocktakeBulkImportService.class);
    private MockMvc http;

    @BeforeEach
    void setUp() {
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        http = MockMvcBuilders.standaloneSetup(new StocktakeController(stocktakes),
                        new SemiFinishedStocktakeController(semiFinished, users),
                        new WastageReportController(wastage), new BatchRelationController(relations),
                        new StocktakeBulkImportController(imports))
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .build();
        var pageable = PageRequest.of(0, 20);
        when(stocktakes.list(eq(FACTORY), isNull(), any())).thenReturn(Page.empty(pageable));
        when(semiFinished.list(eq(FACTORY), isNull(), any())).thenReturn(Page.empty(pageable));
        when(wastage.list(eq(FACTORY), isNull(), isNull(), any())).thenReturn(Page.empty(pageable));
        when(relations.getBatchRelations(eq(FACTORY), any())).thenReturn(Page.empty());
        when(imports.exportTemplate(FACTORY, "WH1")).thenReturn(new byte[]{1});
    }

    @ParameterizedTest
    @ValueSource(strings = {"/stocktakes", "/stocktakes/S1", "/stocktakes/S1/diff-preview",
            "/stocktakes/S1/byproduct-credits", "/stocktakes/initiate-constraint", "/stocktakes/pending-defect-counts",
            "/semi-finished-stocktakes", "/semi-finished-stocktakes/S1", "/semi-finished-stocktakes/S1/diff-preview",
            "/wastage-reports", "/wastage-reports/W1", "/wastage-reports/W1/photos/0/download-url",
            "/batch-relations", "/batch-relations/production/P1", "/batch-relations/material/M1",
            "/batch-relations/trace/forward/M1", "/batch-relations/trace/backward/P1",
            "/batch-relations/unverified", "/batch-relations/R1", "/stocktakes/bulk-import/template"})
    void deniesUnrelatedFactoryRoleBeforeReadingData(String path) throws Exception {
        http.perform(factoryRequest(path, "hr_admin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        verifyNoInteractions(stocktakes, semiFinished, wastage, relations, imports);
    }

    @ParameterizedTest
    @CsvSource({"/stocktakes, warehouse_worker", "/stocktakes, finance_manager",
            "/semi-finished-stocktakes, finance_manager", "/wastage-reports, finance_manager",
            "/batch-relations, production_manager", "/batch-relations, quality_inspector",
            "/stocktakes/bulk-import/template, warehouse_manager"})
    void preservesReadAccessForTheModuleAndApprovalRoles(String path, String role) throws Exception {
        http.perform(factoryRequest(path, role)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @CsvSource({"platform_admin, 200", "auditor, 403"})
    void respectsExistingPlatformPermissionRules(String role, int expectedStatus) throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, USER_ID, null, role);
        http.perform(get(PREFIX + "/stocktakes").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().is(expectedStatus));
        verifyNoInteractions(users);
    }

    private MockHttpServletRequestBuilder factoryRequest(String path, String role) {
        var user = new User();
        user.setId(USER_ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(USER_ID, FACTORY)).thenReturn(Optional.of(user));
        return get(PREFIX + path).param("warehouseId", "WH1").requestAttr("userId", USER_ID)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, FACTORY, role));
    }
}
