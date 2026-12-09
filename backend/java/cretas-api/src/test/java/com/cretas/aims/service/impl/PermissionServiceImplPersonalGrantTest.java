package com.cretas.aims.service.impl;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-PERSON-GRANT-1202: 可配置权限的按人授权名单 (岗位名单 key + "_users")。
 *
 * <p>判定 = 厂长 / 平台恒有, 或角色在名单, <b>或</b>本人在本厂名单里; 只在带 user 的 hasPermission 路径;
 * 只认本厂自己那一行、只认 users.factory_id = 本厂的 id。名单为空 / 没配置 ⇒ 与改动前逐字一致。
 */
class PermissionServiceImplPersonalGrantTest {
    private static final String F = "F006";
    private static final String G = "F-OTHER";
    private static final Long A = 501L;
    private static final Long B = 502L;
    private static final Long FOREIGN = 777L;
    private static final String NAME = PermissionService.CUSTOMER_NAME_VIEW_ALL_PERMISSION;
    private static final String PENDING = PermissionService.SHIPMENT_PENDING_VIEW_ALL_PERMISSION;
    private static final String NAME_USERS = ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL + "_users";
    private static final String PENDING_USERS = ThresholdKeys.SALES_PERMISSION_SHIPMENT_PENDING_VIEW_ALL + "_users";

    private final ThresholdResolverService resolver = mock(ThresholdResolverService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();
    /** (factory|key) → row; anything absent resolves to empty (no row). */
    private final Map<String, FactoryThreshold> rows = new HashMap<>();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(permissions, "thresholdResolver", resolver);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        when(resolver.getString(anyString(), anyString(), org.mockito.ArgumentMatchers.<String>any()))
                .thenAnswer(inv -> {
                    FactoryThreshold row = rows.get(inv.getArgument(0) + "|" + inv.getArgument(1));
                    return row == null ? inv.getArgument(2) : row.getThresholdValue();
                });
        when(resolver.resolve(anyString(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(rows.get(inv.getArgument(0) + "|" + inv.getArgument(1))));
        when(users.findByIdAndFactoryId(anyLong(), anyString())).thenReturn(Optional.empty());
        when(users.findByIdAndFactoryId(eq(A), eq(F))).thenReturn(Optional.of(user(A, F, "finance_manager")));
        when(users.findByIdAndFactoryId(eq(B), eq(F))).thenReturn(Optional.of(user(B, F, "finance_manager")));
        when(users.findByIdAndFactoryId(eq(FOREIGN), eq(G))).thenReturn(Optional.of(user(FOREIGN, G, "finance_manager")));
    }

    private static User user(Long id, String factoryId, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(factoryId);
        u.setRoleCode(role);
        return u;
    }

    private void row(String factoryId, String key, String value) {
        FactoryThreshold t = FactoryThreshold.builder().factoryId(factoryId).thresholdKey(key).thresholdValue(value)
                .defaultValue("").enabled(true).build();
        rows.put(factoryId + "|" + key, t);
    }

    @Test
    @DisplayName("默认收紧: 两个新码默认只有厂长 / 平台; 名单空时同厂财务经理没有")
    void newCodesDefaultToDirectorOnly() {
        for (String code : List.of(NAME, PENDING)) {
            assertThat(permissions.hasPermission(user(A, F, "finance_manager"), code)).as(code).isFalse();
            assertThat(permissions.hasPermission(user(A, F, "sales_manager"), code)).as(code).isFalse();
            assertThat(permissions.hasPermission(user(9L, F, "factory_super_admin"), code)).as(code).isTrue();
            assertThat(permissions.hasPermission(user(9L, F, "platform_admin"), code)).as(code).isTrue();
        }
    }

    @Test
    @DisplayName("🔴 单独授权 A 后 A 放开; 同厂同岗位 B 不受影响 (阴性对照); 另一个码不连带放开")
    void personalGrantOpensOnlyThatUserAndThatCode() {
        row(F, NAME_USERS, " 501 ");
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), NAME)).isTrue();
        assertThat(permissions.hasPermission(user(B, F, "finance_manager"), NAME)).isFalse();
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), PENDING)).isFalse();
        row(F, PENDING_USERS, "502,501");
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), PENDING)).isTrue();
        assertThat(permissions.hasPermission(user(B, F, "finance_manager"), PENDING)).isTrue();
    }

    @Test
    @DisplayName("🔴 读名单时混入别厂 id 不生效: 名单里有 777 (属 F-OTHER), 冒称 F006 的 777 不放开; 全局 '*' 行的名单不继承")
    void crossFactoryIdsAndGlobalRowsAreIgnored() {
        row(F, NAME_USERS, "777");
        assertThat(permissions.hasPermission(user(FOREIGN, F, "finance_manager"), NAME))
                .as("users 里 777 的厂是 F-OTHER ⇒ 不是本厂账号, 名单命中也不算").isFalse();
        assertThat(permissions.hasPermission(user(FOREIGN, G, "finance_manager"), NAME))
                .as("777 在自己厂 (F-OTHER) 没有名单").isFalse();
        rows.clear();
        row("*", NAME_USERS, "501");
        rows.put(F + "|" + NAME_USERS, rows.get("*|" + NAME_USERS)); // resolver falls back to the global row
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), NAME))
                .as("回落到的全局行 (factoryId='*') 不是本厂行 ⇒ 不生效").isFalse();
    }

    @Test
    @DisplayName("🔴 探针路径 (无 id) 只看岗位: 本人在名单里, roleHasPermission / roleHasConfiguredPermission 仍是 false")
    void probePathsIgnorePersonalGrants() {
        row(F, NAME_USERS, "501");
        row(F, PENDING_USERS, "501");
        for (String code : List.of(NAME, PENDING)) {
            assertThat(permissions.roleHasPermission(F, "finance_manager", code)).as(code).isFalse();
            assertThat(permissions.roleHasConfiguredPermission(F, "finance_manager", code)).as(code).isFalse();
        }
        // 阳性对照: 同一个 user 走带 user 的路径确实放开了 (否则上面的 false 什么也证明不了)
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), NAME)).isTrue();
    }

    @Test
    @DisplayName("名单格式: 非数字项忽略; 空串 / 只有逗号 = 没人")
    void malformedListEntriesGrantNothing() {
        row(F, NAME_USERS, "abc, ,");
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), NAME)).isFalse();
        row(F, NAME_USERS, "");
        assertThat(permissions.hasPermission(user(A, F, "finance_manager"), NAME)).isFalse();
    }

    @Test
    @DisplayName("🔴 回归: 名单为空时 statement_amount_view / ar_ap_amount_view / price_view 与改动前逐字一致 (全岗位 × 多种岗位名单)")
    void existingConfigurableCodesUnchangedWithoutPersonalList() {
        Map<String, String> codes = new HashMap<>();
        codes.put(PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION, ThresholdKeys.FINANCE_PERMISSION_STATEMENT_AMOUNT_VIEW);
        codes.put(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW);
        codes.put("procurement:price:view", ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW);
        Map<String, String> defaults = Map.of(
                PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION, "finance_manager,dispatcher,department_admin",
                PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION, "sales_manager,procurement_manager,cashier",
                "procurement:price:view", "department_admin,dispatcher,factory_super_admin,finance_manager,"
                        + "permission_admin,platform_admin,procurement_manager,production_manager,sales_manager");
        List<String> configs = Arrays.asList(null, "", "finance_manager", "cashier,sales_manager", "warehouse_manager");
        List<String> mismatches = new ArrayList<>();
        int compared = 0;
        for (Map.Entry<String, String> code : codes.entrySet()) {
            for (String config : configs) {
                for (String emptyList : Arrays.asList(null, "", " , ")) {
                    rows.clear();
                    if (config != null) row(F, code.getValue(), config);
                    if (emptyList != null) row(F, code.getValue() + "_users", emptyList);
                    String effective = config == null ? defaults.get(code.getKey()) : config;
                    for (FactoryUserRole role : FactoryUserRole.values()) {
                        boolean expected = oracle(role, effective);
                        boolean actual = permissions.hasPermission(user(A, F, role.name()), code.getKey());
                        boolean probe = permissions.roleHasConfiguredPermission(F, role.name(), code.getKey());
                        compared++;
                        if (actual != expected || probe != expected) {
                            mismatches.add(code.getKey() + " config=" + config + " list=" + emptyList + " role=" + role
                                    + " expected=" + expected + " user=" + actual + " probe=" + probe);
                        }
                    }
                }
            }
        }
        assertThat(compared).as("一定会发生的读数: 3 码 × 5 配置 × 3 空名单 × 全岗位").isGreaterThan(300);
        assertThat(mismatches).isEmpty();
        // 平台账号看金额照旧可见 (#2072)
        for (String code : codes.keySet()) {
            rows.clear();
            row(F, codes.get(code), "");
            assertThat(permissions.hasPermission(user(9L, F, "platform_admin"), code)).as(code).isTrue();
        }
    }

    /** 2e5e99c039 的判定 (独立重写, 不调被测代码): 厂长 / 平台恒有; 停用与退役岗位没有; 其余看岗位名单。 */
    private static boolean oracle(FactoryUserRole role, String list) {
        if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) return true;
        if (role == FactoryUserRole.unactivated) return false;
        if (isRetired(role)) return false;
        for (String c : list.split(",")) if (c.trim().equalsIgnoreCase(role.name())) return true;
        return false;
    }

    /** 2e5e99c039: 餐饮退役岗位 (restaurant_*) 只为解码历史行保留, 一律不授权。 */
    private static boolean isRetired(FactoryUserRole role) {
        return role.name().startsWith("restaurant_");
    }
}
