package com.cretas.aims.i18n;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.impl.LaborEfficiencyServiceImpl;
import com.cretas.aims.service.quality.release.QcReleaseService;
import com.cretas.aims.service.supplyimpact.SupplyImpactBoxExposureService;
import com.cretas.aims.service.yield.YieldReportService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InterfaceMessagesContractTest {
    @Mock ProductionBatchRepository batches;
    @Mock ProductTypeRepository products;
    @Mock MaterialBatchRepository materials;
    @Mock SemiFinishedInventoryRepository semis;
    @Mock FinishedGoodsBatchRepository finished;
    @Mock WorkProcessTaskRepository tasks;
    @Mock YieldReportService yieldService;
    @InjectMocks LaborEfficiencyServiceImpl labor;
    @InjectMocks QcReleaseService release;
    @InjectMocks SupplyImpactBoxExposureService exposure;

    @Test
    void catalogsPreserveChineseAndParameters() {
        var originals = Map.ofEntries(
                Map.entry("shipment.cost", "实际出货批次缺少成本，请补齐批次成本后重试"),
                Map.entry("shipment.hint", "请在出货来源明细核对缺失的批次、成本或售价，联系仓库和财务管理员确认原始证据后重新查询"),
                Map.entry("batch.created", "批次创建"),
                Map.entry("batch.started", "开始生产"),
                Map.entry("batch.completed", "生产完成"),
                Map.entry("batch.cancelled", "生产取消"),
                Map.entry("batch.reason", "取消原因: {0}"),
                Map.entry("batch.plan", "从计划 {0} 创建"),
                Map.entry("labor.all", "全部产品"),
                Map.entry("trace.empty", "追溯范围没有可核验的成品批次, 箱数保持未知"),
                Map.entry("qc.wip", "在制半成品"));
        for (String language : SupportedLocale.LANGUAGES) {
            assertThat(OutputMessages.keys("interface", language)).containsAll(originals.keySet());
            originals.forEach((key, original) -> {
                String template = OutputMessages.template("interface", language, key);
                if (language.equals("zh-CN")) assertThat(template).isEqualTo(original);
                else assertThat(template).isNotBlank().doesNotMatch(".*\\p{IsHan}.*");
                assertThat(template.contains("{0}")).isEqualTo(original.contains("{0}"));
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"zh-CN", "en-US", "it-IT"})
    void displayFieldsRespectLocaleWithoutTranslatingData(String language) {
        try (var ignored = RequestLocaleContext.bind(language)) {
            String reason = "客户要求\n取消原因: {0}";
            String notes = "从计划 单-42 创建\nraw\n取消原因: " + reason;
            assertThat(InterfaceMessages.batchNotes(notes, true, true))
                    .isEqualTo(InterfaceMessages.text("batch.plan", "单-42") + "\nraw\n"
                            + InterfaceMessages.text("batch.reason", reason));
            assertThat(InterfaceMessages.batchNotes(notes, false, false)).isEqualTo(notes);

            var gap = exposure.evaluate("F", List.of(), List.of(), true).getGaps().get(0);
            assertThat(gap.getCode()).isEqualTo("FINISHED_BATCH_SCOPE_EMPTY");
            assertThat(gap.getMessage()).isEqualTo(InterfaceMessages.text("trace.empty"));

            var wip = new MaterialBatch();
            wip.setId("W");
            wip.setReceiptQuantity(BigDecimal.ONE);
            when(materials.findWipBatchesByFactoryIdAndStatus("F", MaterialBatchStatus.INSPECTING))
                    .thenReturn(List.of(wip));
            assertThat(release.listPending("F")).extracting(QcReleaseService.PendingItem::formLabel)
                    .containsExactly(InterfaceMessages.text("qc.wip"));

            LocalDate day = LocalDate.of(2026, 12, 13);
            var batch = new ProductionBatch();
            batch.setId(1L);
            batch.setProductName("全部产品");
            when(batches.findCompletedBatchesForLaborComparison("F", day.atStartOfDay(), day.atTime(LocalTime.MAX), null))
                    .thenReturn(List.of(batch));
            var total = labor.getLaborAchievementSummary("F", day, day, null).get(0);
            assertThat(total.getProductName()).isEqualTo(InterfaceMessages.text("labor.all"));
            assertThat(total.getBatchItems().get(0).getProductName()).isEqualTo("全部产品");
        }
    }
}
