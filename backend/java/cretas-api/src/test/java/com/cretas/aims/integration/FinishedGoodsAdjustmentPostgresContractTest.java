package com.cretas.aims.integration;

import com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.datasource.hikari.data-source-properties.stringtype=unspecified"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({SalesServiceImpl.class, com.cretas.aims.service.production.PendingProductionCost.class, FinishedGoodsRecallGuard.class})
@MockBean({ArApService.class, ProductPackagingSpecService.class, WarehouseLocationCatalog.class,
        WarehouseResolver.class, SalesOrderSuppliedMaterialRequirementService.class,
        OperationalQuoteOrderGuard.class, ProductionCostConsistency.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinishedGoodsAdjustmentPostgresContractTest {
    private static final String FACTORY = "QA-B776";
    private static final String SKU = "QA-SKU";
    @Autowired EntityManager em;
    @Autowired SalesService sales;
    private FinishedGoodsBatch batch;
    private Long operatorId;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        FinishedGoodsVoidPostgresContractTest.database(registry);
    }

    @BeforeEach
    void shippedBatchWithOneLeft() {
        assertThat(em.createNativeQuery("select version()").getSingleResult().toString()).startsWith("PostgreSQL");
        Factory factory = new Factory();
        factory.setId(FACTORY);
        factory.setName(FACTORY);
        em.persist(factory);
        User operator = new User();
        operator.setFactoryId(FACTORY);
        operator.setUsername(FACTORY);
        operator.setPasswordHash("unused-test-fixture");
        em.persist(operator);
        operatorId = operator.getId();
        ProductType product = new ProductType();
        product.setId(SKU);
        product.setFactoryId(FACTORY);
        product.setCode(SKU);
        product.setName(SKU);
        product.setUnit("盒");
        product.setCreatedBy(operatorId);
        em.persist(product);
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(FACTORY);
        warehouse.setCode("WH-LOG");
        warehouse.setName("物流仓");
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        em.persist(warehouse);
        batch = new FinishedGoodsBatch();
        batch.setFactoryId(FACTORY);
        batch.setWarehouseId(warehouse.getId());
        batch.setProductTypeId(SKU);
        batch.setBatchNumber("QA-B776-01");
        batch.setUnit("盒");
        batch.setProducedQuantity(BigDecimal.TEN);
        batch.setShippedQuantity(BigDecimal.valueOf(9));
        em.persist(batch);
    }

    @Test
    void stocktakeRestoresAndExhaustsTheSameSellableLot() {
        assertThat(sales.getAvailableBatches(FACTORY, SKU)).extracting(FinishedGoodsBatch::getId)
                .containsExactly(batch.getId());
        adjust(-1, "DEPLETED", 0);
        adjust(1, "AVAILABLE", 1);
        adjust(-1, "DEPLETED", 0);
    }

    @Test
    void recalledStockStaysIsolated() {
        adjust(-1, "DEPLETED", 0);
        FinishedGoodsRecallFixture.linkFrozenStock(em, FACTORY, batch.getId());
        adjust(1, "DEFECTIVE", 1);
    }

    @Test
    void adjustmentCannotReleaseInspectionOrDepleteReservedStock() {
        batch.setReservedQuantity(BigDecimal.ONE);
        batch.setShippedQuantity(BigDecimal.valueOf(8));
        adjust(-1, "AVAILABLE", 0);
        batch.setStatus("PENDING_INSPECTION");
        adjust(1, "PENDING_INSPECTION", 1);
    }

    private void adjust(int delta, String status, int available) {
        em.flush();
        em.clear();
        sales.adjustFinishedGoodsQuantity(FACTORY, batch.getId(), new AdjustFinishedGoodsRequest(
                BigDecimal.valueOf(delta), "盘点", AdjustFinishedGoodsRequest.ReferenceType.STOCKTAKE), operatorId);
        em.flush();
        em.clear();
        batch = em.find(FinishedGoodsBatch.class, batch.getId());
        assertThat(batch.getStatus()).isEqualTo(status);
        assertThat(batch.getAvailableQuantity()).isEqualByComparingTo(BigDecimal.valueOf(available));
        var pool = sales.getAvailableBatches(FACTORY, SKU);
        if (available > 0 && "AVAILABLE".equals(status)) {
            assertThat(pool).extracting(FinishedGoodsBatch::getId).containsExactly(batch.getId());
        } else {
            assertThat(pool).isEmpty();
        }
    }
}
