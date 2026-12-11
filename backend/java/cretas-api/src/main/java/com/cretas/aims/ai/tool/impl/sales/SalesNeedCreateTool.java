package com.cretas.aims.ai.tool.impl.sales;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.PreviewParameterBinder;
import com.cretas.aims.ai.tool.ToolParameterGroups;
import com.cretas.aims.dto.sales.SalesNeedCreateRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.enums.SalesNeedPriority;
import com.cretas.aims.entity.sales.SalesNeed;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.entity.EntityKind;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.sales.SalesNeedService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sprint 4 W2 S-NEED-1 — 创建客户需求 Tool.
 */
@Slf4j
@Component
public class SalesNeedCreateTool extends AbstractBusinessTool implements PreviewParameterBinder {

    @Autowired
    private SalesNeedService salesNeedService;

    @Autowired
    private CustomerRepository customers;

    @Autowired
    private ProductTypeRepository products;

    @Autowired
    private BusinessRowScope rowScope;

    @Autowired
    private FactoryEntityResolver entities;

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final String PREVIEW_CUSTOMER_ID = "客户编号";
    private static final String PREVIEW_PRODUCT_ID = "产品编号";

    @Override
    public String getToolName() {
        return "sales_need_create";
    }

    @Override
    public String getDescription() {
        return "创建客户需求 (DRAFT 状态). 客户提的购买意向, 销售员后续可确认并转销售订单. "
                + "需要: 客户ID, 产品ID, 数量, 单位. 可选: 期望交货日, 优先级, 备注.";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        return parametersSchema(false);
    }

    @Override
    public Map<String, Object> crewPreviewParametersSchema() {
        return parametersSchema(true);
    }

    private Map<String, Object> parametersSchema(boolean crewPreview) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("customerId", Map.of("type", "string", "description", crewPreview ? "仅用户明确给出时填写客户ID" : "客户ID"));
        properties.put("customerName", Map.of("type", "string", "description", crewPreview ? "用户说出的客户名称" : "客户名称 (可选, 冗余显示)"));
        properties.put("productId", Map.of("type", "string", "description", crewPreview ? "仅用户明确给出时填写产品ID" : "产品ID (ProductType.id)"));
        properties.put("productName", Map.of("type", "string", "description", crewPreview ? "用户说出的产品名称" : "产品名称 (可选, 冗余显示)"));
        properties.put("qtyDemand", Map.of("type", "number", "description", "需求数量, 正数"));
        properties.put("unit", Map.of("type", "string", "description", "单位 (如 kg / 箱 / 件)"));
        properties.put("expectedDeliveryDate",
                Map.of("type", "string", "description", "期望交货日, YYYY-MM-DD"));
        properties.put("priority",
                Map.of("type", "string", "description", "优先级 LOW/NORMAL/HIGH/URGENT, 默认 NORMAL"));
        properties.put("remark", Map.of("type", "string", "description", "备注"));

        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", crewPreview ? List.of("qtyDemand", "unit") : getRequiredParameters());
        if (crewPreview) {
            schema.put(ToolParameterGroups.ANY_OF_KEY,
                    List.of(List.of("customerId", "customerName"), List.of("productId", "productName")));
        }
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of("customerId", "productId", "qtyDemand", "unit");
    }

    @Override
    protected List<String> previewMissingParameters(Map<String, Object> params) {
        List<String> missing = new ArrayList<>(super.validateRequiredParams(params));
        if (!blank(getString(params, "customerName"))) missing.remove("customerId");
        if (!blank(getString(params, "productName"))) missing.remove("productId");
        return missing;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private String resolveId(String factoryId, EntityKind kind, String id, String name, String label) {
        if (!blank(id)) return id;
        return entities.resolve(factoryId, kind, name, FactoryEntityResolver.Purpose.WRITE).unique()
                .map(FactoryEntityResolver.Candidate::id)
                .orElseThrow(() -> new BusinessException(400, "无法唯一匹配" + label + "，请提供准确名称或编号。"));
    }

    private Optional<Customer> visibleCustomer(String factoryId, String id, List<Long> creators) {
        return customers.findByIdAndFactoryId(id, factoryId)
                .filter(row -> Boolean.TRUE.equals(row.getIsActive()))
                .filter(row -> BusinessRowScope.isCustomerVisible(factoryId, row, creators));
    }

    private Customer resolveCustomer(String factoryId, String id, String name, List<Long> creators) {
        List<Customer> matches = blank(id)
                ? entities.resolve(factoryId, EntityKind.CUSTOMER, name, FactoryEntityResolver.Purpose.WRITE).matches()
                        .stream().flatMap(candidate -> visibleCustomer(factoryId, candidate.id(), creators).stream())
                        .limit(2).toList()
                : visibleCustomer(factoryId, id, creators).stream().toList();
        if (matches.size() != 1) {
            throw new BusinessException(400, "无法唯一匹配可使用的客户，请核对客户名称或编号。");
        }
        return matches.getFirst();
    }

    private SalesNeedCreateRequest validatedRequest(String factoryId, Map<String, Object> params,
                                                    Map<String, Object> context) {
        SalesNeedCreateRequest req = new SalesNeedCreateRequest();
        req.setQtyDemand(getBigDecimal(params, "qtyDemand"));
        req.setUnit(getString(params, "unit"));
        req.setRemark(getString(params, "remark"));

        if (req.getQtyDemand() == null || req.getQtyDemand().signum() <= 0
                || req.getQtyDemand().stripTrailingZeros().scale() > 4
                || req.getQtyDemand().compareTo(new BigDecimal("100000000000")) >= 0) {
            throw new BusinessException(400, "需求数量必须为正数，最多 11 位整数、4 位小数。");
        }
        if (req.getUnit() == null || req.getUnit().isBlank() || req.getUnit().length() > 20) {
            throw new BusinessException(400, "请填写不超过 20 个字符的需求单位。");
        }

        String dateStr = getString(params, "expectedDeliveryDate");
        if (dateStr != null && !dateStr.isBlank()) {
            try {
                req.setExpectedDeliveryDate(LocalDate.parse(dateStr, DATE_FORMATTER));
            } catch (java.time.format.DateTimeParseException e) {
                throw new BusinessException(400, "期望交货日请填写有效日期，格式为 YYYY-MM-DD。");
            }
        }

        String priorityStr = getString(params, "priority");
        req.setPriority(SalesNeedPriority.NORMAL);
        if (priorityStr != null && !priorityStr.isBlank()) {
            try {
                req.setPriority(SalesNeedPriority.valueOf(priorityStr.toUpperCase()));
            } catch (IllegalArgumentException e) {
                log.warn("Invalid priority {}, fallback NORMAL", priorityStr);
            }
        }

        Long userId = getUserId(context);
        String role = getString(context, "userRole");
        List<Long> creators = rowScope.recordAccessForExecution(factoryId, userId, role).creatorIds();
        var customer = resolveCustomer(factoryId, getString(params, "customerId"), getString(params, "customerName"),
                creators);
        req.setCustomerId(customer.getId());
        req.setProductId(resolveId(factoryId, EntityKind.PRODUCT, getString(params, "productId"),
                getString(params, "productName"), "产品"));
        var product = products.findByIdAndFactoryId(req.getProductId(), factoryId)
                .filter(row -> Boolean.TRUE.equals(row.getIsActive()))
                .orElseThrow(() -> new BusinessException(404, "找不到本厂产品，请核对产品。"));
        req.setCustomerName(customer.getName());
        req.setProductName(product.getName());
        return req;
    }

    @Override
    public boolean previewCreatesNewRecordOnly() {
        return true;
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params,
                                           Map<String, Object> context) {
        SalesNeedCreateRequest req = validatedRequest(factoryId, params, context);
        Map<String, Object> proposed = new LinkedHashMap<>();
        proposed.put("客户", req.getCustomerName());
        proposed.put("产品", req.getProductName());
        proposed.put("需求数量", req.getQtyDemand());
        proposed.put("单位", req.getUnit());
        if (req.getExpectedDeliveryDate() != null) proposed.put("期望交货日", req.getExpectedDeliveryDate().toString());
        proposed.put("优先级", req.getPriority().name());
        if (req.getRemark() != null) proposed.put("备注", req.getRemark());
        proposed.put("状态", "草稿");
        return Map.of("message", "将为 " + req.getCustomerName() + " 新建客户需求草稿："
                        + req.getProductName() + " " + req.getQtyDemand().toPlainString() + " " + req.getUnit(),
                "currentValues", Map.of(PREVIEW_CUSTOMER_ID, req.getCustomerId(), PREVIEW_PRODUCT_ID, req.getProductId(),
                        "客户", req.getCustomerName(), "产品", req.getProductName()),
                "newValues", proposed);
    }

    @Override
    public Map<String, Object> bindPreviewParameters(Map<String, Object> parameters, Map<String, Object> currentValues) {
        if (currentValues == null
                || !(currentValues.get(PREVIEW_CUSTOMER_ID) instanceof String customerId) || customerId.isBlank()
                || !(currentValues.get(PREVIEW_PRODUCT_ID) instanceof String productId) || productId.isBlank()) {
            throw new IllegalArgumentException("销售需求预览缺少已校验的客户或产品");
        }
        Map<String, Object> bound = new HashMap<>(parameters);
        bound.put("customerId", customerId);
        bound.put("productId", productId);
        return bound;
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                           Map<String, Object> context) {
        SalesNeedCreateRequest req = validatedRequest(factoryId, params, context);
        SalesNeed created = salesNeedService.create(factoryId, req, getUserId(context));

        // 防呆 R2: result message 必带身份上下文 (客户名/产品名/数量+单位).
        String custLabel = created.getCustomerName() != null && !created.getCustomerName().isBlank()
                ? created.getCustomerName() : created.getCustomerId();
        String prodLabel = created.getProductName() != null && !created.getProductName().isBlank()
                ? created.getProductName() : created.getProductId();

        Map<String, Object> result = new HashMap<>();
        result.put("message", String.format("已创建客户需求: %s — %s %s %s (状态: DRAFT, 待销售员确认)",
                custLabel, prodLabel, created.getQtyDemand(), created.getUnit()));
        result.put("needId", created.getId());
        result.put("status", created.getStatus().name());
        result.put("customerId", created.getCustomerId());
        result.put("customerName", created.getCustomerName());
        result.put("productId", created.getProductId());
        result.put("productName", created.getProductName());
        result.put("qtyDemand", created.getQtyDemand());
        result.put("unit", created.getUnit());
        return result;
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        return switch (paramName) {
            case "customerId" -> "请问需求来自哪个客户? 请提供客户 ID 或名称.";
            case "productId" -> "请问客户要什么产品? 请提供产品 ID 或名称.";
            case "qtyDemand" -> "请问需求数量是多少?";
            case "unit" -> "请问数量的单位是什么? (如 kg / 箱 / 件)";
            default -> null;
        };
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        return Map.of(
                "customerId", "客户ID",
                "productId", "产品ID",
                "qtyDemand", "需求数量",
                "unit", "单位",
                "expectedDeliveryDate", "期望交货日",
                "priority", "优先级",
                "remark", "备注"
        ).getOrDefault(paramName, paramName);
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
