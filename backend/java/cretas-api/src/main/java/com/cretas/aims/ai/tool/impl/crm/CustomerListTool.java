package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.tool.StatusFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.service.CustomerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 客户列表查询工具
 *
 * 提供客户的分页查询功能，支持按状态等条件筛选。
 * 作为查询类Tool，无必需参数，所有参数均为可选。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class CustomerListTool extends AbstractBusinessTool {

    @Autowired
    private CustomerService customerService;

    /** SEC-COUNTERPARTY-FIELDS-1202: same field projection as the web roster; null = DENIED (fail closed). */
    @Autowired(required = false)
    private com.cretas.aims.security.ArApAmountAccess arApAmountAccess;


    @Override
    public String getToolName() {
        return "customer_list";
    }

    @Override
    public String getDescription() {
        return "查询客户列表。支持分页查询，返回客户基本信息、类型、评级等。" +
                "适用场景：查看所有客户、浏览客户清单、获取客户概览。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // status: 状态（可选）
        Map<String, Object> status = StatusFilter.property("客户状态筛选", StatusFilter.table(
                StatusFilter.words("ACTIVE", "活跃", "正常", "启用", "有效"),
                StatusFilter.words("INACTIVE", "不活跃", "停用", "已停用", "禁用", "无效")));
        properties.put("status", status);

        // page: 页码（可选，默认1）
        Map<String, Object> page = new HashMap<>();
        page.put("type", "integer");
        page.put("description", "页码，从1开始");
        page.put("default", 1);
        page.put("minimum", 1);
        properties.put("page", page);

        // size: 每页数量（可选，默认10）
        Map<String, Object> size = new HashMap<>();
        size.put("type", "integer");
        size.put("description", "每页记录数");
        size.put("default", 10);
        size.put("minimum", 1);
        size.put("maximum", 100);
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
        log.info("执行客户列表查询 - 工厂ID: {}, 参数: {}", factoryId, params);

        Integer page = getInteger(params, "page", 1);
        Integer size = getInteger(params, "size", 10);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, size);
        PageResponse<CustomerDTO> pageResponse = com.cretas.aims.dto.inventory.CounterpartyStatisticsResponse.customerPage(customerService.getCustomerListInActorScope(factoryId, PageRequest.of(safePage, safeSize)), com.cretas.aims.security.ArApAmountAccess.counterpartyReadOrDenied(arApAmountAccess, factoryId));

        Map<String, Object> result = buildPageResult(pageResponse.getContent() != null ? pageResponse.getContent() : Collections.emptyList(), pageResponse);

        log.info("客户列表查询完成 - 总记录数: {}, 当前页: {}",
                pageResponse.getTotalElements(), page);

        return result;
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
