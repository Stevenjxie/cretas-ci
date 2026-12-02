package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.PersonalViewGrants;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.impl.sales.ShipmentConfirmCreateTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.CustomerQualityStandardRepository;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.SalesService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-PERSON-GRANT-1202 Q2 (B563) / Q3 (B566): 两个新查看码经真实入口 (tool.execute / queryTodayPendingShipments)
 * → 真实 {@link PersonalViewGrants} → 真实 {@link ToolRbacGuard} → 真实 {@link PermissionServiceImpl} 判定;
 * 只把阈值解析器、users 表、客户表打桩。
 *
 * <p>同厂同岗位两个人: 42 单独授权, 43 没有 (阴性对照)。
 */
class CustomerNameViewAllGrantContractTest {
    private static final String F = "F006";
    private static final String[] IDENTITY = {"private-customer", "PRIVATE_TYPE", "private-industry", "secret-notes"};
    private static final String HINT = "可能另有未登记的客户特殊要求";

    private final DataScopeResolver scopes = mock(DataScopeResolver.class);
    private final BusinessRowScope rowScope = new BusinessRowScope(scopes, mock(JdbcTemplate.class));
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final CustomerQualityStandardRepository standards = mock(CustomerQualityStandardRepository.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final SalesService sales = mock(SalesService.class);
    private final PersonalViewGrants grants = new PersonalViewGrants();
    private final CustomerQualityStandardTool qualityTool = new CustomerQualityStandardTool();
    private final ShipmentConfirmCreateTool shipmentTool = new ShipmentConfirmCreateTool();
    private final Map<String, String> rows = new HashMap<>();

    @BeforeEach
    void setUp() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ReflectionTestUtils.setField(grants, "rbacGuard", guard);

        when(thresholds.getString(anyString(), anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> rows.getOrDefault(inv.getArgument(1), inv.getArgument(2)));
        when(thresholds.resolve(anyString(), anyString())).thenAnswer(inv -> {
            String value = rows.get((String) inv.getArgument(1));
            return value == null ? Optional.empty() : Optional.of(FactoryThreshold.builder().factoryId(F)
                    .thresholdKey(inv.getArgument(1)).thresholdValue(value).build());
        });
        for (long id : new long[]{42L, 43L}) {
            User u = new User();
            u.setId(id);
            u.setFactoryId(F);
            u.setRoleCode("finance_manager");
            when(users.findById(id)).thenReturn(Optional.of(u));
            when(users.findByIdAndFactoryId(id, F)).thenReturn(Optional.of(u));
            when(scopes.resolve(id)).thenReturn(DataScopeContext.builder().factoryId(F).userId(id)
                    .roleCode("finance_manager").scope(DataScope.SELF).build());
        }
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L, 43L));

        ReflectionTestUtils.setField(qualityTool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(qualityTool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(qualityTool, "customerRepository", customers);
        ReflectionTestUtils.setField(qualityTool, "customerQualityStandardRepository", standards);
        ReflectionTestUtils.setField(qualityTool, "personalViewGrants", grants);
        when(standards.findByFactoryIdAndCustomerIdAndActiveTrue(anyString(), anyString())).thenReturn(List.of());
        Customer other = new Customer();
        other.setId("other"); other.setFactoryId(F); other.setCreatedBy(99L); other.setName("private-customer");
        other.setCustomerType("PRIVATE_TYPE"); other.setIndustry("private-industry"); other.setNotes("质量要求 secret-notes");
        when(customers.findByIdAndFactoryId("other", F)).thenReturn(Optional.of(other));

        ReflectionTestUtils.setField(shipmentTool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(shipmentTool, "customerRepository", customers);
        ReflectionTestUtils.setField(shipmentTool, "salesService", sales);
        ReflectionTestUtils.setField(shipmentTool, "personalViewGrants", grants);
        @SuppressWarnings("unchecked")
        PageResponse<com.cretas.aims.entity.inventory.SalesOrder> empty = mock(PageResponse.class);
        when(sales.getSalesOrdersInExecutionScope(anyString(), any(), any(), any(), anyInt(), anyInt(), anyLong(), anyString()))
                .thenReturn(empty);
        when(sales.getSalesOrdersInExecutionScope(anyString(), any(), any(), any(), anyInt(), anyInt(), anyLong(), anyString(),
                org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(empty);
    }

    private static Map<String, Object> context(long userId) {
        return Map.of("factoryId", F, "userId", userId, "userRole", "finance_manager");
    }

    private static AuthenticatedActor actor(long userId) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, F, "finance_manager");
    }

    private String quality(long userId) throws Exception {
        var call = ToolCall.builder().id("qualstd").function(ToolCall.FunctionCall.builder()
                .name(qualityTool.getToolName()).arguments("{\"customerId\":\"other\"}").build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(userId))) {
            return qualityTool.execute(call, context(userId));
        }
    }

    private void pending(long userId) {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(userId))) {
            shipmentTool.queryTodayPendingShipments(F, context(userId));
        }
    }

    @Test
    @DisplayName("🔴 Q2: 默认收紧 → 单独授权 42 后 42 看到范围外客户身份; 同厂同岗位 43 仍只拿标准 (阴性对照)")
    void personalGrantLiftsCustomerIdentityOnlyForThatUser() throws Exception {
        assertThat(quality(42L)).contains("\"success\":true", HINT).doesNotContain(IDENTITY);

        rows.put(ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL + "_users", "42");
        assertThat(quality(42L)).contains("private-customer", "PRIVATE_TYPE", "private-industry").doesNotContain(HINT);
        assertThat(quality(43L)).contains(HINT).doesNotContain(IDENTITY);
    }

    @Test
    @DisplayName("Q2: 岗位名单放开 finance_manager ⇒ 42/43 都看到; 另一个码 (待发全厂) 的名单不连带放开客户身份")
    void roleListAlsoLiftsAndCodesDoNotLeak() throws Exception {
        rows.put(ThresholdKeys.SALES_PERMISSION_SHIPMENT_PENDING_VIEW_ALL + "_users", "42");
        assertThat(quality(42L)).doesNotContain(IDENTITY);
        rows.put(ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL, "finance_manager");
        assertThat(quality(42L)).contains("private-customer");
        assertThat(quality(43L)).contains("private-customer");
    }

    @Test
    @DisplayName("🔴 Q3: 待发列表默认只查本人链 (8 参); 单独授权 42 后 42 查全厂 (factoryWide=true), 43 仍按本人链")
    void pendingShipmentsWidenOnlyForGrantedUser() {
        pending(42L);
        verify(sales, never()).getSalesOrdersInExecutionScope(anyString(), any(), any(), any(), anyInt(), anyInt(),
                anyLong(), anyString(), eq(true));
        verify(sales).getSalesOrdersInExecutionScope(eq(F), isNull(), isNull(), isNull(), eq(1), eq(200),
                eq(42L), eq("finance_manager"));

        rows.put(ThresholdKeys.SALES_PERMISSION_SHIPMENT_PENDING_VIEW_ALL + "_users", "42");
        pending(42L);
        verify(sales).getSalesOrdersInExecutionScope(eq(F), isNull(), isNull(), isNull(), eq(1), eq(200),
                eq(42L), eq("finance_manager"), eq(true));
        pending(43L);
        verify(sales, never()).getSalesOrdersInExecutionScope(anyString(), any(), any(), any(), anyInt(), anyInt(),
                eq(43L), anyString(), eq(true));
        verify(sales, times(1)).getSalesOrdersInExecutionScope(eq(F), isNull(), isNull(), isNull(), eq(1), eq(200),
                eq(43L), eq("finance_manager"));
    }

    @Test
    @DisplayName("PersonalViewGrants 没注入 (null) 按没授权: 行范围原样返回, 待发不放开")
    void missingGrantsBeanFailsClosed() {
        rows.put(ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL + "_users", "42");
        assertThat(PersonalViewGrants.customerNameOwners(null, List.of(42L), context(42L))).containsExactly(42L);
        assertThat(PersonalViewGrants.seesAllPendingShipments(null, context(42L))).isFalse();
        assertThat(PersonalViewGrants.customerNameOwners(grants, null, context(43L))).as("ALL 调用者本来就不投影").isNull();
    }
}
