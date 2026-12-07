package com.cretas.aims.service.voucher;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * VOUCHER-OA-GATE-1207: 销售单在统一 OA 审批通过前, 不能生成销售凭证, 也不能过账已有的销售凭证。
 *
 * <p>Steve 2026-12-07 裁定「拦住, 审批通过后才能生成凭证; 不要写死, 做成可配置的开关」。
 * 开关是工厂级 {@link FactorySettings#getBlockVoucherBeforeSalesApproval()} (默认 true; 没有设置行也按 true)。
 *
 * <p>判定「需要审批且还没通过」: 该销售单存在统一 OA 审批实例 (moduleCode=SALES_ORDER), 且最近一次实例
 * 的状态不是 {@link InstanceStatus#APPROVED} (RUNNING / REJECTED / CANCELLED / TIMEOUT 都算没通过)。
 * 没有任何审批实例的销售单 = 没走 OA (工厂没配审批流, 或免审直接通过), 不受影响。
 *
 * <p>唯一调用点是 {@code VoucherServiceImpl}: createFromBusiness (手工生成 / 批量补单 / AI 生成工具 /
 * 财审通过自动生成都经过它) 与 doPost (单张过账 / 批量过账都经过它)。后端是唯一判据。
 */
@Component
@RequiredArgsConstructor
public class SalesOrderVoucherApprovalGate {

    public static final String CODE = "SALES_VOUCHER_REQUIRES_APPROVAL";
    public static final String SALES_ORDER = "SALES_ORDER";
    public static final String GENERATE_MESSAGE = "这张销售单还没通过审批，审批通过后才能生成凭证";
    public static final String POST_MESSAGE = "这张销售单还没通过审批，审批通过后才能过账这张凭证";

    private final FactorySettingsRepository factorySettingsRepository;
    private final ApprovalWorkflowInstanceRepository instanceRepository;

    /** 生成销售凭证前调用; 不满足时抛 409。 */
    public void assertGenerateAllowed(String factoryId, String salesOrderId) {
        if (blocks(factoryId, salesOrderId)) {
            throw rejection(GENERATE_MESSAGE);
        }
    }

    /** 过账来源为销售单的凭证前调用; 不满足时抛 409。 */
    public void assertPostAllowed(String factoryId, String salesOrderId) {
        if (blocks(factoryId, salesOrderId)) {
            throw rejection(POST_MESSAGE);
        }
    }

    boolean blocks(String factoryId, String salesOrderId) {
        if (!enabled(factoryId)) {
            return false;
        }
        Optional<ApprovalWorkflowInstance> latest = instanceRepository
                .findFirstByFactoryIdAndModuleCodeAndBusinessEntityIdOrderByInitiatedAtDesc(
                        factoryId, SALES_ORDER, salesOrderId);
        return latest.isPresent() && latest.get().getStatus() != InstanceStatus.APPROVED;
    }

    /** 默认拦: 没有工厂设置行或列为 null 都按 true。 */
    public boolean enabled(String factoryId) {
        return factorySettingsRepository.findByFactoryId(factoryId)
                .map(FactorySettings::getBlockVoucherBeforeSalesApproval)
                .map(value -> !Boolean.FALSE.equals(value))
                .orElse(true);
    }

    private static BusinessException rejection(String message) {
        return new BusinessException(409, message)
                .withCode(CODE)
                .withHint("请先在 OA 审批中心完成这张销售单的审批")
                .withHintTarget("approvalCenter");
    }
}
