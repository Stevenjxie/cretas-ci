package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PurchasePriceDefaultsContractTest {
    private static final String FACTORY = "B802";
    private static final String KEY = "procurement.permission.purchase_price_view";

    @ParameterizedTest(name = "{0} visible={1}")
    @CsvSource({
            "finance_manager,true", "sales_manager,true", "dispatcher,true", "production_manager,true",
            "department_admin,true", "permission_admin,true", "procurement_manager,true",
            "factory_super_admin,true", "platform_admin,true", "cashier,false", "warehouse_manager,false"
    })
    void defaultsOnBothExits(String role, boolean visible) {
        checkExits(role, null, visible);
    }

    @Test
    void factoryCanNarrow() {
        checkExits("finance_manager", "procurement_manager", false);
    }

    @Test
    void factoryCanWiden() {
        checkExits("cashier", "procurement_manager,cashier", true);
    }

    private void checkExits(String role, String configured, boolean visible) {
        var thresholds = mock(FactoryThresholdRepository.class);
        if (configured != null) {
            var row = new FactoryThreshold();
            row.setFactoryId(FACTORY);
            row.setThresholdKey(KEY);
            row.setThresholdValue(configured);
            row.setEnabled(true);
            when(thresholds.findByFactoryIdAndThresholdKey(FACTORY, KEY)).thenReturn(Optional.of(row));
        }
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", new ThresholdResolverServiceImpl(thresholds));
        var users = mock(UserRepository.class);
        var user = new User();
        user.setId(42L);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        user.setRoleCode(role);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, FACTORY)).thenReturn(Optional.of(user));
        var factories = mock(FactoryRepository.class);
        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));

        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, role));
        var item = new PurchaseOrderItem();
        var price = new BigDecimal("17.25");
        item.setUnitPrice(price);
        var policy = new ToolPrincipalPolicy(users, factories, permissions);
        var principal = new ExecutionPrincipal(FACTORY, "FACTORY", "42", PrincipalType.FACTORY_USER,
                Set.of(role), Set.of(), Set.of());
        assertAll(role,
                () -> {
                    try {
                        var result = (PurchaseOrderItem) advice.beforeBodyWrite(item, null, MediaType.APPLICATION_JSON,
                                null, new ServletServerHttpRequest(request), null);
                        assertThat(result.getUnitPrice()).as("API unitPrice").isEqualTo(visible ? price : null);
                    } finally {
                        PriceSensitiveContext.clear();
                    }
                },
                () -> assertThat(policy.rehydrate(principal).orElseThrow().executionContext())
                        .as("AI").containsEntry("canViewPurchasePrices", visible));
    }

    @Test
    void sharedPriceAndSalesDefaultsStayAtBase48d7d0fff1() {
        var expected = Set.of(FactoryUserRole.factory_super_admin, FactoryUserRole.platform_admin,
                FactoryUserRole.procurement_manager, FactoryUserRole.finance_manager, FactoryUserRole.sales_manager,
                FactoryUserRole.dispatcher, FactoryUserRole.production_manager, FactoryUserRole.permission_admin,
                FactoryUserRole.department_admin);
        assertThat(ReflectionTestUtils.getField(PermissionServiceImpl.class, "PRICE_VIEW_ROLES")).isEqualTo(expected);
        var entries = (Map<?, ?>) ReflectionTestUtils.getField(PermissionServiceImpl.class, "CONFIGURABLE_PERMISSIONS");
        var defaults = String.join(",", expected.stream().map(Enum::name).sorted().toList());
        assertThat(ReflectionTestUtils.getField(entries.get("procurement:price:view"), "defaultRoles")).isEqualTo(defaults);
        // B765 requires a separate sales entry with the same pinned defaults.
        var sales = entries.entrySet().stream()
                .filter(e -> e.getKey().toString().equals("sales_amount:view")
                        || e.getKey().toString().endsWith(":sales_amount:view")).findFirst();
        assertThat(sales.isPresent()).isTrue();
        if (sales.isPresent()) {
            assertThat(ReflectionTestUtils.getField(sales.get().getValue(), "defaultRoles")).isEqualTo(defaults);
        } else {
            var service = mock(PermissionService.class);
            var user = new User();
            new PriceVisibility(service).canView(user, PriceSensitive.SALES);
            org.mockito.Mockito.verify(service).hasConfiguredPermission(user, "sales:read", Set.of());
        }
    }
}
