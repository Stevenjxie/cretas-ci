package com.cretas.aims.controller;

import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.quality.quarantine.QuarantineMoveService;
import com.cretas.aims.service.quality.quarantine.QuarantineSettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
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
 *
 * <p>QC-F4-QUARANTINE-WH-1202: 同一张卡片加「扣着的成品挪不挪进隔离仓」(开关同上走
 * {@link FactoryThresholdValueWriter#upsert}) 和「哪个仓是隔离仓」(走
 * {@link QuarantineSettingsService#designateQuarantineWarehouse}, 与建厂 AI 同一个方法);
 * 以及专门通道「移入隔离仓」(走 {@link QuarantineMoveService#moveHeldFinishedGoods})。
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/quality-hold-settings")
@Tag(name = "质量扣留范围设置", description = "CCP 偏离分不出工序时扣到哪儿 (工厂开关)")
public class QualityHoldSettingsController {

    static final String FIELD_CCP_DEVIATION_HOLD_SCOPE = "ccpDeviationHoldScope";

    static final String FIELD_QUARANTINE_MOVE_MODE = QuarantineSettingsService.FIELD_MODE;
    static final String FIELD_QUARANTINE_WAREHOUSE = QuarantineSettingsService.FIELD_WAREHOUSE;

    private final FactoryDisciplinePolicy policy;
    private final FactoryThresholdValueWriter writer;
    private final QuarantineSettingsService quarantineSettings;
    private final QuarantineMoveService quarantineMove;

    @Autowired
    public QualityHoldSettingsController(FactoryDisciplinePolicy policy, FactoryThresholdValueWriter writer,
                                         QuarantineSettingsService quarantineSettings,
                                         QuarantineMoveService quarantineMove) {
        this.policy = policy;
        this.writer = writer;
        this.quarantineSettings = quarantineSettings;
        this.quarantineMove = quarantineMove;
    }

    @GetMapping
    @Operation(summary = "读取本厂质量扣留范围设置 (生效值)")
    @RequireRole({"factory_super_admin", "permission_admin"})
    public ApiResponse<Map<String, Object>> get(@PathVariable String factoryId) {
        return ApiResponse.success("查询成功", view(factoryId));
    }

    @PutMapping
    @Operation(summary = "修改本厂质量扣留设置 (扣留范围 / 扣留成品移库方式 / 隔离仓)")
    @RequireRole({"factory_super_admin", "permission_admin"})
    public ApiResponse<Map<String, Object>> update(@PathVariable String factoryId,
                                                   @RequestBody Map<String, Object> body) {
        Map<String, Object> in = body == null ? Map.of() : body;
        String scope = codeField(in, FIELD_CCP_DEVIATION_HOLD_SCOPE);
        String mode = codeField(in, FIELD_QUARANTINE_MOVE_MODE);
        boolean warehouseGiven = in.containsKey(FIELD_QUARANTINE_WAREHOUSE);
        if (scope == null && mode == null && !warehouseGiven) {
            throw new BusinessException(400, "缺少 " + FIELD_CCP_DEVIATION_HOLD_SCOPE + " / "
                    + FIELD_QUARANTINE_MOVE_MODE + " / " + FIELD_QUARANTINE_WAREHOUSE)
                    .withHint("请至少选择一项设置后再保存")
                    .withHintTarget(FIELD_CCP_DEVIATION_HOLD_SCOPE);
        }
        // 先把要写的开关值全部校验完, 再逐项落库: 开关值不合法就一项都不写
        if (scope != null) {
            writer.validate(factoryId, ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE, scope);
        }
        if (mode != null) {
            writer.validate(factoryId, ThresholdKeys.QUALITY_HOLD_QUARANTINE_MOVE_MODE, mode);
        }
        if (warehouseGiven) {
            Object raw = in.get(FIELD_QUARANTINE_WAREHOUSE);
            if (raw == null || (raw instanceof String text && text.isBlank())) {
                quarantineSettings.clearQuarantineWarehouse(factoryId);
            } else {
                quarantineSettings.designateQuarantineWarehouse(factoryId, String.valueOf(raw));
            }
        }
        if (scope != null) {
            writer.upsert(factoryId, ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE, scope);
        }
        if (mode != null) {
            writer.upsert(factoryId, ThresholdKeys.QUALITY_HOLD_QUARANTINE_MOVE_MODE, mode);
        }
        log.info("质量扣留设置: factoryId={} scope={} quarantineMode={} quarantineWarehouse={}",
                factoryId, scope, mode, warehouseGiven ? in.get(FIELD_QUARANTINE_WAREHOUSE) : "(不变)");
        return ApiResponse.success("已保存", view(factoryId));
    }

    /** 专门通道「移入隔离仓」: body {@code {batchId, quantity, targetWarehouseId?}}。 */
    @PostMapping("/quarantine-moves")
    @Operation(summary = "把扣着的成品移入本厂隔离仓")
    @RequireRole({"factory_super_admin", "permission_admin", "warehouse_manager", "quality_manager"})
    public ApiResponse<QuarantineMoveService.MoveResult> moveIntoQuarantine(
            @PathVariable String factoryId, @RequestBody Map<String, Object> body,
            jakarta.servlet.http.HttpServletRequest request) {
        Map<String, Object> in = body == null ? Map.of() : body;
        String batchId = textField(in, "batchId");
        if (batchId == null) {
            throw new BusinessException(400, "缺少 batchId").withHint("请先选择要移入隔离仓的成品批次")
                    .withHintTarget("batchId");
        }
        Object qty = in.get("quantity");
        BigDecimal quantity;
        try {
            quantity = qty == null ? null : new BigDecimal(String.valueOf(qty).trim());
        } catch (NumberFormatException e) {
            quantity = null;
        }
        if (quantity == null) {
            throw new BusinessException(400, "数量必须是数字").withHint("请填写要移入隔离仓的数量")
                    .withHintTarget("quantity");
        }
        Object userId = request == null ? null : request.getAttribute("userId");
        Long actor = userId instanceof Number n ? n.longValue() : null;
        return ApiResponse.success("已移入隔离仓", quarantineMove.moveHeldFinishedGoods(
                factoryId, batchId, quantity, textField(in, "targetWarehouseId"), actor));
    }

    /** 开关代码: 页面传小写也认, 统一大写。 */
    private static String codeField(Map<String, Object> in, String name) {
        String value = textField(in, name);
        return value == null ? null : value.toUpperCase(java.util.Locale.ROOT);
    }

    private static String textField(Map<String, Object> in, String name) {
        Object raw = in.get(name);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String value)) {
            throw new BusinessException(400, name + " 必须是文字").withHint("请从可选值里选一个再保存")
                    .withHintTarget(name);
        }
        return value.isBlank() ? null : value.trim();
    }

    private Map<String, Object> view(String factoryId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(FIELD_CCP_DEVIATION_HOLD_SCOPE, policy.ccpDeviationHoldScope(factoryId).name());
        List<String> options = Arrays.stream(FactoryDisciplinePolicy.CcpDeviationHoldScope.values())
                .map(Enum::name).toList();
        out.put("ccpDeviationHoldScopeOptions", options);
        out.put("ccpDeviationHoldScopeDefault", FactoryDisciplinePolicy.DEFAULT_CCP_DEVIATION_HOLD_SCOPE.name());
        out.putAll(quarantineSettings.view(factoryId));
        return out;
    }
}
