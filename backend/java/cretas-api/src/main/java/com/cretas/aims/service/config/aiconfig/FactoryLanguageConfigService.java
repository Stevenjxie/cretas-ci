package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolCommandDigest;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionResult;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolExecutionStatus;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.audit.RequestAuditSupport;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigText.*;

@Service
@Conditional(FactoryLanguageConfigActivation.class)
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class FactoryLanguageConfigService {
    public static final String ENABLED_PROPERTY = "cretas.ai.config.language-contract-enabled";
    public static final String NAME = "factory_language_config_update";
    public static final String VERSION = "1.0.0";
    public static final String SETTING = "language";
    public static final String PERMISSION = "system:read_write";
    public static final Set<String> ROLES = Set.of("factory_super_admin", "permission_admin");
    static final String ENTITY_TYPE = "FACTORY_LANGUAGE_CONFIG";
    private static final String INTENT_CODE = "AI_FACTORY_LANGUAGE_CONFIG";
    private static final int CONFIRMATION_SECONDS = 300;
    private static final TypeReference<Map<String, Object>> PARAMETERS = new TypeReference<>() {};
    private static final ThreadLocal<Invocation> ACTIVE = new ThreadLocal<>();

    private final ObjectProvider<FactoryConfigAssistantPilot> pilots;
    private final ToolExecutionGateway gateway;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final PreviewTokenService tokens;
    private final FactoryLanguageConfigStore store;
    private final ObjectMapper mapper;
    private final FactoryLanguageRecognizer recognizer;

    public Choices choices(String factoryId) {
        authorize(factoryId);
        return new Choices(FactoryLanguageChoice.options(), CHOOSE.text(), RequestLocaleContext.currentLanguage());
    }

    public Recognition recognize(String factoryId, String originalUtterance) {
        ExecutionPrincipal principal = authorize(factoryId);
        FactoryConfigAssistantPilot.require(pilots).requireIsolatedRecognition(ENABLED_PROPERTY);
        String utterance = requireUtterance(originalUtterance);
        return recognizer.recognize(factoryId, utterance)
                .map(choice -> {
                    var preview = prepare(principal, new Request(choice.code(), null), utterance);
                    return new Recognition("RECOGNIZED", preview, preview.plan().display().message(),
                            RequestLocaleContext.currentLanguage());
                })
                .orElseGet(() -> new Recognition("CLARIFY", null, CHOOSE.text(),
                        RequestLocaleContext.currentLanguage()));
    }

    public void requireIsolatedEntry() {
        FactoryConfigAssistantPilot.require(pilots).requireIsolatedRecognition(ENABLED_PROPERTY);
    }

    public Preview preview(String factoryId, String targetLanguage, String originalUtterance) {
        ExecutionPrincipal principal = authorize(factoryId);
        var choice = FactoryLanguageChoice.fromCode(targetLanguage).orElseThrow(() ->
                UNSUPPORTED.error(400, "UNSUPPORTED_LANGUAGE"));
        return prepare(principal, new Request(choice.code(), null), requireUtterance(originalUtterance));
    }

    public Preview previewUndo(String factoryId, UUID operationId, String originalUtterance) {
        ExecutionPrincipal principal = authorize(factoryId);
        if (operationId == null) {
            throw BAD_FIELDS.error(400, "INVALID_CONFIG_REQUEST");
        }
        return prepare(principal, new Request(null, operationId.toString()), requireUtterance(originalUtterance));
    }

    public FactoryLanguageConfigStore.Receipt confirm(String factoryId, String confirmationToken) {
        ExecutionPrincipal principal = authorize(factoryId);
        var token = boundToken(principal, confirmationToken);
        Map<String, Object> parameters = token.parameters();
        Binding binding = mapper.convertValue(parameters, Binding.class);
        var proof = new ConfirmationProof(confirmationToken, token.commandDigest(),
                token.expiresAt().atZone(ZoneId.systemDefault()).toInstant(),
                ENTITY_TYPE, binding.operationId());
        String key = NAME + ":" + ToolCommandDigest.persistentSecretFingerprint(confirmationToken);
        ToolExecutionResult result = execute(principal, binding.request(), binding, parameters,
                ToolExecutionMode.EXECUTE, Optional.of(key), Optional.of(proof));
        boolean mayHaveCommitted = switch (result.status()) {
            case SUCCEEDED, IDEMPOTENT_REPLAY, OUTCOME_UNKNOWN -> true;
            default -> false;
        };
        if (mayHaveCommitted) {
            var persisted = store.readReceipt(factoryId, binding.operationId(), userId(principal));
            if (persisted.isPresent()) {
                return persisted.get();
            }
            if (result.status() == ToolExecutionStatus.SUCCEEDED
                    || result.status() == ToolExecutionStatus.OUTCOME_UNKNOWN) {
                throw UNVERIFIED.error(409, "CONFIG_OUTCOME_UNVERIFIED").withHint(CHECK_RECEIPT.text())
                        .withHintTarget(binding.operationId());
            }
        }
        throw rejected(result);
    }

    public Cancellation cancel(String factoryId, String confirmationToken) {
        ExecutionPrincipal principal = authorize(factoryId);
        boundToken(principal, confirmationToken);
        boolean cancelled = tokens.cancelToken(confirmationToken, factoryId, userId(principal), "factory-language-cancelled");
        return new Cancellation(cancelled, (cancelled ? CANCELLED : CANNOT_CANCEL).text(),
                RequestLocaleContext.currentLanguage());
    }

    public FactoryLanguageConfigStore.Receipt receipt(String factoryId, UUID operationId) {
        ExecutionPrincipal principal = authorize(factoryId);
        return store.readReceipt(factoryId, operationId.toString(), userId(principal))
                .orElseThrow(() -> RECEIPT_MISSING.error(404, "CONFIG_RECEIPT_MISSING"));
    }

    private static String requireUtterance(String utterance) {
        if (utterance == null || utterance.isBlank() || utterance.length() > 1000) {
            throw BAD_UTTERANCE.error(400, "INVALID_CONFIG_UTTERANCE");
        }
        return utterance;
    }

    private Preview prepare(ExecutionPrincipal principal, Request request, String originalUtterance) {
        String utterance = RequestAuditSupport.sanitizeText(originalUtterance, 1000);
        if (utterance.isBlank()) {
            throw BAD_UTTERANCE.error(400, "INVALID_CONFIG_UTTERANCE");
        }
        ToolExecutionResult result = execute(principal, request, null, mapper.convertValue(request, PARAMETERS),
                ToolExecutionMode.PREVIEW, Optional.empty(), Optional.empty());
        if (result.status() != ToolExecutionStatus.SUCCEEDED) {
            throw rejected(result);
        }
        JsonNode data = result.payload().required("data");
        var plan = mapper.convertValue(data.required("plan"), FactoryLanguageConfigStore.Plan.class);
        if (!plan.canDo()) {
            return new Preview(plan, null, null, null);
        }
        String operationId = UUID.randomUUID().toString();
        var binding = new Binding(request, plan.current(), plan.targetLanguage(), operationId, utterance);
        var token = tokens.createBoundToken(new PreviewTokenService.BoundTokenRequest(
                principal.tenantId(), userId(principal), null, INTENT_CODE, SETTING,
                NAME, VERSION, ToolExecutionMode.EXECUTE, ENTITY_TYPE, operationId,
                request.undoOf() == null ? "UPDATE" : "UNDO", mapper.convertValue(binding, PARAMETERS),
                plan.current().asValues(), Map.of(SETTING, plan.targetLanguage()), CONFIRMATION_SECONDS));
        return new Preview(plan, UUID.fromString(operationId), token.getToken(),
                token.getExpiresAt().atZone(ZoneId.systemDefault()).toInstant());
    }

    private PreviewTokenService.BoundTokenExecution boundToken(ExecutionPrincipal principal, String token) {
        if (token == null || token.length() != 36) {
            throw invalidToken();
        }
        var snapshot = tokens.readBoundSnapshot(token, principal.tenantId(), userId(principal))
                .filter(meta -> INTENT_CODE.equals(meta.intentCode()) && ENTITY_TYPE.equals(meta.entityType()))
                .orElseThrow(FactoryLanguageConfigService::invalidToken);
        var execution = tokens.readBoundExecution(token, principal.tenantId(), userId(principal))
                .filter(bound -> NAME.equals(bound.toolName()) && VERSION.equals(bound.descriptorVersion())
                        && bound.executionMode() == ToolExecutionMode.EXECUTE
                        && principal.tenantId().equals(bound.tenantId()))
                .orElseThrow(FactoryLanguageConfigService::invalidToken);
        if (snapshot.entityId() == null || !snapshot.entityId().equals(execution.parameters().get("operationId"))) {
            throw invalidToken();
        }
        return execution;
    }

    private ExecutionPrincipal authorize(String factoryId) {
        var pilot = FactoryConfigAssistantPilot.require(pilots);
        var actor = AuthenticatedActor.fromCurrentRequest()
                .filter(candidate -> candidate.type() == AuthenticatedActorType.FACTORY_USER)
                .orElseThrow(FactoryLanguageConfigService::forbidden);
        if (factoryId == null || factoryId.isBlank() || !factoryId.equals(actor.factoryId())
                || Set.of("GLOBAL", "PLATFORM", "SHARED").contains(factoryId.toUpperCase(Locale.ROOT))
                || actor.role() == null || !ROLES.contains(actor.role())) {
            throw forbidden();
        }
        ExecutionPrincipal asserted;
        try {
            asserted = principals.create(
                    PrincipalType.fromActor(actor.type()), factoryId, actor.id(), actor.role());
        } catch (SecurityException error) {
            throw forbidden();
        }
        ExecutionPrincipal current = principalPolicy.rehydrate(asserted)
                .map(ToolPrincipalPolicy.RehydratedPrincipal::principal)
                .filter(candidate -> candidate.roles().equals(Set.of(actor.role())))
                .filter(candidate -> candidate.permissions().contains(PERMISSION))
                .filter(candidate -> FactoryType.valueOf(candidate.businessType()).hasProductionCapability())
                .orElseThrow(FactoryLanguageConfigService::forbidden);
        pilot.requireAccess(current, ENABLED_PROPERTY);
        return current;
    }

    private ToolExecutionResult execute(ExecutionPrincipal principal, Request request, Binding binding,
            Map<String, Object> parameters, ToolExecutionMode mode,
            Optional<String> key, Optional<ConfirmationProof> proof) {
        if (ACTIVE.get() != null) {
            throw forbidden();
        }
        JsonNode json = mapper.valueToTree(parameters);
        String id = UUID.randomUUID().toString();
        var command = new ToolExecutionCommand(id, id, id, NAME, VERSION, json, principal,
                ToolExecutionSource.HTTP_CONTROLLER, mode, key, proof, Optional.empty(), Instant.now().plusSeconds(30));
        ACTIVE.set(new Invocation(principal, request, binding, ToolCommandDigest.parametersHash(json), false));
        try {
            ToolExecutionResult result = gateway.execute(command);
            if (ACTIVE.get().staleWrite()) {
                throw CONFLICT.error(409, "PREVIEW_STALE").withHint(REPREVIEW.text());
            }
            return result;
        } finally {
            ACTIVE.remove();
        }
    }

    static Invocation requireInvocation(Map<String, Object> context, JsonNode parameters) {
        Invocation active = ACTIVE.get();
        if (active == null || !active.principal().tenantId().equals(context.get("factoryId"))
                || !Long.valueOf(userId(active.principal())).equals(context.get("userId"))
                || !active.principal().roles().contains(context.get("userRole"))
                || !active.parametersHash().equals(ToolCommandDigest.parametersHash(parameters))) {
            throw forbidden();
        }
        return active;
    }

    private static long userId(ExecutionPrincipal principal) {
        return Long.parseLong(principal.principalId());
    }

    private static BusinessException rejected(ToolExecutionResult result) {
        if (result.status() == ToolExecutionStatus.DENIED) {
            return forbidden();
        }
        if (result.status() == ToolExecutionStatus.CONFIRMATION_REQUIRED) {
            return invalidToken();
        }
        if ("PREVIEW_STALE".equals(result.payload().path("status").asText())) {
            return CONFLICT.error(409, "PREVIEW_STALE").withHint(REPREVIEW.text());
        }
        return UNVERIFIED.error(409, "CONFIG_OPERATION_FAILED").withHint(CHECK_RECEIPT.text());
    }

    static BusinessException forbidden() {
        return FORBIDDEN.error(403, "CONFIG_ACCESS_DENIED");
    }

    private static BusinessException invalidToken() {
        return CONFIRMATION_INVALID_MESSAGE.error(409, "INVALID_CONFIG_CONFIRMATION").withHint(REPREVIEW.text());
    }

    public record Option(String code, String label) {}
    public record Choices(List<Option> options, String message, String responseLanguage) {}
    public record Recognition(String status, Preview preview, String message, String responseLanguage) {}
    public record Cancellation(boolean cancelled, String message, String responseLanguage) {}

    public record Preview(FactoryLanguageConfigStore.Plan plan, UUID operationId,
                          String confirmationToken, Instant expiresAt) {
        @Override
        public String toString() {
            return "Preview[operationId=" + operationId + ", expiresAt=" + expiresAt + "]";
        }
    }

    record Request(String targetLanguage, String undoOf) {}
    record Binding(Request request, FactoryLanguageConfigStore.Snapshot expected,
                   String targetLanguage, String operationId, String sanitizedUtterance) {}
    record Invocation(ExecutionPrincipal principal, Request request, Binding binding, String parametersHash,
                      boolean staleWrite) {
        long userId() { return FactoryLanguageConfigService.userId(principal); }

        // The gateway conservatively hides failures during a write. Keep the confirmed no-write conflict
        // in this invocation so only the dedicated caller can return a fresh-preview instruction.
        BusinessException rejectStaleWrite() {
            ACTIVE.set(new Invocation(principal, request, binding, parametersHash, true));
            return CONFLICT.error(409, "PREVIEW_STALE").withHint(REPREVIEW.text());
        }
    }
}
