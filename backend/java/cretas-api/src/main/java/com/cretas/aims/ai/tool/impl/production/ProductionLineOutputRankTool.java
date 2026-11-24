package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.repository.ProductionBatchRepository.LineOutput;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.production.ProductionLineOutputReadService;
import com.cretas.aims.security.FactoryModuleAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ProductionLineOutputRankTool extends AbstractBusinessTool {
    private final ProductionLineOutputReadService output;
    private final FactoryModuleAccess modules;
    private final Clock clock;

    public ProductionLineOutputRankTool(ProductionLineOutputReadService output, FactoryModuleAccess modules,
                                        @Qualifier("productionReadClock") Clock clock) {
        this.output = output;
        this.modules = modules;
        this.clock = clock;
    }

    @Override
    public String getToolName() {
        return "production_line_output_rank";
    }

    @Override
    public String getDescription() {
        return "按实际开工排程的产线排名。按批次完工日期统计合格产出，同单位内降序，支持上周、本月或明确日期。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        ProductionReadWindow.addParameters(properties, "week");
        properties.put("topN", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 1,
                "description", "每种单位显示前几名，默认第一名，保留并列；明确要求前 N 名时填写 N"));
        return Map.of("type", "object", "properties", properties, ToolDispatchService.EXTRACT_OPTIONAL_FLAG, true);
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        modules.requireForExecution(factoryId, "scheduling");
        var window = ProductionReadWindow.resolve(getString(params, "period", "week"),
                getString(params, "startDate"), getString(params, "endDate"), ProductionReadWindow.today(clock));
        int topN = Math.clamp(getInteger(params, "topN", 1), 1, 100);
        var ranking = output.rankCompletedOutput(factoryId, window.start(), window.end());
        var groups = ranking.lines().stream()
                .collect(Collectors.groupingBy(LineOutput::getUnit, LinkedHashMap::new, Collectors.toList()));
        Map<String, List<RankedLine>> rankings = new LinkedHashMap<>();
        StringBuilder message = new StringBuilder(window.dates())
                .append("，按批次完工日期统计合格产出，仅计可唯一归属实际产线的完工批次。");
        if (groups.isEmpty()) {
            message.append("该窗口没有可排名的产出。");
        } else if (groups.size() > 1) {
            message.append("各单位分别排名，无法确定跨单位的第一名。");
        }
        groups.forEach((unit, rows) -> {
            List<RankedLine> ranked = new ArrayList<>();
            BigDecimal previous = null;
            int rank = 0;
            for (LineOutput row : rows) {
                if (previous == null || row.getQuantity().compareTo(previous) != 0) rank = ranked.size() + 1;
                if (rank > topN) break;
                ranked.add(new RankedLine(rank, row.getLineId(), row.getLineName(), row.getQuantity()));
                message.append("\n").append(rank).append(". ").append(row.getLineName()).append(" ")
                        .append(row.getQuantity().stripTrailingZeros().toPlainString()).append(" ").append(unit);
                previous = row.getQuantity();
            }
            rankings.put(unit, ranked);
        });
        if (ranking.unassignedBatchCount() > 0) {
            message.append("\n另有 ").append(ranking.unassignedBatchCount()).append(" 批没有可用的产线记录，未计入。");
        }
        return buildSimpleResult(message.toString(), Map.of(
                "startDate", window.start().toString(), "endDate", window.end().toString(), "dateAxis", "endTime",
                "metric", "goodQuantity", "topN", topN, "rankingsByUnit", rankings,
                "unassignedBatchCount", ranking.unassignedBatchCount()));
    }

    public record RankedLine(int rank, String lineId, String lineName, BigDecimal quantity) {}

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

    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("production:read", "production:read_write");
    }
}
