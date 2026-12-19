package com.cretas.aims.controller.inventory;

import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BatchCostResponse;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.CustomerController;
import com.cretas.aims.controller.ListSummaryController;
import com.cretas.aims.controller.SupplierController;
import com.cretas.aims.controller.SupplierMaterialController;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.controller.sales.CustomerPriceOverviewController;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.inventory.CustomerPriceOverviewRow;
import com.cretas.aims.dto.inventory.MaterialPriceComparisonDTO;
import com.cretas.aims.dto.inventory.PurchaseInvoiceLineViewDTO;
import com.cretas.aims.dto.inventory.PurchaseInvoiceMatchStatusDTO;
import com.cretas.aims.dto.inventory.PurchaseInvoiceViewDTO;
import com.cretas.aims.dto.listsummary.ListSummaryResponse;
import com.cretas.aims.dto.supplier.SupplierMaterialDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.ReturnOrderItem;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.service.listsummary.ListSummaryService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.controller.MaterialBatchController;
import com.cretas.aims.dto.material.MaterialStockSummaryDTO;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.controller.MaterialPackagingHierarchyController;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialPackagingHierarchyDTO;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.MaterialPackagingHierarchyService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.PurchaseInvoiceService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.CustomerPriceOverviewService;
import com.cretas.aims.service.supplier.SupplierMaterialPurchaseSpecService;
import com.cretas.aims.service.supplier.SupplierMaterialService;
import com.cretas.aims.utils.FactoryAccessValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 采购价由独立的 procurement:purchase_price:view 控制，工厂配置优先于代码默认值。
 * 模块读权限只控制入口，财务和销售金额另行判定。
 *
 * <p>走真实链路: MockMvc → {@link PriceSensitiveContextFilter} → {@link PermissionInterceptor} (@RequirePermission)
 * → 真实控制器 → {@link PriceFieldResponseAdvice} → Jackson (注册了 {@link PriceSensitiveSerializerModifier},
 * 与生产 PriceSensitiveJacksonConfig 同一个模块)。权限判定用真实 {@link PermissionServiceImpl},
 * 只把 L1 / L2 两张配置表换成内存配置; 测试中途改配置、清缓存, 可见性必须跟着翻。
 */
class PurchasePriceVisibilityConfigContractTest {

    private static final String F = "S512-F";
    private static final String NO_CFG = "S512-NOCFG";
    private static final long PROCUREMENT = 1L, FINANCE = 2L, SALES = 3L, PRODUCTION = 4L, WAREHOUSE = 5L,
            FINANCE_OTHER = 6L, N_CASHIER = 18L, DEPT_ADMIN = 7L, CASHIER = 8L, FACTORY_ADMIN = 9L;
    private static final long N_PROCUREMENT = 11L, N_FINANCE = 12L, N_WAREHOUSE = 15L, N_DISPATCHER = 16L,
            N_PRODUCTION = 17L;

    private final PlatformRolePermissionRepository l1 = mock(PlatformRolePermissionRepository.class);
    private final FactoryModuleConfigRepository l2 = mock(FactoryModuleConfigRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PurchaseService purchaseService = mock(PurchaseService.class);
    private final com.cretas.aims.service.inventory.PurchasePriceTrendService priceTrend =
            mock(com.cretas.aims.service.inventory.PurchasePriceTrendService.class);
    private final SupplierMaterialService supplierMaterialService = mock(SupplierMaterialService.class);
    private final PurchaseInvoiceService invoiceService = mock(PurchaseInvoiceService.class);
    private final ListSummaryService listSummaryService = mock(ListSummaryService.class);
    private final com.cretas.aims.service.purchase.InquiryQuoteService inquiryService = mock(com.cretas.aims.service.purchase.InquiryQuoteService.class);
    private final com.cretas.aims.repository.inventory.PriceListRepository priceLists = mock(com.cretas.aims.repository.inventory.PriceListRepository.class);
    private final ReturnOrderService returnOrderService = mock(ReturnOrderService.class);
    private final ApprovalWorkflowInstanceRepository approvals = mock(ApprovalWorkflowInstanceRepository.class);
    private final WorkflowEngineService workflowEngine = mock(WorkflowEngineService.class);
    private final ApprovalHistoryRepository approvalHistory = mock(ApprovalHistoryRepository.class);
    private final MaterialPackagingHierarchyService packagingService = mock(MaterialPackagingHierarchyService.class);
    private final MobileService mobileForExport = mock(MobileService.class);
    private final MaterialBatchService batchService = mock(MaterialBatchService.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule("PriceSensitiveModule")
                    .setSerializerModifier(new PriceSensitiveSerializerModifier()));

    /** 与 F006 验收时读到的一致: procurement 只有超管 / 采购经理 rw, 其余角色「-」。 */
    private final Map<String, Map<String, String>> override = new HashMap<>();
    private PermissionServiceImpl permissions;
    // null 使用服务端采购价默认名单：采购经理。
    private static final String DEFAULT_PURCHASE_PRICE_ROLES = null;
    private String priceRoles;
    private String salesAmountRoles = "sales_manager";
    private String arApRoles;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", l1);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", l2);
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        priceRoles = null;
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenAnswer(inv -> salesAmountRoles);
        when(thresholds.getString(eq(F), eq(com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW), org.mockito.ArgumentMatchers.isNull()))
                .thenAnswer(inv -> priceRoles);
        when(thresholds.getString(eq(F), eq(com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW), org.mockito.ArgumentMatchers.isNull()))
                .thenAnswer(inv -> arApRoles);
        when(l1.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenReturn(Optional.empty());
        override.put("procurement_manager", new HashMap<>(Map.of("procurement", "rw")));
        override.put("finance_manager", new HashMap<>(Map.of("procurement", "-", "finance", "rw")));
        override.put("sales_manager", new HashMap<>(Map.of("procurement", "-", "sales", "rw", "finance", "-")));
        override.put("production_manager", new HashMap<>(Map.of("procurement", "-", "warehouse", "r")));
        override.put("warehouse_manager", new HashMap<>(Map.of("procurement", "-", "warehouse", "rw")));
        when(l2.findByFactoryIdAndConfigVersion(F, 1)).thenAnswer(inv -> {
            FactoryModuleConfig cfg = new FactoryModuleConfig();
            cfg.setFactoryId(F);
            Map<String, Map<String, String>> copy = new HashMap<>();
            override.forEach((role, levels) -> copy.put(role, Map.copyOf(levels)));
            cfg.setRoleModuleOverride(copy);
            return List.of(cfg);
        });
        // 没有任何 L2 / L1 行的工厂: 只能落到兜底
        when(l2.findByFactoryIdAndConfigVersion(NO_CFG, 1)).thenReturn(List.of());
        user(PROCUREMENT, F, "procurement_manager");
        user(FINANCE, F, "finance_manager");
        user(FINANCE_OTHER, F, "finance_manager");   // 同角色, 但不是这张单的审批人
        user(N_CASHIER, NO_CFG, "cashier");
        user(CASHIER, F, "cashier");
        user(FACTORY_ADMIN, F, "factory_super_admin");
        override.put("cashier", new HashMap<>(Map.of("procurement", "r")));
        // 真实矩阵里的 department_admin: L1 给 procurement=r / finance=r (只读, 不是读写)
        user(DEPT_ADMIN, F, "department_admin");
        override.put("department_admin", new HashMap<>(Map.of("procurement", "r", "finance", "r", "warehouse", "r")));
        for (long id : new long[] {PROCUREMENT, FINANCE, SALES, PRODUCTION, WAREHOUSE, DEPT_ADMIN}) {
            UserDTO token = new UserDTO();
            token.setId(id);
            when(mobileForExport.getUserFromToken("t" + id)).thenReturn(token);
        }
        when(batchService.getInventoryValuation(F)).thenReturn(new BigDecimal("119084.21"));
        when(batchService.listStockSummary(F)).thenAnswer(inv -> List.of(MaterialStockSummaryDTO.builder()
                .materialTypeId("MAT-A").totalQuantity(new BigDecimal("37.2"))
                .totalValue(new BigDecimal("297.60")).avgUnitPrice(new BigDecimal("8.00")).build()));
        user(SALES, F, "sales_manager");
        user(PRODUCTION, F, "production_manager");
        user(WAREHOUSE, F, "warehouse_manager");
        user(N_PROCUREMENT, NO_CFG, "procurement_manager");
        user(N_FINANCE, NO_CFG, "finance_manager");
        user(N_WAREHOUSE, NO_CFG, "warehouse_manager");
        user(N_DISPATCHER, NO_CFG, "dispatcher");
        user(N_PRODUCTION, NO_CFG, "production_manager");

        for (String fid : List.of(F, NO_CFG)) {
            when(purchaseService.getPurchaseOrders(fid, 1, 20)).thenAnswer(inv -> PageResponse.of(List.of(order()), 1, 20, 1L));
            when(purchaseService.getPurchaseOrderById(fid, "PO-1")).thenAnswer(inv -> order());
            when(purchaseService.getPurchaseStatistics(fid)).thenAnswer(inv -> new HashMap<>(Map.of(
                    "monthlyOrderCount", 3L, "pendingApprovalCount", 1L,
                    "monthlyPurchaseAmount", new BigDecimal("450.00"))));
            when(purchaseService.getOrderPriceComparison(fid, "PO-1")).thenAnswer(inv -> List.of(
                    MaterialPriceComparisonDTO.builder().materialTypeId("MAT-A")
                            .currentPrice(new BigDecimal("1.50")).movingAvgPrice(new BigDecimal("1.40")).build()));
            when(supplierMaterialService.listBySupplier(fid, "SUP-1")).thenAnswer(inv -> List.of(SupplierMaterialDTO.builder()
                    .supplierId("SUP-1").materialTypeId("MAT-A")
                    .defaultPurchasePrice(new BigDecimal("20.00"))
                    .taxIncludedDefaultPurchasePrice(new BigDecimal("22.60"))
                    .effectivePurchasePrice(new BigDecimal("20.00")).build()));
            when(listSummaryService.computeSummary(eq(fid), anyString(), any())).thenAnswer(inv -> ListSummaryResponse.builder()
                    .entityType(inv.getArgument(1))
                    .stats(new ArrayList<>(List.of(
                            ListSummaryResponse.SummaryStat.builder().label("单数").value(3).format("number").build(),
                            ListSummaryResponse.SummaryStat.builder().label("合计金额")
                                    .value(new BigDecimal("450.00")).format("currency").canViewPrice(true).build())))
                    .build());
            when(returnOrderService.getReturnOrderDetail(fid, "RO-P")).thenAnswer(inv -> returnOrder(ReturnType.PURCHASE_RETURN));
            when(returnOrderService.getReturnOrderDetail(fid, "RO-S")).thenAnswer(inv -> returnOrder(ReturnType.SALES_RETURN));
        }
        when(approvals.findFirstByFactoryIdAndModuleCodeAndBusinessEntityIdOrderByInitiatedAtDesc(anyString(), eq("PURCHASE_ORDER"), eq("PO-1")))
                .thenAnswer(inv -> {
                    ApprovalWorkflowInstance oa = new ApprovalWorkflowInstance();
                    oa.setId("OA-1");
                    oa.setFactoryId(inv.getArgument(0));
                    return Optional.of(oa);
                });
        // 审批人: F 的 FINANCE 当前节点轮到他 (待办); NO_CFG 的 N_FINANCE 在实例上操作过 (已办)
        when(workflowEngine.canTransition(any(ApprovalWorkflowInstance.class), any(User.class)))
                .thenAnswer(inv -> ((User) inv.getArgument(1)).getId() == FINANCE);
        when(approvalHistory.existsByFactoryIdAndInstanceIdAndActorId(NO_CFG, "OA-1", N_FINANCE)).thenReturn(true);
        when(approvals.findFirstByFactoryIdAndModuleCodeAndBusinessEntityIdOrderByInitiatedAtDesc(anyString(), eq("PURCHASE_ORDER"), eq("PO-NO-OA")))
                .thenReturn(Optional.empty());
        when(invoiceService.listViews(F, "PO-1")).thenAnswer(inv -> List.of(PurchaseInvoiceViewDTO.builder()
                .id("INV-1").purchaseOrderId("PO-1").amount(new BigDecimal("1130.00"))
                .reconcileStatus("PENDING")
                .lines(List.of(PurchaseInvoiceLineViewDTO.builder().id(1L).purchaseOrderItemId(11L)
                        .quantity(new BigDecimal("100")).unit("kg")
                        .amount(new BigDecimal("1130.00")).expectedAmount(new BigDecimal("1130.00"))
                        .matchStatus("MATCHED").build()))
                .build()));
        when(invoiceService.matchStatus(F, "PO-1")).thenAnswer(inv -> PurchaseInvoiceMatchStatusDTO.builder()
                .purchaseOrderId("PO-1").lines(List.of(PurchaseInvoiceMatchStatusDTO.Line.builder()
                        .purchaseOrderItemId(11L).unit("kg").receivedQuantity(new BigDecimal("100"))
                        .expectedUnitAmount(new BigDecimal("11.30")).status("UNINVOICED").build()))
                .build());

        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);

        MobileService mobile = mock(MobileService.class);
        PurchaseController purchaseController = new PurchaseController(purchaseService, null, mobile, permissions, users, null, null);
        ReflectionTestUtils.setField(purchaseController, "approvalInstanceRepository", approvals);
        ReflectionTestUtils.setField(purchaseController, "workflowEngine", workflowEngine);
        ReflectionTestUtils.setField(purchaseController, "approvalHistoryRepository", approvalHistory);
        ReflectionTestUtils.setField(purchaseController, "priceTrendService", priceTrend);
        ReflectionTestUtils.setField(purchaseController, "businessRowScope", mock(BusinessRowScope.class));
        MaterialPackagingHierarchyController packagingController =
                new MaterialPackagingHierarchyController(packagingService, mobile);
        ReflectionTestUtils.setField(packagingController, "priceVisibility", new PriceVisibility(permissions));
        ReflectionTestUtils.setField(packagingController, "userRepository", users);
        when(inquiryService.listSupplierPrices(F, "IQ1")).thenAnswer(inv -> {
            var fresh = new com.cretas.aims.entity.purchase.InquiryQuoteSupplierPrice();
            fresh.setId("Q1"); fresh.setUnitPrice(new BigDecimal("17.00"));
            return List.of(fresh);
        });
        when(priceLists.findByIdAndFactoryId("PL1", F)).thenAnswer(inv -> {
            var priceList = new com.cretas.aims.entity.inventory.PriceList();
            priceList.setId("PL1"); priceList.setFactoryId(F); priceList.setPriceType("PURCHASE_PRICE");
            priceList.setEffectiveFrom(java.time.LocalDate.of(2020, 1, 1));
            var priceItem = new com.cretas.aims.entity.inventory.PriceListItem();
            priceItem.setStandardPrice(new BigDecimal("19.00"));
            priceList.setItems(new ArrayList<>(List.of(priceItem)));
            return Optional.of(priceList);
        });
        when(packagingService.getByMaterialTypeId(anyString(), anyString(), any()))
                .thenReturn(Optional.of(new MaterialPackagingHierarchyDTO()));
        mvc = MockMvcBuilders.standaloneSetup(
                        purchaseController,
                        new SupplierMaterialController(supplierMaterialService, mock(SupplierMaterialPurchaseSpecService.class)),
                        new PurchaseInvoiceController(invoiceService, mobile),
                        customerPriceOverview(),
                        customerStatistics(),
                        supplierStatistics(),
                        receivableItems(),
                        new ListSummaryController(listSummaryService, permissions, users),
                        new com.cretas.aims.controller.purchase.InquiryQuoteController(inquiryService, mobile),
                        new PriceListController(priceLists, mock(com.cretas.aims.repository.inventory.PriceListItemRepository.class), mobile,
                                mock(com.cretas.aims.repository.RawMaterialTypeRepository.class), mock(com.cretas.aims.repository.ProductTypeRepository.class)),
                        new ReturnOrderController(returnOrderService, mobile, null),
                        packagingController,
                        new BatchCostProbeController(),
                        new MaterialBatchController(batchService, mobileForExport,
                                new PriceMaskResolver(mobileForExport, users, permissions), null))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .setControllerAdvice(advice, new GlobalExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
                .build();
    }

    private CustomerPriceOverviewController customerPriceOverview() {
        var service = mock(CustomerPriceOverviewService.class);
        when(service.list(F, null, 1, 50, null)).thenAnswer(inv -> {
            var row = new CustomerPriceOverviewRow();
            row.setCustomerId("C1");
            row.setStandardPrice(new BigDecimal("10"));
            row.setLatestTradedPrice(new BigDecimal("11"));
            row.setAverageTradedPrice(new BigDecimal("12"));
            return PageResponse.of(List.of(row), 1, 50, 1L);
        });
        var scope = mock(BusinessRowScope.class);
        when(scope.recordCreatorIds(F)).thenReturn(null);
        return new CustomerPriceOverviewController(service, new FactoryAccessValidator(users), scope);
    }

    private CustomerController customerStatistics() {
        var service = mock(CustomerService.class);
        when(service.getCustomerStatistics(F, "C1")).thenReturn(Map.of(
                "customerId", "C1", "committedOrderCount", 2L, "totalOrders", 2L,
                "contractAmount", new BigDecimal("60"), "totalSales", new BigDecimal("60"),
                "averageOrderValue", new BigDecimal("30")));
        return new CustomerController(service, null, null, null);
    }

    private SupplierController supplierStatistics() {
        var service = mock(SupplierService.class);
        when(service.getSupplierStatistics(F, "SUP-1")).thenReturn(Map.of(
                "supplierId", "SUP-1", "purchaseAmount", new BigDecimal("60"), "totalAmount", new BigDecimal("60"),
                "pendingReceiptAmount", new BigDecimal("20"), "pendingInvoiceAmount", new BigDecimal("50"),
                "pendingPayable", new BigDecimal("35"), "paidAmount", new BigDecimal("15"),
                "committedOrderCount", 2L));
        var controller = new SupplierController(service, null, null, null, json);
        var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(String.class), anyString(), anyString())).thenReturn("ALL");
        var scopes = new com.cretas.aims.security.DataScopeResolver(users,
                mock(com.cretas.aims.repository.RoleDefinitionRepository.class), jdbc);
        ReflectionTestUtils.setField(controller, "arApAmountAccess",
                new com.cretas.aims.security.ArApAmountAccess(new PriceVisibility(permissions), users, scopes));
        return controller;
    }

    private ArApController receivableItems() {
        var service = mock(ArApService.class);
        when(service.getReceivableItems(F, null, false, false, null, null, 1, 20)).thenAnswer(inv -> {
            var t = new ArApTransaction();
            t.setId("AR-1");
            t.setAmount(new BigDecimal("60"));
            t.setSettledAmount(new BigDecimal("20"));
            t.setOutstandingAmount(new BigDecimal("40"));
            t.setDueDate(LocalDate.now().minusDays(3));
            return PageResponse.of(List.of(t), 1, 20, 1L);
        });
        var rowScope = mock(FinanceRowScopeQuery.class);
        when(rowScope.responseRecordTransactions(eq(F), any())).thenAnswer(inv -> inv.getArgument(1));
        var controller = new ArApController(service, json, null, null, null);
        ReflectionTestUtils.setField(controller, "financeRowScopeQuery", rowScope);
        return controller;
    }

    // ─── F006 形态: 配置说了算 ─────────────────────────────────────────────────

    @Test
    void procurementModuleRead_isTheOnlyThingThatShowsPurchasePrices() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        assertThat(supplierPrice(PROCUREMENT)).isEqualTo("20.00");
        assertThat(poListAmount(PROCUREMENT)).isEqualTo("150.00");
        assertThat(poDetailUnitPrice(PROCUREMENT)).isEqualTo("1.50");

        // 财务 / 销售 / 生产 / 仓管 (procurement=「-」) 里前三个在旧的固定名单里 → 每个入口都看不到
        for (long role : new long[] {FINANCE, SALES, PRODUCTION, WAREHOUSE}) {
            assertThat(supplierPrice(role)).as("supplier materials role=%s", role).isNull();
            assertThat(poListAmountOrForbidden(role)).as("PO list role=%s", role).isIn(null, "403");
            assertThat(poDetailUnitPriceOrForbidden(role)).as("PO detail role=%s", role).isIn(null, "403");
        }
        assertThat(poListAmountOrForbidden(SALES)).isEqualTo("403");   // 不带 salesOrderId 的全厂列表要采购读 (只有销售读 = 403)
        assertThat(poDetailUnitPriceOrForbidden(SALES)).isEqualTo("403");
    }

    @Test
    void priceTraceMetadataUsesTheSameVisibilityAsPurchasePrice() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        String url = "/api/mobile/" + F + "/purchase/orders/PO-1";
        JsonNode visible = body(PROCUREMENT, url, 200).at("/data/items/0");
        JsonNode masked = body(FINANCE, url, 200).at("/data/items/0");

        assertThat(visible.path("priceSource").asText()).isEqualTo("手改");
        assertThat(visible.path("referencePriceListId").asText()).isEqualTo("PL-1");
        assertThat(visible.path("referencePriceListName").asText()).isEqualTo("年度采购价");
        for (String name : List.of("priceSource", "referencePriceListId", "referencePriceListName")) {
            assertThat(masked.path(name).isNull() || masked.path(name).isMissingNode()).as(name).isTrue();
        }
    }

    @Test
    void financeSeesPurchaseAmountsOnFinanceSurfacesOnly() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        // 三单核对 / 收票 (财务入口, 裁定 a): 发票金额与由采购单价推出的应开数都可见
        JsonNode views = body(FINANCE, "/api/mobile/" + F + "/invoices/views?poId=PO-1", 200);
        assertThat(views.at("/data/0/amount").decimalValue()).isEqualByComparingTo("1130.00");
        assertThat(views.at("/data/0/lines/0/expectedAmount").decimalValue()).isEqualByComparingTo("1130.00");
        JsonNode status = body(FINANCE, "/api/mobile/" + F + "/invoices/match-status?poId=PO-1", 200);
        assertThat(status.at("/data/lines/0/expectedUnitAmount").decimalValue()).isEqualByComparingTo("11.30");
        // OA 审批速览 (裁定 a): 看得到
        JsonNode peek = body(FINANCE, "/api/mobile/" + F + "/purchase/orders/PO-1/approval-view", 200);
        assertThat(peek.at("/data/totalAmount").decimalValue()).isEqualByComparingTo("150.00");
        assertThat(peek.at("/data/items/0/unitPrice").decimalValue()).isEqualByComparingTo("1.50");
        // 其它采购入口仍只看采购读
        assertThat(poDetailUnitPriceOrForbidden(FINANCE)).isNull();
        assertThat(supplierPrice(FINANCE)).isNull();
        // 没走过 OA 的单子不能拿审批速览当后门
        assertThat(call(FINANCE, get("/api/mobile/" + F + "/purchase/orders/PO-NO-OA/approval-view"))
                .getResponse().getStatus()).isEqualTo(404);
        // 销售没有财务读也没有采购读: 审批速览进不去
        assertThat(call(SALES, get("/api/mobile/" + F + "/purchase/orders/PO-1/approval-view"))
                .getResponse().getStatus()).isEqualTo(403);
    }

    @FunctionalInterface
    private interface PriceCheck {
        void check(long id, String role, boolean visible) throws Exception;
    }

    private void checkDefaultPrices(String factory, PriceCheck check) throws Exception {
        var table = (Map<?, ?>) ReflectionTestUtils.getField(PermissionServiceImpl.class, "CONFIGURABLE_PERMISSIONS");
        String defaults = (String) ReflectionTestUtils.getField(
                table.get("procurement:purchase_price:view"), "defaultRoles");
        var roles = new java.util.LinkedHashSet<>(List.of(defaults.split(",")));
        // Independent restoration witness. Never derive the negative controls from the list under test.
        assertThat(roles).contains("finance_manager");
        var denied = List.of("cashier", "viewer", "warehouse_manager");
        roles.addAll(denied);
        long id = 100;
        for (String role : roles) {
            user(++id, factory, role);
            if (F.equals(factory)) {
                grant(role, "procurement", "r");
            }
            try {
                check.check(id, role, !denied.contains(role));
            } catch (AssertionError error) {
                throw new AssertionError(factory + " role=" + role, error);
            }
        }
    }

    private static void assertPrice(JsonNode field, boolean visible, String amount) {
        if (visible) {
            assertThat(field.isNumber()).as(field.toString()).isTrue();
            assertThat(field.decimalValue()).isEqualByComparingTo(amount);
        } else {
            assertThat(field.isNull()).as(field.toString()).isTrue();
        }
    }

    @Test
    void changingTheRoleConfig_flipsVisibilityOnEverySurface() throws Exception {
        assertThat(supplierPrice(SALES)).isEqualTo("20.00");
        assertThat(poListAmountOrForbidden(SALES)).isEqualTo("403");   // 不带 salesOrderId 的全厂列表要采购读 (只有销售读 = 403)

        checkDefaultPrices(F, (id, role, visible) -> {
            assertThat(supplierPrice(id)).isEqualTo(visible ? "20.00" : null);
            assertPrice(body(id, "/api/mobile/" + F + "/purchase/orders", 200)
                    .at("/data/content/0/totalAmount"), visible, "150.00");
            assertThat(poDetailUnitPriceOrForbidden(id)).isEqualTo(visible ? "1.50" : null);
        });
        priceRoles = "procurement_manager";
        assertThat(supplierPrice(SALES)).isNull();
        assertThat(poDetailUnitPriceOrForbidden(SALES)).isNull();
        priceRoles = "procurement_manager,department_admin,sales_manager";
        assertThat(supplierPrice(SALES)).isEqualTo("20.00");
        assertThat(poListAmount(SALES)).isEqualTo("150.00");
        assertThat(poDetailUnitPrice(SALES)).isEqualTo("1.50");

        grant("sales_manager", "procurement", "-");
        priceRoles = "procurement_manager,department_admin";
        assertThat(supplierPrice(SALES)).isNull();
        assertThat(poListAmountOrForbidden(SALES)).isEqualTo("403");   // 不带 salesOrderId 的全厂列表要采购读 (只有销售读 = 403)

        // 反方向: 仓管不在旧名单里, 配置给了采购读就能看
        grant("warehouse_manager", "procurement", "r");
        priceRoles = "procurement_manager,department_admin,warehouse_manager";
        assertThat(supplierPrice(WAREHOUSE)).isEqualTo("20.00");
        assertThat(poDetailUnitPrice(WAREHOUSE)).isEqualTo("1.50");
    }

    @Test
    void noConfigFallback_usesPurchasePriceDefaultsAndKeepsFinanceApproval() throws Exception {
        String base = "/api/mobile/" + NO_CFG;
        checkDefaultPrices(NO_CFG, (id, role, visible) -> {
            assertThat(supplierPrice(id, NO_CFG)).isEqualTo(visible ? "20.00" : null);
            var response = call(id, get(base + "/purchase/orders/PO-1")).getResponse();
            assertThat(response.getStatus()).isIn(200, 403);
            if (response.getStatus() == 200) {
                assertPrice(json.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                        .at("/data/items/0/unitPrice"), visible, "1.50");
            }
        });
        // 财务在审批速览上看得到 (兜底只认财务岗)
        assertThat(body(N_FINANCE, base + "/purchase/orders/PO-1/approval-view", 200)
                .at("/data/totalAmount").decimalValue()).isEqualByComparingTo("150.00");
    }

    @Test
    void internalInsightEndpointUsesRequestedConfiguredPricePolicy() throws Exception {
        var controller = new com.cretas.aims.controller.InternalPermissionCheckController(permissions, users);
        ReflectionTestUtils.setField(controller, "insightPrices",
                new com.cretas.aims.security.InsightPriceAccess(users, new PriceVisibility(permissions)));
        var internal = MockMvcBuilders.standaloneSetup(controller).build();
        String path = "/api/internal/permissions/insight-price-view";
        for (var entry : Map.of(PROCUREMENT, "procurement_manager", CASHIER, "cashier", FACTORY_ADMIN, "factory_super_admin").entrySet()) {
            var base = get(path).param("factoryId", F).param("userId", entry.getKey().toString()).param("role", entry.getValue());
            var defaultResult = internal.perform(base).andReturn().getResponse();
            var explicit = internal.perform(get(path).param("factoryId", F).param("userId", entry.getKey().toString())
                    .param("role", entry.getValue()).param("spec", "SALES_OR_FINANCE")).andReturn().getResponse();
            assertThat(defaultResult.getStatus()).isEqualTo(200);
            assertThat(json.readTree(defaultResult.getContentAsString()).path("data").path("allowed"))
                    .isEqualTo(json.readTree(explicit.getContentAsString()).path("data").path("allowed"));
            if (entry.getKey() == PROCUREMENT) assertThat(json.readTree(defaultResult.getContentAsString()).path("data").path("allowed").asBoolean()).isFalse();
            var purchase = internal.perform(get(path).param("factoryId", F).param("userId", entry.getKey().toString())
                    .param("role", entry.getValue()).param("spec", "PURCHASE")).andReturn().getResponse();
            assertThat(purchase.getHeader("X-Insight-Price-Spec")).isEqualTo("PURCHASE");
            assertThat(json.readTree(purchase.getContentAsString()).path("data").path("allowed").asBoolean())
                    .isEqualTo(entry.getKey() != CASHIER);
        }
        user(88L, F, "cashier");
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        var row = new com.cretas.aims.entity.canvas.FactoryThreshold();
        row.setFactoryId(F);
        row.setThresholdValue(Long.toString(CASHIER));
        String key = com.cretas.aims.service.canvas.ThresholdKeys.personalGrantKey(
                com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW);
        when(thresholds.resolve(F, key)).thenReturn(Optional.of(row));
        when(thresholds.getString(eq(F), eq(com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW), org.mockito.ArgumentMatchers.isNull())).thenAnswer(inv -> priceRoles);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        var personallyAllowed = internal.perform(get(path).param("factoryId", F).param("userId", Long.toString(CASHIER))
                .param("role", "cashier").param("spec", "PURCHASE")).andReturn().getResponse();
        var otherCashier = internal.perform(get(path).param("factoryId", F).param("userId", "88")
                .param("role", "cashier").param("spec", "PURCHASE")).andReturn().getResponse();
        assertThat(json.readTree(personallyAllowed.getContentAsString()).path("data").path("allowed").asBoolean()).isTrue();
        assertThat(json.readTree(otherCashier.getContentAsString()).path("data").path("allowed").asBoolean()).isFalse();
        when(thresholds.resolve(F, key)).thenReturn(Optional.empty());
        priceRoles = "cashier,procurement_manager";
        var expanded = internal.perform(get(path).param("factoryId", F).param("userId", Long.toString(CASHIER))
                .param("role", "cashier").param("spec", "PURCHASE")).andReturn().getResponse();
        assertThat(json.readTree(expanded.getContentAsString()).path("data").path("allowed").asBoolean()).isTrue();
        for (String invalid : List.of("finance:read", "")) {
            assertThat(internal.perform(get(path).param("factoryId", F).param("userId", Long.toString(CASHIER))
                    .param("role", "cashier").param("spec", invalid)).andReturn().getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    void purchasePricesFollowIndependentFactoryPriceGrant() throws Exception {
        priceRoles = DEFAULT_PURCHASE_PRICE_ROLES;
        String trend = "/api/mobile/" + F + "/purchase/price-trend";
        assertThat(poListAmountOrForbidden(CASHIER)).isNull();
        assertThat(poDetailUnitPriceOrForbidden(CASHIER)).isNull();
        assertThat(supplierPrice(CASHIER)).isNull();
        assertThat(body(CASHIER, "/api/mobile/" + F + "/purchase/statistics", 200)
                .at("/data/monthlyPurchaseAmount").isNull()).isTrue();
        assertThat(call(CASHIER, get("/api/mobile/" + F + "/purchase/orders/PO-1/price-comparison"))
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(call(CASHIER, get("/api/mobile/" + F + "/purchase/materials/MAT-A/price-info"))
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(poDetailUnitPrice(FACTORY_ADMIN)).isEqualTo("1.50");
        assertThat(call(CASHIER, get(trend).param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse().getStatus()).isEqualTo(403);
        priceRoles = "cashier,procurement_manager,department_admin";
        assertThat(poListAmount(CASHIER)).isEqualTo("150.00");
        assertThat(poDetailUnitPrice(CASHIER)).isEqualTo("1.50");
        assertThat(call(CASHIER, get(trend).param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse().getStatus()).isEqualTo(200);
        priceRoles = "procurement_manager,department_admin";
        assertThat(poDetailUnitPriceOrForbidden(CASHIER)).isNull();
    }

    // ─── B1 列表合计 / B2 统计 / B3 只给价格的入口 / B4 采购退货 ──────────────────

    @Test
    void listSummaryPurchaseAmountsFollowPurchasePriceGrant() throws Exception {
        assertThat(summaryAmount(SALES, "purchaseOrder")).isEqualByComparingTo("450.00");
        checkDefaultPrices(F, (id, role, visible) -> {
            for (String entity : List.of("purchaseOrder", "returnOrder")) {
                assertThat(summaryCount(id, entity)).isEqualTo(3);
                if (visible) {
                    assertThat(summaryAmount(id, entity)).isEqualByComparingTo("450.00");
                } else {
                    assertThat(summaryAmount(id, entity)).isNull();
                }
            }
        });
        // Mixed returns also require the ordinary price grant.
        priceRoles = "procurement_manager";
        assertThat(summaryAmount(SALES, "purchaseOrder")).isNull();
        assertThat(summaryAmount(SALES, "returnOrder")).isNull();
        priceRoles = "procurement_manager,sales_manager";
        assertThat(summaryAmount(SALES, "purchaseOrder")).isEqualByComparingTo("450.00");
        assertThat(summaryAmount(SALES, "returnOrder")).isEqualByComparingTo("450.00");
    }

    @Test
    void purchaseStatisticsTopLevelAmountIsMasked() throws Exception {
        grant("sales_manager", "report", "r");   // 有统计入口, 没采购读
        String url = "/api/mobile/" + F + "/purchase/statistics";
        assertPrice(body(SALES, url, 200).at("/data/monthlyPurchaseAmount"), true, "450.00");
        checkDefaultPrices(F, (id, role, visible) -> {
            JsonNode stats = body(id, url, 200);
            assertThat(stats.at("/data/monthlyOrderCount").asInt()).isEqualTo(3);
            assertPrice(stats.at("/data/monthlyPurchaseAmount"), visible, "450.00");
        });
    }

    @Test
    void priceOnlyEndpointsReturn403InsteadOfAllNulls() throws Exception {
        String url = "/api/mobile/" + F + "/purchase/orders/PO-1/price-comparison";
        assertPrice(body(FINANCE, url, 200).at("/data/0/currentPrice"), true, "1.50");
        checkDefaultPrices(F, (id, role, visible) -> {
            if (visible) {
                assertPrice(body(id, url, 200).at("/data/0/currentPrice"), true, "1.50");
            } else {
                assertThat(call(id, get(url)).getResponse().getStatus()).isEqualTo(403);
            }
        });
        priceRoles = "procurement_manager";
        assertThat(call(FINANCE, get(url)).getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void purchaseReturnAmountsFollowProcurementRead_salesReturnsKeepTheirOwnRule() throws Exception {
        checkDefaultPrices(F, (id, role, visible) -> {
            JsonNode order = body(id, "/api/mobile/" + F + "/return-orders/RO-P", 200);
            assertPrice(order.at("/data/totalAmount"), visible, "30.00");
            assertPrice(order.at("/data/items/0/unitPrice"), visible, "10.00");
            assertPrice(order.at("/data/items/0/lineAmount"), visible, "30.00");
        });
        priceRoles = "procurement_manager";
        JsonNode purchaseReturn = body(SALES, "/api/mobile/" + F + "/return-orders/RO-P", 200);
        assertThat(purchaseReturn.at("/data/totalAmount").isNull()).isTrue();
        assertThat(purchaseReturn.at("/data/items/0/unitPrice").isNull()).isTrue();
        assertThat(purchaseReturn.at("/data/items/0/lineAmount").isNull()).isTrue();
        JsonNode salesReturn = body(SALES, "/api/mobile/" + F + "/return-orders/RO-S", 200);
        assertThat(salesReturn.at("/data/totalAmount").decimalValue()).isEqualByComparingTo("30.00");
        assertThat(salesReturn.at("/data/items/0/lineAmount").decimalValue()).isEqualByComparingTo("30.00");
        // 采购经理看采购退货
        JsonNode procurementView = body(PROCUREMENT, "/api/mobile/" + F + "/return-orders/RO-P", 200);
        assertThat(procurementView.at("/data/items/0/lineAmount").decimalValue()).isEqualByComparingTo("30.00");
    }

    // ─── 审批速览只给这张单的审批人 ──────────────────────────────────────────────

    @Test
    void approvalViewIsOnlyForApproversOfThatInstance() throws Exception {
        String url = "/api/mobile/" + F + "/purchase/orders/PO-1/approval-view";
        assertThat(body(FINANCE, url, 200).at("/data/totalAmount").decimalValue()).isEqualByComparingTo("150.00");
        // 同是财务经理, 不是这个实例的审批人 (没有待办、没操作过) → 404, 不是拿 PO id 就能读金额
        assertThat(call(FINANCE_OTHER, get(url)).getResponse().getStatus()).isEqualTo(404);
        // 采购经理不是审批人也走不了这条; 他有自己的详情入口
        assertThat(call(PROCUREMENT, get(url)).getResponse().getStatus()).isEqualTo(404);
        MvcResult cashierResult = call(CASHIER, get(url));
        assertThat(cashierResult.getResponse().getStatus()).isIn(403, 404);
        assertThat(cashierResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("150.00", "1.50");
        // 已办的人 (操作过) 照样能看
        assertThat(body(N_FINANCE, "/api/mobile/" + NO_CFG + "/purchase/orders/PO-1/approval-view", 200)
                .at("/data/totalAmount").decimalValue()).isEqualByComparingTo("150.00");
    }

    @Test
    void financeFallbackIsFinanceManagerOnly_notCashier() {
        PriceVisibility pv = new PriceVisibility(permissions);
        assertThat(pv.canView(users.findById(N_FINANCE).orElseThrow(), PriceSensitive.PURCHASE_OR_FINANCE)).isTrue();
        assertThat(pv.canView(users.findById(N_CASHIER).orElseThrow(), PriceSensitive.PURCHASE_OR_FINANCE)).isFalse();
    }

    // ─── 包装换算推导的供应商价 / 批次采购成本 ─────────────────────────────────────

    @Test
    void packagingDerivedSupplierPriceIsOnlyDerivedForPurchaseReaders() throws Exception {
        String url = "/api/mobile/" + F + "/material-packaging/by-material/MAT-A?supplierMaterialId=SM-1";
        checkDefaultPrices(F, (id, role, visible) -> {
            org.mockito.Mockito.clearInvocations(packagingService);
            body(id, url, 200);
            org.mockito.Mockito.verify(packagingService).getByMaterialTypeId(F, "MAT-A", visible ? "SM-1" : null);
            org.mockito.Mockito.verifyNoMoreInteractions(packagingService);
        });
    }

    @Test
    void batchPurchaseCostFollowsProcurementOrFinanceRead_jsonAndExport() throws Exception {
        String url = "/api/mobile/" + F + "/s512-probe/batch";
        JsonNode sales = body(SALES, url, 200);
        assertThat(sales.at("/data/unitPrice").isNull()).isTrue();
        assertThat(sales.at("/data/totalValue").isNull()).isTrue();
        assertThat(sales.at("/data/totalPrice").isNull()).isTrue();
        assertThat(body(FINANCE, url, 200).at("/data/unitPrice").decimalValue()).isEqualByComparingTo("12.50");
        assertThat(body(PROCUREMENT, url, 200).at("/data/totalValue").decimalValue()).isEqualByComparingTo("125.00");

        // Excel 导出同一口径
        PriceMaskResolver resolver = new PriceMaskResolver(mobileForExport, users, permissions);
        for (long id : new long[] {SALES, FINANCE, PROCUREMENT}) {
            UserDTO dto = new UserDTO();
            dto.setId(id);
            when(mobileForExport.getUserFromToken("t" + id)).thenReturn(dto);
        }
        assertThat(exportMasks(resolver, SALES, factoryActor(SALES))).isTrue();
        assertThat(exportMasks(resolver, FINANCE, factoryActor(FINANCE))).isFalse();
        assertThat(exportMasks(resolver, PROCUREMENT, factoryActor(PROCUREMENT))).isFalse();
        // 同编号平台主体 / 没有类型化身份: 不能借财务的采购价授权
        assertThat(exportMasks(resolver, FINANCE,
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, FINANCE, null, "platform_admin"))).isTrue();
        assertThat(exportMasks(resolver, FINANCE, null)).isTrue();
    }

    private AuthenticatedActor factoryActor(long id) {
        User user = users.findById(id).orElseThrow();
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, user.getFactoryId(), user.getRoleCode());
    }

    /** Export runs inside the request JwtAuthInterceptor bound to the same token; mirror that typed identity. */
    private static boolean exportMasks(PriceMaskResolver resolver, long id, AuthenticatedActor actor) {
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            return resolver.shouldMaskPrice("Bearer t" + id, PriceSensitive.PURCHASE_OR_FINANCE);
        }
    }

    /** 让批次 DTO 和批次成本 Map 走真实的 advice 和 Jackson。 */
    @RestController
    static class BatchCostProbeController {
        @GetMapping("/api/mobile/{factoryId}/s512-probe/batch")
        public com.cretas.aims.dto.common.ApiResponse<MaterialBatchDTO> batch() {
            return com.cretas.aims.dto.common.ApiResponse.success(MaterialBatchDTO.builder()
                    .unitPrice(new BigDecimal("12.50")).totalValue(new BigDecimal("125.00"))
                    .totalPrice(new BigDecimal("125.00")).build());
        }

        @BatchCostResponse
        @GetMapping("/api/mobile/{factoryId}/s512-probe/batch-cost")
        public com.cretas.aims.dto.common.ApiResponse<Map<String, Object>> batchCost() {
            Map<String, Object> data = new HashMap<>();
            data.put("materialConsumptions", List.of(new HashMap<>(Map.of("unitPrice", new BigDecimal("12.50")))));
            data.put("unitCost", new BigDecimal("12.50"));
            data.put("totalCost", new BigDecimal("125.00"));
            data.put("laborCost", new BigDecimal("3.00"));
            return com.cretas.aims.dto.common.ApiResponse.success(data);
        }
    }

    @Test
    void emptyFactoryPurchasePriceGrantMasksBatchDerivedPurchaseAmounts() throws Exception {
        String url = "/api/mobile/" + F + "/s512-probe/batch-cost";
        JsonNode visible = body(FINANCE, url, 200).path("data");
        assertThat(visible.at("/materialConsumptions/0/unitPrice").decimalValue()).isEqualByComparingTo("12.50");
        assertThat(visible.path("unitCost").decimalValue()).isEqualByComparingTo("12.50");
        assertThat(visible.path("totalCost").decimalValue()).isEqualByComparingTo("125.00");

        priceRoles = "";
        permissions.invalidateCache();
        JsonNode hidden = body(FINANCE, url, 200).path("data");
        assertThat(hidden.at("/materialConsumptions/0/unitPrice").isNull()).isTrue();
        assertThat(hidden.path("unitCost").isNull()).isTrue();
        assertThat(hidden.path("totalCost").isNull()).isTrue();
        assertThat(hidden.path("laborCost").decimalValue()).isEqualByComparingTo("3.00");
    }

    // ─── #1305 之后的生产残留 (D-S5-05..08), 用真实矩阵角色 ──────────────────────

    @Test
    void inventoryValuationFollowsProcurementOrFinanceRead() throws Exception {
        String url = "/api/mobile/" + F + "/material-batches/inventory/valuation";
        for (long role : new long[] {SALES, PRODUCTION}) {   // 两样都是「-」(原来在旧名单里能读)
            assertThat(callAuth(role, url).getResponse().getStatus()).as("role=%s", role).isEqualTo(403);
        }
        for (long role : new long[] {PROCUREMENT, FINANCE, DEPT_ADMIN}) {
            MvcResult r = callAuth(role, url);
            assertThat(r.getResponse().getStatus()).as("role=%s", role).isEqualTo(200);
            assertThat(json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .at("/data").decimalValue()).isEqualByComparingTo("119084.21");
        }
    }

    @Test
    void stockSummaryValueFollowsProcurementOrFinanceRead() throws Exception {
        String url = "/api/mobile/" + F + "/material-batches/stock-summary";
        JsonNode production = json.readTree(callAuth(PRODUCTION, url).getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(production.at("/data/0/totalQuantity").decimalValue()).isEqualByComparingTo("37.2");
        assertThat(production.at("/data/0/totalValue").isNull()).isTrue();
        assertThat(production.at("/data/0/avgUnitPrice").isNull()).isTrue();
        JsonNode deptAdmin = json.readTree(callAuth(DEPT_ADMIN, url).getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(deptAdmin.at("/data/0/totalValue").decimalValue()).isEqualByComparingTo("297.60");
        assertThat(deptAdmin.at("/data/0/avgUnitPrice").decimalValue()).isEqualByComparingTo("8.00");
    }

    @Test
    void purchaseStatisticsAmountIsVisibleToProcurementReadOnlyRole() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        // department_admin: procurement=r, finance=r (不是读写) —— 原来被 Rule 2b 剥成 null
        JsonNode stats = body(DEPT_ADMIN, "/api/mobile/" + F + "/purchase/statistics", 200);
        assertThat(stats.at("/data/monthlyPurchaseAmount").decimalValue()).isEqualByComparingTo("450.00");
        assertThat(stats.at("/data/monthlyOrderCount").asInt()).isEqualTo(3);
    }

    @Test
    void priceComparisonAcceptsProcurementReadOnly() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        assertThat(body(DEPT_ADMIN, "/api/mobile/" + F + "/purchase/orders/PO-1/price-comparison", 200)
                .at("/data/0/currentPrice").decimalValue()).isEqualByComparingTo("1.50");
        // 只有财务读写、没有采购读: 仍 403
        assertThat(call(FINANCE, get("/api/mobile/" + F + "/purchase/orders/PO-1/price-comparison"))
                .getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void purchasePriceRoleConfigurationIsIsolatedByFactory() throws Exception {
        checkDefaultPrices(F, (id, role, visible) ->
                assertThat(supplierPrice(id)).isEqualTo(visible ? "20.00" : null));
        priceRoles = "procurement_manager";
        assertThat(supplierPrice(FINANCE, F)).isNull();
        assertThat(supplierPrice(PROCUREMENT, F)).isEqualTo("20.00");
        priceRoles = "procurement_manager,cashier";
        assertThat(supplierPrice(CASHIER, F)).isEqualTo("20.00");
        checkDefaultPrices(NO_CFG, (id, role, visible) ->
                assertThat(supplierPrice(id, NO_CFG)).isEqualTo(visible ? "20.00" : null));
        assertThat(supplierPrice(FINANCE, F)).isNull();
        assertThat(supplierPrice(CASHIER, F)).isEqualTo("20.00");
    }

    @Test
    void inquiryAndPurchasePriceListFollowPurchasePriceGrant() throws Exception {
        String quote = "/api/mobile/" + F + "/purchase/inquiry-quotes/IQ1/supplier-prices";
        String list = "/api/mobile/" + F + "/price-lists/PL1";
        checkDefaultPrices(F, (id, role, visible) -> {
            assertPrice(body(id, quote, 200).at("/data/0/unitPrice"), visible, "17.00");
            if (visible) {
                assertPrice(body(id, list, 200).at("/data/items/0/standardPrice"), true, "19.00");
            } else {
                var response = call(id, get(list)).getResponse();
                assertThat(response.getStatus()).isIn(403, 200);
                if (response.getStatus() == 200) {
                    assertPrice(json.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                            .at("/data/items/0/standardPrice"), false, "19.00");
                }
            }
        });
        priceRoles = "procurement_manager";
        assertPrice(body(DEPT_ADMIN, quote, 200).at("/data/0/unitPrice"), false, "17.00");
        // Price-list admission also permits a sales amount grant; use it to exercise a
        // caller who can enter the shared catalog but cannot view purchase prices.
        salesAmountRoles = "department_admin";
        assertThat(body(DEPT_ADMIN, list, 200).at("/data/items/0/standardPrice").isNull()).isTrue();
        JsonNode visibleList = body(PROCUREMENT, list, 200);
        assertThat(visibleList.at("/data/items/0/standardPrice").decimalValue()).as(visibleList.toString()).isEqualByComparingTo("19.00");
    }

    @Test
    void emptyPurchasePriceRoleConfigurationHidesManagerOrderPrice() throws Exception {
        priceRoles = "";
        assertThat(poDetailUnitPriceOrForbidden(PROCUREMENT)).isNull();
    }

    @Test
    void financeWithPurchasePriceAndModuleAccessSeesAllFourPriceEntries() throws Exception {
        grant("finance_manager", "procurement", "r");
        priceRoles = "procurement_manager,finance_manager";
        when(purchaseService.getMaterialPriceInfo(eq(F), eq("MAT-A"), any()))
                .thenReturn(MaterialPriceComparisonDTO.builder().currentPrice(new BigDecimal("2.50")).build());
        var row = new com.cretas.aims.service.inventory.PurchasePriceTrendService.Row(
                "MAT-A", "料", "kg", "kg", "2026-10", BigDecimal.ONE,
                new BigDecimal("3.50"), 1, 1, 0);
        when(priceTrend.trend(eq(F), any(), any(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.nullable(List.class)))
                .thenReturn(List.of(row));
        String base = "/api/mobile/" + F + "/purchase";
        assertThat(body(FINANCE, base + "/orders/PO-1/price-comparison", 200)
                .at("/data/0/currentPrice").decimalValue()).isEqualByComparingTo("1.50");
        assertThat(body(FINANCE, base + "/materials/MAT-A/price-info?currentPrice=1", 200)
                .at("/data/currentPrice").decimalValue()).isEqualByComparingTo("2.50");
        assertThat(body(FINANCE, base + "/price-trend?from=2026-10-01&to=2026-10-31", 200)
                .at("/data/0/weightedAveragePrice").decimalValue()).isEqualByComparingTo("3.50");
        assertThat(poDetailUnitPrice(FINANCE)).isEqualTo("1.50");
    }

    private MvcResult callAuth(long userId, String url) throws Exception {
        return call(userId, get(url).header("Authorization", "Bearer t" + userId));
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private void grant(String role, String module, String level) {
        Map<String, String> levels = override.computeIfAbsent(role, r -> new HashMap<>());
        if (level == null) {
            levels.remove(module);
        } else {
            levels.put(module, level);
        }
        permissions.invalidateCache();
    }

    private BigDecimal summaryAmount(long userId, String entity) throws Exception {
        JsonNode stats = summary(userId, entity);
        for (JsonNode s : stats) {
            if ("合计金额".equals(s.path("label").asText())) {
                return s.path("value").isNull() ? null : s.path("value").decimalValue();
            }
        }
        throw new AssertionError("sumAmount stat missing: " + stats);
    }

    private int summaryCount(long userId, String entity) throws Exception {
        for (JsonNode s : summary(userId, entity)) {
            if ("单数".equals(s.path("label").asText())) return s.path("value").asInt();
        }
        throw new AssertionError("count stat missing");
    }

    private JsonNode summary(long userId, String entity) throws Exception {
        MvcResult r = call(userId, post("/api/mobile/" + F + "/list-summary/" + entity)
                .contentType(MediaType.APPLICATION_JSON).content("{}"));
        String text = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).at("/data/stats");
    }

    private String supplierPrice(long userId) throws Exception {
        return supplierPrice(userId, F);
    }

    private String supplierPrice(long userId, String factoryId) throws Exception {
        JsonNode node = body(userId, "/api/mobile/" + factoryId + "/suppliers/SUP-1/materials", 200)
                .at("/data/0/defaultPurchasePrice");
        return node.isNull() || node.isMissingNode() ? null : node.decimalValue().setScale(2).toPlainString();
    }

    private String poListAmount(long userId) throws Exception {
        String v = poListAmountOrForbidden(userId);
        assertThat(v).isNotNull().isNotEqualTo("403");
        return v;
    }

    private String poListAmountOrForbidden(long userId) throws Exception {
        MvcResult r = call(userId, get("/api/mobile/" + F + "/purchase/orders"));
        if (r.getResponse().getStatus() == 403) return "403";
        JsonNode node = json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .at("/data/content/0/totalAmount");
        return node.isNull() || node.isMissingNode() ? null : node.decimalValue().setScale(2).toPlainString();
    }

    private String poDetailUnitPrice(long userId) throws Exception {
        String v = poDetailUnitPriceOrForbidden(userId);
        assertThat(v).isNotNull().isNotEqualTo("403");
        return v;
    }

    private String poDetailUnitPriceOrForbidden(long userId) throws Exception {
        MvcResult r = call(userId, get("/api/mobile/" + F + "/purchase/orders/PO-1"));
        if (r.getResponse().getStatus() == 403) return "403";
        JsonNode root = json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode total = root.at("/data/totalAmount");
        JsonNode node = root.at("/data/items/0/unitPrice");
        // 详情里订单总额、行单价、行小计 (Jackson getter) 必须同进同出
        JsonNode lineAmount = root.at("/data/items/0/lineAmountWithTax");
        assertThat(total.isNull() || total.isMissingNode()).isEqualTo(node.isNull() || node.isMissingNode());
        assertThat(lineAmount.isNull() || lineAmount.isMissingNode()).isEqualTo(node.isNull() || node.isMissingNode());
        return node.isNull() || node.isMissingNode() ? null : node.decimalValue().setScale(2).toPlainString();
    }

    private JsonNode body(long userId, String url, int expectStatus) throws Exception {
        MvcResult r = call(userId, get(url));
        String text = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(text).isEqualTo(expectStatus);
        return json.readTree(text);
    }

    @Test
    void priceTrendAndCsvUseConfiguredProcurementVisibility() throws Exception {
        priceRoles = "procurement_manager,department_admin";
        String url = "/api/mobile/" + F + "/purchase/price-trend";
        when(priceTrend.exportCsv(List.of())).thenReturn("sentinel".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(call(FINANCE, get(url).param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(call(FINANCE, get(url + "/export").param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse().getStatus()).isEqualTo(403);
        assertThat(call(DEPT_ADMIN, get(url).param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse().getStatus()).isEqualTo(200);
        var csv = call(DEPT_ADMIN, get(url + "/export").param("from", "2026-10-01").param("to", "2026-10-31"))
                .getResponse();
        assertThat(csv.getStatus()).isEqualTo(200);
        assertThat(csv.getContentType()).startsWith("text/csv");
        assertThat(csv.getContentAsString()).isEqualTo("sentinel");
    }

    @Test
    void customerPriceOverviewUsesConfiguredSalesAmount() throws Exception {
        String url = "/api/mobile/" + F + "/customer-prices";
        // Keep menu access unchanged while toggling the independent amount grant.
        salesAmountRoles = "";
        assertTradeAmounts(body(SALES, url, 200).at("/data/content/0"), "customerId", "C1",
                Map.of("standardPrice", "10", "latestTradedPrice", "11", "averageTradedPrice", "12"), false);
        salesAmountRoles = "sales_manager";
        assertTradeAmounts(body(SALES, url, 200).at("/data/content/0"), "customerId", "C1",
                Map.of("standardPrice", "10", "latestTradedPrice", "11", "averageTradedPrice", "12"), true);
    }

    @Test
    void customerStatisticsMasksContractAndCompatibilityAmountsTogether() throws Exception {
        String url = "/api/mobile/" + F + "/customers/C1/statistics";
        var amounts = Map.of("contractAmount", "60", "totalSales", "60", "averageOrderValue", "30");
        grant("sales_manager", "sales", "r");
        assertTradeAmounts(body(SALES, url, 200).path("data"), "customerId", "C1", amounts, true);
        salesAmountRoles = "";
        JsonNode hidden = body(SALES, url, 200).path("data");
        assertTradeAmounts(hidden, "customerId", "C1", amounts, false);
        assertThat(hidden.path("totalOrders").asInt()).isEqualTo(2);
        grant("sales_manager", "sales", "-");
        grant("sales_manager", "finance", "r");
        assertTradeAmounts(body(SALES, url, 200).path("data"), "customerId", "C1", amounts, true);
    }

    @Test
    void supplierStatisticsKeepsTheDistinctProcurementAndPayablesRules() throws Exception {
        String url = "/api/mobile/" + F + "/suppliers/SUP-1/statistics";
        var purchasing = Map.of("purchaseAmount", "60", "totalAmount", "60",
                "pendingReceiptAmount", "20", "pendingInvoiceAmount", "50");
        var payables = Map.of("pendingPayable", "35", "paidAmount", "15");
        checkDefaultPrices(F, (id, role, visible) ->
                assertTradeAmounts(body(id, url, 200).path("data"), "supplierId", "SUP-1", purchasing, visible));
        priceRoles = "procurement_manager";
        // Finance read alone grants neither amount group. Toggle each grant independently.
        JsonNode readOnly = body(DEPT_ADMIN, url, 200).path("data");
        assertTradeAmounts(readOnly, "supplierId", "SUP-1", purchasing, false);
        assertTradeAmounts(readOnly, "supplierId", "SUP-1", payables, false);
        arApRoles = "department_admin";
        JsonNode visible = body(DEPT_ADMIN, url, 200).path("data");
        assertTradeAmounts(visible, "supplierId", "SUP-1", purchasing, false);
        assertTradeAmounts(visible, "supplierId", "SUP-1", payables, true);
        priceRoles = "procurement_manager,department_admin";
        assertTradeAmounts(body(DEPT_ADMIN, url, 200).path("data"), "supplierId", "SUP-1", purchasing, true);
        assertTradeAmounts(body(DEPT_ADMIN, url, 200).path("data"), "supplierId", "SUP-1", payables, true);
        arApRoles = null;
        JsonNode purchaseOnly = body(DEPT_ADMIN, url, 200).path("data");
        assertTradeAmounts(purchaseOnly, "supplierId", "SUP-1", purchasing, true);
        assertTradeAmounts(purchaseOnly, "supplierId", "SUP-1", payables, false);

        arApRoles = "department_admin";
        grant("department_admin", "procurement", "-");
        priceRoles = "procurement_manager";
        JsonNode financeOnly = body(DEPT_ADMIN, url, 200).path("data");
        assertTradeAmounts(financeOnly, "supplierId", "SUP-1", purchasing, false);
        assertTradeAmounts(financeOnly, "supplierId", "SUP-1", payables, true);

        grant("warehouse_manager", "procurement", null);
        JsonNode hidden = body(WAREHOUSE, url, 200).path("data");
        assertTradeAmounts(hidden, "supplierId", "SUP-1", purchasing, false);
        assertTradeAmounts(hidden, "supplierId", "SUP-1", payables, false);
    }

    @Test
    void receivableItemsExposeAmountsToConfiguredFinanceReadOnly() throws Exception {
        String url = "/api/mobile/" + F + "/finance/receivable-items";
        var amounts = Map.of("amount", "60", "settledAmount", "20", "outstandingAmount", "40");
        grant("procurement_manager", "finance", "-");
        body(PROCUREMENT, url, 403);
        grant("procurement_manager", "finance", "r");
        JsonNode visible = body(PROCUREMENT, url, 200).at("/data/content/0");
        assertTradeAmounts(visible, "id", "AR-1", amounts, true);
        assertThat(visible.path("overdue").asBoolean()).isTrue();
        grant("procurement_manager", "finance", "-");
        body(PROCUREMENT, url, 403);
    }

    private static void assertTradeAmounts(JsonNode row, String idField, String id,
                                           Map<String, String> expected, boolean visible) {
        assertThat(row.path(idField).asText()).isEqualTo(id);
        expected.forEach((key, amount) -> {
            JsonNode node = row.path(key);
            if (visible) {
                assertThat(node.isNumber()).as(key).isTrue();
                assertThat(node.decimalValue()).as(key).isEqualByComparingTo(amount);
            } else {
                assertThat(node.isNull()).as(key).isTrue();
            }
        });
    }

    private MvcResult call(long userId, MockHttpServletRequestBuilder request) throws Exception {
        request.requestAttr("userId", userId);
        users.findById(userId).ifPresent(user -> request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, user.getFactoryId(), user.getRoleCode())));
        return mvc.perform(request).andReturn();
    }

    private void user(long id, String factoryId, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(factoryId);
        u.setUsername("s512-" + role + "-" + id);
        u.setRoleCode(role);
        u.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(u));
        org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(id, factoryId)).thenReturn(Optional.of(u));
    }

    private static PurchaseOrder order() {
        PurchaseOrder po = new PurchaseOrder();
        po.setId("PO-1");
        po.setFactoryId(F);
        po.setOrderNumber("CG-S512");
        po.setTotalAmount(new BigDecimal("150.00"));
        po.setTaxAmount(new BigDecimal("0.00"));
        PurchaseOrderItem item = new PurchaseOrderItem();
        item.setId(11L);
        item.setPurchaseOrderId("PO-1");
        item.setMaterialTypeId("MAT-A");
        item.setQuantity(new BigDecimal("100"));
        item.setUnit("kg");
        item.setUnitPrice(new BigDecimal("1.50"));
        item.setPriceSource("手改");
        item.setReferencePriceListId("PL-1");
        item.setReferencePriceListName("年度采购价");
        item.setTaxRate(BigDecimal.ZERO);
        po.setItems(new ArrayList<>(List.of(item)));
        return po;
    }

    private static ReturnOrder returnOrder(ReturnType type) {
        ReturnOrder ro = new ReturnOrder();
        ro.setId(type == ReturnType.PURCHASE_RETURN ? "RO-P" : "RO-S");
        ro.setFactoryId(F);
        ro.setReturnType(type);
        ro.setTotalAmount(new BigDecimal("30.00"));
        ro.setTaxAmount(BigDecimal.ZERO);
        ReturnOrderItem item = new ReturnOrderItem();
        item.setId(21L);
        item.setQuantity(new BigDecimal("3"));
        item.setUnitPrice(new BigDecimal("10.00"));
        ro.setItems(new ArrayList<>(List.of(item)));
        return ro;
    }
}
