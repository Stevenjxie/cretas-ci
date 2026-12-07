package com.cretas.aims.integration;

import com.cretas.aims.dto.scheduling.CreateSchedulingPlanRequest;
import com.cretas.aims.dto.scheduling.AssignWorkerRequest;
import com.cretas.aims.dto.scheduling.GenerateScheduleRequest;
import com.cretas.aims.dto.scheduling.LineScheduleDTO;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.dto.scheduling.SchedulingPlanDTO;
import com.cretas.aims.dto.scheduling.UpdateScheduleRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PushNotificationService;
import com.cretas.aims.service.FeatureEngineeringService;
import com.cretas.aims.service.LinUCBService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import com.cretas.aims.service.scheduling.core.SchedulingAIService;
import com.cretas.aims.service.scheduling.core.WorkerAssignmentService;
import com.cretas.aims.service.scheduling.daily.DailyCapacityScheduleGenerator;
import com.cretas.aims.service.scheduling.daily.ExperienceCapacityService;
import com.cretas.aims.service.scheduling.daily.ProductDailyCapacityService;
import com.cretas.aims.service.scheduling.daily.ScheduleConstraintReader;
import com.cretas.aims.service.scheduling.impl.LineScheduleServiceImpl;
import com.cretas.aims.service.scheduling.impl.SchedulingPlanCrudServiceImpl;
import com.cretas.aims.service.scheduling.impl.WorkerAssignmentServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 排程一致性 (首任 organizer 清单两条), 真 PostgreSQL + 真 Hibernate:
 * <ol>
 *   <li>{@code line_schedules} 乐观锁: 两个事务同时改同一条排程, 后提交的拿到冲突 (409「排程已被别人修改，请刷新后再改」),
 *       库里留的是先提交的那份, 不是后写覆盖先写; 客户端回传过期版本号同样被拒。</li>
 *   <li>生成排程锁生产计划: 自动 / AI 生成 (DailyCapacityScheduleGenerator) 与手工新建 (createPlan) 两个入口,
 *       在读完计划之后、写排程之前计划被并发取消 —— 生成方确实卡在计划行锁上 (pg_stat_activity),
 *       取消提交后锁内复核读到已取消, 拒绝 (409 SCHEDULE_PLAN_CLOSED), 一行排程都不写。</li>
 * </ol>
 * 每个并发用例都断言「等待方确实卡在库锁上」, 否则测的不是并发。开关与车道同 {@link CancelledDayPlanReopenPostgresContractTest}。
 */
@SpringBootTest(classes = LineScheduleConsistencyPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        // 与生产 (application-pg-prod.properties / application-pg.properties) 同一套 JDBC 批量写配置: 批量路径上
        // Hibernate 抛的是不带实体名的 StaleStateException, 冲突识别必须在这条路径上验 (独立审查 B1)
        "spring.jpa.properties.hibernate.jdbc.batch_size=100",
        "spring.jpa.properties.hibernate.order_inserts=true",
        "spring.jpa.properties.hibernate.order_updates=true",
        "spring.jpa.properties.hibernate.jdbc.batch_versioned_data=true",
        "spring.datasource.hikari.maximum-pool-size=8"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class LineScheduleConsistencyPostgresContractTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 21);
    private static final String CONFLICT = "CONFLICT";
    private static final String NOT_FOUND = "NOT_FOUND";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({DailyCapacityScheduleGenerator.class, ExperienceCapacityService.class, ProductDailyCapacityService.class,
            ScheduleConstraintReader.class, SchedulingPlanCrudServiceImpl.class, SchedulingResourceWriteLock.class,
            LineScheduleServiceImpl.class, WorkerAssignmentServiceImpl.class})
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

    @MockBean NotificationService notificationService;
    @MockBean PushNotificationService pushNotificationService;
    @MockBean FeatureEngineeringService featureEngineeringService;
    @MockBean LinUCBService linUCBService;
    @MockBean SchedulingAIService schedulingAIService;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired EntityManager em;
    @Autowired DailyCapacityScheduleGenerator generator;
    @Autowired SchedulingPlanCrudServiceImpl crud;
    @Autowired LineScheduleServiceImpl schedules;
    @Autowired WorkerAssignmentService workerAssignments;

    private TransactionTemplate tx;
    private String factory;
    private String lineId;
    private Long batchOfPlanA;
    private Long workerId;

    @BeforeEach
    void committedFixture() {
        tx = new TransactionTemplate(transactionManager);
        factory = "LSV-" + UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            Factory f = new Factory();
            f.setId(factory);
            f.setName(factory);
            em.persist(f);
            User u = new User();
            u.setFactoryId(factory);
            u.setUsername("lsv-" + UUID.randomUUID());
            u.setPasswordHash("unused-test-fixture");
            u.setRoleCode("factory_super_admin");
            u.setIsActive(true);
            em.persist(u);
            em.flush();
            workerId = u.getId();
            ProductionLine line = new ProductionLine();
            line.setFactoryId(factory);
            line.setName("一号线");
            line.setStatus(ProductionLine.LineStatus.active);
            line.setHourlyCapacity(new BigDecimal("999"));
            em.persist(line);
            em.flush();
            lineId = line.getId();
            for (String code : List.of("A", "B")) {
                ProductType p = new ProductType();
                p.setId(factory + "-PT-" + code);
                p.setFactoryId(factory);
                p.setCode(factory + "-C-" + code);
                p.setName("产品" + code);
                p.setUnit("袋");
                p.setDailyCapacity(new BigDecimal("100"));
                p.setDailyCapacityUnit("袋");
                em.persist(p);
                ProductionPlan plan = new ProductionPlan();
                plan.setId(planId(code));
                plan.setFactoryId(factory);
                plan.setPlanNumber(factory + "-PLAN-" + code);
                plan.setProductTypeId(p.getId());
                plan.setPlannedQuantity(new BigDecimal("50"));
                plan.setPlannedUnit("袋");
                plan.setStatus(ProductionPlanStatus.PENDING);
                plan.setSourceType(PlanSourceType.MANUAL);
                plan.setCreatedBy(u.getId());
                plan.setIsLocked(false);
                plan.setSkipProcessReporting(false);
                em.persist(plan);
            }
            ProductionBatch b = new ProductionBatch();
            b.setFactoryId(factory);
            b.setBatchNumber("LSV-" + UUID.randomUUID().toString().substring(0, 8));
            b.setProductTypeId(factory + "-PT-A");
            b.setQuantity(new BigDecimal("50"));
            b.setUnit("袋");
            b.setStatus(ProductionBatchStatus.PLANNED);
            b.setProductionPlanId(planId("A"));
            em.persist(b);
            em.flush();
            batchOfPlanA = b.getId();
        });
    }

    // ==================== 1. line_schedules 乐观锁 ====================

    @Test
    void twoConcurrentEditsOfOneScheduleTheLaterCommitGetsAConflictNotALostUpdate() throws Exception {
        String row = oneGeneratedRow();
        assertThat(version(row)).as("新排程版本号从 0 起").isZero();

        List<String> outcome = holdThenRace(
                () -> schedules.updateSchedule(factory, row, quantity(11, null)).getId(),
                () -> schedules.updateSchedule(factory, row, quantity(22, null)).getId());

        System.out.println("LSV_PG_CONCURRENT_EDIT holder=" + outcome.get(0) + " waiter=" + outcome.get(1)
                + " qty=" + plannedQuantity(row) + " version=" + version(row));
        assertThat(outcome.get(0)).isEqualTo(row);
        assertThat(outcome.get(1)).as("后提交的拿到排程冲突 (→ 409「排程已被别人修改」)").isEqualTo(CONFLICT);
        assertThat(plannedQuantity(row)).as("库里是先提交的那份, 没被后写覆盖").isEqualTo(11);
        assertThat(version(row)).isEqualTo(1L);
    }

    @Test
    void anEditCarryingAStaleVersionIsRejectedAndTheFreshOneGoesThrough() {
        String row = oneGeneratedRow();
        LineScheduleDTO first = schedules.updateSchedule(factory, row, quantity(11, 0L));
        assertThat(first.getVersion()).as("返回的是刷库后的新版本号, 前端下次回传它").isEqualTo(1L);

        String stale = run(() -> schedules.updateSchedule(factory, row, quantity(22, 0L)).getId());
        System.out.println("LSV_PG_STALE_VERSION outcome=" + stale + " qty=" + plannedQuantity(row));
        assertThat(stale).isEqualTo(CONFLICT);
        assertThat(plannedQuantity(row)).isEqualTo(11);

        LineScheduleDTO fresh = schedules.updateSchedule(factory, row, quantity(33, first.getVersion()));
        assertThat(fresh.getVersion()).isEqualTo(2L);
        assertThat(plannedQuantity(row)).isEqualTo(33);
    }

    /**
     * B074 (12-07 线上 F006 9d53a4f0…): 排程所属的日调度计划已被软删 (deleted_at 有值, SchedulingPlan 带 @Where),
     * PUT 不论带不带 status / 过期 version, 都在读计划懒代理时抛 jakarta EntityNotFoundException → 500「数据服务暂时不可用」。
     * 应该按「这条排程不存在」拒绝 (业务 EntityNotFoundException → 404), 行不动; 同工厂活计划下的排程照常可改 (阳性对照)。
     */
    @Test
    void scheduleOfASoftDeletedDayPlanIsNotFoundInsteadOfA500AndStaysUnchanged() {
        String live = oneGeneratedRow();
        String orphan = rowOfASoftDeletedDayPlan();
        int qtyBefore = plannedQuantity(orphan);
        long versionBefore = version(orphan);

        for (Long sentVersion : new Long[] {999L, null, versionBefore}) {
            String outcome = run(() -> schedules.updateSchedule(factory, orphan, quantity(77, sentVersion)).getId());
            System.out.println("LSV_PG_SOFT_DELETED_PLAN version=" + sentVersion + " outcome=" + outcome);
            assertThat(outcome).as("软删计划下的排程 (version=%s) 应按不存在拒绝, 不是持久化异常", sentVersion)
                    .isEqualTo(NOT_FOUND);
        }
        // getSchedule 不带 @Transactional, 生产靠 OSIV 请求会话读懒关联; 这里用一个事务充当那个会话
        String readOutcome = tx.execute(s -> run(() -> schedules.getSchedule(factory, orphan).getId()));
        assertThat(readOutcome).isEqualTo(NOT_FOUND);
        assertThat(plannedQuantity(orphan)).isEqualTo(qtyBefore);
        assertThat(version(orphan)).isEqualTo(versionBefore);

        // 阳性对照: 活计划下的排程, 过期 version 仍是 409 排程冲突且不写; 正确 version 照常写
        assertThat(run(() -> schedules.updateSchedule(factory, live, quantity(44, 999L)).getId())).isEqualTo(CONFLICT);
        assertThat(version(live)).isZero();
        assertThat(schedules.updateSchedule(factory, live, quantity(44, 0L)).getVersion()).isEqualTo(1L);
        assertThat(plannedQuantity(live)).isEqualTo(44);
    }

    // ==================== 2. 生成排程锁生产计划 ====================

    @Test
    void autoGenerateWhilePlanIsBeingCancelledWaitsOnThePlanLockAndIsRejected() throws Exception {
        List<String> outcome = holdThenRace(this::cancelPlanA,
                () -> generator.generate(factory, generateFor("A"), 2L).getId());

        System.out.println("LSV_PG_AUTO_GENERATE_VS_CANCEL holder=" + outcome.get(0) + " waiter=" + outcome.get(1)
                + " rows=" + rowsOf(planId("A")));
        assertThat(outcome.get(0)).isEqualTo("CANCELLED");
        assertThat(outcome.get(1)).as("锁内复核读到已取消 → 拒绝").isEqualTo("409");
        assertThat(rowsOf(planId("A"))).as("一行排程都没写").isZero();
    }

    @Test
    void manualCreateWhileTheBatchPlanIsBeingCancelledWaitsOnThePlanLockAndIsRejected() throws Exception {
        List<String> outcome = holdThenRace(this::cancelPlanA,
                () -> crud.createPlan(factory, manualFor(batchOfPlanA), 3L).getId());

        System.out.println("LSV_PG_MANUAL_CREATE_VS_CANCEL holder=" + outcome.get(0) + " waiter=" + outcome.get(1)
                + " rows=" + rowsOfBatch(batchOfPlanA));
        assertThat(outcome.get(0)).isEqualTo("CANCELLED");
        assertThat(outcome.get(1)).as("手工入口与自动入口同一个加锁复核").isEqualTo("409");
        assertThat(rowsOfBatch(batchOfPlanA)).as("一行排程都没写").isZero();
    }

    @Test
    void cancellingDayPlanVoidsItsPendingRowAndRecounts() {
        String rowId = oneGeneratedRow();
        String planId = dayPlanIdOf(rowId);
        assertThat(totalBatches(planId)).isEqualTo(1);

        var facade = new com.cretas.aims.service.impl.SchedulingServiceImpl(
                crud, schedules, workerAssignments, schedulingAIService);
        var controller = new com.cretas.aims.controller.SchedulingController(facade,
                org.mockito.Mockito.mock(com.cretas.aims.service.UrgentInsertService.class),
                org.mockito.Mockito.mock(com.cretas.aims.service.LinUCBService.class));
        var response = controller.cancelPlan(factory, planId, "取消未执行排程");

        assertThat(response.getMessage()).contains("作废 1 条").doesNotContain("保留");
        assertThat(scheduleStatus(rowId)).isEqualTo("cancelled");
        assertThat(totalBatches(planId)).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"in_progress", "completed", "delayed"})
    void cancellingDayPlanKeepsStartedOrCompletedRowsAndTheirHistory(String status) {
        GenerateScheduleRequest request = generateFor("A");
        request.setPlanIds(List.of(planId("A"), planId("B")));
        String planId = generator.generate(factory, request, 2L).getId();
        String voidedRow = rowOfProductionPlan(planId, planId("A"));
        String keptRow = rowOfProductionPlan(planId, planId("B"));
        jdbc.update("""
                update line_schedules set status = ?, actual_start_time = case when ? = 'completed'
                    then null else planned_start_time end,
                    actual_end_time = case when ? = 'completed' then planned_end_time else null end
                where id = ?
                """, status, status, status, keptRow);
        assertThat(totalBatches(planId)).isEqualTo(2);
        var before = jdbc.queryForMap("select * from line_schedules where id = ?", keptRow);

        String response = crud.cancelPlan(factory, planId, "只取消未开工的排程");

        assertThat(response).contains("作废 1 条", "保留 1 条");
        assertThat(scheduleStatus(voidedRow)).isEqualTo("cancelled");
        assertThat(jdbc.queryForMap("select * from line_schedules where id = ?", keptRow)).isEqualTo(before);
        assertThat(totalBatches(planId)).isEqualTo(1);
    }

    @Test
    void cancellationCannotTouchAnotherFactorysDayPlan() {
        String rowId = oneGeneratedRow();
        String planId = dayPlanIdOf(rowId);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> crud.cancelPlan(factory + "-other", planId, "跨厂"))
                .isInstanceOf(com.cretas.aims.exception.EntityNotFoundException.class);
        assertThat(scheduleStatus(rowId)).isEqualTo("pending");
        assertThat(totalBatches(planId)).isEqualTo(1);
    }

    @Test
    void startThatCommitsBeforeDayPlanCancellationKeepsTheRow() throws Exception {
        String rowId = oneGeneratedRow();
        String planId = dayPlanIdOf(rowId);
        List<String> result = holdThenRace(
                () -> schedules.startSchedule(factory, rowId).getId(),
                () -> crud.cancelPlan(factory, planId, "取消尚未开始的排程"));

        assertThat(result.get(0)).isEqualTo(rowId);
        assertThat(result.get(1)).contains("作废 0 条", "保留 1 条");
        assertThat(scheduleStatus(rowId)).isEqualTo("in_progress");
        assertThat(totalBatches(planId)).isEqualTo(1);
    }

    @Test
    void completedScheduleRejectsStartAndPreservesFirstStartAndLine() {
        String rowId = oneGeneratedRow();
        LineScheduleDTO started = schedules.startSchedule(factory, rowId);
        assertThat(started.getActualStartTime()).isNotNull();
        assertThat(started.getProductionLineId()).isEqualTo(lineId);
        var first = startAndLine(rowId);

        schedules.completeSchedule(factory, rowId, 50);
        assertThat(startAndLine(rowId)).isEqualTo(first);

        assertStartRejected(rowId, "zh-CN", "LINE_SCHEDULE_ALREADY_COMPLETED", "已经完成");
        assertStartRejected(rowId, "en-US", "LINE_SCHEDULE_ALREADY_COMPLETED", "is complete");
        assertStartRejected(rowId, "it-IT", "LINE_SCHEDULE_ALREADY_COMPLETED", "è già conclusa");
        assertThat(startAndLine(rowId)).isEqualTo(first);
        assertThat(scheduleStatus(rowId)).isEqualTo("completed");
    }

    @Test
    void inProgressScheduleRejectsASecondStart() {
        String rowId = oneGeneratedRow();
        assertThat(schedules.startSchedule(factory, rowId).getActualStartTime()).isNotNull();
        var first = startAndLine(rowId);
        assertStartRejected(rowId, "zh-CN", "LINE_SCHEDULE_ALREADY_STARTED", "已经开工");
        assertThat(startAndLine(rowId)).isEqualTo(first);
        assertThat(scheduleStatus(rowId)).isEqualTo("in_progress");
    }

    @Test
    void delayedScheduleCanStartOnceButCannotReplaceItsActualStart() {
        String rowId = oneGeneratedRow();
        jdbc.update("update line_schedules set status = 'delayed' where id = ?", rowId);
        assertThat(schedules.startSchedule(factory, rowId).getActualStartTime()).isNotNull();
        jdbc.update("update line_schedules set status = 'delayed' where id = ?", rowId);
        var first = startAndLine(rowId);

        assertStartRejected(rowId, "en-US", "LINE_SCHEDULE_ALREADY_STARTED", "has already started");
        assertStartRejected(rowId, "it-IT", "LINE_SCHEDULE_ALREADY_STARTED", "è già stata avviata");
        assertThat(startAndLine(rowId)).isEqualTo(first);
        assertThat(scheduleStatus(rowId)).isEqualTo("delayed");
    }

    private java.util.Map<String, Object> startAndLine(String rowId) {
        return jdbc.queryForMap(
                "select actual_start_time, production_line_id from line_schedules where id = ?", rowId);
    }

    @Test
    void racingStartSeesActualStartEvenIfFirstRequestLeavesTheRowDelayed() throws Exception {
        String rowId = oneGeneratedRow();
        List<String> results = holdThenRace(() -> {
            var started = schedules.startSchedule(factory, rowId);
            jdbc.update("update line_schedules set status = 'delayed' where id = ?", rowId);
            return started.getId();
        }, () -> schedules.startSchedule(factory, rowId).getId());

        assertThat(results).containsExactly(rowId, "409");
        assertThat(scheduleStatus(rowId)).isEqualTo("delayed");
        assertThat(startAndLine(rowId).get("actual_start_time")).isNotNull();
    }

    private void assertStartRejected(String rowId, String language, String code, String message) {
        try (var ignored = RequestLocaleContext.bind(language)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> schedules.startSchedule(factory, rowId))
                    .isInstanceOfSatisfying(BusinessException.class, error -> {
                        var response = new GlobalExceptionHandler().handleBusinessException(error);
                        assertThat(response.getStatusCode().value()).isEqualTo(409);
                        assertThat(error.getErrorCode()).isEqualTo(code);
                        assertThat(response.getBody().getMessage()).contains(message);
                    });
        }
    }

    @Test
    void startAfterDayPlanCancellationWaitsAndCannotReviveTheRow() throws Exception {
        String rowId = oneGeneratedRow();
        String planId = dayPlanIdOf(rowId);
        List<String> result = holdThenRace(
                () -> crud.cancelPlan(factory, planId, "先取消"),
                () -> schedules.startSchedule(factory, rowId).getId());

        assertThat(result.get(0)).contains("作废 1 条").doesNotContain("保留");
        assertThat(result.get(1)).isEqualTo("409");
        assertThat(scheduleStatus(rowId)).isEqualTo("cancelled");
        assertThat(totalBatches(planId)).isZero();
    }

    @Test
    void legacyCancelledDayPlanCannotStartALeftoverRow() {
        String rowId = oneGeneratedRow();
        jdbc.update("update scheduling_plans set status = 'cancelled' where id = ?", dayPlanIdOf(rowId));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> schedules.startSchedule(factory, rowId))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getMessage()).contains("调度计划已取消"));
        assertThat(scheduleStatus(rowId)).isEqualTo("pending");
    }

    @Test
    void cancelledRowsCannotBeRevivedByProgressOrCompletion() {
        String rowId = oneGeneratedRow();
        crud.cancelPlan(factory, dayPlanIdOf(rowId), "取消未执行排程");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> schedules.completeSchedule(factory, rowId, 10))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> schedules.updateProgress(factory, rowId, 10))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(scheduleStatus(rowId)).isEqualTo("cancelled");
    }

    private int totalBatches(String planId) {
        return jdbc.queryForObject("select total_batches from scheduling_plans where factory_id = ? and id = ?",
                Integer.class, factory, planId);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void assigningOrRemovingAWorkerLocksTheDayBeforeWritingSchedules(boolean remove) throws Exception {
        String rowId = oneGeneratedRow();
        String dayId = dayPlanIdOf(rowId);
        var request = new AssignWorkerRequest();
        request.setScheduleId(rowId);
        request.setWorkerIds(List.of(workerId));
        String assignmentId = remove ? workerAssignments.assignWorkers(factory, request).getFirst().getId() : null;

        assertThat(holdThenRace(() -> holdDayPlan(dayId), () -> {
            if (remove) {
                workerAssignments.removeWorkerAssignment(factory, assignmentId);
            } else {
                assertThat(workerAssignments.assignWorkers(factory, request)).hasSize(1);
            }
            return dayId;
        }, "select status from scheduling_plans")).containsExactly(dayId, dayId);
        assertThat(jdbc.queryForObject("select total_workers from scheduling_plans where id = ?", Integer.class, dayId))
                .isEqualTo(remove ? 0 : 1);
        assertThat(jdbc.queryForObject("select count(*) from worker_assignments where schedule_id = ? and user_id = ?",
                Integer.class, rowId, workerId)).isEqualTo(remove ? 0 : 1);
    }

    @Test
    void confirmingADayLocksItBeforeUpdatingItsSchedules() throws Exception {
        String dayId = dayPlanIdOf(oneGeneratedRow());
        jdbc.update("update scheduling_plans set status = 'draft' where id = ?", dayId);

        assertThat(holdThenRace(() -> holdDayPlan(dayId), () -> crud.confirmPlan(factory, dayId, workerId).getId(),
                "select status from scheduling_plans")).containsExactly(dayId, dayId);
        assertThat(jdbc.queryForObject("select status from scheduling_plans where id = ?", String.class, dayId))
                .isEqualTo("confirmed");
    }

    private String holdDayPlan(String dayId) {
        return jdbc.queryForObject("select id from scheduling_plans where id = ? for update", String.class, dayId);
    }

    @Test
    void cancelledScheduleRejectsWholeRowSaveWithReadableConflict() {
        String rowId = oneGeneratedRow();
        crud.cancelPlan(factory, dayPlanIdOf(rowId), "取消未执行排程");
        UpdateScheduleRequest request = new UpdateScheduleRequest();
        request.setPlannedQuantity(99);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> schedules.updateSchedule(factory, rowId, request))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getMessage()).contains("已作废");
                    assertThat(error.getActionHint()).isNotBlank();
                });
        assertThat(scheduleStatus(rowId)).isEqualTo("cancelled");
    }

    @Test
    void positiveControlBothEntriesWriteRowsWhenNobodyCancels() {
        SchedulingPlanDTO manual = crud.createPlan(factory, manualFor(batchOfPlanA), 3L);
        assertThat(rowsOfBatch(batchOfPlanA)).isEqualTo(1);
        crud.cancelPlan(factory, manual.getId(), "阳性对照: 腾出这一天");
        generator.generate(factory, generateFor("B"), 2L);
        assertThat(rowsOf(planId("B"))).isEqualTo(1);
    }

    // ==================== helpers ====================

    private String oneGeneratedRow() {
        SchedulingPlanDTO plan = generator.generate(factory, generateFor("A"), 2L);
        return jdbc.queryForObject("select id from line_schedules where plan_id = ?", String.class, plan.getId());
    }

    /** 产品 B 在另一天 (日计划按 工厂+日期 唯一) 生成一条排程, 再把它的日调度计划软删 (同线上 9d53a4f0… 的状态)。 */
    private String rowOfASoftDeletedDayPlan() {
        GenerateScheduleRequest req = generateFor("B");
        req.setPlanDate(DAY.plusDays(1));
        SchedulingPlanDTO plan = generator.generate(factory, req, 2L);
        assertThat(jdbc.update("update scheduling_plans set deleted_at = now() where id = ? and factory_id = ?",
                plan.getId(), factory)).isEqualTo(1);
        return jdbc.queryForObject("select id from line_schedules where plan_id = ?", String.class, plan.getId());
    }

    private String dayPlanIdOf(String rowId) {
        return jdbc.queryForObject("select plan_id from line_schedules where id = ?", String.class, rowId);
    }

    private String scheduleStatus(String rowId) {
        return jdbc.queryForObject("select status from line_schedules where id = ?", String.class, rowId);
    }

    private String rowOfProductionPlan(String dayPlanId, String productionPlanId) {
        return jdbc.queryForObject("select id from line_schedules where plan_id = ? and production_plan_id = ?",
                String.class, dayPlanId, productionPlanId);
    }

    private String cancelPlanA() {
        jdbc.update("update production_plans set status = 'CANCELLED' where id = ? and factory_id = ?",
                planId("A"), factory);
        return "CANCELLED";
    }

    private String planId(String code) {
        return factory + "-PP-" + code;
    }

    private GenerateScheduleRequest generateFor(String code) {
        GenerateScheduleRequest req = new GenerateScheduleRequest();
        req.setPlanDate(DAY);
        req.setPlanIds(new ArrayList<>(List.of(planId(code))));
        return req;
    }

    private CreateSchedulingPlanRequest manualFor(Long batchId) {
        CreateSchedulingPlanRequest.ScheduleItem item = new CreateSchedulingPlanRequest.ScheduleItem();
        item.setProductionLineId(lineId);
        item.setBatchId(batchId);
        item.setPlannedStartTime(DAY.atTime(8, 0));
        item.setPlannedEndTime(DAY.atTime(12, 0));
        item.setPlannedQuantity(50);
        CreateSchedulingPlanRequest req = new CreateSchedulingPlanRequest();
        req.setPlanDate(DAY);
        req.setSchedules(new ArrayList<>(List.of(item)));
        return req;
    }

    private static UpdateScheduleRequest quantity(int qty, Long version) {
        UpdateScheduleRequest req = new UpdateScheduleRequest();
        req.setPlannedQuantity(qty);
        req.setVersion(version);
        return req;
    }

    private long version(String row) {
        return jdbc.queryForObject("select version from line_schedules where id = ?", Long.class, row);
    }

    private int plannedQuantity(String row) {
        return jdbc.queryForObject("select planned_quantity from line_schedules where id = ?", Integer.class, row);
    }

    private int rowsOf(String productionPlanId) {
        return jdbc.queryForObject("select count(*) from line_schedules where production_plan_id = ?",
                Integer.class, productionPlanId);
    }

    private int rowsOfBatch(Long batchId) {
        return jdbc.queryForObject("select count(*) from line_schedules where batch_id = ? and status <> 'cancelled'",
                Integer.class, batchId);
    }

    /**
     * 持锁方在事务里跑完 holder 但先不提交; 证明等待方卡在库锁上之后再放行。
     * 返回 [持锁方结果, 等待方结果]; BusinessException 记成状态码, 排程版本冲突记成 CONFLICT。
     */
    private List<String> holdThenRace(Supplier<String> holder, Supplier<String> waiter) throws Exception {
        return holdThenRace(holder, waiter, null);
    }

    private List<String> holdThenRace(Supplier<String> holder, Supplier<String> waiter,
                                      String expectedWaitingSql) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            int waitersBefore = lockWaiters();
            Future<String> h = pool.submit(() -> run(() -> tx.execute(s -> {
                String id = holder.get();
                held.countDown();
                await(release);
                return id;
            })));
            assertThat(held.await(60, TimeUnit.SECONDS)).as("持锁方跑完了").isTrue();
            Future<String> w = pool.submit(() -> run(() -> tx.execute(s -> waiter.get())));
            long deadline = System.currentTimeMillis() + 30_000;
            while (lockWaiters() <= waitersBefore && !w.isDone() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(lockWaiters()).as("等待方确实卡在库锁上 (否则测的不是并发)").isGreaterThan(waitersBefore);
            if (expectedWaitingSql != null) {
                assertThat(jdbc.queryForList("select lower(query) from pg_stat_activity "
                        + "where datname = current_database() and wait_event_type = 'Lock'", String.class))
                        .anySatisfy(query -> assertThat(query).contains(expectedWaitingSql));
            }
            release.countDown();
            return List.of(h.get(60, TimeUnit.SECONDS), w.get(60, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static String run(Supplier<String> body) {
        try {
            return body.get();
        } catch (BusinessException e) {
            return String.valueOf(e.getCode());
        } catch (com.cretas.aims.exception.EntityNotFoundException e) {
            return NOT_FOUND; // 全局处理器 → 404
        } catch (RuntimeException e) {
            if (GlobalExceptionHandler.isLineScheduleConflict(e)) {
                // 真实抛出的异常交给真实的全局处理器: 用户看到的是 409 + 中文一句, 不是 500 / 通用提示
                var response = new GlobalExceptionHandler().handleOptimisticLockException(e);
                if (Integer.valueOf(409).equals(response.getCode())
                        && GlobalExceptionHandler.LINE_SCHEDULE_CONFLICT_MESSAGE.equals(response.getMessage())) {
                    return CONFLICT;
                }
                return "WRONG_RESPONSE " + response.getCode() + " " + response.getMessage();
            }
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("没有等到放行");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private int lockWaiters() {
        return jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
                + "and wait_event_type = 'Lock'", Integer.class);
    }
}
