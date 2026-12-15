package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.FactoryModuleAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Use the endpoint's actual ANY grant for tool dispatch, including method-over-class precedence. */
@Component
@RequiredArgsConstructor
public final class PaymentWritePermission {
    private final FactoryModuleAccess modules;
    private final UserRepository users;

    static final String FINANCE = "finance:read_write";
    static final String SALES = "sales:read_write";

    private static final Method REGISTER_ENDPOINT = Objects.requireNonNull(
            BeanUtils.findMethodWithMinimalParameters(PaymentRecordController.class, "recordPayment"));
    private static final Method QUICK_ENDPOINT = Objects.requireNonNull(
            BeanUtils.findMethodWithMinimalParameters(ArApController.class, "recordArPayment"));
    public static final Set<String> REGISTER = codesFor(REGISTER_ENDPOINT);
    public static final Set<String> QUICK = codesFor(QUICK_ENDPOINT);

    private static Set<String> codesFor(Method endpoint) {
        var rule = endpoint.getAnnotation(RequirePermission.class);
        if (rule == null) rule = endpoint.getDeclaringClass().getAnnotation(RequirePermission.class);
        if (rule == null || rule.value().length == 0 || rule.requireAll() || rule.alsoAny().length != 0
                || rule.configuredPriceRead() || rule.shortageDecision()) {
            throw new IllegalStateException("收款接口权限配置无法用于工具鉴权");
        }
        return Set.of(rule.value());
    }

    private static final Map<String, RequireModule> MODULES = Map.of(
            "finance_payment_record", REGISTER_ENDPOINT.getAnnotation(RequireModule.class),
            "sales_record_payment", QUICK_ENDPOINT.getAnnotation(RequireModule.class));

    public static Optional<RequireModule> moduleFor(String toolName) {
        return toolName == null ? Optional.empty() : Optional.ofNullable(MODULES.get(toolName));
    }

    /** Recheck the page module on each dispatch, including confirmation of an earlier preview. */
    public Optional<IntentExecuteResponse> moduleDenial(RequireModule rule, String factoryId, Long userId) {
        String module = rule.value();
        var actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        var decision = modules.check(factoryId, module, actor, () -> users.findById(userId).orElse(null),
                rule.alsoAllowModules(), rule.alsoAllowRoles());
        if (decision.outcome() == FactoryModuleAccess.Outcome.ALLOWED) return Optional.empty();
        if (decision.outcome() == FactoryModuleAccess.Outcome.DISABLED) {
            return denied(400, ErrorMessages.text("guard.moduleDisabled", "module", module),
                    ErrorMessages.text("guard.moduleDisabledHint", "module", module));
        }
        var user = decision.user();
        if (user == null) {
            return denied(401, ErrorMessages.text("guard.moduleUnauthorized"),
                    ErrorMessages.text("guard.moduleUnauthorizedHint"));
        }
        String label = Objects.toString(user.getUsername(), "unknown") + "(" + user.getId() + ")";
        String key = decision.outcome() == FactoryModuleAccess.Outcome.WRONG_FACTORY
                ? "guard.moduleWrongFactory" : "guard.moduleMissingAccess";
        return denied(403, ErrorMessages.text(key, "user", label, "factory", factoryId, "module", module),
                ErrorMessages.text("guard.moduleHint", "user", label, "module", module));
    }

    private static Optional<IntentExecuteResponse> denied(int code, String message, String hint) {
        return Optional.of(IntentExecuteResponse.builder().status("NO_PERMISSION")
                .message(message).formattedText(message).executedAt(LocalDateTime.now())
                .resultData(Map.of("code", code, "message", message, "actionHint", hint)).build());
    }
}
