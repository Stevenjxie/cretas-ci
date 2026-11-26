package com.cretas.aims.repository;

import com.cretas.aims.dto.labelqc.LabelQcDtos.AnnotationReviewRequest;
import com.cretas.aims.dto.labelqc.LabelQcDtos.LabelCheck;
import com.cretas.aims.dto.labelqc.LabelQcDtos.LabelCheckDecision;
import com.cretas.aims.dto.labelqc.LabelQcDtos.LabelChecksRequest;
import com.cretas.aims.dto.labelqc.LabelQcDtos.LabelChecksResult;
import com.cretas.aims.dto.labelqc.LabelQcDtos.PhotoReviewRequest;
import com.cretas.aims.dto.labelqc.LabelQcDtos.ReviewTaskRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.LabelQcPhoto;
import com.cretas.aims.entity.LabelQcTask;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.enums.LabelQcLabel;
import com.cretas.aims.entity.enums.LabelQcPhotoStatus;
import com.cretas.aims.entity.enums.LabelQcTaskStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.LabelQcService;
import com.cretas.aims.service.attachment.AttachmentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import({LabelQcService.class, ObjectMapper.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class LabelQcChecksPostgresContractTest {
    private static final String FACTORY = "F-QC-LABEL-A";
    private static final String OTHER = "F-QC-LABEL-B";

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"))
                + "?stringtype=unspecified";
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired LabelQcService service;
    @Autowired LabelQcTaskRepository tasks;
    @Autowired LabelQcPhotoRepository photos;
    @Autowired FinishedGoodsBatchRepository batches;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @MockBean AttachmentService attachment;

    @Test
    void oneFailurePersistsIndependentlyFromPassingPhotosAndReadsBackAfterRefresh() {
        var photo = photo("review-failure", LabelQcTaskStatus.NEEDS_REVIEW);
        var ownBatch = batch(FACTORY, "INBOUND-1");
        var answers = answers("PASS");
        answers.put("NET_CONTENT", "FAIL");
        answers.put("SHELF_LIFE", "NOT_APPLICABLE");

        var saved = service.review(FACTORY, photo.getTaskId(), 4L, request(photo, answers, " INBOUND-1 "));
        assertThat(saved.labelChecks().result()).isEqualTo(LabelChecksResult.FAIL);
        assertThat(saved.task().finalDefectCount()).isZero();
        assertThat(saved.task().status()).isEqualTo(LabelQcTaskStatus.REVIEWED);
        em.flush();
        em.clear();
        var readback = service.detail(FACTORY, photo.getTaskId());
        assertThat(readback.labelChecks()).isEqualTo(saved.labelChecks());
        assertThat(readback.labelChecks().version()).isEqualTo(1);
        assertThat(readback.labelChecks().inboundBatchId()).isEqualTo(ownBatch.getId());
        assertThat(readback.labelChecks().answers()).hasSize(7)
                .containsEntry(LabelCheck.SHELF_LIFE, LabelCheckDecision.NOT_APPLICABLE);
        assertThat(readback.photos()).hasSize(1);
    }

    @Test
    void incompleteAndAllNotApplicableAreRejectedWithoutSaving() {
        var photo = photo("incomplete", LabelQcTaskStatus.NEEDS_REVIEW);
        var missing = answers("PASS");
        missing.remove("NET_CONTENT");
        var wrongField = answers("PASS");
        wrongField.remove("NET_CONTENT");
        wrongField.put("EXTRA", "PASS");
        assertRejected(photo, new ReviewTaskRequest(0L, "attempt-1", photoReviews(photo), null),
                "LABEL_QC_CHECKS_INCOMPLETE");
        assertRejected(photo, request(photo, missing, null), "LABEL_QC_CHECKS_INCOMPLETE");
        assertRejected(photo, request(photo, wrongField, null), "LABEL_QC_CHECKS_INCOMPLETE");
        assertRejected(photo, request(photo, answers("INVALID"), null), "LABEL_QC_CHECKS_INCOMPLETE");
        assertRejected(photo, request(photo, answers("NOT_APPLICABLE"), null), "LABEL_QC_CHECKS_ALL_NOT_APPLICABLE");
        assertThat(tasks.findById(photo.getTaskId()).orElseThrow().getLabelChecksSnapshot()).isNull();
    }

    @Test
    void foreignInboundBatchIsRejectedAndBindingCanBeOmitted() {
        var photo = photo("foreign", LabelQcTaskStatus.NEEDS_REVIEW);
        var foreignBatch = batch(OTHER, "OTHER-BATCH");
        assertThat(batches.findByFactoryIdAndBatchNumber(OTHER, foreignBatch.getBatchNumber())).isPresent();
        assertRejected(photo, request(photo, answers("PASS"), foreignBatch.getBatchNumber()),
                "LABEL_QC_CHECKS_BATCH_INVALID");
        assertThat(tasks.findById(photo.getTaskId()).orElseThrow().getLabelChecksSnapshot()).isNull();

        // Let the earlier service rejection and the successful path use independent transactions in normal requests.
        var optional = photo("unbound", LabelQcTaskStatus.NEEDS_REVIEW);
        var checks = answers("NOT_APPLICABLE");
        checks.put("INGREDIENTS", "PASS");
        var saved = service.review(FACTORY, optional.getTaskId(), 4L, request(optional, checks, null));
        assertThat(saved.labelChecks().result()).isEqualTo(LabelChecksResult.PASS);
        assertThat(saved.labelChecks().inboundBatchId()).isNull();
    }

    @Test
    void migrationKeepsLegacyReviewedPhotosReadable() throws Exception {
        var photo = photo("legacy", LabelQcTaskStatus.REVIEWED);
        em.flush();
        em.clear();
        jdbc.execute("ALTER TABLE label_qc_tasks DROP COLUMN label_checks_snapshot");
        jdbc.execute(new ClassPathResource("db/flyway/V20261127_21__label_qc_label_checks_snapshot.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        var legacy = service.detail(FACTORY, photo.getTaskId());
        assertThat(legacy.task().status()).isEqualTo(LabelQcTaskStatus.REVIEWED);
        assertThat(legacy.labelChecks()).isNull();
        assertThat(legacy.photos()).extracting(p -> p.id()).containsExactly(photo.getId());
    }

    private void assertRejected(LabelQcPhoto photo, ReviewTaskRequest request, String code) {
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> service.review(FACTORY, photo.getTaskId(), 4L, request))
                .satisfies(error -> {
                    assertThat(error.getCode()).isEqualTo(400);
                    assertThat(error.getErrorCode()).isEqualTo(code);
                    assertThat(error.getActionHint()).isNotBlank();
                });
    }

    private LabelQcPhoto photo(String key, LabelQcTaskStatus status) {
        var task = tasks.saveAndFlush(LabelQcTask.builder().factoryId(FACTORY).productTypeId("SKU-1")
                .skuCode("SKU-1").skuName("Label test product").batchNumber("PRINTED-LOT")
                .productionDate(LocalDate.of(2026, 11, 26)).createdBy(3L).idempotencyKey(key)
                .status(status).photoCount(1).build());
        String attachmentId = "attachment-" + key;
        when(attachment.generateDownloadUrl(FACTORY, attachmentId)).thenReturn("https://fixture.invalid/photo.jpg");
        return photos.saveAndFlush(LabelQcPhoto.builder().factoryId(FACTORY).taskId(task.getId())
                .attachmentId(attachmentId).orderIndex(0).imageWidth(600).imageHeight(400)
                .status(status == LabelQcTaskStatus.REVIEWED ? LabelQcPhotoStatus.REVIEWED : LabelQcPhotoStatus.ANALYSIS_FAILED)
                .build());
    }

    private FinishedGoodsBatch batch(String factory, String number) {
        Factory site = new Factory();
        site.setId(factory);
        site.setName(factory);
        em.persist(site);

        ProductType product = new ProductType();
        product.setId(factory + "-SKU-1");
        product.setFactoryId(factory);
        product.setCode("SKU-1");
        product.setName("Label test product");
        product.setUnit("box");
        em.persist(product);
        em.flush();

        FinishedGoodsBatch row = new FinishedGoodsBatch();
        row.setFactoryId(factory);
        row.setBatchNumber(number);
        row.setProductTypeId(product.getId());
        row.setWarehouseId("WH-1");
        row.setUnit("box");
        row.setProducedQuantity(BigDecimal.TEN);
        return batches.saveAndFlush(row);
    }

    private static Map<String, String> answers(String decision) {
        Map<String, String> result = new LinkedHashMap<>();
        for (var check : LabelCheck.values()) result.put(check.name(), decision);
        return result;
    }

    private static ReviewTaskRequest request(LabelQcPhoto photo, Map<String, String> answers, String batch) {
        return new ReviewTaskRequest(0L, "attempt-1", photoReviews(photo), new LabelChecksRequest(answers, batch));
    }

    private static List<PhotoReviewRequest> photoReviews(LabelQcPhoto photo) {
        return List.of(new PhotoReviewRequest(photo.getId(), List.of(
                new AnnotationReviewRequest(null, LabelQcLabel.NO_DEFECT, null, null))));
    }
}
