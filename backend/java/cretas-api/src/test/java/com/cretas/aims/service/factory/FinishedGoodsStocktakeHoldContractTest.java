package com.cretas.aims.service.factory;

import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.factory.impl.FactoryStocktakeServiceImpl;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.quality.release.QcReleaseBlocker;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FinishedGoodsStocktakeHoldContractTest {
    private final FactoryStocktakeRepository stocktakes = mock(FactoryStocktakeRepository.class);
    private final FinishedGoodsBatchRepository goods = mock(FinishedGoodsBatchRepository.class);
    private final FinishedGoodsAdjustmentLogRepository adjustments = mock(FinishedGoodsAdjustmentLogRepository.class);
    private final FinishedGoodsRecallGuard recall = mock(FinishedGoodsRecallGuard.class);
    private final ProductionBatchRepository production = mock(ProductionBatchRepository.class);
    private final QcReleaseBlocker deviations = mock(QcReleaseBlocker.class);
    private final QcReleaseService release = new QcReleaseService(null, null, null, null, null);
    private final FactoryStocktakeServiceImpl service = new FactoryStocktakeServiceImpl(
            stocktakes, null, null, null, goods, adjustments, null, null, null, null, production);

    @ParameterizedTest
    @CsvSource({
            "false, 0, 0, AVAILABLE",
            "false, 0, 1, PENDING_INSPECTION",
            "false, 1, 0, DEFECTIVE",
            "true,  0, 0, DEFECTIVE"
    })
    void gainRestoresPhysicalStockButRespectsHolds(boolean recalled, long failed, long open, String expected) {
        ReflectionTestUtils.setField(service, "finishedGoodsRecallGuard", recall);
        ReflectionTestUtils.setField(service, "qcReleaseService", release);
        release.setProductionBatchRepo(production);
        ReflectionTestUtils.setField(release, "releaseBlocker", deviations);
        FactoryStocktake task = new FactoryStocktake();
        task.setStatus(FactoryStocktake.Status.APPROVED);
        task.setInventoryScope(FactoryStocktake.InventoryScope.FINISHED_GOODS);
        FactoryStocktakeItem item = new FactoryStocktakeItem();
        item.setFinishedGoodsBatchId("FG");
        item.setSystemQty(BigDecimal.ZERO);
        item.setActualQty(BigDecimal.ONE);
        task.getItems().add(item);
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId("FG");
        batch.setFactoryId("F");
        batch.setProductionPlanId("P");
        batch.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        batch.setProducedQuantity(BigDecimal.TEN);
        batch.setShippedQuantity(BigDecimal.TEN);
        when(stocktakes.findByIdAndFactoryIdForUpdate("S", "F")).thenReturn(Optional.of(task));
        when(goods.findStocktakeBatchForUpdate("FG", "F")).thenReturn(Optional.of(batch));
        when(recall.staysDefectiveOnRestore(batch)).thenReturn(recalled);
        if (failed > 0) {
            when(production.countUnclearedNotScrappedInPlans("F", Set.of("P"), "#NO-PREFIX#")).thenReturn(failed);
        }
        if (open > 0) {
            when(deviations.openDeviationsForFinishedGoods("F", batch)).thenReturn(open);
        }

        service.apply("S", "F", 1L);

        verify(goods).save(batch);
        assertThat(batch.physicalBalance()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(batch.getStatus()).isEqualTo(expected);
        assertThat(task.getStatus()).isEqualTo(FactoryStocktake.Status.APPLIED);
    }
}
