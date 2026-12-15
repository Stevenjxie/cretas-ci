package com.cretas.aims.ai.tool.impl.finance;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.service.finance.PaymentRecordService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class PaymentRecordTool extends AbstractBusinessTool {

    @Autowired
    private PaymentRecordService paymentRecordService;

    @Override
    public String getToolName() { return "finance_payment_record"; }

    @Override
    public String getDescription() { return "录入客户收款记录，关联销售订单"; }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "x-llm-extract-missing-optional", true, "properties", Map.of(
                "salesOrderId", Map.of("type", "string", "description", "销售订单ID"),
                "amount", Map.of("type", "number", "description", "收款金额"),
                "paymentMethod", Map.of("type", "string", "description", "支付方式: BANK_TRANSFER/CASH/WECHAT/ALIPAY"),
                "paymentDate", Map.of("type", "string", "description", "收款日期 YYYY-MM-DD"),
                "paymentReference", Map.of("type", "string", "description", "仅银行流水号或交易参考号，备注和说明不得填入此字段"),
                "remark", Map.of("type", "string", "description", "备注或说明的自由文本，即使像编号也填此处。例如“备注 QA-x”填 QA-x")
        ), "required", List.of("salesOrderId", "amount"));
    }

    @Override
    protected List<String> getRequiredParameters() { return List.of("salesOrderId", "amount"); }

    @Override
    public boolean requiresPermissionForPreview() {
        return true;
    }

    @Override
    public boolean supportsPreview() {
        return true;
    }

    private record Payment(String orderId, BigDecimal amount, PaymentMethod method, LocalDate date,
                           String reference, String remark) {}

    private Payment payment(Map<String, Object> params) {
        String date = getString(params, "paymentDate");
        return new Payment(getString(params, "salesOrderId"), new BigDecimal(getString(params, "amount")),
                PaymentMethod.valueOf(getString(params, "paymentMethod", "BANK_TRANSFER")),
                date == null ? null : LocalDate.parse(date),
                getString(params, "paymentReference"), getString(params, "remark"));
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long actor = ActorIdentityGuard.requireFactoryToolActor(factoryId, context);
        Payment p = payment(params);
        var order = paymentRecordService.previewPayment(factoryId, p.orderId(), p.amount());
        var current = new LinkedHashMap<String, Object>();
        current.put("salesOrderId", p.orderId());
        current.put("orderNumber", order.getOrderNumber());
        current.put("customerName", order.getCustomerName());
        current.put("totalAmount", order.getTotalAmount());
        current.put("payableAmount", order.getPayableAmount());
        current.put("paidAmount", order.getPaidAmount() == null ? BigDecimal.ZERO : order.getPaidAmount());
        var proposed = Map.<String, Object>of("amount", p.amount(), "paymentMethod", p.method().name(),
                "paymentDate", (p.date() == null ? LocalDate.now() : p.date()).toString(),
                "paymentReference", p.reference() == null ? "" : p.reference(),
                "remark", p.remark() == null ? "" : p.remark(), "recordedBy", actor);
        return Map.of("status", "PREVIEW", "currentValues", current, "newValues", proposed,
                "message", "请核对收款信息，确认后将创建待核收款记录。");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long actor = ActorIdentityGuard.requireFactoryToolActor(factoryId, context);
        Payment p = payment(params);
        var record = paymentRecordService.recordPayment(factoryId, p.orderId(), p.amount(), p.method(),
                p.date(), p.reference(), null, actor, p.remark());
        return buildSimpleResult("收款记录已创建", Map.of(
                "paymentNumber", record.getPaymentNumber(),
                "amount", record.getAmount(),
                "status", record.getStatus().name()));
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }

    /**
     * S6 gated-data rule (2026-10-29): same codes as the HTTP method serving this data;
     * pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return com.cretas.aims.controller.finance.PaymentWritePermission.REGISTER;
    }
}
