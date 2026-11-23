package com.cretas.aims.config;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.security.ProcessSecretGuardInterceptor;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.mobile.WebLoginSessionService;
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
    @Autowired WebLoginSessionFilter sessionFilter;
    @Autowired WebLoginSessionService sessions;
    @Autowired JwtUtil jwt;
    @Autowired UserRepository users;
    @Autowired FactorySettingsRepository settings;
    @Autowired FactoryConfigService config;
    @Autowired FactoryLocaleResolver localeResolver;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(sessions, jwt, users, settings, config, localeResolver);
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(sessionFilter).build();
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
    void jwt401And403KeepRichResponseAndLegacyHeaders(Language language) throws Exception {
        ResultActions unauthorized = reply(get(PLATFORM), language, 401,
                "未授权，请先登录", "Unauthorized. Please sign in.", "Accesso non autorizzato. Accedi per continuare.");
        unauthorized.andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.severity").value("error"))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.actionHint").value(language.choose("会话已过期或未登录, 请重新登录",
                        "The session has expired or you are not signed in. Please sign in again.",
                        "La sessione è scaduta oppure non è stato effettuato l'accesso. Effettuare di nuovo l'accesso.")))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(header().doesNotExist(HttpHeaders.VARY));
        verifyNoInteractions(users, settings);

        reply(bearer(get(PLATFORM)), language, 403, "无权访问平台管理API，需要平台管理员权限",
                "You need platform administrator permissions to access this API.",
                "Per accedere a questa API servono le autorizzazioni di amministratore della piattaforma.")
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"));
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
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @ParameterizedTest
    @EnumSource(Language.class)
    void downstreamGuardsUseTheResolvedLocale(Language language) throws Exception {
        reply(bearer(get(FACTORY + "/role")), language, 403, "当前角色无权访问此接口，需要: dispatcher",
                "Your current role cannot access this endpoint. Required roles: dispatcher",
                "Il tuo ruolo attuale non può accedere a questo endpoint. Ruoli richiesti: dispatcher")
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
    void genericPermissionDenialKeepsMetadataAndChineseLabels(Language language) throws Exception {
        reply(bearer(get(FACTORY + "/multi-permission")), language, 403,
                "您的角色 [操作员] 缺少 生产管理 或 仓储管理 模块的 [读取 / 写入] 权限 (需任一)",
                "Your role [operator] lacks [read / write] permissions for modules production or warehouse (any one required).",
                "Al tuo ruolo [operator] mancano le autorizzazioni [lettura / scrittura] per i moduli production o warehouse (richieste: una qualsiasi).")
                .andExpect(jsonPath("$.actionHint").value(language.choose(
                        "请联系工厂管理员在 Canvas → 模块权限 矩阵为角色 [操作员] 开通 生产管理 或 仓储管理 的 [读取 / 写入] 权限 (任一即可), 或切换到有权限的账号重试",
                        "Ask a factory administrator to grant [read / write] permissions for production or warehouse to role [operator] in Canvas → Module Permissions (any one is enough), or try an authorized account.",
                        "Chiedi a un amministratore della fabbrica di concedere le autorizzazioni [lettura / scrittura] per production o warehouse al ruolo [operator] in Canvas → Autorizzazioni dei moduli (ne basta una), oppure riprova con un account autorizzato.")))
                .andExpect(jsonPath("$.meta.role").value("operator"))
                .andExpect(jsonPath("$.meta.requireAll").value(false))
                .andExpect(jsonPath("$.meta.requiredPermissions[1].module").value("warehouse"))
                .andExpect(jsonPath("$.meta.requiredPermissions[1].action").value("write"));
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
        mvc.perform(get(PLATFORM).header(HttpHeaders.ACCEPT_LANGUAGE, "it-IT"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("未授权，请先登录"));
        mvc.perform(webSession().header(HttpHeaders.ACCEPT_LANGUAGE, "it-IT"))
                .andExpect(status().isServiceUnavailable())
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
                .andExpect(jsonPath("$.message").value("当前角色无权访问此接口，需要: dispatcher"))
                .andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, "zh-CN"))
                .andExpect(header().string(HttpHeaders.VARY, HttpHeaders.ACCEPT_LANGUAGE));
        assertThat(output.getOut()).containsPattern("(?m)^.*WARN.*Unable to resolve request language preferences.*zh-CN");
    }

    private ResultActions reply(MockHttpServletRequestBuilder request, Language language, int code,
                                String zh, String en, String it) throws Exception {
        if (language.tag != null) request.header(HttpHeaders.ACCEPT_LANGUAGE, language.tag);
        return mvc.perform(request)
                .andExpect(status().is(code))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(language.choose(zh, en, it)));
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
        @GetMapping({PLATFORM, FACTORY})
        String read() { return "ok"; }

        @PostMapping(FACTORY)
        String write() { return "ok"; }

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
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({WebMvcConfig.class, JwtAuthInterceptor.class, WebLoginSessionFilter.class,
            RequestLocaleInterceptor.class, PermissionInterceptor.class,
            RequireRoleInterceptor.class, ModuleEnabledInterceptor.class, DemoReadOnlyInterceptor.class,
            GlobalExceptionHandler.class, Probe.class})
    static class Mvc implements WebMvcConfigurer {
        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/api/locale-probe-unmapped").addResourceLocations("classpath:/static/");
        }

        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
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
        @Bean FactoryConfigService config() { return mock(FactoryConfigService.class); }
        @Bean UserModuleAccessService modules() { return mock(UserModuleAccessService.class); }
        @Bean PermissionService permissions() { return mock(PermissionService.class); }
        @Bean PlatformDataAccessLogInterceptor audit() {
            var audit = mock(PlatformDataAccessLogInterceptor.class);
            when(audit.preHandle(any(), any(), any())).thenReturn(true);
            return audit;
        }
        @Bean DataScopeRouteInterceptor dataScope() { return mock(DataScopeRouteInterceptor.class); }
        @Bean ProcessSecretGuardInterceptor processSecret() { return mock(ProcessSecretGuardInterceptor.class); }
    }
}
