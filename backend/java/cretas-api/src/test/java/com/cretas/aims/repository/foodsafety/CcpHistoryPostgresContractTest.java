package com.cretas.aims.repository.foodsafety;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.CcpMonitoringController;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.foodsafety.HaccpMonitoringRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.HistoryFilter;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.HistoryResult;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.RecordView;
import com.cretas.aims.service.quality.release.QcDeviationHold;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import(CcpMonitoringService.class)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class CcpHistoryPostgresContractTest {
    private static final String FACTORY = "F-CCP-HISTORY";
    private static final HistoryFilter ALL = new HistoryFilter(null, null, null, null, null, null);
    private static final LocalDateTime TIME = LocalDateTime.of(2026, 11, 26, 11, 30);

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired CcpMonitoringService service;
    @Autowired HaccpMonitoringRecordRepository records;
    @Autowired JdbcTemplate jdbc;
    @MockBean QcDeviationHold hold;

    @Test
    void paginationIncludesAllThreeStatesButNeverAnotherFactory() {
        row(FACTORY, "B-1", "P-1", "W-1", 77L, TIME.minusHours(1), false, false);
        row(FACTORY, "B-1", "P-1", "W-1", 77L, TIME, true, false);
        row(FACTORY, "B-2", "P-1", "W-1", 77L, TIME, true, true);
        row("F-OTHER", "OTHER-TENANT", "P-1", "W-1", 77L, TIME.plusHours(1), true, true);

        var first = service.history(FACTORY, ALL, 0, 2);
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.rows()).extracting(RecordView::result)
                .containsExactly("DEVIATION_HANDLED", "DEVIATION_OPEN");
        assertThat(service.history(FACTORY, ALL, 1, 2).rows()).extracting(RecordView::result).containsExactly("OK");
        assertThat(new String(service.exportHistoryCsv(FACTORY, ALL), StandardCharsets.UTF_8))
                .contains("B-1", "B-2").doesNotContain("OTHER-TENANT");
    }

    @Test
    void filtersAndExportShareEveryPredicateIncludingBatchOrPlan() {
        row(FACTORY, "MATCH", "PLAN-TARGET", "W-1", 77L, TIME, true, true);
        row(FACTORY, "WRONG-STATUS", "PLAN-TARGET", "W-1", 77L, TIME, true, false);
        row(FACTORY, "WRONG-PROCESS", "PLAN-TARGET", "W-2", 77L, TIME, true, true);
        row(FACTORY, "WRONG-CHECKPOINT", "PLAN-TARGET", "W-1", 78L, TIME, true, true);
        row(FACTORY, "TOO-EARLY", "PLAN-TARGET", "W-1", 77L, TIME.minusMinutes(1), true, true);
        row(FACTORY, "TOO-LATE", "PLAN-TARGET", "W-1", 77L, TIME.plusMinutes(1), true, true);
        row(FACTORY, "WRONG-PLAN", "PLAN-OTHER", "W-1", 77L, TIME, true, true);
        row("F-OTHER", "WRONG-TENANT", "PLAN-TARGET", "W-1", 77L, TIME, true, true);

        for (String batchOrPlan : new String[]{"PLAN-TARGET", "MATCH"}) {
            var filter = new HistoryFilter(TIME, TIME, "W-1", 77L, batchOrPlan, HistoryResult.DEVIATION_HANDLED.name());
            var result = service.history(FACTORY, filter, 0, 25);
            assertThat(result.total()).isEqualTo(1);
            assertThat(result.rows()).extracting(RecordView::batchNumber).containsExactly("MATCH");
            String csv = new String(service.exportHistoryCsv(FACTORY, filter), StandardCharsets.UTF_8);
            assertThat(csv.lines().toList()).hasSize(2);
            assertThat(csv).contains(",MATCH,", ",W-1,PLAN-TARGET").doesNotContain("WRONG-", "TOO-");
        }
    }

    @Test
    void historyExportEscapesTextPrefixesAndPreservesNumericMeasurements() {
        String[] values = {"=text", "+text", "-12", "@text", "\ttext", "\rtext"};
        for (String value : values) {
            records.saveAndFlush(HaccpMonitoringRecord.builder().factoryId(FACTORY).batchNumber(value)
                    .checkpointId(77L).monitoringTime(TIME).measuredValue(new BigDecimal("-12.5"))
                    .operatorUserId(5L).isDeviation(false).build());
        }
        String csv = new String(service.exportHistoryCsv(FACTORY, ALL), StandardCharsets.UTF_8);
        assertThat(csv).contains(",'=text,", ",'+text,", ",'-12,", ",'@text,", ",'\ttext,", ",\"'\rtext\",")
                .contains(",-12.5,").doesNotContain(",'-12.5,");
    }

    @Test
    void invalidResultHasLocalizedHttpErrorForHistoryAndExport() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new CcpMonitoringController(service, records))
                .setControllerAdvice(new com.cretas.aims.exception.GlobalExceptionHandler())
                .build();
        var translations = java.util.Map.of(
                "zh-CN", "质检结果筛选值无效",
                "en-US", "Invalid inspection result filter",
                "it-IT", "Filtro dell’esito del controllo non valido");
        String path = "/api/mobile/" + FACTORY + "/ccp/history";
        for (var translation : translations.entrySet()) {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(translation.getKey())) {
                for (String endpoint : new String[]{path, path + "/export"}) {
                    mvc.perform(get(endpoint).param("result", "invalid-result"))
                            .andExpect(status().isBadRequest())
                            .andExpect(jsonPath("$.message").value(translation.getValue()))
                            .andExpect(jsonPath("$.actionHint").isNotEmpty());
                }
            }
        }
    }

    @Test
    void exportLimitRejectsRatherThanTruncating() {
        jdbc.update("""
                INSERT INTO haccp_monitoring_records
                    (factory_id, checkpoint_id, batch_number, monitoring_time, measured_value, operator_user_id,
                     is_deviation, created_at, updated_at)
                SELECT ?, 77, 'B-' || n, CURRENT_TIMESTAMP, 80, 5, false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                FROM generate_series(1, 5000) n
                """, FACTORY);
        assertThat(new String(service.exportHistoryCsv(FACTORY, ALL), StandardCharsets.UTF_8).lines().count())
                .isEqualTo(5001);
        row(FACTORY, "OVER-LIMIT", null, null, 77L, TIME, false, false);
        assertThatExceptionOfType(BusinessException.class).isThrownBy(() -> service.exportHistoryCsv(FACTORY, ALL))
                .satisfies(error -> {
                    assertThat(error.getCode()).isEqualTo(400);
                    assertThat(error.getErrorCode()).isEqualTo("CCP_HISTORY_EXPORT_LIMIT");
                    assertThat(error.getActionHint()).contains("5000");
                });
    }

    @Test
    void realPermissionInterceptorRejectsHistoryAndExportWithoutReadPermission() throws Exception {
        row(FACTORY, "HTTP-POSITIVE", "P-1", "W-1", 77L, TIME, false, false);
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setId(9L);
        user.setFactoryId(FACTORY);
        user.setRoleCode("quality_inspector");
        when(users.findById(9L)).thenReturn(Optional.of(user));
        var mvc = MockMvcBuilders.standaloneSetup(new CcpMonitoringController(service, records))
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .build();
        String path = "/api/mobile/" + FACTORY + "/ccp/history";
        for (String endpoint : new String[]{path, path + "/export"}) {
            mvc.perform(get(endpoint).requestAttr("userId", 9L))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.meta.requiredPermissions[2].module").value("quality"))
                    .andExpect(jsonPath("$.meta.requiredPermissions[2].action").value("read"));
        }
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(true);
        mvc.perform(get(path).requestAttr("userId", 9L).param("from", "2026-11-26T10:30"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[0].batchNumber").value("HTTP-POSITIVE"));
        mvc.perform(get(path).requestAttr("userId", 9L).param("result", "OK"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(get(path).requestAttr("userId", 9L).param("from", "2026-11-26T12:30"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get(path + "/export").requestAttr("userId", 9L)).andExpect(status().isOk());
    }

    private void row(String factory, String batch, String plan, String process, long checkpoint,
                     LocalDateTime time, boolean deviation, boolean handled) {
        records.saveAndFlush(HaccpMonitoringRecord.builder()
                .factoryId(factory).batchNumber(batch).productionPlanId(plan).workProcessId(process)
                .checkpointId(checkpoint).monitoringTime(time).measuredValue(new BigDecimal("80"))
                .operatorUserId(5L).isDeviation(deviation).deviationHandledAt(handled ? time : null).build());
    }
}
