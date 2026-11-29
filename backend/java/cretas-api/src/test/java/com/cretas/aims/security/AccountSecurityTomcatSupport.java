package com.cretas.aims.security;

import com.cretas.aims.audit.PlatformDataAccessLogInterceptor;
import com.cretas.aims.audit.PlatformDataAccessLogWriter;
import com.cretas.aims.config.DemoReadOnlyInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.RequireRoleInterceptor;
import com.cretas.aims.config.WebLoginSessionFilter;
import com.cretas.aims.config.WebMvcConfig;
import com.cretas.aims.controller.MobileController;
import com.cretas.aims.controller.UserController;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.enums.WhitelistStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.LocaleMvcTestConfiguration;
import com.cretas.aims.mapper.UserMapper;
import com.cretas.aims.repository.EquipmentAlertRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.repository.ProductProcessWorkflowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SessionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.WhitelistRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomVersionRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.InMemoryTempTokenServiceImpl;
import com.cretas.aims.service.impl.MobileServiceImpl;
import com.cretas.aims.service.impl.TokenBlacklistServiceImpl;
import com.cretas.aims.service.impl.UserServiceImpl;
import com.cretas.aims.service.mobile.MobileBusinessService;
import com.cretas.aims.service.mobile.MobileDeviceService;
import com.cretas.aims.service.mobile.WebLoginSessionService;
import com.cretas.aims.service.mobile.impl.MobileAuthServiceImpl;
import com.cretas.aims.service.mobile.impl.MobilePasswordServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.utils.CookieAuthHelper;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Real Tomcat, real Web filter and interceptor chain, real auth / password / token services and BCrypt.
 * Only the repositories are replaced, by small in-memory tables with two factories.
 */
abstract class AccountSecurityTomcatSupport {

    /**
     * Registered only through {@code @SpringBootTest(classes = ...)}. Deliberately not a {@code @Configuration}:
     * this holder has no {@code @Test}, so the application's component scan would not skip it and its
     * {@code passwordEncoder} would collide with {@code BeanConfig} in every full-context test.
     */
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
            WebLoginSessionFilter.class,
            JwtAuthInterceptor.class,
            DemoReadOnlyInterceptor.class,
            PermissionInterceptor.class,
            RequireRoleInterceptor.class,
            ModuleEnabledInterceptor.class,
            DataScopeRouteInterceptor.class,
            ProcessSecretGuardInterceptor.class,
            PlatformDataAccessLogInterceptor.class,
            GlobalExceptionHandler.class,
            com.cretas.aims.filter.CorrelationIdFilter.class,
            com.cretas.aims.audit.RequestAuditResponseAdvice.class,
            com.cretas.aims.audit.RequestAuditInterceptor.class,
            com.cretas.aims.audit.RequestAuditWebMvcConfiguration.class,
            JwtUtil.class,
            CookieAuthHelper.class,
            UserMapper.class,
            TokenBlacklistServiceImpl.class,
            InMemoryTempTokenServiceImpl.class,
            MobileAuthServiceImpl.class,
            MobilePasswordServiceImpl.class,
            MobileServiceImpl.class,
            MobileController.class,
            com.cretas.aims.controller.WhitelistController.class,
            com.cretas.aims.service.impl.WhitelistServiceImpl.class,
            UserServiceImpl.class,
            UserController.class,
            com.cretas.aims.controller.WhitelistController.class,
            com.cretas.aims.service.impl.WhitelistServiceImpl.class
    })
    static class Harness {
        @Bean PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder(4);
        }
    }

    @MockBean WebLoginSessionService webLoginSessionService;
    @MockBean com.cretas.aims.service.datacenter.OperationLogService operationLogService;
    @MockBean FactoryRepository factoryRepository;
    @MockBean UserRepository userRepository;
    @MockBean PlatformAdminRepository platformAdminRepository;
    @MockBean WhitelistRepository whitelistRepository;
    @MockBean SessionRepository sessionRepository;
    @MockBean MobileDeviceService mobileDeviceService;
    @MockBean MobileBusinessService mobileBusinessService;
    @MockBean PermissionService permissionService;
    @MockBean FactoryConfigService factoryConfigService;
    @MockBean UserModuleAccessService userModuleAccessService;
    @MockBean DataScopeResolver dataScopeResolver;
    @MockBean JdbcTemplate jdbcTemplate;
    @MockBean ProcessSecretAccessService processSecretAccessService;
    @MockBean BomRecipeRepository bomRecipeRepository;
    @MockBean BomRecipeItemRepository bomRecipeItemRepository;
    @MockBean ProductProcessWorkflowRepository productProcessWorkflowRepository;
    @MockBean BomVersionRepository bomVersionRepository;
    @MockBean ProductionBatchRepository productionBatchRepository;
    @MockBean ProductionPlanRepository productionPlanRepository;
    @MockBean FactoryMaterialRequisitionRepository factoryMaterialRequisitionRepository;
    @MockBean PlatformDataAccessLogWriter platformDataAccessLogWriter;
    @MockBean ExcelUtil excelUtil;
    @MockBean PurchaseOrderRepository purchaseOrderRepository;
    @MockBean EquipmentAlertRepository equipmentAlertRepository;

    @Autowired JwtUtil jwtUtil;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MobilePasswordServiceImpl passwordService;
    @LocalServerPort int port;

    static final String PASSWORD = "Old-Pass-123";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    final Map<Long, User> users = new LinkedHashMap<>();
    final Map<Long, PlatformAdmin> admins = new LinkedHashMap<>();
    final List<Whitelist> invitations = new ArrayList<>();
    private final AtomicLong ids = new AtomicLong(9000);

    record Reply(int status, JsonNode body, String raw) {
        JsonNode data() {
            return body.path("data");
        }

        /** Everything a caller can observe, minus what differs between any two calls. */
        String observable() {
            return status + " " + raw
                    .replaceAll("\"(timestamp|sentAt|traceId|requestId|path)\":(\"[^\"]*\"|\\d+)", "\"$1\":_");
        }
    }

    @BeforeEach
    void tables() {
        ((Map<?, ?>) ReflectionTestUtils.getField(passwordService, "verificationCodes")).clear();
        when(userRepository.findById(anyLong()))
                .thenAnswer(call -> Optional.ofNullable(users.get(call.<Long>getArgument(0))));
        when(userRepository.findByIdAndFactoryId(anyLong(), anyString()))
                .thenAnswer(call -> Optional.ofNullable(users.get(call.<Long>getArgument(0)))
                        .filter(user -> user.getFactoryId().equals(call.getArgument(1))));
        when(userRepository.findAuthorizationState(anyLong(), anyString()))
                .thenAnswer(call -> Optional.ofNullable(users.get(call.<Long>getArgument(0)))
                        .filter(user -> user.getFactoryId().equals(call.getArgument(1)))
                        .map(user -> new UserAuthorizationState(user.getRoleCode(), user.getIsActive())));
        when(userRepository.findByFactoryIdAndUsername(anyString(), anyString()))
                .thenAnswer(call -> users.values().stream()
                        .filter(user -> user.getFactoryId().equals(call.getArgument(0))
                                && user.getUsername().equals(call.getArgument(1))).findFirst());
        when(userRepository.findAllByUsername(anyString()))
                .thenAnswer(call -> users.values().stream()
                        .filter(user -> user.getUsername().equals(call.getArgument(0))).toList());
        when(userRepository.findAllByPhone(anyString()))
                .thenAnswer(call -> users.values().stream()
                        .filter(user -> Objects.equals(user.getPhone(), call.getArgument(0))).toList());
        when(userRepository.findByFactoryIdAndPhone(anyString(), anyString()))
                .thenAnswer(call -> users.values().stream()
                        .filter(user -> user.getFactoryId().equals(call.getArgument(0))
                                && Objects.equals(user.getPhone(), call.getArgument(1))).findFirst());
        when(userRepository.countByUsernameIncludingDeleted(anyString()))
                .thenAnswer(call -> users.values().stream()
                        .filter(user -> user.getUsername().equals(call.getArgument(0))).count());
        when(userRepository.save(any(User.class))).thenAnswer(call -> {
            User saved = call.getArgument(0);
            if (saved.getId() == null) saved.setId(ids.incrementAndGet());
            users.put(saved.getId(), saved);
            return saved;
        });
        when(userRepository.updatePasswordAfterRecovery(anyLong(), anyString(), anyString(), anyString(),
                anyString(), any(LocalDateTime.class))).thenAnswer(call -> {
            User account = users.get(call.<Long>getArgument(0));
            if (account == null || !account.getFactoryId().equals(call.getArgument(1))
                    || !Objects.equals(account.getPhone(), call.getArgument(2))
                    || !Objects.equals(account.getPasswordHash(), call.getArgument(3))
                    || !Boolean.TRUE.equals(account.getIsActive())) {
                return 0;
            }
            account.setPasswordHash(call.getArgument(4));
            return 1;
        });
        when(permissionService.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        when(permissionService.hasAllPermissions(any(), any(String[].class))).thenReturn(true);
        when(permissionService.hasFreshPermission(any(User.class), anyString())).thenReturn(true);
        when(factoryConfigService.isModuleEnabled(anyString(), anyString())).thenReturn(true);
        when(userModuleAccessService.canAccessModule(any(), anyString())).thenReturn(true);
        when(dataScopeResolver.resolve(anyLong())).thenReturn(com.cretas.aims.security.DataScopeContext.builder()
                .factoryId("F001").scope(com.cretas.aims.entity.enums.DataScope.ALL).build());
        when(platformAdminRepository.findById(anyLong()))
                .thenAnswer(call -> Optional.ofNullable(admins.get(call.<Long>getArgument(0))));
        when(platformAdminRepository.findByUsername(anyString()))
                .thenAnswer(call -> admins.values().stream()
                        .filter(admin -> admin.getUsername().equals(call.getArgument(0))).findFirst());
        when(whitelistRepository.findAllByPhoneNumber(anyString()))
                .thenAnswer(call -> invitations.stream()
                        .filter(row -> row.getPhoneNumber().equals(call.getArgument(0))).toList());
        when(whitelistRepository.findByFactoryIdAndPhoneNumber(anyString(), anyString()))
                .thenAnswer(call -> invitations.stream()
                        .filter(row -> row.getFactoryId().equals(call.getArgument(0))
                                && row.getPhoneNumber().equals(call.getArgument(1))).findFirst());
    }

    User account(long id, String factoryId, String username, String phone, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(factoryId);
        user.setUsername(username);
        user.setPhone(phone);
        user.setRoleCode(role);
        user.setIsActive(true);
        user.setPasswordHash(passwordEncoder.encode(PASSWORD));
        users.put(id, user);
        return user;
    }

    PlatformAdmin platformAdmin(long id, String username) {
        PlatformAdmin admin = new PlatformAdmin();
        admin.setId(id);
        admin.setUsername(username);
        admin.setRealName("平台测试");
        admin.setPlatformRole(PlatformRole.super_admin);
        admin.setPasswordHash(passwordEncoder.encode(PASSWORD));
        admins.put(id, admin);
        return admin;
    }

    Whitelist invitation(String factoryId, String phone, FactoryUserRole role) {
        Whitelist row = Whitelist.builder().factoryId(factoryId).phoneNumber(phone).name("受邀员工甲")
                .status(WhitelistStatus.ACTIVE).invitedRoleCode(role).addedBy(1L)
                .expiresAt(LocalDateTime.now().plusDays(1)).build();
        invitations.add(row);
        return row;
    }

    Reply login(String factoryId, String username, String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (factoryId != null) body.put("factoryId", factoryId);
        body.put("username", username);
        body.put("password", password);
        return post("/auth/unified-login", null, body);
    }

    Reply refresh(String token) {
        return post("/auth/refresh", null, Map.of("refreshToken", token));
    }

    int me(String token) {
        return send("GET", "/auth/me", token, null).status();
    }

    /** The code that was generated for this phone; stands in for the SMS that is not connected. */
    String codeFor(String phone) {
        Map<?, ?> codes = (Map<?, ?>) ReflectionTestUtils.getField(passwordService, "verificationCodes");
        Object entry = codes.entrySet().stream().filter(candidate -> candidate.getKey().toString().endsWith(phone))
                .findFirst().orElseThrow(() -> new AssertionError("INSTRUMENT DEAD: no code stored")).getValue();
        return (String) ReflectionTestUtils.getField(entry, "code");
    }

    Reply post(String path, String token, Map<String, ?> body) {
        return send("POST", path, token, body);
    }

    static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    Reply send(String verb, String path, String token, Map<String, ?> body) {
        return sendWithContentType(verb, path, token, "application/json", body);
    }

    Reply importInvitations(String token, String csv) {
        return sendWithContentType("POST", "/F001/whitelist/import", token, "text/plain", csv);
    }

    private Reply sendWithContentType(String verb, String path, String token, String contentType, Object body) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/mobile" + path))
                    .header("Content-Type", contentType)
                    .header("X-Client-Type", "mobile")
                    .method(verb, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body instanceof String csv ? csv
                                    : JSON.writeValueAsString(body)));
            if (token != null) request.header("Authorization", "Bearer " + token);
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.body()).as("INSTRUMENT DEAD: empty reply for %s", path).isNotEmpty();
            return new Reply(response.statusCode(), JSON.readTree(response.body()), response.body());
        } catch (Exception failure) {
            throw new AssertionError("INSTRUMENT DEAD: " + path, failure);
        }
    }
}
