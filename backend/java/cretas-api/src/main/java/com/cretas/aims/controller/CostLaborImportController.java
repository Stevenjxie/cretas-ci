package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.audit.RequestAuditSupport;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.RowScopeSupported;
import com.cretas.aims.service.yield.costview.CostLaborImportService;
import com.cretas.aims.service.yield.costview.CostLaborImportService.Confirmation;
import com.cretas.aims.service.yield.costview.CostLaborImportService.Preview;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Filter;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

@RestController
@RequestMapping("/api/mobile/{factoryId}/production/cost-labor-review/import")
@RequireModule("production_plan")
@RequirePermission({"production:read_write", "finance:read_write"})
@RowScopeSupported
@RequiredArgsConstructor
public class CostLaborImportController {
    private final CostLaborImportService service;
    private final PriceMaskResolver priceMaskResolver;

    public record ConfirmRequest(String token) {}

    @GetMapping("/template")
    public ResponseEntity<byte[]> template(@PathVariable String factoryId, @ModelAttribute Filter filter,
                                            HttpServletRequest request) {
        requireAmountAccess(factoryId, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("labor-cost-import.xlsx").build().toString())
                .body(service.template(factoryId, filter));
    }

    @PostMapping(value = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<Preview>> preview(@PathVariable String factoryId,
            @RequestPart(value = "file", required = false) MultipartFile file, HttpServletRequest request) {
        // The generic POST audit must not turn a read-only preview into a database write.
        RequestAuditSupport.markExplicitAudit(request);
        Long actorId = requireAmountAccess(factoryId, request);
        if (file == null || file.isEmpty() || file.getSize() > CostLaborImportService.MAX_FILE_BYTES) {
            throw CostLaborImportService.error(400, "fileSize");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw CostLaborImportService.error(400, "workbook");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(service.preview(factoryId, actorId, content)));
    }

    @PostMapping("/confirm")
    public ResponseEntity<ApiResponse<Confirmation>> confirm(@PathVariable String factoryId,
            @RequestBody(required = false) ConfirmRequest body, HttpServletRequest request) {
        Long actorId = requireAmountAccess(factoryId, request);
        var result = service.confirm(factoryId, actorId, body == null ? null : body.token());
        // Successful confirmation is already audited by the committed receipt and its plan updates.
        RequestAuditSupport.markExplicitAudit(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(result));
    }

    private Long requireAmountAccess(String factoryId, HttpServletRequest request) {
        var actor = AuthenticatedActor.current(request);
        if (actor.isEmpty() || actor.get().isPlatformAdmin() || !factoryId.equals(actor.get().factoryId())
                || priceMaskResolver.shouldMaskPrice(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            throw CostLaborImportService.error(403, "amountPermission");
        }
        return actor.get().id();
    }
}
