package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.importrecon.ImportReconTolerance;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ImportReconToleranceConfig {
    public static final String ACTION = "UPDATE_IMPORT_RECON_TOLERANCE";
    private final FactorySettingsRepository settings;
    private final OperationLogRepository logs;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final ObjectMapper json;

    public boolean canEdit(String factoryId) {
        return AuthenticatedActor.fromCurrentExecution()
                .filter(actor -> actor.type() == AuthenticatedActorType.FACTORY_USER)
                .filter(actor -> factoryId.equals(actor.factoryId()) && actor.role() != null
                        && FactoryConfigAuthorization.ROLES.contains(actor.role()))
                .isPresent();
    }

    public Snapshot preview(String factoryId) {
        authorize(factoryId);
        return snapshot(settings.findByFactoryId(factoryId).orElse(null));
    }

    @Transactional
    public ImportReconTolerance update(String factoryId, JsonNode requested, Snapshot expected) {
        long userId = authorize(factoryId);
        ImportReconTolerance target = ImportReconTolerance.parse(requested);
        var row = settings.findByFactoryId(factoryId).orElse(null);
        Snapshot current = snapshot(row);
        if (expected != null && !expected.equals(current)) throw stale();
        if (current.tolerance().equals(target)) return target;

        if (row == null) row = FactorySettings.builder().factoryId(factoryId).createdBy(userId).build();
        row.setProductionSettings(ImportReconTolerance.write(row.getProductionSettings(), target));
        row.setUpdatedBy(userId);
        try {
            settings.saveAndFlush(row);
        } catch (ObjectOptimisticLockingFailureException | DataIntegrityViolationException conflict) {
            throw stale();
        }
        Map<String, Object> before = values(current.tolerance());
        Map<String, Object> after = values(target);
        logs.saveAndFlush(OperationLog.builder()
                .factoryId(factoryId).userId(userId).module("FACTORY_CONFIG").action(ACTION)
                .entityType("IMPORT_RECON_TOLERANCE").entityId(factoryId)
                .oldValue(before).newValue(after)
                .diff(List.of(Map.of("field", "importReconTolerance", "from", before, "to", after)))
                .summary("修改导入对账容差").build());
        return target;
    }

    public Snapshot confirmedSnapshot(String stored) {
        try {
            var values = json.readTree(stored);
            return new Snapshot(values.required("settingsId").intValue(), values.required("version").longValue(),
                    ImportReconTolerance.parse(values.required("tolerance")));
        } catch (Exception invalid) {
            throw stale();
        }
    }

    private long authorize(String factoryId) {
        return Long.parseLong(FactoryConfigAuthorization.require(factoryId, principals, principalPolicy,
                AuthenticatedActor.fromCurrentExecution().orElse(null)).principalId());
    }

    private static Snapshot snapshot(FactorySettings row) {
        return row == null ? new Snapshot(0, -1, ImportReconTolerance.DEFAULT)
                : new Snapshot(row.getId(), row.getVersion(), ImportReconTolerance.read(row.getProductionSettings()));
    }

    private static Map<String, Object> values(ImportReconTolerance tolerance) {
        return Map.of("mode", tolerance.mode().name(), "value", tolerance.value());
    }

    private static BusinessException stale() {
        return new BusinessException(409, "工厂设置已变化，请重新读取或预览后提交")
                .withCode("PREVIEW_STALE").withHint("请核对本厂当前容差并重新提交");
    }

    public record Snapshot(int settingsId, long version, ImportReconTolerance tolerance) {}
}
