package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.controller.material.MaterialAbacaController;
import com.cretas.aims.dto.material.CreateAbacaQuantityLogRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.material.AbacaQuantityLogService;
import com.cretas.aims.utils.SecurityUtils;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = AbacaBatchScopePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class AbacaBatchScopePostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({AbacaQuantityLogService.class, AbacaWeightLogTool.class})
    static class Runtime { }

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

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired AbacaQuantityLogService service;
    @Autowired AbacaWeightLogTool tool;
    private MaterialAbacaController controller;
    private final String own = UUID.randomUUID().toString();
    private final String foreign = UUID.randomUUID().toString();
    private final String missing = UUID.randomUUID().toString();

    @BeforeEach
    void seed() {
        controller = new MaterialAbacaController(service);
        jdbc.update("delete from abaca_quantity_log");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            // Only fixtures omit unrelated factory, warehouse and user parents.
            jdbc.execute("set local session_replication_role = replica");
            batch("A", own);
            batch("B", foreign);
        });
    }

    private void batch(String factory, String id) {
        var type = new RawMaterialType();
        type.setId(id);
        type.setFactoryId(factory);
        type.setCode(id);
        type.setName(id);
        type.setUnit("kg");
        type.setIsAbacaPackaging(true);
        em.persist(type);
        var stock = new MaterialBatch();
        stock.setId(id);
        stock.setBatchNumber("LOT-" + id);
        stock.setFactoryId(factory);
        stock.setWarehouseId("W");
        stock.setMaterialTypeId(id);
        stock.setReceiptDate(LocalDate.now());
        stock.setCreatedBy(42L);
        stock.setQuantityUnit("kg");
        stock.setReceiptQuantity(BigDecimal.TEN);
        stock.setUnitPrice(BigDecimal.ONE);
        em.persist(stock);
    }

    private CreateAbacaQuantityLogRequest request(String id, boolean explicit) {
        var req = new CreateAbacaQuantityLogRequest();
        req.setMaterialBatchId(id);
        if (explicit) req.setRawMaterialTypeId(own);
        req.setActualWeight(BigDecimal.ONE);
        req.setUnit("kg");
        req.setWeighingMethod("SCALE");
        return req;
    }

    private void rows(int expected) {
        assertThat(jdbc.queryForObject("select count(*) from abaca_quantity_log", Long.class))
                .isEqualTo((long) expected);
        assertThat(jdbc.queryForObject("select count(*) from abaca_quantity_log where factory_id = 'A' " +
                "and material_batch_id = ? and raw_material_type_id = ?", Long.class, own, own))
                .isEqualTo((long) expected);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void controllerRejectsForeignAndMissing(boolean explicit) {
        try (var ignored = SecurityUtils.trustedUserIdScope(42L)) {
            for (String id : List.of(foreign, missing)) {
                assertThatThrownBy(() -> controller.create("A", request(id, explicit)))
                        .isInstanceOf(BusinessException.class).hasMessage("批次不存在");
                rows(0);
            }
            controller.create("A", request(own, explicit));
            rows(1);
            var byNumber = request(null, false);
            byNumber.setBatchNumber("LOT-" + own);
            controller.create("A", byNumber);
            rows(2);
        }
    }

    @Test
    void mixedBatchRollsBackFirstSaveOutsideTestTransaction() {
        try (var ignored = SecurityUtils.trustedUserIdScope(42L)) {
            assertThatThrownBy(() -> controller.createBatch("A", List.of(request(own, true), request(foreign, true))))
                    .isInstanceOf(BusinessException.class).hasMessage("批次不存在");
            rows(0);
            controller.createBatch("A", List.of(request(own, true), request(own, false)));
            rows(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void toolPreviewAndExecute(boolean explicit) {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "A", "factory_super_admin");
        Map<String, Object> context = Map.of("userId", 42L, ToolRbacGuard.SUBJECT_KEY, actor);
        var params = new HashMap<String, Object>();
        params.put("actualWeight", 1);
        if (explicit) params.put("rawMaterialTypeId", own);
        for (String id : List.of(foreign, missing)) {
            // The tool resolves only batchNumber and rebuilds the DTO. Also exercise
            // both service entry points directly with a stale or untrusted resolved ID.
            params.put("materialBatchId", id);
            params.put("batchNumber", "LOT-" + id);
            String message = "批次 'LOT-" + id + "' 不存在 (工厂 A)";
            assertThatThrownBy(() -> tool.doPreview("A", params, context))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
            assertThatThrownBy(() -> tool.doExecute("A", params, context))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
            assertThatThrownBy(() -> service.preview("A", 42L, request(id, explicit), "LOT-" + own))
                    .isInstanceOf(BusinessException.class).hasMessage("批次不存在");
            assertThatThrownBy(() -> service.create("A", 42L, request(id, explicit)))
                    .isInstanceOf(BusinessException.class).hasMessage("批次不存在");
            rows(0);
        }
        params.put("materialBatchId", own);
        params.put("batchNumber", "LOT-" + own);
        assertThat(tool.doPreview("A", params, context)).isNotEmpty();
        rows(0);
        tool.doExecute("A", params, context);
        rows(1);
    }
}
