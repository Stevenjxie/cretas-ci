package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.yield.costview.CostLaborReviewExport;
import com.cretas.aims.service.yield.costview.CostLaborReviewService;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Filter;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Result;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/mobile/{factoryId}/production/cost-labor-review")
@RequireModule("production_report")
@RequirePermission({"production:read"})
@RequiredArgsConstructor
public class CostLaborReviewController {
    private final CostLaborReviewService service;
    private final CostLaborReviewExport export;
    private final PriceMaskResolver priceMaskResolver;

    @GetMapping
    public ResponseEntity<ApiResponse<Result>> review(@PathVariable String factoryId, @ModelAttribute Filter filter,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(read(factoryId, filter, authorization)));
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@PathVariable String factoryId, @ModelAttribute Filter filter,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("labor-cost-review.xlsx").build().toString())
                .body(export.workbook(factoryId, read(factoryId, filter, authorization)));
    }

    private Result read(String factoryId, Filter filter, String authorization) {
        return service.review(factoryId, filter, priceMaskResolver.shouldMaskOperationalCost(authorization));
    }
}
