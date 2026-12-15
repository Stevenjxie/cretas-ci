package com.cretas.aims.ai.tool.impl.sales;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.service.finance.ArApService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

@Slf4j
@Component
public class SalesRecordPaymentTool extends AbstractBusinessTool {

    @Autowired
    private ArApService arApService;
    @Autowired
    private FinanceRowScopeQuery rowScope;

    @Override
    public String getToolName() {
        return "sales_record_payment";
    }

    @Override
    public String getDescription() {
        return "记录客户收款（冲减应收账款）。记录客户实际付款金额和方式。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> counterpartyId = new HashMap<>();
        counterpartyId.put("type", "string");
        counterpartyId.put("description", "客户ID");
        properties.put("counterpartyId", counterpartyId);
        properties.put("salesOrderId", Map.of("type", "string", "description", "关联销售订单ID（可选）"));

        Map<String, Object> amount = new HashMap<>();
        amount.put("type", "number");
        amount.put("description", "收款金额（元）");
        properties.put("amount", amount);

        Map<String, Object> paymentMethod = new HashMap<>();
        paymentMethod.put("type", "string");
        paymentMethod.put("description", "付款方式: BANK_TRANSFER(银行转账), CASH(现金), WECHAT(微信), ALIPAY(支付宝), CHECK(支票)");
        paymentMethod.put("enum", Arrays.asList("BANK_TRANSFER", "CASH", "WECHAT", "ALIPAY", "CHECK"));
        properties.put("paymentMethod", paymentMethod);

        Map<String, Object> paymentReference = new HashMap<>();
        paymentReference.put("type", "string");
        paymentReference.put("description", "付款凭证号（可选）");
        properties.put("paymentReference", paymentReference);

        Map<String, Object> remark = new HashMap<>();
        remark.put("type", "string");
        remark.put("description", "备注");
        properties.put("remark", remark);

        schema.put("properties", properties);
        schema.put("required", Arrays.asList("counterpartyId", "amount"));

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Arrays.asList("counterpartyId", "amount");
    }

    @Override
    public boolean supportsPreview() { return true; }

    @Override
    public boolean requiresPermissionForPreview() { return true; }

    private PaymentMethod method(Map<String, Object> params) {
        return PaymentMethod.valueOf(getString(params, "paymentMethod", "BANK_TRANSFER"));
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long actor = ActorIdentityGuard.requireFactoryToolActor(factoryId, context);
        String order = getString(params, "salesOrderId");
        if (order == null || order.isBlank()) rowScope.requireOwner(factoryId, actor);
        else rowScope.requireSalesOrderOwner(factoryId, order);
        var proposed = new LinkedHashMap<String, Object>();
        proposed.put("counterpartyId", getString(params, "counterpartyId"));
        proposed.put("amount", getBigDecimal(params, "amount"));
        proposed.put("paymentMethod", method(params).name());
        for (String field : List.of("salesOrderId", "paymentReference", "remark")) {
            if (params.containsKey(field)) proposed.put(field, getString(params, field));
        }
        return Map.of("status", "PREVIEW", "newValues", proposed,
                "message", "请核对客户和金额，确认后将直接冲减应收账款。");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        Long userId = ActorIdentityGuard.requireFactoryToolActor(factoryId, context);
        String counterpartyId = getString(params, "counterpartyId");
        BigDecimal amount = getBigDecimal(params, "amount");
        PaymentMethod method = method(params);
        String paymentReference = getString(params, "paymentReference");
        String remark = getString(params, "remark");
        String salesOrderId = getString(params, "salesOrderId");

        ArApTransaction transaction = arApService.recordArPayment(
                factoryId, counterpartyId, salesOrderId, amount, method,
                paymentReference, userId, remark);

        Map<String, Object> result = new HashMap<>();
        result.put("message", "收款记录创建成功");
        result.put("transactionId", transaction.getId());
        result.put("counterpartyId", counterpartyId);
        result.put("amount", amount);
        result.put("paymentMethod", method.name());
        return result;
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        Map<String, String> questions = new HashMap<>();
        questions.put("counterpartyId", "请问是哪个客户付款？请提供客户ID。");
        questions.put("amount", "请问收款金额是多少？");
        return questions.get(paramName);
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        Map<String, String> names = Map.of(
            "counterpartyId", "客户ID",
            "amount", "金额",
            "paymentMethod", "付款方式",
            "paymentReference", "凭证号"
        );
        return names.getOrDefault(paramName, paramName);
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
        return com.cretas.aims.controller.finance.PaymentWritePermission.QUICK;
    }
}
