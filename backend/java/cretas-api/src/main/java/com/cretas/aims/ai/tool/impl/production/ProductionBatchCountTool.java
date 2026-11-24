package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.FactoryModuleAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class ProductionBatchCountTool extends AbstractBusinessTool {
    private final ProductionBatchRepository batches;
    private final FactoryModuleAccess modules;
    private final Clock clock;

    public ProductionBatchCountTool(ProductionBatchRepository batches, FactoryModuleAccess modules,
                                    @Qualifier("productionReadClock") Clock clock) {
        this.batches = batches;
        this.modules = modules;
        this.clock = clock;
    }

    @Override
    public String getToolName() {
        return "production_batch_count";
    }

    @Override
    public String getDescription() {
        return "按创建日期统计生产批次数。不含已取消和内部在制批次，批次页全部列表包含这两类。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        ProductionReadWindow.addParameters(properties, "month");
        return Map.of("type", "object", "properties", properties);
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        modules.requireForExecution(factoryId, "production_plan");
        var window = ProductionReadWindow.resolve(getString(params, "period", "month"), getString(params, "startDate"),
                getString(params, "endDate"), ProductionReadWindow.today(clock));
        long count = batches.countVisibleCreatedBatches(factoryId, window.start().atStartOfDay(),
                window.end().plusDays(1).atStartOfDay());
        return buildSimpleResult(window.dates() + "按批次创建时间统计，共 " + count
                + " 个生产批次。不含已取消、内部在制和软删批次。批次页全部列表包含已取消和内部在制批次。",
                Map.of("batchCount", count, "dateAxis", "createdAt",
                        "startDate", window.start().toString(), "endDate", window.end().toString()));
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of();
    }

    @Override
    public ActionType getActionType() {
        return ActionType.READ;
    }

    @Override
    public Set<String> getDomainTags() {
        return Set.of("production");
    }

    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
