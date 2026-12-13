package com.cretas.aims.config.datasource;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PlatformFactoryViewReadPolicy;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Scope for the SmartBI database only. */
public final class SmartBIPostgresTenantScope {
    private static final String INTERNAL = "__internal__";
    public static final String PLATFORM = "__platform__";
    private static final Set<String> RESERVED = Set.of(INTERNAL, PLATFORM, "platform");
    private static final ThreadLocal<String> OVERRIDE = new ThreadLocal<>();

    private SmartBIPostgresTenantScope() {}

    static String current() {
        String override = OVERRIDE.get();
        if (override != null) return override;

        var actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor == null) return INTERNAL;
        if (!actor.isPlatformAdmin()) return realFactory(actor.factoryId()) ? actor.factoryId() : INTERNAL;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            var request = attrs.getRequest();
            if (Boolean.TRUE.equals(request.getAttribute(PlatformFactoryViewReadPolicy.REQUEST_ATTRIBUTE))) {
                Object target = request.getAttribute("factoryId");
                return target instanceof String factory && realFactory(factory) ? factory : INTERNAL;
            }
            if (actor.hasFactoryBypass()
                    && request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> vars
                    && vars.get("factoryId") instanceof String factory && realFactory(factory)) {
                return factory;
            }
            return actor.hasFactoryBypass() ? PLATFORM : INTERNAL;
        }
        // A platform actor captured without the request could be a factory-view
        // actor. Only a captured DB scope carries the verified view target.
        return INTERNAL;
    }

    private static boolean realFactory(String id) {
        return id != null && !id.isBlank() && !RESERVED.contains(id.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /** Run one server-side job for a factory selected from trusted work items. */
    public static <T> T forScheduledFactory(String factory, Supplier<T> work) {
        if (!realFactory(factory)) throw new IllegalArgumentException("A SmartBI factory is required");
        return withScope(factory, work);
    }

    /** Capture the already authorized scope before submitting work to an executor. */
    public static <T> Supplier<T> capture(Supplier<T> work) {
        String scope = current();
        return () -> withScope(scope, work);
    }

    public static Runnable captureRunnable(Runnable work) {
        return capture(() -> {
            work.run();
            return null;
        })::get;
    }

    private static <T> T withScope(String scope, Supplier<T> work) {
        String previous = OVERRIDE.get();
        OVERRIDE.set(scope);
        try {
            return work.get();
        } finally {
            if (previous == null) OVERRIDE.remove();
            else OVERRIDE.set(previous);
        }
    }
}
