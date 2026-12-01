package com.cretas.aims.controller;

import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务阈值配置页上的「质量扣留范围」卡片 (QC-HOLD-SCOPE-CONFIG-1201)。
 *
 * <p>读: 当前生效值只经 {@link FactoryDisciplinePolicy} (唯一读取处, 与扣留判据读同一个)。
 * 写: 只经 {@link FactoryThresholdValueWriter#upsert} —— 与建厂 AI 落库 ({@code AssemblyThresholdWriter})
 * <b>同一个 service 方法</b>, 校验 / 只写本厂行 / 失效缓存只有一份。
 *
 * <p>权限与阈值参数中心 ({@link CanvasThresholdsController}) 写端点同一白名单。
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/quality-hold-settings")
@Tag(name = "质量扣留范围设置", description = "CCP 偏离分不出工序时扣到哪儿 (工厂开关)")
@RequiredArgsConstructor
public class QualityHoldSettingsController {

    static final String FIELD_CCP_DEVIATION_HOLD_SCOPE = "ccpDeviationHoldScope";

    private final FactoryDisciplinePolicy policy;
    private final FactoryThresholdValueWriter writer;

    @GetMapping
    @Operation(summary = "读取本厂质量扣留范围设置 (生效值)")
    @RequireRole({"factory_super_admin", "permission_admin"})
    public ApiResponse<Map<String, Object>> get(@PathVariable String factoryId) {
        return ApiResponse.success("查询成功", view(factoryId));
    }

    @PutMapping
    @Operation(summary = "修改本厂质量扣留范围设置")
    @RequireRole({"factory_super_admin", "permission_admin"})
    public ApiResponse<Map<String, Object>> update(@PathVariable String factoryId,
                                                   @RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get(FIELD_CCP_DEVIATION_HOLD_SCOPE);
        if (!(raw instanceof String value) || value.isBlank()) {
            throw new BusinessException(400, "缺少 " + FIELD_CCP_DEVIATION_HOLD_SCOPE)
                    .withHintTarget(FIELD_CCP_DEVIATION_HOLD_SCOPE);
        }
        writer.upsert(factoryId, ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE, value.trim().toUpperCase(java.util.Locale.ROOT));
        log.info("质量扣留范围设置: factoryId={} {}={}", factoryId, FIELD_CCP_DEVIATION_HOLD_SCOPE, value);
        return ApiResponse.success("已保存", view(factoryId));
    }

    private Map<String, Object> view(String factoryId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(FIELD_CCP_DEVIATION_HOLD_SCOPE, policy.ccpDeviationHoldScope(factoryId).name());
        List<String> options = Arrays.stream(FactoryDisciplinePolicy.CcpDeviationHoldScope.values())
                .map(Enum::name).toList();
        out.put("ccpDeviationHoldScopeOptions", options);
        out.put("ccpDeviationHoldScopeDefault", FactoryDisciplinePolicy.DEFAULT_CCP_DEVIATION_HOLD_SCOPE.name());
        return out;
    }
}
