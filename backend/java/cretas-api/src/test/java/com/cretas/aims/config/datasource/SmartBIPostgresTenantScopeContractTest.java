package com.cretas.aims.config.datasource;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PlatformFactoryViewReadPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SmartBIPostgresTenantScopeContractTest {
    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void unboundAndReservedFactoryIdsHaveNoBusinessScope() {
        assertEquals("__internal__", SmartBIPostgresTenantScope.current());
        request(AuthenticatedActorType.FACTORY_USER, "__platform__", "factory_super_admin");
        assertEquals("__internal__", SmartBIPostgresTenantScope.current());
    }

    @Test
    void platformFactoryViewCapturesOnlyItsAuthorizedFactoryOnWorkers() {
        var request = request(AuthenticatedActorType.PLATFORM_ADMIN, "PLATFORM", "super_admin");
        request.setAttribute(PlatformFactoryViewReadPolicy.REQUEST_ATTRIBUTE, true);
        request.setAttribute("factoryId", "F_A");
        var work = SmartBIPostgresTenantScope.capture(SmartBIPostgresTenantScope::current);
        assertEquals("F_A", CompletableFuture.supplyAsync(work).join());
        RequestContextHolder.resetRequestAttributes();
        assertEquals("__internal__", SmartBIPostgresTenantScope.current());
    }

    @Test
    void verifiedPlatformScopeBindsANamedFactoryWhenPresent() {
        var request = request(AuthenticatedActorType.PLATFORM_ADMIN, "PLATFORM", "platform_admin");
        assertEquals("__platform__", SmartBIPostgresTenantScope.current());
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("factoryId", "F_B"));
        assertEquals("F_B", SmartBIPostgresTenantScope.current());
    }

    @Test
    void scheduledWorkBindsFactoryAndRestoresScopeAfterFailure() {
        assertEquals("F_A", SmartBIPostgresTenantScope.forScheduledFactory("F_A", SmartBIPostgresTenantScope::current));
        assertThrows(IllegalStateException.class, () -> SmartBIPostgresTenantScope.forScheduledFactory("F_A", () -> {
            assertEquals("F_A", SmartBIPostgresTenantScope.current());
            throw new IllegalStateException("job failed");
        }));
        assertEquals("__internal__", SmartBIPostgresTenantScope.current());
    }

    private MockHttpServletRequest request(AuthenticatedActorType type, String factory, String role) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(type, 4L, factory, role));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }
}
