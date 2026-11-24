package com.cretas.aims.ai.tool.impl.purchase;

import com.cretas.aims.ai.tool.FinanceReviewStatusGuard;
import com.cretas.aims.ai.tool.StatusFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.service.inventory.PurchaseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

@Slf4j
@Component
public class PurchaseOrderListTool extends AbstractBusinessTool {

    @Autowired
    private PurchaseService purchaseService;

    @Override
    public String getToolName() {
        return "purchase_order_list";
    }

    @Override
    public String getDescription() {
        return "查询采购订单列表。支持分页和按状态筛选。" +
                "适用场景：查看采购订单、采购单列表、待审核采购单。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // 状态取自枚举本身: 以前手写的列表里有枚举不存在的值 (valueOf 必炸), 又漏了真实状态
        Map<String, Object> status = StatusFilter.property("采购订单状态筛选",
                StatusFilter.wordsOf(PurchaseOrderStatus.class, PurchaseOrderStatus::getDisplayName, Map.of(
                        PurchaseOrderStatus.SUBMITTED, List.of("待审批"),
                        PurchaseOrderStatus.APPROVED, List.of("已批准", "审批通过"),
                        PurchaseOrderStatus.PARTIAL_RECEIVED, List.of("收货中", "到货中"))));
        properties.put("status", status);

        Map<String, Object> page = new HashMap<>();
        page.put("type", "integer");
        page.put("description", "页码，从1开始");
        page.put("default", 1);
        page.put("minimum", 1);
        properties.put("page", page);

        Map<String, Object> size = new HashMap<>();
        size.put("type", "integer");
        size.put("description", "每页记录数");
        size.put("default", 10);
        properties.put("size", size);

        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        Integer page = getInteger(params, "page", 1);
        Integer size = getInteger(params, "size", 10);
        String statusStr = getString(params, "status");

        // 待财务审核: 与 PurchaseController 同一道二次拦截 (#736), 工具路径上 controller 不运行
        FinanceReviewStatusGuard.check(statusStr, getUserRole(context), "采购单");
        PageResponse<PurchaseOrder> result;
        if (statusStr != null && !statusStr.trim().isEmpty()) {
            PurchaseOrderStatus status = PurchaseOrderStatus.valueOf(statusStr);
            // 服务的 page 从 1 开始 (与 PurchaseController 一样直接传): 以前这里先减 1、服务里再减 1, 每次都 400
            result = purchaseService.getPurchaseOrdersByStatus(factoryId, status, page, size);
        } else {
            result = purchaseService.getPurchaseOrders(factoryId, page, size);
        }

        return buildPageResult(result.getContent() != null ? result.getContent() : Collections.emptyList(), result);
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-10-29): the AI / Skill path admits exactly who the direct API admits
     * for the same data; pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("procurement:read", "procurement:read_write");
    }
}
