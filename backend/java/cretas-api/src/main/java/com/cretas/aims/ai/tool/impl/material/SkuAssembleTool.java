package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.SkuAssemblyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * SKU 组装 AI Tool
 *
 * 拼积木创建 SKU: "给汇庭创建墨鱼圈SKU" → 自动匹配模板+客户+配方
 */
@Slf4j
@Component
public class SkuAssembleTool extends AbstractBusinessTool {

    @Autowired private SkuAssemblyService skuAssemblyService;
    @Autowired private ProductTypeRepository productTypeRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private BusinessRowScope businessRowScope;

    @Override
    public String getToolName() { return "sku_assemble"; }

    @Override
    public String getDescription() {
        return "创建SKU（产品+客户+配方组合）。当用户说'给XX客户创建XX产品的SKU'、'新建SKU'、'组装SKU'时调用";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of(
            "type", "object",
            "properties", Map.of(
                "templateId", Map.of("type", "string", "description", "产品模板ID"),
                "templateName", Map.of("type", "string", "description", "产品模板名称(用于模糊匹配)"),
                "customerId", Map.of("type", "string", "description", "客户ID"),
                "customerName", Map.of("type", "string", "description", "客户名称(用于模糊匹配)"),
                "recipeVersion", Map.of("type", "string", "description", "配方版本(默认default)")
            ),
            "required", List.of()
        );
    }

    @Override
    protected List<String> getRequiredParameters() { return List.of(); }

    @Override
    public ActionType getActionType() { return ActionType.GENERATE; }

    @Override
    public RiskLevel getRiskLevel() { return RiskLevel.MEDIUM; }

    @Override
    public Set<String> getDomainTags() { return Set.of("material", "sku", "product"); }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        // 解析模板
        String templateId = getString(params, "templateId");
        if (templateId == null) {
            String templateName = getString(params, "templateName");
            if (templateName != null) {
                List<ProductType> templates = productTypeRepository.findByFactoryIdAndTemplateIdIsNullAndIsActiveTrue(factoryId);
                Optional<ProductType> match = templates.stream()
                        .filter(t -> t.getName().contains(templateName) || templateName.contains(t.getName()))
                        .findFirst();
                if (match.isPresent()) {
                    templateId = match.get().getId();
                } else {
                    return buildSimpleResult("未找到产品模板: " + templateName,
                        Map.of("availableTemplates", templates.stream().map(ProductType::getName).collect(Collectors.toList())));
                }
            } else {
                return buildSimpleResult("请提供产品模板名称或ID", Map.of());
            }
        }

        // 解析客户
        // 🔴 SEC-CUSTSTATS-SKU-1201: 客户只能在调用者的数据范围内解析 (与其它 AI 工具同一判定
        //    BusinessRowScope.recordAccessForExecution(...).creatorIds() + BusinessRowScope.isCustomerVisible)。
        //    原来按名字片段双向 contains 在全厂活跃客户里取第一个, 显式 customerId 也不查范围; 客户名会
        //    写进 SKU 编码/名称并回给调用者, 等于范围外的账号能绑定并得知它看不见的客户。
        //    现在: 显式 id 不可见 → 与不存在同一措辞; 名字只认可见范围内的**完整名称且唯一**。
        //    🔴 SEC-CUSTOMER-ROSTER-REMAINING-PATHS-20260906 仍然成立: 失败分支不回任何客户名单。
        //    原来的 activeCustomerCount (全厂活跃客户数) 去掉: 对范围受限的账号它是范围外的数据,
        //    对建 SKU 也没有用处。
        String customerId = getString(params, "customerId");
        String customerName = getString(params, "customerName");
        boolean hasId = customerId != null && !customerId.isBlank();
        boolean hasName = customerName != null && !customerName.isBlank();
        if (hasId || hasName) {
            List<Long> owners = businessRowScope.recordAccessForExecution(
                    factoryId, getUserId(context), getUserRole(context)).creatorIds();
            if (hasId) {
                Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId).orElse(null);
                if (!BusinessRowScope.isCustomerVisible(factoryId, customer, owners)) {
                    return customerNotResolved();
                }
            } else {
                String wanted = customerName.trim();
                List<Customer> matches = customerRepository.findByFactoryIdAndIsActive(factoryId, true).stream()
                        .filter(c -> wanted.equals(c.getName()))
                        .filter(c -> BusinessRowScope.isCustomerVisible(factoryId, c, owners))
                        .collect(Collectors.toList());
                if (matches.size() != 1) {
                    return customerNotResolved();
                }
                customerId = matches.get(0).getId();
            }
        } else {
            customerId = null; // customerId can be null (optional for some factories)
        }

        String recipeVersion = getString(params, "recipeVersion");

        ProductType sku = skuAssemblyService.assemblesku(
                factoryId, templateId, customerId, recipeVersion, null,
                getLong(context, "userId"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skuId", sku.getId());
        result.put("skuCode", sku.getCode());
        result.put("skuName", sku.getName());
        result.put("templateId", sku.getTemplateId());
        result.put("customerId", sku.getCustomerId());
        result.put("recipeVersion", sku.getRecipeVersion());

        return buildSimpleResult("SKU创建成功: " + sku.getCode(), result);
    }

    /** Same reply for "does not exist", "outside your scope", "not an exact unique name": no roster, no count. */
    private Map<String, Object> customerNotResolved() {
        return buildSimpleResult(CUSTOMER_NOT_RESOLVED,
                Map.of("actionHint", "请提供 customerId 或客户完整名称; 或先用 customer_list 查客户名单"
                        + "(该工具需 销售/财务 读权限 —— owner 2026-09-06 裁定)"));
    }

    static final String CUSTOMER_NOT_RESOLVED = "未找到可访问的客户";

    /**
     * 与 App 的 SKU 组装接口 ProductTypeController#assembleSku 同门 (production:read_write | rd:read_write):
     * 「AI 能做的 = App 里本来就能做的」。原来不挂门, 收银/未激活账号也能经 AI 建 SKU 并按名字片段匹配客户。
     * 仍不挂销售/财务码 (不改「谁能建 SKU」以外的事)。由 GatedDataToolAiPathPermissionTest 的 RULED 登记钉住。
     */
    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("production:read_write", "rd:read_write");
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
