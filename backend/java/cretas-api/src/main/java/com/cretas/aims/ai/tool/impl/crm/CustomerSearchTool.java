package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.NamedReadQuery;
import com.cretas.aims.ai.tool.SameNameMatches;
import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.CustomerService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 客户搜索工具
 *
 * 根据关键词搜索客户，支持按名称模糊匹配。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class CustomerSearchTool extends AbstractBusinessTool {

    @Autowired
    private com.cretas.aims.security.BusinessRowScope businessRowScope;

    @Autowired
    private CustomerService customerService;

    /** SEC-COUNTERPARTY-FIELDS-1202: same field projection as the web roster; null = DENIED (fail closed). */
    @Autowired(required = false)
    private com.cretas.aims.security.ArApAmountAccess arApAmountAccess;


    @Autowired
    private FactoryEntityResolver entityResolver;

    @Override
    public String getToolName() {
        return "customer_search";
    }

    @Override
    public String getDescription() {
        return "按关键词搜索客户。支持按客户名称模糊匹配，返回匹配的客户列表。" +
                "适用场景：查找特定客户、按名称检索客户、模糊查询客户。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> properties = new HashMap<>();

        // keyword: 搜索关键词（可选但推荐）
        Map<String, Object> keyword = new HashMap<>();
        keyword.put("type", "string");
        keyword.put("description", "搜索关键词，用于匹配客户名称");
        properties.put("keyword", keyword);

        properties.put("listAll", Map.of("type", "boolean", "description", "用户要列出全部客户、句子里没有任何客户名时为 true"));

        // limit: 返回数量限制（可选，默认20）
        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "返回结果数量限制");
        limit.put("default", 20);
        limit.put("minimum", 1);
        limit.put("maximum", 100);
        properties.put("limit", limit);

        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());
        schema.put("x-llm-extract-optional", true);

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("sales:read", "sales:read_write", "finance:read", "finance:read_write");
    }

    public boolean matchesArchiveTarget(String factoryId, String name) {
        return !entityResolver.customerReadCatalog(customerService.searchCustomersInActorScope(factoryId, null))
                .resolveExact(name).matches().isEmpty();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("执行客户搜索 - 工厂ID: {}, 参数: {}", factoryId, params);

        String input = context.get("request") instanceof IntentExecuteRequest request
                ? request.getUserInput() : getString(params, "originalUserInput", getString(params, "userInput"));
        int limit = Math.clamp(getInteger(params, "limit", 20), 1, 100);
        String keyword = getString(params, "keyword", "");
        boolean archiveInput = NamedReadQuery.hasArchiveTarget(input, NamedReadPhrases.Domain.CUSTOMER);
        boolean suppliedKeyword = context.get("request") instanceof IntentExecuteRequest request
                && request.getContext() != null && request.getContext().get("keyword") instanceof String supplied
                && !supplied.isBlank();
        boolean resolveInput = (archiveInput || !suppliedKeyword) && input != null && !input.isBlank();
        List<CustomerDTO> customers = customerService.searchCustomersInActorScope(factoryId,
                resolveInput || keyword.isBlank() ? null : keyword);
        if (resolveInput) {
            var query = NamedReadQuery.resolve(input, NamedReadPhrases.Domain.CUSTOMER,
                    entityResolver.customerReadCatalog(customers));
            boolean archive = query.archive();
            List<FactoryEntityResolver.Resolution> targets = query.targets();
            if (targets.size() > 1) {
                businessRowScope.requireActiveCustomerScopeForExecution(factoryId, getUserId(context), getUserRole(context));
                return SameNameMatches.archiveNameRequired("客户");
            }
            if (!keyword.isBlank() && !archiveInput) {
                customers = customerService.searchCustomersInActorScope(factoryId, keyword);
            } else if (targets.isEmpty() && !keyword.isBlank()) {
                customers = customerService.searchCustomersInActorScope(factoryId, keyword);
            }
            if (!targets.isEmpty() && (keyword.isBlank() || archiveInput)) {
                var named = targets.get(0);
                if (archive || named.status() != FactoryEntityResolver.Status.UNIQUE) {
                    if (named.status() == FactoryEntityResolver.Status.MULTIPLE || !named.suggestions().isEmpty()) {
                        businessRowScope.requireActiveCustomerScopeForExecution(factoryId, getUserId(context), getUserRole(context));
                    }
                    var matches = named.matches().stream().map(candidate -> SameNameMatches.matchOf(candidate, null)).toList();
                    return SameNameMatches.archiveResult("客户", named, matches);
                }
                String customerId = named.unique().orElseThrow().id();
                customers = customers.stream().filter(customer -> customerId.equals(customer.getId())).toList();
                keyword = named.query();
            }
        }
        customers = customers.stream().limit(limit).toList();

        log.info("客户搜索完成 - 找到: {} 条记录", customers.size());
        var rows = com.cretas.aims.dto.inventory.CounterpartyStatisticsResponse.customerRows(customers,
                com.cretas.aims.security.ArApAmountAccess.counterpartyReadOrDenied(arApAmountAccess, factoryId));
        if (customers.isEmpty() && !keyword.isBlank()) {
            // 按名字搜、零命中: 如实说没有匹配的客户, 结果里不带任何客户; 提示可以去掉条件再列全部。
            return Map.of("customers", rows, "count", 0, "keyword", keyword,
                    "message", "本厂没有找到匹配「" + keyword + "」的客户。如需查看全部客户，可以去掉条件后再列出全部。");
        }
        return Map.of("customers", rows, "count", customers.size(), "keyword", keyword);
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }
}
