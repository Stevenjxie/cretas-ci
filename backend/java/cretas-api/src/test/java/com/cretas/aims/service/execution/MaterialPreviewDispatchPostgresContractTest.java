package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchConsumeTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchReserveTool;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.quality.QcReleaseRecord;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.factory.impl.FactoryMaterialRequisitionServiceImpl;
import com.cretas.aims.ai.tool.impl.material.MaterialUpdateTool;
import com.cretas.aims.dto.material.UpdateMaterialBatchRequest;
import org.springframework.test.util.ReflectionTestUtils;
import static com.cretas.aims.entity.enums.MaterialBatchStatus.*;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.impl.PreviewTokenServiceImpl;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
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
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = MaterialPreviewDispatchPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@Transactional
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class MaterialPreviewDispatchPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import(PreviewTokenServiceImpl.class)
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
    @Autowired MaterialBatchRepository stocks;
    @Autowired MaterialConsumptionRepository consumption;
    @Autowired ProductionPlanBatchUsageRepository usages;
    @Autowired PreviewTokenService tokens;
    @Autowired com.cretas.aims.repository.quality.QcReleaseRecordRepository qc;
    @Autowired com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository timeLimits;

    private static final String KEY = "statusBeforeDepleted";

    private MaterialBatchService service(MaterialBatchStatus initial) {
        seed(initial);
        var fixture = new MaterialPreviewDispatchContractTest();
        fixture.setUp();
        var tool = new MaterialUpdateTool();
        fixture.wireDatabase(tool, stocks, consumption, usages, tokens);
        var service = (MaterialBatchService) ReflectionTestUtils.getField(tool, "materialBatchService");
        wireQc(service);
        return service;
    }

    private void wireQc(Object service) {
        ReflectionTestUtils.setField(service, "qcReleaseRecordRepository", qc);
        ReflectionTestUtils.setField(service, "processTimeLimitEventRepository", timeLimits);
    }

    private MaterialBatch read(MaterialBatchStatus status, boolean marked) {
        em.flush();
        em.clear();
        var batch = stocks.findById("B").orElseThrow();
        assertThat(batch.getStatus()).isEqualTo(status);
        assertThat(batch.getCustomFields()).containsEntry("other", "keep");
        if (marked) assertThat(batch.getCustomFields()).containsEntry(KEY, "FROZEN");
        else assertThat(batch.getCustomFields()).doesNotContainKey(KEY);
        return batch;
    }

    private void roundTrip(MaterialBatchStatus initial, boolean reject) {
        var service = service(initial);
        var update = new UpdateMaterialBatchRequest();
        if (initial == AVAILABLE) {
            update.setCustomFields(Map.of(KEY, "FROZEN"));
            service.updateMaterialBatch("F006", "B", update);
            read(AVAILABLE, false);
        }
        service.reserveBatchMaterial("F006", "B", BigDecimal.TEN, "P");
        read(DEPLETED, initial == FROZEN);
        update.setCustomFields(Map.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.updateMaterialBatch("F006", "B", update))
                .isInstanceOf(com.cretas.aims.exception.BusinessException.class)
                .hasMessageContaining("只能修改可用状态的批次");
        read(DEPLETED, initial == FROZEN);
        if (reject) {
            var record = new QcReleaseRecord();
            record.setFactoryId("F006");
            record.setTargetType(QcReleaseRecord.TargetType.RAW_MATERIAL_BATCH);
            record.setTargetId("B");
            record.setDecision(QcReleaseRecord.Decision.REJECTED);
            record.setConclusion("failed");
            record.setReleasedBy(42L);
            record.setReleasedAt(java.time.LocalDateTime.now());
            em.persist(record);
            em.flush();
        }
        var preview = service.previewChange("F006", "B", MaterialBatchService.PreviewOperation.RELEASE,
                BigDecimal.TEN, "P", 42L, null, null);
        read(DEPLETED, initial == FROZEN);
        service.releaseBatchReservation("F006", "B", BigDecimal.TEN, "P");
        var restored = read(reject ? DEFECTIVE : initial, false);
        assertThat(((Map<?, ?>) preview.get("newValues")).get("status")).isEqualTo(restored.getStatus());
        assertStock(0, 0, 0);
    }

    @Test void frozenRelease() { roundTrip(FROZEN, false); }
    @Test void availableRelease() { roundTrip(AVAILABLE, false); }
    @Test void rejectionOverridesFrozen() { roundTrip(FROZEN, true); }

    @Test
    void finalConsumptionCanItselfDepleteFrozenStock() {
        var service = service(FROZEN);
        // Fully reserved before the consumption call, still carrying the physical status.
        read(FROZEN, false).setReservedQuantity(BigDecimal.TEN);
        service.consumeBatchMaterial("F006", "B", BigDecimal.TEN, "P", 42L);
        assertThat(read(DEPLETED, true).getUsedQuantity()).isEqualByComparingTo("10");
    }

    @Test
    void consumptionAndPartialReturn() {
        var service = service(FROZEN);
        service.reserveBatchMaterial("F006", "B", BigDecimal.TEN, "P");
        service.consumeBatchMaterial("F006", "B", BigDecimal.TEN, "P", 42L);
        var depleted = read(DEPLETED, true);
        assertThat(depleted.getUsedQuantity()).isEqualByComparingTo("10");
        var returns = new FactoryMaterialRequisitionServiceImpl(null, null, null, null, null, stocks, null, null);
        wireQc(returns);
        ReflectionTestUtils.invokeMethod(returns, "restoreBatchUsedQuantity", "F006", depleted, null, BigDecimal.ONE);
        assertThat(read(FROZEN, false).getUsedQuantity()).isEqualByComparingTo("9");
    }

    @Test
    void manualExitClearsMarker() {
        var service = service(FROZEN);
        service.reserveBatchMaterial("F006", "B", BigDecimal.TEN, "P");
        read(DEPLETED, true).setStatus(AVAILABLE);
        read(AVAILABLE, false);
    }

    @Test
    void reserveThenConsume() {
        seed(AVAILABLE);
        assertStock(0, 0, 0);
        execute(new MaterialBatchReserveTool(), 3, 0, 0);
        assertStock(3, 0, 0);
        execute(new MaterialBatchConsumeTool(), 2, 3, 0);
        assertStock(1, 2, 1);
        var plan = usages.findByProductionPlanIdAndMaterialBatchId("P", "B").orElseThrow();
        assertThat(plan.getReservedQuantity()).isEqualByComparingTo("1");
        assertThat(plan.getUsedQuantity()).isEqualByComparingTo("2");
    }

    private void seed(MaterialBatchStatus initial) {
        // The update DTO resolves lazy type and actor associations. The plan is a test double.
        jdbc.execute("set local session_replication_role = replica");
        jdbc.update("INSERT INTO users (id, factory_id, username, password_hash, is_active, created_at, updated_at) "
                + "VALUES (42, 'F006', 'batch-test', 'unused', true, now(), now())");
        var type = new com.cretas.aims.entity.RawMaterialType();
        type.setId("M");
        type.setFactoryId("F006");
        type.setCode("M");
        type.setName("牛肉");
        type.setUnit("kg");
        em.persist(type);
        var stock = new MaterialBatch();
        stock.setId("B");
        stock.setBatchNumber("LOT-798");
        stock.setFactoryId("F006");
        stock.setWarehouseId("W");
        stock.setMaterialTypeId("M");
        stock.setReceiptDate(LocalDate.now());
        stock.setCreatedBy(42L);
        stock.setQuantityUnit("kg");
        stock.setReceiptQuantity(BigDecimal.TEN);
        stock.setUnitPrice(BigDecimal.ONE);
        stock.setStatus(initial);
        stock.getCustomFields().put("other", "keep");
        em.persist(stock);
        em.flush();
        em.clear();
    }

    private void execute(ToolExecutor tool, int quantity, int reserved, int used) {
        var fixture = new MaterialPreviewDispatchContractTest();
        fixture.setUp();
        fixture.wireDatabase(tool, stocks, consumption, usages, tokens);
        var params = Map.<String, Object>of("batchId", "B", "productionPlanId", "P", "quantity", quantity);
        var result = fixture.call(tool, true, params);
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("PREVIEW");
        assertStock(reserved, used, 0);
        var action = result.getConfirmableAction();
        var proof = new com.cretas.aims.ai.tool.gateway.ConfirmationProof(
                action.getConfirmToken(), action.getCommandDigest(), action.getExpiresAt());
        var confirmed = fixture.confirm(proof);
        assertThat(confirmed.getStatus()).as(confirmed.getMessage()).isEqualTo("SUCCESS");
        assertThat(fixture.confirm(proof).getStatus()).isNotEqualTo("SUCCESS");
    }

    private void assertStock(int reserved, int used, int rows) {
        em.flush();
        em.clear();
        var persisted = stocks.findByIdAndFactoryId("B", "F006").orElseThrow();
        assertThat(persisted.getReservedQuantity()).isEqualByComparingTo(BigDecimal.valueOf(reserved));
        assertThat(persisted.getUsedQuantity()).isEqualByComparingTo(BigDecimal.valueOf(used));
        assertThat(persisted.getCurrentQuantity()).isEqualByComparingTo(BigDecimal.valueOf(10 - reserved - used));
        assertThat(consumption.count()).isEqualTo(rows);
        assertThat(usages.count()).isEqualTo(reserved == 0 ? 0 : 1);
    }
}
