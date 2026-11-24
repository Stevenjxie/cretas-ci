package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SalesSignatureEvidenceContractTest {
    @Mock private SalesDeliveryRecordRepository deliveries;
    @InjectMocks private SalesServiceImpl service;

    @Test
    void resubmissionKeepsExistingEvidenceAndChecksOwnershipOnlyForNewPhotos() {
        var record = new SalesDeliveryRecord();
        record.setFactoryId("TEST-A");
        String legacy = "TEST-A/images/signatures/2026/11/24/legacy.jpg";
        String other = "TEST-A/images/signatures/uploader/43/2026/11/24/existing.jpg";
        String own = "TEST-A/images/signatures/uploader/42/2026/11/24/new.jpg";
        String unbound = "TEST-A/images/signatures/uploader/43/2026/11/24/unbound.jpg";
        record.setSignaturePhotoUrls("[\"" + legacy + "\",\"" + other + "\"]");
        when(deliveries.findById("D1")).thenReturn(Optional.of(record));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "TEST-A", "operator");
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        var previousRequest = RequestContextHolder.getRequestAttributes();

        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            service.uploadDeliverySignature("TEST-A", "D1", List.of(legacy, other, own), "Signer", null);
            assertThatThrownBy(() -> service.uploadDeliverySignature("TEST-A", "D1",
                    List.of(legacy, other, own, unbound), "Signer", null))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo("OSS_BINDING_DENIED"));
        } finally {
            RequestContextHolder.setRequestAttributes(previousRequest);
        }

        assertThat(record.getSignaturePhotoUrls()).contains(legacy, other, own).doesNotContain(unbound);
        verify(deliveries).save(record);
    }
}
