package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.utils.SecurityUtils;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.gateway.ToolConfirmationLease.Lease;
import com.cretas.aims.ai.tool.gateway.ToolExecutionLedgerService.Reservation;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy.RehydratedPrincipal;
import com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry.ResolvedTool;
import com.cretas.aims.entity.ai.ToolExecutionIdempotencyRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Production fail-closed implementation of the governed Tool execution boundary. */
@Component
@RequiredArgsConstructor
public class DefaultToolExecutionGateway implements ToolExecutionGateway {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(DefaultToolExecutionGateway.class);

    /**
     * 签发时就没有「预览 → 隔一段时间再确认」窗口的凭据类型, 空快照时豁免执行前核对 (白名单, 只收不放):
     * 自动任务在触发当刻按授权铸凭据; 画布配置走服务端方案绑定 (300s 内并发覆盖另记待办)。
     * 另外只新建记录的工具 ({@link ToolExecutor#previewCreatesNewRecordOnly()}) 也豁免。
     * 其余空快照一律照常核对 → 「无法核对」拒绝, 与老入口同口径 (fail-closed)。
     */
    static final Set<String> EMPTY_SNAPSHOT_EXEMPT_ENTITY_TYPES = Set.of("AUTONOMOUS_GRANT", "CANVAS_DIFF");

    /** 豁免执行前核对的次数 (留痕; 每次另有一条 info 日志)。 */
    private final AtomicLong recheckExemptions = new AtomicLong();

    private static final int LEGACY_FAILURE_STATUS_MAX_LENGTH = 64;
    private static final int LEGACY_FAILURE_MESSAGE_MAX_LENGTH = 1_000;

    private final ToolPrincipalPolicy principalPolicy;
    private final ToolRuntimeRegistry runtimeRegistry;
    private final ToolConfirmationLease confirmationLease;
    private final ToolExecutionLedgerService ledgerService;
    private final ObjectMapper objectMapper;

    /** Separate, fail-closed D11B lane; deliberately not part of the approved policy registry. */
    @Autowired
    private LegacyToolMigrationRegistry legacyToolMigrationRegistry;

    @Override
    public ToolExecutionResult execute(ToolExecutionCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("command is required");
        }

        Optional<RehydratedPrincipal> rehydrated =
                principalPolicy.rehydrate(command.principal());
        if (rehydrated.isEmpty()) {
            String auditEventId = ledgerService.beginAudit(command, command.principal());
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.DENIED, GatewayResultCode.PRINCIPAL_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Principal rejected", false);
        }
        RehydratedPrincipal current = rehydrated.get();
        String auditEventId = ledgerService.beginAudit(command, current.principal());

        if (!Instant.now().isBefore(command.deadline())) {
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.TIMEOUT, GatewayResultCode.DEADLINE_EXPIRED);
            return result(command, auditEventId, ToolExecutionStatus.TIMEOUT,
                    emptyPayload(), "Execution deadline expired", false);
        }

        if (current.principal().principalType() == PrincipalType.PLATFORM_USER
                && !platformMayRun(command.toolName())) {
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.DENIED, GatewayResultCode.PLATFORM_WRITE_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), PLATFORM_WRITE_DENIED_MESSAGE, false);
        }

        Optional<ResolvedTool> resolvedOptional =
                runtimeRegistry.resolve(command, current.principal());
        if (resolvedOptional.isEmpty() && legacyToolMigrationRegistry != null) {
            resolvedOptional = legacyToolMigrationRegistry.resolve(command, current.principal());
        }
        if (resolvedOptional.isEmpty()) {
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.DENIED, GatewayResultCode.POLICY_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Tool policy rejected", false);
        }
        ResolvedTool resolved = resolvedOptional.get();
        ToolDescriptor descriptor = resolved.descriptor();

        if (descriptor.egressPolicy().mode() == EgressMode.LEGACY_UNSPECIFIED) {
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.DENIED, GatewayResultCode.POLICY_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Tool egress policy rejected", false);
        }
        if (descriptor.approvalPolicy() != ApprovalPolicy.NOT_REQUIRED) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.APPROVAL_REQUIRED,
                    GatewayResultCode.POLICY_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.APPROVAL_REQUIRED,
                    emptyPayload(), "Approval policy is not implemented", false);
        }
        if (command.mode() == ToolExecutionMode.PREVIEW) {
            return preview(command, current, resolved, auditEventId);
        }
        if (isNonMutatingAction(descriptor.actionType())) {
            return executeNonMutating(command, current, resolved, auditEventId);
        }
        if (descriptor.confirmationPolicy() != ConfirmationPolicy.REQUIRED_FOR_EXECUTION
                || command.confirmationProof().isEmpty()) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    GatewayResultCode.CONFIRMATION_REQUIRED);
            return result(command, auditEventId, ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    emptyPayload(), "Confirmation is required", false);
        }
        if (descriptor.idempotencyPolicy() != IdempotencyPolicy.REQUIRED_FOR_EXECUTION
                || command.idempotencyKey().isEmpty()) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.DENIED,
                    GatewayResultCode.IDEMPOTENCY_REQUIRED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Idempotency key is required", false);
        }

        Long currentUserId = Long.valueOf(current.principal().principalId());
        String commandDigest = ToolCommandDigest.commandDigest(
                current.principal().tenantId(),
                currentUserId,
                command.toolName(),
                descriptor.version(),
                command.mode(),
                command.parameters());
        ConfirmationProof proof = command.confirmationProof().orElseThrow();
        if (!constantTimeEquals(commandDigest, proof.commandDigest())) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    GatewayResultCode.CONFIRMATION_REQUIRED);
            return result(command, auditEventId, ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    emptyPayload(), "Confirmation binding rejected", false);
        }
        String confirmationFingerprint =
                ToolCommandDigest.persistentSecretFingerprint(proof.proofToken());
        String idempotencyKeyHash = ToolCommandDigest.persistentSecretFingerprint(
                command.idempotencyKey().orElseThrow());
        ledgerService.bindSecurityEvidence(
                auditEventId, commandDigest, confirmationFingerprint, idempotencyKeyHash);

        Reservation reservation = new Reservation(
                current.principal(),
                command.toolName(),
                descriptor.version(),
                idempotencyKeyHash,
                commandDigest,
                confirmationFingerprint,
                auditEventId);
        ToolExecutionIdempotencyRecord idempotencyRecord;
        try {
            if (ledgerService.findLegacyUntyped(reservation).isPresent()) {
                // B397: the same request was recorded under the legacy untyped value; replay it.
                return classifyExisting(command, auditEventId, reservation);
            }
            idempotencyRecord = ledgerService.reserve(reservation);
        } catch (DataIntegrityViolationException conflict) {
            return classifyExisting(command, auditEventId, reservation);
        } catch (RuntimeException ledgerUnavailable) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.OUTCOME_UNKNOWN,
                    GatewayResultCode.PERSISTENCE_FINALIZATION_UNCERTAIN);
            return result(command, auditEventId, ToolExecutionStatus.OUTCOME_UNKNOWN,
                    emptyPayload(), "Idempotency ledger unavailable", false);
        }

        if (!Instant.now().isBefore(proof.expiresAt())) {
            return finishReserved(
                    command,
                    idempotencyRecord,
                    auditEventId,
                    ToolExecutionIdempotencyRecord.State.FAILED,
                    ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    GatewayResultCode.CONFIRMATION_REJECTED,
                    emptyPayload(),
                    "Confirmation expired");
        }

        Optional<Lease> leaseOptional;
        try {
            leaseOptional = confirmationLease.claim(
                    command, current.principal(), commandDigest);
        } catch (RuntimeException claimUncertain) {
            return finishReserved(
                    command,
                    idempotencyRecord,
                    auditEventId,
                    ToolExecutionIdempotencyRecord.State.IN_DOUBT,
                    ToolExecutionStatus.OUTCOME_UNKNOWN,
                    GatewayResultCode.CONFIRMATION_CLAIM_UNCERTAIN,
                    emptyPayload(),
                    "Confirmation claim requires reconciliation");
        }
        if (leaseOptional.isEmpty()) {
            return finishReserved(
                    command,
                    idempotencyRecord,
                    auditEventId,
                    ToolExecutionIdempotencyRecord.State.FAILED,
                    ToolExecutionStatus.CONFIRMATION_REQUIRED,
                    GatewayResultCode.CONFIRMATION_REJECTED,
                    emptyPayload(),
                    "Confirmation rejected");
        }
        Lease lease = leaseOptional.get();

        // 执行前业务状态核对: 与老确认入口同一份规则 (PreviewStateRecheck)。凭据认领之后、工具执行之前。
        Optional<ToolExecutionResult> staleBusinessState = recheckBusinessState(
                command, current, resolved, lease, idempotencyRecord, auditEventId);
        if (staleBusinessState.isPresent()) {
            return staleBusinessState.get();
        }

        try {
            JsonNode payload = executeResolved(
                    command, current, resolved, lease.persistedParameters());
            if (payload == null || !payload.isObject() || !payload.has("success")
                    || !payload.get("success").isBoolean()) {
                return outcomeUnknownAfterClaim(
                        command, idempotencyRecord, auditEventId, lease,
                        GatewayResultCode.TOOL_OUTCOME_UNCERTAIN);
            }
            if (payload.get("success").booleanValue() && isUncertainSuccessEnvelope(payload)) {
                return outcomeUnknownAfterClaim(
                        command, idempotencyRecord, auditEventId, lease,
                        GatewayResultCode.TOOL_OUTCOME_UNCERTAIN);
            }
            if (payload.get("success").booleanValue()) {
                if (!safelyResolve(lease, true)) {
                    return finishReserved(
                            command,
                            idempotencyRecord,
                            auditEventId,
                            ToolExecutionIdempotencyRecord.State.IN_DOUBT,
                            ToolExecutionStatus.OUTCOME_UNKNOWN,
                            GatewayResultCode.CONFIRMATION_RESOLUTION_UNCERTAIN,
                            emptyPayload(),
                            "Execution outcome requires reconciliation");
                }
                return finishReserved(
                        command,
                        idempotencyRecord,
                        auditEventId,
                        ToolExecutionIdempotencyRecord.State.SUCCEEDED,
                        ToolExecutionStatus.SUCCEEDED,
                        GatewayResultCode.TOOL_SUCCEEDED,
                        payload,
                        "Tool execution succeeded");
            }
            if ("NEED_MORE_INFO".equals(payload.path("status").asText())) {
                if (!safelyResolve(lease, false)) {
                    return finishReserved(
                            command,
                            idempotencyRecord,
                            auditEventId,
                            ToolExecutionIdempotencyRecord.State.IN_DOUBT,
                            ToolExecutionStatus.OUTCOME_UNKNOWN,
                            GatewayResultCode.CONFIRMATION_RESOLUTION_UNCERTAIN,
                            emptyPayload(),
                            "Execution outcome requires reconciliation");
                }
                return finishReserved(
                        command,
                        idempotencyRecord,
                        auditEventId,
                        ToolExecutionIdempotencyRecord.State.FAILED,
                        ToolExecutionStatus.FAILED,
                        GatewayResultCode.TOOL_NEEDS_INFO,
                        payload,
                        "Tool needs more information");
            }
            return outcomeUnknownAfterClaim(
                    command, idempotencyRecord, auditEventId, lease,
                    GatewayResultCode.TOOL_OUTCOME_UNCERTAIN);
        } catch (Exception uncertainWriteFailure) {
            return outcomeUnknownAfterClaim(
                    command, idempotencyRecord, auditEventId, lease,
                    GatewayResultCode.TOOL_OUTCOME_UNCERTAIN);
        }
    }

    private ToolExecutionResult executeNonMutating(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved,
            String auditEventId) {
        ToolDescriptor descriptor = resolved.descriptor();
        boolean allowedResolutionLane =
                (resolved.lane() == ToolRuntimeRegistry.ResolutionLane.APPROVED_POLICY
                        && descriptor.provenance() == DescriptorProvenance.EXPLICIT)
                || (resolved.lane()
                        == ToolRuntimeRegistry.ResolutionLane.LEGACY_INTENT_DISPATCH_MIGRATION
                        && descriptor.provenance() == DescriptorProvenance.LEGACY_INFERRED);
        boolean exactNonMutatingPolicy = allowedResolutionLane
                && command.mode() == ToolExecutionMode.EXECUTE
                && descriptor.confirmationPolicy() == ConfirmationPolicy.NOT_REQUIRED
                && descriptor.approvalPolicy() == ApprovalPolicy.NOT_REQUIRED
                && descriptor.idempotencyPolicy() == IdempotencyPolicy.NOT_REQUIRED
                && command.confirmationProof().isEmpty()
                && command.approvalProof().isEmpty()
                && command.idempotencyKey().isEmpty();
        if (!exactNonMutatingPolicy) {
            ledgerService.completeAudit(
                    auditEventId, ToolExecutionStatus.DENIED, GatewayResultCode.POLICY_DENIED);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Non-mutating execution policy rejected", false);
        }

        JsonNode payload;
        try {
            payload = executeResolved(command, current, resolved, command.parameters());
        } catch (Exception executionFailure) {
            return finishNonMutatingFailure(command, auditEventId, emptyPayload());
        }
        if (payload == null || !payload.isObject() || !payload.has("success")
                || !payload.get("success").isBoolean()) {
            return finishNonMutatingFailure(command, auditEventId, emptyPayload());
        }
        if (!payload.get("success").booleanValue()) {
            JsonNode safeFailurePayload = resolved.lane()
                    == ToolRuntimeRegistry.ResolutionLane.LEGACY_INTENT_DISPATCH_MIGRATION
                    ? migrationFailurePayload(payload)
                    : emptyPayload();
            return finishNonMutatingFailure(command, auditEventId, safeFailurePayload);
        }
        ledgerService.completeAudit(
                auditEventId, ToolExecutionStatus.SUCCEEDED, GatewayResultCode.TOOL_SUCCEEDED);
        return result(command, auditEventId, ToolExecutionStatus.SUCCEEDED,
                payload, "Tool execution succeeded", false);
    }

    private ToolExecutionResult finishNonMutatingFailure(
            ToolExecutionCommand command,
            String auditEventId,
            JsonNode payload) {
        ledgerService.completeAudit(
                auditEventId,
                ToolExecutionStatus.FAILED,
                GatewayResultCode.TOOL_EXECUTION_FAILED);
        return result(command, auditEventId, ToolExecutionStatus.FAILED,
                payload, "Tool execution failed", false);
    }

    /**
     * The legacy parser needs a very small failure envelope. Never expose Tool-specific data,
     * diagnostics, exception details, or arbitrary extension fields across the Gateway boundary.
     */
    private static JsonNode migrationFailurePayload(JsonNode payload) {
        ObjectNode sanitized = JsonNodeFactory.instance.objectNode();
        sanitized.put("success", false);
        copyIfBoundedTextual(
                payload, sanitized, "status", LEGACY_FAILURE_STATUS_MAX_LENGTH);
        copyIfBoolean(payload, sanitized, "needMoreInfo");
        copyIfBoundedTextual(
                payload, sanitized, "message", LEGACY_FAILURE_MESSAGE_MAX_LENGTH);
        return sanitized;
    }

    private static void copyIfBoundedTextual(
            JsonNode source,
            ObjectNode target,
            String field,
            int maxLength) {
        JsonNode value = source.get(field);
        if (value != null && value.isTextual() && value.textValue().length() <= maxLength) {
            target.set(field, value);
        }
    }

    private static void copyIfBoolean(JsonNode source, ObjectNode target, String field) {
        JsonNode value = source.get(field);
        if (value != null && value.isBoolean()) {
            target.set(field, value);
        }
    }

    private JsonNode executeResolved(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved,
            JsonNode parameters) throws Exception {
        String arguments = objectMapper.writeValueAsString(parameters);
        ToolCall toolCall = ToolCall.of(command.requestId(), command.toolName(), arguments);
        ToolExecutor executor = resolved.executor();
        try (SecurityUtils.Scope trustedUser = trustedUserScope(current);
                AuthenticatedActor.ActorScope trustedActor = trustedActorScope(current);
                PriceSensitiveContext.Scope ignored = PriceSensitiveContext.scopedSpecs(hiddenPriceSpecs(current))) {
            String rawResponse = ToolInvocationEntry.invokeGoverned(
                    executor, toolCall, trustedExecutionContext(command, current, resolved));
            return objectMapper.readTree(rawResponse);
        }
    }

    private static boolean isUncertainSuccessEnvelope(JsonNode payload) {
        if (hasPendingDdl(payload) || hasPendingDdl(payload.path("data"))
                || hasPendingDdl(payload.path("data").path("data"))) {
            return true;
        }
        JsonNode dataSuccess = payload.path("data").get("success");
        if (dataSuccess != null && dataSuccess.isBoolean() && !dataSuccess.booleanValue()) {
            return true;
        }
        JsonNode nestedSuccess = payload.path("data").path("data").get("success");
        return nestedSuccess != null && nestedSuccess.isBoolean() && !nestedSuccess.booleanValue();
    }

    private static boolean hasPendingDdl(JsonNode node) {
        return node != null && node.isObject()
                && "PENDING_DDL".equals(node.path("status").asText());
    }

    /** B397 user-facing refusal for platform accounts on factory write tools (HTTP 403 at the entries). */
    public static final String PLATFORM_WRITE_DENIED_MESSAGE = "平台账号暂不能执行工厂写操作";

    /**
     * Until platform tool access is migrated, a platform principal may only run approved tools whose
     * declared action is READ or ANALYZE. WRITE/UPDATE/DELETE and side-effecting GENERATE/NOTIFY are
     * refused; an unreadable declaration is refused too. Tools without an approved policy are left to
     * admission, which never admits a platform principal on the legacy lane.
     */
    private boolean platformMayRun(String toolName) {
        try {
            return runtimeRegistry.approvedActionType(toolName)
                    .map(DefaultToolExecutionGateway::isNonMutatingAction)
                    .orElse(true);
        } catch (RuntimeException unavailablePolicy) {
            return false;
        }
    }

    private static boolean isNonMutatingAction(ToolExecutor.ActionType actionType) {
        return actionType == ToolExecutor.ActionType.READ
                || actionType == ToolExecutor.ActionType.ANALYZE;
    }

    private ToolExecutionResult preview(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved,
            String auditEventId) {
        ToolDescriptor descriptor = resolved.descriptor();
        if (!descriptor.supportsPreview()) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.PREVIEW_UNSUPPORTED,
                    GatewayResultCode.PREVIEW_UNSUPPORTED);
            return result(command, auditEventId, ToolExecutionStatus.PREVIEW_UNSUPPORTED,
                    emptyPayload(), "Preview is not supported", false);
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(
                    previewResolved(command, current, resolved, command.parameters()));
        } catch (Exception previewFailure) {
            return finishPreview(
                    command,
                    auditEventId,
                    ToolExecutionStatus.FAILED,
                    GatewayResultCode.TOOL_PREVIEW_FAILED,
                    emptyPayload(),
                    "Tool preview failed");
        }
        if (payload == null || !payload.isObject() || !payload.has("success")
                || !payload.get("success").isBoolean()) {
            return finishPreview(
                    command,
                    auditEventId,
                    ToolExecutionStatus.FAILED,
                    GatewayResultCode.TOOL_PREVIEW_FAILED,
                    emptyPayload(),
                    "Tool preview failed");
        }
        if (payload.get("success").booleanValue()) {
            return finishPreview(
                    command,
                    auditEventId,
                    ToolExecutionStatus.SUCCEEDED,
                    GatewayResultCode.TOOL_PREVIEW_SUCCEEDED,
                    payload,
                    "Tool preview succeeded");
        }
        return finishPreview(
                command,
                auditEventId,
                ToolExecutionStatus.FAILED,
                GatewayResultCode.TOOL_PREVIEW_FAILED,
                payload,
                "Tool preview failed");
    }

    private static SecurityUtils.Scope trustedUserScope(RehydratedPrincipal current) {
        if (current != null && current.principal().principalType().isFactoryUserBacked()) {
            try {
                return SecurityUtils.trustedUserIdScope(
                        Long.valueOf(current.principal().principalId()));
            } catch (NumberFormatException ignored) {
                // Policy has already rejected malformed USER ids; retain fail-closed behaviour.
            }
        }
        return SecurityUtils.trustedUserIdScope(null);
    }

    private static AuthenticatedActor.ActorScope trustedActorScope(RehydratedPrincipal current) {
        var principal = current.principal();
        if (principal.principalType().isFactoryUserBacked()
                || principal.principalType() == PrincipalType.PLATFORM_USER) {
            long id = Long.parseLong(principal.principalId());
            if (id > 0) {
                String role = (String) current.executionContext().get("roleCode");
                AuthenticatedActorType actorType = principal.principalType() == PrincipalType.PLATFORM_USER
                        ? AuthenticatedActorType.PLATFORM_ADMIN
                        : AuthenticatedActorType.FACTORY_USER;
                return AuthenticatedActor.trustedAsyncScope(
                        new AuthenticatedActor(actorType, id, principal.tenantId(), role));
            }
        }
        return AuthenticatedActor.trustedAsyncScope(null);
    }

    /** 本次工具调用要隐藏的价格口径 (S5-12: 默认名单口径 / 采购 / 采购或财务 分开判)。 */
    private static java.util.Set<String> hiddenPriceSpecs(RehydratedPrincipal current) {
        java.util.Set<String> hidden = new java.util.HashSet<>();
        if (!canViewPrices(current)) hidden.add(com.cretas.aims.security.PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
        if (!Boolean.TRUE.equals(current.executionContext().get("canViewPurchasePrices"))) {
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE_PRICE);
            // Existing purchase DTO fields retain PURCHASE for approval remapping.
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE);
        }
        if (!Boolean.TRUE.equals(current.executionContext().get("canViewPurchaseOrFinancePrices"))) {
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE_OR_FINANCE);
        }
        return hidden;
    }

    private static boolean canViewPrices(RehydratedPrincipal current) {
        return Boolean.TRUE.equals(current.executionContext().get("canViewPrices"));
    }

    /** The gateway's only preview call site: same trusted user, price scope and egress context as execution. */
    private String previewResolved(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved,
            JsonNode parameters) throws Exception {
        String arguments = objectMapper.writeValueAsString(parameters);
        ToolCall toolCall = ToolCall.of(command.requestId(), command.toolName(), arguments);
        ToolExecutor executor = resolved.executor();
        try (SecurityUtils.Scope trustedUser = trustedUserScope(current);
                PriceSensitiveContext.Scope ignored = PriceSensitiveContext.scopedSpecs(hiddenPriceSpecs(current))) {
            return executor.preview(toolCall, trustedExecutionContext(command, current, resolved));
        }
    }

    /**
     * 执行前业务状态核对 (与老入口 {@code IntentExecutionOrchestrator.confirm} 同一份规则
     * {@link PreviewStateRecheck#recheck}): 凭据记下了预览时的改前值时, 用凭据绑定的参数重跑一次只读预览,
     * 预览之后对象被改过 / 前提不再成立 / 重读失败 / 无法核对 → 本次不执行工具, 凭据记失败 (确定没写入),
     * 回执 {@code status=PREVIEW_STALE} (重新预览能解决) 或 {@code CONFIRM_NOT_SUPPORTED} 与老入口一致。
     *
     * <p>凭据没有记改前值 (空快照) 时, 只有白名单豁免 ({@link #exemptFromRecheck}): 只新建记录的工具、
     * 自动任务凭据、画布配置凭据; 豁免每次打 info 日志并计数。其余空快照照常核对, 得到「无法核对」→
     * {@code CONFIRM_NOT_SUPPORTED}, 与老入口一致。</p>
     */
    private Optional<ToolExecutionResult> recheckBusinessState(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved,
            Lease lease,
            ToolExecutionIdempotencyRecord idempotencyRecord,
            String auditEventId) {
        if (!hasRecordedPriorState(lease.recordedPriorState())
                && exemptFromRecheck(resolved.executor(), lease.issuedEntityType())) {
            long exemptions = recheckExemptions.incrementAndGet();
            log.info("执行前业务状态核对豁免 (空快照白名单): tool={}, entityType={}, source={}, exemptions={}",
                    command.toolName(), lease.issuedEntityType(), command.source(), exemptions);
            return Optional.empty();
        }
        PreviewStateRecheck.ConfirmStateCheck check;
        try {
            Map<String, Object> boundParameters = objectMapper.convertValue(
                    lease.persistedParameters(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            check = PreviewStateRecheck.recheck(
                    resolved.executor(),
                    lease.recordedPriorState(),
                    boundParameters,
                    // 重跑预览用凭据里原样持久化的参数 (就是随后要执行的那一份), 不经 Map 往返改数字表示
                    ignoredCopy -> previewResolved(command, current, resolved, lease.persistedParameters()),
                    objectMapper);
        } catch (RuntimeException recheckUnavailable) {
            // 核对本身出错: 工具还没被调用, 按「重读失败」拒绝 (fail-closed), 不让凭据停在执行中
            check = PreviewStateRecheck.ConfirmStateCheck.reject(
                    PreviewStateRecheck.ConfirmStateCheck.REREAD_FAILED, java.util.List.of(),
                    PreviewStateRecheck.REREAD_FAILED_MESSAGE);
        }
        if (check.proceed()) {
            return Optional.empty();
        }
        // 工具没被调用: 凭据记确定的失败 (不是结果不明), 与老入口一致。释放失败重试一次;
        // 仍失败则留痕, 账本记 CONFIRMATION_RESOLUTION_UNCERTAIN (凭据停在执行中, 由对账任务收成「结果不明」,
        // 用户照提示重新预览; 工具没被调用, 不存在写入半态)。
        boolean released = safelyResolve(lease, false) || safelyResolve(lease, false);
        if (!released) {
            log.warn("执行前核对未通过但凭据释放失败, 凭据将由对账收口: tool={}, code={}",
                    command.toolName(), check.code());
        }
        // 账本结果码与回执口径一致: 重新预览能解决 → PREVIEW_STALE; 无法核对 → CONFIRM_NOT_SUPPORTED
        GatewayResultCode ledgerCode = !released
                ? GatewayResultCode.CONFIRMATION_RESOLUTION_UNCERTAIN
                : check.repreviewHelps() ? GatewayResultCode.PREVIEW_STALE : GatewayResultCode.CONFIRM_NOT_SUPPORTED;
        ObjectNode stale = JsonNodeFactory.instance.objectNode();
        stale.put("success", false);
        stale.put("status", check.responseStatus());
        stale.put("reason", check.code());
        stale.set("changedFields", objectMapper.valueToTree(check.changedFields()));
        stale.put("needsRepreview", check.repreviewHelps());
        stale.put("message", check.message());
        return Optional.of(finishReserved(
                command,
                idempotencyRecord,
                auditEventId,
                ToolExecutionIdempotencyRecord.State.FAILED,
                ToolExecutionStatus.FAILED,
                ledgerCode,
                stale,
                check.message()));
    }

    /** 空快照豁免白名单: 只新建记录的工具, 或签发即执行 / 另有服务端绑定的凭据类型。 */
    static boolean exemptFromRecheck(ToolExecutor executor, String issuedEntityType) {
        return executor.previewCreatesNewRecordOnly()
                || (issuedEntityType != null && EMPTY_SNAPSHOT_EXEMPT_ENTITY_TYPES.contains(issuedEntityType));
    }

    /** 自本进程启动以来豁免执行前核对的次数。 */
    long recheckExemptionCount() {
        return recheckExemptions.get();
    }

    private boolean hasRecordedPriorState(String recordedPriorStateJson) {
        if (recordedPriorStateJson == null || recordedPriorStateJson.isBlank()) {
            return false;
        }
        try {
            JsonNode recorded = objectMapper.readTree(recordedPriorStateJson);
            // 读不出 / 不是对象: 记了却无法核对, 交给 recheck 按 REREAD_FAILED 拒绝 (fail-closed)
            return recorded == null || !recorded.isObject() || recorded.size() > 0;
        } catch (Exception unreadable) {
            return true;
        }
    }

    private ToolExecutionResult finishPreview(
            ToolExecutionCommand command,
            String auditEventId,
            ToolExecutionStatus status,
            GatewayResultCode resultCode,
            JsonNode payload,
            String message) {
        ledgerService.completeAudit(auditEventId, status, resultCode);
        return result(command, auditEventId, status, payload, message, false);
    }

    private ToolExecutionResult classifyExisting(
            ToolExecutionCommand command,
            String auditEventId,
            Reservation reservation) {
        Optional<ToolExecutionIdempotencyRecord> existingOptional =
                ledgerService.findExisting(reservation);
        if (existingOptional.isEmpty()) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.OUTCOME_UNKNOWN,
                    GatewayResultCode.IN_FLIGHT_OR_IN_DOUBT);
            return result(command, auditEventId, ToolExecutionStatus.OUTCOME_UNKNOWN,
                    emptyPayload(), "Idempotency state is unavailable", false);
        }
        ToolExecutionIdempotencyRecord existing = existingOptional.get();
        boolean exactBinding = reservation.principal().businessType().equals(existing.getBusinessType())
                && constantTimeEquals(reservation.commandDigest(), existing.getCommandDigest())
                && constantTimeEquals(
                        reservation.confirmationFingerprint(), existing.getConfirmationFingerprint());
        if (!exactBinding) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.DENIED,
                    GatewayResultCode.IDEMPOTENCY_CONFLICT);
            return result(command, auditEventId, ToolExecutionStatus.DENIED,
                    emptyPayload(), "Idempotency key conflicts with another command", false);
        }
        if (existing.getState() == ToolExecutionIdempotencyRecord.State.SUCCEEDED
                || existing.getState() == ToolExecutionIdempotencyRecord.State.FAILED) {
            ledgerService.completeAudit(
                    auditEventId,
                    ToolExecutionStatus.IDEMPOTENT_REPLAY,
                    GatewayResultCode.IDEMPOTENT_REPLAY);
            ObjectNode replayPayload = JsonNodeFactory.instance.objectNode();
            replayPayload.put("originalStatus", existing.getOutcomeStatus() == null
                    ? "UNKNOWN" : existing.getOutcomeStatus().name());
            return result(command, auditEventId, ToolExecutionStatus.IDEMPOTENT_REPLAY,
                    replayPayload, "Previous completed result replayed without execution", true);
        }
        ledgerService.completeAudit(
                auditEventId,
                ToolExecutionStatus.OUTCOME_UNKNOWN,
                GatewayResultCode.IN_FLIGHT_OR_IN_DOUBT);
        return result(command, auditEventId, ToolExecutionStatus.OUTCOME_UNKNOWN,
                emptyPayload(), "Execution is in progress or requires reconciliation", false);
    }

    private ToolExecutionResult outcomeUnknownAfterClaim(
            ToolExecutionCommand command,
            ToolExecutionIdempotencyRecord record,
            String auditEventId,
            Lease lease,
            GatewayResultCode resultCode) {
        safelyResolve(lease, false);
        return finishReserved(
                command,
                record,
                auditEventId,
                ToolExecutionIdempotencyRecord.State.IN_DOUBT,
                ToolExecutionStatus.OUTCOME_UNKNOWN,
                resultCode,
                emptyPayload(),
                "Execution outcome requires reconciliation");
    }

    private ToolExecutionResult finishReserved(
            ToolExecutionCommand command,
            ToolExecutionIdempotencyRecord record,
            String auditEventId,
            ToolExecutionIdempotencyRecord.State state,
            ToolExecutionStatus status,
            GatewayResultCode code,
            JsonNode payload,
            String message) {
        try {
            ledgerService.completeExecution(record.getId(), auditEventId, state, status, code);
            return result(command, auditEventId, status, payload, message, false);
        } catch (RuntimeException finalizationFailure) {
            try {
                ledgerService.completeExecution(
                        record.getId(),
                        auditEventId,
                        ToolExecutionIdempotencyRecord.State.IN_DOUBT,
                        ToolExecutionStatus.OUTCOME_UNKNOWN,
                        GatewayResultCode.PERSISTENCE_FINALIZATION_UNCERTAIN);
            } catch (RuntimeException ignored) {
                // A committed terminal row or sticky IN_PROGRESS reservation already blocks retry.
            }
            return result(command, auditEventId, ToolExecutionStatus.OUTCOME_UNKNOWN,
                    emptyPayload(), "Execution outcome requires reconciliation", false);
        }
    }

    private static Map<String, Object> trustedExecutionContext(
            ToolExecutionCommand command,
            RehydratedPrincipal current,
            ResolvedTool resolved) {
        ToolDescriptor descriptor = resolved.descriptor();
        Optional<ToolEgressPermit> permit = switch (descriptor.egressPolicy().mode()) {
            case DENY_ALL -> Optional.empty();
            case ALLOWLIST_ONLY -> Optional.of(new ToolEgressPermit(
                    descriptor.toolName(),
                    descriptor.version(),
                    command.requestId(),
                    command.deadline(),
                    descriptor.egressPolicy().allowedDestinations()));
            case LEGACY_UNSPECIFIED -> throw new SecurityException(
                    "Legacy egress policy cannot execute");
        };
        return ToolEgressPermit.trustedExecutionContext(current.executionContext(), permit);
    }

    private static ToolExecutionResult result(
            ToolExecutionCommand command,
            String auditEventId,
            ToolExecutionStatus status,
            JsonNode payload,
            String message,
            boolean replayed) {
        return new ToolExecutionResult(
                command.requestId(),
                command.toolName(),
                command.expectedDescriptorVersion(),
                auditEventId,
                command.traceId(),
                status,
                payload,
                message,
                replayed);
    }

    private static ObjectNode emptyPayload() {
        return JsonNodeFactory.instance.objectNode();
    }

    private boolean safelyResolve(Lease lease, boolean success) {
        try {
            return confirmationLease.resolve(lease, success);
        } catch (RuntimeException resolutionUncertain) {
            return false;
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(
                left.getBytes(StandardCharsets.US_ASCII),
                right.getBytes(StandardCharsets.US_ASCII));
    }
}
