package com.cretas.aims.controller.inventory;

import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import com.cretas.aims.repository.BusinessLinkRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.inventory.SalesPriceAdjustmentService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.pricing.EstimatePriceCheckService;
import com.cretas.aims.service.pricing.GrossMarginRedlineService;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.product.impl.ProductPackagingSpecServiceImpl;
import com.cretas.aims.service.unit.TestUnitContractFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.InjectMocks;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("Sales finished-goods price isolation")
class SalesFinishedGoodsPriceContractTest {

    /** 直接调 controller 绕过了 PriceSensitiveContextFilter 的 finally 清理: 不清会把「隐藏价格」留在 surefire 共用线程上,
     *  污染同一 fork 里后续的 PriceSensitiveContextScopeContractTest (CI 分片 3/4 实测, 泄漏探针定位)。 */
    @org.junit.jupiter.api.AfterEach
    void clearPriceContext() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }

    @Mock private SalesService salesService;
    @Mock private MobileService mobileService;
    @Mock private PermissionService permissionService;
    @Mock private UserRepository userRepository;
    @Mock private SalesOrderRepository salesOrderRepository;
    @Mock private BusinessLinkRepository businessLinkRepository;
    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    @Mock private GrossMarginRedlineService grossMarginRedlineService;
    @Mock private EstimatePriceCheckService estimatePriceCheckService;
    @Mock private SalesPriceAdjustmentService priceAdjustmentService;
    @Mock private ProductPackagingSpecService productPackagingSpecService;
    @Mock private ProductPackagingSpecRepository productPackagingSpecRepository;
    @Mock private Factory factory;
    @Mock private ProductType productType;

    @InjectMocks private PriceFieldResponseAdvice advice;

    private FinishedGoodsBatch source;
    private SalesController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        controller = new SalesController(
                salesService,
                mobileService,
                permissionService,
                userRepository,
                salesOrderRepository,
                businessLinkRepository,
                productTypeRepository,
                finishedGoodsBatchRepository,
                grossMarginRedlineService,
                estimatePriceCheckService,
                priceAdjustmentService,
                productPackagingSpecService);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(
                        new ObjectMapper().registerModule(new JavaTimeModule())))
                .build();

        source = org.mockito.Mockito.spy(sampleBatch());
        source.setFactory(factory);
        source.setProductType(productType);
    }

    @Test
    void allBatchRoutesReturnSameLocalized404ForForeignAndMissing() throws Exception {
        var service = new SalesServiceImpl(null, null, null, finishedGoodsBatchRepository, null,
                productTypeRepository, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(new SalesController(service, mobileService, permissionService,
                        userRepository, salesOrderRepository, businessLinkRepository, productTypeRepository,
                        finishedGoodsBatchRepository, grossMarginRedlineService, estimatePriceCheckService,
                        priceAdjustmentService, productPackagingSpecService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var json = new ObjectMapper();
        for (String lang : List.of("zh-CN", "en-US", "it-IT")) {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(lang)) {
                for (int route = 0; route < 4; route++) {
                    var bodies = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                    for (String id : List.of("foreign", "missing")) {
                        String path = "/api/mobile/F007/sales/finished-goods/" + id;
                        var request = switch (route) {
                            case 0 -> get(path);
                            case 1 -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path)
                                    .contentType("application/json").content("{}");
                            case 2 -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path + "/adjust")
                                    .contentType("application/json").content("{\"adjustmentQuantity\":1,\"reason\":\"test\",\"referenceType\":\"OTHER\"}");
                            default -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path + "/void");
                        };
                        String body = mvc.perform(request.header("Authorization", "Bearer test"))
                                .andExpect(status().isNotFound()).andReturn().getResponse()
                                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                        var node = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(body);
                        node.remove("timestamp");
                        org.assertj.core.api.Assertions.assertThat(node.path("message").asText())
                                .isEqualTo(com.cretas.aims.i18n.ErrorMessages.textIn(lang, "finishedGoods.notFound"));
                        bodies.add(node);
                    }
                    org.assertj.core.api.Assertions.assertThat(bodies.get(0)).isEqualTo(bodies.get(1));
                }
            }
        }
    }

    @Test
    void returnsOnlyCurrentFactoryAdjustmentsFromTheFinishedGoodsReadRoute() throws Exception {
        var logs = mock(FinishedGoodsAdjustmentLogRepository.class);
        var service = new SalesServiceImpl(salesOrderRepository,
                mock(com.cretas.aims.repository.inventory.SalesOrderItemRepository.class),
                mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class),
                finishedGoodsBatchRepository, mock(com.cretas.aims.repository.CustomerRepository.class),
                productTypeRepository, mock(com.cretas.aims.service.finance.ArApService.class),
                mock(org.springframework.context.ApplicationEventPublisher.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "finishedGoodsAdjustmentLogRepository", logs);
        var mvc = MockMvcBuilders.standaloneSetup(new SalesController(service, mobileService, permissionService,
                        userRepository, salesOrderRepository, businessLinkRepository, productTypeRepository,
                        finishedGoodsBatchRepository, grossMarginRedlineService, estimatePriceCheckService,
                        priceAdjustmentService, productPackagingSpecService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(finishedGoodsBatchRepository.existsByIdAndFactoryId("QA-FG", "F006")).thenReturn(true);
        when(logs.findByFactoryIdAndBatchIdOrderByCreatedAtDescIdDesc("F006", "QA-FG")).thenReturn(List.of(
                FinishedGoodsAdjustmentLog.builder().factoryId("F006").batchId("QA-FG").reason("QA-count")
                        .adjustmentQuantity(new BigDecimal("-2.5")).beforeProduced(new BigDecimal("8"))
                        .afterProduced(new BigDecimal("5.5")).build()));

        mvc.perform(get("/api/mobile/F006/sales/finished-goods/QA-FG/adjustments")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].reason").value("QA-count"))
                .andExpect(jsonPath("$.data[0].adjustmentQuantity").value(-2.5));
        // 别厂编号与真不存在的编号: 状态码和响应体逐字相同, 都不读调整记录。
        String foreign = mvc.perform(get("/api/mobile/F007/sales/finished-goods/QA-FG/adjustments"))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        String missing = mvc.perform(get("/api/mobile/F007/sales/finished-goods/QA-MISSING/adjustments"))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        // 响应体除了每次请求都不同的 timestamp 之外逐字段相同 (timestamp 两边都必须在, 只是值不比)。
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var foreignBody = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(foreign);
        var missingBody = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(missing);
        org.assertj.core.api.Assertions.assertThat(foreignBody.remove("timestamp")).isNotNull();
        org.assertj.core.api.Assertions.assertThat(missingBody.remove("timestamp")).isNotNull();
        org.assertj.core.api.Assertions.assertThat(foreignBody).isEqualTo(missingBody);
        org.assertj.core.api.Assertions.assertThat(foreign).doesNotContain("QA-FG");
        verify(logs).findByFactoryIdAndBatchIdOrderByCreatedAtDescIdDesc("F006", "QA-FG");
        org.mockito.Mockito.verifyNoMoreInteractions(logs);
    }

    @Test
    @DisplayName("viewer sees null prices on both finished-goods read routes without mutating service source")
    void viewerPricesAreNullAndSourceIsUnchanged() throws Exception {
        User viewer = new User();
        viewer.setId(10L);
        org.mockito.Mockito.lenient().when(userRepository.findById(10L)).thenReturn(Optional.of(viewer));
        org.mockito.Mockito.lenient().when(userRepository.findByIdAndFactoryId(10L, "F006")).thenReturn(Optional.of(viewer));
        when(permissionService.hasPermission(eq(viewer), eq(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)))
                .thenReturn(false);
        when(permissionService.hasPermission(eq(viewer), eq(PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)))
                .thenReturn(false);

        when(salesService.getFinishedGoodsBatches("F006", 1, 20))
                .thenReturn(PageResponse.of(List.of(source), 1, 20, 1L));
        when(salesService.getAvailableBatches("F006", "PT-1", null))
                .thenReturn(List.of(source));
        when(salesService.getFinishedGoodsBatchById("F006", "FGB-1"))
                .thenReturn(source);

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods").requestAttr("userId", 10L)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 10L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.size").value(20))
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].unitPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.content[0].unitCost").value(nullValue()))
                .andExpect(jsonPath("$.data.content[0].producedQuantity").value(37.0))
                .andExpect(jsonPath("$.data.content[0].storageLocation").value("WH-LOG"));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/available")
                        .param("productTypeId", "PT-1")
                        .requestAttr("userId", 10L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 10L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].unitPrice").value(nullValue()))
                .andExpect(jsonPath("$.data[0].unitCost").value(nullValue()))
                .andExpect(jsonPath("$.data[0].availableQuantity").value(31.0));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/FGB-1")
                        .requestAttr("userId", 10L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 10L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value(nullValue()))
                .andExpect(jsonPath("$.data.unitCost").value(nullValue()))
                .andExpect(jsonPath("$.data.producedQuantity").value(37.0));

        verify(source, never()).getFactory();
        verify(source, never()).getProductType();
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("12.34"), source.getUnitPrice());
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("8.76"), source.getUnitCost());
        org.junit.jupiter.api.Assertions.assertSame(factory, source.getFactory());
        org.junit.jupiter.api.Assertions.assertSame(productType, source.getProductType());
    }

    @Test
    @DisplayName("price-view role keeps non-zero prices on both routes")
    void priceViewRoleKeepsNonZeroPrices() throws Exception {
        User allowed = new User();
        allowed.setId(11L);
        org.mockito.Mockito.lenient().when(userRepository.findById(11L)).thenReturn(Optional.of(allowed));
        org.mockito.Mockito.lenient().when(userRepository.findByIdAndFactoryId(11L, "F006")).thenReturn(Optional.of(allowed));
        when(permissionService.hasPermission(eq(allowed), eq(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)))
                .thenReturn(true);
        when(permissionService.hasPermission(eq(allowed), eq(PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)))
                .thenReturn(true);

        FinishedGoodsBatch priced = sampleBatch();
        when(salesService.getFinishedGoodsBatches("F006", 1, 20))
                .thenReturn(PageResponse.of(List.of(priced), 1, 20, 1L));
        when(salesService.getAvailableBatches("F006", "PT-1", "WH-LOG"))
                .thenReturn(List.of(priced));
        when(salesService.getFinishedGoodsBatchById("F006", "FGB-1"))
                .thenReturn(priced);

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods")
                        .requestAttr("userId", 11L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 11L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].unitPrice").value(12.34))
                .andExpect(jsonPath("$.data.content[0].unitCost").value(8.76));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/available")
                        .param("productTypeId", "PT-1")
                        .param("sourceWarehouseCode", "WH-LOG")
                        .requestAttr("userId", 11L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 11L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].unitPrice").value(12.34))
                .andExpect(jsonPath("$.data[0].unitCost").value(8.76));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/FGB-1")
                        .requestAttr("userId", 11L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 11L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value(12.34))
                .andExpect(jsonPath("$.data.unitCost").value(8.76));
    }

    @Test
    @DisplayName("price-view role keeps zero prices on both routes")
    void priceViewRoleKeepsZeroPrices() throws Exception {
        User allowed = new User();
        allowed.setId(12L);
        org.mockito.Mockito.lenient().when(userRepository.findById(12L)).thenReturn(Optional.of(allowed));
        org.mockito.Mockito.lenient().when(userRepository.findByIdAndFactoryId(12L, "F006")).thenReturn(Optional.of(allowed));
        when(permissionService.hasPermission(eq(allowed), eq(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)))
                .thenReturn(true);
        when(permissionService.hasPermission(eq(allowed), eq(PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)))
                .thenReturn(true);

        FinishedGoodsBatch zero = sampleBatch();
        zero.setUnitPrice(BigDecimal.ZERO);
        zero.setUnitCost(BigDecimal.ZERO);
        when(salesService.getFinishedGoodsBatches("F006", 1, 20))
                .thenReturn(PageResponse.of(List.of(zero), 1, 20, 1L));
        when(salesService.getAvailableBatches("F006", "PT-1", null))
                .thenReturn(List.of(zero));
        when(salesService.getFinishedGoodsBatchById("F006", "FGB-1"))
                .thenReturn(zero);

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods")
                        .requestAttr("userId", 12L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 12L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].unitPrice").value(0))
                .andExpect(jsonPath("$.data.content[0].unitCost").value(0));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/available")
                        .param("productTypeId", "PT-1")
                        .requestAttr("userId", 12L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 12L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].unitPrice").value(0))
                .andExpect(jsonPath("$.data[0].unitCost").value(0));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods/FGB-1")
                        .requestAttr("userId", 12L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 12L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value(0))
                .andExpect(jsonPath("$.data.unitCost").value(0));
    }

    @Test
    @DisplayName("finished-goods list enriches a blank snapshot from the same-factory product name")
    void listEnrichesBlankProductNameWithoutMutatingSource() throws Exception {
        source.setProductName(null);
        FinishedGoodsBatch preserved = sampleBatch();
        preserved.setId("FGB-2");
        preserved.setProductTypeId("PT-2");
        preserved.setProductName("已存快照名称");
        FinishedGoodsBatch missing = sampleBatch();
        missing.setId("FGB-3");
        missing.setProductTypeId("PT-MISSING");
        missing.setProductName(null);
        when(salesService.getFinishedGoodsBatches("F006", 1, 20))
                .thenReturn(PageResponse.of(List.of(source, preserved, missing), 1, 20, 3L));
        ProductType resolved = new ProductType();
        resolved.setId("PT-1");
        resolved.setName("同厂成品名称");
        ProductType conflicting = new ProductType();
        conflicting.setId("PT-2");
        conflicting.setName("目录新名称");
        when(productTypeRepository.findByFactoryIdAndIdIn(
                "F006", Set.of("PT-1", "PT-2", "PT-MISSING")))
                .thenReturn(List.of(resolved, conflicting));

        mockMvc.perform(get("/api/mobile/F006/sales/finished-goods")
                        .requestAttr("userId", 10L)
                                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 10L, "F006", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].productTypeId").value("PT-1"))
                .andExpect(jsonPath("$.data.content[0].productName").value("同厂成品名称"))
                .andExpect(jsonPath("$.data.content[1].productTypeId").value("PT-2"))
                .andExpect(jsonPath("$.data.content[1].productName").value("已存快照名称"))
                .andExpect(jsonPath("$.data.content[2].productTypeId").value("PT-MISSING"))
                .andExpect(jsonPath("$.data.content[2].productName").value(nullValue()));

        verify(productTypeRepository, times(1)).findByFactoryIdAndIdIn(
                "F006", Set.of("PT-1", "PT-2", "PT-MISSING"));
        org.junit.jupiter.api.Assertions.assertNull(source.getProductName());
        org.junit.jupiter.api.Assertions.assertSame(productType, source.getProductType());
        org.junit.jupiter.api.Assertions.assertEquals("已存快照名称", preserved.getProductName());
        org.junit.jupiter.api.Assertions.assertNull(missing.getProductName());
    }

    @Test
    @DisplayName("all write responses also use detached copies")
    void writeRoutesDoNotExposeOrMutateServiceEntity() {
        when(mobileService.getUserFromToken("token"))
                .thenReturn(UserDTO.builder().id(99L).build());
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber("F006", "OPEN-1"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", "F006"))
                .thenReturn(Optional.of(productType));
        when(productPackagingSpecService.resolveOpeningSelection(any(), any(), any(), any()))
                .thenReturn(ProductPackagingSpecService.PackagingSelection.none());
        when(salesService.createOpeningFinishedGoodsBatch(eq("F006"), any(FinishedGoodsBatch.class), eq(99L)))
                .thenReturn(source);
        when(salesService.editFinishedGoodsBatch(eq("F006"), eq("FGB-1"), any(), eq(99L)))
                .thenReturn(source);
        when(salesService.adjustFinishedGoodsQuantity(eq("F006"), eq("FGB-1"), any(), eq(99L)))
                .thenReturn(source);

        ApiResponse<FinishedGoodsBatch> opening = controller.createOpeningFinishedGoods(
                "F006",
                "Bearer token",
                new SalesController.OpeningFinishedGoodsRequest(
                        "PT-1", "OPEN-1", new BigDecimal("37"), "kg",
                        null, java.time.LocalDate.of(2026, 10, 4), null,
                        null, null, null));
        verify(productPackagingSpecService).resolveOpeningSelection("F006", "PT-1", "kg", null);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", 99L);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 99L, "F006", null));
        ApiResponse<FinishedGoodsBatch> edit = controller.editFinishedGoods(
                "F006", "FGB-1", "Bearer token",
                new com.cretas.aims.dto.inventory.EditFinishedGoodsRequest(
                        "edited", "WH-LOG", null, new BigDecimal("12.34")), request);
        ApiResponse<FinishedGoodsBatch> adjust = controller.adjustFinishedGoods(
                "F006", "FGB-1", "Bearer token",
                new com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest(
                        new BigDecimal("1"), "test", 
                        com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest.ReferenceType.OTHER), request);

        for (ApiResponse<FinishedGoodsBatch> response : List.of(opening, edit, adjust)) {
            org.junit.jupiter.api.Assertions.assertNotSame(source, response.getData());
            org.junit.jupiter.api.Assertions.assertNull(response.getData().getFactory());
            org.junit.jupiter.api.Assertions.assertNull(response.getData().getProductType());
            org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("12.34"), response.getData().getUnitPrice());
            org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("8.76"), response.getData().getUnitCost());
        }
        org.junit.jupiter.api.Assertions.assertSame(factory, source.getFactory());
        org.junit.jupiter.api.Assertions.assertSame(productType, source.getProductType());
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("12.34"), source.getUnitPrice());
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("8.76"), source.getUnitCost());
    }

    @Test
    @DisplayName("opening controller resolves base-unit packaging and preserves quantity plus snapshot")
    void openingUsesRealResolverForBaseUnitSnapshot() {
        ProductPackagingSpec spec = new ProductPackagingSpec();
        spec.setId("SPEC-8");
        spec.setFactoryId("F006");
        spec.setProductTypeId("PT-1");
        spec.setName("8盒/箱");
        spec.setPackageUnit("箱");
        spec.setBaseUnit("盒");
        spec.setConversionFactor(new BigDecimal("8"));
        spec.setActive(true);
        spec.setSortOrder(0);
        when(productPackagingSpecRepository.findByFactoryIdAndProductTypeIdAndActiveTrueOrderBySortOrderAscCreatedAtAsc(
                "F006", "PT-1")).thenReturn(List.of(spec));
        when(productPackagingSpecRepository.findByIdAndFactoryIdAndProductTypeIdAndActiveTrue(
                "SPEC-8", "F006", "PT-1")).thenReturn(Optional.of(spec));
        when(mobileService.getUserFromToken("token"))
                .thenReturn(UserDTO.builder().id(99L).build());
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber("F006", "OPEN-16"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", "F006"))
                .thenReturn(Optional.of(productType));
        when(salesService.createOpeningFinishedGoodsBatch(eq("F006"), any(FinishedGoodsBatch.class), eq(99L)))
                .thenAnswer(invocation -> invocation.getArgument(1));

        ProductPackagingSpecService realResolver = new ProductPackagingSpecServiceImpl(
                productPackagingSpecRepository,
                productTypeRepository,
                TestUnitContractFactory.contract());
        SalesController realResolverController = new SalesController(
                salesService, mobileService, permissionService, userRepository, salesOrderRepository,
                businessLinkRepository, productTypeRepository, finishedGoodsBatchRepository,
                grossMarginRedlineService, estimatePriceCheckService, priceAdjustmentService, realResolver);

        realResolverController.createOpeningFinishedGoods(
                "F006", "Bearer token",
                new SalesController.OpeningFinishedGoodsRequest(
                        "PT-1", "OPEN-16", new BigDecimal("16"), "盒", "SPEC-8",
                        java.time.LocalDate.of(2026, 10, 24), null, null, null, null));

        org.mockito.ArgumentCaptor<FinishedGoodsBatch> captured =
                org.mockito.ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        verify(salesService).createOpeningFinishedGoodsBatch(eq("F006"), captured.capture(), eq(99L));
        FinishedGoodsBatch batch = captured.getValue();
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("16"), batch.getProducedQuantity());
        org.junit.jupiter.api.Assertions.assertEquals("盒", batch.getUnit());
        org.junit.jupiter.api.Assertions.assertEquals("SPEC-8", batch.getPackagingSpecId());
        org.junit.jupiter.api.Assertions.assertEquals("8盒/箱", batch.getPackagingSpecName());
        org.junit.jupiter.api.Assertions.assertEquals("箱", batch.getPackagingUnit());
        org.junit.jupiter.api.Assertions.assertEquals("盒", batch.getPackagingBaseUnit());
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("8"), batch.getPackagingFactor());
    }

    private FinishedGoodsBatch sampleBatch() {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId("FGB-1");
        batch.setFactoryId("F006");
        batch.setBatchNumber("FG-2026-001");
        batch.setProductTypeId("PT-1");
        batch.setProductName("finished");
        batch.setProducedQuantity(new BigDecimal("37.0000"));
        batch.setShippedQuantity(new BigDecimal("2.0000"));
        batch.setReservedQuantity(new BigDecimal("4.0000"));
        batch.setUnit("kg");
        batch.setUnitPrice(new BigDecimal("12.34"));
        batch.setUnitCost(new BigDecimal("8.76"));
        batch.setStorageLocation("WH-LOG");
        return batch;
    }
}
