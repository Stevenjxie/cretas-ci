package com.cretas.aims.controller;

import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.DecisionAuditLog;
import com.cretas.aims.entity.DecisionAuditLog.ApprovalStatus;
import com.cretas.aims.entity.DecisionAuditLog.DecisionType;
import com.cretas.aims.repository.DecisionAuditLogRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.ProcessingStageRecordService;
import com.cretas.aims.service.QualityDispositionRuleService;
import com.cretas.aims.service.impl.SpecialApprovalServiceImpl;
import com.cretas.aims.service.quality.QualityDispositionDecisionGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SEC-APPROVER-MODEL-1201 第 1 步 (缓解, 不改表): 特批审批人姓名回读。
 *
 * <p>{@code approver_id} 不带主体类型, 平台账号编号可能与工厂 users 撞号。回读必须:
 * 优先用审批行上存下的姓名; 只有没存姓名的旧行才用<b>本厂</b> users 补; 存了姓名的 (含平台审批) 不按编号查 users。
 *
 * <p>走真实入口: MockMvc → 真 {@link ProcessingController} → 真 {@link SpecialApprovalServiceImpl}
 * → 真 JPA 仓储 (H2, {@code findByFactoryIdAndIdIn} 派生查询真执行)。UserRepository 只包一层委托 spy 用于记录入参。
 */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@DisplayName("特批审批人回读: 本厂过滤 + 优先存名 + 平台主体不查 users (SEC-APPROVER-MODEL-1201)")
class SpecialApprovalApproverReadBackRepositoryQueryValidationTest {

    private static final String FA = "SA-APPR-A";
    private static final String FB = "SA-APPR-B";
    /** 平台账号编号, 与甲厂用户「甲厂张三」撞号 */
    private static final long COLLIDING_ID = 9101L;
    /** 乙厂用户编号; 甲厂的旧审批行 (没存姓名) 上记着这个号 */
    private static final long OTHER_FACTORY_ID = 9102L;
    private static final long QA_MANAGER_ID = 9103L;
    private static final long REQUESTER_ID = 9104L;

    private static final String PLATFORM_NAME = "平台管理员#" + COLLIDING_ID;
    private static final String COLLIDING_FACTORY_USER = "甲厂张三";
    private static final String OTHER_FACTORY_USER = "乙厂李四";
    private static final String QA_MANAGER = "甲厂质量经理王五";

    @Autowired private DecisionAuditLogRepository auditLogs;
    @Autowired private QualityInspectionRepository inspections;
    @Autowired private ProductionBatchRepository batches;
    @Autowired private UserRepository realUsers;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private UserRepository users;
    private MobileService mobileService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        jdbc.update("DELETE FROM decision_audit_logs");
        jdbc.update("DELETE FROM users WHERE factory_id IN (?, ?)", FA, FB);
        user(COLLIDING_ID, FA, "sa_appr_zhangsan", COLLIDING_FACTORY_USER);
        user(OTHER_FACTORY_ID, FB, "sa_appr_lisi", OTHER_FACTORY_USER);
        user(QA_MANAGER_ID, FA, "sa_appr_wangwu", QA_MANAGER);
        user(REQUESTER_ID, FA, "sa_appr_req", "甲厂申请人");

        users = mock(UserRepository.class, AdditionalAnswers.delegatesTo(realUsers));
        SpecialApprovalServiceImpl service = new SpecialApprovalServiceImpl(auditLogs, inspections, batches, users,
                mock(QualityDispositionRuleService.class), json, mock(QualityDispositionDecisionGuard.class));
        mobileService = mock(MobileService.class);
        ProcessingController controller = new ProcessingController(mock(ProcessingService.class), mobileService,
                mock(AIEnterpriseService.class), mock(ProcessingStageRecordService.class),
                mock(QualityDispositionRuleService.class), service, inspections,
                mock(com.cretas.aims.service.wip.WipInventoryService.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("平台账号审批、编号与本厂用户撞号: 列表和详情显示平台人员, 不出现撞号工厂用户, 也不按编号查 users")
    void platformApprovalCollidingWithFactoryUserShowsThePlatformPerson() throws Exception {
        String id = approval(FA, COLLIDING_ID, PLATFORM_NAME);

        String listBody = myDecisions(FA, COLLIDING_ID);
        JsonNode list = data(listBody);
        System.out.println("[SA-APPR] platform list=" + list);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("approverName").asText()).isEqualTo(PLATFORM_NAME);
        assertThat(listBody).doesNotContain(COLLIDING_FACTORY_USER);

        String detailBody = detail(FA, id);
        assertThat(data(detailBody).path("approverName").asText()).isEqualTo(PLATFORM_NAME);
        assertThat(detailBody).doesNotContain(COLLIDING_FACTORY_USER);

        // 平台主体 (存了姓名) 一律不按编号查工厂 users
        assertThat(userIdsLookedUp()).doesNotContain(COLLIDING_ID);
    }

    @Test
    @DisplayName("同一列表里平台审批行与本厂撞号用户的旧行并存: 平台行仍显示存下的平台姓名")
    void storedPlatformNameWinsEvenWhenTheCollidingFactoryUserIsLoaded() throws Exception {
        approval(FA, COLLIDING_ID, PLATFORM_NAME);
        approval(FA, COLLIDING_ID, null); // 本厂用户 9101 早年批过、没存姓名的旧行

        JsonNode list = data(myDecisions(FA, COLLIDING_ID));
        System.out.println("[SA-APPR] mixed list=" + list);
        List<String> names = new ArrayList<>();
        list.forEach(row -> names.add(row.path("approverName").asText(null)));
        assertThat(names).containsExactlyInAnyOrder(PLATFORM_NAME, COLLIDING_FACTORY_USER);
    }

    @Test
    @DisplayName("别厂同号: 甲厂没存姓名的旧行不借用乙厂用户姓名")
    void crossFactoryIdCollisionDoesNotLeakTheOtherFactoryUserName() throws Exception {
        String id = approval(FA, OTHER_FACTORY_ID, null);

        String listBody = myDecisions(FA, OTHER_FACTORY_ID);
        JsonNode list = data(listBody);
        System.out.println("[SA-APPR] cross-factory list=" + list);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("approverId").asLong()).isEqualTo(OTHER_FACTORY_ID);
        assertThat(listBody).doesNotContain(OTHER_FACTORY_USER);
        assertThat(detail(FA, id)).doesNotContain(OTHER_FACTORY_USER);
    }

    @Test
    @DisplayName("阴性对照: 本厂用户正常审批 (存名 / 旧行未存名) 都显示正确姓名")
    void normalFactoryUserApprovalStillShowsTheCorrectName() throws Exception {
        String stored = approval(FA, QA_MANAGER_ID, QA_MANAGER);
        String legacy = approval(FA, QA_MANAGER_ID, null);

        JsonNode list = data(myDecisions(FA, QA_MANAGER_ID));
        System.out.println("[SA-APPR] normal list=" + list);
        assertThat(list).hasSize(2);
        list.forEach(row -> assertThat(row.path("approverName").asText()).isEqualTo(QA_MANAGER));
        assertThat(data(detail(FA, stored)).path("approverName").asText()).isEqualTo(QA_MANAGER);
        assertThat(data(detail(FA, legacy)).path("approverName").asText()).isEqualTo(QA_MANAGER);
        assertThat(data(detail(FA, legacy)).path("requesterName").asText()).isEqualTo("甲厂申请人");
    }

    // ---------------------------------------------------------------- helpers

    private String myDecisions(String factoryId, long approverId) throws Exception {
        UserDTO me = new UserDTO();
        me.setId(approverId);
        when(mobileService.getUserFromToken(anyString())).thenReturn(me);
        return mvc.perform(get("/api/mobile/{f}/processing/quality/approvals/my-decisions", factoryId)
                        .header("Authorization", "Bearer t-" + approverId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String detail(String factoryId, String approvalId) throws Exception {
        return mvc.perform(get("/api/mobile/{f}/processing/quality/approvals/{id}", factoryId, approvalId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private JsonNode data(String body) throws Exception {
        JsonNode root = json.readTree(body);
        assertThat(root.path("success").asBoolean()).as(body).isTrue();
        return root.path("data");
    }

    @SuppressWarnings("unchecked")
    private List<Long> userIdsLookedUp() {
        List<Long> ids = new ArrayList<>();
        ArgumentCaptor<Collection<Long>> scoped = ArgumentCaptor.forClass(Collection.class);
        verify(users, atLeast(0)).findByFactoryIdAndIdIn(any(), scoped.capture());
        scoped.getAllValues().forEach(ids::addAll);
        ArgumentCaptor<Collection<Long>> unscoped = ArgumentCaptor.forClass(Collection.class);
        verify(users, atLeast(0)).findByIdIn(unscoped.capture());
        unscoped.getAllValues().forEach(ids::addAll);
        System.out.println("[SA-APPR] user ids looked up=" + ids);
        return ids;
    }

    private String approval(String factoryId, long approverId, String approverName) {
        DecisionAuditLog row = DecisionAuditLog.builder()
                .decisionType(DecisionType.APPROVAL)
                .decisionCode("SPECIAL_APPROVAL_REQUEST")
                .entityType("QualityInspection")
                .entityId(UUID.randomUUID().toString())
                .factoryId(factoryId)
                .decisionMade("CONDITIONAL_RELEASE")
                .executorId(REQUESTER_ID)
                .executorName(approverName == null ? null : "甲厂申请人")
                .requiresApproval(true)
                .approvalStatus(ApprovalStatus.APPROVED)
                .approverId(approverId)
                .approverName(approverName)
                .approvedAt(LocalDateTime.now())
                .build();
        return auditLogs.saveAndFlush(row).getId();
    }

    private void user(long id, String factoryId, String username, String fullName) {
        jdbc.update("INSERT INTO users (id, factory_id, username, password_hash, full_name, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 'x', ?, TRUE, NOW(), NOW())",
                id, factoryId, username, fullName);
    }
}
