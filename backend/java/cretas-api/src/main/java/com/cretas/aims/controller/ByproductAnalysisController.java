package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Policy;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Update;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Result;
import com.cretas.aims.service.yield.costview.ProductCostViewService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/mobile/{factoryId}/production")
@RequireModule("production_report")
@RequiredArgsConstructor
public class ByproductAnalysisController {
    private final ByproductAnalysisPolicyService policies;
    private final ProductCostViewService costs;
    private final PriceMaskResolver prices;

    @GetMapping("/byproduct-analysis/policies")
    @RequirePermission({"production:read"})
    public ApiResponse<List<Policy>> history(@PathVariable String factoryId) {
        return ApiResponse.success(policies.history(factoryId));
    }

    @PutMapping("/byproduct-analysis/policies")
    @RequirePermission({"production:read_write", "finance:read_write"})
    public ApiResponse<Policy> save(@PathVariable String factoryId, @RequestBody(required = false) Update update) {
        return ApiResponse.success(policies.save(factoryId, update));
    }

    @GetMapping("/orders/{orderId}/byproduct-allocation")
    @RequirePermission({"production:read"})
    public ApiResponse<Result> order(@PathVariable String factoryId, @PathVariable String orderId,
                                     @RequestParam(required = false) String version,
                                     @RequestHeader(value = "Authorization", required = false) String authorization) {
        return analysis(factoryId, orderId, version, false, authorization);
    }

    @GetMapping("/batches/{batchNumber}/byproduct-allocation")
    @RequirePermission({"production:read"})
    public ApiResponse<Result> batch(@PathVariable String factoryId, @PathVariable String batchNumber,
                                     @RequestParam(required = false) String version,
                                     @RequestHeader(value = "Authorization", required = false) String authorization) {
        return analysis(factoryId, batchNumber, version, true, authorization);
    }

    private ApiResponse<Result> analysis(String factoryId, String reference, String version, boolean byBatch,
                                         String authorization) {
        return ApiResponse.success(costs.byproductAllocation(factoryId, reference, byBatch,
                policies.resolve(factoryId, parseVersion(version)), prices.shouldMaskOperationalCost(authorization)));
    }

    private static Long parseVersion(String value) {
        if (value == null) return null;
        try {
            long version = Long.parseLong(value);
            if (version >= 0) return version;
        } catch (NumberFormatException ignored) {
            // Return the same action hint for malformed and negative values.
        }
        throw new BusinessException(400, ErrorMessages.text("byproductAnalysis.invalidVersion"))
                .withHint(ErrorMessages.text("byproductAnalysis.invalidVersion.hint"));
    }
}
