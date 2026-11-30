package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B382: {@code procurement:price:view} 由工厂配置 (factory_thresholds) 决定, 写死名单只当「没配置」的默认值。
 *
 * <p>用真实 {@link ThresholdResolverServiceImpl} (含生产同一段缓存构建) + 内存仓储模拟「直接改库」:
 * 改的是仓储里的行, 不走配置 API, 所以 {@code invalidate()} 不会被调用 —— 量到的正是直接改库的生效时间。
 */
@DisplayName("B382 procurement:price:view follows factory configuration")
class PriceViewConfiguredRolesContractTest {

    private static final String PERM = "procurement:price:view";
    private static final String KEY = ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW;

    private final Map<String, FactoryThreshold> rows = new HashMap<>();
    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();

    @BeforeEach
    void wire() {
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        FactoryThresholdRepository repo = mock(FactoryThresholdRepository.class);
        when(repo.findByFactoryIdAndThresholdKey(anyString(), anyString())).thenAnswer(inv ->
                Optional.ofNullable(rows.get(inv.getArgument(0) + "|" + inv.getArgument(1))));
        ThresholdResolverServiceImpl resolver = new ThresholdResolverServiceImpl(repo);
        Ticker ticker = nanos::get;
        ReflectionTestUtils.invokeMethod(resolver, "useTickerForTest", ticker);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", resolver);
    }

    private void configure(String factoryId, String roles) {
        FactoryThreshold row = new FactoryThreshold();
        row.setFactoryId(factoryId);
        row.setThresholdKey(KEY);
        row.setThresholdValue(roles);
        row.setEnabled(true);
        rows.put(factoryId + "|" + KEY, row);
    }

    private static User user(String factoryId, String role) {
        User u = new User();
        u.setId(7L);
        u.setFactoryId(factoryId);
        u.setRoleCode(role);
        return u;
    }

    @Test
    @DisplayName("no config row: default list equals the former hardcoded roles")
    void defaultListWhenUnconfigured() {
        assertTrue(permissions.hasPermission(user("F_A", "procurement_manager"), PERM));
        assertTrue(permissions.hasPermission(user("F_A", "dispatcher"), PERM));
        assertFalse(permissions.hasPermission(user("F_A", "warehouse_manager"), PERM));
        assertFalse(permissions.hasPermission(user("F_A", "cashier"), PERM));
    }

    @Test
    @DisplayName("factory config grants a role outside the default list and revokes one inside it")
    void configurationDecidesBeforeTheDefaultList() {
        configure("F_A", "warehouse_manager");
        assertTrue(permissions.hasPermission(user("F_A", "warehouse_manager"), PERM),
                "配置里的仓管应可见采购价");
        assertFalse(permissions.hasPermission(user("F_A", "procurement_manager"), PERM),
                "配置未列出的采购经理不应再按写死名单看到采购价");
        assertTrue(permissions.roleHasPermission("F_A", "warehouse_manager", PERM));
        assertFalse(permissions.roleHasPermission("F_A", "procurement_manager", PERM));
        // 厂长恒有
        assertTrue(permissions.hasPermission(user("F_A", "factory_super_admin"), PERM));
    }

    @Test
    @DisplayName("negative control: another factory without a row keeps the default list")
    void otherFactoryUnaffected() {
        configure("F_A", "");
        assertFalse(permissions.hasPermission(user("F_A", "finance_manager"), PERM));
        assertTrue(permissions.hasPermission(user("F_B", "finance_manager"), PERM));
        assertFalse(permissions.hasPermission(user("F_B", "warehouse_manager"), PERM));
    }

    @Test
    @DisplayName("direct DB revoke takes effect within the gating TTL without invalidate()")
    void directDatabaseRevokeExpiresWithinGatingTtl() {
        assertTrue(permissions.hasPermission(user("F_A", "finance_manager"), PERM));
        configure("F_A", "procurement_manager");
        nanos.addAndGet(Duration.ofSeconds(11).toNanos());
        assertFalse(permissions.hasPermission(user("F_A", "finance_manager"), PERM),
                "直接改库撤权后 11 秒仍可见, 说明价格权限没走闸门短缓存");
        assertTrue(permissions.hasPermission(user("F_A", "procurement_manager"), PERM));
    }
}
