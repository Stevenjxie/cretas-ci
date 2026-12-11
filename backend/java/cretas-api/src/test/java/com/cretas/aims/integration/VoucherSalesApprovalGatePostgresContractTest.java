package com.cretas.aims.integration;

import com.cretas.aims.ai.tool.impl.finance.VoucherBatchGenerateTool;
import com.cretas.aims.ai.tool.impl.finance.VoucherGenerateTool;
import com.cretas.aims.controller.finance.VoucherController;
import com.cretas.aims.dto.finance.VoucherBatchGenerateRequest;
import com.cretas.aims.dto.finance.VoucherBatchPostResultDTO;
import com.cretas.aims.dto.finance.VoucherGenerateRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.VoucherFlag;
import com.cretas.aims.entity.enums.VoucherStatus;
import com.cretas.aims.entity.finance.Voucher;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.event.SalesOrderFinanceApprovedEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.VoucherEntryRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.impl.SalesFinanceApproveVoucherListener;
import com.cretas.aims.service.voucher.ReturnVoucherPostingGuard;
import com.cretas.aims.service.voucher.SalesOrderVoucherApprovalGate;
import com.cretas.aims.service.voucher.VoucherGeneratorRegistry;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.service.voucher.impl.SalesReceiptVoucherGenerator;
import com.cretas.aims.service.voucher.impl.VoucherServiceImpl;
import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * VOUCHER-OA-GATE-1207: 销售单统一 OA 审批通过前, 所有生成销售凭证的入口和过账都要被拦 (工厂开关, 默认拦)。
 *
 * <p>真实 JPA + PG: 真实 {@link VoucherServiceImpl} / {@link SalesOrderVoucherApprovalGate} / 仓库,
 * 入口逐个走真实类 —— {@link VoucherController#generate} / {@link VoucherController#batchGenerate} /
 * {@link VoucherController#post}、AI 工具 {@link VoucherGenerateTool} / {@link VoucherBatchGenerateTool}、
 * 财审通过自动生成 {@link SalesFinanceApproveVoucherListener}、批量过账 {@link VoucherService#batchPost}。
 * 拒绝时用 SQL 数 vouchers 行数证明没有写入。
 */
@SpringBootTest(classes = VoucherSalesApprovalGatePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false",
                "spring.jpa.hibernate.ddl-auto=create", "spring.sql.init.mode=never",
                "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class VoucherSalesApprovalGatePostgresContractTest {
    private static final String SCHEMA = "voucher_oa_gate_" + UUID.randomUUID().toString().replace("-", "");
    private static final Set<String> TABLES = Set.of("factories", "users", "factory_settings", "sales_orders",
            "vouchers", "voucher_entries", "approval_workflow_instances", "customers", "sales_order_items");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactoryRepository|UserRepository|FactorySettingsRepository"
            + "|VoucherRepository|VoucherEntryRepository|SalesOrderRepository|PurchaseOrderRepository"
            + "|ReturnOrderRepository|InternalTransferRepository|WastageRecordRepository|PayrollRecordRepository"
            + "|ProductionPlanRepository|PaymentRequestRepository|ArApTransactionRepository"
            + "|DisposalRecordRepository|ApprovalWorkflowInstanceRepository)"))
    @Import({VoucherServiceImpl.class, VoucherGeneratorRegistry.class, SalesReceiptVoucherGenerator.class,
            SalesOrderVoucherApprovalGate.class, SalesFinanceApproveVoucherListener.class})
    static class Runtime {
        @Bean
        HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl()
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=cretas_voucher_oa_gate_test");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", VoucherSalesApprovalGatePostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropPrivateSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                pgPassword()); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    @MockBean private LinkArrayService linkArrayService;
    @MockBean private ReturnVoucherPostingGuard returnVoucherPostingGuard;

    @Autowired private VoucherService voucherService;
    @Autowired private com.cretas.aims.repository.VoucherRepository voucherRepository;
    @Autowired private VoucherEntryRepository voucherEntryRepository;
    @Autowired private SalesFinanceApproveVoucherListener approvedListener;
    @Autowired private FactoryRepository factories;
    @Autowired private FactorySettingsRepository settings;
    @Autowired private UserRepository users;
    @Autowired private SalesOrderRepository salesOrders;
    @Autowired private ApprovalWorkflowInstanceRepository instances;
    @Autowired private JdbcTemplate jdbc;

    // ==================== 开关开 + 未审批 → 每个生成入口都拒绝, 凭证表行数不变 ====================

    @Test
    void switchOnAndOaRunningRejectsEveryGenerateEntryWithoutWritingVouchers() {
        Fixture f = fixture(Boolean.TRUE);
        String order = order(f, SalesOrderStatus.PENDING_FINANCE_REVIEW, "111.00");
        instance(f, order, InstanceStatus.RUNNING, 0);
        long before = voucherRows(f.factory());

        assertGenerateRejected(() -> controller().generate(f.factory(), generateRequest(order)));
        assertGenerateRejected(() -> voucherService.createFromBusiness(f.factory(), "SALES_ORDER", order));
        assertGenerateRejected(() -> invokeTool(generateTool(), f.factory(),
                Map.of("businessType", "SALES_ORDER", "businessId", order)));
        assertThat(voucherRows(f.factory())).isEqualTo(before);

        // 批量补单 (按钮 + AI 工具): 只有可入账状态会被扫到, 造一张已批状态但 OA 最近一次仍在审的单让它走到闸。
        String batchOrder = order(f, SalesOrderStatus.FINANCE_APPROVED, "222.00");
        instance(f, batchOrder, InstanceStatus.RUNNING, 0);
        var batch = new VoucherBatchGenerateRequest();
        batch.setBusinessType("SALES_ORDER");
        ResponseEntity<?> response = controller().batchGenerate(f.factory(), batch);
        assertThat(countIn(response)).isEqualTo(0);
        assertThat(batchData(response).get("skippedPendingApproval")).isEqualTo(1);
        Map<String, Object> toolResult = invokeTool(batchTool(), f.factory(), Map.of("businessType", "SALES_ORDER"));
        @SuppressWarnings("unchecked")
        Map<String, Object> toolData = (Map<String, Object>) toolResult.get("data");
        assertThat(toolData.get("count")).isEqualTo(0);
        assertThat(toolData.get("skippedPendingApproval")).isEqualTo(1);
        assertThat(String.valueOf(toolResult.get("message"))).contains("1 张销售单还没通过审批");
        assertThat(voucherRows(f.factory())).isEqualTo(before);
        // 被闸拦的单不标 FAILED (否则审批通过后监听器会跳过它)。
        assertThat(salesOrders.findById(batchOrder).orElseThrow().getVflag()).isEqualTo(VoucherFlag.UNCREATED);

        // 财审通过自动生成 (监听器 fail-soft): 同样不出凭证。
        approvedListener.onFinanceApproved(new SalesOrderFinanceApprovedEvent(this, f.factory(), order, f.user()));
        assertThat(voucherRows(f.factory())).isEqualTo(before);
    }

    // ==================== 开关开 + 已审批 → 能生成、能过账 ====================

    @Test
    void switchOnAndOaApprovedGeneratesAndPostsThroughEveryEntry() {
        Fixture f = fixture(Boolean.TRUE);
        String manual = order(f, SalesOrderStatus.FINANCE_APPROVED, "111.00");
        instance(f, manual, InstanceStatus.APPROVED, 0);
        long before = voucherRows(f.factory());

        Voucher generated = voucherOf(controller().generate(f.factory(), generateRequest(manual)));
        assertThat(generated.getSourceBusinessId()).isEqualTo(manual);
        assertThat(voucherRows(f.factory())).isEqualTo(before + 1);
        controller().post(f.factory(), generated.getId(), f.user());
        assertThat(status(generated.getId())).isEqualTo("POSTED");

        String viaTool = order(f, SalesOrderStatus.FINANCE_APPROVED, "112.00");
        instance(f, viaTool, InstanceStatus.APPROVED, 0);
        invokeTool(generateTool(), f.factory(), Map.of("businessType", "SALES_ORDER", "businessId", viaTool));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 2);

        String viaBatch = order(f, SalesOrderStatus.FINANCE_APPROVED, "113.00");
        instance(f, viaBatch, InstanceStatus.APPROVED, 0);
        var batch = new VoucherBatchGenerateRequest();
        batch.setBusinessType("SALES_ORDER");
        // 批量补单对已有凭证的单走幂等命中也计数, 所以这里看新增行数与这张单是否出了凭证
        controller().batchGenerate(f.factory(), batch);
        assertThat(voucherRows(f.factory())).isEqualTo(before + 3);
        assertThat(sourceVouchers(viaBatch)).isEqualTo(1);

        String viaBatchTool = order(f, SalesOrderStatus.FINANCE_APPROVED, "114.00");
        instance(f, viaBatchTool, InstanceStatus.APPROVED, 0);
        invokeTool(batchTool(), f.factory(), Map.of("businessType", "SALES_ORDER"));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 4);
        assertThat(sourceVouchers(viaBatchTool)).isEqualTo(1);

        String viaListener = order(f, SalesOrderStatus.FINANCE_APPROVED, "115.00");
        instance(f, viaListener, InstanceStatus.APPROVED, 0);
        approvedListener.onFinanceApproved(new SalesOrderFinanceApprovedEvent(this, f.factory(), viaListener, f.user()));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 5);
        assertThat(salesOrders.findById(viaListener).orElseThrow().getVflag()).isEqualTo(VoucherFlag.CREATED);

        // 重新提交场景: 旧实例驳回, 最近一次实例通过 → 放行 (看最近一次)。
        String resubmitted = order(f, SalesOrderStatus.FINANCE_APPROVED, "116.00");
        instance(f, resubmitted, InstanceStatus.REJECTED, 10);
        instance(f, resubmitted, InstanceStatus.APPROVED, 0);
        voucherService.createFromBusiness(f.factory(), "SALES_ORDER", resubmitted);
        assertThat(voucherRows(f.factory())).isEqualTo(before + 6);
    }

    // ==================== 开关关 + 未审批 → 和现在一样能生成、能过账 ====================

    @Test
    void switchOffKeepsTodaysBehaviourForPendingOaOrders() {
        Fixture f = fixture(Boolean.FALSE);
        String order = order(f, SalesOrderStatus.PENDING_FINANCE_REVIEW, "111.00");
        instance(f, order, InstanceStatus.RUNNING, 0);
        long before = voucherRows(f.factory());

        Voucher generated = voucherOf(controller().generate(f.factory(), generateRequest(order)));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 1);
        controller().post(f.factory(), generated.getId(), f.user());
        assertThat(status(generated.getId())).isEqualTo("POSTED");

        String viaTool = order(f, SalesOrderStatus.PENDING_FINANCE_REVIEW, "112.00");
        instance(f, viaTool, InstanceStatus.RUNNING, 0);
        invokeTool(generateTool(), f.factory(), Map.of("businessType", "SALES_ORDER", "businessId", viaTool));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 2);

        String viaBatch = order(f, SalesOrderStatus.FINANCE_APPROVED, "113.00");
        instance(f, viaBatch, InstanceStatus.RUNNING, 0);
        var batch = new VoucherBatchGenerateRequest();
        batch.setBusinessType("SALES_ORDER");
        assertThat(countIn(controller().batchGenerate(f.factory(), batch))).isEqualTo(1);
        assertThat(voucherRows(f.factory())).isEqualTo(before + 3);
    }

    // ==================== 不需要审批的单 (没有 OA 实例) → 能生成、能过账 ====================

    @Test
    void ordersThatNeverEnteredOaAreUnaffectedWhenSwitchIsOn() {
        Fixture f = fixture(Boolean.TRUE);
        String order = order(f, SalesOrderStatus.FINANCE_APPROVED, "111.00");
        long before = voucherRows(f.factory());

        Voucher generated = voucherOf(controller().generate(f.factory(), generateRequest(order)));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 1);
        controller().post(f.factory(), generated.getId(), f.user());
        assertThat(status(generated.getId())).isEqualTo("POSTED");

        String viaListener = order(f, SalesOrderStatus.FINANCE_APPROVED, "112.00");
        approvedListener.onFinanceApproved(new SalesOrderFinanceApprovedEvent(this, f.factory(), viaListener, f.user()));
        assertThat(voucherRows(f.factory())).isEqualTo(before + 2);
    }

    // ==================== 过账: 审批通过前已存在的凭证不能过账; 通过后能过; 历史凭证不回溯 ====================

    @Test
    void existingDraftVoucherCannotBePostedUntilOaApproves() {
        Fixture f = fixture(Boolean.FALSE);
        String order = order(f, SalesOrderStatus.PENDING_FINANCE_REVIEW, "222.00");
        ApprovalWorkflowInstance running = instance(f, order, InstanceStatus.RUNNING, 0);
        Voucher draft = voucherService.createFromBusiness(f.factory(), "SALES_ORDER", order);
        setSwitch(f.factory(), true);
        long before = voucherRows(f.factory());

        assertPostRejected(() -> controller().post(f.factory(), draft.getId(), f.user()));
        List<VoucherBatchPostResultDTO> batch = voucherService.batchPost(f.factory(), List.of(draft.getId()), f.user());
        assertThat(batch).singleElement().satisfies(r -> {
            assertThat(r.isSuccess()).isFalse();
            assertThat(r.getMessage()).isEqualTo(SalesOrderVoucherApprovalGate.POST_MESSAGE);
        });
        assertThat(status(draft.getId())).isEqualTo("DRAFT");
        // 不回溯: 已生成的凭证原样保留 (不删、不作废)。
        assertThat(voucherRows(f.factory())).isEqualTo(before);

        running.setStatus(InstanceStatus.APPROVED);
        instances.saveAndFlush(running);
        // OA 通过时订单同一事务进入 FINANCE_APPROVED (approveFinanceForOrder); 只改实例不改订单仍然拦
        // B622 L3: 这里必须是审批闸拒的 (409 + CODE + 过账文案); 只断言 BusinessException 的话,
        // 「凭证已失效」「没有分录」等别的 409 也能让它绿。
        assertPostRejected(() -> controller().post(f.factory(), draft.getId(), f.user()));
        assertThat(status(draft.getId())).isEqualTo("DRAFT");
        markStatus(order, SalesOrderStatus.FINANCE_APPROVED);
        controller().post(f.factory(), draft.getId(), f.user());
        assertThat(status(draft.getId())).isEqualTo("POSTED");
    }

    // ==================== 默认值: 没有设置行 = 拦; 重新提交后最近一次在审 = 拦 ====================

    @Test
    void defaultIsBlockAndLatestInstanceDecides() {
        Fixture f = fixture(null);
        assertThat(settings.findByFactoryId(f.factory())).isEmpty();
        String order = order(f, SalesOrderStatus.FINANCE_APPROVED, "111.00");
        instance(f, order, InstanceStatus.APPROVED, 10);
        instance(f, order, InstanceStatus.RUNNING, 0);
        long before = voucherRows(f.factory());
        assertGenerateRejected(() -> voucherService.createFromBusiness(f.factory(), "SALES_ORDER", order));
        assertThat(voucherRows(f.factory())).isEqualTo(before);

        Fixture created = fixture(Boolean.TRUE);
        Boolean persisted = jdbc.queryForObject(
                "select block_voucher_before_sales_approval from factory_settings where factory_id = ?",
                Boolean.class, created.factory());
        assertThat(persisted).isTrue();
    }

    // ==================== B622 终审 H1/M1: 以订单状态为权威判据, 最近一次 RUNNING 双保险 ====================

    @Test
    void draftOrderWithoutAnyOaInstanceIsBlockedOnEveryEntryAndPost() {
        Fixture f = fixture(Boolean.TRUE);
        String draft = order(f, SalesOrderStatus.DRAFT, "111.00");
        long before = voucherRows(f.factory());
        assertGenerateRejected(() -> controller().generate(f.factory(), generateRequest(draft)));
        assertGenerateRejected(() -> invokeTool(generateTool(), f.factory(),
                Map.of("businessType", "SALES_ORDER", "businessId", draft)));
        assertThat(voucherRows(f.factory())).isEqualTo(before);

        // 开关关时生成的草稿凭证, 打开开关后不能过账 (过账同一判据)
        setSwitch(f.factory(), false);
        Voucher legacy = voucherService.createFromBusiness(f.factory(), "SALES_ORDER", draft);
        setSwitch(f.factory(), true);
        assertPostRejected(() -> controller().post(f.factory(), legacy.getId(), f.user()));
        assertThat(status(legacy.getId())).isEqualTo("DRAFT");
    }

    @Test
    void confirmedOrderNotYetInOaIsBlocked() {
        Fixture f = fixture(Boolean.TRUE);
        String confirmed = order(f, SalesOrderStatus.CONFIRMED, "111.00");
        long before = voucherRows(f.factory());
        assertGenerateRejected(() -> controller().generate(f.factory(), generateRequest(confirmed)));
        assertGenerateRejected(() -> voucherService.createFromBusiness(f.factory(), "SALES_ORDER", confirmed));
        assertThat(voucherRows(f.factory())).isEqualTo(before);
    }

    @Test
    void staleRejectedInstanceDoesNotLockAnOrderThatWasLaterApproved() {
        Fixture f = fixture(Boolean.TRUE);
        String order = order(f, SalesOrderStatus.FINANCE_APPROVED, "111.00");
        instance(f, order, InstanceStatus.REJECTED, 0);
        String cancelled = order(f, SalesOrderStatus.FINANCE_APPROVED, "112.00");
        instance(f, cancelled, InstanceStatus.CANCELLED, 0);
        long before = voucherRows(f.factory());

        Voucher generated = voucherOf(controller().generate(f.factory(), generateRequest(order)));
        controller().post(f.factory(), generated.getId(), f.user());
        assertThat(status(generated.getId())).isEqualTo("POSTED");
        approvedListener.onFinanceApproved(new SalesOrderFinanceApprovedEvent(this, f.factory(), cancelled, f.user()));
        assertThat(salesOrders.findById(cancelled).orElseThrow().getVflag()).isEqualTo(VoucherFlag.CREATED);
        assertThat(voucherRows(f.factory())).isEqualTo(before + 2);
    }

    @Test
    void latestRunningInstanceBlocksEvenWhenOrderStatusLooksBookable() {
        Fixture f = fixture(Boolean.TRUE);
        String odd = order(f, SalesOrderStatus.COMPLETED, "111.00");
        instance(f, odd, InstanceStatus.APPROVED, 10);
        instance(f, odd, InstanceStatus.RUNNING, 0);
        // 发起时间相同时按 id 倒序取最近一次 (L1)
        String tie = order(f, SalesOrderStatus.FINANCE_APPROVED, "112.00");
        LocalDateTime same = LocalDateTime.now().withNano(0);
        instanceAt(f, tie, InstanceStatus.APPROVED, same, "00000000-0000-0000-0000-000000000001");
        instanceAt(f, tie, InstanceStatus.RUNNING, same, "ffffffff-ffff-ffff-ffff-ffffffffffff");
        long before = voucherRows(f.factory());
        assertGenerateRejected(() -> controller().generate(f.factory(), generateRequest(odd)));
        assertGenerateRejected(() -> controller().generate(f.factory(), generateRequest(tie)));
        assertThat(voucherRows(f.factory())).isEqualTo(before);
    }

    /** 迁移本身: 旧行补默认 true, 新插入不写这列也是 true。 */
    @Test
    void migrationAddsBlockingDefaultToExistingRows() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/flyway/"
                + "V20261207_60__factory_block_voucher_before_sales_approval.sql"), StandardCharsets.UTF_8);
        String scratch = "voucher_oa_mig_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + scratch);
            try {
                connection.setSchema(scratch);
                statement.execute("CREATE TABLE factory_settings(id bigserial primary key, factory_id varchar(50) not null unique)");
                statement.execute("INSERT INTO factory_settings(factory_id) VALUES ('OLD')");
                statement.execute(sql);
                statement.execute(sql);
                statement.execute("INSERT INTO factory_settings(factory_id) VALUES ('NEW')");
                try (var rs = statement.executeQuery("SELECT count(*) FROM factory_settings WHERE block_voucher_before_sales_approval")) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(2);
                }
            } finally {
                connection.setSchema("public");
                statement.execute("DROP SCHEMA " + scratch + " CASCADE");
            }
        }
    }

    // ==================== helpers ====================

    private void assertGenerateRejected(Supplier<?> call) {
        assertThatThrownBy(call::get).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getErrorCode()).isEqualTo(SalesOrderVoucherApprovalGate.CODE);
            assertThat(e.getMessage()).isEqualTo(SalesOrderVoucherApprovalGate.GENERATE_MESSAGE);
        });
    }

    /** B622 L3: 过账被审批闸拒 = 409 + 稳定错误码 + 过账文案, 三样一起钉。 */
    private void assertPostRejected(Supplier<?> call) {
        assertThatThrownBy(call::get).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getErrorCode()).isEqualTo(SalesOrderVoucherApprovalGate.CODE);
            assertThat(e.getMessage()).isEqualTo(SalesOrderVoucherApprovalGate.POST_MESSAGE);
        });
    }

    private VoucherController controller() {
        return new VoucherController(voucherService, voucherRepository, voucherEntryRepository);
    }

    private VoucherGenerateTool generateTool() {
        var tool = new VoucherGenerateTool();
        ReflectionTestUtils.setField(tool, "voucherService", voucherService);
        return tool;
    }

    private VoucherBatchGenerateTool batchTool() {
        var tool = new VoucherBatchGenerateTool();
        ReflectionTestUtils.setField(tool, "voucherService", voucherService);
        return tool;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeTool(Object tool, String factory, Map<String, Object> params) {
        return (Map<String, Object>) ReflectionTestUtils.invokeMethod(tool, "doExecute", factory,
                new HashMap<>(params), new HashMap<String, Object>());
    }

    private static VoucherGenerateRequest generateRequest(String orderId) {
        var request = new VoucherGenerateRequest();
        request.setBusinessType("SALES_ORDER");
        request.setBusinessId(orderId);
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Voucher voucherOf(ResponseEntity<?> response) {
        return (Voucher) ((Map<String, Object>) response.getBody()).get("data");
    }

    @SuppressWarnings("unchecked")
    private static int countIn(ResponseEntity<?> response) {
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        return (Integer) ((Map<String, Object>) body.get("data")).get("count");
    }

    private long voucherRows(String factory) {
        return jdbc.queryForObject("select count(*) from vouchers where factory_id = ?", Long.class, factory);
    }

    private long sourceVouchers(String orderId) {
        return jdbc.queryForObject("select count(*) from vouchers where source_business_type = 'SALES_ORDER' "
                + "and source_business_id = ?", Long.class, orderId);
    }

    private String status(String voucherId) {
        return jdbc.queryForObject("select status from vouchers where id = ?", String.class, voucherId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> batchData(ResponseEntity<?> response) {
        return (Map<String, Object>) ((Map<String, Object>) response.getBody()).get("data");
    }

    private void markStatus(String orderId, SalesOrderStatus status) {
        var order = salesOrders.findById(orderId).orElseThrow();
        order.setStatus(status);
        salesOrders.saveAndFlush(order);
    }

    private void instanceAt(Fixture f, String orderId, InstanceStatus status, LocalDateTime at, String id) {
        instances.saveAndFlush(ApprovalWorkflowInstance.builder()
                .id(id).factoryId(f.factory()).workflowId(UUID.randomUUID().toString())
                .moduleCode("SALES_ORDER").businessEntityId(orderId).status(status)
                .initiatedBy(f.user()).initiatedAt(at).build());
    }

    private void setSwitch(String factory, boolean on) {
        var row = settings.findByFactoryId(factory).orElseThrow();
        row.setBlockVoucherBeforeSalesApproval(on);
        settings.saveAndFlush(row);
    }

    private Fixture fixture(Boolean switchValue) {
        String id = "VOG-" + UUID.randomUUID().toString().substring(0, 12);
        var factory = new Factory();
        factory.setId(id);
        factory.setName(id);
        factories.saveAndFlush(factory);
        if (switchValue != null) {
            var row = new FactorySettings();
            row.setFactoryId(id);
            if (!switchValue) {
                row.setBlockVoucherBeforeSalesApproval(false);
            }
            settings.saveAndFlush(row);
        }
        var user = new User();
        user.setFactoryId(id);
        user.setUsername(id + "-finance");
        user.setPasswordHash("fixture-no-login");
        user.setRoleCode("finance_manager");
        return new Fixture(id, users.saveAndFlush(user).getId());
    }

    private String order(Fixture f, SalesOrderStatus status, String amount) {
        var order = new SalesOrder();
        String id = UUID.randomUUID().toString();
        order.setId(id);
        order.setFactoryId(f.factory());
        order.setOrderNumber("SO-" + id.substring(0, 8));
        order.setCustomerId("C-" + f.factory());
        order.setOrderDate(LocalDate.now());
        order.setStatus(status);
        order.setCreatedBy(f.user());
        order.setTotalAmount(new BigDecimal(amount));
        order.setTaxAmount(BigDecimal.ZERO);
        order.setVflag(VoucherFlag.UNCREATED);
        salesOrders.saveAndFlush(order);
        return id;
    }

    private ApprovalWorkflowInstance instance(Fixture f, String orderId, InstanceStatus status, int minutesAgo) {
        return instances.saveAndFlush(ApprovalWorkflowInstance.builder()
                .id(UUID.randomUUID().toString())
                .factoryId(f.factory())
                .workflowId(UUID.randomUUID().toString())
                .moduleCode("SALES_ORDER")
                .businessEntityId(orderId)
                .status(status)
                .initiatedBy(f.user())
                .initiatedAt(LocalDateTime.now().minusMinutes(minutesAgo))
                .build());
    }

    private record Fixture(String factory, Long user) { }
}
