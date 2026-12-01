package com.cretas.aims.security;

import com.cretas.aims.i18n.LocaleMvcTestConfiguration;
import com.cretas.aims.ai.tool.impl.user.UserCreateTool;
import com.cretas.aims.ai.tool.impl.user.UserRoleAssignTool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.audit.PlatformDataAccessLogWriter;
import com.cretas.aims.config.DemoReadOnlyInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.config.WebMvcConfig;
import com.cretas.aims.controller.AiValueSummaryController;
import com.cretas.aims.controller.MobileController;
import com.cretas.aims.controller.ScheduledTaskController;
import com.cretas.aims.controller.UserController;
import com.cretas.aims.controller.WhitelistController;
import com.cretas.aims.controller.share.ShareLinkController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.exception.AuthorizationException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.UserMapper;
import com.cretas.aims.repository.EquipmentAlertRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductProcessWorkflowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.cron.ScheduledTaskRepository;
import com.cretas.aims.repository.cron.ScheduledTaskRunLogRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.WhitelistRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomVersionRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.aivalue.AiValueSummaryService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.UserServiceImpl;
import com.cretas.aims.service.impl.WhitelistServiceImpl;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.cron.DynamicSchedulerService;
import com.cretas.aims.service.share.ShareLinkService;
import com.cretas.aims.utils.CookieAuthHelper;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.utils.FactoryAccessValidator;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「平台管理员不应该在工厂下面」, through real Tomcat and the real interceptor chain over a raw
 * socket. Repositories and collaborating services are stubbed; user create and update run the
 * real {@link UserServiceImpl} and {@link UserMapper}.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = PlatformRoleBoundaryEmbeddedTomcatContractTest.Harness.class,
        properties = {
                "cretas.jwt.secret=embedded-tomcat-test-secret-0123456789-0123456789-0123456789",
                "cretas.auth.phone-registration-enabled=true",
                "spring.main.banner-mode=off",
                // @AutoConfigureMockMvc imports SecurityAutoConfiguration. Production excludes it in every profile
                // (application.properties), but CI runs -Dspring.profiles.active=test, whose exclude list only names
                // Redis; Boot's default CSRF chain then rejects MockMvc writes with an empty 403 before the app's
                // interceptors run. Pin the production list so the denials asserted below are the application's own.
                "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration,"
                        + "org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration"
        })
@DisplayName("A platform role cannot sit under a factory")
@AutoConfigureMockMvc
class PlatformRoleBoundaryEmbeddedTomcatContractTest {

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class
    })
    @Import({
            WebMvcConfig.class,
            LocaleMvcTestConfiguration.class,
            JwtAuthInterceptor.class,
            DemoReadOnlyInterceptor.class,
            PermissionInterceptor.class,
            RequireRoleInterceptor.class,
            ModuleEnabledInterceptor.class,
            DataScopeRouteInterceptor.class,
            ProcessSecretGuardInterceptor.class,
            PlatformDataAccessLogInterceptor.class,
            GlobalExceptionHandler.class,
            JwtUtil.class,
            CookieAuthHelper.class,
            FactoryAccessValidator.class,
            UserMapper.class,
            UserServiceImpl.class,
            UserController.class,
            WhitelistController.class,
            WhitelistServiceImpl.class,
            MobileController.class,
            ScheduledTaskController.class,
            ShareLinkController.class,
            AiValueSummaryController.class
    })
    static class Harness {
    }

    @MockBean private TokenBlacklistService tokenBlacklistService;
    @MockBean private WebLoginSessionService webLoginSessionService;
    @MockBean private FactoryRepository factoryRepository;
    @MockBean private UserRepository userRepository;
    @MockBean private WhitelistRepository whitelistRepository;
    @MockBean private PermissionService permissionService;
    @MockBean private FactoryConfigService factoryConfigService;
    @MockBean private UserModuleAccessService userModuleAccessService;
    @MockBean private DataScopeResolver dataScopeResolver;
    @MockBean private JdbcTemplate jdbcTemplate;
    @MockBean private ProcessSecretAccessService processSecretAccessService;
    @MockBean private BomRecipeRepository bomRecipeRepository;
    @MockBean private BomRecipeItemRepository bomRecipeItemRepository;
    @MockBean private ProductProcessWorkflowRepository productProcessWorkflowRepository;
    @MockBean private BomVersionRepository bomVersionRepository;
    @MockBean private ProductionBatchRepository productionBatchRepository;
    @MockBean private ProductionPlanRepository productionPlanRepository;
    @MockBean private FactoryMaterialRequisitionRepository factoryMaterialRequisitionRepository;
    @MockBean private PlatformDataAccessLogWriter platformDataAccessLogWriter;
    @MockBean private EquipmentAlertRepository equipmentAlertRepository;
    @MockBean private PurchaseOrderRepository purchaseOrderRepository;
    @MockBean private MobileService mobileService;
    @MockBean private PasswordEncoder passwordEncoder;
    @MockBean private ExcelUtil excelUtil;
    @MockBean private DynamicSchedulerService dynamicSchedulerService;
    @MockBean private ScheduledTaskRepository scheduledTaskRepository;
    @MockBean private ScheduledTaskRunLogRepository scheduledTaskRunLogRepository;
    @MockBean private ShareLinkService shareLinkService;
    @MockBean private AiValueSummaryService aiValueSummaryService;

    @Autowired private JwtUtil jwtUtil;
    @Autowired private MockMvc mvc;
    @Autowired private FactoryAccessValidator factoryAccessValidator;
    @Autowired private UserServiceImpl userService;
    @Autowired private ServletWebServerApplicationContext serverContext;
    @LocalServerPort private int port;

    private static final long ACTOR = 7001L;
    private static final long FACTORY_ADMIN = 7002L;
    private static final long TARGET = 9001L;
    private static final long LEGACY = 9002L;
    private static final String RESET = "/api/mobile/auth/reset-password?username=victim&newPassword=Abc12345&factoryId=";

    private String hrAdmin;
    private String factoryAdmin;
    private String factoryHoldingPlatformRole;
    private String realPlatform;

    private record Reply(int status, String body) {
    }

    private static User user(long id, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId("F001");
        user.setUsername("user" + id);
        user.setRoleCode(role);
        user.setPosition(role);
        user.setIsActive(true);
        return user;
    }

    @BeforeEach
    void identities() {
        when(userRepository.findById(ACTOR)).thenReturn(Optional.of(user(ACTOR, "hr_admin")));
        when(userRepository.findById(FACTORY_ADMIN)).thenReturn(Optional.of(user(FACTORY_ADMIN, "factory_super_admin")));
        when(userRepository.findByIdAndFactoryId(ACTOR, "F001")).thenReturn(Optional.of(user(ACTOR, "hr_admin")));
        when(userRepository.findByIdAndFactoryId(FACTORY_ADMIN, "F001"))
                .thenReturn(Optional.of(user(FACTORY_ADMIN, "factory_super_admin")));
        when(userRepository.findAuthorizationState(ACTOR, "F001"))
                .thenReturn(Optional.of(new UserAuthorizationState("hr_admin", true)));
        when(userRepository.findAuthorizationState(FACTORY_ADMIN, "F001"))
                .thenReturn(Optional.of(new UserAuthorizationState("factory_super_admin", true)));
        when(userRepository.findById(TARGET)).thenReturn(Optional.of(user(TARGET, "operator")));
        when(userRepository.findById(LEGACY)).thenReturn(Optional.of(user(LEGACY, "platform_admin")));
        when(userRepository.save(any(User.class))).thenAnswer(call -> {
            User saved = call.getArgument(0);
            if (saved.getId() == null) saved.setId(9100L);
            return saved;
        });
        when(passwordEncoder.encode(anyString())).thenReturn("encoded");
        when(permissionService.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        when(permissionService.hasAllPermissions(any(), any(String[].class))).thenReturn(true);
        when(permissionService.hasFreshPermission(any(User.class), anyString())).thenReturn(true);
        when(factoryConfigService.isModuleEnabled(anyString(), anyString())).thenReturn(true);
        when(userModuleAccessService.canAccessModule(any(), anyString())).thenReturn(true);
        when(dataScopeResolver.resolve(ACTOR)).thenReturn(
                DataScopeContext.builder().factoryId("F001").scope(DataScope.ALL).build());
        when(dataScopeResolver.resolve(FACTORY_ADMIN)).thenReturn(
                DataScopeContext.builder().factoryId("F001").scope(DataScope.ALL).build());
        hrAdmin = jwtUtil.generateToken(ACTOR, "F001", "hr", "hr_admin");
        factoryAdmin = jwtUtil.generateToken(FACTORY_ADMIN, "F001", "boss", "factory_super_admin");
        factoryHoldingPlatformRole = jwtUtil.generateToken(ACTOR, "F001", "legacy", "platform_admin");
        realPlatform = jwtUtil.generatePlatformToken(1L, "platform_probe", "super_admin");
    }

    private Reply send(String verb, String target, String token, String json) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(10_000);
            byte[] body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
            StringBuilder request = new StringBuilder(verb).append(' ').append(target)
                    .append(" HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n");
            if (token != null) request.append("Authorization: Bearer ").append(token).append("\r\n");
            if (json != null) {
                request.append("Content-Type: application/json\r\nContent-Length: ").append(body.length).append("\r\n");
            }
            request.append("\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(all);
            String text = all.toString(StandardCharsets.UTF_8);
            assertThat(text.length()).as("INSTRUMENT DEAD: no reply for %s", target).isGreaterThan(12);
            return new Reply(Integer.parseInt(text.substring(9, 12)), text.substring(Math.max(0, text.indexOf("\r\n\r\n"))));
        }
    }

    /** Written only by {@code PlatformRoleBoundary.refuseOnFactoryUser}. */
    private static final String PLATFORM_ROLE_REFUSED = "平台角色不能分配给工厂账号";

    /**
     * A 403 together with text only the guarding application check writes. A bare status would also be satisfied by
     * a framework refusal with an empty body (Boot's default CSRF chain, SEC-TEST-CSRF403-1202), so it would not
     * show which check refused the request.
     */
    private static void refused(Reply reply, String marker) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(403);
        assertThat(reply.body()).as("the guarding application check must be the one that refused").contains(marker);
    }

    private int calls(Object mock, String method) {
        return (int) Mockito.mockingDetails(mock).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals(method))
                .count();
    }

    private boolean received(Object mock, String value) {
        return Mockito.mockingDetails(mock).getInvocations().stream()
                .anyMatch(invocation -> Arrays.asList(invocation.getArguments()).contains(value));
    }

    @Test
    void accountCreationHonorsTheFactoryRoleCeiling() throws Exception {
        String base = "{\"username\":\"role_fixture\",\"password\":\"Example!Pass9\",";
        mvc.perform(post("/api/mobile/F001/users").header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(base + "\"roleCode\":\"factory_super_admin\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        mvc.perform(post("/api/mobile/F001/users").header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(base + "\"roleCode\":null,\"position\":\"factory_super_admin\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(userRepository, "save")).isZero();
        for (String admin : new String[]{factoryAdmin, realPlatform}) {
            mvc.perform(post("/api/mobile/F001/users").header("Authorization", "Bearer " + admin)
                            .contentType(MediaType.APPLICATION_JSON).content(base + "\"roleCode\":\"factory_super_admin\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.roleCode").value("factory_super_admin"));
        }
        mvc.perform(post("/api/mobile/F001/users").header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(base + "\"roleCode\":\"operator\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roleCode").value("operator"));
        assertThat(calls(userRepository, "save")).isEqualTo(3);
    }

    @Test
    void bothRoleChangeMethodsHonorTheFactoryRoleCeiling() throws Exception {
        String path = "/api/mobile/F001/users/" + TARGET;
        mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"roleCode\":\"factory_super_admin\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        mvc.perform(put(path + "/role").param("newRole", "factory_super_admin")
                        .header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(userRepository, "save")).isZero();

        mvc.perform(put(path).header("Authorization", "Bearer " + factoryAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"roleCode\":\"factory_super_admin\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roleCode").value("factory_super_admin"));
        userRepository.findById(TARGET).orElseThrow().setRoleCode("viewer");
        mvc.perform(put(path + "/role").param("newRole", "factory_super_admin")
                        .header("Authorization", "Bearer " + factoryAdmin))
                .andExpect(status().isOk());
        assertThat(userRepository.findById(TARGET).orElseThrow().getRoleCode()).isEqualTo("factory_super_admin");

        when(userRepository.findById(TARGET)).thenReturn(Optional.of(user(TARGET, "operator")));
        mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"roleCode\":\"viewer\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roleCode").value("viewer"));
        mvc.perform(put(path + "/role").param("newRole", "operator")
                        .header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isOk());
        assertThat(userRepository.findById(TARGET).orElseThrow().getRoleCode()).isEqualTo("operator");
        assertThat(calls(userRepository, "save")).isEqualTo(4);
    }

    @Test
    void higherRankedAccountRejectsEveryManagementWrite() throws Exception {
        String path = "/api/mobile/F001/users/" + TARGET;
        var target = user(TARGET, "factory_super_admin");
        when(userRepository.findById(TARGET)).thenReturn(Optional.of(target));
        for (var request : java.util.List.of(
                put(path + "/role").param("newRole", "viewer"),
                put(path).contentType(MediaType.APPLICATION_JSON).content("{\"roleCode\":\"viewer\"}"),
                put(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"factory_super_admin\",\"fullName\":\"测试员工\"}"),
                put(path).contentType(MediaType.APPLICATION_JSON).content("{\"isActive\":false}"),
                post(path + "/deactivate"),
                delete(path))) {
            mvc.perform(request.header("Authorization", "Bearer " + hrAdmin))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value("FACTORY_USER_MANAGEMENT_FORBIDDEN"));
        }
        assertThat(target.getRoleCode()).isEqualTo("factory_super_admin");
        assertThat(target.getIsActive()).isTrue();
        assertThat(calls(userRepository, "save")).isZero();
        assertThat(calls(userRepository, "deactivateIfEligible")).isZero();
        assertThat(calls(userRepository, "delete")).isZero();

        mvc.perform(put(path).header("Authorization", "Bearer " + factoryAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"授权编辑\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.roleCode").value("factory_super_admin"));
        mvc.perform(put(path + "/role").header("Authorization", "Bearer " + realPlatform).param("newRole", "viewer"))
                .andExpect(status().isOk());
        assertThat(target.getRoleCode()).isEqualTo("viewer");
        when(userRepository.deactivateIfEligible(org.mockito.ArgumentMatchers.eq("F001"),
                org.mockito.ArgumentMatchers.eq(TARGET), any())).thenReturn(1);
        mvc.perform(post(path + "/deactivate").header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isOk());
        mvc.perform(delete(path).header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isOk());
        assertThat(calls(userRepository, "save")).isEqualTo(2);
        assertThat(calls(userRepository, "deactivateIfEligible")).isEqualTo(1);
        assertThat(calls(userRepository, "delete")).isEqualTo(1);
    }

    @Test
    void editingUnchangedRoleAndAssigningAnotherRoleHaveDistinctChecks() throws Exception {
        String path = "/api/mobile/F001/users/" + TARGET;
        var target = user(TARGET, "operator");
        when(userRepository.findById(TARGET)).thenReturn(Optional.of(target));
        for (String role : java.util.List.of("permission_admin", "finance_manager", "production_manager")) {
            mvc.perform(put(path + "/role").param("newRole", role).header("Authorization", "Bearer " + hrAdmin))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        }
        for (var entry : Map.of(ACTOR, hrAdmin, FACTORY_ADMIN, factoryAdmin).entrySet()) {
            String self = "/api/mobile/F001/users/" + entry.getKey();
            String errorCode = entry.getKey() == ACTOR
                    ? "FACTORY_USER_MANAGEMENT_FORBIDDEN" : "SELF_ROLE_CHANGE_FORBIDDEN";
            mvc.perform(put(self + "/role").param("newRole", "viewer").header("Authorization", "Bearer " + entry.getValue()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value(errorCode));
            mvc.perform(put(self).header("Authorization", "Bearer " + entry.getValue())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"roleCode\":\"viewer\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.errorCode").value(errorCode));
        }
        assertThat(calls(userRepository, "save")).isZero();

        for (String body : java.util.List.of("{\"roleCode\":\"operator\",\"fullName\":\"授权编辑\"}",
                "{\"fullName\":\"保留角色\"}")) {
            mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.roleCode").value("operator"));
        }
        assertThat(target.getRoleCode()).isEqualTo("operator");
        assertThat(calls(userRepository, "save")).isEqualTo(2);
    }

    @Test
    void hrCannotEditOrDeactivateASameRankedPermissionAdmin() throws Exception {
        String path = "/api/mobile/F001/users/" + TARGET;
        var peer = user(TARGET, "permission_admin");
        when(userRepository.findById(TARGET)).thenReturn(Optional.of(peer));
        when(userRepository.findByIdAndFactoryId(TARGET, "F001")).thenReturn(Optional.of(peer));
        String identityUpdate = "{\"username\":\"peer_renamed\",\"phone\":\"13800000006\"}";
        mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(identityUpdate))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_USER_MANAGEMENT_FORBIDDEN"));
        mvc.perform(post(path + "/deactivate").header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_USER_MANAGEMENT_FORBIDDEN"));
        assertThat(calls(userRepository, "save")).isZero();
        assertThat(calls(userRepository, "deactivateIfEligible")).isZero();
        assertThat(peer.getUsername()).isEqualTo("user" + TARGET);
        assertThat(peer.getPhone()).isNull();
        assertThat(peer.getIsActive()).isTrue();

        for (String admin : java.util.List.of(factoryAdmin, realPlatform)) {
            mvc.perform(put(path).header("Authorization", "Bearer " + admin)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"授权编辑\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.roleCode").value("permission_admin"));
        }
        assertThat(calls(userRepository, "save")).isEqualTo(2);
    }

    @Test
    void hrCanStillSaveOwnProfileUsingTheSelfServiceEndpoint() throws Exception {
        mvc.perform(put("/api/mobile/F001/users/me/profile").header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"fullName\":\"本人资料\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fullName").value("本人资料"));

        var saved = org.mockito.ArgumentCaptor.forClass(User.class);
        Mockito.verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getId()).isEqualTo(ACTOR);
        assertThat(saved.getValue().getFullName()).isEqualTo("本人资料");
        assertThat(saved.getValue().getRoleCode()).isEqualTo("hr_admin");
    }

    @Test
    void csvInvitationAuthorizationRunsBeforeAnyRowSave() throws Exception {
        when(whitelistRepository.save(any(Whitelist.class))).thenAnswer(call -> call.getArgument(0));
        String path = "/api/mobile/F001/whitelist/import";
        String ordinary = "phone,name,department,position\n13800000000,员工,车间,operator";
        String mixed = ordinary + "\n13800000001,员工,管理,factory_super_admin";
        mvc.perform(post(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.TEXT_PLAIN).content(mixed))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(whitelistRepository, "save")).isZero();
        mvc.perform(post(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.TEXT_PLAIN).content(ordinary))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));
        mvc.perform(post(path).header("Authorization", "Bearer " + factoryAdmin)
                        .contentType(MediaType.TEXT_PLAIN).content(mixed))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(2));
        assertThat(calls(whitelistRepository, "save")).isEqualTo(3);
    }

    @Test
    void spreadsheetRoleDenialPrecedesAllWrites() throws Exception {
        var ordinary = new com.cretas.aims.dto.user.UserExportDTO();
        ordinary.setUsername("sheet_worker");
        ordinary.setRoleDisplayName("操作员");
        var admin = new com.cretas.aims.dto.user.UserExportDTO();
        admin.setUsername("sheet_admin");
        admin.setRoleDisplayName("工厂总监");
        when(excelUtil.importFromExcel(any(java.io.InputStream.class),
                org.mockito.ArgumentMatchers.eq(com.cretas.aims.dto.user.UserExportDTO.class)))
                .thenReturn(java.util.List.of(ordinary, admin), java.util.List.of(ordinary, admin), java.util.List.of(ordinary));
        var file = new MockMultipartFile("file", "users.xlsx", "application/octet-stream", new byte[]{0});
        mvc.perform(multipart("/api/mobile/F001/users/import").file(file).header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(userRepository, "save")).isZero();
        mvc.perform(multipart("/api/mobile/F001/users/import").file(file).header("Authorization", "Bearer " + factoryAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(2));
        mvc.perform(multipart("/api/mobile/F001/users/import").file(file).header("Authorization", "Bearer " + hrAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successCount").value(1));
        var saved = org.mockito.ArgumentCaptor.forClass(User.class);
        Mockito.verify(userRepository, Mockito.times(3)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(User::getRoleCode)
                .containsExactly("operator", "factory_super_admin", "operator");
    }

    @Test
    void phoneInvitationRoleIsAuthorizedBeforeItCanBeUsedForRegistration() throws Exception {
        when(mobileService.getUserFromToken(anyString())).thenReturn(
                com.cretas.aims.dto.user.UserDTO.builder().id(ACTOR).build());
        when(whitelistRepository.save(any(Whitelist.class))).thenAnswer(call -> call.getArgument(0));
        String uri = "/api/mobile/F001/whitelist/batch";
        String body = "{\"entries\":[{\"phoneNumber\":\"13800000000\"}],\"role\":\"%s\"}";
        mvc.perform(post(uri).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted("factory_super_admin")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(whitelistRepository, "save")).isZero();
        mvc.perform(post(uri).header("Authorization", "Bearer " + factoryAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted("factory_super_admin")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));
        mvc.perform(post(uri).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted("operator")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1));
        var saved = org.mockito.ArgumentCaptor.forClass(Whitelist.class);
        Mockito.verify(whitelistRepository, Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(invitation -> invitation.getInvitedRoleCode().name())
                .containsExactly("factory_super_admin", "operator");
    }

    @Test
    void changingAnInvitationRoleUsesTheSameCeiling() throws Exception {
        var invitation = Whitelist.builder().id(5).factoryId("F001").phoneNumber("13800000000").build();
        when(whitelistRepository.findById(5)).thenReturn(Optional.of(invitation));
        when(whitelistRepository.save(any(Whitelist.class))).thenAnswer(call -> call.getArgument(0));
        String path = "/api/mobile/F001/whitelist/5";
        mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"factory_super_admin\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN"));
        assertThat(calls(whitelistRepository, "save")).isZero();
        mvc.perform(put(path).header("Authorization", "Bearer " + factoryAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"factory_super_admin\"}"))
                .andExpect(status().isOk());
        assertThat(invitation.getInvitedRoleCode().name()).isEqualTo("factory_super_admin");
        mvc.perform(put(path).header("Authorization", "Bearer " + hrAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"operator\"}"))
                .andExpect(status().isOk());
        assertThat(invitation.getInvitedRoleCode().name()).isEqualTo("operator");
    }

    @Test
    void aiToolsReportTheServiceDenialAndSupportAuthorizedRoleWrites() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var create = new UserCreateTool();
        var assign = new UserRoleAssignTool();
        for (var tool : java.util.List.of(create, assign)) {
            ReflectionTestUtils.setField(tool, "userService", userService);
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        }
        record Scenario(String caller, String target, boolean denied) {}
        for (var scenario : java.util.List.of(
                new Scenario("hr_admin", "factory_super_admin", true),
                new Scenario("factory_super_admin", "factory_super_admin", false),
                new Scenario("hr_admin", "operator", false))) {
            when(userRepository.findById(TARGET)).thenReturn(Optional.of(user(TARGET, "operator")));
            long actorId = scenario.caller().equals("factory_super_admin") ? FACTORY_ADMIN : ACTOR;
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, actorId, "F001", scenario.caller());
            Map<String, Object> context = Map.of("factoryId", "F001", "userId", actorId);
            String createArguments = mapper.writeValueAsString(Map.of(
                    "username", "tool_fixture", "fullName", "测试员工", "role", scenario.target()));
            String assignArguments = mapper.writeValueAsString(
                    Map.of("userId", Long.toString(TARGET), "role", scenario.target()));
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                var createCall = ToolCall.of("create", "user_create", createArguments);
                var assignCall = ToolCall.of("assign", "user_role_assign", assignArguments);
                var createResult = mapper.readTree(create.execute(createCall, context));
                var assignResult = mapper.readTree(assign.execute(assignCall, context));
                for (var result : java.util.List.of(createResult, assignResult)) {
                    assertThat(result.path("success").asBoolean()).isEqualTo(!scenario.denied());
                    if (scenario.denied()) assertThat(result.path("errorCode").asInt()).isEqualTo(403);
                }
                if (scenario.denied()) assertThat(calls(userRepository, "save")).isZero();
            }
        }
        assertThat(calls(userRepository, "save")).isEqualTo(4);
    }

    @Test
    void provisioningKeepsItsFixedRoleSet() {
        var factory = new Factory();
        factory.setId("NEW");
        when(factoryRepository.findById("NEW")).thenReturn(Optional.of(factory));
        assertThat(userService.provisionDefaultUsers("NEW"))
                .extracting(user -> user.getRoleCode().name())
                .containsExactly("factory_super_admin", "workshop_supervisor", "operator");
        assertThat(calls(userRepository, "save")).isEqualTo(3);
    }

    @Test
    @DisplayName("factory HR cannot create a user holding a platform role, by roleCode or by position")
    void createCannotGrant() throws IOException {
        assertThat(serverContext.getWebServer())
                .as("INSTRUMENT DEAD: not the real servlet container").isInstanceOf(TomcatWebServer.class);
        String base = "{\"username\":\"new_user\",\"fullName\":\"n\",\"password\":\"Abc12345\",\"phone\":\"13800000000\",";

        refused(send("POST", "/api/mobile/F001/users", hrAdmin, base + "\"roleCode\":\"platform_admin\"}"),
                PLATFORM_ROLE_REFUSED);
        refused(send("POST", "/api/mobile/F001/users", hrAdmin, base + "\"roleCode\":null,\"position\":\"super_admin\"}"),
                PLATFORM_ROLE_REFUSED);
        assertThat(calls(userRepository, "save")).as("nothing may be stored").isZero();

        assertThat(send("POST", "/api/mobile/F001/users", hrAdmin, base + "\"roleCode\":\"operator\"}").status())
                .as("positive control: an ordinary factory role is created").isEqualTo(200);
        assertThat(calls(userRepository, "save")).isEqualTo(1);
    }

    @Test
    @DisplayName("factory HR cannot assign platform roles or edit a legacy platform-role holder")
    void updateCannotGrant() throws IOException {
        refused(send("PUT", "/api/mobile/F001/users/" + TARGET, hrAdmin, "{\"roleCode\":\"platform_admin\"}"),
                PLATFORM_ROLE_REFUSED);
        refused(send("PUT", "/api/mobile/F001/users/" + TARGET, hrAdmin, "{\"position\":\"super_admin\"}"),
                PLATFORM_ROLE_REFUSED);
        refused(send("PUT", "/api/mobile/F001/users/" + TARGET + "/role?newRole=platform_admin", hrAdmin, null),
                PLATFORM_ROLE_REFUSED);
        assertThat(calls(userRepository, "save")).as("nothing may be stored").isZero();

        assertThat(send("PUT", "/api/mobile/F001/users/" + TARGET + "/role?newRole=operator", hrAdmin, null).status())
                .as("positive control: an ordinary role change works").isEqualTo(200);
        refused(send("PUT", "/api/mobile/F001/users/" + LEGACY, hrAdmin,
                "{\"phone\":\"13800000001\",\"roleCode\":\"platform_admin\"}"), "FACTORY_USER_MANAGEMENT_FORBIDDEN");
        assertThat(send("PUT", "/api/mobile/F001/users/" + LEGACY, factoryAdmin,
                "{\"phone\":\"13800000001\",\"roleCode\":\"platform_admin\"}").status())
                .as("an authorized factory administrator can keep the existing role").isEqualTo(200);
    }

    @Test
    @DisplayName("Unicode case aliases cannot become platform roles through either factory create field")
    void unicodeCaseAliasesCannotBeGranted() throws IOException {
        String base = "{\"username\":\"new_user\",\"fullName\":\"n\",\"password\":\"Abc12345\",\"phone\":\"13800000000\",";
        for (String role : new String[]{"platform_adm\u0131n", "\u017Fuper_admin", "\u017Fystem_admin", "operat\u0131on_admin", "aud\u0131tor"}) {
            assertThat(send("POST", "/api/mobile/F001/users", hrAdmin, base + "\"roleCode\":\"" + role + "\"}").status())
                    .as("roleCode alias %s must be refused by enum binding or the boundary", role).isIn(400, 403);
            refused(send("POST", "/api/mobile/F001/users", hrAdmin, base + "\"roleCode\":null,\"position\":\"" + role + "\"}"),
                    PLATFORM_ROLE_REFUSED);
        }
        assertThat(calls(userRepository, "save")).isZero();
    }

    @Test
    @DisplayName("a legacy factory token with a Unicode platform alias cannot pass a platform role check")
    void legacyUnicodeRoleCannotGainPlatformAuthority() throws IOException {
        for (String role : new String[]{"platform_adm\u0131n", "\u017Fuper_admin", "factory_\u017Fuper_admin", "permi\u017Fsion_admin"}) {
            String token = jwtUtil.generateToken(ACTOR, "F001", "legacy", role);
            assertThat(send("POST", "/api/mobile/F001/share-links", token, "{}").body())
                    .as("case-insensitive alias %s must remain an untrusted factory role", role)
                    .contains("当前角色无权访问此接口");
        }
        assertThat(send("POST", "/api/mobile/F001/share-links", factoryAdmin, "{}").body())
                .as("positive control: ordinary factory admin still passes the role check")
                .doesNotContain("当前角色无权访问此接口");
    }

    @Test
    @DisplayName("reset-password: identity decides, not the role string")
    void resetPasswordFollowsIdentity() throws IOException {
        // a factory token holding platform_admin is neither a platform identity nor a factory admin role
        refused(send("POST", RESET + "F002", factoryHoldingPlatformRole, null), "无权重置密码，需要管理员权限");
        refused(send("POST", RESET + "F001", factoryHoldingPlatformRole, null), "无权重置密码，需要管理员权限");
        refused(send("POST", RESET + "F002", factoryAdmin, null), "无权重置其他工厂的用户密码");
        Reply anonymous = send("POST", RESET + "F002", null, null);
        assertThat(anonymous.status()).as(anonymous.body()).isIn(401, 403);
        assertThat(anonymous.body()).as("the application's own refusal, not an empty framework 403")
                .contains("\"success\":false");
        assertThat(calls(mobileService, "resetPassword")).as("no password may change").isZero();

        assertThat(send("POST", RESET + "F001", factoryAdmin, null).status())
                .as("a factory admin resets their own factory").isEqualTo(200);
        assertThat(calls(mobileService, "resetPassword")).isEqualTo(1);
        assertThat(send("POST", RESET + "F001", hrAdmin, null).status()).isEqualTo(200);
        assertThat(calls(mobileService, "resetPassword")).isEqualTo(2);
        assertThat(send("POST", RESET + "F002", realPlatform, null).status())
                .as("a real platform token still can").isEqualTo(200);
        assertThat(calls(mobileService, "resetPassword")).isEqualTo(3);
    }

    @Test
    @DisplayName("an existing account holding the role keeps working in its factory and gains nothing outside it")
    void holdingTheRoleGivesNoPlatformAuthority() throws IOException {
        assertThat(send("GET", "/api/mobile/F001/ai/value-summary", factoryHoldingPlatformRole, null).status())
                .as("its token is still accepted in its own factory").isEqualTo(200);
        assertThat(send("GET", "/api/mobile/F002/ai/value-summary", factoryHoldingPlatformRole, null).status()).isEqualTo(403);

        String share = "/api/mobile/F001/share-links";
        assertThat(send("POST", share, factoryHoldingPlatformRole, "{}").body())
                .as("@RequireRole gives a role-named factory token nothing").contains("当前角色无权访问此接口");
        assertThat(send("POST", share, factoryAdmin, "{}").body())
                .as("positive control: a listed factory role passes the role check").doesNotContain("当前角色无权访问此接口");

        send("GET", "/api/mobile/scheduled-tasks?factoryId=F002&enabled=true", factoryHoldingPlatformRole, null);
        assertThat(received(scheduledTaskRepository, "F002")).as("it stays on its own factory's tasks").isFalse();
        send("GET", "/api/mobile/scheduled-tasks?factoryId=F002&enabled=true", realPlatform, null);
        assertThat(received(scheduledTaskRepository, "F002")).as("positive control: a real platform token reads it").isTrue();
    }

    @Test
    @DisplayName("a spreadsheet import cannot carry a platform role in the position column")
    void importCannotGrant() {
        com.cretas.aims.dto.user.UserExportDTO row = new com.cretas.aims.dto.user.UserExportDTO();
        row.setUsername("imported");
        row.setPosition("super_admin");
        assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                userService, "convertFromExportDTO", row, "F001", "operator"))
                .hasMessageContaining("平台角色不能分配给工厂账号");
        row.setPosition("班组长");
        assertThatCode(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                userService, "convertFromExportDTO", row, "F001", "operator"))
                .as("positive control: an ordinary job title imports").doesNotThrowAnyException();
    }

    @Test
    @DisplayName("FactoryAccessValidator: a role on the users row grants nothing, a platform identity does")
    void accessValidatorFollowsIdentity() {
        when(userRepository.findById(LEGACY)).thenReturn(Optional.of(user(LEGACY, "platform_admin")));
        MockHttpServletRequest request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, LEGACY, "F001", "platform_admin"));
            assertThatThrownBy(() -> factoryAccessValidator.validateAccess("F002", LEGACY))
                    .isInstanceOf(AuthorizationException.class);
            assertThatCode(() -> factoryAccessValidator.validateAccess("F001", LEGACY)).doesNotThrowAnyException();

            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 1L, "PLATFORM", "super_admin"));
            assertThatCode(() -> factoryAccessValidator.validateAccess("F002", 1L)).doesNotThrowAnyException();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    @DisplayName("the public spreadsheet importer fails restricted rows and continues with ordinary rows")
    void spreadsheetImportKeepsTheRoleBoundary() throws Exception {
        var restricted = new com.cretas.aims.dto.user.UserExportDTO();
        restricted.setUsername("restricted_import");
        restricted.setPosition("platform_adm\u0131n");
        var ordinary = new com.cretas.aims.dto.user.UserExportDTO();
        ordinary.setUsername("ordinary_import");
        ordinary.setPosition("班组长");
        when(excelUtil.importFromExcel(any(java.io.InputStream.class),
                org.mockito.ArgumentMatchers.eq(com.cretas.aims.dto.user.UserExportDTO.class)))
                .thenReturn(java.util.List.of(restricted, ordinary));
        com.cretas.aims.dto.common.ImportResult<com.cretas.aims.dto.user.UserDTO> result;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, ACTOR, "F001", "hr_admin"))) {
            result = userService.importUsersFromExcel("F001", new java.io.ByteArrayInputStream(new byte[0]));
        }
        assertThat(result.getFailureCount()).isEqualTo(1);
        assertThat(result.getSuccessCount()).isEqualTo(1);
        var saved = org.mockito.ArgumentCaptor.forClass(User.class);
        org.mockito.Mockito.verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getUsername()).isEqualTo("ordinary_import");
    }
}
