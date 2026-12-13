package com.cretas.aims.repository.shortage;

import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.repository.config.ApprovalWorkflowRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackageClasses = ApprovalWorkflowRepository.class)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ShortageApproverPostgresRepositoryQueryValidationTest {
    @Autowired TestEntityManager em;
    @Autowired ApprovalWorkflowRepository workflows;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        assertThat(System.getenv("CRETAS_WORKFLOW_PG_URL")).startsWith("jdbc:postgresql:");
        ShortageCaseRepositoryQueryValidationTest.database(registry);
    }

    @Test
    void onlyActiveShortageWorkflowOfRequestedFactoryIsReturned() {
        var active = insert("F1", "published", true);
        insert("F2", "published", true);
        insert("F1", "draft", true);
        insert("F1", "published", false);
        em.flush();
        em.clear();
        assertThat(workflows.findActiveByDecisionType("F1", DecisionType.SHORTAGE_DECISION))
                .extracting(ApprovalWorkflow::getId).containsExactly(active.getId());
        assertThat(workflows.findActiveByDecisionType("F3", DecisionType.SHORTAGE_DECISION)).isEmpty();
    }

    private ApprovalWorkflow insert(String factory, String status, boolean enabled) {
        return em.persist(ApprovalWorkflow.builder().factoryId(factory).name(status + enabled)
                .decisionType(DecisionType.SHORTAGE_DECISION).publishStatus(status).enabled(enabled)
                .startNodeId("s").nodesJson("[]").edgesJson("[]").build());
    }
}
