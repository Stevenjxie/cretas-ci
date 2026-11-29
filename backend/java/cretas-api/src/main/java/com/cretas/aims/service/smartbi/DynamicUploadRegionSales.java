package com.cretas.aims.service.smartbi;

import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgFieldDefinition;
import com.cretas.aims.repository.smartbi.postgres.SmartBiDynamicDataRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgFieldDefinitionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 网页上传 (smart_bi_dynamic_data) 的按区域销售额, 供驾驶舱区域排名与旧表 smart_bi_sales_data 合并 (LSM-REGION-DYN-1128)。
 *
 * <p>列从上传自己的字段定义 (smart_bi_pg_field_definitions) 读, 用上传落库时已经写下的分类,
 * 不按取值猜列: 区域 = semantic_type/standard_name 为 region; 日期 = is_time 或 semantic_type time;
 * 金额 = is_measure 且 standard_name 为 sales_amount / amount / revenue (或 semantic_type revenue)。
 * 三者缺一的上传 (如工时/人效表) 不参与区域排名。
 *
 * <p>去重键: (factory_id, upload_id)。旧表在本期内已有某个 upload_id 的行时, 同 id 的动态上传本期不再计入,
 * 以旧表为准 (旧表带目标/成本)。
 */
@Slf4j
@Component
public class DynamicUploadRegionSales {

    private static final Set<String> AMOUNT_STANDARD_NAMES = Set.of("sales_amount", "amount", "revenue");

    private final SmartBiPgExcelUploadRepository uploadRepository;
    private final SmartBiPgFieldDefinitionRepository fieldRepository;
    private final SmartBiDynamicDataRepository dynamicDataRepository;

    @Autowired
    public DynamicUploadRegionSales(
            @Autowired(required = false) SmartBiPgExcelUploadRepository uploadRepository,
            @Autowired(required = false) SmartBiPgFieldDefinitionRepository fieldRepository,
            @Autowired(required = false) SmartBiDynamicDataRepository dynamicDataRepository) {
        this.uploadRepository = uploadRepository;
        this.fieldRepository = fieldRepository;
        this.dynamicDataRepository = dynamicDataRepository;
    }

    /** 一个上传里参与区域排名的三列 (原始表头名, 即 row_data 的键)。 */
    public record RegionColumns(String region, String date, String amount) {
    }

    /**
     * 本工厂已完成上传在 [startDate, endDate] 内按区域的金额合计, 跳过 excludedUploadIds (旧表已计入的上传)。
     * SmartBI PostgreSQL 未启用时返回空 (此时没有动态存储)。
     */
    public Map<String, BigDecimal> sumByRegion(String factoryId, LocalDate startDate, LocalDate endDate,
                                               Set<Long> excludedUploadIds) {
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        if (factoryId == null || startDate == null || endDate == null
                || uploadRepository == null || fieldRepository == null || dynamicDataRepository == null) {
            return totals;
        }
        List<SmartBiPgExcelUpload> uploads =
                uploadRepository.findByFactoryIdAndUploadStatus(factoryId, UploadStatus.COMPLETED);
        for (SmartBiPgExcelUpload upload : uploads) {
            Long uploadId = upload.getId();
            if (uploadId == null || !factoryId.equals(upload.getFactoryId())) {
                continue;
            }
            if (excludedUploadIds != null && excludedUploadIds.contains(uploadId)) {
                log.info("区域排名: 动态上传 {} 已在旧销售表计入, 本期不重复计: factoryId={}", uploadId, factoryId);
                continue;
            }
            Optional<RegionColumns> columns = resolve(fieldRepository.findByUploadIdOrderByDisplayOrder(uploadId));
            if (columns.isEmpty()) {
                continue;
            }
            RegionColumns c = columns.get();
            List<Object[]> rows = dynamicDataRepository.sumAmountByRegionInDateRange(
                    factoryId, uploadId, c.region(), c.amount(), c.date(),
                    startDate.toString(), endDate.toString());
            for (Object[] row : rows) {
                if (row == null || row.length < 2 || row[1] == null) {
                    continue;
                }
                String region = String.valueOf(row[0]);
                BigDecimal amount = row[1] instanceof BigDecimal b ? b : new BigDecimal(row[1].toString());
                totals.merge(region, amount, BigDecimal::add);
            }
        }
        return totals;
    }

    /** 从字段定义取区域/日期/金额列; 任一缺失返回 empty。 */
    public static Optional<RegionColumns> resolve(List<SmartBiPgFieldDefinition> fields) {
        if (fields == null || fields.isEmpty()) {
            return Optional.empty();
        }
        List<SmartBiPgFieldDefinition> ordered = fields.stream()
                .filter(Objects::nonNull)
                .filter(f -> f.getOriginalName() != null && !f.getOriginalName().isBlank())
                .sorted(Comparator.comparing(f -> f.getDisplayOrder() == null ? Integer.MAX_VALUE : f.getDisplayOrder()))
                .toList();
        String region = ordered.stream()
                .filter(f -> is(f.getSemanticType(), "region") || is(f.getStandardName(), "region"))
                .map(SmartBiPgFieldDefinition::getOriginalName).findFirst().orElse(null);
        String date = ordered.stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsTime()) || is(f.getSemanticType(), "time"))
                .map(SmartBiPgFieldDefinition::getOriginalName).findFirst().orElse(null);
        String amount = ordered.stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsMeasure()))
                .filter(f -> (f.getStandardName() != null
                        && AMOUNT_STANDARD_NAMES.contains(f.getStandardName().toLowerCase(Locale.ROOT)))
                        || is(f.getSemanticType(), "revenue"))
                .map(SmartBiPgFieldDefinition::getOriginalName).findFirst().orElse(null);
        if (region == null || date == null || amount == null) {
            return Optional.empty();
        }
        return Optional.of(new RegionColumns(region, date, amount));
    }

    private static boolean is(String value, String expected) {
        return value != null && expected.equalsIgnoreCase(value.trim());
    }
}
