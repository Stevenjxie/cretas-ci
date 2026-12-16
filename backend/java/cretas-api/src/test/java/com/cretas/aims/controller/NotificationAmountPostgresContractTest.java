package com.cretas.aims.controller;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import({NotificationController.class, PriceVisibility.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class NotificationAmountPostgresContractTest {
    @MockBean PermissionService permissions;
    @Autowired NotificationController controller;
    @Autowired NotificationRepository rows;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = safeUrl();
        String bound = url.contains("stringtype=") ? url : url + (url.contains("?") ? "&" : "?") + "stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        // As in production (application-pg-prod.properties): a write outside a transaction is lost.
        registry.add("spring.datasource.hikari.auto-commit", () -> "false");
    }

    @Test
    void readCommitsOnlyReadStateAndAuditTime() throws Exception {
        String title = "采购单待审";
        String body = "PO-17 总额 ¥40,000.00";
        var user = reader("B825");
        Long id = rows.saveAndFlush(Notification.builder().factoryId("B825").userId(user.getId())
                .source("SYSTEM").title(title).content(body).build()).getId();
        String sql = "select * from notifications where id = ?";
        var before = jdbc.queryForMap(sql, id);
        assertThat(before).containsEntry("is_read", false).containsEntry("read_at", null);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user.getId(), "B825", user.getRoleCode());
        String base = "/api/mobile/B825/notifications";
        Long unknownId = rows.saveAndFlush(Notification.builder().factoryId("B825").userId(user.getId())
                .source("SYSTEM").title("库存提醒").content("总额 ¥40,000.00").build()).getId();
        var original = jdbc.queryForMap(sql, unknownId);
        var responseBytes = mvc.perform(get(base + "/" + unknownId)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(new ObjectMapper().readTree(responseBytes).required("data").required("content").asText())
                .isEqualTo("总额 按权限不显示");
        assertThat(jdbc.queryForMap(sql, unknownId)).isEqualTo(original);

        String detail = base + "/" + id;
        for (var request : List.of(get(base), get(base + "/recent"), get(detail), put(detail + "/read"))) {
            var response = mvc.perform(request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var data = new ObjectMapper().readTree(response.getContentAsByteArray()).required("data");
            // Timestamp fractions can also contain "40000". Check each returned message independently.
            assertThat(data.findValuesAsText("title")).contains(title);
            var messages = data.path("content").isArray() ? data.required("content") : data;
            assertThat(messages.findValuesAsText("content"))
                    .anySatisfy(content -> assertThat(content).contains("PO-17", "按权限不显示"))
                    .allSatisfy(content -> assertThat(content).doesNotContain("40,000", "40000"));
        }
        // Outside the controller transaction. BaseEntity.onUpdate also refreshes updated_at.
        var after = jdbc.queryForMap(sql, id);
        assertThat(after).containsEntry("is_read", true);
        assertThat(after.get("read_at")).isNotNull();
        assertThat(after.get("title").toString().getBytes(UTF_8)).isEqualTo(title.getBytes(UTF_8));
        assertThat(after.get("content").toString().getBytes(UTF_8)).isEqualTo(body.getBytes(UTF_8));
        for (String key : List.of("is_read", "read_at", "updated_at")) {
            before.remove(key);
            after.remove(key);
        }
        assertThat(after).isEqualTo(before);
    }

    private User reader(String factoryId) {
        var user = new User();
        tx.executeWithoutResult(status -> {
            Factory factory = new Factory();
            factory.setId(factoryId);
            factory.setName(factoryId);
            factory.setType(FactoryType.FACTORY);
            factory.setLevel(0);
            factory.setIsActive(true);
            factory.setManuallyVerified(false);
            factory.setAiWeeklyQuota(20);
            entityManager.persist(factory);
            user.setFactoryId(factoryId);
            user.setUsername(factoryId + "-reader");
            user.setPasswordHash("test-only");
            user.setRoleCode("warehouse_manager");
            user.setIsActive(true);
            entityManager.persist(user);
            entityManager.flush();
        });
        return user;
    }

    enum Viewer { NONE, SALES, AR_AP, PURCHASE }

    @ParameterizedTest
    @EnumSource(Viewer.class)
    void mixedPageAndIndividualReadsRespectEachGrant(Viewer viewer) throws Exception {
        String factory = "B836" + viewer.ordinal();
        User user = reader(factory);
        when(permissions.hasConfiguredPermission(any(User.class), eq(PriceSensitive.SALES), eq(Set.<String>of())))
                .thenReturn(viewer == Viewer.SALES);
        when(permissions.hasFreshFinanceRead(any(User.class))).thenReturn(viewer == Viewer.AR_AP);
        when(permissions.hasPermission(any(User.class), eq(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION)))
                .thenReturn(viewer == Viewer.AR_AP);
        when(permissions.hasPermission(any(User.class), eq("procurement:purchase_price:view")))
                .thenReturn(viewer == Viewer.PURCHASE);

        var titles = Map.of("采购单待审", Viewer.PURCHASE,
                "[提醒] 销售退货按发货价冲减, 与订单价不同", Viewer.SALES,
                "[严重] 发货应收挂账失败, 需补账", Viewer.AR_AP,
                "未分类提醒", Viewer.PURCHASE);
        String body = "PO-17 ¥40,000.00";
        for (String title : titles.keySet()) {
            rows.saveAndFlush(Notification.builder().factoryId(factory).userId(user.getId())
                    .source("SYSTEM").title(title).content(body).build());
        }
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, user.getId(), factory, user.getRoleCode());
        String base = "/api/mobile/" + factory + "/notifications";
        var mapper = new ObjectMapper();
        for (String path : List.of(base, base + "/recent")) {
            var bytes = mvc.perform(get(path).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            var data = mapper.readTree(bytes).required("data");
            var items = path.equals(base) ? data.required("content") : data;
            assertThat(items.findValuesAsText("title")).containsExactlyInAnyOrderElementsOf(titles.keySet());
            for (JsonNode item : items) {
                String title = item.required("title").asText();
                String expected = titles.get(title) == viewer ? body : "PO-17 按权限不显示";
                assertThat(item.required("content").asText()).as("%s %s %s", viewer, path, title).isEqualTo(expected);
                if (!path.equals(base)) continue;
                long id = item.required("id").asLong();
                String detail = base + "/" + id;
                for (var request : List.of(get(detail), put(detail + "/read"), put(detail + "/read"))) {
                    var result = mvc.perform(request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                            .andExpect(status().isOk()).andReturn();
                    var row = mapper.readTree(result.getResponse().getContentAsByteArray()).required("data");
                    assertThat(row.required("id").asLong()).isEqualTo(id);
                    assertThat(row.required("content").asText())
                            .as("%s %s %s", viewer, result.getRequest().getRequestURI(), title).isEqualTo(expected);
                }
                assertThat(rows.findById(id).orElseThrow().getContent()).isEqualTo(body);
            }
        }
    }

    private static String safeUrl() {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (url == null || url.isBlank() || !"true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"))) {
            throw new IllegalStateException("CRETAS_WORKFLOW_PG_URL and CRETAS_WORKFLOW_PG_VERIFY=true must be set together");
        }
        return DisposablePostgresTargetGuard.requireSafeUrl(url);
    }
}
