package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.customer.CreateCustomerRequest;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.service.CustomerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

@Slf4j
@Component
public class CustomerCreateTool extends AbstractBusinessTool {

    @Autowired
    private CustomerService customerService;

    /** SEC-COUNTERPARTY-FIELDS-1202: same field projection as the web roster; null = DENIED (fail closed). */
    @Autowired(required = false)
    private com.cretas.aims.security.ArApAmountAccess arApAmountAccess;


    @Autowired
    private CustomerRepository customerRepository;

    @Override
    public String getToolName() {
        return "customer_create";
    }

    @Override
    public String getDescription() {
        return "创建新客户。需要客户名称，可选联系人、电话、地址、类型等信息。" +
                "适用场景：新增客户、录入客户、添加客户。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> name = new HashMap<>();
        name.put("type", "string");
        name.put("description", "客户名称");
        properties.put("name", name);

        Map<String, Object> contactPerson = new HashMap<>();
        contactPerson.put("type", "string");
        contactPerson.put("description", "联系人姓名");
        properties.put("contactPerson", contactPerson);

        Map<String, Object> phone = new HashMap<>();
        phone.put("type", "string");
        phone.put("description", "联系电话");
        properties.put("phone", phone);

        Map<String, Object> shippingAddress = new HashMap<>();
        shippingAddress.put("type", "string");
        shippingAddress.put("description", "收货地址");
        properties.put("shippingAddress", shippingAddress);

        Map<String, Object> type = new HashMap<>();
        type.put("type", "string");
        type.put("description", "客户类型（如：经销商、直营店、电商平台）");
        properties.put("type", type);

        schema.put("properties", properties);
        schema.put("required", Collections.singletonList("name"));
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.singletonList("name");
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        CreateCustomerRequest request = new CreateCustomerRequest();
        request.setName(getString(params, "name"));
        request.setContactPerson(getString(params, "contactPerson"));
        request.setPhone(getString(params, "phone"));
        request.setShippingAddress(getString(params, "shippingAddress"));
        request.setType(getString(params, "type"));

        Long userId = getLong(context, "userId");
        CustomerDTO customer = com.cretas.aims.dto.inventory.CounterpartyStatisticsResponse.customerRow(customerService.createCustomer(factoryId, request, userId), com.cretas.aims.security.ArApAmountAccess.counterpartyReadOrDenied(arApAmountAccess, factoryId));

        Map<String, Object> result = new HashMap<>();
        result.put("customer", customer);
        result.put("message", "客户创建成功: " + customer.getName());
        return result;
    }

    /**
     * 写确认卡 (2026-11-17 绑意图 CUSTOMER_CREATE 时补): 确认前先给「将新建哪个客户」与同名是否已存在,
     * 不落库。同名判断与 {@code CustomerServiceImpl#createCustomer} 的 409 同一条
     * ({@code existsByFactoryIdAndName}), 卡片上先说清, 不等点了确认才报错。
     */
    @Override
    public boolean supportsPreview() {
        return true;
    }

    /** 只新建客户、不改已有客户 (确认前状态核对按新建型处理, 见 ToolExecutor#previewCreatesNewRecordOnly)。 */
    @Override
    public boolean previewCreatesNewRecordOnly() {
        return true;
    }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        String name = getString(params, "name");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "PREVIEW");
        result.put("name", name);
        result.put("contactPerson", getString(params, "contactPerson"));
        result.put("phone", getString(params, "phone"));
        result.put("shippingAddress", getString(params, "shippingAddress"));
        result.put("type", getString(params, "type"));
        if (name == null || name.isBlank()) {
            result.put("canDo", false);
            result.put("message", "⚠️ 还缺客户名称, 请告诉我客户叫什么。");
            return result;
        }
        if (customerRepository.existsByFactoryIdAndName(factoryId, name.trim())) {
            result.put("canDo", false);
            result.put("status", "DUPLICATE");
            result.put("message", "ℹ️ 本厂已经有叫「" + name.trim() + "」的客户, 不重复新建。要改资料请说「修改客户」。");
            return result;
        }
        result.put("canDo", true);
        StringBuilder sb = new StringBuilder("📋 将新建客户「").append(name.trim()).append("」");
        appendIfPresent(sb, "联系人", getString(params, "contactPerson"));
        appendIfPresent(sb, "电话", getString(params, "phone"));
        appendIfPresent(sb, "收货地址", getString(params, "shippingAddress"));
        appendIfPresent(sb, "类型", getString(params, "type"));
        sb.append("。确认后创建。");
        result.put("message", sb.toString());
        return result;
    }

    private static void appendIfPresent(StringBuilder sb, String label, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(", ").append(label).append(" ").append(value.trim());
        }
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
