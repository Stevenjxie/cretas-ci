package com.cretas.aims.controller.inventory;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.controller.sales.CustomerPriceListController;
import com.cretas.aims.service.inventory.TradeJpaQueryTestSupport;

import com.cretas.aims.dto.inventory.CreatePriceListRequest;
import com.cretas.aims.dto.inventory.CustomerPriceItemView;
import com.cretas.aims.dto.inventory.UpdatePriceListRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.PriceList;
import com.cretas.aims.entity.inventory.PriceListItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.inventory.PriceListItemRepository;
import com.cretas.aims.repository.inventory.PriceListRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.CustomerPriceListService;
import com.cretas.aims.utils.FactoryAccessValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 价格表更新 / 启停 / 条目增删改 (G5): 真实 JPA Context + 真实 Repository. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class PriceListControllerUpdateRepositoryQueryValidationTest extends TradeJpaQueryTestSupport {

    private static final String F = "IT-PL";
    @Autowired private PriceListRepository lists;
    @PersistenceContext private EntityManager em;
    @Autowired private PriceListItemRepository items;
    @Autowired private RawMaterialTypeRepository rawMaterialTypes;
    @Autowired private ProductTypeRepository productTypes;
    private PriceListController controller;
    private String listId;

    @BeforeEach
    void setUp() {
        Factory factory = new Factory();
        factory.setId(F);
        factory.setName(F);
        em.persist(factory);
        controller = new PriceListController(lists, items, null, rawMaterialTypes, productTypes);
        PriceList pl = new PriceList();
        pl.setFactoryId(F);
        pl.setName("原名");
        pl.setPriceType("PURCHASE_PRICE");
        pl.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        listId = lists.saveAndFlush(pl).getId();
    }

    @AfterEach
    void clearPriceContext() {
        PriceSensitiveContext.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"viewer", "finance_manager"})
    void purchaseGrantShowsPurchaseValuesButMasksSellingValuesInSamePage(String role) throws Exception {
        storeItem(listId, "12.50");
        storeSellingPrice();
        em.clear();

        var mvc = priceMvc(role, Map.of("procurement", "r", "sales", "-", "salesAmountRoles", "", "finance", "rw", "purchasePriceRoles", role));
        var page = mvc.perform(get("/api/mobile/{factoryId}/price-lists", F))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(2))
                .andReturn().getResponse().getContentAsString();
        var rows = new ObjectMapper().readTree(page).path("data").path("content");
        assertThat(rows.findValuesAsText("priceType")).containsExactlyInAnyOrder("PURCHASE_PRICE", "SELLING_PRICE");
        for (var row : rows) {
            var line = row.path("items").get(0);
            if ("PURCHASE_PRICE".equals(row.path("priceType").asText())) {
                assertThat(line.path("standardPrice").decimalValue()).isEqualByComparingTo("12.50");
                assertThat(line.path("minPrice").decimalValue()).isEqualByComparingTo("12.50");
                assertThat(line.path("maxPrice").decimalValue()).isEqualByComparingTo("12.50");
            } else {
                assertThat(row.path("priceType").asText()).isEqualTo("SELLING_PRICE");
                assertThat(line.path("standardPrice").isNull()).isTrue();
                assertThat(line.path("minPrice").isNull()).isTrue();
                assertThat(line.path("maxPrice").isNull()).isTrue();
            }
        }
        assertThat(rows.size()).isEqualTo(2);
    }

    @Test
    void configuredRevocationOverridesLegacyRoleAndLookupUsesSellingGrant() throws Exception {
        storeSellingPrice();
        em.clear();

        var denied = priceMvc("procurement_manager", Map.of("procurement", "-", "sales", "-", "salesAmountRoles", "", "purchasePriceRoles", ""));
        denied.perform(get("/api/mobile/{factoryId}/price-lists/{id}", F, listId))
                .andExpect(status().isForbidden());
        denied.perform(get("/api/mobile/{factoryId}/price-lists/lookup", F).param("productTypeId", "QA-Product"))
                .andExpect(status().isForbidden());

        var allowed = priceMvc("viewer", Map.of("procurement", "-", "sales", "r", "salesAmountRoles", "viewer"));
        allowed.perform(get("/api/mobile/{factoryId}/price-lists/lookup", F).param("productTypeId", "QA-Product"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.found").value(true))
                .andExpect(jsonPath("$.data.price").value(34.5));
        PriceSensitiveContext.clear();
        allowed.perform(get("/api/mobile/{factoryId}/price-lists/effective", F))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.priceType == 'SELLING_PRICE')].items[0].standardPrice")
                        .value(org.hamcrest.Matchers.hasItem(34.5)));

        var purchaseOnly = priceMvc("procurement_manager", Map.of("procurement", "r", "sales", "-", "salesAmountRoles", ""));
        purchaseOnly.perform(get("/api/mobile/{factoryId}/price-lists/lookup", F).param("productTypeId", "QA-Product"))
                .andExpect(status().isForbidden());
    }

    @Test
    void moduleFallbackAloneDoesNotExposeCatalogMetadataToWarehouse() throws Exception {
        var warehouse = priceMvc("warehouse_manager", Map.of());
        warehouse.perform(get("/api/mobile/{factoryId}/price-lists/{id}", F, listId))
                .andExpect(status().isForbidden());
    }

    @Test
    void dedicatedCustomerListShowsPricesToConfiguredSalesReader() throws Exception {
        var customerPrices = mock(CustomerPriceListService.class);
        var item = new CustomerPriceItemView();
        item.setStandardPrice(new BigDecimal("34.50"));
        when(customerPrices.list(F, "QA-Customer")).thenReturn(List.of(item));
        var customerController = new CustomerPriceListController(
                customerPrices, null, mock(FactoryAccessValidator.class));

        priceMvc("viewer", Map.of("procurement", "-", "sales", "r", "salesAmountRoles", "viewer"), customerController)
                .perform(get("/api/mobile/{factoryId}/customers/QA-Customer/price-list", F))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].standardPrice").value(34.5));
        priceMvc("procurement_manager", Map.of("procurement", "r", "sales", "-", "salesAmountRoles", ""), customerController)
                .perform(get("/api/mobile/{factoryId}/customers/QA-Customer/price-list", F))
                .andExpect(status().isForbidden());
    }

    private void storeSellingPrice() {
        var selling = new PriceList();
        selling.setFactoryId(F);
        selling.setName("QA-Selling");
        selling.setPriceType("SELLING_PRICE");
        selling.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        storeItem(lists.saveAndFlush(selling).getId(), "34.50");
    }

    private void storeItem(String priceListId, String value) {
        var item = new PriceListItem();
        var price = new BigDecimal(value);
        item.setPriceListId(priceListId);
        item.setProductTypeId("QA-Product");
        item.setStandardPrice(price);
        item.setMinPrice(price);
        item.setMaxPrice(price);
        items.saveAndFlush(item);
    }

    private MockMvc priceMvc(String role, Map<String, String> levels) {
        return priceMvc(role, levels, controller);
    }

    private MockMvc priceMvc(String role, Map<String, String> levels, Object targetController) {
        var configs = mock(FactoryModuleConfigRepository.class);
        var config = new FactoryModuleConfig();
        config.setRoleModuleOverride(Map.of(role, levels));
        when(configs.findByFactoryIdAndConfigVersion(F, 1)).thenReturn(List.of(config));
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", configs);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null))
                .thenReturn(levels.get("purchasePriceRoles"));
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenReturn(levels.get("salesAmountRoles"));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var users = mock(UserRepository.class);
        var user = new User();
        user.setId(42L);
        user.setFactoryId(F);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, F)).thenReturn(Optional.of(user));
        var mapper = new ObjectMapper().findAndRegisterModules()
                .registerModule(PriceSensitiveJacksonConfig.newPriceSensitiveModule());
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        return MockMvcBuilders.standaloneSetup(targetController)
                .setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addInterceptors(new PermissionInterceptor(permissions, users, mapper))
                .defaultRequest(get("/").requestAttr("userId", 42L)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, F, role)))
                .build();
    }

    private static CreatePriceListRequest.PriceItemDTO dto(String price) {
        CreatePriceListRequest.PriceItemDTO d = new CreatePriceListRequest.PriceItemDTO();
        d.setItemName("盐");
        d.setUnit("kg");
        d.setStandardPrice(new BigDecimal(price));
        return d;
    }

    @Test
    void headerUpdateAndActiveToggleAreSaved() throws Exception {
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(put("/api/mobile/{factoryId}/price-lists/{id}", F, listId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"新名","effectiveFrom":"2026-02-01","effectiveTo":"2026-12-31","remark":"备注"}
                                """))
                .andExpect(status().isOk());
        lists.flush();
        em.clear();
        assertThat(lists.findById(listId).orElseThrow().getName()).isEqualTo("新名");
        controller.setActive(F, listId, Map.of("active", false));
        lists.flush();
        em.clear();

        PriceList saved = lists.findById(listId).orElseThrow();
        assertThat(saved.getName()).isEqualTo("新名");
        assertThat(saved.getEffectiveTo()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(saved.getIsActive()).isFalse();
        assertThat(saved.getPriceType()).isEqualTo("PURCHASE_PRICE"); // 类型不可改
    }

    @Test
    void invalidDateRangeAndOtherFactoryRejected() {
        assertThat(lists.findByIdAndFactoryId(listId, "OTHER")).isEmpty();
        assertThatThrownBy(() -> controller.updatePriceList(F, listId,
                new UpdatePriceListRequest("x", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 4, 1), null)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.setActive("OTHER", listId, Map.of("active", false)))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> controller.setActive(F, listId, Map.of()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void itemAddUpdateDelete() {
        PriceListItem added = controller.addItem(F, listId, dto("10")).getData();
        items.flush();
        assertThat(items.findByPriceListId(listId)).hasSize(1);

        controller.updateItem(F, listId, added.getId(), dto("12.5"));
        items.flush();
        assertThat(items.findById(added.getId()).orElseThrow().getStandardPrice()).isEqualByComparingTo("12.5");

        controller.deleteItem(F, listId, added.getId());
        items.flush();
        assertThat(items.findByPriceListId(listId)).isEmpty();
    }

    @Test
    void itemOfAnotherListOrBadPricesRejected() {
        PriceList other = new PriceList();
        other.setFactoryId(F);
        other.setName("别的");
        other.setPriceType("PURCHASE_PRICE");
        other.setEffectiveFrom(LocalDate.of(2026, 1, 1));
        String otherId = lists.saveAndFlush(other).getId();
        PriceListItem itm = controller.addItem(F, otherId, dto("1")).getData();

        assertThat(items.findByIdAndPriceListIdAndPriceList_FactoryId(itm.getId(), otherId, F)).isPresent();
        assertThat(items.findByIdAndPriceListIdAndPriceList_FactoryId(itm.getId(), listId, F)).isEmpty();
        assertThat(items.findByIdAndPriceListIdAndPriceList_FactoryId(itm.getId(), otherId, "OTHER")).isEmpty();
        assertThatThrownBy(() -> controller.deleteItem(F, listId, itm.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> controller.updateItem("OTHER", otherId, itm.getId(), dto("2")))
                .isInstanceOf(ResourceNotFoundException.class);
        CreatePriceListRequest.PriceItemDTO bad = dto("5");
        bad.setMinPrice(new BigDecimal("9"));
        bad.setMaxPrice(new BigDecimal("8"));
        assertThatThrownBy(() -> controller.addItem(F, listId, bad)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.addItem(F, listId, dto("-1"))).isInstanceOf(BusinessException.class);
        CreatePriceListRequest.PriceItemDTO invalidReference = dto("5");
        invalidReference.setProductTypeId("NO-SUCH-PRODUCT");
        assertThatThrownBy(() -> controller.addItem(F, listId, invalidReference))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}
