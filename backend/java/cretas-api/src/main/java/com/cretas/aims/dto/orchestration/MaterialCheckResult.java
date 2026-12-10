package com.cretas.aims.dto.orchestration;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 物料库存检查结果
 * 包含物料充足标志、短缺物料明细，以及可用批次的预分配方案
 */
@Data
@NoArgsConstructor
public class MaterialCheckResult {

    /** 是否所有物料均库存充足，可直接开始生产 */
    private boolean allSatisfied;

    /** 可以计算的短缺物料明细 */
    private List<MaterialShortfall> shortfalls;

    /** 可用库存的批次分配方案，用于后续生产领料 */
    private List<MaterialAllocation> allocations;

    /** 单位未配置的行没有可比较的库存量或缺口。 */
    private List<UnconfiguredMaterial> unconfiguredMaterials = List.of();

    public MaterialCheckResult(boolean allSatisfied, List<MaterialShortfall> shortfalls,
                               List<MaterialAllocation> allocations) {
        this.allSatisfied = allSatisfied;
        this.shortfalls = shortfalls;
        this.allocations = allocations;
    }

    public record UnconfiguredMaterial(String materialName, String reason) {}
}
