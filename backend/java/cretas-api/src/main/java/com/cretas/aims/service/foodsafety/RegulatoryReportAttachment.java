package com.cretas.aims.service.foodsafety;

import com.cretas.aims.entity.Attachment;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.attachment.AttachmentService;
import com.cretas.aims.service.attachment.dto.RegisterAttachmentRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Associates an immutable PDF with its recall event without persisting a signed link. */
@Service
@RequiredArgsConstructor
public class RegulatoryReportAttachment {
    private static final String DIRECTORY = "regulatory-reports";
    private static final String TAG = "REGULATORY_REPORT";

    private final AttachmentService attachments;
    private final OssService ossService;

    public void store(String factoryId, Long eventId, Long actor, String filename, byte[] bytes) {
        String location = ossService.uploadBytes(bytes, directory(eventId), factoryId, filename, "application/pdf");
        var record = new RegisterAttachmentRequest();
        record.setEntityType(Attachment.EntityType.GENERIC);
        record.setEntityId(entityId(eventId));
        record.setFileName(filename);
        record.setFileSize((long) bytes.length);
        record.setFileType("application/pdf");
        record.setFileCategory(Attachment.FileCategory.DOCUMENT);
        record.setFileUrl(location);
        record.setBusinessTag(TAG);
        record.setUploadSource("API");
        attachments.registerServerOwnedReference(factoryId, record, actor);
    }

    public String downloadLatest(String factoryId, Long eventId) {
        Attachment record = attachments.queryByEntity(factoryId, Attachment.EntityType.GENERIC, entityId(eventId))
                .stream().filter(attachment -> TAG.equals(attachment.getBusinessTag()))
                .findFirst().orElseThrow(() -> new BusinessException(410, ErrorMessages.text("oss.historicalUnavailable"))
                        .withCode("OSS_HISTORICAL_UNAVAILABLE"));
        return ossService.signBusinessRead(factoryId, record.getFileUrl(), directory(eventId));
    }

    private static String entityId(Long eventId) {
        return TAG + ":" + eventId;
    }

    private static String directory(Long eventId) {
        return DIRECTORY + "/" + eventId;
    }
}
