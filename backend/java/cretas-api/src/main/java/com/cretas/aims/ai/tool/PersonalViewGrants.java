package com.cretas.aims.ai.tool;

import com.cretas.aims.service.PermissionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * AI 工具里「这个人能不能看」的两个可配置查看码 (SEC-PERSON-GRANT-1202, Steve 12-01 Q2 / Q3)。
 *
 * <p>判定一律走 {@link ToolRbacGuard#hasAnyPermission} —— 按可信主体加载真实 {@code User} 后调
 * {@link PermissionService#hasPermission}, 所以岗位名单和<b>按人授权名单</b>都生效。
 * ⛔ 不许改成 {@code roleHasPermission} / {@code roleHasConfiguredPermission} (只看岗位, 按人授权在那里不生效);
 * 闸: {@code ConfigurablePermissionProbeGuardContractTest}。
 *
 * <p>静态入口对 {@code grants == null} (单测直接 new 工具、没有 Spring) 按「没授权」处理 = 改动前的收窄行为。
 */
@Component
public class PersonalViewGrants {

    @Autowired
    private ToolRbacGuard rbacGuard;

    /**
     * 客户身份投影要用的创建人链: 调用者 ALL ({@code rowOwners == null}) 或持有 {@code customer:name:view_all} ⇒ null (不投影),
     * 否则原样返回行范围 (范围外客户的编号 / 名称照旧隐藏)。只影响客户身份投影, 不放开任何行。
     */
    public static List<Long> customerNameOwners(PersonalViewGrants grants, List<Long> rowOwners,
                                                Map<String, Object> context) {
        if (rowOwners == null) {
            return null;
        }
        return grants != null && grants.has(context, PermissionService.CUSTOMER_NAME_VIEW_ALL_PERMISSION)
                ? null : rowOwners;
    }

    /** 调用者能不能在「今日待发」里看全厂待发货 ({@code shipment:pending:view_all})。 */
    public static boolean seesAllPendingShipments(PersonalViewGrants grants, Map<String, Object> context) {
        return grants != null && grants.has(context, PermissionService.SHIPMENT_PENDING_VIEW_ALL_PERMISSION);
    }

    private boolean has(Map<String, Object> context, String code) {
        return rbacGuard != null && rbacGuard.hasAnyPermission(context, code);
    }
}
