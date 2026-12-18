package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.inventory.CreatePurchaseRequisitionRequest;
import com.cretas.aims.entity.enums.PurchaseRequisitionStatus;
import com.cretas.aims.entity.inventory.PurchaseRequisition;
import com.cretas.aims.entity.inventory.PurchaseRequisitionApprovalRecord;
import com.cretas.aims.entity.inventory.PurchaseRequisitionApprovalRecord.Action;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.inventory.PurchaseRequisitionRepository;
import com.cretas.aims.service.inventory.impl.PurchaseRequisitionServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B172 并发验证(真 PostgreSQL): 请购单驳回后重开/重提/再审批, 两个请求同时到时只能有一个生效,
 * 审批流水恰好多一条, 不出现重复的重开/提交/结论行, 轮次只 +1。
 *
 * <p>交错是确定性的, 不靠线程调度: 测试先用一条独立连接 {@code SELECT ... FOR UPDATE} 锁住这张请购单,
 * 两个业务事务都读完单据、过了状态检查, 一起卡在 {@code UPDATE purchase_requisitions} 上
 * (从 pg_stat_activity 读到两个会话在等锁才放行, 这是阳性对照); 放行后先拿到行锁的那个提交,
 * 另一个的 {@code WHERE version = ?} 落空 ⇒ 乐观锁失败。守护的是 {@code PurchaseRequisition} 的
 * {@code @Version} 与「先 flush 再写流水」的顺序。
 *
 * <p>本机禁 Docker/WSL 跑不了, 由 java-gate 的 postgres-reversal-concurrency 分片执行
 * (清单 scripts/ci/java-gate-pg-tests.txt); 没有 CRETAS_WORKFLOW_PG_VERIFY=true 时整类跳过, 跳过不算通过。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import(PurchaseRequisitionServiceImpl.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("请购单驳回重提并发(真 PostgreSQL): 同时重开/重提/审批只有一个生效")
class PurchaseRequisitionResubmitConcurrencyPostgresContractTest {

    private static final String F = "F-PRCC-1";
    private static final Long REQUESTER = 11L;
    private static final Long APPROVER = 22L;
    private static final Long APPROVER_2 = 23L;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        if (!"true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"))) {
            return; // 整类已被 @EnabledIfEnvironmentVariable 跳过; 不碰任何数据库
        }
        String bound = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"))
                + "?stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
    }

    @Autowired PurchaseRequisitionServiceImpl service;
    @Autowired PurchaseRequisitionRepository repo;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @MockBean PurchaseService purchaseService;
    @MockBean com.cretas.aims.service.unit.UnitContractService unitContractService;

    @BeforeEach
    void setUp() {
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        jdbc.update("DELETE FROM purchase_requisition_approval_records WHERE factory_id = ?", F);
        jdbc.update("DELETE FROM purchase_requisitions WHERE factory_id = ?", F);
    }

    @Test
    @DisplayName("被驳回的单同时重开两次: 一个成功一个乐观锁失败, 流水只多一条 REOPENED, 单据回到草稿")
    void concurrentReopenOfRejectedHasOneWinnerAndOneHistoryRow() throws Exception {
        String id = rejectedOnce();

        List<Throwable> failures = race(id,
                () -> service.reopenRequisition(F, id, REQUESTER),
                () -> service.reopenRequisition(F, id, REQUESTER));

        assertExactlyOneConcurrencyLoser(failures);
        assertThat(repo.findById(id).orElseThrow().getStatus()).isEqualTo(PurchaseRequisitionStatus.DRAFT);
        List<PurchaseRequisitionApprovalRecord> h = service.getApprovalHistory(F, id);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getAction)
                .containsExactly(Action.SUBMITTED, Action.REJECTED, Action.REOPENED);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getSeq).containsExactly(1, 2, 3);
        assertThat(h.get(1).getReason()).as("上一轮的驳回原因没有被并发重开冲掉").isEqualTo("量太大");
    }

    @Test
    @DisplayName("重开改量后同时重提两次: 轮次只 +1(=2), 第 2 轮恰好一条 SUBMITTED 且快照是改后的数量 6")
    void concurrentResubmitBumpsRoundOnceAndSnapshotsOnce() throws Exception {
        String id = rejectedOnce();
        service.reopenRequisition(F, id, REQUESTER);
        service.updateDraft(F, id, REQUESTER, req("6"));

        List<Throwable> failures = race(id,
                () -> service.submitRequisition(F, id, REQUESTER),
                () -> service.submitRequisition(F, id, REQUESTER));

        assertExactlyOneConcurrencyLoser(failures);
        PurchaseRequisition after = repo.findById(id).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(PurchaseRequisitionStatus.PENDING_APPROVAL);
        assertThat(after.getSubmitRound()).as("两次同时重提只算一轮").isEqualTo(2);
        assertThat(String.valueOf(after.getRequestedItems().get(0).get("quantity"))).isEqualTo("6");
        List<PurchaseRequisitionApprovalRecord> h = service.getApprovalHistory(F, id);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getAction)
                .containsExactly(Action.SUBMITTED, Action.REJECTED, Action.REOPENED, Action.SUBMITTED);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getRound).containsExactly(1, 1, 1, 2);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getSeq).containsExactly(1, 2, 3, 4);
        assertThat(String.valueOf(h.get(0).getItemsSnapshot().get(0).get("quantity")))
                .as("第 1 轮的快照仍是当时的 10").isEqualTo("10");
        assertThat(String.valueOf(h.get(3).getItemsSnapshot().get(0).get("quantity")))
                .as("第 2 轮的快照是改后的 6").isEqualTo("6");
    }

    @Test
    @DisplayName("重提后的单同时被通过和驳回: 只有一个结论生效, 第 2 轮恰好一条结论流水且与单据状态一致")
    void concurrentApproveAndRejectOnResubmittedHasOneOutcome() throws Exception {
        String id = rejectedOnce();
        service.reopenRequisition(F, id, REQUESTER);
        service.updateDraft(F, id, REQUESTER, req("6"));
        service.submitRequisition(F, id, REQUESTER);

        List<Throwable> failures = race(id,
                () -> service.approveRequisition(F, id, APPROVER),
                () -> service.rejectRequisition(F, id, APPROVER_2, "还是偏多"));

        assertExactlyOneConcurrencyLoser(failures);
        PurchaseRequisition after = repo.findById(id).orElseThrow();
        assertThat(after.getStatus())
                .isIn(PurchaseRequisitionStatus.APPROVED, PurchaseRequisitionStatus.REJECTED);
        boolean approved = after.getStatus() == PurchaseRequisitionStatus.APPROVED;
        List<PurchaseRequisitionApprovalRecord> h = service.getApprovalHistory(F, id);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getAction).containsExactly(
                Action.SUBMITTED, Action.REJECTED, Action.REOPENED, Action.SUBMITTED,
                approved ? Action.APPROVED : Action.REJECTED);
        assertThat(h).extracting(PurchaseRequisitionApprovalRecord::getSeq).containsExactly(1, 2, 3, 4, 5);
        assertThat(h.get(4).getRound()).isEqualTo(2);
        assertThat(h.get(4).getActorId()).as("结论流水记的是赢的那个人").isEqualTo(approved ? APPROVER : APPROVER_2);
        assertThat(after.getApproverId()).as("单据上的审批人与流水一致").isEqualTo(approved ? APPROVER : APPROVER_2);
        assertThat(after.getRejectionReason()).isEqualTo(approved ? null : "还是偏多");
    }

    // ---------------------------------------------------------------- helpers

    /**
     * 让两个业务动作确定性地撞在同一行上: 先锁行 → 两个动作都卡在 UPDATE 上(读到 2 个会话等锁) → 放行。
     * 返回两个动作各自的失败(成功的不在列表里)。
     */
    private List<Throwable> race(String requisitionId, Callable<?> first, Callable<?> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Throwable> failures = new ArrayList<>();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT id FROM purchase_requisitions WHERE id = ? FOR UPDATE")) {
                lock.setString(1, requisitionId);
                lock.executeQuery();
            }
            Future<?> a = pool.submit(first);
            Future<?> b = pool.submit(second);
            int waiting = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                Integer n = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                        + "WHERE datname = current_database() AND wait_event_type = 'Lock' "
                        + "AND query ILIKE 'update purchase_requisitions%'", Integer.class);
                waiting = n == null ? 0 : n;
                if (waiting >= 2) {
                    break;
                }
                Thread.sleep(50);
            }
            assertThat(waiting)
                    .as("阳性对照: 两个业务事务都必须已读完单据并卡在 UPDATE 上; 不到 2 说明没有形成并发, 后面的断言无意义")
                    .isEqualTo(2);
            holder.commit(); // 放行: 行内容没变, 两个 UPDATE 依次拿锁
            for (Future<?> f : List.of(a, b)) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return failures;
    }

    private static void assertExactlyOneConcurrencyLoser(List<Throwable> failures) {
        assertThat(failures).as("两个同时到的请求恰好一个失败").hasSize(1);
        assertThat(failures.get(0))
                .as("败者是乐观锁失败(接口层映射为 409 请刷新重试), 不是别的错误")
                .isInstanceOf(ConcurrencyFailureException.class);
    }

    /** 建草稿 → 提交 → 驳回(原因「量太大」): 流水 = SUBMITTED, REJECTED。 */
    private String rejectedOnce() {
        PurchaseRequisition pr = new PurchaseRequisition();
        pr.setFactoryId(F);
        pr.setRequisitionNumber("PR-CC-" + UUID.randomUUID().toString().substring(0, 12));
        pr.setRequesterId(REQUESTER);
        pr.setRequestedItems(new ArrayList<>(req("10").getRequestedItems()));
        pr.setStatus(PurchaseRequisitionStatus.DRAFT);
        String id = repo.saveAndFlush(pr).getId();
        service.submitRequisition(F, id, REQUESTER);
        service.rejectRequisition(F, id, APPROVER, "量太大");
        return id;
    }

    private static CreatePurchaseRequisitionRequest req(String qty) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("materialTypeId", "MT-1");
        m.put("materialName", "面粉");
        m.put("quantity", qty);
        m.put("unit", "kg");
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(m);
        return new CreatePurchaseRequisitionRequest(null, items, null, "补货", null);
    }
}
