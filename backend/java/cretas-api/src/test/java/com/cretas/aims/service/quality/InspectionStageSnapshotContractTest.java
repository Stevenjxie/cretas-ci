package com.cretas.aims.service.quality;

import com.cretas.aims.entity.config.QualityCheckItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.QualityCheckItemRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InspectionStageSnapshotContractTest {
    @Test
    void snapshotUsesTheLockedTenantItemAndRejectsAnOlderVersion() {
        var repository = mock(QualityCheckItemRepository.class);
        var service = new InspectionStageService(null, null, null, null, repository);
        var item = new QualityCheckItem();
        item.setId("check-1");
        item.setFactoryId("F006");
        item.setEnabled(true);
        item.setVersion(2);
        item.setStandardValue("5");
        when(repository.lockFactoryItem("check-1", "F006")).thenReturn(Optional.of(item));

        assertThat(service.snapshot("F006", "check-1", 2))
                .containsEntry("itemVersion", 2)
                .containsEntry("standardValue", "5");
        assertThatThrownBy(() -> service.snapshot("F006", "check-1", 1))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("QUALITY_STANDARD_STALE"));
        assertThatThrownBy(() -> service.snapshot("OTHER", "check-1", 2))
                .isInstanceOf(BusinessException.class);
    }
}
