package com.cretas.aims.repository;

import com.cretas.aims.entity.AIAnalysisResult;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories(basePackageClasses = AIAnalysisResultRepository.class,
        includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE, classes = AIAnalysisResultRepository.class))
class AIAnalysisOutputLocaleRepositoryQueryValidationTest {
    @Autowired private EntityManager entityManager;
    @Autowired private AIAnalysisResultRepository repository;

    @Test
    void offerOnlyTheRequestedLanguageAndFactory() {
        save("FACTORY-A", "zh-CN", "中文报告");
        save("FACTORY-A", "en-US", "Batch report");
        save("FACTORY-B", "it-IT", "Rapporto del lotto dell'altro stabilimento");
        assertThat(find("FACTORY-A", "it-IT")).isEmpty();
        save("FACTORY-A", "it-IT", "Rapporto del lotto");
        entityManager.flush();
        entityManager.clear();

        assertThat(find("FACTORY-A", "zh-CN")).contains("中文报告");
        assertThat(find("FACTORY-A", "en-US")).contains("Batch report");
        assertThat(find("FACTORY-A", "it-IT")).contains("Rapporto del lotto");
        assertThat(find("FACTORY-B", "it-IT")).contains("Rapporto del lotto dell'altro stabilimento");
    }

    private java.util.Optional<String> find(String factoryId, String locale) {
        return repository.findFirstByFactoryIdAndBatchIdAndReportTypeAndOutputLocaleOrderByCreatedAtDesc(
                factoryId, "same-batch", "batch", locale
        ).map(AIAnalysisResult::getAnalysisText);
    }

    private void save(String factoryId, String locale, String text) {
        entityManager.persist(AIAnalysisResult.builder().factoryId(factoryId).batchId("same-batch")
                .outputLocale(locale).analysisText(text).expiresAt(LocalDateTime.now().plusDays(7)).build());
    }
}
