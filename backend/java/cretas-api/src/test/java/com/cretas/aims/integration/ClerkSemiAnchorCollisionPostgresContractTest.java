package com.cretas.aims.integration;

import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionInterimSettlement;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.dto.production.ProductionPlanDTO;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.ProductionInterimSettlementRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.ClerkSemiAnchors;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.wip.WipLedgerEntries;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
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
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真 PostgreSQL: 半成品锚只取计划 id 前 8 位时, 同厂两个计划会共用一行「成本待补」池 (PLAN-ANCHOR-COLLISION-1202)。
 *
 * <p>修法 (甲): 新锚用完整计划 id; 只属于本计划的旧锚存量照常可用; 撞了前缀的旧锚两个计划都不认。
 * 停产判据 (canStop) 的撞前缀用例在 {@link PlanCancelAfterMaterialReturnPostgresContractTest}。
 * 开关同该类, 跑在 java-gate-pr 的 PostgreSQL 车道。
 */
@SpringBootTest(classes = ClerkSemiAnchorCollisionPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ClerkSemiAnchorCollisionPostgresContractTest {

    private static final String F = "SANC-PG";
    private static final String F2 = "SANC-PG-2";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    // main B325 起 ProductionPlanServiceImpl 注入 FinishedGoodsRecallGuard, 与 PlanCancelAfterMaterialReturn 同样接真实实现
    @Import({com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class,
            ProductionPlanServiceImpl.class, WipInventoryServiceImpl.class,
            SecondaryPlanFeedService.class, SettlementSemiStockingService.class,
            com.cretas.aims.service.scheduling.impl.SchedulingPlanCrudServiceImpl.class,
            com.cretas.aims.service.scheduling.SchedulingResourceWriteLock.class,
            // 取消之后收掉名下排程的级联 (#1579), 经切面挂在取消入口上 —— 与生产同一条接线
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade.class,
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascadeAspect.class,
            // 开工: 与取消级联同一加锁顺序 (日计划 → 排程行)
            com.cretas.aims.service.scheduling.impl.LineScheduleServiceImpl.class})
    @org.springframework.context.annotation.EnableAspectJAutoProxy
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

    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean UnitContractService unitContractService;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean com.cretas.aims.service.workprocess.WorkProcessTaskService workProcessTaskService;
    @MockBean com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean com.cretas.aims.service.finance.ProductionCostConsistency productionCostConsistency;
    @MockBean com.cretas.aims.service.finance.ReturnedCostSynchronizationService returnedCostSynchronizationService;
    // 排程落库 (SchedulingPlanCrudServiceImpl) 的通知 / 懒加载依赖, 与 CancelledDayPlanReopenPostgresContractTest 同
    @MockBean com.cretas.aims.service.NotificationService notificationService;
    @MockBean com.cretas.aims.service.PushNotificationService pushNotificationService;
    @MockBean com.cretas.aims.service.scheduling.core.WorkerAssignmentService workerAssignmentService;
    @MockBean com.cretas.aims.service.scheduling.core.SchedulingAIService schedulingAIService;

    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ProductionPlanRepository plans;
    @Autowired SemiFinishedInventoryRepository semiFinished;
    @Autowired WipInventoryService wip;
    @Autowired JdbcTemplate jdbc;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        // 同 PlanCancelAfterMaterialReturnPostgresContractTest: create-drop 建的外键 (created_by → users 等) 与本类无关,
        // 不摘会让造计划在 users 空表上直接 FK 失败, 测不到锚。
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    /**
     * 同厂两个计划 id 前 8 位相同: A 留下「成本待补」池 (单位成本空) 后, B 定位到的是自己的锚, 领不到 A 的池、
     * 读不到 A 的数; A 自己照常认领、核数 (必然发生的读数)。
     */
    @Test
    void samePrefixInOneFactoryCannotClaimTheOtherPlansPendingPool() {
        String prefix = randomPrefix("A");
        String idA = plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24));
        String idB = plan(F, prefix + "-2222-" + UUID.randomUUID().toString().substring(24));
        assertThat(ClerkSemiAnchors.legacy(idA, "SFI-1")).as("前提: 旧锚相同")
                .isEqualTo(ClerkSemiAnchors.legacy(idB, "SFI-1"));

        String anchorA = resolve(F, idA);
        pool(F, anchorA, "5");
        String anchorB = resolve(F, idB);

        assertThat(anchorA).isEqualTo(WipInventoryService.clerkSemiAnchor(idA, "SFI-1"));
        assertThat(anchorB).isEqualTo(WipInventoryService.clerkSemiAnchor(idB, "SFI-1")).isNotEqualTo(anchorA);
        // B 领不到 A 的池
        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, anchorB, BigDecimal.ONE)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("SFI_NOT_FOUND"));
        // B 的折算 / 成本只看自己 (没有池 ⇒ 未知), 不借 A 的
        assertThat(wip.resolveSemiFeedQtyInSourceUnit(F, anchorB, BigDecimal.ONE)).isNull();
        assertThat(available(F, anchorA)).isEqualByComparingTo("5");
        // 归属: 各认各的
        assertThat(ClerkSemiAnchors.owner(plans, F, anchorA).planId()).isEqualTo(idA);
        assertThat(ClerkSemiAnchors.owner(plans, F, anchorB).planId()).isEqualTo(idB);

        // 必然发生: A 自己能领、核数
        BigDecimal taken = tx.execute(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, anchorA, new BigDecimal("2")));
        assertThat(taken).isEqualByComparingTo("2");
        assertThat(available(F, anchorA)).isEqualByComparingTo("3");
    }

    /** 阴性对照: 前缀不同的计划, 定位到自己的锚、照常领用 (与修复前行为一样)。 */
    @Test
    void distinctPrefixesBehaveAsBefore() {
        String idShort = plan(F, randomPrefix("S"));    // ≤ 8 位: 新旧锚格式本来就一样
        String idLong = plan(F, randomPrefix("D") + "-" + UUID.randomUUID().toString().substring(24));
        assertThat(WipInventoryService.clerkSemiAnchor(idShort, "SFI-1"))
                .isEqualTo(ClerkSemiAnchors.legacy(idShort, "SFI-1"));
        for (String id : List.of(idShort, idLong)) {
            String anchor = resolve(F, id);
            assertThat(anchor).isEqualTo(WipInventoryService.clerkSemiAnchor(id, "SFI-1"));
            pool(F, anchor, "4");
            BigDecimal taken = tx.execute(s ->
                    wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, anchor, BigDecimal.ONE));
            assertThat(taken).isEqualByComparingTo("1");
            assertThat(available(F, anchor)).isEqualByComparingTo("3");
            assertThat(ClerkSemiAnchors.owner(plans, F, anchor).planId()).isEqualTo(id);
        }
    }

    /** 存量兼容: 修复前按旧锚 (前 8 位) 建的本计划池, 本厂前缀只对应本计划 ⇒ 修复后本计划仍定位到它、能领用。 */
    @Test
    void legacyAnchorOwnedOnlyByThisPlanIsStillClaimedByIt() {
        String id = beforeCutover(plan(F, randomPrefix("L") + "-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(id, "SFI-1");
        assertThat(legacy).isNotEqualTo(WipInventoryService.clerkSemiAnchor(id, "SFI-1"));
        pool(F, legacy, "6");

        assertThat(resolve(F, id)).isEqualTo(legacy);
        assertThat(ClerkSemiAnchors.owner(plans, F, legacy).planId()).isEqualTo(id);
        String claimed = resolve(F, id);
        BigDecimal taken = tx.execute(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, claimed, BigDecimal.ONE));
        assertThat(taken).isEqualByComparingTo("1");
        assertThat(available(F, legacy)).isEqualByComparingTo("5");
    }

    /** 旧锚撞了前缀: 认不出是谁的, 两个计划都不认 (各走新锚), 归属判定为「不唯一」。 */
    @Test
    void legacyAnchorSharedByTwoPlansIsClaimedByNeither() {
        String prefix = randomPrefix("C");
        String idA = beforeCutover(plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24)));
        String idB = beforeCutover(plan(F, prefix + "-2222-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(idA, "SFI-1");
        pool(F, legacy, "6");

        assertThat(resolve(F, idA)).isEqualTo(WipInventoryService.clerkSemiAnchor(idA, "SFI-1"));
        assertThat(resolve(F, idB)).isEqualTo(WipInventoryService.clerkSemiAnchor(idB, "SFI-1"));
        ClerkSemiAnchors.Owner owner = ClerkSemiAnchors.owner(plans, F, legacy);
        assertThat(owner.clerkAnchor()).isTrue();
        assertThat(owner.resolved()).isFalse();
        assertThat(available(F, legacy)).isEqualByComparingTo("6");
    }

    /**
     * 同前缀的另一个计划已软删: 它当年也可能在同一个旧锚上留过行, 旧锚仍认不出是谁的 —— 不能判给活着的那个
     * (实体查询会滤掉软删计划, 唯一性必须把软删的也算上)。必然发生的读数: 软删之前活着的计划确实查得出 2 个。
     */
    @Test
    void softDeletedPlanSharingThePrefixStillCountsAgainstLegacyOwnership() {
        String prefix = randomPrefix("R");
        String idLive = beforeCutover(plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24)));
        String idGone = beforeCutover(plan(F, prefix + "-2222-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(idLive, "SFI-1");
        pool(F, legacy, "6");
        assertThat(plans.findByFactoryIdAndIdStartingWith(F, prefix)).hasSize(2);

        int deleted = jdbc.update("UPDATE production_plans SET deleted_at = NOW() WHERE factory_id = ? AND id = ?",
                F, idGone);
        assertThat(deleted).isEqualTo(1);
        assertThat(plans.findByFactoryIdAndIdStartingWith(F, prefix)).as("前提: 实体查询已看不到软删计划")
                .extracting(ProductionPlan::getId).containsExactly(idLive);
        assertThat(plans.countDeletedByFactoryIdAndIdHead8(F, prefix)).as("软删的那个仍数得到").isEqualTo(1L);

        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idLive)).isFalse();
        assertThat(resolve(F, idLive)).isEqualTo(WipInventoryService.clerkSemiAnchor(idLive, "SFI-1"));
        ClerkSemiAnchors.Owner owner = ClerkSemiAnchors.owner(plans, F, legacy);
        assertThat(owner.clerkAnchor()).isTrue();
        assertThat(owner.resolved()).isFalse();
        assertThat(available(F, legacy)).as("旧锚那一行不动").isEqualByComparingTo("6");
    }

    @Test
    void deletedCurrentAnchorAndLiteralPrefixAreScopedToItsFactory() {
        String prefix = "T_%" + UUID.randomUUID().toString().replace("-", "").substring(0, 5);
        String live = plan(F, prefix);
        String deleted = plan(F, prefix + "-X");
        String wildcardLookalike = plan(F, prefix.replace('_', 'A').replace('%', 'B') + "-Y");
        String otherFactory = plan(F2, prefix + "-Z");
        jdbc.update("UPDATE production_plans SET deleted_at = NOW() WHERE id IN (?, ?, ?)",
                deleted, wildcardLookalike, otherFactory);
        assertThat(plans.findDeletedIdsByFactoryAndLiteralPrefix(F, prefix)).containsExactly(deleted);
        assertThat(plans.findByFactoryIdAndIdStartingWith(F, prefix))
                .extracting(ProductionPlan::getId).containsExactly(live);
        assertThat(ClerkSemiAnchors.owner(plans, F, ClerkSemiAnchors.current(deleted, "P1")).resolved()).isFalse();
    }

    @Test
    void existingEightCharacterAnchorCannotBePostedOrDeductedWhenLegacyOwnerIsAmbiguous() {
        String prefix = randomPrefix("E");
        String shortId = beforeCutover(plan(F, prefix));
        beforeCutover(plan(F, prefix + "-long-" + UUID.randomUUID().toString().substring(24)));
        String shared = ClerkSemiAnchors.current(shortId, "SFI-1");
        assertThatThrownBy(() -> resolve(F, shortId)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
        pool(F, shared, "6");
        assertThatThrownBy(() -> resolve(F, shortId)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> tx.execute(s -> ClerkSemiAnchors.resolveForDeduction(
                semiFinished, plans, F, shortId, "SFI-1", BigDecimal.ONE)))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(available(F, shared)).isEqualByComparingTo("6");
    }

    /** 跨厂: 别的厂有同前缀的计划和同名旧锚, 不影响本厂的认定, 也领不到对方的行。 */
    @Test
    void samePrefixInAnotherFactoryDoesNotInterfere() {
        String prefix = randomPrefix("X");
        String idHere = beforeCutover(plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24)));
        String idThere = beforeCutover(plan(F2, prefix + "-2222-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(idHere, "SFI-1");
        assertThat(legacy).isEqualTo(ClerkSemiAnchors.legacy(idThere, "SFI-1"));
        pool(F, legacy, "6");
        pool(F2, legacy, "9");

        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idHere)).isTrue();
        assertThat(resolve(F, idHere)).isEqualTo(legacy);
        assertThat(ClerkSemiAnchors.owner(plans, F, legacy).planId()).isEqualTo(idHere);
        assertThat(ClerkSemiAnchors.owner(plans, F2, legacy).planId()).isEqualTo(idThere);
        String claimed = resolve(F, idHere);
        tx.executeWithoutResult(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, claimed, BigDecimal.ONE));
        assertThat(available(F, legacy)).isEqualByComparingTo("5");
        assertThat(available(F2, legacy)).as("对方厂的行不动").isEqualByComparingTo("9");
        // 对方厂新锚上的行, 在本厂领不到
        String newThere = WipInventoryService.clerkSemiAnchor(idThere, "SFI-1");
        pool(F2, newThere, "2");
        assertThatThrownBy(() -> tx.executeWithoutResult(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, newThere, BigDecimal.ONE)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("SFI_NOT_FOUND"));
        assertThat(available(F2, newThere)).isEqualByComparingTo("2");
    }

    /**
     * 终审 R-1: A 在旧锚上有行 (分界之前建的, 唯一可能写过旧锚的计划), 分界之后又新建了同前缀的 B ——
     * A 照旧认领自己的旧锚行, 不因为 B 出现而翻转; B 走自己的新锚。
     * 阴性对照: 同前缀的 C 若是分界<b>之前</b>建的 (也可能写过旧锚), A 就不再独占。
     */
    @Test
    void legacyOwnershipDoesNotFlipWhenASamePrefixPlanIsCreatedAfterTheCutover() {
        String prefix = randomPrefix("F");
        String idA = beforeCutover(plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(idA, "SFI-1");
        pool(F, legacy, "6");
        assertThat(resolve(F, idA)).as("前提: B 出现之前 A 认领旧锚").isEqualTo(legacy);

        ensureCutoverExists();
        String idB = plan(F, prefix + "-2222-" + UUID.randomUUID().toString().substring(24));
        assertThat(plans.findFullIdClerkAnchorCutover()).as("前提: 分界已存在").isNotNull();
        assertThat(plans.findByFactoryIdAndIdStartingWith(F, prefix)).as("前提: 同前缀在册计划 2 个").hasSize(2);

        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idA)).isTrue();
        assertThat(resolve(F, idA)).isEqualTo(legacy);
        assertThat(ClerkSemiAnchors.owner(plans, F, legacy).planId()).isEqualTo(idA);
        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idB)).isFalse();
        assertThat(resolve(F, idB)).isEqualTo(WipInventoryService.clerkSemiAnchor(idB, "SFI-1"));
        String claimed = resolve(F, idA);
        BigDecimal taken = tx.execute(s ->
                wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, claimed, BigDecimal.ONE));
        assertThat(taken).isEqualByComparingTo("1");
        assertThat(available(F, legacy)).isEqualByComparingTo("5");

        // 阴性对照: 分界之前建的同前缀计划 C ⇒ 旧锚认不出, A 不再独占
        beforeCutover(plan(F, prefix + "-3333-" + UUID.randomUUID().toString().substring(24)));
        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idA)).isFalse();
        assertThat(ClerkSemiAnchors.owner(plans, F, legacy).resolved()).isFalse();
    }

    /**
     * 终审 R-2: 扣减时新锚上没有行、旧锚上还有库存却认不出归属 ⇒ 409 + 提示, 不静默扣空锚 (否则旧行上的量变成
     * 扣不掉的幽灵库存)。对照: 新锚上已有行 ⇒ 扣新锚 (同一计划新旧两行并存时取新锚); 旧锚只属于本计划 ⇒ 扣旧锚;
     * 认不出但旧行余额 0 ⇒ 不拦。
     */
    @Test
    void deductionWithStockStrandedOnAnUnattributableLegacyAnchorIsRejected() {
        String prefix = randomPrefix("G");
        String idA = beforeCutover(plan(F, prefix + "-1111-" + UUID.randomUUID().toString().substring(24)));
        beforeCutover(plan(F, prefix + "-2222-" + UUID.randomUUID().toString().substring(24)));
        String legacy = ClerkSemiAnchors.legacy(idA, "SFI-1");
        pool(F, legacy, "6");

        try (RequestLocaleContext.Scope ignored = RequestLocaleContext.bind("en-US")) {
            assertThatThrownBy(() -> deductionAnchor(F, idA))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo("SEMI_LEGACY_ANCHOR_OWNER_UNKNOWN");
                        assertThat(e.getMessage()).contains(legacy).contains("old batch number");
                        assertThat(e.getActionHint()).contains(legacy).contains("administrator");
                    });
        }
        assertThat(available(F, legacy)).as("旧行不动").isEqualByComparingTo("6");
        // 对照 1: 本计划新锚上已有行 ⇒ 扣新锚 (新旧两行并存时取新锚)
        String currentA = WipInventoryService.clerkSemiAnchor(idA, "SFI-1");
        pool(F, currentA, "2");
        assertThat(deductionAnchor(F, idA)).isEqualTo(currentA);
        assertThat(resolve(F, idA)).isEqualTo(currentA);
        // 对照 2: 旧锚只属于本计划 ⇒ 扣旧锚
        String idSole = beforeCutover(plan(F, randomPrefix("H") + "-" + UUID.randomUUID().toString().substring(24)));
        String soleLegacy = ClerkSemiAnchors.legacy(idSole, "SFI-1");
        pool(F, soleLegacy, "3");
        assertThat(deductionAnchor(F, idSole)).isEqualTo(soleLegacy);
        // 对照 3: 认不出但旧行余额 0 ⇒ 不拦, 走新锚
        String prefix2 = randomPrefix("J");
        String idC = beforeCutover(plan(F, prefix2 + "-1111-" + UUID.randomUUID().toString().substring(24)));
        beforeCutover(plan(F, prefix2 + "-2222-" + UUID.randomUUID().toString().substring(24)));
        pool(F, ClerkSemiAnchors.legacy(idC, "SFI-1"), "0");
        assertThat(deductionAnchor(F, idC)).isEqualTo(WipInventoryService.clerkSemiAnchor(idC, "SFI-1"));
    }

    private String deductionAnchor(String factoryId, String planId) {
        return ClerkSemiAnchors.resolveForDeduction(semiFinished, plans, factoryId, planId, "SFI-1");
    }

    /** 把计划建档时间挪到 2020 年: 一定早于分界 (完整 id 锚第一次落库), 即「可能写过旧锚」的存量计划。 */
    private String beforeCutover(String planId) {
        int n = jdbc.update("UPDATE production_plans SET created_at = ? WHERE id = ?",
                LocalDateTime.of(2020, 1, 1, 0, 0), planId);
        assertThat(n).isEqualTo(1);
        return planId;
    }

    /** 确保库里已有一行完整 id 锚 (分界): 用 36 位 UUID 计划 id 造锚, 建在另一个厂。 */
    private void ensureCutoverExists() {
        pool(F2, WipInventoryService.clerkSemiAnchor(UUID.randomUUID().toString(), "SFI-1"), "1");
    }

    private String resolve(String factoryId, String planId) {
        return ClerkSemiAnchors.resolve(semiFinished, plans, factoryId, planId, "SFI-1");
    }

    private static String randomPrefix(String lead) {
        return lead + UUID.randomUUID().toString().replace("-", "").substring(0, 7);
    }

    private String plan(String factoryId, String id) {
        return tx.execute(s -> {
            ProductionPlan plan = new ProductionPlan();
            plan.setId(id);
            plan.setFactoryId(factoryId);
            plan.setPlanNumber("SANC-" + UUID.randomUUID().toString().substring(0, 8));
            plan.setProductTypeId("FG-1");
            plan.setPlannedQuantity(BigDecimal.ONE);
            plan.setPlannedUnit("kg");
            plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
            plan.setCreatedBy(7L);
            plan.setPlanSourceType("NORMAL");
            plan.setSourceType(PlanSourceType.SAFETY_STOCK);
            return plans.save(plan).getId();
        });
    }

    /** 一个「成本待补」池: 单位成本空。 */
    private void pool(String factoryId, String anchor, String qty) {
        BigDecimal q = new BigDecimal(qty);
        tx.executeWithoutResult(s -> semiFinished.save(SemiFinishedInventory.builder().factoryId(factoryId)
                .productTypeId("SFI-1").intermediateBatchNo(anchor).unit("kg")
                .status(SemiFinishedInventory.Status.AVAILABLE).processOrder(1)
                .producedQuantity(q).consumedQuantity(BigDecimal.ZERO).availableQuantity(q).build()));
    }

    private BigDecimal available(String factoryId, String anchor) {
        return semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, anchor)
                .orElseThrow().computeBalance();
    }
}
