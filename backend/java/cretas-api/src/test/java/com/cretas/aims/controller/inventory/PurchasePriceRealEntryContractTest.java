package com.cretas.aims.controller.inventory;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.dto.inventory.MaterialPriceComparisonDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class PurchasePriceRealEntryContractTest {
    private static final String FACTORY = "PRICE-F";
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final PurchaseService purchase = mock(PurchaseService.class);
    private final JwtUtil jwt = new JwtUtil();
    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(jwt, "secret", "test-only-signing-key-for-purchase-contract");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var user = new User();
        user.setId(42L);
        user.setFactoryId(FACTORY);
        user.setRoleCode("procurement_manager");
        user.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, FACTORY)).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenReturn(true);
        when(permissions.hasConfiguredPermission(eq(user), anyString(), anySet())).thenReturn(true);
        when(permissions.hasPermission(user, "procurement:purchase_price:view")).thenReturn(true);
        when(purchase.getOrderPriceComparison(FACTORY, "PO-1")).thenReturn(List.of(
                MaterialPriceComparisonDTO.builder().currentPrice(new BigDecimal("12.34")).build()));
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        var controller = new PurchaseController(purchase, null, null, permissions, users, null, null);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void purchaseDetailReturnsCreatorFullNameFromOrderFactory() throws Exception {
        var creator = new User();
        creator.setFullName("张示范");
        when(users.findByIdAndFactoryId(1309L, FACTORY)).thenReturn(Optional.of(creator));

        assertThat(purchaseDetail().path("createdByName").asText()).isEqualTo("张示范");
    }

    @Test
    void purchaseDetailDoesNotSendAnIdAsTheCreatorNameWhenUserIsMissing() throws Exception {
        assertThat(purchaseDetail().path("createdByName").isMissingNode()).isTrue();
        verify(users).findByIdAndFactoryId(1309L, FACTORY);
        verify(users, never()).findById(1309L);
    }

    private com.fasterxml.jackson.databind.JsonNode purchaseDetail() throws Exception {
        var order = new PurchaseOrder();
        order.setId("PO-1");
        order.setCreatedBy(1309L);
        when(purchase.getPurchaseOrderById(FACTORY, "PO-1")).thenReturn(order);
        var result = mvc.perform(get("/api/mobile/" + FACTORY + "/purchase/orders/PO-1")
                .header("Authorization", "Bearer " + jwt.generateToken(42L, FACTORY, "buyer", "procurement_manager")))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("data");
    }

    @Test
    void platformTokenWithOverlappingFactoryIdIsRefused() throws Exception {
        var result = mvc.perform(get("/api/mobile/" + FACTORY + "/purchase/orders/PO-1/price-comparison")
                .header("Authorization", "Bearer " + jwt.generatePlatformToken(42L, "platform", "platform_admin")))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        verify(purchase, never()).getOrderPriceComparison(anyString(), anyString());
    }

    @Test
    void procurementTokenShowsActualPrice() throws Exception {
        var result = mvc.perform(get("/api/mobile/" + FACTORY + "/purchase/orders/PO-1/price-comparison")
                .header("Authorization", "Bearer " + jwt.generateToken(42L, FACTORY, "buyer", "procurement_manager")))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(json.readTree(result.getResponse().getContentAsString()).at("/data/0/currentPrice").decimalValue())
                .isEqualByComparingTo("12.34");
    }
}
