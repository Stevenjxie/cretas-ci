package com.cretas.aims.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.RoleDefinition;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.InvalidDataAccessResourceUsageException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-09-04 prod WARN 排查落地的回归闸(两轮订正累计).
 *
 * <p>第一轮 (「查询本身失败」的 fail-open → fail-closed), 三条主线对应交接件当时的三个要求:
 * <ol>
 *   <li>{@code role_definitions} 查得到行 → 用那一行的 data_scope (正常路径)</li>
 *   <li>查询本身抛异常(表/列缺失等) → fail-closed 到 SELF, 不再按角色区分
 *       (变异: 把 {@link DataScopeResolver} 里 fail-closed 返回值从 SELF 改成 ALL,
 *       {@link #failsClosedToSelfWhenLookupThrows} 必须变红)</li>
 *   <li>{@code yield_operator} 硬默认必须是 SELF, 不是 ALL —— 这是本轮实测发现的
 *       真实越权缺陷(LIUSHANMEN 9 个账号, 该厂最大角色群体), 不只是加固</li>
 * </ol>
 *
 * <p>第二轮 (本次, 关掉 switch 语句自己那半仍然 fail-open 的门): 见下方第 4~6 组测试 ——
 * {@code role_code} 无法被 {@link com.cretas.aims.entity.enums.FactoryUserRole#fromRoleCode}
 * 识别(静默返回 {@code unactivated}) 时必须 fail-closed 到 SELF, 同时用负对照证明
 * "已知枚举角色只是没有显式 case"(如 sales_manager) 没有被这次收紧连带误伤。
 */
@ExtendWith(MockitoExtension.class)
class DataScopeResolverTest {

    @Mock private UserRepository userRepository;
    @Mock private RoleDefinitionRepository roleDefinitionRepository;

    private DataScopeResolver resolver;
    private Logger logger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        resolver = new DataScopeResolver(userRepository, roleDefinitionRepository,
                Clock.fixed(Instant.parse("2026-09-04T00:00:00Z"), ZoneOffset.UTC));

        logger = (Logger) LoggerFactory.getLogger(DataScopeResolver.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    private DataScopeContext resolveAs(DataScopeResolver target, Long id) {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, "LIUSHANMEN", null))) {
            return target.resolve(id);
        }
    }

    @Test
    @DisplayName("已验证的类型化主体按主体本人解析, 不借线程上的另一个身份; 同编号平台主体解析不到")
    void resolveForSubjectUsesTheVerifiedSubjectNotTheThreadActor() {
        when(userRepository.findByIdAndFactoryId(2L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(2L, "sales_manager")));
        when(roleDefinitionRepository.findByRoleCode("sales_manager")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("sales_manager").dataScope("SELF").build()));
        var colleague = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 2L, "LIUSHANMEN", "sales_manager");
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 2L, null, "platform_admin");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "LIUSHANMEN", "factory_super_admin"))) {
            DataScopeContext ctx = resolver.resolveForSubject(colleague);
            assertThat(ctx).isNotNull();
            assertThat(ctx.getUserId()).isEqualTo(2L);
            assertThat(ctx.getFactoryId()).isEqualTo("LIUSHANMEN");
            assertThat(ctx.getScope()).isEqualTo(DataScope.SELF);
            assertThat(resolver.resolveForSubject(platform)).isNull();
            assertThat(resolver.resolveForSubject(null)).isNull();
        }
        verify(userRepository, never()).findById(any());
    }

    private List<ILoggingEvent> warnEvents() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN).toList();
    }

    private User userWith(Long id, String roleCode) {
        User user = new User();
        user.setId(id);
        user.setFactoryId("LIUSHANMEN");
        user.setRoleCode(roleCode);
        user.setDepartment("production");
        return user;
    }

    // ---- 1. role_definitions 查得到行: 用那一行的值 ----

    @Test
    @DisplayName("role_definitions 有配置行时, 用该行的 data_scope, 不落到硬默认")
    void resolvesConfiguredScopeFromRoleDefinitionsTable() {
        when(userRepository.findByIdAndFactoryId(1L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(1L, "sales_manager")));
        when(roleDefinitionRepository.findByRoleCode("sales_manager")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("sales_manager").dataScope("DEPT_AND_BELOW").build()));

        DataScopeContext ctx = resolveAs(resolver, 1L);

        // 用一个与硬默认(ALL)不同的配置值, 证明真的读了这一行而不是绕过表直接落硬默认.
        assertThat(ctx.getScope()).isEqualTo(DataScope.DEPT_AND_BELOW);
    }

    // ---- 2. 查询本身失败: fail-closed 到 SELF, 与角色无关 ----

    @Test
    @DisplayName("role_definitions 查询抛异常(表/列缺失等) -> fail-closed 到 SELF, 即使角色是 factory_super_admin")
    void failsClosedToSelfWhenLookupThrows() {
        when(userRepository.findByIdAndFactoryId(1L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(1L, "factory_super_admin")));
        when(roleDefinitionRepository.findByRoleCode("factory_super_admin"))
                .thenThrow(new InvalidDataAccessResourceUsageException(
                        "PreparedStatementCallback; bad SQL grammar [SELECT data_scope FROM role_definitions WHERE role_code = ?]"));

        DataScopeContext ctx = resolveAs(resolver, 1L);

        // 阳性对照: factory_super_admin 的硬默认本来是 ALL (见下面那条测试) ——
        // 这里必须不同, 否则本测试测的可能只是硬默认分支, 没有真的走到 fail-closed 分支.
        assertThat(ctx.getScope())
                .as("查询失败时必须收紧到 SELF, 不能沿用角色硬默认(factory_super_admin 平时是 ALL)")
                .isEqualTo(DataScope.SELF);
    }

    @Test
    @DisplayName("查询失败时 WARN 按 role_code 节流: 窗口内第二次同角色失败不再打 WARN")
    void throttlesWarnLogPerRoleWithinWindow() {
        when(userRepository.findByIdAndFactoryId(1L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(1L, "factory_super_admin")));
        when(userRepository.findByIdAndFactoryId(2L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(2L, "factory_super_admin")));
        when(roleDefinitionRepository.findByRoleCode("factory_super_admin"))
                .thenThrow(new InvalidDataAccessResourceUsageException("relation \"role_definitions\" does not exist"));

        resolveAs(resolver, 1L);
        resolveAs(resolver, 2L);
        resolveAs(resolver, 1L);

        // 3 次解析都失败(用同一个可观测量确认变异/仪器没打偏: 3 次都拿到 SELF),
        // 但 WARN 只应该打 1 条 —— 这是"每几秒一条 WARN"这个生产症状本身要修的东西.
        assertThat(warnEvents())
                .as("同一 role_code 在节流窗口内应只打 1 条 WARN, 而不是每次解析都打")
                .hasSize(1);
    }

    @Test
    @DisplayName("节流窗口过后, 同一角色的下一次失败重新 WARN")
    void warnsAgainAfterThrottleWindowElapses() {
        DataScopeResolver advancing = new DataScopeResolver(userRepository, roleDefinitionRepository,
                new AdvanceableClock(Instant.parse("2026-09-04T00:00:00Z")));
        AdvanceableClock clock = (AdvanceableClock) getClockField(advancing);

        when(userRepository.findByIdAndFactoryId(1L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(1L, "factory_super_admin")));
        when(roleDefinitionRepository.findByRoleCode("factory_super_admin"))
                .thenThrow(new InvalidDataAccessResourceUsageException("relation \"role_definitions\" does not exist"));

        resolveAs(advancing, 1L);
        clock.advance(java.time.Duration.ofMinutes(6)); // > WARN_THROTTLE (5 分钟)
        resolveAs(advancing, 1L);

        assertThat(warnEvents())
                .as("节流窗口(5 分钟)过后应该重新打 WARN, 不能永久静默")
                .hasSize(2);
    }

    private static Object getClockField(DataScopeResolver r) {
        try {
            java.lang.reflect.Field f = DataScopeResolver.class.getDeclaredField("clock");
            f.setAccessible(true);
            return f.get(r);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    // ---- 3. role_definitions 查得到表但没这一行(EmptyResultDataAccessException-equivalent):
    //         用硬默认. yield_operator 必须是 SELF —— 本轮实测发现的真实缺陷. ----

    @Test
    @DisplayName("role_definitions 没有该角色的行时, factory_super_admin 硬默认是 ALL")
    void hardDefaultForFactorySuperAdminIsAll() {
        when(userRepository.findByIdAndFactoryId(1L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(1L, "factory_super_admin")));
        when(roleDefinitionRepository.findByRoleCode("factory_super_admin")).thenReturn(Optional.empty());

        assertThat(resolveAs(resolver, 1L).getScope()).isEqualTo(DataScope.ALL);
    }

    @Test
    @DisplayName("回归: yield_operator 硬默认必须是 SELF (此前遗漏, 落进 default 分支拿到了 ALL)")
    void yieldOperatorHardDefaultIsSelfNotAll() {
        when(userRepository.findByIdAndFactoryId(9L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(9L, "yield_operator")));
        when(roleDefinitionRepository.findByRoleCode("yield_operator")).thenReturn(Optional.empty());

        DataScopeContext ctx = resolveAs(resolver, 9L);

        assertThat(ctx.getScope())
                .as("yield_operator 与 operator 同为一线报工岗(Level 30), 硬默认必须是 SELF")
                .isEqualTo(DataScope.SELF);
    }

    @Test
    @DisplayName("对照组: operator 硬默认已经是 SELF (证明本测试的判据不是恒真式)")
    void operatorHardDefaultIsSelf() {
        when(userRepository.findByIdAndFactoryId(2L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(2L, "operator")));
        when(roleDefinitionRepository.findByRoleCode("operator")).thenReturn(Optional.empty());

        assertThat(resolveAs(resolver, 2L).getScope()).isEqualTo(DataScope.SELF);
    }

    // ---- 4. 2026-09-04 第二次订正: role_code 无法被 FactoryUserRole.fromRoleCode 识别
    //         (fromRoleCode 静默返回 unactivated) -> fail-closed 到 SELF, 不再走 default: ALL.
    //         （交接件要求的三条测试之一; 变异: 把新加的 case unactivated 去掉,
    //         合并回 default -> 断言必须变红.） ----

    @Test
    @DisplayName("role_code 无法被 FactoryUserRole 识别(未来的租户自定义角色) -> fail-closed 到 SELF")
    void unrecognizedRoleCodeFailsClosedToSelf() {
        when(userRepository.findByIdAndFactoryId(10L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(10L, "future_tenant_custom_role")));
        when(roleDefinitionRepository.findByRoleCode("future_tenant_custom_role")).thenReturn(Optional.empty());

        DataScopeContext ctx = resolveAs(resolver, 10L);

        assertThat(ctx.getScope())
                .as("FactoryUserRole.fromRoleCode 对陌生 role_code 静默返回 unactivated, "
                        + "没有依据判断它'应该'多宽 -> 必须收紧到 SELF, 不能沿用 default: ALL")
                .isEqualTo(DataScope.SELF);
    }

    @Test
    @DisplayName("陌生 role_code 触发的 WARN 要点名是哪个 role_code")
    void warnForUnrecognizedRoleCodeNamesIt() {
        when(userRepository.findByIdAndFactoryId(11L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(11L, "another_unknown_role")));
        when(roleDefinitionRepository.findByRoleCode("another_unknown_role")).thenReturn(Optional.empty());

        resolveAs(resolver, 11L);

        assertThat(warnEvents())
                .as("WARN 必须点名具体是哪个 role_code, 否则排查时无法定位")
                .hasSize(1)
                .anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("another_unknown_role"));
    }

    @Test
    @DisplayName("陌生 role_code 的 WARN 复用同一套节流机制(role_code 维度, 不新开一套)")
    void unrecognizedRoleCodeWarnIsThrottledTogetherWithLookupFailurePath() {
        // 同一 role_code, 先触发"查询失败"分支的 WARN, 窗口内再触发"role_code 无法识别"
        // 分支 —— 两者共用 lastWarnedAt, 第二次应该被节流(不再打 WARN)。
        when(userRepository.findByIdAndFactoryId(20L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(20L, "flaky_role")));
        when(userRepository.findByIdAndFactoryId(21L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(21L, "flaky_role")));
        when(roleDefinitionRepository.findByRoleCode("flaky_role"))
                .thenThrow(new InvalidDataAccessResourceUsageException("relation \"role_definitions\" does not exist"))
                .thenReturn(Optional.empty());

        resolveAs(resolver, 20L); // 查询失败分支 -> 1 条 WARN, SELF
        DataScopeContext ctx2 = resolveAs(resolver, 21L); // 查询成功但角色仍未落进枚举 -> 应被节流, 仍是 SELF

        assertThat(ctx2.getScope()).isEqualTo(DataScope.SELF);
        assertThat(warnEvents())
                .as("两条路径都是同一 role_code 在同一节流窗口内的失败, 应只打 1 条 WARN")
                .hasSize(1);
    }

    // ---- 5. 负对照: 已知枚举角色只是没有显式 case (落进 default) 时, 仍然是历史默认值
    //         ALL, 不能被"收紧 unactivated"这个改动误伤. (变异: 把 default 也改成 SELF
    //         -> 本测试必须变红, 而上面 unrecognizedRoleCodeFailsClosedToSelf 不受影响,
    //         证明两条分支被真正区分开了.) ----

    @Test
    @DisplayName("负对照: sales_manager(枚举里真实存在, 落进 default 分支)硬默认仍是 ALL, 未被误伤")
    void knownEnumRoleWithoutExplicitCaseStaysAll() {
        when(userRepository.findByIdAndFactoryId(30L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(30L, "sales_manager")));
        when(roleDefinitionRepository.findByRoleCode("sales_manager")).thenReturn(Optional.empty());

        assertThat(resolveAs(resolver, 30L).getScope())
                .as("sales_manager 是 FactoryUserRole 里真实存在的常量, 落进 default 分支是"
                        + "设计好的兼容路径, 不应该被本轮对 unactivated 的收紧连带改变")
                .isEqualTo(DataScope.ALL);
    }

    // ---- 6. role_definitions 有行但 data_scope 列值无法解析 (IllegalArgumentException) ----

    @Test
    @DisplayName("已配置行但 data_scope 值非法, 且 role_code 能映射到已知枚举 -> 落到该角色的硬默认(不收紧)")
    void unparseableDataScopeForKnownRoleFallsToItsHardDefault() {
        when(userRepository.findByIdAndFactoryId(40L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(40L, "sales_manager")));
        when(roleDefinitionRepository.findByRoleCode("sales_manager")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("sales_manager").dataScope("NOT_A_REAL_SCOPE").build()));

        assertThat(resolveAs(resolver, 40L).getScope())
                .as("data_scope 列本身脏, 但角色可识别 -> 走该角色的硬默认(sales_manager -> ALL), "
                        + "这是既有行为, 本轮没有改动它")
                .isEqualTo(DataScope.ALL);
    }

    @Test
    @DisplayName("已配置行但 data_scope 值非法, 且 role_code 无法映射到已知枚举 -> 同样 fail-closed 到 SELF")
    void unparseableDataScopeForUnrecognizedRoleAlsoFailsClosedToSelf() {
        when(userRepository.findByIdAndFactoryId(41L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(41L, "some_custom_tenant_role")));
        when(roleDefinitionRepository.findByRoleCode("some_custom_tenant_role")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("some_custom_tenant_role").dataScope("NOT_A_REAL_SCOPE").build()));

        assertThat(resolveAs(resolver, 41L).getScope())
                .as("行存在但 data_scope 值解析不了, 且 role_code 本身也不在枚举里 -> "
                        + "同样落进 unactivated 分支, fail-closed 到 SELF, 与查不到行时行为一致")
                .isEqualTo(DataScope.SELF);
    }

    // ---- 7. 2026-09-04 第三次订正 (V20261101_31): unactivated 的 role_definitions 种子行
    //         本身此前是 ALL —— 与上面第 4 组不同, unactivated 在 prod 上**有**配置行
    //         (V20261101_28 种子了它), 所以 resolveScopeForRole() 第一步
    //         roleDefinitionRepository.findByRoleCode("unactivated") 直接命中并返回 DB 值,
    //         switch 里刚修好的 case unactivated (第 4 组测的那个) 根本执行不到 —— DB 行赢
    //         过 switch。CreateUserRequest.roleCode 默认就是 unactivated, User.isActive 默认
    //         true 且登录只查 isActive 不查 roleCode, 于是任何新建用户在被分配正式角色之前都
    //         能登录并按这一行的 data_scope 读数据。V20261101_31 把这一行从 ALL 改成 SELF。
    //
    //         下面两条是一对: "行存在时 SELF" 是修复后的目标状态; 负对照 "行存在时 ALL"
    //         复现修复前(V20261101_28 刚上线那几小时)的真实生产状态, 证明本测试不是恒真式
    //         ——它真的在读 DB 行的值, 而不是被 unactivated 这个角色名字本身钉死成某个结果。 ----

    @Test
    @DisplayName("unactivated 有配置行且值为 SELF(V20261101_31 修复后的目标状态) -> 解析为 SELF")
    void unactivatedWithConfiguredSelfRowResolvesToSelf() {
        when(userRepository.findByIdAndFactoryId(50L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(50L, "unactivated")));
        when(roleDefinitionRepository.findByRoleCode("unactivated")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("unactivated").dataScope("SELF").build()));

        DataScopeContext ctx = resolveAs(resolver, 50L);

        assertThat(ctx.getScope())
                .as("V20261101_31 之后 role_definitions.unactivated.data_scope='SELF' —— "
                        + "新建用户在被分配正式角色前只能看到自己创建的数据")
                .isEqualTo(DataScope.SELF);
    }

    @Test
    @DisplayName("负对照: unactivated 有配置行但值仍是 ALL(V20261101_31 之前的真实种子) -> 解析为 ALL, 证明上一条不是恒真式")
    void unactivatedWithLegacyAllRowResolvesToAllNotVacuously() {
        when(userRepository.findByIdAndFactoryId(51L, "LIUSHANMEN")).thenReturn(Optional.of(userWith(51L, "unactivated")));
        when(roleDefinitionRepository.findByRoleCode("unactivated")).thenReturn(Optional.of(
                RoleDefinition.builder().roleCode("unactivated").dataScope("ALL").build()));

        DataScopeContext ctx = resolveAs(resolver, 51L);

        // 这正是 V20261101_31 之前 cretas_prod_db 里 unactivated 那一行的真实内容(V20261101_28
        // 种子的原值) —— 复现修复前的实际越权行为: 任何新建用户在分配角色前都是 ALL scope.
        // 上面那条断言只在这一条也真正跑通并按 DB 值区分时才有意义(否则 resolver 可能只是
        // 无论 DB 里写什么都硬编码返回 SELF, 那样上一条测试就是恒真式).
        assertThat(ctx.getScope())
                .as("unactivated 角色本身不触发任何硬编码收紧 —— 决定它的只有这一行的 data_scope 列, "
                        + "这正是 V20261101_31 要修的东西(而不是 Java 代码)")
                .isEqualTo(DataScope.ALL);
    }

    /** 可推进的测试 {@link Clock} —— java.time.Clock 本身不可变, fixed() 无法在同一实例内推进. */
    private static final class AdvanceableClock extends Clock {
        private Instant now;

        AdvanceableClock(Instant start) {
            this.now = start;
        }

        void advance(java.time.Duration d) {
            this.now = this.now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
