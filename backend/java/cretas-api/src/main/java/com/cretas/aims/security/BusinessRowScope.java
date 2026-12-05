package com.cretas.aims.security;

import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.exception.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.List;
import com.cretas.aims.entity.Customer;

/** Explicit factory row policies for business entry points; inherited frontline behavior is retained. */
@Component
@RequiredArgsConstructor
public class BusinessRowScope {
    private static final String ATTRIBUTE = BusinessRowScope.class.getName();
    private final DataScopeResolver resolver;
    private final JdbcTemplate jdbc;
    private record Snapshot(String factoryId, List<Long> creators) {}

    /** null means unrestricted; an empty list means no visible owners. */
    public List<Long> creatorIds(String factoryId) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return null;
        return resolve(attributes.getRequest(), factoryId, resolver, jdbc);
    }

    /** Already-mapped record endpoints retain their inherited row policy as well. */
    public List<Long> recordCreatorIds(String factoryId) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return null;
        HttpServletRequest request = attributes.getRequest();
        String key = ATTRIBUTE + ".records";
        if (request.getAttribute(key) instanceof Snapshot cached) {
            if (!factoryId.equals(cached.factoryId())) throw new BusinessException(403,"无权访问其他工厂数据");
            return cached.creators();
        }
        AuthenticatedActor actor = AuthenticatedActor.current(request)
                .orElseThrow(() -> new BusinessException(401,"缺少已认证数据访问身份"));
        if (actor.hasFactoryBypass()) {
            request.setAttribute(key,new Snapshot(factoryId,null));
            return null;
        }
        if (actor.isPlatformAdmin() || !factoryId.equals(actor.factoryId()))
            throw new BusinessException(403,"无权访问其他工厂数据");
        DataScopeContext context = resolver.resolve(actor.id());
        if (context == null || !actor.id().equals(context.getUserId()) || !factoryId.equals(context.getFactoryId()))
            throw new BusinessException(403,"无有效工厂数据身份");
        List<Long> ids = recordCreatorsForContext(context);
        request.setAttribute(key,new Snapshot(factoryId,ids));
        return ids;
    }

    public static List<Long> resolve(HttpServletRequest request, String factoryId,
                                     DataScopeResolver resolver, JdbcTemplate jdbc) {
        if (request.getAttribute(ATTRIBUTE) instanceof Snapshot cached) {
            if (!factoryId.equals(cached.factoryId())) throw new BusinessException(403,"无权访问其他工厂数据");
            return cached.creators();
        }
        AuthenticatedActor actor = AuthenticatedActor.current(request)
                .orElseThrow(() -> new BusinessException(401,"缺少已认证数据访问身份"));
        return cache(request, factoryId, forActor(actor, factoryId, resolver, jdbc));
    }

    /**
     * Row policy for a server-side execution that may not run on the HTTP request thread (AI tools on
     * SSE / skill workers, MCP, autonomous runs). Same policy as {@link #creatorIds}, but an execution
     * without a provable identity is refused: here "no request" never means "whole factory".
     *
     * @param userId   identity bound by the server into the tool context, never a tool parameter
     * @param userRole role bound next to it; only consulted when no typed actor is on this thread
     */
    public List<Long> creatorIdsForExecution(String factoryId, Long userId, String userRole) {
        DataScopeContext context = executionContext(factoryId, userId, userRole);
        return context == null ? null : forContext(context, factoryId, resolver, jdbc);
    }

    /** Same creator scope as recordCreatorIds, including on a trusted worker without a Servlet request. */
    public RecordAccess recordAccessForExecution(String factoryId, Long userId, String userRole) {
        DataScopeContext context = executionContext(factoryId, userId, userRole);
        return context == null ? new RecordAccess(null, userRole, false)
                : new RecordAccess(recordCreatorsForContext(context), context.getRoleCode(), true);
    }

    public void requireActiveCustomerScopeForExecution(String factoryId, Long userId, String userRole) {
        DataScopeRouteInterceptor.requireActiveCustomerScope(executionContext(factoryId, userId, userRole));
    }

    public record RecordAccess(List<Long> creatorIds, String role, boolean factoryUser) {}

    /** A missing customer or creator is never visible to a restricted caller. */
    public static boolean isCustomerVisible(String factoryId, Customer customer, List<Long> creators) {
        return customer != null && isCustomerVisible(factoryId, customer.getFactoryId(), customer.getCreatedBy(), creators);
    }

    /** Same rule for an already-mapped customer row (its factory and creator), e.g. a {@code CustomerDTO}. */
    public static boolean isCustomerVisible(String factoryId, String customerFactoryId, Long createdBy,
                                            List<Long> creators) {
        return factoryId.equals(customerFactoryId)
                && (creators == null || (createdBy != null && creators.contains(createdBy)));
    }

    private List<Long> recordCreatorsForContext(DataScopeContext context) {
        if (context.getScope() == DataScope.ALL) return null;
        if (context.getScope() == null || context.getScope() == DataScope.CUSTOM)
            throw new BusinessException(403, "无有效工厂数据身份");
        List<Long> creators = resolver.resolveCreatedByChain(context);
        return creators == null ? List.of() : List.copyOf(creators);
    }

    private DataScopeContext executionContext(String factoryId, Long userId, String userRole) {
        if (factoryId == null || factoryId.isBlank() || userId == null || userId <= 0)
            throw new BusinessException(401,"缺少已认证数据访问身份");
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor != null) {
            if (!actor.id().equals(userId)) throw new BusinessException(403,"执行身份与登录账号不一致，访问已停止");
            if (actor.hasFactoryBypass()) return null;
            if (actor.isPlatformAdmin() || !factoryId.equals(actor.factoryId()))
                throw new BusinessException(403,"无权访问其他工厂数据");
            return subjectContext(actor, factoryId, resolver);
        }
        // No typed actor on this thread: a platform admin id may collide with a factory user id, so the
        // bound role must be the stored role of that factory user.
        DataScopeContext context = factoryContext(userId, factoryId, resolver);
        if (userRole == null || userRole.isBlank() || !userRole.equalsIgnoreCase(context.getRoleCode()))
            throw new BusinessException(403,"无有效工厂数据身份");
        return context;
    }

    /**
     * Same policy for a typed subject the caller has already verified (AI tool admission). The subject may
     * not be the actor on this thread (e.g. which colleague could confirm a digital-crew item).
     */
    public List<Long> creatorIdsForSubject(String factoryId, AuthenticatedActor subject) {
        if (factoryId == null || factoryId.isBlank() || subject == null)
            throw new BusinessException(401,"缺少已认证数据访问身份");
        return forActor(subject, factoryId, resolver, jdbc);
    }

    /** Apply the record endpoints' inherited scope when execution already verified the typed subject. */
    public List<Long> recordCreatorIdsForSubject(String factoryId, AuthenticatedActor subject) {
        if (factoryId == null || factoryId.isBlank() || subject == null)
            throw new BusinessException(401, "缺少已认证数据访问身份");
        if (subject.hasFactoryBypass()) return null;
        if (subject.isPlatformAdmin() || !factoryId.equals(subject.factoryId()))
            throw new BusinessException(403, "无权访问其他工厂数据");
        return recordCreatorsForContext(subjectContext(subject, factoryId, resolver));
    }

    static final String SHIPMENT_OWNER_SQL = """
            SELECT CASE WHEN NULLIF(d.sales_order_id,'') IS NULL THEN c.created_by ELSE o.created_by END
            FROM sales_delivery_records d
            LEFT JOIN sales_orders o ON o.id=d.sales_order_id AND o.factory_id=d.factory_id
            LEFT JOIN customers c ON c.id=d.customer_id AND c.factory_id=d.factory_id
            WHERE d.factory_id=? AND d.id::text=?
            """;

    public void requireShipmentRecord(String factoryId, String id, AuthenticatedActor subject) {
        List<Long> creators = recordCreatorIdsForSubject(factoryId, subject);
        if (creators == null) return;
        List<Long> owners = jdbc.query(SHIPMENT_OWNER_SQL, (rs, n) -> rs.getObject(1, Long.class), factoryId, id);
        if (owners.size() != 1 || owners.get(0) == null || !creators.contains(owners.get(0)))
            throw new BusinessException(403, "该记录不在当前数据范围或不存在");
    }

    private static List<Long> forActor(AuthenticatedActor actor, String factoryId,
                                       DataScopeResolver resolver, JdbcTemplate jdbc) {
        if (actor.hasFactoryBypass()) return null;
        if (actor.isPlatformAdmin() || !factoryId.equals(actor.factoryId()))
            throw new BusinessException(403,"无权访问其他工厂数据");
        return forContext(subjectContext(actor, factoryId, resolver), factoryId, resolver, jdbc);
    }

    /** Scope of a verified typed factory subject, which need not be the actor bound to this thread. */
    private static DataScopeContext subjectContext(AuthenticatedActor subject, String factoryId,
                                                   DataScopeResolver resolver) {
        // The thread's own actor keeps the ordinary entry; a verified subject that is not the thread actor
        // (digital-crew colleague, record scope outside a request) resolves from the subject itself.
        DataScopeContext context = resolver.resolve(subject.id());
        if (context == null) context = resolver.resolveForSubject(subject);
        if (context == null || !subject.id().equals(context.getUserId()) || !factoryId.equals(context.getFactoryId()))
            throw new BusinessException(403,"无有效工厂数据身份");
        return context;
    }

    private static DataScopeContext factoryContext(Long userId, String factoryId, DataScopeResolver resolver) {
        DataScopeContext context = resolver.resolve(userId);
        if (context == null || !userId.equals(context.getUserId()) || !factoryId.equals(context.getFactoryId()))
            throw new BusinessException(403,"无有效工厂数据身份");
        return context;
    }

    private static List<Long> forContext(DataScopeContext context, String factoryId,
                                         DataScopeResolver resolver, JdbcTemplate jdbc) {
        if (context.getScope() == DataScope.ALL) return null;
        if (context.getRoleCode() == null || context.getRoleCode().isBlank())
            throw new BusinessException(503,"无法读取工厂数据范围，访问已停止");
        final Long configured;
        try {
            configured = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM factory_role_data_scopes WHERE factory_id=? AND role_code=?",
                    Long.class, factoryId, context.getRoleCode());
        } catch (RuntimeException ex) {
            throw new BusinessException(503,"无法读取工厂数据范围，访问已停止",ex);
        }
        if (configured == null) throw new BusinessException(503,"无法读取工厂数据范围，访问已停止");
        if (configured == 0) return null;
        return List.copyOf(resolver.resolveCreatedByChain(context));
    }

    private static List<Long> cache(HttpServletRequest request, String factoryId, List<Long> ids) {
        request.setAttribute(ATTRIBUTE,new Snapshot(factoryId,ids));
        return ids;
    }

    /** Existing tests/internal jobs without an HTTP request retain the original service contract. */
    public static List<Long> creators(BusinessRowScope scope, String factoryId) {
        if (scope != null) return scope.creatorIds(factoryId);
        if (RequestContextHolder.getRequestAttributes() != null)
            throw new BusinessException(503,"数据范围组件未就绪，访问已停止");
        return null;
    }

    public static List<Long> recordCreators(BusinessRowScope scope, String factoryId) {
        if (scope != null) return scope.recordCreatorIds(factoryId);
        if (RequestContextHolder.getRequestAttributes() != null)
            throw new BusinessException(503,"数据范围组件未就绪，访问已停止");
        return null;
    }

    public static void requireOwner(BusinessRowScope scope, String factoryId, Long creator) {
        List<Long> ids=creators(scope,factoryId);
        if (ids!=null && (creator==null || !ids.contains(creator)))
            throw new BusinessException(403,"该记录不在当前账号的数据范围内");
    }
}
