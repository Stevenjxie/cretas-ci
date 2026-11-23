package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Example;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.ENTITY_TYPE;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.SETTING;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.requireInvocation;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigText.*;

@Service
@RequiredArgsConstructor
public class FactoryLanguageConfigStore {
    private static final String MODULE = "FACTORY_CONFIG";
    private static final String ACTION = "AI_FACTORY_LANGUAGE_CHANGE";
    private static final String UNDO_OF = "undoOf";

    private final FactorySettingsRepository settings;
    private final OperationLogRepository logs;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Map<String, Object> previewFromGateway(Map<String, Object> context, JsonNode parameters) {
        var invocation = requireInvocation(context, parameters);
        String factoryId = invocation.principal().tenantId();
        Plan plan = plan(factoryId, invocation.request(), snapshot(settings.findByFactoryId(factoryId)));
        return Map.of("plan", plan, "currentValues", plan.current().asValues(),
                "canDo", plan.canDo(), "message", plan.display().message());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Map<String, Object> executeFromGateway(Map<String, Object> context, JsonNode parameters) {
        var invocation = requireInvocation(context, parameters);
        var binding = invocation.binding();
        if (binding == null) {
            throw FactoryLanguageConfigService.forbidden();
        }
        String factoryId = invocation.principal().tenantId();
        Optional<FactorySettings> row = settings.findByFactoryId(factoryId);
        Snapshot before = snapshot(row);
        Plan currentPlan = plan(factoryId, invocation.request(), before);
        if (!currentPlan.canDo() || !before.equals(binding.expected())
                || !Objects.equals(currentPlan.targetLanguage(), binding.targetLanguage())) {
            throw invocation.rejectStaleWrite();
        }
        FactorySettings existing = row.orElseThrow();
        existing.setLanguage(binding.targetLanguage());
        Snapshot after;
        try {
            after = snapshot(Optional.of(settings.saveAndFlush(existing)));
        } catch (OptimisticLockingFailureException conflict) {
            throw invocation.rejectStaleWrite();
        }
        if (after.version() != before.version() + 1 || !binding.targetLanguage().equals(after.language())) {
            throw new IllegalStateException("Factory language write returned an unexpected value or version");
        }
        Map<String, Object> newValues = new LinkedHashMap<>(after.asValues());
        String undoOf = binding.request().undoOf();
        if (undoOf != null) {
            newValues.put(UNDO_OF, undoOf);
        }
        logs.saveAndFlush(OperationLog.builder()
                .factoryId(factoryId)
                .userId(invocation.userId())
                .module(MODULE)
                .action(ACTION)
                .entityType(ENTITY_TYPE)
                .entityId(binding.operationId())
                .oldValue(before.asValues())
                .newValue(newValues)
                .diff(List.of(Map.of("field", SETTING, "from", before.language(), "to", after.language())))
                .summary(binding.sanitizedUtterance())
                .success(true)
                .build());
        return Map.of("operationId", binding.operationId());
    }

    /** Re-read the audit and settings in a fresh transaction following the gateway result. */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    Optional<Receipt> readReceipt(String factoryId, String operationId, long userId) {
        return findLog(factoryId, operationId, userId).map(log -> {
            Snapshot before = fromValues(log.getOldValue());
            Snapshot after = fromValues(log.getNewValue());
            Snapshot current = snapshot(settings.findByFactoryId(factoryId));
            if (Objects.equals(current.settingId(), after.settingId())
                    && (current.version() < after.version()
                    || (current.version().equals(after.version()) && !Objects.equals(current.language(), after.language())))) {
                throw UNVERIFIED.error(409, "CONFIG_READBACK_MISMATCH").withHint(CHECK_RECEIPT.text());
            }
            String undoOf = (String) log.getNewValue().get(UNDO_OF);
            String message = (undoOf == null ? SAVED : RESTORED).text(
                    FactoryLanguageChoice.label(before.language()), FactoryLanguageChoice.label(after.language()));
            return new Receipt(operationId, before, after, current, undoOf, log.getCreatedAt().toString(),
                    message, RequestLocaleContext.currentLanguage());
        });
    }

    private Plan plan(String factoryId, FactoryLanguageConfigService.Request request, Snapshot current) {
        String target = request.targetLanguage();
        if (current.settingId() == null) {
            return Plan.of(current, target, PlanStatus.SETTINGS_MISSING, MISSING.text());
        }
        if (current.language() == null) {
            return Plan.of(current, target, PlanStatus.UNSUPPORTED_CURRENT_LANGUAGE, INVALID_CURRENT.text());
        }
        if (request.undoOf() != null) {
            Optional<OperationLog> original = findLog(factoryId, request.undoOf(), null);
            if (original.isEmpty() || original.get().getNewValue().containsKey(UNDO_OF)
                    || !current.equals(fromValues(original.get().getNewValue()))) {
                return Plan.of(current, null, PlanStatus.UNDO_UNAVAILABLE, UNDO_UNAVAILABLE.text());
            }
            target = fromValues(original.get().getOldValue()).language();
        }
        if (current.language().equals(target)) {
            return Plan.of(current, target, PlanStatus.ALREADY_SET, SAME.text(FactoryLanguageChoice.label(target)));
        }
        return Plan.of(current, target, PlanStatus.READY,
                PREVIEW.text(FactoryLanguageChoice.label(current.language()), FactoryLanguageChoice.label(target)));
    }

    private Optional<OperationLog> findLog(String factoryId, String operationId, Long userId) {
        return logs.findOne(Example.of(OperationLog.builder()
                .factoryId(factoryId)
                .userId(userId)
                .module(MODULE)
                .action(ACTION)
                .entityType(ENTITY_TYPE)
                .entityId(operationId)
                .build()));
    }

    private static Snapshot snapshot(Optional<FactorySettings> row) {
        return row.map(value -> new Snapshot(value.getId(), value.getVersion(),
                        FactoryLanguageChoice.fromCode(value.getLanguage()).map(FactoryLanguageChoice::code).orElse(null)))
                .orElseGet(() -> new Snapshot(null, null, null));
    }

    private static Snapshot fromValues(Map<String, Object> values) {
        String language = (String) values.get(SETTING);
        if (FactoryLanguageChoice.fromCode(language).isEmpty()) {
            throw UNVERIFIED.error(409, "CONFIG_INVALID_AUDIT").withHint(CHECK_RECEIPT.text());
        }
        return new Snapshot(((Number) values.get("settingId")).intValue(),
                ((Number) values.get("version")).longValue(), language);
    }

    public record Snapshot(Integer settingId, Long version, String language) {
        Map<String, Object> asValues() {
            return language == null ? Map.of() : Map.of("settingId", settingId, "version", version, SETTING, language);
        }
    }

    public enum PlanStatus { READY, ALREADY_SET, SETTINGS_MISSING, UNSUPPORTED_CURRENT_LANGUAGE, UNDO_UNAVAILABLE }

    public record Plan(Snapshot current, String targetLanguage, PlanStatus status, boolean canDo, Display display) {
        static Plan of(Snapshot current, String target, PlanStatus status, String message) {
            boolean canDo = status == PlanStatus.READY;
            return new Plan(current, target, status, canDo,
                    new Display(RequestLocaleContext.currentLanguage(), message, IMPACT.text(),
                            canDo ? CONFIRM.text() : null, canDo ? CANCEL.text() : null));
        }
    }

    public record Display(String responseLanguage, String message, String impact, String confirmLabel, String cancelLabel) {}

    public record Receipt(String operationId, Snapshot before, Snapshot applied, Snapshot current,
                          String undoOf, String committedAt, String message, String responseLanguage) {}
}
