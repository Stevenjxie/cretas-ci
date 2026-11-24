package com.cretas.aims.service.production;

import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionBatchRepository.LineOutput;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

@Service
@RequiredArgsConstructor
public class ProductionLineOutputReadService {
    private final ProductionBatchRepository batches;
    private final ProcessSecretAggregateExclusions exclusions;

    public record Ranking(List<LineOutput> lines, long unassignedBatchCount) {}

    @Transactional(readOnly = true)
    public Ranking rankCompletedOutput(String factoryId, LocalDate start, LocalDate end) {
        var scope = exclusions.forCurrentCaller(factoryId, "production_line_output_rank");
        var rows = batches.rankCompletedLineOutputWithCoverage(factoryId, start.atStartOfDay(), end.plusDays(1).atStartOfDay(),
                scope.productTypeIdsOrSentinel(), scope.planIdsOrSentinel());
        return new Ranking(rows.stream().filter(row -> row.getLineId() != null).toList(),
                rows.stream().filter(row -> row.getLineId() == null).findFirst()
                        .map(LineOutput::getUnassignedBatchCount).orElse(0L));
    }
}
