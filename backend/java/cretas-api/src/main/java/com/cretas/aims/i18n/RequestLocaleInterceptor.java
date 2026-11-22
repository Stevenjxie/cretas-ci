package com.cretas.aims.i18n;

import com.cretas.aims.security.AuthenticatedActor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Collections;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class RequestLocaleInterceptor implements AsyncHandlerInterceptor {
    private static final String LANGUAGE_ATTRIBUTE = RequestLocaleInterceptor.class.getName() + ".language";
    private static final String SCOPE_ATTRIBUTE = RequestLocaleInterceptor.class.getName() + ".scope";
    private final FactoryLocaleResolver resolver;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String language = (String) request.getAttribute(LANGUAGE_ATTRIBUTE);
        if (language == null) {
            var actor = AuthenticatedActor.current(request).orElse(null);
            String header = String.join(",", Collections.list(request.getHeaders(HttpHeaders.ACCEPT_LANGUAGE)));
            language = resolver.resolve(header, actor, verifiedFactoryId(request, actor));
            request.setAttribute(LANGUAGE_ATTRIBUTE, language);
            response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT_LANGUAGE);
        }
        response.setHeader(HttpHeaders.CONTENT_LANGUAGE, language);
        request.setAttribute(SCOPE_ATTRIBUTE, RequestLocaleContext.bind(language));
        return true;
    }

    private String verifiedFactoryId(HttpServletRequest request, AuthenticatedActor actor) {
        if (actor == null) return null;
        if (!actor.isPlatformAdmin()) return actor.factoryId();
        // JWT has already admitted the route (including scoped platform-view credentials).
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return variables instanceof Map<?, ?> map && map.get("factoryId") instanceof String factoryId
                ? factoryId : null;
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        closeScope(request);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        closeScope(request);
    }

    private void closeScope(HttpServletRequest request) {
        if (request.getAttribute(SCOPE_ATTRIBUTE) instanceof RequestLocaleContext.Scope scope) {
            scope.close();
            request.removeAttribute(SCOPE_ATTRIBUTE);
        }
    }
}
