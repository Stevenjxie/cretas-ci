package com.cretas.aims.integration;

import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import com.cretas.aims.repository.intent.IntentFlywheelTurnRepository;
import com.cretas.aims.service.intent.flywheel.FlywheelTextProtector;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder;
import com.cretas.aims.service.execution.ClarificationChoiceReplyEntryContractTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 意图飞轮表 (Flyway V20261114_87) 在真 PostgreSQL 上:
 * <ul>
 *   <li>迁移可重放; CHECK 钉住「保密厂原文列必须为空」「丢文本的行导出列也为空」「反应与反应时间成对」;</li>
 *   <li>迁移建的列 = 实体映射的列 (名字与类型), 两份不漂;</li>
 *   <li>真 Hibernate + 真 Repository: 同会话最近几轮 / 按确认卡摘要找未判反应的那一轮。</li>
 * </ul>
 * 由 java-gate 的 postgres 分片执行 (清单 java-gate-pg-tests.txt)。
 */
@SpringBootTest(classes = IntentFlywheelTurnPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class IntentFlywheelTurnPostgresContractTest {

    private static final String MIGRATION = "db/flyway/V20261114_87__ai_intent_flywheel_turns.sql";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    static class Runtime {
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired IntentFlywheelTurnRepository turns;
    @Autowired JdbcTemplate jdbc;

    @Test
    void migrationReplaysAndItsChecksKeepRawTextOutOfSecretRows() throws Exception {
        inFreshSchema((st, schema) -> {
            String sql = new ClassPathResource(MIGRATION).getContentAsString(StandardCharsets.UTF_8);
            st.execute(sql);
            st.execute(sql);   // 重放不炸

            assertDoesNotThrow(() -> st.execute(insert("PLAIN", "'原文'", "'原文'", "NULL", "NULL")));
            assertDoesNotThrow(() -> st.execute(insert("REDACTED", "NULL", "'给客户A下五十斤卤鸭腿'", "NULL", "NULL")));
            assertDoesNotThrow(() -> st.execute(insert("TEXT_DROPPED", "NULL", "NULL", "NULL", "NULL")));
            assertThrows(SQLException.class, () -> st.execute(insert("REDACTED", "'给老张家下五十斤'", "'x'", "NULL", "NULL")),
                    "保密厂的行不能带原文");
            assertThrows(SQLException.class, () -> st.execute(insert("TEXT_DROPPED", "NULL", "'x'", "NULL", "NULL")),
                    "丢文本的行不能有导出文本");
            assertThrows(SQLException.class, () -> st.execute(insert("PLAIN", "'a'", "'a'", "'CONFIRMED'", "NULL")),
                    "反应和反应时间必须成对");
            assertThrows(SQLException.class, () -> st.execute(insert("PLAIN", "'a'", "'a'", "'LIKED'", "now()")),
                    "反应只收登记的值");
        });
    }

    @Test
    void migrationColumnsMatchTheEntityMapping() throws Exception {
        Map<String, String> hibernate = columns(null);
        Map<String, String>[] migrated = new Map[1];
        inFreshSchema((st, schema) -> {
            st.execute(new ClassPathResource(MIGRATION).getContentAsString(StandardCharsets.UTF_8));
            migrated[0] = columns(schema);
        });
        assertThat(migrated[0]).isNotEmpty();
        assertThat(migrated[0]).isEqualTo(hibernate);
    }

    @Test
    void shownPurposeHeldChoiceIsRecordedAsShowAndNotAsNone() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        FlywheelTextProtector protector = mock(FlywheelTextProtector.class);
        when(protector.protect(anyString(), anyString(), anyString()))
                .thenReturn(new FlywheelTextProtector.Protected(
                        IntentFlywheelTurn.SecrecyMode.TEXT_DROPPED, null, null, null, Map.of(), null));
        IntentFlywheelRecorder recorder = new IntentFlywheelRecorder(turns, protector, mapper);
        ReflectionTestUtils.invokeMethod(recorder, "setSynchronous", true);
        var sse = ClarificationChoiceReplyEntryContractTest.runPurposeHeldSse(recorder);
        assertThat(recorder.recordedCount()).isEqualTo(1);
        assertThat(sse.response().getSessionId()).isNotBlank();
        var stored = turns.findTop3ByFactoryIdAndUserIdAndSessionIdAndCreatedAtAfterOrderByIdDesc(
                sse.factoryId(), sse.userId(), sse.response().getSessionId(), LocalDateTime.now().minusMinutes(1));
        assertThat(stored).hasSize(1);
        var row = stored.getFirst();
        assertThat(row.getEntry()).isEqualTo(IntentFlywheelTurn.Entry.STREAM);
        assertThat(row.getFinalStatus()).isEqualTo(sse.response().getStatus());
        assertThat(row.getDecisionAction()).isEqualTo(IntentFlywheelTurn.Action.SHOW);
        assertThat(row.getDecidedIntentCode()).isNull();
        assertThat(row.getUserInput()).isNull();
        assertThat(row.getUserInputExport()).isNull();
        assertThat(row.getDecisionPath()).doesNotContain(sse.query());
        var original = mapper.valueToTree(sse.recognition().getDecisionTrace());
        assertThat(mapper.readTree(row.getDecisionPath()).path("python")).isEqualTo(original);
    }

    @Test
    void previewTokenMigrationsMatchJpaValidation() throws Exception {
        inFreshSchema((st, schema) -> {
            for (String resource : List.of(
                    "db/flyway/V20261028_75__intent_preview_token_atomic_confirmation.sql",
                    "db/flyway/V20261112_40__intent_preview_token_outcome_unknown.sql",
                    "db/flyway/V20261205_101__intent_preview_source_turn.sql")) {
                st.execute(new ClassPathResource(resource).getContentAsString(StandardCharsets.UTF_8));
            }
            var registry = new org.hibernate.boot.registry.StandardServiceRegistryBuilder()
                    .applySetting("hibernate.connection.driver_class", "org.postgresql.Driver")
                    .applySetting("hibernate.connection.url", DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")))
                    .applySetting("hibernate.connection.username", System.getenv("CRETAS_WORKFLOW_PG_USER"))
                    .applySetting("hibernate.connection.password", System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""))
                    .applySetting("hibernate.default_schema", schema)
                    .applySetting("hibernate.hbm2ddl.auto", "validate")
                    .build();
            try (var factory = new org.hibernate.boot.MetadataSources(registry)
                    .addAnnotatedClass(com.cretas.aims.entity.intent.IntentPreviewToken.class)
                    .buildMetadata().buildSessionFactory()) {
                assertThat(factory.isOpen()).isTrue();
            } finally {
                org.hibernate.boot.registry.StandardServiceRegistryBuilder.destroy(registry);
            }
        });
    }

    @Test
    void sourceTurnUpdateRequiresOwnerCardStatusAndMatchingIntent() {
        String factory = "QA-FW-" + UUID.randomUUID().toString().substring(0, 8);
        IntentFlywheelTurn row = turn(factory, "source-card", LocalDateTime.now(), null);
        row.setResponseIntentCode("ORDER_CREATE");
        row = turns.saveAndFlush(row);
        IntentFlywheelTurn notACard = turn(factory, "source-card", LocalDateTime.now(), null);
        notACard.setResponseIntentCode("ORDER_CREATE");
        notACard.setFinalStatus("COMPLETED");
        notACard = turns.saveAndFlush(notACard);
        LocalDateTime now = LocalDateTime.now();
        assertThat(confirmSource(row.getTurnId(), factory, 8L, "ORDER_CREATE", now)).isZero();
        assertThat(confirmSource(row.getTurnId(), factory + "X", 7L, "ORDER_CREATE", now)).isZero();
        // B600 N8: 本人的轮次也只认出了确认卡、且卡片意图与令牌意图一致的那一轮
        assertThat(confirmSource(row.getTurnId(), factory, 7L, "ORDER_DELETE", now)).isZero();
        assertThat(confirmSource(notACard.getTurnId(), factory, 7L, "ORDER_CREATE", now)).isZero();
        assertThat(confirmSource(row.getTurnId(), factory, 7L, "ORDER_CREATE", now)).isEqualTo(1);
        assertThat(confirmSource(row.getTurnId(), factory, 7L, "ORDER_CREATE", now)).isZero();
        assertThat(turns.findById(row.getId()).orElseThrow().getReaction()).isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        assertThat(turns.findById(notACard.getId()).orElseThrow().getReaction()).isNull();
    }

    /** B684: 无引用令牌找卡的 JPQL 在真 PostgreSQL 上: 只回本人本厂同意图、窗口内、未判 (或只判跳过) 的确认卡。 */
    @Test
    void unreferencedTokenCardLookupFiltersOwnerIntentWindowAndReactionOnPostgres() {
        String factory = "QA-FW-" + UUID.randomUUID().toString().substring(0, 8);
        LocalDateTime minted = LocalDateTime.now();
        IntentFlywheelTurn first = card(factory, 7L, "ORDER_CREATE", minted.minusMinutes(5), null);
        IntentFlywheelTurn second = card(factory, 7L, "ORDER_CREATE", minted.minusMinutes(1),
                IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED);
        // 都不该回: 别人 / 别厂 / 别意图 / 窗口外 / 已判 UNKNOWN / 已 CONFIRMED / 不是确认卡
        card(factory, 8L, "ORDER_CREATE", minted, null);
        card(factory + "X", 7L, "ORDER_CREATE", minted, null);
        card(factory, 7L, "ORDER_DELETE", minted, null);
        card(factory, 7L, "ORDER_CREATE", minted.minusMinutes(31), null);
        card(factory, 7L, "ORDER_CREATE", minted.minusMinutes(2), IntentFlywheelTurn.Reaction.UNKNOWN);
        card(factory, 7L, "ORDER_CREATE", minted.minusMinutes(3), IntentFlywheelTurn.Reaction.CONFIRMED);
        IntentFlywheelTurn notACard = turn(factory, "s-" + UUID.randomUUID(), minted, null);
        notACard.setFinalStatus("COMPLETED");
        notACard.setResponseIntentCode("ORDER_CREATE");
        turns.saveAndFlush(notACard);

        var two = unreferenced(factory, 7L, "ORDER_CREATE", minted, 2);
        assertThat(two).extracting(IntentFlywheelTurn::getId).containsExactly(second.getId(), first.getId());
        // ≥2 张候选: 调用方 (IntentFlywheelRecorder) 判 ambiguous 不落标; 只剩一张时才是唯一候选
        assertThat(turns.confirmSourceTurn(second.getTurnId(), factory, 7L, "ORDER_CREATE",
                List.of("WRITE_CONFIRM_REQUIRED", "NEED_CONFIRMATION"), IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                IntentFlywheelTurn.Reaction.CONFIRMED, "digest-b684", minted)).isEqualTo(1);
        IntentFlywheelTurn labelled = turns.findById(second.getId()).orElseThrow();
        assertThat(labelled.getConfirmDigest()).isEqualTo("digest-b684");
        assertThat(unreferenced(factory, 7L, "ORDER_CREATE", minted, 2))
                .extracting(IntentFlywheelTurn::getId).containsExactly(first.getId());
        assertThat(unreferenced(factory, 8L, "ORDER_CREATE", minted, 2)).hasSize(1);   // 别人只看到自己那张
        assertThat(unreferenced(factory, 9L, "ORDER_CREATE", minted, 2)).isEmpty();
    }

    private IntentFlywheelTurn card(String factory, long user, String intent, LocalDateTime at,
                                    IntentFlywheelTurn.Reaction reaction) {
        IntentFlywheelTurn t = turn(factory, "s-" + UUID.randomUUID(), at, null);
        t.setUserId(user);
        t.setResponseIntentCode(intent);
        t.setReaction(reaction);
        if (reaction != null) t.setReactedAt(at);
        return turns.saveAndFlush(t);
    }

    private List<IntentFlywheelTurn> unreferenced(String factory, Long user, String intent, LocalDateTime minted, int max) {
        return turns.findCardsForUnreferencedToken(factory, user, intent,
                List.of("WRITE_CONFIRM_REQUIRED", "NEED_CONFIRMATION"), IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                minted.minusMinutes(30), minted.plusMinutes(2), org.springframework.data.domain.PageRequest.of(0, max));
    }

    @Test
    void sourceTurnJudgedSkippedByAnInterveningSentenceCanStillBeConfirmed() {
        String factory = "QA-FW-" + UUID.randomUUID().toString().substring(0, 8);
        LocalDateTime now = LocalDateTime.now();
        IntentFlywheelTurn skipped = turn(factory, "skipped-card", now, null);
        skipped.setResponseIntentCode("ORDER_CREATE");
        skipped.setReaction(IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED);
        skipped.setReactionTurnId(UUID.randomUUID().toString());
        skipped.setReactedAt(now);
        skipped = turns.saveAndFlush(skipped);
        IntentFlywheelTurn movedOn = turn(factory, "skipped-card", now, null);
        movedOn.setResponseIntentCode("ORDER_CREATE");
        movedOn.setReaction(IntentFlywheelTurn.Reaction.UNKNOWN);
        movedOn.setReactedAt(now);
        movedOn = turns.saveAndFlush(movedOn);

        assertThat(confirmSource(skipped.getTurnId(), factory, 7L, "ORDER_CREATE", now)).isEqualTo(1);
        assertThat(confirmSource(movedOn.getTurnId(), factory, 7L, "ORDER_CREATE", now)).isZero();
        IntentFlywheelTurn after = turns.findById(skipped.getId()).orElseThrow();
        assertThat(after.getReaction()).isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        assertThat(after.getReactionTurnId()).isNull();
        assertThat(turns.findById(movedOn.getId()).orElseThrow().getReaction()).isEqualTo(IntentFlywheelTurn.Reaction.UNKNOWN);
    }

    private int confirmSource(String turnId, String factory, Long userId, String intentCode, LocalDateTime at) {
        return turns.confirmSourceTurn(turnId, factory, userId, intentCode,
                List.of("WRITE_CONFIRM_REQUIRED", "NEED_CONFIRMATION"), IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                IntentFlywheelTurn.Reaction.CONFIRMED, null, at);
    }

    private List<IntentFlywheelTurn> confirmable(String factory, String digest) {
        return turns.findConfirmableByDigest(factory, digest, IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED,
                org.springframework.data.domain.PageRequest.of(0, 1));
    }

    @Test
    void repositoryQueriesRunOnPostgres() {
        String factory = "QA-FW-" + UUID.randomUUID().toString().substring(0, 8);
        LocalDateTime now = LocalDateTime.now();
        IntentFlywheelTurn first = turn(factory, "sess", now.minusMinutes(2), "dg-1");
        IntentFlywheelTurn second = turn(factory, "sess", now.minusMinutes(1), null);
        IntentFlywheelTurn otherSession = turn(factory, "other", now, "dg-1");
        turns.saveAll(List.of(first, second, otherSession));

        List<IntentFlywheelTurn> recent = turns.findTop3ByFactoryIdAndUserIdAndSessionIdAndCreatedAtAfterOrderByIdDesc(
                factory, 7L, "sess", now.minusMinutes(30));
        assertThat(recent).extracting(IntentFlywheelTurn::getTurnId).containsExactly(second.getTurnId(), first.getTurnId());

        assertThat(confirmable(factory, "dg-1"))
                .extracting(IntentFlywheelTurn::getTurnId).containsExactly(otherSession.getTurnId());
        otherSession.setReaction(IntentFlywheelTurn.Reaction.CONFIRMED);
        otherSession.setReactedAt(now);
        turns.save(otherSession);
        assertThat(confirmable(factory, "dg-1"))
                .extracting(IntentFlywheelTurn::getTurnId).containsExactly(first.getTurnId());
        // B600 N7: 被中间插句判成「跳过」的卡片轮仍可确认; 已确认的不再出现
        first.setReaction(IntentFlywheelTurn.Reaction.CONFIRM_SKIPPED);
        first.setReactedAt(now);
        turns.save(first);
        assertThat(confirmable(factory, "dg-1"))
                .extracting(IntentFlywheelTurn::getTurnId).containsExactly(first.getTurnId());
        first.setReaction(IntentFlywheelTurn.Reaction.CONFIRMED);
        turns.save(first);
        assertThat(confirmable(factory, "dg-1")).isEmpty();
        assertThat(turns.findById(first.getId()).orElseThrow().getConfidence()).isEqualByComparingTo("0.5500");
    }

    private static IntentFlywheelTurn turn(String factory, String session, LocalDateTime at, String digest) {
        IntentFlywheelTurn t = new IntentFlywheelTurn();
        t.setTurnId(UUID.randomUUID().toString());
        t.setFactoryId(factory);
        t.setUserId(7L);
        t.setSessionId(session);
        t.setEntry(IntentFlywheelTurn.Entry.NORMAL);
        t.setInputKind(IntentFlywheelTurn.InputKind.TEXT);
        t.setCatalogVersion("fic-sha256:test");
        t.setSecrecyMode(IntentFlywheelTurn.SecrecyMode.REDACTED);
        t.setUserInputExport("给客户A下五十斤卤鸭腿");
        t.setDecisionSource("LUNA");
        t.setDecisionAction(IntentFlywheelTurn.Action.SHOW);
        t.setConfidence(new BigDecimal("0.5500"));
        t.setFinalStatus("WRITE_CONFIRM_REQUIRED");
        t.setConfirmDigest(digest);
        t.setCreatedAt(at);
        return t;
    }

    private static String insert(String mode, String raw, String export, String reaction, String reactedAt) {
        return "INSERT INTO ai_intent_flywheel_turns (turn_id, factory_id, entry, input_kind, catalog_version,"
                + " secrecy_mode, user_input, user_input_export, decision_source, decision_action, final_status,"
                + " reaction, reacted_at) VALUES ('" + UUID.randomUUID() + "', 'F1', 'NORMAL', 'TEXT', 'fic', '" + mode
                + "', " + raw + ", " + export + ", 'LUNA', 'DIRECT', 'COMPLETED', " + reaction + ", " + reactedAt + ")";
    }

    /** 列名 → 类型 (udt_name, 字符型带长度); schema 为 null = Hibernate 建在 public 里的那张。 */
    private Map<String, String> columns(String schema) {
        Map<String, String> out = new TreeMap<>();
        jdbc.query("SELECT column_name, udt_name, character_maximum_length, is_nullable FROM information_schema.columns"
                        + " WHERE table_name = 'ai_intent_flywheel_turns' AND table_schema = ?",
                (ResultSet rs) -> {
                    Object len = rs.getObject(3);
                    out.put(rs.getString(1), rs.getString(2) + (len == null ? "" : "(" + len + ")") + " " + rs.getString(4));
                }, schema == null ? "public" : schema);
        return out;
    }

    interface SchemaWork {
        void run(Statement st, String schema) throws Exception;
    }

    private static void inFreshSchema(SchemaWork work) throws Exception {
        String schema = "fw_" + UUID.randomUUID().toString().replace("-", "");
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement st = connection.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
            st.execute("SET search_path TO " + schema);
            work.run(st, schema);
        } finally {
            try (Connection connection = DriverManager.getConnection(url, user, password);
                 Statement st = connection.createStatement()) {
                st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }
}
