package com.cretas.aims.service;

import com.cretas.aims.config.OssConfig;
import com.cretas.aims.dto.WorkReportResponse;
import com.cretas.aims.entity.Attachment;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.AttachmentRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.service.attachment.AttachmentService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** Response-only media links for evidence loaded through an authorized record read. */
@Component
@RequiredArgsConstructor
public class OssEvidencePreview {
    public record Link(String url, String error) {}

    private final OssService ossService;
    private final OssConfig ossConfig;
    private final AttachmentRepository attachmentRepository;
    private final ProductionReportRepository reportRepository;
    private final AttachmentService attachmentService;

    public Map<String, Link> forBatchPhotos(String factoryId, Long batchId, Stream<List<String>> groups) {
        List<String> ids = reportRepository.findYieldReportsByBatch(factoryId, batchId).stream()
                .map(report -> String.valueOf(report.getId())).toList();
        return forReportPhotos(factoryId, groups, readAttachments(factoryId, ids).values().stream()
                .flatMap(List::stream).toList());
    }

    private Map<String, Link> forReportPhotos(
            String factoryId, Stream<List<String>> groups, Collection<Attachment> boundAttachments) {
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attrs
                && attrs.getResponse() != null) {
            attrs.getResponse().setHeader(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store");
        }
        Map<String, Link> links = new LinkedHashMap<>();
        Map<String, Attachment> bindings = new LinkedHashMap<>();
        boundAttachments.forEach(record -> bindings.putIfAbsent(record.getFileUrl(), record));
        groups.filter(Objects::nonNull).flatMap(List::stream).filter(Objects::nonNull)
                .filter(value -> isOssReference(factoryId, value)).distinct()
                .forEach(value -> {
                    try {
                        Attachment binding = bindings.get(value);
                        String signed = binding != null ? attachmentService.generateDownloadUrl(binding)
                                : ossService.signBusinessRead(factoryId, value,
                                        "images/yield-evidence/uploader", "videos/yield-evidence/uploader",
                                        "images/yield-evidence", "videos/yield-evidence");
                        links.put(value, new Link(signed, null));
                    } catch (BusinessException failure) {
                        links.put(value, new Link(null, failure.getMessage()));
                    }
                });
        return links;
    }

    public WorkReportResponse decorateReport(String factoryId, WorkReportResponse report) {
        if (report != null) decorateReports(factoryId, List.of(report));
        return report;
    }

    public void decorateReports(String factoryId, List<WorkReportResponse> reports) {
        var attachments = readAttachments(factoryId, reports.stream().filter(report -> hasPhotos(report.getPhotos()))
                .map(report -> String.valueOf(report.getId())).toList());
        for (WorkReportResponse report : reports) {
            if (hasPhotos(report.getPhotos())) {
                report.setPhotoDisplay(forReportPhotos(factoryId, Stream.of(report.getPhotos()),
                        attachments.getOrDefault(String.valueOf(report.getId()), List.of())));
            }
        }
    }

    public List<Map<String, Object>> decorateApprovalRows(String factoryId, List<Map<String, Object>> rows) {
        var attachments = readAttachments(factoryId, rows.stream()
                .filter(row -> row.get("photos") instanceof List<?> photos && hasPhotos(photos))
                .map(row -> String.valueOf(row.get("id"))).toList());
        return rows.stream().map(row -> {
            if (!(row.get("photos") instanceof List<?> photos) || photos.isEmpty()) return row;
            List<String> stored = photos.stream().filter(String.class::isInstance).map(String.class::cast).toList();
            var links = forReportPhotos(factoryId, Stream.of(stored),
                    attachments.getOrDefault(String.valueOf(row.get("id")), List.of()));
            if (links.isEmpty()) return row;
            Map<String, Object> output = new LinkedHashMap<>(row);
            output.put("photoDisplay", links);
            return output;
        }).toList();
    }

    private static boolean hasPhotos(List<?> photos) {
        return photos != null && !photos.isEmpty();
    }

    private Map<String, List<Attachment>> readAttachments(String factoryId, List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return attachmentRepository.findByFactoryIdAndEntityTypeAndEntityIdInOrderByUploadedAtAsc(
                        factoryId, Attachment.EntityType.PRODUCTION_REPORT, ids).stream()
                .filter(record -> record.getFileCategory() == Attachment.FileCategory.PHOTO
                        || record.getFileCategory() == Attachment.FileCategory.VIDEO)
                .collect(java.util.stream.Collectors.groupingBy(Attachment::getEntityId));
    }

    private boolean isOssReference(String factoryId, String value) {
        return value.startsWith(factoryId + "/")
                || value.startsWith(ossConfig.getMediaUrlPrefix() + "/")
                || value.startsWith(ossConfig.getAudioUrlPrefix() + "/")
                || value.matches("(?i)https://[^/]+\\.oss-[a-z0-9-]+\\.aliyuncs\\.com/.+");
    }
}
