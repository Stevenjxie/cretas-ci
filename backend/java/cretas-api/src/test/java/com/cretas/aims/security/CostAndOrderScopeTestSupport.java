package com.cretas.aims.security;

import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.service.AIEnterpriseService;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** Explicit whole-factory fixtures for tests of unrelated behavior. */
public final class CostAndOrderScopeTestSupport {
    private CostAndOrderScopeTestSupport() {}

    public static MockHttpServletRequest factoryCostRequest(AIEnterpriseService service,
            MockHttpServletRequest request, String factoryId, long userId) {
        ReflectionTestUtils.setField(service, "businessRowScope", wholeFactoryScope());
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, factoryActor(factoryId, userId));
        return request;
    }

    public static void allowFactoryOrders(Object tool, String factoryId) {
        ToolRbacGuard rbac = mock(ToolRbacGuard.class);
        lenient().when(rbac.subjectOf(anyMap())).thenReturn(Optional.of(factoryActor(factoryId, 1L)));
        ReflectionTestUtils.setField(tool, "rbac", rbac);
        ReflectionTestUtils.setField(tool, "businessRowScope", wholeFactoryScope());
    }

    private static BusinessRowScope wholeFactoryScope() {
        BusinessRowScope scope = mock(BusinessRowScope.class);
        lenient().when(scope.creatorIds(anyString())).thenReturn(null);
        lenient().when(scope.creatorIdsForSubject(anyString(), any())).thenReturn(null);
        lenient().when(scope.recordCreatorIdsForSubject(anyString(), any())).thenReturn(null);
        return scope;
    }

    public static AuthenticatedActor factoryActor(String factoryId, long userId) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, factoryId, "production_manager");
    }
}
