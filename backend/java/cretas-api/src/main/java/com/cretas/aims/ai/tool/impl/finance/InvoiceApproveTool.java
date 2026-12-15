package com.cretas.aims.ai.tool.impl.finance;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.service.finance.InvoiceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class InvoiceApproveTool extends AbstractBusinessTool {

    @Autowired
    private InvoiceService invoiceService;

    @Autowired
    private SalesOrderRepository salesOrderRepository;

    @Override
    public String getToolName() { return "finance_invoice_approve"; }

    @Override
    public String getDescription() { return "审核通过开票申请"; }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "properties", Map.of(
                "invoiceId", Map.of("type", "string", "description", "开票记录ID"),
                "notes", Map.of("type", "string", "description", "审核意见")
        ), "required", List.of("invoiceId"));
    }

    @Override
    protected List<String> getRequiredParameters() { return List.of("invoiceId"); }

    @Override
    public boolean requiresPermissionForPreview() {
        return true;
    }

    @Override
    public boolean supportsPreview() {
        return true;
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long actor = ActorIdentityGuard.requireFactoryToolActor(factoryId, context);
        var invoice = invoiceService.getInvoice(factoryId, getString(params, "invoiceId"));
        if (invoice.getStatus() != InvoiceStatus.REQUESTED) {
            throw new BusinessException(409, "只能审核状态为REQUESTED的开票申请, 当前: " + invoice.getStatus())
                    .withHint("请刷新开票申请列表，选择待审核的申请")
                    .withHintTarget(invoice.getId());
        }
        var current = new LinkedHashMap<String, Object>();
        current.put("invoiceId", invoice.getId());
        current.put("invoiceNumber", invoice.getInvoiceNumber());
        current.put("orderNumber", invoice.getSalesOrderId() == null ? null :
                salesOrderRepository.findByIdAndFactoryId(invoice.getSalesOrderId(), factoryId)
                        .map(SalesOrder::getOrderNumber).orElse(null));
        current.put("customerName", invoice.getCustomerName());
        current.put("amount", invoice.getAmount());
        current.put("totalAmount", invoice.getTotalAmount());
        current.put("status", invoice.getStatus().name());
        return Map.of("status", "PREVIEW", "currentValues", current,
                "newValues", Map.of("status", InvoiceStatus.APPROVED.name(), "reviewedBy", actor,
                        "notes", getString(params, "notes", "")),
                "message", "请核对开票申请，确认后将审核通过。");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        var record = invoiceService.approveInvoice(
                factoryId,
                getString(params, "invoiceId"),
                ActorIdentityGuard.requireFactoryToolActor(factoryId, context),
                getString(params, "notes"));
        return buildSimpleResult("开票申请已审核通过", Map.of(
                "invoiceNumber", record.getInvoiceNumber(),
                "status", record.getStatus().name()));
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
