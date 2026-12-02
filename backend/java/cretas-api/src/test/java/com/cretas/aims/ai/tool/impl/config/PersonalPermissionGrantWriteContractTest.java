package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.controller.CanvasThresholdsController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.datacenter.OperationLog;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.config.aiconfig.PersonalPermissionGrantConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-PERSON-GRANT-1202 第 3 项: 按人授权名单的唯一写入口 (阈值配置页 + AI 配置共用 {@link PersonalPermissionGrantConfig})。
 *
 * <ul>
 *   <li>写入名单校验每个 id 属本厂, 任一不属 ⇒ 整单 400 并点名该 id, 不落库、不记日志。</li>
 *   <li>AI 配置先预览 (不写), 无确认 403, 确认后才写; 预览后名单被改 ⇒ 409。</li>
 *   <li>每次改名单记一行操作日志: 谁、何时 (行的创建时间)、哪个码、开 / 关了谁。</li>
 * </ul>
 */
class PersonalPermissionGrantWriteContractTest {
    private static final String F = "F006";
    private static final String CODE = PermissionService.CUSTOMER_NAME_VIEW_ALL_PERMISSION;
    private static final String KEY = ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL + "_users";

    private final FactoryThresholdRepository rows = mock(FactoryThresholdRepository.class);
    private final ThresholdResolverService resolver = mock(ThresholdResolverService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final OperationLogRepository logs = mock(OperationLogRepository.class);
    private final AuthenticatedToolPrincipalFactory principals = mock(AuthenticatedToolPrincipalFactory.class);
    private final ToolPrincipalPolicy policy = mock(ToolPrincipalPolicy.class);
    private final ObjectMapper json = new ObjectMapper();
    private final PersonalPermissionGrantConfig grants =
            new PersonalPermissionGrantConfig(rows, resolver, users, logs, principals, policy, json);
    private final CanvasThresholdsController page = new CanvasThresholdsController(rows, resolver);
    private final FactoryConfigAgentTool tool = new FactoryConfigAgentTool();
    /** 内存里的阈值表: key → row (只有 F006 一家)。 */
    private final Map<String, FactoryThreshold> stored = new HashMap<>();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(page, "personalGrants", grants);
        ReflectionTestUtils.setField(tool, "personalGrantConfig", grants);
        when(users.findByIdAndFactoryId(anyLong(), anyString())).thenReturn(Optional.empty());
        for (long id : new long[]{501L, 502L, 503L}) {
            when(users.findByIdAndFactoryId(eq(id), eq(F))).thenReturn(Optional.of(user(id, F)));
        }
        when(users.findByIdAndFactoryId(eq(777L), eq("F-OTHER"))).thenReturn(Optional.of(user(777L, "F-OTHER")));
        when(rows.findByFactoryIdAndThresholdKey(eq(F), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(stored.get((String) inv.getArgument(1))));
        when(rows.saveAndFlush(any(FactoryThreshold.class))).thenAnswer(inv -> {
            FactoryThreshold t = inv.getArgument(0);
            if (t.getId() == null) t.setId(UUID.randomUUID());
            stored.put(t.getThresholdKey(), t);
            return t;
        });
        when(rows.findById(any(UUID.class))).thenAnswer(inv -> stored.values().stream()
                .filter(t -> inv.getArgument(0).equals(t.getId())).findFirst());
        // 当前请求: 本厂厂长 id=9 (阈值页与 AI 配置都从这里取操作人)
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 9L, F, "factory_super_admin"));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        ExecutionPrincipal principal = new ExecutionPrincipal(F, "FACTORY", "9", PrincipalType.FACTORY_USER,
                Set.of("factory_super_admin"), Set.of(), Set.of());
        when(principals.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(F), org.mockito.ArgumentMatchers.eq(9L), org.mockito.ArgumentMatchers.eq("factory_super_admin"))).thenReturn(principal);
        when(policy.rehydrate(principal)).thenReturn(Optional.of(new ToolPrincipalPolicy.RehydratedPrincipal(principal, Map.of())));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static User user(Long id, String factoryId) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(factoryId);
        u.setRoleCode("finance_manager");
        return u;
    }

    private static Map<String, Object> createBody(String value) {
        Map<String, Object> body = new HashMap<>();
        body.put("thresholdKey", KEY);
        body.put("thresholdValue", value);
        return body;
    }

    @Test
    @DisplayName("🔴 阈值页写入混入别厂 id ⇒ 400 点名 777, 不落库、不记日志; 只有本厂 id ⇒ 保存并记日志")
    void pageRejectsWholeListNamingTheForeignId() {
        assertThatThrownBy(() -> page.create(F, createBody("501,777")))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(400))
                .hasMessageContaining("777");
        verify(rows, never()).saveAndFlush(any(FactoryThreshold.class));
        verify(logs, never()).saveAndFlush(any(OperationLog.class));
        assertThat(stored).isEmpty();

        // 阳性对照: 同一入口, 只有本厂 id
        FactoryThreshold saved = page.create(F, createBody("501, 502")).getData();
        assertThat(saved.getFactoryId()).isEqualTo(F);
        assertThat(saved.getThresholdValue()).isEqualTo("501,502");
        verify(resolver).invalidate(F, KEY);
        OperationLog audit = lastAudit();
        assertThat(audit.getFactoryId()).isEqualTo(F);
        assertThat(audit.getUserId()).isEqualTo(9L);
        assertThat(audit.getModule()).isEqualTo(PersonalPermissionGrantConfig.MODULE);
        assertThat(audit.getEntityId()).isEqualTo(CODE);
        assertThat(audit.getDiff()).singleElement().satisfies(d -> {
            assertThat(d).containsEntry("permissionCode", CODE);
            assertThat(d.get("granted")).isEqualTo(List.of(501L, 502L));
            assertThat(d.get("revoked")).isEqualTo(List.of());
        });
    }

    @Test
    @DisplayName("阈值页 PUT 改名单: 关 502 开 503 记进日志; 改名单时不许顺手改默认值/开关; 非数字 400")
    void pageUpdateAuditsGrantsAndRevokes() {
        FactoryThreshold saved = page.create(F, createBody("501,502")).getData();
        page.update(F, saved.getId(), new HashMap<>(Map.of("thresholdValue", "501,503")));
        OperationLog audit = lastAudit();
        assertThat(audit.getDiff()).singleElement().satisfies(d -> {
            assertThat(d.get("granted")).isEqualTo(List.of(503L));
            assertThat(d.get("revoked")).isEqualTo(List.of(502L));
        });
        assertThat(stored.get(KEY).getThresholdValue()).isEqualTo("501,503");

        assertThatThrownBy(() -> page.update(F, saved.getId(), new HashMap<>(Map.of("thresholdValue", "501,777"))))
                .hasMessageContaining("777");
        assertThat(stored.get(KEY).getThresholdValue()).as("被拒的写不改库").isEqualTo("501,503");
        assertThatThrownBy(() -> page.update(F, saved.getId(), new HashMap<>(Map.of("thresholdValue", "501,abc"))))
                .hasMessageContaining("abc");
        assertThatThrownBy(() -> page.update(F, saved.getId(), new HashMap<>(Map.of("enabled", false))))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("🔴 AI 配置: 预览不写 → 没确认 403 → 确认后写并记日志 (AI_CONFIG) → 用旧预览再确认 409")
    void aiConfigPreviewsThenWritesOnlyAfterConfirmation() throws Exception {
        Map<String, Object> params = new HashMap<>(Map.of("action", FactoryConfigAgentTool.GRANT_ACTION,
                "permissionCode", CODE, "grantOperation", "ADD", "grantUserIds", "501"));

        Map<String, Object> preview = tool.doPreview(F, params, new HashMap<>());
        assertThat(preview).containsEntry("canDo", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> current = (Map<String, Object>) preview.get("currentValues");
        assertThat(current).containsEntry("users", List.of());
        assertThat(preview.get("newValues")).isEqualTo(Map.of("permissionCode", CODE, "users", List.of(501L)));
        verify(rows, never()).saveAndFlush(any(FactoryThreshold.class));

        // AI 预览同样拒别厂 id
        Map<String, Object> foreign = new HashMap<>(params);
        foreign.put("grantUserIds", "777");
        assertThatThrownBy(() -> tool.doPreview(F, foreign, new HashMap<>())).hasMessageContaining("777");

        assertThatThrownBy(() -> tool.doExecute(F, params, new HashMap<>()))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        verify(rows, never()).saveAndFlush(any(FactoryThreshold.class));

        String confirmed = json.writeValueAsString(current);
        Map<String, Object> context = new HashMap<>(Map.of("request",
                IntentExecuteRequest.builder().claimedPreviewCurrentValues(confirmed).build()));
        Map<String, Object> result = tool.doExecute(F, params, context);
        assertThat(result).containsEntry("users", List.of(501L));
        assertThat(stored.get(KEY).getThresholdValue()).isEqualTo("501");
        OperationLog audit = lastAudit();
        assertThat(audit.getUserId()).isEqualTo(9L);
        assertThat(audit.getSummary()).contains(CODE).contains("AI_CONFIG").contains("501");

        // 同一份旧预览 (users=[]) 再确认 ⇒ 名单已变, 409, 不重复写
        Map<String, Object> again = new HashMap<>(params);
        again.put("grantUserIds", "502");
        assertThatThrownBy(() -> tool.doExecute(F, again, context))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(409));
        assertThat(stored.get(KEY).getThresholdValue()).isEqualTo("501");
    }

    @Test
    @DisplayName("AI 配置: 非管理员 (财务经理) 预览即 403, 什么都不读不写")
    void aiConfigRequiresFactoryAdmin() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 501L, F, "finance_manager"));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Map<String, Object> params = new HashMap<>(Map.of("action", FactoryConfigAgentTool.GRANT_ACTION,
                "permissionCode", CODE, "grantOperation", "ADD", "grantUserIds", "501"));
        assertThatThrownBy(() -> tool.doPreview(F, params, new HashMap<>()))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        verify(rows, never()).saveAndFlush(any(FactoryThreshold.class));
    }

    @Test
    @DisplayName("工厂建厂 AI (阈值目录) 写不进 _users key: 名单 key 不在 ALLOWED_KEYS")
    void factoryAssemblyCatalogCannotWriteGrantLists() {
        assertThat(com.cretas.aims.service.canvas.ThresholdKeyCatalog.ALLOWED_KEYS)
                .containsKey(ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL)
                .doesNotContainKey(KEY);
    }

    private OperationLog lastAudit() {
        ArgumentCaptor<OperationLog> captor = ArgumentCaptor.forClass(OperationLog.class);
        verify(logs, org.mockito.Mockito.atLeastOnce()).saveAndFlush(captor.capture());
        List<OperationLog> all = captor.getAllValues();
        return all.get(all.size() - 1);
    }
}
