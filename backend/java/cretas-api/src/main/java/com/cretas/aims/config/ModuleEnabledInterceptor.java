package com.cretas.aims.config;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Component
public class ModuleEnabledInterceptor implements HandlerInterceptor {

    private final FactoryConfigService configService;
    private final UserModuleAccessService userModuleAccessService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;

    public ModuleEnabledInterceptor(
            FactoryConfigService configService,
            UserModuleAccessService userModuleAccessService,
            UserRepository userRepository,
            ObjectMapper objectMapper) {
        this.configService = configService;
        this.userModuleAccessService = userModuleAccessService;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!(handler instanceof HandlerMethod hm)) {
            return true;
        }

        RequireModule annotation = hm.getMethodAnnotation(RequireModule.class);
        if (annotation == null) {
            annotation = hm.getBeanType().getAnnotation(RequireModule.class);
        }
        if (annotation == null) {
            return true;
        }

        String moduleCode = annotation.value();
        String path = request.getRequestURI();
        String factoryId = extractFactoryId(path);
        if (factoryId == null) {
            log.warn("@RequireModule({}) on {} but no factoryId extractable; blocking", moduleCode, path);
            sendMissingFactory(response);
            return false;
        }

        if (!configService.isModuleEnabled(factoryId, moduleCode)) {
            log.info("Module {} is disabled for factory {}; blocking {}", moduleCode, factoryId, path);
            sendModuleDisabled(response, moduleCode);
            return false;
        }

        // Numeric platform and factory ids are separate namespaces.
        var actor = com.cretas.aims.security.AuthenticatedActor.current(request).orElse(null);
        if (actor != null && actor.isPlatformAdmin()) {
            if (actor.hasFactoryBypass()) return true;
            sendPlatformDenied(response);
            return false;
        }
        User user = getCurrentUser(request);
        if (user == null) {
            sendUnauthorized(response);
            return false;
        }
        if (!factoryId.equals(user.getFactoryId())) {
            sendUserModuleDenied(response, user, moduleCode,
                    ErrorMessages.text("guard.moduleWrongFactory", "user", userLabel(user),
                            "factory", factoryId, "module", moduleCode));
            return false;
        }
        if (!canAccessAnyModule(user, factoryId, moduleCode, annotation.alsoAllowModules())
                && !allowedByNamedRole(annotation, user, moduleCode)) {
            sendUserModuleDenied(response, user, moduleCode,
                    ErrorMessages.text("guard.moduleMissingAccess", "user", userLabel(user), "module", moduleCode));
            return false;
        }
        return true;
    }

    /** {@link RequireModule#alsoAllowRoles()}: 点名的角色放行这条端点, 账号上显式 DENY 的除外。 */
    private boolean allowedByNamedRole(RequireModule annotation, User user, String moduleCode) {
        if (annotation.alsoAllowRoles().length == 0 || user.getRoleEnum() == null) {
            return false;
        }
        return java.util.Arrays.asList(annotation.alsoAllowRoles()).contains(user.getRoleEnum().name())
                && !userModuleAccessService.isExplicitlyDenied(user, moduleCode);
    }

    /** 主模块有权限就放行; 否则看 {@code alsoAllowModules} 里本厂已启用且账号有权限的模块。 */
    private boolean canAccessAnyModule(User user, String factoryId, String moduleCode, String[] alsoAllowModules) {
        if (userModuleAccessService.canAccessModule(user, moduleCode)) {
            return true;
        }
        // 管理员对主模块显式 DENY 是明确的决定, 不能被别的模块绕过去
        if (userModuleAccessService.isExplicitlyDenied(user, moduleCode)) {
            return false;
        }
        for (String alternative : alsoAllowModules) {
            if (configService.isModuleEnabled(factoryId, alternative)
                    && userModuleAccessService.canAccessModule(user, alternative)) {
                return true;
            }
        }
        return false;
    }

    private String extractFactoryId(String path) {
        if (path == null) return null;
        String[] parts = path.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("mobile".equals(parts[i]) && i + 1 < parts.length) {
                return parts[i + 1];
            }
        }
        return null;
    }

    private User getCurrentUser(HttpServletRequest request) {
        var actor = com.cretas.aims.security.AuthenticatedActor.current(request).orElse(null);
        if (actor != null && actor.isPlatformAdmin()) return null;
        Object userIdObj = actor == null ? request.getAttribute("userId") : actor.id();
        if (userIdObj == null) {
            return null;
        }
        Long userId;
        try {
            userId = Long.parseLong(String.valueOf(userIdObj));
        } catch (NumberFormatException e) {
            return null;
        }
        Optional<User> user = userRepository.findById(userId);
        return user.orElse(null);
    }

    private void sendModuleDisabled(HttpServletResponse response, String moduleCode) throws Exception {
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("application/json;charset=UTF-8");
        String messageKey = "guard.moduleDisabled";
        String hintKey = "guard.moduleDisabledHint";
        String language = rejectionLanguage(response, messageKey, hintKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 400);
        body.put("success", false);
        body.put("message", ErrorMessages.textIn(language, messageKey, "module", moduleCode));
        body.put("data", null);
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("actionHint", ErrorMessages.textIn(language, hintKey, "module", moduleCode));
        body.put("severity", "warning");
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    private void sendMissingFactory(HttpServletResponse response) throws Exception {
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("application/json;charset=UTF-8");
        String messageKey = "guard.moduleMissingFactory";
        String language = rejectionLanguage(response, messageKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 400);
        body.put("success", false);
        body.put("message", ErrorMessages.textIn(language, messageKey));
        body.put("data", null);
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("severity", "error");
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    private void sendPlatformDenied(HttpServletResponse response) throws Exception {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        objectMapper.writeValue(response.getWriter(), Map.of("success", false, "code", 403,
                "message", ErrorMessages.text("guard.modulePlatformDenied")));
    }

    private void sendUnauthorized(HttpServletResponse response) throws Exception {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        String messageKey = "guard.moduleUnauthorized";
        String hintKey = "guard.moduleUnauthorizedHint";
        String language = rejectionLanguage(response, messageKey, hintKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 401);
        body.put("success", false);
        body.put("message", ErrorMessages.textIn(language, messageKey));
        body.put("severity", "error");
        body.put("actionHint", ErrorMessages.textIn(language, hintKey));
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    private static String rejectionLanguage(HttpServletResponse response, String... keys) {
        String requested = RequestLocaleContext.currentLanguage();
        String language = ErrorMessages.rejectionLanguage(requested, keys);
        if (!requested.equals(language)) {
            response.setHeader(HttpHeaders.CONTENT_LANGUAGE, language);
        }
        return language;
    }

    private void sendUserModuleDenied(
            HttpServletResponse response,
            User user,
            String moduleCode,
            String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 403);
        body.put("success", false);
        body.put("message", message);
        body.put("severity", "error");
        body.put("actionHint", ErrorMessages.text("guard.moduleHint", "user", userLabel(user), "module", moduleCode));
        body.put("hintTarget", "账号模块权限");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("userId", user.getId());
        meta.put("username", user.getUsername());
        meta.put("factoryId", user.getFactoryId());
        meta.put("module", moduleCode);
        body.put("meta", meta);
        response.getWriter().write(objectMapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    private String userLabel(User user) {
        String username = user.getUsername() == null ? "unknown" : user.getUsername();
        return username + "(" + user.getId() + ")";
    }
}
