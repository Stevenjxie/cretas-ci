package com.cretas.aims.config;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.controller.MobileController;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.mapper.UserMapper;
import com.cretas.aims.repository.EquipmentAlertRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.repository.SessionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WhitelistRepository;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.ProcessSecretGuardInterceptor;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.TempTokenService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.MobileServiceImpl;
import com.cretas.aims.service.mobile.MobileDeviceService;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.service.mobile.impl.MobileAuthServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.utils.CookieAuthHelper;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(InterceptorErrorLocaleMvcContractTest.Mvc.class)
@TestPropertySource(properties = {"cretas.demo.enabled=true", "cretas.demo.factory-ids=F006"})
@ExtendWith(OutputCaptureExtension.class)
class InterceptorErrorLocaleMvcContractTest {
    private static final String PLATFORM = "/api/platform/locale-probe";
    private static final String FACTORY = "/api/mobile/F006/locale-probe";
    private static final String COOKIE_TOKEN = "fixture-session";

    @Autowired WebApplicationContext context;
    @Autowired AmbiguousRequestPathFilter pathFilter;
    @Autowired WebLoginSessionFilter sessionFilter;
    @Autowired WebLoginSessionService sessions;
    @Autowired JwtUtil jwt;
    @Autowired UserRepository users;
    @Autowired FactoryRepository factories;
    @Autowired FactorySettingsRepository settings;
    @Autowired FactoryConfigService config;
    @Autowired FactoryLocaleResolver localeResolver;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(sessions, jwt, users, settings, config, localeResolver);
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(pathFilter, sessionFilter).build();
        var user = new User();
        user.setId(7L);
        user.setIsActive(true);
        user.setUsername("fixture");
        user.setRoleCode("operator");
        user.setFactoryId("F006");
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(7L, "F006")).thenReturn(Optional.of(user));
        when(jwt.validateToken("fixture-access")).thenReturn(true);
        when(jwt.getUserIdFromToken("fixture-access")).thenReturn(7L);
        when(jwt.getFactoryIdFromToken("fixture-access")).thenReturn("F006");
        when(jwt.getRoleFromToken("fixture-access")).thenReturn("operator");
        when(jwt.validateToken("fixture-bound")).thenReturn(true);
        when(jwt.getWebSessionHash("fixture-bound")).thenReturn("fixture-hash");
        when(config.isModuleEnabled("F006", "production_plan")).thenReturn(true);
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void anonymousCurrentUserReturnsLocalizedUnauthorized(Language language) throws Exception {
        expectSignIn(get("/api/mobile/auth/me"), language);
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void anonymousValidateReturnsLocalizedUnauthorized(Language language) throws Exception {
        expectSignIn(get("/api/mobile/auth/validate"), language);
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void anonymousChangePasswordReturnsLocalizedUnauthorized(Language language) throws Exception {
        expectSignIn(post("/api/mobile/auth/change-password")
                .param("oldPassword", "fixture-old")
                .param("newPassword", "fixture-new"), language);
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void emptyAuthorizationReturnsLocalizedUnauthorized(Language language) throws Exception {
        expectSignIn(get("/api/mobile/auth/me").header(HttpHeaders.AUTHORIZATION, ""), language)
                .andExpect(result -> assertThat(result.getRequest().getHeader(HttpHeaders.AUTHORIZATION)).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void validBearerReturnsCurrentUser(Language language) throws Exception {
        when(jwt.getUserIdFromTokenAsString("fixture-access")).thenReturn("7");
        mvc.perform(withLanguage(bearer(get("/api/mobile/auth/me")), language))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.username").value("fixture"));
    }

    private ResultActions expectSignIn(MockHttpServletRequestBuilder request, Language language) throws Exception {
        return reply(request, language, 401,
                "未授权，请先登录", "Unauthorized. Please sign in.", "Accesso non autorizzato. Accedi per continuare.")
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void jwt401And403KeepRichResponseAndUseTheBodyLanguage(Language language) throws Exception {
        ResultActions unauthorized = reply(get(PLATFORM), language, 401,
                "未授权，请先登录", "Unauthorized. Please sign in.", "Accesso non autorizzato. Accedi per continuare.");
        unauthorized.andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.severity").value("error"))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.actionHint").value(language.choose("会话已过期或未登录, 请重新登录",
                        "The session has expired or you are not signed in. Please sign in again.",
                        "La sessione è scaduta oppure non è stato effettuato l'accesso. Effettuare di nuovo l'accesso.")))
                // B276 supersedes the former fixed zh-CN JWT header. Vary stays as before.
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()))
                .andExpect(header().doesNotExist(HttpHeaders.VARY));
        verifyNoInteractions(users, settings);

        reply(bearer(get(PLATFORM)), language, 403, "无权访问平台管理API，需要平台管理员权限",
                "You need platform administrator permissions to access this API.",
                "Per accedere a questa API servono le autorizzazioni di amministratore della piattaforma.")
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));

        reply(bearer(get("/api/mobile/F007/locale-probe")), language, 403,
                "无权访问该工厂数据", "You do not have permission to access this factory's data.",
                "Non hai l'autorizzazione per accedere ai dati di questa fabbrica.")
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void webSessionFilter401KeepsExactJsonAndClearsCookie(Language language) throws Exception {
        when(sessions.resolve(COOKIE_TOKEN)).thenThrow(new BusinessException(401, "fixture internal details"));
        reply(webSession(), language, 401, "登录已失效，请重新登录", "Your session has expired. Please sign in again.",
                "La sessione è scaduta. Accedi di nuovo.")
                .andExpect(content().string(smallBody(401, language.choose("登录已失效，请重新登录",
                        "Your session has expired. Please sign in again.", "La sessione è scaduta. Accedi di nuovo."))))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_LANGUAGE));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void bothSession503PathsKeepExactJsonAndCookies(Language language) throws Exception {
        when(sessions.resolve(COOKIE_TOKEN)).thenThrow(new DataAccessResourceFailureException("fixture outage"));
        doThrow(new DataAccessResourceFailureException("fixture outage"))
                .when(sessions).assertBoundAccessToken("fixture-bound");
        String zh = "登录状态暂时无法核验，请稍后重试";
        String en = "Your session cannot be verified right now. Please try again later.";
        String it = "Al momento non è possibile verificare la sessione. Riprova più tardi.";
        String body = smallBody(503, language.choose(zh, en, it));
        reply(webSession(), language, 503, zh, en, it)
                .andExpect(content().string(body))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_LANGUAGE))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
        reply(get(PLATFORM).header(HttpHeaders.AUTHORIZATION, "Bearer fixture-bound"), language, 503, zh, en, it)
                .andExpect(content().string(body))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void moduleSignInHintFollowsTheResponseLanguage(Language language) throws Exception {
        // JWT admits the token, then the module guard can no longer reload the account.
        var admittedUser = users.findById(7L);
        when(users.findById(7L)).thenReturn(admittedUser).thenReturn(Optional.empty());
        mvc.perform(withLanguage(bearer(get(FACTORY + "/module")), language))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.severity").value("error"))
                .andExpect(jsonPath("$.actionHint").value(language.choose("请重新登录后再访问该模块",
                        "Sign in again to access this module.", "Accedi di nuovo per usare questo modulo.")))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void moduleWithoutFactoryReturnsLocalized400(Language language) throws Exception {
        reply(get("/api/mobile"), language, 400, "请求路径缺少 factoryId，无法校验模块状态",
                "The request path is missing factoryId, so the module status cannot be checked.",
                "Nel percorso manca factoryId, quindi non è possibile verificare lo stato del modulo.")
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.severity").value("error"))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.actionHint").doesNotHaveJsonPath())
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void disabledModuleReturnsLocalized400AndHint(Language language) throws Exception {
        when(config.isModuleEnabled("F006", "production_plan")).thenReturn(false);
        reply(bearer(get(FACTORY + "/module")), language, 400, "模块 production_plan 未启用",
                "Module production_plan is disabled.", "Il modulo production_plan non è abilitato.")
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.severity").value("warning"))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.actionHint").value(language.choose("请先在 Canvas 配置中启用 production_plan 模块",
                        "Enable the production_plan module in Canvas first.",
                        "Abilita prima il modulo production_plan in Canvas.")))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void pathFilterReturnsLocalized400BeforeMvc(Language language) throws Exception {
        reply(get(FACTORY + ";fixture=1"), language, 400, "请求路径不规范",
                "The request path is invalid.", "Il percorso della richiesta non è valido.")
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(result -> assertThat(result.getHandler()).isNull());
        verifyNoInteractions(users, settings);
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void closedFactoryLoginAndSessionUseTheSameMessageAndHint(Language language) throws Exception {
        Factory closed = new Factory();
        closed.setId("F008");
        closed.setIsActive(false);
        User user = new User();
        user.setId(8L);
        user.setUsername("closed-user");
        user.setPasswordHash("fixture-hash");
        user.setIsActive(true);
        user.setFactoryId("F008");
        user.setFactory(closed);
        when(users.findByFactoryIdAndUsername("F008", "closed-user")).thenReturn(Optional.of(user));
        when(users.findById(8L)).thenReturn(Optional.of(user));
        when(factories.findById("F008")).thenReturn(Optional.of(closed));
        when(jwt.validateToken("closed-access")).thenReturn(true);
        when(jwt.getUserIdFromToken("closed-access")).thenReturn(8L);
        when(jwt.getFactoryIdFromToken("closed-access")).thenReturn("F008");
        when(jwt.getRoleFromToken("closed-access")).thenReturn("operator");

        String zh = "当前服务已关闭";
        String en = "This service has been shut down.";
        String it = "Il servizio è stato disattivato.";
        String hint = language.choose("该工厂服务已停用, 如有疑问请联系平台管理员",
                "Service for this factory has been disabled. Contact a platform administrator if you have questions.",
                "Il servizio per questa fabbrica è stato disattivato. Per chiarimenti, contatta un amministratore della piattaforma.");
        reply(post("/api/mobile/auth/unified-login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"closed-user\",\"password\":\"fixture-password\",\"factoryId\":\"F008\"}"),
                language, 403, zh, en, it)
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.actionHint").value(hint))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
        reply(get("/api/mobile/F008/locale-probe").header(HttpHeaders.AUTHORIZATION, "Bearer closed-access"),
                language, 401, zh, en, it)
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.actionHint").value(hint))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void downstreamGuardsUseTheResolvedLocale(Language language) throws Exception {
        reply(bearer(get(FACTORY + "/role")), language, 403, "当前角色无权访问此接口，需要: 生产调度员",
                "Your current role cannot access this endpoint. Required roles: Production scheduler",
                "Il tuo ruolo attuale non può accedere a questo endpoint. Ruoli richiesti: Addetto alla pianificazione della produzione")
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
        reply(bearer(get(FACTORY + "/module")), language, 403,
                "账号 fixture(7) 缺少模块 production_plan 的访问权限。请联系管理员开通后重试。",
                "Account fixture(7) cannot access module production_plan. Ask an administrator to grant access and try again.",
                "L'account fixture(7) non può accedere al modulo production_plan. Chiedi a un amministratore di abilitare l'accesso e riprova.")
                .andExpect(jsonPath("$.hintTarget").value("账号模块权限"))
                .andExpect(jsonPath("$.meta.module").value("production_plan"));
        reply(bearer(get(FACTORY + "/permission")), language, 403,
                "您没有报工核对修正权限，请联系管理员配置后再试",
                "You cannot correct production reports. Ask an administrator to grant permission and try again.",
                "Non hai l'autorizzazione per correggere i rapporti di produzione. Chiedi a un amministratore di concederla e riprova.")
                .andExpect(jsonPath("$.meta.action").value("read"));
        reply(bearer(post(FACTORY)), language, 403, "演示模式为只读，欢迎浏览全部数据 🙂",
                "Demo mode is read-only. Feel free to browse all data 🙂",
                "La modalità demo è di sola lettura. Puoi consultare tutti i dati 🙂")
                .andExpect(jsonPath("$.severity").value("info"));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void inspectionDenialUsesRoleLabels(Language language) throws Exception {
        reply(bearer(get(FACTORY + "/inspection")), language, 403,
                "当前角色无权访问此接口，需要: 质检员 / 质量主管 / 工厂总管理员",
                "Your current role cannot access this endpoint. Required roles: Quality inspector / Quality lead / Lead factory administrator",
                "Il tuo ruolo attuale non può accedere a questo endpoint. Ruoli richiesti: Addetto al controllo qualità / Responsabile qualità / Amministratore principale dello stabilimento")
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void genericPermissionDenialKeepsMetadataAndChineseLabels(Language language) throws Exception {
        reply(bearer(get(FACTORY + "/multi-permission")), language, 403,
                "您的角色 [操作员] 缺少 生产管理 或 仓储管理 模块的 [读取 / 写入] 权限 (需任一)",
                "Your role [operator] lacks [read / write] permissions for modules production or warehouse (any one required).",
                "Al tuo ruolo [operator] mancano le autorizzazioni [lettura / scrittura] per i moduli production o warehouse (richieste: una qualsiasi).")
                .andExpect(jsonPath("$.actionHint").value(language.choose(
                        "请联系工厂管理员为角色 [操作员] 开通 生产管理 或 仓储管理 的 [读取 / 写入] 权限 (任一即可), 或切换到有权限的账号重试",
                        "Ask a factory administrator to grant [read / write] permissions for production or warehouse to role [operator] (any one is enough), or try an authorized account.",
                        "Chiedi a un amministratore della fabbrica di concedere le autorizzazioni [lettura / scrittura] per production o warehouse al ruolo [operator] (ne basta una), oppure riprova con un account autorizzato.")))
                .andExpect(jsonPath("$.meta.role").value("operator"))
                .andExpect(jsonPath("$.meta.requireAll").value(false))
                .andExpect(jsonPath("$.meta.requiredPermissions[1].module").value("warehouse"))
                .andExpect(jsonPath("$.meta.requiredPermissions[1].action").value("write"));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void financeReportDenialDisplaysLocalizedPricePermission(Language language) throws Exception {
        String label = language.choose("查看价格", "view prices", "visualizzazione dei prezzi");
        var request = bearer(get("/api/mobile/F006/reports/finance"))
                .header(HttpHeaders.ACCEPT_LANGUAGE, language.responseLanguage());
        mvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString(label)))
                .andExpect(jsonPath("$.actionHint").value(containsString(label)))
                .andExpect(jsonPath("$.meta.requiredPermissions[2].action").value("price:view"));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void pricePermissionUsesAReadableLabelButKeepsThePermissionCode(Language language) throws Exception {
        String label = language.choose("查看价格", "view prices", "visualizzazione dei prezzi");
        mvc.perform(bearer(get(FACTORY + "/price-permission")).header(HttpHeaders.ACCEPT_LANGUAGE, language.responseLanguage()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString(label)))
                .andExpect(jsonPath("$.actionHint", org.hamcrest.Matchers.containsString(label)))
                .andExpect(jsonPath("$.meta.action").value("price:view"));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void unmappedApiUrlRunsSpringResourceHandler(Language language) throws Exception {
        reply(get("/api/locale-probe-unmapped"), language, 404, "请求的资源不存在",
                "The requested resource does not exist", "La risorsa richiesta non esiste")
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language.responseLanguage()));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void noHandlerUsesTheRequestHeaderWithoutChangingThe404Contract(Language language) throws Exception {
        reply(get("/api/without-handler/locale-probe"), language, 404, "请求的接口不存在",
                "The requested endpoint does not exist", "L'endpoint richiesto non esiste")
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(header().doesNotExist(HttpHeaders.CONTENT_LANGUAGE))
                .andExpect(header().doesNotExist(HttpHeaders.VARY))
                .andExpect(result -> {
                    assertThat(result.getHandler()).isNull();
                    assertThat(result.getResolvedException()).isInstanceOf(NoHandlerFoundException.class);
                });
        verifyNoInteractions(users, settings);
    }

    @Test
    void multipleHeaderLinesUseExistingQualityWeights() throws Exception {
        mvc.perform(get(PLATFORM).header(HttpHeaders.ACCEPT_LANGUAGE, "en-US;q=0.3", "it-IT;q=0.8"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Accesso non autorizzato. Accedi per continuare."));
    }

    @Test
    void failingEarlyLanguageResolverKeepsOriginal401And503() throws Exception {
        doThrow(new IllegalStateException("locale fixture failure")).when(localeResolver)
                .resolve("it-IT", null, null);
        when(sessions.resolve(COOKIE_TOKEN)).thenThrow(new DataAccessResourceFailureException("fixture outage"));
        doThrow(new DataAccessResourceFailureException("fixture outage"))
                .when(sessions).assertBoundAccessToken("fixture-bound");
        mvc.perform(get(PLATFORM).header(HttpHeaders.ACCEPT_LANGUAGE, "it-IT"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(jsonPath("$.message").value("未授权，请先登录"));
        mvc.perform(webSession().header(HttpHeaders.ACCEPT_LANGUAGE, "it-IT"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(smallBody(503, "登录状态暂时无法核验，请稍后重试")));
        mvc.perform(get(PLATFORM).header(HttpHeaders.ACCEPT_LANGUAGE, "it-IT")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer fixture-bound"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(content().string(smallBody(503, "登录状态暂时无法核验，请稍后重试")));
    }

    @Test
    void personalAndFactoryPreferencesRemainAvailableAfterAuthentication() throws Exception {
        var personal = new User();
        personal.setPreferredLanguage("it-IT");
        when(users.findByIdAndFactoryId(7L, "F006")).thenReturn(Optional.of(personal));
        mvc.perform(bearer(get(FACTORY + "/role"))).andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "it-IT"));

        when(users.findByIdAndFactoryId(7L, "F006")).thenReturn(Optional.empty());
        FactorySettings factory = new FactorySettings();
        factory.setLanguage("en-US");
        when(settings.findByFactoryId("F006")).thenReturn(Optional.of(factory));
        mvc.perform(bearer(get(FACTORY + "/role"))).andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "en-US"));
    }

    @ParameterizedTest
    @EnumSource(PreferenceStore.class)
    void unavailablePreferenceStoreStillReturnsRoleDenial(PreferenceStore store, CapturedOutput output)
            throws Exception {
        mvc.perform(bearer(get(FACTORY + "/role"))).andExpect(status().isForbidden());
        var outage = new DataAccessResourceFailureException("fixture preference outage");
        if (store == PreferenceStore.USER) {
            when(users.findByIdAndFactoryId(7L, "F006")).thenThrow(outage);
        } else {
            when(settings.findByFactoryId("F006")).thenThrow(outage);
        }

        mvc.perform(bearer(get(FACTORY + "/role")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("当前角色无权访问此接口，需要: 生产调度员"))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(header().string(HttpHeaders.VARY, HttpHeaders.ACCEPT_LANGUAGE));
        assertThat(output.getOut()).containsPattern("(?m)^.*WARN.*Unable to resolve request language preferences.*zh-CN");
    }

    private ResultActions reply(MockHttpServletRequestBuilder request, Language language, int code,
                                String zh, String en, String it) throws Exception {
        return mvc.perform(withLanguage(request, language))
                .andExpect(status().is(code))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(language.choose(zh, en, it)));
    }

    private static MockHttpServletRequestBuilder withLanguage(MockHttpServletRequestBuilder request, Language language) {
        if (language.tag != null) request.header(HttpHeaders.ACCEPT_LANGUAGE, language.tag);
        return request;
    }

    private static MockHttpServletRequestBuilder webSession() {
        return get(PLATFORM).header("X-Client-Type", "web")
                .cookie(new Cookie(CookieAuthHelper.WEB_SESSION_COOKIE, COOKIE_TOKEN));
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer fixture-access");
    }

    private static String smallBody(int code, String message) throws Exception {
        return "{\"success\":false,\"code\":" + code + ",\"message\":"
                + new ObjectMapper().writeValueAsString(message) + "}";
    }

    enum PreferenceStore { USER, FACTORY }

    enum Language {
        ZH("zh-CN"), EN("en-US"), IT("it-IT"), DEFAULT(null);

        final String tag;

        Language(String tag) { this.tag = tag; }

        String choose(String zh, String en, String it) {
            return switch (this) {
                case ZH, DEFAULT -> zh;
                case EN -> en;
                case IT -> it;
            };
        }

        String responseLanguage() { return tag == null ? "zh-CN" : tag; }
    }

    @RestController
    static class Probe {
        @GetMapping({PLATFORM, FACTORY, "/api/mobile/F007/locale-probe", "/api/mobile/F008/locale-probe"})
        String read() { return "ok"; }

        @RequireModule("production_plan")
        @GetMapping("/api/mobile")
        String missingFactory() { return "ok"; }

        @PostMapping(FACTORY)
        String write() { return "ok"; }

        @RequireRole({"quality_inspector", "quality_manager", "factory_super_admin"})
        @GetMapping(FACTORY + "/inspection")
        String inspection() { return "ok"; }

        @RequireRole("dispatcher")
        @GetMapping(FACTORY + "/role")
        String role() { return "ok"; }

        @RequireModule("production_plan")
        @GetMapping(FACTORY + "/module")
        String module() { return "ok"; }

        @RequirePermission(value = "production_plan:read", message = "您没有报工核对修正权限，请联系管理员配置后再试")
        @GetMapping(FACTORY + "/permission")
        String permission() { return "ok"; }

        @RequirePermission(value = {"production:read", "warehouse:write"}, requireAll = false)
        @GetMapping(FACTORY + "/multi-permission")
        String multiPermission() { return "ok"; }

        @RequirePermission("procurement:price:view")
        @GetMapping(FACTORY + "/price-permission")
        String pricePermission() { return "ok"; }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({WebMvcConfig.class, JwtAuthInterceptor.class, WebLoginSessionFilter.class,
            RequestLocaleInterceptor.class, PermissionInterceptor.class,
            RequireRoleInterceptor.class, ModuleEnabledInterceptor.class, DemoReadOnlyInterceptor.class,
            GlobalExceptionHandler.class, AmbiguousRequestPathFilter.class, MobileController.class, Probe.class})
    static class Mvc implements WebMvcConfigurer {
        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/api/locale-probe-unmapped").addResourceLocations("classpath:/static/");
        }

        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean ReportController reportController() {
            return new ReportController(mock(ReportService.class), null, null, null, null);
        }
        @Bean JwtUtil jwt() { return mock(JwtUtil.class); }
        @Bean CookieAuthHelper cookies() { return new CookieAuthHelper(); }
        @Bean TokenBlacklistService blacklist() { return mock(TokenBlacklistService.class); }
        @Bean UserRepository users() { return mock(UserRepository.class); }
        @Bean FactoryRepository factories() { return mock(FactoryRepository.class); }
        @Bean FactorySettingsRepository settings() { return mock(FactorySettingsRepository.class); }
        @Bean FactoryLocaleResolver factoryLocaleResolver(UserRepository users, FactorySettingsRepository settings) {
            return spy(new FactoryLocaleResolver(users, settings));
        }
        @Bean WebLoginSessionService sessions() { return mock(WebLoginSessionService.class); }
        @Bean EquipmentAlertRepository alerts() { return mock(EquipmentAlertRepository.class); }
        @Bean ProcessSecretAccessService secretAccess() { return mock(ProcessSecretAccessService.class); }
        @Bean MobileServiceImpl mobileService(UserRepository users, JwtUtil jwt, TokenBlacklistService blacklist,
                                               PermissionService permissions) {
            var encoder = mock(PasswordEncoder.class);
            when(encoder.matches("fixture-password", "fixture-hash")).thenReturn(true);
            var devices = mock(MobileDeviceService.class);
            var auth = new MobileAuthServiceImpl(users, mock(SessionRepository.class),
                    mock(PlatformAdminRepository.class), mock(WhitelistRepository.class), encoder, jwt,
                    new UserMapper(), mock(TempTokenService.class), blacklist, devices, permissions);
            return new MobileServiceImpl(auth, devices, null, null);
        }
        @Bean FactoryConfigService config() { return mock(FactoryConfigService.class); }
        @Bean UserModuleAccessService modules() { return mock(UserModuleAccessService.class); }
        @Bean PermissionService permissions() { return mock(PermissionService.class); }
        @Bean PlatformDataAccessLogInterceptor audit() {
            var audit = mock(PlatformDataAccessLogInterceptor.class);
            when(audit.preHandle(any(), any(), any())).thenReturn(true);
            return audit;
        }
        @Bean DataScopeRouteInterceptor dataScope() {
            var interceptor = mock(DataScopeRouteInterceptor.class);
            when(interceptor.preHandle(any(), any(), any())).thenReturn(true);
            return interceptor;
        }
        @Bean ProcessSecretGuardInterceptor processSecret() {
            var interceptor = mock(ProcessSecretGuardInterceptor.class);
            when(interceptor.preHandle(any(), any(), any())).thenReturn(true);
            return interceptor;
        }
    }
}
