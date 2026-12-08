package com.cretas.aims.ai.tool.impl.purchase;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.PurchaseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PurchaseDirectPriceVisibilityContractTest {
    @AfterEach void clear() { RequestContextHolder.resetRequestAttributes(); }

    @Test
    void directToolsUseCurrentUserPurchasePriceDecision() throws Exception {
        var users = mock(UserRepository.class);
        var permissions = new PermissionServiceImpl();
        var l1 = mock(PlatformRolePermissionRepository.class);
        var l2 = mock(FactoryModuleConfigRepository.class);
        ReflectionTestUtils.setField(permissions, "platformRepo", l1);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", l2);
        when(l2.findByFactoryIdAndConfigVersion(anyString(), anyInt())).thenReturn(List.of());
        when(l1.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenReturn(Optional.empty());
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        var purchases = mock(PurchaseService.class);
        when(purchases.getPurchaseStatistics("F1")).thenReturn(Map.of("monthlyPurchaseAmount", new BigDecimal("450.00")));
        var gold = mock(GoldFinanceClient.class);
        when(gold.fetchPriceAnomalies(eq("F1"), eq("days"), eq(90), anyDouble())).thenReturn(List.of(
                Map.of("ingredientName", "料", "supplierName", "供应商", "newPrice", 12, "trailingAvg", 10)));
        var stats = new PurchaseStatsTool();
        ReflectionTestUtils.setField(stats, "purchaseService", purchases);
        ReflectionTestUtils.setField(stats, "priceView", advice);
        var alerts = new SupplierPriceAlertTool();
        ReflectionTestUtils.setField(alerts, "gold", gold);
        ReflectionTestUtils.setField(alerts, "priceView", advice);
        for (String role : List.of("procurement_manager", "cashier")) {
            long id = role.equals("cashier") ? 2L : 1L;
            User user = new User(); user.setId(id); user.setFactoryId("F1"); user.setRoleCode(role);
            when(users.findByIdAndFactoryId(id, "F1")).thenReturn(Optional.of(user));
            var request = new MockHttpServletRequest();
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, "F1", role));
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            var context = Map.<String,Object>of("userId", id);
            var summary = stats.doExecute("F1", Map.of(), context);
            var alert = alerts.doExecute("F1", Map.of(), context);
            @SuppressWarnings("unchecked") var rows = (List<Map<String,Object>>) alert.get("alerts");
            if (role.equals("procurement_manager")) {
                assertThat(summary.get("monthlyPurchaseAmount")).isEqualTo(new BigDecimal("450.00"));
                assertThat(rows.get(0)).containsEntry("最新单价", 12);
            } else {
                assertThat(summary.get("monthlyPurchaseAmount")).isNull();
                assertThat(rows.get(0)).doesNotContainKey("最新单价");
            }
        }
    }
}
