package com.cretas.aims.service.quality;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.production.ProductionPlanListFilter;
import com.cretas.aims.dto.quality.ProcessCheckResponse;
import com.cretas.aims.dto.quality.ProcessCheckResponse.Row;
import com.cretas.aims.dto.quality.ProcessCheckResponse.TypeCount;
import com.cretas.aims.entity.enums.ProcessingStageType;
import com.cretas.aims.repository.ProcessingStageRecordRepository;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class ProcessCheckService {
    private final ProcessingStageRecordRepository repository;
    private final ProcessSecretAggregateExclusions aggregateExclusions;

    // 不能指定隔离级别: OSIV 下权限拦截器已用同一条非 autoCommit 连接查过库, 连接正处于 PG 事务中
    @Transactional(readOnly = true)
    public ProcessCheckResponse list(String factoryId, LocalDate dateFrom, LocalDate dateTo,
                                     ProcessingStageType type, String productTypeId, String batchNumber,
                                     int page, int size) {
        if (dateFrom != null && dateTo != null && dateFrom.isAfter(dateTo)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "开始日期晚于结束日期，请调整日期范围");
        }
        List<ProcessingStageType> qualityTypes = ProcessingStageType.qualityCheckTypes();
        if (type != null && !qualityTypes.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请从过程抽检的四种检验类型中选择");
        }

        List<ProcessingStageType> types = type == null ? qualityTypes : List.of(type);
        LocalDateTime fromTime = dateFrom == null ? null : dateFrom.atStartOfDay();
        LocalDateTime untilTime = dateTo == null ? null : dateTo.plusDays(1).atStartOfDay();
        String product = productTypeId == null ? "" : productTypeId.trim();
        String batch = batchNumber == null || batchNumber.isBlank() ? "%"
                : "%" + ProductionPlanListFilter.escapeLike(batchNumber.trim().toLowerCase(Locale.ROOT)) + "%";
        var excluded = aggregateExclusions.forCurrentCaller(factoryId, "quality process checks");
        List<String> excludedProducts = excluded.productTypeIdsOrSentinel();
        List<String> excludedPlans = excluded.planIdsOrSentinel();

        var counts = new EnumMap<ProcessingStageType, Long>(ProcessingStageType.class);
        repository.countProcessChecks(factoryId, types, fromTime, untilTime, product, batch,
                excludedProducts, excludedPlans).forEach(row -> counts.put(row.getType(), row.getCount()));
        List<TypeCount> summary = qualityTypes.stream()
                .map(qc -> new TypeCount(qc, qc.getName(), counts.getOrDefault(qc, 0L))).toList();
        long total = summary.stream().mapToLong(TypeCount::count).sum();
        long remaining = total - (page - 1L) * size;
        // 两条语句之间可能新增记录: 本页行数以已算出的条数为上限, 不出现「共 2 条却列出 3 行」
        List<Row> records = remaining <= 0 ? List.of()
                : repository.findProcessChecks(factoryId, types, fromTime, untilTime, product, batch,
                        excludedProducts, excludedPlans, PageRequest.of(page - 1, size))
                        .stream().limit(remaining).toList();
        return new ProcessCheckResponse(PageResponse.of(records, page, size, total), summary);
    }
}
