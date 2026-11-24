package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.ToolEmbeddingRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ToolRouterService.SelectedTools;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.TrustedExecutionContext;
import com.cretas.aims.service.impl.ToolRouterServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B340: AI 工具准入按类型化主体 (平台 / 工厂 + 厂号) 判。平台账号与某厂用户数字 id 相同时, 不许借到那个用户的权限。
 * 真 {@link ToolRbacGuard} + 真 {@link ToolRbacEnforcer}, 只桩用户表与权限矩阵。
 */
@DisplayName("AI 工具准入按类型化主体判: 平台账号不按数字 id 命中工厂用户")
class ToolTypedSubjectContractTest {

    private static final String FACTORY = "F006";
    private static final String OTHER = "F999";
    /** 平台账号与工厂用户共用的数字 id。 */
    private static final long ID = 22L;
    private static final String ROLE = "finance_manager";
    private static final String CODE = "finance:read_write";

    /** 主体怎么到达判定处。REPLAY = 确认后重放: 请求线程 + 服务端确认标记。 */
    enum Entry { EXECUTE, SSE_WORKER, SKILL_WORKER, REPLAY }

    private static final ToolExecutor GATED = new ToolExecutor() {
        @Override public String getToolName() { return "typed_subject_probe"; }
        @Override public String getDescription() { return "probe"; }
        @Override public Map<String, Object> getParametersSchema() { return Map.of(); }
        @Override public Set<String> getRequiredPermissions() { return Set.of(CODE); }
        @Override public String execute(ToolCall call, Map<String, Object> ctx) { return "{}"; }
    };

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private UserRepository users;
    private PermissionService permissions;
    private ToolRbacGuard guard;
    private ToolRbacEnforcer enforcer;

    @BeforeEach
    void setUp() {
        User user = new User();
        user.setId(ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(ROLE);
        users = mock(UserRepository.class);
        when(users.findById(ID)).thenReturn(Optional.of(user));
        permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(true);
        guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        RequestContextHolder.resetRequestAttributes();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    @DisplayName("没有跨厂权限的平台账号与财务撞号: 各入口都拒, 不读 users 表")
    void collidingPlatformAccountDoesNotBorrowTheFactoryUser(Entry entry) throws Exception {
        assertThat(allowed(entry, platform("auditor"), FACTORY, "auditor")).isFalse();
        verify(users, never()).findById(anyLong());
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    @DisplayName("平台主体与有权限的工厂用户同号时，带权限码的工具仍拒绝")
    void collidingPlatformRolesAreDenied(Entry entry) throws Exception {
        for (String role : List.of("super_admin", "platform_admin", "developer")) {
            assertThat(allowed(entry, platform(role), FACTORY, role)).as(role).isFalse();
        }
        verify(users, never()).findById(anyLong());
        assertThat(allowed(entry, factoryUser(FACTORY), FACTORY, ROLE)).isTrue();
        verify(users).findById(ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"super_admin", "platform_admin", "developer"})
    void platformWithoutMatchingFactoryUserStillUsesToolsWithoutPermissions(String role) {
        long platformId = ID + 1;
        Map<String, Object> context = TrustedExecutionContext.principal(FACTORY, platformId, role);
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
                platformId, "PLATFORM", role);
        ToolExecutor open = new ToolExecutor() {
            @Override public String getToolName() { return "ungated_subject_probe"; }
            @Override public String getDescription() { return "probe"; }
            @Override public Map<String, Object> getParametersSchema() { return Map.of(); }
            @Override public String execute(ToolCall call, Map<String, Object> ctx) { return "{}"; }
        };
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(enforcer.check(GATED, context).isAllowed()).isFalse();
            assertThat(enforcer.check(open, context).isAllowed()).isTrue();
        }
        verify(users, never()).findById(anyLong());
    }

    @Test
    void parallelToolRouterBindsTheAuthenticatedFactoryActorOnItsWorker() throws Exception {
        AuthenticatedActor actor = factoryUser(FACTORY);
        Thread caller = Thread.currentThread();
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicReference<AuthenticatedActor> workerActor = new AtomicReference<>();
        ToolExecutor tool = mock(ToolExecutor.class);
        String toolName = "parallel_subject_probe";
        when(tool.getToolName()).thenReturn(toolName);
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getRequiredPermissions()).thenReturn(Set.of(CODE));
        when(tool.execute(any(), any())).thenAnswer(call -> {
            worker.set(Thread.currentThread());
            workerActor.set(AuthenticatedActor.fromCurrentExecution().orElse(null));
            return "{\"success\":true}";
        });
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getExecutor(toolName)).thenReturn(Optional.of(tool));
        ToolRouterServiceImpl router = new ToolRouterServiceImpl();
        ReflectionTestUtils.setField(router, "toolRegistry", registry);
        ReflectionTestUtils.setField(router, "toolEmbeddingRepository", mock(ToolEmbeddingRepository.class));
        ReflectionTestUtils.setField(router, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(router, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(router, "toolPermissionChain",
                new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class)));
        SelectedTools plan = SelectedTools.builder().executionOrder(SelectedTools.ExecutionOrder.PARALLEL)
                .tools(List.of(SelectedTools.SelectedTool.builder().toolName(toolName).build())).build();
        ExecutorService routerPool = (ExecutorService) ReflectionTestUtils.getField(router, "executorService");
        try {
            onRequest(actor, () -> {
                router.executeToolChain(plan, TrustedExecutionContext.principal(FACTORY, ID, ROLE));
                return true;
            });
            assertThat(worker.get()).isNotNull().isNotSameAs(caller);
            assertThat(workerActor.get()).isEqualTo(actor);
        } finally {
            routerPool.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    @DisplayName("阴性对照: 本厂工厂用户各入口照旧按矩阵放行")
    void ownFactoryUserIsUnchanged(Entry entry) throws Exception {
        assertThat(allowed(entry, factoryUser(FACTORY), FACTORY, ROLE)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    @DisplayName("别厂主体 / 主体与执行人不是同一个号: 各入口都拒")
    void foreignOrMismatchedSubjectIsRefused(Entry entry) throws Exception {
        assertThat(allowed(entry, factoryUser(OTHER), FACTORY, ROLE)).as("主体是别厂的").isFalse();
        assertThat(allowed(entry, factoryUser(FACTORY), OTHER, ROLE)).as("要操作的是别厂").isFalse();
        assertThat(allowed(entry, factoryUser(OTHER), OTHER, ROLE)).as("自称别厂, 库里是本厂").isFalse();
        var someoneElse = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 23L, FACTORY, ROLE);
        assertThat(allowed(entry, someoneElse, FACTORY, ROLE)).as("线程上是另一个人").isFalse();
    }

    @Test
    @DisplayName("没有已认证主体 ⇒ 厂号 + 用户 + 角色都要与库里一致, 缺一样就拒; 不再只凭数字 id")
    void withoutActorTheWholeTripleMustMatch() {
        assertThat(check(TrustedExecutionContext.principal(FACTORY, ID, ROLE))).as("阴性对照: 三样都对").isTrue();
        assertThat(check(Map.of("userId", ID))).as("只有数字 id").isFalse();
        assertThat(check(TrustedExecutionContext.principal(FACTORY, ID, null))).as("缺角色").isFalse();
        assertThat(check(Map.of("userId", ID, "userRole", ROLE))).as("缺厂号").isFalse();
        assertThat(check(TrustedExecutionContext.principal(OTHER, ID, ROLE))).as("别厂").isFalse();
        assertThat(check(TrustedExecutionContext.principal(FACTORY, ID, "factory_super_admin"))).as("角色不符").isFalse();
        assertThat(check(TrustedExecutionContext.principal(FACTORY, ID, "super_admin"))).as("平台角色不从这里来").isFalse();
        assertThat(check(null)).isFalse();
    }

    @Test
    @DisplayName("有请求但请求没有认证主体时, 不落到工作线程留下的主体上")
    void requestWithoutActorDoesNotReuseTheAsyncActor() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(factoryUser(FACTORY))) {
            assertThat(check(TrustedExecutionContext.principal(FACTORY, ID, ROLE))).isFalse();
        }
        verify(users, never()).findById(anyLong());
    }

    @Test
    @DisplayName("显式主体只认服务端类型化实例: JSON 造的不算, 受信上下文会剔除请求带来的")
    void explicitSubjectCannotBeForged() {
        Map<String, Object> forged = new HashMap<>(Map.of("userId", ID, "factoryId", FACTORY, "userRole", "super_admin"));
        forged.put(ToolRbacGuard.SUBJECT_KEY, Map.of("type", "PLATFORM_ADMIN", "id", ID, "role", "super_admin"));
        assertThat(check(forged)).isFalse();
        forged.put(ToolRbacGuard.SUBJECT_KEY, "PLATFORM_ADMIN:22:super_admin");
        assertThat(check(forged)).isFalse();

        Map<String, Object> carried = new HashMap<>();
        carried.put(ToolRbacGuard.SUBJECT_KEY, platform("super_admin"));
        TrustedExecutionContext.enforcePrincipal(carried, FACTORY, ID, "super_admin");
        assertThat(carried).doesNotContainKey(ToolRbacGuard.SUBJECT_KEY);
        assertThat(check(carried)).isFalse();
    }

    @Test
    @DisplayName("替另一个人判 (候选确认人): 用显式主体, 不看当前登录的人; 显式主体也要与执行人一致")
    void explicitSubjectIsUsedForSomeoneElse() {
        RequestContextHolder.setRequestAttributes(request(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 23L, FACTORY, "operator")));
        Map<String, Object> ctx = new HashMap<>(TrustedExecutionContext.principal(FACTORY, ID, ROLE));
        assertThat(check(ctx)).as("对照: 没有显式主体时按当前登录的人, 对不上").isFalse();
        ctx.put(ToolRbacGuard.SUBJECT_KEY, factoryUser(FACTORY));
        assertThat(check(ctx)).isTrue();
        ctx.put("userId", 23L);
        assertThat(check(ctx)).isFalse();
    }

    @Test
    @DisplayName("角色与权限集也按主体: 撞号的平台账号拿不到工厂用户的角色和权限集")
    void roleAndGrantedSetFollowTheSubject() {
        Map<String, Object> ctx = TrustedExecutionContext.principal(FACTORY, ID, ROLE);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform("auditor"))) {
            assertThat(guard.roleOf(ctx)).isNull();
            assertThat(guard.grantedAmong(ctx, List.of(CODE))).isEmpty();
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform("SUPER_ADMIN"))) {
            assertThat(guard.roleOf(ctx)).isNull();
            assertThat(guard.grantedAmong(ctx, List.of(CODE))).isEmpty();
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(factoryUser(FACTORY))) {
            assertThat(guard.roleOf(ctx)).isEqualTo(ROLE);
            assertThat(guard.grantedAmong(ctx, List.of(CODE))).containsExactly(CODE);
        }
    }

    // ---- helpers ----

    private boolean allowed(Entry entry, AuthenticatedActor actor, String factoryId, String role) throws Exception {
        Map<String, Object> ctx = TrustedExecutionContext.principal(factoryId, ID, role);
        return switch (entry) {
            case EXECUTE -> onRequest(actor, () -> check(ctx));
            case REPLAY -> onRequest(actor, () -> check(new WriteGuardService().withServerConfirmation(ctx)));
            case SSE_WORKER, SKILL_WORKER -> pool.submit(() -> {
                try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                    assertThat(RequestContextHolder.getRequestAttributes()).isNull();
                    return check(ctx);
                }
            }).get();
        };
    }

    private static boolean onRequest(AuthenticatedActor actor, Callable<Boolean> body) throws Exception {
        RequestContextHolder.setRequestAttributes(request(actor));
        try {
            return body.call();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static ServletRequestAttributes request(AuthenticatedActor actor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        return new ServletRequestAttributes(request);
    }

    private boolean check(Map<String, Object> ctx) {
        return enforcer.check(GATED, ctx).isAllowed();
    }

    private static AuthenticatedActor platform(String role) {
        return new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, ID, null, role);
    }

    private static AuthenticatedActor factoryUser(String factoryId) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, ID, factoryId, ROLE);
    }
}
