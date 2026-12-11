package com.cretas.aims.service.yield.costview;

import com.cretas.aims.audit.RequestAuditSupport;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.datacenter.OperationLogService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions.Scope;
import com.cretas.aims.service.yield.costview.CostLaborImportToken.Change;
import com.cretas.aims.service.yield.costview.CostLaborImportToken.Payload;
import com.cretas.aims.service.yield.costview.CostLaborImportWorkbook.InputRow;
import com.cretas.aims.service.yield.costview.CostLaborImportWorkbook.TemplateRow;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Filter;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class CostLaborImportService {
    public static final int MAX_FILE_BYTES = CostLaborImportWorkbook.MAX_FILE_BYTES;
    private static final String MODULE = "PRODUCTION_PLAN";
    private static final String RECEIPT_ACTION = "CONFIRM_LABOR_IMPORT";
    private static final String RECEIPT_TYPE = "CostLaborImport";

    private final CostLaborReviewService review;
    private final ProductionPlanRepository plans;
    private final ProductionPlanService planService;
    private final CostLaborImportWorkbook workbook;
    private final CostLaborImportToken tokens;
    private final BusinessRowScope rowScope;
    private final ProductionCostConsistency consistency;
    private final FinishedGoodsReservationLock inventoryLock;
    private final OperationLogRepository operationLogs;
    private final OperationLogService audit;
    private final EntityManager em;

    public record PreviewRow(int line, String planId, String planNumber, BigDecimal before,
                             BigDecimal after, String error, String hint) {}
    public record Preview(List<PreviewRow> rows, int changeCount, BigDecimal total,
                          String token, Instant expiresAt) {}
    public record SavedRow(int line, String planId, BigDecimal actualLaborCost) {}
    public record Confirmation(List<SavedRow> rows, boolean replayed) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] template(String factoryId, Filter filter) {
        var result = review.review(factoryId, filter, false);
        var byPlan = new LinkedHashMap<String, CostLaborReviewService.Row>();
        var processes = new HashMap<String, LinkedHashSet<String>>();
        for (var row : result.rows()) {
            if (row.orderId() == null) continue;
            byPlan.putIfAbsent(row.orderId(), row);
            String process = row.processName() == null ? row.processId() : row.processName();
            if (process != null) processes.computeIfAbsent(row.orderId(), ignored -> new LinkedHashSet<>()).add(process);
        }
        var visible = new ArrayList<TemplateRow>();
        var found = loadPlans(factoryId, byPlan.keySet());
        var creators = rowScope.creatorIds(factoryId);
        for (var entry : byPlan.entrySet()) {
            var plan = found.get(entry.getKey());
            if (plan == null || !withinCreatorScope(plan, creators)) continue;
            var row = entry.getValue();
            visible.add(new TemplateRow(plan.getId(), plan.getPlanNumber(),
                    row.productName() == null ? row.productId() : row.productName(),
                    String.join(", ", processes.getOrDefault(plan.getId(), new LinkedHashSet<>())),
                    plan.getActualLaborCost()));
        }
        if (visible.size() > CostLaborImportWorkbook.MAX_ROWS) throw error(400, "tooManyPlans");
        return workbook.template(factoryId, filter, result.dataAsOf(), visible);
    }

    @Transactional(readOnly = true)
    public Preview preview(String factoryId, Long actorId, byte[] file) {
        var inputs = workbook.read(file);
        if (inputs.isEmpty()) throw error(400, "noChanges");
        var occurrences = new HashMap<String, Integer>();
        for (var input : inputs) {
            if (input.planId() != null) occurrences.merge(input.planId(), 1, Integer::sum);
        }
        var found = loadPlans(factoryId, occurrences.keySet());
        var creators = rowScope.creatorIds(factoryId);
        var hidden = review.hiddenScope(factoryId);
        var rows = new ArrayList<PreviewRow>();
        var changes = new ArrayList<Change>();
        BigDecimal total = BigDecimal.ZERO;
        for (var input : inputs) {
            var plan = input.planId() == null ? null : found.get(input.planId());
            if (plan == null || !visible(plan, creators, hidden)) {
                rows.add(problem(input, null, "planUnavailable"));
                continue;
            }
            if (occurrences.get(input.planId()) > 1) {
                rows.add(problem(input, plan, "duplicate"));
                continue;
            }
            if (input.problem() != null) {
                rows.add(problem(input, plan, input.problem()));
                continue;
            }
            try {
                consistency.assertAffectedPeriodsOpen(factoryId, plan.getId());
            } catch (BusinessException e) {
                if (!"COST_PERIOD_NOT_OPEN".equals(e.getErrorCode())) throw e;
                rows.add(problem(input, plan, "closedPeriod"));
                continue;
            }
            rows.add(new PreviewRow(input.line(), plan.getId(), plan.getPlanNumber(), plan.getActualLaborCost(),
                    input.amount(), null, null));
            changes.add(new Change(input.line(), plan.getId(), version(plan), plan.getActualLaborCost(), input.amount()));
            total = total.add(input.amount());
        }
        if (changes.size() != inputs.size()) return new Preview(List.copyOf(rows), changes.size(), total, null, null);
        var expiresAt = Instant.now().plus(CostLaborImportToken.VALIDITY).truncatedTo(ChronoUnit.SECONDS);
        var payload = new Payload(factoryId, actorId, sha256(file), List.copyOf(changes));
        return new Preview(List.copyOf(rows), changes.size(), total, tokens.issue(payload, expiresAt), expiresAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Confirmation confirm(String factoryId, Long actorId, String token) {
        var verified = tokens.verify(token, factoryId, actorId);
        // Same lock order as manual cost updates and settlement: inventory, accounting, then plan rows.
        inventoryLock.beforeMultiBatchWrite(factoryId);
        ProductionCostConsistency.lockFactory(em, factoryId);
        // The wait for the locks consumes part of the preview's lifetime.
        tokens.verify(token, factoryId, actorId);
        var changes = verified.payload().changes();
        var creators = rowScope.creatorIds(factoryId);
        var hidden = review.hiddenScope(factoryId);
        var locked = new HashMap<String, ProductionPlan>();
        for (String id : new TreeSet<>(changes.stream().map(Change::planId).toList())) {
            if (plans.lockStatusForUpdate(id, factoryId).isEmpty()) throw error(409, "version");
            var plan = plans.findByIdAndFactoryId(id, factoryId).orElseThrow(() -> error(409, "version"));
            // A visibility calculation may already have loaded this plan into the persistence context.
            em.refresh(plan);
            if (!visible(plan, creators, hidden)) throw error(409, "version");
            locked.put(id, plan);
        }
        // The receipt and all updates commit together. An ambiguous response or a restart between
        // COMMIT and the HTTP reply therefore cannot repeat either the updates or the recalculation.
        boolean replayed = operationLogs.findByFilters(factoryId, MODULE, RECEIPT_ACTION, actorId,
                RECEIPT_TYPE, verified.id(), null, null, PageRequest.of(0, 1))
                .stream().anyMatch(receipt -> Boolean.TRUE.equals(receipt.getSuccess()));
        if (replayed) return new Confirmation(changes.stream()
                .map(change -> new SavedRow(change.line(), change.planId(), change.after().setScale(2))).toList(), true);
        for (var change : changes) {
            var plan = locked.get(change.planId());
            if (!Objects.equals(change.updatedAt(), version(plan))
                    || !Objects.equals(change.before(), plan.getActualLaborCost())) throw error(409, "version");
        }
        for (var change : changes) {
            try {
                planService.updateActualCosts(factoryId, change.planId(), null, change.after(), null, null);
            } catch (BusinessException e) {
                if ("COST_PERIOD_NOT_OPEN".equals(e.getErrorCode())) throw error(409, "closedPeriod");
                throw e;
            }
        }
        em.flush();
        var rows = new ArrayList<SavedRow>();
        for (var change : changes) {
            var plan = locked.get(change.planId());
            em.refresh(plan);
            rows.add(new SavedRow(change.line(), change.planId(), plan.getActualLaborCost()));
        }
        operationLogs.save(OperationLog.builder().factoryId(factoryId).userId(actorId)
                .module(MODULE).action(RECEIPT_ACTION).entityType(RECEIPT_TYPE).entityId(verified.id())
                .newValue(Map.of("sha256", verified.payload().fileHash(), "rows", changes.size())).build());
        auditIfConfirmationRollsBack(factoryId, actorId, token);
        return new Confirmation(List.copyOf(rows), false);
    }

    private void auditIfConfirmationRollsBack(String factoryId, Long actorId, String token) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    // The async audit uses a separate transaction. Its action and identifier are
                    // distinct from the durable success receipt used for idempotent replay.
                    audit.record(OperationLog.builder().factoryId(factoryId).userId(actorId)
                            .module(MODULE).action("CONFIRM_LABOR_IMPORT_ROLLBACK").entityType(RECEIPT_TYPE)
                            .entityId(sha256(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                            .success(false).errorMessage("COST_LABOR_IMPORT_TRANSACTION_ROLLED_BACK").build());
                    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                        RequestAuditSupport.markExplicitAudit(attrs.getRequest());
                    }
                } catch (RuntimeException failure) {
                    log.error("Labor import rollback audit submission failed: factory={}, errorType={}",
                            factoryId, failure.getClass().getSimpleName());
                }
            }
        });
    }

    private Map<String, ProductionPlan> loadPlans(String factoryId, java.util.Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return plans.findByFactoryIdAndIdIn(factoryId, ids).stream()
                .collect(Collectors.toMap(ProductionPlan::getId, Function.identity()));
    }

    private static boolean visible(ProductionPlan plan, List<Long> creators, Scope hidden) {
        return withinCreatorScope(plan, creators)
                && (plan.getProductTypeId() == null || !hidden.productTypeIds().contains(plan.getProductTypeId()))
                && !hidden.planIds().contains(plan.getId());
    }

    private static boolean withinCreatorScope(ProductionPlan plan, List<Long> creators) {
        return creators == null || (plan.getCreatedBy() != null && creators.contains(plan.getCreatedBy()));
    }

    private static String version(ProductionPlan plan) {
        return plan.getUpdatedAt() == null ? null : plan.getUpdatedAt().toString();
    }

    private static PreviewRow problem(InputRow input, ProductionPlan plan, String reason) {
        String key = "costLaborImport." + reason;
        return new PreviewRow(input.line(), plan == null ? null : plan.getId(),
                plan == null ? null : plan.getPlanNumber(), plan == null ? null : plan.getActualLaborCost(),
                input.amount(), ErrorMessages.text(key), ErrorMessages.text(key + ".hint"));
    }

    public static BusinessException error(int status, String reason) {
        String key = "costLaborImport." + reason;
        return new BusinessException(status, ErrorMessages.text(key))
                .withCode("COST_LABOR_IMPORT_" + reason.toUpperCase(java.util.Locale.ROOT))
                .withHint(ErrorMessages.text(key + ".hint"));
    }

    private static String sha256(byte[] file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
