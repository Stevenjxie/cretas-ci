package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Example;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.ENTITY_TYPE;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.requireInvocation;

@Service
@RequiredArgsConstructor
public class FactoryTradeCaliberConfigStore {
    private static final String MODULE = "FACTORY_CONFIG";
    private static final String ACTION = "AI_TRADE_CALIBER_CHANGE";
    private static final String UNDO_OF = "undoOf";
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final FactorySettingsRepository settings;
    private final OperationLogRepository logs;
    private final ObjectMapper mapper;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Map<String, Object> previewFromGateway(Map<String, Object> context, JsonNode parameters) {
        var invocation = requireInvocation(context, parameters);
        Plan plan = plan(invocation.factoryId(), invocation.request(),
                settings.findByFactoryId(invocation.factoryId()).orElse(null));
        return Map.of("plan", plan, "canDo", plan.canDo(), "message", plan.message(),
                "currentValues", auditValues(plan.policy(), plan.current()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Map<String, Object> executeFromGateway(Map<String, Object> context, JsonNode parameters) {
        var invocation = requireInvocation(context, parameters);
        var binding = invocation.binding();
        if (binding == null) {
            throw FactoryConfigAuthorization.forbidden();
        }
        String factoryId = invocation.factoryId();
        FactorySettings row = settings.findByFactoryId(factoryId).orElse(null);
        Plan plan = plan(factoryId, binding.request(), row);
        if (!plan.canDo() || !plan.current().equals(binding.expected()) || !plan.target().equals(binding.target())) {
            throw stale();
        }

        ObjectNode document = document(row.getProductionSettings());
        String key = plan.setting().key();
        switch (plan.target().source()) {
            case DEFAULT -> document.remove(key);
            case EXPLICIT_NULL -> document.putNull(key);
            case EXPLICIT -> document.put(key, plan.target().value());
            case INVALID -> throw new IllegalStateException("Invalid governed trade target");
        }
        row.setProductionSettings(document.toString());
        try {
            settings.saveAndFlush(row);
        } catch (ObjectOptimisticLockingFailureException conflict) {
            throw stale();
        }
        Snapshot before = plan.current();
        Snapshot after = snapshot(row, plan.policy());
        if (after.version() != before.version() + 1 || !after.value().equals(plan.target())) {
            throw new IllegalStateException("工厂设置保存结果与预期版本或值不符");
        }

        Map<String, Object> newValues = auditValues(plan.policy(), after);
        if (binding.request().undoOf() != null) {
            newValues.put(UNDO_OF, binding.request().undoOf());
        }
        logs.saveAndFlush(OperationLog.builder()
                .factoryId(factoryId)
                .userId(invocation.userId())
                .module(MODULE)
                .action(ACTION)
                .entityType(ENTITY_TYPE)
                .entityId(binding.operationId())
                .oldValue(auditValues(plan.policy(), before))
                .newValue(newValues)
                .diff(List.of(Map.of("field", key, "from", before.value(), "to", after.value())))
                .summary(binding.sanitizedUtterance())
                .build());
        return Map.of("operationId", binding.operationId());
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    Optional<Receipt> readReceipt(String factoryId, String operationId, long userId) {
        return findLog(factoryId, operationId, userId).map(log -> {
            var policy = TradeCaliberChoice.Policy.fromKey((String) log.getNewValue().get("key"));
            Snapshot applied = fromValues(log.getNewValue());
            Snapshot current = snapshot(settings.findByFactoryId(factoryId).orElse(null), policy);
            if (Objects.equals(current.settingId(), applied.settingId())
                    && (current.version() < applied.version()
                        || (current.version().equals(applied.version()) && !current.equals(applied)))) {
                throw new BusinessException(409, "配置回读与已提交审计不符，请核查操作编号")
                        .withHint("请凭操作编号核对本厂配置与审计记录，核实前请勿重复提交")
                        .withHintTarget(operationId);
            }
            return new Receipt(operationId, policy.definition(), fromValues(log.getOldValue()), applied, current,
                    (String) log.getNewValue().get(UNDO_OF), log.getCreatedAt().toString());
        });
    }

    private Plan plan(String factoryId, FactoryTradeCaliberConfigService.Request request, FactorySettings row) {
        if (request.undoOf() == null) {
            var choice = request.choice();
            Snapshot current = snapshot(row, choice.policy());
            Value target = new Value(choice.value(), Source.EXPLICIT);
            if (row == null) {
                return new Plan(choice.policy(), current, target, false, "当前使用缺省值。请先初始化本厂工厂设置。");
            }
            if (current.value().source() == Source.INVALID) {
                return new Plan(choice.policy(), current, target, false,
                        "当前配置无法核实。请让管理员核对本厂生产设置和该口径的旧值，再重新预览。");
            }
            boolean changed = !current.value().value().equals(target.value());
            return new Plan(choice.policy(), current, target, changed, changed ? "等待确认" : "当前已使用该口径。");
        }

        var log = findLog(factoryId, request.undoOf(), null)
                .orElseThrow(() -> new BusinessException(404, "未找到可撤销的本厂操作"));
        var policy = TradeCaliberChoice.Policy.fromKey((String) log.getNewValue().get("key"));
        Snapshot current = snapshot(row, policy);
        Snapshot applied = fromValues(log.getNewValue());
        Value target = fromValues(log.getOldValue()).value();
        boolean canUndo = !log.getNewValue().containsKey(UNDO_OF) && current.equals(applied)
                && target.source() != Source.INVALID && policy.accepts(target.value())
                && (target.source() == Source.EXPLICIT || target.value().equals(policy.definition().defaultValue()));
        return new Plan(policy, current, target, canUndo,
                canUndo ? "等待确认撤销" : "此操作无法撤销或工厂设置版本已变化，请核对当前设置和操作回执。");
    }

    private Optional<OperationLog> findLog(String factoryId, String operationId, Long userId) {
        return logs.findOne(Example.of(OperationLog.builder()
                .factoryId(factoryId).userId(userId).module(MODULE).action(ACTION)
                .entityType(ENTITY_TYPE).entityId(operationId).build()));
    }

    private static Snapshot snapshot(FactorySettings row, TradeCaliberChoice.Policy policy) {
        var definition = policy.definition();
        if (row == null) {
            return new Snapshot(null, null, new Value(definition.defaultValue(), Source.DEFAULT));
        }
        ObjectNode document = document(row.getProductionSettings());
        if (document == null) {
            return new Snapshot(row.getId(), row.getVersion(), new Value(null, Source.INVALID));
        }
        JsonNode stored = document.get(definition.key());
        Value value;
        if (stored == null) {
            value = new Value(definition.defaultValue(), Source.DEFAULT);
        } else if (stored.isNull()) {
            value = new Value(definition.defaultValue(), Source.EXPLICIT_NULL);
        } else if (policy.accepts(stored.textValue())) {
            value = new Value(stored.textValue(), Source.EXPLICIT);
        } else {
            value = new Value(null, Source.INVALID);
        }
        return new Snapshot(row.getId(), row.getVersion(), value);
    }

    private static ObjectNode document(String json) {
        if (json == null || json.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(json) instanceof ObjectNode node ? node : null;
        } catch (JsonProcessingException badJson) {
            return null;
        }
    }

    private Map<String, Object> auditValues(TradeCaliberChoice.Policy policy, Snapshot snapshot) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("key", policy.definition().key());
        values.put("settingId", snapshot.settingId());
        values.put("version", snapshot.version());
        values.put("value", mapper.convertValue(snapshot.value(), Map.class));
        return values;
    }

    private Snapshot fromValues(Map<String, Object> values) {
        return new Snapshot(((Number) values.get("settingId")).intValue(),
                ((Number) values.get("version")).longValue(), mapper.convertValue(values.get("value"), Value.class));
    }

    static BusinessException stale() {
        return new BusinessException(409, "工厂设置已变化，请重新预览")
                .withCode("PREVIEW_STALE").withHint("请核对本厂当前设置后重新预览，再确认所需变更");
    }

    public enum Source { DEFAULT, EXPLICIT_NULL, EXPLICIT, INVALID }
    public record Value(String value, Source source) {}
    public record Snapshot(Integer settingId, Long version, Value value) {}
    public record Plan(TradeCaliberChoice.Policy policy, Snapshot current, Value target,
                       boolean canDo, String message) {
        public TradeCaliberChoice.Definition setting() {
            return policy.definition();
        }
    }
    public record Receipt(String operationId, TradeCaliberChoice.Definition setting, Snapshot before, Snapshot applied,
                          Snapshot current, String undoOf, String committedAt) {}
}
