package com.cretas.aims.config;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.SupportedLocale;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.utils.CookieAuthHelper;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JWT认证拦截器
 * 自动从Authorization header中提取JWT token，解析userId和username并注入到request attributes中
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-11-20
 */
@Component
public class JwtAuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthInterceptor.class);

    // 平台管理员角色列表，可访问所有工厂
    private static final Set<String> PLATFORM_ADMIN_ROLES = Set.of(
            "super_admin", "platform_admin", "developer"
    );

    // 匹配URL中的factoryId的正则表达式
    private static final Pattern FACTORY_ID_PATTERN = Pattern.compile("/api/mobile/([^/]+)/");

    // 平台API路径前缀
    private static final String PLATFORM_API_PREFIX = "/api/platform";

    /**
     * 平台 AI 分析入口给所有平台角色用 (Steve 2026-11-04), 是否开通由入口自己按库里的授权判,
     * 这里只把这一条路由从「平台管理员角色」白名单里放出来。⛔ 只匹配这一条完整路径; 带斜杠结尾 / 矩阵参数的变体
     * 匹配不上, 照旧按角色白名单挡。平台令牌 ({@code platformPrincipal}) 仍是硬要求。
     */
    private static final Pattern PLATFORM_AI_ANALYSIS_ENTRY =
            Pattern.compile("/api/platform/factories/[^/;]+/ai-analysis/cost/time-range");

    // Internal API shared secret (Python→Java calls)
    private static final String INTERNAL_API_SECRET = System.getenv("INTERNAL_API_SECRET") != null
            ? System.getenv("INTERNAL_API_SECRET") : "";

    /**
     * 无工厂前缀但**必须登录**的路径。
     *
     * <p>2026-07-29 发现的洞：本拦截器的 401 检查只在
     * {@link #extractFactoryIdFromUrl} 能从 URL 里解析出 factoryId 时才跑，
     * 而那个方法把 {@code ai} / {@code upload} / {@code workflow} / {@code system} 等
     * 顶层前缀写进了排除名单（它们确实不是 factoryId）。结果这些路径既不做租户校验、
     * 也**不做登录校验**，直接落到方法末尾的 {@code return true}。
     *
     * <p>prod 实测：匿名 {@code POST /api/mobile/ai/chat} 返回真实 LLM 回复 ——
     * 等于对公网开放了一个计费到自家 DashScope 账号的模型出口，
     * 限流还会因为拿不到 userId 回落成 per-IP，换 IP 即绕过。
     *
     * <p>这里先按端点补最要命的两条；{@code /ai/health} 之类仍由
     * {@link #isPublicEndpoint} 放行。彻底的修法是把整个拦截器翻成「默认要求登录 +
     * 白名单放行」，但那要先证明白名单对启动期/激活/分享等匿名流程是完整的，
     * 单独一轮做。
     */
    private static final String[] AUTH_REQUIRED_GLOBAL_PREFIXES = {
            "/api/mobile/ai/",       // 通用 LLM 通道 (chat / chat/stream)
            "/api/mobile/upload",    // 文件上传 (唯一调用方 mobileApiClient 走 apiClient, 自带 token)
            "/api/mobile/scale-protocols", // 秤协议含工厂专属协议, 不给匿名读 (唯一调用方 scaleApiClient 自带 token)
    };

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

    @Autowired
    private com.cretas.aims.service.mobile.WebLoginSessionService webLoginSessions;

    @Autowired
    private FactoryRepository factoryRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private FactoryLocaleResolver localeResolver;

    /**
     * 工厂关停闸 (2026-09-15). factories.is_active=false 的工厂, 其已签发的 access token
     * (24h 有效) 也必须被挡, 否则关厂后 App 里已登录的人还能用一整天.
     * 与登录拒绝共用 auth.factoryClosed 和 auth.factoryClosedHint 词条.
     *
     * <p>每请求查一次库太贵, 状态按 factoryId 缓存 60s: 关厂最多 1 分钟后全员下线.
     */
    private static final Duration FACTORY_STATUS_TTL = Duration.ofSeconds(60);

    private final Cache<String, Boolean> factoryClosedCache = Caffeine.newBuilder()
            .expireAfterWrite(FACTORY_STATUS_TTL)
            .maximumSize(1_000)
            .build();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // CORS preflight: 浏览器 OPTIONS 请求不携带 Authorization，直接放行
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        // Extract token: try Authorization header first (mobile), then cookie fallback (web)
        String token = extractToken(request);

        String tokenFactoryId = null;
        String tokenRole = null;
        boolean platformPrincipal = false;
        Long userId = null;

        if (token != null) {
            try {
                // 验证token
                if (jwtUtil.validateToken(token)) {
                    // 刷新令牌只能换新访问令牌, 不能当访问令牌用
                    if (jwtUtil.isRefreshToken(token) && !isWebCredentialExchange(request.getRequestURI())) {
                        sendUnauthorizedResponse(request, response, "auth.refreshToken");
                        return false;
                    }
                    if (jwtUtil.getWebSessionHash(token) != null && !isWebCredentialExchange(request.getRequestURI())) {
                        try {
                            Object proof = request.getAttribute(WebLoginSessionFilter.VERIFIED_SESSION);
                            if (!(proof instanceof com.cretas.aims.dto.MobileDTO.LoginResponse verified)
                                    || !token.equals(verified.getToken())) {
                                webLoginSessions.assertBoundAccessToken(token);
                            }
                            request.setAttribute(WebLoginSessionFilter.VERIFIED_BOUND_ACCESS, Boolean.TRUE);
                        } catch (com.cretas.aims.exception.BusinessException denied) {
                            sendUnauthorizedResponse(request, response, "auth.sessionRevoked");
                            return false;
                        } catch (RuntimeException unavailable) {
                            response.setStatus(503);
                            String language = ErrorMessages.rejectionLanguage(
                                    earlyErrorLanguage(request), "auth.sessionUnavailable");
                            response.setHeader(HttpHeaders.CONTENT_LANGUAGE, language);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"success\":false,\"code\":503,\"message\":"
                                    + new ObjectMapper().writeValueAsString(ErrorMessages.textIn(
                                            language, "auth.sessionUnavailable")) + "}");
                            return false;
                        }
                    }
                    // 检查token是否已被撤销（登出后的黑名单检查）
                    if (tokenBlacklistService.isBlacklisted(token)) {
                        log.warn("Token已被撤销（用户已登出）");
                        sendUnauthorizedResponse(request, response, "auth.tokenRevoked");
                        return false;
                    }

                    // 提取userId
                    userId = jwtUtil.getUserIdFromToken(token);
                    if (userId != null) {
                        request.setAttribute("userId", userId);
                        log.debug("从JWT提取userId: {}", userId);
                    }

                    // 提取username
                    String username = jwtUtil.getUsernameFromToken(token);
                    if (username != null) {
                        request.setAttribute("username", username);
                        log.debug("从JWT提取username: {}", username);
                    }

                    // 提取factoryId (可选)
                    tokenFactoryId = jwtUtil.getFactoryIdFromToken(token);
                    if (tokenFactoryId != null) {
                        request.setAttribute("factoryId", tokenFactoryId);
                        log.debug("从JWT提取factoryId: {}", tokenFactoryId);
                    }

                    // 提取role (可选)
                    tokenRole = jwtUtil.getRoleFromToken(token);
                    platformPrincipal = jwtUtil.isExplicitPlatformToken(token);
                    if (tokenRole != null) {
                        request.setAttribute("role", tokenRole);
                        log.debug("从JWT提取role: {}", tokenRole);
                    }
                } else {
                    log.warn("无效的JWT token");
                }
            } catch (Exception e) {
                log.error("解析JWT token失败: {}", e.getMessage());
            }
        } else {
            log.debug("请求未包含Authorization header或有效cookie");
        }

        // 跨工厂权限验证
        String requestUri = request.getRequestURI();

        if (userId != null
                && !platformPrincipal
                && !isPublicEndpoint(requestUri)
                && !requestUri.startsWith("/api/internal/")) {
            User user = userRepository.findById(userId).orElse(null);
            if (user == null || !Boolean.TRUE.equals(user.getIsActive())
                    || (tokenFactoryId != null && !tokenFactoryId.equals(user.getFactoryId()))) {
                sendUnauthorizedResponse(request, response, "auth.accountInactive");
                return false;
            }
            // 改密 / 重置密码后, 之前签发的访问令牌 (手机端没有服务端会话行) 立即失效
            if (jwtUtil.isCredentialStale(token, user.getPasswordHash())) {
                sendUnauthorizedResponse(request, response, "auth.passwordChanged");
                return false;
            }
        }

        // 工厂关停闸: 已登录的工厂用户, 其工厂 is_active=false → 401 踢回登录页.
        // 公开端点 (登录/刷新) 不在这里挡 —— 服务层 rejectIfFactoryClosed 用同一句话拒.
        // 401 而非 403 是有意的: 前端对 401 走「refresh → 失败 → 清凭证 → 登录页」,
        // 403 只会在当前屏弹一条错, 会话仍挂着.
        if (userId != null && tokenFactoryId != null
                && !platformPrincipal
                && !isPublicEndpoint(requestUri)
                && isFactoryClosed(tokenFactoryId)) {
            log.warn("工厂已关停, 拒绝在线会话: userId={}, factoryId={}, uri={}", userId, tokenFactoryId, requestUri);
            sendUnauthorizedResponse(request, response, "auth.factoryClosed", "auth.factoryClosedHint");
            return false;
        }

        if (userId != null) {
            var actorType = platformPrincipal
                    ? com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN
                    : com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER;
            request.setAttribute(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new com.cretas.aims.security.AuthenticatedActor(actorType, userId, tokenFactoryId, tokenRole));
        }

        // Factory-view credentials retain the platform actor but are strictly read-only and
        // scoped to the one factory selected by the platform console.
        if (token != null && jwtUtil.hasPlatformFactoryViewMarker(token)
                && !jwtUtil.isPlatformFactoryViewToken(token)) {
            sendForbiddenResponse(request, response, "auth.viewClaims");
            return false;
        }
        if (token != null && jwtUtil.isPlatformFactoryViewToken(token)) {
            String target = jwtUtil.getViewFactoryIdFromToken(token);
            String pathFactory = urlFactoryId(requestUri);
            if (requestUri.startsWith(PLATFORM_API_PREFIX)) {
                sendForbiddenResponse(request, response, "auth.viewPlatform");
                return false;
            }
            if (target == null || pathFactory == null || !target.equals(pathFactory)
                    || hasConflictingFactoryQuery(request, target)) {
                sendForbiddenResponse(request, response, "auth.viewScope");
                return false;
            }
            if (!Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod().toUpperCase(Locale.ROOT))
                    || !com.cretas.aims.security.PlatformFactoryViewReadPolicy.allows(requestUri, target)) {
                sendForbiddenResponse(request, response, "auth.viewReadOnly");
                return false;
            }
            request.setAttribute("factoryId", target);
            request.setAttribute(com.cretas.aims.security.PlatformFactoryViewReadPolicy.REQUEST_ATTRIBUTE, Boolean.TRUE);
        }

        // Admin API 权限验证 — 仅允许已认证用户(平台管理员或工厂管理员)访问
        if (requestUri.startsWith("/api/admin/")) {
            if (userId == null) {
                log.warn("Admin API 未认证请求: uri={}", requestUri);
                sendUnauthorizedResponse(request, response, "auth.signIn");
                return false;
            }
            log.debug("Admin API 认证通过: userId={}, role={}, uri={}", userId, tokenRole, requestUri);
            return true;
        }

        // 平台API权限验证 - BUG-044修复: 只有平台管理员才能访问/api/platform/**
        if (requestUri.startsWith(PLATFORM_API_PREFIX)) {
            // 首先检查是否有有效的认证信息
            if (userId == null) {
                log.warn("平台API未认证请求: uri={}", requestUri);
                sendUnauthorizedResponse(request, response, "auth.signIn");
                return false;
            }

            // 检查是否有平台管理员角色
            boolean roleAdmitted = tokenRole != null && (PLATFORM_ADMIN_ROLES.contains(tokenRole.toLowerCase())
                    || isPlatformAiAnalysisEntry(request.getMethod(), requestUri));
            if (!platformPrincipal || !roleAdmitted) {
                log.warn("平台API权限不足: userId={}, role={}, uri={}",
                        userId, tokenRole, requestUri);
                sendForbiddenResponse(request, response, "auth.platformOnly");
                return false;
            }

            log.debug("平台API权限验证通过: userId={}, role={}", userId, tokenRole);
            return true;
        }

        // Internal API: validate shared secret (Python→Java calls)
        if (requestUri.startsWith("/api/internal/")) {
            String internalKey = request.getHeader("X-Internal-Key");
            // 恒定时间比较, 不用 String.equals (逐字节短路会泄露密钥前缀长度)
            if (INTERNAL_API_SECRET.isEmpty() || internalKey == null || !java.security.MessageDigest.isEqual(
                    INTERNAL_API_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    internalKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                log.warn("内部API认证失败: uri={}, key={}", requestUri,
                        internalKey != null ? "provided-but-invalid" : "missing");
                sendForbiddenResponse(request, response, "auth.internalDenied");
                return false;
            }
            log.debug("内部API认证通过: uri={}", requestUri);
            return true;
        }

        // 无工厂前缀但必须登录的路径 (见 AUTH_REQUIRED_GLOBAL_PREFIXES 注释)。
        // 放在 factoryId 校验之前 —— 这些 URI 本来就取不出 factoryId, 走不到下面那段。
        if (requiresGlobalAuth(requestUri) && !isPublicEndpoint(requestUri)) {
            if (userId == null) {
                log.warn("未认证请求 (无工厂前缀端点): uri={}", requestUri);
                sendUnauthorizedResponse(request, response, "auth.signIn");
                return false;
            }
        }

        String urlFactoryId = extractFactoryIdFromUrl(requestUri);

        if (urlFactoryId != null && !isPublicEndpoint(requestUri)
                && !admitFactory(request, response, urlFactoryId, userId, tokenFactoryId, tokenRole, platformPrincipal)) {
            return false;
        }

        // 上面判的是 URL 第一段, 保留字和公开前缀会让它跳过; 而 handler 收到的是路由匹配出的 {factoryId}。
        // /api/mobile/dashboard/F002 第一段是保留字, /api/mobile/system/shipments/1 把 system 当工厂,
        // 两者都曾匿名走到 handler。所以路由带工厂变量时, 对 handler 实际收到的值再判一次, 不看公开端点。
        String routedFactoryId = routedFactoryId(request);
        if (routedFactoryId != null
                && !admitFactory(request, response, routedFactoryId, userId, tokenFactoryId, tokenRole, platformPrincipal)) {
            return false;
        }

        // 继续处理请求
        return true;
    }

    private static boolean isPlatformAiAnalysisEntry(String method, String uri) {
        return "POST".equalsIgnoreCase(method) && PLATFORM_AI_ANALYSIS_ENTRY.matcher(uri).matches();
    }

    private boolean admitFactory(HttpServletRequest request, HttpServletResponse response, String factoryId,
                                 Long userId, String tokenFactoryId, String tokenRole, boolean platformPrincipal)
            throws IOException {
        // 首先检查是否有有效的认证信息（401 场景）
        if (userId == null || (tokenFactoryId == null && tokenRole == null)) {
            log.warn("未认证请求: userId={}, tokenFactoryId={}, factoryId={}", userId, tokenFactoryId, factoryId);
            sendUnauthorizedResponse(request, response, "auth.signIn");
            return false;
        }

        // 请求指向某个工厂，需要验证权限（403 场景）
        if (!validateFactoryAccess(factoryId, tokenFactoryId, platformPrincipal ? tokenRole : null)) {
            log.warn("跨工厂访问被拒绝: userId={}, tokenFactoryId={}, factoryId={}, role={}",
                    userId, tokenFactoryId, factoryId, tokenRole);
            sendForbiddenResponse(request, response, "auth.factoryDenied");
            return false;
        }
        return true;
    }

    /** 路由匹配出的 {factoryId}, 即 handler 实际收到的值; 路由没有这个变量时为 null。 */
    private static String routedFactoryId(HttpServletRequest request) {
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return variables instanceof Map<?, ?> map && map.get("factoryId") instanceof String factoryId ? factoryId : null;
    }

    /**
     * 平台级主体 (PLATFORM 工厂 ID 或平台管理员角色) 不受工厂关停闸约束 —— 关厂是他们操作的.
     */
    private boolean isPlatformPrincipal(String tokenFactoryId, String tokenRole) {
        return "PLATFORM".equals(tokenFactoryId)
                || (tokenRole != null && PLATFORM_ADMIN_ROLES.contains(tokenRole.toLowerCase()));
    }

    /**
     * 工厂是否已关停 (is_active=false). 只认「明确关停」: 工厂行不存在 / isActive 为 null
     * 一律视为未关停 —— 这道闸不把数据缺口翻译成关停 (那是另一类问题, 由别处报).
     * 结果按 factoryId 缓存 {@link #FACTORY_STATUS_TTL}.
     */
    boolean isFactoryClosed(String factoryId) {
        Boolean closed = factoryClosedCache.get(factoryId, id ->
                factoryRepository.findById(id)
                        .map(Factory::getIsActive)
                        .map(active -> Boolean.FALSE.equals(active))
                        .orElse(false));
        return Boolean.TRUE.equals(closed);
    }

    /**
     * 从URL中提取factoryId
     */
    private String extractFactoryIdFromUrl(String uri) {
        Matcher matcher = FACTORY_ID_PATTERN.matcher(uri);
        if (matcher.find()) {
            String factoryId = matcher.group(1);
            // 排除非factoryId的路径部分
            if (!"auth".equals(factoryId) && !"activation".equals(factoryId)
                    && !"health".equals(factoryId) && !"upload".equals(factoryId)
                    && !"voice".equals(factoryId) && !"ai".equals(factoryId)
                    && !"scale-protocols".equals(factoryId) && !"dashboard".equals(factoryId)
                    && !"workflow".equals(factoryId)   // /api/mobile/workflow/* are global endpoints (node-schemas, validate)
                    && !"admin".equals(factoryId)      // /api/mobile/admin/* are cross-factory admin endpoints (cache management etc)
                    && !"smartbi-config".equals(factoryId)  // /api/mobile/smartbi-config/* uses ?factoryId= query param (R21-F4 fix)
                    && !"system".equals(factoryId)  // Issue #836 (2026-05-17): /api/mobile/system/* is global (release-notes/status/info), not factory-scoped
                    && !"scheduled-tasks".equals(factoryId)) {  // Phase 5 Canvas-Cron (2026-05-19): /api/mobile/scheduled-tasks/* is global cron management (per-factory + NULL=global tasks both managed here)
                return factoryId;
            }
        }
        return null;
    }

    private String urlFactoryId(String uri) {
        Matcher matcher = FACTORY_ID_PATTERN.matcher(uri);
        return matcher.find() ? matcher.group(1) : null;
    }

    private boolean hasConflictingFactoryQuery(HttpServletRequest request, String target) {
        for (String name : Set.of("factoryId", "factory_id", "viewFactoryId", "view_factory_id", "tenantId", "tenant_id")) {
            String[] values = request.getParameterValues(name);
            if (values != null) {
                for (String value : values) {
                    if (!target.equals(value)) return true;
                }
            }
        }
        return false;
    }

    /**
     * 该 URI 是否属于「无工厂前缀但必须登录」的一类。
     * 包级可见, 便于 {@code JwtAuthInterceptorGlobalAuthTest} 直接断言路径判定。
     */
    boolean requiresGlobalAuth(String uri) {
        if (uri == null) {
            return false;
        }
        for (String prefix : AUTH_REQUIRED_GLOBAL_PREFIXES) {
            if (uri.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检查是否为公开端点（不需要权限验证）
     */
    boolean isPublicEndpoint(String uri) {
        return uri.equals("/api/mobile/auth/login") ||  // 登录（精确匹配）
               uri.equals("/api/mobile/auth/unified-login") ||  // 统一登录
               uri.equals("/api/mobile/auth/demo-login") ||  // 演示账号免密登录 (路演)
               uri.equals("/api/mobile/auth/register") ||  // 注册
               uri.equals("/api/mobile/auth/refresh") ||  // 刷新token
               uri.equals("/api/mobile/auth/refresh-token") ||  // 刷新token（别名）
               uri.startsWith("/api/mobile/activation/") ||  // 设备激活
               uri.equals("/api/mobile/health") ||  // 健康检查（精确匹配）
               uri.equals("/api/mobile/version/check") ||  // 版本检查（匿名 — App 启动期强制更新判定，登录前可达）
               uri.equals("/api/mobile/voice/health") ||  // 语音模块健康检查
               uri.equals("/api/mobile/ai/health") ||  // AI模块健康检查
               uri.startsWith("/api/mobile/edge/upload") ||  // IoT 边缘设备上传（无 JWT）
               uri.startsWith("/api/mobile/voice/") ||  // 语音识别接口（顶层，无工厂）
               // Issue #789 follow-up to PR #785 / #718 (2026-05-17): /link-survey-company
               // and /field-visibility/recompute have been moved to /api/internal/* which is
               // protected by X-Internal-Key header check at line 155 above. The previous
               // public-endpoint carve-outs allowed any unauthenticated client to trigger
               // schema-level recompute / re-link survey company — that gap is now closed.
               uri.startsWith("/api/public/");  // 公开溯源查询接口（SmartBI分享等）
    }

    /** These handlers authenticate their own password/refresh credential, not an old access JWT. */
    boolean isWebCredentialExchange(String uri) {
        return Set.of("/api/mobile/auth/login", "/api/mobile/auth/unified-login", "/api/mobile/auth/demo-login",
                "/api/mobile/auth/register", "/api/mobile/auth/refresh", "/api/mobile/auth/refresh-token").contains(uri);
    }

    /**
     * 验证工厂访问权限
     */
    private boolean validateFactoryAccess(String urlFactoryId, String tokenFactoryId, String tokenRole) {
        // 未登录用户不能访问工厂数据
        if (tokenFactoryId == null && tokenRole == null) {
            return false;
        }

        // 平台管理员可访问所有工厂（大小写不敏感）
        if (tokenRole != null && PLATFORM_ADMIN_ROLES.contains(tokenRole.toLowerCase())) {
            return true;
        }

        // PLATFORM工厂ID表示平台级用户
        if ("PLATFORM".equals(tokenFactoryId)) {
            return true;
        }

        // 普通用户只能访问自己工厂的数据
        return urlFactoryId.equals(tokenFactoryId);
    }

    /**
     * 发送401 Unauthorized响应 (格式与 PermissionInterceptor.sendPermissionDenied 对齐 —
     * severity + actionHint 让前端 axios interceptor ElNotification sticky 处理一致).
     */
    private void sendUnauthorizedResponse(HttpServletRequest request, HttpServletResponse response, String messageKey)
            throws IOException {
        sendUnauthorizedResponse(request, response, messageKey, "request.missingHeaderAuth.hint");
    }

    private void sendUnauthorizedResponse(HttpServletRequest request, HttpServletResponse response,
                                          String messageKey, String hintKey) throws IOException {
        String language = ErrorMessages.rejectionLanguage(earlyErrorLanguage(request), messageKey, hintKey);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.CONTENT_LANGUAGE, language);
        response.setContentType("application/json;charset=UTF-8");

        Map<String, Object> errorResponse = new java.util.LinkedHashMap<>();
        errorResponse.put("success", false);
        errorResponse.put("code", 401);
        errorResponse.put("message", ErrorMessages.textIn(language, messageKey));
        errorResponse.put("severity", "error");
        errorResponse.put("actionHint", ErrorMessages.textIn(language, hintKey));
        errorResponse.put("timestamp", java.time.LocalDateTime.now().toString());

        ObjectMapper mapper = new ObjectMapper();
        response.getWriter().write(mapper.writeValueAsString(errorResponse));
    }

    /**
     * 发送403 Forbidden响应 (格式与 PermissionInterceptor 对齐).
     * 这条路径主要用于跨工厂访问被拒 / 内部API认证失败, actionHint 相应调整.
     */
    private void sendForbiddenResponse(HttpServletRequest request, HttpServletResponse response, String messageKey)
            throws IOException {
        String hintKey = "auth.factoryDeniedHint";
        String language = ErrorMessages.rejectionLanguage(earlyErrorLanguage(request), messageKey, hintKey);
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setHeader(HttpHeaders.CONTENT_LANGUAGE, language);
        response.setContentType("application/json;charset=UTF-8");

        Map<String, Object> errorResponse = new java.util.LinkedHashMap<>();
        errorResponse.put("success", false);
        errorResponse.put("code", 403);
        errorResponse.put("message", ErrorMessages.textIn(language, messageKey));
        errorResponse.put("severity", "error");
        errorResponse.put("actionHint", ErrorMessages.textIn(language, hintKey));
        errorResponse.put("timestamp", java.time.LocalDateTime.now().toString());

        ObjectMapper mapper = new ObjectMapper();
        response.getWriter().write(mapper.writeValueAsString(errorResponse));
    }

    /** Resolve text for a rejection before the request's actor and factory have been admitted. */
    String earlyErrorLanguage(HttpServletRequest request) {
        try {
            String header = String.join(",", Collections.list(request.getHeaders(HttpHeaders.ACCEPT_LANGUAGE)));
            return localeResolver == null ? SupportedLocale.DEFAULT : localeResolver.resolve(header, null, null);
        } catch (RuntimeException unavailable) {
            return SupportedLocale.DEFAULT;
        }
    }

    /**
     * Extract JWT token from the request.
     * Priority: Authorization header (mobile) > cookie (web admin).
     */
    private String extractToken(HttpServletRequest request) {
        // 1. Try Authorization header first (mobile clients)
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            String token = authorization.substring(7).trim();
            if (!token.isEmpty()) {
                return token;
            }
        }

        // 2. Fallback: try HttpOnly cookie (web admin clients)
        return CookieAuthHelper.extractCookieValue(request, CookieAuthHelper.ACCESS_TOKEN_COOKIE);
    }
}
