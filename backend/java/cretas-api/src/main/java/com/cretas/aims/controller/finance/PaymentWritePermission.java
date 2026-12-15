package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequirePermission;
import org.springframework.beans.BeanUtils;

import java.util.Objects;
import java.util.Set;

/** Use the endpoint's actual ANY grant for tool dispatch, including method-over-class precedence. */
public final class PaymentWritePermission {
    private PaymentWritePermission() {}

    static final String FINANCE = "finance:read_write";
    static final String SALES = "sales:read_write";

    public static final Set<String> REGISTER = codesFor(PaymentRecordController.class, "recordPayment");
    public static final Set<String> QUICK = codesFor(ArApController.class, "recordArPayment");

    private static Set<String> codesFor(Class<?> controller, String method) {
        var endpoint = Objects.requireNonNull(BeanUtils.findMethodWithMinimalParameters(controller, method));
        var rule = endpoint.getAnnotation(RequirePermission.class);
        if (rule == null) rule = controller.getAnnotation(RequirePermission.class);
        if (rule == null || rule.value().length == 0 || rule.requireAll() || rule.alsoAny().length != 0
                || rule.configuredPriceRead() || rule.shortageDecision()) {
            throw new IllegalStateException("收款接口权限配置无法用于工具鉴权");
        }
        return Set.of(rule.value());
    }
}
