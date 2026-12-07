package com.cretas.aims.service.voucher;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * VOUCHER-OA-GATE-1207: 销售单审批通过前, 不能生成销售凭证, 也不能过账已有的销售凭证。
 *
 * <p>Steve 2026-12-07 裁定「拦住, 审批通过后才能生成凭证; 不要写死, 做成可配置的开关」。
 * 开关是工厂级 {@link FactorySettings#getBlockVoucherBeforeSalesApproval()} (默认 true; 没有设置行也按 true)。
 *
 * <p>开关打开时的判据 (两条都要满足才放行):
 * <ol>
 *   <li><b>订单状态是可入账状态</b> ({@link #isBookableSalesStatus}): FINANCE_APPROVED / PROCESSING /
 *       PARTIAL_DELIVERED / COMPLETED / SHORT_CLOSED。FINANCE_APPROVED 只能经财审通过进入 —— OA 通过、
 *       免审自动通过、未配审批流时的业务页财审都走同一个 approveFinanceForOrder, 所以订单状态是「审批已通过」的
 *       权威判据。草稿 / 已确认未进 OA / 待审 / 驳回 / 取消一律拦 (B622 终审 H1)。旧实例是 REJECTED、之后
 *       订单又合法通过的, 以订单状态为准放行 (M1)。</li>
 *   <li><b>双保险</b>: 该单最近一次统一 OA 审批实例 (按发起时间、id 倒序) 仍是 RUNNING 就拦, 不管订单状态。</li>
 * </ol>
 *
 * <p>唯一调用点是 {@code VoucherServiceImpl}: createFromBusiness (手工生成 / 批量补单 / AI 生成工具 /
 * 财审通过自动生成都经过它) 与 doPost (单张 / 批量过账都经过它)。后端是唯一判据。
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
    private final SalesOrderRepository salesOrderRepository;

    /**
     * 销售单可入账 (= 已过财审) 的状态。批量补单的扫描范围 ({@code VoucherServiceImpl#isBookableSalesStatus})
     * 也用这一份, 两处不会漂。
     */
    public static boolean isBookableSalesStatus(SalesOrderStatus status) {
        if (status == null) return false;
        return switch (status) {
            // R44 (2026-09-04): SHORT_CLOSED 只能从 PARTIAL_DELIVERED 显式关闭进入, 已发货部分
            // 的凭证/AR 在结案前就已经存在 —— 结案不该把已经产生的会计影响判定成"不可入账"。
            case FINANCE_APPROVED, PROCESSING, PARTIAL_DELIVERED, COMPLETED, SHORT_CLOSED -> true;
            default -> false;
        };
    }

    /** 生成销售凭证前调用 (订单已由调用方加载并校验归属); 不满足时抛 409。 */
    public void assertGenerateAllowed(String factoryId, SalesOrder order) {
        if (blocks(factoryId, order.getId(), order.getStatus())) {
            throw rejection(GENERATE_MESSAGE);
        }
    }

    /** 过账来源为销售单的凭证前调用; 来源单找不到也拒绝 (fail closed); 不满足时抛 409。 */
    public void assertPostAllowed(String factoryId, String salesOrderId) {
        if (!enabled(factoryId)) {
            return;
        }
        SalesOrderStatus status = salesOrderId == null ? null
                : salesOrderRepository.findByIdAndFactoryId(salesOrderId, factoryId)
                        .map(SalesOrder::getStatus).orElse(null);
        if (blocksWhenEnabled(factoryId, salesOrderId, status)) {
            throw rejection(POST_MESSAGE);
        }
    }

    boolean blocks(String factoryId, String salesOrderId, SalesOrderStatus status) {
        return enabled(factoryId) && blocksWhenEnabled(factoryId, salesOrderId, status);
    }

    private boolean blocksWhenEnabled(String factoryId, String salesOrderId, SalesOrderStatus status) {
        if (!isBookableSalesStatus(status)) {
            return true;
        }
        Optional<ApprovalWorkflowInstance> latest = instanceRepository
                .findFirstByFactoryIdAndModuleCodeAndBusinessEntityIdOrderByInitiatedAtDescIdDesc(
                        factoryId, SALES_ORDER, salesOrderId);
        return latest.isPresent() && latest.get().getStatus() == InstanceStatus.RUNNING;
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
