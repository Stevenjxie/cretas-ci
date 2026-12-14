package com.cretas.aims.repository;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialBatchAdjustment;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.finance.AccountingPeriodRepository;
import com.cretas.aims.repository.inventory.InventoryLedgerSnapshotRepository;
import com.cretas.aims.service.inventory.impl.InventoryLedgerServiceImpl;
import com.cretas.aims.service.inventory.TradeJpaQueryTestSupport;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create",
        "spring.flyway.enabled=false", "spring.sql.init.mode=never"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InventoryLedgerHistoryPostgresContractTest extends TradeJpaQueryTestSupport {
    @Autowired EntityManager em;
    @Autowired InventoryLedgerSnapshotRepository snapshots;
    @Autowired RawMaterialTypeRepository materials;
    @Autowired AccountingPeriodRepository periods;
    @Autowired MaterialBatchRepository batches;

    @Test
    void giftAdjustmentDoesNotChangeOriginalInboundOrDoubleCount() {
        assertThat(em.createNativeQuery("SELECT version()").getSingleResult().toString()).startsWith("PostgreSQL");
        var owner = FactoryCatalogJpaFixtures.seed(em).first();
        var material = new RawMaterialType();
        material.setId("LEDGER-GIFT-MAT"); material.setFactoryId("F006"); material.setCreatedBy(owner);
        material.setCode("LEDGER-GIFT-MAT"); material.setName("gift"); material.setUnit("kg");
        em.persist(material);
        var batch = new MaterialBatch();
        batch.setId("LEDGER-GIFT"); batch.setBatchNumber("LEDGER-GIFT"); batch.setFactoryId("F006");
        batch.setMaterialTypeId(material.getId()); batch.setSupplierId("SUP-F006"); batch.setCreatedBy(owner);
        batch.setWarehouseId("WH-TEST");
        batch.setReceiptDate(LocalDate.now()); batch.setReceiptQuantity(new BigDecimal("10"));
        batch.setOriginalReceiptQuantity(new BigDecimal("10")); batch.setQuantityUnit("kg");
        batch.setUnitPrice(BigDecimal.ZERO); batch.setUsedQuantity(BigDecimal.ZERO); batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setSourceDocType("FREE_GIFT"); batch.setStatus(MaterialBatchStatus.AVAILABLE);
        em.persist(batch); em.flush();
        batch.setReceiptQuantity(new BigDecimal("11"));
        var adjustment = new MaterialBatchAdjustment();
        adjustment.setId("LEDGER-GIFT-ADJ"); adjustment.setMaterialBatchId(batch.getId());
        adjustment.setAdjustmentType("correction"); adjustment.setQuantityBefore(BigDecimal.TEN);
        adjustment.setAdjustmentQuantity(BigDecimal.ONE); adjustment.setQuantityAfter(new BigDecimal("11"));
        adjustment.setReason("fixture"); adjustment.setAdjustmentTime(LocalDateTime.now()); adjustment.setAdjustedBy(owner);
        em.persist(adjustment); em.flush(); em.clear();
        var ledger = new InventoryLedgerServiceImpl(snapshots, materials, periods, batches);
        ReflectionTestUtils.setField(ledger, "em", em);
        var line = ledger.getLedger("F006", LocalDate.now(), LocalDate.now(), "LEDGER-GIFT-MAT").get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("10");
        assertThat(line.getAdjustQty()).isEqualByComparingTo("1");
        assertThat(line.getClosingQty()).isEqualByComparingTo("11");
    }
}
