package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.dto.factory.SemiFinishedStocktakeDTO;
import com.cretas.aims.dto.factory.SemiFinishedStocktakeDiffPreviewDTO;
import com.cretas.aims.dto.factory.StocktakeDTO;
import com.cretas.aims.dto.factory.StocktakeDiffPreviewDTO;
import com.cretas.aims.dto.inventory.WastageReportDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.BatchRelationService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.factory.SemiFinishedStocktakeService;
import com.cretas.aims.service.factory.StocktakeBulkImportService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.WastageReportService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.domain.Page;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B672: the 21 inventory / warehouse read endpoints (stocktake, semi-finished stocktake, stocktake template,
 * wastage reports, batch relations incl. forward/backward trace) must pass the real {@link PermissionInterceptor}.
 * A role without any of the read codes gets 403 before the service is touched; the business roles that use
 * these reads (warehouse, finance approvers, configured wastage approvers, quality/recall readers on trace)
 * still reach the service.
 */
class InventoryReadEndpointsPermissionContractTest {
    private static final String FACTORY = "F1";
    private static final long USER_ID = 47L;
    private static final String BASE = "/api/mobile/" + FACTORY;

    private static final List<String> STOCKTAKE_READS = List.of(
            "/stocktakes/pending-defect-counts",
            "/stocktakes/initiate-constraint",
            "/stocktakes",
            "/stocktakes/ST1",
            "/stocktakes/ST1/byproduct-credits",
            "/stocktakes/ST1/diff-preview",
            "/semi-finished-stocktakes",
            "/semi-finished-stocktakes/SF1",
            "/semi-finished-stocktakes/SF1/diff-preview",
            "/stocktakes/bulk-import/template?warehouseId=W1");
    private static final List<String> WASTAGE_READS = List.of(
            "/wastage-reports",
            "/wastage-reports/R1",
            "/wastage-reports/pending");
    private static final List<String> BATCH_RELATION_READS = List.of(
            "/batch-relations",
            "/batch-relations/production/PB1",
            "/batch-relations/material/MB1",
            "/batch-relations/trace/forward/MB1",
            "/batch-relations/trace/backward/PB1",
            "/batch-relations/unverified",
            "/batch-relations/BR1");

    private final UserRepository users = mock(UserRepository.class);
    private final FactoryModuleConfigRepository factoryConfig = mock(FactoryModuleConfigRepository.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final FactoryStocktakeService stocktakes = mock(FactoryStocktakeService.class);
    private final SemiFinishedStocktakeService semiStocktakes = mock(SemiFinishedStocktakeService.class);
    private final StocktakeBulkImportService bulkImport = mock(StocktakeBulkImportService.class);
    private final WastageReportService wastage = mock(WastageReportService.class);
    private final BatchRelationService batchRelations = mock(BatchRelationService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryConfig);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        when(factoryConfig.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of());

        when(stocktakes.listPendingDefectCounts(FACTORY)).thenReturn(List.of());
        when(stocktakes.getInitiateConstraint()).thenReturn(Map.of());
        when(stocktakes.list(eq(FACTORY), any(), any())).thenReturn(Page.empty());
        when(stocktakes.getDetail("ST1", FACTORY)).thenReturn(new StocktakeDTO());
        when(stocktakes.listByproductCredits("ST1", FACTORY)).thenReturn(List.of());
        when(stocktakes.previewDiff("ST1", FACTORY)).thenReturn(new StocktakeDiffPreviewDTO());
        when(semiStocktakes.list(eq(FACTORY), any(), any())).thenReturn(Page.empty());
        when(semiStocktakes.getDetail("SF1", FACTORY)).thenReturn(new SemiFinishedStocktakeDTO());
        when(semiStocktakes.previewDiff("SF1", FACTORY)).thenReturn(new SemiFinishedStocktakeDiffPreviewDTO());
        when(bulkImport.exportTemplate(FACTORY, "W1")).thenReturn(new byte[0]);
        when(wastage.list(eq(FACTORY), any(), any(), any())).thenReturn(Page.empty());
        when(wastage.getDetail("R1", FACTORY)).thenReturn(new WastageReportDTO());
        when(wastage.listPending(eq(FACTORY), anyString(), any())).thenReturn(Page.empty());
        when(batchRelations.getBatchRelations(eq(FACTORY), any())).thenReturn(Page.empty());
        when(batchRelations.getBatchRelationById(FACTORY, "BR1")).thenReturn(Optional.empty());

        mvc = MockMvcBuilders.standaloneSetup(
                        new StocktakeController(stocktakes),
                        new SemiFinishedStocktakeController(semiStocktakes, mock(UserRepository.class)),
                        new StocktakeBulkImportController(bulkImport),
                        new WastageReportController(wastage),
                        new BatchRelationController(batchRelations))
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .build();
    }

    static Stream<String> allReads() {
        return Stream.of(STOCKTAKE_READS, WASTAGE_READS, BATCH_RELATION_READS).flatMap(List::stream);
    }

    @ParameterizedTest
    @MethodSource("allReads")
    void hrAdminIsDeniedBeforeAnyQuery(String path) throws Exception {
        mvc.perform(asFactoryUser(path, "hr_admin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        assertNoServiceTouched();
    }

    static Stream<Arguments> allowedReaders() {
        List<Arguments> cases = new ArrayList<>();
        for (String path : STOCKTAKE_READS) {
            cases.add(Arguments.of(path, "warehouse_worker"));
            cases.add(Arguments.of(path, "warehouse_manager"));
            // stocktake approver: finance_manager has finance:read + approval_stocktake, no warehouse/inventory
            cases.add(Arguments.of(path, "finance_manager"));
            cases.add(Arguments.of(path, "production_manager"));
        }
        for (String path : WASTAGE_READS) {
            cases.add(Arguments.of(path, "warehouse_worker"));
            cases.add(Arguments.of(path, "finance_manager"));
            // FACTORY-track wastage readers on the production side (production:read only)
            cases.add(Arguments.of(path, "quality_inspector"));
            cases.add(Arguments.of(path, "workshop_supervisor"));
        }
        for (String path : BATCH_RELATION_READS) {
            cases.add(Arguments.of(path, "quality_inspector"));
            cases.add(Arguments.of(path, "quality_manager"));
            cases.add(Arguments.of(path, "warehouse_worker"));
            cases.add(Arguments.of(path, "production_manager"));
        }
        return cases.stream();
    }

    @ParameterizedTest
    @MethodSource("allowedReaders")
    void businessReadersReachTheQuery(String path, String role) throws Exception {
        assertReachesService(path, role);
    }

    /** Recall / quality readers hold quality:read only: trace must not depend on production or warehouse codes. */
    @ParameterizedTest
    @MethodSource("batchRelationReads")
    void qualityReadAloneAdmitsBatchTrace(String path) throws Exception {
        grantToHrAdmin("quality", "r");
        assertReachesService(path, "hr_admin");
    }

    static Stream<String> batchRelationReads() {
        return BATCH_RELATION_READS.stream();
    }

    @Test
    void salesManagerWithoutTraceCodesIsDenied() throws Exception {
        for (String path : BATCH_RELATION_READS) {
            mvc.perform(asFactoryUser(path, "sales_manager")).andExpect(status().isForbidden());
        }
        assertNoServiceTouched();
    }

    @Test
    void qualityInspectorIsDeniedOnStocktakeReads() throws Exception {
        for (String path : STOCKTAKE_READS) {
            mvc.perform(asFactoryUser(path, "quality_inspector")).andExpect(status().isForbidden());
        }
        assertNoServiceTouched();
    }

    /** A factory may name any role as wastage approver; that role must still open the report it approves. */
    @ParameterizedTest
    @MethodSource("wastageReads")
    void configuredWastageApproverReadsWastage(String path) throws Exception {
        when(thresholds.getString(eq(FACTORY), eq(ThresholdKeys.INVENTORY_PERMISSION_WASTAGE_APPROVE), any()))
                .thenReturn("hr_admin");
        assertReachesService(path, "hr_admin");
    }

    static Stream<String> wastageReads() {
        return WASTAGE_READS.stream();
    }

    /** Source pin: every GET on these controllers is annotated, and each family uses one code set. */
    @Test
    void everyGetCarriesTheFamilyPermissionSet() {
        Set<String> stocktake = Set.of("warehouse:read", "inventory:read", "finance:read", "approval_stocktake:read");
        Set<String> wastageSet = Set.of("warehouse:read", "inventory:read", "finance:read", "production:read",
                "wastage:approve");
        Set<String> trace = Set.of("production:read", "quality:read", "inventory:read", "warehouse:read");
        assertGetCodes(StocktakeController.class, 6, stocktake);
        assertGetCodes(SemiFinishedStocktakeController.class, 3, stocktake);
        assertGetCodes(StocktakeBulkImportController.class, 1, stocktake);
        assertGetCodes(BatchRelationController.class, 7, trace);
        int wastageGets = 0;
        for (Method m : WastageReportController.class.getDeclaredMethods()) {
            if (!m.isAnnotationPresent(GetMapping.class)) continue;
            wastageGets++;
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertThat(rp).as(m.getName()).isNotNull();
            assertThat(Set.of(rp.value())).as(m.getName()).containsAll(wastageSet);
        }
        assertThat(wastageGets).isEqualTo(4);
    }

    private static void assertGetCodes(Class<?> controller, int expectedGets, Set<String> codes) {
        int gets = 0;
        for (Method m : controller.getDeclaredMethods()) {
            if (!m.isAnnotationPresent(GetMapping.class)) continue;
            gets++;
            RequirePermission rp = m.getAnnotation(RequirePermission.class);
            assertThat(rp).as(controller.getSimpleName() + "#" + m.getName()).isNotNull();
            assertThat(new TreeSet<>(Arrays.asList(rp.value())))
                    .as(controller.getSimpleName() + "#" + m.getName()).isEqualTo(new TreeSet<>(codes));
            assertThat(rp.requireAll()).isFalse();
        }
        assertThat(gets).as(controller.getSimpleName() + " GET count").isEqualTo(expectedGets);
        assertThat(controller.getAnnotation(RequirePermission.class)).as("no class-level gate on writes").isNull();
    }

    private void assertReachesService(String path, String role) throws Exception {
        MvcResult result = mvc.perform(asFactoryUser(path, role)).andReturn();
        int code = result.getResponse().getStatus();
        assertThat(code).as(role + " " + path + " body=" + result.getResponse().getContentAsString())
                .isNotIn(401, 403);
        assertThat(serviceInvocations()).as(role + " " + path + " must run the business query").isPositive();
    }

    private void assertNoServiceTouched() {
        assertThat(serviceInvocations()).isZero();
    }

    private int serviceInvocations() {
        return Stream.of(stocktakes, semiStocktakes, bulkImport, wastage, batchRelations)
                .mapToInt(m -> mockingDetails(m).getInvocations().size()).sum();
    }

    private void grantToHrAdmin(String module, String level) {
        var config = FactoryModuleConfig.builder()
                .roleModuleOverride(Map.of("hr_admin", Map.of(module, level)))
                .build();
        when(factoryConfig.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(config));
    }

    private MockHttpServletRequestBuilder asFactoryUser(String path, String role) {
        var user = new User();
        user.setId(USER_ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(USER_ID, FACTORY)).thenReturn(Optional.of(user));
        return get(BASE + path)
                .requestAttr("userId", USER_ID)
                .requestAttr("role", role)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, FACTORY, role));
    }
}
