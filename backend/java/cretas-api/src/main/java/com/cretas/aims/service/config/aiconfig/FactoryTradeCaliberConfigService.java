package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.ToolCommandDigest;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionResult;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolExecutionStatus;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.audit.RequestAuditSupport;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.PreviewTokenService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@Conditional(FactoryTradeCaliberConfigActivation.class)
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class FactoryTradeCaliberConfigService {
    public static final String NAME = "factory_trade_caliber_config_update";
    public static final String VERSION = "1.0.0";
    public static final Set<String> ROLES = FactoryConfigAuthorization.ROLES;
    static final String ENTITY_TYPE = "FACTORY_TRADE_CALIBER_CONFIG";
    private static final String INTENT_CODE = "AI_FACTORY_TRADE_CALIBER_CONFIG";
    private static final int CONFIRMATION_SECONDS = 300;
    private static final TypeReference<Map<String, Object>> PARAMETERS = new TypeReference<>() {};
    private static final ThreadLocal<Invocation> ACTIVE = new ThreadLocal<>();

    private final ObjectProvider<FactoryConfigAssistantPilot> pilots;
    private final ToolExecutionGateway gateway;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final PreviewTokenService tokens;
    private final FactoryTradeCaliberConfigStore store;
    private final FactoryTradeCaliberRecognizer recognizer;
    private final ObjectMapper mapper;

    public List<TradeCaliberChoice.Definition> choices(String factoryId) {
        authorize(factoryId);
        return Arrays.stream(TradeCaliberChoice.Policy.values()).map(TradeCaliberChoice.Policy::definition).toList();
    }

    public void requireIsolatedEntry() {
        FactoryConfigAssistantPilot.require(pilots).requireIsolatedRecognition(FactoryTradeCaliberConfigActivation.PROPERTY);
    }

    public Preview preview(String factoryId, String key, String value, String originalUtterance) {
        var principal = authorize(factoryId);
        return prepare(principal, new Request(TradeCaliberChoice.from(key, value), null),
                utterance(originalUtterance));
    }

    public Recognition recognize(String factoryId, String originalUtterance) {
        var principal = authorize(factoryId);
        FactoryConfigAssistantPilot.require(pilots).requireIsolatedRecognition(FactoryTradeCaliberConfigActivation.PROPERTY);
        String text = utterance(originalUtterance);
        var choice = recognizer.recognize(factoryId, text);
        if (choice.isEmpty()) {
            return new Recognition("CLARIFY", "请明确选择本厂一项贸易口径和一个目标值。", null);
        }
        return new Recognition("RECOGNIZED", "已识别一项贸易口径，请核对预览。",
                prepare(principal, new Request(choice.get(), null), text));
    }

    public Preview previewUndo(String factoryId, UUID operationId, String originalUtterance) {
        var principal = authorize(factoryId);
        return prepare(principal, new Request(null, operationId.toString()), utterance(originalUtterance));
    }

    public FactoryTradeCaliberConfigStore.Receipt confirm(String factoryId, String confirmationToken) {
        var principal = authorize(factoryId);
        var token = boundToken(principal, confirmationToken);
        Binding binding = mapper.convertValue(token.parameters(), Binding.class);
        var proof = new ConfirmationProof(confirmationToken, token.commandDigest(),
                token.expiresAt().atZone(ZoneId.systemDefault()).toInstant(), ENTITY_TYPE, binding.operationId());
        String key = NAME + ":" + ToolCommandDigest.persistentSecretFingerprint(confirmationToken);
        var result = execute(principal, binding.request(), binding, token.parameters(), ToolExecutionMode.EXECUTE,
                Optional.of(key), Optional.of(proof));
        switch (result.status()) {
            case SUCCEEDED, IDEMPOTENT_REPLAY, OUTCOME_UNKNOWN -> {
                var receipt = store.readReceipt(factoryId, binding.operationId(), userId(principal));
                if (receipt.isPresent()) {
                    return receipt.get();
                }
                if (result.status() != ToolExecutionStatus.IDEMPOTENT_REPLAY) {
                    throw new BusinessException(409, "暂时无法核实提交结果，请按操作编号查询回执")
                            .withHint("查到操作结果后再决定是否重新预览")
                            .withHintTarget(binding.operationId());
                }
            }
            default -> { }
        }
        throw rejected(result);
    }

    public boolean cancel(String factoryId, String confirmationToken) {
        var principal = authorize(factoryId);
        boundToken(principal, confirmationToken);
        return tokens.cancelToken(confirmationToken, factoryId, userId(principal), "用户取消贸易口径预览");
    }

    public Optional<FactoryTradeCaliberConfigStore.Receipt> receipt(String factoryId, UUID operationId) {
        var principal = authorize(factoryId);
        return store.readReceipt(factoryId, operationId.toString(), userId(principal));
    }

    private Preview prepare(ExecutionPrincipal principal, Request request, String text) {
        var result = execute(principal, request, null, mapper.convertValue(request, PARAMETERS),
                ToolExecutionMode.PREVIEW, Optional.empty(), Optional.empty());
        if (result.status() != ToolExecutionStatus.SUCCEEDED) {
            throw rejected(result);
        }
        var data = result.payload().required("data");
        var plan = mapper.convertValue(data.required("plan"), FactoryTradeCaliberConfigStore.Plan.class);
        if (!plan.canDo()) {
            return new Preview(plan.setting(), plan, null, null, null);
        }

        UUID operationId = UUID.randomUUID();
        var binding = new Binding(request, plan.current(), plan.target(), operationId.toString(), text);
        var token = tokens.createBoundToken(new PreviewTokenService.BoundTokenRequest(
                principal.tenantId(), userId(principal), null, INTENT_CODE, plan.setting().label(),
                NAME, VERSION, ToolExecutionMode.EXECUTE, ENTITY_TYPE, binding.operationId(),
                request.undoOf() == null ? "UPDATE" : "UNDO", mapper.convertValue(binding, PARAMETERS),
                mapper.convertValue(data.required("currentValues"), PARAMETERS),
                Map.of(plan.setting().key(), plan.target().value()), CONFIRMATION_SECONDS));
        return new Preview(plan.setting(), plan, operationId, token.getToken(),
                token.getExpiresAt().atZone(ZoneId.systemDefault()).toInstant());
    }

    private PreviewTokenService.BoundTokenExecution boundToken(ExecutionPrincipal principal, String token) {
        if (token == null || token.length() != 36) {
            throw invalidToken();
        }
        long userId = userId(principal);
        String tenant = principal.tenantId();
        var snapshot = tokens.readBoundSnapshot(token, tenant, userId)
                .filter(meta -> INTENT_CODE.equals(meta.intentCode()) && ENTITY_TYPE.equals(meta.entityType()))
                .orElseThrow(FactoryTradeCaliberConfigService::invalidToken);
        return tokens.readBoundExecution(token, tenant, userId)
                .filter(bound -> NAME.equals(bound.toolName()) && VERSION.equals(bound.descriptorVersion())
                        && bound.executionMode() == ToolExecutionMode.EXECUTE && tenant.equals(bound.tenantId())
                        && snapshot.entityId() != null && snapshot.entityId().equals(bound.parameters().get("operationId")))
                .orElseThrow(FactoryTradeCaliberConfigService::invalidToken);
    }

    private ExecutionPrincipal authorize(String factoryId) {
        var pilot = FactoryConfigAssistantPilot.require(pilots);
        var principal = FactoryConfigAuthorization.require(factoryId, principals, principalPolicy);
        pilot.requireAccess(principal, FactoryTradeCaliberConfigActivation.PROPERTY);
        return principal;
    }

    private ToolExecutionResult execute(ExecutionPrincipal principal, Request request, Binding binding,
                                        Map<String, Object> parameters, ToolExecutionMode mode,
                                        Optional<String> key, Optional<ConfirmationProof> proof) {
        if (ACTIVE.get() != null) {
            throw FactoryConfigAuthorization.forbidden();
        }
        JsonNode json = mapper.valueToTree(parameters);
        String id = UUID.randomUUID().toString();
        var command = new ToolExecutionCommand(id, id, id, NAME, VERSION, json, principal,
                ToolExecutionSource.HTTP_CONTROLLER, mode, key, proof, Optional.empty(), Instant.now().plusSeconds(30));
        ACTIVE.set(new Invocation(principal, request, binding, ToolCommandDigest.parametersHash(json)));
        try {
            return gateway.execute(command);
        } finally {
            ACTIVE.remove();
        }
    }

    static Invocation requireInvocation(Map<String, Object> context, JsonNode parameters) {
        var active = ACTIVE.get();
        if (active == null || !active.factoryId().equals(context.get("factoryId"))
                || !Long.valueOf(active.userId()).equals(context.get("userId"))
                || !active.principal().roles().contains(context.get("userRole"))
                || !active.parametersHash().equals(ToolCommandDigest.parametersHash(parameters))) {
            throw FactoryConfigAuthorization.forbidden();
        }
        return active;
    }

    private static long userId(ExecutionPrincipal principal) {
        return Long.parseLong(principal.principalId());
    }

    private static String utterance(String originalUtterance) {
        String sanitized = RequestAuditSupport.sanitizeText(originalUtterance, 1000);
        if (sanitized == null || sanitized.isBlank() || originalUtterance.length() > 1000) {
            throw new BusinessException(400, "请输入本次配置请求的原话，最多一千字");
        }
        return sanitized;
    }

    private static BusinessException rejected(ToolExecutionResult result) {
        if (result.status() == ToolExecutionStatus.DENIED) {
            return FactoryConfigAuthorization.forbidden();
        }
        if (result.status() == ToolExecutionStatus.CONFIRMATION_REQUIRED) {
            return invalidToken();
        }
        if ("PREVIEW_STALE".equals(result.payload().path("status").asText())
                || result.payload().path("errorCode").asInt() == 409) {
            return FactoryTradeCaliberConfigStore.stale();
        }
        if (result.payload().path("errorCode").asInt() == 404) {
            return new BusinessException(404, "未找到可撤销的本厂操作");
        }
        return new BusinessException(409, "配置操作未通过，请查询回执或重新预览")
                .withHint("若已取得操作编号，请先查询对应回执，再按本厂当前设置重新预览");
    }

    private static BusinessException invalidToken() {
        return new BusinessException(409, "确认凭证无效、已过期或与本次操作不符")
                .withHint("请在本厂重新生成预览，并使用该预览的凭证确认");
    }

    public record Preview(TradeCaliberChoice.Definition setting, FactoryTradeCaliberConfigStore.Plan plan,
                          UUID operationId, String confirmationToken, Instant expiresAt) {
        @Override
        public String toString() {
            return "Preview[operationId=" + operationId + ", expiresAt=" + expiresAt + "]";
        }
    }

    public record Recognition(String status, String message, Preview preview) {}
    record Request(TradeCaliberChoice choice, String undoOf) {}
    record Binding(Request request, FactoryTradeCaliberConfigStore.Snapshot expected,
                   FactoryTradeCaliberConfigStore.Value target, String operationId, String sanitizedUtterance) {}
    record Invocation(ExecutionPrincipal principal, Request request, Binding binding, String parametersHash) {
        String factoryId() { return principal.tenantId(); }
        long userId() { return FactoryTradeCaliberConfigService.userId(principal); }
    }
}
