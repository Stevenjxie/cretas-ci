package com.cretas.aims.service;

import com.cretas.aims.dto.production.ProductionReportCorrectionDTO;
import com.cretas.aims.dto.production.ProductionReportCorrectionRequest;
import com.cretas.aims.entity.ProductionReportCorrection;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface ProductionReportCorrectionService {
    ProductionReportCorrectionDTO submit(String factoryId, Long reportId,
                                         ProductionReportCorrectionRequest request, Long userId);
    ProductionReportCorrectionDTO applyWorkflowAction(String factoryId, String correctionId,
                                                       String workflowInstanceId, Long actorId,
                                                       String actorRole, HistoryAction action, String notes);

    /**
     * 审批中心专用 (SEC-APPROVAL-NODE-1201 R1, 同 PurchaseService#applyWorkflowActionAtNode): 先锁原报工行, 再由引擎
     * 核对 {@code expectedNodeId} 仍是当前节点, 变了 409 {@code OA_TASK_NODE_CHANGED}; 锁内实例已结束 409
     * {@code OA_TASK_ALREADY_ENDED}; 节点为空同样 409。
     */
    ProductionReportCorrectionDTO applyWorkflowActionAtNode(String factoryId, String correctionId,
                                                             String workflowInstanceId, Long actorId,
                                                             String actorRole, String expectedNodeId,
                                                             HistoryAction action, String notes);
    List<ProductionReportCorrectionDTO> history(String factoryId, Long reportId);
    Page<Map<String, Object>> listCorrectable(String factoryId, Pageable pageable);
    void assertNoPendingForPlan(String factoryId, String planId);
    Map<String, Object> approvalSummary(String factoryId, String correctionId);
    /** 批量版 approvalSummary: 一次查出一批审批摘要 (key=correctionId); 不属于本厂/不存在的 id 不在结果里。 */
    Map<String, Map<String, Object>> approvalSummaries(String factoryId, Collection<String> correctionIds);
    List<ProductionReportCorrectionDTO> approvedForProducts(String factoryId, Collection<String> productTypeIds);
    List<ProductionReportCorrectionDTO> approvedForPlans(String factoryId, Collection<String> productionPlanIds);
}
